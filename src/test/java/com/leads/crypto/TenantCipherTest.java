package com.leads.crypto;

import com.leads.util.AdCredentialEncryptor;
import com.leads.util.AdTenantCredentialEncryptor;
import com.leads.util.AiCredentialEncryptor;
import com.leads.util.WhatsAppCredentialEncryptor;
import org.junit.jupiter.api.Test;

import javax.crypto.SecretKey;

import static org.junit.jupiter.api.Assertions.*;

/** Step 7.3b (module 11 P2): the v2 format, data-key wrapping, and the old formats still readable. */
class TenantCipherTest {

    private static final SecretKey KEY = TenantCipher.aes(TenantCipher.randomBytes(32));

    @Test
    void sealsAndOpensWithTheOrgAndVersionInThePrefix() {
        String sealed = TenantCipher.seal(42, 3, KEY, "EAAG-token-é");
        assertTrue(sealed.startsWith("v2:42:3:"));
        assertEquals(5, sealed.split(":").length);
        TenantCipher.Sealed p = TenantCipher.parse(sealed);
        assertEquals(42, p.organizationId());
        assertEquals(3, p.keyVersion());
        assertEquals("EAAG-token-é", TenantCipher.open(p, KEY));
        assertNotEquals(sealed, TenantCipher.seal(42, 3, KEY, "EAAG-token-é"), "a fresh IV every time");
    }

    @Test
    void anEditedOrgOrVersionDoesNotDecrypt() {
        String sealed = TenantCipher.seal(42, 1, KEY, "secret");
        assertThrows(IllegalStateException.class, () -> TenantCipher.open(TenantCipher.parse(sealed.replaceFirst("^v2:42:", "v2:43:")), KEY));
        assertThrows(IllegalStateException.class, () -> TenantCipher.open(TenantCipher.parse(sealed.replaceFirst("^v2:42:1:", "v2:42:2:")), KEY));
        assertThrows(IllegalStateException.class, () -> TenantCipher.open(TenantCipher.parse(sealed), TenantCipher.aes(TenantCipher.randomBytes(32))));
        assertThrows(IllegalArgumentException.class, () -> TenantCipher.parse("v2:42:1:abc"));
    }

    @Test
    void dataKeysAreWrappedForOneOrgAndVersion() {
        byte[] kek = TenantCipher.randomBytes(32);
        byte[] dek = TenantCipher.randomBytes(32);
        String wrapped = TenantCipher.wrap(kek, 7, 1, dek);
        assertArrayEquals(dek, TenantCipher.unwrap(kek, 7, 1, wrapped));
        assertThrows(IllegalStateException.class, () -> TenantCipher.unwrap(kek, 8, 1, wrapped));
        assertThrows(IllegalStateException.class, () -> TenantCipher.unwrap(TenantCipher.randomBytes(32), 7, 1, wrapped));
        assertTrue(TenantKeyRing.ref(kek).matches("env:[0-9a-f]{12}"));
    }

    @Test
    void withNoOwnerTheConvertersWriteAndReadTheOldFormats() {
        assertNull(TenantSecrets.writingFor());
        WhatsAppCredentialEncryptor wa = new WhatsAppCredentialEncryptor();
        AiCredentialEncryptor ai = new AiCredentialEncryptor();
        AdTenantCredentialEncryptor ads = new AdTenantCredentialEncryptor();
        String waStored = wa.convertToDatabaseColumn("wa-token");
        String aiStored = ai.convertToDatabaseColumn("sk-key");
        String adStored = ads.convertToDatabaseColumn("ads-token");
        assertTrue(waStored.startsWith("wa:v1:"));
        assertTrue(aiStored.startsWith("ai:v1:"));
        assertFalse(TenantCipher.isV2(adStored));
        assertEquals("wa-token", wa.convertToEntityAttribute(waStored));
        assertEquals("sk-key", ai.convertToEntityAttribute(aiStored));
        assertEquals("ads-token", ads.convertToEntityAttribute(adStored));
        assertEquals("ads-token", new AdCredentialEncryptor().convertToEntityAttribute(adStored), "same v1 format as before");
        assertEquals("legacy-plain", wa.convertToEntityAttribute("legacy-plain"), "pre-migration WhatsApp plaintext still reads");
    }
}
