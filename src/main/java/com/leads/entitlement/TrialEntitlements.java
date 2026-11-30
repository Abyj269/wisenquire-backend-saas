package com.leads.entitlement;

import com.leads.service.CompanyClock;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * Module 20 (Step 6.9a): the confirmed trial limits. Since module 22 (Step 7.1) they are the seeded TRIAL plan's
 * entitlements and {@link PlanEntitlements} applies them; what stays here is the shared day boundary (golden-tested).
 */
public final class TrialEntitlements {

    public static final long TRIAL_USERS = 3;
    public static final long TRIAL_WHATSAPP_NUMBERS = 1;
    public static final long TRIAL_BUSINESS_INITIATED_PER_DAY = 50;

    private TrialEntitlements() { }

    /** The start of the company's current calendar day, as server wall-clock time (golden-tested, D15). */
    static LocalDateTime dayStartServer(Instant now, ZoneId companyZone) {
        return now.atZone(companyZone).toLocalDate().atStartOfDay(companyZone).withZoneSameInstant(CompanyClock.SERVER_ZONE).toLocalDateTime();
    }
}
