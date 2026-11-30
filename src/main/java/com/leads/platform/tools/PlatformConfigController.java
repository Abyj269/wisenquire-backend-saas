package com.leads.platform.tools;

import com.leads.platform.PlatformTokens;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Module 21 P2 (Step 6.7): feature flags (D13 write API) and AI rates (module 18) in the platform console. */
@RestController
@RequestMapping("/platform")
@RequiredArgsConstructor
@Tag(name = "Platform configuration", description = "Feature flags and AI model rates")
public class PlatformConfigController {

    private static final String ADMIN = "hasAuthority('PLATFORM_ADMIN')";
    private final PlatformConfigService config;

    @GetMapping("/feature-flags")
    @PreAuthorize(ADMIN + " or hasAuthority('PLATFORM_SUPPORT')")
    @Operation(summary = "All flags", description = "Code-owned list with the global default and every org override.")
    public ResponseEntity<List<PlatformConfigService.FlagDto>> flags() {
        return ResponseEntity.ok(config.flags());
    }

    @PutMapping("/feature-flags/{key}")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Change a flag's global default", description = "Body {enabled}. 404 for an unknown key; 409 for platform.realm (SQL only). Audited.")
    public ResponseEntity<Void> setDefault(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable String key,
                                           @RequestBody(required = false) PlatformConfigService.DefaultChange body) {
        config.setDefault(me, key, body);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/feature-flags/{key}/orgs/{orgId}")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Set a flag for one organization", description = "Body {enabled, reason (3-255)}. Takes effect within 60 s on other instances. Audited.")
    public ResponseEntity<Void> setOverride(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable String key, @PathVariable long orgId,
                                            @RequestBody(required = false) PlatformConfigService.OverrideChange body) {
        config.setOverride(me, key, orgId, body);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/feature-flags/{key}/orgs/{orgId}")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Remove a flag's override for one organization (back to the default)", description = "Audited.")
    public ResponseEntity<Void> clearOverride(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable String key, @PathVariable long orgId) {
        config.clearOverride(me, key, orgId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/ai-rates")
    @PreAuthorize(ADMIN + " or hasAuthority('PLATFORM_FINANCE')")
    @Operation(summary = "AI model rates (USD per million tokens)", description = "The same for every company (D9).")
    public ResponseEntity<List<Map<String, Object>>> rates() {
        return ResponseEntity.ok(config.rates());
    }

    @PutMapping("/ai-rates")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Set an AI model rate", description = "Body {provider, model, inputRate, outputRate} (USD per million tokens). Audited. "
            + "Replaces PUT /ai-usage/rates (legacy super-admin only).")
    public ResponseEntity<Void> saveRate(@AuthenticationPrincipal PlatformTokens.Principal me, @RequestBody(required = false) PlatformConfigService.Rate body) {
        config.saveRate(me, body);
        return ResponseEntity.noContent().build();
    }
}
