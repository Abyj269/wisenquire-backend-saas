package com.leads.whatsapp.cost;

import com.leads.dto.whatsapp.WhatsAppWebhookPayload;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.service.CompanyClock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Module 23 P3: stores Meta's price for a message from a status webhook (flag {@code wa.cost_display}, per org).
 * <ul>
 *   <li>The org, company and branch come from the receiving number's configuration (the caller resolved it from the
 *   webhook's phone_number_id), never from the payload.</li>
 *   <li>One row per wamid: Meta sends pricing on delivered and again on read, and may redeliver a webhook; the first
 *   one is kept (INSERT ... ON DUPLICATE KEY).</li>
 *   <li>The estimate is taken from the rate card now and stored; a free message (type not REGULAR) costs 0.</li>
 * </ul>
 * One short auto-commit statement each; never an external call.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WhatsAppChargeCapture {

    private final JdbcTemplate jdbc;
    private final FeatureFlags flags;
    private final WaRateCard rates;

    /** Stores the charge for one status event that carries pricing; anything else is ignored. */
    public void capture(long companyId, long branchId, String phoneNumberId, WhatsAppWebhookPayload.Status status) {
        WhatsAppWebhookPayload.Pricing pricing = status == null ? null : status.getPricing();
        if (pricing == null || status.getId() == null || status.getId().isBlank() || status.getId().length() > 255) return;
        long epoch;
        try { epoch = Long.parseLong(status.getTimestamp()); } catch (RuntimeException e) { return; }
        if (epoch <= 0) return;

        List<Map<String, Object>> company = jdbc.queryForList("SELECT organization_id, currency FROM companies WHERE id = ?", companyId);
        if (company.isEmpty()) return;
        long org = ((Number) company.get(0).get("organization_id")).longValue();
        if (!flags.isOn(FeatureFlag.WA_COST_DISPLAY, org)) return;

        String category = WhatsAppPricing.category(pricing.getCategory());
        String type = WhatsAppPricing.type(pricing.getType());
        boolean chargeable = WhatsAppPricing.chargeable(type, pricing.getBillable());
        WhatsAppPricing.Market market = WhatsAppPricing.marketOf(status.getRecipientId());
        LocalDateTime occurredAt = LocalDateTime.ofInstant(Instant.ofEpochSecond(epoch), CompanyClock.SERVER_ZONE);
        String companyCurrency = (String) company.get(0).get("currency");

        BigDecimal estimate = null;
        String currency = null;
        Long rateId = null;
        if (!chargeable) {
            estimate = BigDecimal.ZERO;
            currency = companyCurrency;
        } else if (market != null) {
            Optional<WaRateCard.Rate> rate = rates.find(market.name(), category, companyCurrency, occurredAt);
            if (rate.isPresent()) {
                estimate = rate.get().unitCost();
                currency = rate.get().currency();
                rateId = rate.get().id();
            }
        }
        String conversationId = status.getConversation() == null ? null : status.getConversation().getId();
        if (conversationId != null && conversationId.length() > 100) conversationId = null;
        String model = pricing.getPricingModel() == null ? null : pricing.getPricingModel().trim();
        if (model != null && model.length() > 16) model = model.substring(0, 16);

        jdbc.update("INSERT INTO whatsapp_message_charges (organization_id, company_id, branch_id, phone_number_id, wamid, conversation_id, "
                        + "category, pricing_type, pricing_model, billable, chargeable, recipient_market, estimated_cost, currency, rate_card_id, occurred_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE id = id",
                org, companyId, branchId, phoneNumberId, status.getId(), conversationId, category, type, model, pricing.getBillable(),
                chargeable, market == null ? null : market.name(), estimate, currency, rateId, occurredAt);
    }
}
