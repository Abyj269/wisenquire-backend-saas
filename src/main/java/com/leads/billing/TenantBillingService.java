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

    @Transactional
    public Map<String, Object> profile(Long organizationId) {
        access.organization(required(organizationId));
        return billing.profile(organizationId);
    }

    @Transactional
    public Map<String, Object> saveProfile(Long organizationId, BillingService.ProfileChange change) {
        access.organizationAdmin(required(organizationId));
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
