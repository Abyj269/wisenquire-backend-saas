package com.leads.billing.payment;

import com.leads.billing.BillingRules;
import com.leads.billing.BillingService;
import com.leads.entitlement.PlanEntitlements;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.platform.PlatformAudit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Module 22 P3 section 3.7 (Step 7.2 part B): payments against issued invoices and the subscription status they drive.
 * <ul>
 *   <li>A payment (manual bank transfer or a gateway webhook) is applied in one short transaction with the invoice row
 *   locked: same currency, never more than is still owed, one per (provider, reference). The invoice becomes PAID when
 *   nothing is left.</li>
 *   <li>Lifecycle (D6): when an organization in PAST_DUE has no overdue invoice left, it and its subscription go back to
 *   ACTIVE. A failed payment, or an invoice still unpaid after its due date ({@link BillingReminderJob}), moves it to
 *   PAST_DUE only with flag {@code billing.dunning}; the module 03 lifecycle job then applies the grace period and the
 *   suspension.</li>
 *   <li>Webhooks are stored once in payment_events (a replay does nothing); the tenant is found from the invoice the
 *   gateway refers to. An event that does not match is kept with its error (200, so the gateway stops retrying).</li>
 * </ul>
 */
@Slf4j
@Service
public class PaymentService {

    static final int MAX_WEBHOOK_BYTES = 256 * 1024;

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final PlanEntitlements entitlements;
    private final PlatformAudit audit;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Map<String, PaymentGateway> gateways;
    private final com.leads.billing.checkout.PlanActivation planActivation;

    public PaymentService(JdbcTemplate jdbc, FeatureFlags flags, PlanEntitlements entitlements, PlatformAudit audit, Clock clock,
                          PlatformTransactionManager transactions, List<PaymentGateway> gateways,
                          com.leads.billing.checkout.PlanActivation planActivation) {
        this.planActivation = planActivation;
        this.jdbc = jdbc;
        this.flags = flags;
        this.entitlements = entitlements;
        this.audit = audit;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
        this.gateways = gateways.stream().collect(Collectors.toMap(g -> g.provider().toLowerCase(Locale.ROOT), Function.identity()));
    }

    public record ManualPayment(BigDecimal amount, String currency, String reference, LocalDate paidOn, String note) { }

    /** What a webhook did (for the log and tests). */
    public enum Outcome { APPLIED, REPLAY, IGNORED, REJECTED, PAST_DUE }

    // ================================================================= manual payments

