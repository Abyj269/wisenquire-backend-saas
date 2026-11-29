package com.leads.tenant.data;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.InputStream;
import java.util.List;

/** Module 03 P2 (Step 6.4): the organization's full data export (org admin; allowed while suspended). */
@RestController
@com.leads.audit.Audited(entity = "organization-export") // writes are audited (01 Part B item 9)
@RequiredArgsConstructor
@Tag(name = "Organization export", description = "Download all of an organization's data as a ZIP of CSV files")
public class TenantExportController {

    private static final String ORG_ADMIN = "hasAuthority('ROLE_SUPER_ADMIN') or hasAuthority('ROLE_ORGANIZATION')";

    private final TenantExports exports;

    @PostMapping("/tenant/organizations/{id}/exports")
    @PreAuthorize(ORG_ADMIN)
    @Operation(summary = "Ask for a full data export", description = "202: the export is prepared in the background; poll GET …/exports/{exportId}. "
            + "Allowed while the account is suspended or its trial has ended. 409 CONFLICT while another export is being prepared.")
    public ResponseEntity<TenantExports.ExportDto> request(@PathVariable Long id) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(exports.request(id));
    }

    @GetMapping("/tenant/organizations/{id}/exports")
    @PreAuthorize(ORG_ADMIN)
    @Operation(summary = "Recent exports (newest first, at most 20)")
    public ResponseEntity<List<TenantExports.ExportDto>> list(@PathVariable Long id) {
        return ResponseEntity.ok(exports.list(id));
    }

    @GetMapping("/tenant/organizations/{id}/exports/{exportId}")
    @PreAuthorize(ORG_ADMIN)
    @Operation(summary = "One export", description = "Status PENDING, RUNNING, READY, FAILED or EXPIRED. When READY, downloadPath (relative to the "
            + "API address) is a signed link valid until expiresAt (24 hours after the export was ready).")
    public ResponseEntity<TenantExports.ExportDto> get(@PathVariable Long id, @PathVariable Long exportId) {
        return ResponseEntity.ok(exports.get(id, exportId));
    }

    @GetMapping("/public/exports/{exportId}/download")
    @Operation(summary = "Download an export (signed link)", description = "Public: the signed link is the credential. 404 for an invalid or expired link.")
    public ResponseEntity<StreamingResponseBody> download(@PathVariable long exportId, @RequestParam long expires, @RequestParam String sig) {
        TenantExports.Download d = exports.open(exportId, expires, sig);
        StreamingResponseBody body = out -> {
            try (InputStream in = d.body()) { in.transferTo(out); }
        };
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(d.fileName()).build().toString())
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.parseMediaType("application/zip"))
                .contentLength(d.size())
                .body(body);
    }
}
