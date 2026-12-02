package com.leads.platform.tenants;

import com.leads.platform.PlatformTokens;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** Module 11 P2 (Step 7.3b): a tenant's credential data keys (platform realm). */
@RestController
@RequestMapping("/platform/tenants/{id}/data-keys")
@RequiredArgsConstructor
@Tag(name = "Platform tenants", description = "Create, find and manage tenant organizations (platform realm)")
public class PlatformDataKeyController {

    private final PlatformDataKeyService keys;

    @GetMapping
    @PreAuthorize("hasAuthority('PLATFORM_ADMIN') or hasAuthority('PLATFORM_SUPPORT')")
    @Operation(summary = "A tenant's credential data keys", description = "Whether crypto.tenant_keys is on, whether this server has the master "
            + "key, the key versions (current = highest; retired once nothing uses it) and the stored WhatsApp, AI and Ads credentials: total, "
            + "on the current key, and pending (not yet in the form the flag asks for; the tenant-key-reencrypt job moves them). Never returns keys.")
    public ResponseEntity<PlatformDataKeyService.Status> status(@PathVariable long id) {
        return ResponseEntity.ok(keys.status(id));
    }

    @PostMapping("/rotate")
    @PreAuthorize("hasAuthority('PLATFORM_ADMIN')")
    @Operation(summary = "Start a new data key version", description = "Body {reason} (5-500 characters). The re-encrypt job then moves the "
            + "tenant's credentials onto the new key and retires the old one. Audited in the tenant's audit log. 409 when crypto.tenant_keys is "
            + "off for the tenant or the server has no master key.")
    public ResponseEntity<PlatformDataKeyService.Status> rotate(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id,
                                                                @RequestBody(required = false) PlatformDataKeyService.Rotate body) {
        return ResponseEntity.ok(keys.rotate(me, id, body));
    }
}
