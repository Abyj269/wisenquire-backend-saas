package com.leads.entitlement;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.service.CompanyClock;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Module 22 P3 (Step 7.1): the real {@link EntitlementService}, from plan data (V95).
 * <ul>
 *   <li><b>Resolution</b>: per-org override, then the subscription's plan, then deny (a key the plan lacks). An
 *       organization without a subscription row is on TRIAL while its status is TRIAL, else LEGACY (unlimited).
 *       Cached 60 s per organization; {@link #evict} on every change (other instances catch up within the TTL).</li>
 *   <li><b>Enforcement</b>: flag {@code billing.enforce} on for the org, or the confirmed trial limits (plan TRIAL,
 *       status TRIAL, flag {@code entitlements.trial_limits}; module 20 behaviour unchanged). Otherwise <b>shadow
 *       mode</b>: a would-be block is logged, counted ({@code entitlement.shadow.blocks}) and stored in
 *       {@code entitlement_shadow_events}, and the call goes ahead.</li>
 *   <li><b>Counting</b>: metered limits ({@link Metric#metered()}) use {@code usage_counters}; {@link #consume} is one
 *       atomic conditional UPDATE (no read-then-write race, no lock held across anything else); the others are counted
 *       live from the data. "Today" and "this month" are the organization's company timezone (D15).</li>
 *   <li>TRIAL plan: BROADCAST is allowed once the business is verified (module 21's toggle).</li>
 * </ul>
 */
@Slf4j
@Service
public class PlanEntitlements implements EntitlementService {

    public static final String TRIAL = "TRIAL";
    public static final String LEGACY = "LEGACY";

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final Clock clock;
    private final ObjectProvider<MeterRegistry> meters;
    private final Cache<Long, Resolved> cache = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(60)).maximumSize(50_000).build();

    public PlanEntitlements(JdbcTemplate jdbc, FeatureFlags flags, Clock clock, ObjectProvider<MeterRegistry> meters) {
        this.jdbc = jdbc;
        this.flags = flags;
        this.clock = clock;
        this.meters = meters;
    }

    /** The effective entitlements of one organization. limits: key -> limit (null = unlimited); a missing key = denied. */
    public record Resolved(String planCode, String planName, String subscriptionStatus, LocalDateTime trialEndsAt, boolean trialLimited,
                           boolean enforced, Map<String, Boolean> features, Map<String, Long> limits, ZoneId zone) {
        public boolean feature(Feature f) { return Boolean.TRUE.equals(features.get(f.name())); }
        public boolean hasLimitKey(Metric m) { return limits.containsKey(m.key); }
        public Long limit(Metric m) { return limits.get(m.key); }
    }

    public void evict(long organizationId) { cache.invalidate(organizationId); }

    public void evictAll() { cache.invalidateAll(); }

    public Resolved resolve(long organizationId) {
        return cache.get(organizationId, this::load);
    }

    private Resolved load(long org) {
        List<Map<String, Object>> o = jdbc.queryForList("SELECT status, trial_ends_at, business_verified_at FROM organizations WHERE id = ?", org);
        String orgStatus = o.isEmpty() ? null : (String) o.get(0).get("status");
        boolean verified = !o.isEmpty() && o.get(0).get("business_verified_at") != null;
        LocalDateTime trialEnds = o.isEmpty() ? null : com.leads.tenant.lifecycle.TenantLifecycleJob.dateTime(o.get(0).get("trial_ends_at"));
        List<Map<String, Object>> sub = jdbc.queryForList("SELECT p.code, p.name, s.status FROM subscriptions s JOIN plans p ON p.id = s.plan_id "
                + "WHERE s.organization_id = ?", org);
        String code = !sub.isEmpty() ? (String) sub.get(0).get("code") : ("TRIAL".equals(orgStatus) ? TRIAL : LEGACY);
        String subStatus = !sub.isEmpty() ? (String) sub.get(0).get("status") : ("TRIAL".equals(orgStatus) ? "TRIALING" : "ACTIVE");
        String name = !sub.isEmpty() ? (String) sub.get(0).get("name") : null;

        Map<String, Boolean> features = new LinkedHashMap<>();
        Map<String, Long> limits = new LinkedHashMap<>();
        for (Map<String, Object> e : jdbc.queryForList("SELECT e.entitlement_key, e.kind, e.enabled, e.limit_value, p.name FROM plan_entitlements e "
                + "JOIN plans p ON p.id = e.plan_id WHERE p.code = ?", code)) {
            if (name == null) name = (String) e.get("name");
            String key = (String) e.get("entitlement_key");
            if ("FEATURE".equals(e.get("kind"))) features.put(key, truthy(e.get("enabled")));
            else limits.put(key, e.get("limit_value") == null ? null : ((Number) e.get("limit_value")).longValue());
        }
        for (Map<String, Object> ov : jdbc.queryForList("SELECT entitlement_key, enabled, limit_value, unlimited FROM organization_entitlement_overrides "
                + "WHERE organization_id = ?", org)) {
            String key = (String) ov.get("entitlement_key");
            boolean isFeature = java.util.Arrays.stream(Feature.values()).anyMatch(f -> f.name().equals(key));
            if (isFeature) {
                if (ov.get("enabled") != null) features.put(key, truthy(ov.get("enabled")));
            } else if (truthy(ov.get("unlimited"))) {
                limits.put(key, null);
            } else if (ov.get("limit_value") != null) {
                limits.put(key, ((Number) ov.get("limit_value")).longValue());
            }
        }
        if (TRIAL.equals(code) && verified) features.put(Feature.BROADCAST.name(), true); // verified trial may broadcast
        boolean trialLimited = TRIAL.equals(code) && "TRIAL".equals(orgStatus) && flags.isOn(FeatureFlag.ENTITLEMENTS_TRIAL_LIMITS, org);
        boolean enforced = trialLimited || flags.isOn(FeatureFlag.BILLING_ENFORCE, org);
        return new Resolved(code, name, subStatus, trialEnds, trialLimited, enforced,
                Collections.unmodifiableMap(features), Collections.unmodifiableMap(limits), zoneOf(org));
    }

    private ZoneId zoneOf(long org) {
        List<String> z = jdbc.queryForList("SELECT timezone FROM companies WHERE organization_id = ? ORDER BY id LIMIT 1", String.class, org);
        try {
            return z.isEmpty() || z.get(0) == null ? CompanyClock.SERVER_ZONE : ZoneId.of(z.get(0));
        } catch (Exception e) {
            return CompanyClock.SERVER_ZONE;
        }
    }

    // ---------------------------------------------------------------- EntitlementService

    @Override
    public void require(long organizationId, Feature feature) {
        Resolved r = resolve(organizationId);
        if (r.feature(feature)) return;
        block(organizationId, r, feature.name(), null, null, 1, () -> new FeatureNotInPlanException(feature));
    }

    @Override
    public boolean allows(long organizationId, Feature feature) {
        Resolved r = resolve(organizationId);
        return r.feature(feature) || !r.enforced();
    }

    @Override
    public void check(long organizationId, Metric metric, long n) {
        Resolved r = resolve(organizationId);
        if (r.hasLimitKey(metric) && r.limit(metric) == null) return; // unlimited
        long limit = r.hasLimitKey(metric) ? r.limit(metric) : 0;     // a key the plan lacks = denied
        long current = used(organizationId, metric, r);
        if (current + n <= limit) return;
        block(organizationId, r, metric.key, limit, current, n, () -> limitError(metric, limit, current));
    }

    @Override
    public void consume(long organizationId, Metric metric, long n) {
        if (!metric.metered()) { check(organizationId, metric, n); return; }
        Resolved r = resolve(organizationId);
        Long limit = r.hasLimitKey(metric) ? r.limit(metric) : Long.valueOf(0);
        boolean unlimited = r.hasLimitKey(metric) && r.limit(metric) == null;
        String period = period(metric, r.zone());
        jdbc.update("INSERT IGNORE INTO usage_counters (organization_id, metric, period, used) VALUES (?, ?, ?, 0)", organizationId, metric.key, period);
        int done = unlimited
                ? jdbc.update("UPDATE usage_counters SET used = used + ? WHERE organization_id = ? AND metric = ? AND period = ?", n, organizationId, metric.key, period)
                : jdbc.update("UPDATE usage_counters SET used = used + ? WHERE organization_id = ? AND metric = ? AND period = ? AND used + ? <= ?",
                        n, organizationId, metric.key, period, n, limit);
        if (done == 1) return;
        long current = counter(organizationId, metric, period);
        block(organizationId, r, metric.key, limit, current, n, () -> limitError(metric, limit, current));
        // Shadow mode: the use still happens and is counted.
        jdbc.update("UPDATE usage_counters SET used = used + ? WHERE organization_id = ? AND metric = ? AND period = ?", n, organizationId, metric.key, period);
    }

    @Override
    public void record(long organizationId, Metric metric, long delta) {
        if (!metric.metered() || delta == 0) return;
        String period = period(metric, resolve(organizationId).zone());
        jdbc.update("INSERT IGNORE INTO usage_counters (organization_id, metric, period, used) VALUES (?, ?, ?, 0)", organizationId, metric.key, period);
        jdbc.update("UPDATE usage_counters SET used = GREATEST(used + ?, 0) WHERE organization_id = ? AND metric = ? AND period = ?",
                delta, organizationId, metric.key, period);
    }

    @Override
    public void release(long organizationId, Metric metric, long n) {
        if (!metric.metered()) return;
        String period = period(metric, resolve(organizationId).zone());
        jdbc.update("UPDATE usage_counters SET used = GREATEST(used - ?, 0) WHERE organization_id = ? AND metric = ? AND period = ?", n, organizationId, metric.key, period);
    }

    private static ApiException limitError(Metric metric, long limit, long current) {
        if (metric == Metric.WA_BUSINESS_INITIATED_PER_DAY) {
            return new ApiException(ErrorCode.TRIAL_SEND_CAP, "Your trial allows " + limit + " template messages a day. Try again tomorrow or upgrade.",
                    Map.of("metric", metric.key, "limit", limit, "current", current, "upgradeUrl", "/billing/plans"));
        }
        return new EntitlementLimitException(metric, limit, current);
    }

    /** Enforced: throw. Shadow mode: log, count, record, and let the call go ahead. */
    private void block(long org, Resolved r, String key, Long limit, Long current, long requested, java.util.function.Supplier<ApiException> error) {
        if (r.enforced()) throw error.get();
        log.info("Entitlement shadow block: org {} plan {} key {} limit {} current {} requested {}", org, r.planCode(), key, limit, current, requested);
        MeterRegistry registry = meters.getIfAvailable();
        if (registry != null) registry.counter("entitlement.shadow.blocks", "key", key, "plan", r.planCode()).increment();
        try {
            jdbc.update("INSERT INTO entitlement_shadow_events (organization_id, entitlement_key, limit_value, current_value, requested) VALUES (?,?,?,?,?)",
                    org, key, limit, current, requested);
        } catch (RuntimeException e) {
            log.warn("Could not record the shadow block for org {}: {}", org, e.getMessage());
        }
    }

    // ---------------------------------------------------------------- plan changes (Step 7.3)

    /** Limits counted live from the data: moving to a plan below current use would leave the org over its limits. */
    public static final java.util.List<Metric> LIVE_LIMITS = java.util.List.of(Metric.USERS, Metric.COMPANIES, Metric.BRANCHES, Metric.WHATSAPP_NUMBERS,
            Metric.AUTOMATIONS, Metric.BROADCAST_ACTIVE_PER_ORG, Metric.AD_CONNECTIONS);

    /**
     * What blocks moving the organization to {@code planId}: each live limit whose effective value on that plan (the
     * org's override first, else the plan's, else 0 = denied) is below current use. Monthly counters never block (they
     * reset). Empty = the change is allowed.
     */
    public java.util.List<Map<String, Object>> blockers(long org, long planId) {
        Resolved r = resolve(org);
        Map<String, Map<String, Object>> plan = new java.util.HashMap<>();
        for (Map<String, Object> e : jdbc.queryForList("SELECT entitlement_key, limit_value FROM plan_entitlements WHERE plan_id = ? AND kind = 'LIMIT'", planId))
            plan.put((String) e.get("entitlement_key"), e);
        Map<String, Map<String, Object>> overrides = new java.util.HashMap<>();
        for (Map<String, Object> o : jdbc.queryForList("SELECT entitlement_key, limit_value, unlimited FROM organization_entitlement_overrides WHERE organization_id = ?", org))
            overrides.put((String) o.get("entitlement_key"), o);
        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (Metric m : LIVE_LIMITS) {
            Long limit;
            Map<String, Object> o = overrides.get(m.key);
            if (o != null && (Boolean.TRUE.equals(o.get("unlimited")) || (o.get("unlimited") instanceof Number n && n.intValue() != 0))) continue;
            if (o != null && o.get("limit_value") != null) limit = ((Number) o.get("limit_value")).longValue();
            else if (plan.containsKey(m.key)) {
                Object v = plan.get(m.key).get("limit_value");
                if (v == null) continue; // unlimited on that plan
                limit = ((Number) v).longValue();
            } else limit = 0L;
            long used = used(org, m, r);
            if (used > limit) {
                Map<String, Object> b = new java.util.LinkedHashMap<>();
                b.put("metric", m.key);
                b.put("limit", limit);
                b.put("current", used);
                out.add(b);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- usage

    /** Current use of a limit (metered: this period's counter; otherwise counted live). */
    public long used(long org, Metric metric, Resolved r) {
        if (metric.metered()) return counter(org, metric, period(metric, r.zone()));
        return switch (metric) {
            case USERS -> count("SELECT COUNT(*) FROM users WHERE organization_id = ? AND is_active = b'1' AND is_super_admin = b'0'", org);
            case COMPANIES -> count("SELECT COUNT(*) FROM companies WHERE organization_id = ? AND is_active = b'1'", org);
            case BRANCHES -> count("SELECT COUNT(*) FROM branches b JOIN companies c ON c.id = b.company_id WHERE c.organization_id = ? AND b.is_active = b'1'", org);
            case WHATSAPP_NUMBERS -> count("SELECT COUNT(*) FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id "
                    + "WHERE c.organization_id = ? AND w.is_active = b'1'", org);
            case AUTOMATIONS -> count("SELECT COUNT(*) FROM automations a JOIN companies c ON c.id = a.company_id WHERE c.organization_id = ? AND a.status = 'ACTIVE'", org);
            case BROADCAST_ACTIVE_PER_ORG -> count("SELECT COUNT(*) FROM broadcasts b JOIN companies c ON c.id = b.company_id "
                    + "WHERE c.organization_id = ? AND b.status IN ('SCHEDULED','SENDING') AND b.deleted_at IS NULL", org);
            case AD_CONNECTIONS -> count("SELECT COUNT(*) FROM ad_account_connections a JOIN companies c ON c.id = a.company_id WHERE c.organization_id = ? AND a.is_active = b'1'", org);
            case WA_BUSINESS_INITIATED_PER_DAY -> templatesToday(org);
            case LEADS_PER_MONTH -> leadsThisMonth(org);
            default -> 0;
        };
    }

    /** Template messages sent (or being sent) today, today being each company's own calendar day (D15). */
    private long templatesToday(long org) {
        long total = 0;
        for (Map<String, Object> c : jdbc.queryForList("SELECT id, timezone FROM companies WHERE organization_id = ?", org)) {
            ZoneId zone;
            try {
                zone = c.get("timezone") == null ? CompanyClock.SERVER_ZONE : ZoneId.of((String) c.get("timezone"));
            } catch (Exception e) {
                zone = CompanyClock.SERVER_ZONE;
            }
            total += count("SELECT COUNT(*) FROM whatsapp_messages m JOIN whatsapp_conversations v ON v.id = m.conversation_id "
                    + "WHERE v.company_id = ? AND m.direction = 'OUTBOUND' AND m.message_type = 'TEMPLATE' AND m.created_at >= ? "
                    + "AND (m.status IS NULL OR m.status <> 'FAILED')", c.get("id"), TrialEntitlements.dayStartServer(clock.instant(), zone));
        }
        return total;
    }

    /**
     * Module 06 P3 (Step 7.6): leads created this month, each company's month in its own timezone (D15): an
     * Asia/Kolkata company's month starts at 00:00 IST on the 1st (22:30 server time the day before).
     */
    private long leadsThisMonth(long org) {
        long total = 0;
        for (Map<String, Object> c : jdbc.queryForList("SELECT id, timezone FROM companies WHERE organization_id = ?", org)) {
            total += count("SELECT COUNT(*) FROM leads WHERE company_id = ? AND created_at >= ?", c.get("id"),
                    monthStartServer(clock.instant(), zoneOf((String) c.get("timezone"))));
        }
        return total;
    }

    /** The first day of the current month at 00:00 in {@code zone}, as server wall-clock (what created_at stores). */
    static java.time.LocalDateTime monthStartServer(java.time.Instant now, ZoneId zone) {
        return now.atZone(zone).toLocalDate().withDayOfMonth(1).atStartOfDay(zone)
                .withZoneSameInstant(CompanyClock.SERVER_ZONE).toLocalDateTime();
    }

    private static ZoneId zoneOf(String tz) {
        try {
            return tz == null || tz.isBlank() ? CompanyClock.SERVER_ZONE : ZoneId.of(tz);
        } catch (Exception e) {
            return CompanyClock.SERVER_ZONE;
        }
    }

    /** The counter period: 'YYYY-MM' in the organization's timezone for monthly metrics, else 'ALL'. */
    static String period(Metric metric, ZoneId zone, java.time.Instant now) {
        if (!metric.monthly()) return "ALL";
        ZonedDateTime local = now.atZone(zone);
        return String.format("%04d-%02d", local.getYear(), local.getMonthValue());
    }

    private String period(Metric metric, ZoneId zone) { return period(metric, zone, clock.instant()); }

    private long counter(long org, Metric metric, String period) {
        List<Long> v = jdbc.queryForList("SELECT used FROM usage_counters WHERE organization_id = ? AND metric = ? AND period = ?", Long.class, org, metric.key, period);
        return v.isEmpty() || v.get(0) == null ? 0 : v.get(0);
    }

    private long count(String sql, Object... args) {
        Number n = jdbc.queryForObject(sql, Number.class, args);
        return n == null ? 0 : n.longValue();
    }

    private static boolean truthy(Object v) { return Boolean.TRUE.equals(v) || (v instanceof Number n && n.intValue() == 1); }
}
