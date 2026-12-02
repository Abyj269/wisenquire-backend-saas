package com.leads.exception;

/**
 * Thrown when a call to Meta's WhatsApp Cloud (Graph) API fails — invalid
 * token, bad phone number id, template rejected, network/timeout, etc. The
 * message is the human-readable reason surfaced back to the UI.
 * <p>
 * Module 11 P3: {@link #getMetaCode()} / {@link #getMetaSubcode()} carry Meta's {@code error.code} and
 * {@code error.error_subcode} when Meta answered with an error body (null for network errors), so callers can
 * tell an expired token (190) from a removed permission (10, 200, 131005) and the API can return
 * {@code details.metaCode} (D12).
 */
public class WhatsAppApiException extends RuntimeException {

    private final Integer metaCode;
    private final Integer metaSubcode;

    public WhatsAppApiException(String message) {
        this(message, null, null, null);
    }

    public WhatsAppApiException(String message, Throwable cause) {
        this(message, cause, null, null);
    }

    public WhatsAppApiException(String message, Throwable cause, Integer metaCode, Integer metaSubcode) {
        super(message, cause);
        this.metaCode = metaCode;
        this.metaSubcode = metaSubcode;
    }

    public Integer getMetaCode() { return metaCode; }

    public Integer getMetaSubcode() { return metaSubcode; }
}
