package com.leads.it;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.model.entity.User;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Module 03 P2 (Step 6.4) item 2: per-organization login security. Defaults keep today's behaviour; otpForAllUsers
 * sends the email code to every user; branchIpRestriction=false ignores the branches' trusted-IP lists.
 */
class OrgSecuritySettingsIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired JwtTokenProvider jwt;
    @Autowired jakarta.persistence.EntityManager em;
    private final ObjectMapper json = new ObjectMapper();

    private String login(String email) throws Exception {
        var r = mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON).with(req -> { req.setRemoteAddr("203.0.113.9"); return req; })
                .content(json.writeValueAsString(Map.of("email", email, "password", "Settings-Pass-1")))).andReturn().getResponse();
        return r.getStatus() + " " + r.getContentAsString();
    }

    private int putSettings(long org, String token, String body) throws Exception {
        return mvc.perform(put("/tenant/organizations/{id}/security-settings", org).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse().getStatus();
    }

    @Test
    void defaultsKeepTodaysLoginAndTheOptionsChangeIt() throws Exception {
        Map<String, Long> ids = fixture.disposableOrg("security");
        long org = ids.get("org");
        String agentEmail = jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, ids.get("agent"));
        jdbc.update("UPDATE users SET password = ? WHERE id = ?", encoder.encode("Settings-Pass-1"), ids.get("agent"));
        String adminToken = fixture.inTx(() -> jwt.generateToken(em.find(User.class, ids.get("admin"))));

        assertTrue(login(agentEmail).startsWith("200") && !login(agentEmail).contains("\"otpRequired\":true"), "default: no code for a normal user");

        // otpForAllUsers: every user gets the email code.
        assertEquals(200, putSettings(org, adminToken, "{\"otpForAllUsers\":true}"));
        String withOtp = login(agentEmail);
        assertTrue(withOtp.startsWith("200") && withOtp.contains("\"otpRequired\":true"), withOtp);
        assertEquals(json.readTree("{\"branchIpRestriction\":true,\"otpForAllUsers\":true,\"supportAccessEnabled\":true}"),
                json.readTree(jdbc.queryForObject("SELECT security_settings FROM organizations WHERE id = ?", String.class, org)));
        assertEquals(200, putSettings(org, adminToken, "{\"otpForAllUsers\":false}"));

        // A branch with IP restriction and no trusted IP: the agent is refused from an unknown IP ...
        jdbc.update("UPDATE branches SET ip_restriction_enabled = 1 WHERE id = ?", ids.get("branch"));
        jdbc.update("INSERT INTO branch_trusted_ips (branch_id, ip_address, label, is_active) VALUES (?, '198.51.100.1', 'office', 1)", ids.get("branch"));
        assertFalse(login(agentEmail).startsWith("200"), "today's branch IP restriction applies");
        // ... unless the organization turned branch IP restriction off.
        assertEquals(200, putSettings(org, adminToken, "{\"branchIpRestriction\":false}"));
        assertTrue(login(agentEmail).startsWith("200"), login(agentEmail));
    }

    @Test
    void onlyTheOrgAdminChangesSettings() throws Exception {
        Map<String, Long> ids = fixture.disposableOrg("security-admin");
        String agentToken = fixture.inTx(() -> jwt.generateToken(em.find(User.class, ids.get("agent"))));
        assertEquals(403, putSettings(ids.get("org"), agentToken, "{\"otpForAllUsers\":true}"));
        assertNull(jdbc.queryForObject("SELECT security_settings FROM organizations WHERE id = ?", String.class, ids.get("org")));
    }
}
