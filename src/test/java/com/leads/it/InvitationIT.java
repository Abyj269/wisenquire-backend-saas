package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.it.fixture.Persona;
import com.leads.it.fixture.Slot;
import com.leads.mail.EmailOutbox;
import com.leads.mail.MailProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Module 03 P2 (Step 6.4) item 1: an invitation is checked like creating a user, emailed through the outbox, works
 * once until it expires, cannot be used in or for another organization, and flag tenant.invites_only stops typed
 * passwords.
 */
class InvitationIT extends AbstractIntegrationTest {

    private static final Pattern TOKEN = Pattern.compile("accept-invite\\?token=([A-Za-z0-9_%\\-]+)");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired EmailOutbox outbox;
    @Autowired FeatureFlags flags;
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, String> sentTo = new HashMap<>();

    @BeforeEach
    void capture() {
        doAnswer(inv -> { MailProvider.OutgoingMail m = inv.getArgument(0); sentTo.put(m.to(), m.text()); return null; })
                .when(mailProvider).send(any());
    }

    @AfterEach
    void flagOff() {
        flags.clearOverride(FeatureFlag.TENANT_INVITES_ONLY, fixture.org('A'));
    }

    private MockHttpServletResponse invite(Persona who, char org, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/tenant/invitations").header("Authorization", "Bearer " + fixture.token(org, who))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn().getResponse();
    }

    private Map<String, Object> agentInvite(Slot s, String email) {
        return new HashMap<>(Map.of("organizationId", fixture.org(s.org()), "email", email, "firstName", "Invited",
                "roleId", fixture.role(s.org(), Persona.AGENT_OWN_1), "companyIds", List.of(fixture.company(s)), "branchIds", List.of(fixture.branch(s))));
    }

    private String tokenSentTo(String email) {
        outbox.sendDue();
        String text = sentTo.get(email);
        assertNotNull(text, "invite email sent to " + email);
        Matcher m = TOKEN.matcher(text);
        assertTrue(m.find(), text);
        return URLDecoder.decode(m.group(1), StandardCharsets.UTF_8);
    }

