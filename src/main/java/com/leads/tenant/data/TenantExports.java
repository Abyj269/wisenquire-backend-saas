package com.leads.tenant.data;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.jobs.JobLocks;
import com.leads.jobs.JobRuns;
import com.leads.jobs.ScheduledJob;
import com.leads.service.TenantAccess;
import com.leads.storage.FileStore;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.ResultSetMetaData;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Module 03 P2 (Step 6.4) item 4: asynchronous tenant export. An org admin asks for an export (allowed even while
 * the tenant is suspended or its trial has ended); the {@code tenant-export} job writes a ZIP with one CSV per table
 * holding only that organization's rows ({@link TenantDataMap}) and a {@code manifest.json}, stores it under
 * {@code org/{id}/exports/}, and the admin downloads it through a link signed with HMAC-SHA256, valid 24 hours.
 *
 * <p>Never exported: password, token, secret, key and credential columns, and the session tables (refresh tokens,
 * reset links, login codes). No database transaction is open while the ZIP is built or stored (hard rule 2).
 */
@Slf4j
@Service
public class TenantExports {

    static final Set<String> EXCLUDED_TABLES = Set.of("refresh_tokens", "password_resets", "login_otps", "tenant_data_keys");
    static final Pattern SECRET_COLUMN = Pattern.compile("(?i).*(password|secret|token|api_?key|credential|encrypted|private_?key|_hash).*");
    static final int LINK_HOURS = 24;

    public record ExportDto(Long id, String status, Long sizeBytes, Integer tableCount, Long rowCount, String error,
                            LocalDateTime createdAt, LocalDateTime completedAt, LocalDateTime expiresAt, String downloadPath) { }

    /** A stored export ready to stream. */
    public record Download(String fileName, long size, InputStream body) { }

    private final TenantDataMap map;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final FileStore files;
    private final TenantAccess access;
    private final ObjectMapper json;
    private final byte[] signingKey;
    @org.springframework.beans.factory.annotation.Autowired
    private com.leads.common.db.LockClauseSupport lockClause;

    public TenantExports(TenantDataMap map, JdbcTemplate jdbc, PlatformTransactionManager transactions, FileStore files,
                         TenantAccess access, ObjectMapper json,
                         @Value("${app.exports.signing-secret:}") String signingSecret,
                         @Value("${app.security.jwt.secret}") String jwtSecret) {
        this.map = map;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.files = files;
        this.access = access;
        this.json = json;
        // A dedicated secret when set; otherwise a key derived from the JWT secret (never the JWT key itself).
        this.signingKey = signingSecret != null && !signingSecret.isBlank()
                ? signingSecret.getBytes(StandardCharsets.UTF_8) : hmac(jwtSecret.getBytes(StandardCharsets.UTF_8), "tenant-export-links");
    }

    // ---------------------------------------------------------------- API

    public ExportDto request(Long organizationId) {
        access.organizationAdminAnyStatus(organizationId);
        Long userId = access.actor().getId();
        Long id = tx.execute(s -> {
            jdbc.queryForList("SELECT id FROM organizations WHERE id = ? FOR UPDATE", organizationId); // one request at a time per org
            Integer open = jdbc.queryForObject("SELECT COUNT(*) FROM organization_exports WHERE organization_id = ? AND status IN ('PENDING','RUNNING')",
                    Integer.class, organizationId);
            if (open != null && open > 0) throw new ApiException(ErrorCode.CONFLICT, "An export is already being prepared for this organization.");
            jdbc.update("INSERT INTO organization_exports (organization_id, requested_by_user_id) VALUES (?, ?)", organizationId, userId);
            return jdbc.queryForObject("SELECT MAX(id) FROM organization_exports WHERE organization_id = ?", Long.class, organizationId);
        });
        return find(organizationId, id);
    }

    public ExportDto get(Long organizationId, Long exportId) {
        access.organizationAdminAnyStatus(organizationId);
        return find(organizationId, exportId);
    }

    public List<ExportDto> list(Long organizationId) {
        access.organizationAdminAnyStatus(organizationId);
        return jdbc.query(SELECT + " WHERE organization_id = ? ORDER BY id DESC LIMIT 20", (rs, n) -> dto(rs), organizationId);
    }

    private static final String SELECT = "SELECT id, organization_id, status, storage_key, size_bytes, table_count, row_count, error, "
            + "created_at, completed_at, expires_at, (status = 'READY' AND expires_at > NOW(6)) AS downloadable FROM organization_exports";

