package com.leads.whatsapp;

/**
 * Module 11 P3: Meta Graph error codes that matter for a tenant's own (BYO) WhatsApp connection, with a short,
 * actionable message. Codes from Meta's Cloud API error-code reference (checked 2026-12-02).
 */
public final class MetaErrors {

    public static final int TOKEN_EXPIRED = 190;
    public static final int PERMISSION_DENIED = 10;
    public static final int NO_TOKEN_OR_ASSET_ACCESS = 200;
    public static final int ACCESS_DENIED = 131005;
    public static final int INVALID_PARAMETER = 100;
    public static final int ACCOUNT_RESTRICTED = 131031;
    public static final int NOT_REGISTERED = 133010;
    public static final int RATE_LIMITED = 80007;

    private MetaErrors() { }

    /** The token status a Meta error code means, or null when it says nothing about the token. */
    public static TokenStatus tokenStatusFor(Integer code) {
        if (code == null) return null;
        return switch (code) {
            case TOKEN_EXPIRED -> TokenStatus.EXPIRED;
            case PERMISSION_DENIED, NO_TOKEN_OR_ASSET_ACCESS, ACCESS_DENIED -> TokenStatus.REVOKED;
            default -> null;
        };
    }

    /** A short, actionable message for the code, with Meta's own text after it; Meta's text alone for other codes. */
    public static String describe(Integer code, String metaMessage) {
        String action = code == null ? null : switch (code) {
            case TOKEN_EXPIRED -> "The access token has expired or is no longer valid. Create a permanent system-user token in Meta "
                    + "Business Settings and enter it under WhatsApp Setup.";
            case PERMISSION_DENIED, ACCESS_DENIED -> "The access token no longer has the permission needed. Give the system user the "
                    + "whatsapp_business_messaging and whatsapp_business_management permissions and enter a new token.";
            case NO_TOKEN_OR_ASSET_ACCESS -> "The access token cannot use this WhatsApp account. In Meta Business Settings, give the system "
                    + "user access to the WhatsApp account and the app, then enter a new token.";
            case INVALID_PARAMETER -> "Meta did not accept a value. Check the Phone Number ID and WhatsApp Business Account ID.";
            case ACCOUNT_RESTRICTED -> "Meta has restricted or locked this WhatsApp Business Account. Check it in WhatsApp Manager.";
            case NOT_REGISTERED -> "This phone number is not registered on the WhatsApp Business Platform yet. Register it in Meta first.";
            case RATE_LIMITED -> "Meta's rate limit for this WhatsApp Business Account was reached. Try again in a few minutes.";
            default -> null;
        };
        if (action == null) return metaMessage;
        return metaMessage == null || metaMessage.isBlank() ? action : action + " (Meta: " + metaMessage + ")";
    }

    /** Stored in whatsapp_configurations.token_status. */
    public enum TokenStatus { OK, EXPIRING, EXPIRED, REVOKED, UNKNOWN }
}
