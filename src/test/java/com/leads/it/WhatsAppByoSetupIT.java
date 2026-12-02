package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.leads.config.JwtTokenProvider;
import com.leads.exception.WhatsAppApiException;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.User;
import com.leads.model.entity.WhatsAppConfiguration;
import com.leads.whatsapp.MetaErrors;
import com.leads.whatsapp.WhatsAppTokenHealthJob;
import com.leads.whatsapp.WhatsAppTokenStatusStore;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Step 7.4 (module 11 P3): BYO hardening and guided setup. Meta is the mocked Graph client ({@code graphApi});
 * disposable orgs only.
 */
class WhatsAppByoSetupIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired EntityManager em;
    @Autowired WhatsAppTokenHealthJob healthJob;
    @Autowired WhatsAppTokenStatusStore store;

    // ------------------------------------------------------------------------------------------------ helpers

    /** A disposable org whose admin may edit the WhatsApp setup (the fixture's admin role only views and adds). */
    private Map<String, Long> org(String label) {
        Map<String, Long> d = fixture.disposableOrg(label);
        Long role = jdbc.queryForObject("SELECT role_id FROM users WHERE id = ?", Long.class, d.get("admin"));
        jdbc.update("INSERT INTO role_permissions (role_id, module_name, can_view, can_add, can_edit, can_delete, can_approve, can_assign, can_export, can_print) "
                + "VALUES (?, 'COMPANY_BRANCH_SETTINGS', b'1', b'1', b'1', b'1', b'0', b'0', b'0', b'0')", role);
        jdbc.update("UPDATE organizations SET owner_user_id = ? WHERE id = ?", d.get("admin"), d.get("org"));
        return d;
    }

    private String tokenOf(long userId) {
        return fixture.inTx(() -> jwt.generateToken(em.find(User.class, userId)));
    }

    private MvcResult save(String token, String body) throws Exception {
        return mvc.perform(post("/whatsapp/configs").header("Authorization", "Bearer " + token).contentType("application/json").content(body)).andReturn();
    }

    private String body(Map<String, Long> d, String pnid, String extra) {
        return "{\"branchId\":" + d.get("branch") + ",\"phoneNumberId\":\"" + pnid + "\",\"wabaId\":\"waba-it\",\"accessToken\":\"EAAG-it-token\""
                + (extra.isEmpty() ? "" : "," + extra) + "}";
    }

    private JsonNode read(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()); }

    private static String pnid() { return "pn-byo-" + System.nanoTime(); }

    private int tokenEmails(long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM email_outbox o JOIN users u ON u.email = o.to_address WHERE u.id = ? AND o.template = 'WHATSAPP_TOKEN_PROBLEM'",
                Integer.class, userId);
    }

    private String status(long configId) {
        return jdbc.queryForObject("SELECT token_status FROM whatsapp_configurations WHERE id = ?", String.class, configId);
    }

    private static WhatsAppApiException meta(int code) {
        return new WhatsAppApiException(MetaErrors.describe(code, "it"), null, code, null);
    }

    // ------------------------------------------------------------------------------------------------ setup info

    @Test
    void setupInfoGivesTheCallbackUrlTheNumbersOwnVerifyTokenAndTheFieldsToSubscribe() throws Exception {
        Map<String, Long> d = org("byo-setup");
        JsonNode s = read(mvc.perform(get("/whatsapp/configs/{id}/setup", d.get("config")).header("Authorization", "Bearer " + tokenOf(d.get("admin")))).andReturn());
        assertTrue(s.get("callbackUrl").asText().endsWith("/api/v1/whatsapp/webhook"), s.toString());
        assertEquals(jdbc.queryForObject("SELECT verify_token FROM whatsapp_configurations WHERE id = ?", String.class, d.get("config")), s.get("verifyToken").asText());
        assertEquals("[\"messages\",\"message_template_status_update\",\"message_template_quality_update\",\"template_category_update\"]", s.get("webhookFields").toString());
        assertEquals("[\"business_management\",\"whatsapp_business_management\",\"whatsapp_business_messaging\"]", s.get("tokenPermissions").toString());
        assertEquals("UNKNOWN", s.get("tokenStatus").asText());
        assertFalse(s.get("guidedSetup").asBoolean());
        assertFalse(s.toString().contains("it-dsp-secret-token"), "never the access token");

        Map<String, Long> other = org("byo-setup-other");
        assertEquals(403, mvc.perform(get("/whatsapp/configs/{id}/setup", other.get("config")).header("Authorization", "Bearer " + tokenOf(d.get("admin"))))
                .andReturn().getResponse().getStatus(), "another org's number");
    }

    // ------------------------------------------------------------------------------------------------ save rules

    @Test
    void flagOffKeepsTheTypedVerifyTokenButItMustBeUniqueAndTheAppSecretIsRequired() throws Exception {
        Map<String, Long> d = org("byo-off");
        String admin = tokenOf(d.get("admin"));
        reset(graphApi);
        String typed = "typed-" + System.nanoTime();
        MvcResult first = save(admin, body(d, pnid(), "\"appSecret\":\"s1\",\"verifyToken\":\"" + typed + "\""));
        assertEquals(200, first.getResponse().getStatus(), first.getResponse().getContentAsString());
        assertEquals(typed, read(first).get("verifyToken").asText(), "flag off: the typed token is kept");

        MvcResult dup = save(admin, body(d, pnid(), "\"appSecret\":\"s2\",\"verifyToken\":\"" + typed + "\""));
        assertEquals(409, dup.getResponse().getStatus());
        assertEquals("CONFLICT", read(dup).get("code").asText());

        MvcResult noSecret = save(admin, body(d, pnid(), "\"verifyToken\":\"other-" + System.nanoTime() + "\""));
        assertEquals(400, noSecret.getResponse().getStatus());
        assertEquals("VALIDATION_FAILED", read(noSecret).get("code").asText());

        MvcResult generated = save(admin, body(d, pnid(), "\"appSecret\":\"s3\""));
        assertEquals(200, generated.getResponse().getStatus(), generated.getResponse().getContentAsString());
        assertTrue(read(generated).get("verifyToken").asText().startsWith("wnq_"), "an empty verify token is generated");
        verify(graphApi, never()).getPhoneNumberInfo(any());
    }

    @Test
    void flagOnGeneratesTheVerifyTokenAndChecksTheNumberWithMetaOutsideAnyTransaction() throws Exception {
        Map<String, Long> d = org("byo-on");
        flags.setOverride(FeatureFlag.WA_BYO_SETUP, d.get("org"), true, "it", "guided setup");
        String admin = tokenOf(d.get("admin"));
        AtomicReference<Boolean> txDuringCall = new AtomicReference<>();
        reset(graphApi);
        when(graphApi.getPhoneNumberInfo(any())).thenAnswer(inv -> {
            txDuringCall.set(TransactionSynchronizationManager.isActualTransactionActive());
            return JsonNodeFactory.instance.objectNode().put("display_phone_number", "+971 50 123 4567").put("verified_name", "IT Co");
        });

        MvcResult r = save(admin, body(d, pnid(), "\"appSecret\":\"s1\",\"verifyToken\":\"browser-chosen\",\"displayPhoneNumber\":\"typed\""));
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        JsonNode saved = read(r);
        assertTrue(saved.get("verifyToken").asText().startsWith("wnq_"), "the browser's token is ignored");
        assertEquals("+971 50 123 4567", saved.get("displayPhoneNumber").asText(), "from Meta");
        assertEquals("OK", saved.get("tokenStatus").asText());
        assertEquals(Boolean.FALSE, txDuringCall.get(), "no transaction during the Meta call (hard rule 2)");
        assertTrue(read(mvc.perform(get("/whatsapp/configs/{id}/setup", saved.get("id").asLong()).header("Authorization", "Bearer " + admin)).andReturn())
                .get("guidedSetup").asBoolean());

        long before = jdbc.queryForObject("SELECT COUNT(*) FROM whatsapp_configurations WHERE company_id = ?", Long.class, d.get("company"));
        when(graphApi.getPhoneNumberInfo(any())).thenThrow(meta(MetaErrors.TOKEN_EXPIRED));
        MvcResult bad = save(admin, body(d, pnid(), "\"appSecret\":\"s2\""));
        assertEquals(502, bad.getResponse().getStatus());
        JsonNode err = read(bad);
        assertEquals("UPSTREAM_ERROR", err.get("code").asText());
        assertEquals(190, err.get("details").get("metaCode").asInt());
        assertTrue(err.get("message").asText().contains("permanent system-user token"), err.toString());
        assertEquals(before, jdbc.queryForObject("SELECT COUNT(*) FROM whatsapp_configurations WHERE company_id = ?", Long.class, d.get("company")), "nothing saved");
        reset(graphApi);
    }

    @Test
    void theBuiltInDefaultVerifyTokenIsRefusedOnceGuidedSetupIsOn() throws Exception {
        Map<String, Long> d = org("byo-default-token");
        String own = jdbc.queryForObject("SELECT verify_token FROM whatsapp_configurations WHERE id = ?", String.class, d.get("config"));
        String builtIn = "LEAD_SYSTEM_SECURE_VERIFY_TOKEN_2026";
        assertEquals(200, verifyGet(builtIn), "flag off: accepted as before");
        flags.setDefault(FeatureFlag.WA_BYO_SETUP, true);
        try {
            assertEquals(403, verifyGet(builtIn));
            assertEquals(200, verifyGet(own), "a number's own token still works");
        } finally {
            flags.setDefault(FeatureFlag.WA_BYO_SETUP, false);
        }
    }

    private int verifyGet(String token) throws Exception {
        return mvc.perform(get("/whatsapp/webhook").param("hub.mode", "subscribe").param("hub.verify_token", token).param("hub.challenge", "42"))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void switchingAnInactiveNumberBackOnCountsAgainstTheTrialLimit() throws Exception {
        Map<String, Long> d = org("byo-reactivate");
        jdbc.update("UPDATE organizations SET status = 'TRIAL', trial_ends_at = NOW(6) + INTERVAL 10 DAY WHERE id = ?", d.get("org"));
        flags.setOverride(FeatureFlag.ENTITLEMENTS_TRIAL_LIMITS, d.get("org"), true, "it", "trial");
        String pn = pnid();
        jdbc.update("INSERT INTO whatsapp_configurations (is_active, branch_id, company_id, created_at, phone_number_id, verify_token, waba_id, access_token) "
                + "VALUES (b'0', ?, ?, NOW(6), ?, ?, 'waba-it', 'enc:not-used')", d.get("branch"), d.get("company"), pn, "vt-" + pn);
        long inactive = jdbc.queryForObject("SELECT id FROM whatsapp_configurations WHERE phone_number_id = ?", Long.class, pn);
        MvcResult r = save(tokenOf(d.get("admin")), "{\"id\":" + inactive + ",\"branchId\":" + d.get("branch") + ",\"phoneNumberId\":\"" + pn
                + "\",\"wabaId\":\"waba-it\",\"accessToken\":\"EAAG-new\",\"appSecret\":\"s\",\"isActive\":true}");
        assertEquals(409, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        assertEquals("ENTITLEMENT_LIMIT", read(r).get("code").asText(), "the trial's one number is already active");
    }

    // ------------------------------------------------------------------------------------------------ token health

    @Test
    void anExpiredTokenIsDetectedAlertedOncePerDayAndClearedByALaterSuccess() {
        Map<String, Long> d = org("byo-health");
        long config = d.get("config");
        flags.setOverride(FeatureFlag.WA_TOKEN_HEALTH, d.get("org"), true, "it", "token health");
        reset(graphApi);
        when(graphApi.getPhoneNumberInfo(argThat(c -> c != null && config == c.getId()))).thenThrow(meta(MetaErrors.TOKEN_EXPIRED));

        WhatsAppTokenHealthJob.Result r = healthJob.runOnce();
        assertTrue(r.checked() >= 1 && r.expired() >= 1, r.toString());
        assertEquals("UNKNOWN", status(fixture.config(com.leads.it.fixture.Slot.A1a)), "orgs without the flag are not checked");
        assertEquals("EXPIRED", status(config));
        assertEquals(190, jdbc.queryForObject("SELECT token_meta_code FROM whatsapp_configurations WHERE id = ?", Integer.class, config));
        assertEquals(1, tokenEmails(d.get("admin")));

        healthJob.runOnce();
        assertEquals(1, tokenEmails(d.get("admin")), "at most one alert per day");
        jdbc.update("UPDATE whatsapp_configurations SET token_alerted_at = NOW(6) - INTERVAL 2 DAY WHERE id = ?", config);
        healthJob.runOnce();
        assertEquals(2, tokenEmails(d.get("admin")), "the next day it alerts again");

        reset(graphApi);
        when(graphApi.getPhoneNumberInfo(any())).thenReturn(JsonNodeFactory.instance.objectNode());
        healthJob.runOnce();
        assertEquals("OK", status(config));
        assertNull(jdbc.queryForObject("SELECT token_meta_code FROM whatsapp_configurations WHERE id = ?", Integer.class, config));
        assertEquals(2, tokenEmails(d.get("admin")), "no alert for OK");
    }

    @Test
    void aTokenThatExpiresWithinSevenDaysIsExpiringAndARemovedPermissionIsRevoked() {
        Map<String, Long> d = org("byo-expiring");
        long config = d.get("config");
        flags.setOverride(FeatureFlag.WA_TOKEN_HEALTH, d.get("org"), true, "it", "token health");
        fixture.inTx(() -> {
            WhatsAppConfiguration c = em.find(WhatsAppConfiguration.class, config);
            c.setAppId("app-it");
            c.setAppSecret("secret-it");
            return null;
        });
        reset(graphApi);
        when(graphApi.getPhoneNumberInfo(any())).thenReturn(JsonNodeFactory.instance.objectNode());
        when(graphApi.tokenExpiry(any())).thenReturn(Optional.of(Instant.now().plus(3, ChronoUnit.DAYS)));
        healthJob.runOnce();
        assertEquals("EXPIRING", status(config));
        assertNotNull(jdbc.queryForObject("SELECT token_expires_at FROM whatsapp_configurations WHERE id = ?", java.sql.Timestamp.class, config));
        assertEquals(0, tokenEmails(d.get("admin")), "expiring is shown, not emailed");

        when(graphApi.tokenExpiry(any())).thenReturn(Optional.empty());
        healthJob.runOnce();
        assertEquals("OK", status(config), "a token that never expires");

        when(graphApi.getPhoneNumberInfo(any())).thenThrow(meta(MetaErrors.ACCESS_DENIED));
        healthJob.runOnce();
        assertEquals("REVOKED", status(config));
        assertEquals(1, tokenEmails(d.get("admin")));
        reset(graphApi);
    }

    @Test
    void aFailedSendUpdatesTheStatusOnlyWhenTokenHealthIsOn() {
        Map<String, Long> off = org("byo-send-off");
        WhatsAppConfiguration offConfig = fixture.inTx(() -> em.find(WhatsAppConfiguration.class, off.get("config")));
        store.onMetaError(offConfig, meta(MetaErrors.TOKEN_EXPIRED));
        assertEquals("UNKNOWN", status(off.get("config")), "flag off: nothing changes");

        Map<String, Long> on = org("byo-send-on");
        flags.setOverride(FeatureFlag.WA_TOKEN_HEALTH, on.get("org"), true, "it", "token health");
        WhatsAppConfiguration onConfig = fixture.inTx(() -> em.find(WhatsAppConfiguration.class, on.get("config")));
        store.onMetaError(onConfig, meta(MetaErrors.INVALID_PARAMETER));
        assertEquals("UNKNOWN", status(on.get("config")), "an error about a value says nothing about the token");
        store.onMetaError(onConfig, meta(MetaErrors.TOKEN_EXPIRED));
        assertEquals("EXPIRED", status(on.get("config")));
        assertEquals(1, tokenEmails(on.get("admin")));
    }

    @Test
    void aSuccessfulTestConnectionClearsAFailedStatus() throws Exception {
        Map<String, Long> d = org("byo-test");
        flags.setOverride(FeatureFlag.WA_TOKEN_HEALTH, d.get("org"), true, "it", "token health");
        store.record(d.get("config"), MetaErrors.TokenStatus.EXPIRED, 190, null);
        reset(graphApi);
        when(graphApi.getPhoneNumberInfo(any())).thenReturn(JsonNodeFactory.instance.objectNode().put("verified_name", "IT"));
        MvcResult r = mvc.perform(post("/whatsapp/configs/{id}/test", d.get("config")).header("Authorization", "Bearer " + tokenOf(d.get("admin")))).andReturn();
        assertTrue(read(r).get("success").asBoolean(), r.getResponse().getContentAsString());
        assertEquals("OK", status(d.get("config")));
        reset(graphApi);
    }
}
