package com.leads.whatsapp.cost;

import com.fasterxml.jackson.databind.JsonNode;
import com.leads.exception.WhatsAppApiException;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.jobs.JobLocks;
import com.leads.jobs.JobRuns;
import com.leads.jobs.ScheduledJob;
import com.leads.model.entity.WhatsAppConfiguration;
import com.leads.repository.WhatsAppConfigurationRepository;
import com.leads.service.CompanyClock;
import com.leads.service.WhatsAppGraphApiClient;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module 23 P3: once a day, for every WhatsApp Business Account of the organizations with {@code wa.cost_actuals_sync}
 * on, reads Meta's actual costs (pricing analytics) for the last few days with the token of one of the account's own
 * numbers and upserts them into {@code whatsapp_cost_actuals}. Running it again gives the same rows.
 * <ul>
 *   <li>The Meta call runs with no transaction open (CLAUDE.md rule 2); each account's rows are written in one short
 *   transaction afterwards.</li>
 *   <li>Each data point's phone is matched to one of the same organization's numbers on that account, which gives the
 *   company and branch; an unmatched phone is kept for the organization only.</li>
 *   <li>A token error updates the number's token status through the Graph client (module 11 P3).</li>
 * </ul>
 */
@Component
@Slf4j
public class WhatsAppCostActualsJob {

    public record Result(int accounts, int points, int failed) { }

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final WhatsAppConfigurationRepository configs;
    private final WhatsAppGraphApiClient graph;
    private final TransactionTemplate readOnly;
    private final TransactionTemplate write;
    private final Clock clock;
    private final int lookbackDays;
    private final String granularity;
    private final long pauseMs;

    public WhatsAppCostActualsJob(JdbcTemplate jdbc, FeatureFlags flags, WhatsAppConfigurationRepository configs, WhatsAppGraphApiClient graph,
                                  PlatformTransactionManager txm, Clock clock,
                                  @Value("${whatsapp.cost-actuals.lookback-days:3}") int lookbackDays,
                                  @Value("${whatsapp.cost-actuals.granularity:HALF_HOUR}") String granularity,
                                  @Value("${whatsapp.cost-actuals.pause-ms:500}") long pauseMs) {
        this.jdbc = jdbc;
        this.flags = flags;
        this.configs = configs;
        this.graph = graph;
        this.readOnly = new TransactionTemplate(txm);
        this.readOnly.setReadOnly(true);
        this.write = new TransactionTemplate(txm);
        this.clock = clock;
        this.lookbackDays = Math.max(1, Math.min(lookbackDays, 30));
        this.granularity = "DAILY".equalsIgnoreCase(granularity) ? "DAILY" : "HALF_HOUR";
        this.pauseMs = pauseMs;
    }

    @Scheduled(cron = "${whatsapp.cost-actuals.cron:0 10 5 * * *}", zone = "Asia/Kolkata")
    @SchedulerLock(name = JobLocks.WHATSAPP_COST_ACTUALS, lockAtMostFor = "PT2H", lockAtLeastFor = "PT1M")
    public void run() {
        JobRuns.record(ScheduledJob.WHATSAPP_COST_ACTUALS);
        Result r = runOnce();
        if (r.accounts() > 0) log.info("whatsapp-cost-actuals: {}", r);
    }

    public Result runOnce() {
        // One number per (organization, account): its token reads the whole account.
        Map<String, long[]> accounts = new LinkedHashMap<>();
        for (Map<String, Object> row : jdbc.queryForList("SELECT w.id, w.waba_id, c.organization_id AS org FROM whatsapp_configurations w "
                + "JOIN companies c ON c.id = w.company_id WHERE w.is_active = 1 ORDER BY w.id")) {
            long org = ((Number) row.get("org")).longValue();
            String waba = (String) row.get("waba_id");
            if (waba == null || waba.isBlank() || !flags.isOn(FeatureFlag.WA_COST_ACTUALS_SYNC, org)) continue;
            accounts.putIfAbsent(org + "|" + waba, new long[]{org, ((Number) row.get("id")).longValue()});
        }
        int done = 0, points = 0, failed = 0;
        for (Map.Entry<String, long[]> e : accounts.entrySet()) {
            if (done + failed > 0 && pauseMs > 0) pause();
            String waba = e.getKey().substring(e.getKey().indexOf('|') + 1);
            try {
                points += sync(e.getValue()[0], waba, e.getValue()[1]);
                done++;
            } catch (WhatsAppApiException ex) {
                failed++;
                log.warn("whatsapp-cost-actuals: account of config {} failed (Meta code {})", e.getValue()[1], ex.getMetaCode());
            } catch (RuntimeException ex) {
                failed++;
                log.warn("whatsapp-cost-actuals: account of config {} failed ({})", e.getValue()[1], ex.getClass().getSimpleName());
            }
        }
        return new Result(done, points, failed);
    }

