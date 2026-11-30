package com.leads.platform.tenants;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Phase 2 exit check, DoD item 1 (golden timezone tests, D15): the platform usage view's "this month" is each
 * company's own calendar month, as server wall-clock time ([0]) and as UTC for ai_call_usage ([1]).
 */
class UsageMonthGoldenTest {

    /** 2026-11-30 19:00 UTC = 1 Dec 00:30 in India, 30 Nov 23:00 in Dubai, 30 Nov 22:00 in Riyadh. */
    private static final Instant NOW = Instant.parse("2026-11-30T19:00:00Z");

    private static LocalDateTime[] start(String zone) {
        return PlatformTenantService.monthStart(NOW, ZoneId.of(zone));
    }

    @Test
    void indiaIsAlreadyInDecember() {
        LocalDateTime[] s = start("Asia/Kolkata");
        assertEquals(LocalDateTime.parse("2026-11-30T22:30"), s[0], "1 Dec 00:00 IST in Dubai wall clock");
        assertEquals(LocalDateTime.parse("2026-11-30T18:30"), s[1], "1 Dec 00:00 IST in UTC");
    }

    @Test
    void dubaiIsStillInNovember() {
        LocalDateTime[] s = start("Asia/Dubai");
        assertEquals(LocalDateTime.parse("2026-11-01T00:00"), s[0]);
        assertEquals(LocalDateTime.parse("2026-10-31T20:00"), s[1]);
    }

    @Test
    void riyadhNovemberStartsAnHourAfterDubai() {
        LocalDateTime[] s = start("Asia/Riyadh");
        assertEquals(LocalDateTime.parse("2026-11-01T01:00"), s[0]);
        assertEquals(LocalDateTime.parse("2026-10-31T21:00"), s[1]);
    }
}
