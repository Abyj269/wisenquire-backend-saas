package com.leads.entitlement;

/**
 * D7 catalogue of metered plan limits. Code-owned. {@code key} is the value used in
 * {@code details.metric} of an ENTITLEMENT_LIMIT error (D12) and, later, in plan data (module 22).
 */
public enum Metric {
    USERS("users"),
    COMPANIES("companies"),
    BRANCHES("branches"),
    WHATSAPP_NUMBERS("whatsapp_numbers"),
    AUTOMATIONS("automations"),
    BROADCASTS_PER_MONTH("broadcasts_per_month"),
    STORAGE_MB("storage_mb"),
    /** Module 20 (trial): template messages a day, in the company's timezone (a template opens a business-initiated conversation). */
    WA_BUSINESS_INITIATED_PER_DAY("wa_business_initiated_per_day"),
    /** Module 22 (Step 7.1): broadcast recipients a month (metered: consume/release). */
    BROADCAST_RECIPIENTS_MONTH("broadcast_recipients_month"),
    /** Scheduled or sending broadcasts at the same time. */
    BROADCAST_ACTIVE_PER_ORG("broadcast_active_per_org"),
    /** AI tokens a month (metered). */
    AI_TOKENS_MONTH("ai_tokens_month"),
    /** Active ad-account connections. */
    AD_CONNECTIONS("ad_connections"),
    /** Module 06 P3 (Step 7.6): leads created this month, counted live per company month (company timezone, D15). */
    LEADS_PER_MONTH("leads_per_month");

    /** Metered limits are counted in usage_counters (consume/release); the others are counted live from the data. */
    public boolean metered() {
        return this == BROADCAST_RECIPIENTS_MONTH || this == AI_TOKENS_MONTH || this == BROADCASTS_PER_MONTH || this == STORAGE_MB;
    }

    /** Monthly counters reset each calendar month (the company's timezone); the others never reset. */
    public boolean monthly() {
        return this == BROADCAST_RECIPIENTS_MONTH || this == AI_TOKENS_MONTH || this == BROADCASTS_PER_MONTH;
    }

    public static java.util.Optional<Metric> byKey(String key) {
        for (Metric m : values()) if (m.key.equals(key)) return java.util.Optional.of(m);
        return java.util.Optional.empty();
    }

    public final String key;

    Metric(String key) { this.key = key; }
}
