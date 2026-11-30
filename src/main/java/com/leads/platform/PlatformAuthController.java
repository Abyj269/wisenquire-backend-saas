package com.leads.platform;

import com.leads.config.ClientIpResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** Module 21 P2 (Step 6.6): platform console login (password + TOTP), separate from the tenant login. */
@RestController
@RequestMapping("/platform")
@RequiredArgsConstructor
@Tag(name = "Platform auth", description = "Platform realm login: password, then an authenticator code (TOTP) or a recovery code")
public class PlatformAuthController {

    private final PlatformAuthService auth;
    private final ClientIpResolver clientIp;

    @PostMapping("/auth/login")
    @Operation(summary = "Sign in: email and password", description = "MFA off (app.platform.mfa.required=false, the default for now): "
            + "returns the platform token in session (mfaRequired=false). MFA on: returns a challenge (5 minutes, 5 attempts) for POST "
            + "/platform/auth/mfa; at the first login also a new TOTP secret and its otpauth:// link. 401 for a wrong email or password; "
            + "404 FEATURE_DISABLED while flag platform.realm is off.")
    public ResponseEntity<PlatformAuthService.Challenge> login(@RequestBody(required = false) PlatformAuthService.LoginRequest body, HttpServletRequest http) {
        return ResponseEntity.ok(auth.login(body, clientIp.resolve(http)));
    }

    @PostMapping("/auth/mfa")
    @Operation(summary = "Step 2 (only with MFA on): authenticator code or recovery code", description = "Returns the platform token (aud=platform, 30 minutes, no refresh). "
            + "At the first login the code confirms the new secret and 10 single-use recovery codes are returned, once. 401 for a wrong code.")
    public ResponseEntity<PlatformAuthService.Session> mfa(@RequestBody(required = false) PlatformAuthService.MfaRequest body, HttpServletRequest http) {
        return ResponseEntity.ok(auth.mfa(body, clientIp.resolve(http)));
    }

    @PostMapping("/auth/logout")
    @Operation(summary = "Sign out of the platform console on every device")
    public ResponseEntity<Void> logout(@AuthenticationPrincipal PlatformTokens.Principal me) {
        auth.logout(me);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/auth/recovery-codes")
    @Operation(summary = "New recovery codes", description = "Needs a current authenticator code ({\"code\":\"123456\"}). The old codes stop working.")
    public ResponseEntity<Map<String, List<String>>> recoveryCodes(@AuthenticationPrincipal PlatformTokens.Principal me,
                                                                   @RequestBody(required = false) Map<String, String> body) {
        return ResponseEntity.ok(Map.of("recoveryCodes", auth.newRecoveryCodes(me, body == null ? null : body.get("code"))));
    }

    @GetMapping("/me")
    @Operation(summary = "The signed-in platform user")
    public ResponseEntity<PlatformAuthService.Me> me(@AuthenticationPrincipal PlatformTokens.Principal me) {
        return ResponseEntity.ok(auth.me(me));
    }
}
