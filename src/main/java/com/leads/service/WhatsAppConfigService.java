package com.leads.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.leads.dto.whatsapp.WhatsAppConfigDto;
import com.leads.dto.whatsapp.WhatsAppConfigUpsertRequest;
import com.leads.dto.whatsapp.WhatsAppSetupInfo;
import com.leads.dto.whatsapp.WhatsAppTestConnectionResult;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.exception.WhatsAppApiException;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.Branch;
import com.leads.model.entity.Company;
import com.leads.model.entity.WhatsAppConfiguration;
import com.leads.repository.BranchRepository;
import com.leads.repository.WhatsAppConfigurationRepository;
import com.leads.whatsapp.MetaErrors;
import com.leads.whatsapp.WhatsAppTokenStatusStore;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class WhatsAppConfigService {
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Module 11 P3: what the tenant's system-user token needs (Meta access-token docs, checked 2026-12-02). */
    /** The webhook fields to subscribe: messages and statuses, plus the template events WhatsAppTemplateEventService handles. */
    static final List<String> WEBHOOK_FIELDS = List.of("messages", "message_template_status_update", "message_template_quality_update", "template_category_update");

    static final List<String> TOKEN_PERMISSIONS = List.of("business_management", "whatsapp_business_management", "whatsapp_business_messaging");

    private final TenantAccess access;
    private final com.leads.entitlement.CompanyEntitlements companyEntitlements;

    private final WhatsAppConfigurationRepository configRepo;
    private final BranchRepository branchRepo;
    private final WhatsAppGraphApiClient graphApiClient;
    private final org.springframework.transaction.PlatformTransactionManager txManager;
    private final FeatureFlags flags;
    private final WhatsAppTokenStatusStore tokenStatus;

    /** Module 11 P3: the address Meta calls; empty = the app's public address + /api/v1/whatsapp/webhook. */
    @Value("${whatsapp.webhook.callback-url:}")
    private String callbackUrl;

    @Value("${app.public-url:http://localhost:4200}")
    private String publicUrl;

    @Transactional(readOnly = true)
    public List<WhatsAppConfigDto> getConfigsByCompany(Long companyId) {
        access.company(companyId);
        return configRepo.findByCompanyIdOrderByIdAsc(companyId)
                .stream()
                .filter(c -> access.canBranch(c.getBranch()))
                .map(this::mapToDto)
                .collect(Collectors.toList());
    }

    @Transactional(readOnly = true)
    public List<WhatsAppConfigDto> getConfigsByBranch(Long branchId) {
        access.branch(branchId);
        return configRepo.findByBranchIdOrderByIdAsc(branchId)
                .stream()
                .map(this::mapToDto)
                .collect(Collectors.toList());
    }

    /**
     * Saves a number's connection. Module 11 P3, with {@code wa.byo_setup} on: the verify token is generated here
     * (whatever the browser sends is ignored), and the Phone Number ID and token are checked with Meta first, with
     * no transaction open (hard rule 2); the display number then comes from Meta. Off: as before, except that a
     * missing verify token is generated and a verify token used by another number is refused (409).
     */
    public WhatsAppConfigDto saveConfig(WhatsAppConfigUpsertRequest req) {
        boolean guided = flags.isOn(FeatureFlag.WA_BYO_SETUP);
        String displayFromMeta = null;
        if (guided) {
            WhatsAppConfiguration probe = readOnly().execute(st -> probeFor(req));
            JsonNode info = graphApiClient.getPhoneNumberInfo(probe); // a Meta error answers 502 with details.metaCode
            displayFromMeta = textOrNull(info, "display_phone_number");
        }
        final String display = displayFromMeta;
        boolean credentialsChanged = req.getId() == null || (req.getAccessToken() != null && !req.getAccessToken().isBlank());
        WhatsAppConfiguration saved = new TransactionTemplate(txManager).execute(st -> save(req, guided, display));
        MetaErrors.TokenStatus status = guided ? MetaErrors.TokenStatus.OK : MetaErrors.TokenStatus.UNKNOWN;
        if (credentialsChanged) tokenStatus.reset(saved.getId(), status);
        WhatsAppConfigDto dto = readOnly().execute(st -> {
            access.record(WhatsAppConfiguration.class, saved.getId());
            return mapToDto(configRepo.findById(saved.getId()).orElseThrow());
        });
        if (credentialsChanged) {
            // The token_* columns are written by JDBC; with open-session-in-view (prod) the entity above can be the
            // cached one from this request, so the response states the status that was just written.
            dto.setTokenStatus(status.name());
            dto.setTokenMetaCode(null);
            dto.setTokenExpiresAt(null);
        }
        return dto;
    }

    /** A detached copy with the values to check: the new ones from the request, the stored token when none was sent. */
    private WhatsAppConfiguration probeFor(WhatsAppConfigUpsertRequest req) {
        access.branch(req.getBranchId());
        String token = req.getAccessToken();
        if (req.getId() != null) {
            access.record(WhatsAppConfiguration.class, req.getId());
            if (token == null || token.isBlank()) token = configRepo.findById(req.getId()).map(WhatsAppConfiguration::getAccessToken).orElse(null);
        }
        if (token == null || token.isBlank()) throw new ApiException(ErrorCode.VALIDATION_FAILED, "Access Token is required for a new WhatsApp connection.");
        if (req.getPhoneNumberId() == null || req.getPhoneNumberId().isBlank()) throw new ApiException(ErrorCode.VALIDATION_FAILED, "Phone Number ID is required.");
        // No id: an error from this check must not change the status of the number that is stored.
        return WhatsAppConfiguration.builder().phoneNumberId(req.getPhoneNumberId().trim()).accessToken(token).build();
    }

    private WhatsAppConfiguration save(WhatsAppConfigUpsertRequest req, boolean guided, String displayFromMeta) {
        access.branch(req.getBranchId());
        if (req.getId() != null) access.record(WhatsAppConfiguration.class, req.getId());
        Branch branch = branchRepo.findById(req.getBranchId())
                .orElseThrow(() -> new IllegalArgumentException("Branch not found: " + req.getBranchId()));
        Company company = branch.getCompany();

        boolean isNew = req.getId() == null;
        boolean wantActive = req.getIsActive() == null || req.getIsActive();
        WhatsAppConfiguration config;
        if (isNew) {
            companyEntitlements.checkNewWhatsAppNumber(company.getId()); // module 20: a trial has one WhatsApp number
            config = WhatsAppConfiguration.builder().branch(branch).company(company).build();
        } else {
            config = configRepo.findById(req.getId())
                    .orElseThrow(() -> new IllegalArgumentException("WhatsApp configuration not found: " + req.getId()));
            if (!config.getBranch().getId().equals(branch.getId()) || !config.getPhoneNumberId().equals(req.getPhoneNumberId())) {
                throw new IllegalArgumentException("An existing connection's branch and receiving number cannot change because conversations retain that routing. Create a separate connection.");
            }
            // Module 11 P3: switching an inactive number back on counts against the plan's number limit too.
            if (!Boolean.TRUE.equals(config.getIsActive()) && wantActive) companyEntitlements.checkNewWhatsAppNumber(company.getId());
            config.setBranch(branch);
        }

        config.setPhoneNumberId(req.getPhoneNumberId());
        config.setWabaId(req.getWabaId());
        config.setAppId(req.getAppId());
        config.setVerifyToken(verifyTokenFor(config, req, guided));
        if (req.getAppSecret() != null && !req.getAppSecret().isBlank()) config.setAppSecret(req.getAppSecret());
        if (config.getAppSecret() == null || config.getAppSecret().isBlank())
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "App secret is required to authenticate incoming webhooks.");
        config.setDisplayPhoneNumber(displayFromMeta != null ? displayFromMeta : req.getDisplayPhoneNumber());
        config.setIsActive(wantActive);

        if (req.getAccessToken() != null && !req.getAccessToken().isBlank()) {
            config.setAccessToken(req.getAccessToken());
        } else if (isNew) {
            throw new IllegalArgumentException("Access Token is required for a new WhatsApp connection.");
        }
        return configRepo.saveAndFlush(config);
    }

    /** Guided: generated once, never from the browser. Otherwise the typed one (generated when empty), unique. */
    private String verifyTokenFor(WhatsAppConfiguration config, WhatsAppConfigUpsertRequest req, boolean guided) {
        String token;
        if (guided) token = config.getVerifyToken() != null ? config.getVerifyToken() : newVerifyToken();
        else if (req.getVerifyToken() != null && !req.getVerifyToken().isBlank()) token = req.getVerifyToken().trim();
        else token = config.getVerifyToken() != null ? config.getVerifyToken() : newVerifyToken();
        if (token.length() > 100) throw new ApiException(ErrorCode.VALIDATION_FAILED, "The verify token can have at most 100 characters.");
        configRepo.findByVerifyToken(token).filter(other -> !other.getId().equals(config.getId())).ifPresent(other -> {
            throw new ApiException(ErrorCode.CONFLICT, "This verify token is already used by another WhatsApp number. Choose a different one.");
        });
        return token;
    }

    static String newVerifyToken() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        return "wnq_" + HexFormat.of().formatHex(b);
    }

    @Transactional
    public void deleteConfig(Long id) {
        access.record(com.leads.model.entity.WhatsAppConfiguration.class, id);
        if (!configRepo.existsById(id)) {
            throw new IllegalArgumentException("WhatsApp configuration not found: " + id);
        }
        configRepo.deleteById(id);
    }

    /**
     * Module 11 P3: what the tenant pastes into its own Meta app, and the number's token health. Scoped like the
     * other config endpoints (a foreign config is 404/403 through TenantAccess).
     */
    @Transactional(readOnly = true)
    public WhatsAppSetupInfo setupInfo(Long id) {
        access.record(WhatsAppConfiguration.class, id);
        WhatsAppConfiguration c = configRepo.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("WhatsApp configuration not found: " + id));
        Map<String, String> links = new LinkedHashMap<>();
        links.put("createApp", "https://developers.facebook.com/apps/");
        links.put("webhooks", "https://developers.facebook.com/docs/whatsapp/cloud-api/guides/set-up-webhooks");
        links.put("systemUserToken", "https://developers.facebook.com/documentation/business-messaging/whatsapp/access-tokens");
        links.put("businessSettings", "https://business.facebook.com/settings/system-users");
        String problem = c.getTokenMetaCode() != null ? MetaErrors.describe(c.getTokenMetaCode(), null)
                : "EXPIRED".equals(c.getTokenStatus()) ? MetaErrors.describe(MetaErrors.TOKEN_EXPIRED, null)
                : "REVOKED".equals(c.getTokenStatus()) ? MetaErrors.describe(MetaErrors.PERMISSION_DENIED, null) : null;
        return new WhatsAppSetupInfo(c.getId(), webhookCallbackUrl(), c.getVerifyToken(), WEBHOOK_FIELDS,
                TOKEN_PERMISSIONS, c.getTokenStatus(), c.getTokenCheckedAt(), c.getTokenExpiresAt(), c.getTokenMetaCode(), problem,
                flags.isOn(FeatureFlag.WA_BYO_SETUP), links);
    }

    String webhookCallbackUrl() {
        if (callbackUrl != null && !callbackUrl.isBlank()) return callbackUrl.trim();
        return publicUrl.replaceAll("/+$", "") + "/api/v1/whatsapp/webhook";
    }

    /**
     * Module 11 P1 (CLAUDE.md hard rule 2): the scope check and the load run in a short read-only
     * transaction that is CLOSED before the Meta call; the call uses the loaded values only
     * (phone number id, token, app id). Was @Transactional(readOnly) around the HTTP call.
     * Module 11 P3: a successful test clears an EXPIRED/REVOKED/UNKNOWN token status (wa.token_health); a failed
     * one is recorded by the Graph client itself.
     */
    public WhatsAppTestConnectionResult testConnection(Long id) {
        WhatsAppConfiguration config = readOnly().execute(st -> {
            access.record(com.leads.model.entity.WhatsAppConfiguration.class, id);
            return configRepo.findById(id)
                    .orElseThrow(() -> new IllegalArgumentException("WhatsApp configuration not found: " + id));
        });
        try {
            JsonNode info = graphApiClient.getPhoneNumberInfo(config);
            if (tokenStatus.enabledFor(id)) tokenStatus.markWorking(id);
            return WhatsAppTestConnectionResult.builder()
                    .success(true)
                    .message("Connected successfully to Meta WhatsApp Cloud API.")
                    .verifiedName(textOrNull(info, "verified_name"))
                    .displayPhoneNumber(textOrNull(info, "display_phone_number"))
                    .qualityRating(textOrNull(info, "quality_rating"))
                    .build();
        } catch (WhatsAppApiException ex) {
            return WhatsAppTestConnectionResult.builder()
                    .success(false)
                    .message(ex.getMessage())
                    .build();
        }
    }

    private TransactionTemplate readOnly() {
        TransactionTemplate t = new TransactionTemplate(txManager);
        t.setReadOnly(true);
        return t;
    }

    private String textOrNull(JsonNode node, String field) {
        if (node == null) return null; // an empty answer from Meta (or a stub) is not a server error
        JsonNode f = node.get(field);
        return f != null && !f.isNull() ? f.asText() : null;
    }

    private WhatsAppConfigDto mapToDto(WhatsAppConfiguration c) {
        return WhatsAppConfigDto.builder()
                .id(c.getId())
                .companyId(c.getCompany().getId())
                .branchId(c.getBranch().getId())
                .branchName(c.getBranch().getName())
                .branchCode(c.getBranch().getCode())
                .phoneNumberId(c.getPhoneNumberId())
                .wabaId(c.getWabaId())
                .appId(c.getAppId())
                .accessTokenMasked(maskToken(c.getAccessToken()))
                .verifyToken(c.getVerifyToken())
                .hasAppSecret(c.getAppSecret() != null && !c.getAppSecret().isBlank())
                .displayPhoneNumber(c.getDisplayPhoneNumber())
                .isActive(c.getIsActive())
                .createdAt(c.getCreatedAt())
                .updatedAt(c.getUpdatedAt())
                .tokenStatus(c.getTokenStatus())
                .tokenCheckedAt(c.getTokenCheckedAt())
                .tokenExpiresAt(c.getTokenExpiresAt())
                .tokenMetaCode(c.getTokenMetaCode())
                .build();
    }

    private String maskToken(String token) {
        if (token == null || token.length() <= 8) return "••••••••";
        return token.substring(0, 4) + "••••••••" + token.substring(token.length() - 4);
    }
}
