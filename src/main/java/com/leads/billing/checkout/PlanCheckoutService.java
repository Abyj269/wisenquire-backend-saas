package com.leads.billing.checkout;

import com.leads.billing.BillingRules;
import com.leads.billing.BillingService;
import com.leads.billing.einvoice.EInvoiceService;
import com.leads.billing.jobs.BillingMail;
import com.leads.mail.MailTemplate;
import com.leads.entitlement.PlanEntitlements;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.platform.PlatformAudit;
import com.leads.platform.PlatformTokens;
import com.leads.service.TenantAccess;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module 22 P3 (owner decision 2026-12-07): manual checkout, behind flag {@code billing.manual_checkout}.
 * <ol>
 *   <li>An org admin chooses a published plan and a cycle: an invoice is issued at once (GST / VAT as usual) and a
 *   plan request is opened. Allowed in every tenant state (an ended trial or a past-due tenant must be able to pay),
 *   like the data export.</li>
 *   <li>The tenant pays by bank transfer / UPI to the issuing entity's details and may type the reference.</li>
 *   <li>A FINANCE user records the payment ({@code POST /platform/billing/invoices/{id}/payments}); the fully paid
 *   invoice switches the plan ({@link PlanActivation}).</li>
 * </ol>
 * One open request per organization: choosing again replaces it and voids its unpaid invoice. Organization scope
 * through {@link TenantAccess}; the request id never comes from the caller.
 */
@Slf4j
@Service
public class PlanCheckoutService {

    static final int DUE_DAYS = 7;

    private final TenantAccess access;
    private final FeatureFlags flags;
    private final BillingService billing;
    private final PlanEntitlements entitlements;
    private final EInvoiceService einvoice;
    private final BillingMail mail;
    private final PlatformAudit audit;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final String publicUrl;

    public PlanCheckoutService(TenantAccess access, FeatureFlags flags, BillingService billing, PlanEntitlements entitlements, EInvoiceService einvoice,
                               BillingMail mail, PlatformAudit audit, JdbcTemplate jdbc, PlatformTransactionManager transactions, Clock clock,
                               @Value("${app.public-url:http://localhost:4200}") String publicUrl) {
        this.access = access;
        this.flags = flags;
        this.billing = billing;
        this.entitlements = entitlements;
        this.einvoice = einvoice;
        this.mail = mail;
        this.audit = audit;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
        this.publicUrl = publicUrl;
    }

    public record ChooseRequest(String planCode, String billingCycle) { }

    public record ReferenceRequest(String reference) { }

    public record PaymentDetails(String bankAccountName, String bankName, String bankAccountNumber, String bankIfsc, String bankIban,
                                 String bankSwift, String upiId, String paymentNote) { }

    // ================================================================= tenant

    /** Whether manual checkout is on for the organization (the plans page shows the choose buttons). */
    public boolean enabled(long organizationId) { return flags.isOn(FeatureFlag.BILLING_MANUAL_CHECKOUT, organizationId); }

    /** The open request (or null) with its invoice and where to pay. Readers of the billing page may see it. */
    @Transactional(readOnly = true)
    public Map<String, Object> current(Long organizationId) {
        long org = required(organizationId);
        access.organization(org);
        return state(org);
    }

