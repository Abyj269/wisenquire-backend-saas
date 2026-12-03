package com.leads.billing.jobs;

import com.leads.billing.BillingRules;
import com.leads.billing.BillingService;
import com.leads.billing.einvoice.EInvoiceService;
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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module 22 P3 section 3.7 (Step 7.2 part B): the monthly invoice job. Daily at 02:00 India time; for every paid
 * subscription (ACTIVE or PAST_DUE, not TRIAL / LEGACY) whose {@code next_invoice_on} has come (in its issuing entity's
 * timezone) and whose organization has flag {@code billing.invoicing}: one invoice per period with the plan price in the
 * entity's currency, then {@code next_invoice_on} moves on by the billing cycle.
 * <ul>
 *   <li>Safe to run twice: (subscription_id, billing_period_start) is unique, so a period is never invoiced twice.</li>
 *   <li>Default: the invoice stays a DRAFT for FINANCE to review and issue. {@code billing.monthly.auto-issue=true}
 *   issues it, emails INVOICE_ISSUED and runs the e-invoicing step.</li>
 *   <li>{@code next_invoice_on} is set by FINANCE ({@code PUT /platform/tenants/{id}/subscription}); while it is empty
 *   nothing is invoiced. Existing clients (LEGACY) are never touched.</li>
 * </ul>
 * Each period is its own short transaction; e-invoicing runs after the issue committed (hard rule 2).
 */
@Slf4j
@Component
public class MonthlyInvoiceJob {

    /** What one pass did. */
    public record Result(int drafts, int issued, int skipped, int failed) { }

    static final int MAX_PERIODS_PER_RUN = 12;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final BillingService billing;
    private final EInvoiceService einvoice;
    private final BillingMail mail;
    private final FeatureFlags flags;
    private final Clock clock;
    private final boolean enabled;
    private final boolean autoIssue;
    private final String publicUrl;

