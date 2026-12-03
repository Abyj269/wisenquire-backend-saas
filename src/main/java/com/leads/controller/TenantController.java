package com.leads.controller;

import com.leads.dto.tenant.*;
import com.leads.service.TenantManagementService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@com.leads.audit.Audited(entity = "tenant") // 01 Part B item 9: writes are audited
@RequestMapping("/tenant")
@RequiredArgsConstructor
@Tag(name = "Tenant & 4-Tier RBAC Management", description = "Endpoints for Organizations, Companies, Branches, Roles, and User Scoping")
public class TenantController {

    private final TenantManagementService tenantService;
    private final com.leads.tenant.logo.LogoService logos;
    private final com.leads.tenant.reference.TenantReferenceData referenceData;
    private final com.leads.tenant.audit.TenantAuditService audit;

    // ---- Module 24 (Step 8.2): the organization's own audit log (read only)
    @GetMapping("/audit")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')")
    @Operation(summary = "The organization's audit log", description = "Org admins only, own organization. Newest first; from / to are days in the "
            + "organization's timezone (returned as timezone); action (contains), outcome (SUCCESS|DENIED|FAILED), actorUserId; page, size (max 100). "
            + "Request bodies were masked when recorded.")
    public ResponseEntity<com.leads.tenant.audit.TenantAuditService.Page> audit(@RequestParam Long organizationId,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate to,
            @RequestParam(required = false) String action, @RequestParam(required = false) String outcome, @RequestParam(required = false) Long actorUserId,
            @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        return ResponseEntity.ok(audit.list(organizationId, from, to, action, outcome, actorUserId, page, size));
    }

    private static final String LOGO_DOC = "Multipart field 'file': PNG or JPEG (checked by content), at most 400 KB. Stored in object storage and served at "
            + "public/logos/{kind}/{id}?v={hash}; also kept as before in logoUrl while the old format is phased out. 404 FEATURE_DISABLED while flag "
            + "tenant.logo_storage is off for the organization. Same access as editing the record.";

