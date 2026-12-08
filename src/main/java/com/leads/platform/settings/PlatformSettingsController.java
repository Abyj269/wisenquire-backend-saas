package com.leads.platform.settings;

import com.leads.platform.PlatformTokens;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** Module 21 P3 (doc section 11): platform settings in the console. No tenant data; PLATFORM_ADMIN changes, SUPPORT reads. */
@RestController
@RequestMapping("/platform/settings")
@RequiredArgsConstructor
@Tag(name = "Platform settings", description = "Sign-up limits, MX check, password-reset captcha and the product name in emails")
public class PlatformSettingsController {

    private static final String ADMIN = "hasAuthority('PLATFORM_ADMIN')";
    private final PlatformSettingsService service;

    @GetMapping
    @PreAuthorize(ADMIN + " or hasAuthority('PLATFORM_SUPPORT')")
    @Operation(summary = "All platform settings", description = "{enabled (flag platform.settings_db), captchaAvailable, settings: [{key, group, type, "
            + "label, min, max, rule, serverValue, consoleValue, consoleValueValid, effectiveValue, source (SERVER|CONSOLE), updatedBy, updatedAt, reason}]}. "
            + "Console values apply only while platform.settings_db is on.")
    public ResponseEntity<PlatformSettingsService.Overview> list() {
        return ResponseEntity.ok(service.overview());
    }

    @PutMapping("/{key}")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Set a console value", description = "Body {value, reason (3-255)}. 404 NOT_FOUND for an unknown key; 400 VALIDATION_FAILED "
            + "(details.fields) for a value out of range; 409 CONFLICT for captcha.password_reset=true while this server cannot check a captcha. "
            + "Takes effect within 60 s on other instances. Audited with the old and new value.")
    public ResponseEntity<Void> set(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable String key,
                                    @RequestBody(required = false) PlatformSettingsService.Change body) {
        service.set(me, key, body);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{key}")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Remove the console value (the server value applies again)", description = "404 for an unknown key. Audited.")
    public ResponseEntity<Void> clear(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable String key) {
        service.clear(me, key);
        return ResponseEntity.noContent().build();
    }
}
