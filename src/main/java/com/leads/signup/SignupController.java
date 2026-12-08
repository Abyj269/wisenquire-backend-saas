package com.leads.signup;

import com.leads.config.ClientIpResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Module 20 P2 (Step 6.9a): public self-signup and email verification (only while flag signup.public is on). */
@RestController
@RequiredArgsConstructor
@Tag(name = "Sign-up", description = "Self-signup: request, email verification, legal texts")
public class SignupController {

    private final SignupService signups;
    private final LegalService legal;
    private final ClientIpResolver clientIp;

    @PostMapping("/public/signup")
    @Operation(summary = "Sign up (step 1)", description = "Body {orgName, fullName, email, password (8-128), phone?, country (IN|AE|OM|SA|QA|BH|KW), "
            + "stateCode? (India, GST state code), gstin? (India), timezone? (one of the 7 supported zones), acceptedDocs [{type, version}] "
            + "(current TERMS and PRIVACY required), captchaToken (Cloudflare Turnstile)}. Always 202 when accepted, also for an email that "
            + "already has an account (that address gets a notice instead). 400 VALIDATION_FAILED (fields, captcha, disposable or "
            + "undeliverable domain); 429 RATE_LIMITED (3 per IP, 10 per /24, 5 per email domain per day); 404 FEATURE_DISABLED while "
            + "signup.public is off. Developer machine only (app.signup.dev-link-in-response): the body is {devVerifyLink} "
            + "instead of an email.")
    public ResponseEntity<Map<String, String>> signup(@RequestBody(required = false) SignupService.SignupRequest body, HttpServletRequest http) {
        return accepted(signups.signup(body, clientIp.resolve(http), http.getHeader("User-Agent")));
    }

    @GetMapping("/public/signup/status")
    @Operation(summary = "Whether sign-up is open", description = "Module 21 P3 (doc 11.2a): {open} from flag signup.public (cached 60 s). "
            + "The login page shows \"Create an account\" and the sign-up page shows its form only while it is true. No tenant data.")
    public ResponseEntity<Map<String, Boolean>> status() {
        return ResponseEntity.ok(Map.of("open", signups.isOpen()));
    }

    @PostMapping("/public/signup/resend")
    @Operation(summary = "Send the verification email again", description = "Body {email}. Always 202 (rate-limited: 3 per email and 10 per IP an hour).")
    public ResponseEntity<Map<String, String>> resend(@RequestBody(required = false) Map<String, String> body, HttpServletRequest http) {
        return accepted(signups.resend(body == null ? null : body.get("email"), clientIp.resolve(http)));
    }

    /** 202 with no body; on a developer machine the verification link is returned instead of emailed. */
    private static ResponseEntity<Map<String, String>> accepted(String devVerifyLink) {
        return devVerifyLink == null ? ResponseEntity.status(HttpStatus.ACCEPTED).build()
                : ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("devVerifyLink", devVerifyLink));
    }

    @PostMapping("/public/verify-email")
    @Operation(summary = "Confirm the email and create the workspace (step 2)", description = "Body {token}. Creates the trial organization, "
            + "company, branch, roles and owner once and answers like a login (201). 400 for an invalid or expired link; 409 when the link was "
            + "already used (a repeated click creates nothing).")
    public ResponseEntity<SignupService.VerifyResult> verify(@RequestBody(required = false) Map<String, String> body, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(signups.verify(body == null ? null : body.get("token"), clientIp.resolve(http)));
    }

    @GetMapping("/public/legal/{type}/current")
    @Operation(summary = "The current Terms, Privacy Policy or DPA", description = "type = TERMS, PRIVACY or DPA. Version, Markdown text and "
            + "content hash; sign-up must accept the current TERMS and PRIVACY versions.")
    public ResponseEntity<LegalService.LegalDocument> current(@PathVariable String type) {
        return ResponseEntity.ok(legal.current(type));
    }
}
