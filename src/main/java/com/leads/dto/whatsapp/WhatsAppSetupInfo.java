package com.leads.dto.whatsapp;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Module 11 P3: what a tenant pastes into its own Meta app (Callback URL, verify token, webhook fields), what its
 * system-user token needs, and the number's token health. Links point to Meta's own setup pages.
 */
public record WhatsAppSetupInfo(
        Long configId,
        String callbackUrl,
        String verifyToken,
        List<String> webhookFields,
        List<String> tokenPermissions,
        String tokenStatus,
        LocalDateTime tokenCheckedAt,
        LocalDateTime tokenExpiresAt,
        Integer tokenMetaCode,
        String tokenProblem,
        boolean guidedSetup,
        Map<String, String> links) { }
