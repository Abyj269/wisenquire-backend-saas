package com.leads.tenant.invite;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.mail.EmailOutbox;
import com.leads.mail.MailTemplate;
import com.leads.model.entity.*;
import com.leads.model.enums.RoleLevel;
import com.leads.repository.BranchRepository;
import com.leads.repository.CompanyRepository;
import com.leads.repository.UserRepository;
import com.leads.service.DelegationPolicy;
import com.leads.service.RequestRateLimiter;
import com.leads.service.TenantAccess;
import com.leads.service.TenantStatusPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Module 03 P2 (Step 6.4) item 1: invitations. An admin invites an email with a role and its company/branch scope,
 * checked with the same {@link DelegationPolicy} rules as {@code POST /tenant/users}; the invite email goes through
 * the email outbox in the same transaction. The invitee opens the single-use link (7 days) and sets their own
 * password; only a SHA-256 hash of the token is stored. At acceptance the role and scope are checked again against
 * the organization as it is then.
 */
@Service
@RequiredArgsConstructor
public class InvitationService {

    private static final SecureRandom RANDOM = new SecureRandom();
    static final String INVALID = "This invitation is invalid, already used or expired. Ask for a new one.";

    private final TenantAccess access;
    private final DelegationPolicy delegation;
    private final com.leads.entitlement.EntitlementService entitlements;
    private final EmailOutbox outbox;
    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final CompanyRepository companies;
    private final BranchRepository branches;
    private final PasswordEncoder passwordEncoder;
    private final TenantStatusPolicy statusPolicy;
    private final RequestRateLimiter limiter;
    private final jakarta.persistence.EntityManager em;

    @Value("${app.public-url:http://localhost:4200}")
    private String publicUrl = "http://localhost:4200";
    /**
     * Developer machine only (APP_DEV_MACHINE=true, like the login code and the sign-up link): the invitation link is
     * returned to the inviter instead of being emailed. Always false in prod (application-prod.yml).
     */
    @Value("${app.invite.dev-link-in-response:false}")
    private boolean devLinkInResponse;
    @Value("${tenant.invitations.expiry-days:7}")
    private int expiryDays = 7;

    public record InviteRequest(Long organizationId, String email, String firstName, String lastName, Long roleId,
                                List<Long> companyIds, List<Long> branchIds, Boolean isTrustedUser) { }

    public record InvitationDto(Long id, String email, String firstName, String lastName, Long roleId, String roleName,
                                List<Long> companyIds, List<Long> branchIds, String status, String invitedBy,
                                java.time.LocalDateTime expiresAt, java.time.LocalDateTime createdAt,
                                @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                String devInviteLink) {
        InvitationDto withDevLink(String link) {
            return new InvitationDto(id, email, firstName, lastName, roleId, roleName, companyIds, branchIds, status, invitedBy, expiresAt, createdAt, link);
        }
    }

    /** What the invitee sees before accepting (no ids). */
    public record InvitationView(String email, String firstName, String lastName, String organizationName,
                                 String roleName, String invitedBy, java.time.LocalDateTime expiresAt) { }

    public record AcceptRequest(String firstName, String lastName, String password) { }

    // ---------------------------------------------------------------- admin side

