package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.entitlement.PlanEntitlements;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.Branch;
import com.leads.model.entity.Broadcast;
import com.leads.model.entity.Company;
import com.leads.model.entity.User;
import com.leads.model.entity.WhatsAppConfiguration;
import com.leads.model.enums.BroadcastAudienceType;
import com.leads.model.enums.BroadcastStatus;
import com.leads.service.AdSyncService;
import com.leads.service.AiUsageGuardService;
import com.leads.service.BroadcastSchedulerService;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Step 7.7 (modules 12, 16, 17, 18, 19 P3): plan entitlements and the tenant send limit on the messaging modules.
 * Disposable orgs (plan LEGACY) with billing.enforce on and tight per-org overrides; shadow mode with it off.
 */
class MessagingEntitlementsIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FeatureFlags flags;
    @Autowired PlanEntitlements plans;
    @Autowired JwtTokenProvider jwt;
    @Autowired EntityManager em;
    @Autowired BroadcastSchedulerService scheduler;
    @Autowired AiUsageGuardService aiGuard;
    @Autowired AdSyncService adSync;

    private final List<Long> enforced = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long org : enforced) {
            flags.clearOverride(FeatureFlag.BILLING_ENFORCE, org);
            flags.clearOverride(FeatureFlag.WA_TENANT_SEND_LIMIT, org);
        }
        plans.evictAll();
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private Map<String, Long> org(String label, boolean enforce) {
        Map<String, Long> d = fixture.disposableOrg(label);
        enforced.add(d.get("org"));
        if (enforce) flags.setOverride(FeatureFlag.BILLING_ENFORCE, d.get("org"), true, "it", "enforce");
        Long role = jdbc.queryForObject("SELECT role_id FROM users WHERE id = ?", Long.class, d.get("admin"));
        // The admin may also publish automations and connect ad accounts (the fixture's admin views and adds only).
        jdbc.update("INSERT INTO role_permissions (role_id, module_name, can_view, can_add, can_edit, can_delete, can_approve, can_assign, can_export, can_print) "
                + "VALUES (?, 'COMPANY_BRANCH_SETTINGS', b'1', b'1', b'1', b'1', b'0', b'0', b'0', b'0'), "
                + "(?, 'WHATSAPP_AUTOMATIONS', b'1', b'1', b'1', b'1', b'0', b'0', b'0', b'0')", role, role);
        plans.evict(d.get("org"));
        return d;
    }

    private void limit(long org, String key, long value) {
        jdbc.update("INSERT INTO organization_entitlement_overrides (organization_id, entitlement_key, limit_value, reason) VALUES (?, ?, ?, 'it')", org, key, value);
        plans.evict(org);
    }

    private void featureOff(long org, String feature) {
        jdbc.update("INSERT INTO organization_entitlement_overrides (organization_id, entitlement_key, enabled, reason) VALUES (?, ?, b'0', 'it')", org, feature);
        plans.evict(org);
    }

    private MvcResult call(MockHttpServletRequestBuilder b, long userId, Object body) throws Exception {
        String token = fixture.inTx(() -> jwt.generateToken(em.find(User.class, userId)));
        b = b.header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn();
    }

    private JsonNode read(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()); }

    private long broadcast(Map<String, Long> d, BroadcastStatus status, LocalDateTime scheduledAt, int recipients) {
        return fixture.inTx(() -> {
            Broadcast b = Broadcast.builder().company(em.getReference(Company.class, d.get("company"))).branch(em.getReference(Branch.class, d.get("branch")))
                    .whatsappConfiguration(em.getReference(WhatsAppConfiguration.class, d.get("config"))).name("IT entitlement broadcast")
                    .templateName("hello_world").audienceType(BroadcastAudienceType.CUSTOM_NUMBERS).status(status).scheduledAt(scheduledAt)
                    .totalRecipients(recipients).build();
            em.persist(b);
            return b.getId();
        });
    }

    private long counter(long org, String metric) {
        Long v = jdbc.queryForObject("SELECT COALESCE(SUM(used), 0) FROM usage_counters WHERE organization_id = ? AND metric = ?", Long.class, org, metric);
        return v == null ? 0 : v;
    }

    // ------------------------------------------------------------------------------------------------ 12: inbox templates

    @Test
    void theTenantSendLimitStopsAnInboxTemplateButOnlyWhenTheTenantTurnedItOn() throws Exception {
        Map<String, Long> d = org("msg-inbox", false);
        flags.setOverride(FeatureFlag.WA_TENANT_SEND_LIMIT, d.get("org"), true, "it", "limit");
        jdbc.update("INSERT INTO whatsapp_cost_settings (organization_id, company_id, send_limit_enabled, monthly_business_initiated_limit) VALUES (?, ?, 1, 1)",
                d.get("org"), d.get("company"));
        jdbc.update("INSERT INTO whatsapp_messages (conversation_id, direction, message_type, status, is_auto_reply, is_from_ad, body_text, wamid, created_at) "
                + "VALUES (?, 'OUTBOUND', 'TEMPLATE', 'SENT', b'0', b'0', 'it', ?, NOW(6))", d.get("conversation"), "wamid.it.limit." + System.nanoTime());
        MvcResult r = call(post("/whatsapp/messages/send"), d.get("admin"), Map.of("conversationId", d.get("conversation"), "message", "hello", "messageType", "TEMPLATE",
                "templateName", "hello_world", "templateLanguage", "en"));
        assertEquals(429, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        assertEquals("WA_SEND_LIMIT", read(r).path("code").asText());

        jdbc.update("UPDATE whatsapp_cost_settings SET send_limit_enabled = 0 WHERE company_id = ?", d.get("company"));
        MvcResult off = call(post("/whatsapp/messages/send"), d.get("admin"), Map.of("conversationId", d.get("conversation"), "message", "hello", "messageType", "TEMPLATE",
                "templateName", "hello_world", "templateLanguage", "en"));
        assertNotEquals("WA_SEND_LIMIT", read(off).path("code").asText(), "the tenant switched it off");
    }

    // ------------------------------------------------------------------------------------------------ 16: broadcasts

    @Test
    void aBroadcastOverTheMonthlyRecipientsIsRefusedAndNothingIsCounted() throws Exception {
        Map<String, Long> d = org("msg-recipients", true);
        limit(d.get("org"), "broadcast_recipients_month", 3);
        long id = broadcast(d, BroadcastStatus.DRAFT, null, 5);
        MvcResult r = call(post("/broadcasts/{id}/send", id), d.get("admin"), null);
        assertEquals(409, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        assertEquals("broadcast_recipients_month", read(r).path("details").path("metric").asText());
        assertEquals(0, counter(d.get("org"), "broadcast_recipients_month"), "the refused send counted nothing");
        assertEquals("DRAFT", jdbc.queryForObject("SELECT status FROM broadcasts WHERE id = ?", String.class, id));
    }

    @Test
    void aSecondScheduledBroadcastOverTheConcurrencyLimitIsRefused() throws Exception {
        Map<String, Long> d = org("msg-active", true);
        limit(d.get("org"), "broadcast_active_per_org", 1);
        broadcast(d, BroadcastStatus.SCHEDULED, LocalDateTime.now().plusDays(1), 1);
        MvcResult r = call(post("/broadcasts"), d.get("admin"), Map.of("companyId", d.get("company"), "branchId", d.get("branch"),
                "whatsappConfigurationId", d.get("config"), "name", "IT second", "templateName", "hello_world", "audienceType", "CUSTOM_NUMBERS",
                "customNumbers", List.of("+919876543210"), "scheduledAt", LocalDateTime.now().plusDays(2).withNano(0).toString()));
        assertEquals(409, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        assertEquals("broadcast_active_per_org", read(r).path("details").path("metric").asText());
    }

    @Test
    void afterADowngradeTheSchedulerFailsTheBroadcastWithTheReasonInsteadOfRetrying() {
        Map<String, Long> d = org("msg-downgrade", true);
        long id = broadcast(d, BroadcastStatus.SCHEDULED, LocalDateTime.now().minusMinutes(1), 5);
        limit(d.get("org"), "broadcast_recipients_month", 2); // the plan changed after the broadcast was scheduled
        scheduler.processScheduledBroadcasts();
        Map<String, Object> b = jdbc.queryForMap("SELECT status, failure_code, failure_message FROM broadcasts WHERE id = ?", id);
        assertEquals("FAILED", b.get("status"));
        assertEquals("ENTITLEMENT_LIMIT", b.get("failure_code"));
        assertNotNull(b.get("failure_message"));
        scheduler.processScheduledBroadcasts();
        assertEquals("FAILED", jdbc.queryForObject("SELECT status FROM broadcasts WHERE id = ?", String.class, id), "not retried");
    }

    // ------------------------------------------------------------------------------------------------ 17: automations

    @Test
    void publishingNeedsTheFeatureAndAFreeSlot() throws Exception {
        Map<String, Long> d = org("msg-automation", true);
        long a = fixture.inTx(() -> {
            com.leads.model.entity.Automation x = com.leads.model.entity.Automation.builder().company(em.getReference(Company.class, d.get("company")))
                    .branch(em.getReference(Branch.class, d.get("branch"))).name("IT entitlement automation")
                    .triggerType(com.leads.model.enums.TriggerType.KEYWORD)
                    .triggerJson("{\"keyword\":\"it-entitlement-" + System.nanoTime() + "\",\"matchType\":\"EXACT_MATCH\"}")
                    .actionsJson("[{\"type\":\"SEND_MESSAGE\",\"messageText\":\"IT\"}]").build();
            em.persist(x);
            return x.getId();
        });
        limit(d.get("org"), "automations", 0);
        MvcResult over = call(post("/automations/{id}/publish", a), d.get("admin"), null);
        assertEquals(409, over.getResponse().getStatus(), over.getResponse().getContentAsString());
        assertEquals("automations", read(over).path("details").path("metric").asText());

        featureOff(d.get("org"), "AUTOMATION");
        MvcResult noFeature = call(post("/automations/{id}/publish", a), d.get("admin"), null);
        assertEquals(403, noFeature.getResponse().getStatus());
        assertEquals("FEATURE_NOT_IN_PLAN", read(noFeature).path("code").asText());
    }

    // ------------------------------------------------------------------------------------------------ 18: AI

    @Test
    void theOrganizationsMonthlyTokenCapRefusesBeforeTheCallAndFailuresGiveTheEstimateBack() {
        Map<String, Long> d = org("msg-ai", true);
        long org = d.get("org");
        limit(org, "ai_tokens_month", 350);
        // 400 characters ~ 100 tokens + 100 output tokens = an estimate of 200.
        AiUsageGuardService.Reservation first = aiGuard.reserveNow(d.get("branch"), AiUsageGuardService.Feature.TRANSLATION, 400, 100);
        assertEquals(200, counter(org, "ai_tokens_month"));
        ApiException over = assertThrows(ApiException.class, () -> aiGuard.reserveNow(d.get("branch"), AiUsageGuardService.Feature.TRANSLATION, 400, 100));
        assertEquals(ErrorCode.ENTITLEMENT_LIMIT, over.getCode(), "200 + 200 > 350: refused before any provider call");
        assertEquals(200, counter(org, "ai_tokens_month"), "the refused reservation was rolled back");

        aiGuard.recordActualNow(first, 80, 40); // the call really used 120, not 200
        assertEquals(120, counter(org, "ai_tokens_month"));
        AiUsageGuardService.Reservation second = aiGuard.reserveNow(d.get("branch"), AiUsageGuardService.Feature.TRANSLATION, 400, 100);
        assertEquals(320, counter(org, "ai_tokens_month"), "120 + 200 <= 350: admitted");
        aiGuard.releaseNow(second); // the provider call failed
        assertEquals(120, counter(org, "ai_tokens_month"), "a failed call gives its estimate back");
    }

    // ------------------------------------------------------------------------------------------------ 19: ads

    @Test
    void connectingAnAdAccountNeedsTheFeatureAndAFreeSlotAndTheSyncSkipsBlockedOrganizations() throws Exception {
        Map<String, Long> d = org("msg-ads", true);
        long org = d.get("org");
        Map<String, Object> body = Map.of("companyId", d.get("company"), "provider", "META", "externalAccountId", "act_" + System.nanoTime() % 1000000,
                "displayName", "IT ads", "accessToken", "EAAG-it-ads");
        limit(org, "ad_connections", 0);
        MvcResult over = call(post("/ads/connections"), d.get("admin"), body);
        assertEquals(409, over.getResponse().getStatus(), over.getResponse().getContentAsString());
        assertEquals("ad_connections", read(over).path("details").path("metric").asText());

        assertTrue(adSync.syncable(org));
        featureOff(org, "ADS");
        assertEquals(403, call(post("/ads/connections"), d.get("admin"), body).getResponse().getStatus());
        assertFalse(adSync.syncable(org), "the plan lacks ADS (enforced)");

        Map<String, Long> s = org("msg-ads-suspended", false);
        jdbc.update("UPDATE organizations SET status = 'SUSPENDED' WHERE id = ?", s.get("org"));
        assertFalse(adSync.syncable(s.get("org")), "a suspended organization is not synced");
    }

    // ------------------------------------------------------------------------------------------------ shadow mode

    @Test
    void withoutEnforcementTheBroadcastGoesAheadAndTheBlockIsOnlyRecorded() throws Exception {
        Map<String, Long> d = org("msg-shadow", false);
        limit(d.get("org"), "broadcast_recipients_month", 3);
        long id = broadcast(d, BroadcastStatus.DRAFT, null, 5);
        MvcResult r = call(post("/broadcasts/{id}/send", id), d.get("admin"), null);
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        assertEquals(5, counter(d.get("org"), "broadcast_recipients_month"), "counted although over the limit");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM entitlement_shadow_events WHERE organization_id = ? AND entitlement_key = 'broadcast_recipients_month'",
                Integer.class, d.get("org")));
    }
}
