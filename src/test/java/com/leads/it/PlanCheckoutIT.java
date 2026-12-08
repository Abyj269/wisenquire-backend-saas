package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.entitlement.PlanEntitlements;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.User;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Module 22 manual checkout (owner 2026-12-07, V103): the tenant chooses a plan, gets its invoice with the issuing
 * entity's bank / UPI details, pays outside the app and enters the reference; FINANCE records the payment, and the
 * plan starts on the payment day (an ended trial becomes ACTIVE). A new choice or a cancel voids the unpaid invoice.
 * Disposable organizations only; STARTER and GROWTH are published for the test and put back as drafts afterwards.
 */
class PlanCheckoutIT extends AbstractIntegrationTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder encoder;
    @Autowired Clock clock;
    @Autowired FeatureFlags flags;
    @Autowired PlanEntitlements entitlements;
    @Autowired JwtTokenProvider jwt;
    @Autowired EntityManager em;

    private String finance;
    private final List<Long> orgs = new ArrayList<>();
    private Map<String, Object> drafts;

    @BeforeEach
    void setUp() throws Exception {
        PlatformTestSupport platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        finance = platform.token(platform.user("FINANCE", true));
        drafts = new HashMap<>();
        for (Map<String, Object> p : jdbc.queryForList("SELECT code, is_draft + 0 AS d FROM plans WHERE code IN ('STARTER', 'GROWTH')"))
            drafts.put((String) p.get("code"), p.get("d"));
        jdbc.update("UPDATE plans SET is_draft = b'0' WHERE code IN ('STARTER', 'GROWTH')");
    }

    @AfterEach
    void cleanUp() {
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
        drafts.forEach((code, d) -> jdbc.update("UPDATE plans SET is_draft = ? WHERE code = ?", ((Number) d).intValue() == 1, code));
        for (Long o : orgs) {
            flags.clearOverride(FeatureFlag.BILLING_INVOICING, o);
            flags.clearOverride(FeatureFlag.BILLING_MANUAL_CHECKOUT, o);
        }
        entitlements.evictAll();
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private MvcResult platform(MockHttpServletRequestBuilder b, Object body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b).header("Authorization", "Bearer " + finance);
        if (body != null) b = b.contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn();
    }

    private MvcResult tenant(MockHttpServletRequestBuilder b, long userId, Object body) throws Exception {
        String token = fixture.inTx(() -> jwt.generateToken(em.find(User.class, userId)));
        b = b.header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn();
    }

    private JsonNode ok(MvcResult r) throws Exception {
        int s = r.getResponse().getStatus();
        assertTrue(s >= 200 && s < 300, s + " " + r.getResponse().getContentAsString());
        return json.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode read(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8)); }

    private static int status(MvcResult r) { return r.getResponse().getStatus(); }

    private long entity() throws Exception {
        String code = "ITK" + (System.nanoTime() % 100_000_000);
        Map<String, Object> body = new HashMap<>(Map.of("code", code, "country", "IN", "legalName", "IT checkout entity", "addressLines", "IT street 1",
                "defaultCurrency", "INR", "timezone", "Asia/Kolkata", "invoiceSeriesPrefix", "CHK/", "creditNoteSeriesPrefix", "CCN/",
                "numberingPeriod", "FINANCIAL_YEAR", "taxId", "29AAAAA0000A1ZY"));
        body.put("stateCode", "29");
        long id = ok(platform(post("/platform/billing/issuing-entities"), body)).get("id").asLong();
        ok(platform(put("/platform/billing/issuing-entities/{id}/payment-details", id), Map.of("bankName", "IT Bank", "bankAccountNumber", "000011112222",
                "bankIfsc", "hdfc0001234", "upiId", "wisenquire@upi", "paymentNote", "Quote the invoice number")));
        return id;
    }

    /** A disposable org billed by {@code entity}, with invoicing and manual checkout on; status TRIAL, trial ended yesterday. */
    private Map<String, Long> org(long entity, boolean checkout) throws Exception {
        Map<String, Long> d = fixture.disposableOrg("chk");
        long org = d.get("org");
        orgs.add(org);
        flags.setOverride(FeatureFlag.BILLING_INVOICING, org, true, "it", "invoicing");
        if (checkout) flags.setOverride(FeatureFlag.BILLING_MANUAL_CHECKOUT, org, true, "it", "checkout");
        ok(platform(put("/platform/billing/profiles/{org}", org), Map.of("legalName", "IT Buyer " + org, "country", "IN", "stateCode", "29",
                "address", "IT road 2", "issuingEntityId", entity)));
        jdbc.update("UPDATE organizations SET status = 'TRIAL', trial_ends_at = ?, status_changed_at = NOW(6) WHERE id = ?",
                LocalDateTime.now(clock).minusDays(1), org);
        entitlements.evict(org);
        return d;
    }

    private MvcResult choose(Map<String, Long> d, String plan, String cycle) throws Exception {
        return tenant(post("/billing/plan-requests").param("organizationId", String.valueOf(d.get("org"))), d.get("admin"),
                Map.of("planCode", plan, "billingCycle", cycle));
    }

    private String invoiceStatus(long id) { return jdbc.queryForObject("SELECT status FROM invoices WHERE id = ?", String.class, id); }

    private String requestStatus(long id) { return jdbc.queryForObject("SELECT status FROM plan_requests WHERE id = ?", String.class, id); }

    // ------------------------------------------------------------------------------------------------ tests

    @Test
    void endedTrialChoosesAPlanPaysAndBecomesActiveOnThatPlan() throws Exception {
        long entity = entity();
        Map<String, Long> d = org(entity, true);
        long org = d.get("org");

        // The plans list tells the page that manual checkout is on.
        assertTrue(ok(tenant(get("/billing/plans").param("organizationId", String.valueOf(org)), d.get("admin"), null)).get("manualCheckout").asBoolean());

        // An ended trial may still choose (the status policy would refuse an ordinary write with 402).
        JsonNode cur = ok(choose(d, "growth", "monthly"));
        JsonNode req = cur.get("request");
        assertEquals("REQUESTED", req.get("status").asText());
        assertEquals("GROWTH", req.get("planCode").asText());
        assertEquals("MONTHLY", req.get("billingCycle").asText());
        JsonNode inv = req.get("invoice");
        long invoiceId = inv.get("id").asLong();
        assertEquals("ISSUED", inv.get("status").asText());
        assertEquals(0, new BigDecimal("3999.00").compareTo(inv.get("netTotal").decimalValue()));
        assertTrue(inv.get("grossTotal").decimalValue().compareTo(inv.get("netTotal").decimalValue()) > 0, "GST added");
        assertEquals("wisenquire@upi", cur.get("paymentDetails").get("upiId").asText());
        assertEquals("HDFC0001234", cur.get("paymentDetails").get("ifsc").asText());
        assertTrue(cur.get("paymentDetails").get("configured").asBoolean());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM invoice_lines WHERE invoice_id = ? AND description LIKE 'WiseNquire Growth plan (monthly)%'",
                Integer.class, invoiceId));

        // The plan does not change before the payment.
        assertNotEquals("GROWTH", entitlements.resolve(org).planCode());

        // The tenant enters its UTR; FINANCE sees it in the plan-requests list.
        JsonNode withRef = ok(tenant(post("/billing/plan-requests/current/reference").param("organizationId", String.valueOf(org)), d.get("admin"),
                Map.of("reference", "UTR998877")));
        assertEquals("UTR998877", withRef.get("request").get("paymentReference").asText());
        JsonNode list = ok(platform(get("/platform/billing/plan-requests").param("organizationId", String.valueOf(org)), null));
        assertEquals(1, list.size());
        assertEquals("UTR998877", list.get(0).get("paymentReference").asText());
        assertEquals(invoiceId, list.get(0).get("invoiceId").asLong());

        // The PDF of the unpaid invoice renders (with the "How to pay" block).
        assertEquals(200, status(tenant(get("/billing/invoices/{id}/pdf", invoiceId), d.get("admin"), null)));

        // FINANCE records the full payment: the plan starts today (issuing entity's calendar), TRIAL -> ACTIVE.
        ok(platform(post("/platform/billing/invoices/{id}/payments", invoiceId), Map.of("amount", inv.get("grossTotal").decimalValue(),
                "currency", "INR", "reference", "UTR998877")));
        LocalDate today = LocalDate.now(clock.withZone(IST));
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT status FROM organizations WHERE id = ?", String.class, org));
        assertEquals("GROWTH", entitlements.resolve(org).planCode());
        Map<String, Object> sub = jdbc.queryForMap("SELECT s.status, s.billing_cycle, s.next_invoice_on, p.code FROM subscriptions s JOIN plans p ON p.id = s.plan_id "
                + "WHERE s.organization_id = ?", org);
        assertEquals("ACTIVE", sub.get("status"));
        assertEquals("MONTHLY", sub.get("billing_cycle"));
        assertEquals(today.plusMonths(1), ((Date) sub.get("next_invoice_on")).toLocalDate());
        Map<String, Object> invRow = jdbc.queryForMap("SELECT status, billing_period_start, billing_period_end FROM invoices WHERE id = ?", invoiceId);
        assertEquals("PAID", invRow.get("status"));
        assertEquals(today, ((Date) invRow.get("billing_period_start")).toLocalDate());
        assertEquals(today.plusMonths(1).minusDays(1), ((Date) invRow.get("billing_period_end")).toLocalDate());
        assertEquals("PAID", requestStatus(req.get("id").asLong()));

        // Nothing is open any more; the tenant can write again.
        assertTrue(ok(tenant(get("/billing/plan-requests/current").param("organizationId", String.valueOf(org)), d.get("admin"), null)).get("request").isNull());
        assertEquals(409, status(choose(d, "GROWTH", "YEARLY")), "already the plan");
    }

    @Test
    void aNewChoiceSupersedesAndACancelVoidsTheUnpaidInvoice() throws Exception {
        long entity = entity();
        Map<String, Long> d = org(entity, true);
        long org = d.get("org");

        JsonNode first = ok(choose(d, "STARTER", "MONTHLY")).get("request");
        JsonNode second = ok(choose(d, "GROWTH", "YEARLY")).get("request");
        assertEquals("VOID", invoiceStatus(first.get("invoice").get("id").asLong()));
        assertEquals("SUPERSEDED", requestStatus(first.get("id").asLong()));
        assertEquals("ISSUED", invoiceStatus(second.get("invoice").get("id").asLong()));
        assertEquals(0, new BigDecimal("39990.00").compareTo(second.get("invoice").get("netTotal").decimalValue()));

        JsonNode afterCancel = ok(tenant(delete("/billing/plan-requests/current").param("organizationId", String.valueOf(org)), d.get("admin"), null));
        assertTrue(afterCancel.get("request").isNull());
        assertEquals("VOID", invoiceStatus(second.get("invoice").get("id").asLong()));
        assertEquals("CANCELLED", requestStatus(second.get("id").asLong()));
        assertEquals("TRIAL", jdbc.queryForObject("SELECT status FROM organizations WHERE id = ?", String.class, org));

        assertEquals(404, status(tenant(delete("/billing/plan-requests/current").param("organizationId", String.valueOf(org)), d.get("admin"), null)));
        assertEquals(404, status(tenant(post("/billing/plan-requests/current/reference").param("organizationId", String.valueOf(org)), d.get("admin"),
                Map.of("reference", "UTR1"))));
    }

    @Test
    void aPartlyPaidPlanInvoiceCannotBeReplacedAndTheRequestStaysOpen() throws Exception {
        long entity = entity();
        Map<String, Long> d = org(entity, true);
        JsonNode req = ok(choose(d, "STARTER", "MONTHLY")).get("request");
        long invoiceId = req.get("invoice").get("id").asLong();
        ok(platform(post("/platform/billing/invoices/{id}/payments", invoiceId), Map.of("amount", new BigDecimal("100.00"), "currency", "INR", "reference", "part")));
        assertEquals("REQUESTED", requestStatus(req.get("id").asLong()));
        assertEquals(409, status(choose(d, "GROWTH", "MONTHLY")));
        assertEquals("REQUESTED", requestStatus(req.get("id").asLong()));
    }

    @Test
    void refusals() throws Exception {
        long entity = entity();

        // Flag off: 404 FEATURE_DISABLED, nothing issued; the plans list says so.
        Map<String, Long> off = org(entity, false);
        MvcResult r = choose(off, "GROWTH", "MONTHLY");
        assertEquals(404, status(r));
        assertEquals("FEATURE_DISABLED", read(r).get("code").asText());
        assertFalse(ok(tenant(get("/billing/plans").param("organizationId", String.valueOf(off.get("org"))), off.get("admin"), null)).get("manualCheckout").asBoolean());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM plan_requests WHERE organization_id = ?", Integer.class, off.get("org")));

        Map<String, Long> d = org(entity, true);
        assertEquals(400, status(choose(d, "GROWTH", "WEEKLY")));
        assertEquals(404, status(choose(d, "BUSINESS", "MONTHLY")), "still a draft");
        assertEquals(404, status(choose(d, "TRIAL", "MONTHLY")), "not for sale");
        assertEquals(400, status(tenant(post("/billing/plan-requests/current/reference").param("organizationId", String.valueOf(d.get("org"))), d.get("admin"),
                Map.of("reference", "x"))));

        // Only the org admin chooses; the OWN agent of the same org is refused by @PreAuthorize.
        assertEquals(403, status(tenant(post("/billing/plan-requests").param("organizationId", String.valueOf(d.get("org"))), d.get("agent"),
                Map.of("planCode", "GROWTH", "billingCycle", "MONTHLY"))));

        // Payment details are validated.
        assertEquals(400, status(platform(put("/platform/billing/issuing-entities/{id}/payment-details", entity), Map.of("bankIfsc", "HDFC123"))));
        assertEquals(400, status(platform(put("/platform/billing/issuing-entities/{id}/payment-details", entity), Map.of("upiId", "no-at-sign"))));
        assertEquals(404, status(platform(put("/platform/billing/issuing-entities/{id}/payment-details", 999_999_999L), Map.of())));
    }
}