    @Transactional
    public InvitationDto invite(InviteRequest req) {
        if (req == null) throw validation("A request body is required.");
        User actor = access.actor();
        Long orgId = req.organizationId() != null ? req.organizationId()
                : actor.getOrganization() != null ? actor.getOrganization().getId() : null;
        if (orgId == null) throw validation("organizationId is required.");
        Organization org = access.organization(orgId); // scope first (and the D12 status: a blocked org cannot invite)
        String email = normalizeEmail(req.email());
        if (req.roleId() == null) throw validation("roleId is required.");
        Role role = access.find(Role.class, req.roleId());
        if (role.getOrganization() == null || !orgId.equals(role.getOrganization().getId()) || role.getRoleLevel() == RoleLevel.SUPER_ADMIN)
            throw validation("The role must belong to this organization.");
        Set<Company> scopeCompanies = new LinkedHashSet<>();
        for (Long id : nonNull(req.companyIds())) scopeCompanies.add(access.company(id));
        Set<Branch> scopeBranches = new LinkedHashSet<>();
        for (Long id : nonNull(req.branchIds())) scopeBranches.add(access.branch(id));
        delegation.user(orgId, role, false, scopeCompanies, scopeBranches, null);
        if (users.existsByEmail(email)) throw new ApiException(ErrorCode.CONFLICT, "This email already has an account.");
        entitlements.check(orgId, com.leads.entitlement.Metric.USERS, 1); // module 20: a trial organization has at most 3 users

        // A newer invitation replaces any pending one for the same address in this organization.
        jdbc.update("UPDATE invitations SET revoked_at = NOW(6) WHERE organization_id = ? AND email = ? AND accepted_at IS NULL AND revoked_at IS NULL",
                orgId, email);
        String token = newToken();
        Timestamp expires = new Timestamp(System.currentTimeMillis() + expiryDays * 86_400_000L);
        jdbc.update("INSERT INTO invitations (organization_id, email, first_name, last_name, role_id, company_ids, branch_ids, "
                        + "is_trusted_user, token_hash, invited_by_user_id, expires_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                orgId, email, trim(req.firstName(), 100), trim(req.lastName(), 100), role.getId(),
                ids(scopeCompanies.stream().map(Company::getId).toList()), ids(scopeBranches.stream().map(Branch::getId).toList()),
                Boolean.TRUE.equals(req.isTrustedUser()), hash(token), actor.getId(), expires);
        Long id = jdbc.queryForObject("SELECT id FROM invitations WHERE token_hash = ?", Long.class, hash(token));
        String link = publicUrl.replaceAll("/+$", "") + "/accept-invite?token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
        String inviter = Optional.ofNullable(actor.getFullName()).filter(s -> !s.isBlank()).orElse(actor.getEmail());
        InvitationDto created = list(orgId).stream().filter(i -> i.id().equals(id)).findFirst().orElseThrow();
        if (devLinkInResponse) return created.withDevLink(link);
        outbox.enqueue(email, MailTemplate.INVITE, Map.of("inviterName", inviter, "organizationName", org.getName(), "link", link));
        return created;
    }

    /**
     * Module 21 (Step 6.7): the owner invitation of a tenant created from the platform console (no tenant actor exists
     * yet). Org-level role of that organization, no company/branch scope. Same token, email and expiry as {@link #invite}.
     */
    @Transactional
    public long inviteOwner(long organizationId, long roleId, String email, String firstName, String lastName, String inviterName) {
        String normalized = normalizeEmail(email);
        if (users.existsByEmail(normalized)) throw new ApiException(ErrorCode.CONFLICT, "This email already has an account.");
        String orgName = jdbc.queryForObject("SELECT name FROM organizations WHERE id = ?", String.class, organizationId);
        jdbc.update("UPDATE invitations SET revoked_at = NOW(6) WHERE organization_id = ? AND email = ? AND accepted_at IS NULL AND revoked_at IS NULL",
                organizationId, normalized);
        String token = newToken();
        Timestamp expires = new Timestamp(System.currentTimeMillis() + expiryDays * 86_400_000L);
        jdbc.update("INSERT INTO invitations (organization_id, email, first_name, last_name, role_id, company_ids, branch_ids, "
                        + "is_trusted_user, token_hash, invited_by_user_id, expires_at) VALUES (?,?,?,?,?,NULL,NULL,b'0',?,NULL,?)",
                organizationId, normalized, trim(firstName, 100), trim(lastName, 100), roleId, hash(token), expires);
        Long id = jdbc.queryForObject("SELECT id FROM invitations WHERE token_hash = ?", Long.class, hash(token));
        String link = publicUrl.replaceAll("/+$", "") + "/accept-invite?token=" + URLEncoder.encode(token, StandardCharsets.UTF_8);
        outbox.enqueue(normalized, MailTemplate.INVITE, Map.of("inviterName", inviterName, "organizationName", orgName, "link", link));
        return id;
    }

