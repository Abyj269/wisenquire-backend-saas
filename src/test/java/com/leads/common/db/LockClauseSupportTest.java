package com.leads.common.db;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which databases get FOR UPDATE SKIP LOCKED (MySQL 8.0+, MariaDB 10.6+) and which fall back to FOR UPDATE. */
class LockClauseSupportTest {

    @Test
    void mysql80AndNewerSupportSkipLocked() {
        assertTrue(LockClauseSupport.supportsSkipLocked("MySQL", "8.0.36"));
        assertTrue(LockClauseSupport.supportsSkipLocked("MySQL", "8.4.0"));
    }

    @Test
    void mysql57DoesNot() {
        assertFalse(LockClauseSupport.supportsSkipLocked("MySQL", "5.7.44"));
    }

    @Test
    void mariaDb104DoesNot() {
        assertFalse(LockClauseSupport.supportsSkipLocked("MariaDB", "10.4.32-MariaDB"));
        // MariaDB through MySQL Connector/J: product "MySQL", version with the 5.5.5- compatibility prefix.
        assertFalse(LockClauseSupport.supportsSkipLocked("MySQL", "5.5.5-10.4.32-MariaDB"));
    }

    @Test
    void mariaDb106AndNewerSupportSkipLocked() {
        assertTrue(LockClauseSupport.supportsSkipLocked("MariaDB", "10.6.16-MariaDB"));
        assertTrue(LockClauseSupport.supportsSkipLocked("MySQL", "5.5.5-10.6.16-MariaDB"));
        assertTrue(LockClauseSupport.supportsSkipLocked("MariaDB", "11.2.2-MariaDB"));
    }

    @Test
    void unknownOrMissingDatabaseDoesNot() {
        assertFalse(LockClauseSupport.supportsSkipLocked("PostgreSQL", "16.1"));
        assertFalse(LockClauseSupport.supportsSkipLocked(null, null));
        assertFalse(LockClauseSupport.supportsSkipLocked("MySQL", "not-a-version"));
    }
}
