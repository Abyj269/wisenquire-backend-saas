package com.leads.platform.tools;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.enums.AiProviderType;
import com.leads.platform.PlatformAudit;
import com.leads.platform.PlatformTokens;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module 21 P2 (Step 6.7): the D13 flag write API and the platform AI rates (module 18, D9), for the platform console.
 * Every change is audited. {@code platform.realm} cannot be changed here: switching it off would close the console
 * that is making the change (use SQL, see docs/runbooks/platform-admin.md).
 */
@Service
@RequiredArgsConstructor
public class PlatformConfigService {

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final PlatformAudit audit;

    public record FlagDto(String key, String owner, String expires, boolean exposedToFrontend, boolean enabledDefault, String description,
                          List<Map<String, Object>> overrides) { }

    public record DefaultChange(Boolean enabled) { }

    public record OverrideChange(Boolean enabled, String reason) { }

    public record Rate(String provider, String model, BigDecimal inputRate, BigDecimal outputRate) { }

    private static ApiException validation(String m) { return new ApiException(ErrorCode.VALIDATION_FAILED, m); }

    private static FeatureFlag flag(String key) {
        FeatureFlag f = FeatureFlag.byKey(key).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Unknown flag: " + key));
        if (f == FeatureFlag.PLATFORM_REALM)
            throw new ApiException(ErrorCode.CONFLICT, "platform.realm cannot be changed from the console (it would switch the console off). Use SQL.");
        return f;
    }

    @Transactional(readOnly = true)
    public List<FlagDto> flags() {
        Map<String, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT flag_key, enabled_default, description FROM feature_flags")) rows.put((String) r.get("flag_key"), r);
        Map<String, List<Map<String, Object>>> overrides = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT f.flag_key, f.organization_id, o.name AS organization_name, f.enabled, f.set_by, f.reason, f.set_at "
                + "FROM feature_flag_overrides f LEFT JOIN organizations o ON o.id = f.organization_id ORDER BY f.flag_key, f.organization_id")) {
            Map<String, Object> o = new LinkedHashMap<>(r);
            o.remove("flag_key");
            overrides.computeIfAbsent((String) r.get("flag_key"), k -> new java.util.ArrayList<>()).add(o);
        }
        return java.util.Arrays.stream(FeatureFlag.values()).map(f -> {
            Map<String, Object> row = rows.get(f.key);
            Object enabled = row == null ? null : row.get("enabled_default");
            boolean on = Boolean.TRUE.equals(enabled) || (enabled instanceof Number n && n.intValue() == 1);
            return new FlagDto(f.key, f.owner, String.valueOf(f.expiresAt), f.exposed, on, row == null ? null : (String) row.get("description"),
                    overrides.getOrDefault(f.key, List.of()));
        }).toList();
    }

    @Transactional
    public void setDefault(PlatformTokens.Principal me, String key, DefaultChange body) {
        FeatureFlag f = flag(key);
        if (body == null || body.enabled() == null) throw validation("enabled (true or false) is required.");
        flags.setDefault(f, body.enabled());
        audit.record(null, me.id(), "PUT /platform/feature-flags/{key}", "feature-flag", f.key, Map.of("enabledDefault", body.enabled()));
    }

    @Transactional
    public void setOverride(PlatformTokens.Principal me, String key, long orgId, OverrideChange body) {
        FeatureFlag f = flag(key);
        if (body == null || body.enabled() == null) throw validation("enabled (true or false) is required.");
        String reason = body.reason() == null ? "" : body.reason().trim();
        if (reason.length() < 3 || reason.length() > 255) throw validation("Give a reason of 3 to 255 characters.");
        if (jdbc.queryForList("SELECT id FROM organizations WHERE id = ?", orgId).isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Organization not found.");
        flags.setOverride(f, orgId, body.enabled(), "platform:" + me.id(), reason);
        audit.record(orgId, me.id(), "PUT /platform/feature-flags/{key}/orgs/{orgId}", "feature-flag", f.key, Map.of("enabled", body.enabled(), "reason", reason));
    }

    @Transactional
    public void clearOverride(PlatformTokens.Principal me, String key, long orgId) {
        FeatureFlag f = flag(key);
        flags.clearOverride(f, orgId);
        audit.record(orgId, me.id(), "DELETE /platform/feature-flags/{key}/orgs/{orgId}", "feature-flag", f.key, null);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> rates() {
        return jdbc.queryForList("SELECT provider, model_name AS model, input_per_million AS inputRate, output_per_million AS outputRate, updated_at AS updatedAt "
                + "FROM platform_ai_model_rates ORDER BY provider, model_name");
    }

    @Transactional
    public void saveRate(PlatformTokens.Principal me, Rate r) {
        if (r == null || r.provider() == null || r.model() == null || r.inputRate() == null || r.outputRate() == null)
            throw validation("provider, model, inputRate and outputRate are required.");
        String provider;
        try {
            provider = AiProviderType.valueOf(r.provider().trim().toUpperCase(Locale.ROOT)).name();
        } catch (IllegalArgumentException e) {
            throw validation("Unknown provider: " + r.provider());
        }
        String model = r.model().trim();
        if (model.isEmpty() || model.length() > 100) throw validation("model must have 1 to 100 characters.");
        if (r.inputRate().signum() < 0 || r.outputRate().signum() < 0) throw validation("Rates cannot be negative.");
        jdbc.update("INSERT INTO platform_ai_model_rates (provider, model_name, input_per_million, output_per_million) VALUES (?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE input_per_million = VALUES(input_per_million), output_per_million = VALUES(output_per_million)",
                provider, model, r.inputRate(), r.outputRate());
        audit.record(null, me.id(), "PUT /platform/ai-rates", "ai-rate", provider + "/" + model,
                Map.of("inputRate", r.inputRate(), "outputRate", r.outputRate()));
    }
}
