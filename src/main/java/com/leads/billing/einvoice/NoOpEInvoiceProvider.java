package com.leads.billing.einvoice;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

/** The default e-invoicing provider: records SKIPPED and calls nothing. A real provider bean replaces it. */
public class NoOpEInvoiceProvider implements EInvoiceProvider {

    public static final String NAME = "none";

    @Override
    public String name() { return NAME; }

    @Override
    public Result register(Map<String, Object> invoice) {
        return Result.skipped("No e-invoicing provider is configured (IRP integration not built, Q7).");
    }

    @Override
    public Result cancel(String irn, String reason) {
        return Result.skipped("No e-invoicing provider is configured.");
    }

    @Configuration
    static class Defaults {
        @Bean
        @ConditionalOnMissingBean(EInvoiceProvider.class)
        EInvoiceProvider noOpEInvoiceProvider() { return new NoOpEInvoiceProvider(); }
    }
}