    @Transactional(readOnly = true)
    public List<InvitationDto> list(Long organizationId) {
        User actor = access.actor();
        Long orgId = organizationId != null ? organizationId : actor.getOrganization() != null ? actor.getOrganization().getId() : null;
        if (orgId == null) throw validation("organizationId is required.");
        access.organization(orgId);
        List<InvitationDto> all = jdbc.query("SELECT i.id, i.email, i.first_name, i.last_name, i.role_id, r.role_name, i.company_ids, i.branch_ids, "
                        + "i.accepted_at, i.revoked_at, i.expires_at, i.created_at, i.expires_at < NOW(6) AS expired, "
                        + "TRIM(CONCAT(COALESCE(u.first_name,''),' ',COALESCE(u.last_name,''))) AS inviter "
                        + "FROM invitations i JOIN roles r ON r.id = i.role_id LEFT JOIN users u ON u.id = i.invited_by_user_id "
                        // One row per address: a resend or a new invitation replaces the older ones (kept in the table for the audit).
                        + "WHERE i.organization_id = ? AND NOT EXISTS (SELECT 1 FROM invitations n WHERE n.organization_id = i.organization_id "
                        + "AND n.email = i.email AND n.id > i.id) ORDER BY i.id DESC LIMIT 500",
                (rs, n) -> new InvitationDto(rs.getLong("id"), rs.getString("email"), rs.getString("first_name"), rs.getString("last_name"),
                        rs.getLong("role_id"), rs.getString("role_name"), parseIds(rs.getString("company_ids")), parseIds(rs.getString("branch_ids")),
                        rs.getTimestamp("accepted_at") != null ? "ACCEPTED" : rs.getTimestamp("revoked_at") != null ? "REVOKED"
                                : rs.getBoolean("expired") ? "EXPIRED" : "PENDING",
                        rs.getString("inviter"), rs.getTimestamp("expires_at").toLocalDateTime(), rs.getTimestamp("created_at").toLocalDateTime(), null),
                orgId);
        return all.stream().filter(i -> visibleTo(actor, i.companyIds(), i.branchIds())).toList();
    }

    /**
     * Org-level admins and the super admin see every invitation of the org; a company- or branch-level manager only
     * those entirely inside their own companies / branches (so other companies' invited emails stay private).
     */
    private static boolean visibleTo(User actor, List<Long> companyIds, List<Long> branchIds) {
        if (Boolean.TRUE.equals(actor.getIsSuperAdmin()) || actor.getRole() == null) return Boolean.TRUE.equals(actor.getIsSuperAdmin());
        RoleLevel level = actor.getRole().getRoleLevel();
        if (level == RoleLevel.SUPER_ADMIN || level == RoleLevel.ORGANIZATION) return true;
        Set<Long> mine = actor.getAllowedCompanies().stream().map(Company::getId).collect(Collectors.toSet());
        if (companyIds.isEmpty() || !mine.containsAll(companyIds)) return false;
        if (level == RoleLevel.COMPANY) return true;
        Set<Long> myBranches = actor.getAllowedBranches().stream().map(Branch::getId).collect(Collectors.toSet());
        return !branchIds.isEmpty() && myBranches.containsAll(branchIds);
    }

