package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.billing.payment.PaymentService;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.it.fixture.TestPaymentGateway;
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
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Step 7.2 part B (module 22 P3 sections 3.6-3.7): manual payments, gateway webhooks (signature, replay), the PAST_DUE
 * <-> ACTIVE lifecycle, the monthly invoice job, reminders and dunning, and the e-invoicing port. Each test uses its own
 * issuing entity and disposable organizations.
 */
class BillingPaymentsIT extends AbstractIntegrationTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder encoder;
    @Autowired Clock clock;
    @Autowired FeatureFlags flags;

    private String finance;
    private String support;
    private final List<Long> orgs = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        PlatformTestSupport platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        finance = platform.token(platform.user("FINANCE", true));
        support = platform.token(platform.user("SUPPORT", true));
    }

    @AfterEach
    void cleanUp() {
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
        for (Long o : orgs) {
            flags.clearOverride(FeatureFlag.BILLING_INVOICING, o);
            flags.clearOverride(FeatureFlag.BILLING_DUNNING, o);
            flags.clearOverride(FeatureFlag.BILLING_EINVOICE, o);
        }
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private MvcResult call(MockHttpServletRequestBuilder b, String token, Object body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b);
        if (token != null) b = b.header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn();
    }

    private JsonNode ok(MvcResult r) throws Exception {
        int s = r.getResponse().getStatus();
        assertTrue(s >= 200 && s < 300, s + " " + r.getResponse().getContentAsString());
        return json.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private int status(MvcResult r) { return r.getResponse().getStatus(); }

    private long entity(boolean einvoice) throws Exception {
        String code = "ITP" + (System.nanoTime() % 100_000_000);
        Map<String, Object> body = new HashMap<>(Map.of("code", code, "country", "IN", "legalName", "IT payments entity", "addressLines", "IT street 1",
                "defaultCurrency", "INR", "timezone", "Asia/Kolkata", "invoiceSeriesPrefix", "PAY/", "creditNoteSeriesPrefix", "PCN/",
                "numberingPeriod", "FINANCIAL_YEAR", "taxId", "29AAAAA0000A1ZY"));
        body.put("stateCode", "29");
        body.put("einvoiceEnabled", einvoice);
        return ok(call(post("/platform/billing/issuing-entities"), finance, body)).get("id").asLong();
    }

    private long org(long entity) throws Exception {
        long org = fixture.disposableOrg("pay").get("org");
        orgs.add(org);
        flags.setOverride(FeatureFlag.BILLING_INVOICING, org, true, "it", "invoicing");
        ok(call(put("/platform/billing/profiles/{org}", org), finance, Map.of("legalName", "IT Payer " + org, "country", "IN", "stateCode", "29",
                "address", "IT road 2", "issuingEntityId", entity)));
        return org;
    }

    /** An issued invoice of 1000 + 18% GST = 1180.00 INR. */
    private JsonNode issued(long org) throws Exception {
        long draft = ok(call(post("/platform/billing/invoices"), finance, Map.of("organizationId", org,
                "lines", List.of(Map.of("description", "WiseNquire plan", "quantity", 1, "unitPrice", new BigDecimal("1000")))))).get("id").asLong();
        return ok(call(post("/platform/billing/invoices/{id}/issue", draft), finance, Map.of()));
    }

    private MvcResult pay(long invoice, String amount, String currency, String reference) throws Exception {
        return call(post("/platform/billing/invoices/{id}/payments", invoice), finance, Map.of("amount", new BigDecimal(amount), "currency", currency, "reference", reference));
    }

    private String orgStatus(long org) { return jdbc.queryForObject("SELECT status FROM organizations WHERE id = ?", String.class, org); }

    private Map<String, Object> invoiceRow(long id) { return jdbc.queryForMap("SELECT * FROM invoices WHERE id = ?", id); }

    private void subscribe(long org, String nextInvoiceOn) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("planCode", "STARTER", "status", "ACTIVE", "currency", "INR", "reason", "it billing", "billingCycle", "MONTHLY"));
        if (nextInvoiceOn != null) body.put("nextInvoiceOn", nextInvoiceOn);
        ok(call(put("/platform/tenants/{id}/subscription", org), finance, body));
    }

    private void pastDue(long org) {
        jdbc.update("UPDATE organizations SET status = 'PAST_DUE', status_changed_at = NOW(6) WHERE id = ?", org);
        jdbc.update("UPDATE subscriptions SET status = 'PAST_DUE' WHERE organization_id = ?", org);
    }

    private MvcResult webhook(String provider, Map<String, Object> event, boolean goodSignature) throws Exception {
        byte[] body = json.writeValueAsBytes(event);
        MockHttpServletRequestBuilder b = post("/billing/webhook/{p}", provider).contentType("application/json").content(body)
                .header("X-IT-Signature", goodSignature ? TestPaymentGateway.sign(body) : "sha256=" + "0".repeat(64));
        return mvc.perform(PlatformTestSupport.fromRandomIp(b)).andReturn();
    }

    private LocalDate todayIst() { return LocalDate.now(clock.withZone(IST)); }

    // ------------------------------------------------------------------------------------------------ manual payments

    @Test
    void aManualPaymentSettlesTheInvoiceAndFlipsPastDueToActive() throws Exception {
        long org = org(entity(false));
        subscribe(org, null);
        JsonNode inv = issued(org);
        long id = inv.get("id").asLong();
        pastDue(org);

        JsonNode part = ok(pay(id, "500.00", "INR", "NEFT-IT-" + id + "-1"));
        assertEquals("ISSUED", part.get("invoice_status").asText(), "a part payment leaves the invoice open");
        assertEquals("PAST_DUE", orgStatus(org), "nothing changes until the invoice is settled");

        assertEquals(400, status(pay(id, "700.00", "INR", "NEFT-IT-" + id + "-2")), "never more than is owed (680.00)");
        assertEquals(400, status(pay(id, "680.00", "AED", "NEFT-IT-" + id + "-3")), "the invoice's currency only");
        assertEquals(409, status(pay(id, "10.00", "INR", "NEFT-IT-" + id + "-1")), "one payment per reference");
        assertEquals(403, status(call(post("/platform/billing/invoices/{id}/payments", id), support, Map.of("amount", 1, "currency", "INR", "reference", "x-support"))));

        JsonNode rest = ok(pay(id, "680.00", "INR", "NEFT-IT-" + id + "-4"));
        assertEquals("PAID", rest.get("invoice_status").asText());
        assertEquals("ACTIVE", orgStatus(org), "PAST_DUE -> ACTIVE once nothing is overdue (acceptance, section 9)");
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT status FROM subscriptions WHERE organization_id = ?", String.class, org));
        assertNotNull(invoiceRow(id).get("paid_at"));
        assertEquals(409, status(pay(id, "1.00", "INR", "NEFT-IT-" + id + "-5")), "already paid");
        assertEquals(409, status(call(post("/platform/billing/invoices/{id}/void", id), finance, Map.of("reason", "paid already"))));
        assertEquals(2, ok(call(get("/platform/billing/invoices/{id}/payments", id), finance, null)).size());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE action = 'POST /platform/billing/invoices/{id}/payments' AND organization_id = ?",
                Integer.class, org));

        // A void invoice cannot be paid; the tenant sees what was paid.
        JsonNode other = issued(org);
        ok(call(post("/platform/billing/invoices/{id}/void", other.get("id").asLong()), finance, Map.of("reason", "wrong plan")));
        assertEquals(409, status(pay(other.get("id").asLong(), "10.00", "INR", "NEFT-IT-void-" + org)));
    }

    // ------------------------------------------------------------------------------------------------ webhooks

    @Test
    void webhooksAreSignedStoredOnceAndMatchedToTheInvoice() throws Exception {
        long org = org(entity(false));
        long id = issued(org).get("id").asLong();
        String ref = PaymentService.gatewayReference(id);
        String eventId = "evt_" + System.nanoTime();
        Map<String, Object> paid = Map.of("id", eventId, "type", "PAYMENT_SUCCEEDED", "invoice", ref, "amount", "1180.00", "currency", "INR", "payment", "pay_" + eventId);

        assertEquals(401, status(webhook(TestPaymentGateway.PROVIDER, paid, false)));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM payment_events WHERE event_id = ?", Integer.class, eventId), "nothing stored without a valid signature");
        assertEquals(404, status(webhook("no-such-gateway", paid, true)));
        assertEquals(404, status(webhook("manual", paid, true)), "manual payments have no webhook");

        assertEquals("APPLIED", ok(webhook(TestPaymentGateway.PROVIDER, paid, true)).get("outcome").asText());
        assertEquals("REPLAY", ok(webhook(TestPaymentGateway.PROVIDER, paid, true)).get("outcome").asText());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM invoice_payments WHERE invoice_id = ?", Integer.class, id), "a replay changes nothing");
        assertEquals("PAID", invoiceRow(id).get("status"));
        assertEquals(org, jdbc.queryForObject("SELECT organization_id FROM payment_events WHERE event_id = ?", Long.class, eventId), "tenant from the invoice");

        // Wrong amount / unknown invoice: kept with the reason, nothing applied.
        long second = issued(org).get("id").asLong();
        String e2 = "evt_" + System.nanoTime();
        assertEquals("REJECTED", ok(webhook(TestPaymentGateway.PROVIDER, Map.of("id", e2, "type", "PAYMENT_SUCCEEDED", "invoice", PaymentService.gatewayReference(second),
                "amount", "5000.00", "currency", "INR", "payment", "pay_" + e2), true)).get("outcome").asText());
        assertNotNull(jdbc.queryForObject("SELECT error FROM payment_events WHERE event_id = ?", String.class, e2));
        assertEquals("ISSUED", invoiceRow(second).get("status"));
        String e3 = "evt_" + System.nanoTime();
        assertEquals("REJECTED", ok(webhook(TestPaymentGateway.PROVIDER, Map.of("id", e3, "type", "PAYMENT_SUCCEEDED", "invoice", "inv_999999999",
                "amount", "1.00", "currency", "INR"), true)).get("outcome").asText());

        // A failed payment moves the org to PAST_DUE only with billing.dunning.
        Map<String, Object> failed = Map.of("id", "evt_f" + System.nanoTime(), "type", "PAYMENT_FAILED", "invoice", PaymentService.gatewayReference(second));
        assertEquals("IGNORED", ok(webhook(TestPaymentGateway.PROVIDER, failed, true)).get("outcome").asText());
        assertEquals("ACTIVE", orgStatus(org));
        flags.setOverride(FeatureFlag.BILLING_DUNNING, org, true, "it", "dunning");
        Map<String, Object> failedAgain = Map.of("id", "evt_g" + System.nanoTime(), "type", "PAYMENT_FAILED", "invoice", PaymentService.gatewayReference(second));
        assertEquals("PAST_DUE", ok(webhook(TestPaymentGateway.PROVIDER, failedAgain, true)).get("outcome").asText());
        assertEquals("PAST_DUE", orgStatus(org));

        // Paying through the gateway brings it back.
        String e4 = "evt_" + System.nanoTime();
        assertEquals("APPLIED", ok(webhook(TestPaymentGateway.PROVIDER, Map.of("id", e4, "type", "PAYMENT_SUCCEEDED", "invoice", PaymentService.gatewayReference(second),
                "amount", "1180.00", "currency", "INR", "payment", "pay_" + e4), true)).get("outcome").asText());
        assertEquals("ACTIVE", orgStatus(org));
        assertTrue(ok(call(get("/platform/billing/payment-events").param("organizationId", String.valueOf(org)), finance, null)).size() >= 5);
    }

    // ------------------------------------------------------------------------------------------------ monthly job

    @Test
    void theMonthlyJobInvoicesEachPeriodOnceAndCatchesUp() throws Exception {
        long entity = entity(false);
        long org = org(entity);
        LocalDate today = todayIst();
        subscribe(org, today.minusMonths(2).toString());
        JsonNode r = ok(call(post("/platform/billing/jobs/monthly-invoices/run"), finance, Map.of("organizationId", org)));
        assertEquals(3, r.get("drafts").asInt(), "two missed periods and the current one");
        assertEquals(0, ok(call(post("/platform/billing/jobs/monthly-invoices/run"), finance, Map.of("organizationId", org))).get("drafts").asInt(), "safe to run twice");
        List<Map<String, Object>> drafts = jdbc.queryForList("SELECT * FROM invoices WHERE organization_id = ? ORDER BY billing_period_start", org);
        assertEquals(3, drafts.size());
        assertEquals("DRAFT", drafts.get(0).get("status"), "default: drafts for FINANCE to review");
        assertEquals(0, new BigDecimal("1499.00").compareTo((BigDecimal) drafts.get(0).get("net_total")), "STARTER INR monthly (DRAFT price)");
        assertEquals(today.plusMonths(1), jdbc.queryForObject("SELECT next_invoice_on FROM subscriptions WHERE organization_id = ?", LocalDate.class, org));
        assertTrue(((String) jdbc.queryForObject("SELECT description FROM invoice_lines WHERE invoice_id = ?", String.class, drafts.get(2).get("id"))).contains("Starter plan (monthly)"));

        // Auto-issue: numbered, emailed.
        long issuing = org(entity);
        subscribe(issuing, today.toString());
        JsonNode i = ok(call(post("/platform/billing/jobs/monthly-invoices/run"), finance, Map.of("organizationId", issuing, "issue", true)));
        assertEquals(1, i.get("issued").asInt());
        Map<String, Object> inv = jdbc.queryForMap("SELECT * FROM invoices WHERE organization_id = ?", issuing);
        assertEquals("ISSUED", inv.get("status"));
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM email_outbox WHERE variables_json LIKE ?", Integer.class, "%" + inv.get("number") + "%") >= 1);

        // Not invoiced: invoicing off, no next date, LEGACY.
        long off = org(entity);
        subscribe(off, today.toString());
        flags.setOverride(FeatureFlag.BILLING_INVOICING, off, false, "it", "off");
        long noDate = org(entity);
        subscribe(noDate, null);
        long noState = org(entity);
        subscribe(noState, today.toString());
        jdbc.update("UPDATE billing_profiles SET state_code = NULL, gstin = NULL WHERE organization_id = ?", noState);
        long legacy = org(entity);
        ok(call(put("/platform/tenants/{id}/subscription", legacy), finance, Map.of("planCode", "LEGACY", "reason", "it legacy", "nextInvoiceOn", today.toString())));
        JsonNode none = ok(call(post("/platform/billing/jobs/monthly-invoices/run"), finance, Map.of()));
        for (long o : List.of(off, noDate, noState, legacy))
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM invoices WHERE organization_id = ?", Integer.class, o), "org " + o + " is not invoiced");
        assertTrue(none.get("skipped").asInt() >= 2, "invoicing off and no GST state are skipped, not failed");
        assertEquals(403, status(call(post("/platform/billing/jobs/monthly-invoices/run"), support, Map.of())));
    }

    // ------------------------------------------------------------------------------------------------ reminders and dunning

    @Test
    void remindersGoOutOncePerStepAndDunningNeedsTheFlag() throws Exception {
        long org = org(entity(false));
        subscribe(org, null);
        JsonNode inv = issued(org);
        long id = inv.get("id").asLong();
        String number = inv.get("number").asText();
        LocalDate today = todayIst();
        jdbc.update("UPDATE invoices SET due_date = ? WHERE id = ?", today.plusDays(3), id);

        assertEquals(1, ok(call(post("/platform/billing/jobs/reminders/run"), finance, Map.of("organizationId", org))).get("reminders").asInt(), "D-3");
        assertEquals(0, ok(call(post("/platform/billing/jobs/reminders/run"), finance, Map.of("organizationId", org))).get("reminders").asInt(), "once per step");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM email_outbox WHERE template IN ('INVOICE_REMINDER', 'invoice-reminder') AND variables_json LIKE ?",
                Integer.class, "%" + number.replace("/", "%") + "%"));

        jdbc.update("UPDATE invoices SET due_date = ? WHERE id = ?", today.minusDays(1), id);
        JsonNode overdue = ok(call(post("/platform/billing/jobs/reminders/run"), finance, Map.of("organizationId", org)));
        assertEquals(1, overdue.get("reminders").asInt(), "D0 (the latest step reached)");
        assertEquals(0, overdue.get("pastDue").asInt(), "billing.dunning off: no status change");
        assertEquals("ACTIVE", orgStatus(org));

        flags.setOverride(FeatureFlag.BILLING_DUNNING, org, true, "it", "dunning");
        assertEquals(1, ok(call(post("/platform/billing/jobs/reminders/run"), finance, Map.of("organizationId", org))).get("pastDue").asInt());
        assertEquals("PAST_DUE", orgStatus(org));
        assertEquals("PAST_DUE", jdbc.queryForObject("SELECT status FROM subscriptions WHERE organization_id = ?", String.class, org));
        assertEquals(0, ok(call(post("/platform/billing/jobs/reminders/run"), finance, Map.of("organizationId", org))).get("pastDue").asInt(), "once");

        ok(pay(id, "1180.00", "INR", "NEFT-IT-dun-" + id));
        assertEquals("ACTIVE", orgStatus(org), "paid: back to ACTIVE");
        jdbc.update("UPDATE invoices SET due_date = ? WHERE id = ?", today.minusDays(8), id);
        assertEquals(0, ok(call(post("/platform/billing/jobs/reminders/run"), finance, Map.of("organizationId", org))).get("reminders").asInt(), "nothing owed");
    }

    // ------------------------------------------------------------------------------------------------ e-invoicing

    @Test
    void eInvoicingRunsOnlyWithTheFlagAndTheEntitySwitchAndTheNoOpProviderSkips() throws Exception {
        long entity = entity(true);
        long without = org(entity);
        JsonNode plain = issued(without);
        assertTrue(plain.path("einvoice").isNull() || plain.path("einvoice").isMissingNode());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM einvoice_records WHERE invoice_id = ?", Integer.class, plain.get("id").asLong()));

        long with = org(entity);
        flags.setOverride(FeatureFlag.BILLING_EINVOICE, with, true, "it", "einvoice");
        JsonNode inv = issued(with);
        assertEquals("SKIPPED", inv.get("einvoice").get("status").asText(), "no IRP integration (Q7)");
        assertEquals("none", inv.get("einvoice").get("provider").asText());

        long offEntity = entity(false);
        long other = org(offEntity);
        flags.setOverride(FeatureFlag.BILLING_EINVOICE, other, true, "it", "einvoice");
        JsonNode off = issued(other).path("einvoice");
        assertTrue(off.isNull() || off.isMissingNode(), "the issuing entity has e-invoicing off");
    }
}
