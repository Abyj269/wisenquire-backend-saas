package com.leads.billing;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.service.TenantAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/**
 * Module 22 P3 (Step 7.2): what a tenant sees of its own billing: the billing profile (org admins may edit it, but not
 * which entity bills them), its issued invoices and credit notes and their PDFs. Organization scope through
 * {@link TenantAccess}; drafts are never shown.
 */
@Service
@RequiredArgsConstructor
public class TenantBillingService {

    private final TenantAccess access;
    private final BillingService billing;
    private final InvoicePdfService pdfs;
    private final JdbcTemplate jdbc;
    private final com.leads.entitlement.PlanEntitlements entitlements;
    private final com.leads.flags.FeatureFlags flags;

    /**
     * Step 7.3: the plans page. The current subscription (plan, status, billing cycle, next invoice date, open balance)
     * and every published plan (public, not draft; never TRIAL / LEGACY) with its price in the currency of the entity
     * that bills the organization, its entitlements, and what would block moving to it (limits below current use).
     * Plan changes are made by the platform (no self-service payment yet). Not read-only: the billing profile is created
     * on first use.
     */
    @Transactional
    public Map<String, Object> plans(Long organizationId) {
        long org = required(organizationId);
        access.organization(org);
        Map<String, Object> profile = billing.profile(org);
        String currency = jdbc.queryForObject("SELECT default_currency FROM issuing_entities WHERE id = ?", String.class, profile.get("issuing_entity_id"));
        com.leads.entitlement.PlanEntitlements.Resolved r = entitlements.resolve(org);
        Map<String, Object> sub = new java.util.LinkedHashMap<>();
        sub.put("planCode", r.planCode());
        sub.put("planName", r.planName());
        sub.put("status", r.subscriptionStatus());
        sub.put("trialEndsAt", r.trialEndsAt());
        List<Map<String, Object>> row = jdbc.queryForList("SELECT billing_cycle, next_invoice_on FROM subscriptions WHERE organization_id = ?", org);
        sub.put("billingCycle", row.isEmpty() ? null : row.get(0).get("billing_cycle"));
        sub.put("nextInvoiceOn", row.isEmpty() ? null : row.get(0).get("next_invoice_on"));
        sub.put("organizationStatus", jdbc.queryForObject("SELECT status FROM organizations WHERE id = ?", String.class, org));
        java.math.BigDecimal open = java.math.BigDecimal.ZERO.setScale(2);
        for (Map<String, Object> inv : jdbc.queryForList("SELECT * FROM invoices WHERE organization_id = ? AND status = 'ISSUED'", org)) {
            open = open.add(BillingService.balanceDue(inv));
        }
        sub.put("openBalance", open);
        sub.put("currency", currency);
        // Step 7.9: an Indian organization needs its GST state (or a GSTIN) before it can be invoiced.
        sub.put("profileIncomplete", "IN".equals(profile.get("country")) && profile.get("state_code") == null && profile.get("gstin") == null);
        List<Map<String, Object>> plans = new java.util.ArrayList<>();
        for (Map<String, Object> p : jdbc.queryForList("SELECT id, code, name FROM plans WHERE is_public = b'1' AND is_draft = b'0' AND code NOT IN ('TRIAL', 'LEGACY') "
                + "ORDER BY sort_order, id")) {
            long id = ((Number) p.get("id")).longValue();
            List<Map<String, Object>> price = jdbc.queryForList("SELECT price_monthly AS priceMonthly, price_yearly AS priceYearly FROM plan_prices "
                    + "WHERE plan_id = ? AND currency = ? AND valid_from <= NOW(6) ORDER BY valid_from DESC LIMIT 1", id, currency);
            if (price.isEmpty()) continue; // not sold in this currency
            Map<String, Object> plan = new java.util.LinkedHashMap<>();
            plan.put("code", p.get("code"));
            plan.put("name", p.get("name"));
            plan.put("current", p.get("code").equals(r.planCode()));
            plan.putAll(price.get(0));
            plan.put("entitlements", jdbc.queryForList("SELECT entitlement_key AS `key`, kind, enabled, limit_value AS `limit` FROM plan_entitlements "
                    + "WHERE plan_id = ? ORDER BY kind, entitlement_key", id));
            plan.put("blockers", Boolean.TRUE.equals(plan.get("current")) ? List.of() : entitlements.blockers(org, id));
            plans.add(plan);
        }
        // 2026-12-07: whether the org admin may choose a plan here (manual checkout) instead of asking the account manager.
        return Map.of("subscription", sub, "plans", plans, "manualCheckout", flags.isOn(com.leads.flags.FeatureFlag.BILLING_MANUAL_CHECKOUT, org));
    }

    @Transactional
    public Map<String, Object> profile(Long organizationId) {
        access.organization(required(organizationId));
        return billing.profile(organizationId);
    }

    @Transactional
    public Map<String, Object> saveProfile(Long organizationId, BillingService.ProfileChange change) {
        // 2026-12-07: in every account state, like the data export: an ended trial or a past-due tenant must be able to
        // complete its billing details to be invoiced and pay (manual checkout).
        access.organizationAdminAnyStatus(required(organizationId));
        return billing.saveProfile(organizationId, change, false);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> invoices(Long organizationId) {
        access.organization(required(organizationId));
        return billing.invoices(organizationId, null, true);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> creditNotes(Long organizationId) {
        access.organization(required(organizationId));
        return billing.creditNotes(organizationId);
    }

    @Transactional(readOnly = true)
    public byte[] invoicePdf(Long invoiceId) {
        List<Map<String, Object>> inv = jdbc.queryForList("SELECT organization_id, status FROM invoices WHERE id = ?", invoiceId);
        if (inv.isEmpty() || "DRAFT".equals(inv.get(0).get("status"))) throw new ApiException(ErrorCode.NOT_FOUND, "Invoice not found.");
        access.organization(((Number) inv.get(0).get("organization_id")).longValue());
        return pdfs.invoicePdf(invoiceId);
    }

    @Transactional(readOnly = true)
    public byte[] creditNotePdf(Long creditNoteId) {
        List<Map<String, Object>> cn = jdbc.queryForList("SELECT organization_id FROM credit_notes WHERE id = ?", creditNoteId);
        if (cn.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Credit note not found.");
        access.organization(((Number) cn.get(0).get("organization_id")).longValue());
        return pdfs.creditNotePdf(creditNoteId);
    }

    private static long required(Long organizationId) {
        if (organizationId == null) throw new IllegalArgumentException("organizationId is required.");
        return organizationId;
    }
}
