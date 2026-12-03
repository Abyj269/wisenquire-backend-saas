package com.leads.billing.jobs;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Step 7.9 (DoD 1, golden timezone tests): the billing jobs' "today" is the issuing entity's day, never the server's.
 * The server runs on Asia/Dubai: 00:00 India time is 22:30 the evening before on the server; 00:00 UAE time is 20:00 UTC.
 */
class BillingJobsClockGoldenTest {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final ZoneId GST_UAE = ZoneId.of("Asia/Dubai");
    /** 31 Dec 2026 23:59 IST = 22:29 Dubai (server) = 18:29 UTC. */
    static final Instant BEFORE_IST_MIDNIGHT = Instant.parse("2026-12-31T18:29:00Z");
    /** 1 Jan 2027 00:00 IST = 22:30 on 31 Dec in Dubai (the server still says 31 Dec). */
    static final Instant IST_MIDNIGHT = Instant.parse("2026-12-31T18:30:00Z");

    @Test
    void theMonthlyInvoiceDateFollowsIndiaMidnightNotTheServer() {
        LocalDate next = LocalDate.of(2027, 1, 1);
        assertTrue(MonthlyInvoiceJob.today(BEFORE_IST_MIDNIGHT, IST).isBefore(next), "23:59 IST: not yet due");
        assertEquals(next, MonthlyInvoiceJob.today(IST_MIDNIGHT, IST), "00:00 IST: due, although the server date is still 31 Dec");
        assertEquals(LocalDate.of(2026, 12, 31), IST_MIDNIGHT.atZone(ZoneId.of("Asia/Dubai")).toLocalDate(), "the server's own date");
        // A UAE entity's day turns at 20:00 UTC.
        assertEquals(LocalDate.of(2026, 12, 31), MonthlyInvoiceJob.today(Instant.parse("2026-12-31T19:59:00Z"), GST_UAE));
        assertEquals(LocalDate.of(2027, 1, 1), MonthlyInvoiceJob.today(Instant.parse("2026-12-31T20:00:00Z"), GST_UAE));
    }

    @Test
    void reminderStepsTurnAtIndiaMidnight() {
        LocalDate due = LocalDate.of(2027, 1, 1);
        assertEquals(-1, BillingReminderJob.daysAfterDue(due, BEFORE_IST_MIDNIGHT, IST));
        assertEquals("D-3", BillingReminderJob.step(BillingReminderJob.daysAfterDue(due, BEFORE_IST_MIDNIGHT, IST)));
        assertEquals(0, BillingReminderJob.daysAfterDue(due, IST_MIDNIGHT, IST));
        assertEquals("D0", BillingReminderJob.step(BillingReminderJob.daysAfterDue(due, IST_MIDNIGHT, IST)));
        // Overdue (dunning) starts the day after the due date, at India midnight.
        assertEquals(1, BillingReminderJob.daysAfterDue(LocalDate.of(2026, 12, 31), IST_MIDNIGHT, IST));
        assertEquals(0, BillingReminderJob.daysAfterDue(LocalDate.of(2026, 12, 31), BEFORE_IST_MIDNIGHT, IST));
    }

    @Test
    void billingPeriodsEndTheDayBeforeTheNextStart() {
        assertEquals(LocalDate.of(2027, 1, 31), MonthlyInvoiceJob.periodEnd(LocalDate.of(2027, 1, 1), false));
        assertEquals(LocalDate.of(2027, 2, 27), MonthlyInvoiceJob.periodEnd(LocalDate.of(2027, 1, 28), false));
        assertEquals(LocalDate.of(2027, 12, 31), MonthlyInvoiceJob.periodEnd(LocalDate.of(2027, 1, 1), true));
        assertEquals(LocalDate.of(2028, 3, 31), MonthlyInvoiceJob.periodEnd(LocalDate.of(2027, 4, 1), true), "a financial year");
    }
}
