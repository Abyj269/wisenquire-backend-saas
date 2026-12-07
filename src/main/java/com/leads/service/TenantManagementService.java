package com.leads.service;

import com.leads.dto.tenant.*;
import com.leads.model.entity.*;
import com.leads.model.enums.RoleLevel;
import com.leads.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class TenantManagementService {
    private final TenantAccess access;
    private final DelegationPolicy delegation;

    private final OrganizationRepository orgRepo;
    private final CompanyRepository companyRepo;
    private final BranchRepository branchRepo;
    private final RoleRepository roleRepo;
    private final UserRepository userRepo;
    private final PasswordEncoder passwordEncoder;
    private final LeadSettingsService leadSettingsService;
    private final BranchTrustedIpRepository branchTrustedIpRepo;
    private final CompanyTimezones timezones;
    private final com.leads.flags.FeatureFlags flags;
    private final com.leads.entitlement.EntitlementService entitlements;
    private final com.leads.tenant.logo.LogoService logos;
    private final com.leads.tenant.branding.BrandingService branding;

    // --- Organizations ---
    @Transactional(readOnly = true)
    public List<OrganizationDto> getAllOrganizations() {
        access.superAdmin();
        return orgRepo.findAll().stream().map(this::mapOrgToDto).collect(Collectors.toList());
    }

    @Transactional
    public OrganizationDto createOrganization(OrganizationDto dto) {
        access.superAdmin();
        Organization org = Organization.builder()
                .name(dto.getName())
                .code(dto.getCode().toUpperCase())
                .slug(OrganizationSlugs.unique(dto.getCode(), orgRepo::existsBySlug))
                .subscriptionPlan(dto.getSubscriptionPlan() != null ? dto.getSubscriptionPlan() : "ENTERPRISE")
                .logoUrl(validLogo(dto.getLogoUrl()))
                .isActive(dto.getIsActive() != null ? dto.getIsActive() : true)
                .build();
        return mapOrgToDto(orgRepo.save(org));
    }

    @Transactional
    public OrganizationDto updateOrganization(Long id, OrganizationDto dto) {
        access.organizationAdmin(id);
        Organization org = orgRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Organization not found: " + id));

        org.setName(dto.getName());
        org.setCode(dto.getCode().toUpperCase());
        if (dto.getSubscriptionPlan() != null) {
            org.setSubscriptionPlan(dto.getSubscriptionPlan());
        }
        String orgLogo = keepLogo(dto.getLogoUrl(), org.getLogoUrl());
        if (!java.util.Objects.equals(orgLogo, org.getLogoUrl())) { org.setLogoKey(null); org.setLogoHash(null); }
        org.setLogoUrl(orgLogo);
        // Module 24 (Step 8.2): display branding. Absent (null) = unchanged; blank = back to the default brand.
        if (dto.getDisplayName() != null) org.setDisplayName(com.leads.tenant.branding.BrandingRules.displayName(dto.getDisplayName()));
        if (dto.getPrimaryColor() != null) org.setPrimaryColor(com.leads.tenant.branding.BrandingRules.color(dto.getPrimaryColor(), "primaryColor"));
        if (dto.getAccentColor() != null) org.setAccentColor(com.leads.tenant.branding.BrandingRules.color(dto.getAccentColor(), "accentColor"));
        if (dto.getLoginMessage() != null) org.setLoginMessage(com.leads.tenant.branding.BrandingRules.message(dto.getLoginMessage()));
        branding.evict(org.getSlug());
        if (dto.getIsActive() != null) {
            org.setIsActive(dto.getIsActive());
        }
        return mapOrgToDto(orgRepo.save(org));
    }

    @Transactional(readOnly = true)
    public OrganizationSummaryDto getOrganizationSummary(Long orgId) {
        access.organizationAdmin(orgId);
        if (!orgRepo.existsById(orgId)) {
            throw new IllegalArgumentException("Organization not found: " + orgId);
        }
        List<Company> companies = companyRepo.findByOrganizationId(orgId);
        List<Long> companyIds = companies.stream().map(Company::getId).collect(Collectors.toList());
        long branchCount = companyIds.isEmpty() ? 0 : branchRepo.findByCompanyIdIn(companyIds).size();
        long userCount = userRepo.findByOrganizationId(orgId).size();

        return OrganizationSummaryDto.builder()
                .organizationId(orgId)
                .companyCount(companies.size())
                .branchCount(branchCount)
                .userCount(userCount)
                .build();
    }

    // --- Companies ---
    @Transactional(readOnly = true)
    public List<CompanyDto> getCompaniesByOrg(Long orgId) {
        access.organization(orgId);
        return companyRepo.findByOrganizationId(orgId).stream().filter(c -> access.canCompany(access.actor(), c)).map(this::mapCompanyToDto).collect(Collectors.toList());
    }

    @Transactional
    public CompanyDto createCompany(CompanyDto dto) {
        access.organizationAdmin(dto.getOrganizationId());
        if (dto.getOrganizationId() == null) {
            throw new IllegalArgumentException("Organization ID is required");
        }
        Organization org = orgRepo.findById(dto.getOrganizationId())
                .orElseThrow(() -> new IllegalArgumentException("Organization not found: " + dto.getOrganizationId()));

        timezones.check(org.getId(), dto.getTimezone());
        // Module 03 P3 (Step 7.6): plan limit on active companies (shadow mode while billing.enforce is off).
        if (!Boolean.FALSE.equals(dto.getIsActive())) entitlements.check(org.getId(), com.leads.entitlement.Metric.COMPANIES, 1);
        Company company = Company.builder()
                .organization(org)
                .name(dto.getName())
                .code(dto.getCode().toUpperCase())
                .taxNumber(dto.getTaxNumber())
                .currency(dto.getCurrency() != null ? dto.getCurrency() : "INR")
                .logoUrl(validLogo(dto.getLogoUrl()))
                .timezone(dto.getTimezone() != null ? dto.getTimezone() : "Asia/Kolkata")
                .isActive(dto.getIsActive() != null ? dto.getIsActive() : true)
                .build();
        Company saved = companyRepo.save(company);
        leadSettingsService.seedDefaultPipeline(saved);
        leadSettingsService.seedDefaultSources(saved);
        leadSettingsService.seedDefaultLostReasons(saved);
        return mapCompanyToDto(saved);
    }

    @Transactional
    public CompanyDto updateCompany(Long id, CompanyDto dto) {
        access.companyWide(id);
        Company company = companyRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Company not found: " + id));

        company.setName(dto.getName());
        company.setCode(dto.getCode().toUpperCase());
        company.setTaxNumber(dto.getTaxNumber());
        if (dto.getCurrency() != null) {
            company.setCurrency(dto.getCurrency());
        }
        String companyLogo = keepLogo(dto.getLogoUrl(), company.getLogoUrl());
        if (!java.util.Objects.equals(companyLogo, company.getLogoUrl())) { company.setLogoKey(null); company.setLogoHash(null); }
        company.setLogoUrl(companyLogo);
        if (dto.getTimezone() != null) {
            // Only a CHANGE is checked: a legacy zone kept as it is must not block other edits.
            if (!dto.getTimezone().equals(company.getTimezone())) timezones.check(company.getOrganization().getId(), dto.getTimezone());
            company.setTimezone(dto.getTimezone());
        }
        if (dto.getIsActive() != null) {
            // Module 03 P3: switching a company back on takes a slot again (deactivating frees it: live count).
            if (dto.getIsActive() && !Boolean.TRUE.equals(company.getIsActive()))
                entitlements.check(company.getOrganization().getId(), com.leads.entitlement.Metric.COMPANIES, 1);
            company.setIsActive(dto.getIsActive());
        }
        return mapCompanyToDto(companyRepo.save(company));
    }

    /**
     * Module 08 P1 follow-up: a logo is checked when it is SAVED (PNG/JPEG data URI, size limit),
     * not only when a quotation PDF is rendered. A bad value used to save fine and then block every
     * PDF of that company with a 400. Blank = no logo.
     */
    private static String validLogo(String logo) {
        com.leads.util.InputRules.logo(logo);
        return logo == null || logo.isBlank() ? null : logo;
    }

    /**
     * Module 03 P4: the served URL of a stored logo sent back unchanged keeps the stored logo; otherwise as before (a
     * changed base64 logo replaces it and the stored copy is dropped by the caller; the migration job stores it again).
     */
    private static String keepLogo(String logo, String current) {
        return com.leads.tenant.logo.LogoService.isServedUrl(logo) ? current : validLogo(logo, current);
    }

    /** On update only a CHANGED logo is checked: an old stored value sent back unchanged must not block other edits. */
    private static String validLogo(String logo, String current) {
        return java.util.Objects.equals(logo, current) ? logo : validLogo(logo);
    }

    // --- Branches ---
    @Transactional(readOnly = true)
    public List<BranchDto> getBranchesByCompany(Long companyId) {
        access.company(companyId);
        return branchRepo.findByCompanyId(companyId).stream().filter(access::canBranch).map(this::mapBranchToDto).collect(Collectors.toList());
    }

    @Transactional
    public BranchDto createBranch(BranchDto dto) {
        access.companyWide(dto.getCompanyId());
        Company company = companyRepo.findById(dto.getCompanyId())
                .orElseThrow(() -> new IllegalArgumentException("Company not found: " + dto.getCompanyId()));
        // Module 03 P3 (Step 7.6): plan limit on active branches of the organization.
        if (!Boolean.FALSE.equals(dto.getIsActive())) entitlements.check(company.getOrganization().getId(), com.leads.entitlement.Metric.BRANCHES, 1);

        Branch branch = Branch.builder()
                .company(company)
                .name(dto.getName())
                .code(dto.getCode().toUpperCase())
                .city(dto.getCity())
                .phone(dto.getPhone())
                .email(dto.getEmail())
                .isActive(dto.getIsActive() != null ? dto.getIsActive() : true)
                .ipRestrictionEnabled(Boolean.TRUE.equals(dto.getIpRestrictionEnabled()))
                .defaultCurrency(dto.getDefaultCurrency())
                .defaultVatPercent(dto.getDefaultVatPercent())
                .logoUrl(validLogo(dto.getLogoUrl()))
                .address(dto.getAddress())
                .trnNumber(dto.getTrnNumber())
                .quotationTerms(dto.getQuotationTerms())
                .build();
        return mapBranchToDto(branchRepo.save(branch));
    }

    @Transactional
    public BranchDto updateBranch(Long id, BranchDto dto) {
        access.branch(id);
        Branch branch = branchRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Branch not found: " + id));

        branch.setName(dto.getName());
        branch.setCode(dto.getCode().toUpperCase());
        branch.setCity(dto.getCity());
        branch.setPhone(dto.getPhone());
        branch.setEmail(dto.getEmail());
        if (dto.getIsActive() != null) {
            if (dto.getIsActive() && !Boolean.TRUE.equals(branch.getIsActive()))
                entitlements.check(branch.getCompany().getOrganization().getId(), com.leads.entitlement.Metric.BRANCHES, 1);
            branch.setIsActive(dto.getIsActive());
        }
        if (dto.getIpRestrictionEnabled() != null) {
            branch.setIpRestrictionEnabled(dto.getIpRestrictionEnabled());
        }
        branch.setDefaultCurrency(dto.getDefaultCurrency());
        branch.setDefaultVatPercent(dto.getDefaultVatPercent());
        String branchLogo = keepLogo(dto.getLogoUrl(), branch.getLogoUrl());
        if (!java.util.Objects.equals(branchLogo, branch.getLogoUrl())) { branch.setLogoKey(null); branch.setLogoHash(null); }
        branch.setLogoUrl(branchLogo);
        branch.setAddress(dto.getAddress());
        branch.setTrnNumber(dto.getTrnNumber());
        branch.setQuotationTerms(dto.getQuotationTerms());
        return mapBranchToDto(branchRepo.save(branch));
    }

    /**
     * "Delete Branch" is a soft delete (isActive=false/true) - branches are
     * referenced by leads, customers, users, WhatsApp configs and more, so a
     * hard DELETE would either cascade-destroy that history or fail on FK
     * constraints. An inactive branch drops out of active lists and can no
     * longer receive new leads/logins, but its data is preserved and this
     * is reversible via the same method with active=true.
     * <p>
     * Deliberately does NOT go through access.branch(id) - that helper
     * rejects any already-inactive branch outright (by design, for normal
     * operational access), which would make reactivating one impossible.
     * access.company() + canBranch() give the same authorization check
     * without that one-way-door trap.
     */
    @Transactional
    public BranchDto setBranchActive(Long id, boolean active) {
        // Module 03 P1: missing and out-of-scope branches answer the same (D12 flag), via TenantAccess.
        Branch branch = access.find(Branch.class, id);
        access.company(branch.getCompany().getId());
        if (!access.canBranch(branch)) {
            throw new com.leads.exception.ScopeDeniedException("This record is outside your permitted scope.");
        }
        // Module 03 P3 (Step 7.6): re-activating takes a slot again (deactivating frees it: the limit is a live count).
        if (active && !Boolean.TRUE.equals(branch.getIsActive()))
            entitlements.check(branch.getCompany().getOrganization().getId(), com.leads.entitlement.Metric.BRANCHES, 1);
        branch.setIsActive(active);
        return mapBranchToDto(branchRepo.save(branch));
    }

    // --- Branch trusted IPs ---
    @Transactional(readOnly = true)
    public List<BranchTrustedIpDto> getTrustedIpsForBranch(Long branchId) {
        access.branch(branchId);
        return branchTrustedIpRepo.findByBranchIdOrderByIdAsc(branchId).stream()
                .map(this::mapTrustedIpToDto).collect(Collectors.toList());
    }

    @Transactional
    public BranchTrustedIpDto addTrustedIp(BranchTrustedIpUpsertRequest req) {
        access.branch(req.getBranchId());
        Branch branch = branchRepo.findById(req.getBranchId())
                .orElseThrow(() -> new IllegalArgumentException("Branch not found: " + req.getBranchId()));

        BranchTrustedIp entry = BranchTrustedIp.builder()
                .branch(branch)
                .ipAddress(req.getIpAddress().trim())
                .label(req.getLabel())
                .isActive(req.getIsActive() != null ? req.getIsActive() : true)
                .build();
        return mapTrustedIpToDto(branchTrustedIpRepo.save(entry));
    }

    @Transactional
    public void deleteTrustedIp(Long id) {
        access.record(com.leads.model.entity.BranchTrustedIp.class, id);
        if (!branchTrustedIpRepo.existsById(id)) {
            throw new IllegalArgumentException("Trusted IP entry not found: " + id);
        }
        branchTrustedIpRepo.deleteById(id);
    }

    public BranchTrustedIpDto mapTrustedIpToDto(BranchTrustedIp e) {
        return BranchTrustedIpDto.builder()
                .id(e.getId())
                .branchId(e.getBranch().getId())
                .branchName(e.getBranch().getName())
                .ipAddress(e.getIpAddress())
                .label(e.getLabel())
                .isActive(e.getIsActive())
                .createdAt(e.getCreatedAt())
                .build();
    }

    // --- Roles & Permissions ---
    @Transactional(readOnly = true)
    public List<RoleDto> getRolesByOrg(Long orgId) {
        access.organization(orgId);
        return roleRepo.findByOrganizationId(orgId).stream().map(this::mapRoleToDto).collect(Collectors.toList());
    }

    @Transactional
    public RoleDto createRole(RoleDto dto) {
        delegation.role(dto.getOrganizationId(), dto.getRoleLevel(), dto.getPermissions(), null, dto.getDataScope());
        Organization org = dto.getOrganizationId() != null ? orgRepo.findById(dto.getOrganizationId()).orElse(null) : null;

        Role role = Role.builder()
                .organization(org)
                .roleName(dto.getRoleName())
                .roleLevel(dto.getRoleLevel())
                .description(dto.getDescription())
                .isSystemRole(false)
                .dataScope(dto.getDataScope() != null ? dto.getDataScope() : com.leads.model.enums.DataScope.LEVEL)
                .build();

        if (dto.getPermissions() != null) {
            List<RolePermission> permissions = new ArrayList<>();
            for (RolePermissionDto pDto : dto.getPermissions()) {
                RolePermission p = RolePermission.builder()
                        .role(role)
                        .moduleName(pDto.getModuleName())
                        .canView(Boolean.TRUE.equals(pDto.getCanView()))
                        .canAdd(Boolean.TRUE.equals(pDto.getCanAdd()))
                        .canEdit(Boolean.TRUE.equals(pDto.getCanEdit()))
                        .canDelete(Boolean.TRUE.equals(pDto.getCanDelete()))
                        .canExport(Boolean.TRUE.equals(pDto.getCanExport()))
                        .canApprove(Boolean.TRUE.equals(pDto.getCanApprove()))
                        .canAssign(Boolean.TRUE.equals(pDto.getCanAssign()))
                        .canPrint(Boolean.TRUE.equals(pDto.getCanPrint()))
                        .build();
                permissions.add(p);
            }
            role.setPermissions(permissions);
        }

        return mapRoleToDto(roleRepo.save(role));
    }

    @Transactional
    public RoleDto updateRole(Long id, RoleDto dto) {
        Role role = access.find(Role.class, id);
        // Scope first (module 03 P1): another org's role is refused before anything is read from it.
        if (role.getOrganization() != null) access.organization(role.getOrganization().getId());

        delegation.role(role.getOrganization() != null ? role.getOrganization().getId() : null, dto.getRoleLevel() != null ? dto.getRoleLevel() : role.getRoleLevel(), dto.getPermissions(), role, dto.getDataScope());
        role.setRoleName(dto.getRoleName());
        role.setDescription(dto.getDescription());
        // A seeded system role's level is load-bearing for permission checks
        // elsewhere (ROLE_SUPER_ADMIN, etc.) — everything else about it stays
        // editable, but its level doesn't.
        if (!Boolean.TRUE.equals(role.getIsSystemRole()) && dto.getRoleLevel() != null) {
            role.setRoleLevel(dto.getRoleLevel());
        }
        if (!Boolean.TRUE.equals(role.getIsSystemRole()) && dto.getDataScope() != null) {
            role.setDataScope(dto.getDataScope());
        }

        if (dto.getPermissions() != null) {
            role.getPermissions().clear();
            for (RolePermissionDto pDto : dto.getPermissions()) {
                role.getPermissions().add(RolePermission.builder()
                        .role(role)
                        .moduleName(pDto.getModuleName())
                        .canView(Boolean.TRUE.equals(pDto.getCanView()))
                        .canAdd(Boolean.TRUE.equals(pDto.getCanAdd()))
                        .canEdit(Boolean.TRUE.equals(pDto.getCanEdit()))
                        .canDelete(Boolean.TRUE.equals(pDto.getCanDelete()))
                        .canExport(Boolean.TRUE.equals(pDto.getCanExport()))
                        .canApprove(Boolean.TRUE.equals(pDto.getCanApprove()))
                        .canAssign(Boolean.TRUE.equals(pDto.getCanAssign()))
                        .canPrint(Boolean.TRUE.equals(pDto.getCanPrint()))
                        .build());
            }
        }

        roleRepo.saveAndFlush(role);
        userRepo.revokeSessionsForRole(id);
        ActorMemo.clear(); // the caller may hold this role
        return mapRoleToDto(role);
    }

    // --- Users ---
    @Transactional(readOnly = true)
    public List<UserDto> getUsersByOrg(Long orgId) {
        access.organizationAdmin(orgId);
        return userRepo.findByOrganizationId(orgId).stream().map(this::mapUserToDto).map(this::forCaller).collect(Collectors.toList());
    }

    /** Module 03 P1: a role for a user, loaded through TenantAccess (missing and foreign look the same). */
    private Role scopedRole(Long roleId) {
        Role role = access.find(Role.class, roleId);
        if (role.getOrganization() != null && !access.isSuper(access.actor())) access.organization(role.getOrganization().getId());
        return role;
    }

    /**
     * Module 03 P1: callers without user-management rights (assignment pickers: agents, managers with
     * LEADS:VIEW, automation builders) get only what a picker needs: id, names, role name, active.
     * Email, phone, super-admin and scope stay with ORG admins, the super admin and USER_MANAGEMENT:VIEW.
     */
    private UserDto forCaller(UserDto full) {
        if (canSeeFullUsers()) return full;
        return UserDto.builder().id(full.getId()).firstName(full.getFirstName()).lastName(full.getLastName())
                .fullName(full.getFullName()).roleName(full.getRoleName()).isActive(full.getIsActive()).build();
    }

    private boolean canSeeFullUsers() {
        User actor = access.actor();
        if (access.isSuper(actor) || actor.getRole().getRoleLevel() == RoleLevel.ORGANIZATION) return true;
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream().anyMatch(a -> a.getAuthority().equals("USER_MANAGEMENT:VIEW"));
    }

    @Transactional(readOnly = true)
    public List<UserDto> getUsersByCompany(Long companyId) {
        access.company(companyId);
        // A BRANCH-level caller (e.g. a Branch Manager role granted
        // USER_MANAGEMENT:VIEW) must only see their own branch's team, not
        // every user across the whole company - this previously returned
        // every user with access to the company regardless of branch.
        List<Long> permittedBranches = access.branchIds();
        return userRepo.findByAllowedCompanyId(companyId).stream()
                .filter(u -> permittedBranches == null
                        || u.getAllowedBranches().stream().anyMatch(b -> permittedBranches.contains(b.getId())))
                .map(this::mapUserToDto).map(this::forCaller).collect(Collectors.toList());
    }

    @Transactional
    /**
     * One email = one account on the whole platform (users.email is unique, case-insensitive). Says so clearly
     * (409, like sign-up and invitations) instead of failing on the database's unique key.
     */
    private void requireUnusedEmail(String email, Long exceptUserId) {
        if (email == null || email.isBlank()) return;
        userRepo.findByEmail(email.trim())
                .filter(other -> exceptUserId == null || !other.getId().equals(exceptUserId))
                .ifPresent(other -> { throw new com.leads.exception.ApiException(com.leads.exception.ErrorCode.CONFLICT,
                        "This email already has an account."); });
    }

    public UserDto createUser(UserCreateRequest req) {
        // Scope first (module 03 P1): the target organization, then the role, before anything else.
        if (!access.isSuper(access.actor())) access.organization(req.getOrganizationId());
        Organization org = req.getOrganizationId() != null ? orgRepo.findById(req.getOrganizationId()).orElse(null) : null;
        // Module 03 P2: with tenant.invites_only on, users of the org join by invitation (they set their own
        // password); the super admin may still create users directly (platform migrations).
        if (org != null && !access.isSuper(access.actor()) && flags.isOn(com.leads.flags.FeatureFlag.TENANT_INVITES_ONLY, org.getId()))
            throw new com.leads.exception.ApiException(com.leads.exception.ErrorCode.VALIDATION_FAILED,
                    "Users of this organization join by invitation. Use Invite user instead.");
        // Module 20: a flagged trial organization has at most 3 users (no-op for everyone else).
        if (org != null) entitlements.check(org.getId(), com.leads.entitlement.Metric.USERS, 1);
        Role role = scopedRole(req.getRoleId());

        Set<Company> companies = new LinkedHashSet<>();
        if (req.getAllowedCompanyIds() != null) {
            companies.addAll(companyRepo.findAllById(req.getAllowedCompanyIds()));
        }

        Set<Branch> branches = new LinkedHashSet<>();
        if (req.getAllowedBranchIds() != null) {
            branches.addAll(branchRepo.findAllById(req.getAllowedBranchIds()));
        }

        validateScopeIds(req.getAllowedCompanyIds(), req.getAllowedBranchIds(), companies, branches);
        delegation.user(req.getOrganizationId(), role, req.getIsSuperAdmin(), companies, branches, null);
        requireUnusedEmail(req.getEmail(), null);
        User user = User.builder()
                .organization(org)
                .role(role)
                .email(req.getEmail())
                .password(passwordEncoder.encode(req.getPassword()))
                .firstName(req.getFirstName())
                .lastName(req.getLastName())
                .phone(req.getPhone())
                .isSuperAdmin(Boolean.TRUE.equals(req.getIsSuperAdmin()) || role.getRoleLevel() == RoleLevel.SUPER_ADMIN)
                .isActive(req.getIsActive() != null ? req.getIsActive() : true)
                .isTrustedUser(Boolean.TRUE.equals(req.getIsTrustedUser()))
                .allowedCompanies(companies)
                .allowedBranches(branches)
                .build();

        return mapUserToDto(userRepo.save(user));
    }

    @Transactional
    public UserDto updateUser(Long id, UserUpdateRequest req) {
        // Scope first (module 03 P1): the target user's organization is checked before the role or
        // the scope mappings are loaded. Missing and foreign users get the same answer (D12 flag).
        User user = access.find(User.class, id);
        if (!access.isSuper(access.actor())) {
            if (user.getOrganization() == null) throw new com.leads.exception.ScopeDeniedException("This record is outside your permitted scope.");
            access.organization(user.getOrganization().getId());
            // ...and where the user is NOW, not only where the request moves them: a company manager
            // must not pull a user out of another company (or a branch manager out of another branch).
            User actor = access.actor();
            if (user.getAllowedCompanies().stream().anyMatch(c -> !access.canCompany(actor, c))
                    || user.getAllowedBranches().stream().anyMatch(b -> !access.canBranch(b))) {
                throw new com.leads.exception.ScopeDeniedException("This record is outside your permitted scope.");
            }
        }
        Role role = scopedRole(req.getRoleId());

        Set<Company> companies = new LinkedHashSet<>();
        if (req.getAllowedCompanyIds() != null) {
            companies.addAll(companyRepo.findAllById(req.getAllowedCompanyIds()));
        }

        Set<Branch> branches = new LinkedHashSet<>();
        if (req.getAllowedBranchIds() != null) {
            branches.addAll(branchRepo.findAllById(req.getAllowedBranchIds()));
        }

        validateScopeIds(req.getAllowedCompanyIds(), req.getAllowedBranchIds(), companies, branches);
        delegation.user(user.getOrganization() != null ? user.getOrganization().getId() : null, role, req.getIsSuperAdmin(), companies, branches, user);
        if (access.isSuper(user) && (!Boolean.TRUE.equals(req.getIsSuperAdmin()) && role.getRoleLevel()!=RoleLevel.SUPER_ADMIN || Boolean.FALSE.equals(req.getIsActive()))) {
            throw new IllegalArgumentException("Platform administrators must remain active; use a separate secured administrator lifecycle procedure.");
        }
        requireUnusedEmail(req.getEmail(), user.getId());
        user.setRole(role);
        user.setFirstName(req.getFirstName());
        user.setLastName(req.getLastName());
        user.setEmail(req.getEmail());
        user.setPhone(req.getPhone());
        user.setIsSuperAdmin(Boolean.TRUE.equals(req.getIsSuperAdmin()) || role.getRoleLevel() == RoleLevel.SUPER_ADMIN);
        if (req.getIsActive() != null) {
            // Module 03 P3 (Step 7.6): a user switched back on counts against the plan's user limit again.
            if (req.getIsActive() && !Boolean.TRUE.equals(user.getIsActive()) && user.getOrganization() != null)
                entitlements.check(user.getOrganization().getId(), com.leads.entitlement.Metric.USERS, 1);
            user.setIsActive(req.getIsActive());
        }
        if (req.getIsTrustedUser() != null) {
            user.setIsTrustedUser(req.getIsTrustedUser());
        }
        if (req.getPassword() != null && !req.getPassword().isBlank()) {
            user.setPassword(passwordEncoder.encode(req.getPassword()));
        }

        user.setSessionVersion(user.getSessionVersion()+1);
        ActorMemo.clear(); // an admin may be editing themselves: the next actor() re-reads (01 Part B item 1)
        user.setAllowedCompanies(companies);
        user.setAllowedBranches(branches);

        return mapUserToDto(userRepo.save(user));
    }

    private void validateScopeIds(List<Long> companyIds, List<Long> branchIds, Set<Company> companies, Set<Branch> branches) {
        if ((companyIds != null && new java.util.HashSet<>(companyIds).size()!=companies.size()) || (branchIds != null && new java.util.HashSet<>(branchIds).size()!=branches.size())) throw new IllegalArgumentException("Unknown company or branch in user scope.");
    }

    public OrganizationDto mapOrgToDto(Organization o) {
        return OrganizationDto.builder()
                .id(o.getId())
                .name(o.getName())
                .code(o.getCode())
                .slug(o.getSlug())
                .displayName(o.getDisplayName())
                .primaryColor(o.getPrimaryColor())
                .accentColor(o.getAccentColor())
                .loginMessage(o.getLoginMessage())
                .subscriptionPlan(o.getSubscriptionPlan())
                .logoUrl(logos.display(com.leads.tenant.logo.LogoService.Kind.ORGANIZATION, o.getId(), o.getId(), o.getLogoUrl(), o.getLogoKey(), o.getLogoHash()))
                .isActive(o.getIsActive())
                .createdAt(o.getCreatedAt())
                .build();
    }

    public CompanyDto mapCompanyToDto(Company c) {
        return CompanyDto.builder()
                .id(c.getId())
                .organizationId(c.getOrganization().getId())
                .organizationName(c.getOrganization().getName())
                .name(c.getName())
                .code(c.getCode())
                .taxNumber(c.getTaxNumber())
                .currency(c.getCurrency())
                .logoUrl(logos.display(com.leads.tenant.logo.LogoService.Kind.COMPANY, c.getId(), c.getOrganization().getId(), c.getLogoUrl(), c.getLogoKey(), c.getLogoHash()))
                .timezone(c.getTimezone())
                .isActive(c.getIsActive())
                .createdAt(c.getCreatedAt())
                .build();
    }

    public BranchDto mapBranchToDto(Branch b) {
        return BranchDto.builder()
                .id(b.getId())
                .companyId(b.getCompany().getId())
                .companyName(b.getCompany().getName())
                .name(b.getName())
                .code(b.getCode())
                .city(b.getCity())
                .phone(b.getPhone())
                .email(b.getEmail())
                .isActive(b.getIsActive())
                .ipRestrictionEnabled(b.getIpRestrictionEnabled())
                .defaultCurrency(b.getDefaultCurrency())
                .defaultVatPercent(b.getDefaultVatPercent())
                .logoUrl(logos.display(com.leads.tenant.logo.LogoService.Kind.BRANCH, b.getId(), b.getCompany().getOrganization().getId(), b.getLogoUrl(), b.getLogoKey(), b.getLogoHash()))
                .address(b.getAddress())
                .trnNumber(b.getTrnNumber())
                .quotationTerms(b.getQuotationTerms())
                .createdAt(b.getCreatedAt())
                .build();
    }

    public RoleDto mapRoleToDto(Role r) {
        List<RolePermissionDto> pList = r.getPermissions().stream()
                .map(p -> RolePermissionDto.builder()
                        .id(p.getId())
                        .moduleName(p.getModuleName())
                        .canView(p.getCanView())
                        .canAdd(p.getCanAdd())
                        .canEdit(p.getCanEdit())
                        .canDelete(p.getCanDelete())
                        .canExport(p.getCanExport())
                        .canApprove(p.getCanApprove())
                        .canAssign(p.getCanAssign())
                        .canPrint(p.getCanPrint())
                        .build())
                .collect(Collectors.toList());

        return RoleDto.builder()
                .id(r.getId())
                .organizationId(r.getOrganization() != null ? r.getOrganization().getId() : null)
                .organizationName(r.getOrganization() != null ? r.getOrganization().getName() : "Global")
                .roleName(r.getRoleName())
                .roleLevel(r.getRoleLevel())
                .description(r.getDescription())
                .isSystemRole(r.getIsSystemRole())
                .dataScope(r.getDataScope() == null ? com.leads.model.enums.DataScope.LEVEL : r.getDataScope())
                .permissions(pList)
                .build();
    }

    public UserDto mapUserToDto(User u) {
        return UserDto.builder()
                .id(u.getId())
                .organizationId(u.getOrganization() != null ? u.getOrganization().getId() : null)
                .organizationName(u.getOrganization() != null ? u.getOrganization().getName() : "Global")
                .roleId(u.getRole().getId())
                .roleName(u.getRole().getRoleName())
                .roleLevel(u.getRole().getRoleLevel())
                .email(u.getEmail())
                .firstName(u.getFirstName())
                .lastName(u.getLastName())
                .fullName(u.getFullName())
                .phone(u.getPhone())
                .isSuperAdmin(u.getIsSuperAdmin())
                .isActive(u.getIsActive())
                .isTrustedUser(u.getIsTrustedUser())
                .allowedCompanyIds(u.getAllowedCompanies().stream().map(Company::getId).collect(Collectors.toList()))
                .allowedCompanyNames(u.getAllowedCompanies().stream().map(Company::getName).collect(Collectors.toList()))
                .allowedBranchIds(u.getAllowedBranches().stream().map(Branch::getId).collect(Collectors.toList()))
                .allowedBranchNames(u.getAllowedBranches().stream().map(Branch::getName).collect(Collectors.toList()))
                .createdAt(u.getCreatedAt())
                .build();
    }
}
