package com.leads.platform.billing;

import com.leads.billing.BillingService;
import com.leads.billing.InvoicePdfService;
import com.leads.billing.einvoice.EInvoiceService;
import com.leads.billing.jobs.BillingReminderJob;
import com.leads.billing.jobs.MonthlyInvoiceJob;
import com.leads.billing.payment.PaymentService;
import com.leads.platform.PlatformAudit;
import com.leads.platform.PlatformTokens;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Module 22 P3 (Step 7.2): billing in the platform console (FINANCE / ADMIN): issuing entities, tax rules, billing
 * profiles (including which entity bills a tenant, Q6), invoices (draft, issue, void, credit notes) and the PDFs.
 * Every change is audited. Issuing needs flag billing.invoicing for the organization.
 */
@RestController
@RequestMapping("/platform/billing")
@RequiredArgsConstructor
@Tag(name = "Platform billing", description = "Issuing entities, tax rules, invoices and credit notes")
public class PlatformBillingController {

    private static final String FINANCE = "hasAuthority('PLATFORM_ADMIN') or hasAuthority('PLATFORM_FINANCE')";

    private final BillingService billing;
    private final InvoicePdfService pdfs;
    private final PlatformAudit audit;
    private final PaymentService payments;
    private final EInvoiceService einvoice;
    private final MonthlyInvoiceJob monthly;
    private final BillingReminderJob reminders;
    private final com.leads.billing.checkout.PlanCheckoutService checkout;

    // ---- issuing entities
    @GetMapping("/issuing-entities")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Issuing entities", description = "placeholder = 1 marks the seeded PLACEHOLDER entities (replace their details before invoicing).")
    public ResponseEntity<List<Map<String, Object>>> entities() { return ResponseEntity.ok(billing.entities()); }

    @PostMapping("/issuing-entities")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Add an issuing entity", description = "GSTIN (check character, state) or TRN validated; the series must give numbers of at most 16 characters in India. Audited.")
    public ResponseEntity<Map<String, Object>> addEntity(@AuthenticationPrincipal PlatformTokens.Principal me, @RequestBody(required = false) BillingService.EntityChange body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(billing.saveEntity(me, null, body));
    }

    @PutMapping("/issuing-entities/{id}")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Change an issuing entity", description = "Same checks as add. Audited.")
    public ResponseEntity<Map<String, Object>> saveEntity(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                          @RequestBody(required = false) BillingService.EntityChange body) {
        return ResponseEntity.ok(billing.saveEntity(me, id, body));
    }

    // ---- tax rules
    @GetMapping("/tax-rules")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Tax rules", description = "India GST and UAE VAT, data-driven. draft = 1 until the CA / accountant signs off.")
    public ResponseEntity<List<Map<String, Object>>> rules() { return ResponseEntity.ok(billing.rules()); }

    @PostMapping("/tax-rules")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Add a tax rule", description = "A change is a new rule from validFrom; issued invoices keep theirs. Audited.")
    public ResponseEntity<Map<String, Object>> addRule(@AuthenticationPrincipal PlatformTokens.Principal me, @RequestBody(required = false) BillingService.RuleChange body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(billing.addRule(me, body));
    }

    // ---- billing profiles
    @GetMapping("/profiles/{organizationId}")
    @PreAuthorize(FINANCE)
    @Operation(summary = "A tenant's billing profile")
    public ResponseEntity<Map<String, Object>> profile(@PathVariable long organizationId) { return ResponseEntity.ok(billing.profile(organizationId)); }

    @PutMapping("/profiles/{organizationId}")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Change a tenant's billing profile", description = "Also issuingEntityId (which entity bills the tenant, Q6). Audited.")
    public ResponseEntity<Map<String, Object>> saveProfile(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long organizationId,
                                                           @RequestBody(required = false) BillingService.ProfileChange body) {
        Map<String, Object> saved = billing.saveProfile(organizationId, body, true);
        audit.record(organizationId, me.id(), "PUT /platform/billing/profiles/{organizationId}", "billing-profile", organizationId,
                Map.of("issuingEntityId", saved.get("issuing_entity_id")));
        return ResponseEntity.ok(saved);
    }

