package com.leads.platform.tenants;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.platform.PlatformAudit;
import com.leads.platform.PlatformRole;
import com.leads.platform.PlatformTokens;
import com.leads.service.CompanyClock;
import com.leads.service.OrganizationSlugs;
import com.leads.tenant.invite.InvitationService;
import com.leads.tenant.security.OrgSecuritySettings;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Module 21 P2 (Step 6.7): tenants from the platform console. Create a tenant (org + org-admin role + owner invitation;
 * replaces {@code POST /tenant/organizations}), find one (name, slug, code, any user's email, WhatsApp phone_number_id
 * or the org id), see its detail and usage, change its status, and set the manual business verification. Changes are
 * written to the tenant's audit log ({@link PlatformAudit}). No external call is made in these transactions (the
 * owner email goes through the outbox).
 */
@Service
@RequiredArgsConstructor
public class PlatformTenantService {

    static final int DEFAULT_TRIAL_DAYS = 14;
    /** Every permission module an org admin gets full rights on (the same names the role editor uses). */
    public static final List<String> ORG_ADMIN_MODULES = List.of("LEADS", "CUSTOMERS", "BROADCASTS", "WHATSAPP_LIVE_CHAT", "REPORTS_ANALYTICS",
            "QUOTATIONS", "DELIVERIES", "LEAD_SETTINGS", "PRODUCT_CATALOG", "WHATSAPP_TEMPLATES", "AI_ASSISTANT", "COMPANY_BRANCH_SETTINGS",
            "ROLE_PERMISSION_MANAGEMENT", "USER_MANAGEMENT", "WHATSAPP_AUTOMATIONS", "AI_SETTINGS");
    private static final Pattern EMAIL = Pattern.compile("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final InvitationService invitations;
    private final PlatformAudit audit;
    private final OrgSecuritySettings securitySettings;
    private final Clock clock;
    private final com.leads.entitlement.SubscriptionService subscriptions;
    private final com.leads.entitlement.PlanEntitlements planEntitlements;

    public record CreateTenant(String name, String code, String subscriptionPlan, String status, Integer trialDays,
                               String ownerEmail, String ownerFirstName, String ownerLastName) { }

    public record Created(TenantDto tenant, long ownerInvitationId) { }

    public record StatusChange(String action, Integer days, String reason) { }

    public record Verification(Boolean verified, String note) { }

    public record TenantDto(long id, String name, String slug, String code, String status, String subscriptionPlan, LocalDateTime createdAt,
                            LocalDateTime trialEndsAt, LocalDateTime statusChangedAt, LocalDateTime deletedAt, LocalDateTime businessVerifiedAt,
                            String businessVerificationNote, String ownerEmail, Boolean supportAccessEnabled, String matchedOn) { }

    public record SearchPage(List<TenantDto> items, long total, int page, int size) { }

    public record Usage(long organizationId, String status, LocalDateTime trialEndsAt, LocalDateTime businessVerifiedAt,
                        long seatsUsed, Long seatLimit, long companies, long branches, long whatsappNumbers,
                        long messagesInThisMonth, long messagesOutThisMonth, Object estimatedWhatsappCostThisMonth,
                        long aiTokensThisMonth, long broadcastsThisMonth, long exportStorageBytes,
                        LocalDateTime lastActivityAt, Object openInvoices, String monthBasis) { }

    private static ApiException validation(String m) { return new ApiException(ErrorCode.VALIDATION_FAILED, m); }

    private static void requireAdmin(PlatformTokens.Principal me) {
        if (!me.roles().contains(PlatformRole.PLATFORM_ADMIN)) throw new ApiException(ErrorCode.FORBIDDEN, "Only a platform admin can do this.");
    }

    // ------------------------------------------------------------------------------------------------ create

    @Transactional
    public Created create(PlatformTokens.Principal me, CreateTenant req) {
        requireAdmin(me);
        if (req == null) throw validation("A request body is required.");
        String name = req.name() == null ? "" : req.name().trim();
        if (name.length() < 2 || name.length() > 150) throw validation("The name must have 2 to 150 characters.");
        String ownerEmail = req.ownerEmail() == null ? "" : req.ownerEmail().trim().toLowerCase(Locale.ROOT);
        if (!EMAIL.matcher(ownerEmail).matches()) throw validation("A valid owner email is required.");
        String status = req.status() == null ? "ACTIVE" : req.status().trim().toUpperCase(Locale.ROOT);
        if (!status.equals("ACTIVE") && !status.equals("TRIAL")) throw validation("status must be TRIAL or ACTIVE.");
        int trialDays = req.trialDays() == null ? DEFAULT_TRIAL_DAYS : req.trialDays();
        if (status.equals("TRIAL") && (trialDays < 1 || trialDays > 90)) throw validation("trialDays must be 1 to 90.");
        String plan = req.subscriptionPlan() == null || req.subscriptionPlan().isBlank() ? (status.equals("TRIAL") ? "TRIAL" : "ENTERPRISE")
                : req.subscriptionPlan().trim().toUpperCase(Locale.ROOT);
        if (plan.length() > 50) throw validation("subscriptionPlan can have at most 50 characters.");
        String code = req.code() == null || req.code().isBlank() ? newCode(name) : req.code().trim().toUpperCase(Locale.ROOT);
        if (!code.matches("[A-Z0-9][A-Z0-9_-]{1,49}")) throw validation("code: 2 to 50 letters, digits, - or _.");
        if (!jdbc.queryForList("SELECT id FROM organizations WHERE code = ?", code).isEmpty()) throw new ApiException(ErrorCode.CONFLICT, "This code is already used.");
        String slug = OrganizationSlugs.unique(code, s -> !jdbc.queryForList("SELECT id FROM organizations WHERE slug = ?", s).isEmpty());

        GeneratedKeyHolder key = new GeneratedKeyHolder();
        boolean trial = status.equals("TRIAL");
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("INSERT INTO organizations (is_active, created_at, updated_at, code, subscription_plan, name, slug, "
                    + "status, status_changed_at, trial_ends_at) VALUES (b'1', NOW(6), NOW(6), ?, ?, ?, ?, ?, NOW(6), "
                    + (trial ? "NOW(6) + INTERVAL " + trialDays + " DAY" : "NULL") + ")", Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, code);
            ps.setString(2, plan);
            ps.setString(3, name);
            ps.setString(4, slug);
            ps.setString(5, status);
            return ps;
        }, key);
        long orgId = key.getKey().longValue();

