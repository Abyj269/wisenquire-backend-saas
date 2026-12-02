package com.leads.platform.tenants;

import com.leads.crypto.TenantCipher;
import com.leads.crypto.TenantKeyReencryptJob;
import com.leads.crypto.TenantKeyRing;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.platform.PlatformAudit;
import com.leads.platform.PlatformRole;
import com.leads.platform.PlatformTokens;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Module 11 P2 (Step 7.3b): a tenant's data keys in the platform console: which key versions exist, and how many of
 * its stored credentials are not yet in the form the flag asks for; and the audited key rotation. No transaction is
 * held: the key ring commits on its own connection and the counts are plain reads.
 */
@Service
@RequiredArgsConstructor
public class PlatformDataKeyService {

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final TenantKeyRing ring;
    private final TenantKeyReencryptJob job;
    private final PlatformAudit audit;

    public record Credentials(long total, long onCurrentKey, long pending) { }

    public record Status(long organizationId, boolean flagOn, boolean masterKeyConfigured, Integer currentVersion,
                         List<TenantKeyRing.KeyInfo> keys, Credentials credentials) { }

    public record Rotate(String reason) { }

    public Status status(long orgId) {
        requireOrg(orgId);
        boolean on = flags.isOn(FeatureFlag.CRYPTO_TENANT_KEYS, orgId);
        List<TenantKeyRing.KeyInfo> keys = ring.list(orgId);
        Integer current = keys.isEmpty() ? null : keys.get(keys.size() - 1).version();
        long total = 0;
        long v2 = 0;
        long onCurrent = 0;
        String v2Like = TenantCipher.PREFIX + orgId + ":%";
        String currentLike = current == null ? null : TenantCipher.PREFIX + orgId + ":" + current + ":%";
        for (TenantKeyReencryptJob.Column col : TenantKeyReencryptJob.COLUMNS) {
            String base = "SELECT COUNT(*) FROM " + col.table() + " t JOIN companies c ON c.id = t.company_id WHERE c.organization_id = ? AND t." + col.column();
            total += count(base + " IS NOT NULL", orgId);
            v2 += count(base + " LIKE ?", orgId, v2Like);
            if (currentLike != null) onCurrent += count(base + " LIKE ?", orgId, currentLike);
        }
        long pending = on ? total - onCurrent : v2;
        return new Status(orgId, on, ring.configured(), current, keys, new Credentials(total, onCurrent, pending));
    }

    public Status rotate(PlatformTokens.Principal me, long orgId, Rotate req) {
        if (!me.roles().contains(PlatformRole.PLATFORM_ADMIN)) throw new ApiException(ErrorCode.FORBIDDEN, "Only a platform admin can do this.");
        String reason = req == null || req.reason() == null ? "" : req.reason().trim();
        if (reason.length() < 5 || reason.length() > 500) throw new ApiException(ErrorCode.VALIDATION_FAILED, "Give a reason of 5 to 500 characters.");
        requireOrg(orgId);
        if (!ring.configured()) throw new ApiException(ErrorCode.CONFLICT, "TENANT_DATA_KEK is not set on this server.");
        if (!flags.isOn(FeatureFlag.CRYPTO_TENANT_KEYS, orgId)) {
            throw new ApiException(ErrorCode.CONFLICT, "Per-tenant keys (crypto.tenant_keys) are off for this organization; turn them on first.");
        }
        int version;
        try {
            version = ring.rotate(orgId);
        } catch (IllegalStateException e) {
            throw new ApiException(ErrorCode.CONFLICT, "A key rotation for this organization is already running.");
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("newVersion", version);
        details.put("reason", reason);
        audit.record(orgId, me.id(), "POST /platform/tenants/{id}/data-keys/rotate", "organization", orgId, details);
        return status(orgId);
    }

    private void requireOrg(long orgId) {
        if (count("SELECT COUNT(*) FROM organizations WHERE id = ?", orgId) == 0) throw new ApiException(ErrorCode.NOT_FOUND, "Organization not found.");
    }

    private long count(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }
}
