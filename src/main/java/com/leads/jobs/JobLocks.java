package com.leads.jobs;

/**
 * ShedLock lock names (01 Part B item 7). Constants because annotations need compile-time strings;
 * {@link ScheduledJob} is the code-owned enum that uses them.
 */
public final class JobLocks {
    public static final String ADS_SYNC = "ads-sync";
    public static final String BROADCAST_SCHEDULER = "broadcast-scheduler";
    public static final String BROADCAST_RECOVERY = "broadcast-recovery";
    public static final String EMAIL_OUTBOX = "email-outbox";
    public static final String TENANT_EXPORT = "tenant-export";
    public static final String TENANT_LIFECYCLE = "tenant-lifecycle";
    public static final String WHATSAPP_RECEIPT_RECONCILE = "whatsapp-receipt-reconcile";
    public static final String WHATSAPP_RECEIPT_CLEANUP = "whatsapp-receipt-cleanup";
    public static final String WHATSAPP_CREDENTIAL_MIGRATION = "whatsapp-credential-migration";
    public static final String TENANT_KEY_REENCRYPT = "tenant-key-reencrypt";
    public static final String WHATSAPP_TOKEN_HEALTH = "whatsapp-token-health";
    public static final String WHATSAPP_COST_ACTUALS = "whatsapp-cost-actuals";
    public static final String WHATSAPP_COST_ALERTS = "whatsapp-cost-alerts";
    public static final String BILLING_MONTHLY_INVOICES = "billing-monthly-invoices";
    public static final String BILLING_REMINDERS = "billing-reminders";
    public static final String TENANT_LOGO_MIGRATION = "tenant-logo-migration";

    private JobLocks() { }
}
