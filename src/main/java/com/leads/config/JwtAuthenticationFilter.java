package com.leads.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Component
@RequiredArgsConstructor
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtTokenProvider tokenProvider;
    private final CustomUserDetailsService customUserDetailsService;
    private final com.leads.repository.UserRepository users;
    private final com.leads.platform.impersonation.ImpersonationGuard impersonation;
    private final com.leads.flags.FeatureFlags flags;

    /** Module 24 (D4): the slug the frontend was opened for; checked against the token's org, never used to authorise. */
    public static final String TENANT_SLUG_HEADER = "X-Tenant-Slug";

    /** Request attribute: the token's session version is stale (D12 SESSION_REVOKED in the 401 body). */
    public static final String SESSION_REVOKED_ATTRIBUTE = "auth.sessionRevoked";

    @org.springframework.beans.factory.annotation.Value("${app.tenant.actor-memo.enabled:true}")
    private boolean memoEnabled = true;

    /** Module 21: /platform/** has its own chain and token; the tenant filter never looks at it. */
    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return path.startsWith("/platform/") || path.startsWith("/api/v1/platform/") || path.equals("/platform") || path.equals("/api/v1/platform");
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {
        try {
            String jwt = getJwtFromRequest(request);

            if (StringUtils.hasText(jwt) && tokenProvider.validateToken(jwt) && !tokenProvider.isPlatformAudience(jwt)) {
                // Module 02 P2 (D2): a user-id subject or an email subject; the principal's name stays the
                // email, so TenantAccess.actor(), the actor memo and the per-user STOMP queue are unchanged.
                var subject = tokenProvider.getSubject(jwt);

                // One identity query per request (01 Part B item 1): the same user builds the
                // principal and is memoised for TenantAccess.actor().
                var user = (subject.userId() != null ? users.findForAuthenticationById(subject.userId())
                        : users.findForAuthenticationByEmail(subject.email())).orElseThrow();
                String email = user.getEmail();
                UserDetails userDetails = customUserDetailsService.toUserDetails(user);
                boolean sessionCurrent = tokenProvider.getSessionVersion(jwt) == user.getSessionVersion();
                // Module 21: a support-session token is valid only while its session is open (checked on the row).
                var claimed = tokenProvider.getImpersonation(jwt);
                java.util.Optional<TenantContext.Impersonation> support = java.util.Optional.empty();
                if (claimed.isPresent()) {
                    support = impersonation.check(claimed.get(), user.getId(), user.getOrganization() == null ? null : user.getOrganization().getId());
                    if (support.isEmpty()) sessionCurrent = false;
                }
                if (!sessionCurrent) request.setAttribute(SESSION_REVOKED_ATTRIBUTE, Boolean.TRUE);
                if (userDetails.isEnabled() && sessionCurrent) {
                    if (memoEnabled) com.leads.service.ActorMemo.put(email, user);
                UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                        userDetails,
                        null,
                        userDetails.getAuthorities()
                );
                authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

                SecurityContextHolder.getContext().setAuthentication(authentication);
                // Logging/tenant context only; cleared by RequestTraceFilter at request end.
                TenantContext.set(tokenProvider.getContextClaims(jwt));
                support.ifPresent(TenantContext::setImpersonation);
                // Module 24 (Step 8.2, D4): with branding.runtime on for the org, a slug header that is not this org's
                // slug is refused (a page opened for tenant B must not act as tenant A). No header = no check.
                String claimedSlug = request.getHeader(TENANT_SLUG_HEADER);
                var org = user.getOrganization();
                if (StringUtils.hasText(claimedSlug) && org != null && flags.isOn(com.leads.flags.FeatureFlag.BRANDING_RUNTIME, org.getId())
                        && !claimedSlug.trim().equalsIgnoreCase(org.getSlug())) {
                    SecurityContextHolder.clearContext();
                    TenantContext.clear();
                    response.setStatus(com.leads.exception.ErrorCode.FORBIDDEN.status.value());
                    response.setContentType("application/json");
                    response.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
                    response.getWriter().write(com.leads.exception.ErrorBodies.json(com.leads.exception.ErrorCode.FORBIDDEN,
                            "This page was opened for another organization. Sign in on your organization's address."));
                    return;
                }
                // Module 20 (owner 2026-12-07): once the trial has ended, nothing but sign-in, Plan & Billing and the
                // data export (402 TENANT_TRIAL_EXPIRED; the app shows the trial-ended page). Support sessions and the
                // super admin are not stopped. Only TRIAL organizations are affected: existing clients are ACTIVE.
                String path = request.getRequestURI().substring(request.getContextPath().length());
                if (support.isEmpty() && !Boolean.TRUE.equals(user.getIsSuperAdmin())
                        && com.leads.signup.TrialStatus.ended(org, java.time.LocalDateTime.now())
                        && !com.leads.signup.TrialStatus.allowedAfterEnd(path)) {
                    response.setStatus(com.leads.exception.ErrorCode.TENANT_TRIAL_EXPIRED.status.value());
                    response.setContentType("application/json");
                    response.setCharacterEncoding(java.nio.charset.StandardCharsets.UTF_8.name());
                    response.getWriter().write(com.leads.exception.ErrorBodies.json(com.leads.exception.ErrorCode.TENANT_TRIAL_EXPIRED,
                            "Your trial has ended. Choose a plan to continue."));
                    return;
                }
                }
            }
        } catch (Exception ex) {
            SecurityContextHolder.clearContext();
            logger.debug("Bearer authentication rejected");
        }

        filterChain.doFilter(request, response);
    }

    private String getJwtFromRequest(HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");
        if (StringUtils.hasText(bearerToken) && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }
        return null;
    }
}
