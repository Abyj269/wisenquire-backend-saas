package com.leads.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Safety (2026-12-06): the prod checks that warn by default and refuse to start only in strict mode. */
class ProductionSafetyChecksTest {

    @Test
    void stagingStyleSettingsAreReportedByName() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("app.captcha.mode", "turnstile")
                .withProperty("app.captcha.secret", "1x0000000000000000000000000000000AA")
                .withProperty("app.signup.mx-check", "false");
        List<String> problems = ProductionSafetyConfiguration.softProblems(env);
        assertEquals(4, problems.size(), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("PLATFORM_JWT_SECRET")));
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("WHATSAPP_VERIFY_TOKEN")));
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("TURNSTILE_SECRET")));
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("SIGNUP_MX_CHECK")));
        assertFalse(problems.toString().contains("1x0000"), "values are never put in the message");
    }

    @Test
    void realSettingsPass() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("PLATFORM_JWT_SECRET", "x".repeat(64))
                .withProperty("WHATSAPP_VERIFY_TOKEN", "a-real-token")
                .withProperty("app.captcha.mode", "turnstile")
                .withProperty("app.captcha.secret", "0x4AAAAAAABBBBBBBBccccccccDDDDDDDD")
                .withProperty("app.signup.mx-check", "true");
        assertEquals(List.of(), ProductionSafetyConfiguration.softProblems(env));
        assertFalse(ProductionSafetyConfiguration.softProblems(new MockEnvironment()
                .withProperty("PLATFORM_JWT_SECRET", "x").withProperty("WHATSAPP_VERIFY_TOKEN", "y")
                .withProperty("app.captcha.mode", "disabled").withProperty("app.captcha.secret", "1x0000000000000000000000000000000AA"))
                .stream().anyMatch(p -> p.startsWith("TURNSTILE")), "captcha off: the secret is not used");
    }

    @Test
    void turnstileTestKeysAreRecognised() {
        assertTrue(ProductionSafetyConfiguration.turnstileTestSecret("1x0000000000000000000000000000000AA"));
        assertTrue(ProductionSafetyConfiguration.turnstileTestSecret("2x0000000000000000000000000000000AA"));
        assertTrue(ProductionSafetyConfiguration.turnstileTestSecret("3x0000000000000000000000000000000AA"));
        assertFalse(ProductionSafetyConfiguration.turnstileTestSecret("0x4AAAAAAABBBBBBBBccccccccDDDDDDDD"));
        assertFalse(ProductionSafetyConfiguration.turnstileTestSecret(null));
    }

    @Test
    void warnByDefaultRefuseWhenStrict() {
        List<String> problems = List.of("SIGNUP_MX_CHECK=false");
        assertNotNull(ProductionSafetyConfiguration.enforce(problems, false), "existing client servers keep starting");
        assertThrows(IllegalStateException.class, () -> ProductionSafetyConfiguration.enforce(problems, true));
        assertNull(ProductionSafetyConfiguration.enforce(List.of(), true), "nothing to report: starts");
    }
}
