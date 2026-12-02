package com.leads.crypto;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import javax.sql.DataSource;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/**
 * Module 11 P2: each organization's data keys (DEKs), stored in {@code tenant_data_keys} wrapped by the master key
 * (KEK, {@code TENANT_DATA_KEK}; {@code TENANT_DATA_KEK_PREVIOUS} while the master key is being replaced).
 * An org's current key is its highest {@code key_version}; it is created on first use.
 * <p>
 * Every database access here uses its own auto-commit connection, not the caller's transaction: a key, once created,
 * is committed at once and can be cached safely (a rolled-back business transaction never leaves a cached key that
 * the database does not have). No external call is made: the KEK is local, so hard rule 2 is not involved.
 */
@Component
@Slf4j
public class TenantKeyRing {

    public record DataKey(long organizationId, int version, SecretKey key) { }

    public record KeyInfo(int version, String kekRef, boolean kekIsCurrent, LocalDateTime createdAt, LocalDateTime retiredAt) { }

    record Kek(byte[] key, String ref) { }

    private final DataSource dataSource;
    private final Kek current;
    private final Kek previous;
    private final Cache<String, SecretKey> keys = Caffeine.newBuilder().maximumSize(20_000).expireAfterWrite(Duration.ofMinutes(10)).build();
    private final Cache<Long, Integer> currentVersions = Caffeine.newBuilder().maximumSize(20_000).expireAfterWrite(Duration.ofSeconds(60)).build();

    public TenantKeyRing(DataSource dataSource,
                         @Value("${crypto.tenant-kek:}") String kek,
                         @Value("${crypto.tenant-kek-previous:}") String previousKek) {
        this.dataSource = dataSource;
        this.current = kek(kek, "crypto.tenant-kek (TENANT_DATA_KEK)");
        this.previous = kek(previousKek, "crypto.tenant-kek-previous (TENANT_DATA_KEK_PREVIOUS)");
    }

    @PostConstruct
    void install() { TenantSecrets.install(this); }

    /** True when a master key is configured (v2 values can be written and read). */
    public boolean configured() { return current != null; }

    /** The reference stored with each wrapped key: "env:" + the first 12 hex digits of SHA-256(KEK). */
    public String currentKekRef() { return current == null ? null : current.ref(); }

    /** The org's current data key, created (version 1) on first use. */
    public DataKey current(long organizationId) {
        requireKek();
        Integer version = currentVersions.get(organizationId, org -> {
            Integer v = maxVersion(org);
            if (v == null) {
                insertIgnore(org, 1);
                v = maxVersion(org);
            }
            return v;
        });
        return new DataKey(organizationId, version, key(organizationId, version));
    }

    /** One data key, unwrapped (cached for 10 minutes). */
    public SecretKey key(long organizationId, int version) {
        requireKek();
        return keys.get(organizationId + ":" + version, k -> load(organizationId, version));
    }

    /** Starts a new key version for the org; the re-encrypt job moves its values onto it. Returns the new version. */
    public int rotate(long organizationId) {
        requireKek();
        Integer max = maxVersion(organizationId);
        int next = max == null ? 1 : max + 1;
        if (!insertIgnore(organizationId, next)) throw new IllegalStateException("A key rotation for this organization is already running.");
        currentVersions.invalidate(organizationId);
        return next;
    }