    private ExportDto find(Long organizationId, Long exportId) {
        List<ExportDto> rows = jdbc.query(SELECT + " WHERE id = ? AND organization_id = ?", (rs, n) -> dto(rs), exportId, organizationId);
        if (rows.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Export not found.");
        return rows.get(0);
    }

    private ExportDto dto(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp expires = rs.getTimestamp("expires_at");
        String path = null;
        if (rs.getBoolean("downloadable")) {
            long exp = expires.getTime() / 1000;
            long id = rs.getLong("id");
            path = "/public/exports/" + id + "/download?expires=" + exp + "&sig=" + sign(id, exp);
        }
        return new ExportDto(rs.getLong("id"), rs.getString("status"), (Long) rs.getObject("size_bytes", Long.class),
                (Integer) rs.getObject("table_count", Integer.class), (Long) rs.getObject("row_count", Long.class), rs.getString("error"),
                ts(rs.getTimestamp("created_at")), ts(rs.getTimestamp("completed_at")), ts(expires), path);
    }

    /** The public download behind a signed link; 404 for anything that is not a live, correctly signed link. */
    public Download open(long exportId, long expires, String sig) {
        boolean signed = sig != null && MessageDigest.isEqual(sign(exportId, expires).getBytes(StandardCharsets.US_ASCII), sig.getBytes(StandardCharsets.US_ASCII));
        if (!signed || expires * 1000 <= System.currentTimeMillis()) throw new ApiException(ErrorCode.NOT_FOUND, "This download link is invalid or has expired.");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT organization_id, storage_key, size_bytes, created_at FROM organization_exports "
                + "WHERE id = ? AND status = 'READY' AND expires_at > NOW(6)", exportId);
        if (rows.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "This download link is invalid or has expired.");
        Map<String, Object> r = rows.get(0);
        String name = "export-org" + r.get("organization_id") + "-" + exportId + ".zip";
        return new Download(name, ((Number) r.get("size_bytes")).longValue(), files.get((String) r.get("storage_key")));
    }

    String sign(long exportId, long expires) {
        return HexFormat.of().formatHex(hmac(signingKey, exportId + ":" + expires));
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- job

    @Scheduled(fixedDelayString = "${tenant.export.check-ms:30000}", initialDelayString = "${tenant.export.initial-delay-ms:30000}")
    @SchedulerLock(name = JobLocks.TENANT_EXPORT, lockAtMostFor = "PT2H", lockAtLeastFor = "PT1S")
    public void run() {
        JobRuns.record(ScheduledJob.TENANT_EXPORT);
        processDue();
    }

    /** One pass: fail interrupted runs, delete expired files, then build every pending export. */
    public int processDue() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Exports are built with no transaction open (hard rule 2).");
        jdbc.update("UPDATE organization_exports SET status = 'FAILED', error = 'Interrupted; please ask for a new export.' "
                + "WHERE status = 'RUNNING' AND claimed_at < NOW(6) - INTERVAL 2 HOUR");
        for (Map<String, Object> r : jdbc.queryForList("SELECT id, storage_key FROM organization_exports WHERE status = 'READY' AND expires_at <= NOW(6)")) {
            try {
                if (r.get("storage_key") != null) files.delete((String) r.get("storage_key"));
                jdbc.update("UPDATE organization_exports SET status = 'EXPIRED' WHERE id = ?", r.get("id"));
            } catch (RuntimeException e) {
                log.warn("[TENANT EXPORT] could not delete expired export {}: {}", r.get("id"), e.getMessage());
            }
        }
        int built = 0;
        while (true) {
            Map<String, Object> claimed = tx.execute(s -> {
                List<Map<String, Object>> due = jdbc.queryForList("SELECT id, organization_id FROM organization_exports WHERE status = 'PENDING' "
                        + "ORDER BY id LIMIT 1 " + lockClause.forUpdateClause());
                if (due.isEmpty()) return null;
                jdbc.update("UPDATE organization_exports SET status = 'RUNNING', claimed_at = NOW(6) WHERE id = ?", due.get(0).get("id"));
                return due.get(0);
            });
            if (claimed == null) return built;
            build(((Number) claimed.get("id")).longValue(), ((Number) claimed.get("organization_id")).longValue());
            built++;
        }
    }

