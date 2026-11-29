package com.leads.tenant.security;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** Module 03 P2 (Step 6.4): per-organization login security options (org admin only). */
@RestController
@com.leads.audit.Audited(entity = "organization-security") // writes are audited (01 Part B item 9)
@RequestMapping("/tenant/organizations/{id}/security-settings")
@RequiredArgsConstructor
@Tag(name = "Organization security", description = "Branch IP restriction and email-code options per organization")
public class OrgSecuritySettingsController {

    private final OrgSecuritySettings settings;

    @GetMapping
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')")
    @Operation(summary = "Get the organization's login security options")
    public ResponseEntity<OrgSecuritySettings.Settings> get(@PathVariable Long id) {
        return ResponseEntity.ok(settings.get(id));
    }

    @PutMapping
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')")
    @Operation(summary = "Change the organization's login security options", description = "branchIpRestriction (default true): branches' "
            + "trusted-IP lists apply. otpForAllUsers (default false): every user gets the email code, not only trusted users. A missing field is unchanged.")
    public ResponseEntity<OrgSecuritySettings.Settings> update(@PathVariable Long id, @RequestBody(required = false) OrgSecuritySettings.SettingsUpdate body) {
        return ResponseEntity.ok(settings.update(id, body));
    }
}
