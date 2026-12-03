package com.leads.billing;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Module 22 P3 (Step 7.2): pure billing rules (unit-tested in BillingRulesTest): GSTIN and TRN validation, the numbering
 * period (India financial year April-March), document numbers (India: at most 16 characters of letters, digits, '/' and
 * '-'), money rounding and formatting (INR with lakh grouping) and amounts in words. Every tax figure here is DRAFT until
 * the CA signs it off (Q7).
 */
public final class BillingRules {

    private BillingRules() { }

    private static final String GSTIN_CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final Pattern GSTIN = Pattern.compile("^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z][1-9A-Z]Z[0-9A-Z]$");
    private static final Pattern TRN = Pattern.compile("^[0-9]{15}$");
    private static final Pattern NUMBER_CHARS = Pattern.compile("^[A-Za-z0-9/-]+$");
    /** India: an invoice number has at most 16 characters (GST rules). */
    public static final int INDIA_MAX_NUMBER_LENGTH = 16;

    // ---------------------------------------------------------------- GSTIN / TRN

    /** Format and mod-36 check character (the 15th character). */
    public static boolean validGstin(String gstin) {
        if (gstin == null || !GSTIN.matcher(gstin).matches()) return false;
        return gstin.charAt(14) == gstinCheckChar(gstin.substring(0, 14));
    }

    static char gstinCheckChar(String first14) {
        int sum = 0;
        for (int i = 0; i < 14; i++) {
            int product = GSTIN_CHARS.indexOf(first14.charAt(i)) * (i % 2 == 0 ? 1 : 2);
            sum += product / 36 + product % 36;
        }
        return GSTIN_CHARS.charAt((36 - sum % 36) % 36);
    }

    /** The GSTIN's first two digits are its GST state code. */
    public static boolean gstinMatchesState(String gstin, String stateCode) {
        return gstin == null || stateCode == null || gstin.startsWith(stateCode);
    }

    /** UAE Tax Registration Number: 15 digits. */
    public static boolean validTrn(String trn) {
        return trn != null && TRN.matcher(trn).matches();
    }

    // ---------------------------------------------------------------- numbering

    public enum NumberingPeriod { FINANCIAL_YEAR, CALENDAR_YEAR, CONTINUOUS }

    /** The sequence period of a document issued on {@code date} (the entity's own date): "26-27" (1 Apr 2026 - 31 Mar 2027), "2027" or "ALL". */
    public static String periodKey(NumberingPeriod period, LocalDate date) {
        return switch (period) {
            case FINANCIAL_YEAR -> {
                int start = date.getMonthValue() >= 4 ? date.getYear() : date.getYear() - 1;
                yield String.format("%02d-%02d", start % 100, (start + 1) % 100);
            }
            case CALENDAR_YEAR -> String.valueOf(date.getYear());
            case CONTINUOUS -> "ALL";
        };
    }

    /** e.g. "INV/" + "26-27" + "/" + "000123" = INV/26-27/000123; continuous: "INV-000123". The separator is the prefix's last character. */
    public static String formatNumber(String prefix, String periodKey, int digits, int value) {
        String number = String.format("%0" + digits + "d", value);
        if ("ALL".equals(periodKey)) return prefix + number;
        char last = prefix.isEmpty() ? '-' : prefix.charAt(prefix.length() - 1);
        String sep = last == '/' || last == '-' ? String.valueOf(last) : "/";
        return prefix + periodKey + sep + number;
    }

    /** Null when the number is valid for the entity's country, else the reason. */
    public static String numberProblem(String country, String number) {
        if (number == null || !NUMBER_CHARS.matcher(number).matches()) return "Only letters, digits, '/' and '-' are allowed in a document number.";
        if ("IN".equals(country) && number.length() > INDIA_MAX_NUMBER_LENGTH)
            return "An Indian invoice number can have at most " + INDIA_MAX_NUMBER_LENGTH + " characters (" + number + " has " + number.length() + ").";
        return null;
    }

    /** The longest number a series can produce in its period style (checked when the series is configured). */
    public static String longestNumber(String prefix, NumberingPeriod period, int digits) {
        String key = switch (period) { case FINANCIAL_YEAR -> "99-00"; case CALENDAR_YEAR -> "9999"; case CONTINUOUS -> "ALL"; };
        return formatNumber(prefix, key, digits, (int) Math.min(Integer.MAX_VALUE, Math.pow(10, digits) - 1));
    }

