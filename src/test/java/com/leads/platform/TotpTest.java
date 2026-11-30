package com.leads.platform;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** Step 6.6: TOTP against the RFC 6238 appendix B vectors (SHA-1, 8 digits) and the 6-digit form apps use. */
class TotpTest {

    private static final byte[] RFC_KEY = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);

    @Test
    void rfc6238Vectors() {
        assertEquals("94287082", Totp.code(RFC_KEY, Totp.step(59), 8));
        assertEquals("07081804", Totp.code(RFC_KEY, Totp.step(1111111109), 8));
        assertEquals("14050471", Totp.code(RFC_KEY, Totp.step(1111111111), 8));
        assertEquals("89005924", Totp.code(RFC_KEY, Totp.step(1234567890), 8));
        assertEquals("69279037", Totp.code(RFC_KEY, Totp.step(2000000000), 8));
        assertEquals("65353130", Totp.code(RFC_KEY, Totp.step(20000000000L), 8));
    }

    @Test
    void base32RoundTripAndSixDigits() {
        String secret = Totp.base32(RFC_KEY);
        assertEquals("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", secret);
        assertArrayEquals(RFC_KEY, Totp.fromBase32(secret));
        assertEquals("287082", Totp.code(secret, Totp.step(59)));
        assertEquals(32, Totp.newSecret().length());
    }

    @Test
    void verifyAcceptsOneStepOfDriftOnlyOnceAndNothingElse() {
        String secret = Totp.base32(RFC_KEY);
        long now = 1111111111;
        String current = Totp.code(secret, Totp.step(now));
        assertEquals(Totp.step(now), Totp.verify(secret, current, now, null).getAsLong());
        assertTrue(Totp.verify(secret, Totp.code(secret, Totp.step(now) - 1), now, null).isPresent(), "30 s behind");
        assertTrue(Totp.verify(secret, Totp.code(secret, Totp.step(now) + 1), now, null).isPresent(), "30 s ahead");
        assertTrue(Totp.verify(secret, Totp.code(secret, Totp.step(now) - 2), now, null).isEmpty(), "60 s old");
        assertTrue(Totp.verify(secret, current, now, Totp.step(now)).isEmpty(), "a used code is refused");
        assertTrue(Totp.verify(secret, "12345", now, null).isEmpty());
        assertTrue(Totp.verify(secret, "abcdef", now, null).isEmpty());
        assertTrue(Totp.verify(secret, null, now, null).isEmpty());
    }

    @Test
    void otpauthLinkForAuthenticatorApps() {
        assertEquals("otpauth://totp/WiseNquire%20Platform:ops%40example.test?secret=ABC&issuer=WiseNquire%20Platform&algorithm=SHA1&digits=6&period=30",
                Totp.otpauthUri("WiseNquire Platform", "ops@example.test", "ABC"));
    }
}
