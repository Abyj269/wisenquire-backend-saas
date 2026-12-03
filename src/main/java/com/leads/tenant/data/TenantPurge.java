package com.leads.tenant.data;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.storage.FileStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;

/**
 * Module 03 P2 (Step 6.4) item 3: hard delete of one CANCELLED organization's data, in foreign-key order
 * ({@link TenantDataMap}). Only the tenant-lifecycle job calls it, 30 days after {@code deleted_at}.
 *
 * <ul>
 *   <li><b>Dry run</b> (the default, {@code tenant.purge.mode=DRY_RUN}): counts what would be deleted, per table, and
 *       records it in {@code audit_log}; nothing is deleted.</li>
 *   <li><b>Real run</b>: an audit record with the counts first, then deletes in batches of 1,000 rows, each in its own
 *       short transaction (so a large tenant never holds one huge transaction, and a stopped run can simply run again).
 *       Foreign-key checks stay ON: if another organization's row still pointed at this organization's data, the
 *       delete fails and the purge stops instead of breaking the other organization. The organization row goes last;
 *       the files under {@code org/{id}/} are deleted after the database, with no transaction open.</li>
 * </ul>
 * {@code audit_log} is never deleted: the purge's own records stay.
 * <p>Module 22 (Step 7.9): an organization with issued invoices or credit notes is <b>held</b> until
 * {@code tenant.purge.billing-retention-years} (default 8: India GST and UAE VAT keep tax records for at least 6 and
 * 5 years) after its last billing document; a held real run deletes nothing and records "held" in the audit log.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantPurge {

    /** Kept by the purge (the audit trail outlives the tenant). */
    static final Set<String> KEPT = Set.of("audit_log");
    static final int BATCH = 1_000;

    public record Report(long organizationId, boolean dryRun, Map<String, Long> rows, long total) { }

    private final TenantDataMap map;
    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager transactions;
    private final ObjectMapper json;
    private final FileStore files;
    private final java.time.Clock clock;

    @org.springframework.beans.factory.annotation.Value("${tenant.purge.billing-retention-years:8}")
    private int billingRetentionYears = 8;

    /**
     * The date until which the organization's billing documents must be kept (its last issued invoice or credit note
     * plus the retention period), or null when nothing holds the purge. Years: measured in India time (the default
     * issuing entity's timezone); a day either way does not matter here.
     */
    public java.time.LocalDate billingHoldUntil(long organizationId) {
        java.time.LocalDate last = jdbc.queryForObject("SELECT MAX(d) FROM (SELECT MAX(issue_date) AS d FROM invoices WHERE organization_id = ? AND status <> 'DRAFT' "
                + "UNION ALL SELECT MAX(issue_date) FROM credit_notes WHERE organization_id = ?) x", java.time.LocalDate.class, organizationId, organizationId);
        if (last == null) return null;
        java.time.LocalDate until = last.plusYears(billingRetentionYears);
        return until.isAfter(java.time.LocalDate.now(clock.withZone(java.time.ZoneId.of("Asia/Kolkata")))) ? until : null;
    }

    /** What a purge of the organization would delete, per table (tables with no rows left out). */
    public Report count(long organizationId) {
        TenantDataMap.Plan plan = map.plan();
        Map<String, Long> rows = new LinkedHashMap<>();
        long total = 0;
        for (String table : plan.deleteOrder()) {
            if (KEPT.contains(table)) continue;
            Long n = jdbc.queryForObject("SELECT COUNT(*) FROM " + plan.paths().get(table).fromWhere(), Long.class, organizationId);
            if (n != null && n > 0) { rows.put(table, n); total += n; }
        }
        return new Report(organizationId, true, rows, total);
    }

    /**
     * Purges the organization (only when it is CANCELLED with a deleted_at). {@code dryRun}: count and audit only.
     */
    public Report purge(long organizationId, boolean dryRun) {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("The purge runs its own short transactions; call it with none open.");
        List<Map<String, Object>> org = jdbc.queryForList("SELECT status, deleted_at FROM organizations WHERE id = ?", organizationId);
        if (org.isEmpty()) return new Report(organizationId, dryRun, Map.of(), 0);
        if (!"CANCELLED".equals(org.get(0).get("status")) || org.get(0).get("deleted_at") == null)
            throw new IllegalStateException("Only a CANCELLED organization with deleted_at can be purged.");

        Report planned = count(organizationId);
        java.time.LocalDate hold = dryRun ? null : billingHoldUntil(organizationId);
        if (hold != null) {
            Map<String, Object> held = new LinkedHashMap<>(planned.rows());
            held.put("heldUntil", hold.toString());
            audit(organizationId, "SYSTEM tenant-purge held", held, planned.total());
            log.info("[TENANT PURGE] org {} held until {}: issued invoices / credit notes must be kept; nothing deleted", organizationId, hold);
            return new Report(organizationId, true, planned.rows(), planned.total());
        }
        audit(organizationId, dryRun ? "SYSTEM tenant-purge dry-run" : "SYSTEM tenant-purge start", planned.rows(), planned.total());
        if (dryRun) {
            log.info("[TENANT PURGE] dry run for org {}: {} rows in {} tables would be deleted", organizationId, planned.total(), planned.rows().size());
            return planned;
        }

        TenantDataMap.Plan plan = map.plan();
        TransactionTemplate tx = new TransactionTemplate(transactions);
        for (TenantDataMap.Link l : plan.nullBeforeDelete()) {
            TenantDataMap.TablePath p = plan.paths().get(l.table());
            tx.executeWithoutResult(s -> jdbc.update("UPDATE " + TenantDataMap.q(l.table()) + " SET " + TenantDataMap.q(l.column())
                    + " = NULL WHERE " + inSelf(p), organizationId));
        }
        Map<String, Long> deleted = new LinkedHashMap<>();
        long total = 0;
        for (String table : plan.deleteOrder()) {
            if (KEPT.contains(table)) continue;
            long n = deleteAll(plan.paths().get(table), organizationId, tx);
            if (n > 0) { deleted.put(table, n); total += n; }
        }
        audit(organizationId, "SYSTEM tenant-purge done", deleted, total);
        try {
            files.deletePrefix("org/" + organizationId + "/");
        } catch (RuntimeException e) {
            log.warn("[TENANT PURGE] org {}: database purged, file deletion failed (run again later): {}", organizationId, e.getMessage());
        }
        log.info("[TENANT PURGE] org {} purged: {} rows in {} tables", organizationId, total, deleted.size());
        return new Report(organizationId, false, deleted, total);
    }

    private long deleteAll(TenantDataMap.TablePath p, long organizationId, TransactionTemplate tx) {
        long total = 0;
        if (p.primaryKey().size() == 1) {
            String pk = TenantDataMap.q(p.primaryKey().get(0));
            while (true) {
                List<Object> ids = jdbc.queryForList("SELECT t0." + pk + " FROM " + p.fromWhere() + " LIMIT " + BATCH, Object.class, organizationId);
                if (ids.isEmpty()) return total;
                String in = String.join(",", Collections.nCopies(ids.size(), "?"));
                Integer n = tx.execute(s -> jdbc.update("DELETE FROM " + TenantDataMap.q(p.table()) + " WHERE " + pk + " IN (" + in + ")", ids.toArray()));
                total += n == null ? 0 : n;
                if (ids.size() < BATCH) return total;
            }
        }
        // Composite or no primary key (join tables such as user_company_mappings): one multi-table delete.
        Integer n = tx.execute(s -> jdbc.update("DELETE t0 FROM " + p.fromWhere(), organizationId));
        return n == null ? 0 : n;
    }

    /** "the table's rows of this organization" as a WHERE condition on the bare table (for UPDATE). */
    private static String inSelf(TenantDataMap.TablePath p) {
        if (p.hops().isEmpty()) return TenantDataMap.q("id") + " = ?";
        if (p.primaryKey().size() != 1) throw new IllegalStateException("Cannot null a link in " + p.table() + " (no single primary key)");
        String pk = TenantDataMap.q(p.primaryKey().get(0));
        return pk + " IN (SELECT x.id FROM (SELECT t0." + pk + " AS id FROM " + p.fromWhere() + ") x)";
    }

    private void audit(long organizationId, String action, Map<String, ?> rows, long total) {
        String after;
        try {
            after = json.writeValueAsString(Map.of("total", total, "rows", rows));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            after = "{\"total\":" + total + "}";
        }
        String body = after;
        new TransactionTemplate(transactions).executeWithoutResult(s -> jdbc.update(
                "INSERT INTO audit_log (organization_id, actor_user_id, action, entity_type, entity_id, after_json, outcome, http_status) "
                        + "VALUES (?, NULL, ?, 'organization', ?, ?, 'SUCCESS', 200)", organizationId, action, String.valueOf(organizationId), body));
    }
}
