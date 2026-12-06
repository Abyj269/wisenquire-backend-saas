package com.leads.tenant.audit;

import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Step 8.3 (DoD 1, golden timezone tests): the audit log's date filter takes days in the organization's timezone and
 * turns them into the server-local wall clock that audit_log.created_at stores (server Asia/Dubai, D15).
 */
class TenantAuditClockGoldenTest {

    @Test
    void anIndianDayStartsAt2230TheEveningBeforeOnTheServer() {
        // 3 Dec 00:00 IST = 2 Dec 22:30 in Dubai: a row written at 22:45 server time on 2 Dec belongs to 3 Dec in India.
        assertEquals(Timestamp.valueOf(LocalDateTime.of(2026, 12, 2, 22, 30)), TenantAuditService.serverStart(LocalDate.of(2026, 12, 3), ZoneId.of("Asia/Kolkata")));
        // "to = 3 Dec" means "before 4 Dec 00:00 IST" = 3 Dec 22:30 server time.
        assertEquals(Timestamp.valueOf(LocalDateTime.of(2026, 12, 3, 22, 30)), TenantAuditService.serverStart(LocalDate.of(2026, 12, 4), ZoneId.of("Asia/Kolkata")));
    }

    @Test
    void aGulfDayFollowsItsOwnOffset() {
        assertEquals(Timestamp.valueOf(LocalDateTime.of(2026, 12, 3, 0, 0)), TenantAuditService.serverStart(LocalDate.of(2026, 12, 3), ZoneId.of("Asia/Dubai")));
        // Riyadh is UTC+3: its midnight is 01:00 in Dubai.
        assertEquals(Timestamp.valueOf(LocalDateTime.of(2026, 12, 3, 1, 0)), TenantAuditService.serverStart(LocalDate.of(2026, 12, 3), ZoneId.of("Asia/Riyadh")));
    }

    @Test
    void theYearTurnsAtTheOrganizationsMidnight() {
        assertEquals(Timestamp.valueOf(LocalDateTime.of(2026, 12, 31, 22, 30)), TenantAuditService.serverStart(LocalDate.of(2027, 1, 1), ZoneId.of("Asia/Kolkata")));
    }
}
