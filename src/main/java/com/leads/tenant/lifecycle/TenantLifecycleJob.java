package com.leads.tenant.lifecycle;

import com.leads.jobs.JobLocks;
import com.leads.jobs.JobRuns;
import com.leads.jobs.ScheduledJob;
import com.leads.mail.EmailOutbox;
import com.leads.mail.MailTemplate;
import com.leads.service.CompanyClock;
import com.leads.tenant.data.TenantPurge;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Module 03 P2 (Step 6.4) item 3: the daily tenant-lifecycle job (owner choice "Standard", 2026-11-27). Writes are
 * already blocked at request time by {@code TenantStatusPolicy} (trial ended, PAST_DUE after the 7-day grace,
 * SUSPENDED, CANCELLED); this job sends the emails and moves organizations on:
 * <pre>
 *   TRIAL      3 days before trial_ends_at   email TRIAL_EXPIRING
 *              at trial_ends_at              email TRIAL_ENDED (read-only from now on)
 *              30 days after trial_ends_at   -> CANCELLED (deleted_at = now), email ACCOUNT_CANCELLED
 *   PAST_DUE   on entering PAST_DUE          email PAYMENT_FAILED (read-only after the 7-day grace)
 *              21 days after entering        -> SUSPENDED, email ACCOUNT_SUSPENDED
 *   SUSPENDED  stays until a platform admin acts
 *   CANCELLED  (no deleted_at yet)           deleted_at = now, email ACCOUNT_CANCELLED
 *              30 days after deleted_at      purge (dry run unless tenant.purge.mode=ENABLED)
 * </pre>
 * Every step is recorded in {@code organization_lifecycle_events} in the same short transaction as its status change
 * and queued emails, so it happens once even if the job runs twice. Existing clients are ACTIVE: nothing happens to
 * them. Kill switch: {@code tenant.lifecycle.enabled=false}.
 */
@Slf4j
@Component
public class TenantLifecycleJob {

    public enum Mode { DRY_RUN, ENABLED }

    /** What one pass did (for tests and the log). */
    public record Result(int emails, int statusChanges, int purges, int dryRuns) { }

    static final int TRIAL_WARNING_DAYS = 3;
    static final int TRIAL_CANCEL_AFTER_DAYS = 30;
    static final int PAST_DUE_SUSPEND_AFTER_DAYS = 21;
    static final int PURGE_AFTER_DAYS = 30;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final EmailOutbox outbox;
    private final TenantPurge purge;
    private final CompanyClock clock;
    private final boolean enabled;
    private final Mode purgeMode;
    private final String publicUrl;

