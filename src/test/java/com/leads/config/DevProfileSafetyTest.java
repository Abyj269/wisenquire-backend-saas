package com.leads.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Safety (2026-12-06): application.yml still makes windows-dev the default profile. Its developer-only features (login
 * code in the API response, API docs) are on only with APP_DEV_MACHINE=true, so a server started without
 * SPRING_PROFILES_ACTIVE exposes neither.
 */
class DevProfileSafetyTest {

    private static MockEnvironment withDevProfile(String devMachine) throws Exception {
        MockEnvironment env = new MockEnvironment();
        if (devMachine != null) env.setProperty("APP_DEV_MACHINE", devMachine);
        for (var source : new YamlPropertySourceLoader().load("dev", new ClassPathResource("application-windows-dev.yml")))
            env.getPropertySources().addLast(source);
        for (var source : new YamlPropertySourceLoader().load("base", new ClassPathResource("application.yml")))
            env.getPropertySources().addLast(source);
        return env;
    }

    @Test
    void aServerOnTheDefaultProfileExposesNoLoginCodeAndNoApiDocs() throws Exception {
        MockEnvironment env = withDevProfile(null);
        assertEquals("false", env.getProperty("app.security.otp.expose-in-response"));
        assertEquals("false", env.getProperty("springdoc.api-docs.enabled"));
        assertEquals("false", env.getProperty("springdoc.swagger-ui.enabled"));
    }

    @Test
    void aDeveloperMachineKeepsTheConveniences() throws Exception {
        MockEnvironment env = withDevProfile("true");
        assertEquals("true", env.getProperty("app.security.otp.expose-in-response"));
        assertEquals("true", env.getProperty("springdoc.api-docs.enabled"));
        assertEquals("true", env.getProperty("springdoc.swagger-ui.enabled"));
    }

    @Test
    void theDemoDefaultsLiveOnlyInTheDevProfile() throws Exception {
        MockEnvironment base = new MockEnvironment();
        for (var source : new YamlPropertySourceLoader().load("base", new ClassPathResource("application.yml")))
            base.getPropertySources().addLast(source);
        assertEquals("", base.getProperty("app.security.super-admin.email"), "no built-in admin outside windows-dev");
        assertEquals("", base.getProperty("app.security.super-admin.password"));
        assertEquals("", base.getProperty("spring.mail.username"));
        MockEnvironment dev = withDevProfile(null);
        assertFalse(dev.getProperty("app.security.super-admin.email", "").isBlank(), "local development still gets its first login");
        assertFalse(dev.getProperty("spring.mail.username", "").isBlank());
    }
}
