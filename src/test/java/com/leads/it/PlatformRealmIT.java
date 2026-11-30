package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.it.fixture.Persona;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Step 6.6 (module 21 item 1): the platform realm. Separate login with TOTP and recovery codes, its own token, and no
 * crossing between the realms in either direction. Flag platform.realm OFF (default) = /platform/** is 404.
 */
class PlatformRealmIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired Clock clock;
    @Autowired FeatureFlags flags;

    private PlatformTestSupport platform;

    @BeforeEach
    void realmOn() {
        platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
    }

    @AfterEach
    void realmOff() {
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
    }

    private int status(MvcResult r) { return r.getResponse().getStatus(); }

    private String code(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()).path("code").asText(); }

    private MvcResult getWith(String path, String token) throws Exception {
        return mvc.perform(PlatformTestSupport.fromRandomIp(get(path)).header("Authorization", "Bearer " + token)).andReturn();
    }

    @Autowired com.leads.platform.PlatformAuthService authService;

    @Test
    void withMfaOffThePasswordAloneSignsIn() throws Exception {
        var u = platform.user("SUPPORT", false);
        authService.setMfaRequiredForTests(false);
        try {
            MvcResult r = platform.call(post("/platform/auth/login"), json.writeValueAsString(Map.of("email", u.email(), "password", PlatformTestSupport.PASSWORD)));
            assertEquals(200, status(r), r.getResponse().getContentAsString());
            JsonNode body = json.readTree(r.getResponse().getContentAsString());
            assertFalse(body.get("mfaRequired").asBoolean());
            assertTrue(body.get("challengeId").isNull());
            String token = body.get("session").get("accessToken").asText();
            assertEquals(200, status(getWith("/platform/me", token)));
            assertNull(jdbc.queryForObject("SELECT mfa_secret FROM platform_users WHERE id = ?", String.class, u.id()), "nothing is set up");
            MvcResult wrong = platform.call(post("/platform/auth/login"), json.writeValueAsString(Map.of("email", u.email(), "password", "wrong-wrong")));
            assertEquals(401, status(wrong));
        } finally {
            authService.setMfaRequiredForTests(true);
        }
    }

    @Test
    void flagOffMeansTheRealmDoesNotExist() throws Exception {
        var u = platform.user("PLATFORM_ADMIN", true);
        String token = platform.token(u);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
        MvcResult login = platform.call(post("/platform/auth/login"), json.writeValueAsString(Map.of("email", u.email(), "password", PlatformTestSupport.PASSWORD)));
        assertEquals(404, status(login));
        assertEquals("FEATURE_DISABLED", code(login));
        assertEquals(404, status(getWith("/platform/me", token)), "a token issued before stops working too");
    }

    @Test
    void firstLoginSetsUpMfaAndReturnsRecoveryCodesOnce() throws Exception {
        var u = platform.user("SUPPORT", false);
        JsonNode c = platform.loginStep1(u.email(), PlatformTestSupport.PASSWORD);
        assertTrue(c.get("mfaSetupRequired").asBoolean());
        String secret = c.get("mfaSecret").asText();
        assertTrue(c.get("otpauthUri").asText().startsWith("otpauth://totp/WiseNquire%20Platform:"));
        assertNull(jdbc.queryForObject("SELECT mfa_secret FROM platform_users WHERE id = ?", String.class, u.id()), "nothing stored before it is confirmed");

        assertEquals(401, status(platform.mfa(c.get("challengeId").asText(), "000000".equals(platform.codeAt(secret, 0)) ? "111111" : "000000", null)));
        MvcResult ok = platform.mfa(c.get("challengeId").asText(), platform.codeAt(secret, 0), null);
        assertEquals(200, status(ok), ok.getResponse().getContentAsString());
        JsonNode session = json.readTree(ok.getResponse().getContentAsString());
        assertEquals(10, session.get("recoveryCodes").size());
        String stored = jdbc.queryForObject("SELECT mfa_secret FROM platform_users WHERE id = ?", String.class, u.id());
        assertTrue(stored.startsWith("totp:v1:") && !stored.contains(secret), "the secret is stored encrypted");

        JsonNode me = json.readTree(getWith("/platform/me", session.get("accessToken").asText()).getResponse().getContentAsString());
        assertTrue(me.get("mfaEnabled").asBoolean());
        assertEquals(10, me.get("unusedRecoveryCodes").asInt());
        assertEquals("SUPPORT", me.get("roles").get(0).asText());

        // The challenge is used up; the next login no longer offers a secret.
        assertEquals(401, status(platform.mfa(c.get("challengeId").asText(), platform.codeAt(secret, 1), null)));
        JsonNode again = platform.loginStep1(u.email(), PlatformTestSupport.PASSWORD);
        assertFalse(again.get("mfaSetupRequired").asBoolean());
        assertTrue(again.path("mfaSecret").isNull() || again.path("mfaSecret").isMissingNode());
    }

    @Test
    void loginNeedsTheCodeAndACodeWorksOnce() throws Exception {
        var u = platform.user("PLATFORM_ADMIN", true);
        JsonNode c = platform.loginStep1(u.email(), PlatformTestSupport.PASSWORD);
        assertEquals(401, status(platform.mfa(c.get("challengeId").asText(), null, null)), "no code");
        String now = platform.codeAt(u.secret(), 0);
        assertEquals(200, status(platform.mfa(c.get("challengeId").asText(), now, null)));
        JsonNode c2 = platform.loginStep1(u.email(), PlatformTestSupport.PASSWORD);
        assertEquals(401, status(platform.mfa(c2.get("challengeId").asText(), now, null)), "the same code is refused the second time");
    }

    @Test
    void recoveryCodesAreSingleUse() throws Exception {
        var u = platform.user("PLATFORM_ADMIN", false);
        JsonNode c = platform.loginStep1(u.email(), PlatformTestSupport.PASSWORD);
        JsonNode session = json.readTree(platform.mfa(c.get("challengeId").asText(), platform.codeAt(c.get("mfaSecret").asText(), 0), null)
                .getResponse().getContentAsString());
        String recovery = session.get("recoveryCodes").get(3).asText();

        JsonNode c2 = platform.loginStep1(u.email(), PlatformTestSupport.PASSWORD);
        assertEquals(200, status(platform.mfa(c2.get("challengeId").asText(), null, recovery.toLowerCase())), "case and dash do not matter");
        JsonNode c3 = platform.loginStep1(u.email(), PlatformTestSupport.PASSWORD);
        assertEquals(401, status(platform.mfa(c3.get("challengeId").asText(), null, recovery)));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM platform_recovery_codes WHERE platform_user_id = ? AND used_at IS NOT NULL", Integer.class, u.id()));
    }

    @Test
    void fiveWrongCodesCloseTheChallenge() throws Exception {
        var u = platform.user("PLATFORM_ADMIN", true);
        JsonNode c = platform.loginStep1(u.email(), PlatformTestSupport.PASSWORD);
        String right = platform.codeAt(u.secret(), 0);
        String wrong = right.equals("123456") ? "654321" : "123456";
        for (int i = 0; i < 5; i++) assertEquals(401, status(platform.mfa(c.get("challengeId").asText(), wrong, null)));
        assertEquals(401, status(platform.mfa(c.get("challengeId").asText(), right, null)), "closed after 5 attempts");
    }

    @Test
    void wrongPasswordUnknownOrInactiveUserGetTheSameAnswer() throws Exception {
        var u = platform.user("PLATFORM_ADMIN", true);
        MvcResult wrong = platform.call(post("/platform/auth/login"), json.writeValueAsString(Map.of("email", u.email(), "password", "nope-nope-nope")));
        MvcResult unknown = platform.call(post("/platform/auth/login"), json.writeValueAsString(Map.of("email", "nobody@platform.it.test", "password", "x")));
        jdbc.update("UPDATE platform_users SET is_active = b'0' WHERE id = ?", u.id());
        MvcResult inactive = platform.call(post("/platform/auth/login"), json.writeValueAsString(Map.of("email", u.email(), "password", PlatformTestSupport.PASSWORD)));
        for (MvcResult r : new MvcResult[]{wrong, unknown, inactive}) {
            assertEquals(401, status(r));
            assertEquals("Email or password is incorrect.", json.readTree(r.getResponse().getContentAsString()).get("message").asText());
        }
    }

    @Test
    void theRealmsDoNotAcceptEachOthersTokens() throws Exception {
        var u = platform.user("PLATFORM_ADMIN", true);
        String platformToken = platform.token(u);
        String tenantToken = fixture.token('A', Persona.ORG_ADMIN);
        assertEquals(200, status(getWith("/platform/me", platformToken)));

        // A platform token on tenant endpoints: 401 (it is not a tenant login at all).
        assertEquals(401, status(getWith("/auth/profile", platformToken)));
        assertEquals(401, status(getWith("/tenant/organizations/" + fixture.org('A') + "/security-settings", platformToken)));
        assertEquals(401, status(getWith("/leads", platformToken)));

        // A tenant token (even an org admin's) on platform endpoints: 401.
        assertEquals(401, status(getWith("/platform/me", tenantToken)));
        assertEquals(401, status(getWith("/platform/impersonation", tenantToken)));
        MvcResult start = mvc.perform(PlatformTestSupport.fromRandomIp(post("/platform/tenants/{org}/impersonate", fixture.org('B')))
                .header("Authorization", "Bearer " + tenantToken).contentType("application/json").content("{\"reason\":\"trying to cross realms\"}")).andReturn();
        assertEquals(401, status(start));
    }

    @Test
    void logoutEndsThePlatformSessionAndRemovedRolesStopAtOnce() throws Exception {
        var u = platform.user("PLATFORM_ADMIN", true);
        String token = platform.token(u);
        jdbc.update("UPDATE platform_users SET roles = 'FINANCE' WHERE id = ?", u.id());
        MvcResult asFinance = mvc.perform(PlatformTestSupport.fromRandomIp(post("/platform/tenants/{org}/impersonate", fixture.org('A')))
                .header("Authorization", "Bearer " + token).contentType("application/json").content("{\"reason\":\"finance cannot do this\"}")).andReturn();
        assertEquals(403, status(asFinance), "roles are re-read on every request");
        assertEquals(204, status(mvc.perform(PlatformTestSupport.fromRandomIp(post("/platform/auth/logout")).header("Authorization", "Bearer " + token)).andReturn()));
        assertEquals(401, status(getWith("/platform/me", token)));
    }

    @Test
    void theMigrationCopiesSuperAdminsIntoThePlatformRealm() throws Exception {
        String email = "legacy-super-" + System.nanoTime() + "@platform.it.test";
        var roles = jdbc.queryForList("SELECT id FROM roles WHERE role_level = 'SUPER_ADMIN' ORDER BY id LIMIT 1", Long.class);
        if (roles.isEmpty()) jdbc.update("INSERT INTO roles (is_system_role, created_at, role_name, role_level) VALUES (b'1', NOW(6), 'IT legacy super', 'SUPER_ADMIN')");
        Long role = jdbc.queryForObject("SELECT id FROM roles WHERE role_level = 'SUPER_ADMIN' ORDER BY id LIMIT 1", Long.class);
        jdbc.update("INSERT INTO users (is_active, is_super_admin, is_trusted_user, created_at, role_id, first_name, last_name, email, password) "
                + "VALUES (b'1', b'1', b'1', NOW(6), ?, 'Legacy', 'Super', ?, ?)", role, email, encoder.encode("Legacy-Pass-1"));
        String sql = Files.readString(Path.of("src/main/resources/db/migration/V90__platform_users.sql"));
        String insert = sql.substring(sql.indexOf("INSERT INTO platform_users"));
        jdbc.update(insert.substring(0, insert.lastIndexOf(';')));
        jdbc.update(insert.substring(0, insert.lastIndexOf(';'))); // running it again copies nobody twice
        Map<String, Object> row = jdbc.queryForMap("SELECT roles, mfa_secret, full_name, migrated_user_id FROM platform_users WHERE email = ?", email);
        assertEquals("PLATFORM_ADMIN", row.get("roles"));
        assertNull(row.get("mfa_secret"), "MFA is set up at the first platform login");
        assertEquals("Legacy Super", row.get("full_name"));
        JsonNode c = platform.loginStep1(email, "Legacy-Pass-1");
        assertTrue(c.get("mfaSetupRequired").asBoolean(), "same password as before");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE email = ? AND is_super_admin = b'1'", Integer.class, email),
                "the tenant-realm row stays until Step 6.7");
    }
}
