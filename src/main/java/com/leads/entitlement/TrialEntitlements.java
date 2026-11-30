package com.leads.entitlement;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.service.CompanyClock;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/**
 * Module 20 P2 (Step 6.9a): the default {@link EntitlementService} until module 22. Organizations that are TRIAL and
 * have flag {@code entitlements.trial_limits} on (self-signups get it) have the confirmed trial limits; every other
 * organization is unlimited, exactly as {@link UnlimitedEntitlements} was (existing clients are ACTIVE and flag-off).
 * <ul>
 *   <li>{@link Metric#USERS} 3, {@link Metric#WHATSAPP_NUMBERS} 1: 409 ENTITLEMENT_LIMIT.</li>
 *   <li>{@link Metric#WA_BUSINESS_INITIATED_PER_DAY} 50 template messages a day in the company's timezone: 429 TRIAL_SEND_CAP.</li>
 *   <li>{@link Feature#BROADCAST}: 403 FEATURE_NOT_IN_PLAN until the business is verified (module 21's toggle).</li>
 * </ul>
 * The limits are code defaults here so module 22 can replace this bean with real plan data. Read-only checks: no row
 * lock, no external call.
 */
public class TrialEntitlements implements EntitlementService {

    public static final long TRIAL_USERS = 3;
    public static final long TRIAL_WHATSAPP_NUMBERS = 1;
    public static final long TRIAL_BUSINESS_INITIATED_PER_DAY = 50;

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final Clock clock;

    public TrialEntitlements(JdbcTemplate jdbc, FeatureFlags flags, Clock clock) {
        this.jdbc = jdbc;
        this.flags = flags;
        this.clock = clock;
    }

    /** status and verification of a limited trial org; null when the org has no limits. */
    private Map<String, Object> limitedTrial(long organizationId) {
        if (!flags.isOn(FeatureFlag.ENTITLEMENTS_TRIAL_LIMITS, organizationId)) return null;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT status, business_verified_at FROM organizations WHERE id = ?", organizationId);
        if (rows.isEmpty() || !"TRIAL".equals(rows.get(0).get("status"))) return null;
        return rows.get(0);
    }

    public static Long limit(Metric metric) {
        return switch (metric) {
            case USERS -> TRIAL_USERS;
            case WHATSAPP_NUMBERS -> TRIAL_WHATSAPP_NUMBERS;
            case WA_BUSINESS_INITIATED_PER_DAY -> TRIAL_BUSINESS_INITIATED_PER_DAY;
            default -> null;
        };
    }

    @Override
    public void require(long organizationId, Feature feature) {
        if (feature != Feature.BROADCAST) return;
        Map<String, Object> trial = limitedTrial(organizationId);
        if (trial != null && trial.get("business_verified_at") == null) throw new FeatureNotInPlanException(feature);
    }

    @Override
    public void check(long organizationId, Metric metric, long n) {
        Long limit = limit(metric);
        if (limit == null || limitedTrial(organizationId) == null) return;
        long current = current(organizationId, metric);
        if (current + n <= limit) return;
        if (metric == Metric.WA_BUSINESS_INITIATED_PER_DAY) {
            throw new ApiException(ErrorCode.TRIAL_SEND_CAP, "Your trial allows " + limit + " template messages a day. Try again tomorrow or upgrade.",
                    Map.of("metric", metric.key, "limit", limit, "current", current, "upgradeUrl", "/billing/plans"));
        }
        throw new EntitlementLimitException(metric, limit, current);
    }

    long current(long organizationId, Metric metric) {
        return switch (metric) {
            case USERS -> count("SELECT COUNT(*) FROM users WHERE organization_id = ? AND is_active = b'1' AND is_super_admin = b'0'", organizationId);
            case WHATSAPP_NUMBERS -> count("SELECT COUNT(*) FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id "
                    + "WHERE c.organization_id = ? AND w.is_active = b'1'", organizationId);
            case WA_BUSINESS_INITIATED_PER_DAY -> templatesToday(organizationId);
            default -> 0;
        };
    }

    /** Template messages sent (or being sent) today, today being each company's own calendar day (D15). */
    private long templatesToday(long organizationId) {
        long total = 0;
        for (Map<String, Object> c : jdbc.queryForList("SELECT id, timezone FROM companies WHERE organization_id = ?", organizationId)) {
            ZoneId zone;
            try {
                zone = c.get("timezone") == null ? CompanyClock.SERVER_ZONE : ZoneId.of((String) c.get("timezone"));
            } catch (Exception e) {
                zone = CompanyClock.SERVER_ZONE;
            }
            LocalDateTime startServer = dayStartServer(clock.instant(), zone);
            total += count("SELECT COUNT(*) FROM whatsapp_messages m JOIN whatsapp_conversations v ON v.id = m.conversation_id "
                    + "WHERE v.company_id = ? AND m.direction = 'OUTBOUND' AND m.message_type = 'TEMPLATE' AND m.created_at >= ? "
                    + "AND (m.status IS NULL OR m.status <> 'FAILED')", c.get("id"), startServer);
        }
        return total;
    }

    /** The start of the company's current calendar day, as server wall-clock time (golden-tested, D15). */
    static LocalDateTime dayStartServer(java.time.Instant now, ZoneId companyZone) {
        return now.atZone(companyZone).toLocalDate().atStartOfDay(companyZone).withZoneSameInstant(CompanyClock.SERVER_ZONE).toLocalDateTime();
    }

    private long count(String sql, Object... args) {
        Number n = jdbc.queryForObject(sql, Number.class, args);
        return n == null ? 0 : n.longValue();
    }

    @Override public void consume(long organizationId, Metric metric, long n) { check(organizationId, metric, n); }
    @Override public void release(long organizationId, Metric metric, long n) { }
}
