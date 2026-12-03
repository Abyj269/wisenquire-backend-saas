package com.leads.whatsapp;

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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Module 11 P3: once a day, checks every active WhatsApp number of the organizations with {@code wa.token_health}
 * on, one at a time and outside any transaction (hard rule 2): its own token reads its phone number at Meta, then,
 * when the App ID and app secret are known, Meta says when the token expires. OK, EXPIRING (within 7 days),
 * EXPIRED (190), REVOKED (10, 200, 131005) or UNKNOWN (anything else, e.g. Meta unreachable; no alert).
 */
@Component
@Slf4j
public class WhatsAppTokenHealthJob {

    static final Duration EXPIRING_WITHIN = Duration.ofDays(7);

    public record Result(int checked, int ok, int expiring, int expired, int revoked, int unknown) { }

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final WhatsAppConfigurationRepository configs;
    private final WhatsAppGraphApiClient graph;
    private final WhatsAppTokenStatusStore store;
    private final TransactionTemplate readOnly;
    private final Clock clock;
    private final long pauseMs;

    public WhatsAppTokenHealthJob(JdbcTemplate jdbc, FeatureFlags flags, WhatsAppConfigurationRepository configs, WhatsAppGraphApiClient graph,
                                  WhatsAppTokenStatusStore store, PlatformTransactionManager txm, Clock clock,
                                  @Value("${whatsapp.token-health.pause-ms:500}") long pauseMs) {
        this.jdbc = jdbc;
        this.flags = flags;
        this.configs = configs;
        this.graph = graph;
        this.store = store;
        this.readOnly = new TransactionTemplate(txm);
        this.readOnly.setReadOnly(true);
        this.clock = clock;
        this.pauseMs = pauseMs;
    }

    @Scheduled(cron = "${whatsapp.token-health.cron:0 40 4 * * *}", zone = "Asia/Kolkata")
    @SchedulerLock(name = JobLocks.WHATSAPP_TOKEN_HEALTH, lockAtMostFor = "PT2H", lockAtLeastFor = "PT1M")
    public void run() {
        JobRuns.record(ScheduledJob.WHATSAPP_TOKEN_HEALTH);
        Result r = runOnce();
        if (r.checked() > 0) log.info("whatsapp-token-health: {}", r);
    }

    public Result runOnce() {
        int ok = 0, expiring = 0, expired = 0, revoked = 0, unknown = 0, checked = 0;
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT w.id, c.organization_id AS org FROM whatsapp_configurations w "
                + "JOIN companies c ON c.id = w.company_id WHERE w.is_active = 1 ORDER BY w.id");
        for (Map<String, Object> row : rows) {
            long org = ((Number) row.get("org")).longValue();
            if (!flags.isOn(FeatureFlag.WA_TOKEN_HEALTH, org)) continue;
            long id = ((Number) row.get("id")).longValue();
            if (checked > 0 && pauseMs > 0) pause();
            checked++;
            switch (check(id)) {
                case OK -> ok++;
                case EXPIRING -> expiring++;
                case EXPIRED -> expired++;
                case REVOKED -> revoked++;
                default -> unknown++;
            }
        }
        return new Result(checked, ok, expiring, expired, revoked, unknown);
    }

    /** Checks one number now and stores the result. Also used after "test connection". */
    public MetaErrors.TokenStatus check(long configId) {
        WhatsAppConfiguration config = readOnly.execute(st -> configs.findById(configId).orElse(null));
        if (config == null) return MetaErrors.TokenStatus.UNKNOWN;
        try {
            graph.getPhoneNumberInfo(config);
        } catch (WhatsAppApiException ex) {
            MetaErrors.TokenStatus s = Optional.ofNullable(MetaErrors.tokenStatusFor(ex.getMetaCode())).orElse(MetaErrors.TokenStatus.UNKNOWN);
            store.record(configId, s, ex.getMetaCode(), null);
            return s;
        }
        LocalDateTime expiresAt = null;
        MetaErrors.TokenStatus status = MetaErrors.TokenStatus.OK;
        if (hasApp(config)) {
            try {
                Optional<Instant> expiry = graph.tokenExpiry(config);
                if (expiry.isPresent()) {
                    expiresAt = LocalDateTime.ofInstant(expiry.get(), CompanyClock.SERVER_ZONE);
                    if (expiry.get().isBefore(clock.instant().plus(EXPIRING_WITHIN))) status = MetaErrors.TokenStatus.EXPIRING;
                }
            } catch (RuntimeException ex) {
                log.info("whatsapp-token-health: the expiry of config {} could not be checked ({})", configId, ex.getClass().getSimpleName());
            }
        }
        store.record(configId, status, null, expiresAt);
        return status;
    }

    private static boolean hasApp(WhatsAppConfiguration c) {
        return c.getAppId() != null && !c.getAppId().isBlank() && c.getAppSecret() != null && !c.getAppSecret().isBlank();
    }

    private void pause() {
        try {
            Thread.sleep(pauseMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
