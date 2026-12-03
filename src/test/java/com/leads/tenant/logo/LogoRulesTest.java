package com.leads.tenant.logo;

import com.leads.exception.ApiException;
import com.leads.tenant.reference.TenantReferenceData;
import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

/** Module 03 P4 (Step 8.1): logo checks by content, keys and URLs, data URIs, and the reference-data defaults. */
class LogoRulesTest {

    static final byte[] PNG = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==");

    @Test
    void imagesAreCheckedByTheirBytesNotTheirName() {
        assertEquals("png", LogoService.check(PNG).extension());
        assertEquals("jpg", LogoService.check(new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00}).extension());
        assertThrows(ApiException.class, () -> LogoService.check("GIF89a".getBytes()));
        assertThrows(ApiException.class, () -> LogoService.check("<svg/>".getBytes()));
        assertThrows(ApiException.class, () -> LogoService.check(new byte[0]));
        byte[] big = new byte[LogoService.MAX_BYTES + 1];
        System.arraycopy(PNG, 0, big, 0, PNG.length);
        assertThrows(ApiException.class, () -> LogoService.check(big));
    }

    @Test
    void keysAndUrls() {
        String hash = LogoService.hash(PNG);
        assertEquals(16, hash.length());
        assertEquals("org/7/branding/company-12-" + hash + ".png", LogoService.key(7, LogoService.Kind.COMPANY, 12, hash, "png"));
        String url = LogoService.servedUrl(LogoService.Kind.BRANCH, 5, hash);
        assertEquals("public/logos/branches/5?v=" + hash, url);
        assertTrue(LogoService.isServedUrl(url));
        assertFalse(LogoService.isServedUrl("data:image/png;base64,AAAA"));
        assertEquals(LogoService.Kind.ORGANIZATION, LogoService.Kind.ofPath("organizations"));
        assertThrows(ApiException.class, () -> LogoService.Kind.ofPath("users"));
    }

    @Test
    void dataUrisRoundTripAndBrokenOnesAreIgnored() {
        String uri = LogoService.dataUri(LogoService.check(PNG));
        assertArrayEquals(PNG, LogoService.fromDataUri(uri).bytes());
        assertNull(LogoService.fromDataUri("data:image/png;base64,bm90IGFuIGltYWdl"));
        assertNull(LogoService.fromDataUri("https://example.test/logo.png"));
        assertNull(LogoService.fromDataUri(null));
    }

    @Test
    void referenceDataDefaultsFollowTheBillingCountry() {
        assertEquals("INR", TenantReferenceData.CURRENCIES.get(0).value());
        assertEquals("AED", TenantReferenceData.CURRENCIES.get(1).value());
        assertEquals(7, TenantReferenceData.TIMEZONES.size());
        assertEquals(new TenantReferenceData.Defaults("AED", "Asia/Dubai"), TenantReferenceData.defaultsFor("AE"));
        assertEquals(new TenantReferenceData.Defaults("INR", "Asia/Kolkata"), TenantReferenceData.defaultsFor("IN"));
        assertEquals(new TenantReferenceData.Defaults("INR", "Asia/Kolkata"), TenantReferenceData.defaultsFor(null));
    }
}
