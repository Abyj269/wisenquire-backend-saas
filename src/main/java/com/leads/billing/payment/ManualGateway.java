package com.leads.billing.payment;

import org.springframework.stereotype.Component;

import java.util.Map;

/** Bank transfers recorded by a FINANCE user ({@code POST /platform/billing/invoices/{id}/payments}); no webhooks. */
@Component
public class ManualGateway implements PaymentGateway {

    public static final String PROVIDER = "manual";

    @Override
    public String provider() { return PROVIDER; }

    @Override
    public boolean acceptsWebhooks() { return false; }

    @Override
    public Event parse(Map<String, String> headers, byte[] body) {
        throw new UnsupportedOperationException("Manual payments have no webhook.");
    }
}
