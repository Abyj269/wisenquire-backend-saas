package com.leads.tenant.branding;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

/** Module 24 (Step 8.2): pre-login branding for /t/{slug}/login (public, no JWT). */
@RestController
@RequiredArgsConstructor
@Tag(name = "Public branding", description = "Display branding of a tenant before login")
public class PublicBrandingController {

    private final BrandingService branding;

    @GetMapping("/public/tenants/{slug}/branding")
    @Operation(summary = "A tenant's display branding", description = "Only {displayName, logoUrl, primaryColor, accentColor, loginMessage}; null fields "
            + "= the default brand. Unknown slugs, tenants without flag branding.runtime and suspended / cancelled tenants all get the same default "
            + "answer (it never tells whether a tenant exists). Cached for 5 minutes.")
    public ResponseEntity<BrandingService.Branding> branding(@PathVariable String slug) {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofMinutes(5)).cachePublic()).body(branding.forSlug(slug));
    }
}
