package com.leads.entitlement;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Phase 2 exit check, DoD item 1 (golden timezone tests, D15): the trial's "today" for the 50-a-day template cap is
 * the company's own calendar day. Server wall clock is Asia/Dubai (UTC+4). One instant, three companies.
 */
class TrialDayGoldenTest {

    /** 2026-11-30 19:00 UTC = 00:30 on 1 Dec in India, 23:00 on 30 Nov in Dubai, 22:00 on 30 Nov in Riyadh. */
    private static final Instant NOW = Instant.parse("2026-11-30T19:00:00Z");

    @Test
    void indiaIsAlreadyOnTheNextDay() {
        // 1 Dec 00:00 IST = 30 Nov 18:30 UTC = 30 Nov 22:30 Dubai.
        assertEquals(LocalDateTime.parse("2026-11-30T22:30"), TrialEntitlements.dayStartServer(NOW, ZoneId.of("Asia/Kolkata")));
    }

    @Test
    void dubaiIsTheServerDay() {
        assertEquals(LocalDateTime.parse("2026-11-30T00:00"), TrialEntitlements.dayStartServer(NOW, ZoneId.of("Asia/Dubai")));
    }

    @Test
    void riyadhStartsAnHourAfterDubai() {
        // 30 Nov 00:00 Riyadh (UTC+3) = 29 Nov 21:00 UTC = 30 Nov 01:00 Dubai.
        assertEquals(LocalDateTime.parse("2026-11-30T01:00"), TrialEntitlements.dayStartServer(NOW, ZoneId.of("Asia/Riyadh")));
    }

    @Test
    void justBeforeIndianMidnightIsStillTheSameIndianDay() {
        // 30 Nov 18:29 UTC = 30 Nov 23:59 IST: the Indian day started 29 Nov 18:30 UTC = 29 Nov 22:30 Dubai.
        assertEquals(LocalDateTime.parse("2026-11-29T22:30"),
                TrialEntitlements.dayStartServer(Instant.parse("2026-11-30T18:29:00Z"), ZoneId.of("Asia/Kolkata")));
    }
}