    /** A FINANCE user records money received for an invoice (bank transfer). Audited. */
    @Transactional
    public Map<String, Object> recordManual(long actor, long invoiceId, ManualPayment p) {
        if (p == null) throw validation("A body is required.");
        Map<String, Object> inv = lockInvoice(invoiceId);
        String reference = p.reference() == null ? "" : p.reference().trim();
        if (reference.length() < 3 || reference.length() > 100) throw validation("Give the bank or payment reference (3 to 100 characters).");
        LocalDate today = today(inv);
        LocalDate paidOn = p.paidOn() == null ? today : p.paidOn();
        if (paidOn.isAfter(today)) throw validation("The payment date cannot be in the future (" + today + " for the issuing entity).");
        long payment = apply(inv, ManualGateway.PROVIDER, reference, p.amount(), p.currency(), paidOn, null, actor, trim(p.note(), 255));
        long org = ((Number) inv.get("organization_id")).longValue();
        audit.record(org, actor, "POST /platform/billing/invoices/{id}/payments", "invoice-payment", payment,
                Map.of("invoice", String.valueOf(inv.get("number")), "amount", p.amount(), "reference", reference));
        return payment(payment);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> payments(long invoiceId) {
        if (jdbc.queryForList("SELECT id FROM invoices WHERE id = ?", invoiceId).isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Invoice not found.");
        return jdbc.queryForList("SELECT * FROM invoice_payments WHERE invoice_id = ? ORDER BY id", invoiceId);
    }

    /** The newest webhook events (payloads left out); {@code org} null = every organization. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> events(Long org, Integer limit) {
        int n = limit == null ? 100 : Math.max(1, Math.min(500, limit));
        String cols = "id, provider, event_id, event_type, invoice_ref, invoice_id, organization_id, amount, currency, received_at, processed_at, error";
        return org == null
                ? jdbc.queryForList("SELECT " + cols + " FROM payment_events ORDER BY id DESC LIMIT " + n)
                : jdbc.queryForList("SELECT " + cols + " FROM payment_events WHERE organization_id = ? ORDER BY id DESC LIMIT " + n, org);
    }

    // ================================================================= webhooks

    /**
     * A gateway webhook: 404 for an unknown provider or one without webhooks, 401 for a bad signature (nothing stored),
     * otherwise stored once and applied. No external call happens here.
     */
    public Outcome webhook(String provider, Map<String, String> headers, byte[] body) {
        PaymentGateway gateway = provider == null ? null : gateways.get(provider.toLowerCase(Locale.ROOT));
        if (gateway == null || !gateway.acceptsWebhooks()) throw new ApiException(ErrorCode.NOT_FOUND, "Unknown payment provider.");
        if (body == null || body.length == 0) throw validation("An empty webhook body.");
        if (body.length > MAX_WEBHOOK_BYTES) throw new ApiException(ErrorCode.PAYLOAD_TOO_LARGE, "The webhook body is too large.");
        PaymentGateway.Event e;
        try {
            e = gateway.parse(headers, body);
        } catch (PaymentGateway.InvalidSignature ex) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED, "The webhook signature is missing or wrong.");
        } catch (RuntimeException ex) {
            throw validation("The webhook body could not be read.");
        }
        if (e == null || e.eventId() == null || e.eventId().isBlank() || e.eventId().length() > 100) throw validation("The event has no id.");
        String key = gateway.provider().toLowerCase(Locale.ROOT);
        Outcome out = tx.execute(s -> store(key, e, new String(body, StandardCharsets.UTF_8)));
        log.info("[BILLING WEBHOOK] provider={} event={} type={} outcome={}", key, e.eventId(), e.type(), out);
        return out;
    }

    private Outcome store(String provider, PaymentGateway.Event e, String payload) {
        int inserted = jdbc.update("INSERT IGNORE INTO payment_events (provider, event_id, event_type, invoice_ref, amount, currency, payload) VALUES (?,?,?,?,?,?,?)",
                provider, e.eventId(), e.type() == null ? "OTHER" : e.type().name(), trim(e.invoiceRef(), 40), e.amount(),
                e.currency() == null ? null : trim(e.currency().toUpperCase(Locale.ROOT), 3), payload);
        if (inserted == 0) return Outcome.REPLAY;
        long eventRow = jdbc.queryForObject("SELECT id FROM payment_events WHERE provider = ? AND event_id = ?", Long.class, provider, e.eventId());
        if (e.type() == null || e.type() == PaymentGateway.EventType.OTHER) return done(eventRow, null, null, null, Outcome.IGNORED);

        List<Map<String, Object>> found = findInvoice(e.invoiceRef());
        if (found.size() != 1) return done(eventRow, null, null, found.isEmpty() ? "Unknown invoice." : "The invoice number is ambiguous.", Outcome.REJECTED);
        Map<String, Object> inv = found.get(0);
        long invoiceId = ((Number) inv.get("id")).longValue();
        long org = ((Number) inv.get("organization_id")).longValue();

        if (e.type() == PaymentGateway.EventType.PAYMENT_FAILED) {
            boolean moved = flags.isOn(FeatureFlag.BILLING_DUNNING, org) && markPastDue(org, "payment failed (" + provider + ")");
            return done(eventRow, invoiceId, org, null, moved ? Outcome.PAST_DUE : Outcome.IGNORED);
        }
        String reference = e.paymentReference() == null || e.paymentReference().isBlank() ? e.eventId() : e.paymentReference().trim();
        try {
            apply(inv, provider, reference, e.amount(), e.currency(), e.paidOn() == null ? today(inv) : e.paidOn(), eventRow, null, null);
        } catch (ApiException ex) { // wrong amount / currency / already paid: kept with the reason, nothing applied
            return done(eventRow, invoiceId, org, ex.getMessage(), Outcome.REJECTED);
        }
        return done(eventRow, invoiceId, org, null, Outcome.APPLIED);
    }

