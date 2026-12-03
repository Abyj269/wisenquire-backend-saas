package com.leads.whatsapp.cost;

import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.jobs.JobLocks;
import com.leads.jobs.JobRuns;
import com.leads.jobs.ScheduledJob;
import com.leads.mail.EmailOutbox;
import com.leads.mail.MailTemplate;
import com.leads.model.entity.Company;
import com.leads.repository.CompanyRepository;
import com.leads.service.CompanyClock;
import com.leads.whatsapp.WhatsAppTokenStatusStore;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Module 23 P3: every hour, emails the WhatsApp admins of a company whose month-to-date cost estimate (in the alert's
 * currency) has reached its alert amount: once per company month, claimed with a conditional UPDATE on
 * {@code alerted_month}. Only for organizations with {@code wa.cost_display} on. The cost page shows the same state.
 */
@Component
@Slf4j
public class WhatsAppCostAlertJob {

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final CompanyRepository companies;
    private final WhatsAppCostService costs;
    private final WhatsAppTokenStatusStore admins;
    private final EmailOutbox outbox;
    private final CompanyClock companyClock;
    private final TransactionTemplate readOnly;
    private final String publicUrl;

    public WhatsAppCostAlertJob(JdbcTemplate jdbc, FeatureFlags flags, CompanyRepository companies, WhatsAppCostService costs,
                                WhatsAppTokenStatusStore admins, EmailOutbox outbox, CompanyClock companyClock, PlatformTransactionManager txm,
                                @Value("${app.public-url:http://localhost:4200}") String publicUrl) {
        this.jdbc = jdbc;
        this.flags = flags;
        this.companies = companies;
        this.costs = costs;
        this.admins = admins;
        this.outbox = outbox;
        this.companyClock = companyClock;
        this.readOnly = new TransactionTemplate(txm);
        this.readOnly.setReadOnly(true);
        this.publicUrl = publicUrl;
    }

    @Scheduled(cron = "${whatsapp.cost-alerts.cron:0 15 * * * *}", zone = "Asia/Kolkata")
    @SchedulerLock(name = JobLocks.WHATSAPP_COST_ALERTS, lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
    public void run() {
        JobRuns.record(ScheduledJob.WHATSAPP_COST_ALERTS);
        int sent = runOnce();
        if (sent > 0) log.info("whatsapp-cost-alerts: {} alert(s) sent", sent);
    }

    /** @return the number of companies alerted. */
    public int runOnce() {
        int sent = 0;
        for (Map<String, Object> s : jdbc.queryForList("SELECT company_id, organization_id, alert_threshold, alert_currency, alerted_month "
                + "FROM whatsapp_cost_settings WHERE alert_threshold IS NOT NULL AND alert_currency IS NOT NULL ORDER BY company_id")) {
            long org = ((Number) s.get("organization_id")).longValue();
            if (!flags.isOn(FeatureFlag.WA_COST_DISPLAY, org)) continue;
            long companyId = ((Number) s.get("company_id")).longValue();
            try {
                if (check(companyId, (BigDecimal) s.get("alert_threshold"), (String) s.get("alert_currency"), (String) s.get("alerted_month"))) sent++;
            } catch (RuntimeException ex) {
                log.warn("whatsapp-cost-alerts: company {} failed ({})", companyId, ex.getClass().getSimpleName());
            }
        }
        return sent;
    }

    private boolean check(long companyId, BigDecimal threshold, String currency, String alertedMonth) {
        Map<String, Object> facts = readOnly.execute(st -> {
            Company c = companies.findById(companyId).orElse(null); // system job: the company comes from its own settings row
            if (c == null || !Boolean.TRUE.equals(c.getIsActive())) return null;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("month", companyClock.today(c).toString().substring(0, 7));
            m.put("monthName", companyClock.today(c).format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH)));
            m.put("estimate", costs.monthToDate(c, currency));
            m.put("company", c.getName());
            m.put("organization", c.getOrganization().getName());
            return m;
        });
        if (facts == null) return false;
        String month = (String) facts.get("month");
        if (month.equals(alertedMonth)) return false;
        BigDecimal estimate = (BigDecimal) facts.get("estimate");
        if (estimate.compareTo(threshold) < 0) return false;
        int claimed = jdbc.update("UPDATE whatsapp_cost_settings SET alerted_month = ? WHERE company_id = ? AND (alerted_month IS NULL OR alerted_month <> ?)",
                month, companyId, month);
        if (claimed == 0) return false;
        long org = jdbc.queryForObject("SELECT organization_id FROM companies WHERE id = ?", Long.class, companyId);
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("organizationName", facts.get("organization"));
        vars.put("companyName", facts.get("company"));
        vars.put("month", facts.get("monthName"));
        vars.put("estimate", currency + " " + estimate.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
        vars.put("threshold", currency + " " + threshold.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
        vars.put("link", publicUrl.replaceAll("/+$", "") + "/whatsapp-costs");
        for (String email : admins.adminRecipients(org)) outbox.enqueue(email, MailTemplate.WHATSAPP_COST_ALERT, vars);
        return true;
    }
}
