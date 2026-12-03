package com.leads.mail;

import java.util.List;

/**
 * Module 02 P2 item 4: every transactional email the app can send (code-owned, never free text). Each has
 * {@code templates/email/<file>.html} and {@code .txt}; {@link #variables} are the names the templates read.
 * OTP, PASSWORD_RESET, INVITE and the lifecycle emails (module 03) are sent today; the others are ready for signup (20) and billing (22).
 */
public enum MailTemplate {
    OTP("otp", "Your login verification code", List.of("code", "minutes")),
    VERIFY_EMAIL("verify-email", "Confirm your email address", List.of("link", "minutes")),
    INVITE("invite", "You have been invited to join your team", List.of("inviterName", "organizationName", "link")),
    PASSWORD_RESET("password-reset", "Reset your password", List.of("link", "minutes")),
    TRIAL_EXPIRING("trial-expiring", "Your trial ends soon", List.of("organizationName", "daysLeft", "link")),
    PAYMENT_FAILED("payment-failed", "Your payment did not go through", List.of("organizationName", "amount", "link")),
    INVOICE_ISSUED("invoice-issued", "Your invoice is ready", List.of("organizationName", "invoiceNumber", "amount", "link")),
    /** Module 03 P2: the tenant-lifecycle job (trial ended, suspended after an overdue payment, closed before the purge). */
    TRIAL_ENDED("trial-ended", "Your trial has ended", List.of("organizationName", "closeDate", "link")),
    ACCOUNT_SUSPENDED("account-suspended", "Your account is suspended", List.of("organizationName", "link")),
    ACCOUNT_CANCELLED("account-cancelled", "Your account is closed", List.of("organizationName", "purgeDate", "link")),
    /** Module 20 (Step 6.9a): someone signed up with an email that already has an account (the page never says so). */
    ACCOUNT_EXISTS("account-exists", "You already have an account", List.of("link")),
    /** Module 11 P3 (Step 7.4): a WhatsApp number's token expired or lost its permission (at most once a day per number). */
    WHATSAPP_TOKEN_PROBLEM("whatsapp-token-problem", "Your WhatsApp connection needs attention", List.of("organizationName", "phoneNumber", "branchName", "problem", "link")),
    /** Module 23 P3 (Step 7.5): the month-to-date WhatsApp cost estimate of a company passed its alert threshold (once a month). */
    WHATSAPP_COST_ALERT("whatsapp-cost-alert", "Your WhatsApp costs passed your alert amount", List.of("organizationName", "companyName", "month", "estimate", "threshold", "link")),
    /** Module 22 P3 (Step 7.2 part B): an issued invoice is due soon, due today or overdue (D-3, D0, D+3, D+7; once each). */
    INVOICE_REMINDER("invoice-reminder", "Invoice payment reminder", List.of("organizationName", "invoiceNumber", "amount", "dueDate", "status", "link"));

    public final String file;
    public final String subject;
    public final List<String> variables;

    MailTemplate(String file, String subject, List<String> variables) {
        this.file = file;
        this.subject = subject;
        this.variables = variables;
    }
}
