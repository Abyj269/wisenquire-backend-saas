package com.leads.platform.tools;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.platform.PlatformAudit;
import com.leads.platform.PlatformTokens;
import com.leads.service.TenantAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Module 21 P2 (Step 6.7): platform announcements (V93). Platform admins write them; every tenant user reads the ones
 * for their organization ({@code GET /me/announcements}, cached 60 s per org, cleared on every write). The body is
 * Markdown; HTML tags are removed when it is saved, and the frontend renders it with Angular's sanitiser only.
 */
@Service
@RequiredArgsConstructor
public class AnnouncementService {

    static final int MAX_BODY = 5000;
    private static final Set<String> AUDIENCES = Set.of("ALL", "PLAN", "ORG");
    private static final Set<String> SEVERITIES = Set.of("INFO", "WARN", "CRITICAL");

    private final JdbcTemplate jdbc;
    private final PlatformAudit audit;
    private final TenantAccess access;
    private final Cache<Long, List<TenantAnnouncement>> cache = Caffeine.newBuilder().expireAfterWrite(Duration.ofSeconds(60)).maximumSize(50_000).build();

    public record Request(String audience, String planCode, Long organizationId, String severity, String title, String body,
                          LocalDateTime startsAt, LocalDateTime endsAt, Boolean dismissible) { }

    public record Announcement(long id, String audience, String planCode, Long organizationId, String severity, String title, String body,
                               LocalDateTime startsAt, LocalDateTime endsAt, boolean dismissible, long createdBy, LocalDateTime createdAt,
                               LocalDateTime updatedAt, boolean live) { }

    /** What a tenant user gets (no audience details). */
    public record TenantAnnouncement(long id, String severity, String title, String body, LocalDateTime startsAt, LocalDateTime endsAt, boolean dismissible) { }

    private static ApiException validation(String m) { return new ApiException(ErrorCode.VALIDATION_FAILED, m); }

