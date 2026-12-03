package com.leads.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.dto.broadcast.*;
import com.leads.exception.WhatsAppApiException;
import com.leads.model.entity.*;
import com.leads.model.enums.BroadcastAudienceType;
import com.leads.model.enums.BroadcastRecipientStatus;
import com.leads.model.enums.BroadcastStatus;
import com.leads.model.enums.MessageDirection;
import com.leads.model.enums.MessageStatus;
import com.leads.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class BroadcastServiceImpl implements BroadcastService {

    /** Module 16 P3 (Step 7.7): plan limits (active broadcasts, recipients this month). */
    private final com.leads.entitlement.EntitlementService entitlements;
    /** Module 16 P3 (Step 7.7): the optional tenant-set WhatsApp send limit (module 23). */
    private final com.leads.whatsapp.cost.WhatsAppSendLimit sendLimit;
    private final BroadcastRepository broadcastRepo;
    private final BroadcastRecipientRepository recipientRepo;
    private final com.leads.entitlement.CompanyEntitlements companyEntitlements;
    private final com.leads.common.db.LockClauseSupport lockClause;
    private final CompanyRepository companyRepo;
    private final BranchRepository branchRepo;
    private final WhatsAppConfigurationRepository configRepo;
    private final CustomerRepository customerRepo;
    private final LeadRepository leadRepo;
    private final TenantAccess access;
    private final AuthService authService;
    private final WhatsAppGraphApiClient graphApiClient;
    private final ObjectMapper objectMapper;
    private final PlatformTransactionManager transactionManager;
    private final WhatsAppConversationRepository conversationRepo;
    private final WhatsAppMessageRepository messageRepo;
    private final com.leads.flags.FeatureFlags flags;
    private final CompanyClock companyClock;

    /** Injected by name; bounded queue + TenantTaskDecorator (01 Part B item 6, AsyncConfig). */
    @Qualifier("broadcastExecutor")
    private final org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor broadcastExecutor;

    @Override
    @Transactional
    public BroadcastDto createBroadcast(BroadcastCreateRequest request) {
        access.permission("BROADCASTS:ADD");
        refuseOwn();

        // F-1: company, branch and WhatsApp number must all be inside the caller's scope and belong together.
        Company company = access.company(request.getCompanyId());
        companyEntitlements.requireBroadcast(company.getId()); // module 20: no broadcast on a trial until the business is verified

        Branch branch = null;
        if (request.getBranchId() != null) {
            branch = access.branch(request.getBranchId());
            access.sameCompany(company.getId(), branch.getCompany());
        } else {
            access.companyWide(company.getId());
        }

        WhatsAppConfiguration config = access.record(WhatsAppConfiguration.class, request.getWhatsappConfigurationId());
        boolean configMatches = Objects.equals(config.getCompany().getId(), company.getId())
                && (branch == null || Objects.equals(config.getBranch().getId(), branch.getId()));
        if (!configMatches) {
            // Module 16 part 2: a scope denial (403; 404 NOT_FOUND with errors.uniform_not_found, D12).
            throw new com.leads.exception.ScopeDeniedException(
                    "The selected WhatsApp number does not belong to this company/branch.");
        }

        User currentUser = authService.getCurrentUser();

        String componentsJson = null;
        if (request.getComponents() != null && !request.getComponents().isEmpty()) {
            try {
                componentsJson = objectMapper.writeValueAsString(request.getComponents());
            } catch (Exception ex) {
                log.warn("Error serializing components JSON", ex);
            }
        }

        // D15 (module 16 P1 part 2): the schedule input is the company's local time; stored as server wall-clock
        // like every other column, so the scheduler (server time) is unchanged.
        LocalDateTime scheduledServer = request.getScheduledAt() == null ? null : companyClock.toServer(company, request.getScheduledAt());
        BroadcastStatus initialStatus = scheduledServer != null && scheduledServer.isAfter(companyClock.serverNow())
                ? BroadcastStatus.SCHEDULED
                : BroadcastStatus.DRAFT;
        // Module 16 P3 (Step 7.7): a scheduled broadcast counts as active (scheduled or sending) for the plan's limit.
        if (initialStatus == BroadcastStatus.SCHEDULED)
            entitlements.check(company.getOrganization().getId(), com.leads.entitlement.Metric.BROADCAST_ACTIVE_PER_ORG, 1);

        Broadcast broadcast = Broadcast.builder()
                .company(company)
                .branch(branch)
                .whatsappConfiguration(config)
                .createdBy(currentUser)
                .name(request.getName())
                .templateName(request.getTemplateName())
                .templateLanguage(request.getTemplateLanguage() != null && !request.getTemplateLanguage().isBlank() ? request.getTemplateLanguage() : "en")
                .templateComponentsJson(componentsJson)
                .audienceType(request.getAudienceType())
                .audienceFilterJson(request.getAudienceFilterJson())
                .status(initialStatus)
                .scheduledAt(scheduledServer)
                .build();

        Broadcast saved = broadcastRepo.save(broadcast);

        if (flags.isOn(com.leads.flags.FeatureFlag.BROADCAST_CHUNKED_TX, company.getOrganization().getId())) {
            Long savedId = saved.getId();
            broadcastRepo.flush();
            int total = streamRecipients(savedId, company.getId(), request);
            Broadcast reloaded = broadcastRepo.findById(savedId).orElseThrow();
            reloaded.setTotalRecipients(total);
            return mapToDto(broadcastRepo.save(reloaded));
        }

        // Flag OFF: resolve recipients in memory and save initial PENDING records (as before)
        List<BroadcastRecipient> recipients = resolveRecipients(saved, request);
        saved.setTotalRecipients(recipients.size());
        recipientRepo.saveAll(recipients);

        return mapToDto(broadcastRepo.save(saved));
    }

    @Override
    @Transactional(readOnly = true)
    public BroadcastDto getBroadcastById(Long id) {
        access.permission("BROADCASTS:VIEW");
        refuseOwn();
        access.record(Broadcast.class, id); // F-1
        Broadcast broadcast = broadcastRepo.findById(id)
                .filter(b -> b.getDeletedAt() == null)
                .orElseThrow(() -> new IllegalArgumentException("Broadcast not found: " + id));
        return mapToDto(broadcast);
    }

    @Override
    @Transactional(readOnly = true)
    public Page<BroadcastDto> getBroadcasts(Long companyId, Long branchId, Pageable pageable) {
        access.permission("BROADCASTS:VIEW");
        refuseOwn();
        access.scope(companyId, branchId); // F-1
        Page<Broadcast> page;
        if (branchId != null) {
            page = broadcastRepo.findByCompanyIdAndBranchIdAndDeletedAtIsNull(companyId, branchId, pageable);
        } else {
            List<Long> permittedBranches = access.branchIds(); // null = no branch restriction for this caller
            page = permittedBranches == null
                    ? broadcastRepo.findByCompanyIdAndDeletedAtIsNull(companyId, pageable)
                    : permittedBranches.isEmpty()
                        ? Page.empty(pageable)
                        : broadcastRepo.findByCompanyIdAndBranchIdInAndDeletedAtIsNull(companyId, permittedBranches, pageable);
        }
        return page.map(this::mapToDto);
    }

    @Override
    @Transactional
    public BroadcastDto sendBroadcast(Long broadcastId) {
        access.permission("BROADCASTS:SEND");
        refuseOwn();
        access.record(Broadcast.class, broadcastId); // F-1 (also passes under the scheduler's inCompany scope)
        Broadcast broadcast = broadcastRepo.findById(broadcastId)
                .filter(b -> b.getDeletedAt() == null)
                .orElseThrow(() -> new IllegalArgumentException("Broadcast not found: " + broadcastId));

        if (broadcast.getStatus() == BroadcastStatus.COMPLETED) {
            throw new IllegalStateException("Broadcast is already COMPLETED.");
        }
        companyEntitlements.requireBroadcast(broadcast.getCompany().getId()); // module 20 (also stops a scheduled one)
        // Bounded queue (01 Part B item 6): refuse before any state change, so a full queue never
        // leaves a broadcast stuck in SENDING.
        if (broadcastExecutor.getThreadPoolExecutor().getQueue().remainingCapacity() == 0) {
            throw new com.leads.exception.ApiException(com.leads.exception.ErrorCode.CONFLICT,
                    "Too many broadcasts are being sent right now. Try again shortly.");
        }
        // Guard against double-trigger (e.g. scheduler + manual send racing)
        if (broadcast.getStatus() == BroadcastStatus.SENDING) {
            log.warn("Broadcast ID {} is already SENDING — ignoring duplicate trigger.", broadcastId);
            return mapToDto(broadcast);
        }

        // Module 16 P3 (Step 7.7), re-checked here for scheduled broadcasts too (a downgrade since they were created):
        // active broadcasts (this one already counts when it was SCHEDULED), the tenant's monthly WhatsApp limit, then
        // the plan's recipients this month. consume() runs in this transaction, so any refusal after it rolls it back.
        long org = broadcast.getCompany().getOrganization().getId();
        int recipients = broadcast.getTotalRecipients() == null ? 0 : broadcast.getTotalRecipients();
        entitlements.check(org, com.leads.entitlement.Metric.BROADCAST_ACTIVE_PER_ORG, broadcast.getStatus() == BroadcastStatus.SCHEDULED ? 0 : 1);
        if (recipients > 0) {
            sendLimit.check(broadcast.getCompany().getId(), recipients);
            entitlements.consume(org, com.leads.entitlement.Metric.BROADCAST_RECIPIENTS_MONTH, recipients);
        }

        broadcast.setStatus(BroadcastStatus.SENDING);
        broadcast.setSentAt(LocalDateTime.now());
        Broadcast saved = broadcastRepo.save(broadcast);
        final Long savedId = saved.getId();

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.info("afterCommit: submitting broadcast ID {} to executor", savedId);
                    try {
                        broadcastExecutor.submit(() -> executeBroadcastSend(savedId));
                    } catch (org.springframework.core.task.TaskRejectedException e) {
                        // Only if the queue filled between the capacity check and commit. P-8 / module 16
                        // (queue + pacing) replaces this; until then the broadcast stays SENDING.
                        log.error("Broadcast {} was saved as SENDING but the executor queue is full; it was not started", savedId);
                    }
                }
            });
        } else {
            log.info("No active sync — submitting broadcast ID {} to executor directly", savedId);
            broadcastExecutor.submit(() -> executeBroadcastSend(savedId));
        }

        return mapToDto(saved);
    }

    // ──────────────────────────────────────────────────────────────
    // Module 16 P1 (S3-a, CLAUDE.md hard rule 2): chunked send, flag broadcast.chunked_tx
    // ──────────────────────────────────────────────────────────────

    /** Recipients claimed per chunk. */
    static final int CHUNK_SIZE = 50;

    /** A SENDING broadcast whose heartbeat is older than this is resumed by the recovery job. */
    static final java.time.Duration STALL_AFTER = java.time.Duration.ofMinutes(5);

    private record Prepared(WhatsAppConfiguration config, String templateName, String language, String componentsJson) { }

    private record Claimed(Long id, String phone, String name, String wamid) { }

    private TransactionTemplate tx() { return new TransactionTemplate(transactionManager); }

    /**
     * Entry point for the executor. Flag broadcast.chunked_tx ON for the broadcast's organization:
     * the chunked path (no transaction during any Meta call, resumable). OFF: the original
     * single-transaction path, unchanged (kept for one release as the rollback).
     */
    public void executeBroadcastSend(Long broadcastId) {
        Long orgId = tx().execute(st -> broadcastRepo.findById(broadcastId)
                .map(b -> b.getCompany().getOrganization().getId()).orElse(null));
        if (orgId != null && flags.isOn(com.leads.flags.FeatureFlag.BROADCAST_CHUNKED_TX, orgId)) {
            executeChunked(broadcastId);
        } else {
            executeSingleTransaction(broadcastId);
        }
    }

    void executeChunked(Long broadcastId) {
        log.info("[BROADCAST] Chunked send for ID {}", broadcastId);
        Prepared prepared = tx().execute(st -> {
            Broadcast b = broadcastRepo.findByIdWithConfig(broadcastId).orElse(null);
            if (b == null || b.getDeletedAt() != null || b.getStatus() != BroadcastStatus.SENDING) {
                log.warn("[BROADCAST] Broadcast ID {} not found, deleted or not SENDING — aborting.", broadcastId);
                return null;
            }
            WhatsAppConfiguration config = b.getWhatsappConfiguration();
            if (config == null || !Boolean.TRUE.equals(config.getIsActive())) {
                log.error("[BROADCAST] Broadcast ID {} has no active WhatsApp configuration — marking FAILED", broadcastId);
                b.setStatus(BroadcastStatus.FAILED);
                broadcastRepo.save(b);
                return null;
            }
            broadcastRepo.touchHeartbeat(broadcastId, companyClock.serverNow());
            config.getAccessToken(); // loaded now: the config is used detached for the Meta calls below
            return new Prepared(config, b.getTemplateName(),
                    b.getTemplateLanguage() != null ? b.getTemplateLanguage() : "en", b.getTemplateComponentsJson());
        });
        if (prepared == null) return;

        String language = prepared.language();
        try { // Meta call: no transaction open
            for (var t : graphApiClient.listTemplates(prepared.config())) {
                if (Objects.equals(prepared.templateName(), t.path("name").asText()) && !t.path("language").asText().isBlank()) {
                    language = t.path("language").asText();
                    break;
                }
            }
        } catch (Exception ex) {
            log.warn("[BROADCAST] Could not query Meta live templates (lang verification skipped): {}", ex.getMessage());
        }
        List<BroadcastComponentDto> bindings = parseComponentDtos(prepared.componentsJson());

        while (true) {
            List<Claimed> chunk = claimChunk(broadcastId);
            if (chunk == null || chunk.isEmpty()) break;
            for (Claimed r : chunk) sendOne(broadcastId, prepared, language, bindings, r);
        }
        finishChunked(broadcastId);
    }

    /** Claims up to CHUNK_SIZE PENDING recipients (PENDING → SENDING_ITEM) in one short transaction; null = stop. */
    private List<Claimed> claimChunk(Long broadcastId) {
        return tx().execute(st -> {
            Broadcast b = broadcastRepo.findById(broadcastId).orElse(null);
            if (b == null || b.getDeletedAt() != null || b.getStatus() != BroadcastStatus.SENDING) return null;
            // FOR UPDATE SKIP LOCKED: two senders (e.g. a slow node and the recovery) never claim the same recipient.
            List<Long> ids = lockClause.skipLockedSupported() ? recipientRepo.lockPendingIds(broadcastId, CHUNK_SIZE)
                    : recipientRepo.lockPendingIdsWaiting(broadcastId, CHUNK_SIZE);
            if (ids.isEmpty()) return List.of();
            recipientRepo.markStatus(ids, BroadcastRecipientStatus.SENDING_ITEM);
            broadcastRepo.touchHeartbeat(broadcastId, companyClock.serverNow());
            return recipientRepo.findAllById(ids).stream()
                    .sorted(Comparator.comparing(BroadcastRecipient::getId))
                    .map(x -> new Claimed(x.getId(), x.getRecipientPhone(), x.getRecipientName(), x.getWamid()))
                    .toList();
        });
    }

    /** One recipient: the Meta call with no transaction open, then its result in a short transaction. */
    private void sendOne(Long broadcastId, Prepared prepared, String language, List<BroadcastComponentDto> bindings, Claimed r) {
        if (r.wamid() != null) { // already sent: never send twice
            tx().executeWithoutResult(st -> recipientRepo.findByIdAndBroadcastId(r.id(), broadcastId).ifPresent(x -> {
                x.setStatus(BroadcastRecipientStatus.SENT);
                recipientRepo.save(x);
            }));
            return;
        }
        String wamid = null, error = null;
        String cleanPhone = com.leads.util.PhoneNumberUtil.lastSignificantDigits(r.phone());
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("A broadcast send must not run inside a DB transaction (hard rule 2).");
        // Step 5.22 (owner decision A, at most once): record that the call starts. If the sender stops before
        // the result is saved, the recovery marks this recipient UNCONFIRMED instead of sending it again.
        Integer started = tx().execute(st -> recipientRepo.markAttempting(r.id(), broadcastId));
        if (started == null || started == 0) return; // no longer claimed by this run (taken over or deleted)
        try {
            if (cleanPhone == null || cleanPhone.isBlank()) throw new IllegalArgumentException("Invalid or missing phone number: " + r.phone());
            BroadcastRecipient view = BroadcastRecipient.builder().recipientPhone(r.phone()).recipientName(r.name()).build();
            wamid = graphApiClient.sendTemplateMessage(prepared.config(), cleanPhone, prepared.templateName(), language,
                    resolveComponentsForRecipient(bindings, view));
        } catch (WhatsAppApiException ex) {
            error = ex.getMessage();
        } catch (Exception ex) {
            error = "Unexpected error: " + ex.getMessage();
        }
        final String sentWamid = wamid;
        final String failure = error == null ? null : (error.length() > 500 ? error.substring(0, 500) : error);
        tx().executeWithoutResult(st -> {
            BroadcastRecipient x = recipientRepo.findByIdAndBroadcastId(r.id(), broadcastId).orElse(null);
            if (x == null) return;
            if (sentWamid != null) {
                x.setWamid(sentWamid);
                x.setStatus(BroadcastRecipientStatus.SENT);
                x.setSentAt(companyClock.serverNow());
                broadcastRepo.incrementSentCount(broadcastId);
            } else {
                x.setStatus(BroadcastRecipientStatus.FAILED);
                x.setFailedAt(companyClock.serverNow());
                x.setErrorMessage(failure);
                broadcastRepo.incrementFailedCount(broadcastId);
            }
            recipientRepo.save(x);
        });
        if (sentWamid != null) {
            try { // separate transaction: a chat-link problem never undoes the recorded send
                tx().executeWithoutResult(st -> {
                    Broadcast b = broadcastRepo.findById(broadcastId).orElseThrow();
                    BroadcastRecipient x = recipientRepo.findByIdAndBroadcastId(r.id(), broadcastId).orElseThrow();
                    linkBroadcastMessageToChat(prepared.config(), cleanPhone, b, x, sentWamid, language);
                });
            } catch (Exception ex) {
                log.warn("[BROADCAST] Could not link wamid {} to chat: {}", sentWamid, ex.getMessage());
            }
        }
    }

    /** COMPLETED once nothing is PENDING or SENDING_ITEM; otherwise it stays SENDING for the recovery job. */
    private void finishChunked(Long broadcastId) {
        tx().executeWithoutResult(st -> {
            Broadcast b = broadcastRepo.findById(broadcastId).orElse(null);
            if (b == null || b.getStatus() != BroadcastStatus.SENDING) return;
            long open = recipientRepo.countByBroadcastIdAndStatus(broadcastId, BroadcastRecipientStatus.PENDING)
                    + recipientRepo.countByBroadcastIdAndStatus(broadcastId, BroadcastRecipientStatus.SENDING_ITEM)
                    + recipientRepo.countByBroadcastIdAndStatus(broadcastId, BroadcastRecipientStatus.ATTEMPTING);
            if (open > 0) return;
            b.setStatus(BroadcastStatus.COMPLETED);
            b.setCompletedAt(companyClock.serverNow());
            broadcastRepo.save(b);
            log.info("[BROADCAST] ✓ Completed broadcast ID {} (chunked)", broadcastId);
        });
    }

    /**
     * Recovery (module 16 P1, P-8): resumes a chunked broadcast whose sender stopped (no heartbeat for
     * STALL_AFTER). Only broadcasts that have a heartbeat (started on the chunked path) are eligible: an
     * old single-transaction run rolled its results back, so resuming it would send everyone twice.
     * The broadcast's @Version makes sure only one node takes it over. Returns whether it was resumed.
     */
    @Override
    public void failScheduled(Long broadcastId, String code, String message) {
        tx().executeWithoutResult(st -> {
            access.record(Broadcast.class, broadcastId); // the scheduler's company scope (TenantAccess.inCompany)
            broadcastRepo.findById(broadcastId)
                .filter(b -> b.getStatus() == BroadcastStatus.SCHEDULED)
                .ifPresent(b -> {
                    b.setStatus(BroadcastStatus.FAILED);
                    b.setFailureCode(code);
                    b.setFailureMessage(message == null ? null : message.substring(0, Math.min(255, message.length())));
                    broadcastRepo.save(b);
                });
        });
    }

    @Override
    public boolean resumeStalled(Long broadcastId) {
        LocalDateTime cutoff = companyClock.serverNow().minus(STALL_AFTER);
        Boolean claimed;
        try {
            claimed = tx().execute(st -> {
                Broadcast b = broadcastRepo.findById(broadcastId).orElse(null);
                if (b == null || b.getDeletedAt() != null || b.getStatus() != BroadcastStatus.SENDING
                        || b.getLastHeartbeatAt() == null || !b.getLastHeartbeatAt().isBefore(cutoff)) return false;
                if (!flags.isOn(com.leads.flags.FeatureFlag.BROADCAST_CHUNKED_TX, b.getCompany().getOrganization().getId())) return false;
                b.setLastHeartbeatAt(companyClock.serverNow());
                broadcastRepo.saveAndFlush(b); // @Version: a concurrent take-over fails here
                int reset = recipientRepo.resetUnsentClaims(broadcastId);
                // At most once (Step 5.22, owner decision A): a call that started but was never recorded is not resent.
                int unconfirmed = recipientRepo.markUnconfirmedAttempts(broadcastId,
                        "Sending was interrupted during this message; it was not resent, to avoid a duplicate. Meta may or may not have delivered it.");
                log.warn("[BROADCAST RECOVERY] Resuming broadcast ID {} ({} claimed-but-unsent recipients back to PENDING, {} interrupted marked UNCONFIRMED)",
                        broadcastId, reset, unconfirmed);
                return true;
            });
        } catch (org.springframework.orm.ObjectOptimisticLockingFailureException ex) {
            log.info("[BROADCAST RECOVERY] Broadcast ID {} was taken over by another node", broadcastId);
            return false;
        }
        if (!Boolean.TRUE.equals(claimed)) return false;
        broadcastExecutor.submit(() -> executeBroadcastSend(broadcastId));
        return true;
    }

    /** The original single-transaction send (flag broadcast.chunked_tx OFF). Unchanged. */
    void executeSingleTransaction(Long broadcastId) {
        log.info("[BROADCAST] Starting broadcast send execution for ID {}", broadcastId);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            Broadcast broadcast;
            try {
                broadcast = broadcastRepo.findByIdWithConfig(broadcastId).orElse(null);
                if (broadcast == null || broadcast.getDeletedAt() != null) {
                    log.warn("[BROADCAST] Broadcast ID {} not found or deleted — aborting.", broadcastId);
                    return;
                }
            } catch (Exception ex) {
                log.error("[BROADCAST] Failed to load broadcast ID {} for sending", broadcastId, ex);
                return;
            }

            WhatsAppConfiguration config = broadcast.getWhatsappConfiguration();
            if (config == null) {
                log.error("[BROADCAST] No WhatsApp configuration linked to broadcast ID {} — marking FAILED", broadcastId);
                broadcast.setStatus(BroadcastStatus.FAILED);
                broadcastRepo.save(broadcast);
                return;
            }
            if (!Boolean.TRUE.equals(config.getIsActive())) {
                log.error("[BROADCAST] WhatsApp configuration ID {} is inactive for broadcast ID {} — marking FAILED",
                        config.getId(), broadcastId);
                broadcast.setStatus(BroadcastStatus.FAILED);
                broadcastRepo.save(broadcast);
                return;
            }

            log.info("[BROADCAST] Using WhatsApp config ID={} phoneNumberId={} for broadcast ID {}",
                    config.getId(), config.getPhoneNumberId(), broadcastId);

            // Resolve the exact Meta-registered language code (e.g. "en" vs "en_US")
            String targetLanguage = broadcast.getTemplateLanguage() != null ? broadcast.getTemplateLanguage() : "en";
            try {
                List<com.fasterxml.jackson.databind.JsonNode> liveTemplates = graphApiClient.listTemplates(config);
                log.info("[BROADCAST] Retrieved {} live Meta templates for broadcast ID {}", liveTemplates.size(), broadcastId);
                for (var t : liveTemplates) {
                    if (java.util.Objects.equals(broadcast.getTemplateName(), t.path("name").asText())) {
                        String metaLang = t.path("language").asText();
                        if (metaLang != null && !metaLang.isBlank()) {
                            targetLanguage = metaLang;
                            log.info("[BROADCAST] Resolved template '{}' Meta language: '{}'", broadcast.getTemplateName(), targetLanguage);
                            break;
                        }
                    }
                }
            } catch (Exception ex) {
                log.warn("[BROADCAST] Could not query Meta live templates (lang verification skipped): {}", ex.getMessage());
            }

            // Parse the template components JSON stored at broadcast creation time.
            // These are component-level binding descriptors, not pre-filled values.
            // resolveComponentsForRecipient() substitutes per-recipient values at send time.
            List<BroadcastComponentDto> componentBindings = parseComponentDtos(broadcast.getTemplateComponentsJson());

            List<BroadcastRecipient> recipients = recipientRepo.findByBroadcastIdAndStatus(broadcastId, BroadcastRecipientStatus.PENDING);
            log.info("[BROADCAST] Found {} PENDING recipients for broadcast ID {}", recipients.size(), broadcastId);

            if (recipients.isEmpty()) {
                log.warn("[BROADCAST] No PENDING recipients for broadcast ID {} — marking COMPLETED with 0 sent", broadcastId);
                broadcast.setStatus(BroadcastStatus.COMPLETED);
                broadcast.setCompletedAt(LocalDateTime.now());
                broadcastRepo.save(broadcast);
                return;
            }

            int sentCount = 0;
            int failedCount = 0;

            for (BroadcastRecipient recipient : recipients) {
                try {
                    String cleanPhone = com.leads.util.PhoneNumberUtil.lastSignificantDigits(recipient.getRecipientPhone());
                    if (cleanPhone == null || cleanPhone.isBlank()) {
                        throw new IllegalArgumentException("Invalid or missing phone number: " + recipient.getRecipientPhone());
                    }

                    // ── Issue #2 fix: resolve variable bindings per recipient ──
                    List<Map<String, Object>> resolvedComponents = resolveComponentsForRecipient(componentBindings, recipient);

                    log.info("[BROADCAST] Sending template '{}' (lang={}) to '{}'",
                            broadcast.getTemplateName(), targetLanguage, cleanPhone);
                    String wamid = graphApiClient.sendTemplateMessage(
                            config,
                            cleanPhone,
                            broadcast.getTemplateName(),
                            targetLanguage,
                            resolvedComponents
                    );

                    log.info("[BROADCAST] ✓ Sent to '{}' — wamid: {}", cleanPhone, wamid);
                    recipient.setWamid(wamid);
                    recipient.setStatus(BroadcastRecipientStatus.SENT);
                    recipient.setSentAt(LocalDateTime.now());
                    sentCount++;

                    // ── Issue #3 fix: link broadcast message to WhatsApp chat ──
                    try {
                        linkBroadcastMessageToChat(config, cleanPhone, broadcast, recipient, wamid, targetLanguage);
                    } catch (Exception ex) {
                        // Never let chat-link errors abort the broadcast itself
                        log.warn("[BROADCAST] ⚠ Could not link wamid {} to chat for '{}': {}", wamid, cleanPhone, ex.getMessage());
                    }

                } catch (WhatsAppApiException ex) {
                    log.error("[BROADCAST] ✗ WhatsApp API error for '{}': {}", recipient.getRecipientPhone(), ex.getMessage());
                    recipient.setStatus(BroadcastRecipientStatus.FAILED);
                    recipient.setFailedAt(LocalDateTime.now());
                    recipient.setErrorMessage(ex.getMessage() != null && ex.getMessage().length() > 500
                            ? ex.getMessage().substring(0, 500) : ex.getMessage());
                    failedCount++;
                } catch (Exception ex) {
                    log.error("[BROADCAST] ✗ Unexpected error for '{}'", recipient.getRecipientPhone(), ex);
                    recipient.setStatus(BroadcastRecipientStatus.FAILED);
                    recipient.setFailedAt(LocalDateTime.now());
                    recipient.setErrorMessage("Unexpected error: " + ex.getMessage());
                    failedCount++;
                }
                recipientRepo.save(recipient);
            }

            broadcast.setSentCount(broadcast.getSentCount() + sentCount);
            broadcast.setFailedCount(broadcast.getFailedCount() + failedCount);
            broadcast.setStatus(BroadcastStatus.COMPLETED);
            broadcast.setCompletedAt(LocalDateTime.now());
            broadcastRepo.save(broadcast);
            log.info("[BROADCAST] ✓ Completed broadcast ID {}: sent={}, failed={}", broadcastId, sentCount, failedCount);
        });
    }

    @Override
    @Transactional(readOnly = true)
    public Page<BroadcastRecipientDto> getBroadcastLogs(Long broadcastId, Pageable pageable) {
        access.permission("BROADCASTS:VIEW");
        refuseOwn();
        Broadcast broadcast = access.record(Broadcast.class, broadcastId); // F-1
        if (broadcast.getDeletedAt() != null) {
            throw new IllegalArgumentException("Broadcast not found: " + broadcastId);
        }
        Page<BroadcastRecipient> page = recipientRepo.findByBroadcastId(broadcastId, pageable);
        return page.map(this::mapRecipientToDto);
    }

    @Override
    @Transactional
    public void deleteBroadcast(Long broadcastId) {
        access.permission("BROADCASTS:DELETE");
        refuseOwn();
        access.record(Broadcast.class, broadcastId); // F-1
        Broadcast broadcast = broadcastRepo.findById(broadcastId)
                .filter(b -> b.getDeletedAt() == null)
                .orElseThrow(() -> new IllegalArgumentException("Broadcast not found: " + broadcastId));
        broadcast.setDeletedAt(LocalDateTime.now());
        broadcastRepo.save(broadcast);
    }

    /**
     * Updates delivery/read/failure status for a single broadcast recipient from a Meta webhook receipt.
     *
     * Uses PROPAGATION_REQUIRES_NEW so each recipient update runs in its own independent transaction.
     * This is critical: without it, if two receipts arrive in the same 2-second reconcile window,
     * an OptimisticLockException on one recipient's broadcast.setDeliveredCount() save would roll
     * back ALL updates in the reconcile() transaction — losing every recipient's delivered/read data.
     *
     * Broadcast aggregate counts (deliveredCount, readCount, failedCount) are updated via direct
     * SQL increments to avoid optimistic locking conflicts when multiple recipients update the same
     * broadcast row concurrently.
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void updateRecipientStatusFromWebhook(String wamid, String statusStr, String errorDetail) {
        if (wamid == null || statusStr == null) return;

        BroadcastRecipient recipient = recipientRepo.findByWamid(wamid).orElse(null);
        if (recipient == null) return;

        BroadcastRecipientStatus nextStatus;
        try {
            nextStatus = BroadcastRecipientStatus.valueOf(statusStr.toUpperCase(Locale.ROOT));
        } catch (Exception e) {
            log.warn("[BROADCAST WEBHOOK] Unknown status '{}' for wamid={} — skipping", statusStr, wamid);
            return;
        }

        BroadcastRecipientStatus currentStatus = recipient.getStatus();
        if (currentStatus == nextStatus) {
            log.debug("[BROADCAST WEBHOOK] wamid={} already has status {} — no-op", wamid, currentStatus);
            return;
        }

        // Prevent regressing: READ > DELIVERED, DELIVERED > SENT, etc.
        if (currentStatus == BroadcastRecipientStatus.READ) return;
        if (currentStatus == BroadcastRecipientStatus.DELIVERED
                && nextStatus != BroadcastRecipientStatus.READ) return;

        Long broadcastId = recipient.getBroadcast().getId(); // proxy ID access — safe, no full load needed
        LocalDateTime now = LocalDateTime.now();

        log.info("[BROADCAST WEBHOOK] wamid={} status {} → {}", wamid, currentStatus, nextStatus);

        if (nextStatus == BroadcastRecipientStatus.DELIVERED) {
            recipient.setStatus(BroadcastRecipientStatus.DELIVERED);
            recipient.setDeliveredAt(now);
            recipientRepo.save(recipient);
            // Atomic SQL increment to avoid @Version / OptimisticLockException
            broadcastRepo.incrementDeliveredCount(broadcastId);

        } else if (nextStatus == BroadcastRecipientStatus.READ) {
            // If not already marked DELIVERED, count it as delivered too
            if (currentStatus != BroadcastRecipientStatus.DELIVERED) {
                if (recipient.getDeliveredAt() == null) recipient.setDeliveredAt(now);
                broadcastRepo.incrementDeliveredCount(broadcastId);
            }
            recipient.setStatus(BroadcastRecipientStatus.READ);
            recipient.setReadAt(now);
            recipientRepo.save(recipient);
            broadcastRepo.incrementReadCount(broadcastId);

        } else if (nextStatus == BroadcastRecipientStatus.FAILED) {
            recipient.setStatus(BroadcastRecipientStatus.FAILED);
            recipient.setFailedAt(now);
            recipient.setErrorMessage(errorDetail);
            recipientRepo.save(recipient);
            broadcastRepo.incrementFailedCount(broadcastId);
        }
    }

    // ──────────────────────────────────────────────────────────────
    // Module 16 P1 part 2 (P-10): streamed audience, flag broadcast.chunked_tx
    // ──────────────────────────────────────────────────────────────

    /** Rows read per keyset page and recipients inserted per batch (the IT profile lowers it to exercise paging). */
    @org.springframework.beans.factory.annotation.Value("${broadcast.audience.page-size:500}")
    private int audiencePageSize = 500;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager em;

    /**
     * Same recipients, same order and same de-duplication as {@link #resolveRecipients}, but the
     * audience is read in keyset pages (id &gt; last id) of plain columns and inserted in batches, with
     * the persistence context cleared after each batch: memory no longer grows with the company's size.
     * Returns the number of recipients inserted.
     */
    private int streamRecipients(Long broadcastId, Long companyId, BroadcastCreateRequest request) {
        Set<String> seenPhones = new HashSet<>();
        List<BroadcastRecipient> batch = new ArrayList<>();
        int total = 0;
        org.springframework.data.domain.PageRequest page = org.springframework.data.domain.PageRequest.of(0, audiencePageSize);

        if (request.getAudienceType() == BroadcastAudienceType.ALL_LEADS) {
            long after = 0;
            while (true) {
                List<Object[]> rows = leadRepo.broadcastAudiencePage(companyId, after, page);
                if (rows.isEmpty()) break;
                for (Object[] row : rows) {
                    Long id = (Long) row[0];
                    String phone = row[1] != null ? (String) row[1] : (String) row[2];
                    if (phone != null && seenPhones.add(phone)) {
                        batch.add(BroadcastRecipient.builder()
                                .broadcast(em.getReference(Broadcast.class, broadcastId))
                                .lead(em.getReference(Lead.class, id))
                                .recipientPhone(phone)
                                .recipientName(row[3] + (row[4] != null ? " " + row[4] : ""))
                                .status(BroadcastRecipientStatus.PENDING)
                                .build());
                    }
                    after = id;
                }
                total += flushBatch(batch);
            }
        } else if (request.getAudienceType() == BroadcastAudienceType.CUSTOM_NUMBERS) {
            if (request.getCustomNumbers() == null || request.getCustomNumbers().isEmpty()) return 0;
            List<String> cleanedPhones = request.getCustomNumbers().stream()
                    .filter(p -> p != null && !p.isBlank())
                    .map(p -> com.leads.util.PhoneNumberUtil.lastSignificantDigits(p.trim()))
                    .filter(p -> !p.isBlank())
                    .distinct()
                    .collect(Collectors.toList());
            Map<String, Object[]> phoneToCustomer = new HashMap<>();
            for (int i = 0; i < cleanedPhones.size(); i += audiencePageSize) {
                List<String> slice = cleanedPhones.subList(i, Math.min(cleanedPhones.size(), i + audiencePageSize));
                for (Object[] row : customerRepo.broadcastAudienceByPhones(companyId, slice)) phoneToCustomer.put((String) row[1], row);
            }
            for (String cleanPhone : cleanedPhones) {
                if (!seenPhones.add(cleanPhone)) continue;
                Object[] matched = phoneToCustomer.get(cleanPhone);
                batch.add(BroadcastRecipient.builder()
                        .broadcast(em.getReference(Broadcast.class, broadcastId))
                        .customer(matched != null ? em.getReference(Customer.class, (Long) matched[0]) : null)
                        .recipientPhone(cleanPhone)
                        .recipientName(matched != null ? (String) matched[2] : cleanPhone)
                        .status(BroadcastRecipientStatus.PENDING)
                        .build());
                if (batch.size() >= audiencePageSize) total += flushBatch(batch);
            }
            total += flushBatch(batch);
        } else {
            // ALL_CUSTOMERS, and SPECIFIC_TAGS / SPECIFIC_SEGMENT fall back to every customer (as before)
            long after = 0;
            while (true) {
                List<Object[]> rows = customerRepo.broadcastAudiencePage(companyId, after, page);
                if (rows.isEmpty()) break;
                for (Object[] row : rows) {
                    Long id = (Long) row[0];
                    String phone = (String) row[1];
                    if (phone != null && seenPhones.add(phone)) {
                        batch.add(BroadcastRecipient.builder()
                                .broadcast(em.getReference(Broadcast.class, broadcastId))
                                .customer(em.getReference(Customer.class, id))
                                .recipientPhone(phone)
                                .recipientName((String) row[2])
                                .status(BroadcastRecipientStatus.PENDING)
                                .build());
                    }
                    after = id;
                }
                total += flushBatch(batch);
            }
        }
        return total;
    }

    private int flushBatch(List<BroadcastRecipient> batch) {
        int n = batch.size();
        if (n == 0) return 0;
        recipientRepo.saveAll(batch);
        recipientRepo.flush();
        em.clear();
        batch.clear();
        return n;
    }

    /** D14 (module 16 P1 part 2): broadcasts are a manager feature; an OWN role holding BROADCASTS rights is refused. */
    private void refuseOwn() {
        if (access.ownerFilter() != null)
            throw new org.springframework.security.access.AccessDeniedException("Broadcasts are not available to roles that see only their own records.");
    }

    private List<BroadcastRecipient> resolveRecipients(Broadcast broadcast, BroadcastCreateRequest request) {
        List<BroadcastRecipient> recipients = new ArrayList<>();
        Set<String> seenPhones = new HashSet<>();

        if (request.getAudienceType() == BroadcastAudienceType.ALL_CUSTOMERS) {
            List<Customer> customers = customerRepo.findByCompanyId(broadcast.getCompany().getId());
            for (Customer c : customers) {
                if (c.getMobileNormalized() != null && seenPhones.add(c.getMobileNormalized())) {
                    recipients.add(BroadcastRecipient.builder()
                            .broadcast(broadcast)
                            .customer(c)
                            .recipientPhone(c.getMobileNormalized())
                            .recipientName(c.getName())
                            .status(BroadcastRecipientStatus.PENDING)
                            .build());
                }
            }
        } else if (request.getAudienceType() == BroadcastAudienceType.ALL_LEADS) {
            List<Lead> leads = leadRepo.findByCompanyId(broadcast.getCompany().getId());
            for (Lead l : leads) {
                String phone = l.getPhone() != null ? l.getPhone() : l.getWhatsappNumber();
                if (phone != null && seenPhones.add(phone)) {
                    recipients.add(BroadcastRecipient.builder()
                            .broadcast(broadcast)
                            .lead(l)
                            .recipientPhone(phone)
                            .recipientName(l.getFirstName() + (l.getLastName() != null ? " " + l.getLastName() : ""))
                            .status(BroadcastRecipientStatus.PENDING)
                            .build());
                }
            }
        } else if (request.getAudienceType() == BroadcastAudienceType.CUSTOM_NUMBERS) {
            if (request.getCustomNumbers() != null && !request.getCustomNumbers().isEmpty()) {

                // Normalize all incoming phone numbers first so they match the DB format
                List<String> cleanedPhones = request.getCustomNumbers().stream()
                        .filter(p -> p != null && !p.isBlank())
                        .map(p -> com.leads.util.PhoneNumberUtil.lastSignificantDigits(p.trim()))
                        .filter(p -> !p.isBlank())
                        .distinct()
                        .collect(Collectors.toList());

                // Batch-load all customers for this company whose normalized phone is in
                // our set — one query instead of N individual lookups.
                // Build a phone → Customer map for O(1) lookup per recipient below.
                Map<String, Customer> phoneToCustomer = new HashMap<>();
                if (!cleanedPhones.isEmpty()) {
                    List<Customer> matchedCustomers = customerRepo.findByCompanyId(broadcast.getCompany().getId())
                            .stream()
                            .filter(c -> c.getMobileNormalized() != null
                                    && cleanedPhones.contains(c.getMobileNormalized()))
                            .collect(Collectors.toList());
                    matchedCustomers.forEach(c -> phoneToCustomer.put(c.getMobileNormalized(), c));
                    log.info("[BROADCAST] CUSTOM_NUMBERS: {} phones supplied, {} matched existing customers",
                            cleanedPhones.size(), phoneToCustomer.size());
                }

                for (String cleanPhone : cleanedPhones) {
                    if (seenPhones.add(cleanPhone)) {
                        Customer matchedCustomer = phoneToCustomer.get(cleanPhone);
                        // Use real customer name when available; fall back to the phone
                        // number itself (never the generic "Custom Contact" string, which
                        // would produce a meaningless {{1}} value in template messages).
                        String recipientName = matchedCustomer != null
                                ? matchedCustomer.getName()
                                : cleanPhone;
                        recipients.add(BroadcastRecipient.builder()
                                .broadcast(broadcast)
                                .customer(matchedCustomer)          // null if unmatched — that's fine
                                .recipientPhone(cleanPhone)
                                .recipientName(recipientName)
                                .status(BroadcastRecipientStatus.PENDING)
                                .build());
                    }
                }
            }
        } else {
            // For SPECIFIC_TAGS or SPECIFIC_SEGMENT fallback to active customers
            List<Customer> customers = customerRepo.findByCompanyId(broadcast.getCompany().getId());
            for (Customer c : customers) {
                if (c.getMobileNormalized() != null && seenPhones.add(c.getMobileNormalized())) {
                    recipients.add(BroadcastRecipient.builder()
                            .broadcast(broadcast)
                            .customer(c)
                            .recipientPhone(c.getMobileNormalized())
                            .recipientName(c.getName())
                            .status(BroadcastRecipientStatus.PENDING)
                            .build());
                }
            }
        }
        return recipients;
    }

    // ──────────────────────────────────────────────────────────────
    // Issue #2: Variable Binding Resolution
    // ──────────────────────────────────────────────────────────────

    /**
     * Parses the stored templateComponentsJson into a list of BroadcastComponentDto
     * descriptors containing binding keys (recipientName, recipientPhone, static).
     * Returns null if the JSON is absent or malformed.
     */
    private List<BroadcastComponentDto> parseComponentDtos(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            List<BroadcastComponentDto> dtos = objectMapper.readValue(json, new TypeReference<>() {});
            return (dtos == null || dtos.isEmpty()) ? null : dtos;
        } catch (Exception ex) {
            log.warn("[BROADCAST] Could not parse component bindings JSON: {}", ex.getMessage());
            return null;
        }
    }

    /**
     * Resolves variable bindings from the component descriptors per recipient.
     *
     * Each BroadcastParameterDto carries a "binding" key:
     *   "recipientName"  → recipient.getRecipientName()
     *   "recipientPhone" → recipient.getRecipientPhone()
     *   "static" or null → use the literal text field as-is
     *
     * This converts the binding descriptors into the concrete List<Map> structure
     * expected by WhatsAppGraphApiClient.sendTemplateMessage() / Meta Cloud API.
     */
    private List<Map<String, Object>> resolveComponentsForRecipient(
            List<BroadcastComponentDto> componentDtos, BroadcastRecipient recipient) {
        if (componentDtos == null || componentDtos.isEmpty()) return null;
        List<Map<String, Object>> result = componentDtos.stream().map(dto -> {
            Map<String, Object> map = new HashMap<>();
            map.put("type", dto.getType() != null ? dto.getType().toLowerCase() : "body");
            if (dto.getParameters() != null && !dto.getParameters().isEmpty()) {
                List<Map<String, Object>> params = dto.getParameters().stream().map(p -> {
                    Map<String, Object> pMap = new HashMap<>();
                    pMap.put("type", p.getType() != null ? p.getType() : "text");
                    // Resolve the binding to get the actual text value for this recipient
                    String resolvedText;
                    String binding = p.getBinding();
                    if ("recipientName".equals(binding)) {
                        resolvedText = recipient.getRecipientName() != null ? recipient.getRecipientName() : "";
                    } else if ("recipientPhone".equals(binding)) {
                        resolvedText = recipient.getRecipientPhone() != null ? recipient.getRecipientPhone() : "";
                    } else {
                        // "static" binding or no binding — use the literal text value
                        resolvedText = p.getText() != null ? p.getText() : "";
                    }
                    pMap.put("text", resolvedText);
                    return pMap;
                }).collect(Collectors.toList());
                map.put("parameters", params);
            }
            return map;
        }).collect(Collectors.toList());
        return result.isEmpty() ? null : result;
    }

    // ──────────────────────────────────────────────────────────────
    // Issue #3: Broadcast → WhatsApp Chat Linker
    // ──────────────────────────────────────────────────────────────

    /**
     * After a broadcast template is sent to a recipient, this method ensures
     * the message appears in the WhatsApp inbox so agents can see and reply.
     *
     * Flow:
     *  1. Look up an existing WhatsAppConversation for this phone + number
     *  2. If none exists, create one (same as when a customer first messages in)
     *  3. Create a WhatsAppMessage record (OUTBOUND, TEMPLATE, status=SENT)
     *     with broadcast_id set so the UI can show the "Broadcast" badge
     *  4. Update conversation.lastMessageAt and lastMessageText
     *
     * Errors here must NOT abort the broadcast — caller wraps in try-catch.
     */
    private void linkBroadcastMessageToChat(
            WhatsAppConfiguration config, String cleanPhone,
            Broadcast broadcast, BroadcastRecipient recipient,
            String wamid, String templateLanguage) {

        Long companyId = broadcast.getCompany().getId();
        String phoneNumberId = config.getPhoneNumberId();

        // Find or create the conversation for this recipient phone
        WhatsAppConversation conversation = conversationRepo
                .findByCompanyIdAndCustomerWaIdAndReceivingPhoneNumberId(companyId, cleanPhone, phoneNumberId)
                .orElseGet(() -> {
                    // Create a new conversation — the broadcast is the first outbound contact
                    String recipientName = recipient.getRecipientName() != null
                            ? recipient.getRecipientName() : cleanPhone;
                    WhatsAppConversation newConv = WhatsAppConversation.builder()
                            .company(broadcast.getCompany())
                            .branch(broadcast.getBranch())
                            .receivingPhoneNumberId(phoneNumberId)
                            .customerWaId(cleanPhone)
                            .customerName(recipientName)
                            .lead(recipient.getLead())
                            .chatStatus("OPEN")
                            .lastMessageAt(LocalDateTime.now())
                            .lastMessageText("[Broadcast: " + broadcast.getTemplateName() + "]")
                            .build();
                    log.info("[BROADCAST CHAT] Creating new conversation for phone={} company={}",
                            cleanPhone, companyId);
                    return conversationRepo.save(newConv);
                });

        // Create the WhatsAppMessage row for this broadcast template send
        WhatsAppMessage msg = WhatsAppMessage.builder()
                .conversation(conversation)
                .wamid(wamid)
                .direction(MessageDirection.OUTBOUND)
                .messageType("TEMPLATE")
                .templateName(broadcast.getTemplateName())
                .templateLanguage(templateLanguage)
                .bodyText("[Broadcast template: " + broadcast.getTemplateName() + "]")
                .status(MessageStatus.SENT)
                .broadcast(broadcast)
                .build();
        messageRepo.save(msg);

        // Update conversation's last message metadata so it floats to the top of the inbox
        conversation.setLastMessageAt(LocalDateTime.now());
        conversation.setLastMessageText("[Broadcast: " + broadcast.getTemplateName() + "]");
        conversationRepo.save(conversation);

        log.info("[BROADCAST CHAT] ✓ Linked wamid={} to conversation ID={} for phone={}",
                wamid, conversation.getId(), cleanPhone);
    }

    private List<Map<String, Object>> parseComponents(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            List<BroadcastComponentDto> dtos = objectMapper.readValue(json, new TypeReference<>() {});
            if (dtos == null || dtos.isEmpty()) return null;
            List<Map<String, Object>> result = dtos.stream().map(dto -> {
                Map<String, Object> map = new HashMap<>();
                map.put("type", dto.getType() != null ? dto.getType().toLowerCase() : "body");
                if (dto.getParameters() != null && !dto.getParameters().isEmpty()) {
                    List<Map<String, Object>> params = dto.getParameters().stream().map(p -> {
                        Map<String, Object> pMap = new HashMap<>();
                        pMap.put("type", p.getType() != null ? p.getType() : "text");
                        pMap.put("text", p.getText());
                        return pMap;
                    }).collect(Collectors.toList());
                    map.put("parameters", params);
                }
                return map;
            }).collect(Collectors.toList());
            return result.isEmpty() ? null : result;
        } catch (Exception ex) {
            log.warn("Could not parse broadcast component JSON", ex);
            return null;
        }
    }

    private BroadcastDto mapToDto(Broadcast broadcast) {
        return BroadcastDto.builder()
                .id(broadcast.getId())
                .companyId(broadcast.getCompany().getId())
                .branchId(broadcast.getBranch() != null ? broadcast.getBranch().getId() : null)
                .branchName(broadcast.getBranch() != null ? broadcast.getBranch().getName() : null)
                .whatsappConfigurationId(broadcast.getWhatsappConfiguration() != null ? broadcast.getWhatsappConfiguration().getId() : null)
                .whatsappPhoneNumber(broadcast.getWhatsappConfiguration() != null ? broadcast.getWhatsappConfiguration().getDisplayPhoneNumber() : null)
                .name(broadcast.getName())
                .templateName(broadcast.getTemplateName())
                .templateLanguage(broadcast.getTemplateLanguage())
                .templateComponentsJson(broadcast.getTemplateComponentsJson())
                .audienceType(broadcast.getAudienceType())
                .audienceFilterJson(broadcast.getAudienceFilterJson())
                .status(broadcast.getStatus())
                .scheduledAt(broadcast.getScheduledAt())
                .sentAt(broadcast.getSentAt())
                .completedAt(broadcast.getCompletedAt())
                .totalRecipients(broadcast.getTotalRecipients())
                .sentCount(broadcast.getSentCount())
                .deliveredCount(broadcast.getDeliveredCount())
                .readCount(broadcast.getReadCount())
                .failedCount(broadcast.getFailedCount())
                .failureCode(broadcast.getFailureCode())
                .failureMessage(broadcast.getFailureMessage())
                .createdByUserName(broadcast.getCreatedBy() != null ? broadcast.getCreatedBy().getFirstName() + " " + broadcast.getCreatedBy().getLastName() : null)
                .createdAt(broadcast.getCreatedAt())
                .updatedAt(broadcast.getUpdatedAt())
                .build();
    }

    private BroadcastRecipientDto mapRecipientToDto(BroadcastRecipient recipient) {
        return BroadcastRecipientDto.builder()
                .id(recipient.getId())
                .broadcastId(recipient.getBroadcast().getId())
                .customerId(recipient.getCustomer() != null ? recipient.getCustomer().getId() : null)
                .leadId(recipient.getLead() != null ? recipient.getLead().getId() : null)
                .recipientPhone(recipient.getRecipientPhone())
                .recipientName(recipient.getRecipientName())
                .wamid(recipient.getWamid())
                .status(recipient.getStatus())
                .errorMessage(recipient.getErrorMessage())
                .sentAt(recipient.getSentAt())
                .deliveredAt(recipient.getDeliveredAt())
                .readAt(recipient.getReadAt())
                .failedAt(recipient.getFailedAt())
                .createdAt(recipient.getCreatedAt())
                .build();
    }
}
