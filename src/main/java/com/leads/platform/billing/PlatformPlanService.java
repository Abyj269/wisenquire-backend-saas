package com.leads.platform.billing;

import com.leads.entitlement.Feature;
import com.leads.entitlement.Metric;
import com.leads.entitlement.PlanEntitlements;
import com.leads.entitlement.SubscriptionService;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.platform.PlatformAudit;
import com.leads.platform.PlatformRole;
import com.leads.platform.PlatformTokens;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module 22 P3 (Step 7.1): plans, prices, per-organization overrides and subscriptions for the platform console.
 * Changes need FINANCE or PLATFORM_ADMIN and are audited ({@link PlatformAudit}); the entitlement cache is cleared on
 * this instance at once (others within 60 s). A price change adds a new {@code plan_prices} row from {@code validFrom}
 * (history is kept).
 */
@Service
@RequiredArgsConstructor
public class PlatformPlanService {

    private final JdbcTemplate jdbc;
    private final PlanEntitlements entitlements;
    private final SubscriptionService subscriptions;
    private final PlatformAudit audit;

    public record EntitlementChange(Boolean enabled, Long limit, Boolean unlimited, String reason) { }

    public record PriceChange(String currency, BigDecimal priceMonthly, BigDecimal priceYearly, LocalDateTime validFrom) { }

    /** Step 7.2 part B: billingCycle (MONTHLY|YEARLY) and nextInvoiceOn (the monthly job's next date; null = not invoiced) are optional. */
    public record SubscriptionChange(String planCode, String status, LocalDateTime periodEnd, String currency, String reason, String billingCycle,
                                     java.time.LocalDate nextInvoiceOn, Boolean force) { }

    /** Step 7.3: a plan's name, draft / public state and order (publishing a plan shows it on the tenants' plans page). */
    public record PlanChange(String name, Boolean draft, Boolean isPublic, Integer sortOrder) { }

    private static ApiException validation(String m) { return new ApiException(ErrorCode.VALIDATION_FAILED, m); }

    private static void requireBilling(PlatformTokens.Principal me) {
        if (!me.roles().contains(PlatformRole.PLATFORM_ADMIN) && !me.roles().contains(PlatformRole.FINANCE))
            throw new ApiException(ErrorCode.FORBIDDEN, "Only finance or a platform admin can change plans.");
    }

    /** "FEATURE" or "LIMIT" for a known key; 404 for an unknown one (keys are code-owned). */
    static String kindOf(String key) {
        for (Feature f : Feature.values()) if (f.name().equals(key)) return "FEATURE";
        if (Metric.byKey(key).isPresent()) return "LIMIT";
        throw new ApiException(ErrorCode.NOT_FOUND, "Unknown entitlement: " + key);
    }

