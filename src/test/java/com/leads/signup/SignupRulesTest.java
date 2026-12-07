package com.leads.signup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** Step 6.9a: sign-up input rules, the email-domain list and the Turnstile check. */
class SignupRulesTest {

    @Test
    void emailsAndPhones() {
        assertEquals("owner@acme.example", SignupRules.normaliseEmail("  Owner@ACME.example "));
        assertTrue(SignupRules.validEmail("owner@acme.example"));
        assertFalse(SignupRules.validEmail("owner@acme"));
        assertFalse(SignupRules.validEmail("no-at.example"));
        assertTrue(SignupRules.validPhone("+971 50 123 4567"));
        assertTrue(SignupRules.validPhone(null));
        assertFalse(SignupRules.validPhone("call me"));
    }

    @Test
    void gstinAndIndianState() {
        assertTrue(SignupRules.validGstin("27AAPFU0939F1ZV"));
        assertFalse(SignupRules.validGstin("27AAPFU0939F1AV"), "14th character must be Z");
        assertFalse(SignupRules.validGstin("27aapfu0939f1zv"));
        assertTrue(SignupRules.gstinMatchesState("27AAPFU0939F1ZV", "27"));
        assertFalse(SignupRules.gstinMatchesState("27AAPFU0939F1ZV", "29"));
        assertTrue(SignupRules.gstinMatchesState("27AAPFU0939F1ZV", null));
        assertTrue(SignupRules.validIndianState("07"));
        assertTrue(SignupRules.validIndianState("97"));
        assertFalse(SignupRules.validIndianState("45"));
        assertFalse(SignupRules.validIndianState("7"));
    }

    @Test
    void networkPrefixAndNames() {
        assertEquals("203.0.113.0/24", SignupRules.ipPrefix("203.0.113.77"));
        assertEquals("2001:db8:1:2::/64", SignupRules.ipPrefix("2001:db8:1:2:3:4:5:6"));
        assertEquals("unknown", SignupRules.ipPrefix(null));
        assertArrayEquals(new String[]{"Ada", "Lovelace King"}, SignupRules.splitName("  Ada   Lovelace King "));
        assertArrayEquals(new String[]{"Madonna", null}, SignupRules.splitName("Madonna"));
    }

    @Test
    void currencyAndZoneFollowTheCountry() {
        assertEquals("INR", ProvisioningService.currencyOf("IN"));
        assertEquals("AED", ProvisioningService.currencyOf("AE"));
        assertEquals("SAR", ProvisioningService.currencyOf("SA"));
        assertEquals("Asia/Kolkata", ProvisioningService.zoneFor("IN", null));
        assertEquals("Asia/Dubai", ProvisioningService.zoneFor("IN", "Asia/Dubai"), "a supported choice is kept");
        assertEquals("Asia/Kolkata", ProvisioningService.zoneFor("IN", "Europe/London"), "an unsupported zone falls back");
    }

    @Test
    void disposableDomainsIncludingSubDomainsAndOverrides() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        // No platform override rows: Mockito answers an empty list.
        EmailDomainPolicy policy = new EmailDomainPolicy(jdbc, false);
        assertTrue(policy.bundledSize() > 40);
        assertEquals(EmailDomainPolicy.Verdict.DISPOSABLE, policy.check("x@mailinator.com"));
        assertEquals(EmailDomainPolicy.Verdict.DISPOSABLE, policy.check("x@eu.mailinator.com"));
        assertEquals(EmailDomainPolicy.Verdict.ALLOWED, policy.check("owner@acme.example"));
        assertEquals(EmailDomainPolicy.Verdict.NO_MAIL_SERVER, policy.check("no-domain"));
        assertEquals("acme.example", EmailDomainPolicy.domainOf("A@Acme.Example"));
    }

    private static HttpServer siteverify(String body, AtomicReference<String> seen) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/siteverify", ex -> {
            seen.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        return server;
    }

    @Test
    void turnstileAcceptsOnlyAConfirmedToken() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        HttpServer ok = siteverify("{\"success\":true}", seen);
        try {
            String url = "http://127.0.0.1:" + ok.getAddress().getPort() + "/siteverify";
            CaptchaVerifier v = new CaptchaVerifier("turnstile", "test-secret", false, url, new ObjectMapper());
            v.verify("widget-token", "203.0.113.5");
            assertTrue(seen.get().contains("secret=test-secret") && seen.get().contains("response=widget-token") && seen.get().contains("remoteip=203.0.113.5"));
            ApiException missing = assertThrows(ApiException.class, () -> v.verify(" ", "203.0.113.5"));
            assertEquals(ErrorCode.VALIDATION_FAILED, missing.getCode());
        } finally {
            ok.stop(0);
        }
        HttpServer refused = siteverify("{\"success\":false,\"error-codes\":[\"invalid-input-response\"]}", seen);
        try {
            String url = "http://127.0.0.1:" + refused.getAddress().getPort() + "/siteverify";
            CaptchaVerifier v = new CaptchaVerifier("turnstile", "test-secret", false, url, new ObjectMapper());
            assertEquals(ErrorCode.VALIDATION_FAILED, assertThrows(ApiException.class, () -> v.verify("bad", null)).getCode());
        } finally {
            refused.stop(0);
        }
    }

    @Test
    void turnstileWithoutASecretRefusesAndDisabledModeSkips() {
        CaptchaVerifier noSecret = new CaptchaVerifier("turnstile", "", false, CaptchaVerifier.VERIFY_URL, new ObjectMapper());
        assertEquals(ErrorCode.FEATURE_DISABLED, assertThrows(ApiException.class, () -> noSecret.verify("t", null)).getCode());
        noSecret.verifyForPasswordReset(null, null); // password reset not switched on: nothing is checked
        CaptchaVerifier disabled = new CaptchaVerifier("disabled", "", true, CaptchaVerifier.VERIFY_URL, new ObjectMapper());
        disabled.verify(null, null);
        disabled.verifyForPasswordReset(null, null);
        assertTrue(disabled.disabled());
    }

    @Test
    void freeMailProvidersAreRecognised() {
        assertTrue(SignupRules.freeMailDomain("gmail.com"));
        assertTrue(SignupRules.freeMailDomain("Outlook.com"));
        assertTrue(SignupRules.freeMailDomain("yahoo.co.in"));
        assertFalse(SignupRules.freeMailDomain("keralaautohub.in"));
        assertFalse(SignupRules.freeMailDomain(null));
    }
}
