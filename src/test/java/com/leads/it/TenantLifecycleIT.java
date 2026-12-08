package com.leads.it;

import com.leads.config.JwtTokenProvider;
import com.leads.model.entity.User;
import com.leads.tenant.lifecycle.TenantLifecycleJob;
import com.leads.tenant.lifecycle.TenantLifecycleJob.Mode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * Module 03 P2 (Step 6.4) item 3: the tenant-lifecycle job, by time travel ({@code runAt(now)}), on throwaway
 * organizations only. Owner choice "Standard": trial warnings, cancel 30 days after the trial, PAST_DUE suspended
 * after 21 days, purge 30 days after cancellation (dry run unless enabled); every step happens once.
 */
class TenantLifecycleIT extends AbstractIntegrationTest {

    @Autowired TenantLifecycleJob job;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired JwtTokenProvider jwt;

    private String status(long org) {
        return jdbc.queryForObject("SELECT status FROM organizations WHERE id = ?", String.class, org);
    }

    private List<String> mails(long org) {
        String to = jdbc.queryForObject("SELECT u.email FROM organizations o JOIN users u ON u.id = o.owner_user_id WHERE o.id = ?", String.class, org);
        return jdbc.queryForList("SELECT template FROM email_outbox WHERE to_address = ? ORDER BY id", String.class, to);
    }

    private String adminToken(long adminUserId) {
        return fixture.inTx(() -> jwt.generateToken(fixtureEm().find(User.class, adminUserId)));
    }

    @Autowired jakarta.persistence.EntityManager em;
    private jakarta.persistence.EntityManager fixtureEm() { return em; }

