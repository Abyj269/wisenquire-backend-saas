package com.leads.entitlement;

import com.leads.service.TenantAccess;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/** Module 22 P3 (Step 7.1): the caller's organization's plan, features and limits (for *appHasFeature and usage meters). */
@RestController
@RequiredArgsConstructor
@Tag(name = "Me", description = "The signed-in user")
public class MeEntitlementsController {

    private final TenantAccess access;
    private final PlanEntitlements entitlements;

    @GetMapping("/me/entitlements")
    @Operation(summary = "My organization's plan and entitlements", description = "plan (code, name), subscription status, trial end, whether "
            + "limits are enforced (billing.enforce or the trial limits; otherwise shadow mode), features {KEY: true|false} and limits "
            + "{key: {limit (null = unlimited), used}}. Cached 60 s.")
    public ResponseEntity<Map<String, Object>> mine() {
        var org = access.actor().getOrganization();
        Map<String, Object> out = new LinkedHashMap<>();
        if (org == null) { // the org-less legacy super-admin: nothing applies
            out.put("plan", Map.of("code", PlanEntitlements.LEGACY));
            out.put("enforced", false);
            out.put("features", Map.of());
            out.put("limits", Map.of());
            return ResponseEntity.ok(out);
        }
        long id = org.getId();
        PlanEntitlements.Resolved r = entitlements.resolve(id);
        Map<String, Object> plan = new LinkedHashMap<>();
        plan.put("code", r.planCode());
        plan.put("name", r.planName());
        out.put("plan", plan);
        out.put("subscriptionStatus", r.subscriptionStatus());
        out.put("trialEndsAt", r.trialEndsAt());
        out.put("enforced", r.enforced());
        Map<String, Boolean> features = new LinkedHashMap<>();
        for (Feature f : Feature.values()) features.put(f.name(), r.feature(f));
        out.put("features", features);
        Map<String, Object> limits = new LinkedHashMap<>();
        for (Metric m : Metric.values()) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("limit", r.hasLimitKey(m) ? r.limit(m) : Long.valueOf(0));
            l.put("used", entitlements.used(id, m, r));
            limits.put(m.key, l);
        }
        out.put("limits", limits);
        return ResponseEntity.ok(out);
    }
}
