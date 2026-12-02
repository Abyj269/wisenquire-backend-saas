package com.leads.whatsapp.cost;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Module 23 P3: Meta's per-message pricing terms, code-owned (CLAUDE.md rule 5). Checked against Meta's pricing page
 * and status webhook reference on 2026-12-02:
 * <ul>
 *   <li>Rates are per market (a country, or a "Rest of ..." region, or "Other") and category, in the currency of the
 *   tenant's WhatsApp account.</li>
 *   <li>The status webhook carries no recipient country: the market comes from the recipient's calling code.</li>
 *   <li>{@code pricing.billable} is being deprecated; {@code pricing.type == "regular"} is a charged message.</li>
 * </ul>
 * Year 1 covers India and the Gulf exactly; every other calling code is {@link Market#OTHER}.
 */
public final class WhatsAppPricing {

    /** The label every cost view carries. */
    public static final String LABEL = "Estimate — Meta's invoice is authoritative.";

    /** Pricing markets the platform keeps rates for. Bahrain, Jordan, Lebanon and Yemen are priced as "Rest of Middle East". */
    public enum Market { IN, AE, SA, KW, OM, QA, IQ, REST_OF_MIDDLE_EAST, OTHER }

    /** Categories a rate can be entered for (Meta's pricing_analytics names). Webhook categories outside this list are kept as received, without a rate. */
    public enum Category { MARKETING, MARKETING_LITE, UTILITY, AUTHENTICATION, AUTHENTICATION_INTERNATIONAL, SERVICE, REFERRAL_CONVERSION }

    /** Calling code to market; three-digit codes are tried before the two-digit one. */
    private static final Map<String, Market> CALLING_CODES = new LinkedHashMap<>();

    static {
        CALLING_CODES.put("971", Market.AE);
        CALLING_CODES.put("966", Market.SA);
        CALLING_CODES.put("965", Market.KW);
        CALLING_CODES.put("968", Market.OM);
        CALLING_CODES.put("974", Market.QA);
        CALLING_CODES.put("964", Market.IQ);
        CALLING_CODES.put("973", Market.REST_OF_MIDDLE_EAST); // Bahrain
        CALLING_CODES.put("962", Market.REST_OF_MIDDLE_EAST); // Jordan
        CALLING_CODES.put("961", Market.REST_OF_MIDDLE_EAST); // Lebanon
        CALLING_CODES.put("967", Market.REST_OF_MIDDLE_EAST); // Yemen
        CALLING_CODES.put("91", Market.IN);
    }

    private WhatsAppPricing() { }

    /** The market for a recipient's WhatsApp number (digits, as Meta sends recipient_id); null when there is no number (e.g. a BSUID). */
    public static Market marketOf(String recipient) {
        if (recipient == null) return null;
        String digits = recipient.replaceAll("[^0-9]", "");
        if (digits.length() < 6) return null;
        for (Map.Entry<String, Market> e : CALLING_CODES.entrySet()) if (digits.startsWith(e.getKey())) return e.getValue();
        return Market.OTHER;
    }

    /** Meta's category as stored: upper case, '-' as '_' ("authentication-international" = AUTHENTICATION_INTERNATIONAL). */
    public static String category(String metaCategory) {
        if (metaCategory == null || metaCategory.isBlank()) return "UNKNOWN";
        String c = metaCategory.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        return c.length() > 40 ? c.substring(0, 40) : c;
    }

    /** Meta's pricing type upper case, or null. */
    public static String type(String metaType) {
        if (metaType == null || metaType.isBlank()) return null;
        String t = metaType.trim().toUpperCase(Locale.ROOT);
        return t.length() > 40 ? t.substring(0, 40) : t;
    }

    /** Whether Meta charges for the message: type REGULAR, or billable when Meta sent no type (older payloads). */
    public static boolean chargeable(String type, Boolean billable) {
        return type != null ? "REGULAR".equals(type) : Boolean.TRUE.equals(billable);
    }

    /** A rate-card market name, or null when unknown. */
    public static Market market(String name) {
        if (name == null) return null;
        try { return Market.valueOf(name.trim().toUpperCase(Locale.ROOT)); } catch (IllegalArgumentException e) { return null; }
    }

    /** A rate-card category name (Meta's spellings accepted), or null when unknown. */
    public static Category rateCategory(String name) {
        if (name == null) return null;
        try { return Category.valueOf(category(name)); } catch (IllegalArgumentException e) { return null; }
    }
}
