package com.leads.signup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.platform.settings.PlatformSetting;
import com.leads.platform.settings.PlatformSettings;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Module 20 P2 (Step 6.9a): Cloudflare Turnstile check of the widget token (owner decision 2026-11-30). Called with no
 * transaction open (CLAUDE.md hard rule 2). {@code app.captcha.mode=disabled} skips it (tests, local development);
 * in {@code turnstile} mode without a secret, sign-up is refused rather than left unprotected. Password reset is
 * checked only when {@code app.captcha.password-reset=true} (default off = as before). Module 21 P3: the platform
 * console may override that switch ({@link PlatformSetting#CAPTCHA_PASSWORD_RESET}); a console "on" is ignored while
 * this server cannot check a captcha, so the forgot-password form can never be broken from the console.
 */
@Slf4j
@Component
public class CaptchaVerifier {

    static final String VERIFY_URL = "https://challenges.cloudflare.com/turnstile/v0/siteverify";

    private final String mode;
    private final String secret;
    private final boolean onPasswordReset;
    private final String verifyUrl;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private PlatformSettings settings;

    public CaptchaVerifier(@Value("${app.captcha.mode:turnstile}") String mode,
                           @Value("${app.captcha.secret:}") String secret,
                           @Value("${app.captcha.password-reset:false}") boolean onPasswordReset,
                           @Value("${app.captcha.verify-url:" + VERIFY_URL + "}") String verifyUrl,
                           ObjectMapper json) {
        this.mode = mode == null ? "turnstile" : mode.trim().toLowerCase();
        this.secret = secret == null ? "" : secret.trim();
        this.onPasswordReset = onPasswordReset;
        this.verifyUrl = verifyUrl;
        this.json = json;
        if (this.mode.equals("disabled")) log.warn("app.captcha.mode=disabled: sign-up runs without a captcha check (tests and local development only).");
    }

    /** Module 21 P3: console values (optional, so the plain constructor keeps working in unit tests). */
    @Autowired(required = false)
    public void setSettings(PlatformSettings settings) { this.settings = settings; }

    public boolean disabled() { return mode.equals("disabled"); }

    /** Whether this server can check a captcha at all (turnstile mode with a secret). */
    public boolean canCheck() { return !disabled() && !secret.isEmpty(); }

    /** The effective password-reset switch: the console value when one applies, else the server value. */
    public boolean protectsPasswordReset() {
        java.util.Optional<String> console = settings == null ? java.util.Optional.empty() : settings.active(PlatformSetting.CAPTCHA_PASSWORD_RESET);
        if (console.isEmpty()) return onPasswordReset;
        boolean on = Boolean.parseBoolean(console.get());
        if (on && !canCheck()) {
            log.warn("Platform setting captcha.password_reset is on but this server cannot check a captcha; the forgot-password form is not protected.");
            return false;
        }
        return on;
    }

    /** Throws VALIDATION_FAILED when the token is missing or refused; FEATURE_DISABLED when Turnstile has no secret. */
    public void verify(String token, String clientIp) {
        if (disabled()) return;
        if (secret.isEmpty()) throw new ApiException(ErrorCode.FEATURE_DISABLED, "Sign-up is not available right now.");
        if (token == null || token.isBlank() || token.length() > 2048) throw failed();
        try {
            String form = "secret=" + enc(secret) + "&response=" + enc(token) + (clientIp == null ? "" : "&remoteip=" + enc(clientIp));
            HttpRequest req = HttpRequest.newBuilder(URI.create(verifyUrl)).timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/x-www-form-urlencoded").POST(HttpRequest.BodyPublishers.ofString(form)).build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            JsonNode body = json.readTree(res.body());
            if (res.statusCode() == 200 && body.path("success").asBoolean(false)) return;
            log.info("Captcha refused: {}", body.path("error-codes"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Captcha check interrupted");
        } catch (Exception e) {
            log.warn("Captcha check failed: {}", e.getMessage());
        }
        throw failed();
    }

    /** Password reset: only when switched on (the forgot-password page then sends the widget token). */
    public void verifyForPasswordReset(String token, String clientIp) {
        if (protectsPasswordReset()) verify(token, clientIp);
    }

    private static ApiException failed() {
        return new ApiException(ErrorCode.VALIDATION_FAILED, "The security check did not pass. Please try again.");
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
