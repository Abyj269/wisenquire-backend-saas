package com.leads.crypto;

/**
 * Module 11 P2: the bridge between the JPA credential converters (which Hibernate creates, and which only see the
 * value) and the Spring {@link TenantKeyRing}. Reading needs no context: a v2 value names its org and key version.
 * Writing to v2 needs the owning org, which {@link TenantCredentialEvents} sets for the duration of one entity's
 * insert or update ({@link #writingFor()}); with no owner set the converters write their v1 format, as before.
 */
public final class TenantSecrets {

    private static volatile TenantKeyRing ring;
    private static final ThreadLocal<Long> OWNER = new ThreadLocal<>();

    private TenantSecrets() { }

    static void install(TenantKeyRing keyRing) { ring = keyRing; }

    /** The org whose data key the converters use on this thread, or null (= v1). */
    public static Long writingFor() { return OWNER.get(); }

    static void setWritingFor(Long organizationId) {
        if (organizationId == null) OWNER.remove(); else OWNER.set(organizationId);
    }

    public static boolean isV2(String stored) { return TenantCipher.isV2(stored); }

    public static String seal(long organizationId, String plaintext) {
        TenantKeyRing.DataKey key = ring().current(organizationId);
        return TenantCipher.seal(organizationId, key.version(), key.key(), plaintext);
    }

    public static String open(String stored) {
        TenantCipher.Sealed sealed = TenantCipher.parse(stored);
        return TenantCipher.open(sealed, ring().key(sealed.organizationId(), sealed.keyVersion()));
    }

    private static TenantKeyRing ring() {
        TenantKeyRing r = ring;
        if (r == null) throw new IllegalStateException("Per-tenant credential keys are not available (no Spring context).");
        return r;
    }
}
