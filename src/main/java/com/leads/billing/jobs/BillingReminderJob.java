package com.leads.billing.jobs;

import com.leads.billing.BillingRules;
import com.leads.billing.BillingService;
import com.leads.billing.payment.PaymentService;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.jobs.JobLocks;
import com.leads.jobs.JobRuns;
import com.leads.jobs.ScheduledJob;
import com.leads.mail.MailTemplate;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module 22 P3 section 3.7 (Step 7.2 part B): payment reminders and dunning. Daily at 09:00 India time, for every issued
 * invoice with money owed, by its due date in the issuing entity's timezone:
 * <pre>
 *   3 days before    D-3   reminder "is due"
 *   on the due date  D0    reminder "is due today"
 *   3 days after     D+3   reminder "was due"
 *   7 days after     D+7   reminder "was due"
 *   1 day after      OVERDUE  organization ACTIVE -> PAST_DUE, only with flag billing.dunning (then the module 03
 *                            lifecycle job: PAYMENT_FAILED email, read-only after 7 days, SUSPENDED after 21)
 * </pre>
 * Each step happens once per invoice (billing_reminders is unique per invoice and step). When the job misses days only
 * the latest step reached is sent, never a burst of old ones. Kill switch: {@code billing.reminders.enabled=false}.
 */
@Slf4j
@Component
public class BillingReminderJob {

    public record Result(int reminders, int pastDue) { }

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final PaymentService payments;
    private final BillingMail mail;
    private final FeatureFlags flags;
    private final Clock clock;
    private final boolean enabled;
    private final String publicUrl;

    public BillingReminderJob(JdbcTemplate jdbc, PlatformTransactionManager transactions, PaymentService payments, BillingMail mail, FeatureFlags flags,
                              Clock clock, @Value("${billing.reminders.enabled:true}") boolean enabled,
                              @Value("${app.public-url:http://localhost:4200}") String publicUrl) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.payments = payments;
        this.mail = mail;
        this.flags = flags;
        this.clock = clock;
        this.enabled = enabled;
        this.publicUrl = publicUrl.replaceAll("/+$", "");
    }

    @Scheduled(cron = "${billing.reminders.cron:0 0 9 * * *}", zone = "Asia/Kolkata")
    @SchedulerLock(name = JobLocks.BILLING_REMINDERS, lockAtMostFor = "PT1H", lockAtLeastFor = "PT1M")
    public void run() {
        JobRuns.record(ScheduledJob.BILLING_REMINDERS);
        if (!enabled) return;
        Result r = runOnce(null);
        log.info("[BILLING REMINDERS] {} reminders, {} organizations to PAST_DUE", r.reminders(), r.pastDue());
    }

    /** The reminder step for an invoice {@code daysAfterDue} days after its due date (negative = before), or null. */
    static String step(long daysAfterDue) {
        if (daysAfterDue >= 7) return "D+7";
        if (daysAfterDue >= 3) return "D+3";
        if (daysAfterDue >= 0) return "D0";
        if (daysAfterDue >= -3) return "D-3";
        return null;
    }

    /** Days from the due date to today in the issuing entity's timezone (negative = before it). */
    static long daysAfterDue(LocalDate due, java.time.Instant now, ZoneId entityZone) {
        return ChronoUnit.DAYS.between(due, MonthlyInvoiceJob.today(now, entityZone));
    }

    static String wording(String step) {
        return switch (step) {
            case "D-3" -> "is due";
            case "D0" -> "is due today,";
            default -> "was due";
        };
    }

    /** One pass now; {@code onlyOrgs} null = every organization. */
    public Result runOnce(Collection<Long> onlyOrgs) {
        int[] c = new int[2];
        String only = onlyOrgs == null ? "" : onlyOrgs.isEmpty() ? " AND 1 = 0"
                : " AND i.organization_id IN (" + String.join(",", onlyOrgs.stream().map(id -> String.valueOf(id.longValue())).toList()) + ")";
        List<Map<String, Object>> open = jdbc.queryForList("SELECT i.*, e.timezone FROM invoices i JOIN issuing_entities e ON e.id = i.issuing_entity_id "
                + "WHERE i.status = 'ISSUED' AND i.due_date IS NOT NULL" + only + " ORDER BY i.id");
        for (Map<String, Object> inv : open) {
            BigDecimal owed = BillingService.balanceDue(inv);
            if (owed.signum() <= 0) continue;
            long id = ((Number) inv.get("id")).longValue();
            long org = ((Number) inv.get("organization_id")).longValue();
            LocalDate due = MonthlyInvoiceJob.toDate(inv.get("due_date"));
            long days = daysAfterDue(due, clock.instant(), ZoneId.of((String) inv.get("timezone")));
            try {
                String step = step(days);
                if (step != null && Boolean.TRUE.equals(tx.execute(t -> once(id, step) && sendReminder(org, inv, owed, due, step) >= 0))) c[0]++;
                if (days >= 1 && flags.isOn(FeatureFlag.BILLING_DUNNING, org)
                        && Boolean.TRUE.equals(tx.execute(t -> once(id, "OVERDUE") && payments.markPastDue(org, "invoice " + inv.get("number") + " unpaid after " + due))))
                    c[1]++;
            } catch (RuntimeException e) {
                log.warn("[BILLING REMINDERS] invoice {} failed: {}", id, e.getMessage());
            }
        }
        return new Result(c[0], c[1]);
    }

    /** True the first time a step is recorded for the invoice (in the caller's transaction). */
    private boolean once(long invoiceId, String step) {
        return jdbc.update("INSERT IGNORE INTO billing_reminders (invoice_id, step) VALUES (?, ?)", invoiceId, step) == 1;
    }

    private int sendReminder(long org, Map<String, Object> inv, BigDecimal owed, LocalDate due, String step) {
        int n = mail.send(org, MailTemplate.INVOICE_REMINDER, Map.of("organizationName", mail.organizationName(org), "invoiceNumber", inv.get("number"),
                "amount", BillingRules.format(owed, (String) inv.get("currency")), "dueDate", DATE.format(due), "status", wording(step),
                "link", publicUrl + "/billing"));
        jdbc.update("UPDATE billing_reminders SET recipients = ? WHERE invoice_id = ? AND step = ?", n, inv.get("id"), step);
        return n;
    }
}
