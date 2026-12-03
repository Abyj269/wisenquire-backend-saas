package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.billing.BillingService;
import com.leads.config.JwtTokenProvider;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.User;
import com.leads.platform.PlatformRole;
import com.leads.platform.PlatformTokens;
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
import java.time.Clock;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Step 7.2 (module 22 P3 sections 3.2-3.5): issuing entities, billing profiles, the tax table, gap-free numbering per
 * entity and financial year, credit notes, PDFs and the tenant view. Each test uses its own issuing entity and
 * disposable organizations, so sequences never collide.
 */
class BillingIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired PasswordEncoder encoder;
    @Autowired Clock clock;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired EntityManager em;
    @Autowired BillingService billing;

    private String finance;
    private String support;
    private long financeId;
    private final List<Long> orgs = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        PlatformTestSupport platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        PlatformTestSupport.PlatformUser f = platform.user("FINANCE", true);
        financeId = f.id();
        finance = platform.token(f);
        support = platform.token(platform.user("SUPPORT", true));
    }

    @AfterEach
    void cleanUp() {
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
        for (Long o : orgs) flags.clearOverride(FeatureFlag.BILLING_INVOICING, o);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private MvcResult call(MockHttpServletRequestBuilder b, String token, Object body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b).header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn();
    }

    private JsonNode ok(MvcResult r) throws Exception {
        int s = r.getResponse().getStatus();
        assertTrue(s >= 200 && s < 300, s + " " + r.getResponse().getContentAsString());
        return json.readTree(r.getResponse().getContentAsString());
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    private String code(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()).path("code").asText(); }

    private long entity(String country, String prefix, String period, String lut) throws Exception {
        String code = "IT" + (System.nanoTime() % 100_000_000);
        Map<String, Object> body = new HashMap<>(Map.of("code", code, "country", country, "legalName", "IT " + country + " entity", "addressLines", "IT street 1",
                "defaultCurrency", "IN".equals(country) ? "INR" : "AED", "timezone", "IN".equals(country) ? "Asia/Kolkata" : "Asia/Dubai",
                "invoiceSeriesPrefix", prefix, "creditNoteSeriesPrefix", "IN".equals(country) ? "CN/" : "CN-", "numberingPeriod", period));
        body.put("taxId", "IN".equals(country) ? "29AAAAA0000A1ZY" : "100000000000003");
        if ("IN".equals(country)) body.put("stateCode", "29");
        if (lut != null) { body.put("lutReference", lut); body.put("lutValidFrom", "2020-04-01"); body.put("lutValidTo", "2099-03-31"); }
        return ok(call(post("/platform/billing/issuing-entities"), finance, body)).get("id").asLong();
    }

    /** A disposable org billed by {@code entity}, with invoicing on. */
    private long org(long entity, String country, String state, String gstin, String trn) throws Exception {
        long org = fixture.disposableOrg("bill").get("org");
        orgs.add(org);
        flags.setOverride(FeatureFlag.BILLING_INVOICING, org, true, "it", "invoicing");
        Map<String, Object> body = new HashMap<>(Map.of("legalName", "IT Customer " + org, "country", country, "address", "IT road 2", "issuingEntityId", entity));
        if (state != null) body.put("stateCode", state);
        if (gstin != null) body.put("gstin", gstin);
        if (trn != null) body.put("trn", trn);
        ok(call(put("/platform/billing/profiles/{org}", org), finance, body));
        return org;
    }

    private long draft(long org, String net) throws Exception {
        return ok(call(post("/platform/billing/invoices"), finance, Map.of("organizationId", org,
                "lines", List.of(Map.of("description", "WiseNquire plan", "quantity", 1, "unitPrice", new BigDecimal(net), "source", "SUBSCRIPTION"))))).get("id").asLong();
    }

    private JsonNode issue(long invoice, String date) throws Exception {
        return ok(call(post("/platform/billing/invoices/{id}/issue", invoice), finance, date == null ? Map.of() : Map.of("issueDate", date)));
    }

    private static List<String> components(JsonNode invoice) throws Exception {
        List<String> out = new ArrayList<>();
        for (JsonNode c : new ObjectMapper().readTree(invoice.get("lines").get(0).get("tax_components").asText())) out.add(c.get("name").asText() + ":" + c.get("amount").decimalValue().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
        return out;
    }

    // ------------------------------------------------------------------------------------------------ the tax table

    @Test
    void everyRowOfTheTaxTableAndThePdfsInBothLayouts() throws Exception {
        long india = entity("IN", "INV/", "FINANCIAL_YEAR", "AD290000000001L");
        JsonNode intra = issue(draft(org(india, "IN", "29", "29AABCL0000A1ZI", null), "1000"), null);
        assertEquals("INTRA_STATE", intra.get("supply_type").asText());
        assertEquals(List.of("CGST:90.00", "SGST:90.00"), components(intra));
        assertEquals(0, new BigDecimal("1180.00").compareTo(intra.get("gross_total").decimalValue()));
        assertTrue(intra.get("number").asText().matches("INV/\\d\\d-\\d\\d/000001"), intra.get("number").asText());
        assertEquals("29AABCL0000A1ZI", intra.get("recipient_tax_id").asText());

        JsonNode inter = issue(draft(org(india, "IN", "27", null, null), "1000"), null);
        assertEquals("INTER_STATE", inter.get("supply_type").asText());
        assertEquals(List.of("IGST:180.00"), components(inter));
        assertTrue(inter.get("number").asText().endsWith("/000002"), "gap-free across customers of the entity");

        JsonNode export = issue(draft(org(india, "AE", null, null, "100000000000003"), "1000"), null);
        assertEquals("EXPORT", export.get("supply_type").asText());
        assertEquals(0, export.get("tax_total").decimalValue().signum(), "zero-rated under the LUT");
        assertTrue(export.get("invoice_note").asText().contains("LUT AD290000000001L"));

        long uae = entity("AE", "INV-", "CALENDAR_YEAR", null);
        JsonNode domestic = issue(draft(org(uae, "AE", null, null, "100000000000003"), "1000"), null);
        assertEquals("DOMESTIC", domestic.get("supply_type").asText());
        assertEquals(List.of("VAT:50.00"), components(domestic));
        assertTrue(domestic.get("number").asText().matches("INV-\\d{4}-000001"), domestic.get("number").asText());
        JsonNode foreignB2b = issue(draft(org(uae, "IN", "29", "29AABCL0000A1ZI", null), "1000"), null);
        assertEquals("INTERNATIONAL", foreignB2b.get("supply_type").asText());
        assertEquals(0, foreignB2b.get("tax_total").decimalValue().signum());

        for (JsonNode inv : List.of(intra, domestic)) {
            byte[] pdf = call(get("/platform/billing/invoices/{id}/pdf", inv.get("id").asLong()), finance, null).getResponse().getContentAsByteArray();
            assertEquals("%PDF", new String(pdf, 0, 4), "a PDF in the " + inv.get("currency").asText() + " layout");
        }

        // An export without a valid LUT pays IGST (ASSUMPTION, Q7).
        long noLut = entity("IN", "INV/", "FINANCIAL_YEAR", null);
        JsonNode igstExport = issue(draft(org(noLut, "AE", null, null, null), "1000"), null);
        assertEquals(List.of("IGST:180.00"), components(igstExport));
    }

    @Test
    void withoutTheFlagNothingIsIssuedAndTheTenantNeverSeesDrafts() throws Exception {
        long india = entity("IN", "INV/", "FINANCIAL_YEAR", null);
        long org = org(india, "IN", "29", null, null);
        long draft = draft(org, "500");
        flags.setOverride(FeatureFlag.BILLING_INVOICING, org, false, "it", "off");
        MvcResult refused = call(post("/platform/billing/invoices/{id}/issue", draft), finance, Map.of());
        assertEquals(409, refused.getResponse().getStatus());

        long admin = jdbc.queryForObject("SELECT owner_user_id FROM organizations WHERE id = ?", Long.class, org);
        String tenant = fixture.inTx(() -> jwt.generateToken(em.find(User.class, admin)));
        assertEquals(0, ok(call(get("/billing/invoices").param("organizationId", "" + org), tenant, null)).size(), "no drafts for the tenant");
        assertEquals(404, call(get("/billing/invoices/{id}/pdf", draft), tenant, null).getResponse().getStatus());
        assertEquals(403, call(get("/platform/billing/invoices"), support, null).getResponse().getStatus(), "billing is FINANCE / ADMIN only");
    }

    // ------------------------------------------------------------------------------------------------ numbering

    @Test
    void fiftyConcurrentIssuesGiveFiftyGapFreeNumbers() throws Exception {
        long india = entity("IN", "INV/", "FINANCIAL_YEAR", null);
        long org = org(india, "IN", "29", null, null);
        List<Long> drafts = new ArrayList<>();
        for (int i = 0; i < 50; i++) drafts.add(draft(org, "100"));
        PlatformTokens.Principal me = new PlatformTokens.Principal(financeId, "finance@it", EnumSet.of(PlatformRole.FINANCE), 0);
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            List<Future<String>> numbers = new ArrayList<>();
            for (Long d : drafts) numbers.add(pool.submit(() -> (String) billing.issue(me, d, null).get("number")));
            Set<Integer> seen = new TreeSet<>();
            for (Future<String> n : numbers) seen.add(Integer.parseInt(n.get(60, TimeUnit.SECONDS).substring(n.get().lastIndexOf('/') + 1)));
            assertEquals(50, seen.size(), "no duplicates");
            assertEquals(1, ((TreeSet<Integer>) seen).first());
            assertEquals(50, ((TreeSet<Integer>) seen).last(), "no gaps");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void theSeriesRestartsOnFirstAprilAndDocumentsStayInDateOrder() throws Exception {
        long india = entity("IN", "INV/", "FINANCIAL_YEAR", null);
        long org = org(india, "IN", "29", null, null);
        assertEquals("INV/25-26/000001", issue(draft(org, "100"), "2026-03-31").get("number").asText());
        assertEquals("INV/26-27/000001", issue(draft(org, "100"), "2026-04-01").get("number").asText(), "a new financial year starts at 1");
        assertEquals("INV/26-27/000002", issue(draft(org, "100"), "2026-04-02").get("number").asText());
        assertEquals("INV/26-27/000003", issue(draft(org, "100"), "2026-04-02").get("number").asText(), "the same day as the last document is fine");
        MvcResult beforeLast = call(post("/platform/billing/invoices/{id}/issue", draft(org, "100")), finance, Map.of("issueDate", "2026-04-01"));
        assertEquals(400, beforeLast.getResponse().getStatus(), "before the series' last document (02 Apr)");
        MvcResult future = call(post("/platform/billing/invoices/{id}/issue", draft(org, "100")), finance, Map.of("issueDate", LocalDate.now().plusDays(3).toString()));
        assertEquals("INV/26-27/000004", issue(draft(org, "100"), "2026-04-03").get("number").asText(), "a refused issue leaves no gap");
        assertEquals(400, future.getResponse().getStatus(), "never in the future");
    }

    @Test
    void anIndianSeriesLongerThanSixteenCharactersIsRefusedAndTheUaeContinuousSeriesNeverResets() throws Exception {
        MvcResult tooLong = call(post("/platform/billing/issuing-entities"), finance, map("code", "ITLONG" + System.nanoTime() % 100000, "country", "IN",
                "legalName", "IT", "addressLines", "IT", "taxId", "29AAAAA0000A1ZY", "stateCode", "29", "defaultCurrency", "INR", "timezone", "Asia/Kolkata",
                "invoiceSeriesPrefix", "INVOICE/", "creditNoteSeriesPrefix", "CN/", "numberingPeriod", "FINANCIAL_YEAR"));
        assertEquals(400, tooLong.getResponse().getStatus());
        assertTrue(tooLong.getResponse().getContentAsString().contains("16"));
        MvcResult badGstin = call(post("/platform/billing/issuing-entities"), finance, map("code", "ITBAD" + System.nanoTime() % 100000, "country", "IN",
                "legalName", "IT", "addressLines", "IT", "taxId", "29AAAAA0000A1ZZ", "stateCode", "29", "defaultCurrency", "INR", "timezone", "Asia/Kolkata",
                "invoiceSeriesPrefix", "INV/", "creditNoteSeriesPrefix", "CN/", "numberingPeriod", "FINANCIAL_YEAR"));
        assertEquals(400, badGstin.getResponse().getStatus(), "wrong GSTIN check character");

        long uae = entity("AE", "INV-", "CONTINUOUS", null);
        long org = org(uae, "AE", null, null, null);
        assertEquals("INV-000001", issue(draft(org, "100"), "2025-12-31").get("number").asText());
        assertEquals("INV-000002", issue(draft(org, "100"), "2026-01-01").get("number").asText(), "continuous: no reset at the new year");
    }

    // ------------------------------------------------------------------------------------------------ credit notes and void

    @Test
    void creditNotesReverseTheTaxExactlyAndNeverExceedWhatIsLeft() throws Exception {
        long india = entity("IN", "INV/", "FINANCIAL_YEAR", null);
        long org = org(india, "IN", "29", null, null);
        JsonNode inv = issue(draft(org, "1499"), null);
        long id = inv.get("id").asLong();
        long line = inv.get("lines").get(0).get("id").asLong();

        JsonNode part = ok(call(post("/platform/billing/invoices/{id}/credit-notes", id), finance, Map.of("reason", "Partial refund",
                "lines", List.of(Map.of("invoiceLineId", line, "net", 500)))));
        assertEquals(0, new BigDecimal("590.00").compareTo(part.get("gross_total").decimalValue()), "500 + CGST 45 + SGST 45");
        assertTrue(part.get("number").asText().matches("CN/\\d\\d-\\d\\d/000001"));

        MvcResult tooMuch = call(post("/platform/billing/invoices/{id}/credit-notes", id), finance, Map.of("reason", "Too much",
                "lines", List.of(Map.of("invoiceLineId", line, "net", 1000))));
        assertEquals(400, tooMuch.getResponse().getStatus(), "only 999 left");
        assertEquals(409, call(post("/platform/billing/invoices/{id}/void", id), finance, Map.of("reason", "Mistake")).getResponse().getStatus(),
                "an invoice with credit notes cannot be voided");

        JsonNode full = issue(draft(org, "1499"), null);
        JsonNode reversed = ok(call(post("/platform/billing/invoices/{id}/credit-notes", full.get("id").asLong()), finance,
                Map.of("reason", "Cancelled", "fullInvoice", true)));
        assertEquals(0, full.get("gross_total").decimalValue().compareTo(reversed.get("gross_total").decimalValue()), "the whole invoice, tax exact");
        assertEquals(full.get("lines").get(0).get("tax_components").asText(), reversed.get("lines").get(0).get("tax_components").asText());

        JsonNode voidable = issue(draft(org, "100"), null);
        JsonNode voided = ok(call(post("/platform/billing/invoices/{id}/void", voidable.get("id").asLong()), finance, Map.of("reason", "Issued by mistake")));
        assertEquals("VOID", voided.get("status").asText());
        assertEquals(voidable.get("number").asText(), voided.get("number").asText(), "the number is kept");
        byte[] cnPdf = call(get("/platform/billing/credit-notes/{id}/pdf", reversed.get("id").asLong()), finance, null).getResponse().getContentAsByteArray();
        assertEquals("%PDF", new String(cnPdf, 0, 4));
    }

    // ------------------------------------------------------------------------------------------------ tenant profile

    @Test
    void theTenantKeepsItsProfileValidButCannotChooseTheIssuingEntity() throws Exception {
        long india = entity("IN", "INV/", "FINANCIAL_YEAR", null);
        long org = org(india, "IN", "29", null, null);
        long admin = jdbc.queryForObject("SELECT owner_user_id FROM organizations WHERE id = ?", Long.class, org);
        String tenant = fixture.inTx(() -> jwt.generateToken(em.find(User.class, admin)));
        MockHttpServletRequestBuilder save = put("/billing/profile").param("organizationId", "" + org);

        assertEquals("VALIDATION_FAILED", code(call(save, tenant, Map.of("legalName", "X", "country", "IN", "stateCode", "27", "gstin", "27AAPFU0939F1ZW"))), "check character");
        assertEquals("VALIDATION_FAILED", code(call(put("/billing/profile").param("organizationId", "" + org), tenant,
                Map.of("legalName", "X", "country", "IN", "stateCode", "29", "gstin", "27AAPFU0939F1ZV"))), "GSTIN of another state");
        assertEquals("VALIDATION_FAILED", code(call(put("/billing/profile").param("organizationId", "" + org), tenant,
                Map.of("legalName", "X", "country", "AE", "trn", "12345"))), "TRN of 5 digits");
        long other = jdbc.queryForObject("SELECT id FROM issuing_entities WHERE code = 'AE-MAIN'", Long.class);
        JsonNode saved = ok(call(put("/billing/profile").param("organizationId", "" + org), tenant,
                Map.of("legalName", "IT Valid", "country", "IN", "stateCode", "27", "gstin", "27AAPFU0939F1ZV", "issuingEntityId", other)));
        assertEquals("27AAPFU0939F1ZV", saved.get("gstin").asText());
        assertEquals(india, saved.get("issuing_entity_id").asLong(), "the tenant cannot move itself to another issuing entity");
    }
}