    private Outcome done(long eventRow, Long invoiceId, Long org, String error, Outcome outcome) {
        jdbc.update("UPDATE payment_events SET invoice_id = ?, organization_id = ?, processed_at = ?, error = ? WHERE id = ?",
                invoiceId, org, LocalDateTime.now(clock), trim(error, 255), eventRow);
        return outcome;
    }

    // ================================================================= the payment itself

    /** Applies one payment to a locked invoice; the invoice row must be locked by the caller's transaction. */
    private long apply(Map<String, Object> inv, String provider, String reference, BigDecimal amount, String currency, LocalDate paidOn,
                       Long eventRow, Long actor, String note) {
        long invoiceId = ((Number) inv.get("id")).longValue();
        long org = ((Number) inv.get("organization_id")).longValue();
        String status = (String) inv.get("status");
        if ("PAID".equals(status)) throw new ApiException(ErrorCode.CONFLICT, "The invoice is already paid.");
        if (!"ISSUED".equals(status)) throw new ApiException(ErrorCode.CONFLICT, "Only an issued invoice can be paid (this one is " + status + ").");
        if (amount == null || amount.signum() <= 0) throw validation("The amount must be above 0.");
        BigDecimal paid = BillingRules.money(amount);
        if (paid.compareTo(amount) != 0) throw validation("The amount has at most 2 decimals.");
        String cur = currency == null ? null : currency.trim().toUpperCase(Locale.ROOT);
        if (!inv.get("currency").equals(cur)) throw validation("The invoice is in " + inv.get("currency") + ", not " + currency + ".");
        BigDecimal due = BillingService.balanceDue(inv);
        if (paid.compareTo(due) > 0) throw validation("Only " + due + " " + cur + " is still owed on this invoice.");
        if (!jdbc.queryForList("SELECT id FROM invoice_payments WHERE provider = ? AND reference = ?", provider, reference).isEmpty())
            throw new ApiException(ErrorCode.CONFLICT, "A payment with this reference is already recorded.");
        LocalDateTime now = LocalDateTime.now(clock);
        jdbc.update("INSERT INTO invoice_payments (invoice_id, organization_id, provider, reference, amount, currency, paid_on, payment_event_id, recorded_by, note) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?)", invoiceId, org, provider, reference, paid, cur, paidOn, eventRow, actor, note);
        long id = jdbc.queryForObject("SELECT id FROM invoice_payments WHERE provider = ? AND reference = ?", Long.class, provider, reference);
        boolean settled = paid.compareTo(due) == 0;
        jdbc.update("UPDATE invoices SET paid_total = paid_total + ?, status = ?, paid_at = ?, updated_at = ? WHERE id = ?",
                paid, settled ? "PAID" : "ISSUED", settled ? now : null, now, invoiceId);
        if (settled) {
            reactivateIfClear(org);
            // Owner 2026-12-07: the invoice of a plan the tenant chose (manual checkout) switches the plan once paid.
            planActivation.onInvoicePaid(org, invoiceId);
        }
        return id;
    }

    /**
     * PAST_DUE -> ACTIVE (organization and subscription) once no issued invoice of the organization is unpaid after its
     * due date (each in its issuing entity's timezone). Nothing happens for any other status.
     */
    boolean reactivateIfClear(long org) {
        if (!"PAST_DUE".equals(orgStatus(org))) return false;
        if (overdue(org) > 0) return false;
        LocalDateTime now = LocalDateTime.now(clock);
        int changed = jdbc.update("UPDATE organizations SET status = 'ACTIVE', status_changed_at = ? WHERE id = ? AND status = 'PAST_DUE'", now, org);
        jdbc.update("UPDATE subscriptions SET status = 'ACTIVE', updated_at = ? WHERE organization_id = ? AND status = 'PAST_DUE'", now, org);
        entitlements.evict(org);
        if (changed > 0) log.info("[BILLING] organization {} paid: PAST_DUE -> ACTIVE", org);
        return changed > 0;
    }

