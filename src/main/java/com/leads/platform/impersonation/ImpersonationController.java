package com.leads.platform.impersonation;

import com.leads.platform.PlatformTokens;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** Module 21 P2 (Step 6.6): support sessions (impersonation) from the platform console. */
@RestController
@RequestMapping("/platform")
@RequiredArgsConstructor
@Tag(name = "Platform support sessions", description = "Time-boxed, audited access to one tenant user, read-only by default")
public class ImpersonationController {

    private static final String SUPPORT = "hasAuthority('PLATFORM_ADMIN') or hasAuthority('PLATFORM_SUPPORT')";

    private final ImpersonationService sessions;

    @PostMapping("/tenants/{orgId}/impersonate")
    @PreAuthorize(SUPPORT)
    @Operation(summary = "Open a support session", description = "Body {reason (10-500 characters, required), ticketRef, targetUserId (default: "
            + "the org's first active org admin), minutes (1-60, default 30), readOnly (default true; false needs PLATFORM_ADMIN)}. 201 with a tenant "
            + "access token for that user (no refresh token). 403 SUPPORT_ACCESS_DISABLED when the org switched support access off; 404 for an unknown "
            + "org or a user outside it. Every request made with the token is written to the org's audit log; writes in a read-only session get 403 "
            + "IMPERSONATION_READ_ONLY.")
    public ResponseEntity<ImpersonationService.Started> start(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long orgId,
                                                              @RequestBody(required = false) ImpersonationService.StartRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(sessions.start(me, orgId, body));
    }

    @PostMapping("/impersonation/{id}/end")
    @PreAuthorize(SUPPORT)
    @Operation(summary = "End a support session", description = "Support ends their own sessions, a platform admin any. The token stops working at once. 204.")
    public ResponseEntity<Void> end(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id) {
        sessions.end(me, id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/impersonation")
    @PreAuthorize(SUPPORT)
    @Operation(summary = "Support sessions", description = "Newest first, at most 100; support sees their own, a platform admin everyone's. Optional organizationId.")
    public ResponseEntity<List<ImpersonationService.SessionDto>> list(@AuthenticationPrincipal PlatformTokens.Principal me,
                                                                      @RequestParam(required = false) Long organizationId) {
        return ResponseEntity.ok(sessions.list(me, organizationId));
    }
}
