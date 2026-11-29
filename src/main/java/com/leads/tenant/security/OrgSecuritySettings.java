package com.leads.tenant.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.service.TenantAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Module 03 P2 (Step 6.4) item 2: per-organization login security, stored as JSON in
 * {@code organizations.security_settings} (V69). A missing value means today's behaviour.
 * <ul>
 *   <li>{@code branchIpRestriction} (default true): branches' trusted-IP lists apply, as today. False: the org's
 *       users are never blocked or challenged because of their IP.</li>
 *   <li>{@code otpForAllUsers} (default false): only users marked "trusted" get the email code, as today. True:
 *       every user of the org gets the code (unless they sign in from a trusted IP).</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class OrgSecuritySettings {

    public record Settings(boolean branchIpRestriction, boolean otpForAllUsers) {
        public static final Settings DEFAULTS = new Settings(true, false);
    }

    /** PUT body: a missing field keeps its current value. */
    public record SettingsUpdate(Boolean branchIpRestriction, Boolean otpForAllUsers) { }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final TenantAccess access;

    /** For the login path (no caller yet): the settings of an organization, defaults when none or unreadable. */
    public Settings forLogin(Long organizationId) {
        if (organizationId == null) return Settings.DEFAULTS;
        List<String> raw = jdbc.queryForList("SELECT security_settings FROM organizations WHERE id = ?", String.class, organizationId);
        return parse(raw.isEmpty() ? null : raw.get(0));
    }

    @Transactional(readOnly = true)
    public Settings get(Long organizationId) {
        access.organizationAdmin(organizationId);
        return forLogin(organizationId);
    }

    @Transactional
    public Settings update(Long organizationId, SettingsUpdate update) {
        access.organizationAdmin(organizationId);
        if (update == null) throw new ApiException(ErrorCode.VALIDATION_FAILED, "A request body is required.");
        Settings current = forLogin(organizationId);
        Settings next = new Settings(
                update.branchIpRestriction() != null ? update.branchIpRestriction() : current.branchIpRestriction(),
                update.otpForAllUsers() != null ? update.otpForAllUsers() : current.otpForAllUsers());
        try {
            jdbc.update("UPDATE organizations SET security_settings = ? WHERE id = ?", json.writeValueAsString(next), organizationId);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        return next;
    }

    Settings parse(String raw) {
        if (raw == null || raw.isBlank()) return Settings.DEFAULTS;
        try {
            JsonNode n = json.readTree(raw);
            return new Settings(n.path("branchIpRestriction").asBoolean(true), n.path("otpForAllUsers").asBoolean(false));
        } catch (Exception e) {
            return Settings.DEFAULTS;
        }
    }
}
