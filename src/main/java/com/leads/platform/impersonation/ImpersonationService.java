package com.leads.platform.impersonation;

import com.leads.config.JwtTokenProvider;
import com.leads.config.RequestTraceFilter;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.model.entity.User;
import com.leads.platform.PlatformRole;
import com.leads.platform.PlatformTokens;
import com.leads.repository.UserRepository;
import com.leads.tenant.security.OrgSecuritySettings;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Module 21 P2 (Step 6.6) item 2: support sessions. A platform user (SUPPORT or PLATFORM_ADMIN) gives a reason and
 * gets a tenant token for one user of the organization, for at most 60 minutes. Read-only unless a PLATFORM_ADMIN
 * asks otherwise. Refused when the organization has switched support access off. Starting and ending a session are
 * written to the org's {@code audit_log}; every request made with the token is too ({@link ImpersonationRequestFilter}).
 */
@Service
@RequiredArgsConstructor
public class ImpersonationService {

    static final int DEFAULT_MINUTES = 30;
    static final int MAX_MINUTES = 60;

    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final JwtTokenProvider tenantTokens;
    private final OrgSecuritySettings securitySettings;
    private final com.leads.service.TenantAccess access;

    public record StartRequest(String reason, String ticketRef, Long targetUserId, Integer minutes, Boolean readOnly) { }

    public record Started(long sessionId, String accessToken, long organizationId, long targetUserId, String targetEmail,
                          boolean readOnly, LocalDateTime expiresAt) { }

    public record SessionDto(long id, long organizationId, String organizationName, long targetUserId, String targetEmail,
                             long platformUserId, String platformUserEmail, String reason, String ticketRef, boolean readOnly,
                             LocalDateTime startedAt, LocalDateTime expiresAt, LocalDateTime endedAt, String endedReason, boolean active) { }

    private static ApiException validation(String m) { return new ApiException(ErrorCode.VALIDATION_FAILED, m); }

    @Transactional
    public Started start(PlatformTokens.Principal me, long organizationId, StartRequest req) {
        if (req == null) throw validation("A request body with a reason is required.");
        boolean admin = me.roles().contains(PlatformRole.PLATFORM_ADMIN);
        if (!admin && !me.roles().contains(PlatformRole.SUPPORT)) throw new ApiException(ErrorCode.FORBIDDEN, "Only support staff can open a support session.");
        boolean readOnly = req.readOnly() == null || req.readOnly();
        if (!readOnly && !admin) throw new ApiException(ErrorCode.FORBIDDEN, "Only a platform admin can open a session that makes changes.");
        String reason = req.reason() == null ? "" : req.reason().trim();
        if (reason.length() < 10 || reason.length() > 500) throw validation("Give a reason of 10 to 500 characters.");
        String ticket = req.ticketRef() == null || req.ticketRef().isBlank() ? null : req.ticketRef().trim();
        if (ticket != null && ticket.length() > 100) throw validation("The ticket reference can have at most 100 characters.");
        int minutes = req.minutes() == null ? DEFAULT_MINUTES : req.minutes();
        if (minutes < 1 || minutes > MAX_MINUTES) throw validation("A support session lasts 1 to " + MAX_MINUTES + " minutes.");

        if (jdbc.queryForList("SELECT id FROM organizations WHERE id = ? AND deleted_at IS NULL", organizationId).isEmpty())
            throw new ApiException(ErrorCode.NOT_FOUND, "Organization not found.");
        if (!securitySettings.forLogin(organizationId).supportAccessEnabled())
            throw new ApiException(ErrorCode.SUPPORT_ACCESS_DISABLED, "This organization has switched support access off.");

        long targetId;
        if (req.targetUserId() != null) {
            List<Long> found = jdbc.queryForList("SELECT id FROM users WHERE id = ? AND organization_id = ? AND is_active = b'1' AND is_super_admin = b'0'",
                    Long.class, req.targetUserId(), organizationId);
            if (found.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "User not found in this organization.");
            targetId = found.get(0);
        } else {
            List<Long> found = jdbc.queryForList("SELECT u.id FROM users u JOIN roles r ON r.id = u.role_id WHERE u.organization_id = ? "
                    + "AND u.is_active = b'1' AND u.is_super_admin = b'0' AND r.role_level = 'ORGANIZATION' ORDER BY u.id LIMIT 1", Long.class, organizationId);
            if (found.isEmpty()) throw new ApiException(ErrorCode.CONFLICT, "This organization has no active organization admin; choose a user.");
            targetId = found.get(0);
        }
        User target = users.findForAuthenticationById(targetId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "User not found in this organization."));

