package com.leads.entitlement;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Step 7.6 (module 06 P3, D15): "this month" for leads_per_month is the company's month, as server wall-clock. */
class LeadsMonthGoldenTest {

    @Test
    void anIndianCompanysMonthStartsAtIstMidnightOnTheFirst() {
        // 00:10 IST on 1 December 2026 = 18:40 UTC on 30 November: already December for an Indian company.
        Instant now = Instant.parse("2026-11-30T18:40:00Z");
        assertEquals(LocalDateTime.of(2026, 11, 30, 22, 30), PlanEntitlements.monthStartServer(now, ZoneId.of("Asia/Kolkata")),
                "1 December 00:00 IST = 30 November 22:30 server time (Asia/Dubai)");
        // The same instant is still November for a Riyadh company (21:40 local).
        assertEquals(LocalDateTime.of(2026, 11, 1, 1, 0), PlanEntitlements.monthStartServer(now, ZoneId.of("Asia/Riyadh")));
    }
}
