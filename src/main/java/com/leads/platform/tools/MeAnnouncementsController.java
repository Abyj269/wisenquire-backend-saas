package com.leads.platform.tools;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Module 21 P2 (Step 6.7): the announcement banners a tenant user should see (tenant realm, any signed-in user). */
@RestController
@RequiredArgsConstructor
@Tag(name = "Me", description = "The signed-in user")
public class MeAnnouncementsController {

    private final AnnouncementService announcements;

    @GetMapping("/me/announcements")
    @Operation(summary = "Live announcements for me", description = "Everyone's, my plan's and my organization's, CRITICAL first, at most 20. "
            + "Cached 60 s per organization. The body is Markdown without HTML; render it with Angular's sanitiser.")
    public ResponseEntity<List<AnnouncementService.TenantAnnouncement>> mine() {
        return ResponseEntity.ok(announcements.forCurrentUser());
    }
}