    /** Reads and stores one account; returns the number of data points stored. */
    int sync(long org, String waba, long configId) {
        WhatsAppConfiguration config = readOnly.execute(st -> configs.findById(configId).orElse(null));
        if (config == null) return 0;
        Instant end = halfHourFloor(clock.instant());
        Instant start = end.minus(Duration.ofDays(lookbackDays));
        JsonNode body = graph.pricingAnalytics(config, waba, start.getEpochSecond(), end.getEpochSecond(), granularity); // no transaction open
        String currency = currency(body.path("currency").asText(null));

        Map<String, Map<String, Object>> numbers = new HashMap<>();
        for (Map<String, Object> n : jdbc.queryForList("SELECT w.phone_number_id, w.display_phone_number, w.company_id, w.branch_id "
                + "FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id WHERE c.organization_id = ? AND w.waba_id = ?", org, waba)) {
            String digits = digits((String) n.get("display_phone_number"));
            if (!digits.isEmpty()) numbers.put(digits, n);
        }
        List<Object[]> rows = new ArrayList<>();
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), CompanyClock.SERVER_ZONE);
        for (JsonNode data : body.path("pricing_analytics").path("data")) {
            for (JsonNode p : data.path("data_points")) {
                long bucket = p.path("start").asLong(0);
                if (bucket <= 0) continue;
                String phone = digits(p.path("phone_number").asText(""));
                Map<String, Object> n = numbers.get(phone);
                rows.add(new Object[]{org, n == null ? null : n.get("company_id"), n == null ? null : n.get("branch_id"),
                        n == null ? null : n.get("phone_number_id"), waba, cut(phone, 32),
                        LocalDateTime.ofInstant(Instant.ofEpochSecond(bucket), CompanyClock.SERVER_ZONE),
                        WhatsAppPricing.category(p.path("pricing_category").asText(null)), cut(upper(p.path("pricing_type").asText("")), 40),
                        cut(upper(p.path("country").asText("")), 8), p.path("volume").asLong(0), cost(p.path("cost")), currency, now});
            }
        }
        if (!rows.isEmpty()) write.executeWithoutResult(st -> jdbc.batchUpdate("INSERT INTO whatsapp_cost_actuals (organization_id, company_id, branch_id, "
                + "phone_number_id, waba_id, phone_number, bucket_start, category, pricing_type, country, volume, cost, currency, synced_at) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE organization_id = VALUES(organization_id), company_id = VALUES(company_id), "
                + "branch_id = VALUES(branch_id), phone_number_id = VALUES(phone_number_id), volume = VALUES(volume), cost = VALUES(cost), "
                + "currency = VALUES(currency), synced_at = VALUES(synced_at)", rows));
        return rows.size();
    }

    private static Instant halfHourFloor(Instant t) {
        long s = t.getEpochSecond();
        return Instant.ofEpochSecond(s - Math.floorMod(s, 1800));
    }

    private static BigDecimal cost(JsonNode n) {
        if (n == null || n.isMissingNode() || n.isNull()) return BigDecimal.ZERO;
        try { return new BigDecimal(n.asText("0")).setScale(6, java.math.RoundingMode.HALF_UP); } catch (NumberFormatException e) { return BigDecimal.ZERO; }
    }

    private static String currency(String c) {
        if (c == null) return null;
        String u = c.trim().toUpperCase(Locale.ROOT);
        return u.matches("[A-Z]{3}") ? u : null;
    }

    private static String digits(String s) { return s == null ? "" : s.replaceAll("[^0-9]", ""); }

    private static String upper(String s) { return s == null ? "" : s.trim().toUpperCase(Locale.ROOT); }

    private static String cut(String s, int max) { return s.length() > max ? s.substring(0, max) : s; }

    private void pause() {
        try {
            Thread.sleep(pauseMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
