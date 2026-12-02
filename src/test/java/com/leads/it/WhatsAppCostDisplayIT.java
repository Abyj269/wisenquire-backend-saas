package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.dto.whatsapp.WhatsAppWebhookPayload;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.exception.WhatsAppApiException;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.Company;
import com.leads.model.entity.User;
import com.leads.model.entity.WhatsAppConversation;
import com.leads.model.entity.WhatsAppMessage;
import com.leads.model.enums.MessageDirection;
import com.leads.model.enums.MessageStatus;
import com.leads.service.WhatsAppCloudService;
import com.leads.whatsapp.cost.WhatsAppCostActualsJob;
import com.leads.whatsapp.cost.WhatsAppCostAlertJob;
import com.leads.whatsapp.cost.WhatsAppSendLimit;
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
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Step 7.5 (module 23 P3): WhatsApp cost display. Status webhooks go through the real webhook service; Meta's
 * pricing analytics is the mocked Graph client ({@code graphApi}); disposable orgs only (their company is on
 * Asia/Kolkata). The rate card is platform-wide, so every test removes its rates afterwards.
 */
class WhatsAppCostDisplayIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired EntityManager em;
    @Autowired PasswordEncoder encoder;
    @Autowired Clock clock;
    @Autowired WhatsAppCloudService cloud;
    @Autowired WhatsAppCostActualsJob actualsJob;
    @Autowired WhatsAppCostAlertJob alertJob;
    @Autowired WhatsAppSendLimit sendLimit;

    private String platformAdmin;
    private String platformFinance;

    @BeforeEach
    void setUp() throws Exception {
        jdbc.update("DELETE FROM wa_rate_card");
        PlatformTestSupport platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        platformAdmin = platform.token(platform.user("PLATFORM_ADMIN", true));
        platformFinance = platform.token(platform.user("FINANCE", true));
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM wa_rate_card");
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
        reset(graphApi);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /** A disposable org (company on Asia/Kolkata, currency INR) with wa.cost_display on, whose admin may edit settings. */
    private Map<String, Long> org(String label, boolean costDisplay) {
        Map<String, Long> d = fixture.disposableOrg(label);
        Long role = jdbc.queryForObject("SELECT role_id FROM users WHERE id = ?", Long.class, d.get("admin"));
        jdbc.update("INSERT INTO role_permissions (role_id, module_name, can_view, can_add, can_edit, can_delete, can_approve, can_assign, can_export, can_print) "
                + "VALUES (?, 'COMPANY_BRANCH_SETTINGS', b'1', b'1', b'1', b'1', b'0', b'0', b'0', b'0')", role);
        jdbc.update("UPDATE organizations SET owner_user_id = ? WHERE id = ?", d.get("admin"), d.get("org"));
        jdbc.update("UPDATE companies SET currency = 'INR' WHERE id = ?", d.get("company"));
        if (costDisplay) flags.setOverride(FeatureFlag.WA_COST_DISPLAY, d.get("org"), true, "it", "cost display");
        return d;
    }

    private String pnid(Map<String, Long> d) {
        return jdbc.queryForObject("SELECT phone_number_id FROM whatsapp_configurations WHERE id = ?", String.class, d.get("config"));
    }

    private String tokenOf(long userId) {
        return fixture.inTx(() -> jwt.generateToken(em.find(User.class, userId)));
    }

    /** A status webhook for {@code pnid}, as Meta sends it; {@code entryId} and {@code display} are whatever the payload claims. */
    private void webhook(String pnid, String entryId, String display, String wamid, String status, long epoch, String recipient,
                         String type, String category) throws Exception {
        String payload = "{\"object\":\"whatsapp_business_account\",\"entry\":[{\"id\":\"" + entryId + "\",\"changes\":[{\"field\":\"messages\",\"value\":{"
                + "\"messaging_product\":\"whatsapp\",\"metadata\":{\"display_phone_number\":\"" + display + "\",\"phone_number_id\":\"" + pnid + "\"},"
                + "\"statuses\":[{\"id\":\"" + wamid + "\",\"status\":\"" + status + "\",\"timestamp\":\"" + epoch + "\",\"recipient_id\":\"" + recipient + "\","
                + "\"pricing\":{\"billable\":" + "regular".equals(type) + ",\"pricing_model\":\"PMP\",\"type\":\"" + type + "\",\"category\":\"" + category + "\"}}]}}]}]}";
        cloud.processWebhookPayload(json.readValue(payload, WhatsAppWebhookPayload.class));
    }

    private void delivered(Map<String, Long> d, String wamid, Instant at, String recipient, String type, String category) throws Exception {
        webhook(pnid(d), "waba-it", "+971 4 000 0000", wamid, "delivered", at.getEpochSecond(), recipient, type, category);
    }

    private Map<String, Object> charge(String wamid) {
        return jdbc.queryForMap("SELECT * FROM whatsapp_message_charges WHERE wamid = ?", wamid);
    }

    private static String wamid() { return "wamid.cost." + System.nanoTime(); }

    private MvcResult platform(MockHttpServletRequestBuilder b, String token, String body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b).header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(body);
        return mvc.perform(b).andReturn();
    }

    private void rate(String market, String category, String currency, String unitCost, String validFrom) throws Exception {
        MvcResult r = platform(post("/platform/wa-rate-card"), platformAdmin, "{\"market\":\"" + market + "\",\"category\":\"" + category
                + "\",\"currency\":\"" + currency + "\",\"unitCost\":" + unitCost + ",\"validFrom\":\"" + validFrom + "\",\"sourceNote\":\"IT\"}");
        assertEquals(200, r.getResponse().getStatus(), r.getResponse().getContentAsString());
    }

    private MvcResult tenant(MockHttpServletRequestBuilder b, long userId) throws Exception {
        return mvc.perform(b.header("Authorization", "Bearer " + tokenOf(userId))).andReturn();
    }

    private JsonNode read(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)); }

    private static BigDecimal amount(JsonNode money, String currency) {
        for (JsonNode m : money) if (currency.equals(m.path("currency").asText())) return new BigDecimal(m.get("amount").asText());
        return null;
    }

    // ------------------------------------------------------------------------------------------------ capture

    @Test
    void aReplayedOrRepeatedStatusGivesOneChargeForTheReceivingNumbersOrgWhateverThePayloadClaims() throws Exception {
        Map<String, Long> d = org("cost-capture", true);
        Map<String, Long> other = org("cost-other", true);
        String otherWaba = jdbc.queryForObject("SELECT waba_id FROM whatsapp_configurations WHERE id = ?", String.class, other.get("config"));
        String w = wamid();
        long epoch = clock.instant().getEpochSecond();
        for (int i = 0; i < 2; i++) // a redelivered webhook
            webhook(pnid(d), otherWaba, "+971 4 555 0100", w, "delivered", epoch, "919876543210", "regular", "marketing");
        webhook(pnid(d), otherWaba, "+971 4 555 0100", w, "read", epoch + 5, "919876543210", "regular", "marketing"); // pricing again on read

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM whatsapp_message_charges WHERE wamid = ?", Integer.class, w));
        Map<String, Object> c = charge(w);
        assertEquals(d.get("org"), ((Number) c.get("organization_id")).longValue(), "the receiving number's org, not the payload's account");
        assertEquals(d.get("company"), ((Number) c.get("company_id")).longValue());
        assertEquals(d.get("branch"), ((Number) c.get("branch_id")).longValue());
        assertEquals("MARKETING", c.get("category"));
        assertEquals("REGULAR", c.get("pricing_type"));
        assertEquals("IN", c.get("recipient_market"));
        assertNull(c.get("estimated_cost"), "no rate yet");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM whatsapp_message_charges WHERE organization_id = ?", Integer.class, other.get("org")));
    }

    @Test
    void nothingIsCapturedWhileTheFlagIsOffAndFreeMessagesCostNothing() throws Exception {
        Map<String, Long> off = org("cost-off", false);
        String w1 = wamid();
        delivered(off, w1, clock.instant(), "919876543210", "regular", "marketing");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM whatsapp_message_charges WHERE wamid = ?", Integer.class, w1));

        Map<String, Long> on = org("cost-free", true);
        String w2 = wamid();
        delivered(on, w2, clock.instant(), "919876543210", "free_customer_service", "service");
        Map<String, Object> c = charge(w2);
        assertEquals(Boolean.FALSE, c.get("chargeable"));
        assertEquals(0, ((BigDecimal) c.get("estimated_cost")).signum());
        assertEquals("INR", c.get("currency"));
    }

    // ------------------------------------------------------------------------------------------------ rate card and estimate

    @Test
    void aRateAppliesFromItsStartDateEstimatesAreSnapshotsAndUnpricedMessagesAreFilledIn() throws Exception {
        Map<String, Long> d = org("cost-rates", true);
        rate("IN", "marketing", "INR", "0.80", "2026-10-01");
        rate("IN", "MARKETING", "USD", "0.0099", "2026-10-01"); // the company's currency wins over USD

        String oct = wamid(), nov = wamid(), util = wamid();
        delivered(d, oct, Instant.parse("2026-10-31T18:00:00Z"), "919800000001", "regular", "marketing");
        delivered(d, nov, Instant.parse("2026-11-05T10:00:00Z"), "919800000002", "regular", "marketing");
        delivered(d, util, Instant.parse("2026-11-05T10:00:00Z"), "919800000003", "regular", "utility");
        assertEquals(0, new BigDecimal("0.80").compareTo((BigDecimal) charge(nov).get("estimated_cost")));
        assertEquals("INR", charge(nov).get("currency"));
        assertNull(charge(util).get("estimated_cost"), "no utility rate yet");

        rate("IN", "MARKETING", "INR", "0.90", "2026-11-01"); // Meta changes its rates
        assertEquals(0, new BigDecimal("0.80").compareTo((BigDecimal) charge(nov).get("estimated_cost")), "an estimate already taken stays");
        String later = wamid();
        delivered(d, later, Instant.parse("2026-11-06T10:00:00Z"), "919800000004", "regular", "marketing");
        assertEquals(0, new BigDecimal("0.90").compareTo((BigDecimal) charge(later).get("estimated_cost")), "the new rate from its start date");
        String before = wamid();
        delivered(d, before, Instant.parse("2026-10-20T10:00:00Z"), "919800000005", "regular", "marketing");
        assertEquals(0, new BigDecimal("0.80").compareTo((BigDecimal) charge(before).get("estimated_cost")), "the old rate before it");

        rate("IN", "UTILITY", "INR", "0.12", "2026-10-01");
        assertEquals(0, new BigDecimal("0.12").compareTo((BigDecimal) charge(util).get("estimated_cost")), "a message that had no rate is filled in");

        JsonNode list = read(platform(get("/platform/wa-rate-card"), platformFinance, null));
        assertTrue(list.size() >= 4, list.toString());
        assertEquals(403, platform(post("/platform/wa-rate-card"), platformFinance, "{}").getResponse().getStatus(), "finance reads, admin writes");
        assertEquals(400, platform(post("/platform/wa-rate-card"), platformAdmin, "{\"market\":\"MARS\",\"category\":\"MARKETING\",\"currency\":\"INR\","
                + "\"unitCost\":1,\"validFrom\":\"2026-10-01\"}").getResponse().getStatus());
        assertEquals("2026-11-01", jdbc.queryForObject("SELECT valid_to FROM wa_rate_card WHERE market = 'IN' AND category = 'MARKETING' AND currency = 'INR' "
                + "AND valid_from = '2026-10-01'", String.class), "the old rate ends where the new one starts");

        long newest = jdbc.queryForObject("SELECT id FROM wa_rate_card WHERE market = 'IN' AND category = 'MARKETING' AND currency = 'INR' "
                + "AND valid_from = '2026-11-01'", Long.class);
        assertEquals(403, platform(delete("/platform/wa-rate-card/{id}", newest), platformFinance, null).getResponse().getStatus());
        assertEquals(204, platform(delete("/platform/wa-rate-card/{id}", newest), platformAdmin, null).getResponse().getStatus());
        assertNull(jdbc.queryForObject("SELECT valid_to FROM wa_rate_card WHERE market = 'IN' AND category = 'MARKETING' AND currency = 'INR' "
                + "AND valid_from = '2026-10-01'", String.class), "removing a mistaken rate reopens the previous one");
        assertEquals(0, new BigDecimal("0.90").compareTo((BigDecimal) charge(later).get("estimated_cost")), "estimates taken from it stay");
    }

    // ------------------------------------------------------------------------------------------------ views

    @Test
    void theMonthStartsAtMidnightInTheCompanysTimezoneAndTheLabelIsAlwaysThere() throws Exception {
        Map<String, Long> d = org("cost-ist", true);
        rate("IN", "MARKETING", "INR", "1.00", "2026-01-01");
        // 23:59:59 IST on 31 October = 22:29:59 server time: October. 00:00 IST on 1 November = 22:30 server time on 31 October: November.
        delivered(d, wamid(), Instant.parse("2026-10-31T18:29:59Z"), "919800000011", "regular", "marketing");
        delivered(d, wamid(), Instant.parse("2026-10-31T18:30:00Z"), "919800000012", "regular", "marketing");
        delivered(d, wamid(), Instant.parse("2026-11-15T08:00:00Z"), "971500000013", "regular", "marketing"); // AE: no INR rate, no USD rate

        JsonNode nov = read(tenant(get("/whatsapp/costs").param("companyId", "" + d.get("company")).param("from", "2026-11-01").param("to", "2026-11-30")
                .param("groupBy", "category"), d.get("admin")));
        assertTrue(nov.get("enabled").asBoolean());
        assertEquals("Estimate — Meta's invoice is authoritative.", nov.get("label").asText());
        assertEquals("Asia/Kolkata", nov.get("timezone").asText());
        assertEquals(2, nov.get("total").get("messages").asLong(), nov.toString());
        assertEquals(1, nov.get("total").get("unpriced").asLong(), "the UAE message has no rate");
        assertEquals(0, new BigDecimal("1.00").compareTo(amount(nov.get("total").get("estimated"), "INR")));
        assertEquals("MARKETING", nov.get("rows").get(0).get("key").asText());

        JsonNode byNumber = read(tenant(get("/whatsapp/costs").param("companyId", "" + d.get("company")).param("from", "2026-10-01").param("to", "2026-10-31"),
                d.get("admin")));
        assertEquals(1, byNumber.get("total").get("messages").asLong());
        assertEquals(pnid(d), byNumber.get("rows").get(0).get("key").asText());
        assertTrue(byNumber.get("rows").get(0).get("name").asText().startsWith("+9714"), "the number's display name");

        JsonNode byBranch = read(tenant(get("/whatsapp/costs").param("companyId", "" + d.get("company")).param("branchId", "" + d.get("branch"))
                .param("from", "2026-11-01").param("to", "2026-11-30").param("groupBy", "branch"), d.get("admin")));
        assertEquals(String.valueOf(d.get("branch")), byBranch.get("rows").get(0).get("key").asText());

        JsonNode organization = read(tenant(get("/whatsapp/costs/organization").param("organizationId", "" + d.get("org"))
                .param("from", "2026-11-01").param("to", "2026-11-30"), d.get("admin")));
        assertEquals(1, organization.get("rows").size());
        assertEquals(2, organization.get("total").get("messages").asLong());
        assertEquals("Estimate — Meta's invoice is authoritative.", organization.get("label").asText());

        Map<String, Long> off = org("cost-view-off", false);
        JsonNode disabled = read(tenant(get("/whatsapp/costs").param("companyId", "" + off.get("company")), off.get("admin")));
        assertFalse(disabled.get("enabled").asBoolean());
        assertEquals("Estimate — Meta's invoice is authoritative.", disabled.get("label").asText());
        assertEquals(0, disabled.get("rows").size());
    }

    @Test
    void ownScopeUsersAndNonOrgAdminsAreRefused() throws Exception {
        Map<String, Long> d = org("cost-own", true);
        Long agentRole = jdbc.queryForObject("SELECT role_id FROM users WHERE id = ?", Long.class, d.get("agent"));
        jdbc.update("INSERT INTO role_permissions (role_id, module_name, can_view, can_add, can_edit, can_delete, can_approve, can_assign, can_export, can_print) "
                + "VALUES (?, 'REPORTS_ANALYTICS', b'1', b'0', b'0', b'0', b'0', b'0', b'0', b'0')", agentRole);
        assertEquals(403, tenant(get("/whatsapp/costs").param("companyId", "" + d.get("company")).param("branchId", "" + d.get("branch")), d.get("agent"))
                .getResponse().getStatus(), "OWN agent (own_scope.enforced on)");
        assertEquals(403, tenant(get("/whatsapp/costs/organization").param("organizationId", "" + d.get("org")), d.get("agent")).getResponse().getStatus());
        assertEquals(200, tenant(get("/whatsapp/costs").param("companyId", "" + d.get("company")), d.get("admin")).getResponse().getStatus());
    }

    // ------------------------------------------------------------------------------------------------ actuals

    @Test
    void theActualsSyncReadsMetaWithTheNumbersOwnTokenAndRunningItAgainGivesTheSameRows() throws Exception {
        Map<String, Long> d = org("cost-actuals", true);
        flags.setOverride(FeatureFlag.WA_COST_ACTUALS_SYNC, d.get("org"), true, "it", "actuals");
        String waba = jdbc.queryForObject("SELECT waba_id FROM whatsapp_configurations WHERE id = ?", String.class, d.get("config"));
        String display = jdbc.queryForObject("SELECT display_phone_number FROM whatsapp_configurations WHERE id = ?", String.class, d.get("config"));
        long bucket = Instant.parse("2026-11-10T04:30:00Z").getEpochSecond(); // 10:00 IST
        String body = "{\"currency\":\"INR\",\"pricing_analytics\":{\"data\":[{\"data_points\":["
                + "{\"start\":" + bucket + ",\"end\":" + (bucket + 1800) + ",\"phone_number\":\"" + display.replaceAll("[^0-9]", "") + "\",\"country\":\"IN\","
                + "\"pricing_type\":\"REGULAR\",\"pricing_category\":\"MARKETING\",\"volume\":3,\"cost\":%s},"
                + "{\"start\":" + bucket + ",\"end\":" + (bucket + 1800) + ",\"phone_number\":\"15550001111\",\"country\":\"US\","
                + "\"pricing_type\":\"REGULAR\",\"pricing_category\":\"UTILITY\",\"volume\":1,\"cost\":0.1}]}]}}";
        when(graphApi.pricingAnalytics(argThat(c -> c != null && d.get("config").equals(c.getId())), eq(waba), anyLong(), anyLong(), eq("HALF_HOUR")))
                .thenReturn(json.readTree(body.formatted("2.55")));

        WhatsAppCostActualsJob.Result r = actualsJob.runOnce();
        assertTrue(r.accounts() >= 1 && r.points() >= 2, r.toString());
        when(graphApi.pricingAnalytics(argThat(c -> c != null && d.get("config").equals(c.getId())), eq(waba), anyLong(), anyLong(), eq("HALF_HOUR")))
                .thenReturn(json.readTree(body.formatted("2.70"))); // Meta's figure settled
        actualsJob.runOnce();
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM whatsapp_cost_actuals WHERE organization_id = ?", Integer.class, d.get("org")));
        Map<String, Object> mine = jdbc.queryForMap("SELECT * FROM whatsapp_cost_actuals WHERE organization_id = ? AND company_id IS NOT NULL", d.get("org"));
        assertEquals(0, new BigDecimal("2.70").compareTo((BigDecimal) mine.get("cost")));
        assertEquals(d.get("branch"), ((Number) mine.get("branch_id")).longValue());
        assertEquals("INR", mine.get("currency"));

        JsonNode view = read(tenant(get("/whatsapp/costs").param("companyId", "" + d.get("company")).param("from", "2026-11-10").param("to", "2026-11-10"),
                d.get("admin")));
        assertEquals(0, new BigDecimal("2.70").compareTo(amount(view.get("total").get("actual"), "INR")), view.toString());
        assertFalse(view.get("actualsSyncedAt").isNull());

        reset(graphApi);
        when(graphApi.pricingAnalytics(any(), eq(waba), anyLong(), anyLong(), anyString()))
                .thenThrow(new WhatsAppApiException("expired", null, 190, null));
        assertTrue(actualsJob.runOnce().failed() >= 1, "a Meta error is counted, the job carries on");
        verify(graphApi, never()).pricingAnalytics(argThat(c -> c != null && fixture.config(com.leads.it.fixture.Slot.A1a).equals(c.getId())),
                anyString(), anyLong(), anyLong(), anyString());
    }

    // ------------------------------------------------------------------------------------------------ settings, alert, send limit

    @Test
    void theAlertIsSentOncePerMonthWhenTheEstimatePassesTheTenantsAmount() throws Exception {
        Map<String, Long> d = org("cost-alert", true);
        rate("IN", "MARKETING", "INR", "0.80", "2026-01-01");
        MvcResult saved = tenant(put("/whatsapp/cost-settings").param("companyId", "" + d.get("company")).contentType("application/json")
                .content("{\"alertThreshold\":1.50,\"sendLimitEnabled\":false}"), d.get("admin"));
        assertEquals(200, saved.getResponse().getStatus(), saved.getResponse().getContentAsString());
        assertEquals("INR", read(saved).get("alertCurrency").asText(), "the company's currency by default");

        delivered(d, wamid(), clock.instant(), "919800000021", "regular", "marketing");
        alertJob.runOnce();
        assertEquals(0, alertEmails(d), "0.80 < 1.50: no alert");
        delivered(d, wamid(), clock.instant(), "919800000022", "regular", "marketing");
        alertJob.runOnce();
        assertEquals(1, alertEmails(d), "1.60 >= 1.50");
        alertJob.runOnce();
        assertEquals(1, alertEmails(d), "once a month");

        JsonNode view = read(tenant(get("/whatsapp/costs").param("companyId", "" + d.get("company")), d.get("admin")));
        assertTrue(view.get("threshold").get("exceeded").asBoolean(), view.toString());

        tenant(put("/whatsapp/cost-settings").param("companyId", "" + d.get("company")).contentType("application/json")
                .content("{\"alertThreshold\":1.00,\"alertCurrency\":\"INR\"}"), d.get("admin"));
        alertJob.runOnce();
        assertEquals(2, alertEmails(d), "a new amount allows a new alert");
        assertEquals(400, tenant(put("/whatsapp/cost-settings").param("companyId", "" + d.get("company")).contentType("application/json")
                .content("{\"sendLimitEnabled\":true}"), d.get("admin")).getResponse().getStatus(), "a limit needs a number");
    }

    private int alertEmails(Map<String, Long> d) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM email_outbox o JOIN users u ON u.email = o.to_address WHERE u.id = ? AND o.template = 'WHATSAPP_COST_ALERT'",
                Integer.class, d.get("admin"));
    }

    @Test
    void theSendLimitIsOffByDefaultAndOnlyTemplateSendsCount() throws Exception {
        Map<String, Long> d = org("cost-limit", true);
        tenant(put("/whatsapp/cost-settings").param("companyId", "" + d.get("company")).contentType("application/json")
                .content("{\"sendLimitEnabled\":true,\"monthlyBusinessInitiatedLimit\":2}"), d.get("admin"));
        fixture.inTx(() -> {
            WhatsAppConversation conv = em.find(WhatsAppConversation.class, d.get("conversation"));
            for (String type : new String[]{"TEMPLATE", "TEMPLATE", "TEXT", "TEXT"})
                em.persist(WhatsAppMessage.builder().conversation(conv).direction(MessageDirection.OUTBOUND).status(MessageStatus.SENT)
                        .messageType(type).bodyText("it").wamid("wamid.limit." + System.nanoTime()).build());
            return null;
        });
        Company company = fixture.inTx(() -> {
            Company c = em.find(Company.class, d.get("company"));
            c.getOrganization().getId();
            return c;
        });
        sendLimit.check(company, 1); // flag wa.tenant_send_limit off: never checked

        flags.setOverride(FeatureFlag.WA_TENANT_SEND_LIMIT, d.get("org"), true, "it", "limit");
        assertEquals(2, sendLimit.usage(company).used(), "service-window (text) replies are not counted");
        ApiException ex = assertThrows(ApiException.class, () -> sendLimit.check(company, 1));
        assertEquals(ErrorCode.WA_SEND_LIMIT, ex.getCode());
        assertEquals(429, ErrorCode.WA_SEND_LIMIT.status.value());
        assertEquals(2, ex.getDetails().get("limit"));

        tenant(put("/whatsapp/cost-settings").param("companyId", "" + d.get("company")).contentType("application/json")
                .content("{\"sendLimitEnabled\":false,\"monthlyBusinessInitiatedLimit\":2}"), d.get("admin"));
        sendLimit.check(company, 1); // the tenant switched it off
    }
}
