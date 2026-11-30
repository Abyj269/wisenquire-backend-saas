package com.leads.platform;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Module 21 P2 (Step 6.6): platform-realm access tokens. {@code aud=platform}, signed with their own key
 * ({@code PLATFORM_JWT_SECRET}), never accepted by the tenant chain (different key and audience) and the platform
 * chain never accepts a tenant token. No refresh token: a platform login lasts {@code app.platform.jwt.expiration-ms}.
 */
@Slf4j
@Component
public class PlatformTokens {

    public static final String AUDIENCE = "platform";

    /** Who a valid platform token names. */
    public record Principal(long id, String email, Set<PlatformRole> roles, long sessionVersion) { }

    private final SecretKey key;
    private final long ttlMs;

    public PlatformTokens(@Value("${app.platform.jwt.secret:}") String secret,
                          @Value("${app.security.jwt.secret}") String tenantSecret,
                          @Value("${app.platform.jwt.expiration-ms:1800000}") long ttlMs) {
        this.ttlMs = ttlMs;
        if (secret == null || secret.isBlank()) {
            this.key = null;
            log.warn("app.platform.jwt.secret (PLATFORM_JWT_SECRET) is not set: platform logins are refused until it is.");
            return;
        }
        if (secret.trim().equals(tenantSecret == null ? null : tenantSecret.trim())) {
            throw new IllegalStateException("PLATFORM_JWT_SECRET must differ from JWT_SECRET: the platform realm needs its own signing key.");
        }
        byte[] bytes = Decoders.BASE64.decode(secret.trim());
        if (bytes.length < 32) throw new IllegalStateException("PLATFORM_JWT_SECRET must be at least 32 bytes (Base64).");
        this.key = Keys.hmacShaKeyFor(bytes);
    }

    public boolean configured() { return key != null; }

    public long ttlMs() { return ttlMs; }

    public String issue(long id, String email, Set<PlatformRole> roles, long sessionVersion) {
        if (key == null) throw new IllegalStateException("Platform signing key not configured");
        Date now = new Date();
        return Jwts.builder()
                .subject("p:" + id)
                .audience().add(AUDIENCE).and()
                .claim("email", email)
                .claim("roles", roles.stream().sorted().map(Enum::name).toList())
                .claim("sessionVersion", sessionVersion)
                .issuedAt(now)
                .expiration(new Date(now.getTime() + ttlMs))
                .signWith(key, Jwts.SIG.HS256)
                .compact();
    }

    /** The principal of a valid platform token; empty for anything else (tenant tokens, expired, tampered). */
    public Optional<Principal> parse(String token) {
        if (key == null || token == null) return Optional.empty();
        try {
            Claims c = Jwts.parser().verifyWith(key).requireAudience(AUDIENCE).build().parseSignedClaims(token).getPayload();
            String sub = c.getSubject();
            if (sub == null || !sub.matches("p:\\d{1,19}")) return Optional.empty();
            Object raw = c.get("roles");
            Set<PlatformRole> roles = PlatformRole.parse(raw instanceof List<?> l ? String.join(",", l.stream().map(String::valueOf).toList()) : null);
            Number sv = c.get("sessionVersion", Number.class);
            return Optional.of(new Principal(Long.parseLong(sub.substring(2)), c.get("email", String.class), roles, sv == null ? -1 : sv.longValue()));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
