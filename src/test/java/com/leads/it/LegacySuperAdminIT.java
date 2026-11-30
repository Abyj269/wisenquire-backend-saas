package com.leads.it;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.User;
import com.leads.platform.LegacySuperAdmin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Step 6.7 (module 21 item 3): the legacy tenant-realm super-admin. Realm OFF: as before. Realm ON: shut out (login,
 * existing tokens, ROLE_SUPER_ADMIN, the isSuper bypass). Break-glass ON: back, and every login is audited.
 */
class LegacySuperAdminIT extends AbstractIntegrationTest {

    private static final String PASSWORD = "Legacy-Super-Pass-1";

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired LegacySuperAdmin legacy;
    @Autowired jakarta.persistence.EntityManager em;

    @AfterEach
    void restore() {
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
        legacy.setBreakGlassForTests(false);
    }

    /** A super-admin that signs in with a password only (not trusted, so no email code). */
    private String[] newSuperAdmin() {
        Long role = jdbc.queryForObject("SELECT role_id FROM users WHERE id = ?", Long.class, fixture.legacySuperAdmin());
        String email = "legacy-login-" + System.nanoTime() + "@it.test";
        jdbc.update("INSERT INTO users (is_active, is_super_admin, is_trusted_user, created_at, role_id, first_name, last_name, email, password) "
                + "VALUES (b'1', b'1', b'0', NOW(6), ?, 'Legacy', 'Login', ?, ?)", role, email, encoder.encode(PASSWORD));
        Long id = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        return new String[]{email, String.valueOf(id)};
    }

    private int login(String email) throws Exception {
        return mvc.perform(post("/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .with(r -> { r.setRemoteAddr("198.51.100." + (int) (Math.random() * 250 + 1)); return r; })
                        .content(json.writeValueAsString(Map.of("email", email, "password", PASSWORD))))
                .andReturn().getResponse().getStatus();
    }

    private int listOrganizations(String token) throws Exception {
        return mvc.perform(get("/tenant/organizations").header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
    }

    private String token() {
        return fixture.inTx(() -> jwt.generateToken(em.find(User.class, fixture.legacySuperAdmin())));
    }

    @Test
    void realmOffEverythingIsAsBefore() throws Exception {
        String[] su = newSuperAdmin();
        assertEquals(200, login(su[0]));
        assertEquals(200, listOrganizations(token()), "the bypass still works with the flag off");
    }

    @Test
    void realmOnShutsTheLegacySuperAdminOut() throws Exception {
        String[] su = newSuperAdmin();
        String token = token();
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        assertEquals(401, login(su[0]), "cannot sign in");
        assertEquals(401, listOrganizations(token), "an existing token stops working");
        assertEquals(401, mvc.perform(get("/auth/profile").header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus());
        assertEquals(401, mvc.perform(get("/leads").param("companyId", String.valueOf(fixture.company(com.leads.it.fixture.Slot.A1a)))
                .header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus(), "no tenant data through the old bypass");
    }

    @Test
    void breakGlassBringsItBackAndAuditsEveryLogin() throws Exception {
        String[] su = newSuperAdmin();
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        legacy.setBreakGlassForTests(true);
        assertEquals(200, login(su[0]));
        assertEquals(200, listOrganizations(token()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE entity_type = 'break-glass' AND actor_user_id = ?", Integer.class, Long.valueOf(su[1])));
    }

    @Test
    void ordinaryTenantUsersAreNotAffected() throws Exception {
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        assertEquals(200, mvc.perform(get("/auth/profile").header("Authorization", "Bearer " + fixture.token('A', com.leads.it.fixture.Persona.ORG_ADMIN)))
                .andReturn().getResponse().getStatus());
    }
}