    // ---- Module 03 P4 (Step 8.1): logos in object storage
    @PostMapping(value = "/organizations/{id}/logo", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')")
    @Operation(summary = "Upload the organization logo", description = LOGO_DOC)
    public ResponseEntity<java.util.Map<String, Object>> organizationLogo(@PathVariable Long id, @RequestParam("file") org.springframework.web.multipart.MultipartFile file) throws java.io.IOException {
        return ResponseEntity.ok(logos.upload(com.leads.tenant.logo.LogoService.Kind.ORGANIZATION, id, file.getBytes()));
    }

    @DeleteMapping("/organizations/{id}/logo")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')")
    @Operation(summary = "Remove the organization logo")
    public ResponseEntity<Void> deleteOrganizationLogo(@PathVariable Long id) {
        logos.delete(com.leads.tenant.logo.LogoService.Kind.ORGANIZATION, id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/companies/{id}/logo", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('COMPANY_BRANCH_SETTINGS:EDIT')")
    @Operation(summary = "Upload a company logo", description = LOGO_DOC)
    public ResponseEntity<java.util.Map<String, Object>> companyLogo(@PathVariable Long id, @RequestParam("file") org.springframework.web.multipart.MultipartFile file) throws java.io.IOException {
        return ResponseEntity.ok(logos.upload(com.leads.tenant.logo.LogoService.Kind.COMPANY, id, file.getBytes()));
    }

    @DeleteMapping("/companies/{id}/logo")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('COMPANY_BRANCH_SETTINGS:EDIT')")
    @Operation(summary = "Remove a company logo")
    public ResponseEntity<Void> deleteCompanyLogo(@PathVariable Long id) {
        logos.delete(com.leads.tenant.logo.LogoService.Kind.COMPANY, id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(value = "/branches/{id}/logo", consumes = org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('COMPANY_BRANCH_SETTINGS:EDIT')")
    @Operation(summary = "Upload a branch logo (quotation PDF letterhead)", description = LOGO_DOC)
    public ResponseEntity<java.util.Map<String, Object>> branchLogo(@PathVariable Long id, @RequestParam("file") org.springframework.web.multipart.MultipartFile file) throws java.io.IOException {
        return ResponseEntity.ok(logos.upload(com.leads.tenant.logo.LogoService.Kind.BRANCH, id, file.getBytes()));
    }

    @DeleteMapping("/branches/{id}/logo")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('COMPANY_BRANCH_SETTINGS:EDIT')")
    @Operation(summary = "Remove a branch logo")
    public ResponseEntity<Void> deleteBranchLogo(@PathVariable Long id) {
        logos.delete(com.leads.tenant.logo.LogoService.Kind.BRANCH, id);
        return ResponseEntity.noContent().build();
    }

    // ---- Module 03 P4 (Step 8.1): currency and timezone lists from the server
    @GetMapping("/reference-data")
    @Operation(summary = "Currencies, timezones and the organization's defaults", description = "Currencies (INR and AED first), the 7 year-1 "
            + "timezones (D15) and the defaults for a new company: currency from the billing country (IN -> INR, AE -> AED), timezone Asia/Kolkata "
            + "(Asia/Dubai for AE). Any signed-in user of the organization.")
    public ResponseEntity<com.leads.tenant.reference.TenantReferenceData.Reference> referenceData(@RequestParam(required = false) Long organizationId) {
        return ResponseEntity.ok(referenceData.forOrganization(organizationId));
    }

    // --- Organizations ---
    @GetMapping("/organizations")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    @Operation(summary = "Get All Organizations (Super Admin)")
    public ResponseEntity<List<OrganizationDto>> getOrganizations() {
        return ResponseEntity.ok(tenantService.getAllOrganizations());
    }

    @PostMapping("/organizations")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN')")
    @Operation(summary = "Create Organization (Super Admin)")
    public ResponseEntity<OrganizationDto> createOrganization(@Valid @RequestBody OrganizationDto dto) {
        return ResponseEntity.ok(tenantService.createOrganization(dto));
    }

    @PutMapping("/organizations/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')")
    @Operation(summary = "Update Organization Details")
    public ResponseEntity<OrganizationDto> updateOrganization(@PathVariable Long id, @Valid @RequestBody OrganizationDto dto) {
        return ResponseEntity.ok(tenantService.updateOrganization(id, dto));
    }

    @GetMapping("/organizations/{id}/summary")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('COMPANY_BRANCH_SETTINGS:VIEW')")
    @Operation(summary = "Get Organization Summary (companies, branches, users counts)")
    public ResponseEntity<OrganizationSummaryDto> getOrganizationSummary(@PathVariable Long id) {
        return ResponseEntity.ok(tenantService.getOrganizationSummary(id));
    }

    // --- Companies ---
    @GetMapping("/companies")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('COMPANY_BRANCH_SETTINGS:VIEW')")
    @Operation(summary = "Get Companies by Organization")
    public ResponseEntity<List<CompanyDto>> getCompanies(@RequestParam Long organizationId) {
        return ResponseEntity.ok(tenantService.getCompaniesByOrg(organizationId));
    }

    @PostMapping("/companies")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('COMPANY_BRANCH_SETTINGS:ADD')")
    @Operation(summary = "Create Company", description = "With flag tenant.timezone_allowlist on for the org, a new or changed timezone must be one of Asia/Kolkata, Asia/Dubai, Asia/Muscat, Asia/Riyadh, Asia/Qatar, Asia/Bahrain, Asia/Kuwait (400 VALIDATION_FAILED, details.allowed).")
    public ResponseEntity<CompanyDto> createCompany(@Valid @RequestBody CompanyDto dto) {
        return ResponseEntity.ok(tenantService.createCompany(dto));
    }

    @PutMapping("/companies/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('COMPANY_BRANCH_SETTINGS:EDIT')")
    @Operation(summary = "Update Company Details", description = "With flag tenant.timezone_allowlist on for the org, a new or changed timezone must be one of Asia/Kolkata, Asia/Dubai, Asia/Muscat, Asia/Riyadh, Asia/Qatar, Asia/Bahrain, Asia/Kuwait (400 VALIDATION_FAILED, details.allowed). An unchanged legacy zone is accepted.")
    public ResponseEntity<CompanyDto> updateCompany(@PathVariable Long id, @Valid @RequestBody CompanyDto dto) {
        return ResponseEntity.ok(tenantService.updateCompany(id, dto));
    }

    // --- Branches ---
    @GetMapping("/branches")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('COMPANY_BRANCH_SETTINGS:VIEW') or hasAuthority('LEADS:VIEW')")
    @Operation(summary = "Get Branches by Company")
    public ResponseEntity<List<BranchDto>> getBranches(@RequestParam Long companyId) {
        return ResponseEntity.ok(tenantService.getBranchesByCompany(companyId));
    }

    @PostMapping("/branches")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('COMPANY_BRANCH_SETTINGS:ADD')")
    @Operation(summary = "Create Branch")
    public ResponseEntity<BranchDto> createBranch(@Valid @RequestBody BranchDto dto) {
        return ResponseEntity.ok(tenantService.createBranch(dto));
    }

    @PutMapping("/branches/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('COMPANY_BRANCH_SETTINGS:EDIT')")
    @Operation(summary = "Update Branch Details")
    public ResponseEntity<BranchDto> updateBranch(@PathVariable Long id, @Valid @RequestBody BranchDto dto) {
        return ResponseEntity.ok(tenantService.updateBranch(id, dto));
    }

    @DeleteMapping("/branches/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('COMPANY_BRANCH_SETTINGS:DELETE')")
    @Operation(summary = "Delete Branch", description = "Soft-deletes a branch (marks it inactive) - see TenantManagementService.setBranchActive for why this isn't a hard delete.")
    public ResponseEntity<BranchDto> deleteBranch(@PathVariable Long id) {
        return ResponseEntity.ok(tenantService.setBranchActive(id, false));
    }

    @PutMapping("/branches/{id}/reactivate")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('COMPANY_BRANCH_SETTINGS:EDIT')")
    @Operation(summary = "Reactivate a previously deleted Branch")
    public ResponseEntity<BranchDto> reactivateBranch(@PathVariable Long id) {
        return ResponseEntity.ok(tenantService.setBranchActive(id, true));
    }

    // --- Branch trusted IPs (login access control) ---
    @GetMapping("/branches/{branchId}/trusted-ips")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('COMPANY_BRANCH_SETTINGS:VIEW')")
    @Operation(summary = "List Trusted Login IPs for a Branch")
    public ResponseEntity<List<BranchTrustedIpDto>> getTrustedIps(@PathVariable Long branchId) {
        return ResponseEntity.ok(tenantService.getTrustedIpsForBranch(branchId));
    }

    @PostMapping("/branches/trusted-ips")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('COMPANY_BRANCH_SETTINGS:EDIT')")
    @Operation(summary = "Add a Trusted Login IP to a Branch")
    public ResponseEntity<BranchTrustedIpDto> addTrustedIp(@Valid @RequestBody BranchTrustedIpUpsertRequest req) {
        return ResponseEntity.ok(tenantService.addTrustedIp(req));
    }

    @DeleteMapping("/branches/trusted-ips/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('COMPANY_BRANCH_SETTINGS:EDIT')")
    @Operation(summary = "Remove a Trusted Login IP from a Branch")
    public ResponseEntity<Void> deleteTrustedIp(@PathVariable Long id) {
        tenantService.deleteTrustedIp(id);
        return ResponseEntity.noContent().build();
    }

    // --- Roles ---
    @GetMapping("/roles")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_PERMISSION_MANAGEMENT:VIEW')")
    @Operation(summary = "Get Roles by Organization")
    public ResponseEntity<List<RoleDto>> getRoles(@RequestParam Long organizationId) {
        return ResponseEntity.ok(tenantService.getRolesByOrg(organizationId));
    }

    @PostMapping("/roles")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_PERMISSION_MANAGEMENT:ADD')")
    @Operation(summary = "Create Role with Minute Permissions", description = "dataScope (LEVEL or OWN) is writable: null on create = LEVEL, null on update = unchanged. A caller whose own role is OWN may only create or edit OWN roles (403).")
    public ResponseEntity<RoleDto> createRole(@Valid @RequestBody RoleDto dto) {
        return ResponseEntity.ok(tenantService.createRole(dto));
    }

    @PutMapping("/roles/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_PERMISSION_MANAGEMENT:EDIT')")
    @Operation(summary = "Update Role Details & Permissions", description = "dataScope (LEVEL or OWN) is writable: null on create = LEVEL, null on update = unchanged. A caller whose own role is OWN may only create or edit OWN roles (403).")
    public ResponseEntity<RoleDto> updateRole(@PathVariable Long id, @Valid @RequestBody RoleDto dto) {
        return ResponseEntity.ok(tenantService.updateRole(id, dto));
    }

    // --- Users ---
    @GetMapping("/users")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('USER_MANAGEMENT:VIEW') or hasAuthority('LEADS:VIEW') or hasAuthority('WHATSAPP_AUTOMATIONS:ADD') or hasAuthority('WHATSAPP_AUTOMATIONS:EDIT')")
    @Operation(summary = "Get Users by Company or Org", description = "Callers without user-management rights (not ORG level, not super admin, no USER_MANAGEMENT:VIEW) get a slim user: id, firstName, lastName, fullName, roleName, isActive.")
    public ResponseEntity<List<UserDto>> getUsers(@RequestParam(required = false) Long organizationId, @RequestParam(required = false) Long companyId) {
        if (companyId != null) {
            return ResponseEntity.ok(tenantService.getUsersByCompany(companyId));
        }
        return ResponseEntity.ok(tenantService.getUsersByOrg(organizationId));
    }

    @PostMapping("/users")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('USER_MANAGEMENT:ADD')")
    @Operation(summary = "Create User with Company & Branch Mappings")
    public ResponseEntity<UserDto> createUser(@Valid @RequestBody UserCreateRequest req) {
        return ResponseEntity.ok(tenantService.createUser(req));
    }

    @PutMapping("/users/{id}")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('USER_MANAGEMENT:EDIT')")
    @Operation(summary = "Update User Details, Role, & Scoping", description = "The caller must have the user's organization and all of the user's current companies and branches in scope, as well as the requested ones (403 otherwise).")
    public ResponseEntity<UserDto> updateUser(@PathVariable Long id, @Valid @RequestBody UserUpdateRequest req) {
        return ResponseEntity.ok(tenantService.updateUser(id, req));
    }
}