    public TenantLifecycleJob(JdbcTemplate jdbc, PlatformTransactionManager transactions, EmailOutbox outbox, TenantPurge purge, CompanyClock clock,
                              @Value("${tenant.lifecycle.enabled:true}") boolean enabled,
                              @Value("${tenant.purge.mode:DRY_RUN}") Mode purgeMode,
                              @Value("${app.public-url:http://localhost:4200}") String publicUrl) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.outbox = outbox;
        this.purge = purge;
        this.clock = clock;
        this.enabled = enabled;
        this.purgeMode = purgeMode;
        this.publicUrl = publicUrl.replaceAll("/+$", "");
    }

    @Scheduled(cron = "${tenant.lifecycle.cron:0 15 3 * * *}", zone = "Asia/Kolkata")
    @SchedulerLock(name = JobLocks.TENANT_LIFECYCLE, lockAtMostFor = "PT2H", lockAtLeastFor = "PT1M")
    public void run() {
        JobRuns.record(ScheduledJob.TENANT_LIFECYCLE);
        if (!enabled) return;
        Result r = runAt(clock.serverNow(), purgeMode, null);
        log.info("[TENANT LIFECYCLE] {} emails, {} status changes, {} purges, {} purge dry runs", r.emails(), r.statusChanges(), r.purges(), r.dryRuns());
    }

    /**
     * One pass as of {@code now} (server-local time, like the stored timestamps). Tests pass their own "now" and the
     * organizations to look at ({@code onlyOrgs}); null = every organization (the scheduled run).
     */
    public Result runAt(LocalDateTime now, Mode mode, Collection<Long> onlyOrgs) {
        int[] c = new int[4]; // emails, status changes, purges, dry runs
        Timestamp t = Timestamp.valueOf(now);
        String only = onlyOrgs == null ? "" : onlyOrgs.isEmpty() ? " AND 1 = 0"
                : " AND id IN (" + String.join(",", onlyOrgs.stream().map(id -> String.valueOf(id.longValue())).toList()) + ")";

        // ---- TRIAL
        for (Map<String, Object> o : jdbc.queryForList("SELECT id, name, trial_ends_at FROM organizations WHERE status = 'TRIAL' "
                + "AND trial_ends_at IS NOT NULL AND trial_ends_at <= ? + INTERVAL " + TRIAL_WARNING_DAYS + " DAY" + only, t)) {
            long id = id(o);
            LocalDateTime ends = dateTime(o.get("trial_ends_at"));
            String period = ends.toString();
            if (!now.isBefore(ends.plusDays(TRIAL_CANCEL_AFTER_DAYS))) {
                if (step(id, "TRIAL_CANCELLED", period, () -> {
                    jdbc.update("UPDATE organizations SET status = 'CANCELLED', status_changed_at = ?, deleted_at = ? WHERE id = ? AND status = 'TRIAL'", t, t, id);
                    c[1]++;
                    c[0] += notifyCancelled(id, (String) o.get("name"), now);
                })) continue;
            } else if (!now.isBefore(ends)) {
                step(id, "TRIAL_ENDED", period, () -> c[0] += email(id, MailTemplate.TRIAL_ENDED, Map.of("organizationName", o.get("name"),
                        "closeDate", date(id, ends.plusDays(TRIAL_CANCEL_AFTER_DAYS)), "link", publicUrl + "/dashboard")));
            } else {
                long hoursLeft = Math.max(1, java.time.Duration.between(now, ends).toHours());
                step(id, "TRIAL_EXPIRING", period, () -> c[0] += email(id, MailTemplate.TRIAL_EXPIRING, Map.of("organizationName", o.get("name"),
                        "daysLeft", (hoursLeft + 23) / 24, "link", publicUrl + "/dashboard")));
            }
        }

        // ---- PAST_DUE
        for (Map<String, Object> o : jdbc.queryForList("SELECT id, name, status_changed_at FROM organizations WHERE status = 'PAST_DUE'" + only)) {
            long id = id(o);
            if (o.get("status_changed_at") == null) { // entered PAST_DUE without a timestamp: the clock starts now
                jdbc.update("UPDATE organizations SET status_changed_at = ? WHERE id = ? AND status_changed_at IS NULL", t, id);
                o.put("status_changed_at", now);
            }
            LocalDateTime since = dateTime(o.get("status_changed_at"));
            String period = since.toString();
            step(id, "PAST_DUE_NOTICE", period, () -> c[0] += email(id, MailTemplate.PAYMENT_FAILED, Map.of("organizationName", o.get("name"),
                    "amount", "the amount due", "link", publicUrl + "/dashboard")));
            if (!now.isBefore(since.plusDays(PAST_DUE_SUSPEND_AFTER_DAYS))) {
                step(id, "SUSPENDED", period, () -> {
                    jdbc.update("UPDATE organizations SET status = 'SUSPENDED', status_changed_at = ? WHERE id = ? AND status = 'PAST_DUE'", t, id);
                    c[1]++;
                    c[0] += email(id, MailTemplate.ACCOUNT_SUSPENDED, Map.of("organizationName", o.get("name"), "link", publicUrl + "/dashboard"));
                });
            }
        }

        // ---- CANCELLED (e.g. by a platform admin): start the purge clock, then purge 30 days later
        for (Map<String, Object> o : jdbc.queryForList("SELECT id, name, deleted_at, status_changed_at FROM organizations WHERE status = 'CANCELLED'" + only)) {
            long id = id(o);
            if (o.get("deleted_at") == null) {
                step(id, "CANCELLED_NOTICE", "manual", () -> {
                    jdbc.update("UPDATE organizations SET deleted_at = ? WHERE id = ? AND deleted_at IS NULL", t, id);
                    c[0] += notifyCancelled(id, (String) o.get("name"), now);
                });
                continue;
            }
            LocalDateTime deletedAt = dateTime(o.get("deleted_at"));
            if (now.isBefore(deletedAt.plusDays(PURGE_AFTER_DAYS))) continue;
            try {
                java.time.LocalDate hold = mode == Mode.ENABLED ? purge.billingHoldUntil(id) : null;
                if (hold != null) {
                    // Step 7.9: billing documents must be kept; recorded once per hold date, nothing deleted.
                    if (step(id, "PURGE_HELD", hold.toString(), () -> { })) {
                        purge.purge(id, false);
                        c[3]++;
                    }
                } else if (mode == Mode.ENABLED) {
                    purge.purge(id, false);
                    c[2]++;
                } else if (step(id, "PURGE_DRY_RUN", deletedAt.toString(), () -> { })) {
                    purge.purge(id, true); // once per cancellation: counts in audit_log, nothing deleted
                    c[3]++;
                }
            } catch (RuntimeException e) {
                log.error("[TENANT LIFECYCLE] purge of org {} failed; it is retried on the next run", id, e);
            }
        }
        return new Result(c[0], c[1], c[2], c[3]);
    }

    /**
     * Runs {@code work} with its event record in one short transaction, once per (org, event, period).
     * Returns true when this call did it.
     */
    private boolean step(long orgId, String event, String period, Runnable work) {
        Boolean done = tx.execute(s -> {
            int inserted = jdbc.update("INSERT IGNORE INTO organization_lifecycle_events (organization_id, event, period_key) VALUES (?, ?, ?)",
                    orgId, event, period.length() > 40 ? period.substring(0, 40) : period);
            if (inserted == 0) return false;
            work.run();
            return true;
        });
        return Boolean.TRUE.equals(done);
    }

    private int notifyCancelled(long orgId, String name, LocalDateTime now) {
        return email(orgId, MailTemplate.ACCOUNT_CANCELLED, Map.of("organizationName", name,
                "purgeDate", date(orgId, now.plusDays(PURGE_AFTER_DAYS)), "link", publicUrl + "/dashboard"));
    }

    /** Queues the email to the organization's owner, or to its active org-level admins when it has no owner. */
    private int email(long orgId, MailTemplate template, Map<String, ?> vars) {
        List<String> to = jdbc.queryForList("SELECT u.email FROM organizations o JOIN users u ON u.id = o.owner_user_id "
                + "WHERE o.id = ? AND u.is_active = 1", String.class, orgId);
        if (to.isEmpty()) to = jdbc.queryForList("SELECT u.email FROM users u JOIN roles r ON r.id = u.role_id WHERE u.organization_id = ? "
                + "AND u.is_active = 1 AND r.role_level = 'ORGANIZATION' ORDER BY u.id LIMIT 5", String.class, orgId);
        for (String address : to) outbox.enqueue(address, template, vars);
        return to.size();
    }

    /** A server-local timestamp as a date in the organization's (first company's) timezone (D15). */
    private String date(long orgId, LocalDateTime serverLocal) {
        List<String> tz = jdbc.queryForList("SELECT timezone FROM companies WHERE organization_id = ? ORDER BY id LIMIT 1", String.class, orgId);
        ZoneId zone = clock.zone(tz.isEmpty() ? null : tz.get(0));
        return ZonedDateTime.of(serverLocal, CompanyClock.SERVER_ZONE).withZoneSameInstant(zone).format(DATE);
    }

    private static long id(Map<String, Object> o) { return ((Number) o.get("id")).longValue(); }

    /** A DATETIME value as JDBC returns it (LocalDateTime with Connector/J 8, Timestamp with older drivers). */
    public static LocalDateTime dateTime(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDateTime l) return l;
        if (v instanceof Timestamp t) return t.toLocalDateTime();
        throw new IllegalArgumentException("Not a date-time: " + v.getClass());
    }

}
