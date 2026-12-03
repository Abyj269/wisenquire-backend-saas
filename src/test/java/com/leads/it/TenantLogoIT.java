package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.it.fixture.Persona;
import com.leads.it.fixture.Slot;
import com.leads.model.entity.User;
import com.leads.storage.FileStore;
import com.leads.tenant.logo.LogoMigrationJob;
import com.leads.tenant.logo.LogoService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * Module 03 P4 (Step 8.1): logos in object storage behind tenant.logo_storage: upload, serve, replace (old file
 * deleted), validation, cross-organization refusal, the stored URL kept on update, the quotation PDF inlining the stored
 * logo, the base64 migration job, and the reference data.
 */
class TenantLogoIT extends AbstractIntegrationTest {

    static final byte[] PNG = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==");
    /** The same 1 x 1 image, another colour (another hash). */
    static final byte[] PNG2 = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==");

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired FeatureFlags flags;
    @Autowired JwtTokenProvider jwt;
    @Autowired EntityManager em;
    @Autowired FileStore files;
    @Autowired LogoService logos;
    @Autowired LogoMigrationJob migration;

    private MvcResult call(MockHttpServletRequestBuilder b, String token) throws Exception {
        if (token != null) b = b.header("Authorization", "Bearer " + token);
        return mvc.perform(b).andReturn();
    }

    private String adminToken(long org) {
        long admin = jdbc.queryForObject("SELECT owner_user_id FROM organizations WHERE id = ?", Long.class, org);
        return fixture.inTx(() -> jwt.generateToken(em.find(User.class, admin)));
    }

    private static MockMultipartFile file(byte[] bytes, String name) { return new MockMultipartFile("file", name, "image/png", bytes); }