    /**
     * The page state, without an access check: the writes below have already checked the org admin with
     * {@code organizationAdminAnyStatus}; calling {@link #current} there would apply the status policy to the POST and
     * refuse an ended trial after its invoice was issued.
     */
    private Map<String, Object> state(long org) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled(org));
        Map<String, Object> open = openRequest(org, false);
        out.put("request", open == null ? null : view(open));
        out.put("paymentDetails", open == null ? null : paymentDetails(((Number) open.get("invoice_id")).longValue()));
        return out;
    }

    /** Chooses a plan: issues its invoice and opens the request (replacing an unpaid open one). */
    public Map<String, Object> choose(Long organizationId, ChooseRequest body) {
        long org = required(organizationId);
        access.organizationAdminAnyStatus(org);
        requireEnabled(org);
        if (body == null) throw PlanCheckoutRules.validation("A body is required.");
        String code = PlanCheckoutRules.planCode(body.planCode());
        PlanCheckoutRules.Cycle cycle = PlanCheckoutRules.cycle(body.billingCycle());
        if (!flags.isOn(FeatureFlag.BILLING_INVOICING, org))
            throw new ApiException(ErrorCode.FEATURE_DISABLED, "Online plan changes are not available yet. Contact your account manager.");
        long actor = access.actor().getId();

        long invoiceId = tx.execute(t -> {
            jdbc.queryForObject("SELECT id FROM organizations WHERE id = ? FOR UPDATE", Long.class, org); // one choice at a time per org
            List<Map<String, Object>> plans = jdbc.queryForList("SELECT id, name FROM plans WHERE code = ? AND is_public = b'1' AND is_draft = b'0' "
                    + "AND code NOT IN ('TRIAL', 'LEGACY')", code);
            if (plans.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Plan not found.");
            long planId = ((Number) plans.get(0).get("id")).longValue();
            if (code.equals(entitlements.resolve(org).planCode())) throw new ApiException(ErrorCode.CONFLICT, "This is already your plan.");
            Map<String, Object> profile = billing.profile(org);
            if ("IN".equals(profile.get("country")) && blank(profile.get("state_code")) && blank(profile.get("gstin")))
                throw PlanCheckoutRules.validation("Complete your billing details (GST state or GSTIN) before choosing a plan.");
            String currency = jdbc.queryForObject("SELECT default_currency FROM issuing_entities WHERE id = ?", String.class, profile.get("issuing_entity_id"));
            List<BigDecimal> price = jdbc.queryForList("SELECT " + (cycle == PlanCheckoutRules.Cycle.YEARLY ? "price_yearly" : "price_monthly")
                    + " FROM plan_prices WHERE plan_id = ? AND currency = ? AND valid_from <= ? ORDER BY valid_from DESC LIMIT 1",
                    BigDecimal.class, planId, currency, LocalDateTime.now(clock));
            if (price.isEmpty() || price.get(0) == null || price.get(0).signum() <= 0)
                throw new ApiException(ErrorCode.CONFLICT, "This plan has no " + currency + " price yet.");
            List<Map<String, Object>> blockers = entitlements.blockers(org, planId);
            if (!blockers.isEmpty())
                throw new ApiException(ErrorCode.ENTITLEMENT_LIMIT, "You use more than this plan allows. Reduce your use first.",
                        Map.of("blockers", blockers, "plan", code));
            Map<String, Object> open = openRequest(org, true);
            if (open != null) {
                billing.voidUnpaidPlanInvoice(((Number) open.get("invoice_id")).longValue(), "Replaced by another plan choice");
                jdbc.update("UPDATE plan_requests SET status = 'SUPERSEDED', completed_at = ? WHERE id = ?", LocalDateTime.now(clock), open.get("id"));
            }
            String line = PlanCheckoutRules.lineText("WiseNquire", (String) plans.get(0).get("name"), cycle);
            Map<String, Object> draft = billing.createDraft(null, new BillingService.DraftRequest(org,
                    List.of(new BillingService.LineRequest(line, null, BigDecimal.ONE, BillingRules.money(price.get(0)), "SUBSCRIPTION")), DUE_DAYS), null);
            long id = ((Number) draft.get("id")).longValue();
            billing.issue((Long) null, id, new BillingService.IssueRequest(null, null));
            // created_at from the app's storage clock, like the other times of the request (not the database's own clock).
            jdbc.update("INSERT INTO plan_requests (organization_id, plan_id, billing_cycle, currency, invoice_id, status, requested_by, created_at) "
                    + "VALUES (?, ?, ?, ?, ?, 'REQUESTED', ?, ?)", org, planId, cycle.name(), currency, id, actor, LocalDateTime.now(clock));
            return id;
        });

        // After the commit (hard rule 2: the e-invoice registration may call the IRP); both are best effort.
        try {
            einvoice.afterIssue(invoiceId);
        } catch (RuntimeException e) {
            log.warn("[BILLING CHECKOUT] e-invoice for invoice {} failed: {}", invoiceId, e.getMessage());
        }
        try {
            Map<String, Object> inv = billing.invoice(invoiceId);
            mail.send(org, MailTemplate.INVOICE_ISSUED, Map.of("organizationName", mail.organizationName(org), "invoiceNumber", inv.get("number"),
                    "amount", BillingRules.format((BigDecimal) inv.get("gross_total"), (String) inv.get("currency")), "link", publicUrl + "/billing"));
        } catch (RuntimeException e) {
            log.warn("[BILLING CHECKOUT] invoice email for invoice {} failed: {}", invoiceId, e.getMessage());
        }
        log.info("[BILLING CHECKOUT] organization {} chose plan {} ({}); invoice {}", org, code, cycle, invoiceId);
        return state(org);
    }

    /** The UTR / bank reference the tenant typed after paying (helps FINANCE match the transfer; it is not proof). */
    @Transactional
    public Map<String, Object> reference(Long organizationId, ReferenceRequest body) {
        long org = required(organizationId);
        access.organizationAdminAnyStatus(org);
        requireEnabled(org);
        String reference = PlanCheckoutRules.reference(body == null ? null : body.reference());
        Map<String, Object> open = openRequest(org, true);
        if (open == null) throw new ApiException(ErrorCode.NOT_FOUND, "There is no plan waiting for payment.");
        jdbc.update("UPDATE plan_requests SET payment_reference = ?, reference_at = ? WHERE id = ?", reference, LocalDateTime.now(clock), open.get("id"));
        return state(org);
    }

    /** Cancels the open request and voids its unpaid invoice. */
    @Transactional
    public Map<String, Object> cancel(Long organizationId) {
        long org = required(organizationId);
        access.organizationAdminAnyStatus(org);
        requireEnabled(org);
        Map<String, Object> open = openRequest(org, true);
        if (open == null) throw new ApiException(ErrorCode.NOT_FOUND, "There is no plan waiting for payment.");
        billing.voidUnpaidPlanInvoice(((Number) open.get("invoice_id")).longValue(), "Plan choice cancelled by the customer");
        jdbc.update("UPDATE plan_requests SET status = 'CANCELLED', completed_at = ? WHERE id = ?", LocalDateTime.now(clock), open.get("id"));
        return state(org);
    }

    // ================================================================= platform

    /** Plan requests for FINANCE, newest first; {@code status} REQUESTED (default), PAID, CANCELLED, SUPERSEDED or ALL. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> platformList(String status, Long organizationId) {
        String st = status == null || status.isBlank() ? "REQUESTED" : status.trim().toUpperCase(Locale.ROOT);
        if (!st.equals("ALL")) {
            try { PlanCheckoutRules.Status.valueOf(st); }
            catch (IllegalArgumentException e) { throw PlanCheckoutRules.validation("status must be REQUESTED, PAID, CANCELLED, SUPERSEDED or ALL."); }
        }
        StringBuilder sql = new StringBuilder("SELECT r.id, r.organization_id AS organizationId, o.name AS organizationName, p.code AS planCode, p.name AS planName, "
                + "r.billing_cycle AS billingCycle, r.currency, r.status, r.payment_reference AS paymentReference, r.reference_at AS referenceAt, "
                + "r.created_at AS createdAt, r.completed_at AS completedAt, r.period_start AS periodStart, r.period_end AS periodEnd, "
                + "i.id AS invoiceId, i.number AS invoiceNumber, i.status AS invoiceStatus, i.gross_total AS grossTotal, i.paid_total AS paidTotal, "
                + "i.due_date AS dueDate FROM plan_requests r JOIN organizations o ON o.id = r.organization_id JOIN plans p ON p.id = r.plan_id "
                + "LEFT JOIN invoices i ON i.id = r.invoice_id WHERE 1 = 1");
        List<Object> args = new java.util.ArrayList<>();
        if (!st.equals("ALL")) { sql.append(" AND r.status = ?"); args.add(st); }
        if (organizationId != null) { sql.append(" AND r.organization_id = ?"); args.add(organizationId); }
        sql.append(" ORDER BY r.id DESC LIMIT 500");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    /** FINANCE sets where tenants pay an issuing entity (bank transfer / UPI). Audited. */
    @Transactional
    public Map<String, Object> savePaymentDetails(PlatformTokens.Principal me, long entityId, PaymentDetails d) {
        if (jdbc.queryForList("SELECT id FROM issuing_entities WHERE id = ?", entityId).isEmpty())
            throw new ApiException(ErrorCode.NOT_FOUND, "Issuing entity not found.");
        if (d == null) throw PlanCheckoutRules.validation("A body is required.");
        String ifsc = upperOrNull(d.bankIfsc());
        String iban = upperOrNull(d.bankIban() == null ? null : d.bankIban().replace(" ", ""));
        String swift = upperOrNull(d.bankSwift());
        String upi = trimOrNull(d.upiId());
        if (ifsc != null && !ifsc.matches("[A-Z]{4}0[A-Z0-9]{6}")) throw PlanCheckoutRules.validation("The IFSC has 11 characters, e.g. HDFC0001234.");
        if (iban != null && !iban.matches("[A-Z]{2}\\d{2}[A-Z0-9]{10,30}")) throw PlanCheckoutRules.validation("The IBAN is not valid, e.g. AE070331234567890123456.");
        if (swift != null && !swift.matches("[A-Z]{6}[A-Z0-9]{2}([A-Z0-9]{3})?")) throw PlanCheckoutRules.validation("The SWIFT / BIC code has 8 or 11 characters.");
        if (upi != null && !upi.matches("[A-Za-z0-9._-]{2,256}@[A-Za-z]{2,64}")) throw PlanCheckoutRules.validation("The UPI ID looks like name@bank.");
        String account = trimOrNull(d.bankAccountNumber());
        if (account != null && !account.matches("[A-Za-z0-9 -]{4,40}")) throw PlanCheckoutRules.validation("The account number has 4 to 40 letters or digits.");
        String name = limit(d.bankAccountName(), 200, "account name");
        String bank = limit(d.bankName(), 200, "bank name");
        String note = limit(d.paymentNote(), 500, "payment note");
        jdbc.update("UPDATE issuing_entities SET bank_account_name = ?, bank_name = ?, bank_account_number = ?, bank_ifsc = ?, bank_iban = ?, bank_swift = ?, "
                + "upi_id = ?, payment_note = ?, updated_at = ? WHERE id = ?", name, bank, account, ifsc, iban, swift, upi, note, LocalDateTime.now(clock), entityId);
        Map<String, Object> changed = new LinkedHashMap<>();
        changed.put("bankName", bank);
        changed.put("accountEnding", account == null ? null : account.substring(Math.max(0, account.length() - 4)));
        changed.put("ifsc", ifsc);
        changed.put("upi", upi);
        audit.record(null, me.id(), "PUT /platform/billing/issuing-entities/{id}/payment-details", "issuing-entity", entityId, changed);
        return jdbc.queryForMap("SELECT * FROM issuing_entities WHERE id = ?", entityId);
    }

    // ================================================================= helpers

    private void requireEnabled(long org) {
        if (!enabled(org)) throw new ApiException(ErrorCode.FEATURE_DISABLED, "Choosing a plan here is not available yet. Contact your account manager.");
    }

    private Map<String, Object> openRequest(long org, boolean lock) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT r.*, p.code, p.name FROM plan_requests r JOIN plans p ON p.id = r.plan_id "
                + "WHERE r.organization_id = ? AND r.status = 'REQUESTED' ORDER BY r.id DESC LIMIT 1" + (lock ? " FOR UPDATE" : ""), org);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<String, Object> view(Map<String, Object> r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", r.get("id"));
        v.put("planCode", r.get("code"));
        v.put("planName", r.get("name"));
        v.put("billingCycle", r.get("billing_cycle"));
        v.put("currency", r.get("currency"));
        v.put("status", r.get("status"));
        v.put("createdAt", r.get("created_at"));
        v.put("paymentReference", r.get("payment_reference"));
        v.put("referenceAt", r.get("reference_at"));
        Map<String, Object> inv = jdbc.queryForMap("SELECT id, number, status, currency, net_total, tax_total, gross_total, paid_total, issue_date, due_date "
                + "FROM invoices WHERE id = ?", r.get("invoice_id"));
        Map<String, Object> invoice = new LinkedHashMap<>();
        invoice.put("id", inv.get("id"));
        invoice.put("number", inv.get("number"));
        invoice.put("status", inv.get("status"));
        invoice.put("netTotal", inv.get("net_total"));
        invoice.put("taxTotal", inv.get("tax_total"));
        invoice.put("grossTotal", inv.get("gross_total"));
        invoice.put("paidTotal", inv.get("paid_total"));
        invoice.put("issueDate", inv.get("issue_date"));
        invoice.put("dueDate", inv.get("due_date"));
        v.put("invoice", invoice);
        return v;
    }

    /** Where to pay this invoice: the details of the entity that issued it (null fields are left out by the page). */
    Map<String, Object> paymentDetails(long invoiceId) {
        Map<String, Object> e = jdbc.queryForMap("SELECT e.* FROM invoices i JOIN issuing_entities e ON e.id = i.issuing_entity_id WHERE i.id = ?", invoiceId);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("payee", e.get("bank_account_name") != null ? e.get("bank_account_name") : e.get("legal_name"));
        d.put("bankName", e.get("bank_name"));
        d.put("accountNumber", e.get("bank_account_number"));
        d.put("ifsc", e.get("bank_ifsc"));
        d.put("iban", e.get("bank_iban"));
        d.put("swift", e.get("bank_swift"));
        d.put("upiId", e.get("upi_id"));
        d.put("note", e.get("payment_note"));
        d.put("configured", e.get("bank_account_number") != null || e.get("bank_iban") != null || e.get("upi_id") != null);
        return d;
    }

    private static long required(Long organizationId) {
        if (organizationId == null) throw new IllegalArgumentException("organizationId is required.");
        return organizationId;
    }

    private static boolean blank(Object o) { return o == null || String.valueOf(o).isBlank(); }

    private static String trimOrNull(String s) { return s == null || s.isBlank() ? null : s.trim(); }

    private static String upperOrNull(String s) { String t = trimOrNull(s); return t == null ? null : t.toUpperCase(Locale.ROOT); }

    private static String limit(String s, int max, String what) {
        String t = trimOrNull(s);
        if (t != null && t.length() > max) throw PlanCheckoutRules.validation("The " + what + " has at most " + max + " characters.");
        return t;
    }
}