    @Transactional
    public void revoke(Long invitationId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT organization_id, company_ids, branch_ids FROM invitations WHERE id = ?", invitationId);
        if (rows.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Invitation not found.");
        access.organization(((Number) rows.get(0).get("organization_id")).longValue());
        // Out of the caller's companies / branches: the standard scope denial (403; 404 with errors.uniform_not_found).
        if (!visibleTo(access.actor(), parseIds((String) rows.get(0).get("company_ids")), parseIds((String) rows.get(0).get("branch_ids"))))
            throw new com.leads.exception.ScopeDeniedException("This record is outside your permitted scope.");
        jdbc.update("UPDATE invitations SET revoked_at = NOW(6) WHERE id = ? AND accepted_at IS NULL AND revoked_at IS NULL", invitationId);
    }

    // ---------------------------------------------------------------- invitee side (public, authenticated by the token)

    @Transactional(readOnly = true)
    public InvitationView view(String token, String clientIp) {
        limiter.check("invite-view:" + clientIp, 30, 60_000);
        Map<String, Object> row = pending(token, false);
        return new InvitationView((String) row.get("email"), (String) row.get("first_name"), (String) row.get("last_name"),
                (String) row.get("org_name"), (String) row.get("role_name"), (String) row.get("inviter"),
                com.leads.tenant.lifecycle.TenantLifecycleJob.dateTime(row.get("expires_at")));
    }

    /** Creates the user from the invitation, once. Returns the new user's email. */
    @Transactional
    public String accept(String token, AcceptRequest req, String clientIp) {
        limiter.check("invite-accept:" + clientIp, 10, 60_000);
        if (req == null) throw validation("A request body is required.");
        String password = req.password() == null ? "" : req.password();
        if (password.length() < 8 || password.length() > 128) throw validation("The password must be 8 to 128 characters.");
        Map<String, Object> row = pending(token, true); // locks the invitation row: a double submit creates one user
        Long orgId = ((Number) row.get("organization_id")).longValue();
        Organization org = em.find(Organization.class, orgId);
        if (org == null || !Boolean.TRUE.equals(org.getIsActive())) throw validation(INVALID);
        statusPolicy.enforce(org, true); // a trial-expired or suspended organization cannot add users
        entitlements.check(orgId, com.leads.entitlement.Metric.USERS, 1); // module 20: trial user limit, checked again at acceptance
        String email = (String) row.get("email");
        if (users.existsByEmail(email)) throw new ApiException(ErrorCode.CONFLICT, "This email already has an account. Sign in instead.");

        // The organization may have changed since the invitation: role and scope must still be in it.
        Role role = em.find(Role.class, ((Number) row.get("role_id")).longValue());
        if (role == null || role.getOrganization() == null || !orgId.equals(role.getOrganization().getId())) throw validation(INVALID);
        List<Long> companyIds = parseIds((String) row.get("company_ids"));
        List<Long> branchIds = parseIds((String) row.get("branch_ids"));
        Set<Company> scopeCompanies = new LinkedHashSet<>(companies.findAllById(companyIds));
        Set<Branch> scopeBranches = new LinkedHashSet<>(branches.findAllById(branchIds));
        boolean scopeValid = scopeCompanies.size() == companyIds.size() && scopeBranches.size() == branchIds.size()
                && scopeCompanies.stream().allMatch(c -> orgId.equals(c.getOrganization().getId()) && Boolean.TRUE.equals(c.getIsActive()))
                && scopeBranches.stream().allMatch(b -> Boolean.TRUE.equals(b.getIsActive())
                        && scopeCompanies.stream().anyMatch(c -> c.getId().equals(b.getCompany().getId())))
                && !(role.getRoleLevel() == RoleLevel.COMPANY && scopeCompanies.isEmpty())
                && !(role.getRoleLevel() == RoleLevel.BRANCH && scopeBranches.isEmpty());
        if (!scopeValid) throw validation("The access in this invitation is no longer available. Ask for a new invitation.");

        String first = Optional.ofNullable(trim(req.firstName(), 100)).orElse((String) row.get("first_name"));
        String last = Optional.ofNullable(trim(req.lastName(), 100)).orElse((String) row.get("last_name"));
        if (first == null || first.isBlank()) throw validation("Your first name is required.");
        User user = User.builder()
                .organization(org)
                .role(role)
                .email(email)
                .password(passwordEncoder.encode(password))
                .firstName(first)
                .lastName(last == null ? "" : last)
                .isSuperAdmin(false)
                .isActive(true)
                .isTrustedUser(Boolean.TRUE.equals(row.get("is_trusted_user")) || Objects.equals(row.get("is_trusted_user"), 1))
                .allowedCompanies(scopeCompanies)
                .allowedBranches(scopeBranches)
                .build();
        User saved = users.save(user);
        jdbc.update("UPDATE invitations SET accepted_at = NOW(6), accepted_user_id = ? WHERE id = ?", saved.getId(), row.get("id"));
        return email;
    }

    private Map<String, Object> pending(String token, boolean lock) {
        if (token == null || !token.matches("[A-Za-z0-9_\\-]{20,200}")) throw validation(INVALID);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT i.id, i.organization_id, i.email, i.first_name, i.last_name, i.role_id, "
                        + "i.company_ids, i.branch_ids, i.is_trusted_user, i.expires_at, o.name AS org_name, r.role_name, "
                        + "TRIM(CONCAT(COALESCE(u.first_name,''),' ',COALESCE(u.last_name,''))) AS inviter "
                        + "FROM invitations i JOIN organizations o ON o.id = i.organization_id JOIN roles r ON r.id = i.role_id "
                        + "LEFT JOIN users u ON u.id = i.invited_by_user_id "
                        + "WHERE i.token_hash = ? AND i.accepted_at IS NULL AND i.revoked_at IS NULL AND i.expires_at > NOW(6)"
                        + (lock ? " FOR UPDATE" : ""), hash(token));
        if (rows.isEmpty()) throw validation(INVALID);
        return rows.get(0);
    }

    // ---------------------------------------------------------------- helpers

    static String normalizeEmail(String raw) {
        String e = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (e.length() > 255 || !e.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")) throw validation("A valid email address is required.");
        return e;
    }

    static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String ids(List<Long> ids) {
        return ids.isEmpty() ? null : ids.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    static List<Long> parseIds(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).map(Long::valueOf).toList();
    }

    private static List<Long> nonNull(List<Long> ids) {
        return ids == null ? List.of() : ids.stream().filter(Objects::nonNull).distinct().toList();
    }

    private static String trim(String s, int max) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t.length() > max ? t.substring(0, max) : t;
    }

    private static ApiException validation(String message) {
        return new ApiException(ErrorCode.VALIDATION_FAILED, message);
    }
}