    private long planId(String code) {
        List<Long> id = jdbc.queryForList("SELECT id FROM plans WHERE code = ?", Long.class, code == null ? "" : code.trim().toUpperCase(Locale.ROOT));
        if (id.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Unknown plan: " + code);
        return id.get(0);
    }

    private void requireOrg(long orgId) {
        if (jdbc.queryForList("SELECT id FROM organizations WHERE id = ?", orgId).isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Organization not found.");
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> plans() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> p : jdbc.queryForList("SELECT id, code, name, is_public, is_draft, trial_days, sort_order FROM plans ORDER BY sort_order, id")) {
            long id = ((Number) p.get("id")).longValue();
            Map<String, Object> plan = new LinkedHashMap<>(p);
            plan.remove("id");
            plan.put("prices", jdbc.queryForList("SELECT currency, price_monthly AS priceMonthly, price_yearly AS priceYearly, valid_from AS validFrom "
                    + "FROM plan_prices p WHERE plan_id = ? AND valid_from = (SELECT MAX(valid_from) FROM plan_prices q WHERE q.plan_id = p.plan_id "
                    + "AND q.currency = p.currency AND q.valid_from <= NOW(6)) ORDER BY currency", id));
            plan.put("entitlements", jdbc.queryForList("SELECT entitlement_key AS `key`, kind, enabled, limit_value AS `limit` FROM plan_entitlements "
                    + "WHERE plan_id = ? ORDER BY kind, entitlement_key", id));
            plan.put("subscribers", jdbc.queryForObject("SELECT COUNT(*) FROM subscriptions WHERE plan_id = ?", Long.class, id));
            out.add(plan);
        }
        return out;
    }

    @Transactional
    public void setPlanEntitlement(PlatformTokens.Principal me, String code, String key, EntitlementChange c) {
        requireBilling(me);
        long plan = planId(code);
        String kind = kindOf(key);
        if (c == null) throw validation("A request body is required.");
        boolean enabled = kind.equals("FEATURE") ? Boolean.TRUE.equals(c.enabled()) : true;
        Long limit = null;
        if (kind.equals("LIMIT")) {
            if (!Boolean.TRUE.equals(c.unlimited())) {
                if (c.limit() == null || c.limit() < 0) throw validation("Give limit (0 or more) or unlimited: true.");
                limit = c.limit();
            }
        } else if (c.enabled() == null) throw validation("enabled (true or false) is required for a feature.");
        jdbc.update("INSERT INTO plan_entitlements (plan_id, entitlement_key, kind, enabled, limit_value) VALUES (?,?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE enabled = VALUES(enabled), limit_value = VALUES(limit_value)", plan, key, kind, enabled, limit);
        entitlements.evictAll();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("plan", code);
        d.put("enabled", enabled);
        d.put("limit", limit);
        audit.record(null, me.id(), "PUT /platform/plans/{code}/entitlements/{key}", "plan-entitlement", code + "/" + key, d);
    }

    @Transactional
    public Map<String, Object> updatePlan(PlatformTokens.Principal me, String code, PlanChange c) {
        requireBilling(me);
        long plan = planId(code);
        if (c == null) throw validation("A request body is required.");
        String upper = code.trim().toUpperCase(Locale.ROOT);
        if ((upper.equals(PlanEntitlements.TRIAL) || upper.equals(PlanEntitlements.LEGACY)) && (c.draft() != null || c.isPublic() != null))
            throw validation("TRIAL and LEGACY are system plans: only the name and order can change.");
        if (c.name() != null && (c.name().isBlank() || c.name().length() > 100)) throw validation("name needs 1 to 100 characters.");
        if (c.name() != null) jdbc.update("UPDATE plans SET name = ? WHERE id = ?", c.name().trim(), plan);
        if (c.draft() != null) jdbc.update("UPDATE plans SET is_draft = ? WHERE id = ?", c.draft(), plan);
        if (c.isPublic() != null) jdbc.update("UPDATE plans SET is_public = ? WHERE id = ?", c.isPublic(), plan);
        if (c.sortOrder() != null) jdbc.update("UPDATE plans SET sort_order = ? WHERE id = ?", c.sortOrder(), plan);
        entitlements.evictAll();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", c.name());
        d.put("draft", c.draft());
        d.put("public", c.isPublic());
        d.put("sortOrder", c.sortOrder());
        audit.record(null, me.id(), "PUT /platform/plans/{code}", "plan", upper, d);
        return plans().stream().filter(p -> upper.equals(p.get("code"))).findFirst().orElseThrow();
    }

    @Transactional
    public void addPrice(PlatformTokens.Principal me, String code, PriceChange c) {
        requireBilling(me);
        long plan = planId(code);
        if (c == null || c.currency() == null) throw validation("currency, priceMonthly and priceYearly are required.");
        String cur = c.currency().trim().toUpperCase(Locale.ROOT);
        if (!cur.equals("INR") && !cur.equals("AED")) throw validation("currency must be INR or AED.");
        if (c.priceMonthly() == null || c.priceYearly() == null || c.priceMonthly().signum() < 0 || c.priceYearly().signum() < 0)
            throw validation("Prices must be 0 or more.");
        LocalDateTime from = c.validFrom() != null ? c.validFrom() : jdbc.queryForObject("SELECT NOW(6)", LocalDateTime.class);
        jdbc.update("INSERT INTO plan_prices (plan_id, currency, price_monthly, price_yearly, valid_from) VALUES (?,?,?,?,?)",
                plan, cur, c.priceMonthly(), c.priceYearly(), java.sql.Timestamp.valueOf(from));
        audit.record(null, me.id(), "POST /platform/plans/{code}/prices", "plan-price", code + "/" + cur,
                Map.of("monthly", c.priceMonthly(), "yearly", c.priceYearly(), "validFrom", String.valueOf(from)));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> tenant(long orgId) {
        requireOrg(orgId);
        PlanEntitlements.Resolved r = entitlements.resolve(orgId);
        Map<String, Object> out = new LinkedHashMap<>(subscriptions.current(orgId));
        out.put("features", r.features());
        Map<String, Object> limits = new LinkedHashMap<>();
        for (Metric m : Metric.values()) {
            Map<String, Object> l = new LinkedHashMap<>();
            l.put("limit", r.hasLimitKey(m) ? r.limit(m) : Long.valueOf(0));
            l.put("used", entitlements.used(orgId, m, r));
            limits.put(m.key, l);
        }
        out.put("limits", limits);
        out.put("overrides", jdbc.queryForList("SELECT entitlement_key AS `key`, enabled, limit_value AS `limit`, unlimited, reason, set_by AS setBy, set_at AS setAt "
                + "FROM organization_entitlement_overrides WHERE organization_id = ? ORDER BY entitlement_key", orgId));
        out.put("shadowBlocksLast30Days", jdbc.queryForList("SELECT entitlement_key AS `key`, COUNT(*) AS n, MAX(at) AS lastAt FROM entitlement_shadow_events "
                + "WHERE organization_id = ? AND at > NOW(6) - INTERVAL 30 DAY GROUP BY entitlement_key ORDER BY n DESC", orgId));
        return out;
    }

    @Transactional
    public void setOverride(PlatformTokens.Principal me, long orgId, String key, EntitlementChange c) {
        requireBilling(me);
        requireOrg(orgId);
        String kind = kindOf(key);
        if (c == null) throw validation("A request body is required.");
        String reason = c.reason() == null ? "" : c.reason().trim();
        if (reason.length() < 3 || reason.length() > 255) throw validation("Give a reason of 3 to 255 characters.");
        Boolean enabled = null;
        Long limit = null;
        boolean unlimited = false;
        if (kind.equals("FEATURE")) {
            if (c.enabled() == null) throw validation("enabled (true or false) is required for a feature.");
            enabled = c.enabled();
        } else if (Boolean.TRUE.equals(c.unlimited())) {
            unlimited = true;
        } else {
            if (c.limit() == null || c.limit() < 0) throw validation("Give limit (0 or more) or unlimited: true.");
            limit = c.limit();
        }
        jdbc.update("INSERT INTO organization_entitlement_overrides (organization_id, entitlement_key, enabled, limit_value, unlimited, reason, set_by) "
                        + "VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE enabled = VALUES(enabled), limit_value = VALUES(limit_value), "
                        + "unlimited = VALUES(unlimited), reason = VALUES(reason), set_by = VALUES(set_by), set_at = NOW(6)",
                orgId, key, enabled, limit, unlimited, reason, "platform:" + me.id());
        entitlements.evict(orgId);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("enabled", enabled);
        d.put("limit", limit);
        d.put("unlimited", unlimited);
        d.put("reason", reason);
        audit.record(orgId, me.id(), "PUT /platform/tenants/{id}/entitlement-overrides/{key}", "entitlement-override", key, d);
    }

    @Transactional
    public void clearOverride(PlatformTokens.Principal me, long orgId, String key) {
        requireBilling(me);
        requireOrg(orgId);
        kindOf(key);
        jdbc.update("DELETE FROM organization_entitlement_overrides WHERE organization_id = ? AND entitlement_key = ?", orgId, key);
        entitlements.evict(orgId);
        audit.record(orgId, me.id(), "DELETE /platform/tenants/{id}/entitlement-overrides/{key}", "entitlement-override", key, null);
    }

    @Transactional
    public Map<String, Object> changeSubscription(PlatformTokens.Principal me, long orgId, SubscriptionChange c) {
        requireBilling(me);
        requireOrg(orgId);
        if (c == null || c.planCode() == null) throw validation("planCode is required.");
        String reason = c.reason() == null ? "" : c.reason().trim();
        if (reason.length() < 3 || reason.length() > 255) throw validation("Give a reason of 3 to 255 characters.");
        Map<String, Object> before = subscriptions.current(orgId);
        // Step 7.3: a move below current use is refused (listing what blocks it) unless FINANCE forces it (audited).
        String target = c.planCode().trim().toUpperCase(Locale.ROOT);
        java.util.List<Map<String, Object>> blockers = target.equals(before.get("planCode")) ? java.util.List.of() : entitlements.blockers(orgId, planId(target));
        if (!blockers.isEmpty() && !Boolean.TRUE.equals(c.force()))
            throw new ApiException(ErrorCode.ENTITLEMENT_LIMIT, "The organization uses more than plan " + target + " allows; reduce use first or force the change.",
                    Map.of("blockers", blockers, "plan", target));
        String cycle = c.billingCycle() == null ? null : c.billingCycle().trim().toUpperCase(Locale.ROOT);
        if (cycle != null && !cycle.equals("MONTHLY") && !cycle.equals("YEARLY")) throw validation("billingCycle must be MONTHLY or YEARLY.");
        subscriptions.assign(orgId, c.planCode(), c.status(), c.periodEnd(), c.currency());
        if (cycle != null) jdbc.update("UPDATE subscriptions SET billing_cycle = ? WHERE organization_id = ?", cycle, orgId);
        if (c.nextInvoiceOn() != null) jdbc.update("UPDATE subscriptions SET next_invoice_on = ? WHERE organization_id = ?", c.nextInvoiceOn(), orgId);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("from", before.get("planCode"));
        d.put("to", c.planCode().trim().toUpperCase(Locale.ROOT));
        d.put("status", c.status());
        d.put("reason", reason);
        if (cycle != null) d.put("billingCycle", cycle);
        if (c.nextInvoiceOn() != null) d.put("nextInvoiceOn", c.nextInvoiceOn().toString());
        if (!blockers.isEmpty()) d.put("forcedOver", blockers);
        audit.record(orgId, me.id(), "PUT /platform/tenants/{id}/subscription", "subscription", orgId, d);
        return subscriptions.current(orgId);
    }
}