    // ---- invoices
    @GetMapping("/invoices")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Invoices", description = "All tenants, or one (organizationId); optional status DRAFT|ISSUED|PAID|VOID.")
    public ResponseEntity<List<Map<String, Object>>> invoices(@RequestParam(required = false) Long organizationId, @RequestParam(required = false) String status) {
        return ResponseEntity.ok(billing.invoices(organizationId, status, false));
    }

    @PostMapping("/invoices")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Create a draft invoice", description = "Body {organizationId, lines: [{description, sacCode?, quantity, unitPrice, source?}], dueDays?}. "
            + "The issuing entity and currency come from the tenant's billing profile. Audited.")
    public ResponseEntity<Map<String, Object>> draft(@AuthenticationPrincipal PlatformTokens.Principal me, @RequestBody(required = false) BillingService.DraftRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(billing.createDraft(me, body));
    }

    @GetMapping("/invoices/{id}")
    @PreAuthorize(FINANCE)
    @Operation(summary = "One invoice", description = "With its lines (tax components per line) and credit notes.")
    public ResponseEntity<Map<String, Object>> invoice(@PathVariable long id) { return ResponseEntity.ok(billing.invoice(id)); }

    @DeleteMapping("/invoices/{id}")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Delete a draft", description = "Drafts only: an issued invoice is voided or credited. Audited.")
    public ResponseEntity<Void> deleteDraft(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id) {
        billing.deleteDraft(me, id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/invoices/{id}/issue")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Issue a draft", description = "Body {issueDate?, supplyDate?} (default today for the issuing entity; never in the future or before the "
            + "series' last document). Decides the tax, snapshots it per line and takes the next gap-free number. Needs flag billing.invoicing. Audited.")
    public ResponseEntity<Map<String, Object>> issue(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                     @RequestBody(required = false) BillingService.IssueRequest body) {
        Map<String, Object> issued = billing.issue(me, id, body);
        // Committed above; e-invoicing (an external call once a real provider exists) runs with no transaction open.
        Map<String, Object> e = einvoice.afterIssue(id);
        if (e == null) return ResponseEntity.ok(issued);
        Map<String, Object> out = new java.util.LinkedHashMap<>(issued);
        out.put("einvoice", e);
        return ResponseEntity.ok(out);
    }

    @PostMapping("/invoices/{id}/void")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Void an issued invoice", description = "Body {reason}. Only before payment and without credit notes; the number is kept. Audited.")
    public ResponseEntity<Map<String, Object>> voidInvoice(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                           @RequestBody(required = false) Map<String, String> body) {
        return ResponseEntity.ok(billing.voidInvoice(me, id, body == null ? null : body.get("reason")));
    }

    @PostMapping("/invoices/{id}/credit-notes")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Issue a credit note", description = "Body {reason, fullInvoice?, lines?: [{invoiceLineId, net}]}. Never more than is left per line; the "
            + "tax reverses with it. Needs flag billing.invoicing. Audited.")
    public ResponseEntity<Map<String, Object>> creditNote(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                          @RequestBody(required = false) BillingService.CreditRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(billing.creditNote(me, id, body));
    }

    @GetMapping("/invoices/{id}/pdf")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Invoice PDF")
    public ResponseEntity<byte[]> invoicePdf(@PathVariable long id) {
        return pdf(pdfs.invoicePdf(id), "invoice-" + id + ".pdf");
    }

    // ---- credit notes
    @GetMapping("/credit-notes")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Credit notes", description = "All tenants, or one (organizationId).")
    public ResponseEntity<List<Map<String, Object>>> creditNotes(@RequestParam(required = false) Long organizationId) {
        return ResponseEntity.ok(billing.creditNotes(organizationId));
    }

    @GetMapping("/credit-notes/{id}")
    @PreAuthorize(FINANCE)
    @Operation(summary = "One credit note")
    public ResponseEntity<Map<String, Object>> creditNote(@PathVariable long id) { return ResponseEntity.ok(billing.creditNoteDetail(id)); }

    @GetMapping("/credit-notes/{id}/pdf")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Credit note PDF")
    public ResponseEntity<byte[]> creditNotePdf(@PathVariable long id) {
        return pdf(pdfs.creditNotePdf(id), "credit-note-" + id + ".pdf");
    }

    private static ResponseEntity<byte[]> pdf(byte[] body, String filename) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"").body(body);
    }

    // ---- manual checkout (owner 2026-12-07)
    @PutMapping("/issuing-entities/{id}/payment-details")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Where tenants pay this entity", description = "Body {bankAccountName?, bankName?, bankAccountNumber?, bankIfsc?, bankIban?, "
            + "bankSwift?, upiId?, paymentNote?}; blank clears. Shown on the tenant's Plan & Billing page for a plan waiting for payment and printed on "
            + "unpaid invoices. IFSC, IBAN, SWIFT and UPI formats checked. Audited (account number ending only).")
    public ResponseEntity<Map<String, Object>> savePaymentDetails(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                                  @RequestBody(required = false) com.leads.billing.checkout.PlanCheckoutService.PaymentDetails body) {
        return ResponseEntity.ok(checkout.savePaymentDetails(me, id, body));
    }

    @GetMapping("/plan-requests")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Plans chosen by tenants", description = "?status REQUESTED (default) | PAID | CANCELLED | SUPERSEDED | ALL, ?organizationId. "
            + "Each with its invoice (number, total, paid, due date) and the reference the tenant entered. Record the payment on the invoice "
            + "(POST /invoices/{id}/payments): once fully paid the plan switches.")
    public ResponseEntity<List<Map<String, Object>>> planRequests(@RequestParam(required = false) String status,
                                                                  @RequestParam(required = false) Long organizationId) {
        return ResponseEntity.ok(checkout.platformList(status, organizationId));
    }

    // ---- payments (Step 7.2 part B)
    @PostMapping("/invoices/{id}/payments")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Record a payment (manual: bank transfer)", description = "Body {amount, currency, reference, paidOn?, note?}. Same currency, never "
            + "more than is owed, one per reference; the invoice becomes PAID when nothing is left, and an organization in PAST_DUE with no other overdue "
            + "invoice goes back to ACTIVE. Audited.")
    public ResponseEntity<Map<String, Object>> recordPayment(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                             @RequestBody(required = false) PaymentService.ManualPayment body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(payments.recordManual(me.id(), id, body));
    }

    @GetMapping("/invoices/{id}/payments")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Payments of an invoice")
    public ResponseEntity<List<Map<String, Object>>> payments(@PathVariable long id) { return ResponseEntity.ok(payments.payments(id)); }

    @GetMapping("/payment-events")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Payment-gateway webhook events", description = "Newest first (payloads left out); ?organizationId, ?limit (max 500).")
    public ResponseEntity<List<Map<String, Object>>> paymentEvents(@RequestParam(required = false) Long organizationId, @RequestParam(required = false) Integer limit) {
        return ResponseEntity.ok(payments.events(organizationId, limit));
    }

    // ---- jobs, run now (staging checks; the scheduled runs are the normal path)
    public record JobRun(Long organizationId, Boolean issue) { }

    @PostMapping("/jobs/monthly-invoices/run")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Run the monthly invoice job now", description = "Body {organizationId?, issue? (default false: drafts)}. Safe to repeat: a period "
            + "is invoiced once. Audited.")
    public ResponseEntity<MonthlyInvoiceJob.Result> runMonthly(@AuthenticationPrincipal PlatformTokens.Principal me, @RequestBody(required = false) JobRun body) {
        Long org = body == null ? null : body.organizationId();
        MonthlyInvoiceJob.Result r = monthly.runOnce(org == null ? null : List.of(org), body != null && Boolean.TRUE.equals(body.issue()));
        audit.record(org, me.id(), "POST /platform/billing/jobs/monthly-invoices/run", "billing-job", "monthly-invoices",
                Map.of("drafts", r.drafts(), "issued", r.issued(), "skipped", r.skipped(), "failed", r.failed()));
        return ResponseEntity.ok(r);
    }

    @PostMapping("/jobs/reminders/run")
    @PreAuthorize(FINANCE)
    @Operation(summary = "Run the reminder and dunning job now", description = "Body {organizationId?}. Each reminder step is sent once per invoice. Audited.")
    public ResponseEntity<BillingReminderJob.Result> runReminders(@AuthenticationPrincipal PlatformTokens.Principal me, @RequestBody(required = false) JobRun body) {
        Long org = body == null ? null : body.organizationId();
        BillingReminderJob.Result r = reminders.runOnce(org == null ? null : List.of(org));
        audit.record(org, me.id(), "POST /platform/billing/jobs/reminders/run", "billing-job", "reminders", Map.of("reminders", r.reminders(), "pastDue", r.pastDue()));
        return ResponseEntity.ok(r);
    }
}