    public MonthlyInvoiceJob(JdbcTemplate jdbc, PlatformTransactionManager transactions, BillingService billing, EInvoiceService einvoice, BillingMail mail,
                             FeatureFlags flags, Clock clock,
                             @Value("${billing.monthly.enabled:true}") boolean enabled,
                             @Value("${billing.monthly.auto-issue:false}") boolean autoIssue,
                             @Value("${app.public-url:http://localhost:4200}") String publicUrl) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.billing = billing;
        this.einvoice = einvoice;
        this.mail = mail;
        this.flags = flags;
        this.clock = clock;
        this.enabled = enabled;
        this.autoIssue = autoIssue;
        this.publicUrl = publicUrl.replaceAll("/+$", "");
    }

    @Scheduled(cron = "${billing.monthly.cron:0 0 2 * * *}", zone = "Asia/Kolkata")
    @SchedulerLock(name = JobLocks.BILLING_MONTHLY_INVOICES, lockAtMostFor = "PT1H", lockAtLeastFor = "PT1M")
    public void run() {
        JobRuns.record(ScheduledJob.BILLING_MONTHLY_INVOICES);
        if (!enabled) return;
        Result r = runOnce(null, autoIssue);
        log.info("[BILLING MONTHLY] {} drafts, {} issued, {} skipped, {} failed", r.drafts(), r.issued(), r.skipped(), r.failed());
    }

    /** One pass now; {@code onlyOrgs} null = every organization (tests and the platform "run now" pass their own). */
    public Result runOnce(Collection<Long> onlyOrgs, boolean issue) {
        int[] c = new int[4];
        String only = onlyOrgs == null ? "" : onlyOrgs.isEmpty() ? " AND 1 = 0"
                : " AND s.organization_id IN (" + String.join(",", onlyOrgs.stream().map(id -> String.valueOf(id.longValue())).toList()) + ")";
        List<Map<String, Object>> subs = jdbc.queryForList("SELECT s.id, s.organization_id, s.plan_id, s.billing_cycle, s.next_invoice_on, p.code, p.name "
                + "FROM subscriptions s JOIN plans p ON p.id = s.plan_id WHERE s.status IN ('ACTIVE', 'PAST_DUE') AND s.next_invoice_on IS NOT NULL "
                + "AND p.code NOT IN ('TRIAL', 'LEGACY')" + only + " ORDER BY s.id");
        for (Map<String, Object> s : subs) {
            long org = ((Number) s.get("organization_id")).longValue();
            if (!flags.isOn(FeatureFlag.BILLING_INVOICING, org)) { c[2]++; continue; }
            try {
                subscription(s, org, issue, c);
            } catch (RuntimeException e) {
                c[3]++;
                log.warn("[BILLING MONTHLY] subscription {} (org {}) failed: {}", s.get("id"), org, e.getMessage());
            }
        }
        return new Result(c[0], c[1], c[2], c[3]);
    }

    private void subscription(Map<String, Object> s, long org, boolean issue, int[] c) {
        long subId = ((Number) s.get("id")).longValue();
        boolean yearly = "YEARLY".equals(s.get("billing_cycle"));
        Map<String, Object> profile = billing.profile(org);
        // Step 7.9: an Indian customer needs a GST state (place of supply) or a GSTIN; without one the invoice could not be
        // issued, so nothing is made and the reason is logged. The tenant's billing page asks for it.
        if ("IN".equals(profile.get("country")) && blank(profile.get("state_code")) && blank(profile.get("gstin"))) {
            c[2]++;
            log.warn("[BILLING MONTHLY] subscription {} (org {}): billing profile has no GST state; not invoiced until it is set", subId, org);
            return;
        }
        Map<String, Object> entity = jdbc.queryForMap("SELECT default_currency, timezone FROM issuing_entities WHERE id = ?", profile.get("issuing_entity_id"));
        String currency = (String) entity.get("default_currency");
        LocalDate today = today(clock.instant(), ZoneId.of((String) entity.get("timezone")));
        List<BigDecimal> price = jdbc.queryForList("SELECT " + (yearly ? "price_yearly" : "price_monthly") + " FROM plan_prices WHERE plan_id = ? AND currency = ? "
                + "AND valid_from <= ? ORDER BY valid_from DESC LIMIT 1", BigDecimal.class, s.get("plan_id"), currency, LocalDateTime.now(clock));
        if (price.isEmpty() || price.get(0) == null || price.get(0).signum() <= 0) {
            c[2]++;
            log.warn("[BILLING MONTHLY] subscription {}: plan {} has no {} price; not invoiced", subId, s.get("code"), currency);
            return;
        }
        LocalDate next = toDate(s.get("next_invoice_on"));
        for (int i = 0; i < MAX_PERIODS_PER_RUN && !next.isAfter(today); i++) {
            LocalDate start = next;
            LocalDate end = periodEnd(start, yearly);
            String line = "WiseNquire " + s.get("name") + " plan (" + (yearly ? "yearly" : "monthly") + "), " + DAY.format(start) + " to " + DAY.format(end);
            Long invoiceId = tx.execute(t -> {
                // The subscription row is the guard: whoever holds it decides this period (ShedLock makes that one instance anyway).
                LocalDate locked = toDateOrNull(jdbc.queryForObject("SELECT next_invoice_on FROM subscriptions WHERE id = ? FOR UPDATE", Object.class, subId));
                if (!start.equals(locked)) return null;
                Long id = null;
                if (jdbc.queryForList("SELECT id FROM invoices WHERE subscription_id = ? AND billing_period_start = ?", subId, start).isEmpty()) {
                    Map<String, Object> inv = billing.createDraft(null, new BillingService.DraftRequest(org,
                            List.of(new BillingService.LineRequest(line, null, BigDecimal.ONE, BillingRules.money(price.get(0)), "SUBSCRIPTION")), null),
                            new BillingService.Period(subId, start, end));
                    id = ((Number) inv.get("id")).longValue();
                } else {
                    log.info("[BILLING MONTHLY] subscription {} period {} already invoiced", subId, start);
                }
                jdbc.update("UPDATE subscriptions SET next_invoice_on = ?, period_start = ?, period_end = ?, updated_at = ? WHERE id = ?",
                        end.plusDays(1), start.atStartOfDay(), end.plusDays(1).atStartOfDay(), LocalDateTime.now(clock), subId);
                return id;
            });
            next = end.plusDays(1);
            if (invoiceId == null) continue;
            c[0]++;
            if (issue) {
                Map<String, Object> issued = billing.issue((Long) null, invoiceId, new BillingService.IssueRequest(null, start));
                c[1]++;
                mail.send(org, MailTemplate.INVOICE_ISSUED, Map.of("organizationName", mail.organizationName(org), "invoiceNumber", issued.get("number"),
                        "amount", BillingRules.format((BigDecimal) issued.get("gross_total"), currency), "link", publicUrl + "/billing"));
                einvoice.afterIssue(invoiceId);
            }
        }
    }

    /** "Today" for billing: the issuing entity's calendar day (CompanyClock rule: never the server's date). */
    static LocalDate today(java.time.Instant now, ZoneId entityZone) { return now.atZone(entityZone).toLocalDate(); }

    /** The last day of the period starting on {@code start}: one month (or year) later, minus a day (31 Jan -> 27/28 Feb). */
    static LocalDate periodEnd(LocalDate start, boolean yearly) { return (yearly ? start.plusYears(1) : start.plusMonths(1)).minusDays(1); }

    private static boolean blank(Object o) { return o == null || String.valueOf(o).isBlank(); }

    static LocalDate toDateOrNull(Object o) { return o == null ? null : toDate(o); }

    static LocalDate toDate(Object o) {
        if (o instanceof LocalDate d) return d;
        if (o instanceof java.sql.Date d) return d.toLocalDate();
        return LocalDate.parse(String.valueOf(o));
    }
}
