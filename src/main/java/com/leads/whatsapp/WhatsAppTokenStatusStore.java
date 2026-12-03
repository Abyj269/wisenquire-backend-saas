package com.leads.whatsapp;

import com.leads.exception.WhatsAppApiException;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.mail.EmailOutbox;
import com.leads.mail.MailTemplate;
import com.leads.model.entity.WhatsAppConfiguration;
import com.leads.service.CompanyClock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Module 11 P3: the only writer of {@code whatsapp_configurations.token_*}. Short JDBC statements (auto-commit when
 * no transaction is open; never an external call). An EXPIRED or REVOKED status emails the org's WhatsApp admins at
 * most once per company day (the company's own timezone, D15). Everything here is gated by {@code wa.token_health}.
 */
@Component
@Slf4j
public class WhatsAppTokenStatusStore {

    private static final int MAX_RECIPIENTS = 20;

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final EmailOutbox outbox;
    private final CompanyClock companyClock;
    private final Clock clock;
    private final String publicUrl;

    public WhatsAppTokenStatusStore(JdbcTemplate jdbc, FeatureFlags flags, EmailOutbox outbox, CompanyClock companyClock, Clock clock,
                                    @Value("${app.public-url:http://localhost:4200}") String publicUrl) {
        this.jdbc = jdbc;
        this.flags = flags;
        this.outbox = outbox;
        this.companyClock = companyClock;
        this.clock = clock;
        this.publicUrl = publicUrl;
    }

    /** True when token health is on for the config's organization. */
    public boolean enabledFor(long configId) {
        Long org = organizationOf(configId);
        return org != null && flags.isOn(FeatureFlag.WA_TOKEN_HEALTH, org);
    }

    /**
     * Called by the Graph client on every Meta error for a known config (sends, broadcasts, templates, ...): an
     * expired or revoked token updates the status at once. Never throws: the caller is reporting its own failure.
     */
    public void onMetaError(WhatsAppConfiguration config, WhatsAppApiException ex) {
        try {
            if (config == null || config.getId() == null) return;
            MetaErrors.TokenStatus status = MetaErrors.tokenStatusFor(ex.getMetaCode());
            if (status == null || !enabledFor(config.getId())) return;
            record(config.getId(), status, ex.getMetaCode(), null);
        } catch (RuntimeException e) {
            log.warn("Could not record the WhatsApp token status for config {}: {}", config == null ? null : config.getId(), e.getClass().getSimpleName());
        }
    }

    /** Stores a checked status; EXPIRED and REVOKED alert the admins (once per company day). */
    public void record(long configId, MetaErrors.TokenStatus status, Integer metaCode, LocalDateTime expiresAt) {
        jdbc.update("UPDATE whatsapp_configurations SET token_status = ?, token_checked_at = ?, token_meta_code = ?, token_expires_at = ? WHERE id = ?",
                status.name(), companyClock.serverNow(), metaCode, expiresAt, configId);
        if (status == MetaErrors.TokenStatus.EXPIRED || status == MetaErrors.TokenStatus.REVOKED) alertOnce(configId, status, metaCode);
    }

    /** After a save with new credentials: the old status no longer applies. */
    public void reset(long configId, MetaErrors.TokenStatus status) {
        jdbc.update("UPDATE whatsapp_configurations SET token_status = ?, token_checked_at = ?, token_meta_code = NULL, token_expires_at = NULL WHERE id = ?",
                status.name(), status == MetaErrors.TokenStatus.UNKNOWN ? null : companyClock.serverNow(), configId);
    }

    /** A successful call with the stored token: a failed or unknown status no longer applies (EXPIRING stays). */
    public void markWorking(long configId) {
        jdbc.update("UPDATE whatsapp_configurations SET token_status = 'OK', token_checked_at = ?, token_meta_code = NULL "
                + "WHERE id = ? AND token_status IN ('EXPIRED', 'REVOKED', 'UNKNOWN')", companyClock.serverNow(), configId);
    }

    private void alertOnce(long configId, MetaErrors.TokenStatus status, Integer metaCode) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT w.display_phone_number, w.phone_number_id, b.name AS branch_name, c.timezone, "
                + "o.id AS org_id, o.name AS org_name FROM whatsapp_configurations w JOIN branches b ON b.id = w.branch_id "
                + "JOIN companies c ON c.id = w.company_id JOIN organizations o ON o.id = c.organization_id WHERE w.id = ?", configId);
        if (rows.isEmpty()) return;
        Map<String, Object> r = rows.get(0);
        ZoneId zone = companyClock.zone((String) r.get("timezone"));
        LocalDateTime dayStartServer = LocalDate.now(clock.withZone(zone)).atStartOfDay(zone)
                .withZoneSameInstant(CompanyClock.SERVER_ZONE).toLocalDateTime();
        // Java's server clock on both sides (never MySQL NOW(): with the old database clock setting it is UTC, 4 h behind).
        int claimed = jdbc.update("UPDATE whatsapp_configurations SET token_alerted_at = ? WHERE id = ? AND (token_alerted_at IS NULL OR token_alerted_at < ?)",
                companyClock.serverNow(), configId, dayStartServer);
        if (claimed == 0) return; // already alerted today (company day)

        long org = ((Number) r.get("org_id")).longValue();
        String number = r.get("display_phone_number") != null ? (String) r.get("display_phone_number") : (String) r.get("phone_number_id");
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("organizationName", r.get("org_name"));
        vars.put("phoneNumber", number);
        vars.put("branchName", r.get("branch_name"));
        vars.put("problem", MetaErrors.describe(metaCode != null ? metaCode : status == MetaErrors.TokenStatus.EXPIRED ? MetaErrors.TOKEN_EXPIRED
                : MetaErrors.PERMISSION_DENIED, null));
        vars.put("link", publicUrl.replaceAll("/+$", "") + "/whatsapp-setup");
        for (String email : adminRecipients(org)) outbox.enqueue(email, MailTemplate.WHATSAPP_TOKEN_PROBLEM, vars);
    }

    /** The org owner and active org- or company-level users who may edit the WhatsApp setup (also the module 23 cost alert). */
    public List<String> adminRecipients(long org) {
        return jdbc.queryForList("SELECT DISTINCT email FROM ("
                + " SELECT u.email FROM users u JOIN roles r ON r.id = u.role_id JOIN role_permissions rp ON rp.role_id = r.id"
                + "  WHERE u.organization_id = ? AND u.is_active = 1 AND rp.module_name = 'COMPANY_BRANCH_SETTINGS' AND rp.can_edit = 1"
                + "  AND r.role_level IN ('ORGANIZATION', 'COMPANY')"
                + " UNION SELECT u.email FROM organizations o JOIN users u ON u.id = o.owner_user_id WHERE o.id = ? AND u.is_active = 1"
                + ") x WHERE email IS NOT NULL AND email <> '' ORDER BY email LIMIT " + MAX_RECIPIENTS, String.class, org, org);
    }

    private Long organizationOf(long configId) {
        List<Long> r = jdbc.queryForList("SELECT c.organization_id FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id WHERE w.id = ?",
                Long.class, configId);
        return r.isEmpty() ? null : r.get(0);
    }
}
