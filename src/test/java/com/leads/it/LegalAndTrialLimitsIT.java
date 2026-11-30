package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.entitlement.CompanyEntitlements;
import com.leads.entitlement.EntitlementLimitException;
import com.leads.entitlement.FeatureNotInPlanException;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Step 6.9a (module 20): legal re-acceptance and the trial limits (3 users, 1 WhatsApp number, 50 template messages a
 * day, no broadcast until verified) for flagged TRIAL orgs; everyone else unlimited. Disposable orgs only.
 */
class LegalAndTrialLimitsIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired CompanyEntitlements companyEntitlements;
    @Autowired com.leads.entitlement.PlanEntitlements planEntitlements;
    @Autowired jakarta.persistence.EntityManager em;

    private String tokenOf(long userId) {
        return fixture.inTx(() -> jwt.generateToken(em.find(User.class, userId)));
    }

    @Test
    void aNewVersionThatRequiresReacceptanceIsPendingUntilAccepted() throws Exception {
        Map<String, Long> d = fixture.disposableOrg("legal");
        String token = tokenOf(d.get("agent"));
        JsonNode before = json.readTree(mvc.perform(get("/auth/profile").header("Authorization", "Bearer " + token)).andReturn().getResponse().getContentAsString());
        assertEquals(0, before.get("pendingAcceptances").size(), "drafts do not require re-acceptance");

        String version = "it-" + System.nanoTime();
        jdbc.update("INSERT INTO legal_documents (type, version, content_markdown, content_hash, published_at, requires_reacceptance) "
                + "VALUES ('TERMS', ?, 'New terms', SHA2('New terms', 256), NOW(6) + INTERVAL 1 SECOND, b'1')", version);
        long newId = jdbc.queryForObject("SELECT id FROM legal_documents WHERE version = ?", Long.class, version);
        long draft = jdbc.queryForObject("SELECT id FROM legal_documents WHERE type = 'PRIVACY' AND version = 'draft-1'", Long.class);
        try {
            Thread.sleep(1200);
            assertEquals(version, json.readTree(mvc.perform(get("/public/legal/terms/current")).andReturn().getResponse().getContentAsString()).get("version").asText());
            JsonNode profile = json.readTree(mvc.perform(get("/auth/profile").header("Authorization", "Bearer " + token)).andReturn().getResponse().getContentAsString());
            assertEquals(1, profile.get("pendingAcceptances").size());
            assertEquals(newId, profile.get("pendingAcceptances").get(0).get("documentId").asLong());

            MvcResult old = mvc.perform(post("/me/legal-acceptances").header("Authorization", "Bearer " + token).contentType("application/json")
                    .content("{\"documentIds\":[" + (draft + 100000) + "]}")).andReturn();
            assertEquals(400, old.getResponse().getStatus(), "only current versions");
            MvcResult ok = mvc.perform(post("/me/legal-acceptances").header("Authorization", "Bearer " + token).contentType("application/json")
                    .with(r -> { r.setRemoteAddr("203.0.113.61"); return r; }).content("{\"documentIds\":[" + newId + "]}")).andReturn();
            assertEquals(200, ok.getResponse().getStatus(), ok.getResponse().getContentAsString());
            assertEquals(0, json.readTree(ok.getResponse().getContentAsString()).size());
            assertEquals("203.0.113.61", jdbc.queryForObject("SELECT ip FROM legal_acceptances WHERE user_id = ? AND document_id = ?", String.class, d.get("agent"), newId));
        } finally {
            jdbc.update("DELETE FROM legal_acceptances WHERE document_id = ?", newId);
            jdbc.update("DELETE FROM legal_documents WHERE id = ?", newId);
        }
    }

    /** A disposable org in TRIAL with the trial limits on (as sign-up provisions it). */
    private Map<String, Long> trialOrg(String label) {
        Map<String, Long> d = fixture.disposableOrg(label);
        jdbc.update("UPDATE organizations SET status = 'TRIAL', trial_ends_at = NOW(6) + INTERVAL 10 DAY WHERE id = ?", d.get("org"));
        flags.setOverride(FeatureFlag.ENTITLEMENTS_TRIAL_LIMITS, d.get("org"), true, "it", "trial limits");
        return d;
    }

    @Test
    void aTrialHasAtMostThreeUsers() throws Exception {
        Map<String, Long> d = trialOrg("trial-users"); // admin + agent = 2 users
        String admin = tokenOf(d.get("admin"));
        String body = "{\"organizationId\":" + d.get("org") + ",\"email\":\"third" + System.nanoTime() + "@dsp.it.test\",\"roleId\":" + d.get("role")
                + ",\"companyIds\":[" + d.get("company") + "],\"branchIds\":[" + d.get("branch") + "]}";
        assertEquals(201, mvc.perform(post("/tenant/invitations").header("Authorization", "Bearer " + admin).contentType("application/json").content(body))
                .andReturn().getResponse().getStatus(), "the 3rd user can be invited");
        Long role = jdbc.queryForObject("SELECT role_id FROM users WHERE id = ?", Long.class, d.get("agent"));
        jdbc.update("INSERT INTO users (is_active, is_super_admin, is_trusted_user, created_at, organization_id, role_id, first_name, email, password) "
                + "VALUES (b'1', b'0', b'0', NOW(6), ?, ?, 'Third', ?, '{noop}x')", d.get("org"), role, "third-user" + System.nanoTime() + "@dsp.it.test");
        MvcResult fourth = mvc.perform(post("/tenant/invitations").header("Authorization", "Bearer " + admin).contentType("application/json")
                .content(body.replace("third", "fourth"))).andReturn();
        assertEquals(409, fourth.getResponse().getStatus(), fourth.getResponse().getContentAsString());
        JsonNode err = json.readTree(fourth.getResponse().getContentAsString());
        assertEquals("ENTITLEMENT_LIMIT", err.get("code").asText());
        assertEquals("users", err.get("details").get("metric").asText());
        assertEquals(3, err.get("details").get("limit").asInt());
    }

    @Test
    void oneWhatsAppNumberFiftyTemplatesADayAndNoBroadcastUntilVerified() {
        Map<String, Long> d = trialOrg("trial-wa");
        long company = d.get("company");
        jdbc.update("UPDATE whatsapp_configurations SET is_active = b'0' WHERE company_id = ?", company); // the disposable org's own number off
        companyEntitlements.checkNewWhatsAppNumber(company); // no active number: allowed
        jdbc.update("INSERT INTO whatsapp_configurations (is_active, branch_id, company_id, created_at, phone_number_id, verify_token, waba_id, access_token) "
                + "VALUES (b'1', ?, ?, NOW(6), ?, ?, 'waba-it', 'enc:not-used')", d.get("branch"), company, "pn-" + System.nanoTime(), "vt-" + System.nanoTime());
        EntitlementLimitException numbers = assertThrows(EntitlementLimitException.class, () -> companyEntitlements.checkNewWhatsAppNumber(company));
        assertEquals(ErrorCode.ENTITLEMENT_LIMIT, numbers.getCode());

        jdbc.update("INSERT INTO whatsapp_conversations (unread_count, company_id, created_at, chat_status, customer_wa_id) VALUES (0, ?, NOW(6), 'OPEN', ?)",
                company, "9715" + (System.nanoTime() % 100000000L));
        long conv = jdbc.queryForObject("SELECT MAX(id) FROM whatsapp_conversations WHERE company_id = ?", Long.class, company);
        for (int i = 0; i < 49; i++) {
            jdbc.update("INSERT INTO whatsapp_messages (conversation_id, created_at, message_type, direction, status) VALUES (?, NOW(6), 'TEMPLATE', 'OUTBOUND', 'SENT')", conv);
        }
        jdbc.update("INSERT INTO whatsapp_messages (conversation_id, created_at, message_type, direction, status) VALUES (?, NOW(6), 'TEXT', 'OUTBOUND', 'SENT')", conv);
        jdbc.update("INSERT INTO whatsapp_messages (conversation_id, created_at, message_type, direction, status) VALUES (?, NOW(6), 'TEMPLATE', 'OUTBOUND', 'FAILED')", conv);
        jdbc.update("INSERT INTO whatsapp_messages (conversation_id, created_at, message_type, direction, status) VALUES (?, NOW(6) - INTERVAL 2 DAY, 'TEMPLATE', 'OUTBOUND', 'SENT')", conv);
        companyEntitlements.checkTemplateSend(company); // 49 counted today (text, failed and old ones do not count): the 50th is allowed
        jdbc.update("INSERT INTO whatsapp_messages (conversation_id, created_at, message_type, direction, status) VALUES (?, NOW(6), 'TEMPLATE', 'OUTBOUND', 'SENT')", conv);
        ApiException cap = assertThrows(ApiException.class, () -> companyEntitlements.checkTemplateSend(company), "the 51st");
        assertEquals(ErrorCode.TRIAL_SEND_CAP, cap.getCode());
        assertEquals(429, cap.getCode().status.value());

        assertThrows(FeatureNotInPlanException.class, () -> companyEntitlements.requireBroadcast(company));
        jdbc.update("UPDATE organizations SET business_verified_at = NOW(6) WHERE id = ?", d.get("org"));
        planEntitlements.evict(d.get("org")); // module 22: the platform's verify button clears the 60 s cache; this test writes the row directly
        companyEntitlements.requireBroadcast(company); // verified: broadcasts allowed
    }

    @Test
    void organizationsWithoutTheFlagOrNotInTrialAreUnlimited() {
        Map<String, Long> d = fixture.disposableOrg("trial-off");
        jdbc.update("UPDATE organizations SET status = 'TRIAL' WHERE id = ?", d.get("org")); // TRIAL but flag off
        companyEntitlements.requireBroadcast(d.get("company"));
        Map<String, Long> active = trialOrg("trial-active");
        jdbc.update("UPDATE organizations SET status = 'ACTIVE' WHERE id = ?", active.get("org")); // flag on but no longer TRIAL (paid)
        companyEntitlements.requireBroadcast(active.get("company"));
        companyEntitlements.requireBroadcast(fixture.company(com.leads.it.fixture.Slot.A1a)); // existing clients
    }
}
