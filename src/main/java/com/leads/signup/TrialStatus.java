package com.leads.signup;

import com.leads.entitlement.TrialEntitlements;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.Organization;
import com.leads.model.enums.OrganizationStatus;
import lombok.Builder;
import lombok.Getter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

/**
 * Module 20 (2026-12-07, owner): the trial an organization is in, for the trial banner and the Getting-started summary,
 * and the rule that an ended trial may use nothing but sign-in, Plan &amp; Billing and the data export.
 * <p>
 * Only organizations in status TRIAL have a trial; existing clients are ACTIVE (V51) and never get one, so nothing
 * changes for them (owner decision: no flag). {@code trial_ends_at} and "now" are both on the storage clock, like
 * {@link com.leads.service.TenantStatusPolicy}: a timestamp comparison, not a calendar decision.
 */
@Component
public class TrialStatus {

    /** What the app shows about a trial. The limits are present only when the trial limits apply to the org. */
    @Getter
    @Builder
    public static class TrialInfo {
        private final LocalDateTime endsAt;
        private final long daysLeft;
        private final boolean expired;
        private final Long maxUsers;
        private final Long maxWhatsappNumbers;
        private final Long businessMessagesPerDay;
        private final boolean broadcastAllowed;
    }

    /**
     * API paths (after the /api/v1 context path) an ended trial may still use: the session itself, Plan &amp; Billing,
     * the caller's own entitlements and legal acceptances, and the full data export. Everything else answers 402.
     */
    static final List<String> ALLOWED_AFTER_END = List.of("/auth/", "/billing/", "/me/", "/public/");
    private static final Set<String> BILLING_NOT_FOR_TENANTS = Set.of("/billing/webhook/");

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;

    public TrialStatus(JdbcTemplate jdbc, FeatureFlags flags) {
        this.jdbc = jdbc;
        this.flags = flags;
    }

    /** True when the organization is in TRIAL and its end has passed. */
    public static boolean ended(Organization org, LocalDateTime now) {
        return org != null && org.getStatus() == OrganizationStatus.TRIAL && org.getTrialEndsAt() != null && !now.isBefore(org.getTrialEndsAt());
    }

    /** Whole days left, rounded up (0 once ended). */
    static long daysLeft(LocalDateTime endsAt, LocalDateTime now) {
        if (!now.isBefore(endsAt)) return 0;
        long minutes = Duration.between(now, endsAt).toMinutes();
        return (minutes + 24 * 60 - 1) / (24 * 60);
    }

    /** May a request to this path (context path removed) go through for an organization whose trial has ended? */
    public static boolean allowedAfterEnd(String path) {
        if (path == null) return false;
        if (path.startsWith("/api/v1/")) path = path.substring("/api/v1".length()); // WAR deployments keep the prefix in the path
        if (BILLING_NOT_FOR_TENANTS.stream().anyMatch(path::startsWith)) return false;
        if (ALLOWED_AFTER_END.stream().anyMatch(path::startsWith) || path.equals("/billing")) return true;
        // The full data export of the organization (request, list, status); the download itself is under /public/.
        return path.matches("/tenant/organizations/\\d+/exports(/\\d+)?");
    }

    /** The trial of this organization, or null when it is not in a trial. */
    public TrialInfo of(Organization org) {
        if (org == null || org.getStatus() != OrganizationStatus.TRIAL || org.getTrialEndsAt() == null) return null;
        LocalDateTime now = LocalDateTime.now();
        boolean limits = flags.isOn(FeatureFlag.ENTITLEMENTS_TRIAL_LIMITS, org.getId());
        Boolean verified = jdbc.query("SELECT business_verified_at IS NOT NULL FROM organizations WHERE id = ?",
                rs -> rs.next() ? rs.getBoolean(1) : Boolean.FALSE, org.getId());
        return TrialInfo.builder()
                .endsAt(org.getTrialEndsAt())
                .daysLeft(daysLeft(org.getTrialEndsAt(), now))
                .expired(ended(org, now))
                .maxUsers(limits ? TrialEntitlements.TRIAL_USERS : null)
                .maxWhatsappNumbers(limits ? TrialEntitlements.TRIAL_WHATSAPP_NUMBERS : null)
                .businessMessagesPerDay(limits ? TrialEntitlements.TRIAL_BUSINESS_INITIATED_PER_DAY : null)
                .broadcastAllowed(!limits || Boolean.TRUE.equals(verified))
                .build();
    }
}
