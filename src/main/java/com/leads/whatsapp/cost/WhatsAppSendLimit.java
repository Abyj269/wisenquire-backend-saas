package com.leads.whatsapp.cost;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.Company;
import com.leads.service.CompanyClock;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Module 23 P3: the optional, tenant-set monthly limit on business-initiated WhatsApp sends (templates, including
 * broadcasts and automations). It is not a billing entitlement: the tenant pays Meta directly and sets the limit
 * itself. Off unless the flag {@code wa.tenant_send_limit} is on for the organization AND the company turned the limit
 * on. Service-window replies (non-template messages) are never counted or refused.
 * <p>
 * The send paths call {@link #check} before a template send (wired in Step 7.7, modules 12 and 16). Short reads only.
 */
@Component
@RequiredArgsConstructor
public class WhatsAppSendLimit {

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final CompanyClock companyClock;

    /** Usage of the current company month; {@code limit} null = no limit in force. */
    public record Usage(Integer limit, long used) { }

    /** Refuses with D12 {@code WA_SEND_LIMIT} (429) when {@code count} more template messages would pass the limit. */
    public void check(Company company, int count) {
        Usage u = usage(company);
        if (u.limit() == null) return;
        if (u.used() + Math.max(count, 1) > u.limit())
            throw new ApiException(ErrorCode.WA_SEND_LIMIT, "Your company's monthly WhatsApp limit of " + u.limit() + " business-initiated messages "
                    + "has been reached (" + u.used() + " sent this month). An admin can change it on the WhatsApp costs page.",
                    Map.of("limit", u.limit(), "used", u.used()));
    }

    public Usage usage(Company company) {
        if (company == null || company.getOrganization() == null || !flags.isOn(FeatureFlag.WA_TENANT_SEND_LIMIT, company.getOrganization().getId()))
            return new Usage(null, 0);
        List<Map<String, Object>> s = jdbc.queryForList("SELECT monthly_business_initiated_limit FROM whatsapp_cost_settings "
                + "WHERE company_id = ? AND send_limit_enabled = 1 AND monthly_business_initiated_limit IS NOT NULL", company.getId());
        if (s.isEmpty()) return new Usage(null, 0);
        int limit = ((Number) s.get(0).get("monthly_business_initiated_limit")).intValue();
        return new Usage(limit, sentThisMonth(company));
    }

    /** Outbound template messages of the company in its current month (company days), failed ones excluded. */
    long sentThisMonth(Company company) {
        LocalDate today = companyClock.today(company);
        CompanyClock.Range range = companyClock.range(company, today.withDayOfMonth(1), today);
        Long n = jdbc.queryForObject("SELECT COUNT(*) FROM whatsapp_messages m JOIN whatsapp_conversations c ON c.id = m.conversation_id "
                + "WHERE c.company_id = ? AND m.direction = 'OUTBOUND' AND m.message_type = 'TEMPLATE' AND (m.status IS NULL OR m.status <> 'FAILED') "
                + "AND m.created_at >= ? AND m.created_at < ?", Long.class, company.getId(), range.start(), range.endExclusive());
        return n == null ? 0 : n;
    }
}
