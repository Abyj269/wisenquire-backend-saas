package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.entitlement.EntitlementLimitException;
import com.leads.entitlement.EntitlementService;
import com.leads.entitlement.Feature;
import com.leads.entitlement.FeatureNotInPlanException;
import com.leads.entitlement.Metric;
import com.leads.entitlement.PlanEntitlements;
import com.leads.entitlement.SubscriptionService;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.it.fixture.Persona;
import com.leads.model.entity.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Step 7.1 (module 22 section 3.1): plan entitlements. Resolution override → plan → deny; LEGACY is unlimited; with
 * billing.enforce ON a plan limit blocks, OFF it only records a shadow block; consume never goes past a limit under
 * concurrency; the platform can change plans, overrides and subscriptions (audited). Disposable orgs only.
 */
class EntitlementServiceIT extends AbstractIntegrationTest {

    @Autowired EntitlementService entitlements;
    @Autowired PlanEntitlements plans;
    @Autowired SubscriptionService subscriptions;
    @Autowired FeatureFlags flags;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder encoder;
    @Autowired Clock clock;
    @Autowired JwtTokenProvider jwt;
    @Autowired jakarta.persistence.EntityManager em;

    private final List<Long> enforced = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long org : enforced) flags.clearOverride(FeatureFlag.BILLING_ENFORCE, org);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
        plans.evictAll();
    }

    private void enforce(long org) {
        flags.setOverride(FeatureFlag.BILLING_ENFORCE, org, true, "it", "enforce");
        enforced.add(org);
        plans.evict(org);
    }

    @Test
    void theSeededPlansMatchTheOwnerDecisions() {
        Map<String, Object> trial = jdbc.queryForMap("SELECT id, trial_days, is_draft FROM plans WHERE code = 'TRIAL'");
        assertEquals(14, ((Number) trial.get("trial_days")).intValue());
        Map<String, Long> limits = new java.util.HashMap<>();
        for (Map<String, Object> e : jdbc.queryForList("SELECT entitlement_key, limit_value FROM plan_entitlements WHERE plan_id = ? AND kind = 'LIMIT'", trial.get("id")))
            limits.put((String) e.get("entitlement_key"), e.get("limit_value") == null ? null : ((Number) e.get("limit_value")).longValue());
        assertEquals(3L, limits.get("users"));
        assertEquals(1L, limits.get("whatsapp_numbers"));
        assertEquals(50L, limits.get("wa_business_initiated_per_day"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM plan_entitlements e JOIN plans p ON p.id = e.plan_id WHERE p.code = 'TRIAL' "
                + "AND e.entitlement_key = 'BROADCAST' AND e.enabled = b'1'", Integer.class), "no broadcast on trial");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM plan_entitlements e JOIN plans p ON p.id = e.plan_id WHERE p.code = 'LEGACY' "
                + "AND (e.limit_value IS NOT NULL OR e.enabled = b'0')", Integer.class), "LEGACY: everything on, no limits");
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM plans WHERE is_draft = b'1'", Integer.class), "STARTER, GROWTH, BUSINESS are drafts");
        assertEquals(0, new java.math.BigDecimal("1499.00").compareTo(jdbc.queryForObject("SELECT price_monthly FROM plan_prices p JOIN plans x ON x.id = p.plan_id "
                + "WHERE x.code = 'STARTER' AND p.currency = 'INR'", java.math.BigDecimal.class)));
        assertEquals(0, new java.math.BigDecimal("599.00").compareTo(jdbc.queryForObject("SELECT price_monthly FROM plan_prices p JOIN plans x ON x.id = p.plan_id "
                + "WHERE x.code = 'BUSINESS' AND p.currency = 'AED'", java.math.BigDecimal.class)));
    }

    @Test
    void legacyIsUnlimitedEvenWhenEnforced() {
        Map<String, Long> d = fixture.disposableOrg("ent-legacy");
        long org = d.get("org");
        enforce(org);
        assertEquals(PlanEntitlements.LEGACY, plans.resolve(org).planCode(), "no subscription row and not in trial = LEGACY");
        for (Feature f : Feature.values()) entitlements.require(org, f);
        entitlements.check(org, Metric.USERS, 1_000_000);
        entitlements.consume(org, Metric.AI_TOKENS_MONTH, 10_000_000);
        long fixtureA = fixture.org('A');
        entitlements.check(fixtureA, Metric.WHATSAPP_NUMBERS, 100); // existing clients: unchanged
    }

    @Test
    void aPlanLimitBlocksWhenEnforcedAndIsOnlyRecordedInShadowMode() {
        Map<String, Long> d = fixture.disposableOrg("ent-starter"); // 2 users
        long org = d.get("org");
        subscriptions.assign(org, "STARTER", null, null, "INR");    // users 5, no deliveries
        entitlements.check(org, Metric.USERS, 4);                   // shadow mode: over the limit but allowed
        entitlements.require(org, Feature.DELIVERIES);
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM entitlement_shadow_events WHERE organization_id = ?", Integer.class, org));

        enforce(org);
        entitlements.check(org, Metric.USERS, 3);                   // 2 + 3 = 5: allowed
        EntitlementLimitException e = assertThrows(EntitlementLimitException.class, () -> entitlements.check(org, Metric.USERS, 4));
        assertEquals(5L, ((Number) e.getDetails().get("limit")).longValue());
        assertThrows(FeatureNotInPlanException.class, () -> entitlements.require(org, Feature.DELIVERIES));
        entitlements.require(org, Feature.QUOTATIONS);
    }

    @Test
    void anOverrideBeatsThePlan() {
        Map<String, Long> d = fixture.disposableOrg("ent-override");
        long org = d.get("org");
        subscriptions.assign(org, "STARTER", null, null, null);
        enforce(org);
        jdbc.update("INSERT INTO organization_entitlement_overrides (organization_id, entitlement_key, limit_value, reason) VALUES (?, 'users', 10, 'it')", org);
        jdbc.update("INSERT INTO organization_entitlement_overrides (organization_id, entitlement_key, enabled, reason) VALUES (?, 'DELIVERIES', b'1', 'it')", org);
        jdbc.update("INSERT INTO organization_entitlement_overrides (organization_id, entitlement_key, unlimited, reason) VALUES (?, 'ai_tokens_month', b'1', 'it')", org);
        plans.evict(org);
        entitlements.check(org, Metric.USERS, 8);
        entitlements.require(org, Feature.DELIVERIES);
        entitlements.consume(org, Metric.AI_TOKENS_MONTH, 50_000_000);
    }

    @Test
    void consumeNeverGoesPastTheLimitUnderConcurrency() throws Exception {
        Map<String, Long> d = fixture.disposableOrg("ent-race");
        long org = d.get("org");
        subscriptions.assign(org, "STARTER", null, null, null);   // ai_tokens_month 200,000
        enforce(org);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> calls = new ArrayList<>();
            for (int i = 0; i < 20; i++) calls.add(() -> {
                try { entitlements.consume(org, Metric.AI_TOKENS_MONTH, 15_000); return true; } catch (EntitlementLimitException e) { return false; }
            });
            int ok = 0;
            for (Future<Boolean> f : pool.invokeAll(calls)) if (f.get()) ok++;
            assertEquals(13, ok, "13 × 15,000 = 195,000 fits; the 14th would pass 200,000");
        } finally {
            pool.shutdown();
        }
        assertEquals(195_000L, jdbc.queryForObject("SELECT used FROM usage_counters WHERE organization_id = ? AND metric = 'ai_tokens_month'", Long.class, org));
        entitlements.release(org, Metric.AI_TOKENS_MONTH, 195_000);
        assertEquals(0L, jdbc.queryForObject("SELECT used FROM usage_counters WHERE organization_id = ? AND metric = 'ai_tokens_month'", Long.class, org));
    }

    @Test
    void theTrialPlanBlocksBroadcastUntilVerifiedAndSignupGetsATrialSubscription() {
        Map<String, Long> d = fixture.disposableOrg("ent-trial");
        long org = d.get("org");
        jdbc.update("UPDATE organizations SET status = 'TRIAL', trial_ends_at = NOW(6) + INTERVAL 5 DAY WHERE id = ?", org);
        flags.setOverride(FeatureFlag.ENTITLEMENTS_TRIAL_LIMITS, org, true, "it", "trial");
        subscriptions.assign(org, "TRIAL", null, null, null);
        assertTrue(plans.resolve(org).enforced(), "the confirmed trial limits are enforced without billing.enforce");
        assertThrows(FeatureNotInPlanException.class, () -> entitlements.require(org, Feature.BROADCAST));
        jdbc.update("UPDATE organizations SET business_verified_at = NOW(6) WHERE id = ?", org);
        plans.evict(org);
        entitlements.require(org, Feature.BROADCAST);
        subscriptions.assign(org, "GROWTH", "ACTIVE", null, "AED"); // paid
        jdbc.update("UPDATE organizations SET status = 'ACTIVE' WHERE id = ?", org);
        plans.evict(org);
        assertFalse(plans.resolve(org).enforced(), "paid and billing.enforce off: shadow mode");
        assertEquals("GROWTH", jdbc.queryForObject("SELECT subscription_plan FROM organizations WHERE id = ?", String.class, org));
    }

    private MvcResult send(MockHttpServletRequestBuilder b, String token, String body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b).header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(body);
        return mvc.perform(b).andReturn();
    }

    @Test
    void meEntitlementsShowsThePlanAndUse() throws Exception {
        Map<String, Long> d = fixture.disposableOrg("ent-me");
        long org = d.get("org");
        subscriptions.assign(org, "STARTER", null, null, "INR");
        String token = fixture.inTx(() -> jwt.generateToken(em.find(User.class, d.get("admin"))));
        JsonNode me = json.readTree(mvc.perform(get("/me/entitlements").header("Authorization", "Bearer " + token)).andReturn().getResponse().getContentAsString());
        assertEquals("STARTER", me.get("plan").get("code").asText());
        assertFalse(me.get("enforced").asBoolean());
        assertFalse(me.get("features").get("DELIVERIES").asBoolean());
        assertEquals(5, me.get("limits").get("users").get("limit").asInt());
        assertEquals(2, me.get("limits").get("users").get("used").asInt());
        assertTrue(me.get("limits").get("wa_business_initiated_per_day").get("limit").isNull(), "unlimited on a paid plan");
        JsonNode a = json.readTree(mvc.perform(get("/me/entitlements").header("Authorization", "Bearer " + fixture.token('A', Persona.AGENT_OWN_1)))
                .andReturn().getResponse().getContentAsString());
        assertEquals("LEGACY", a.get("plan").get("code").asText(), "fixture (existing) orgs are LEGACY");
    }

    @Test
    void thePlatformChangesPlansOverridesAndSubscriptionsWithAudit() throws Exception {
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        PlatformTestSupport platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        var finance = platform.user("FINANCE", true);
        String financeToken = platform.token(finance);
        String supportToken = platform.token(platform.user("SUPPORT", true));
        Map<String, Long> d = fixture.disposableOrg("ent-platform");
        long org = d.get("org");

        JsonNode list = json.readTree(send(get("/platform/plans"), supportToken, null).getResponse().getContentAsString());
        assertEquals(5, list.size());
        assertEquals(403, send(put("/platform/tenants/{id}/subscription", org), supportToken, "{\"planCode\":\"GROWTH\",\"reason\":\"support tries\"}").getResponse().getStatus());

        MvcResult changed = send(put("/platform/tenants/{id}/subscription", org), financeToken, "{\"planCode\":\"growth\",\"currency\":\"AED\",\"reason\":\"paid by bank transfer\"}");
        assertEquals(200, changed.getResponse().getStatus(), changed.getResponse().getContentAsString());
        assertEquals("GROWTH", json.readTree(changed.getResponse().getContentAsString()).get("planCode").asText());
        assertEquals(204, send(put("/platform/tenants/{id}/entitlement-overrides/{key}", org, "users"), financeToken,
                "{\"limit\":40,\"reason\":\"negotiated\"}").getResponse().getStatus());
        JsonNode tenant = json.readTree(send(get("/platform/tenants/{id}/entitlements", org), supportToken, null).getResponse().getContentAsString());
        assertEquals(40, tenant.get("limits").get("users").get("limit").asInt(), "the override applies at once");
        assertEquals(1, tenant.get("overrides").size());
        assertEquals(404, send(put("/platform/tenants/{id}/entitlement-overrides/{key}", org, "no_such_key"), financeToken, "{\"limit\":1,\"reason\":\"x y\"}")
                .getResponse().getStatus());
        assertEquals(204, send(delete("/platform/tenants/{id}/entitlement-overrides/{key}", org, "users"), financeToken, null).getResponse().getStatus());
        assertEquals(15, json.readTree(send(get("/platform/tenants/{id}/entitlements", org), supportToken, null).getResponse().getContentAsString())
                .get("limits").get("users").get("limit").asInt(), "back to GROWTH's 15");

        String draftPlanPrice = "{\"currency\":\"INR\",\"priceMonthly\":1599,\"priceYearly\":15990}";
        assertEquals(201, send(post("/platform/plans/{code}/prices", "STARTER"), financeToken, draftPlanPrice).getResponse().getStatus());
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE impersonated_by = ? AND entity_type IN ('subscription','entitlement-override') "
                + "AND organization_id = ?", Integer.class, finance.id(), org));
        jdbc.update("DELETE FROM plan_prices WHERE price_monthly = 1599.00");
    }
}
