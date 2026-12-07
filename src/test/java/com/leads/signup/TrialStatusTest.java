package com.leads.signup;

import com.leads.model.entity.Organization;
import com.leads.model.enums.OrganizationStatus;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/** Module 20 (2026-12-07): the trial banner's days left and what an ended trial may still use. */
class TrialStatusTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 7, 10, 0);

    private static Organization org(OrganizationStatus status, LocalDateTime ends) {
        Organization o = new Organization();
        o.setStatus(status);
        o.setTrialEndsAt(ends);
        return o;
    }

    @Test
    void daysLeftRoundUpAndStopAtZero() {
        assertEquals(14, TrialStatus.daysLeft(NOW.plusDays(14), NOW));
        assertEquals(1, TrialStatus.daysLeft(NOW.plusHours(2), NOW));
        assertEquals(2, TrialStatus.daysLeft(NOW.plusDays(1).plusMinutes(1), NOW));
        assertEquals(0, TrialStatus.daysLeft(NOW, NOW));
        assertEquals(0, TrialStatus.daysLeft(NOW.minusDays(3), NOW));
    }

    @Test
    void onlyATrialPastItsEndHasEnded() {
        assertTrue(TrialStatus.ended(org(OrganizationStatus.TRIAL, NOW), NOW));
        assertTrue(TrialStatus.ended(org(OrganizationStatus.TRIAL, NOW.minusDays(1)), NOW));
        assertFalse(TrialStatus.ended(org(OrganizationStatus.TRIAL, NOW.plusMinutes(1)), NOW));
        assertFalse(TrialStatus.ended(org(OrganizationStatus.ACTIVE, NOW.minusDays(1)), NOW), "existing clients are never stopped");
        assertFalse(TrialStatus.ended(org(OrganizationStatus.TRIAL, null), NOW));
        assertFalse(TrialStatus.ended(null, NOW));
    }

    @Test
    void anEndedTrialKeepsSignInBillingAndTheExportOnly() {
        for (String ok : new String[]{"/auth/profile", "/auth/logout", "/billing/profile", "/billing/invoices/5/pdf", "/me/entitlements",
                "/public/exports/9/download", "/tenant/organizations/12/exports", "/tenant/organizations/12/exports/3", "/api/v1/billing/plans"})
            assertTrue(TrialStatus.allowedAfterEnd(ok), ok);
        for (String no : new String[]{"/leads", "/leads/5", "/dashboard/summary", "/whatsapp/conversations", "/tenant/users",
                "/tenant/organizations/12", "/tenant/organizations/12/security", "/billing/webhook/razorpay", "/api/v1/leads", null})
            assertFalse(TrialStatus.allowedAfterEnd(no), String.valueOf(no));
    }
}
