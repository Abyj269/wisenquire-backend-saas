package com.leads.entitlement;

/**
 * Every feature allowed, no limits. The default until module 22; since Step 7.1 the application uses
 * {@link PlanEntitlements} and this is only a convenience for tests that need no plan checks.
 */
public class UnlimitedEntitlements implements EntitlementService {
    @Override public void require(long organizationId, Feature feature) { }
    @Override public void check(long organizationId, Metric metric, long n) { }
    @Override public void consume(long organizationId, Metric metric, long n) { }
    @Override public void release(long organizationId, Metric metric, long n) { }
}