    // ---------------------------------------------------------------- money

    public static BigDecimal money(BigDecimal v) { return v == null ? BigDecimal.ZERO.setScale(2) : v.setScale(2, RoundingMode.HALF_UP); }

    /** The tax of one component: net x rate / 100, rounded to 2 decimals (per component, D: rounding rule of section 3.3). */
    public static BigDecimal tax(BigDecimal net, BigDecimal ratePercent) {
        return money(net.multiply(ratePercent).divide(BigDecimal.valueOf(100), 6, RoundingMode.HALF_UP));
    }

    /** "1,23,45,678.50" for INR (lakh grouping), "12,345,678.50" for anything else. */
    public static String format(BigDecimal amount, String currency) {
        BigDecimal v = money(amount);
        boolean negative = v.signum() < 0;
        String[] parts = v.abs().toPlainString().split("\\.");
        String whole = parts[0];
        String grouped;
        if ("INR".equals(currency) && whole.length() > 3) {
            String last3 = whole.substring(whole.length() - 3);
            String rest = whole.substring(0, whole.length() - 3);
            StringBuilder sb = new StringBuilder();
            for (int i = rest.length(); i > 0; i -= 2) sb.insert(0, (i - 2 > 0 ? "," : "") + rest.substring(Math.max(0, i - 2), i));
            grouped = sb + "," + last3;
        } else {
            grouped = whole.replaceAll("\\B(?=(\\d{3})+(?!\\d))", ",");
        }
        return (negative ? "-" : "") + grouped + "." + parts[1];
    }

    // ---------------------------------------------------------------- amount in words

    private static final String[] ONES = {"", "One", "Two", "Three", "Four", "Five", "Six", "Seven", "Eight", "Nine", "Ten", "Eleven", "Twelve",
            "Thirteen", "Fourteen", "Fifteen", "Sixteen", "Seventeen", "Eighteen", "Nineteen"};
    private static final String[] TENS = {"", "", "Twenty", "Thirty", "Forty", "Fifty", "Sixty", "Seventy", "Eighty", "Ninety"};

    /** "Rupees One Lakh Twenty Three Thousand Four Hundred Fifty Six and Fifty Paise Only" (Indian) / "Dirhams ... and 50 Fils Only". */
    public static String inWords(BigDecimal amount, String currency) {
        BigDecimal v = money(amount).abs();
        long whole = v.longValue();
        int fraction = v.remainder(BigDecimal.ONE).movePointRight(2).intValue();
        boolean inr = "INR".equals(currency);
        String words = whole == 0 ? "Zero" : (inr ? indian(whole) : international(whole)).trim();
        String unit = inr ? "Rupees" : "AED".equals(currency) ? "Dirhams" : currency.toUpperCase(Locale.ROOT);
        String sub = inr ? "Paise" : "AED".equals(currency) ? "Fils" : "Cents";
        return unit + " " + words + (fraction > 0 ? " and " + below100(fraction).trim() + " " + sub : "") + " Only";
    }

    private static String indian(long n) {
        StringBuilder sb = new StringBuilder();
        if (n >= 10_000_000) { sb.append(indian(n / 10_000_000)).append(" Crore "); n %= 10_000_000; }
        if (n >= 100_000) { sb.append(below100((int) (n / 100_000))).append(" Lakh "); n %= 100_000; }
        if (n >= 1_000) { sb.append(below100((int) (n / 1_000))).append(" Thousand "); n %= 1_000; }
        if (n >= 100) { sb.append(ONES[(int) (n / 100)]).append(" Hundred "); n %= 100; }
        if (n > 0) sb.append(below100((int) n));
        return sb.toString().replaceAll(" +", " ");
    }

    private static String international(long n) {
        String[] scale = {"", " Thousand", " Million", " Billion"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; n > 0; i++, n /= 1000) {
            int chunk = (int) (n % 1000);
            if (chunk == 0) continue;
            String c = (chunk >= 100 ? ONES[chunk / 100] + " Hundred " : "") + below100(chunk % 100);
            sb.insert(0, c.trim() + scale[i] + " ");
        }
        return sb.toString().replaceAll(" +", " ");
    }

    private static String below100(int n) {
        if (n < 20) return ONES[n];
        return TENS[n / 10] + (n % 10 > 0 ? " " + ONES[n % 10] : "");
    }
}
