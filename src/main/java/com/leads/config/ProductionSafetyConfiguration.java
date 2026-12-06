package com.leads.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import java.net.URI;

/**
 * Fail before startup can seed a predictable administrator account. Safety (2026-12-06): further checks report
 * settings that are fine for staging but wrong for real customers; they WARN by default (existing client servers keep
 * starting) and stop the start-up only with {@code app.safety.strict=true} (APP_SAFETY_STRICT), which the SaaS
 * container image sets.
 */
@Configuration
@Profile("prod")
public class ProductionSafetyConfiguration {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProductionSafetyConfiguration.class);

    public ProductionSafetyConfiguration(Environment env) {
        String jwt = required(env, "JWT_SECRET");
        if (jwt.length() < 64 || jwt.equals("404E635266556A586E3272357538782F413F4428472B4B6250645367566B5970")) {
            throw new IllegalStateException("Production requires an independent JWT secret of at least 64 characters.");
        }
        if (required(env, "SUPER_ADMIN_PASSWORD").length() < 16) {
            throw new IllegalStateException("Production bootstrap administrator password must have at least 16 characters.");
        }
        required(env, "SUPER_ADMIN_EMAIL");
        String encryptionKey = System.getenv("ADS_CREDENTIALS_ENCRYPTION_KEY");
        if (encryptionKey == null || encryptionKey.isBlank()) throw new IllegalStateException("Set ADS_CREDENTIALS_ENCRYPTION_KEY in the process environment; the JPA credential converter reads that environment directly.");
        if (encryptionKey.equals("MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")
                || java.util.Base64.getDecoder().decode(encryptionKey).length != 32) {
            throw new IllegalStateException("Production requires an independent base64-encoded 256-bit credential encryption key.");
        }
        required(env, "SMTP_USERNAME");
        String smtp = required(env, "SMTP_PASSWORD");
        if (smtp.contains("REPLACE_WITH")) throw new IllegalStateException("Configure production SMTP credentials.");
        for (String origin : required(env, "ALLOWED_ORIGINS").split(",")) {
            URI uri = URI.create(origin.trim());
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null
                    || (uri.getPath() != null && !uri.getPath().isEmpty())) {
                throw new IllegalStateException("Production origins must be exact HTTPS origins without paths or wildcards.");
            }
        }
        enforce(softProblems(env), Boolean.parseBoolean(env.getProperty("app.safety.strict", "false")));
    }

    /** Strict: refuse to start; otherwise one warning line. Returns the warning text (null when nothing to report). */
    static String enforce(java.util.List<String> problems, boolean strict) {
        if (problems.isEmpty()) return null;
        String text = "Production settings to fix: " + String.join("; ", problems);
        if (strict) throw new IllegalStateException(text + " (app.safety.strict=true)");
        log.warn("{} (warning only; set APP_SAFETY_STRICT=true to refuse to start)", text);
        return text;
    }

    /** Cloudflare Turnstile's published test keys always pass or always fail: never for real sign-ups. */
    static boolean turnstileTestSecret(String secret) {
        return secret != null && secret.matches("[123]x0{20,}[A-Z]{2}");
    }

    /** Settings that are acceptable on staging but not for real customers (each named, values never logged). */
    static java.util.List<String> softProblems(Environment env) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (blank(env.getProperty("PLATFORM_JWT_SECRET"))) out.add("PLATFORM_JWT_SECRET is not set (the platform console cannot sign in)");
        if (blank(env.getProperty("WHATSAPP_VERIFY_TOKEN"))) out.add("WHATSAPP_VERIFY_TOKEN is not set (the built-in default webhook verify token is in use)");
        if ("turnstile".equalsIgnoreCase(env.getProperty("app.captcha.mode", "turnstile")) && turnstileTestSecret(env.getProperty("app.captcha.secret")))
            out.add("TURNSTILE_SECRET is a Cloudflare test key");
        if ("false".equalsIgnoreCase(env.getProperty("app.signup.mx-check", "true"))) out.add("SIGNUP_MX_CHECK=false (sign-ups without a mail server are accepted)");
        return out;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }

    private static String required(Environment env, String name) {
        String value = env.getProperty(name);
        if (value == null || value.isBlank()) throw new IllegalStateException("Missing production configuration: " + name);
        return value;
    }
}
