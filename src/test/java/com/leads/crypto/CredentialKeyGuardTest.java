package com.leads.crypto;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Step 7.3b: the built-in development credential key is only accepted in the development profiles. */
class CredentialKeyGuardTest {

    @Test
    void aRealKeyIsAlwaysFine() {
        assertDoesNotThrow(() -> CredentialKeyGuard.checkSharedKey("a-real-key", new String[]{"prod"}));
    }

    @Test
    void theDevelopmentKeyOnlyInDevelopmentProfiles() {
        assertDoesNotThrow(() -> CredentialKeyGuard.checkSharedKey(null, new String[]{"windows-dev"}));
        assertDoesNotThrow(() -> CredentialKeyGuard.checkSharedKey("", new String[]{"it"}));
        assertThrows(IllegalStateException.class, () -> CredentialKeyGuard.checkSharedKey(null, new String[]{"prod"}));
        assertThrows(IllegalStateException.class, () -> CredentialKeyGuard.checkSharedKey(" ", new String[]{"staging"}));
        assertThrows(IllegalStateException.class, () -> CredentialKeyGuard.checkSharedKey(null, new String[]{"windows-dev", "prod"}));
        assertThrows(IllegalStateException.class, () -> CredentialKeyGuard.checkSharedKey(null, new String[]{}));
    }
}
