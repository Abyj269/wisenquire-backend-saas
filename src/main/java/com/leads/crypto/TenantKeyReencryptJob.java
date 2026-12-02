package com.leads.crypto;

import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.jobs.JobLocks;
import com.leads.jobs.JobRuns;
import com.leads.jobs.ScheduledJob;
import com.leads.util.AdTenantCredentialEncryptor;
import com.leads.util.AiCredentialEncryptor;
import com.leads.util.WhatsAppCredentialEncryptor;
import jakarta.persistence.AttributeConverter;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Module 11 P2: moves every stored credential to the form its organization's flag asks for, in small steps.
 * <ul>
 *   <li>{@code crypto.tenant_keys} on: v1 values, and v2 values on an older key version, are re-encrypted with the
 *       org's current data key.</li>
 *   <li>Flag off: v2 values go back to the v1 format (shared key). This is the rollback path: run it before an older
 *       release that cannot read v2 is deployed.</li>
 *   <li>Data keys still wrapped by the previous master key are re-wrapped; key versions nothing uses any more are
 *       marked retired.</li>
 * </ul>
 * Each value is one auto-commit UPDATE that only applies if the value has not changed meanwhile (a user saving new
 * credentials always wins). No transaction is held and no external call is made.
 */
@Component
@Slf4j
public class TenantKeyReencryptJob {

    /** One encrypted credential column; every table has company_id. */
    public record Column(String table, String column, AttributeConverter<String, String> converter) { }

    public static final List<Column> COLUMNS = List.of(
            new Column("whatsapp_configurations", "access_token", new WhatsAppCredentialEncryptor()),
            new Column("whatsapp_configurations", "app_secret", new WhatsAppCredentialEncryptor()),
            new Column("ai_provider_configs", "api_key", new AiCredentialEncryptor()),
            new Column("ad_account_connections", "access_token", new AdTenantCredentialEncryptor()),
            new Column("ad_account_connections", "google_developer_token", new AdTenantCredentialEncryptor()),
            new Column("ad_account_connections", "google_client_secret", new AdTenantCredentialEncryptor()),
            new Column("ad_account_connections", "google_refresh_token", new AdTenantCredentialEncryptor()));

    private static final int BATCH = 100;

    public record Result(int rewrapped, int moved, int failed, int retired) { }

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final TenantKeyRing ring;

    public TenantKeyReencryptJob(JdbcTemplate jdbc, FeatureFlags flags, TenantKeyRing ring) {
        this.jdbc = jdbc;
        this.flags = flags;
        this.ring = ring;
    }

    @Scheduled(fixedDelayString = "${crypto.reencrypt.check-ms:600000}", initialDelayString = "${crypto.reencrypt.initial-delay-ms:120000}")
    @SchedulerLock(name = JobLocks.TENANT_KEY_REENCRYPT, lockAtMostFor = "PT30M", lockAtLeastFor = "PT1S")
    public void run() {
        JobRuns.record(ScheduledJob.TENANT_KEY_REENCRYPT);
        Result r = runOnce();
        if (r.rewrapped() + r.moved() + r.failed() + r.retired() > 0) {
            log.info("tenant-key-reencrypt: {} data key(s) re-wrapped, {} value(s) moved, {} failed, {} key version(s) retired",
                    r.rewrapped(), r.moved(), r.failed(), r.retired());
        }
    }

    public Result runOnce() {
        TenantSecrets.setWritingFor(null); // the converters below must write v1 when asked to
        int rewrapped = ring.rewrapStale();
        int moved = 0;
        int failed = 0;
        for (Column col : COLUMNS) {
            long after = 0;
            while (true) {
                List<Map<String, Object>> rows = jdbc.queryForList("SELECT t.id, c.organization_id AS org, t." + col.column() + " AS v FROM "
                        + col.table() + " t JOIN companies c ON c.id = t.company_id WHERE t.id > ? AND t." + col.column()
                        + " IS NOT NULL ORDER BY t.id LIMIT " + BATCH, after);
                if (rows.isEmpty()) break;
                for (Map<String, Object> row : rows) {
                    long id = ((Number) row.get("id")).longValue();
                    after = id;
                    long org = ((Number) row.get("org")).longValue();
                    String stored = (String) row.get("v");
                    try {
                        String next = target(col, org, stored);
                        if (next != null) {
                            moved += jdbc.update("UPDATE " + col.table() + " SET " + col.column() + " = ? WHERE id = ? AND " + col.column() + " = ?",
                                    next, id, stored);
                        }
                    } catch (RuntimeException e) {
                        failed++;
                        log.warn("tenant-key-reencrypt: {}.{} id={} (org {}) could not be moved: {}", col.table(), col.column(), id, org, e.getClass().getSimpleName());
                    }
                }
            }
        }
        return new Result(rewrapped, moved, failed, retireUnused());
    }

    /** The value this one should be stored as, or null when it already is. */
    private String target(Column col, long org, String stored) {
        boolean wanted = flags.isOn(FeatureFlag.CRYPTO_TENANT_KEYS, org);
        if (wanted) {
            int current = ring.current(org).version();
            if (TenantCipher.isV2(stored)) {
                TenantCipher.Sealed s = TenantCipher.parse(stored);
                if (s.organizationId() == org && s.keyVersion() == current) return null;
            }
            return TenantSecrets.seal(org, col.converter().convertToEntityAttribute(stored));
        }
        if (!TenantCipher.isV2(stored)) return null;
        return col.converter().convertToDatabaseColumn(col.converter().convertToEntityAttribute(stored));
    }

    /** Old key versions (below the org's highest) that no stored value uses any more. */
    private int retireUnused() {
        int retired = 0;
        List<Map<String, Object>> candidates = jdbc.queryForList("SELECT k.organization_id AS org, k.key_version AS v FROM tenant_data_keys k "
                + "WHERE k.retired_at IS NULL AND k.key_version < (SELECT MAX(m.key_version) FROM tenant_data_keys m WHERE m.organization_id = k.organization_id)");
        for (Map<String, Object> c : candidates) {
            long org = ((Number) c.get("org")).longValue();
            int version = ((Number) c.get("v")).intValue();
            if (countUsing(org, version) == 0) {
                ring.retire(org, version);
                retired++;
            }
        }
        return retired;
    }

    /** Stored values (any table, any org) that name this org and key version. */
    public long countUsing(long org, int version) {
        String like = TenantCipher.PREFIX + org + ":" + version + ":%";
        long n = 0;
        for (Column col : COLUMNS) {
            Long c = jdbc.queryForObject("SELECT COUNT(*) FROM " + col.table() + " WHERE " + col.column() + " LIKE ?", Long.class, like);
            n += c == null ? 0 : c;
        }
        return n;
    }
}
