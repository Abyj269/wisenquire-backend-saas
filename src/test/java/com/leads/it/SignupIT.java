package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Step 6.9a (module 20): self-signup. Request (202, uniform) → email with a single-use link → verify creates the tenant
 * once (TRIAL 14 days, seeded company, branch, Admin/Manager/Agent roles, owner, new-tenant flags, billing basics,
 * legal acceptances) and signs the owner in. Abuse: limits per IP, disposable domains, current legal texts required.
 * Each test uses its own client IP and email domain (the limits are per IP / network / domain).
 */
class SignupIT extends AbstractIntegrationTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Pattern LINK_TOKEN = Pattern.compile("verify-email\\?token=([A-Za-z0-9_%-]+)");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FeatureFlags flags;

    private String ip;
    private String domain;

    @BeforeEach
    void open() {
        flags.setDefault(FeatureFlag.SIGNUP_PUBLIC, true);
        int n = SEQ.incrementAndGet();
        ip = "198.18." + (n % 250) + "." + (10 + (int) (System.nanoTime() % 200));
        domain = "su" + System.nanoTime() + ".signup-it.test";
    }

    @AfterEach
    void close() { flags.setDefault(FeatureFlag.SIGNUP_PUBLIC, false); }

    private Map<String, Object> request(String email) {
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
        return r;
    }

    private MvcResult call(String path, Object body) throws Exception {
        String clientIp = ip;
        return mvc.perform(post(path).with(r -> { r.setRemoteAddr(clientIp); return r; }).contentType("application/json")
                .content(json.writeValueAsString(body))).andReturn();
    }

    private int status(MvcResult r) { return r.getResponse().getStatus(); }

    private String tokenFromEmail(String email) {
        String vars = jdbc.queryForObject("SELECT variables_json FROM email_outbox WHERE to_address = ? AND template = 'VERIFY_EMAIL' ORDER BY id DESC LIMIT 1",
                String.class, email);
        Matcher m = LINK_TOKEN.matcher(vars);
        assertTrue(m.find(), vars);
        return URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
    }

    @Test
    void signupVerifyCreatesASeededTrialWorkspaceOnceAndSignsTheOwnerIn() throws Exception {
        String email = "owner@" + domain;
        assertEquals(202, status(call("/public/signup", request(email))));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE email = ?", Integer.class, email), "nothing created before verification");
        String token = tokenFromEmail(email);

        MvcResult verified = call("/public/verify-email", Map.of("token", token));
        assertEquals(201, status(verified), verified.getResponse().getContentAsString());
        JsonNode body = json.readTree(verified.getResponse().getContentAsString());
        long org = body.get("organizationId").asLong();
        assertFalse(body.get("session").get("token").asText().isBlank(), "the owner is signed in");

        Map<String, Object> o = jdbc.queryForMap("SELECT status, DATEDIFF(trial_ends_at, NOW()) AS days, owner_user_id, slug, code FROM organizations WHERE id = ?", org);
        assertEquals("TRIAL", o.get("status"));
        assertEquals(14, ((Number) o.get("days")).intValue(), 1);
        Map<String, Object> company = jdbc.queryForMap("SELECT id, currency, timezone FROM companies WHERE organization_id = ?", org);
        assertEquals("INR", company.get("currency"));
        assertEquals("Asia/Kolkata", company.get("timezone"));
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM lead_statuses WHERE company_id = ?", Integer.class, company.get("id")) > 0, "pipeline seeded");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM branches WHERE company_id = ?", Integer.class, company.get("id")));
        List<Map<String, Object>> roles = jdbc.queryForList("SELECT role_name, role_level, data_scope FROM roles WHERE organization_id = ? ORDER BY role_name", org);
        assertEquals(List.of("Admin", "Agent", "Manager"), roles.stream().map(r -> r.get("role_name")).toList());
        assertEquals("OWN", roles.get(1).get("data_scope"));
        assertEquals("BRANCH", roles.get(1).get("role_level"));
        assertEquals("ORGANIZATION", roles.get(0).get("role_level"));
        Map<String, Object> owner = jdbc.queryForMap("SELECT u.id, r.role_name FROM users u JOIN roles r ON r.id = u.role_id WHERE u.email = ?", email);
        assertEquals("Admin", owner.get("role_name"));
        assertEquals(((Number) owner.get("id")).longValue(), ((Number) o.get("owner_user_id")).longValue());
        assertTrue(flags.isOn(FeatureFlag.OWN_SCOPE_ENFORCED, org));
        assertFalse(flags.isOn(FeatureFlag.OWN_SCOPE_INCLUDE_UNASSIGNED, org));
        assertTrue(flags.isOn(FeatureFlag.ENTITLEMENTS_TRIAL_LIMITS, org));
        assertEquals("27AAPFU0939F1ZV", jdbc.queryForObject("SELECT gstin FROM organization_billing_basics WHERE organization_id = ?", String.class, org));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM legal_acceptances a JOIN legal_documents d ON d.id = a.document_id "
                + "WHERE a.user_id = ? AND d.version = 'draft-1' AND d.type IN ('TERMS','PRIVACY')", Integer.class, owner.get("id")));

        // A second click (or a replayed link) creates nothing.
        assertEquals(409, status(call("/public/verify-email", Map.of("token", token))));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE email = ?", Integer.class, email));

        // The owner signs in with the password; the new tenant sees nothing of the fixture orgs.
        MvcResult login = mvc.perform(post("/auth/login").with(r -> { r.setRemoteAddr("203.0.113.44"); return r; }).contentType("application/json")
                .content(json.writeValueAsString(Map.of("email", email, "password", "Signup-Pass-123")))).andReturn();
        assertEquals(200, status(login), login.getResponse().getContentAsString());
        String ownerToken = json.readTree(login.getResponse().getContentAsString()).get("token").asText();
        int foreign = mvc.perform(get("/tenant/organizations/{id}/security-settings", fixture.org('A')).header("Authorization", "Bearer " + ownerToken))
                .andReturn().getResponse().getStatus();
        assertTrue(foreign == 403 || foreign == 404, "a new tenant cannot read another org: " + foreign);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE entity_type = 'signup' AND organization_id = ?", Integer.class, org));
    }

    @Test
    void twoVerifiesAtTheSameTimeCreateOneOrganization() throws Exception {
        String email = "race@" + domain;
        assertEquals(202, status(call("/public/signup", request(email))));
        String token = tokenFromEmail(email);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Integer>> both = List.of(() -> status(call("/public/verify-email", Map.of("token", token))),
                    () -> status(call("/public/verify-email", Map.of("token", token))));
            List<Integer> codes = new ArrayList<>();
            for (Future<Integer> f : pool.invokeAll(both)) codes.add(f.get());
            assertEquals(1, codes.stream().filter(c -> c == 201).count(), "one creates: " + codes);
            assertEquals(1, codes.stream().filter(c -> c == 409).count(), "the other finds the link used: " + codes);
        } finally {
            pool.shutdown();
        }
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM organizations o JOIN users u ON u.id = o.owner_user_id WHERE u.email = ?", Integer.class, email));
    }

    @Test
    void anExistingEmailGetsTheSameAnswerAndANoticeInstead() throws Exception {
        String existing = jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, fixture.user('A', com.leads.it.fixture.Persona.ORG_ADMIN));
        domain = existing.substring(existing.indexOf('@') + 1);
        assertEquals(202, status(call("/public/signup", request(existing))));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pending_signups WHERE email = ?", Integer.class, existing));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM email_outbox WHERE to_address = ? AND template = 'ACCOUNT_EXISTS'", Integer.class, existing));
    }

    @Test
    void theFourthSignupFromOneIpInADayIsRefused() throws Exception {
        for (int i = 0; i < 3; i++) {
            domain = "lim" + i + System.nanoTime() + ".signup-it.test";
            assertEquals(202, status(call("/public/signup", request("o" + i + "@" + domain))), "signup " + (i + 1));
        }
        domain = "lim3" + System.nanoTime() + ".signup-it.test";
        MvcResult fourth = call("/public/signup", request("o3@" + domain));
        assertEquals(429, status(fourth));
        assertEquals("RATE_LIMITED", json.readTree(fourth.getResponse().getContentAsString()).get("code").asText());
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE entity_type = 'signup' AND entity_id = 'RATE_LIMITED' AND ip = ?", Integer.class, ip) >= 1);
    }

    @Test
    void disposableDomainsWrongInputAndMissingLegalAcceptanceAreRefused() throws Exception {
        MvcResult disposable = call("/public/signup", request("someone@mailinator.com"));
        assertEquals(400, status(disposable));
        assertEquals("VALIDATION_FAILED", json.readTree(disposable.getResponse().getContentAsString()).get("code").asText());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM signup_attempts WHERE ip = ? AND outcome = 'BLOCKED_DISPOSABLE'", Integer.class, ip));

        Map<String, Object> noLegal = request("nolegal@" + domain);
        noLegal.put("acceptedDocs", List.of(Map.of("type", "TERMS", "version", "draft-1")));
        assertEquals(400, status(call("/public/signup", noLegal)), "Privacy not accepted");
        Map<String, Object> oldVersion = request("old@" + domain);
        oldVersion.put("acceptedDocs", List.of(Map.of("type", "TERMS", "version", "draft-0"), Map.of("type", "PRIVACY", "version", "draft-1")));
        assertEquals(400, status(call("/public/signup", oldVersion)), "an old version does not count");

        Map<String, Object> badGstin = request("gst@" + domain);
        badGstin.put("gstin", "29AAPFU0939F1ZV");
        assertEquals(400, status(call("/public/signup", badGstin)), "GSTIN of another state");
        Map<String, Object> badZone = request("tz@" + domain);
        badZone.put("timezone", "Europe/London");
        assertEquals(400, status(call("/public/signup", badZone)));
        Map<String, Object> uae = request("uae@" + domain);
        uae.put("country", "AE");
        assertEquals(400, status(call("/public/signup", uae)), "GSTIN only for India");
        uae.remove("gstin");
        uae.remove("stateCode");
        uae.put("timezone", null);
        assertEquals(202, status(call("/public/signup", uae)));
        assertEquals(400, status(call("/public/verify-email", Map.of("token", "not-a-real-token-but-long-enough"))));
    }

    @Test
    void flagOffMeansThereIsNoSignup() throws Exception {
        flags.setDefault(FeatureFlag.SIGNUP_PUBLIC, false);
        assertEquals(404, status(call("/public/signup", request("closed@" + domain))));
        assertEquals(404, status(call("/public/verify-email", Map.of("token", "x".repeat(43)))));
        // The legal texts stay readable (they are linked from the sign-in page too).
        assertEquals(200, mvc.perform(get("/public/legal/TERMS/current")).andReturn().getResponse().getStatus());
    }
}