    public List<KeyInfo> list(long organizationId) {
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT key_version, kek_ref, created_at, retired_at FROM tenant_data_keys WHERE organization_id = ? ORDER BY key_version")) {
                ps.setLong(1, organizationId);
                List<KeyInfo> out = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String ref = rs.getString(2);
                        out.add(new KeyInfo(rs.getInt(1), ref, current != null && current.ref().equals(ref),
                                toLocal(rs.getTimestamp(3)), toLocal(rs.getTimestamp(4))));
                    }
                }
                return out;
            }
        });
    }

    /** Re-wraps data keys still wrapped by another (the previous) master key. Returns the number re-wrapped. */
    public int rewrapStale() {
        if (current == null) return 0;
        record Row(long id, long org, int version, String wrapped, String ref) { }
        List<Row> rows = withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, organization_id, key_version, wrapped_dek, kek_ref FROM tenant_data_keys WHERE kek_ref <> ? ORDER BY id LIMIT 500")) {
                ps.setString(1, current.ref());
                List<Row> out = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(new Row(rs.getLong(1), rs.getLong(2), rs.getInt(3), rs.getString(4), rs.getString(5)));
                }
                return out;
            }
        });
        int done = 0;
        for (Row r : rows) {
            Kek from = previous != null && previous.ref().equals(r.ref()) ? previous : null;
            if (from == null) {
                log.warn("Data key id={} (org {}) is wrapped by an unknown master key {}; set TENANT_DATA_KEK_PREVIOUS to re-wrap it", r.id(), r.org(), r.ref());
                continue;
            }
            byte[] dek = TenantCipher.unwrap(from.key(), r.org(), r.version(), r.wrapped());
            String rewrapped = TenantCipher.wrap(current.key(), r.org(), r.version(), dek);
            done += withConnection(c -> {
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE tenant_data_keys SET wrapped_dek = ?, kek_ref = ? WHERE id = ? AND wrapped_dek = ?")) {
                    ps.setString(1, rewrapped);
                    ps.setString(2, current.ref());
                    ps.setLong(3, r.id());
                    ps.setString(4, r.wrapped());
                    return ps.executeUpdate();
                }
            });
        }
        return done;
    }

    /** Marks an old key version retired (still kept, so a restored backup stays readable). */
    public void retire(long organizationId, int version) {
        withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE tenant_data_keys SET retired_at = CURRENT_TIMESTAMP(6) WHERE organization_id = ? AND key_version = ? AND retired_at IS NULL")) {
                ps.setLong(1, organizationId);
                ps.setInt(2, version);
                return ps.executeUpdate();
            }
        });
    }

    /** For tests and the platform rotate call: forget cached versions so the next write reads the database. */
    public void evict(long organizationId) {
        currentVersions.invalidate(organizationId);
        keys.asMap().keySet().removeIf(k -> k.startsWith(organizationId + ":"));
    }

    // ------------------------------------------------------------------------------------------------ internals

    private void requireKek() {
        if (current == null) throw new IllegalStateException("TENANT_DATA_KEK is not set: per-tenant credential keys cannot be used.");
    }

    private SecretKey load(long organizationId, int version) {
        String[] row = withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT wrapped_dek, kek_ref FROM tenant_data_keys WHERE organization_id = ? AND key_version = ?")) {
                ps.setLong(1, organizationId);
                ps.setInt(2, version);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? new String[]{rs.getString(1), rs.getString(2)} : null;
                }
            }
        });
        if (row == null) throw new IllegalStateException("No data key " + version + " for organization " + organizationId + ".");
        Kek kek = current.ref().equals(row[1]) ? current : previous != null && previous.ref().equals(row[1]) ? previous : null;
        if (kek == null) throw new IllegalStateException("Data key " + version + " of organization " + organizationId + " is wrapped by an unknown master key " + row[1] + ".");
        return TenantCipher.aes(TenantCipher.unwrap(kek.key(), organizationId, version, row[0]));
    }

    private Integer maxVersion(long organizationId) {
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT MAX(key_version) FROM tenant_data_keys WHERE organization_id = ?")) {
                ps.setLong(1, organizationId);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    int v = rs.getInt(1);
                    return rs.wasNull() ? null : v;
                }
            }
        });
    }

    /** INSERT IGNORE on (org, version): two instances creating the same key at once keep only one. */
    private boolean insertIgnore(long organizationId, int version) {
        String wrapped = TenantCipher.wrap(current.key(), organizationId, version, TenantCipher.randomBytes(32));
        return withConnection(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT IGNORE INTO tenant_data_keys (organization_id, key_version, wrapped_dek, kek_ref) VALUES (?, ?, ?, ?)")) {
                ps.setLong(1, organizationId);
                ps.setInt(2, version);
                ps.setString(3, wrapped);
                ps.setString(4, current.ref());
                return ps.executeUpdate();
            }
        }) > 0;
    }

    private interface SqlWork<T> { T run(Connection c) throws SQLException; }

    /** A separate auto-commit connection straight from the pool (not the caller's transaction). */
    private <T> T withConnection(SqlWork<T> work) {
        try (Connection c = dataSource.getConnection()) {
            if (!c.getAutoCommit()) c.setAutoCommit(true);
            return work.run(c);
        } catch (SQLException e) {
            throw new IllegalStateException("tenant_data_keys access failed: " + e.getMessage(), e);
        }
    }

    private static LocalDateTime toLocal(Timestamp t) { return t == null ? null : t.toLocalDateTime(); }

    private static Kek kek(String base64, String name) {
        if (base64 == null || base64.isBlank()) return null;
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(name + " must be Base64.", e);
        }
        if (raw.length != 32) throw new IllegalStateException(name + " must be a Base64-encoded 256-bit (32-byte) key.");
        return new Kek(raw, ref(raw));
    }

    /** The kek_ref of a master key (public for tests and ops tooling). */
    public static String ref(byte[] kek) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(kek);
            return "env:" + HexFormat.of().formatHex(h).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
