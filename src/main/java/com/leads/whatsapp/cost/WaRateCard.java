package com.leads.whatsapp.cost;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.platform.PlatformAudit;
import com.leads.platform.PlatformTokens;
import com.leads.service.CompanyClock;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Module 23 P3: the platform-maintained WhatsApp rate card (Meta's published list rates, no markup). A rate applies
 * from its {@code valid_from} (a UTC date) until the next rate of the same market, category and currency. The
 * estimate on a charge row is a snapshot: a later rate never changes it. Only charges that had no rate at all are
 * filled in when a rate is added for their date.
 */
@Component
@RequiredArgsConstructor
public class WaRateCard {

    /** Currencies Meta publishes rate cards in (2026-12). */
    static final Set<String> CURRENCIES = Set.of("AED", "ARS", "AUD", "BRL", "CLP", "COP", "EUR", "GBP", "IDR", "INR", "MXN", "MYR", "PEN",
            "SAR", "SGD", "USD");

    private final JdbcTemplate jdbc;
    private final PlatformAudit audit;

    public record Rate(long id, BigDecimal unitCost, String currency) { }

    public record NewRate(String market, String category, String currency, BigDecimal unitCost, LocalDate validFrom, String sourceNote) { }

    /** The rate for a message at {@code at} (server time): the company's currency first, else USD. */
    public Optional<Rate> find(String market, String category, String companyCurrency, LocalDateTime at) {
        if (market == null || category == null || at == null) return Optional.empty();
        LocalDate day = at.atZone(CompanyClock.SERVER_ZONE).withZoneSameInstant(ZoneOffset.UTC).toLocalDate();
        String preferred = companyCurrency == null ? "USD" : companyCurrency;
        List<Rate> r = jdbc.query("SELECT id, unit_cost, currency FROM wa_rate_card WHERE market = ? AND category = ? AND currency IN (?, 'USD') "
                        + "AND valid_from <= ? AND (valid_to IS NULL OR valid_to > ?) ORDER BY (currency = ?) DESC LIMIT 1",
                (rs, i) -> new Rate(rs.getLong(1), rs.getBigDecimal(2), rs.getString(3)), market, category, preferred, day, day, preferred);
        return r.stream().findFirst();
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return jdbc.queryForList("SELECT id, market, category, currency, unit_cost AS unitCost, valid_from AS validFrom, valid_to AS validTo, "
                + "source_note AS sourceNote, created_at AS createdAt FROM wa_rate_card ORDER BY market, category, currency, valid_from DESC");
    }

    /** Adds (or, for the same start date, replaces) a rate; closes the previous one; fills charges that had no rate. Audited. */
    @Transactional
    public Map<String, Object> add(PlatformTokens.Principal me, NewRate r) {
        if (r == null) throw validation("market, category, currency, unitCost and validFrom are required.");
        WhatsAppPricing.Market market = WhatsAppPricing.market(r.market());
        if (market == null) throw validation("Unknown market. Use one of " + List.of(WhatsAppPricing.Market.values()) + ".");
        WhatsAppPricing.Category category = WhatsAppPricing.rateCategory(r.category());
        if (category == null) throw validation("Unknown category. Use one of " + List.of(WhatsAppPricing.Category.values()) + ".");
        String currency = r.currency() == null ? "" : r.currency().trim().toUpperCase(Locale.ROOT);
        if (!CURRENCIES.contains(currency)) throw validation("Unknown currency. Use one Meta publishes rates in: " + CURRENCIES.stream().sorted().toList() + ".");
        // IDR, COP and CLP list rates are in the hundreds per message.
        if (r.unitCost() == null || r.unitCost().signum() < 0 || r.unitCost().compareTo(new BigDecimal("100000")) > 0)
            throw validation("unitCost must be between 0 and 100000 (per message).");
        if (r.validFrom() == null) throw validation("validFrom (a date) is required.");
        String note = r.sourceNote() == null ? null : r.sourceNote().trim();
        if (note != null && note.length() > 255) throw validation("sourceNote can have at most 255 characters.");

        jdbc.update("INSERT INTO wa_rate_card (market, category, currency, unit_cost, valid_from, source_note, created_by) VALUES (?,?,?,?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE unit_cost = VALUES(unit_cost), source_note = VALUES(source_note), created_by = VALUES(created_by)",
                market.name(), category.name(), currency, r.unitCost(), r.validFrom(), note, me.id());
        closeSeries(market.name(), category.name(), currency);
        Map<String, Object> row = jdbc.queryForMap("SELECT id, valid_to FROM wa_rate_card WHERE market = ? AND category = ? AND currency = ? AND valid_from = ?",
                market.name(), category.name(), currency, r.validFrom());
        long id = ((Number) row.get("id")).longValue();
        java.sql.Date validTo = (java.sql.Date) row.get("valid_to");
        int filled = fillUnpriced(id, market.name(), category.name(), currency, r.unitCost(), r.validFrom(), validTo == null ? null : validTo.toLocalDate());
        audit.record(null, me.id(), "POST /platform/wa-rate-card", "wa-rate", id,
                Map.of("market", market.name(), "category", category.name(), "currency", currency, "unitCost", r.unitCost(),
                        "validFrom", r.validFrom().toString(), "filledCharges", filled));
        return Map.of("id", id, "filledCharges", filled);
    }

    /** Removes a mistaken rate. Estimates already taken from it stay as they are. Audited. */
    @Transactional
    public void delete(PlatformTokens.Principal me, long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT market, category, currency FROM wa_rate_card WHERE id = ?", id);
        if (rows.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Rate not found.");
        Map<String, Object> r = rows.get(0);
        jdbc.update("DELETE FROM wa_rate_card WHERE id = ?", id);
        closeSeries((String) r.get("market"), (String) r.get("category"), (String) r.get("currency"));
        audit.record(null, me.id(), "DELETE /platform/wa-rate-card/{id}", "wa-rate", id, Map.of("market", r.get("market"), "category", r.get("category"),
                "currency", r.get("currency")));
    }

    /** valid_to of each rate = valid_from of the next one in its series (computed here: MySQL cannot read the updated table in a subquery). */
    private void closeSeries(String market, String category, String currency) {
        List<Map<String, Object>> series = jdbc.queryForList("SELECT id, valid_from FROM wa_rate_card WHERE market = ? AND category = ? AND currency = ? "
                + "ORDER BY valid_from", market, category, currency);
        for (int i = 0; i < series.size(); i++) {
            Object next = i + 1 < series.size() ? series.get(i + 1).get("valid_from") : null;
            jdbc.update("UPDATE wa_rate_card SET valid_to = ? WHERE id = ?", next, series.get(i).get("id"));
        }
    }

    /** Charges with no rate yet in this rate's window and market/category, for companies using its currency (or any, for USD). */
    private int fillUnpriced(long rateId, String market, String category, String currency, BigDecimal unitCost, LocalDate from, LocalDate to) {
        LocalDateTime start = from.atStartOfDay(ZoneOffset.UTC).withZoneSameInstant(CompanyClock.SERVER_ZONE).toLocalDateTime();
        LocalDateTime end = to == null ? null : to.atStartOfDay(ZoneOffset.UTC).withZoneSameInstant(CompanyClock.SERVER_ZONE).toLocalDateTime();
        return jdbc.update("UPDATE whatsapp_message_charges ch JOIN companies co ON co.id = ch.company_id "
                        + "SET ch.estimated_cost = ?, ch.currency = ?, ch.rate_card_id = ? "
                        + "WHERE ch.rate_card_id IS NULL AND ch.chargeable = 1 AND ch.recipient_market = ? AND ch.category = ? "
                        + "AND ch.occurred_at >= ? AND (? IS NULL OR ch.occurred_at < ?) AND (co.currency = ? OR ? = 'USD')",
                unitCost, currency, rateId, market, category, start, end, end, currency, currency);
    }

    private static ApiException validation(String m) { return new ApiException(ErrorCode.VALIDATION_FAILED, m); }
}
