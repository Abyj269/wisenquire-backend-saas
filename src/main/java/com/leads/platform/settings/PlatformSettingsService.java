package com.leads.platform.settings;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.platform.PlatformAudit;
import com.leads.platform.PlatformTokens;
import com.leads.signup.CaptchaVerifier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.*;

/**
 * Module 21 P3 (doc section 11): the platform console's view and changes of {@link PlatformSetting}s. Every change is
 * audited with the old value, the new value and the reason. Values are validated by the enum; unknown keys are 404.
 */
@Slf4j
@Service
public class PlatformSettingsService {

    private final JdbcTemplate jdbc;
    private final PlatformSettings settings;
    private final PlatformAudit audit;
    private final Environment env;
    private final CaptchaVerifier captcha;

    public PlatformSettingsService(JdbcTemplate jdbc, PlatformSettings settings, PlatformAudit audit, Environment env, CaptchaVerifier captcha) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.audit = audit;
        this.env = env;
        this.captcha = captcha;
    }

    public enum Source { SERVER, CONSOLE }

    public record SettingDto(String key, String group, String type, String label, int min, int max, String rule,
                             String serverValue, String consoleValue, boolean consoleValueValid, String effectiveValue, Source source,
                             String updatedBy, LocalDateTime updatedAt, String reason) { }

    public record Overview(boolean enabled, boolean captchaAvailable, List<SettingDto> settings) { }

    /** Body of a change: value as JSON (number, boolean or text) and a reason of 3 to 255 characters. */
    public record Change(Object value, String reason) { }

    @Transactional(readOnly = true)
    public Overview overview() {
        boolean enabled = settings.enabled();
        Map<String, Map<String, Object>> rows = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT s.setting_key, s.value, s.reason, s.updated_at, p.email AS updated_by "
                + "FROM platform_settings s LEFT JOIN platform_users p ON p.id = s.updated_by")) rows.put((String) r.get("setting_key"), r);
        List<SettingDto> out = new ArrayList<>();
        for (PlatformSetting s : PlatformSetting.values()) {
            Map<String, Object> row = rows.get(s.key);
            String server = serverValue(s);
            String console = row == null ? null : (String) row.get("value");
            boolean valid = console != null && s.normalise(console).isPresent();
            boolean fromConsole = enabled && valid;
            Object at = row == null ? null : row.get("updated_at");
            out.add(new SettingDto(s.key, s.group.name(), s.type.name(), s.label, s.min, s.max, s.rule(), server, console, valid,
                    fromConsole ? s.normalise(console).get() : server, fromConsole ? Source.CONSOLE : Source.SERVER,
                    row == null ? null : (String) row.get("updated_by"),
                    at instanceof java.sql.Timestamp ts ? ts.toLocalDateTime() : (at instanceof LocalDateTime l ? l : null),
                    row == null ? null : (String) row.get("reason")));
        }
        return new Overview(enabled, captcha.canCheck(), out);
    }

    @Transactional
    public void set(PlatformTokens.Principal me, String key, Change body) {
        PlatformSetting s = setting(key);
        if (body == null || body.value() == null) throw invalid("value", s.rule());
        String value = s.normalise(String.valueOf(body.value())).orElseThrow(() -> invalid("value", s.rule()));
        String reason = body.reason() == null ? "" : body.reason().trim();
        if (reason.length() < 3 || reason.length() > 255) throw invalid("reason", "Give a reason of 3 to 255 characters.");
        if (s == PlatformSetting.CAPTCHA_PASSWORD_RESET && value.equals("true") && !captcha.canCheck())
            throw new ApiException(ErrorCode.CONFLICT, "This server cannot check a captcha (no Turnstile secret, or the captcha is disabled), "
                    + "so the forgot-password form would stop working. Set TURNSTILE_SECRET on the server first.");
        String old = current(s);
        jdbc.update("INSERT INTO platform_settings (setting_key, value, updated_by, reason) VALUES (?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE value = VALUES(value), updated_by = VALUES(updated_by), reason = VALUES(reason), updated_at = CURRENT_TIMESTAMP(6)",
                s.key, value, me.id(), reason);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("oldValue", old);
        details.put("newValue", value);
        details.put("reason", reason);
        audit.record(null, me.id(), "PUT /platform/settings/{key}", "platform-setting", s.key, details);
        if (s == PlatformSetting.SIGNUP_MX_CHECK && value.equals("false"))
            log.warn("Platform setting signup.mx_check switched off by platform user {}: sign-ups without a mail server are accepted.", me.id());
        evictAfterCommit();
    }

    @Transactional
    public void clear(PlatformTokens.Principal me, String key) {
        PlatformSetting s = setting(key);
        String old = current(s);
        if (jdbc.update("DELETE FROM platform_settings WHERE setting_key = ?", s.key) > 0) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("oldValue", old);
            audit.record(null, me.id(), "DELETE /platform/settings/{key}", "platform-setting", s.key, details);
        }
        evictAfterCommit();
    }

    /** The stored console value, read from the table (not the 60 s cache) so the audit has the true old value. */
    private String current(PlatformSetting s) {
        List<String> v = jdbc.queryForList("SELECT value FROM platform_settings WHERE setting_key = ?", String.class, s.key);
        return v.isEmpty() ? null : v.get(0);
    }

    String serverValue(PlatformSetting s) {
        String raw = env.getProperty(s.property, s.propertyDefault);
        return s.normalise(raw).orElse(raw);
    }

    private static PlatformSetting setting(String key) {
        return PlatformSetting.byKey(key).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "Unknown setting: " + key));
    }

    private static ApiException invalid(String field, String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message, Map.of("fields", List.of(Map.of("field", field, "message", message))));
    }

    /** Evict now and again after the commit, so no reader can cache the old value for 60 s. */
    private void evictAfterCommit() {
        settings.evict();
        if (TransactionSynchronizationManager.isSynchronizationActive())
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { settings.evict(); }
            });
    }
}
