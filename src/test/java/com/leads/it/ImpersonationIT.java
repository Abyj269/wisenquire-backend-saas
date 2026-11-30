package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.it.fixture.Persona;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Step 6.6 (module 21 item 2): support sessions. Read-only by default, at most 60 minutes, reason required; every
 * request (reads too) lands in the tenant's audit log with impersonated_by; the tenant admin sees the sessions and can
 * switch support access off. Uses disposable orgs only (fixture orgs A/B/S/P stay untouched).
 */
class ImpersonationIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired Clock clock;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired jakarta.persistence.EntityManager em;

    private PlatformTestSupport platform;
    private PlatformTestSupport.PlatformUser support;
    private String supportToken;

    @BeforeEach
    void setUp() throws Exception {
        platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        support = platform.user("SUPPORT", true);
        supportToken = platform.token(support);
    }

    @AfterEach
    void realmOff() {
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
    }

    private MvcResult send(MockHttpServletRequestBuilder b, String token, String body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b).header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(body);
        return mvc.perform(b).andReturn();
    }

    private JsonNode body(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()); }

    private JsonNode start(String platformToken, long org, String body) throws Exception {
        MvcResult r = send(post("/platform/tenants/{org}/impersonate", org), platformToken, body);
        assertEquals(201, r.getResponse().getStatus(), r.getResponse().getContentAsString());
        return body(r);
    }

    private String tenantToken(long userId) {
        return fixture.inTx(() -> jwt.generateToken(em.find(User.class, userId)));
    }

    private List<Map<String, Object>> auditOf(long sessionId) {
        return jdbc.queryForList("SELECT organization_id, actor_user_id, impersonated_by, action, outcome, http_status FROM audit_log "
                + "WHERE entity_type = 'support-session' AND entity_id = ? ORDER BY id", String.valueOf(sessionId));
    }

    @Test
    void aReadOnlySessionReadsWritesAreRefusedAndEverythingIsAudited() throws Exception {
        Map<String, Long> org = fixture.disposableOrg("imp-read");
        JsonNode s = start(supportToken, org.get("org"), "{\"reason\":\"Customer cannot see their leads\",\"ticketRef\":\"T-1001\"}");
        assertTrue(s.get("readOnly").asBoolean());
        assertEquals(org.get("admin").longValue(), s.get("targetUserId").asLong(), "default target: the org's first org admin");
        long sessionId = s.get("sessionId").asLong();
        String token = s.get("accessToken").asText();

        MvcResult read = send(get("/tenant/organizations/{id}/security-settings", org.get("org")), token, null);
        assertEquals(200, read.getResponse().getStatus());
        MvcResult write = send(post("/tenant/invitations"), token, "{\"organizationId\":" + org.get("org") + ",\"email\":\"x@dsp.it.test\",\"roleId\":" + org.get("role") + "}");
        assertEquals(403, write.getResponse().getStatus());
        assertEquals("IMPERSONATION_READ_ONLY", body(write).get("code").asText());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM invitations WHERE organization_id = ? AND email = 'x@dsp.it.test'", Integer.class, org.get("org")),
                "nothing was created (the disposable org has an invitation of its own)");

        List<Map<String, Object>> audit = auditOf(sessionId);
        assertEquals(3, audit.size(), "start + the read + the refused write: " + audit);
        assertEquals("POST /platform/tenants/{orgId}/impersonate", audit.get(0).get("action"));
        Map<String, Object> readRow = audit.get(1);
        assertEquals("GET /tenant/organizations/{id}/security-settings", readRow.get("action"));
        assertEquals(org.get("org"), ((Number) readRow.get("organization_id")).longValue());
        assertEquals(org.get("admin"), ((Number) readRow.get("actor_user_id")).longValue());
        assertEquals(support.id(), ((Number) readRow.get("impersonated_by")).longValue());
        assertEquals("SUCCESS", readRow.get("outcome"));
        assertEquals("DENIED", audit.get(2).get("outcome"));
        assertEquals(403, ((Number) audit.get(2).get("http_status")).intValue());
    }

    @Test
    void theTenantAdminSeesTheSessionsAndOthersDoNot() throws Exception {
        Map<String, Long> org = fixture.disposableOrg("imp-view");
        long sessionId = start(supportToken, org.get("org"), "{\"reason\":\"Checking a reported problem\"}").get("sessionId").asLong();
        MvcResult own = send(get("/tenant/organizations/{id}/support-sessions", org.get("org")), tenantToken(org.get("admin")), null);
        assertEquals(200, own.getResponse().getStatus());
        JsonNode first = body(own).get(0);
        assertEquals(sessionId, first.get("id").asLong());
        assertEquals("Checking a reported problem", first.get("reason").asText());
        assertEquals(support.email(), first.get("platformUserEmail").asText());
        assertTrue(first.get("active").asBoolean());

        int otherOrgAdmin = send(get("/tenant/organizations/{id}/support-sessions", org.get("org")), fixture.token('B', Persona.ORG_ADMIN), null).getResponse().getStatus();
        assertTrue(otherOrgAdmin == 403 || otherOrgAdmin == 404, "another org's admin: " + otherOrgAdmin);
        assertEquals(403, send(get("/tenant/organizations/{id}/support-sessions", org.get("org")), tenantToken(org.get("agent")), null).getResponse().getStatus());
    }

    @Test
    void endingExpiringOrSwitchingSupportAccessOffStopsTheToken() throws Exception {
        Map<String, Long> org = fixture.disposableOrg("imp-stop");
        String path = "/tenant/organizations/" + org.get("org") + "/security-settings";

        JsonNode ended = start(supportToken, org.get("org"), "{\"reason\":\"Session that is ended\"}");
        assertEquals(204, send(post("/platform/impersonation/{id}/end", ended.get("sessionId").asLong()), supportToken, null).getResponse().getStatus());
        MvcResult afterEnd = send(get(path), ended.get("accessToken").asText(), null);
        assertEquals(401, afterEnd.getResponse().getStatus());
        assertEquals("SESSION_REVOKED", body(afterEnd).get("code").asText());

        JsonNode expired = start(supportToken, org.get("org"), "{\"reason\":\"Session that expires\",\"minutes\":5}");
        jdbc.update("UPDATE impersonation_sessions SET expires_at = NOW(6) - INTERVAL 1 SECOND WHERE id = ?", expired.get("sessionId").asLong());
        assertEquals(401, send(get(path), expired.get("accessToken").asText(), null).getResponse().getStatus());

        JsonNode open = start(supportToken, org.get("org"), "{\"reason\":\"Session cut by the tenant\"}");
        assertEquals(200, send(get(path), open.get("accessToken").asText(), null).getResponse().getStatus());
        assertEquals(200, send(put(path), tenantToken(org.get("admin")), "{\"supportAccessEnabled\":false}").getResponse().getStatus());
        assertEquals(401, send(get(path), open.get("accessToken").asText(), null).getResponse().getStatus());
        assertEquals("SUPPORT_ACCESS_OFF", jdbc.queryForObject("SELECT ended_reason FROM impersonation_sessions WHERE id = ?", String.class, open.get("sessionId").asLong()));
        MvcResult refused = send(post("/platform/tenants/{org}/impersonate", org.get("org")), supportToken, "{\"reason\":\"Trying again after it is off\"}");
        assertEquals(403, refused.getResponse().getStatus());
        assertEquals("SUPPORT_ACCESS_DISABLED", body(refused).get("code").asText());

        // Flag off: impersonation tokens stop as well.
        assertEquals(200, send(put(path), tenantToken(org.get("admin")), "{\"supportAccessEnabled\":true}").getResponse().getStatus());
        JsonNode last = start(supportToken, org.get("org"), "{\"reason\":\"Session when the realm goes off\"}");
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
        assertEquals(401, send(get(path), last.get("accessToken").asText(), null).getResponse().getStatus());
    }

    @Test
    void theRequestIsChecked() throws Exception {
        Map<String, Long> org = fixture.disposableOrg("imp-checks");
        Map<String, Long> other = fixture.disposableOrg("imp-checks-other");
        String target = "{\"reason\":\"Looking at another org's user\",\"targetUserId\":" + other.get("admin") + "}";
        assertEquals(404, send(post("/platform/tenants/{org}/impersonate", org.get("org")), supportToken, target).getResponse().getStatus());
        assertEquals(403, send(post("/platform/tenants/{org}/impersonate", org.get("org")), supportToken,
                "{\"reason\":\"Support wants to make changes\",\"readOnly\":false}").getResponse().getStatus(), "changes need PLATFORM_ADMIN");
        assertEquals(400, send(post("/platform/tenants/{org}/impersonate", org.get("org")), supportToken, "{\"reason\":\"short\"}").getResponse().getStatus());
        assertEquals(400, send(post("/platform/tenants/{org}/impersonate", org.get("org")), supportToken,
                "{\"reason\":\"Too long a session asked\",\"minutes\":61}").getResponse().getStatus());
        assertEquals(404, send(post("/platform/tenants/{org}/impersonate", 999_999_999L), supportToken,
                "{\"reason\":\"An organization that does not exist\"}").getResponse().getStatus());

        JsonNode agent = start(supportToken, org.get("org"), "{\"reason\":\"Seeing what the agent sees\",\"targetUserId\":" + org.get("agent") + "}");
        assertEquals(org.get("agent").longValue(), agent.get("targetUserId").asLong());

        // Support sees only their own sessions in the platform list.
        var otherSupport = platform.user("SUPPORT", true);
        JsonNode list = body(send(get("/platform/impersonation"), platform.token(otherSupport), null));
        assertEquals(0, list.size());
        assertEquals(404, send(post("/platform/impersonation/{id}/end", agent.get("sessionId").asLong()), platform.token(otherSupport), null).getResponse().getStatus());
    }

    @Test
    void aPlatformAdminSessionMayChangeDataButNeverAccountOrSecuritySettings() throws Exception {
        Map<String, Long> org = fixture.disposableOrg("imp-write");
        var admin = platform.user("PLATFORM_ADMIN", true);
        JsonNode s = start(platform.token(admin), org.get("org"), "{\"reason\":\"Fixing an invitation for the customer\",\"readOnly\":false}");
        String token = s.get("accessToken").asText();
        long company = org.get("company");
        long branch = org.get("branch");
        MvcResult invite = send(post("/tenant/invitations"), token, "{\"organizationId\":" + org.get("org") + ",\"email\":\"fixed" + System.nanoTime()
                + "@dsp.it.test\",\"roleId\":" + org.get("role") + ",\"companyIds\":[" + company + "],\"branchIds\":[" + branch + "]}");
        assertEquals(201, invite.getResponse().getStatus(), invite.getResponse().getContentAsString());
        Map<String, Object> audited = jdbc.queryForMap("SELECT actor_user_id, impersonated_by FROM audit_log WHERE entity_type = 'invitation' "
                + "AND organization_id = ? ORDER BY id DESC LIMIT 1", org.get("org"));
        assertEquals(admin.id(), ((Number) audited.get("impersonated_by")).longValue(), "the change names the platform user");
        assertEquals(org.get("admin"), ((Number) audited.get("actor_user_id")).longValue());

        MvcResult settings = send(put("/tenant/organizations/{id}/security-settings", org.get("org")), token, "{\"supportAccessEnabled\":true}");
        assertEquals(403, settings.getResponse().getStatus());
        assertEquals("IMPERSONATION_READ_ONLY", body(settings).get("code").asText());
    }

    @Test
    void ordinaryTenantLoginsAreUnchanged() throws Exception {
        assertEquals(200, send(get("/auth/profile"), fixture.token('A', Persona.ORG_ADMIN), null).getResponse().getStatus());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE entity_type = 'support-session' AND action = 'GET /auth/profile' "
                + "AND actor_user_id = ?", Integer.class, fixture.user('A', Persona.ORG_ADMIN)), "no support-session record without a session");
    }
}
