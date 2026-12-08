package com.leads.flags;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.Optional;

/**
 * D13: every feature flag, code-owned (CLAUDE.md rule 5: never free text). The rows in
 * {@code feature_flags} (V52) must match this enum exactly; {@code FeatureFlagsIT} checks it.
 * <p>
 * Flags are operational and platform-controlled; they are not plan entitlements (D7).
 * {@code exposed} = returned by {@code GET /me/feature-flags} for the frontend.
 * Every flag has an owner and an expiry: remove it once it has been at 100% for 2 weeks.
 * {@code FeatureFlagHygieneTest} warns in CI about expired flags.
 */
public enum FeatureFlag {
    ERRORS_UNIFORM_NOT_FOUND("errors.uniform_not_found", false, "module-01", "2027-06-30"),
    /** Step 5.3 (FE): global D12 error UI (403 toast, retry countdown, tenant-state pages, upgrade modal). */
    ERRORS_UI_HANDLER("errors.ui_handler", true, "module-01", "2027-06-30"),
    /** Module 03 P1 (D15): companies limited to the 7 year-1 timezones (backend + frontend list). */
    /** Module 03 P4 (V115, Step 8.1): logos in object storage, served by URL. Default OFF = base64 logos as before. */
    TENANT_LOGO_STORAGE("tenant.logo_storage", true, "module-03", "2027-12-31"),
    TENANT_TIMEZONE_ALLOWLIST("tenant.timezone_allowlist", true, "module-03", "2027-12-31"),
    /** Module 03 P2 (V67): users join only by invitation; POST /tenant/users refuses a typed password. Default OFF = as before. */
    TENANT_INVITES_ONLY("tenant.invites_only", true, "module-03", "2027-12-31"),
    /** Module 04 P1 (F-12, V110): lead settings writes need company-wide scope. Default OFF = branch-level editors keep their rights. */
    LEAD_SETTINGS_COMPANY_WIDE_WRITES("lead_settings.company_wide_writes", true, "module-04", "2027-12-31"),
    /** Module 05 P1 (F-12, V111): product catalogue writes need company-wide scope. Default OFF = branch-level editors keep their rights. */
    PRODUCTS_COMPANY_WIDE_WRITES("products.company_wide_writes", true, "module-05", "2027-12-31"),
    /** Module 09 P1 (F-12, V112): delivery-settings writes need company-wide scope. Default OFF = branch-level editors keep their rights. */
    DELIVERY_SETTINGS_COMPANY_WIDE_WRITES("delivery_settings.company_wide_writes", true, "module-09", "2027-12-31"),
    /** Module 06 P1 (V70/V71): new lead/quotation/delivery numbers carry the company's random code, not its internal id. Default OFF = old format. */
    DOCUMENTS_COMPANY_CODE_PREFIX("documents.company_code_prefix", false, "module-06", "2027-12-31"),
    OWN_SCOPE_ENFORCED("own_scope.enforced", true, "module-01", "2027-12-31"),
    OWN_SCOPE_INCLUDE_UNASSIGNED("own_scope.include_unassigned", true, "module-01", "2027-12-31"),
    /** Module 07 P1 (V73): with own_scope.enforced, a customer is also visible through a chat assigned to me. Default OFF until module 12 P1. */
    OWN_SCOPE_CUSTOMER_VIA_CHATS("own_scope.customer_via_chats", false, "module-07", "2027-12-31"),
    AUTH_SUBJECT_USER_ID("auth.subject_user_id", false, "module-02", "2027-06-30"),
    AUTH_REFRESH_TOKENS("auth.refresh_tokens", true, "module-02", "2027-06-30"),
    BROADCAST_CHUNKED_TX("broadcast.chunked_tx", false, "module-16", "2027-06-30"),
    BROADCAST_QUEUE_V2("broadcast.queue_v2", false, "module-16", "2027-12-31"),
    /** Module 18 P1 (S3-b): AI calls run with no DB transaction or usage-counter lock open during the provider call. */
    AI_SHORT_TRANSACTIONS("ai.short_transactions", false, "module-18", "2027-06-30"),
    WEBHOOK_ASYNC_INBOX("webhook.async_inbox", false, "module-12", "2027-12-31"),
    REPORTS_SQL_V2("reports.sql_v2", false, "module-10", "2027-12-31"),
    /** Module 21 P2 (V92): platform realm (/platform/** login with TOTP, impersonation). Platform-wide; default OFF = /platform/** is 404. */
    PLATFORM_REALM("platform.realm", false, "module-21", "2027-12-31"),
    /** Module 21 P3 (V120): console values in platform_settings take effect. Default OFF = only the server environment values, as before. */
    PLATFORM_SETTINGS_DB("platform.settings_db", false, "module-21", "2028-06-30"),
    SIGNUP_PUBLIC("signup.public", true, "module-20", "2028-06-30"),
    /** Module 20 P2 (V89): the confirmed trial limits for TRIAL orgs; on per org for self-signups. Default OFF = no limits, as before. */
    ENTITLEMENTS_TRIAL_LIMITS("entitlements.trial_limits", false, "module-20", "2028-06-30"),
    /** Module 11 P2 (V77): credentials encrypted with the organization's own data key (v2). Default OFF = shared key (v1), as before. */
    CRYPTO_TENANT_KEYS("crypto.tenant_keys", false, "module-11", "2028-06-30"),
    /** Module 11 P3 (V78): server-generated verify token, Meta check on save, default verify token refused. Default OFF = as before. */
    WA_BYO_SETUP("wa.byo_setup", true, "module-11", "2028-06-30"),
    /** Module 11 P3 (V78): daily token health check and admin emails for expired or revoked WhatsApp tokens. Default OFF = no checks. */
    WA_TOKEN_HEALTH("wa.token_health", true, "module-11", "2028-06-30"),
    /** Module 23 P3 (V105): capture of Meta's per-message pricing, estimates and the WhatsApp cost views. Default OFF = nothing captured, views empty. */
    WA_COST_DISPLAY("wa.cost_display", true, "module-23", "2028-06-30"),
    /** Module 23 P3 (V107): the tenant-set monthly limit on business-initiated sends (WhatsAppSendLimit). Default OFF = never checked. */
    WA_TENANT_SEND_LIMIT("wa.tenant_send_limit", true, "module-23", "2028-06-30"),
    /** Module 23 P3 (V107): daily sync of actual costs from Meta's pricing analytics with the tenant's own token. Default OFF = estimates only. */
    WA_COST_ACTUALS_SYNC("wa.cost_actuals_sync", true, "module-23", "2028-06-30"),
    BILLING_ENFORCE("billing.enforce", true, "module-22", "2028-06-30"),
    BILLING_EINVOICE("billing.einvoice", true, "module-22", "2028-06-30"),
    /** Module 22 P3 (V98, Step 7.2): issuing invoices and credit notes. Default OFF = drafts only, nothing is numbered or issued. */
    BILLING_INVOICING("billing.invoicing", false, "module-22", "2028-06-30"),
    /** Module 22 P3 (V102, Step 7.2 part B): unpaid invoices / failed payments move the organization to PAST_DUE. Default OFF = reminders only. */
    BILLING_DUNNING("billing.dunning", false, "module-22", "2028-06-30"),
    /** Module 22 P3 (V103, owner 2026-12-07): tenants choose a plan and pay its invoice by bank transfer / UPI. Default OFF = platform changes plans. */
    BILLING_MANUAL_CHECKOUT("billing.manual_checkout", true, "module-22", "2028-06-30"),
    BRANDING_RUNTIME("branding.runtime", true, "module-24", "2028-06-30");

    public final String key;
    public final boolean exposed;
    public final String owner;
    public final LocalDate expiresAt;

    FeatureFlag(String key, boolean exposed, String owner, String expiresAt) {
        this.key = key;
        this.exposed = exposed;
        this.owner = owner;
        this.expiresAt = LocalDate.parse(expiresAt);
    }

    public static Optional<FeatureFlag> byKey(String key) {
        return Arrays.stream(values()).filter(f -> f.key.equals(key)).findFirst();
    }
}
