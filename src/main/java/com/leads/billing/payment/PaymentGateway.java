package com.leads.billing.payment;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

/**
 * Module 22 P3 section 3.7 (Step 7.2 part B): the payment-gateway port. Gateway-agnostic (owner decision): an adapter
 * (later Razorpay / Cashfree for INR, Telr / PayTabs / Network International for AED) only verifies and reads its own
 * webhooks; what a payment does to an invoice is decided in {@link PaymentService}. {@link ManualGateway} is the one
 * adapter today: a FINANCE user records a bank transfer.
 * <p>{@link #parse} does local work only (signature check and parsing), never an HTTP call, because it runs before the
 * event is stored in a transaction.
 */
public interface PaymentGateway {

    enum EventType { PAYMENT_SUCCEEDED, PAYMENT_FAILED, OTHER }

    /**
     * One webhook event. {@code invoiceRef} is the reference WiseNquire gave the gateway ({@code inv_<id>}, see PaymentService.gatewayReference, or the invoice number) (the tenant is found from
     * it, never from anything else in the body); {@code paymentReference} is the gateway's payment id.
     */
    record Event(String eventId, EventType type, String invoiceRef, BigDecimal amount, String currency, String paymentReference, LocalDate paidOn) { }

    /** The signature is missing or wrong: the webhook answers 401 and nothing is stored. */
    class InvalidSignature extends RuntimeException {
        public InvalidSignature(String message) { super(message); }
    }

    /** The provider key in {@code /billing/webhook/{provider}} and in invoice_payments.provider (lower case). */
    String provider();

    /** Whether this gateway sends webhooks ({@code false}: the webhook path answers 404). */
    boolean acceptsWebhooks();

    /**
     * Verifies the signature over the raw body and reads the event.
     *
     * @param headers request headers, names in lower case
     * @throws InvalidSignature when the signature is missing or does not match
     */
    Event parse(Map<String, String> headers, byte[] body);
}