    /**
     * ACTIVE -> PAST_DUE (organization and subscription). The caller checks flag billing.dunning. The lifecycle job sends
     * PAYMENT_FAILED and applies the 7-day grace and the suspension. Trial, suspended and cancelled organizations are left.
     */
    public boolean markPastDue(long org, String why) {
        LocalDateTime now = LocalDateTime.now(clock);
        int changed = jdbc.update("UPDATE organizations SET status = 'PAST_DUE', status_changed_at = ? WHERE id = ? AND status = 'ACTIVE'", now, org);
        if (changed == 0) return false;
        jdbc.update("UPDATE subscriptions SET status = 'PAST_DUE', updated_at = ? WHERE organization_id = ? AND status = 'ACTIVE'", now, org);
        entitlements.evict(org);
        log.info("[BILLING] organization {} -> PAST_DUE: {}", org, why);
        return true;
    }

    /** Issued invoices of the organization with money owed after their due date. */
    public int overdue(long org) {
        int n = 0;
        for (Map<String, Object> inv : jdbc.queryForList("SELECT i.*, e.timezone FROM invoices i JOIN issuing_entities e ON e.id = i.issuing_entity_id "
                + "WHERE i.organization_id = ? AND i.status = 'ISSUED' AND i.due_date IS NOT NULL", org)) {
            LocalDate today = LocalDate.now(clock.withZone(ZoneId.of((String) inv.get("timezone"))));
            if (BillingService.balanceDue(inv).signum() > 0 && today.isAfter(toDate(inv.get("due_date")))) n++;
        }
        return n;
    }

    // ================================================================= helpers

    /**
     * The invoice a gateway event refers to, locked: {@code inv_<id>} (what WiseNquire sends as the gateway's receipt /
     * order reference) or the invoice number when it is unique (two issuing entities may use the same series).
     */
    private List<Map<String, Object>> findInvoice(String ref) {
        if (ref == null || ref.isBlank()) return List.of();
        String r = ref.trim();
        if (r.matches("inv_[0-9]{1,18}"))
            return jdbc.queryForList("SELECT * FROM invoices WHERE id = ? AND status <> 'DRAFT' FOR UPDATE", Long.parseLong(r.substring(4)));
        return jdbc.queryForList("SELECT * FROM invoices WHERE number = ? AND status <> 'DRAFT' FOR UPDATE", r);
    }

    /** The reference to give a gateway for an invoice (its receipt / order id); see {@link #findInvoice}. */
    public static String gatewayReference(long invoiceId) { return "inv_" + invoiceId; }

    private Map<String, Object> lockInvoice(long id) {
        List<Map<String, Object>> inv = jdbc.queryForList("SELECT * FROM invoices WHERE id = ? FOR UPDATE", id);
        if (inv.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Invoice not found.");
        return inv.get(0);
    }

    private LocalDate today(Map<String, Object> inv) {
        String tz = jdbc.queryForObject("SELECT timezone FROM issuing_entities WHERE id = ?", String.class, inv.get("issuing_entity_id"));
        return LocalDate.now(clock.withZone(ZoneId.of(tz)));
    }

    private String orgStatus(long org) {
        List<String> s = jdbc.queryForList("SELECT status FROM organizations WHERE id = ?", String.class, org);
        return s.isEmpty() ? null : s.get(0);
    }

    private Map<String, Object> payment(long id) {
        return new LinkedHashMap<>(jdbc.queryForMap("SELECT p.*, i.status AS invoice_status, i.paid_total, i.gross_total, i.credited_total "
                + "FROM invoice_payments p JOIN invoices i ON i.id = p.invoice_id WHERE p.id = ?", id));
    }

    static LocalDate toDate(Object o) {
        if (o instanceof LocalDate d) return d;
        if (o instanceof java.sql.Date d) return d.toLocalDate();
        return LocalDate.parse(String.valueOf(o));
    }

    private static String trim(String s, int max) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static ApiException validation(String m) { return new ApiException(ErrorCode.VALIDATION_FAILED, m); }
}
