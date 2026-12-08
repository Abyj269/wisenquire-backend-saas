package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.it.fixture.Persona;
import com.leads.platform.settings.PlatformSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Module 21 P3 (doc section 11): platform settings in the console, and the public sign-up status (11.2a). */
class PlatformSettingsIT extends AbstractIntegrationTest {

    private static final String IP_LIMIT = "signup.limit_per_ip_per_day";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired Clock clock;
    @Autowired FeatureFlags flags;
    @Autowired PlatformSettings settings;

    private PlatformTestSupport.PlatformUser admin;
    private String adminToken;
    private String supportToken;
    private String financeToken;

    @BeforeEach
    void setUp() throws Exception {
        PlatformTestSupport platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        admin = platform.user("PLATFORM_ADMIN", true);
        adminToken = platform.token(admin);
        supportToken = platform.token(platform.user("SUPPORT", true));
        financeToken = platform.token(platform.user("FINANCE", true));
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM platform_settings");
        settings.evict();
        flags.setDefault(FeatureFlag.PLATFORM_SETTINGS_DB, false);
        flags.setDefault(FeatureFlag.SIGNUP_PUBLIC, false);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
    }

    private MvcResult send(MockHttpServletRequestBuilder b, String token, String body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b).header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(body);
        return mvc.perform(b).andReturn();
    }

    private static int status(MvcResult r) { return r.getResponse().getStatus(); }

    private JsonNode body(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()); }

    private JsonNode setting(JsonNode overview, String key) {
        for (JsonNode s : overview.get("settings")) if (s.get("key").asText().equals(key)) return s;
        throw new AssertionError("no setting " + key);
    }

    @Test
    void consoleValueAppliesOnlyWhileTheFlagIsOnAndEveryChangeIsAudited() throws Exception {
        JsonNode before = body(send(get("/platform/settings"), supportToken, null));
        assertFalse(before.get("enabled").asBoolean());
        assertEquals(6, before.get("settings").size());
        JsonNode ip = setting(before, IP_LIMIT);
        assertEquals("SERVER", ip.get("source").asText());
        assertEquals(ip.get("serverValue").asText(), ip.get("effectiveValue").asText());

        assertEquals(204, status(send(put("/platform/settings/{key}", IP_LIMIT), adminToken, "{\"value\":7,\"reason\":\"pilot launch\"}")));
        ip = setting(body(send(get("/platform/settings"), adminToken, null)), IP_LIMIT);
        assertEquals("7", ip.get("consoleValue").asText());
        assertEquals("SERVER", ip.get("source").asText(), "flag off: the console value is stored but not used");
        assertEquals(admin.email(), ip.get("updatedBy").asText());
        assertEquals("pilot launch", ip.get("reason").asText());

        flags.setDefault(FeatureFlag.PLATFORM_SETTINGS_DB, true);
        ip = setting(body(send(get("/platform/settings"), adminToken, null)), IP_LIMIT);
        assertEquals("CONSOLE", ip.get("source").asText());
        assertEquals("7", ip.get("effectiveValue").asText());

        assertEquals(204, status(send(put("/platform/settings/{key}", "mail.product_name"), adminToken, "{\"value\":\"  Acme CRM \",\"reason\":\"rebrand\"}")));
        assertEquals("Acme CRM", setting(body(send(get("/platform/settings"), adminToken, null)), "mail.product_name").get("effectiveValue").asText());

        assertEquals(204, status(send(delete("/platform/settings/{key}", IP_LIMIT), adminToken, null)));
        ip = setting(body(send(get("/platform/settings"), adminToken, null)), IP_LIMIT);
        assertTrue(ip.get("consoleValue").isNull());
        assertEquals("SERVER", ip.get("source").asText());

        List<Map<String, Object>> audit = jdbc.queryForList("SELECT action, entity_id, after_json FROM audit_log WHERE entity_type = 'platform-setting' "
                + "AND impersonated_by = ? ORDER BY id", admin.id());
        assertEquals(3, audit.size(), audit.toString());
        assertTrue(((String) audit.get(0).get("after_json")).contains("\"newValue\":\"7\""), audit.toString());
        assertTrue(((String) audit.get(2).get("after_json")).contains("\"oldValue\":\"7\""), audit.toString());
    }

    @Test
    void onlyAPlatformAdminChangesSettingsAndTenantTokensAreRefused() throws Exception {
        String change = "{\"value\":7,\"reason\":\"pilot launch\"}";
        assertEquals(403, status(send(put("/platform/settings/{key}", IP_LIMIT), supportToken, change)));
        assertEquals(403, status(send(delete("/platform/settings/{key}", IP_LIMIT), supportToken, null)));
        assertEquals(403, status(send(get("/platform/settings"), financeToken, null)));
        String tenant = fixture.token('A', Persona.ORG_ADMIN);
        assertEquals(401, status(send(get("/platform/settings"), tenant, null)));
        assertEquals(401, status(send(put("/platform/settings/{key}", IP_LIMIT), tenant, change)));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM platform_settings", Integer.class));
    }

    @Test
    void invalidValuesUnknownKeysAndAnUncheckableCaptchaAreRefused() throws Exception {
        MvcResult outOfRange = send(put("/platform/settings/{key}", IP_LIMIT), adminToken, "{\"value\":0,\"reason\":\"pilot launch\"}");
        assertEquals(400, status(outOfRange));
        JsonNode err = body(outOfRange);
        assertEquals("VALIDATION_FAILED", err.get("code").asText());
        assertEquals("value", err.get("details").get("fields").get(0).get("field").asText());
        assertEquals(400, status(send(put("/platform/settings/{key}", IP_LIMIT), adminToken, "{\"value\":5,\"reason\":\"x\"}")), "reason too short");
        assertEquals(400, status(send(put("/platform/settings/{key}", "signup.mx_check"), adminToken, "{\"value\":\"maybe\",\"reason\":\"testing\"}")));
        assertEquals(400, status(send(put("/platform/settings/{key}", "mail.product_name"), adminToken, "{\"value\":\"<b>X</b>\",\"reason\":\"testing\"}")));
        assertEquals(404, status(send(put("/platform/settings/{key}", "app.captcha.mode"), adminToken, "{\"value\":\"disabled\",\"reason\":\"testing\"}")));
        assertEquals(404, status(send(delete("/platform/settings/{key}", "jwt.secret"), adminToken, null)));
        // The IT profile runs with app.captcha.mode=disabled, so this server cannot check a captcha.
        MvcResult captcha = send(put("/platform/settings/{key}", "captcha.password_reset"), adminToken, "{\"value\":true,\"reason\":\"bots\"}");
        assertEquals(409, status(captcha));
        assertEquals("CONFLICT", body(captcha).get("code").asText());
        assertEquals(204, status(send(put("/platform/settings/{key}", "captcha.password_reset"), adminToken, "{\"value\":false,\"reason\":\"no bots\"}")));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM platform_settings", Integer.class));
    }

    private MvcResult signup(String ip, String email) throws Exception {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("orgName", "Acme Traders");
        r.put("fullName", "Asha Rao");
        r.put("email", email);
        r.put("password", "Signup-Pass-123");
        r.put("phone", "+91 98765 43210");
        r.put("country", "IN");
        r.put("stateCode", "27");
        r.put("gstin", "27AAPFU0939F1ZV");
        r.put("timezone", "Asia/Kolkata");
        r.put("acceptedDocs", List.of(Map.of("type", "TERMS", "version", "draft-1"), Map.of("type", "PRIVACY", "version", "draft-1")));
        r.put("captchaToken", "it-token");
        return mvc.perform(post("/public/signup").with(q -> { q.setRemoteAddr(ip); return q; }).contentType("application/json")
                .content(json.writeValueAsString(r))).andReturn();
    }

    @Test
    void aSignupLimitSetInTheConsoleTakesEffectWithoutARestart() throws Exception {
        flags.setDefault(FeatureFlag.SIGNUP_PUBLIC, true);
        String ip = "198.19." + (System.nanoTime() % 250) + "." + (10 + System.nanoTime() % 200);
        long n = System.nanoTime();
        assertEquals(202, status(signup(ip, "a@ps" + n + ".settings-it.test")));
        assertEquals(202, status(signup(ip, "b@ps" + n + "b.settings-it.test")), "the server limit (3 per IP) allows a second one");

        assertEquals(204, status(send(put("/platform/settings/{key}", IP_LIMIT), adminToken, "{\"value\":2,\"reason\":\"abuse wave\"}")));
        assertEquals(202, status(signup(ip, "c@ps" + n + "c.settings-it.test")), "flag off: still the server limit");

        flags.setDefault(FeatureFlag.PLATFORM_SETTINGS_DB, true);
        MvcResult refused = signup(ip, "d@ps" + n + "d.settings-it.test");
        assertEquals(429, status(refused), refused.getResponse().getContentAsString());
        assertEquals("RATE_LIMITED", body(refused).get("code").asText());

        assertEquals(204, status(send(put("/platform/settings/{key}", IP_LIMIT), adminToken, "{\"value\":100,\"reason\":\"wave over\"}")));
        assertEquals(202, status(signup(ip, "e@ps" + n + "e.settings-it.test")), "a raised limit applies at once on this instance");
    }

    @Test
    void signupStatusFollowsTheSignupPublicFlagWithoutSignIn() throws Exception {
        flags.setDefault(FeatureFlag.SIGNUP_PUBLIC, false);
        MvcResult closed = mvc.perform(get("/public/signup/status")).andReturn();
        assertEquals(200, status(closed));
        assertFalse(body(closed).get("open").asBoolean());
        flags.setDefault(FeatureFlag.SIGNUP_PUBLIC, true);
        assertTrue(body(mvc.perform(get("/public/signup/status")).andReturn()).get("open").asBoolean());
    }
}
