package com.leads.platform;

import com.leads.exception.ErrorBodies;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * Module 21 P2 (Step 6.6): authentication for {@code /platform/**} only (added to the platform chain; deliberately
 * not a Spring bean, so it is never registered as a servlet filter for tenant paths).
 * <ul>
 *   <li>Flag {@code platform.realm} OFF: every platform path answers 404 FEATURE_DISABLED (as before the realm).</li>
 *   <li>A platform token (own key, aud=platform) of an active platform user with the current session version
 *       authenticates with authorities {@code PLATFORM_ADMIN / PLATFORM_SUPPORT / PLATFORM_FINANCE}. Anything else,
 *       including a tenant token, leaves the request anonymous (401 on protected paths).</li>
 * </ul>
 */
public class PlatformAuthFilter extends OncePerRequestFilter {

    public static final String MDC_PLATFORM_USER = "platformUserId";

    private final PlatformTokens tokens;
    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;

    public PlatformAuthFilter(PlatformTokens tokens, JdbcTemplate jdbc, FeatureFlags flags) {
        this.tokens = tokens;
        this.jdbc = jdbc;
        this.flags = flags;
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request, @NonNull HttpServletResponse response,
                                    @NonNull FilterChain chain) throws ServletException, IOException {
        if (!flags.isOn(FeatureFlag.PLATFORM_REALM, null)) {
            response.setStatus(ErrorCode.FEATURE_DISABLED.status.value());
            response.setContentType("application/json");
            response.setCharacterEncoding(StandardCharsets.UTF_8.name());
            response.getWriter().write(ErrorBodies.json(ErrorCode.FEATURE_DISABLED, "Not available."));
            return;
        }
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            tokens.parse(header.substring(7)).ifPresent(p -> {
                List<Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT roles, is_active, session_version FROM platform_users WHERE id = ?", p.id());
                if (rows.isEmpty()) return;
                Map<String, Object> row = rows.get(0);
                boolean active = Boolean.TRUE.equals(row.get("is_active")) || Integer.valueOf(1).equals(row.get("is_active"));
                if (!active || ((Number) row.get("session_version")).longValue() != p.sessionVersion()) return;
                // Roles are re-read from the row: a role removed since login stops working at once.
                var roles = PlatformRole.parse((String) row.get("roles"));
                var current = new PlatformTokens.Principal(p.id(), p.email(), roles, p.sessionVersion());
                var auth = new UsernamePasswordAuthenticationToken(current, null,
                        roles.stream().map(r -> new SimpleGrantedAuthority(r.authority())).toList());
                SecurityContextHolder.getContext().setAuthentication(auth);
                MDC.put(MDC_PLATFORM_USER, String.valueOf(p.id()));
            });
        }
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_PLATFORM_USER);
        }
    }
}
