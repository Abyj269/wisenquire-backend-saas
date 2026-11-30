package com.leads.entitlement;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Module 20 (Step 6.9a): entitlement checks where the caller only has a company id (WhatsApp send and broadcast paths
 * run partly outside a transaction, so they cannot walk lazy entity links). The organization comes from the company
 * row, never from the request.
 */
@Component
@RequiredArgsConstructor
public class CompanyEntitlements {

    private final JdbcTemplate jdbc;
    private final EntitlementService entitlements;

    private Long organizationOf(Long companyId) {
        if (companyId == null) return null;
        List<Long> org = jdbc.queryForList("SELECT organization_id FROM companies WHERE id = ?", Long.class, companyId);
        return org.isEmpty() ? null : org.get(0);
    }

    /** Before a template message (business-initiated): the trial's daily cap. */
    public void checkTemplateSend(Long companyId) {
        Long org = organizationOf(companyId);
        if (org != null) entitlements.check(org, Metric.WA_BUSINESS_INITIATED_PER_DAY, 1);
    }

    /** Before creating or sending a broadcast. */
    public void requireBroadcast(Long companyId) {
        Long org = organizationOf(companyId);
        if (org != null) entitlements.require(org, Feature.BROADCAST);
    }

    /** Before adding a WhatsApp number. */
    public void checkNewWhatsAppNumber(Long companyId) {
        Long org = organizationOf(companyId);
        if (org != null) entitlements.check(org, Metric.WHATSAPP_NUMBERS, 1);
    }
}
