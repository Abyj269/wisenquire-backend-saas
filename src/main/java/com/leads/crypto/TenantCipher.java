package com.leads.crypto;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Module 11 P2: the v2 credential format, {@code v2:{orgId}:{keyVersion}:{iv}:{ciphertext}} (AES-256-GCM, Base64).
 * The org and key version are bound into the tag (AAD), so a value moved to another org, or with an edited prefix,
 * does not decrypt. The data keys themselves are wrapped the same way ({@link #wrap}/{@link #unwrap}).
 */
public final class TenantCipher {

    public static final String PREFIX = "v2:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A parsed v2 value. */
    public record Sealed(long organizationId, int keyVersion, byte[] iv, byte[] ciphertext) {
        String aad() { return PREFIX + organizationId + ":" + keyVersion; }
    }

    private TenantCipher() { }

    public static boolean isV2(String stored) {
        return stored != null && stored.startsWith(PREFIX);
    }

    public static String seal(long organizationId, int keyVersion, SecretKey key, String plaintext) {
        byte[] iv = randomBytes(IV_BYTES);
        String aad = PREFIX + organizationId + ":" + keyVersion;
        byte[] ct = gcm(Cipher.ENCRYPT_MODE, key, iv, aad, plaintext.getBytes(StandardCharsets.UTF_8));
        Base64.Encoder b64 = Base64.getEncoder();
        return aad + ":" + b64.encodeToString(iv) + ":" + b64.encodeToString(ct);
    }

    public static Sealed parse(String stored) {
        if (!isV2(stored)) throw new IllegalArgumentException("Not a v2 credential value.");
        String[] p = stored.split(":", -1);
        if (p.length != 5) throw new IllegalArgumentException("Malformed v2 credential value.");
        try {
            Base64.Decoder b64 = Base64.getDecoder();
            return new Sealed(Long.parseLong(p[1]), Integer.parseInt(p[2]), b64.decode(p[3]), b64.decode(p[4]));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Malformed v2 credential value.", e);
        }
    }

    public static String open(Sealed sealed, SecretKey key) {
        return new String(gcm(Cipher.DECRYPT_MODE, key, sealed.iv(), sealed.aad(), sealed.ciphertext()), StandardCharsets.UTF_8);
    }

    /** Wraps a data key with a master key; AAD binds it to its org and version. Base64(iv ‖ ciphertext+tag). */
    public static String wrap(byte[] kek, long organizationId, int keyVersion, byte[] dek) {
        byte[] iv = randomBytes(IV_BYTES);
        byte[] ct = gcm(Cipher.ENCRYPT_MODE, aes(kek), iv, dekAad(organizationId, keyVersion), dek);
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return Base64.getEncoder().encodeToString(out);
    }

    public static byte[] unwrap(byte[] kek, long organizationId, int keyVersion, String wrapped) {
        byte[] all = Base64.getDecoder().decode(wrapped);
        byte[] iv = new byte[IV_BYTES];
        byte[] ct = new byte[all.length - IV_BYTES];
        System.arraycopy(all, 0, iv, 0, IV_BYTES);
        System.arraycopy(all, IV_BYTES, ct, 0, ct.length);
        return gcm(Cipher.DECRYPT_MODE, aes(kek), iv, dekAad(organizationId, keyVersion), ct);
    }

    public static SecretKey aes(byte[] raw) {
        if (raw == null || raw.length != 32) throw new IllegalArgumentException("An AES-256 key must be 32 bytes.");
        return new SecretKeySpec(raw, "AES");
    }

    static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    private static String dekAad(long organizationId, int keyVersion) {
        return "dek:" + organizationId + ":" + keyVersion;
    }

    private static byte[] gcm(int mode, SecretKey key, byte[] iv, String aad, byte[] input) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, key, new GCMParameterSpec(TAG_BITS, iv));
            c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
            return c.doFinal(input);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(mode == Cipher.ENCRYPT_MODE ? "Credential encryption failed." : "Credential decryption failed.", e);
        }
    }
}
