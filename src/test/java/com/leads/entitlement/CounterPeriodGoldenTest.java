package com.leads.entitlement;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Step 7.1 (D15 golden test): monthly usage counters roll over at the organization's own midnight. */
class CounterPeriodGoldenTest {

    /** 30 Nov 19:00 UTC = 1 Dec 00:30 in India, still 30 Nov in Dubai and Riyadh. */
    private static final Instant NOW = Instant.parse("2026-11-30T19:00:00Z");

    @Test
    void monthlyCountersFollowTheCompanyTimezone() {
        assertEquals("2026-12", PlanEntitlements.period(Metric.AI_TOKENS_MONTH, ZoneId.of("Asia/Kolkata"), NOW));
        assertEquals("2026-11", PlanEntitlements.period(Metric.AI_TOKENS_MONTH, ZoneId.of("Asia/Dubai"), NOW));
        assertEquals("2026-11", PlanEntitlements.period(Metric.BROADCAST_RECIPIENTS_MONTH, ZoneId.of("Asia/Riyadh"), NOW));
    }

    @Test
    void lifetimeCountersNeverRollOver() {
        assertEquals("ALL", PlanEntitlements.period(Metric.STORAGE_MB, ZoneId.of("Asia/Kolkata"), NOW));
    }

    @Test
    void meteredAndLiveMetricsAreSeparated() {
        assertEquals(true, Metric.AI_TOKENS_MONTH.metered());
        assertEquals(false, Metric.USERS.metered());
        assertEquals(false, Metric.WA_BUSINESS_INITIATED_PER_DAY.metered(), "counted live from the messages");
    }
}
