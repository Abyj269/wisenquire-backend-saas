package com.leads.billing.einvoice;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * Module 22 P3 section 3.6 (Step 7.2 part B): the India e-invoicing port (IRN from the IRP, usually through a GSP).
 * Only {@link NoOpEInvoiceProvider} exists: the IRP / GSP integration is built only if the owner confirms e-invoicing
 * applies (aggregate turnover above Rs 5 crore in any year since FY 2017-18, Q7). A real provider makes HTTP calls, so
 * it is always called with no transaction open ({@link EInvoiceService}).
 */
public interface EInvoiceProvider {

    /** REGISTERED with the IRP; SKIPPED by the no-op provider; FAILED with an error (retried on the next issue call). */
    enum Status { REGISTERED, SKIPPED, FAILED, CANCELLED }

    record Result(Status status, String irn, String ackNo, LocalDateTime ackDate, String signedQrCode, String error) {
        public static Result skipped(String why) { return new Result(Status.SKIPPED, null, null, null, null, why); }
    }

    String name();

    /** Registers an issued invoice (its stored row, lines included under "lines"). */
    Result register(Map<String, Object> invoice);

    /** Cancels an IRN (within the IRP's 24-hour window). */
    Result cancel(String irn, String reason);
}
