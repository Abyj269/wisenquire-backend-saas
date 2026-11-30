package com.leads.platform.tools;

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

/** Module 21 P2 (Step 6.7): announcement banners, written in the platform console. */
@RestController
@RequestMapping("/platform/announcements")
@RequiredArgsConstructor
@Tag(name = "Platform announcements", description = "Banners for all tenants, one plan or one organization")
public class AnnouncementController {

    private static final String ADMIN = "hasAuthority('PLATFORM_ADMIN')";
    private final AnnouncementService announcements;

    @GetMapping
    @PreAuthorize(ADMIN + " or hasAuthority('PLATFORM_SUPPORT')")
    @Operation(summary = "All announcements", description = "Newest first, at most 200; live = shown right now.")
    public ResponseEntity<List<AnnouncementService.Announcement>> list() {
        return ResponseEntity.ok(announcements.list());
    }

    @PostMapping
    @PreAuthorize(ADMIN)
    @Operation(summary = "Create an announcement", description = "Body {audience ALL|PLAN|ORG, planCode (PLAN, matched on the org's subscription plan), "
            + "organizationId (ORG), severity INFO|WARN|CRITICAL, title (1-150), body (Markdown, 1-5000; HTML is removed), startsAt (default now), endsAt?, "
            + "dismissible (default true)}. Times are server time. Tenants see it within 60 s.")
    public ResponseEntity<AnnouncementService.Announcement> create(@AuthenticationPrincipal PlatformTokens.Principal me,
                                                                   @RequestBody(required = false) AnnouncementService.Request body) {
        return ResponseEntity.status(HttpStatus.CREATED).body(announcements.create(me, body));
    }

    @PutMapping("/{id}")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Change an announcement", description = "Same body as create (all fields).")
    public ResponseEntity<AnnouncementService.Announcement> update(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                                   @RequestBody(required = false) AnnouncementService.Request body) {
        return ResponseEntity.ok(announcements.update(me, id, body));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Delete an announcement")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id) {
        announcements.delete(me, id);
        return ResponseEntity.noContent().build();
    }
}