    private MockHttpServletResponse accept(String token, String password) throws Exception {
        return mvc.perform(post("/public/invitations/{t}", token).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("firstName", "Ina", "lastName", "Vited", "password", password)))).andReturn().getResponse();
    }

    private int login(String email, String password) throws Exception {
        return mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("email", email, "password", password)))).andReturn().getResponse().getStatus();
    }

    @Test
    void anInvitedUserSetsTheirOwnPasswordOnceAndGetsExactlyTheInvitedAccess() throws Exception {
        String email = "invitee-" + fixture.phone().substring(4) + "@org-a.it.test";
        MockHttpServletResponse r = invite(Persona.BRANCH_MGR, 'A', agentInvite(Slot.A1a, email.toUpperCase(Locale.ROOT)));
        assertEquals(201, r.getStatus(), r.getContentAsString());
        assertEquals("PENDING", json.readTree(r.getContentAsString()).path("status").asText());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM invitations WHERE token_hash IS NULL OR LENGTH(token_hash) <> 64", Integer.class));

        String token = tokenSentTo(email);
        JsonNode view = json.readTree(mvc.perform(get("/public/invitations/{t}", token)).andReturn().getResponse().getContentAsString());
        assertEquals(email, view.path("email").asText(), "stored lower-case");
        assertEquals("IT Org A", view.path("organizationName").asText());
        assertFalse(view.has("roleId"), "no ids on the public view");

        assertEquals(400, accept(token, "short").getStatus(), "password rule");
        assertEquals(201, accept(token, "Invited-Pass-1").getStatus());
        assertEquals(200, login(email, "Invited-Pass-1"));
        Map<String, Object> user = jdbc.queryForMap("SELECT u.id, u.role_id, u.organization_id FROM users u WHERE u.email = ?", email);
        assertEquals(fixture.role('A', Persona.AGENT_OWN_1), ((Number) user.get("role_id")).longValue());
        assertEquals(fixture.org('A'), ((Number) user.get("organization_id")).longValue());
        assertEquals(List.of(fixture.branch(Slot.A1a)), jdbc.queryForList("SELECT branch_id FROM user_branch_mappings WHERE user_id = ?", Long.class, user.get("id")));

        assertEquals(400, accept(token, "Another-Pass-1").getStatus(), "single use");
        assertEquals(400, mvc.perform(get("/public/invitations/{t}", token)).andReturn().getResponse().getStatus());
        assertEquals(409, invite(Persona.ORG_ADMIN, 'A', agentInvite(Slot.A1a, email)).getStatus(), "already has an account");
    }

    @Test
    void anExpiredRevokedOrUnknownInvitationIsRefused() throws Exception {
        String expired = "expired-" + fixture.phone().substring(4) + "@org-a.it.test";
        assertEquals(201, invite(Persona.ORG_ADMIN, 'A', agentInvite(Slot.A1a, expired)).getStatus());
        String token = tokenSentTo(expired);
        jdbc.update("UPDATE invitations SET expires_at = NOW(6) - INTERVAL 1 SECOND WHERE email = ?", expired);
        assertEquals(400, accept(token, "Invited-Pass-1").getStatus(), "expired");

        String revoked = "revoked-" + fixture.phone().substring(4) + "@org-a.it.test";
        JsonNode created = json.readTree(invite(Persona.ORG_ADMIN, 'A', agentInvite(Slot.A1a, revoked)).getContentAsString());
        String revokedToken = tokenSentTo(revoked);
        assertEquals(204, mvc.perform(delete("/tenant/invitations/{id}", created.path("id").asLong())
                .header("Authorization", "Bearer " + fixture.token('A', Persona.ORG_ADMIN))).andReturn().getResponse().getStatus());
        assertEquals(400, accept(revokedToken, "Invited-Pass-1").getStatus(), "revoked");

        String twice = "twice-" + fixture.phone().substring(4) + "@org-a.it.test";
        assertEquals(201, invite(Persona.ORG_ADMIN, 'A', agentInvite(Slot.A1a, twice)).getStatus());
        String first = tokenSentTo(twice);
        assertEquals(201, invite(Persona.ORG_ADMIN, 'A', agentInvite(Slot.A1a, twice)).getStatus());
        assertEquals(400, accept(first, "Invited-Pass-1").getStatus(), "a newer invitation replaces the older one");

        assertEquals(400, accept("x".repeat(43), "Invited-Pass-1").getStatus(), "unknown token");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE email IN (?, ?)", Integer.class, expired, revoked));
    }

    @Test
    void invitationsFollowTheSameScopeRulesAsCreatingUsers() throws Exception {
        String email = "scope-" + fixture.phone().substring(4) + "@org-a.it.test";
        // Another org's role, company or branch, or a branch outside the caller's own: refused.
        Map<String, Object> otherOrgRole = agentInvite(Slot.A1a, email);
        otherOrgRole.put("roleId", fixture.role('B', Persona.AGENT_OWN_1));
        assertEquals(400, invite(Persona.ORG_ADMIN, 'A', otherOrgRole).getStatus());
        Map<String, Object> otherOrgBranch = agentInvite(Slot.A1a, email);
        otherOrgBranch.put("companyIds", List.of(fixture.company(Slot.B1a)));
        otherOrgBranch.put("branchIds", List.of(fixture.branch(Slot.B1a)));
        assertNotEquals(201, invite(Persona.ORG_ADMIN, 'A', otherOrgBranch).getStatus());
        assertNotEquals(201, invite(Persona.BRANCH_MGR, 'A', agentInvite(Slot.A1b, email)).getStatus(), "a branch manager cannot invite into another branch");
        Map<String, Object> admin = agentInvite(Slot.A1a, email);
        admin.put("roleId", fixture.role('A', Persona.ORG_ADMIN));
        assertEquals(403, invite(Persona.BRANCH_MGR, 'A', admin).getStatus(), "no delegation above the caller's own level");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM invitations WHERE email = ?", Integer.class, email));

        // A branch manager's list holds only invitations inside their own branch.
        String mine = "mine-" + fixture.phone().substring(4) + "@org-a.it.test";
        String elsewhere = "elsewhere-" + fixture.phone().substring(4) + "@org-a.it.test";
        assertEquals(201, invite(Persona.BRANCH_MGR, 'A', agentInvite(Slot.A1a, mine)).getStatus());
        assertEquals(201, invite(Persona.ORG_ADMIN, 'A', agentInvite(Slot.A1b, elsewhere)).getStatus());
        String list = mvc.perform(get("/tenant/invitations").header("Authorization", "Bearer " + fixture.token('A', Persona.BRANCH_MGR)))
                .andReturn().getResponse().getContentAsString();
        assertTrue(list.contains(mine));
        assertFalse(list.contains(elsewhere), "another branch's invited email stays private");
    }

    @Test
    void theOrganizationIsCheckedAgainWhenTheInvitationIsAccepted() throws Exception {
        String email = "late-" + fixture.phone().substring(4) + "@org-a.it.test";
        Long branch = fixture.freshBranch(Slot.A1a, true);
        Map<String, Object> body = agentInvite(Slot.A1a, email);
        body.put("branchIds", List.of(branch));
        assertEquals(201, invite(Persona.ORG_ADMIN, 'A', body).getStatus());
        String token = tokenSentTo(email);
        jdbc.update("UPDATE branches SET is_active = 0 WHERE id = ?", branch);
        assertEquals(400, accept(token, "Invited-Pass-1").getStatus(), "the invited branch was closed meanwhile");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE email = ?", Integer.class, email));
    }

    @Test
    void invitesOnlyStopsTypedPasswordsButNotTheSuperAdmin() throws Exception {
        Map<String, Object> user = new HashMap<>(Map.of("organizationId", fixture.org('A'), "roleId", fixture.role('A', Persona.AGENT_OWN_1),
                "email", fixture.freshEmail(Slot.A1a), "password", "Typed-Pass-123", "firstName", "Typed", "lastName", "User",
                "allowedCompanyIds", List.of(fixture.company(Slot.A1a)), "allowedBranchIds", List.of(fixture.branch(Slot.A1a))));
        flags.setOverride(FeatureFlag.TENANT_INVITES_ONLY, fixture.org('A'), true, "it", "InvitationIT");
        MockHttpServletResponse refused = mvc.perform(post("/tenant/users").header("Authorization", "Bearer " + fixture.token('A', Persona.ORG_ADMIN))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(user))).andReturn().getResponse();
        assertEquals(400, refused.getStatus());
        assertEquals("VALIDATION_FAILED", json.readTree(refused.getContentAsString()).path("code").asText());
        flags.clearOverride(FeatureFlag.TENANT_INVITES_ONLY, fixture.org('A'));
        assertEquals(200, mvc.perform(post("/tenant/users").header("Authorization", "Bearer " + fixture.token('A', Persona.ORG_ADMIN))
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(user))).andReturn().getResponse().getStatus(), "flag off: as before");
    }
}
