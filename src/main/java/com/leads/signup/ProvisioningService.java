package com.leads.signup;

import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.Branch;
import com.leads.model.entity.Company;
import com.leads.model.entity.Organization;
import com.leads.model.entity.Role;
import com.leads.model.entity.RolePermission;
import com.leads.model.entity.User;
import com.leads.model.enums.DataScope;
import com.leads.model.enums.OrganizationStatus;
import com.leads.model.enums.RoleLevel;
import com.leads.platform.tenants.PlatformTenantService;
import com.leads.repository.BranchRepository;
import com.leads.repository.CompanyRepository;
import com.leads.repository.OrganizationRepository;
import com.leads.repository.RoleRepository;
import com.leads.repository.UserRepository;
import com.leads.service.CompanyClock;
import com.leads.service.CompanyTimezones;
import com.leads.service.LeadSettingsService;
import com.leads.service.OrganizationSlugs;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Module 20 P2 (Step 6.9a): creates a brand-new tenant for a verified sign-up, as a system actor (no tenant caller
 * exists yet). It only ever creates a NEW organization; joining an existing one is the invitation flow (module 03).
 * Runs inside the caller's transaction (SignupService.verify) and makes no external call.
 * <ul>
 *   <li>Organization: TRIAL for {@link #TRIAL_DAYS} days (owner decision), generated code and slug.</li>
 *   <li>Company (currency from the billing country, timezone from the 7 allowed zones) with the default pipeline,
 *       sources and lost reasons; one branch.</li>
 *   <li>Roles: Admin (ORGANIZATION), Manager (BRANCH, LEVEL), Agent (BRANCH, OWN; a copy of the system template).</li>
 *   <li>The owner user (Admin), {@code organizations.owner_user_id}.</li>
 *   <li>Flag overrides for new tenants: own_scope.enforced on, own_scope.include_unassigned off, trial limits on.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class ProvisioningService {

    public static final int TRIAL_DAYS = 14;
    static final Map<String, String> CURRENCY = Map.of("IN", "INR", "AE", "AED", "OM", "OMR", "SA", "SAR", "QA", "QAR", "BH", "BHD", "KW", "KWD");
    static final Map<String, String> DEFAULT_ZONE = Map.of("IN", "Asia/Kolkata", "AE", "Asia/Dubai", "OM", "Asia/Muscat", "SA", "Asia/Riyadh",
            "QA", "Asia/Qatar", "BH", "Asia/Bahrain", "KW", "Asia/Kuwait");
    /** Manager: every business module (no tenant-admin modules except automations), like the module 03 fixture's managers. */
    static final List<String> MANAGER_MODULES = List.of("LEADS", "CUSTOMERS", "BROADCASTS", "WHATSAPP_LIVE_CHAT", "REPORTS_ANALYTICS",
            "QUOTATIONS", "DELIVERIES", "LEAD_SETTINGS", "PRODUCT_CATALOG", "WHATSAPP_TEMPLATES", "AI_ASSISTANT", "WHATSAPP_AUTOMATIONS");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final OrganizationRepository orgRepo;
    private final CompanyRepository companyRepo;
    private final BranchRepository branchRepo;
    private final RoleRepository roleRepo;
    private final UserRepository userRepo;
    private final LeadSettingsService leadSettings;
    private final FeatureFlags flags;
    private final JdbcTemplate jdbc;
    private final CompanyClock clock;
    private final com.leads.entitlement.SubscriptionService subscriptions;

    public record Request(String orgName, String firstName, String lastName, String email, String passwordHash, String phone,
                          String country, String stateCode, String gstin, String timezone) { }

    public record Provisioned(long organizationId, long companyId, long branchId, long ownerUserId) { }

    public static String currencyOf(String country) { return CURRENCY.getOrDefault(country, "INR"); } // India-first

    public static String zoneFor(String country, String requested) {
        if (requested != null && CompanyTimezones.allowed(requested)) return requested;
        return DEFAULT_ZONE.getOrDefault(country, "Asia/Kolkata"); // India-first
    }

    public Provisioned provision(Request r) {
        LocalDateTime now = clock.serverNow();
        String code = newOrgCode(r.orgName());
        Organization org = orgRepo.save(Organization.builder()
                .name(r.orgName())
                .code(code)
                .slug(OrganizationSlugs.unique(code, orgRepo::existsBySlug))
                .subscriptionPlan("TRIAL")
                .status(OrganizationStatus.TRIAL)
                .statusChangedAt(now)
                .trialEndsAt(now.plusDays(TRIAL_DAYS))
                .isActive(true)
                .build());

        Company company = companyRepo.save(Company.builder()
                .organization(org)
                .name(r.orgName())
                .code("MAIN")
                .currency(currencyOf(r.country()))
                .timezone(zoneFor(r.country(), r.timezone()))
                .isActive(true)
                .build());
        leadSettings.seedDefaultPipeline(company);
        leadSettings.seedDefaultSources(company);
        leadSettings.seedDefaultLostReasons(company);
        Branch branch = branchRepo.save(Branch.builder().company(company).name("Main branch").code("MAIN").isActive(true).build());

        Role admin = roleRepo.save(role(org, "Admin", "Full access to the organization", RoleLevel.ORGANIZATION, DataScope.LEVEL,
                PlatformTenantService.ORG_ADMIN_MODULES, true));
        roleRepo.save(role(org, "Manager", "Runs a branch: every lead, chat and report of the branch", RoleLevel.BRANCH, DataScope.LEVEL,
                MANAGER_MODULES, true));
        roleRepo.save(agentRole(org));

        User owner = userRepo.save(User.builder()
                .organization(org)
                .role(admin)
                .email(r.email())
                .password(r.passwordHash())
                .firstName(r.firstName())
                .lastName(r.lastName())
                .phone(r.phone())
                .isActive(true)
                .isTrustedUser(false)
                .build());
        org.setOwnerUser(owner);
        orgRepo.save(org);

        // New tenants (owner decisions, v3.1): OWN scope enforced, unassigned records not shown to OWN users, trial limits.
        flags.setOverride(FeatureFlag.OWN_SCOPE_ENFORCED, org.getId(), true, "signup", "new self-signup tenant");
        flags.setOverride(FeatureFlag.OWN_SCOPE_INCLUDE_UNASSIGNED, org.getId(), false, "signup", "new self-signup tenant");
        flags.setOverride(FeatureFlag.ENTITLEMENTS_TRIAL_LIMITS, org.getId(), true, "signup", "new self-signup tenant");

        jdbc.update("INSERT INTO organization_billing_basics (organization_id, country, state_code, gstin) VALUES (?,?,?,?)",
                org.getId(), r.country(), r.stateCode(), r.gstin());
        // Module 22 (Step 7.1): the seeded TRIAL plan (its entitlements are the confirmed trial limits).
        String cur = currencyOf(r.country());
        subscriptions.assign(org.getId(), com.leads.entitlement.PlanEntitlements.TRIAL, "TRIALING", org.getTrialEndsAt(),
                cur.equals("INR") || cur.equals("AED") ? cur : null);
        return new Provisioned(org.getId(), company.getId(), branch.getId(), owner.getId());
    }

    private static Role role(Organization org, String name, String description, RoleLevel level, DataScope scope, List<String> modules, boolean full) {
        Role role = Role.builder().organization(org).roleName(name).description(description).roleLevel(level).isSystemRole(false).build();
        role.setDataScope(scope);
        for (String m : modules) {
            role.getPermissions().add(RolePermission.builder().role(role).moduleName(m).canView(true).canAdd(full).canEdit(full).canDelete(full)
                    .canExport(full).canApprove(full).canAssign(full).canPrint(true).build());
        }
        return role;
    }

    /** A copy of the system "Agent" template (V54, BRANCH + OWN), with the template's own rights. */
    private Role agentRole(Organization org) {
        Role role = Role.builder().organization(org).roleName("Agent").roleLevel(RoleLevel.BRANCH).isSystemRole(false)
                .description("Branch agent: sees only their own leads, conversations, customers, quotations and deliveries").build();
        role.setDataScope(DataScope.OWN);
        List<Map<String, Object>> perms = jdbc.queryForList("SELECT p.module_name, p.can_view, p.can_add, p.can_edit, p.can_delete, p.can_export, "
                + "p.can_approve, p.can_assign, p.can_print FROM role_permissions p JOIN roles r ON r.id = p.role_id "
                + "WHERE r.organization_id IS NULL AND r.is_system_role = b'1' AND r.role_name = 'Agent' AND r.data_scope = 'OWN'");
        for (Map<String, Object> p : perms) {
            role.getPermissions().add(RolePermission.builder().role(role).moduleName((String) p.get("module_name"))
                    .canView(b(p.get("can_view"))).canAdd(b(p.get("can_add"))).canEdit(b(p.get("can_edit"))).canDelete(b(p.get("can_delete")))
                    .canExport(b(p.get("can_export"))).canApprove(b(p.get("can_approve"))).canAssign(b(p.get("can_assign")))
                    .canPrint(b(p.get("can_print"))).build());
        }
        if (perms.isEmpty()) {
            role.getPermissions().add(RolePermission.builder().role(role).moduleName("LEADS").canView(true).canAdd(true).canEdit(true)
                    .canDelete(false).canExport(false).canApprove(false).canAssign(false).canPrint(true).build());
        }
        return role;
    }

    private static boolean b(Object v) { return Boolean.TRUE.equals(v) || (v instanceof Number n && n.intValue() == 1); }

    /** The internal org code (globally unique; never typed or shown to the user, module 03 open finding). */
    private String newOrgCode(String name) {
        String base = name.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
        if (base.length() < 2) base = "ORG";
        if (base.length() > 12) base = base.substring(0, 12);
        for (int i = 0; i < 50; i++) {
            String c = base + "-" + String.format(Locale.ROOT, "%05d", RANDOM.nextInt(100_000));
            if (jdbc.queryForList("SELECT id FROM organizations WHERE code = ?", c).isEmpty()) return c;
        }
        return base + "-" + Long.toString(System.nanoTime(), 36).toUpperCase(Locale.ROOT);
    }
}
