package com.leads.platform.settings;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * Module 21 P3 (doc section 11): the operating policies a PLATFORM_ADMIN may change in the console (code-owned,
 * CLAUDE.md rule 5). Each one names the Spring property that holds the server value, which applies whenever the
 * console has no value or {@code platform.settings_db} is off. Secrets, infrastructure and security switches
 * (captcha mode, MFA, break-glass, purge) are deliberately not here.
 */
public enum PlatformSetting {
    SIGNUP_LIMIT_PER_IP("signup.limit_per_ip_per_day", Group.SIGNUP, Type.INTEGER, 1, 1000, "app.signup.limits.per-ip-per-day", "3",
            "Sign-ups per day from one IP address"),
    SIGNUP_LIMIT_PER_NETWORK("signup.limit_per_network_per_day", Group.SIGNUP, Type.INTEGER, 1, 1000, "app.signup.limits.per-network-per-day", "10",
            "Sign-ups per day from one network (/24)"),
    SIGNUP_LIMIT_PER_DOMAIN("signup.limit_per_domain_per_day", Group.SIGNUP, Type.INTEGER, 1, 1000, "app.signup.limits.per-domain-per-day", "5",
            "Sign-ups per day from one company email domain (free-mail domains are not counted)"),
    SIGNUP_MX_CHECK("signup.mx_check", Group.SIGNUP, Type.BOOLEAN, 0, 0, "app.signup.mx-check", "true",
            "Refuse sign-ups whose email domain has no mail server"),
    CAPTCHA_PASSWORD_RESET("captcha.password_reset", Group.PASSWORD_RESET, Type.BOOLEAN, 0, 0, "app.captcha.password-reset", "false",
            "Captcha on the forgot-password form"),
    MAIL_PRODUCT_NAME("mail.product_name", Group.EMAILS, Type.TEXT, 2, 40, "app.mail.product-name", "WiseNquire",
            "Product name in emails");

    public enum Type { INTEGER, BOOLEAN, TEXT }

    public enum Group { SIGNUP, PASSWORD_RESET, EMAILS }

    public final String key;
    public final Group group;
    public final Type type;
    /** INTEGER: the allowed range; TEXT: the allowed length. */
    public final int min;
    public final int max;
    public final String property;
    public final String propertyDefault;
    public final String label;

    PlatformSetting(String key, Group group, Type type, int min, int max, String property, String propertyDefault, String label) {
        this.key = key;
        this.group = group;
        this.type = type;
        this.min = min;
        this.max = max;
        this.property = property;
        this.propertyDefault = propertyDefault;
        this.label = label;
    }

    public static Optional<PlatformSetting> byKey(String key) {
        return Arrays.stream(values()).filter(s -> s.key.equals(key)).findFirst();
    }

    /** The canonical text form of {@code raw}, or empty when it is not a valid value for this setting. */
    public Optional<String> normalise(String raw) {
        if (raw == null) return Optional.empty();
        String v = raw.trim();
        switch (type) {
            case INTEGER -> {
                if (!v.matches("-?\\d{1,9}")) return Optional.empty();
                int n = Integer.parseInt(v);
                return n < min || n > max ? Optional.empty() : Optional.of(Integer.toString(n));
            }
            case BOOLEAN -> {
                String b = v.toLowerCase(Locale.ROOT);
                return b.equals("true") || b.equals("false") ? Optional.of(b) : Optional.empty();
            }
            default -> {
                if (v.length() < min || v.length() > max) return Optional.empty();
                for (char c : v.toCharArray()) if (c < 0x20 || c == '<' || c == '>' || c == '"' || c == 0x7f) return Optional.empty();
                return Optional.of(v);
            }
        }
    }

    /** The message shown when a value is refused. */
    public String rule() {
        return switch (type) {
            case INTEGER -> "Enter a whole number from " + min + " to " + max + ".";
            case BOOLEAN -> "Enter true or false.";
            case TEXT -> "Enter " + min + " to " + max + " characters, without < > or \".";
        };
    }
}
