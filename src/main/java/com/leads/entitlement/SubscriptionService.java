package com.leads.entitlement;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Module 22 P3 (Step 7.1): an organization's one current subscription (plan, status). Callers own the transaction and
 * the audit record; the entitlement cache for the org is cleared on every change. {@code organizations.subscription_plan}
 * is kept equal to the plan code (it still feeds plan-targeted announcements, module 21).
 */
@Service
@RequiredArgsConstructor
public class SubscriptionService {

    static final Set<String> STATUSES = Set.of("TRIALING", "ACTIVE", "PAST_DUE", "CANCELLED");

    private final JdbcTemplate jdbc;
    private final PlanEntitlements entitlements;

    /** Creates or replaces the org's subscription. {@code periodEnd} may be null (open-ended). */
    public void assign(long organizationId, String planCode, String status, LocalDateTime periodEnd, String currency) {
        String code = planCode == null ? "" : planCode.trim().toUpperCase(Locale.ROOT);
        List<Long> plan = jdbc.queryForList("SELECT id FROM plans WHERE code = ?", Long.class, code);
        if (plan.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Unknown plan: " + planCode);
        String st = status == null ? (PlanEntitlements.TRIAL.equals(code) ? "TRIALING" : "ACTIVE") : status.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(st)) throw new ApiException(ErrorCode.VALIDATION_FAILED, "status must be one of " + STATUSES + ".");
        String cur = currency == null || currency.isBlank() ? null : currency.trim().toUpperCase(Locale.ROOT);
        if (cur != null && !cur.equals("INR") && !cur.equals("AED")) throw new ApiException(ErrorCode.VALIDATION_FAILED, "currency must be INR or AED.");
        jdbc.update("INSERT INTO subscriptions (organization_id, plan_id, currency, status, period_start, period_end) VALUES (?, ?, ?, ?, NOW(6), ?) "
                        // MySQL applies these left to right: period_start must be compared before plan_id changes.
                        + "ON DUPLICATE KEY UPDATE period_start = IF(plan_id <> VALUES(plan_id), NOW(6), period_start), plan_id = VALUES(plan_id), "
                        + "currency = COALESCE(VALUES(currency), currency), status = VALUES(status), period_end = VALUES(period_end), updated_at = NOW(6)",
                organizationId, plan.get(0), cur, st, periodEnd == null ? null : java.sql.Timestamp.valueOf(periodEnd));
        jdbc.update("UPDATE organizations SET subscription_plan = ? WHERE id = ?", code, organizationId);
        entitlements.evict(organizationId);
    }

    /** The org's subscription, or the implicit one (TRIAL while the org is in trial, else LEGACY). */
    public Map<String, Object> current(long organizationId) {
        PlanEntitlements.Resolved r = entitlements.resolve(organizationId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("planCode", r.planCode());
        out.put("planName", r.planName());
        out.put("status", r.subscriptionStatus());
        out.put("trialEndsAt", r.trialEndsAt());
        out.put("enforced", r.enforced());
        List<Map<String, Object>> row = jdbc.queryForList("SELECT billing_cycle, next_invoice_on FROM subscriptions WHERE organization_id = ?", organizationId);
        out.put("explicit", !row.isEmpty());
        if (!row.isEmpty()) {
            out.put("billingCycle", row.get(0).get("billing_cycle"));
            out.put("nextInvoiceOn", row.get(0).get("next_invoice_on"));
        }
        return out;
    }
}
