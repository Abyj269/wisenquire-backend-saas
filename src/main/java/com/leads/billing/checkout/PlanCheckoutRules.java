package com.leads.billing.checkout;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;

import java.time.LocalDate;
import java.util.Locale;

/**
 * Module 22 P3 (owner 2026-12-07): the rules of manual checkout that need no database, unit-tested in
 * {@code PlanCheckoutRulesTest}.
 */
public final class PlanCheckoutRules {

    public enum Cycle { MONTHLY, YEARLY }

    public enum Status { REQUESTED, PAID, CANCELLED, SUPERSEDED }

    /** MONTHLY or YEARLY (any case); anything else is a 400. */
    public static Cycle cycle(String raw) {
        if (raw == null || raw.isBlank()) throw validation("billingCycle is required (MONTHLY or YEARLY).");
        try {
            return Cycle.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw validation("billingCycle must be MONTHLY or YEARLY.");
        }
    }

    /** The plan code as stored (upper case); blank is a 400. */
    public static String planCode(String raw) {
        if (raw == null || raw.isBlank()) throw validation("planCode is required.");
        return raw.trim().toUpperCase(Locale.ROOT);
    }

    /** The UTR / bank reference a tenant types after paying: 3 to 100 visible characters, no line breaks. */
    public static String reference(String raw) {
        String r = raw == null ? "" : raw.trim();
        if (r.length() < 3 || r.length() > 100) throw validation("Enter the payment reference (UTR or bank reference), 3 to 100 characters.");
        if (r.chars().anyMatch(ch -> ch < 0x20)) throw validation("The payment reference must be on one line.");
        return r;
    }

    /** The invoice line. The period is fixed when the payment arrives, so the line names the length, not the dates. */
    public static String lineText(String product, String planName, Cycle cycle) {
        return product + " " + planName + " plan (" + (cycle == Cycle.YEARLY ? "yearly" : "monthly") + "), "
                + (cycle == Cycle.YEARLY ? "one year" : "one month") + " from the payment date";
    }

    /** The last day of the period that starts on {@code start} (same rule as the monthly invoice job). */
    public static LocalDate periodEnd(LocalDate start, Cycle cycle) {
        return (cycle == Cycle.YEARLY ? start.plusYears(1) : start.plusMonths(1)).minusDays(1);
    }

    static ApiException validation(String message) { return new ApiException(ErrorCode.VALIDATION_FAILED, message); }

    private PlanCheckoutRules() { }
}
