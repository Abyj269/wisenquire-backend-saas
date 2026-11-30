package com.leads.signup;

import com.leads.config.ClientIpResolver;
import com.leads.service.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** Module 20 P2 (Step 6.9a): the signed-in user accepts the current legal versions (the re-acceptance pop-up). */
@RestController
@RequiredArgsConstructor
@Tag(name = "Me", description = "The signed-in user")
public class MeLegalController {

    private final LegalService legal;
    private final AuthService auth;
    private final ClientIpResolver clientIp;

    @PostMapping("/me/legal-acceptances")
    @Operation(summary = "Accept legal documents", description = "Body {documentIds: [..]} (ids from pendingAcceptances in GET /auth/profile). Only "
            + "current versions can be accepted. Answers with what is still pending (empty = done).")
    public ResponseEntity<List<LegalService.PendingAcceptance>> accept(@RequestBody(required = false) Map<String, List<Long>> body, HttpServletRequest http) {
        return ResponseEntity.ok(legal.accept(auth.getCurrentUser(), body == null ? null : body.get("documentIds"), clientIp.resolve(http),
                http.getHeader("User-Agent")));
    }
}
