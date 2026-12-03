package com.leads.tenant.logo;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;

/**
 * Module 03 P4 (Step 8.1): stored logos for {@code <img>} tags (no JWT). Public by design: logos are printed on
 * quotations; only rows with a stored logo, whose organization has flag tenant.logo_storage on, are served. The URL
 * carries the content hash (?v=), so a long cache is safe.
 */
@RestController
@RequiredArgsConstructor
@Tag(name = "Public logos", description = "Organization, company and branch logos (object storage)")
public class PublicLogoController {

    private final LogoService logos;

    @GetMapping("/public/logos/{kind}/{id}")
    @Operation(summary = "A stored logo", description = "kind = organizations | companies | branches. 404 when there is none (or flag tenant.logo_storage "
            + "is off for the organization). Cached for 30 days; ETag = content hash.")
    public ResponseEntity<byte[]> logo(@PathVariable String kind, @PathVariable long id, @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        LogoService.Kind k = LogoService.Kind.ofPath(kind);
        return logos.serve(k, id).map(s -> {
            String etag = "\"" + s.hash() + "\"";
            if (etag.equals(ifNoneMatch)) return ResponseEntity.status(304).eTag(etag).<byte[]>build();
            return ResponseEntity.ok().contentType(MediaType.parseMediaType(s.contentType())).eTag(etag)
                    .cacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePublic())
                    .header("X-Content-Type-Options", "nosniff").body(s.bytes());
        }).orElseGet(() -> ResponseEntity.notFound().build());
    }
}
