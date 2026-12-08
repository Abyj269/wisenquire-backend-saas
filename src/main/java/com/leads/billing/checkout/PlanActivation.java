package com.leads.billing.checkout;

import com.leads.entitlement.PlanEntitlements;
import com.leads.entitlement.SubscriptionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

/**
 * Module 22 P3 (owner 2026-12-07): when the invoice of an open plan request is fully paid, the organization moves to
 * that plan. Called by {@code PaymentService} inside the payment's transaction (no outside calls):
 * <ul>
 *   <li>the subscription gets the plan, status ACTIVE, the cycle and currency; the period runs from the payment day
 *   (the issuing entity's calendar) for one month or year, and the next invoice is due the day after it ends, so the
 *   monthly invoice job takes over the renewals;</li>
 *   <li>a TRIAL organization (running or ended) becomes ACTIVE, which also lifts the ended-trial lockout;</li>
 *   <li>the invoice gets the billing period; the request becomes PAID.</li>
 * </ul>
 * A payment for any other invoice changes nothing here.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlanActivation {

    private final JdbcTemplate jdbc;
    private final SubscriptionService subscriptions;
    private final PlanEntitlements entitlements;
    private final Clock clock;

    /** @return true when the invoice belonged to an open plan request and the plan was switched. */
    public boolean onInvoicePaid(long organizationId, long invoiceId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT r.id, r.billing_cycle, r.currency, p.code FROM plan_requests r JOIN plans p ON p.id = r.plan_id "
                + "WHERE r.invoice_id = ? AND r.organization_id = ? AND r.status = 'REQUESTED' FOR UPDATE", invoiceId, organizationId);
        if (rows.isEmpty()) return false;
        Map<String, Object> r = rows.get(0);
        long requestId = ((Number) r.get("id")).longValue();
        PlanCheckoutRules.Cycle cycle = PlanCheckoutRules.cycle((String) r.get("billing_cycle"));
        String zone = jdbc.queryForObject("SELECT e.timezone FROM invoices i JOIN issuing_entities e ON e.id = i.issuing_entity_id WHERE i.id = ?",
                String.class, invoiceId);
        LocalDate start = LocalDate.now(clock.withZone(ZoneId.of(zone)));
        LocalDate end = PlanCheckoutRules.periodEnd(start, cycle);
        LocalDateTime now = LocalDateTime.now(clock);

        subscriptions.assign(organizationId, (String) r.get("code"), "ACTIVE", end.plusDays(1).atStartOfDay(), (String) r.get("currency"));
        jdbc.update("UPDATE subscriptions SET billing_cycle = ?, period_start = ?, next_invoice_on = ?, updated_at = ? WHERE organization_id = ?",
                cycle.name(), start.atStartOfDay(), end.plusDays(1), now, organizationId);
        int reopened = jdbc.update("UPDATE organizations SET status = 'ACTIVE', status_changed_at = ? WHERE id = ? AND status = 'TRIAL'", now, organizationId);
        jdbc.update("UPDATE invoices SET billing_period_start = ?, billing_period_end = ?, updated_at = ? WHERE id = ?", start, end, now, invoiceId);
        jdbc.update("UPDATE plan_requests SET status = 'PAID', period_start = ?, period_end = ?, completed_at = ? WHERE id = ?", start, end, now, requestId);
        entitlements.evict(organizationId);
        log.info("[BILLING CHECKOUT] organization {} paid invoice {}: plan {} ({}) from {} to {}{}", organizationId, invoiceId, r.get("code"), cycle,
                start, end, reopened > 0 ? "; TRIAL -> ACTIVE" : "");
        return true;
    }
}
