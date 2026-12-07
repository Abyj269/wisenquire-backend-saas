package com.leads.signup;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Module 20 P2 (Step 6.9a): pure input rules for sign-up (unit-tested in SignupRulesTest). */
public final class SignupRules {

    private SignupRules() { }

    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]{1,64}@[^\\s@]+\\.[^\\s@]{2,}$");
    /** India GSTIN: 2-digit state code, PAN (5 letters, 4 digits, 1 letter), entity number, 'Z', check character. */
    private static final Pattern GSTIN = Pattern.compile("^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]$");
    private static final Pattern PHONE = Pattern.compile("^[+0-9][0-9 ()-]{5,24}$");
    private static final Pattern STATE = Pattern.compile("^[0-9]{2}$");

    /**
     * Owner decision 2026-12-07: a business email is not required; most small businesses use a free mailbox. These
     * providers are shared by millions of unrelated people, so the per-email-domain daily limit does not apply to them
     * (the per-IP and per-network limits still do).
     */
    static final Set<String> FREE_MAIL = Set.of(
            "gmail.com", "googlemail.com", "outlook.com", "outlook.in", "hotmail.com", "hotmail.co.uk", "live.com", "live.in", "msn.com",
            "yahoo.com", "yahoo.co.in", "yahoo.in", "ymail.com", "rocketmail.com", "icloud.com", "me.com", "mac.com", "aol.com",
            "proton.me", "protonmail.com", "zoho.com", "zohomail.in", "rediffmail.com", "gmx.com", "mail.com", "yandex.com");

    public static boolean freeMailDomain(String domain) {
        return domain != null && FREE_MAIL.contains(domain.toLowerCase(Locale.ROOT));
    }

    public static String normaliseEmail(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    public static boolean validEmail(String email) {
        return email != null && email.length() <= 150 && EMAIL.matcher(email).matches();
    }

    public static boolean validGstin(String gstin) {
        return gstin != null && GSTIN.matcher(gstin).matches();
    }

    /** The GSTIN's first two digits are the GST state code; when both are given they must agree. */
    public static boolean gstinMatchesState(String gstin, String stateCode) {
        return stateCode == null || stateCode.isBlank() || gstin == null || gstin.startsWith(stateCode.trim());
    }

    /** India's GST state codes are two digits (01-38 and 97 "other territory"). */
    public static boolean validIndianState(String code) {
        if (code == null || !STATE.matcher(code).matches()) return false;
        int n = Integer.parseInt(code);
        return (n >= 1 && n <= 38) || n == 97;
    }

    public static boolean validPhone(String phone) {
        return phone == null || phone.isBlank() || PHONE.matcher(phone.trim()).matches();
    }

    /** "/24" for IPv4, the first four groups for IPv6: the unit of the per-network limit. */
    public static String ipPrefix(String ip) {
        if (ip == null || ip.isBlank()) return "unknown";
        if (ip.contains(".") && !ip.contains(":")) {
            int last = ip.lastIndexOf('.');
            return last > 0 ? ip.substring(0, last) + ".0/24" : ip;
        }
        String[] groups = ip.split(":");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(4, groups.length); i++) sb.append(groups[i]).append(':');
        return sb.append(":/64").toString();
    }

    /** "Ada Lovelace King" -> first "Ada", last "Lovelace King"; at most 80 characters each. */
    public static String[] splitName(String full) {
        String f = full == null ? "" : full.trim().replaceAll("\\s+", " ");
        int sp = f.indexOf(' ');
        String first = sp < 0 ? f : f.substring(0, sp);
        String last = sp < 0 ? null : f.substring(sp + 1);
        return new String[]{cut(first, 80), last == null ? null : cut(last, 80)};
    }

    private static String cut(String s, int max) { return s.length() <= max ? s : s.substring(0, max); }
}
