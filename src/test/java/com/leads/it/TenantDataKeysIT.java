package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.crypto.TenantCipher;
import com.leads.crypto.TenantKeyReencryptJob;
import com.leads.crypto.TenantKeyRing;
import com.leads.crypto.TenantSecrets;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.AdAccountConnection;
import com.leads.model.entity.AiProviderConfig;
import com.leads.model.entity.Branch;
import com.leads.model.entity.Company;
import com.leads.model.entity.User;
import com.leads.model.entity.WhatsAppConfiguration;
import com.leads.model.enums.AdProvider;
import com.leads.model.enums.AiProviderType;
import com.leads.tenant.data.TenantPurge;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Step 7.3b (module 11 P2): per-organization data keys for the WhatsApp, AI and Ads credentials, behind
 * {@code crypto.tenant_keys}. Disposable orgs only.
 */
class TenantDataKeysIT extends AbstractIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager em;
    @Autowired FeatureFlags flags;
    @Autowired TenantKeyRing ring;
    @Autowired TenantKeyReencryptJob job;
    @Autowired TenantPurge purge;
    @Autowired MockMvc mvc;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired Clock clock;
    @Autowired JwtTokenProvider jwt;
    @Value("${crypto.tenant-kek-previous}") String previousKek;

    private String adminToken;
    private String supportToken;

    @BeforeEach
    void platformOn() throws Exception {
        PlatformTestSupport platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        adminToken = platform.token(platform.user("PLATFORM_ADMIN", true));
        supportToken = platform.token(platform.user("SUPPORT", true));
    }

    @AfterEach
    void platformOff() { flags.setDefault(FeatureFlag.PLATFORM_REALM, false); }

    // ------------------------------------------------------------------------------------------------ helpers

    private Map<String, Long> org(String label, boolean tenantKeys) {
        Map<String, Long> d = fixture.disposableOrg(label);
        if (tenantKeys) flags.setOverride(FeatureFlag.CRYPTO_TENANT_KEYS, d.get("org"), true, "it", "tenant keys");
        return d;
    }

    private void setWhatsAppToken(long configId, String token, String secret) {
        fixture.inTx(() -> {
            WhatsAppConfiguration c = em.find(WhatsAppConfiguration.class, configId);
            c.setAccessToken(token);
            c.setAppSecret(secret);
            return null;
        });
    }

    private long newAiConfig(Map<String, Long> d, String apiKey) {
        return fixture.inTx(() -> {
            AiProviderConfig a = new AiProviderConfig();
            a.setCompany(em.getReference(Company.class, d.get("company")));
            a.setBranch(em.getReference(Branch.class, d.get("branch")));
            a.setProvider(AiProviderType.OPENAI);
            a.setModelName("gpt-it");
            a.setApiKey(apiKey);
            em.persist(a);
            em.flush();
            return a.getId();
        });
    }

    private long newAdConnection(Map<String, Long> d, String token, String refresh) {
        return fixture.inTx(() -> {
            AdAccountConnection a = new AdAccountConnection();
            a.setCompany(em.getReference(Company.class, d.get("company")));
            a.setBranch(em.getReference(Branch.class, d.get("branch")));
            a.setProvider(AdProvider.META);
            a.setExternalAccountId("act_" + System.nanoTime());
            a.setAccessToken(token);
            a.setGoogleRefreshToken(refresh);
            em.persist(a);
            em.flush();
            return a.getId();
        });
    }

    private String raw(String table, String column, long id) {
        return jdbc.queryForObject("SELECT " + column + " FROM " + table + " WHERE id = ?", String.class, id);
    }

    private <T> T read(Class<T> type, long id) {
        return fixture.inTx(() -> em.find(type, id));
    }

    private int keyRows(long org) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM tenant_data_keys WHERE organization_id = ?", Integer.class, org);
    }

    private MvcResult send(MockHttpServletRequestBuilder b, String token, String body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b).header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(body);
        return mvc.perform(b).andReturn();
    }

    private JsonNode body(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()); }

    // ------------------------------------------------------------------------------------------------ tests

    @Test
    void flagOffWritesTheOldFormatsAsBefore() {
        Map<String, Long> d = org("keys-off", false);
        setWhatsAppToken(d.get("config"), "EAAG-off-" + System.nanoTime(), "secret-off");
        long ai = newAiConfig(d, "sk-off");
        long ad = newAdConnection(d, "meta-off", null);

        assertTrue(raw("whatsapp_configurations", "access_token", d.get("config")).startsWith("wa:v1:"));
        assertTrue(raw("ai_provider_configs", "api_key", ai).startsWith("ai:v1:"));
        assertFalse(TenantCipher.isV2(raw("ad_account_connections", "access_token", ad)));
        assertEquals("sk-off", read(AiProviderConfig.class, ai).getApiKey());
        assertEquals("meta-off", read(AdAccountConnection.class, ad).getAccessToken());
        assertEquals(0, keyRows(d.get("org")), "no data key is created while the flag is off");
    }

    @Test
    void flagOnEncryptsAllThreeWithTheOrgsOwnKeyAndReadsThemBack() {
        Map<String, Long> d = org("keys-on", true);
        long org = d.get("org");
        String token = "EAAG-on-" + System.nanoTime();
        setWhatsAppToken(d.get("config"), token, "secret-on");
        long ai = newAiConfig(d, "sk-on");
        long ad = newAdConnection(d, "meta-on", "google-refresh-on");

        String prefix = "v2:" + org + ":1:";
        assertTrue(raw("whatsapp_configurations", "access_token", d.get("config")).startsWith(prefix));
        assertTrue(raw("whatsapp_configurations", "app_secret", d.get("config")).startsWith(prefix));
        assertTrue(raw("ai_provider_configs", "api_key", ai).startsWith(prefix));
        assertTrue(raw("ad_account_connections", "access_token", ad).startsWith(prefix));
        assertTrue(raw("ad_account_connections", "google_refresh_token", ad).startsWith(prefix));
        assertEquals(1, keyRows(org), "one data key, created on first use");

        assertEquals(token, read(WhatsAppConfiguration.class, d.get("config")).getAccessToken());
        assertEquals("secret-on", read(WhatsAppConfiguration.class, d.get("config")).getAppSecret());
        assertEquals("sk-on", read(AiProviderConfig.class, ai).getApiKey());
        assertEquals("google-refresh-on", read(AdAccountConnection.class, ad).getGoogleRefreshToken());

        // The entity and Hibernate's snapshot keep the plaintext: loading and flushing without a change writes nothing.
        String before = raw("ai_provider_configs", "api_key", ai);
        Long version = jdbc.queryForObject("SELECT version FROM ai_provider_configs WHERE id = ?", Long.class, ai);
        fixture.inTx(() -> {
            AiProviderConfig a = em.find(AiProviderConfig.class, ai);
            assertEquals("sk-on", a.getApiKey());
            em.flush();
            return null;
        });
        assertEquals(version, jdbc.queryForObject("SELECT version FROM ai_provider_configs WHERE id = ?", Long.class, ai), "no extra UPDATE");
        assertEquals(before, raw("ai_provider_configs", "api_key", ai));
        assertNull(TenantSecrets.writingFor(), "the owner is cleared after each write");
    }

    @Test
    void eachOrgHasItsOwnKeyAndAValueCannotBeMovedToAnotherOrg() {
        Map<String, Long> a = org("keys-a", true);
        Map<String, Long> b = org("keys-b", true);
        setWhatsAppToken(a.get("config"), "same-token", null);
        setWhatsAppToken(b.get("config"), "same-token", null);
        assertNotEquals(Base64.getEncoder().encodeToString(ring.current(a.get("org")).key().getEncoded()),
                Base64.getEncoder().encodeToString(ring.current(b.get("org")).key().getEncoded()));

        String aValue = raw("whatsapp_configurations", "access_token", a.get("config"));
        String moved = aValue.replaceFirst("^v2:" + a.get("org") + ":", "v2:" + b.get("org") + ":");
        assertThrows(IllegalStateException.class, () -> TenantSecrets.open(moved), "an edited org prefix does not decrypt");
        assertEquals("same-token", TenantSecrets.open(aValue));
    }

    @Test
    void theJobMovesOnlyFlaggedOrgsAndMovesThemBackWhenTheFlagIsTurnedOff() {
        Map<String, Long> on = org("keys-job-on", false);
        Map<String, Long> off = org("keys-job-off", false);
        setWhatsAppToken(on.get("config"), "tok-job-on", "sec-job-on");
        setWhatsAppToken(off.get("config"), "tok-job-off", null);
        long ai = newAiConfig(on, "sk-job");
        long ad = newAdConnection(on, "meta-job", null);
        String offBefore = raw("whatsapp_configurations", "access_token", off.get("config"));

        flags.setOverride(FeatureFlag.CRYPTO_TENANT_KEYS, on.get("org"), true, "it", "job");
        TenantKeyReencryptJob.Result r = job.runOnce();
        assertTrue(r.moved() >= 4, "WhatsApp token and secret, AI key, Ads token: " + r);
        String prefix = "v2:" + on.get("org") + ":1:";
        assertTrue(raw("whatsapp_configurations", "access_token", on.get("config")).startsWith(prefix));
        assertTrue(raw("whatsapp_configurations", "app_secret", on.get("config")).startsWith(prefix));
        assertTrue(raw("ai_provider_configs", "api_key", ai).startsWith(prefix));
        assertTrue(raw("ad_account_connections", "access_token", ad).startsWith(prefix));
        assertEquals(offBefore, raw("whatsapp_configurations", "access_token", off.get("config")), "other orgs are left alone");
        assertEquals("tok-job-on", read(WhatsAppConfiguration.class, on.get("config")).getAccessToken());

        String v2 = raw("ai_provider_configs", "api_key", ai);
        job.runOnce();
        assertEquals(v2, raw("ai_provider_configs", "api_key", ai), "a value already on the current key is not rewritten");

        flags.setOverride(FeatureFlag.CRYPTO_TENANT_KEYS, on.get("org"), false, "it", "rollback");
        job.runOnce();
        assertTrue(raw("whatsapp_configurations", "access_token", on.get("config")).startsWith("wa:v1:"));
        assertTrue(raw("ai_provider_configs", "api_key", ai).startsWith("ai:v1:"));
        assertFalse(TenantCipher.isV2(raw("ad_account_connections", "access_token", ad)));
        assertEquals("tok-job-on", read(WhatsAppConfiguration.class, on.get("config")).getAccessToken());
        assertEquals("sk-job", read(AiProviderConfig.class, ai).getApiKey());
        assertEquals("meta-job", read(AdAccountConnection.class, ad).getAccessToken());
    }

    @Test
    void rotationMovesValuesToTheNewKeyAndRetiresTheOldOne() throws Exception {
        Map<String, Long> d = org("keys-rotate", true);
        long org = d.get("org");
        setWhatsAppToken(d.get("config"), "tok-rotate", "sec-rotate");

        JsonNode status = body(send(get("/platform/tenants/{id}/data-keys", org), supportToken, null));
        assertTrue(status.get("flagOn").asBoolean());
        assertTrue(status.get("masterKeyConfigured").asBoolean());
        assertEquals(1, status.get("currentVersion").asInt());
        assertEquals(0, status.get("credentials").get("pending").asLong());
        assertFalse(status.toString().contains("wrapped"), "never returns key material");

        assertEquals(403, send(post("/platform/tenants/{id}/data-keys/rotate", org), supportToken, "{\"reason\":\"routine rotation\"}").getResponse().getStatus());
        assertEquals(400, send(post("/platform/tenants/{id}/data-keys/rotate", org), adminToken, "{\"reason\":\"x\"}").getResponse().getStatus());
        assertEquals(404, send(post("/platform/tenants/{id}/data-keys/rotate", 999_999_999L), adminToken, "{\"reason\":\"routine rotation\"}").getResponse().getStatus());
        Map<String, Long> flagOff = org("keys-rotate-off", false);
        assertEquals(409, send(post("/platform/tenants/{id}/data-keys/rotate", flagOff.get("org")), adminToken, "{\"reason\":\"routine rotation\"}").getResponse().getStatus());

        MvcResult rotated = send(post("/platform/tenants/{id}/data-keys/rotate", org), adminToken, "{\"reason\":\"routine rotation\"}");
        assertEquals(200, rotated.getResponse().getStatus(), rotated.getResponse().getContentAsString());
        assertEquals(2, body(rotated).get("currentVersion").asInt());
        assertEquals(2, body(rotated).get("credentials").get("pending").asLong(), "token and secret still on key 1");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE organization_id = ? AND action = 'POST /platform/tenants/{id}/data-keys/rotate'",
                Integer.class, org));

        job.runOnce();
        assertTrue(raw("whatsapp_configurations", "access_token", d.get("config")).startsWith("v2:" + org + ":2:"));
        assertEquals("tok-rotate", read(WhatsAppConfiguration.class, d.get("config")).getAccessToken());
        assertNotNull(jdbc.queryForObject("SELECT retired_at FROM tenant_data_keys WHERE organization_id = ? AND key_version = 1", java.sql.Timestamp.class, org));
        JsonNode after = body(send(get("/platform/tenants/{id}/data-keys", org), supportToken, null));
        assertEquals(0, after.get("credentials").get("pending").asLong());
        assertEquals(2, after.get("credentials").get("onCurrentKey").asLong());
    }

    @Test
    void tenantTokensCannotUseThePlatformEndpoints() throws Exception {
        Map<String, Long> d = org("keys-tenant", true);
        String tenant = fixture.inTx(() -> jwt.generateToken(em.find(User.class, d.get("admin"))));
        assertEquals(401, send(get("/platform/tenants/{id}/data-keys", d.get("org")), tenant, null).getResponse().getStatus());
        assertEquals(401, send(post("/platform/tenants/{id}/data-keys/rotate", d.get("org")), tenant, "{\"reason\":\"routine rotation\"}").getResponse().getStatus());
    }

    @Test
    void dataKeysWrappedByThePreviousMasterKeyAreReWrapped() {
        Map<String, Long> d = org("keys-kek", true);
        long org = d.get("org");
        byte[] previous = Base64.getDecoder().decode(previousKek);
        jdbc.update("INSERT INTO tenant_data_keys (organization_id, key_version, wrapped_dek, kek_ref) VALUES (?, 1, ?, ?)",
                org, TenantCipher.wrap(previous, org, 1, new byte[32]), TenantKeyRing.ref(previous));
        ring.evict(org);
        setWhatsAppToken(d.get("config"), "tok-kek", null); // written with the key wrapped by the previous master key

        TenantKeyReencryptJob.Result r = job.runOnce();
        assertTrue(r.rewrapped() >= 1, r.toString());
        assertEquals(ring.currentKekRef(), jdbc.queryForObject("SELECT kek_ref FROM tenant_data_keys WHERE organization_id = ?", String.class, org));
        ring.evict(org);
        assertEquals("tok-kek", read(WhatsAppConfiguration.class, d.get("config")).getAccessToken(), "same data key, new wrapping");
    }

    @Test
    void concurrentFirstUseCreatesExactlyOneKey() throws Exception {
        long org = org("keys-race", true).get("org");
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 6; i++) calls.add(() -> Base64.getEncoder().encodeToString(ring.current(org).key().getEncoded()));
            Set<String> keys = new HashSet<>();
            for (Future<String> f : pool.invokeAll(calls)) keys.add(f.get());
            assertEquals(1, keys.size(), "every caller got the same key");
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, keyRows(org));
    }

    @Test
    void thePurgeRemovesTheOrgsKeys() {
        Map<String, Long> d = org("keys-purge", true);
        long org = d.get("org");
        setWhatsAppToken(d.get("config"), "tok-purge", null);
        assertEquals(1, keyRows(org));
        jdbc.update("UPDATE organizations SET status = 'CANCELLED', deleted_at = NOW(6) WHERE id = ?", org);
        purge.purge(org, false);
        assertEquals(0, keyRows(org));
    }
}
