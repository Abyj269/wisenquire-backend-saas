package com.leads.platform;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.service.RequestRateLimiter;
import com.leads.util.AdCredentialEncryptor;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Module 21 P2 (Step 6.6): platform login in two steps.
 * <ol>
 *   <li>{@code login(email, password)} checks the password and returns a challenge (5 minutes, 5 attempts). A user
 *       without MFA gets a new TOTP secret to add to an authenticator app.</li>
 *   <li>{@code mfa(challenge, code | recoveryCode)} returns the platform token. At the first login the code confirms
 *       the new secret and 10 single-use recovery codes are returned, once.</li>
 * </ol>
 * Wrong email or password, unknown user, inactive user: the same 401. No external call is made.
 */
@Service
@RequiredArgsConstructor
public class PlatformAuthService {

    static final int RECOVERY_CODES = 10;
    static final int CHALLENGE_MINUTES = 5;
    static final int MAX_ATTEMPTS = 5;
    static final String ISSUER = "WiseNquire Platform";
    private static final String SECRET_PREFIX = "totp:v1:";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String RECOVERY_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final PlatformTokens tokens;
    private final RequestRateLimiter rateLimiter;
    private final PlatformTransactionManager txm;
    private final Clock clock;
    private final AdCredentialEncryptor cipher = new AdCredentialEncryptor();

    /**
     * Owner decision 2026-11-30: no MFA at the platform login for now (default false). False: step 1 checks the
     * password and returns the platform token at once. True: step 2 (TOTP or a recovery code) is needed, as built in
     * Step 6.6. Switch it on with PLATFORM_MFA_REQUIRED=true before the realm goes live in production.
     */
    @org.springframework.beans.factory.annotation.Value("${app.platform.mfa.required:false}")
    private volatile boolean mfaRequired;

    public boolean mfaRequired() { return mfaRequired; }

    /** Tests only: the property is read once at start-up in production. */
    public void setMfaRequiredForTests(boolean value) { this.mfaRequired = value; }

    public record LoginRequest(String email, String password) { }

    /**
     * Step 1 answer. MFA off: {@code mfaRequired=false} and {@code session} holds the platform token. MFA on: a
     * {@code challengeId} for step 2; {@code mfaSecret}/{@code otpauthUri} only when MFA is being set up.
     */
    public record Challenge(String challengeId, boolean mfaRequired, boolean mfaSetupRequired, String mfaSecret, String otpauthUri,
                            int expiresInSeconds, Session session) { }

    public record MfaRequest(String challengeId, String code, String recoveryCode) { }

    /** Step 2 answer. {@code recoveryCodes} only at the first login (MFA set-up) or after asking for new ones. */
    public record Session(String accessToken, long expiresInSeconds, String email, Set<PlatformRole> roles, List<String> recoveryCodes) { }

    public record Me(long id, String email, String fullName, Set<PlatformRole> roles, boolean mfaEnabled, int unusedRecoveryCodes) { }

    private void requireConfigured() {
        if (!tokens.configured()) throw new ApiException(ErrorCode.FEATURE_DISABLED, "The platform console is not configured.");
    }

    private static ApiException badLogin() {
        return new ApiException(ErrorCode.UNAUTHENTICATED, "Email or password is incorrect.");
    }

    private static ApiException badCode() {
        return new ApiException(ErrorCode.UNAUTHENTICATED, "The code is not valid. Sign in again if the problem continues.");
    }

