package com.leads.platform;

import com.leads.exception.ErrorBodies;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlags;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Module 21 P2 (Step 6.6): the second security chain, for {@code /platform/**} only (checked before the tenant
 * chain). Platform tokens only: a tenant token here is anonymous (401), and the tenant chain never accepts a
 * platform token. Paths are listed with and without {@code /api/v1}, as in {@code SecurityConfig}.
 */
@Configuration
public class PlatformSecurityConfig {

    static final String[] PATHS = {"/platform/**", "/api/v1/platform/**"};
    static final String[] PUBLIC = {"/platform/auth/login", "/api/v1/platform/auth/login", "/platform/auth/mfa", "/api/v1/platform/auth/mfa"};

    @Bean
    @Order(1)
    public SecurityFilterChain platformFilterChain(HttpSecurity http, PlatformTokens tokens, JdbcTemplate jdbc, FeatureFlags flags) throws Exception {
        http
                .securityMatcher(PATHS)
                .csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> {})
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((req, res, e) -> write(res, ErrorCode.UNAUTHENTICATED, "Please sign in to the platform console."))
                        .accessDeniedHandler((req, res, e) -> write(res, ErrorCode.FORBIDDEN, "You don't have permission to do this.")))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(PUBLIC).permitAll()
                        .anyRequest().hasAnyAuthority(PlatformRole.PLATFORM_ADMIN.authority(), PlatformRole.SUPPORT.authority(), PlatformRole.FINANCE.authority()))
                .addFilterBefore(new PlatformAuthFilter(tokens, jdbc, flags), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }

    private static void write(HttpServletResponse response, ErrorCode code, String message) throws IOException {
        response.setStatus(code.status.value());
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(ErrorBodies.json(code, message));
    }
}
