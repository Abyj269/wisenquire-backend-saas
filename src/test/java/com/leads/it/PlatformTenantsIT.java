package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.it.fixture.Persona;
import com.leads.it.fixture.Slot;
import com.leads.model.entity.User;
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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Step 6.7 (module 21 items 3 and 4): tenants in the platform console. Disposable orgs only for changes. */
class PlatformTenantsIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired Clock clock;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired jakarta.persistence.EntityManager em;

    private PlatformTestSupport platform;
    private PlatformTestSupport.PlatformUser admin;
    private String adminToken;
    private String supportToken;

    @BeforeEach
    void setUp() throws Exception {
        platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        admin = platform.user("PLATFORM_ADMIN", true);
        adminToken = platform.token(admin);
        supportToken = platform.token(platform.user("SUPPORT", true));
    }

    @AfterEach
    void realmOff() { flags.setDefault(FeatureFlag.PLATFORM_REALM, false); }

    private MvcResult send(MockHttpServletRequestBuilder b, String token, String body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b).header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(body);
        return mvc.perform(b).andReturn();
    }

    private JsonNode body(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()); }

    private int status(MvcResult r) { return r.getResponse().getStatus(); }

    @Test
    void aPlatformAdminCreatesATenantWithAnOrgAdminRoleAndAnOwnerInvitation() throws Exception {
        String owner = "owner" + System.nanoTime() + "@new-tenant.it.test";
        MvcResult r = send(post("/platform/tenants"), adminToken, "{\"name\":\"New Tenant LLC\",\"status\":\"TRIAL\",\"ownerEmail\":\"" + owner
                + "\",\"ownerFirstName\":\"Nora\"}");
        assertEquals(201, status(r), r.getResponse().getContentAsString());
        JsonNode t = body(r).get("tenant");
        long org = t.get("id").asLong();
        assertEquals("TRIAL", t.get("status").asText());
        assertTrue(t.get("code").asText().startsWith("NEWTENANTLLC-"));
        assertTrue(t.get("supportAccessEnabled").asBoolean());
        assertEquals(14, jdbc.queryForObject("SELECT DATEDIFF(trial_ends_at, NOW()) FROM organizations WHERE id = ?", Integer.class, org), 1);

        Map<String, Object> role = jdbc.queryForMap("SELECT id, role_level FROM roles WHERE organization_id = ?", org);
        assertEquals("ORGANIZATION", role.get("role_level"));
        assertEquals(16, jdbc.queryForObject("SELECT COUNT(*) FROM role_permissions WHERE role_id = ? AND can_view = b'1' AND can_edit = b'1'", Integer.class, role.get("id")));
        Map<String, Object> invite = jdbc.queryForMap("SELECT email, role_id, accepted_at FROM invitations WHERE organization_id = ?", org);
        assertEquals(owner, invite.get("email"));
        assertEquals(((Number) role.get("id")).longValue(), ((Number) invite.get("role_id")).longValue());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM email_outbox WHERE to_address = ? AND template = 'INVITE'", Integer.class, owner));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE organization_id = ? AND action = 'POST /platform/tenants' AND impersonated_by = ?",
                Integer.class, org, admin.id()));

        assertEquals(409, status(send(post("/platform/tenants"), adminToken, "{\"name\":\"Another\",\"code\":\"" + t.get("code").asText()
                + "\",\"ownerEmail\":\"x" + System.nanoTime() + "@it.test\"}")), "code already used");
        String existing = jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, fixture.user('A', Persona.ORG_ADMIN));
        assertEquals(409, status(send(post("/platform/tenants"), adminToken, "{\"name\":\"Taken owner\",\"ownerEmail\":\"" + existing + "\"}")));
        assertEquals(400, status(send(post("/platform/tenants"), adminToken, "{\"name\":\"No owner\"}")));
        assertEquals(403, status(send(post("/platform/tenants"), supportToken, "{\"name\":\"Support tries\",\"ownerEmail\":\"s" + System.nanoTime() + "@it.test\"}")));
    }

    @Test
    void supportFindsATenantByNameSlugCodeEmailPhoneNumberIdOrId() throws Exception {
        long org = fixture.org('A');
        Map<String, Object> o = jdbc.queryForMap("SELECT name, slug, code FROM organizations WHERE id = ?", org);
        String email = jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, fixture.user('A', Persona.BRANCH_MGR));
        String phone = jdbc.queryForObject("SELECT phone_number_id FROM whatsapp_configurations WHERE id = ?", String.class, fixture.config(Slot.A1a));
        Map<String, String> expected = Map.of((String) o.get("slug"), "slug", phone, "phone_number_id", email, "user_email", String.valueOf(org), "id");
        for (var e : expected.entrySet()) {
            JsonNode page = body(send(get("/platform/tenants").param("q", e.getKey()), supportToken, null));
            JsonNode hit = null;
            for (JsonNode item : page.get("items")) if (item.get("id").asLong() == org) hit = item;
            assertNotNull(hit, "found by " + e.getValue() + ": " + page);
            if (!e.getValue().equals("slug")) assertEquals(e.getValue(), hit.get("matchedOn").asText());
        }
        JsonNode all = body(send(get("/platform/tenants").param("size", "2"), supportToken, null));
        assertEquals(2, all.get("items").size());
        assertTrue(all.get("total").asLong() >= 4);
        assertEquals(0, body(send(get("/platform/tenants").param("q", "no-such-tenant-%_" + System.nanoTime()), supportToken, null)).get("total").asLong(),
                "% and _ are matched literally");
        assertEquals(401, status(send(get("/platform/tenants"), fixture.token('A', Persona.ORG_ADMIN), null)), "tenant tokens never reach the console");
    }

    @Test
    void detailAndUsage() throws Exception {
        Map<String, Long> d = fixture.disposableOrg("platform-usage");
        JsonNode detail = body(send(get("/platform/tenants/{id}", d.get("org")), supportToken, null));
        assertEquals("ACTIVE", detail.get("status").asText());
        JsonNode usage = body(send(get("/platform/tenants/{id}/usage", d.get("org")), supportToken, null));
        assertEquals(2, usage.get("seatsUsed").asLong());
        assertEquals(1, usage.get("companies").asLong());
        assertEquals(1, usage.get("branches").asLong());
        assertTrue(usage.get("estimatedWhatsappCostThisMonth").isNull(), "module 23");
        assertTrue(usage.get("openInvoices").isNull(), "module 22");
        assertEquals(404, status(send(get("/platform/tenants/{id}/usage", 999_999_999L), supportToken, null)));

        // Usage of a fixture org with data: messages and leads count, and last activity is set.
        JsonNode a = body(send(get("/platform/tenants/{id}/usage", fixture.org('A')), supportToken, null));
        assertTrue(a.get("whatsappNumbers").asLong() >= 1);
        assertFalse(a.get("lastActivityAt").isNull());
    }

    @Test
    void statusActionsAndBusinessVerificationAreAudited() throws Exception {
        Map<String, Long> d = fixture.disposableOrg("platform-status");
        long org = d.get("org");
        String tenantAdmin = fixture.inTx(() -> jwt.generateToken(em.find(User.class, d.get("admin"))));

        assertEquals(400, status(send(post("/platform/tenants/{id}/status", org), adminToken, "{\"action\":\"SUSPEND\",\"reason\":\"no\"}")));
        assertEquals(403, status(send(post("/platform/tenants/{id}/status", org), supportToken, "{\"action\":\"SUSPEND\",\"reason\":\"support cannot\"}")));
        JsonNode suspended = body(send(post("/platform/tenants/{id}/status", org), adminToken, "{\"action\":\"SUSPEND\",\"reason\":\"Unpaid invoice\"}"));
        assertEquals("SUSPENDED", suspended.get("status").asText());
        MvcResult blocked = mvc.perform(post("/tenant/invitations").header("Authorization", "Bearer " + tenantAdmin).contentType("application/json")
                .content("{\"organizationId\":" + org + ",\"email\":\"blocked" + System.nanoTime() + "@dsp.it.test\",\"roleId\":" + d.get("role") + "}")).andReturn();
        assertEquals(423, status(blocked), "a suspended tenant cannot make changes");
        assertEquals(409, status(send(post("/platform/tenants/{id}/status", org), adminToken, "{\"action\":\"SUSPEND\",\"reason\":\"twice over\"}")));
        assertEquals("ACTIVE", body(send(post("/platform/tenants/{id}/status", org), adminToken, "{\"action\":\"REACTIVATE\",\"reason\":\"Paid now\"}")).get("status").asText());
        assertEquals(409, status(send(post("/platform/tenants/{id}/status", org), adminToken, "{\"action\":\"EXTEND_TRIAL\",\"days\":7,\"reason\":\"not a trial\"}")));

        jdbc.update("UPDATE organizations SET status = 'TRIAL', trial_ends_at = NOW(6) + INTERVAL 2 DAY WHERE id = ?", org);
        assertEquals("TRIAL", body(send(post("/platform/tenants/{id}/status", org), adminToken, "{\"action\":\"EXTEND_TRIAL\",\"days\":10,\"reason\":\"Asked for more time\"}"))
                .get("status").asText());
        assertEquals(12, jdbc.queryForObject("SELECT DATEDIFF(trial_ends_at, NOW()) FROM organizations WHERE id = ?", Integer.class, org), 1);

        JsonNode verified = body(send(post("/platform/tenants/{id}/business-verification", org), adminToken, "{\"verified\":true,\"note\":\"GSTIN checked\"}"));
        assertFalse(verified.get("businessVerifiedAt").isNull());
        assertEquals("GSTIN checked", verified.get("businessVerificationNote").asText());
        assertEquals(admin.id(), jdbc.queryForObject("SELECT business_verified_by FROM organizations WHERE id = ?", Long.class, org));
        assertTrue(body(send(post("/platform/tenants/{id}/business-verification", org), adminToken, "{\"verified\":false}")).get("businessVerifiedAt").isNull());
        assertEquals(403, status(send(post("/platform/tenants/{id}/business-verification", org), supportToken, "{\"verified\":true}")));

        assertEquals(5, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE organization_id = ? AND entity_type = 'organization' AND impersonated_by = ?",
                Integer.class, org, admin.id()), "suspend, reactivate, extend, verify, unverify");
    }
}