    public Challenge login(LoginRequest req, String clientIp) {
        requireConfigured();
        if (req == null || req.email() == null || req.password() == null) throw badLogin();
        String email = req.email().trim().toLowerCase(Locale.ROOT);
        rateLimiter.check("platform-login-ip:" + clientIp, 20, 60_000);
        rateLimiter.check("platform-login-user:" + email, 5, 60_000);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, email, password_hash, mfa_secret, is_active, roles, session_version FROM platform_users WHERE LOWER(email) = ?", email);
        // Compare against a dummy hash when the user is unknown, so timing does not reveal which emails exist.
        String hash = rows.isEmpty() ? "$2a$10$7EqJtq98hPqEX7fNZaFWoOhi5BQ2a2eT2kq6V5l3p0QWJ8VQ0JcGe" : (String) rows.get(0).get("password_hash");
        boolean matches = passwords.matches(req.password(), hash);
        if (rows.isEmpty() || !matches || !isTrue(rows.get(0).get("is_active"))) throw badLogin();
        long userId = ((Number) rows.get(0).get("id")).longValue();
        if (!mfaRequired) {
            Map<String, Object> u = rows.get(0);
            jdbc.update("UPDATE platform_users SET last_login_at = NOW(6) WHERE id = ?", userId);
            Set<PlatformRole> roles = PlatformRole.parse((String) u.get("roles"));
            String stored = (String) u.get("email");
            Session session = new Session(tokens.issue(userId, stored, roles, ((Number) u.get("session_version")).longValue()),
                    tokens.ttlMs() / 1000, stored, roles, null);
            return new Challenge(null, false, false, null, null, 0, session);
        }
        boolean setup = rows.get(0).get("mfa_secret") == null;
        String secret = setup ? Totp.newSecret() : null;
        String challenge = randomToken();
        jdbc.update("INSERT INTO platform_login_challenges (challenge_hash, platform_user_id, pending_secret, expires_at) "
                        + "VALUES (?, ?, ?, NOW(6) + INTERVAL " + CHALLENGE_MINUTES + " MINUTE)",
                sha256(challenge), userId, setup ? SECRET_PREFIX + cipher.convertToDatabaseColumn(secret) : null);
        return new Challenge(challenge, true, setup, secret, setup ? Totp.otpauthUri(ISSUER, email, secret) : null, CHALLENGE_MINUTES * 60, null);
    }

    /** Outcome of the locked check, applied in one transaction; the 401 is thrown after it commits (attempts count). */
    private record Check(Session session, boolean ok) { }

    public Session mfa(MfaRequest req, String clientIp) {
        requireConfigured();
        if (req == null || req.challengeId() == null || req.challengeId().isBlank()) throw badCode();
        rateLimiter.check("platform-mfa-ip:" + clientIp, 30, 60_000);
        Check result = new TransactionTemplate(txm).execute(st -> check(req));
        if (result == null || !result.ok()) throw badCode();
        return result.session();
    }

