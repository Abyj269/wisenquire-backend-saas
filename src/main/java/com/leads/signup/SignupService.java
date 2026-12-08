package com.leads.signup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.dto.auth.AuthResponse;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.platform.settings.PlatformSetting;
import com.leads.platform.settings.PlatformSettings;
import com.leads.mail.EmailOutbox;
import com.leads.mail.MailTemplate;
import com.leads.repository.UserRepository;
import com.leads.service.AuthService;
import com.leads.service.CompanyTimezones;
import com.leads.service.RequestRateLimiter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module 20 P2 (Step 6.9a) item 1: public self-signup, only while flag {@code signup.public} is on (off: 404).
 * <ol>
 *   <li>{@link #signup}: validate, captcha (Turnstile), DB-backed limits (per IP, /24, email domain, per day),
 *       disposable / no-mail-server domains, current Terms + Privacy accepted; then a pending sign-up (24 h, single
 *       use) and the verification email through the outbox. The answer is always the same 202, also when the email
 *       already has an account (that address gets a notice instead): nothing reveals which emails exist.</li>
 *   <li>{@link #verify}: creates the tenant once, in one transaction ({@link ProvisioningService}); a repeated or
 *       concurrent call with the same token finds it used (409) and creates nothing. Then a normal login answer.</li>
 * </ol>
 * The captcha and DNS checks are external calls and run with no transaction open (CLAUDE.md hard rule 2).
 */
@Slf4j
@Service
public class SignupService {

    static final int TOKEN_HOURS = 24;

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final CaptchaVerifier captcha;
    private final EmailDomainPolicy domains;
    private final LegalService legal;
    private final ProvisioningService provisioning;
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final EmailOutbox outbox;
    private final AuthService auth;
    private final RequestRateLimiter limiter;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final String publicUrl;
    private final int perIp;
    private final int perPrefix;
    private final int perDomain;
    private PlatformSettings settings;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setSettings(PlatformSettings settings) { this.settings = settings; }
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Developer machine only (APP_DEV_MACHINE=true, like app.security.otp.expose-in-response): the verification link is
     * returned in the 202 answer and shown on screen instead of being emailed. Always false in prod (application-prod.yml).
     */
    @Value("${app.signup.dev-link-in-response:false}")
    private boolean devLinkInResponse;

    public SignupService(JdbcTemplate jdbc, FeatureFlags flags, CaptchaVerifier captcha, EmailDomainPolicy domains, LegalService legal,
                         ProvisioningService provisioning, UserRepository users, PasswordEncoder passwords, EmailOutbox outbox, AuthService auth,
                         RequestRateLimiter limiter, ObjectMapper json, PlatformTransactionManager txm,
                         @Value("${app.public-url:http://localhost:4200}") String publicUrl,
                         @Value("${app.signup.limits.per-ip-per-day:3}") int perIp,
                         @Value("${app.signup.limits.per-network-per-day:10}") int perPrefix,
                         @Value("${app.signup.limits.per-domain-per-day:5}") int perDomain) {
        this.jdbc = jdbc;
        this.flags = flags;
        this.captcha = captcha;
        this.domains = domains;
        this.legal = legal;
        this.provisioning = provisioning;
        this.users = users;
        this.passwords = passwords;
        this.outbox = outbox;
        this.auth = auth;
        this.limiter = limiter;
        this.json = json;
        this.tx = new TransactionTemplate(txm);
        this.publicUrl = publicUrl;
        this.perIp = perIp;
        this.perPrefix = perPrefix;
        this.perDomain = perDomain;
    }

    public record SignupRequest(String orgName, String fullName, String email, String password, String phone, String country,
                                String stateCode, String gstin, String timezone, List<LegalService.Accepted> acceptedDocs, String captchaToken) { }

    public record VerifyResult(AuthResponse session, long organizationId) { }

    /** Module 21 P3: a console value for a sign-up limit, else the server value (read per request, no restart). */
    private int limit(PlatformSetting s, int serverValue) { return settings == null ? serverValue : settings.intValue(s, serverValue); }

    /** Module 21 P3 (doc 11.2a): whether public sign-up is open (flag signup.public), for the login link and the sign-up page. */
    public boolean isOpen() { return flags.isOn(FeatureFlag.SIGNUP_PUBLIC, null); }

    private void requireOpen() {
        if (!flags.isOn(FeatureFlag.SIGNUP_PUBLIC, null)) throw new ApiException(ErrorCode.FEATURE_DISABLED, "Sign-up is not available.");
    }

    private static ApiException invalid(String field, String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message, Map.of("fields", List.of(Map.of("field", field, "message", message))));
    }

    /** Clean values of a valid request (the password stays raw only until it is hashed below). */
    private record Clean(String orgName, String firstName, String lastName, String email, String phone, String country, String stateCode,
                         String gstin, String timezone) { }

    Clean validate(SignupRequest r) {
        if (r == null) throw new ApiException(ErrorCode.VALIDATION_FAILED, "A request body is required.");
        String orgName = r.orgName() == null ? "" : r.orgName().trim().replaceAll("\\s+", " ");
        if (orgName.length() < 2 || orgName.length() > 150) throw invalid("orgName", "Enter your business name (2 to 150 characters).");
        String fullName = r.fullName() == null ? "" : r.fullName().trim();
        if (fullName.length() < 2 || fullName.length() > 160) throw invalid("fullName", "Enter your name (2 to 160 characters).");
        String email = SignupRules.normaliseEmail(r.email());
        if (!SignupRules.validEmail(email)) throw invalid("email", "Enter a valid email address.");
        String password = r.password() == null ? "" : r.password();
        if (password.length() < 8 || password.length() > 128) throw invalid("password", "Use 8 to 128 characters for the password.");
        if (!SignupRules.validPhone(r.phone())) throw invalid("phone", "Enter a valid phone number.");
        String country = r.country() == null ? "" : r.country().trim().toUpperCase(Locale.ROOT);
        if (!ProvisioningService.CURRENCY.containsKey(country)) throw invalid("country", "Choose your country.");
        String state = r.stateCode() == null || r.stateCode().isBlank() ? null : r.stateCode().trim();
        String gstin = r.gstin() == null || r.gstin().isBlank() ? null : r.gstin().trim().toUpperCase(Locale.ROOT);
        if (!country.equals("IN") && (state != null || gstin != null)) throw invalid("gstin", "State and GSTIN are only for India.");
        if (state != null && !SignupRules.validIndianState(state)) throw invalid("stateCode", "Choose your state.");
        if (gstin != null && !SignupRules.validGstin(gstin)) throw invalid("gstin", "This is not a valid GSTIN.");
        if (!SignupRules.gstinMatchesState(gstin, state)) throw invalid("gstin", "The GSTIN does not belong to the chosen state.");
        String zone = r.timezone() == null || r.timezone().isBlank() ? null : r.timezone().trim();
        if (zone != null && !CompanyTimezones.allowed(zone)) throw invalid("timezone", "Choose one of the supported time zones.");
        String[] name = SignupRules.splitName(fullName);
        return new Clean(orgName, name[0], name[1], email, r.phone() == null || r.phone().isBlank() ? null : r.phone().trim(), country,
                state, gstin, ProvisioningService.zoneFor(country, zone));
    }

    /** @return the verification link only on a developer machine (devLinkInResponse) for a new sign-up; otherwise null. */
    public String signup(SignupRequest r, String clientIp, String userAgent) {
        requireOpen();
        Clean c = validate(r);
        List<Long> legalIds = legal.requireSignupAcceptance(r.acceptedDocs());
        captcha.verify(r.captchaToken(), clientIp);                    // external call, no transaction open

        String domain = EmailDomainPolicy.domainOf(c.email());
        String prefix = SignupRules.ipPrefix(clientIp);
        String ip = clientIp == null ? "unknown" : clientIp;
        if (count("ip", ip) >= limit(PlatformSetting.SIGNUP_LIMIT_PER_IP, perIp) || count("ip_prefix", prefix) >= limit(PlatformSetting.SIGNUP_LIMIT_PER_NETWORK, perPrefix)
                || (!SignupRules.freeMailDomain(domain) && count("email_domain", domain) >= limit(PlatformSetting.SIGNUP_LIMIT_PER_DOMAIN, perDomain))) {
            attempt(ip, prefix, domain, "RATE_LIMITED");
            throw new ApiException(ErrorCode.RATE_LIMITED, "Too many sign-ups. Please try again tomorrow or contact us.");
        }
        EmailDomainPolicy.Verdict verdict = domains.check(c.email());   // DNS, no transaction open
        if (verdict == EmailDomainPolicy.Verdict.DISPOSABLE || verdict == EmailDomainPolicy.Verdict.NO_MAIL_SERVER) {
            attempt(ip, prefix, domain, "BLOCKED_" + verdict.name());
            throw invalid("email", "This email address cannot be used to sign up. Please use another email address.");
        }
        String passwordHash = passwords.encode(r.password());
        return tx.execute(s -> {
            attempt(ip, prefix, domain, verdict == EmailDomainPolicy.Verdict.DNS_UNAVAILABLE ? "ACCEPTED_DNS_UNAVAILABLE" : "ACCEPTED");
            jdbc.update("DELETE FROM pending_signups WHERE expires_at < NOW(6) - INTERVAL 7 DAY");
            jdbc.update("DELETE FROM signup_attempts WHERE at < NOW(6) - INTERVAL 30 DAY");
            if (users.existsByEmail(c.email())) {
                // Never say so on screen: the account holder gets a notice by email instead.
                outbox.enqueue(c.email(), MailTemplate.ACCOUNT_EXISTS, Map.of("link", publicUrl.replaceAll("/+$", "") + "/login"));
                audit("POST /public/signup", "EXISTING_EMAIL", ip);
                return null;
            }
            jdbc.update("DELETE FROM pending_signups WHERE email = ? AND consumed_at IS NULL", c.email());
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("orgName", c.orgName());
            details.put("firstName", c.firstName());
            details.put("lastName", c.lastName());
            details.put("email", c.email());
            details.put("passwordHash", passwordHash);
            details.put("phone", c.phone());
            details.put("country", c.country());
            details.put("stateCode", c.stateCode());
            details.put("gstin", c.gstin());
            details.put("timezone", c.timezone());
            details.put("legalDocumentIds", legalIds);
            details.put("userAgent", userAgent == null ? null : userAgent.substring(0, Math.min(255, userAgent.length())));
            String link = sendVerification(c.email(), details);
            audit("POST /public/signup", "PENDING", ip);
            return link;
        });
    }

    /** A new link for a waiting sign-up; always 202 (rate-limited per email and IP). Returns the link only on a developer machine. */
    public String resend(String rawEmail, String clientIp) {
        requireOpen();
        String email = SignupRules.normaliseEmail(rawEmail);
        limiter.check("signup-resend-ip:" + clientIp, 10, 3_600_000);
        if (!SignupRules.validEmail(email)) return null;
        limiter.check("signup-resend:" + email, 3, 3_600_000);
        return tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, details_json FROM pending_signups WHERE email = ? AND consumed_at IS NULL "
                    + "AND expires_at > NOW(6) ORDER BY id DESC LIMIT 1 FOR UPDATE", email);
            if (rows.isEmpty()) return null;
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> details = json.readValue((String) rows.get(0).get("details_json"), Map.class);
                jdbc.update("DELETE FROM pending_signups WHERE email = ? AND consumed_at IS NULL", email);
                return sendVerification(email, details);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    /** Stores the pending sign-up; emails the link, or (developer machine only) returns it instead. */
    private String sendVerification(String email, Map<String, Object> details) {
        String token = token();
        try {
            jdbc.update("INSERT INTO pending_signups (token_hash, email, details_json, expires_at) VALUES (?, ?, ?, NOW(6) + INTERVAL " + TOKEN_HOURS + " HOUR)",
                    sha256(token), email, json.writeValueAsString(details));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        String link = publicUrl.replaceAll("/+$", "") + "/verify-email?token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
        if (devLinkInResponse) return link;
        outbox.enqueue(email, MailTemplate.VERIFY_EMAIL, Map.of("link", link, "minutes", TOKEN_HOURS * 60));
        return null;
    }

    /** Creates the tenant once; then the owner's login answer. */
    public VerifyResult verify(String token, String clientIp) {
        requireOpen();
        if (token == null || !token.matches("[A-Za-z0-9_-]{20,200}")) throw new ApiException(ErrorCode.VALIDATION_FAILED, "This link is invalid or has expired.");
        long[] ids = tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT id, email, details_json, consumed_at, (expires_at > NOW(6)) AS live "
                    + "FROM pending_signups WHERE token_hash = ? FOR UPDATE", sha256(token));
            if (rows.isEmpty() || !isTrue(rows.get(0).get("live"))) throw new ApiException(ErrorCode.VALIDATION_FAILED, "This link is invalid or has expired.");
            Map<String, Object> row = rows.get(0);
            if (row.get("consumed_at") != null) throw new ApiException(ErrorCode.CONFLICT, "This email is already confirmed. Please sign in.");
            long pendingId = ((Number) row.get("id")).longValue();
            String email = (String) row.get("email");
            if (users.existsByEmail(email)) {
                jdbc.update("UPDATE pending_signups SET consumed_at = NOW(6) WHERE id = ?", pendingId);
                throw new ApiException(ErrorCode.CONFLICT, "This email is already confirmed. Please sign in.");
            }
            JsonNode d;
            try {
                d = json.readTree((String) row.get("details_json"));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            ProvisioningService.Provisioned p = provisioning.provision(new ProvisioningService.Request(text(d, "orgName"), text(d, "firstName"),
                    text(d, "lastName"), email, text(d, "passwordHash"), text(d, "phone"), text(d, "country"), text(d, "stateCode"),
                    text(d, "gstin"), text(d, "timezone")));
            List<Long> legalIds = new ArrayList<>();
            d.path("legalDocumentIds").forEach(n -> legalIds.add(n.asLong()));
            legal.record(p.ownerUserId(), p.organizationId(), legalIds, clientIp, text(d, "userAgent"));
            jdbc.update("UPDATE pending_signups SET consumed_at = NOW(6), provisioned_org_id = ?, provisioned_user_id = ? WHERE id = ?",
                    p.organizationId(), p.ownerUserId(), pendingId);
            jdbc.update("INSERT INTO audit_log (organization_id, actor_user_id, action, entity_type, entity_id, outcome, http_status, ip) "
                    + "VALUES (?, ?, 'POST /public/verify-email', 'signup', ?, 'SUCCESS', 201, ?)", p.organizationId(), p.ownerUserId(),
                    String.valueOf(p.organizationId()), cut(clientIp, 64));
            return new long[]{p.organizationId(), p.ownerUserId()};
        });
        var owner = users.findForAuthenticationById(ids[1]).orElseThrow();
        return new VerifyResult(auth.sessionFor(owner, clientIp), ids[0]);
    }

    private long count(String column, String value) {
        Number n = jdbc.queryForObject("SELECT COUNT(*) FROM signup_attempts WHERE " + column + " = ? AND at > NOW(6) - INTERVAL 1 DAY", Number.class, value);
        return n == null ? 0 : n.longValue();
    }

    private void attempt(String ip, String prefix, String domain, String outcome) {
        jdbc.update("INSERT INTO signup_attempts (ip, ip_prefix, email_domain, outcome) VALUES (?,?,?,?)", cut(ip, 64), cut(prefix, 64), cut(domain, 150), outcome);
        if (!outcome.startsWith("ACCEPTED")) audit("POST /public/signup", outcome, ip);
    }

    /** Every abuse decision and sign-up outcome is audited (no org yet; the outcome is in entity_id). */
    private void audit(String action, String outcome, String ip) {
        boolean ok = outcome.equals("PENDING") || outcome.equals("EXISTING_EMAIL");
        jdbc.update("INSERT INTO audit_log (organization_id, actor_user_id, action, entity_type, entity_id, outcome, http_status, ip) "
                + "VALUES (NULL, NULL, ?, 'signup', ?, ?, ?, ?)", action, outcome, ok ? "SUCCESS" : "DENIED", ok ? 202 : outcome.equals("RATE_LIMITED") ? 429 : 400, cut(ip, 64));
    }

    private static String text(JsonNode d, String field) {
        JsonNode n = d.path(field);
        return n.isMissingNode() || n.isNull() ? null : n.asText();
    }

    private static boolean isTrue(Object v) { return Boolean.TRUE.equals(v) || (v instanceof Number n && n.intValue() == 1); }

    private static String cut(String s, int max) { return s == null || s.length() <= max ? s : s.substring(0, max); }

    static String token() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