        GeneratedKeyHolder key = new GeneratedKeyHolder();
        final long target0 = targetId;
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("INSERT INTO impersonation_sessions (platform_user_id, organization_id, target_user_id, reason, "
                    + "ticket_ref, read_only, expires_at) VALUES (?, ?, ?, ?, ?, ?, NOW(6) + INTERVAL " + minutes + " MINUTE)", Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, me.id());
            ps.setLong(2, organizationId);
            ps.setLong(3, target0);
            ps.setString(4, reason);
            ps.setString(5, ticket);
            ps.setBoolean(6, readOnly);
            return ps;
        }, key);
        long sessionId = key.getKey().longValue();
        LocalDateTime expiresAt = jdbc.queryForObject("SELECT expires_at FROM impersonation_sessions WHERE id = ?", LocalDateTime.class, sessionId);
        audit(organizationId, targetId, me.id(), "POST /platform/tenants/{orgId}/impersonate", sessionId,
                "{\"reason\":" + jsonString(reason) + ",\"readOnly\":" + readOnly + ",\"minutes\":" + minutes + "}");
        String token = tenantTokens.generateImpersonationToken(target, sessionId, me.id(), readOnly, minutes * 60_000L);
        return new Started(sessionId, token, organizationId, targetId, target.getEmail(), readOnly, expiresAt);
    }

    /** SUPPORT ends their own sessions; PLATFORM_ADMIN any. The token stops working at the next request. */
    @Transactional
    public void end(PlatformTokens.Principal me, long sessionId) {
        boolean admin = me.roles().contains(PlatformRole.PLATFORM_ADMIN);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT organization_id, target_user_id, platform_user_id FROM impersonation_sessions WHERE id = ?", sessionId);
        if (rows.isEmpty() || (!admin && ((Number) rows.get(0).get("platform_user_id")).longValue() != me.id()))
            throw new ApiException(ErrorCode.NOT_FOUND, "Support session not found.");
        int n = jdbc.update("UPDATE impersonation_sessions SET ended_at = NOW(6), ended_reason = 'ENDED' WHERE id = ? AND ended_at IS NULL", sessionId);
        if (n == 1) {
            Map<String, Object> r = rows.get(0);
            audit(((Number) r.get("organization_id")).longValue(), ((Number) r.get("target_user_id")).longValue(), me.id(),
                    "POST /platform/impersonation/{id}/end", sessionId, null);
        }
    }

    /** Newest first, at most 100. SUPPORT sees their own sessions, PLATFORM_ADMIN everyone's. */
    @Transactional(readOnly = true)
    public List<SessionDto> list(PlatformTokens.Principal me, Long organizationId) {
        boolean admin = me.roles().contains(PlatformRole.PLATFORM_ADMIN);
        StringBuilder sql = new StringBuilder(SELECT + " WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (!admin) { sql.append(" AND s.platform_user_id = ?"); args.add(me.id()); }
        if (organizationId != null) { sql.append(" AND s.organization_id = ?"); args.add(organizationId); }
        sql.append(" ORDER BY s.id DESC LIMIT 100");
        return jdbc.query(sql.toString(), (rs, i) -> map(rs), args.toArray());
    }

    /** For the tenant's own view (module 21: visible to the tenant admin). Org admin of that org only. */
    @Transactional(readOnly = true)
    public List<SessionDto> forOrganization(long organizationId) {
        access.organizationAdmin(organizationId);
        return jdbc.query(SELECT + " WHERE s.organization_id = ? ORDER BY s.id DESC LIMIT 200", (rs, i) -> map(rs), organizationId);
    }

    private static final String SELECT = "SELECT s.id, s.organization_id, o.name AS org_name, s.target_user_id, u.email AS target_email, "
            + "s.platform_user_id, p.email AS platform_email, s.reason, s.ticket_ref, s.read_only, s.started_at, s.expires_at, s.ended_at, "
            + "s.ended_reason, (s.ended_at IS NULL AND s.expires_at > NOW(6)) AS active "
            + "FROM impersonation_sessions s JOIN organizations o ON o.id = s.organization_id JOIN users u ON u.id = s.target_user_id "
            + "JOIN platform_users p ON p.id = s.platform_user_id";

    private static SessionDto map(java.sql.ResultSet rs) throws java.sql.SQLException {
        java.sql.Timestamp ended = rs.getTimestamp("ended_at");
        return new SessionDto(rs.getLong("id"), rs.getLong("organization_id"), rs.getString("org_name"), rs.getLong("target_user_id"),
                rs.getString("target_email"), rs.getLong("platform_user_id"), rs.getString("platform_email"), rs.getString("reason"),
                rs.getString("ticket_ref"), rs.getBoolean("read_only"), rs.getTimestamp("started_at").toLocalDateTime(),
                rs.getTimestamp("expires_at").toLocalDateTime(), ended == null ? null : ended.toLocalDateTime(), rs.getString("ended_reason"),
                rs.getBoolean("active"));
    }

    private void audit(long org, long actor, long platformUser, String action, long sessionId, String after) {
        jdbc.update("INSERT INTO audit_log (organization_id, actor_user_id, impersonated_by, action, entity_type, entity_id, after_json, outcome, http_status, trace_id)"
                        + " VALUES (?,?,?,?,?,?,?,'SUCCESS',200,?)",
                org, actor, platformUser, action, "support-session", String.valueOf(sessionId), after, MDC.get(RequestTraceFilter.MDC_TRACE_ID));
    }

    static String jsonString(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> { if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c); }
            }
        }
        return b.append('"').toString();
    }
}
