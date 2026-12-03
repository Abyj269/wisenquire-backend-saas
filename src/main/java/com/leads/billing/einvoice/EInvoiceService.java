package com.leads.billing.einvoice;

import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Module 22 P3 section 3.6 (Step 7.2 part B): after an invoice is issued (and that transaction has committed), registers
 * it with the e-invoicing provider when flag {@code billing.einvoice} is on for the organization AND the issuing entity
 * has einvoice_enabled. Hard rule 2: no transaction is open here; the provider is called between two plain statements.
 * Never fails the issue: a provider error is stored (FAILED) and the next call retries.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EInvoiceService {

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final EInvoiceProvider provider;
    private final Clock clock;

    /** The record, or null when e-invoicing does not apply to this invoice. */
    public Map<String, Object> afterIssue(long invoiceId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT i.*, e.einvoice_enabled, e.country AS entity_country FROM invoices i "
                + "JOIN issuing_entities e ON e.id = i.issuing_entity_id WHERE i.id = ?", invoiceId);
        if (rows.isEmpty()) return null;
        Map<String, Object> inv = new LinkedHashMap<>(rows.get(0));
        long org = ((Number) inv.get("organization_id")).longValue();
        if (!"IN".equals(inv.get("entity_country")) || !truthy(inv.get("einvoice_enabled")) || !flags.isOn(FeatureFlag.BILLING_EINVOICE, org)) return null;
        if (!"ISSUED".equals(inv.get("status")) && !"PAID".equals(inv.get("status"))) return null;
        List<Map<String, Object>> existing = jdbc.queryForList("SELECT * FROM einvoice_records WHERE invoice_id = ?", invoiceId);
        if (!existing.isEmpty() && "REGISTERED".equals(existing.get(0).get("status"))) return existing.get(0);
        inv.put("lines", jdbc.queryForList("SELECT * FROM invoice_lines WHERE invoice_id = ? ORDER BY line_no", invoiceId));

        EInvoiceProvider.Result r;
        try {
            r = provider.register(inv); // outside any transaction (hard rule 2)
        } catch (RuntimeException e) {
            log.warn("[EINVOICE] invoice {}: provider {} failed: {}", invoiceId, provider.name(), e.getClass().getSimpleName());
            r = new EInvoiceProvider.Result(EInvoiceProvider.Status.FAILED, null, null, null, null, "The e-invoicing provider failed: " + e.getClass().getSimpleName());
        }
        String error = r.error() == null ? null : r.error().length() > 500 ? r.error().substring(0, 500) : r.error();
        LocalDateTime now = LocalDateTime.now(clock);
        jdbc.update("INSERT INTO einvoice_records (invoice_id, provider, status, irn, ack_no, ack_date, signed_qr, error, attempts) VALUES (?,?,?,?,?,?,?,?,1) "
                        + "ON DUPLICATE KEY UPDATE provider = VALUES(provider), status = VALUES(status), irn = VALUES(irn), ack_no = VALUES(ack_no), "
                        + "ack_date = VALUES(ack_date), signed_qr = VALUES(signed_qr), error = VALUES(error), attempts = attempts + 1, updated_at = ?",
                invoiceId, provider.name(), r.status().name(), r.irn(), r.ackNo(), r.ackDate(), r.signedQrCode(), error, now);
        return jdbc.queryForMap("SELECT * FROM einvoice_records WHERE invoice_id = ?", invoiceId);
    }

    private static boolean truthy(Object o) {
        return o instanceof Boolean b ? b : o instanceof Number n && n.intValue() != 0;
    }
}
