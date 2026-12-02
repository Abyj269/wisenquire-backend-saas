package com.leads.controller;

import com.leads.whatsapp.cost.WhatsAppCostService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

/** Module 23 P3 (Step 7.5): WhatsApp cost display. Estimates from Meta's published rates; the tenant pays Meta directly. */
@RestController
@RequiredArgsConstructor
@Tag(name = "WhatsApp costs", description = "Estimated (and, where synced, actual) WhatsApp costs at Meta. Estimate — Meta's invoice is authoritative.")
public class WhatsAppCostController {

    private final WhatsAppCostService costs;

    @GetMapping("/whatsapp/costs")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('REPORTS_ANALYTICS:VIEW')")
    @Operation(summary = "WhatsApp costs of a company", description = "Grouped by number, branch or category, over company days (default: this month "
            + "to date). Amounts per currency, never converted: `estimated` from the platform rate card at the time of each message, `actual` from "
            + "Meta's pricing analytics where synced. `enabled` is false while wa.cost_display is off. Branch-level users see only their branches; "
            + "OWN-scope users get 403.")
    public ResponseEntity<WhatsAppCostService.CostView> costs(@RequestParam Long companyId, @RequestParam(required = false) Long branchId,
                                                             @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                             @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                                             @RequestParam(required = false) String groupBy) {
        return ResponseEntity.ok(costs.costs(companyId, branchId, from, to, groupBy));
    }

    @GetMapping("/whatsapp/costs/organization")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('REPORTS_ANALYTICS:VIEW')")
    @Operation(summary = "WhatsApp costs per company of an organization", description = "Org admins only. Each company over its own company days.")
    public ResponseEntity<WhatsAppCostService.CostView> organization(@RequestParam Long organizationId,
                                                                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return ResponseEntity.ok(costs.organization(organizationId, from, to));
    }

    @GetMapping("/whatsapp/cost-settings")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('COMPANY_BRANCH_SETTINGS:VIEW')")
    @Operation(summary = "Cost alert amount and optional send limit of a company", description = "Company-wide users only.")
    public ResponseEntity<WhatsAppCostService.CostSettings> settings(@RequestParam Long companyId) {
        return ResponseEntity.ok(costs.settings(companyId));
    }

    @PutMapping("/whatsapp/cost-settings")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('COMPANY_BRANCH_SETTINGS:EDIT')")
    @Operation(summary = "Set the cost alert amount and the optional send limit", description = "Body {alertThreshold?, alertCurrency?, sendLimitEnabled, "
            + "monthlyBusinessInitiatedLimit?}. No threshold = no alert. The send limit applies only while wa.tenant_send_limit is on for the "
            + "organization; over it, template sends get 429 WA_SEND_LIMIT. Changing the alert amount allows a new alert this month.")
    public ResponseEntity<WhatsAppCostService.CostSettings> saveSettings(@RequestParam Long companyId,
                                                                        @RequestBody(required = false) WhatsAppCostService.CostSettingsRequest body) {
        return ResponseEntity.ok(costs.saveSettings(companyId, body));
    }
}
