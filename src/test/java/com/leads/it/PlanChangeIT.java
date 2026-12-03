package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.User;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Step 7.3 (module 22 section 4, backend part): a plan change below current use is refused with the blocking limits
 * (FINANCE may force it, audited); publishing a plan shows it to tenants on GET /billing/plans with its price in the
 * billing currency and what would block moving to it.
 */
class PlanChangeIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder encoder;
    @Autowired Clock clock;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired EntityManager em;

    private String finance;

    @BeforeEach
    void setUp() throws Exception {
        PlatformTestSupport platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        finance = platform.token(platform.user("FINANCE", true));
    }

    @AfterEach
    void cleanUp() {
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
        jdbc.update("UPDATE plans SET is_draft = b'1' WHERE code = 'STARTER'");
    }

    private MvcResult call(MockHttpServletRequestBuilder b, String token, Object body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b).header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn();
    }

    private JsonNode read(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8)); }

    @Test
    void aDowngradeBelowCurrentUseIsRefusedUnlessForced() throws Exception {
        long org = fixture.disposableOrg("plan").get("org");
        assertEquals(204, call(put("/platform/tenants/{id}/entitlement-overrides/{key}", org, "users"), finance, Map.of("limit", 0, "reason", "it: below use"))
                .getResponse().getStatus());

        MvcResult refused = call(put("/platform/tenants/{id}/subscription", org), finance, Map.of("planCode", "GROWTH", "reason", "it downgrade"));
        assertEquals(409, refused.getResponse().getStatus(), refused.getResponse().getContentAsString());
        JsonNode body = read(refused);
        assertEquals("ENTITLEMENT_LIMIT", body.get("code").asText());
        JsonNode blocker = body.get("details").get("blockers").get(0);
        assertEquals("users", blocker.get("metric").asText());
        assertEquals(0, blocker.get("limit").asInt());
        assertTrue(blocker.get("current").asInt() >= 1);

        MvcResult forced = call(put("/platform/tenants/{id}/subscription", org), finance, Map.of("planCode", "GROWTH", "reason", "it forced", "force", true));
        assertEquals(200, forced.getResponse().getStatus(), forced.getResponse().getContentAsString());
        assertEquals("GROWTH", read(forced).get("planCode").asText());
        assertTrue(jdbc.queryForObject("SELECT after_json FROM audit_log WHERE action = 'PUT /platform/tenants/{id}/subscription' AND organization_id = ? "
                + "ORDER BY id DESC LIMIT 1", String.class, org).contains("forcedOver"));
        // The same plan again is not a change: nothing blocks it.
        assertEquals(200, call(put("/platform/tenants/{id}/subscription", org), finance, Map.of("planCode", "GROWTH", "reason", "it same plan"))
                .getResponse().getStatus());
    }

    @Test
    void tenantsSeePublishedPlansInTheirCurrencyWithWhatBlocksAMove() throws Exception {
        long org = fixture.disposableOrg("plans").get("org");
        long admin = jdbc.queryForObject("SELECT owner_user_id FROM organizations WHERE id = ?", Long.class, org);
        String tenant = fixture.inTx(() -> jwt.generateToken(em.find(User.class, admin)));

        JsonNode before = read(call(get("/billing/plans").param("organizationId", String.valueOf(org)), tenant, null));
        assertTrue(before.get("plans").findValues("code").stream().noneMatch(c -> c.asText().equals("STARTER")), "a DRAFT plan is not shown");
        assertEquals("INR", before.get("subscription").get("currency").asText(), "India-first: the IN-MAIN entity bills in INR");
        assertTrue(before.get("subscription").get("profileIncomplete").asBoolean(), "no GST state yet: the page asks for it");

        JsonNode published = read(call(put("/platform/plans/{code}", "STARTER"), finance, Map.of("draft", false)));
        assertFalse(published.get("is_draft").asBoolean());
        assertEquals(400, call(put("/platform/plans/{code}", "LEGACY"), finance, Map.of("draft", false)).getResponse().getStatus(), "system plan");

        assertEquals(204, call(put("/platform/tenants/{id}/entitlement-overrides/{key}", org, "users"), finance, Map.of("limit", 0, "reason", "it: below use"))
                .getResponse().getStatus());
        JsonNode after = read(call(get("/billing/plans").param("organizationId", String.valueOf(org)), tenant, null));
        JsonNode starter = null;
        for (JsonNode p : after.get("plans")) if (p.get("code").asText().equals("STARTER")) starter = p;
        assertNotNull(starter, "published: shown");
        assertEquals(0, new BigDecimal("1499.00").compareTo(starter.get("priceMonthly").decimalValue()));
        assertEquals("users", starter.get("blockers").get(0).get("metric").asText());
        assertTrue(after.findValues("code").stream().noneMatch(c -> c.asText().equals("TRIAL") || c.asText().equals("LEGACY")));
    }
}
