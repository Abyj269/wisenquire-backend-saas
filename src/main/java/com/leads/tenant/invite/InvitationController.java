package com.leads.tenant.invite;

import com.leads.config.ClientIpResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Module 03 P2 (Step 6.4): invite users by email instead of typing their password. */
@RestController
@com.leads.audit.Audited(entity = "invitation") // writes are audited (01 Part B item 9)
@RequiredArgsConstructor
@Tag(name = "Invitations", description = "Invite users by email; they set their own password")
public class InvitationController {

    private static final String CAN_INVITE = "hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION') or hasAuthority('ROLE_COMPANY') or hasAuthority('USER_MANAGEMENT:ADD')";

    private final InvitationService invitations;
    private final ClientIpResolver clientIp;

    @PostMapping("/tenant/invitations")
    @PreAuthorize(CAN_INVITE)
    @Operation(summary = "Invite a user", description = "Same role and scope rules as creating a user. The invite email (link valid 7 days) is "
            + "queued in the email outbox. A newer invitation for the same email replaces a pending one. 409 CONFLICT when the email already has an account.")
    public ResponseEntity<InvitationService.InvitationDto> invite(@RequestBody(required = false) InvitationService.InviteRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(invitations.invite(body));
    }

    @GetMapping("/tenant/invitations")
    @PreAuthorize(CAN_INVITE)
    @Operation(summary = "List invitations", description = "Newest first, at most 500. Status: PENDING, ACCEPTED, REVOKED or EXPIRED. "
            + "Company- and branch-level managers see only invitations inside their own scope.")
    public ResponseEntity<List<InvitationService.InvitationDto>> list(@RequestParam(required = false) Long organizationId) {
        return ResponseEntity.ok(invitations.list(organizationId));
    }

    @DeleteMapping("/tenant/invitations/{id}")
    @PreAuthorize(CAN_INVITE)
    @Operation(summary = "Revoke an invitation", description = "The link stops working at once. 204; 403 when the invitation is outside your companies or branches.")
    public ResponseEntity<Void> revoke(@PathVariable Long id) {
        invitations.revoke(id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/public/invitations/{token}")
    @Operation(summary = "Open an invitation (public)", description = "What the invitee sees before accepting. 400 VALIDATION_FAILED when the link is invalid, used, revoked or expired.")
    public ResponseEntity<InvitationService.InvitationView> view(@PathVariable String token, HttpServletRequest http) {
        return ResponseEntity.ok(invitations.view(token, clientIp.resolve(http)));
    }

    @PostMapping("/public/invitations/{token}")
    @Operation(summary = "Accept an invitation (public)", description = "Sets the invitee's name and password (8-128 characters) and creates the account, once. "
            + "201 with the email to sign in with; 400 for an invalid link or password; 409 when the email already has an account.")
    public ResponseEntity<Map<String, String>> accept(@PathVariable String token, @RequestBody(required = false) InvitationService.AcceptRequest body,
                                                      HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("email", invitations.accept(token, body, clientIp.resolve(http))));
    }
}
