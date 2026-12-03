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

/** Module 22 P3 (Step 7.2): the tenant's billing profile, invoices and credit notes. */
@RestController
@RequestMapping("/billing")
@RequiredArgsConstructor
@Tag(name = "Billing", description = "The organization's billing profile, invoices and credit notes")
public class TenantBillingController {

    private static final String READ = "hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('BILLING:VIEW')";
    private final TenantBillingService billing;

    @GetMapping("/profile")
    @PreAuthorize(READ)
    @Operation(summary = "Billing profile", description = "Legal name, address, country, Indian state, GSTIN or TRN, billing email, and which issuing entity bills the organization.")
    public ResponseEntity<Map<String, Object>> profile(@RequestParam Long organizationId) {
        return ResponseEntity.ok(billing.profile(organizationId));
    }

    @PutMapping("/profile")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')")
    @Operation(summary = "Change the billing profile", description = "Org admins only. India: the GST state is required and a GSTIN must be valid (check "
            + "character) and match the state. UAE: a TRN has 15 digits. The issuing entity is set by the platform.")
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