    /** Markdown stays; HTML tags and control characters go. */
    static String sanitise(String body) {
        String s = body.replaceAll("(?s)<!--.*?-->", "").replaceAll("<[^>]*>", "").replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "");
        return s.trim();
    }

    private record Clean(String audience, String planCode, Long organizationId, String severity, String title, String body,
                         LocalDateTime startsAt, LocalDateTime endsAt, boolean dismissible) { }

    private Clean check(Request r) {
        if (r == null) throw validation("A request body is required.");
        String audience = r.audience() == null ? "" : r.audience().trim().toUpperCase(Locale.ROOT);
        if (!AUDIENCES.contains(audience)) throw validation("audience must be ALL, PLAN or ORG.");
        String plan = r.planCode() == null || r.planCode().isBlank() ? null : r.planCode().trim().toUpperCase(Locale.ROOT);
        Long org = r.organizationId();
        if (audience.equals("PLAN") && plan == null) throw validation("planCode is required for audience PLAN.");
        if (audience.equals("ORG")) {
            if (org == null) throw validation("organizationId is required for audience ORG.");
            if (jdbc.queryForList("SELECT id FROM organizations WHERE id = ?", org).isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Organization not found.");
        }
        if (!audience.equals("PLAN")) plan = null;
        if (!audience.equals("ORG")) org = null;
        if (plan != null && plan.length() > 50) throw validation("planCode can have at most 50 characters.");
        String severity = r.severity() == null ? "INFO" : r.severity().trim().toUpperCase(Locale.ROOT);
        if (!SEVERITIES.contains(severity)) throw validation("severity must be INFO, WARN or CRITICAL.");
        String title = r.title() == null ? "" : sanitise(r.title());
        if (title.isEmpty() || title.length() > 150) throw validation("The title must have 1 to 150 characters.");
        String body = r.body() == null ? "" : sanitise(r.body());
        if (body.isEmpty() || body.length() > MAX_BODY) throw validation("The text must have 1 to " + MAX_BODY + " characters.");
        LocalDateTime starts = r.startsAt() != null ? r.startsAt() : jdbc.queryForObject("SELECT NOW(6)", LocalDateTime.class);
        if (r.endsAt() != null && !r.endsAt().isAfter(starts)) throw validation("endsAt must be after startsAt.");
        return new Clean(audience, plan, org, severity, title, body, starts, r.endsAt(), r.dismissible() == null || r.dismissible());
    }

    @Transactional(readOnly = true)
    public List<Announcement> list() {
        return jdbc.query(SELECT + " ORDER BY id DESC LIMIT 200", (rs, i) -> map(rs));
    }

    private static final String SELECT = "SELECT id, audience, plan_code, organization_id, severity, title, body_markdown_sanitised, starts_at, ends_at, "
            + "dismissible, created_by, created_at, updated_at, (starts_at <= NOW(6) AND (ends_at IS NULL OR ends_at > NOW(6))) AS live FROM announcements";

    private static Announcement map(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp ends = rs.getTimestamp("ends_at");
        Timestamp updated = rs.getTimestamp("updated_at");
        Object org = rs.getObject("organization_id");
        return new Announcement(rs.getLong("id"), rs.getString("audience"), rs.getString("plan_code"), org == null ? null : ((Number) org).longValue(),
                rs.getString("severity"), rs.getString("title"), rs.getString("body_markdown_sanitised"), rs.getTimestamp("starts_at").toLocalDateTime(),
                ends == null ? null : ends.toLocalDateTime(), rs.getBoolean("dismissible"), rs.getLong("created_by"),
                rs.getTimestamp("created_at").toLocalDateTime(), updated == null ? null : updated.toLocalDateTime(), rs.getBoolean("live"));
    }

    private Announcement one(long id) {
        List<Announcement> found = jdbc.query(SELECT + " WHERE id = ?", (rs, i) -> map(rs), id);
        if (found.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Announcement not found.");
        return found.get(0);
    }

    @Transactional
    public Announcement create(PlatformTokens.Principal me, Request r) {
        Clean c = check(r);
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement("INSERT INTO announcements (audience, plan_code, organization_id, severity, title, "
                    + "body_markdown_sanitised, starts_at, ends_at, dismissible, created_by) VALUES (?,?,?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, c.audience());
            ps.setString(2, c.planCode());
            ps.setObject(3, c.organizationId());
            ps.setString(4, c.severity());
            ps.setString(5, c.title());
            ps.setString(6, c.body());
            ps.setTimestamp(7, Timestamp.valueOf(c.startsAt()));
            ps.setTimestamp(8, c.endsAt() == null ? null : Timestamp.valueOf(c.endsAt()));
            ps.setBoolean(9, c.dismissible());
            ps.setLong(10, me.id());
            return ps;
        }, key);
        long id = key.getKey().longValue();
        audit.record(c.organizationId(), me.id(), "POST /platform/announcements", "announcement", id, summary(c));
        cache.invalidateAll();
        return one(id);
    }

    @Transactional
    public Announcement update(PlatformTokens.Principal me, long id, Request r) {
        one(id);
        Clean c = check(r);
        jdbc.update("UPDATE announcements SET audience = ?, plan_code = ?, organization_id = ?, severity = ?, title = ?, body_markdown_sanitised = ?, "
                        + "starts_at = ?, ends_at = ?, dismissible = ?, updated_at = NOW(6) WHERE id = ?",
                c.audience(), c.planCode(), c.organizationId(), c.severity(), c.title(), c.body(), Timestamp.valueOf(c.startsAt()),
                c.endsAt() == null ? null : Timestamp.valueOf(c.endsAt()), c.dismissible(), id);
        audit.record(c.organizationId(), me.id(), "PUT /platform/announcements/{id}", "announcement", id, summary(c));
        cache.invalidateAll();
        return one(id);
    }

    @Transactional
    public void delete(PlatformTokens.Principal me, long id) {
        Announcement a = one(id);
        jdbc.update("DELETE FROM announcements WHERE id = ?", id);
        audit.record(a.organizationId(), me.id(), "DELETE /platform/announcements/{id}", "announcement", id, Map.of("title", a.title()));
        cache.invalidateAll();
    }

    private static Map<String, Object> summary(Clean c) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("audience", c.audience());
        m.put("planCode", c.planCode());
        m.put("organizationId", c.organizationId());
        m.put("severity", c.severity());
        m.put("title", c.title());
        m.put("startsAt", String.valueOf(c.startsAt()));
        m.put("endsAt", String.valueOf(c.endsAt()));
        return m;
    }

    /** The caller's live announcements: everyone's, their plan's and their organization's. */
    @Transactional(readOnly = true)
    public List<TenantAnnouncement> forCurrentUser() {
        var org = access.actor().getOrganization();
        long orgId = org == null ? -1 : org.getId();
        return cache.get(orgId, id -> load(id));
    }

    private List<TenantAnnouncement> load(long orgId) {
        // An org without a plan has subscription_plan NULL (findFirst() cannot hold a null element).
        List<String> plans = orgId < 0 ? List.of() : jdbc.queryForList("SELECT subscription_plan FROM organizations WHERE id = ?", String.class, orgId);
        String plan = plans.isEmpty() ? null : plans.get(0);
        return jdbc.query("SELECT id, severity, title, body_markdown_sanitised, starts_at, ends_at, dismissible FROM announcements "
                        + "WHERE starts_at <= NOW(6) AND (ends_at IS NULL OR ends_at > NOW(6)) "
                        + "AND (audience = 'ALL' OR (audience = 'PLAN' AND plan_code = UPPER(?)) OR (audience = 'ORG' AND organization_id = ?)) "
                        + "ORDER BY FIELD(severity, 'CRITICAL', 'WARN', 'INFO'), starts_at DESC LIMIT 20",
                (rs, i) -> {
                    Timestamp ends = rs.getTimestamp("ends_at");
                    return new TenantAnnouncement(rs.getLong("id"), rs.getString("severity"), rs.getString("title"), rs.getString("body_markdown_sanitised"),
                            rs.getTimestamp("starts_at").toLocalDateTime(), ends == null ? null : ends.toLocalDateTime(), rs.getBoolean("dismissible"));
                }, plan == null ? "" : plan, orgId);
    }

    /** Tests: the 60-second cache would otherwise hide a change made directly in the database. */
    public void clearCache() { cache.invalidateAll(); }
}
