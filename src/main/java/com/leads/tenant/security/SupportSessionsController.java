package com.leads.tenant.security;

import com.leads.platform.impersonation.ImpersonationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Module 21 P2 (Step 6.6): the tenant's own view of platform support sessions on its organization (who, when, why,
 * read-only or not). Support access itself is switched on or off with the security settings
 * ({@code supportAccessEnabled}).
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Organization security", description = "Branch IP restriction and email-code options per organization")
public class SupportSessionsController {

    private final ImpersonationService sessions;

    @GetMapping("/tenant/organizations/{id}/support-sessions")
    @PreAuthorize("hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')")
    @Operation(summary = "Platform support sessions on this organization", description = "Newest first, at most 200. Every request made in a "
            + "session is in the audit log (entity support-session, entity id = the session id). Org admin only.")
    public ResponseEntity<List<ImpersonationService.SessionDto>> list(@PathVariable Long id) {
        return ResponseEntity.ok(sessions.forOrganization(id));
    }
}
