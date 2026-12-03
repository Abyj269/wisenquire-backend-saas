package com.leads.billing.payment;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Module 22 P3 section 3.7 (Step 7.2 part B): payment-gateway webhooks. Public (no JWT): authenticated only by the
 * gateway's signature over the raw body; stored once per (provider, event id). The tenant is found from the invoice the
 * gateway refers to, never from the request.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Billing webhooks", description = "Payment-gateway notifications (signature-verified, idempotent)")
public class BillingWebhookController {

    private final PaymentService payments;

    @PostMapping("/billing/webhook/{provider}")
    @Operation(summary = "A payment-gateway webhook", description = "No JWT: the provider's signature over the raw body. 200 {outcome} when stored "
            + "(APPLIED, REPLAY, IGNORED, REJECTED with the reason kept, PAST_DUE); 401 for a missing or wrong signature (nothing stored); 404 for an "
            + "unknown provider or one without webhooks; 413 above 256 KB.")
    public ResponseEntity<Map<String, Object>> webhook(@PathVariable String provider, @RequestHeader HttpHeaders headers,
                                                       @RequestBody(required = false) byte[] body) {
        Map<String, String> h = new LinkedHashMap<>();
        headers.forEach((name, values) -> { if (!values.isEmpty()) h.put(name.toLowerCase(Locale.ROOT), values.get(0)); });
        return ResponseEntity.ok(Map.of("outcome", payments.webhook(provider, h, body).name()));
    }
}
