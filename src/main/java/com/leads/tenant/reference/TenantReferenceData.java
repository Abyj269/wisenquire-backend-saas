package com.leads.tenant.reference;

import com.leads.config.TenantContext;
import com.leads.service.CompanyTimezones;
import com.leads.service.TenantAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

/**
 * Module 03 P4 (Step 8.1): the currency and timezone lists for the company and branch forms, served by the backend
 * instead of hard-coded in the frontend (code-owned here). India-first (owner decision 2026-12-03): INR and AED first; the
 * 7 year-1 zones (D15 option A, extended). Defaults for a new company follow the organization's billing country.
 */
@Service
@RequiredArgsConstructor
public class TenantReferenceData {

    public record Option(String value, String label) { }

    public record Defaults(String currency, String timezone) { }

    public record Reference(List<Option> currencies, List<Option> timezones, Defaults defaults) { }

    /** INR and AED first (year 1), then the Gulf currencies of the allowed zones, then a few common ones. */
    public static final List<Option> CURRENCIES = List.of(
            new Option("INR", "INR — Indian rupee"), new Option("AED", "AED — UAE dirham"), new Option("SAR", "SAR — Saudi riyal"),
            new Option("OMR", "OMR — Omani rial"), new Option("QAR", "QAR — Qatari riyal"), new Option("BHD", "BHD — Bahraini dinar"),
            new Option("KWD", "KWD — Kuwaiti dinar"), new Option("USD", "USD — US dollar"), new Option("EUR", "EUR — Euro"),
            new Option("GBP", "GBP — Pound sterling"), new Option("SGD", "SGD — Singapore dollar"));

    private static final Map<String, String> ZONE_LABELS = Map.of(
            "Asia/Kolkata", "India Standard Time — Mumbai/Delhi (UTC+5:30)",
            "Asia/Dubai", "Gulf Standard Time — Dubai/Abu Dhabi (UTC+4)",
            "Asia/Muscat", "Gulf Standard Time — Muscat (UTC+4)",
            "Asia/Riyadh", "Arabia Standard Time — Riyadh (UTC+3)",
            "Asia/Qatar", "Arabia Standard Time — Doha (UTC+3)",
            "Asia/Bahrain", "Arabia Standard Time — Bahrain (UTC+3)",
            "Asia/Kuwait", "Arabia Standard Time — Kuwait (UTC+3)");

    /** The D15 zones in their display order, with labels. */
    public static final List<Option> TIMEZONES = CompanyTimezones.ALLOWED.stream().map(z -> new Option(z, ZONE_LABELS.getOrDefault(z, z))).toList();

    /** Defaults for a new company: from the billing country (IN -> INR / Kolkata, AE -> AED / Dubai; else India). */
    public static Defaults defaultsFor(String country) {
        if ("AE".equals(country)) return new Defaults("AED", "Asia/Dubai");
        return new Defaults("INR", "Asia/Kolkata");
    }

    private final TenantAccess access;
    private final JdbcTemplate jdbc;

    /** {@code organizationId} null = the caller's own organization (from the JWT). */
    @Transactional(readOnly = true)
    public Reference forOrganization(Long organizationId) {
        Long org = organizationId != null ? organizationId : TenantContext.get().map(TenantContext.Data::organizationId).orElse(null);
        if (org == null) return new Reference(CURRENCIES, TIMEZONES, defaultsFor(null)); // platform super admin without an org
        access.organization(org);
        List<String> country = jdbc.queryForList("SELECT country FROM billing_profiles WHERE organization_id = ? UNION ALL "
                + "SELECT country FROM organization_billing_basics WHERE organization_id = ?", String.class, org, org);
        return new Reference(CURRENCIES, TIMEZONES, defaultsFor(country.isEmpty() ? null : country.get(0)));
    }
}
