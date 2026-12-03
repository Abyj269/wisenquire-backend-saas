package com.leads.it;

import com.leads.it.fixture.Slot;
import com.leads.model.entity.*;
import com.leads.tenant.data.TenantDataMap;
import com.leads.tenant.data.TenantPurge;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Module 03 P2 (Step 6.4): the purge of a CANCELLED organization deletes exactly that organization's rows, in every
 * table, and nothing of any other organization; the dry run deletes nothing; audit_log is kept.
 */
class TenantPurgeIT extends AbstractIntegrationTest {

    @Autowired TenantPurge purge;
    @Autowired TenantDataMap map;
    @Autowired JdbcTemplate jdbc;

    private Map<String, Long> rowCounts() {
        Map<String, Long> counts = new TreeMap<>();
        for (String t : jdbc.queryForList("SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() AND table_type = 'BASE TABLE'", String.class)) {
            counts.put(t.toLowerCase(), jdbc.queryForObject("SELECT COUNT(*) FROM `" + t + "`", Long.class));
        }
        return counts;
    }

    private long cancelled(String label) {
        Map<String, Long> c = fixture.disposableOrg(label);
        long org = c.get("org");
        jdbc.update("UPDATE organizations SET status = 'CANCELLED', status_changed_at = NOW(6) - INTERVAL 31 DAY, deleted_at = NOW(6) - INTERVAL 31 DAY WHERE id = ?", org);
        return org;
    }

    @Test
    void aPurgeRemovesExactlyOneOrganizationAndNothingElse() {
        Map<String, Long> ids = fixture.disposableOrg("purge");
        long org = ids.get("org");
        jdbc.update("UPDATE organizations SET status = 'CANCELLED', deleted_at = NOW(6) - INTERVAL 31 DAY WHERE id = ?", org);
        Map<String, Long> before = rowCounts();

        // Dry run: counts only.
        TenantPurge.Report dry = purge.purge(org, true);
        Map<String, Long> afterDry = rowCounts();
        assertEquals(before.get("audit_log") + 1, afterDry.get("audit_log"), "the dry run is audited");
        afterDry.put("audit_log", before.get("audit_log"));
        assertEquals(before, afterDry, "a dry run deletes nothing");
        for (String t : new String[]{"organizations", "companies", "branches", "users", "roles", "role_permissions", "user_company_mappings",
                "user_branch_mappings", "customers", "leads", "whatsapp_configurations", "whatsapp_conversations", "broadcasts",
                "lead_statuses", "lead_sources", "feature_flag_overrides", "invitations", "organization_lifecycle_events"}) {
            assertTrue(dry.rows().getOrDefault(t, 0L) > 0, "planned rows in " + t + ": " + dry.rows());
        }
        assertEquals(2L, dry.rows().get("whatsapp_messages"), "the inbound message without a sender is found too");
        assertFalse(dry.rows().containsKey("audit_log"), "the audit trail is kept");

        // Real purge: every table loses exactly the planned rows, no more.
        TenantPurge.Report real = purge.purge(org, false);
        assertEquals(dry.rows(), real.rows());
        Map<String, Long> after = rowCounts();
        for (Map.Entry<String, Long> e : before.entrySet()) {
            String table = e.getKey();
            long expected = table.equals("audit_log") ? e.getValue() + 3 : e.getValue() - real.rows().getOrDefault(table, 0L);
            assertEquals(expected, after.get(table), "rows left in " + table);
        }
        assertEquals(0, purge.count(org).total(), "nothing of the organization is left");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM organizations WHERE id = ?", Integer.class, org));
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE organization_id = ?", Integer.class, org),
                "its audit records stay (the IT one + dry run + start + done)");

        // The shared organizations are untouched.
        for (Slot s : new Slot[]{Slot.A1a, Slot.B1a, Slot.S1a, Slot.P1a}) {
            assertTrue(fixture.exists(Organization.class, fixture.org(s.org())));
            assertTrue(fixture.exists(Lead.class, fixture.lead(s)));
            assertTrue(fixture.exists(WhatsAppMessage.class, fixture.message(s)));
            assertTrue(fixture.exists(Customer.class, fixture.customer(s)));
        }
    }

    @Test
    void anOrganizationThatIsNotCancelledIsNeverPurged() {
        long org = fixture.disposableOrg("active").get("org");
        assertThrows(IllegalStateException.class, () -> purge.purge(org, false));
        jdbc.update("UPDATE organizations SET status = 'CANCELLED' WHERE id = ?", org);
        assertThrows(IllegalStateException.class, () -> purge.purge(org, false), "no deleted_at yet");
        assertTrue(purge.count(org).total() > 0, "still all there");
    }

    /** Step 7.9: tax law keeps invoices for years; a held purge deletes nothing, an expired hold purges as before. */
    @Test
    void billingDocumentsHoldThePurgeUntilTheRetentionPeriodEnds() {
        long entity = jdbc.queryForObject("SELECT id FROM issuing_entities WHERE code = 'IN-MAIN'", Long.class);
        long held = cancelled("billing-held");
        jdbc.update("INSERT INTO invoices (organization_id, issuing_entity_id, status, currency, issue_date) VALUES (?, ?, 'ISSUED', 'INR', CURDATE() - INTERVAL 30 DAY)", held, entity);
        assertNotNull(purge.billingHoldUntil(held));
        TenantPurge.Report report = purge.purge(held, false);
        assertTrue(report.dryRun(), "held: reported like a dry run");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM organizations WHERE id = ?", Integer.class, held), "nothing deleted");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM invoices WHERE organization_id = ?", Integer.class, held));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE organization_id = ? AND action = 'SYSTEM tenant-purge held'", Integer.class, held));

        long old = cancelled("billing-expired");
        jdbc.update("INSERT INTO invoices (organization_id, issuing_entity_id, status, currency, issue_date) VALUES (?, ?, 'ISSUED', 'INR', CURDATE() - INTERVAL 9 YEAR)", old, entity);
        long draftOnly = cancelled("billing-draft");
        jdbc.update("INSERT INTO invoices (organization_id, issuing_entity_id, status, currency) VALUES (?, ?, 'DRAFT', 'INR')", draftOnly, entity);
        for (long o : new long[]{old, draftOnly}) {
            assertNull(purge.billingHoldUntil(o), "nothing to keep for org " + o);
            assertFalse(purge.purge(o, false).dryRun());
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM invoices WHERE organization_id = ?", Integer.class, o));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM organizations WHERE id = ?", Integer.class, o));
        }
    }

    @Test
    void theRealSchemaHasAnOrderAndEveryTenantTableIsCovered() {
        TenantDataMap.Plan plan = map.plan();
        assertEquals("organizations", plan.deleteOrder().get(plan.deleteOrder().size() - 1));
        for (String t : new String[]{"ai_call_usage", "ai_usage_counters", "document_sequences", "predefined_field_configs", "whatsapp_messages",
                "invitations", "organization_exports", "refresh_tokens", "invoices", "invoice_lines", "credit_notes", "credit_note_lines", "billing_profiles",
                "invoice_payments", "einvoice_records", "billing_reminders", "subscriptions"}) {
            assertTrue(plan.paths().containsKey(t), t + " is tenant data");
        }
        for (String t : new String[]{"feature_flags", "shedlock", "flyway_schema_history", "email_outbox", "email_suppressions", "csp_reports"}) {
            assertFalse(plan.paths().containsKey(t), t + " is platform data");
        }
        long purgedOrg = cancelled("schema");
        assertDoesNotThrow(() -> purge.purge(purgedOrg, false));
    }
}
