package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.User;
import com.leads.platform.tools.AnnouncementService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/** Step 6.7 (module 21 item 4): announcements, the flag write API and AI rates in the platform console. */
class PlatformToolsIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired PasswordEncoder encoder;
    @Autowired ObjectMapper json;
    @Autowired Clock clock;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired AnnouncementService announcementService;
    @Autowired jakarta.persistence.EntityManager em;

    private PlatformTestSupport platform;
    private PlatformTestSupport.PlatformUser admin;
    private String adminToken;
    private String supportToken;
    private final List<Long> created = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        platform = new PlatformTestSupport(jdbc, encoder, mvc, json, clock);
        flags.setDefault(FeatureFlag.PLATFORM_REALM, true);
        admin = platform.user("PLATFORM_ADMIN", true);
        adminToken = platform.token(admin);
        supportToken = platform.token(platform.user("SUPPORT", true));
    }

    @AfterEach
    void cleanUp() {
        for (Long id : created) jdbc.update("DELETE FROM announcements WHERE id = ?", id);
        announcementService.clearCache();
        flags.setDefault(FeatureFlag.PLATFORM_REALM, false);
    }

    private MvcResult send(MockHttpServletRequestBuilder b, String token, String body) throws Exception {
        b = PlatformTestSupport.fromRandomIp(b).header("Authorization", "Bearer " + token);
        if (body != null) b = b.contentType("application/json").content(body);
        return mvc.perform(b).andReturn();
    }

    private JsonNode body(MvcResult r) throws Exception { return json.readTree(r.getResponse().getContentAsString()); }

    private int status(MvcResult r) { return r.getResponse().getStatus(); }

    private long announce(String body) throws Exception {
        MvcResult r = send(post("/platform/announcements"), adminToken, body);
        assertEquals(201, status(r), r.getResponse().getContentAsString());
        long id = body(r).get("id").asLong();
        created.add(id);
        return id;
    }

    private List<Long> seenBy(long userId) throws Exception {
        String token = fixture.inTx(() -> jwt.generateToken(em.find(User.class, userId)));
        List<Long> ids = new ArrayList<>();
        for (JsonNode a : body(send(get("/me/announcements"), token, null))) ids.add(a.get("id").asLong());
        return ids;
    }

    @Test
    void announcementsReachTheirAudienceInTheirWindowWithoutHtml() throws Exception {
        Map<String, Long> x = fixture.disposableOrg("ann-x");
        Map<String, Long> y = fixture.disposableOrg("ann-y");
        String plan = "IT-GOLD-" + System.nanoTime() % 100000;
        jdbc.update("UPDATE organizations SET subscription_plan = ? WHERE id = ?", plan, y.get("org"));

        long all = announce("{\"audience\":\"ALL\",\"severity\":\"INFO\",\"title\":\"Maintenance <b>tonight</b>\",\"body\":\"<script>alert(1)</script>**Down** 02:00-03:00\"}");
        long toPlan = announce("{\"audience\":\"PLAN\",\"planCode\":\"" + plan.toLowerCase() + "\",\"severity\":\"WARN\",\"title\":\"Plan news\",\"body\":\"For gold\"}");
        long toX = announce("{\"audience\":\"ORG\",\"organizationId\":" + x.get("org") + ",\"severity\":\"CRITICAL\",\"title\":\"Your account\",\"body\":\"Call us\"}");
        long future = announce("{\"audience\":\"ALL\",\"title\":\"Later\",\"body\":\"Not yet\",\"startsAt\":\"2099-01-01T00:00:00\"}");
        long ended = announce("{\"audience\":\"ALL\",\"title\":\"Over\",\"body\":\"Gone\",\"startsAt\":\"2020-01-01T00:00:00\",\"endsAt\":\"2020-01-02T00:00:00\"}");

        List<Long> forX = seenBy(x.get("agent"));
        assertTrue(forX.contains(all) && forX.contains(toX) && !forX.contains(toPlan), "X: " + forX);
        assertEquals(toX, forX.get(0), "CRITICAL first");
        List<Long> forY = seenBy(y.get("admin"));
        assertTrue(forY.contains(all) && forY.contains(toPlan) && !forY.contains(toX), "Y: " + forY);
        assertFalse(forX.contains(future) || forX.contains(ended), "only inside the date window");

        JsonNode stored = body(send(get("/platform/announcements"), supportToken, null));
        JsonNode first = null;
        for (JsonNode a : stored) if (a.get("id").asLong() == all) first = a;
        assertEquals("Maintenance tonight", first.get("title").asText());
        assertEquals("alert(1)**Down** 02:00-03:00", first.get("body").asText(), "HTML tags removed, Markdown kept");
        assertEquals(plan, jdbc.queryForObject("SELECT plan_code FROM announcements WHERE id = ?", String.class, toPlan));

        // A change is visible at once on this instance (the cache is cleared on write).
        assertEquals(200, status(send(put("/platform/announcements/{id}", toX), adminToken,
                "{\"audience\":\"ORG\",\"organizationId\":" + y.get("org") + ",\"severity\":\"INFO\",\"title\":\"Moved\",\"body\":\"Now for Y\"}")));
        assertFalse(seenBy(x.get("agent")).contains(toX));
        assertTrue(seenBy(y.get("admin")).contains(toX));
        assertEquals(204, status(send(delete("/platform/announcements/{id}", toX), adminToken, null)));
        assertFalse(seenBy(y.get("admin")).contains(toX));

        assertEquals(400, status(send(post("/platform/announcements"), adminToken, "{\"audience\":\"PLAN\",\"title\":\"t\",\"body\":\"b\"}")), "PLAN needs planCode");
        assertEquals(400, status(send(post("/platform/announcements"), adminToken,
                "{\"audience\":\"ALL\",\"title\":\"t\",\"body\":\"b\",\"startsAt\":\"2030-01-02T00:00:00\",\"endsAt\":\"2030-01-01T00:00:00\"}")));
        assertEquals(403, status(send(post("/platform/announcements"), supportToken, "{\"audience\":\"ALL\",\"title\":\"t\",\"body\":\"b\"}")));
        assertTrue(jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE entity_type = 'announcement' AND impersonated_by = ?", Integer.class, admin.id()) >= 7);
    }

    @Test
    void flagsCanBeReadAndChangedExceptTheRealmItself() throws Exception {
        Map<String, Long> d = fixture.disposableOrg("flags-api");
        JsonNode list = body(send(get("/platform/feature-flags"), supportToken, null));
        assertEquals(FeatureFlag.values().length, list.size());

        String key = FeatureFlag.DOCUMENTS_COMPANY_CODE_PREFIX.key;
        assertEquals(204, status(send(put("/platform/feature-flags/{key}/orgs/{org}", key, d.get("org")), adminToken, "{\"enabled\":true,\"reason\":\"pilot org\"}")));
        assertTrue(flags.isOn(FeatureFlag.DOCUMENTS_COMPANY_CODE_PREFIX, d.get("org")));
        assertEquals("platform:" + admin.id(), jdbc.queryForObject("SELECT set_by FROM feature_flag_overrides WHERE flag_key = ? AND organization_id = ?",
                String.class, key, d.get("org")));
        assertEquals(204, status(send(delete("/platform/feature-flags/{key}/orgs/{org}", key, d.get("org")), adminToken, null)));
        assertFalse(flags.isOn(FeatureFlag.DOCUMENTS_COMPANY_CODE_PREFIX, d.get("org")));

        String unused = FeatureFlag.BILLING_EINVOICE.key;
        boolean before = flags.isOn(FeatureFlag.BILLING_EINVOICE, null);
        assertEquals(204, status(send(put("/platform/feature-flags/{key}", unused), adminToken, "{\"enabled\":" + !before + "}")));
        assertEquals(!before, flags.isOn(FeatureFlag.BILLING_EINVOICE, null));
        assertEquals(204, status(send(put("/platform/feature-flags/{key}", unused), adminToken, "{\"enabled\":" + before + "}")));

        assertEquals(409, status(send(put("/platform/feature-flags/{key}", "platform.realm"), adminToken, "{\"enabled\":false}")), "the console cannot switch itself off");
        assertTrue(flags.isOn(FeatureFlag.PLATFORM_REALM, null));
        assertEquals(404, status(send(put("/platform/feature-flags/{key}", "no.such.flag"), adminToken, "{\"enabled\":true}")));
        assertEquals(403, status(send(put("/platform/feature-flags/{key}", unused), supportToken, "{\"enabled\":true}")));
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE entity_type = 'feature-flag' AND impersonated_by = ?", Integer.class, admin.id()));
    }

    @Test
    void aiRatesAreSetByThePlatformAdminAndReadByFinance() throws Exception {
        String model = "it-model-" + System.nanoTime();
        assertEquals(204, status(send(put("/platform/ai-rates"), adminToken,
                "{\"provider\":\"openai\",\"model\":\"" + model + "\",\"inputRate\":1.25,\"outputRate\":10}")));
        String finance = platform.token(platform.user("FINANCE", true));
        JsonNode rates = body(send(get("/platform/ai-rates"), finance, null));
        JsonNode mine = null;
        for (JsonNode r : rates) if (model.equals(r.get("model").asText())) mine = r;
        assertNotNull(mine);
        assertEquals("OPENAI", mine.get("provider").asText());
        assertEquals(0, new java.math.BigDecimal("1.25").compareTo(mine.get("inputRate").decimalValue()));
        assertEquals(403, status(send(put("/platform/ai-rates"), finance, "{\"provider\":\"OPENAI\",\"model\":\"x\",\"inputRate\":1,\"outputRate\":1}")));
        assertEquals(400, status(send(put("/platform/ai-rates"), adminToken, "{\"provider\":\"NOPE\",\"model\":\"x\",\"inputRate\":1,\"outputRate\":1}")));
        assertEquals(400, status(send(put("/platform/ai-rates"), adminToken, "{\"provider\":\"OPENAI\",\"model\":\"x\",\"inputRate\":-1,\"outputRate\":1}")));
        jdbc.update("DELETE FROM platform_ai_model_rates WHERE model_name = ?", model);
    }
}
