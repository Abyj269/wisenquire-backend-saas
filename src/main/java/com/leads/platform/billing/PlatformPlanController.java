package com.leads.platform.billing;

import com.leads.platform.PlatformTokens;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Module 22 P3 (Step 7.1): plans, prices, per-tenant entitlements and subscriptions in the platform console. */
@RestController
@RequestMapping("/platform")
@RequiredArgsConstructor
@Tag(name = "Platform plans", description = "Plans, prices, entitlement overrides and subscriptions")
public class PlatformPlanController {

    private static final String READ = "hasAuthority('PLATFORM_ADMIN') or hasAuthority('PLATFORM_FINANCE') or hasAuthority('PLATFORM_SUPPORT')";
    private static final String WRITE = "hasAuthority('PLATFORM_ADMIN') or hasAuthority('PLATFORM_FINANCE')";

    private final PlatformPlanService plans;

    @GetMapping("/plans")
    @PreAuthorize(READ)
    @Operation(summary = "All plans", description = "Each with its current prices (INR, AED), entitlements (FEATURE enabled / LIMIT, null = unlimited) "
            + "and number of subscribers. STARTER / GROWTH / BUSINESS are DRAFT until the owner confirms them.")
    public ResponseEntity<List<Map<String, Object>>> list() {
        return ResponseEntity.ok(plans.plans());
    }

    @PutMapping("/plans/{code}")
    @PreAuthorize(WRITE)
    @Operation(summary = "Change a plan", description = "Body {name?, draft?, isPublic?, sortOrder?}. A plan that is public and not draft is shown to "
            + "tenants (GET /billing/plans). TRIAL and LEGACY: name and order only. Audited.")
    public ResponseEntity<Map<String, Object>> updatePlan(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable String code,
                                                          @RequestBody(required = false) PlatformPlanService.PlanChange body) {
        return ResponseEntity.ok(plans.updatePlan(me, code, body));
    }

    @PutMapping("/plans/{code}/entitlements/{key}")
    @PreAuthorize(WRITE)
    @Operation(summary = "Change one entitlement of a plan", description = "Feature: {enabled}. Limit: {limit} or {unlimited: true}. Applies to every "
            + "subscriber within 60 s. Audited. 404 for an unknown plan or key.")
    public ResponseEntity<Void> setEntitlement(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable String code, @PathVariable String key,
                                               @RequestBody(required = false) PlatformPlanService.EntitlementChange body) {
        plans.setPlanEntitlement(me, code, key, body);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/plans/{code}/prices")
    @PreAuthorize(WRITE)
    @Operation(summary = "Add a price for a plan", description = "Body {currency INR|AED, priceMonthly, priceYearly, validFrom? (default now)}. "
            + "Prices exclude GST / VAT. Earlier prices are kept. Audited.")
    public ResponseEntity<Void> addPrice(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable String code,
                                         @RequestBody(required = false) PlatformPlanService.PriceChange body) {
        plans.addPrice(me, code, body);
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }

    @GetMapping("/tenants/{id}/entitlements")
    @PreAuthorize(READ)
    @Operation(summary = "A tenant's plan, entitlements, use, overrides and recent shadow blocks")
    public ResponseEntity<Map<String, Object>> tenant(@PathVariable long id) {
        return ResponseEntity.ok(plans.tenant(id));
    }

    @PutMapping("/tenants/{id}/entitlement-overrides/{key}")
    @PreAuthorize(WRITE)
    @Operation(summary = "Override one entitlement for a tenant", description = "Feature: {enabled, reason}. Limit: {limit | unlimited: true, reason}. "
            + "Beats the plan. Audited.")
    public ResponseEntity<Void> setOverride(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id, @PathVariable String key,
                                            @RequestBody(required = false) PlatformPlanService.EntitlementChange body) {
        plans.setOverride(me, id, key, body);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/tenants/{id}/entitlement-overrides/{key}")
    @PreAuthorize(WRITE)
    @Operation(summary = "Remove a tenant override (back to the plan)", description = "Audited.")
    public ResponseEntity<Void> clearOverride(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id, @PathVariable String key) {
        plans.clearOverride(me, id, key);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/tenants/{id}/subscription")
    @PreAuthorize(WRITE)
    @Operation(summary = "Change a tenant's plan or subscription status", description = "Body {planCode, status? (TRIALING|ACTIVE|PAST_DUE|CANCELLED), "
            + "periodEnd?, currency? (INR|AED), reason, billingCycle? (MONTHLY|YEARLY), nextInvoiceOn?, force?}. A move to a plan below current use is "
            + "refused with 409 ENTITLEMENT_LIMIT (details.blockers) unless force: true. Audited.")
    public ResponseEntity<Map<String, Object>> subscription(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                            @RequestBody(required = false) PlatformPlanService.SubscriptionChange body) {
        return ResponseEntity.ok(plans.changeSubscription(me, id, body));
    }
}
