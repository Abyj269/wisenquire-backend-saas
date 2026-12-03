package com.leads.it.fixture;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.billing.payment.PaymentGateway;
import org.springframework.boot.test.context.TestComponent;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Map;

/**
 * Step 7.2 part B: a signed test gateway (provider {@code it-gateway}) for the webhook tests, standing in for a real
 * adapter. Header {@code X-IT-Signature: sha256=<hex HMAC-SHA256 of the raw body>}; body
 * {@code {"id","type","invoice","amount","currency","payment","paidOn"}}. Test code only.
 */
@TestComponent
public class TestPaymentGateway implements PaymentGateway {

    public static final String PROVIDER = "it-gateway";
    public static final String SECRET = "it-webhook-secret";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String provider() { return PROVIDER; }

    @Override
    public boolean acceptsWebhooks() { return true; }

    public static String sign(byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Event parse(Map<String, String> headers, byte[] body) {
        String given = headers.get("x-it-signature");
        if (given == null || !MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), sign(body).getBytes(StandardCharsets.UTF_8)))
            throw new InvalidSignature("bad signature");
        try {
            JsonNode n = JSON.readTree(body);
            return new Event(n.path("id").asText(null), EventType.valueOf(n.path("type").asText("OTHER")), n.path("invoice").asText(null),
                    n.hasNonNull("amount") ? new BigDecimal(n.get("amount").asText()) : null, n.path("currency").asText(null), n.path("payment").asText(null),
                    n.hasNonNull("paidOn") ? LocalDate.parse(n.get("paidOn").asText()) : null);
        } catch (Exception e) {
            throw new IllegalArgumentException("unreadable test event", e);
        }
    }
}