    @Test
    void uploadServeReplaceAndRefuse() throws Exception {
        Map<String, Long> ids = fixture.disposableOrg("logo");
        long org = ids.get("org"), company = ids.get("company");
        String token = adminToken(org);
        try {
            assertEquals(404, call(multipart("/tenant/companies/{id}/logo", company).file(file(PNG, "a.png")), token).getResponse().getStatus(), "flag off");
            flags.setOverride(FeatureFlag.TENANT_LOGO_STORAGE, org, true, "it", "logos");

            JsonNode up = json.readTree(call(multipart("/tenant/companies/{id}/logo", company).file(file(PNG, "a.png")), token).getResponse().getContentAsString());
            String url = up.get("logoUrl").asText();
            assertTrue(url.startsWith("public/logos/companies/" + company + "?v="), url);
            Map<String, Object> row = jdbc.queryForMap("SELECT logo_key, logo_hash, logo_url FROM companies WHERE id = ?", company);
            String key = (String) row.get("logo_key");
            assertTrue(key.startsWith("org/" + org + "/branding/company-" + company + "-") && key.endsWith(".png"), key);
            assertTrue(((String) row.get("logo_url")).startsWith("data:image/png;base64,"), "dual write: the old column still has the logo");

            MvcResult served = call(get("/" + url.substring(0, url.indexOf('?'))), null);
            assertEquals(200, served.getResponse().getStatus());
            assertArrayEquals(PNG, served.getResponse().getContentAsByteArray());
            assertEquals("image/png", served.getResponse().getContentType());
            assertTrue(served.getResponse().getHeader("Cache-Control").contains("max-age"));

            // The API returns the URL; sending it back unchanged keeps the stored logo.
            JsonNode listed = json.readTree(call(get("/tenant/companies").param("organizationId", String.valueOf(org)), token).getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertEquals(url, listed.get(0).get("logoUrl").asText());
            MvcResult kept = call(put("/tenant/companies/{id}", company).contentType("application/json").content(json.writeValueAsString(Map.of(
                    "name", listed.get(0).get("name").asText(), "code", listed.get(0).get("code").asText(), "logoUrl", url,
                    "timezone", listed.get(0).get("timezone").asText()))), token);
            assertEquals(200, kept.getResponse().getStatus(), kept.getResponse().getContentAsString());
            assertEquals(key, jdbc.queryForObject("SELECT logo_key FROM companies WHERE id = ?", String.class, company));

            // Replace: new key, old file gone.
            call(multipart("/tenant/companies/{id}/logo", company).file(file(PNG2, "b.png")), token);
            String newKey = jdbc.queryForObject("SELECT logo_key FROM companies WHERE id = ?", String.class, company);
            assertNotEquals(key, newKey);
            assertThrows(NoSuchElementException.class, () -> files.get(key).close());

            // Refused: not an image, too large; another organization's company.
            assertEquals(400, call(multipart("/tenant/companies/{id}/logo", company).file(file("GIF89a....".getBytes(), "x.png")), token).getResponse().getStatus());
            assertEquals(400, call(multipart("/tenant/companies/{id}/logo", company).file(file(new byte[400 * 1024 + 1], "big.png")), token).getResponse().getStatus());
            long other = fixture.disposableOrg("logo-other").get("company");
            int cross = call(multipart("/tenant/companies/{id}/logo", other).file(file(PNG, "a.png")), token).getResponse().getStatus();
            assertTrue(cross == 403 || cross == 404, "cross-organization: " + cross);

            // Delete: both columns cleared, file gone, nothing served.
            assertEquals(204, call(delete("/tenant/companies/{id}/logo", company), token).getResponse().getStatus());
            assertNull(jdbc.queryForObject("SELECT logo_url FROM companies WHERE id = ?", String.class, company));
            assertThrows(NoSuchElementException.class, () -> files.get(newKey).close());
            assertEquals(404, call(get("/public/logos/companies/{id}", company), null).getResponse().getStatus());
        } finally {
            flags.clearOverride(FeatureFlag.TENANT_LOGO_STORAGE, org);
        }
    }

    @Test
    void theQuotationPdfInlinesTheStoredLogoReadOutsideTheTransaction() throws Exception {
        long org = fixture.org('A');
        long company = fixture.company(Slot.A1a);
        Long quotation = fixture.freshQuotation(Slot.A1a, fixture.freshLead(Slot.A1a), null);
        String before = jdbc.queryForObject("SELECT logo_url FROM companies WHERE id = ?", String.class, company);
        String token = fixture.token('A', Persona.ORG_ADMIN);
        flags.setOverride(FeatureFlag.TENANT_LOGO_STORAGE, org, true, "it", "logos");
        try {
            jdbc.update("UPDATE branches SET logo_url = NULL, logo_key = NULL WHERE id = (SELECT branch_id FROM leads WHERE id = (SELECT lead_id FROM quotations WHERE id = ?))", quotation);
            assertEquals(200, call(multipart("/tenant/companies/{id}/logo", company).file(file(PNG, "a.png")), token).getResponse().getStatus());
            assertEquals("data:image/png;base64," + Base64.getEncoder().encodeToString(PNG), logos.pdfLogo(quotation));
            MvcResult pdf = call(get("/quotations/{id}/pdf", quotation), token);
            assertEquals(200, pdf.getResponse().getStatus());
            assertEquals("%PDF", new String(pdf.getResponse().getContentAsByteArray(), 0, 4));
        } finally {
            call(delete("/tenant/companies/{id}/logo", company), token);
            jdbc.update("UPDATE companies SET logo_url = ? WHERE id = ?", before, company);
            flags.clearOverride(FeatureFlag.TENANT_LOGO_STORAGE, org);
        }
    }

    @Test
    void theMigrationJobCopiesBase64LogosOnceAndOnlyWithTheFlag() throws Exception {
        Map<String, Long> ids = fixture.disposableOrg("logo-migrate");
        long org = ids.get("org"), company = ids.get("company"), branch = ids.get("branch");
        String dataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(PNG);
        jdbc.update("UPDATE companies SET logo_url = ? WHERE id = ?", dataUri, company);
        jdbc.update("UPDATE branches SET logo_url = 'data:image/png;base64,bm90IGFuIGltYWdl' WHERE id = ?", branch); // not an image
        try {
            assertEquals(0, migration.runOnce(List.of(org)), "flag off: nothing moves");
            flags.setOverride(FeatureFlag.TENANT_LOGO_STORAGE, org, true, "it", "logos");
            assertEquals(1, migration.runOnce(List.of(org)), "the company logo; the broken branch logo stays as it is");
            assertEquals(0, migration.runOnce(List.of(org)), "safe to run again");
            String key = jdbc.queryForObject("SELECT logo_key FROM companies WHERE id = ?", String.class, company);
            try (var in = files.get(key)) { assertArrayEquals(PNG, in.readAllBytes()); }
            assertEquals(dataUri, jdbc.queryForObject("SELECT logo_url FROM companies WHERE id = ?", String.class, company), "expand step: kept");
            assertNull(jdbc.queryForObject("SELECT logo_key FROM branches WHERE id = ?", String.class, branch));
        } finally {
            flags.clearOverride(FeatureFlag.TENANT_LOGO_STORAGE, org);
        }
    }

    @Test
    void referenceDataIsIndiaFirstWithTheSevenZones() throws Exception {
        long org = fixture.disposableOrg("reference").get("org");
        JsonNode r = json.readTree(call(get("/tenant/reference-data").param("organizationId", String.valueOf(org)), adminToken(org))
                .getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals("INR", r.get("currencies").get(0).get("value").asText());
        assertEquals("AED", r.get("currencies").get(1).get("value").asText());
        assertEquals(7, r.get("timezones").size());
        assertEquals("Asia/Kolkata", r.get("timezones").get(0).get("value").asText());
        assertEquals("INR", r.get("defaults").get("currency").asText());
        assertEquals("Asia/Kolkata", r.get("defaults").get("timezone").asText());
        long other = fixture.disposableOrg("reference-other").get("org");
        int status = call(get("/tenant/reference-data").param("organizationId", String.valueOf(other)), adminToken(org)).getResponse().getStatus();
        assertTrue(status == 403 || status == 404, "another organization: " + status);
    }
}
