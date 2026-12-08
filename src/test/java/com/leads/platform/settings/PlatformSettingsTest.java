package com.leads.platform.settings;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.signup.CaptchaVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Module 21 P3 (doc section 11): validation of each setting and the flag / console / server precedence. */
class PlatformSettingsTest {

    @Test
    void valuesAreValidatedAndNormalised() {
        assertEquals(Optional.of("25"), PlatformSetting.SIGNUP_LIMIT_PER_IP.normalise(" 25 "));
        assertEquals(Optional.of("1"), PlatformSetting.SIGNUP_LIMIT_PER_IP.normalise("1"));
        assertEquals(Optional.of("1000"), PlatformSetting.SIGNUP_LIMIT_PER_DOMAIN.normalise("1000"));
        for (String bad : new String[]{"0", "1001", "-3", "2.5", "abc", "", "99999999999"})
            assertTrue(PlatformSetting.SIGNUP_LIMIT_PER_NETWORK.normalise(bad).isEmpty(), bad);
        assertEquals(Optional.of("false"), PlatformSetting.SIGNUP_MX_CHECK.normalise("FALSE"));
        assertTrue(PlatformSetting.SIGNUP_MX_CHECK.normalise("yes").isEmpty());
        assertEquals(Optional.of("Acme CRM"), PlatformSetting.MAIL_PRODUCT_NAME.normalise("  Acme CRM "));
        for (String bad : new String[]{"A", "x".repeat(41), "<b>CRM</b>", "Say \"hi\"", "Line\nbreak"})
            assertTrue(PlatformSetting.MAIL_PRODUCT_NAME.normalise(bad).isEmpty(), bad);
        assertTrue(PlatformSetting.MAIL_PRODUCT_NAME.normalise(null).isEmpty());
    }

    @Test
    void everyKeyIsUniqueAndEveryServerDefaultIsValid() {
        java.util.Set<String> keys = new java.util.HashSet<>();
        for (PlatformSetting s : PlatformSetting.values()) {
            assertTrue(keys.add(s.key), "duplicate " + s.key);
            assertTrue(s.key.matches("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+"), s.key);
            assertTrue(s.normalise(s.propertyDefault).isPresent(), s.key + " default " + s.propertyDefault);
            assertEquals(Optional.of(s), PlatformSetting.byKey(s.key));
        }
        assertTrue(PlatformSetting.byKey("app.captcha.mode").isEmpty(), "security switches are never console settings");
    }

    private static PlatformSettings settings(boolean flagOn, Map<String, String> rows, AtomicInteger loads) throws Exception {
        FeatureFlags flags = mock(FeatureFlags.class);
        when(flags.isOn(FeatureFlag.PLATFORM_SETTINGS_DB, null)).thenReturn(flagOn);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        doAnswer(inv -> {
            loads.incrementAndGet();
            RowCallbackHandler h = inv.getArgument(1);
            for (Map.Entry<String, String> e : rows.entrySet()) {
                ResultSet rs = mock(ResultSet.class);
                when(rs.getString(1)).thenReturn(e.getKey());
                when(rs.getString(2)).thenReturn(e.getValue());
                h.processRow(rs);
            }
            return null;
        }).when(jdbc).query(anyString(), any(RowCallbackHandler.class));
        return new PlatformSettings(jdbc, flags);
    }

    @Test
    void flagOffMeansTheServerValueEvenWithAConsoleValue() throws Exception {
        PlatformSettings s = settings(false, Map.of("signup.limit_per_ip_per_day", "50"), new AtomicInteger());
        assertEquals(3, s.intValue(PlatformSetting.SIGNUP_LIMIT_PER_IP, 3));
        assertTrue(s.active(PlatformSetting.SIGNUP_LIMIT_PER_IP).isEmpty());
    }

    @Test
    void flagOnUsesAValidConsoleValueAndFallsBackOtherwise() throws Exception {
        Map<String, String> rows = new LinkedHashMap<>();
        rows.put("signup.limit_per_ip_per_day", "50");
        rows.put("signup.mx_check", "false");
        rows.put("mail.product_name", "Acme CRM");
        rows.put("signup.limit_per_domain_per_day", "5000");   // out of range: server value applies
        rows.put("no.such_setting", "x");                       // unknown keys are ignored
        PlatformSettings s = settings(true, rows, new AtomicInteger());
        assertEquals(50, s.intValue(PlatformSetting.SIGNUP_LIMIT_PER_IP, 3));
        assertFalse(s.boolValue(PlatformSetting.SIGNUP_MX_CHECK, true));
        assertEquals("Acme CRM", s.textValue(PlatformSetting.MAIL_PRODUCT_NAME, "WiseNquire"));
        assertEquals(5, s.intValue(PlatformSetting.SIGNUP_LIMIT_PER_DOMAIN, 5));
        assertEquals(10, s.intValue(PlatformSetting.SIGNUP_LIMIT_PER_NETWORK, 10), "no console value");
    }

    @Test
    void valuesAreCachedUntilEvicted() throws Exception {
        AtomicInteger loads = new AtomicInteger();
        PlatformSettings s = settings(true, Map.of("signup.limit_per_ip_per_day", "50"), loads);
        s.intValue(PlatformSetting.SIGNUP_LIMIT_PER_IP, 3);
        s.intValue(PlatformSetting.SIGNUP_LIMIT_PER_NETWORK, 10);
        assertEquals(1, loads.get());
        s.evict();
        s.intValue(PlatformSetting.SIGNUP_LIMIT_PER_IP, 3);
        assertEquals(2, loads.get());
    }

    @Test
    void aConsoleCaptchaSwitchIsIgnoredWhileTheServerCannotCheckACaptcha() throws Exception {
        PlatformSettings on = settings(true, Map.of("captcha.password_reset", "true"), new AtomicInteger());
        CaptchaVerifier noSecret = new CaptchaVerifier("turnstile", "", false, "http://127.0.0.1:9/never", new ObjectMapper());
        noSecret.setSettings(on);
        assertFalse(noSecret.protectsPasswordReset(), "no secret: the forgot-password form keeps working");
        noSecret.verifyForPasswordReset(null, "10.0.0.1");   // would throw FEATURE_DISABLED if it checked

        CaptchaVerifier withSecret = new CaptchaVerifier("turnstile", "s3cret", false, "http://127.0.0.1:9/never", new ObjectMapper());
        withSecret.setSettings(on);
        assertTrue(withSecret.protectsPasswordReset());

        CaptchaVerifier serverOn = new CaptchaVerifier("turnstile", "s3cret", true, "http://127.0.0.1:9/never", new ObjectMapper());
        serverOn.setSettings(settings(true, Map.of("captcha.password_reset", "false"), new AtomicInteger()));
        assertFalse(serverOn.protectsPasswordReset(), "the console may switch it off");
        serverOn.setSettings(settings(false, Map.of("captcha.password_reset", "false"), new AtomicInteger()));
        assertTrue(serverOn.protectsPasswordReset(), "flag off: the server value");
    }
}