        GeneratedKeyHolder roleKey = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("INSERT INTO roles (is_system_role, created_at, updated_at, organization_id, role_name, description, "
                    + "role_level, data_scope) VALUES (b'0', NOW(6), NOW(6), ?, 'Organization Admin', 'Full access to the organization (created with the tenant)', "
                    + "'ORGANIZATION', 'LEVEL')", Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, orgId);
            return ps;
        }, roleKey);
        long roleId = roleKey.getKey().longValue();
        for (String module : ORG_ADMIN_MODULES) {
            jdbc.update("INSERT INTO role_permissions (role_id, module_name, can_view, can_add, can_edit, can_delete, can_export, can_approve, can_assign, can_print) "
                    + "VALUES (?, ?, b'1', b'1', b'1', b'1', b'1', b'1', b'1', b'1')", roleId, module);
        }
        long invitationId = invitations.inviteOwner(orgId, roleId, ownerEmail, req.ownerFirstName(), req.ownerLastName(), "WiseNquire");
        // Module 22 (Step 7.1): TRIAL for a trial, the named plan when it exists, else LEGACY (no limits).
        String planCode = trial ? com.leads.entitlement.PlanEntitlements.TRIAL
                : !jdbc.queryForList("SELECT id FROM plans WHERE code = ?", plan).isEmpty() ? plan : com.leads.entitlement.PlanEntitlements.LEGACY;
        LocalDateTime trialEnd = trial ? jdbc.queryForObject("SELECT trial_ends_at FROM organizations WHERE id = ?", LocalDateTime.class, orgId) : null;
        subscriptions.assign(orgId, planCode, null, trialEnd, null);
        audit.record(orgId, me.id(), "POST /platform/tenants", "organization", orgId,
                Map.of("name", name, "code", code, "status", status, "plan", plan, "ownerEmail", ownerEmail));
        return new Created(detail(orgId), invitationId);
    }

    private String newCode(String name) {
        String base = name.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        if (base.length() < 2) base = "ORG";
        if (base.length() > 12) base = base.substring(0, 12);
        for (int i = 0; i < 20; i++) {
            String candidate = base + "-" + String.format(Locale.ROOT, "%04d", RANDOM.nextInt(10_000));
            if (jdbc.queryForList("SELECT id FROM organizations WHERE code = ?", candidate).isEmpty()) return candidate;
        }
        throw new ApiException(ErrorCode.CONFLICT, "Could not find a free code; give one.");
    }

    // ------------------------------------------------------------------------------------------------ status

    @Transactional
    public TenantDto changeStatus(PlatformTokens.Principal me, long orgId, StatusChange req) {
        requireAdmin(me);
        if (req == null || req.action() == null) throw validation("action is required: SUSPEND, REACTIVATE or EXTEND_TRIAL.");
        String reason = req.reason() == null ? "" : req.reason().trim();
        if (reason.length() < 5 || reason.length() > 500) throw validation("Give a reason of 5 to 500 characters.");
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT status, trial_ends_at, deleted_at FROM organizations WHERE id = ? FOR UPDATE", orgId);
        if (rows.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Organization not found.");
        String current = (String) rows.get(0).get("status");
        if (rows.get(0).get("deleted_at") != null) throw new ApiException(ErrorCode.CONFLICT, "This organization is being deleted.");
        String action = req.action().trim().toUpperCase(Locale.ROOT);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("action", action);
        details.put("from", current);
        details.put("reason", reason);
        switch (action) {
            case "SUSPEND" -> {
                if (current.equals("SUSPENDED") || current.equals("CANCELLED")) throw new ApiException(ErrorCode.CONFLICT, "Already " + current + ".");
                jdbc.update("UPDATE organizations SET status = 'SUSPENDED', status_changed_at = NOW(6) WHERE id = ?", orgId);
            }
            case "REACTIVATE" -> {
                if (current.equals("ACTIVE")) throw new ApiException(ErrorCode.CONFLICT, "Already ACTIVE.");
                jdbc.update("UPDATE organizations SET status = 'ACTIVE', status_changed_at = NOW(6) WHERE id = ?", orgId);
            }
            case "EXTEND_TRIAL" -> {
                int days = req.days() == null ? 0 : req.days();
                if (days < 1 || days > 90) throw validation("days must be 1 to 90.");
                if (!current.equals("TRIAL") && !(current.equals("SUSPENDED") && rows.get(0).get("trial_ends_at") != null))
                    throw new ApiException(ErrorCode.CONFLICT, "Only a trial (or a trial that was suspended) can be extended.");
                jdbc.update("UPDATE organizations SET status = 'TRIAL', status_changed_at = NOW(6), "
                        + "trial_ends_at = GREATEST(COALESCE(trial_ends_at, NOW(6)), NOW(6)) + INTERVAL " + days + " DAY WHERE id = ?", orgId);
                details.put("days", days);
            }
            default -> throw validation("action must be SUSPEND, REACTIVATE or EXTEND_TRIAL.");
        }
        audit.record(orgId, me.id(), "POST /platform/tenants/{id}/status", "organization", orgId, details);
        planEntitlements.evict(orgId); // module 22: the trial limits depend on the status
        return detail(orgId);
    }

    @Transactional
    public TenantDto verify(PlatformTokens.Principal me, long orgId, Verification req) {
        requireAdmin(me);
        if (req == null || req.verified() == null) throw validation("verified (true or false) is required.");
        String note = req.note() == null || req.note().isBlank() ? null : req.note().trim();
        if (note != null && note.length() > 500) throw validation("The note can have at most 500 characters.");
        int n = req.verified()
                ? jdbc.update("UPDATE organizations SET business_verified_at = NOW(6), business_verified_by = ?, business_verification_note = ? WHERE id = ?", me.id(), note, orgId)
                : jdbc.update("UPDATE organizations SET business_verified_at = NULL, business_verified_by = NULL, business_verification_note = ? WHERE id = ?", note, orgId);
        if (n == 0) throw new ApiException(ErrorCode.NOT_FOUND, "Organization not found.");
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("verified", req.verified());
        details.put("note", note);
        audit.record(orgId, me.id(), "POST /platform/tenants/{id}/business-verification", "organization", orgId, details);
        planEntitlements.evict(orgId); // module 22: a verified trial may broadcast at once
        return detail(orgId);
    }

    // ------------------------------------------------------------------------------------------------ read

    private static final String TENANT_COLUMNS = "o.id, o.name, o.slug, o.code, o.status, o.subscription_plan, o.created_at, o.trial_ends_at, "
            + "o.status_changed_at, o.deleted_at, o.business_verified_at, o.business_verification_note, "
            + "(SELECT u.email FROM users u WHERE u.id = o.owner_user_id) AS owner_email";

    private TenantDto map(java.sql.ResultSet rs, Boolean supportAccess, String matchedOn) throws java.sql.SQLException {
        return new TenantDto(rs.getLong("id"), rs.getString("name"), rs.getString("slug"), rs.getString("code"), rs.getString("status"),
                rs.getString("subscription_plan"), ts(rs, "created_at"), ts(rs, "trial_ends_at"), ts(rs, "status_changed_at"), ts(rs, "deleted_at"),
                ts(rs, "business_verified_at"), rs.getString("business_verification_note"), rs.getString("owner_email"), supportAccess, matchedOn);
    }

    private static LocalDateTime ts(java.sql.ResultSet rs, String col) throws java.sql.SQLException {
        java.sql.Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toLocalDateTime();
    }

    @Transactional(readOnly = true)
    public TenantDto detail(long orgId) {
        List<TenantDto> found = jdbc.query("SELECT " + TENANT_COLUMNS + " FROM organizations o WHERE o.id = ?",
                (rs, i) -> map(rs, securitySettings.forLogin(orgId).supportAccessEnabled(), null), orgId);
        if (found.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Organization not found.");
        return found.get(0);
    }

    static String like(String q) {
        return "%" + q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    /** Newest first. Blank {@code q}: all tenants. Matches name, slug, code, any user's email, phone_number_id or the id. */
    @Transactional(readOnly = true)
    public SearchPage search(String q, Integer page, Integer size) {
        int p = page == null || page < 0 ? 0 : page;
        int s = size == null ? 20 : Math.max(1, Math.min(50, size));
        String term = q == null ? "" : q.trim();
        if (term.length() > 150) throw validation("The search text can have at most 150 characters.");
        String where;
        List<Object> args = new ArrayList<>();
        String matched;
        if (term.isEmpty()) {
            where = "1 = 1";
            matched = "NULL";
        } else {
            String l = like(term.toLowerCase(Locale.ROOT));
            long id = term.matches("\\d{1,18}") ? Long.parseLong(term) : -1;
            where = "(LOWER(o.name) LIKE ? OR LOWER(o.slug) LIKE ? OR LOWER(o.code) LIKE ? OR o.id = ? "
                    + "OR o.id IN (SELECT organization_id FROM users WHERE organization_id IS NOT NULL AND LOWER(email) LIKE ?) "
                    + "OR o.id IN (SELECT c.organization_id FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id WHERE w.phone_number_id = ?))";
            args.addAll(List.of(l, l, l, id, l, term));
            matched = "CASE WHEN o.id = ? THEN 'id' WHEN o.id IN (SELECT c.organization_id FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id "
                    + "WHERE w.phone_number_id = ?) THEN 'phone_number_id' WHEN LOWER(o.name) LIKE ? THEN 'name' WHEN LOWER(o.slug) LIKE ? THEN 'slug' "
                    + "WHEN LOWER(o.code) LIKE ? THEN 'code' ELSE 'user_email' END";
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM organizations o WHERE " + where, Long.class, args.toArray());
        List<Object> pageArgs = new ArrayList<>();
        if (!term.isEmpty()) {
            String l = like(term.toLowerCase(Locale.ROOT));
            long id = term.matches("\\d{1,18}") ? Long.parseLong(term) : -1;
            pageArgs.addAll(List.of(id, term, l, l, l));
        }
        pageArgs.addAll(args);
        // Exact hits first (the org id, a phone_number_id, an exact slug or code), then the rest newest first: searching
        // "12" must show org 12 at the top, not on a later page behind every name containing "12".
        String order = "o.id DESC";
        if (!term.isEmpty()) {
            String exact = term.toLowerCase(Locale.ROOT);
            long id = term.matches("\\d{1,18}") ? Long.parseLong(term) : -1;
            order = "CASE WHEN o.id = ? THEN 0 WHEN o.id IN (SELECT c.organization_id FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id "
                    + "WHERE w.phone_number_id = ?) THEN 1 WHEN LOWER(o.slug) = ? OR LOWER(o.code) = ? THEN 2 ELSE 3 END, o.id DESC";
            pageArgs.addAll(List.of(id, term, exact, exact));
        }
        pageArgs.add(s);
        pageArgs.add(p * s);
        List<TenantDto> items = jdbc.query("SELECT " + TENANT_COLUMNS + ", " + matched + " AS matched_on FROM organizations o WHERE " + where
                + " ORDER BY " + order + " LIMIT ? OFFSET ?", (rs, i) -> map(rs, null, rs.getString("matched_on")), pageArgs.toArray());
        return new SearchPage(items, total == null ? 0 : total, p, s);
    }

    /**
     * Usage this month. "This month" is each company's own calendar month (CompanyClock / D15), summed over the org's
     * companies. WhatsApp cost (module 23) and open invoices (module 22) are null until those modules exist.
     */
    @Transactional(readOnly = true)
    public Usage usage(long orgId) {
        List<Map<String, Object>> org = jdbc.queryForList("SELECT status, trial_ends_at, business_verified_at FROM organizations WHERE id = ?", orgId);
        if (org.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Organization not found.");
        long seats = count("SELECT COUNT(*) FROM users WHERE organization_id = ? AND is_active = b'1' AND is_super_admin = b'0'", orgId);
        long companies = count("SELECT COUNT(*) FROM companies WHERE organization_id = ? AND is_active = b'1'", orgId);
        long branches = count("SELECT COUNT(*) FROM branches b JOIN companies c ON c.id = b.company_id WHERE c.organization_id = ? AND b.is_active = b'1'", orgId);
        long numbers = count("SELECT COUNT(*) FROM whatsapp_configurations w JOIN companies c ON c.id = w.company_id WHERE c.organization_id = ? AND w.is_active = b'1'", orgId);

        long in = 0, out = 0, ai = 0, broadcasts = 0;
        ZonedDateTime now = clock.instant().atZone(CompanyClock.SERVER_ZONE);
        for (Map<String, Object> c : jdbc.queryForList("SELECT id, timezone FROM companies WHERE organization_id = ?", orgId)) {
            long companyId = ((Number) c.get("id")).longValue();
            ZoneId zone;
            try {
                zone = c.get("timezone") == null ? CompanyClock.SERVER_ZONE : ZoneId.of((String) c.get("timezone"));
            } catch (Exception e) {
                zone = CompanyClock.SERVER_ZONE;
            }
            LocalDateTime[] start = monthStart(now.toInstant(), zone);
            LocalDateTime serverStart = start[0];
            LocalDateTime utcStart = start[1];
            for (Map<String, Object> r : jdbc.queryForList("SELECT m.direction, COUNT(*) AS n FROM whatsapp_messages m JOIN whatsapp_conversations v ON v.id = m.conversation_id "
                    + "WHERE v.company_id = ? AND m.created_at >= ? GROUP BY m.direction", companyId, serverStart)) {
                if ("INBOUND".equals(r.get("direction"))) in += ((Number) r.get("n")).longValue();
                else out += ((Number) r.get("n")).longValue();
            }
            // ai_call_usage.started_at is stored in UTC (module 18).
            ai += count("SELECT COALESCE(SUM(COALESCE(input_tokens,0) + COALESCE(output_tokens,0)), 0) FROM ai_call_usage WHERE company_id = ? AND started_at >= ?", companyId, utcStart);
            broadcasts += count("SELECT COUNT(*) FROM broadcasts WHERE company_id = ? AND created_at >= ?", companyId, serverStart);
        }
        long storage = count("SELECT COALESCE(SUM(size_bytes), 0) FROM organization_exports WHERE organization_id = ? AND status = 'READY'", orgId);
        LocalDateTime lastActivity = latest(
                jdbc.queryForObject("SELECT MAX(l.updated_at) FROM leads l JOIN companies c ON c.id = l.company_id WHERE c.organization_id = ?", LocalDateTime.class, orgId),
                jdbc.queryForObject("SELECT MAX(m.created_at) FROM whatsapp_messages m JOIN whatsapp_conversations v ON v.id = m.conversation_id "
                        + "JOIN companies c ON c.id = v.company_id WHERE c.organization_id = ?", LocalDateTime.class, orgId),
                jdbc.queryForObject("SELECT MAX(r.created_at) FROM refresh_tokens r JOIN users u ON u.id = r.user_id WHERE u.organization_id = ?", LocalDateTime.class, orgId));
        Map<String, Object> o = org.get(0);
        return new Usage(orgId, (String) o.get("status"), com.leads.tenant.lifecycle.TenantLifecycleJob.dateTime(o.get("trial_ends_at")),
                com.leads.tenant.lifecycle.TenantLifecycleJob.dateTime(o.get("business_verified_at")), seats, null, companies, branches, numbers,
                in, out, null, ai, broadcasts, storage, lastActivity, null, "each company's own calendar month (company timezone)");
    }

    /**
     * The start of the company's current calendar month: [0] as server wall-clock time (most columns), [1] as UTC
     * (ai_call_usage.started_at). Golden-tested for India, UAE and Saudi companies (D15).
     */
    static LocalDateTime[] monthStart(java.time.Instant now, ZoneId companyZone) {
        ZonedDateTime start = now.atZone(companyZone).withDayOfMonth(1).toLocalDate().atStartOfDay(companyZone);
        return new LocalDateTime[]{start.withZoneSameInstant(CompanyClock.SERVER_ZONE).toLocalDateTime(),
                start.withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()};
    }

    private long count(String sql, Object... args) {
        Number n = jdbc.queryForObject(sql, Number.class, args);
        return n == null ? 0 : n.longValue();
    }

    private static LocalDateTime latest(LocalDateTime... values) {
        LocalDateTime best = null;
        for (LocalDateTime v : values) if (v != null && (best == null || v.isAfter(best))) best = v;
        return best;
    }
}
