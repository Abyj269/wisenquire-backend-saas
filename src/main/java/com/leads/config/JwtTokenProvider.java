package com.leads.config;

import com.leads.model.entity.User;
import io.jsonwebtoken.*;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

@Component
@Slf4j
public class JwtTokenProvider {

    @Value("${app.security.jwt.secret}")
    private String jwtSecret;

    @Value("${app.security.jwt.expiration-ms}")
    private long jwtExpirationMs;

    private SecretKey getSigningKey() {
        byte[] keyBytes = Decoders.BASE64.decode(jwtSecret);
        return Keys.hmacShaKeyFor(keyBytes);
    }

    /** As before: email subject, the configured expiry (24 h). */
    public String generateToken(User user) {
        return generateToken(user, false, jwtExpirationMs);
    }

    /** Module 02 P2: {@code subjectIsUserId} = flag auth.subject_user_id; {@code ttlMs} = 15 min with auth.refresh_tokens. */
    public String generateToken(User user, boolean subjectIsUserId, long ttlMs) {
        return generateToken(user, subjectIsUserId, ttlMs, Map.of());
    }

    /**
     * Module 21 P2 (Step 6.6): a tenant token for a support (impersonation) session. User-id subject, valid at most
     * until the session ends; no refresh token is ever issued for it. The filter checks the session row on every request.
     */
    public String generateImpersonationToken(User user, long sessionId, long platformUserId, boolean readOnly, long ttlMs) {
        return generateToken(user, true, ttlMs, Map.of(CLAIM_SESSION, sessionId, CLAIM_IMPERSONATED_BY, platformUserId, CLAIM_READ_ONLY, readOnly));
    }

    public static final String CLAIM_SESSION = "impersonationSessionId";
    public static final String CLAIM_IMPERSONATED_BY = "impersonatedBy";
    public static final String CLAIM_READ_ONLY = "impersonationReadOnly";

    /** The support-session claims of an already-validated token; empty for an ordinary login. */
    public java.util.Optional<TenantContext.Impersonation> getImpersonation(String token) {
        Claims claims = Jwts.parser().verifyWith(getSigningKey()).build().parseSignedClaims(token).getPayload();
        Number session = claims.get(CLAIM_SESSION, Number.class);
        if (session == null) return java.util.Optional.empty();
        Number by = claims.get(CLAIM_IMPERSONATED_BY, Number.class);
        Boolean ro = claims.get(CLAIM_READ_ONLY, Boolean.class);
        return java.util.Optional.of(new TenantContext.Impersonation(session.longValue(), by == null ? -1 : by.longValue(), ro == null || ro));
    }

    /** Module 21: true when the token is meant for the platform realm (never accepted here). */
    public boolean isPlatformAudience(String token) {
        Claims claims = Jwts.parser().verifyWith(getSigningKey()).build().parseSignedClaims(token).getPayload();
        var aud = claims.getAudience();
        return aud != null && aud.contains("platform");
    }

    private String generateToken(User user, boolean subjectIsUserId, long ttlMs, Map<String, Object> extra) {
        Map<String, Object> claims = new HashMap<>(extra);
        claims.put("userId", user.getId());
        claims.put("sessionVersion", user.getSessionVersion());
        claims.put("email", user.getEmail());
        claims.put("roleName", user.getRole().getRoleName());
        claims.put("roleLevel", user.getRole().getRoleLevel().name());
        // D14: lets the frontend default to "My ..." views and hide assign controls (display only;
        // the server always re-reads the role).
        claims.put("dataScope", (user.getRole().getDataScope() == null ? com.leads.model.enums.DataScope.LEVEL : user.getRole().getDataScope()).name());
        claims.put("isSuperAdmin", user.getIsSuperAdmin());
        if (user.getOrganization() != null) {
            claims.put("organizationId", user.getOrganization().getId());
        }

        Date now = new Date();
        Date expiryDate = new Date(now.getTime() + ttlMs);

        return Jwts.builder()
                .claims(claims)
                .subject(subjectIsUserId ? String.valueOf(user.getId()) : user.getEmail())
                .issuedAt(now)
                .expiration(expiryDate)
                .signWith(getSigningKey(), Jwts.SIG.HS256)
                .compact();
    }

    public String getEmailFromToken(String token) {
        Claims claims = Jwts.parser()
                .verifyWith(getSigningKey())
                .build()
                .parseSignedClaims(token)
                .getPayload();
        return claims.getSubject();
    }

    /** Who a validated token names: a user id (new form) or an email (old form, accepted for at least one token TTL). */
    public record Subject(Long userId, String email) { }

    /** Module 02 P2 (D2): a numeric subject is a user id, anything else is an email (an email always contains '@'). */
    public Subject getSubject(String token) {
        Claims claims = Jwts.parser().verifyWith(getSigningKey()).build().parseSignedClaims(token).getPayload();
        String subject = claims.getSubject();
        if (subject != null && subject.matches("\\d{1,19}")) return new Subject(Long.valueOf(subject), claims.get("email", String.class));
        return new Subject(null, subject);
    }

    public long accessExpirationMs() { return jwtExpirationMs; }

    public long getSessionVersion(String token) {
        Number value = Jwts.parser().verifyWith(getSigningKey()).build().parseSignedClaims(token).getPayload().get("sessionVersion", Number.class);
        return value == null ? -1 : value.longValue();
    }

    /** The tenant claims of an already-validated token, for {@link TenantContext} (logging only; never for authorisation). */
    public TenantContext.Data getContextClaims(String token) {
        Claims claims = Jwts.parser().verifyWith(getSigningKey()).build().parseSignedClaims(token).getPayload();
        Number userId = claims.get("userId", Number.class);
        Number organizationId = claims.get("organizationId", Number.class);
        return new TenantContext.Data(
                userId == null ? null : userId.longValue(),
                organizationId == null ? null : organizationId.longValue(),
                claims.get("roleLevel", String.class));
    }

    public boolean validateToken(String authToken) {
        try {
            Jwts.parser().verifyWith(getSigningKey()).build().parseSignedClaims(authToken);
            return true;
        } catch (JwtException | IllegalArgumentException ex) {
            log.error("Invalid JWT token: {}", ex.getMessage());
        }
        return false;
    }
}
