package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.dto.whatsapp.WhatsAppWebhookPayload;
import com.leads.entitlement.PlanEntitlements;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.Company;
import com.leads.model.entity.CompanyLeadSettings;
import com.leads.model.entity.User;
import com.leads.service.WhatsAppCloudService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Step 7.6 (modules 03, 06, 08, 09 P3): plan entitlements wired into the CRM modules. With billing.enforce on for a
 * disposable org and tight per-org overrides, the limits and features block; with it off they only record a shadow
 * event. The WhatsApp auto-create-lead path logs and skips, never throws. Disposable orgs only (plan LEGACY + overrides).
 */
class EntitlementWiringIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FeatureFlags flags;
    @Autowired PlanEntitlements plans;
    @Autowired JwtTokenProvider jwt;
    @Autowired EntityManager em;
    @Autowired WhatsAppCloudService cloud;

    private final List<Long> enforced = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long org : enforced) flags.clearOverride(FeatureFlag.BILLING_ENFORCE, org);
        plans.evictAll();
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private Map<String, Long> org(String label, boolean enforce) {
        Map<String, Long> d = fixture.disposableOrg(label);
        if (enforce) {
            flags.setOverride(FeatureFlag.BILLING_ENFORCE, d.get("org"), true, "it", "enforce");
            enforced.add(d.get("org"));
        }
        // The admin may also edit quotations and change the delivery settings (the fixture's admin views and adds only).
        Long role = jdbc.queryForObject("SELECT role_id FROM users WHERE id = ?", Long.class, d.get("admin"));
        jdbc.update("UPDATE role_permissions SET can_edit = b'1', can_approve = b'1' WHERE role_id = ? AND module_name IN ('QUOTATIONS', 'DELIVERIES')", role);
        jdbc.update("INSERT INTO role_permissions (role_id, module_name, can_view, can_add, can_edit, can_delete, can_approve, can_assign, can_export, can_print) "
                + "VALUES (?, 'DELIVERIES', b'1', b'1', b'1', b'0', b'1', b'0', b'0', b'0') ON DUPLICATE KEY UPDATE can_edit = b'1', can_approve = b'1'", role);
        plans.evict(d.get("org"));
        return d;
    }

    private void limit(long org, String key, long value) {
        jdbc.update("INSERT INTO organization_entitlement_overrides (organization_id, entitlement_key, limit_value, reason) VALUES (?, ?, ?, 'it')", org, key, value);
        plans.evict(org);
    }

    private void featureOff(long org, String feature) {
        jdbc.update("INSERT INTO organization_entitlement_overrides (organization_id, entitlement_key, enabled, reason) VALUES (?, ?, b'0', 'it')", org, feature);
        plans.evict(org);
    }

    private MvcResult call(MockHttpServletRequestBuilder b, long userId, Object body) throws Exception {
        String token = fixture.inTx(() -> jwt.generateToken(em.find(User.class, userId)));
        b = b.header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(b).andReturn();
    }

    private static int status(MvcResult r) { return r.getResponse().getStatus(); }

    private JsonNode read(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()); }

    private String code(MvcResult r) throws Exception { return read(r).path("code").asText(); }

    private Map<String, Object> newCompany(Map<String, Long> d) {
        return Map.of("organizationId", d.get("org"), "name", "IT Second Company", "code", "IT2C" + System.nanoTime() % 100000, "timezone", "Asia/Kolkata");
    }

    // ------------------------------------------------------------------------------------------------ 03: companies, branches, users

    @Test
    void companiesBranchesAndUsersStopAtThePlanLimitAndReactivationTakesASlotAgain() throws Exception {
        Map<String, Long> d = org("wire-tenant", true);
        long org = d.get("org");
        limit(org, "companies", 1);
        limit(org, "branches", 1);
        limit(org, "users", 1);

        MvcResult company = call(post("/tenant/companies"), d.get("admin"), newCompany(d));
        assertEquals(409, status(company), company.getResponse().getContentAsString());
        assertEquals("ENTITLEMENT_LIMIT", code(company));
        assertEquals("companies", read(company).path("details").path("metric").asText());

        MvcResult branch = call(post("/tenant/branches"), d.get("admin"), Map.of("companyId", d.get("company"), "name", "IT Second Branch", "code", "IT2B" + System.nanoTime() % 100000));
        assertEquals(409, status(branch), branch.getResponse().getContentAsString());
        assertEquals("branches", read(branch).path("details").path("metric").asText());

        // A deactivated branch frees its slot (live count); switching it back on over the limit is refused.
        Long second = fixture.inTx(() -> {
            com.leads.model.entity.Branch b = com.leads.model.entity.Branch.builder().company(em.getReference(Company.class, d.get("company")))
                    .name("IT Inactive Branch").code("IT-IB" + System.nanoTime() % 100000).isActive(false).build();
            em.persist(b);
            return b.getId();
        });
        assertEquals(409, status(call(put("/tenant/branches/{id}/reactivate", second), d.get("admin"), null)), "1 active + 1 > 1");

        // The agent is the second active user: switch them off (allowed), then on again (over the limit of 1).
        jdbc.update("UPDATE users SET is_active = b'0' WHERE id = ?", d.get("agent"));
        Map<String, Object> agent = new java.util.HashMap<>(Map.of("roleId", jdbc.queryForObject("SELECT role_id FROM users WHERE id = ?", Long.class, d.get("agent")),
                "firstName", "DSP", "lastName", "Agent", "email", jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, d.get("agent")),
                "isActive", true, "allowedCompanyIds", List.of(d.get("company")), "allowedBranchIds", List.of(d.get("branch"))));
        MvcResult reactivate = call(put("/tenant/users/{id}", d.get("agent")), d.get("admin"), agent);
        assertEquals(409, status(reactivate), reactivate.getResponse().getContentAsString());
        assertEquals("users", read(reactivate).path("details").path("metric").asText());
    }

    @Test
    void withoutEnforcementTheSameCallsGoThroughAndOnlyRecordAShadowBlock() throws Exception {
        Map<String, Long> d = org("wire-shadow", false);
        limit(d.get("org"), "companies", 1);
        MvcResult company = call(post("/tenant/companies"), d.get("admin"), newCompany(d));
        assertEquals(200, status(company), company.getResponse().getContentAsString());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM entitlement_shadow_events WHERE organization_id = ? AND entitlement_key = 'companies'",
                Integer.class, d.get("org")));
    }

    // ------------------------------------------------------------------------------------------------ 06: leads per month

    @Test
    void theMonthlyLeadLimitBlocksAManualLeadAndTheWhatsAppAutoCreateSkipsWithoutThrowing() throws Exception {
        Map<String, Long> d = org("wire-leads", true);
        long org = d.get("org");
        limit(org, "leads_per_month", 1); // the fixture's lead, created now, is this month's first
        Long status = jdbc.queryForObject("SELECT id FROM lead_statuses WHERE company_id = ? LIMIT 1", Long.class, d.get("company"));
        Long source = jdbc.queryForObject("SELECT id FROM lead_sources WHERE company_id = ? LIMIT 1", Long.class, d.get("company"));
        MvcResult lead = call(post("/leads"), d.get("admin"), Map.of("companyId", d.get("company"), "branchId", d.get("branch"), "firstName", "IT Over Limit",
                "phone", "+91987650" + String.format("%04d", System.nanoTime() % 10000), "statusId", status, "sourceId", source));
        assertEquals(409, status(lead), lead.getResponse().getContentAsString());
        assertEquals("leads_per_month", read(lead).path("details").path("metric").asText());

        // Auto-create on: a new customer writes in. The message is kept, no lead is made, nothing is thrown.
        fixture.inTx(() -> {
            em.persist(CompanyLeadSettings.builder().company(em.getReference(Company.class, d.get("company"))).whatsappAutoCreateLeadEnabled(true).build());
            return null;
        });
        String pnid = jdbc.queryForObject("SELECT phone_number_id FROM whatsapp_configurations WHERE id = ?", String.class, d.get("config"));
        String from = "9198765" + String.format("%05d", System.nanoTime() % 100000);
        String wamid = "wamid.it.wire." + System.nanoTime();
        int leadsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM leads WHERE company_id = ?", Integer.class, d.get("company"));
        String payload = "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"waba\",\"changes\":[{\"field\":\"messages\",\"value\":{"
                + "\"messaging_product\":\"whatsapp\",\"metadata\":{\"display_phone_number\":\"1\",\"phone_number_id\":\"" + pnid + "\"},"
                + "\"contacts\":[{\"profile\":{\"name\":\"IT New Customer\"},\"wa_id\":\"" + from + "\"}],"
                + "\"messages\":[{\"from\":\"" + from + "\",\"id\":\"" + wamid + "\",\"timestamp\":\"" + (System.currentTimeMillis() / 1000)
                + "\",\"type\":\"text\",\"text\":{\"body\":\"hello\"}}]}}]}]}";
        assertDoesNotThrow(() -> cloud.processWebhookPayload(json.readValue(payload, WhatsAppWebhookPayload.class)));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM whatsapp_messages WHERE wamid = ?", Integer.class, wamid), "the message is stored");
        assertEquals(leadsBefore, jdbc.queryForObject("SELECT COUNT(*) FROM leads WHERE company_id = ?", Integer.class, d.get("company")), "no lead over the limit");
    }

    // ------------------------------------------------------------------------------------------------ 08: quotations

    @Test
    void withoutTheQuotationsFeatureCreateUpdateAndSendAreRefusedButReadingStaysOpen() throws Exception {
        Map<String, Long> d = org("wire-quotes", true);
        List<Map<String, Object>> items = List.of(Map.of("itemName", "IT item", "quantity", 1, "unitPrice", 10));
        MvcResult created = call(post("/quotations"), d.get("admin"), Map.of("leadId", d.get("lead"), "items", items));
        assertEquals(200, status(created), created.getResponse().getContentAsString());
        long id = read(created).get("id").asLong();

        featureOff(d.get("org"), "QUOTATIONS");
        MvcResult create = call(post("/quotations"), d.get("admin"), Map.of("leadId", d.get("lead"), "items", items));
        assertEquals(403, status(create));
        assertEquals("FEATURE_NOT_IN_PLAN", code(create));
        assertEquals(403, status(call(put("/quotations/{id}", id), d.get("admin"), Map.of("leadId", d.get("lead"), "items", items, "notes", "x"))));
        assertEquals(403, status(call(post("/quotations/{id}/send-whatsapp", id), d.get("admin"), null)));
        assertEquals(200, status(call(get("/quotations/{id}", id), d.get("admin"), null)), "an old quotation can still be read");
        assertEquals(200, status(call(get("/quotations/{id}/pdf", id), d.get("admin"), null)), "and printed");
    }

    // ------------------------------------------------------------------------------------------------ 09: deliveries

    @Test
    void withoutTheDeliveriesFeatureCreateAndSwitchingTheModuleOnAreRefused() throws Exception {
        Map<String, Long> d = org("wire-deliveries", true);
        JsonNode settings = read(call(get("/settings/delivery-settings").param("companyId", "" + d.get("company")), d.get("admin"), null));
        assertTrue(settings.path("planAllowsDeliveries").asBoolean(), settings.toString());

        featureOff(d.get("org"), "DELIVERIES");
        settings = read(call(get("/settings/delivery-settings").param("companyId", "" + d.get("company")), d.get("admin"), null));
        assertFalse(settings.path("planAllowsDeliveries").asBoolean(), "the plan no longer includes deliveries");
        MvcResult create = call(post("/deliveries"), d.get("admin"), Map.of("leadId", d.get("lead"), "scheduledDate", LocalDate.now().plusDays(2).toString(),
                "recipientName", "IT Recipient", "recipientPhone", "+919876500001", "addressLine1", "IT Street 1"));
        assertEquals(403, status(create), create.getResponse().getContentAsString());
        assertEquals("FEATURE_NOT_IN_PLAN", code(create));

        Map<String, Object> off = Map.of("deliveryModuleEnabled", false);
        assertEquals(200, status(call(put("/settings/delivery-settings").param("companyId", "" + d.get("company")), d.get("admin"), off)), "switching off is always allowed");
        MvcResult on = call(put("/settings/delivery-settings").param("companyId", "" + d.get("company")), d.get("admin"), Map.of("deliveryModuleEnabled", true));
        assertEquals(403, status(on), on.getResponse().getContentAsString());
    }
}
