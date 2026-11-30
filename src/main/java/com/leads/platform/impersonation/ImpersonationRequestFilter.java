package com.leads.platform.impersonation;

import com.leads.config.ClientIpResolver;
import com.leads.config.RequestTraceFilter;
import com.leads.config.TenantContext;
import com.leads.exception.ErrorBodies;
import com.leads.exception.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.NonNull;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Module 21 P2 (Step 6.6): runs in the tenant chain after the JWT filter, only for requests made in a support
 * (impersonation) session.
 * <ul>
 *   <li>Read-only session: POST/PUT/PATCH/DELETE get 403 IMPERSONATION_READ_ONLY.</li>
 *   <li>Never in a support session (even one that may make changes): account actions under {@code /auth/**} and the
 *       organization's security settings (including support access itself).</li>
 *   <li>Every request, reads included, writes one {@code audit_log} row: actor = the impersonated user,
 *       {@code impersonated_by} = the platform user, entity {@code support-session} / the session id.</li>
 * </ul>
 * Deliberately not a Spring bean (it must not be registered as a servlet filter of its own).
 */
@Slf4j
public class ImpersonationRequestFilter extends OncePerRequestFilter {

    private static final Set<String> SAFE = Set.of("GET", "HEAD", "OPTIONS");

    private final JdbcTemplate jdbc;
    private final ClientIpResolver clientIp;

    public ImpersonationRequestFilter(JdbcTemplate jdbc, ClientIpResolver clientIp) {
        this.jdbc = jdbc;
        this.clientIp = clientIp;
    }

    static String path(HttpServletRequest request) {
        String p = request.getRequestURI().substring(request.getContextPath().length());
        return p.startsWith("/api/v1/") ? p.substring(7) : p;
    }

    /** Paths a support session may never change. */
    static boolean neverInSupportSession(String method, String path) {
        if (SAFE.contains(method)) return false;
        return path.startsWith("/auth/") || path.matches("/tenant/organizations/[^/]+/security-settings/?");
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
                                    @NonNull FilterChain chain) throws ServletException, IOException {
        var session = TenantContext.impersonation();
        if (session.isEmpty()) { chain.doFilter(request, response); return; }
        TenantContext.Impersonation s = session.get();
        String method = request.getMethod();
        String path = path(request);
        if ((s.readOnly() && !SAFE.contains(method)) || neverInSupportSession(method, path)) {
            response.setStatus(ErrorCode.IMPERSONATION_READ_ONLY.status.value());
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(ErrorBodies.json(ErrorCode.IMPERSONATION_READ_ONLY, s.readOnly()
                    ? "This support session is read-only." : "This action is not available in a support session."));
            audit(request, s, method + " " + path, 403);
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            audit(request, s, method + " " + (pattern != null ? pattern : path), response.getStatus());
        }
    }

    private void audit(HttpServletRequest request, TenantContext.Impersonation s, String action, int status) {
        try {
            var ctx = TenantContext.get();
            String outcome = status < 400 ? "SUCCESS" : Set.of(401, 402, 403, 404, 423).contains(status) ? "DENIED" : "FAILED";
            String ip = clientIp == null ? request.getRemoteAddr() : clientIp.resolve(request);
            jdbc.update("INSERT INTO audit_log (organization_id, actor_user_id, impersonated_by, action, entity_type, entity_id, outcome, http_status, ip, trace_id)"
                            + " VALUES (?,?,?,?,?,?,?,?,?,?)",
                    ctx.map(TenantContext.Data::organizationId).orElse(null), ctx.map(TenantContext.Data::userId).orElse(null),
                    s.platformUserId(), action.length() > 200 ? action.substring(0, 200) : action, "support-session",
                    String.valueOf(s.sessionId()), outcome, status, ip != null && ip.length() > 64 ? ip.substring(0, 64) : ip,
                    MDC.get(RequestTraceFilter.MDC_TRACE_ID));
        } catch (RuntimeException e) {
            log.error("Could not write the support-session audit record for {}", action, e);
        }
    }
}
