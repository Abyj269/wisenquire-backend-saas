package com.leads.it;

import com.leads.billing.BillingService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Module 22 (2026-12-08, found on the local review database): two first loads of Plan &amp; Billing for a new
 * organization raced. The loser's INSERT IGNORE was skipped as a duplicate and its plain read used the snapshot taken
 * before the winner committed, so GET /billing/profile failed with "Incorrect result size: expected 1, actual 0".
 */
class BillingProfileRaceIT extends AbstractIntegrationTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired BillingService billing;
    @Autowired PlatformTransactionManager txm;
    @Autowired DataSource dataSource;

    @Test
    void aProfileCreatedByAConcurrentRequestIsReturnedNotAnError() throws Exception {
        long org = fixture.disposableOrg("profile-race").get("org");
        jdbc.update("DELETE FROM billing_profiles WHERE organization_id = ?", org);
        long entity = jdbc.queryForObject("SELECT id FROM issuing_entities WHERE code = 'IN-MAIN'", Long.class);

        Map<String, Object> answer = new TransactionTemplate(txm).execute(status -> {
            // This request's snapshot starts here and sees no profile ...
            assertTrue(jdbc.queryForList("SELECT * FROM billing_profiles WHERE organization_id = ?", org).isEmpty());
            // ... then the other request creates and commits it.
            try (Connection other = dataSource.getConnection()) {
                other.setAutoCommit(true);
                try (PreparedStatement ps = other.prepareStatement(
                        "INSERT INTO billing_profiles (organization_id, issuing_entity_id, legal_name, country) VALUES (?, ?, 'Created by the other request', 'IN')")) {
                    ps.setLong(1, org);
                    ps.setLong(2, entity);
                    ps.executeUpdate();
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return billing.profile(org);
        });

        assertNotNull(answer);
        assertEquals("Created by the other request", answer.get("legal_name"), "the committed row, not an error");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM billing_profiles WHERE organization_id = ?", org);
        assertEquals(1, rows.size());
    }
}