    private Check check(MfaRequest req) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT c.id, c.platform_user_id, c.pending_secret, c.attempts, (c.expires_at > NOW(6) AND c.used_at IS NULL) AS open, "
                        + "u.email, u.roles, u.mfa_secret, u.mfa_last_step, u.is_active, u.session_version "
                        + "FROM platform_login_challenges c JOIN platform_users u ON u.id = c.platform_user_id "
                        + "WHERE c.challenge_hash = ? FOR UPDATE", sha256(req.challengeId().trim()));
        if (rows.isEmpty()) return new Check(null, false);
        Map<String, Object> r = rows.get(0);
        long challengeId = ((Number) r.get("id")).longValue();
        long userId = ((Number) r.get("platform_user_id")).longValue();
        int attempts = ((Number) r.get("attempts")).intValue();
        if (!isTrue(r.get("open")) || !isTrue(r.get("is_active")) || attempts >= MAX_ATTEMPTS) return new Check(null, false);

        String pending = (String) r.get("pending_secret");
        String stored = (String) r.get("mfa_secret");
        Long lastStep = r.get("mfa_last_step") == null ? null : ((Number) r.get("mfa_last_step")).longValue();
        long now = clock.instant().getEpochSecond();
        List<String> recovery = null;
        boolean ok;
        if (pending != null) {
            // First login: the code must come from the new secret; then it becomes the user's secret.
            OptionalLong step = Totp.verify(decrypt(pending), req.code(), now, null);
            ok = step.isPresent();
            if (ok) {
                jdbc.update("UPDATE platform_users SET mfa_secret = ?, mfa_last_step = ? WHERE id = ?", pending, step.getAsLong(), userId);
                recovery = replaceRecoveryCodes(userId);
            }
        } else if (stored == null) {
            ok = false;
        } else if (req.recoveryCode() != null && !req.recoveryCode().isBlank()) {
            ok = jdbc.update("UPDATE platform_recovery_codes SET used_at = NOW(6) WHERE platform_user_id = ? AND code_hash = ? AND used_at IS NULL",
                    userId, sha256(normaliseRecovery(req.recoveryCode()))) == 1;
        } else {
            OptionalLong step = Totp.verify(decrypt(stored), req.code(), now, lastStep);
            ok = step.isPresent();
            if (ok) jdbc.update("UPDATE platform_users SET mfa_last_step = ? WHERE id = ?", step.getAsLong(), userId);
        }
        if (!ok) {
            jdbc.update("UPDATE platform_login_challenges SET attempts = attempts + 1, used_at = IF(attempts >= ?, NOW(6), used_at) WHERE id = ?", // MySQL: attempts is already +1 here
                    MAX_ATTEMPTS, challengeId);
            return new Check(null, false);
        }
        jdbc.update("UPDATE platform_login_challenges SET used_at = NOW(6) WHERE id = ?", challengeId);
        jdbc.update("UPDATE platform_users SET last_login_at = NOW(6) WHERE id = ?", userId);
        Set<PlatformRole> roles = PlatformRole.parse((String) r.get("roles"));
        String email = (String) r.get("email");
        long sv = ((Number) r.get("session_version")).longValue();
        return new Check(new Session(tokens.issue(userId, email, roles, sv), tokens.ttlMs() / 1000, email, roles, recovery), true);
    }

    /** Ends every platform session of this user (all devices). */
    public void logout(PlatformTokens.Principal me) {
        jdbc.update("UPDATE platform_users SET session_version = session_version + 1 WHERE id = ?", me.id());
    }

    public Me me(PlatformTokens.Principal me) {
        Map<String, Object> r = jdbc.queryForMap("SELECT id, email, full_name, roles, mfa_secret IS NOT NULL AS mfa, "
                + "(SELECT COUNT(*) FROM platform_recovery_codes c WHERE c.platform_user_id = u.id AND c.used_at IS NULL) AS codes "
                + "FROM platform_users u WHERE id = ?", me.id());
        return new Me(me.id(), (String) r.get("email"), (String) r.get("full_name"), PlatformRole.parse((String) r.get("roles")),
                isTrue(r.get("mfa")), ((Number) r.get("codes")).intValue());
    }

    /** New recovery codes (the old ones stop working); needs a current authenticator code. */
    public List<String> newRecoveryCodes(PlatformTokens.Principal me, String code) {
        return new TransactionTemplate(txm).execute(st -> {
            Map<String, Object> r = jdbc.queryForMap("SELECT mfa_secret, mfa_last_step FROM platform_users WHERE id = ? FOR UPDATE", me.id());
            String stored = (String) r.get("mfa_secret");
            Long last = r.get("mfa_last_step") == null ? null : ((Number) r.get("mfa_last_step")).longValue();
            OptionalLong step = stored == null ? OptionalLong.empty() : Totp.verify(decrypt(stored), code, clock.instant().getEpochSecond(), last);
            if (step.isEmpty()) throw badCode();
            jdbc.update("UPDATE platform_users SET mfa_last_step = ? WHERE id = ?", step.getAsLong(), me.id());
            return replaceRecoveryCodes(me.id());
        });
    }

    private List<String> replaceRecoveryCodes(long userId) {
        jdbc.update("DELETE FROM platform_recovery_codes WHERE platform_user_id = ?", userId);
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < RECOVERY_CODES; i++) {
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < 10; j++) {
                if (j == 5) sb.append('-');
                sb.append(RECOVERY_ALPHABET.charAt(RANDOM.nextInt(RECOVERY_ALPHABET.length())));
            }
            String code = sb.toString();
            jdbc.update("INSERT INTO platform_recovery_codes (platform_user_id, code_hash) VALUES (?, ?)", userId, sha256(normaliseRecovery(code)));
            codes.add(code);
        }
        return codes;
    }

    static String normaliseRecovery(String code) {
        return code.replace("-", "").replace(" ", "").trim().toUpperCase(Locale.ROOT);
    }

    private String decrypt(String stored) {
        return cipher.convertToEntityAttribute(stored.startsWith(SECRET_PREFIX) ? stored.substring(SECRET_PREFIX.length()) : stored);
    }

    static boolean isTrue(Object v) {
        return Boolean.TRUE.equals(v) || (v instanceof Number n && n.intValue() == 1);
    }

    static String randomToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
