package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.User;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Module 24 (Step 8.2): pre-login branding by slug (same default answer for unknown / flag-off / suspended tenants),
 * the X-Tenant-Slug check (D4), the branding fields on the organization, and the organization's own audit log.
 */
class TenantBrandingIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired EntityManager em;

    private MvcResult call(MockHttpServletRequestBuilder b, String token) throws Exception {
        if (token != null) b = b.header("Authorization", "Bearer " + token);
        return mvc.perform(b).andReturn();
    }

    private JsonNode body(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8)); }

    private String adminToken(long org) {
        long admin = jdbc.queryForObject("SELECT owner_user_id FROM organizations WHERE id = ?", Long.class, org);
        return fixture.inTx(() -> jwt.generateToken(em.find(User.class, admin)));
    }

    private String slug(long org) { return jdbc.queryForObject("SELECT slug FROM organizations WHERE id = ?", String.class, org); }

    private void brand(long org) {
        jdbc.update("UPDATE organizations SET display_name = 'Acme Motors', primary_color = '#0a7f5a', accent_color = '#f59e0b', login_message = 'Staff login' WHERE id = ?", org);
    }

    @Test
    void theBrandingEndpointNeverTellsWhetherATenantExists() throws Exception {
        long branded = fixture.disposableOrg("brand-on").get("org");
        long flagOff = fixture.disposableOrg("brand-off").get("org");
        long suspended = fixture.disposableOrg("brand-susp").get("org");
        for (long o : new long[]{branded, flagOff, suspended}) brand(o);
        flags.setOverride(FeatureFlag.BRANDING_RUNTIME, branded, true, "it", "branding");
        flags.setOverride(FeatureFlag.BRANDING_RUNTIME, suspended, true, "it", "branding");
        jdbc.update("UPDATE organizations SET status = 'SUSPENDED' WHERE id = ?", suspended);
        try {
            JsonNode on = body(call(get("/public/tenants/{slug}/branding", slug(branded)), null));
            assertEquals("Acme Motors", on.get("displayName").asText());
            assertEquals("#0a7f5a", on.get("primaryColor").asText());
            assertEquals("Staff login", on.get("loginMessage").asText());
            assertEquals(5, on.size(), "display fields only: " + on);

            String unknown = call(get("/public/tenants/{slug}/branding", "no-such-tenant-" + System.nanoTime()), null).getResponse().getContentAsString();
            assertEquals(unknown, call(get("/public/tenants/{slug}/branding", slug(flagOff)), null).getResponse().getContentAsString(), "flag off = default");
            assertEquals(unknown, call(get("/public/tenants/{slug}/branding", slug(suspended)), null).getResponse().getContentAsString(), "suspended = default");
            assertEquals(unknown, call(get("/public/tenants/{slug}/branding", "Bad Slug!"), null).getResponse().getContentAsString());
            assertTrue(body(call(get("/public/tenants/{slug}/branding", "x"), null)).get("displayName").isNull());
        } finally {
            flags.clearOverride(FeatureFlag.BRANDING_RUNTIME, branded);
            flags.clearOverride(FeatureFlag.BRANDING_RUNTIME, suspended);
        }
    }

    @Test
    void aSlugHeaderForAnotherOrganizationIsRefused() throws Exception {
        long a = fixture.disposableOrg("slug-a").get("org");
        long b = fixture.disposableOrg("slug-b").get("org");
        String token = adminToken(a);
        // Flag off: the header is ignored (old behaviour).
        assertEquals(200, call(get("/tenant/organizations/{id}/summary", a).header("X-Tenant-Slug", slug(b)), token).getResponse().getStatus());
        flags.setOverride(FeatureFlag.BRANDING_RUNTIME, a, true, "it", "branding");
        try {
            MvcResult refused = call(get("/tenant/organizations/{id}/summary", a).header("X-Tenant-Slug", slug(b)), token);
            assertEquals(403, refused.getResponse().getStatus());
            assertEquals("FORBIDDEN", body(refused).get("code").asText());
            assertEquals(200, call(get("/tenant/organizations/{id}/summary", a).header("X-Tenant-Slug", slug(a).toUpperCase()), token).getResponse().getStatus());
            assertEquals(200, call(get("/tenant/organizations/{id}/summary", a), token).getResponse().getStatus(), "no header = no check");
        } finally {
            flags.clearOverride(FeatureFlag.BRANDING_RUNTIME, a);
        }
    }

    @Test
    void orgAdminsSetBrandingWithValidation() throws Exception {
        long org = fixture.disposableOrg("brand-edit").get("org");
        String token = adminToken(org);
        Map<String, Object> o = Map.of("name", "IT Brand Edit", "code", jdbc.queryForObject("SELECT code FROM organizations WHERE id = ?", String.class, org),
                "displayName", "Brand Edit Ltd", "primaryColor", "#123ABC", "loginMessage", "Hello");
        MvcResult ok = call(put("/tenant/organizations/{id}", org).contentType("application/json").content(json.writeValueAsString(o)), token);
        assertEquals(200, ok.getResponse().getStatus(), ok.getResponse().getContentAsString());
        assertEquals("#123abc", body(ok).get("primaryColor").asText());
        assertEquals("Brand Edit Ltd", jdbc.queryForObject("SELECT display_name FROM organizations WHERE id = ?", String.class, org));
        Map<String, Object> bad = new java.util.HashMap<>(o);
        bad.put("accentColor", "orange");
        assertEquals(400, call(put("/tenant/organizations/{id}", org).contentType("application/json").content(json.writeValueAsString(bad)), token).getResponse().getStatus());
    }

    @Test
    void theAuditLogShowsOnlyTheOrganizationsOwnRows() throws Exception {
        long org = fixture.disposableOrg("audit-own").get("org");
        long other = fixture.disposableOrg("audit-other").get("org");
        String token = adminToken(org);
        long before = body(call(get("/tenant/audit").param("organizationId", String.valueOf(org)), token)).get("total").asLong();
        long deniedBefore = body(call(get("/tenant/audit").param("organizationId", String.valueOf(org)).param("outcome", "DENIED"), token)).get("total").asLong();
        jdbc.update("INSERT INTO audit_log (organization_id, action, entity_type, outcome, http_status) VALUES (?, 'PUT /tenant/companies/{id}', 'tenant', 'SUCCESS', 200)", org);
        jdbc.update("INSERT INTO audit_log (organization_id, action, entity_type, outcome, http_status) VALUES (?, 'POST /tenant/users', 'tenant', 'DENIED', 403)", org);
        jdbc.update("INSERT INTO audit_log (organization_id, action, entity_type, outcome, http_status) VALUES (?, 'SECRET OTHER ORG', 'tenant', 'SUCCESS', 200)", other);
        JsonNode page = body(call(get("/tenant/audit").param("organizationId", String.valueOf(org)), token));
        assertEquals(before + 2, page.get("total").asLong());
        assertFalse(page.toString().contains("SECRET OTHER ORG"));
        assertEquals(deniedBefore + 1, body(call(get("/tenant/audit").param("organizationId", String.valueOf(org)).param("outcome", "DENIED"), token)).get("total").asLong());
        assertEquals(1, body(call(get("/tenant/audit").param("organizationId", String.valueOf(org)).param("action", "tenant/companies"), token)).get("total").asInt());
        assertEquals(0, body(call(get("/tenant/audit").param("organizationId", String.valueOf(org)).param("from", "2000-01-01").param("to", "2000-01-31"), token))
                .get("total").asInt());
        int cross = call(get("/tenant/audit").param("organizationId", String.valueOf(other)), token).getResponse().getStatus();
        assertTrue(cross == 403 || cross == 404, "another organization: " + cross);
        assertEquals(400, call(get("/tenant/audit").param("organizationId", String.valueOf(org)).param("outcome", "MAYBE"), token).getResponse().getStatus());
    }
}