    private void build(long exportId, long organizationId) {
        Path tmp = null;
        try {
            tmp = Files.createTempFile("tenant-export-", ".zip");
            long[] totals = write(organizationId, tmp);
            String key = "org/" + organizationId + "/exports/" + exportId + ".zip";
            files.put(key, tmp, "application/zip");
            jdbc.update("UPDATE organization_exports SET status = 'READY', storage_key = ?, size_bytes = ?, table_count = ?, row_count = ?, "
                            + "completed_at = NOW(6), expires_at = NOW(6) + INTERVAL " + LINK_HOURS + " HOUR WHERE id = ?",
                    key, Files.size(tmp), totals[0], totals[1], exportId);
            log.info("[TENANT EXPORT] export {} of org {} ready: {} tables, {} rows", exportId, organizationId, totals[0], totals[1]);
        } catch (Exception e) {
            log.warn("[TENANT EXPORT] export {} of org {} failed", exportId, organizationId, e);
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            jdbc.update("UPDATE organization_exports SET status = 'FAILED', error = ? WHERE id = ?", msg.substring(0, Math.min(500, msg.length())), exportId);
        } finally {
            if (tmp != null) try { Files.deleteIfExists(tmp); } catch (IOException ignored) { }
        }
    }

    /** Writes the ZIP; returns {tables, rows}. */
    long[] write(long organizationId, Path target) throws IOException {
        TenantDataMap.Plan plan = map.plan();
        Map<String, Long> counts = new TreeMap<>();
        Map<String, List<String>> excluded = new TreeMap<>();
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(target)))) {
            for (String table : new TreeSet<>(plan.paths().keySet())) {
                if (EXCLUDED_TABLES.contains(table)) continue;
                List<String> all = plan.columns().getOrDefault(table, List.of());
                List<String> cols = all.stream().filter(c -> !SECRET_COLUMN.matcher(c).matches()).toList();
                List<String> dropped = all.stream().filter(c -> SECRET_COLUMN.matcher(c).matches()).toList();
                if (!dropped.isEmpty()) excluded.put(table, dropped);
                if (cols.isEmpty()) continue;
                String select = "SELECT " + String.join(", ", cols.stream().map(c -> "t0." + TenantDataMap.q(c)).toList())
                        + " FROM " + plan.paths().get(table).fromWhere();
                zip.putNextEntry(new ZipEntry(table + ".csv"));
                Writer out = new OutputStreamWriter(zip, StandardCharsets.UTF_8);
                out.write(String.join(",", cols));
                out.write("\r\n");
                long[] rows = {0};
                jdbc.query(con -> {
                    var ps = con.prepareStatement(select, java.sql.ResultSet.TYPE_FORWARD_ONLY, java.sql.ResultSet.CONCUR_READ_ONLY);
                    ps.setFetchSize(Integer.MIN_VALUE); // MySQL: stream rows instead of loading the table into memory
                    ps.setLong(1, organizationId);
                    return ps;
                }, (RowCallbackHandler) rs -> {
                    ResultSetMetaData md = rs.getMetaData();
                    try {
                        for (int i = 1; i <= md.getColumnCount(); i++) {
                            if (i > 1) out.write(',');
                            out.write(csv(rs.getObject(i)));
                        }
                        out.write("\r\n");
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                    rows[0]++;
                });
                out.flush();
                zip.closeEntry();
                counts.put(table, rows[0]);
            }
            zip.putNextEntry(new ZipEntry("manifest.json"));
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("organizationId", organizationId);
            manifest.put("createdAt", jdbc.queryForObject("SELECT NOW(6)", Timestamp.class).toLocalDateTime().toString());
            manifest.put("format", "One CSV per table (UTF-8, comma-separated, RFC 4180 quoting). Binary values are Base64.");
            manifest.put("rows", counts);
            manifest.put("notExported", Map.of("tables", new TreeSet<>(EXCLUDED_TABLES), "columns", excluded));
            zip.write(json.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest));
            zip.closeEntry();
        }
        return new long[]{counts.size(), counts.values().stream().mapToLong(Long::longValue).sum()};
    }

    static String csv(Object v) {
        if (v == null) return "";
        String s = v instanceof byte[] b ? Base64.getEncoder().encodeToString(b) : String.valueOf(v);
        return s.matches("[^\",\\r\\n]*") ? s : "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private static LocalDateTime ts(Timestamp t) { return t == null ? null : t.toLocalDateTime(); }
}