    private int write(long org, String token) throws Exception {
        return mvc.perform(put("/tenant/organizations/{id}/security-settings", org).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn().getResponse().getStatus();
    }

    private int read(long org, String token) throws Exception {
        return mvc.perform(get("/tenant/organizations/{id}/security-settings", org).header("Authorization", "Bearer " + token))
                .andReturn().getResponse().getStatus();
    }

    @Test
    void aTrialIsWarnedEndsIsCancelledAfter30DaysAndIsPurgedOnlyWhenEnabled() throws Exception {
        Map<String, Long> ids = fixture.disposableOrg("trial");
        long org = ids.get("org");
        LocalDateTime ends = LocalDateTime.of(2030, 3, 10, 12, 0);
        jdbc.update("UPDATE organizations SET status = 'TRIAL', trial_ends_at = ? WHERE id = ?", Timestamp.valueOf(ends), org);
        List<Long> only = List.of(org);

        job.runAt(ends.minusDays(4), Mode.DRY_RUN, only);
        assertEquals(List.of(), mails(org), "nothing 4 days before");
        job.runAt(ends.minusDays(2), Mode.DRY_RUN, only);
        job.runAt(ends.minusDays(1), Mode.DRY_RUN, only);
        assertEquals(List.of("TRIAL_EXPIRING"), mails(org), "one warning, not one a day");
        job.runAt(ends.plusHours(1), Mode.DRY_RUN, only);
        job.runAt(ends.plusDays(2), Mode.DRY_RUN, only);
        assertEquals(List.of("TRIAL_EXPIRING", "TRIAL_ENDED"), mails(org));
        assertEquals("TRIAL", status(org));

        LocalDateTime cancelAt = ends.plusDays(30).plusHours(1);
        job.runAt(cancelAt, Mode.DRY_RUN, only);
        assertEquals("CANCELLED", status(org));
        assertEquals(Timestamp.valueOf(cancelAt), jdbc.queryForObject("SELECT deleted_at FROM organizations WHERE id = ?", Timestamp.class, org));
        assertEquals(List.of("TRIAL_EXPIRING", "TRIAL_ENDED", "ACCOUNT_CANCELLED"), mails(org));

        job.runAt(cancelAt.plusDays(29), Mode.ENABLED, only);
        assertEquals("CANCELLED", status(org), "not purged before 30 days");
        TenantLifecycleJob.Result dry = job.runAt(cancelAt.plusDays(31), Mode.DRY_RUN, only);
        assertEquals(1, dry.dryRuns());
        assertEquals(0, job.runAt(cancelAt.plusDays(32), Mode.DRY_RUN, only).dryRuns(), "one dry run per cancellation");
        assertEquals("CANCELLED", status(org), "a dry run deletes nothing");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM audit_log WHERE organization_id = ? AND action = 'SYSTEM tenant-purge dry-run'", Integer.class, org));

        assertEquals(1, job.runAt(cancelAt.plusDays(33), Mode.ENABLED, only).purges());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM organizations WHERE id = ?", Integer.class, org));
    }

    @Test
    void anExpiredTrialKeepsOnlySignInBillingAndTheExport() throws Exception {
        // Owner 2026-12-07: after the trial nothing else can be used, not even read (was: read-only).
        Map<String, Long> ids = fixture.disposableOrg("trial-ro");
        long org = ids.get("org");
        jdbc.update("UPDATE organizations SET status = 'TRIAL', trial_ends_at = NOW(6) - INTERVAL 1 HOUR WHERE id = ?", org);
        String token = adminToken(ids.get("admin"));
        assertEquals(402, write(org, token), "TENANT_TRIAL_EXPIRED");
        assertEquals(402, read(org, token), "reads are stopped too");
        assertEquals(200, status(get("/auth/profile"), token), "the session still works");
        assertEquals(200, status(get("/billing/profile").param("organizationId", String.valueOf(org)), token), "Plan & Billing still works");
        assertEquals(200, status(get("/tenant/organizations/{id}/exports", org), token), "the data export still works");
    }

    private int status(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder req, String token) throws Exception {
        return mvc.perform(req.header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
    }

    @Test
    void pastDueIsReadOnlyAfterTheGraceAndSuspendedAfter21Days() throws Exception {
        Map<String, Long> ids = fixture.disposableOrg("pastdue");
        long org = ids.get("org");
        LocalDateTime since = LocalDateTime.now().minusDays(8);
        jdbc.update("UPDATE organizations SET status = 'PAST_DUE', status_changed_at = ? WHERE id = ?", Timestamp.valueOf(since), org);
        List<Long> only = List.of(org);
        String token = adminToken(ids.get("admin"));
        assertEquals(402, write(org, token), "read-only after the 7-day grace (TENANT_PAST_DUE)");
        assertEquals(200, read(org, token));

        job.runAt(since.plusHours(1), Mode.DRY_RUN, only);
        job.runAt(since.plusDays(10), Mode.DRY_RUN, only);
        assertEquals(List.of("PAYMENT_FAILED"), mails(org));
        assertEquals("PAST_DUE", status(org));
        job.runAt(since.plusDays(21).plusHours(1), Mode.DRY_RUN, only);
        assertEquals("SUSPENDED", status(org));
        assertEquals(List.of("PAYMENT_FAILED", "ACCOUNT_SUSPENDED"), mails(org));
        assertEquals(423, write(org, token), "TENANT_SUSPENDED");

        job.runAt(since.plusDays(400), Mode.ENABLED, only);
        assertEquals("SUSPENDED", status(org), "a suspended org waits for a platform admin");
    }

    @Test
    void aManuallyCancelledOrgStartsItsPurgeClockAndActiveOrgsAreNeverTouched() {
        long cancelled = fixture.disposableOrg("manual").get("org");
        long active = fixture.disposableOrg("active").get("org");
        jdbc.update("UPDATE organizations SET status = 'CANCELLED' WHERE id = ?", cancelled);
        LocalDateTime now = LocalDateTime.of(2031, 1, 5, 9, 0);
        job.runAt(now, Mode.ENABLED, List.of(cancelled, active));
        assertEquals(Timestamp.valueOf(now), jdbc.queryForObject("SELECT deleted_at FROM organizations WHERE id = ?", Timestamp.class, cancelled));
        assertEquals(List.of("ACCOUNT_CANCELLED"), mails(cancelled));
        assertEquals("CANCELLED", status(cancelled), "not purged on the day it was cancelled");

        job.runAt(now.plusYears(5), Mode.ENABLED, List.of(active));
        assertEquals("ACTIVE", status(active));
        assertEquals(List.of(), mails(active));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM organization_lifecycle_events WHERE organization_id = ? AND event <> 'IT'", Integer.class, active));
    }
}
