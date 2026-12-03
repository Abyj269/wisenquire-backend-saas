package com.leads.tenant.audit;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.service.CompanyClock;
import com.leads.service.TenantAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Module 24 (Step 8.2, item 6): the organization's own audit log for its admins (read only). Rows are written by the
 * audit aspect with secrets already masked. Date filters are days in the organization's (first company's) timezone,
 * never the server's date (D15).
 */
@Service
@RequiredArgsConstructor
public class TenantAuditService {

    public record Page(List<Map<String, Object>> items, long total, int page, int size, String timezone) { }

    private static final int MAX_JSON = 2_000;

    private final TenantAccess access;
    private final JdbcTemplate jdbc;
    private final CompanyClock clock;

    @Transactional(readOnly = true)
    public Page list(Long organizationId, LocalDate from, LocalDate to, String action, String outcome, Long actorUserId, Integer page, Integer size) {
        if (organizationId == null) throw new ApiException(ErrorCode.VALIDATION_FAILED, "organizationId is required.");
        access.organizationAdmin(organizationId);
        List<String> tz = jdbc.queryForList("SELECT timezone FROM companies WHERE organization_id = ? ORDER BY id LIMIT 1", String.class, organizationId);
        ZoneId zone = clock.zone(tz.isEmpty() ? null : tz.get(0));
        int p = page == null || page < 0 ? 0 : page;
        int n = size == null ? 50 : Math.max(1, Math.min(100, size));
        if (from != null && to != null && to.isBefore(from)) throw new ApiException(ErrorCode.VALIDATION_FAILED, "The end date is before the start date.");

        StringBuilder where = new StringBuilder(" WHERE a.organization_id = ?");
        List<Object> args = new ArrayList<>(List.of(organizationId));
        if (from != null) { where.append(" AND a.created_at >= ?"); args.add(serverStart(from, zone)); }
        if (to != null) { where.append(" AND a.created_at < ?"); args.add(serverStart(to.plusDays(1), zone)); }
        if (action != null && !action.isBlank()) { where.append(" AND a.action LIKE ?"); args.add("%" + action.trim().replace("%", "").replace("_", "") + "%"); }
        if (outcome != null && !outcome.isBlank()) {
            String o = outcome.trim().toUpperCase();
            if (!List.of("SUCCESS", "DENIED", "FAILED").contains(o)) throw new ApiException(ErrorCode.VALIDATION_FAILED, "outcome must be SUCCESS, DENIED or FAILED.");
            where.append(" AND a.outcome = ?");
            args.add(o);
        }
        if (actorUserId != null) { where.append(" AND a.actor_user_id = ?"); args.add(actorUserId); }

        long total = jdbc.queryForObject("SELECT COUNT(*) FROM audit_log a" + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(n);
        pageArgs.add((long) p * n);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("SELECT a.id, a.created_at, a.actor_user_id, u.email AS actor_email, "
                + "CONCAT_WS(' ', u.first_name, u.last_name) AS actor_name, a.impersonated_by, a.action, a.entity_type, a.entity_id, a.outcome, "
                + "a.http_status, a.ip, a.after_json FROM audit_log a LEFT JOIN users u ON u.id = a.actor_user_id AND u.organization_id = a.organization_id"
                + where + " ORDER BY a.id DESC LIMIT ? OFFSET ?", pageArgs.toArray())) {
            Map<String, Object> m = new LinkedHashMap<>(r);
            Object json = m.get("after_json");
            if (json instanceof String s && s.length() > MAX_JSON) m.put("after_json", s.substring(0, MAX_JSON) + "…");
            items.add(m);
        }
        return new Page(items, total, p, n, zone.getId());
    }

    /** 00:00 of {@code day} in the organization's zone, as the server-local wall clock that created_at stores. */
    static Timestamp serverStart(LocalDate day, ZoneId zone) {
        return Timestamp.valueOf(day.atStartOfDay(zone).withZoneSameInstant(CompanyClock.SERVER_ZONE).toLocalDateTime());
    }
}
