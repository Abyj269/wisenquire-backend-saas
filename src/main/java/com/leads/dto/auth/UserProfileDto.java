package com.leads.dto.auth;

import com.leads.model.enums.RoleLevel;
import lombok.*;

import java.util.List;
import java.util.Map;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class UserProfileDto {
    private boolean gettingStartedSeen;
    private Long id;
    private String email;
    private String firstName;
    private String lastName;
    private String fullName;
    private String phone;
    private Boolean isSuperAdmin;
    private Boolean isTrustedUser;
    private Long organizationId;
    private String organizationName;
    /** Module 24 (Step 8.2): the organization's slug (branding and the X-Tenant-Slug header). */
    private String organizationSlug;
    private Long roleId;
    private String roleName;
    private RoleLevel roleLevel;
    /** D14: LEVEL or OWN (display only; the server enforces). */
    private com.leads.model.enums.DataScope dataScope;
    private List<CompanyScopeDto> allowedCompanies;
    private List<BranchScopeDto> allowedBranches;
    /** Module 20 (Step 6.9a): legal documents to accept before using the app; the frontend blocks until done. */
    private List<com.leads.signup.LegalService.PendingAcceptance> pendingAcceptances;
    /** Module 20 (2026-12-07): the organization's trial (banner, Getting started, the ended-trial page); null when not in a trial. */
    private com.leads.signup.TrialStatus.TrialInfo trial;
    private Map<String, PermissionSetDto> permissions; // moduleName -> {canView, canAdd, canEdit, canDelete, canExport, canApprove, canAssign, canPrint}

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class CompanyScopeDto {
        private Long id;
        private String name;
        private String code;
        private String currency;
        private String logoUrl;
        private String timezone;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class BranchScopeDto {
        private Long id;
        private Long companyId;
        private String name;
        private String code;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class PermissionSetDto {
        private Boolean canView;
        private Boolean canAdd;
        private Boolean canEdit;
        private Boolean canDelete;
        private Boolean canExport;
        private Boolean canApprove;
        private Boolean canAssign;
        private Boolean canPrint;
    }
}
