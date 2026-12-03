package com.leads.billing.jobs;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Step 7.2 part B: the reminder steps around the due date (module 22 section 3.7: -3, 0, +3, +7 days). */
class DunningScheduleTest {

    @Test
    void eachDayMapsToTheLatestStepReached() {
        assertNull(BillingReminderJob.step(-4));
        assertEquals("D-3", BillingReminderJob.step(-3));
        assertEquals("D-3", BillingReminderJob.step(-1));
        assertEquals("D0", BillingReminderJob.step(0));
        assertEquals("D0", BillingReminderJob.step(2), "a missed day still sends the step once, not a burst");
        assertEquals("D+3", BillingReminderJob.step(3));
        assertEquals("D+3", BillingReminderJob.step(6));
        assertEquals("D+7", BillingReminderJob.step(7));
        assertEquals("D+7", BillingReminderJob.step(40));
    }

    @Test
    void theWordingFollowsTheStep() {
        assertEquals("is due", BillingReminderJob.wording("D-3"));
        assertEquals("is due today,", BillingReminderJob.wording("D0"));
        assertEquals("was due", BillingReminderJob.wording("D+7"));
    }
}
