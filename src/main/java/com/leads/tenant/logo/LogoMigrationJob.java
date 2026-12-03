package com.leads.tenant.logo;

import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.jobs.JobLocks;
import com.leads.jobs.JobRuns;
import com.leads.jobs.ScheduledJob;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Module 03 P4 (Step 8.1): copies existing base64 logos (logo_url data URIs, V20) into object storage for organizations
 * with flag tenant.logo_storage on. Hourly, at most {@code BATCH} rows per table per run, one row at a time with no
 * transaction open during the upload (hard rule 2). Safe to repeat: a row is updated only while logo_key is still empty
 * and logo_url unchanged. logo_url is kept (expand step). Kill switch: tenant.logo-migration.enabled=false.
 */
@Slf4j
@Component
public class LogoMigrationJob {

    static final int BATCH = 200;

    private final JdbcTemplate jdbc;
    private final LogoService logos;
    private final FeatureFlags flags;
    private final boolean enabled;

    public LogoMigrationJob(JdbcTemplate jdbc, LogoService logos, FeatureFlags flags, @Value("${tenant.logo-migration.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.logos = logos;
        this.flags = flags;
        this.enabled = enabled;
    }

    @Scheduled(cron = "${tenant.logo-migration.cron:0 40 * * * *}", zone = "Asia/Kolkata")
    @SchedulerLock(name = JobLocks.TENANT_LOGO_MIGRATION, lockAtMostFor = "PT50M", lockAtLeastFor = "PT1M")
    public void run() {
        JobRuns.record(ScheduledJob.TENANT_LOGO_MIGRATION);
        if (!enabled) return;
        int moved = runOnce(null);
        if (moved > 0) log.info("[LOGO MIGRATION] {} logos copied to object storage", moved);
    }

    /** One pass; {@code onlyOrgs} null = every organization with the flag on. Returns the rows moved. */
    public int runOnce(Collection<Long> onlyOrgs) {
        String only = onlyOrgs == null ? "" : onlyOrgs.isEmpty() ? " AND 1 = 0"
                : " AND %s IN (" + String.join(",", onlyOrgs.stream().map(id -> String.valueOf(id.longValue())).toList()) + ")";
        int moved = 0;
        moved += pass(LogoService.Kind.ORGANIZATION, "SELECT id, id AS org, logo_url FROM organizations WHERE logo_key IS NULL AND logo_url LIKE 'data:image/%'"
                + only.formatted("id"));
        moved += pass(LogoService.Kind.COMPANY, "SELECT id, organization_id AS org, logo_url FROM companies WHERE logo_key IS NULL AND logo_url LIKE 'data:image/%'"
                + only.formatted("organization_id"));
        moved += pass(LogoService.Kind.BRANCH, "SELECT b.id, c.organization_id AS org, b.logo_url FROM branches b JOIN companies c ON c.id = b.company_id "
                + "WHERE b.logo_key IS NULL AND b.logo_url LIKE 'data:image/%'" + only.formatted("c.organization_id"));
        return moved;
    }

    private int pass(LogoService.Kind kind, String sql) {
        int moved = 0;
        List<Map<String, Object>> rows = jdbc.queryForList(sql + " ORDER BY 1 LIMIT " + BATCH);
        for (Map<String, Object> r : rows) {
            long org = ((Number) r.get("org")).longValue();
            if (!flags.isOn(FeatureFlag.TENANT_LOGO_STORAGE, org)) continue;
            long id = ((Number) r.get("id")).longValue();
            try {
                if (logos.migrate(kind, id, org, (String) r.get("logo_url"))) moved++;
                else log.warn("[LOGO MIGRATION] {} {}: logo_url is not a PNG / JPEG data URI or changed meanwhile; left as it is", kind, id);
            } catch (RuntimeException e) {
                log.warn("[LOGO MIGRATION] {} {} failed (retried next run): {}", kind, id, e.getMessage());
            }
        }
        return moved;
    }
}
