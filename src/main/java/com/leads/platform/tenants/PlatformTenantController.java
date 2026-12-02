package com.leads.platform.tenants;

import com.leads.platform.PlatformTokens;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** Module 21 P2 (Step 6.7): tenants in the platform console. */
@RestController
@RequestMapping("/platform/tenants")
@RequiredArgsConstructor
@Tag(name = "Platform tenants", description = "Create, find and manage tenant organizations (platform realm)")
public class PlatformTenantController {

    private static final String ADMIN = "hasAuthority('PLATFORM_ADMIN')";
    private static final String SUPPORT = "hasAuthority('PLATFORM_ADMIN') or hasAuthority('PLATFORM_SUPPORT')";

    private final PlatformTenantService tenants;

    @GetMapping
    @PreAuthorize(SUPPORT)
    @Operation(summary = "Find tenants", description = "q matches the org name, slug, code or id, any user's email, or a WhatsApp phone_number_id "
            + "(exact). Exact hits first (id, phone_number_id, exact slug or code), then newest first; page (from 0) and size (1-50, default 20). "
            + "Each item says what matched (matchedOn).")
    public ResponseEntity<PlatformTenantService.SearchPage> search(@RequestParam(required = false) String q,
                                                                   @RequestParam(required = false) Integer page,
                                                                   @RequestParam(required = false) Integer size) {
        return ResponseEntity.ok(tenants.search(q, page, size));
    }

    @PostMapping
    @PreAuthorize(ADMIN)
    @Operation(summary = "Create a tenant", description = "Body {name, code?, subscriptionPlan?, status TRIAL|ACTIVE (default ACTIVE), trialDays (1-90, default 14), "
            + "ownerEmail, ownerFirstName?, ownerLastName?}. Creates the organization, an \"Organization Admin\" role and an invitation for the owner "
            + "(email through the outbox). 201; 409 when the code or the owner's email is already used. Replaces POST /tenant/organizations.")
    public ResponseEntity<PlatformTenantService.Created> create(@AuthenticationPrincipal PlatformTokens.Principal me,
                                                                @RequestBody(required = false) PlatformTenantService.CreateTenant body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(tenants.create(me, body));
    }

    @GetMapping("/{id}")
    @PreAuthorize(SUPPORT)
    @Operation(summary = "A tenant's details", description = "Status, plan, trial end, business verification, owner and whether support access is on.")
    public ResponseEntity<PlatformTenantService.TenantDto> detail(@PathVariable long id) {
        return ResponseEntity.ok(tenants.detail(id));
    }

    @GetMapping("/{id}/usage")
    @PreAuthorize(SUPPORT)
    @Operation(summary = "A tenant's usage this month", description = "Seats, companies, branches, WhatsApp numbers and messages, AI tokens, broadcasts, "
            + "export storage, last activity. Month = each company's own calendar month. WhatsApp cost (module 23), seat limit and open invoices "
            + "(module 22) are null until those modules exist.")
    public ResponseEntity<PlatformTenantService.Usage> usage(@PathVariable long id) {
        return ResponseEntity.ok(tenants.usage(id));
    }

    @PostMapping("/{id}/status")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Suspend, reactivate or extend a trial", description = "Body {action: SUSPEND|REACTIVATE|EXTEND_TRIAL, days (1-90, EXTEND_TRIAL), "
            + "reason (5-500 characters)}. Audited in the tenant's audit log. 409 when the change does not apply to the current status.")
    public ResponseEntity<PlatformTenantService.TenantDto> status(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                                  @RequestBody(required = false) PlatformTenantService.StatusChange body) {
        return ResponseEntity.ok(tenants.changeStatus(me, id, body));
    }

    @PostMapping("/{id}/business-verification")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Mark the business as verified (or not)", description = "Body {verified, note?}. Manual check for trial tenants (module 20 "
            + "uses it). Audited in the tenant's audit log.")
    public ResponseEntity<PlatformTenantService.TenantDto> verify(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                                  @RequestBody(required = false) PlatformTenantService.Verification body) {
        return ResponseEntity.ok(tenants.verify(me, id, body));
    }
}
