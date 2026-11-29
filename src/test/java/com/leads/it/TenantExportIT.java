package com.leads.it;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.config.JwtTokenProvider;
import com.leads.it.fixture.Slot;
import com.leads.model.entity.User;
import com.leads.tenant.data.TenantExports;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;

/**
 * Module 03 P2 (Step 6.4) item 4: the tenant export holds only the organization's rows (no id of another
 * organization), no secrets, is allowed while suspended, and the signed download link works for 24 hours only.
 */
class TenantExportIT extends AbstractIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired TenantExports exports;
    @Autowired JwtTokenProvider jwt;
    @Autowired jakarta.persistence.EntityManager em;
    private final ObjectMapper json = new ObjectMapper();

    private String tokenOf(long userId) { return fixture.inTx(() -> jwt.generateToken(em.find(User.class, userId))); }

    /** Every CSV of the ZIP as rows of column -> value. */
    private Map<String, List<Map<String, String>>> unzip(byte[] zip) throws Exception {
        Map<String, List<Map<String, String>>> tables = new TreeMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                if (!e.getName().endsWith(".csv")) { tables.put(e.getName(), List.of(Map.of("text", text))); continue; }
                List<List<String>> rows = parseCsv(text);
                List<String> header = rows.get(0);
                List<Map<String, String>> out = new ArrayList<>();
                for (List<String> r : rows.subList(1, rows.size())) {
                    Map<String, String> m = new LinkedHashMap<>();
                    for (int i = 0; i < header.size(); i++) m.put(header.get(i), r.get(i));
                    out.add(m);
                }
                tables.put(e.getName().replace(".csv", ""), out);
            }
        }
        return tables;
    }

    private static List<List<String>> parseCsv(String text) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (quoted) {
                if (ch == '"' && i + 1 < text.length() && text.charAt(i + 1) == '"') { cell.append('"'); i++; }
                else if (ch == '"') quoted = false;
                else cell.append(ch);
            } else if (ch == '"') quoted = true;
            else if (ch == ',') { row.add(cell.toString()); cell.setLength(0); }
            else if (ch == '\r') { }
            else if (ch == '\n') { row.add(cell.toString()); cell.setLength(0); rows.add(row); row = new ArrayList<>(); }
            else cell.append(ch);
        }
        return rows;
    }

    private JsonNode requestAndBuild(long org, String token) throws Exception {
        MockHttpServletResponse r = mvc.perform(post("/tenant/organizations/{id}/exports", org).header("Authorization", "Bearer " + token)).andReturn().getResponse();
        assertEquals(202, r.getStatus(), r.getContentAsString());
        long id = json.readTree(r.getContentAsString()).path("id").asLong();
        assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
        exports.processDue();
        return json.readTree(mvc.perform(get("/tenant/organizations/{id}/exports/{e}", org, id).header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getContentAsString());
    }

    private MockHttpServletResponse download(String path) throws Exception {
        var result = mvc.perform(get(path)).andReturn();
        if (result.getRequest().isAsyncStarted()) return mvc.perform(asyncDispatch(result)).andReturn().getResponse();
        return result.getResponse();
    }

    @Test
    void theExportHoldsOnlyTheOrganizationsRowsAndNoSecrets() throws Exception {
        Map<String, Long> ids = fixture.disposableOrg("export");
        long org = ids.get("org");
        String token = tokenOf(ids.get("admin"));
        JsonNode done = requestAndBuild(org, token);
        assertEquals("READY", done.path("status").asText(), done.toString());
        String path = done.path("downloadPath").asText();
        assertTrue(path.startsWith("/public/exports/"), path);

        MockHttpServletResponse file = download(path);
        assertEquals(200, file.getStatus());
        assertTrue(file.getHeader("Content-Disposition").contains(".zip"));
        Map<String, List<Map<String, String>>> t = unzip(file.getContentAsByteArray());

        assertEquals(List.of(String.valueOf(org)), t.get("organizations").stream().map(r -> r.get("id")).toList());
        assertEquals(Set.of(String.valueOf(ids.get("company"))), new HashSet<>(t.get("companies").stream().map(r -> r.get("id")).toList()));
        assertEquals(Set.of(String.valueOf(ids.get("inboundMessage")), String.valueOf(ids.get("outboundMessage"))),
                new HashSet<>(t.get("whatsapp_messages").stream().map(r -> r.get("id")).toList()));
        // No id of any other organization anywhere: every organization_id / company_id / branch_id column is ours.
        Set<String> ourCompanies = Set.of(String.valueOf(ids.get("company")));
        Set<String> ourBranches = Set.of(String.valueOf(ids.get("branch")));
        for (Map.Entry<String, List<Map<String, String>>> e : t.entrySet()) {
            for (Map<String, String> row : e.getValue()) {
                if (row.containsKey("organization_id") && !row.get("organization_id").isEmpty())
                    assertEquals(String.valueOf(org), row.get("organization_id"), e.getKey());
                if (row.containsKey("company_id") && !row.get("company_id").isEmpty()) assertTrue(ourCompanies.contains(row.get("company_id")), e.getKey());
                if (row.containsKey("branch_id") && !row.get("branch_id").isEmpty()) assertTrue(ourBranches.contains(row.get("branch_id")), e.getKey());
            }
        }
        for (Slot s : Slot.values()) {
            assertFalse(t.get("leads").stream().anyMatch(r -> r.get("id").equals(String.valueOf(fixture.lead(s)))), "lead of " + s);
        }
        // No secrets.
        assertFalse(t.get("users").get(0).containsKey("password"));
        assertFalse(t.get("whatsapp_configurations").get(0).containsKey("access_token"));
        assertFalse(t.get("invitations").get(0).containsKey("token_hash"));
        assertFalse(t.containsKey("refresh_tokens"));
        String all = t.toString();
        assertFalse(all.contains("it-dsp-secret-token"), "the WhatsApp token is not in the export");
        assertTrue(t.get("manifest.json").get(0).get("text").contains("\"whatsapp_messages\" : 2"));
    }

    @Test
    void aSuspendedTenantCanStillExportAndTheLinkExpires() throws Exception {
        Map<String, Long> ids = fixture.disposableOrg("export-suspended");
        long org = ids.get("org");
        jdbc.update("UPDATE organizations SET status = 'SUSPENDED', status_changed_at = NOW(6) WHERE id = ?", org);
        String token = tokenOf(ids.get("admin"));
        JsonNode done = requestAndBuild(org, token);
        assertEquals("READY", done.path("status").asText(), done.toString());
        String path = done.path("downloadPath").asText();

        assertEquals(404, download(path.replaceAll("sig=[0-9a-f]+", "sig=" + "0".repeat(64))).getStatus(), "a forged signature");
        assertEquals(404, download(path.replaceAll("expires=\\d+", "expires=" + (System.currentTimeMillis() / 1000 + 999_999))).getStatus(), "a longer expiry is not signed");
        jdbc.update("UPDATE organization_exports SET expires_at = NOW(6) - INTERVAL 1 SECOND WHERE id = ?", done.path("id").asLong());
        assertEquals(404, download(path).getStatus(), "expired after 24 hours");
        exports.processDue();
        assertEquals("EXPIRED", jdbc.queryForObject("SELECT status FROM organization_exports WHERE id = ?", String.class, done.path("id").asLong()));
    }

    @Test
    void oneExportAtATimeAndOnlyTheOrgAdmin() throws Exception {
        Map<String, Long> ids = fixture.disposableOrg("export-once");
        long org = ids.get("org");
        String token = tokenOf(ids.get("admin"));
        assertEquals(202, mvc.perform(post("/tenant/organizations/{id}/exports", org).header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus());
        assertEquals(409, mvc.perform(post("/tenant/organizations/{id}/exports", org).header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus());
        assertEquals(403, mvc.perform(post("/tenant/organizations/{id}/exports", org)
                .header("Authorization", "Bearer " + tokenOf(ids.get("agent")))).andReturn().getResponse().getStatus(), "an agent cannot export");
        exports.processDue();
    }
}
