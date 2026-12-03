package com.leads.tenant.logo;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.service.TenantAccess;
import com.leads.storage.FileStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Module 03 P4 (Step 8.1): organization, company and branch logos in object storage (flag {@code tenant.logo_storage},
 * per organization; default OFF = base64 logos in logo_url as before).
 * <ul>
 *   <li>Stored at {@code org/{orgId}/branding/{kind}-{id}-{hash}.{png|jpg}}; checked by content (PNG / JPEG magic
 *   bytes), at most 400 KB.</li>
 *   <li>Expand step: logo_url keeps the data URI as well (dual write), so turning the flag off restores the old
 *   behaviour; a later contract step drops it.</li>
 *   <li>Hard rule 2: storage (S3) is never called with a database transaction open. Access is checked first, the file
 *   is stored, then the row is updated in a short transaction; the old file is deleted afterwards.</li>
 *   <li>Served at {@code public/logos/{kind}/{id}?v={hash}} (public: an {@code <img>} cannot send a JWT; logos are
 *   printed on quotations). The quotation PDF inlines the stored image as a data URI ({@link #inline}).</li>
 * </ul>
 */
@Slf4j
@Service
public class LogoService {

    public static final int MAX_BYTES = 400 * 1024;
    public static final String URL_PREFIX = "public/logos/";
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};

    /** Which table a logo belongs to; {@code path} is the URL segment. */
    public enum Kind {
        ORGANIZATION("organizations"), COMPANY("companies"), BRANCH("branches");

        public final String path;

        Kind(String path) { this.path = path; }

        public String table() { return path; }

        public static Kind ofPath(String p) {
            for (Kind k : values()) if (k.path.equals(p)) return k;
            throw new ApiException(ErrorCode.NOT_FOUND, "Not found.");
        }
    }

    /** A checked image: its bytes, type and extension. */
    public record Image(byte[] bytes, String contentType, String extension) { }

    /** A logo to serve: the bytes and its type and hash (ETag). */
    public record Served(byte[] bytes, String contentType, String hash) { }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final FileStore files;
    private final FeatureFlags flags;
    private final TenantAccess access;
    /** Data URIs by object key (the key holds the content hash, so an entry never goes stale). */
    private final Cache<String, String> inlined = Caffeine.newBuilder().maximumSize(500).expireAfterAccess(Duration.ofHours(6)).build();

    public LogoService(JdbcTemplate jdbc, PlatformTransactionManager transactions, FileStore files, FeatureFlags flags, TenantAccess access) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.files = files;
        this.flags = flags;
        this.access = access;
    }

    // ================================================================= rules (pure)

    /** PNG or JPEG by its first bytes, 1 byte to 400 KB; otherwise 400 VALIDATION_FAILED. */
    public static Image check(byte[] bytes) {
        if (bytes == null || bytes.length == 0) throw validation("Choose a PNG or JPEG image.");
        if (bytes.length > MAX_BYTES) throw validation("The logo must be 400 KB or smaller.");
        if (startsWith(bytes, PNG)) return new Image(bytes, "image/png", "png");
        if (startsWith(bytes, JPEG)) return new Image(bytes, "image/jpeg", "jpg");
        throw validation("Upload a PNG or JPEG logo.");
    }

    /** First 16 hex characters of the SHA-256 of the bytes. */
    public static String hash(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String key(long orgId, Kind kind, long id, String hash, String extension) {
        return "org/" + orgId + "/branding/" + kind.name().toLowerCase() + "-" + id + "-" + hash + "." + extension;
    }

    /** The served URL, relative to the API base (the frontend adds its API address). */
    public static String servedUrl(Kind kind, long id, String hash) { return URL_PREFIX + kind.path + "/" + id + "?v=" + hash; }

    /** True for a URL this service hands out (sent back unchanged in an update body = keep the stored logo). */
    public static boolean isServedUrl(String value) { return value != null && value.startsWith(URL_PREFIX); }

    /** A data URI for an image (what logo_url holds, and what the PDF needs). */
    public static String dataUri(Image image) { return "data:" + image.contentType() + ";base64," + Base64.getEncoder().encodeToString(image.bytes()); }

    /** The image inside a stored data URI, or null when it is not a PNG / JPEG data URI. */
    public static Image fromDataUri(String value) {
        if (value == null) return null;
        int comma = value.indexOf(',');
        if (!value.startsWith("data:image/") || comma < 0 || !value.substring(0, comma).endsWith(";base64")) return null;
        try {
            return check(Base64.getDecoder().decode(value.substring(comma + 1).trim()));
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ================================================================= what the API returns

    /** The logo to show: the served URL when the flag is on for the org and the logo is stored, else logo_url as before. */
    public String display(Kind kind, long id, Long orgId, String logoUrl, String logoKey, String logoHash) {
        if (logoKey != null && logoHash != null && orgId != null && flags.isOn(FeatureFlag.TENANT_LOGO_STORAGE, orgId)) return servedUrl(kind, id, logoHash);
        return logoUrl;
    }

    // ================================================================= upload / delete (no transaction open)

    /** Stores a new logo for the organization / company / branch. Returns {logoUrl}. */
    public Map<String, Object> upload(Kind kind, long id, byte[] bytes) {
        requireNoTransaction();
        long org = authorize(kind, id);
        Image image = check(bytes);
        String hash = hash(image.bytes());
        String key = key(org, kind, id, hash, image.extension());
        Path temp = null;
        try {
            temp = Files.createTempFile("logo-", "." + image.extension());
            Files.write(temp, image.bytes());
            files.put(key, temp, image.contentType()); // object storage: no transaction open (hard rule 2)
        } catch (IOException e) {
            throw new IllegalStateException("Could not store the logo.", e);
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
        }
        String previous = tx.execute(s -> {
            List<String> old = jdbc.queryForList("SELECT logo_key FROM " + kind.table() + " WHERE id = ? FOR UPDATE", String.class, id);
            jdbc.update("UPDATE " + kind.table() + " SET logo_key = ?, logo_hash = ?, logo_url = ? WHERE id = ?", key, hash, dataUri(image), id);
            return old.isEmpty() ? null : old.get(0);
        });
        inlined.put(key, dataUri(image));
        deleteQuietly(previous, key);
        return Map.of("logoUrl", servedUrl(kind, id, hash));
    }

    /** Removes the logo (both the stored file and logo_url). */
    public void delete(Kind kind, long id) {
        requireNoTransaction();
        authorize(kind, id);
        String previous = tx.execute(s -> {
            List<String> old = jdbc.queryForList("SELECT logo_key FROM " + kind.table() + " WHERE id = ? FOR UPDATE", String.class, id);
            jdbc.update("UPDATE " + kind.table() + " SET logo_key = NULL, logo_hash = NULL, logo_url = NULL WHERE id = ?", id);
            return old.isEmpty() ? null : old.get(0);
        });
        deleteQuietly(previous, null);
    }

    /** The org of the record, after the same access check as editing it; 404 while the flag is off for that org. */
    private long authorize(Kind kind, long id) {
        // A short read transaction (lazy relations of the access check), closed before storage is touched.
        Long checked = tx.execute(s -> checkAccess(kind, id));
        long org = checked == null ? 0 : checked;
        if (!flags.isOn(FeatureFlag.TENANT_LOGO_STORAGE, org)) throw new ApiException(ErrorCode.FEATURE_DISABLED, "Logo storage is not switched on.");
        return org;
    }

    private long checkAccess(Kind kind, long id) {
        return switch (kind) {
            case ORGANIZATION -> { access.organizationAdmin(id); yield id; }
            case COMPANY -> { access.companyWide(id); yield orgOf("SELECT organization_id FROM companies WHERE id = ?", id); }
            case BRANCH -> { access.branch(id); yield orgOf("SELECT c.organization_id FROM branches b JOIN companies c ON c.id = b.company_id WHERE b.id = ?", id); }
        };
    }

    private long orgOf(String sql, long id) {
        List<Long> org = jdbc.queryForList(sql, Long.class, id);
        if (org.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Not found.");
        return org.get(0);
    }

    private void deleteQuietly(String previous, String current) {
        if (previous == null || previous.equals(current)) return;
        inlined.invalidate(previous);
        try {
            files.delete(previous);
        } catch (RuntimeException e) {
            log.warn("[LOGO] could not delete the old logo {} (left behind): {}", previous, e.getMessage());
        }
    }

    // ================================================================= serving and the PDF

    /** The stored logo of a record, or empty when it has none or the flag is off for its org. No transaction. */
    public java.util.Optional<Served> serve(Kind kind, long id) {
        String orgSql = switch (kind) {
            case ORGANIZATION -> "SELECT id AS org, logo_key, logo_hash FROM organizations WHERE id = ?";
            case COMPANY -> "SELECT organization_id AS org, logo_key, logo_hash FROM companies WHERE id = ?";
            case BRANCH -> "SELECT c.organization_id AS org, b.logo_key, b.logo_hash FROM branches b JOIN companies c ON c.id = b.company_id WHERE b.id = ?";
        };
        List<Map<String, Object>> row = jdbc.queryForList(orgSql, id);
        if (row.isEmpty() || row.get(0).get("logo_key") == null) return java.util.Optional.empty();
        long org = ((Number) row.get(0).get("org")).longValue();
        if (!flags.isOn(FeatureFlag.TENANT_LOGO_STORAGE, org)) return java.util.Optional.empty();
        String key = (String) row.get(0).get("logo_key");
        byte[] bytes = read(key);
        if (bytes == null) return java.util.Optional.empty();
        return java.util.Optional.of(new Served(bytes, key.endsWith(".png") ? "image/png" : "image/jpeg", (String) row.get(0).get("logo_hash")));
    }

    /**
     * The stored logo as a data URI for the quotation PDF, or null (then the caller falls back to logo_url). Must be
     * called with no transaction open: it may read object storage.
     */
    public String inline(String key) {
        if (key == null) return null;
        String cached = inlined.getIfPresent(key);
        if (cached != null) return cached;
        requireNoTransaction();
        byte[] bytes = read(key);
        if (bytes == null) return null;
        try {
            String uri = dataUri(check(bytes));
            inlined.put(key, uri);
            return uri;
        } catch (ApiException e) {
            return null;
        }
    }

    /**
     * The quotation's letterhead logo (the branch's, else the company's, as the PDF always chose) from object storage
     * as a data URI; null when that logo is not stored, the flag is off, or reading fails (the PDF then uses logo_url).
     * No transaction open: a short autocommit read, then storage.
     */
    public String pdfLogo(long quotationId) {
        List<Map<String, Object>> row = jdbc.queryForList("SELECT CASE WHEN b.logo_url IS NOT NULL AND b.logo_url <> '' THEN b.logo_key ELSE c.logo_key END AS k, "
                + "c.organization_id AS org FROM quotations q JOIN leads l ON l.id = q.lead_id JOIN branches b ON b.id = l.branch_id "
                + "JOIN companies c ON c.id = q.company_id WHERE q.id = ?", quotationId);
        if (row.isEmpty() || row.get(0).get("k") == null) return null;
        if (!flags.isOn(FeatureFlag.TENANT_LOGO_STORAGE, ((Number) row.get(0).get("org")).longValue())) return null;
        return inline((String) row.get(0).get("k"));
    }

    private byte[] read(String key) {
        try (InputStream in = files.get(key)) {
            return in.readAllBytes();
        } catch (java.util.NoSuchElementException | IOException e) {
            log.warn("[LOGO] stored logo {} could not be read: {}", key, e.getMessage());
            return null;
        }
    }

    // ================================================================= migration of base64 logos

    /**
     * Copies one row's base64 logo into storage (the migration job; flag on for the org). True when it was moved.
     * Storage is written with no transaction open; the row is updated only if logo_url did not change meanwhile.
     */
    public boolean migrate(Kind kind, long id, long orgId, String logoUrl) {
        requireNoTransaction();
        Image image = fromDataUri(logoUrl);
        if (image == null) return false;
        String hash = hash(image.bytes());
        String key = key(orgId, kind, id, hash, image.extension());
        Path temp = null;
        try {
            temp = Files.createTempFile("logo-", "." + image.extension());
            Files.write(temp, image.bytes());
            files.put(key, temp, image.contentType());
        } catch (IOException e) {
            throw new IllegalStateException("Could not store the logo.", e);
        } finally {
            if (temp != null) try { Files.deleteIfExists(temp); } catch (IOException ignored) { }
        }
        Integer n = tx.execute(s -> jdbc.update("UPDATE " + kind.table() + " SET logo_key = ?, logo_hash = ? WHERE id = ? AND logo_key IS NULL AND logo_url = ?",
                key, hash, id, logoUrl));
        return n != null && n == 1;
    }

    // ================================================================= helpers

    private static boolean startsWith(byte[] bytes, byte[] prefix) {
        if (bytes.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (bytes[i] != prefix[i]) return false;
        return true;
    }

    private static void requireNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Logo storage is called with no transaction open (hard rule 2).");
    }

    private static ApiException validation(String m) { return new ApiException(ErrorCode.VALIDATION_FAILED, m); }
}
