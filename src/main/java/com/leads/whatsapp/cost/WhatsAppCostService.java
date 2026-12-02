package com.leads.whatsapp.cost;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.model.entity.Company;
import com.leads.service.CompanyClock;
import com.leads.service.TenantAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Module 23 P3: WhatsApp cost views (estimate and, where synced, Meta's actual cost) and the per-company cost
 * settings. Display only: the tenant pays Meta directly.
 * <ul>
 *   <li>Company and branch scope through {@link TenantAccess}; branch-level users see only their branches.</li>
 *   <li>Costs are a manager view: a user under the OWN data scope gets 403 (same rule as company reports).</li>
 *   <li>Dates are company days (D15): {@link CompanyClock#range}; month-to-date by default.</li>
 *   <li>Amounts are summed per currency, never converted.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class WhatsAppCostService {

    static final int MAX_DAYS = 366;

    private final JdbcTemplate jdbc;
    private final TenantAccess access;
    private final FeatureFlags flags;
    private final CompanyClock companyClock;

    public enum GroupBy { NUMBER, BRANCH, CATEGORY }

    public record Money(String currency, BigDecimal amount) { }

    /** One group (a number, a branch, a category or, in the organization view, a company). */
    public record CostRow(String key, String name, long messages, long charged, long unpriced, List<Money> estimated, List<Money> actual) { }

    public record Threshold(BigDecimal amount, String currency, BigDecimal monthToDate, boolean exceeded) { }

    public record CostView(boolean enabled, String label, Long organizationId, Long companyId, Long branchId, String timezone, LocalDate from,
                           LocalDate to, String groupBy, List<CostRow> rows, CostRow total, LocalDateTime actualsSyncedAt, Threshold threshold) { }

    public record CostSettings(Long companyId, BigDecimal alertThreshold, String alertCurrency, boolean sendLimitEnabled,
                               Integer monthlyBusinessInitiatedLimit, boolean sendLimitAvailable, String companyCurrency) { }

    public record CostSettingsRequest(BigDecimal alertThreshold, String alertCurrency, Boolean sendLimitEnabled, Integer monthlyBusinessInitiatedLimit) { }

    // ------------------------------------------------------------------ views

    @Transactional(readOnly = true)
    public CostView costs(Long companyId, Long branchId, LocalDate from, LocalDate to, String groupBy) {
        if (companyId == null) throw new IllegalArgumentException("companyId is required.");
        access.scope(companyId, branchId);
        refuseOwn();
        Company company = access.company(companyId);
        long org = company.getOrganization().getId();
        GroupBy by = groupBy(groupBy);
        LocalDate[] days = days(company, from, to);
        if (!flags.isOn(FeatureFlag.WA_COST_DISPLAY, org))
            return new CostView(false, WhatsAppPricing.LABEL, org, companyId, branchId, companyClock.zone(company).getId(), days[0], days[1],
                    by.name().toLowerCase(Locale.ROOT), List.of(), emptyTotal(), null, null);

        List<Long> branches = branchId != null ? List.of(branchId) : access.branchIds(); // null = the whole company
        CompanyClock.Range range = companyClock.range(company, days[0], days[1]);
        Map<String, Acc> groups = new LinkedHashMap<>();
        Acc total = new Acc("total", "Total");
        if (branches == null || !branches.isEmpty()) {
            String keyCol = switch (by) {
                case NUMBER -> "phone_number_id";
                case BRANCH -> "CAST(branch_id AS CHAR)";
                case CATEGORY -> "category";
            };
            StringBuilder where = new StringBuilder(" WHERE company_id = ? AND %s >= ? AND %s < ?");
            List<Object> args = new ArrayList<>(List.of(companyId, range.start(), range.endExclusive()));
            if (branches != null) {
                where.append(" AND branch_id IN (").append(String.join(",", Collections.nCopies(branches.size(), "?"))).append(")");
                args.addAll(branches);
            }
            String w = where.toString();
            for (Map<String, Object> r : jdbc.queryForList("SELECT " + keyCol + " AS k, currency, COUNT(*) AS messages, SUM(chargeable) AS charged, "
                    + "SUM(CASE WHEN chargeable = 1 AND rate_card_id IS NULL THEN 1 ELSE 0 END) AS unpriced, SUM(estimated_cost) AS estimate "
                    + "FROM whatsapp_message_charges" + w.formatted("occurred_at", "occurred_at") + " GROUP BY k, currency", args.toArray())) {
                String k = String.valueOf(r.get("k"));
                Acc a = groups.computeIfAbsent(k, x -> new Acc(x, null));
                a.addEstimate(r);
                total.addEstimate(r);
            }
            for (Map<String, Object> r : jdbc.queryForList("SELECT " + keyCol + " AS k, currency, SUM(cost) AS cost FROM whatsapp_cost_actuals"
                    + w.formatted("bucket_start", "bucket_start") + " GROUP BY k, currency", args.toArray())) {
                String k = String.valueOf(r.get("k"));
                Acc a = groups.computeIfAbsent(k, x -> new Acc(x, null));
                a.addActual(r);
                total.addActual(r);
            }
        }
        names(by, companyId, groups);
        LocalDateTime synced = jdbc.queryForObject("SELECT MAX(synced_at) FROM whatsapp_cost_actuals WHERE company_id = ?", LocalDateTime.class, companyId);
        // The alert threshold is company-wide: shown only to users who see the whole company.
        Threshold threshold = branches == null && branchId == null ? threshold(company) : null;
        return new CostView(true, WhatsAppPricing.LABEL, org, companyId, branchId, companyClock.zone(company).getId(), days[0], days[1],
                by.name().toLowerCase(Locale.ROOT), groups.values().stream().map(Acc::row).toList(), total.row(),
                synced == null ? null : synced, threshold);
    }

    /** Organization view: one row per active company, each over its own company days. Org admins only. */
    @Transactional(readOnly = true)
    public CostView organization(Long organizationId, LocalDate from, LocalDate to) {
        if (organizationId == null) throw new IllegalArgumentException("organizationId is required.");
        access.organizationAdmin(organizationId);
        refuseOwn();
        if (!flags.isOn(FeatureFlag.WA_COST_DISPLAY, organizationId))
            return new CostView(false, WhatsAppPricing.LABEL, organizationId, null, null, null, from, to, "company", List.of(), emptyTotal(), null, null);
        Acc total = new Acc("total", "Total");
        List<CostRow> rows = new ArrayList<>();
        LocalDate shownFrom = null, shownTo = null;
        for (Map<String, Object> c : jdbc.queryForList("SELECT id FROM companies WHERE organization_id = ? AND is_active = 1 ORDER BY name", organizationId)) {
            long companyId = ((Number) c.get("id")).longValue();
            Company company = access.find(Company.class, companyId);
            LocalDate[] days = days(company, from, to);
            if (shownFrom == null) { shownFrom = days[0]; shownTo = days[1]; }
            CompanyClock.Range range = companyClock.range(company, days[0], days[1]);
            Acc a = new Acc(String.valueOf(companyId), company.getName());
            for (Map<String, Object> r : jdbc.queryForList("SELECT currency, COUNT(*) AS messages, SUM(chargeable) AS charged, "
                    + "SUM(CASE WHEN chargeable = 1 AND rate_card_id IS NULL THEN 1 ELSE 0 END) AS unpriced, SUM(estimated_cost) AS estimate "
                    + "FROM whatsapp_message_charges WHERE company_id = ? AND occurred_at >= ? AND occurred_at < ? GROUP BY currency",
                    companyId, range.start(), range.endExclusive())) {
                a.addEstimate(r);
                total.addEstimate(r);
            }
            for (Map<String, Object> r : jdbc.queryForList("SELECT currency, SUM(cost) AS cost FROM whatsapp_cost_actuals WHERE company_id = ? "
                    + "AND bucket_start >= ? AND bucket_start < ? GROUP BY currency", companyId, range.start(), range.endExclusive())) {
                a.addActual(r);
                total.addActual(r);
            }
            rows.add(a.row());
        }
        LocalDateTime synced = jdbc.queryForObject("SELECT MAX(synced_at) FROM whatsapp_cost_actuals WHERE organization_id = ?", LocalDateTime.class, organizationId);
        return new CostView(true, WhatsAppPricing.LABEL, organizationId, null, null, null, shownFrom, shownTo, "company", rows, total.row(), synced, null);
    }

    // ------------------------------------------------------------------ settings

    @Transactional(readOnly = true)
    public CostSettings settings(Long companyId) {
        if (companyId == null) throw new IllegalArgumentException("companyId is required.");
        access.companyWide(companyId);
        refuseOwn();
        Company company = access.company(companyId);
        return read(company);
    }

    @Transactional
    public CostSettings saveSettings(Long companyId, CostSettingsRequest req) {
        if (companyId == null) throw new IllegalArgumentException("companyId is required.");
        access.companyWide(companyId);
        refuseOwn();
        Company company = access.company(companyId);
        if (req == null) throw validation("A body is required.");
        BigDecimal threshold = req.alertThreshold();
        String currency = req.alertCurrency() == null || req.alertCurrency().isBlank() ? null : req.alertCurrency().trim().toUpperCase(Locale.ROOT);
        if (threshold != null) {
            if (threshold.signum() <= 0 || threshold.compareTo(new BigDecimal("1000000000")) >= 0) throw validation("The alert amount must be more than 0.");
            if (currency == null) currency = company.getCurrency();
            if (currency == null || !WaRateCard.CURRENCIES.contains(currency)) throw validation("Use a currency Meta publishes rates in: " + WaRateCard.CURRENCIES.stream().sorted().toList() + ".");
            threshold = threshold.setScale(2, java.math.RoundingMode.HALF_UP);
        } else currency = null;
        boolean limitOn = Boolean.TRUE.equals(req.sendLimitEnabled());
        Integer limit = req.monthlyBusinessInitiatedLimit();
        if (limitOn && (limit == null || limit < 1 || limit > 100_000_000)) throw validation("Give a monthly limit of at least 1 message.");
        if (limit != null && (limit < 1 || limit > 100_000_000)) throw validation("The monthly limit must be at least 1.");

        Map<String, Object> before = jdbc.queryForList("SELECT alert_threshold, alert_currency FROM whatsapp_cost_settings WHERE company_id = ?", companyId)
                .stream().findFirst().orElse(Map.of());
        boolean thresholdChanged = !java.util.Objects.equals(before.get("alert_threshold") == null ? null : ((BigDecimal) before.get("alert_threshold")).stripTrailingZeros(),
                threshold == null ? null : threshold.stripTrailingZeros()) || !java.util.Objects.equals(before.get("alert_currency"), currency);
        jdbc.update("INSERT INTO whatsapp_cost_settings (organization_id, company_id, alert_threshold, alert_currency, send_limit_enabled, "
                        + "monthly_business_initiated_limit, updated_by) VALUES (?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE alert_threshold = VALUES(alert_threshold), "
                        + "alert_currency = VALUES(alert_currency), send_limit_enabled = VALUES(send_limit_enabled), "
                        + "monthly_business_initiated_limit = VALUES(monthly_business_initiated_limit), updated_by = VALUES(updated_by)"
                        + (thresholdChanged ? ", alerted_month = NULL" : ""),
                company.getOrganization().getId(), companyId, threshold, currency, limitOn, limit, access.actor().getId());
        return read(company);
    }

    private CostSettings read(Company company) {
        Map<String, Object> s = jdbc.queryForList("SELECT alert_threshold, alert_currency, send_limit_enabled, monthly_business_initiated_limit "
                + "FROM whatsapp_cost_settings WHERE company_id = ?", company.getId()).stream().findFirst().orElse(Map.of());
        Object on = s.get("send_limit_enabled");
        return new CostSettings(company.getId(), (BigDecimal) s.get("alert_threshold"), (String) s.get("alert_currency"),
                Boolean.TRUE.equals(on) || (on instanceof Number n && n.intValue() == 1),
                s.get("monthly_business_initiated_limit") == null ? null : ((Number) s.get("monthly_business_initiated_limit")).intValue(),
                flags.isOn(FeatureFlag.WA_TENANT_SEND_LIMIT, company.getOrganization().getId()), company.getCurrency());
    }

    // ------------------------------------------------------------------ shared with the alert job

    /** The company's estimated cost in {@code currency} from the 1st of its current month (company days) until now. */
    public BigDecimal monthToDate(Company company, String currency) {
        LocalDate today = companyClock.today(company);
        CompanyClock.Range range = companyClock.range(company, today.withDayOfMonth(1), today);
        BigDecimal v = jdbc.queryForObject("SELECT SUM(estimated_cost) FROM whatsapp_message_charges WHERE company_id = ? AND currency = ? "
                + "AND occurred_at >= ? AND occurred_at < ?", BigDecimal.class, company.getId(), currency, range.start(), range.endExclusive());
        return v == null ? BigDecimal.ZERO : v;
    }

    private Threshold threshold(Company company) {
        List<Map<String, Object>> s = jdbc.queryForList("SELECT alert_threshold, alert_currency FROM whatsapp_cost_settings WHERE company_id = ? "
                + "AND alert_threshold IS NOT NULL", company.getId());
        if (s.isEmpty()) return null;
        BigDecimal amount = (BigDecimal) s.get(0).get("alert_threshold");
        String currency = (String) s.get(0).get("alert_currency");
        BigDecimal mtd = monthToDate(company, currency);
        return new Threshold(amount, currency, mtd, mtd.compareTo(amount) >= 0);
    }

    // ------------------------------------------------------------------ helpers

    /** Costs are a manager view: OWN-scope users are refused (403), like company reports. */
    private void refuseOwn() {
        if (access.ownerFilter() != null) throw new AccessDeniedException("WhatsApp costs are not available for your role.");
    }

    private LocalDate[] days(Company company, LocalDate from, LocalDate to) {
        LocalDate today = companyClock.today(company);
        LocalDate f = from != null ? from : (to != null ? to : today).withDayOfMonth(1);
        LocalDate t = to != null ? to : today;
        if (t.isBefore(f)) throw validation("The end date is before the start date.");
        if (ChronoUnit.DAYS.between(f, t) >= MAX_DAYS) throw validation("Choose at most " + MAX_DAYS + " days.");
        return new LocalDate[]{f, t};
    }

    private static GroupBy groupBy(String g) {
        if (g == null || g.isBlank()) return GroupBy.NUMBER;
        try { return GroupBy.valueOf(g.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw validation("groupBy must be number, branch or category."); }
    }

    private void names(GroupBy by, long companyId, Map<String, Acc> groups) {
        if (groups.isEmpty()) return;
        if (by == GroupBy.NUMBER) {
            for (Map<String, Object> r : jdbc.queryForList("SELECT phone_number_id, display_phone_number FROM whatsapp_configurations WHERE company_id = ?", companyId)) {
                Acc a = groups.get((String) r.get("phone_number_id"));
                if (a != null && r.get("display_phone_number") != null) a.name = (String) r.get("display_phone_number");
            }
        } else if (by == GroupBy.BRANCH) {
            for (Map<String, Object> r : jdbc.queryForList("SELECT id, name FROM branches WHERE company_id = ?", companyId)) {
                Acc a = groups.get(String.valueOf(r.get("id")));
                if (a != null) a.name = (String) r.get("name");
            }
        }
        groups.values().forEach(a -> { if (a.name == null) a.name = a.key; });
    }

    private static CostRow emptyTotal() { return new Acc("total", "Total").row(); }

    private static ApiException validation(String m) { return new ApiException(ErrorCode.VALIDATION_FAILED, m); }

    /** Sums per group; amounts kept per currency. */
    private static final class Acc {
        final String key;
        String name;
        long messages, charged, unpriced;
        final Map<String, BigDecimal> estimated = new TreeMap<>();
        final Map<String, BigDecimal> actual = new TreeMap<>();

        Acc(String key, String name) { this.key = key; this.name = name; }

        void addEstimate(Map<String, Object> r) {
            messages += num(r.get("messages"));
            charged += num(r.get("charged"));
            unpriced += num(r.get("unpriced"));
            String c = (String) r.get("currency");
            if (c != null && r.get("estimate") != null) estimated.merge(c, (BigDecimal) r.get("estimate"), BigDecimal::add);
        }

        void addActual(Map<String, Object> r) {
            String c = r.get("currency") == null ? "" : (String) r.get("currency");
            if (r.get("cost") != null) actual.merge(c, (BigDecimal) r.get("cost"), BigDecimal::add);
        }

        CostRow row() {
            return new CostRow(key, name, messages, charged, unpriced, money(estimated), money(actual));
        }

        private static List<Money> money(Map<String, BigDecimal> m) {
            return m.entrySet().stream().map(e -> new Money(e.getKey().isEmpty() ? null : e.getKey(), e.getValue().setScale(4, java.math.RoundingMode.HALF_UP)))
                    .toList();
        }

        private static long num(Object o) { return o == null ? 0 : ((Number) o).longValue(); }
    }
}
