package com.leads.tenant.branding;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;

import java.util.List;
import java.util.Map;

/** Module 24 (Step 8.2): checks for the display branding fields. Blank = back to the default (null). */
public final class BrandingRules {

    private BrandingRules() { }

    public static String displayName(String value) {
        String v = blankToNull(value);
        if (v != null && v.length() > 100) throw invalid("displayName", "At most 100 characters.");
        if (v != null && v.matches(".*[<>].*")) throw invalid("displayName", "Use plain text.");
        return v;
    }

    /** {@code #rrggbb} (lower-cased), or null. */
    public static String color(String value, String field) {
        String v = blankToNull(value);
        if (v == null) return null;
        if (!v.matches("#[0-9a-fA-F]{6}")) throw invalid(field, "Use a colour like #1f6feb.");
        return v.toLowerCase();
    }

    public static String message(String value) {
        String v = blankToNull(value);
        if (v != null && v.length() > 300) throw invalid("loginMessage", "At most 300 characters.");
        if (v != null && v.matches("(?s).*[<>].*")) throw invalid("loginMessage", "Use plain text.");
        return v;
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.trim(); }

    private static ApiException invalid(String field, String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message, Map.of("fields", List.of(Map.of("field", field, "message", message))));
    }
}
