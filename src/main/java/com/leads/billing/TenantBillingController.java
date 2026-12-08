package com.leads.billing;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Module 22 P3 (Step 7.2): the tenant's billing profile, invoices and credit notes; (2026-12-07) manual checkout: the
 * org admin chooses a plan and pays its invoice by bank transfer / UPI. Writes are audited.
 */
@com.leads.audit.Audited(entity = "billing")
@RestController
@RequestMapping("/billing")
@RequiredArgsConstructor
@Tag(name = "Billing", description = "The organization's billing profile, invoices and credit notes")
public class TenantBillingController {

    private static final String READ = "hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('BILLING:VIEW')";
    private final TenantBillingService billing;
    private final com.leads.billing.checkout.PlanCheckoutService checkout;
    private static final String ADMIN = "hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')";

    @GetMapping("/profile")
    @PreAuthorize(READ)
    @Operation(summary = "Billing profile", description = "Legal name, address, country, Indian state, GSTIN or TRN, billing email, and which issuing entity bills the organization.")
    public ResponseEntity<Map<String, Object>> profile(@RequestParam Long organizationId) {
        return ResponseEntity.ok(billing.profile(organizationId));
    }

    @PutMapping("/profile")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')")
    @Operation(summary = "Change the billing profile", description = "Org admins only. India: the GST state is required and a GSTIN must be valid (check "
            + "character) and match the state. UAE: a TRN has 15 digits. The issuing entity is set by the platform. Allowed in every account state "
            + "(an ended trial or a past-due tenant needs it to be invoiced).")
    public ResponseEntity<Map<String, Object>> saveProfile(@RequestParam Long organizationId, @RequestBody(required = false) BillingService.ProfileChange body) {
        return ResponseEntity.ok(billing.saveProfile(organizationId, body));
    }

    @GetMapping("/plans")
    @PreAuthorize(READ)
    @Operation(summary = "Plans and the current subscription", description = "The current plan, status, billing cycle, next invoice date and open "
            + "balance; the published plans with prices in the organization's billing currency (INR or AED, before GST / VAT), their entitlements and "
            + "the limits that block moving to each (current use above the plan's limit). Plan changes are made by the platform.")
    public ResponseEntity<Map<String, Object>> plans(@RequestParam Long organizationId) {
        return ResponseEntity.ok(billing.plans(organizationId));
    }

    @GetMapping("/plan-requests/current")
    @PreAuthorize(READ)
    @Operation(summary = "The plan waiting for payment", description = "Manual checkout (flag billing.manual_checkout): {enabled, request, paymentDetails}. "
            + "request is null when nothing is open; otherwise the plan, cycle, the issued invoice (number, total with tax, due date) and the reference the "
            + "tenant entered. paymentDetails: where to pay (bank account, IFSC / IBAN, SWIFT, UPI ID) from the issuing entity.")
    public ResponseEntity<Map<String, Object>> currentPlanRequest(@RequestParam Long organizationId) {
        return ResponseEntity.ok(checkout.current(organizationId));
    }

    @PostMapping("/plan-requests")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Choose a plan", description = "Org admins. Body {planCode, billingCycle MONTHLY|YEARLY}. Issues the plan's invoice (GST / VAT "
            + "added, due in 7 days) and opens the request; an unpaid open request is replaced and its invoice voided. The plan switches when the "
            + "invoice is fully paid (recorded by FINANCE). Refused: the current plan (409), a plan below current use (409 ENTITLEMENT_LIMIT with "
            + "blockers), an Indian profile without GST state (400), flag off (404 FEATURE_DISABLED). Allowed in every account state.")
    public ResponseEntity<Map<String, Object>> choosePlan(@RequestParam Long organizationId,
                                                          @RequestBody(required = false) com.leads.billing.checkout.PlanCheckoutService.ChooseRequest body) {
        return ResponseEntity.ok(checkout.choose(organizationId, body));
    }

    @PostMapping("/plan-requests/current/reference")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Tell us the payment reference", description = "Org admins. Body {reference} (UTR / bank reference, 3-100 characters). Helps "
            + "FINANCE match the transfer; it does not confirm the payment. 404 when nothing is waiting for payment.")
    public ResponseEntity<Map<String, Object>> planRequestReference(@RequestParam Long organizationId,
                                                                    @RequestBody(required = false) com.leads.billing.checkout.PlanCheckoutService.ReferenceRequest body) {
        return ResponseEntity.ok(checkout.reference(organizationId, body));
    }

    @DeleteMapping("/plan-requests/current")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Cancel the plan waiting for payment", description = "Org admins. Voids its unpaid invoice. 409 once a payment is recorded; "
            + "404 when nothing is waiting.")
    public ResponseEntity<Map<String, Object>> cancelPlanRequest(@RequestParam Long organizationId) {
        return ResponseEntity.ok(checkout.cancel(organizationId));
    }

    @GetMapping("/invoices")
    @PreAuthorize(READ)
    @Operation(summary = "Invoices", description = "Issued, paid and void invoices of the organization (never drafts), newest first.")
    public ResponseEntity<List<Map<String, Object>>> invoices(@RequestParam Long organizationId) {
        return ResponseEntity.ok(billing.invoices(organizationId));
    }

    @GetMapping("/invoices/{id}/pdf")
    @PreAuthorize(READ)
    @Operation(summary = "Invoice PDF", description = "GST Tax Invoice (India) or UAE Tax Invoice.")
    public ResponseEntity<byte[]> invoicePdf(@PathVariable Long id) {
        return pdf(billing.invoicePdf(id), "invoice-" + id + ".pdf");
    }

    @GetMapping("/credit-notes")
    @PreAuthorize(READ)
    @Operation(summary = "Credit notes", description = "The organization's credit notes, newest first.")
    public ResponseEntity<List<Map<String, Object>>> creditNotes(@RequestParam Long organizationId) {
        return ResponseEntity.ok(billing.creditNotes(organizationId));
    }

    @GetMapping("/credit-notes/{id}/pdf")
    @PreAuthorize(READ)
    @Operation(summary = "Credit note PDF")
    public ResponseEntity<byte[]> creditNotePdf(@PathVariable Long id) {
        return pdf(billing.creditNotePdf(id), "credit-note-" + id + ".pdf");
    }

    static ResponseEntity<byte[]> pdf(byte[] body, String filename) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"").body(body);
    }
}
