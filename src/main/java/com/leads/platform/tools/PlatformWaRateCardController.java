package com.leads.platform.tools;

import com.leads.platform.PlatformTokens;
import com.leads.whatsapp.cost.WaRateCard;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Module 23 P3 (Step 7.5): the WhatsApp rate card (Meta's published list rates) in the platform console. */
@RestController
@RequestMapping("/platform/wa-rate-card")
@RequiredArgsConstructor
@Tag(name = "Platform WhatsApp rate card", description = "Meta's list rates per market, category and currency, used for tenant cost estimates")
public class PlatformWaRateCardController {

    private static final String ADMIN = "hasAuthority('PLATFORM_ADMIN')";
    private final WaRateCard rateCard;

    @GetMapping
    @PreAuthorize(ADMIN + " or hasAuthority('PLATFORM_FINANCE')")
    @Operation(summary = "All rates", description = "Newest first per market, category and currency; validTo = the next rate's start.")
    public ResponseEntity<List<Map<String, Object>>> list() {
        return ResponseEntity.ok(rateCard.list());
    }

    @PostMapping
    @PreAuthorize(ADMIN)
    @Operation(summary = "Add a rate", description = "Body {market, category, currency, unitCost, validFrom (UTC date), sourceNote?}. The same start date "
            + "replaces that rate. Applies to messages from validFrom; estimates already taken are not changed, messages that had no rate are filled in. Audited.")
    public ResponseEntity<Map<String, Object>> add(@AuthenticationPrincipal PlatformTokens.Principal me, @RequestBody(required = false) WaRateCard.NewRate body) {
        return ResponseEntity.ok(rateCard.add(me, body));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize(ADMIN)
    @Operation(summary = "Remove a mistaken rate", description = "Estimates already taken from it stay. Audited.")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal PlatformTokens.Principal me, @PathVariable long id) {
        rateCard.delete(me, id);
        return ResponseEntity.noContent().build();
    }
}
