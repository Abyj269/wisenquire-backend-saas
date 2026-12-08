package com.leads.billing;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import com.leads.flags.FeatureFlag;
import com.leads.flags.FeatureFlags;
import com.leads.platform.PlatformAudit;
import com.leads.platform.PlatformTokens;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Module 22 P3 sections 3.2-3.4 (Step 7.2): issuing entities, billing profiles, tax rules, invoices and credit notes.
 * <ul>
 *   <li>Issuing (a number, the tax decision and the parties are fixed) needs flag {@code billing.invoicing} for the
 *   organization; without it only drafts exist. The number comes from billing_sequences in the same transaction
 *   ({@code SELECT ... FOR UPDATE}): gap-free per entity, series and period, in issue-date order.</li>
 *   <li>Issued documents are never edited or deleted. VOID (before payment, without credit notes) keeps the number;
 *   corrections are credit notes, which reverse the tax components and never exceed what is left on a line.</li>
 *   <li>All tax figures, the SAC code and the placeholder entities are DRAFT until the CA signs off (Q6, Q7).</li>
 * </ul>
 * Plain JDBC; tenant reads check the organization through {@link com.leads.service.TenantAccess} in the controller's
 * service ({@link TenantBillingService}); the platform side is FINANCE / ADMIN only.
 */
@Service
@RequiredArgsConstructor
public class BillingService {

    static final Set<String> CURRENCIES = Set.of("INR", "AED");
    static final Set<String> SOURCES = Set.of("SUBSCRIPTION", "AI_USAGE", "OTHER");
    static final String DEFAULT_SAC = "998314"; // DRAFT (Q7): IT design and development services

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final FeatureFlags flags;
    private final PlatformAudit audit;
    private final Clock clock;

    // ================================================================= issuing entities

    public record EntityChange(String code, String country, String legalName, String addressLines, String city, String postalCode, String taxId,
                               String stateCode, String defaultCurrency, String timezone, String invoiceSeriesPrefix, String creditNoteSeriesPrefix,
                               String numberingPeriod, Integer numberDigits, String lutReference, LocalDate lutValidFrom, LocalDate lutValidTo,
                               Boolean placeholder, Boolean active, Boolean einvoiceEnabled) { }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> entities() {
        return jdbc.queryForList("SELECT * FROM issuing_entities ORDER BY id");
    }

    @Transactional
    public Map<String, Object> saveEntity(PlatformTokens.Principal me, Long id, EntityChange c) {
        if (c == null) throw validation("A body is required.");
        String country = upper(c.country());
        if (!Set.of("IN", "AE").contains(country)) throw validation("country must be IN or AE.");
        String taxId = upper(c.taxId());
        if ("IN".equals(country)) {
            if (!BillingRules.validGstin(taxId)) throw validation("The GSTIN is not valid (format or check character).");
            if (!BillingRules.gstinMatchesState(taxId, c.stateCode()) || c.stateCode() == null || !c.stateCode().matches("\\d{2}"))
                throw validation("The GST state code must be the GSTIN's first two digits.");
        } else if (!BillingRules.validTrn(taxId)) throw validation("The TRN must have 15 digits.");
        String currency = upper(c.defaultCurrency());
        if (!CURRENCIES.contains(currency)) throw validation("defaultCurrency must be INR or AED.");
        BillingRules.NumberingPeriod period;
        try { period = BillingRules.NumberingPeriod.valueOf(upper(c.numberingPeriod())); }
        catch (Exception e) { throw validation("numberingPeriod must be FINANCIAL_YEAR, CALENDAR_YEAR or CONTINUOUS."); }
        int digits = c.numberDigits() == null ? 6 : c.numberDigits();
        if (digits < 3 || digits > 9) throw validation("numberDigits must be 3 to 9.");
        for (String prefix : new String[]{c.invoiceSeriesPrefix(), c.creditNoteSeriesPrefix()}) {
            if (prefix == null || prefix.isBlank() || prefix.length() > 10) throw validation("Series prefixes need 1 to 10 characters.");
            String problem = BillingRules.numberProblem(country, BillingRules.longestNumber(prefix, period, digits));
            if (problem != null) throw validation(problem + " Shorten the prefix or the number of digits.");
        }
        try { ZoneId.of(c.timezone()); } catch (Exception e) { throw validation("timezone must be a valid zone, e.g. Asia/Kolkata."); }
        if (c.legalName() == null || c.legalName().isBlank() || c.addressLines() == null || c.addressLines().isBlank())
            throw validation("legalName and addressLines are required.");
        Object[] values = {c.code() == null ? null : c.code().trim(), country, c.legalName().trim(), c.addressLines().trim(), c.city(), c.postalCode(),
                "IN".equals(country) ? "GSTIN" : "TRN", taxId, "IN".equals(country) ? c.stateCode() : null, currency, c.timezone(),
                c.invoiceSeriesPrefix(), c.creditNoteSeriesPrefix(), period.name(), digits, c.lutReference(), c.lutValidFrom(), c.lutValidTo(),
                Boolean.TRUE.equals(c.placeholder()), c.active() == null || c.active(), "IN".equals(country) && Boolean.TRUE.equals(c.einvoiceEnabled())};
        long saved;
        if (id == null) {
            if (values[0] == null || ((String) values[0]).isBlank()) throw validation("code is required.");
            jdbc.update("INSERT INTO issuing_entities (code, country, legal_name, address_lines, city, postal_code, tax_id_type, tax_id, state_code, "
                    + "default_currency, timezone, invoice_series_prefix, credit_note_series_prefix, numbering_period, number_digits, lut_reference, "
                    + "lut_valid_from, lut_valid_to, placeholder, active, einvoice_enabled) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", values);
            saved = jdbc.queryForObject("SELECT id FROM issuing_entities WHERE code = ?", Long.class, values[0]);
        } else {
            if (jdbc.queryForList("SELECT id FROM issuing_entities WHERE id = ?", id).isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Issuing entity not found.");
            jdbc.update("UPDATE issuing_entities SET country = ?, legal_name = ?, address_lines = ?, city = ?, postal_code = ?, tax_id_type = ?, tax_id = ?, "
                    + "state_code = ?, default_currency = ?, timezone = ?, invoice_series_prefix = ?, credit_note_series_prefix = ?, numbering_period = ?, "
                    + "number_digits = ?, lut_reference = ?, lut_valid_from = ?, lut_valid_to = ?, placeholder = ?, active = ?, einvoice_enabled = ?, updated_at = ? WHERE id = ?",
                    country, values[2], values[3], values[4], values[5], values[6], taxId, values[8], currency, c.timezone(), c.invoiceSeriesPrefix(),
                    c.creditNoteSeriesPrefix(), period.name(), digits, c.lutReference(), c.lutValidFrom(), c.lutValidTo(), values[18], values[19],
                    values[20], java.time.LocalDateTime.now(clock), id);
            saved = id;
        }
        audit.record(null, me.id(), id == null ? "POST /platform/billing/issuing-entities" : "PUT /platform/billing/issuing-entities/{id}",
                "issuing-entity", saved, Map.of("country", country, "taxId", taxId, "placeholder", values[18]));
        return jdbc.queryForMap("SELECT * FROM issuing_entities WHERE id = ?", saved);
    }

    // ================================================================= billing profiles

    public record ProfileChange(String legalName, String address, String city, String postalCode, String country, String stateCode, String gstin,
                                String trn, String email, Long issuingEntityId) { }

    /** The organization's profile; created from its sign-up data the first time (India when nothing is known). */
    public Map<String, Object> profile(long org) {
        List<Map<String, Object>> p = jdbc.queryForList("SELECT * FROM billing_profiles WHERE organization_id = ?", org);
        if (!p.isEmpty()) return p.get(0);
        List<Map<String, Object>> o = jdbc.queryForList("SELECT o.name, b.country, b.state_code, b.gstin FROM organizations o "
                + "LEFT JOIN organization_billing_basics b ON b.organization_id = o.id WHERE o.id = ?", org);
        if (o.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Organization not found.");
        String country = o.get(0).get("country") == null ? "IN" : (String) o.get(0).get("country");
        jdbc.update("INSERT IGNORE INTO billing_profiles (organization_id, issuing_entity_id, legal_name, country, state_code, gstin) "
                + "SELECT ?, id, ?, ?, ?, ? FROM issuing_entities WHERE code = ?", org, o.get(0).get("name"), country, o.get(0).get("state_code"),
                o.get(0).get("gstin"), "IN".equals(country) ? "IN-MAIN" : "AE-MAIN");
        // A locking read sees the latest committed row. When two first requests race, the loser's INSERT IGNORE waits
        // for the winner and is skipped as a duplicate; a plain read would still use this transaction's earlier
        // snapshot (taken above, before the winner committed) and find nothing. No external call follows (rule 2).
        List<Map<String, Object>> created = jdbc.queryForList("SELECT * FROM billing_profiles WHERE organization_id = ? LOCK IN SHARE MODE", org);
        if (created.isEmpty()) throw new IllegalStateException("No issuing entity " + ("IN".equals(country) ? "IN-MAIN" : "AE-MAIN")
                + " to create the billing profile of organization " + org);
        return created.get(0);
    }

    /** {@code allowEntity}: only the platform (FINANCE) may change which entity bills the organization (Q6). */
    @Transactional
    public Map<String, Object> saveProfile(long org, ProfileChange c, boolean allowEntity) {
        if (c == null) throw validation("A body is required.");
        Map<String, Object> current = profile(org);
        String country = upper(c.country());
        if (country == null || !country.matches("[A-Z]{2}")) throw validation("country must be a 2-letter ISO code (e.g. IN, AE).");
        if (c.legalName() == null || c.legalName().isBlank() || c.legalName().length() > 200) throw validation("legalName needs 1 to 200 characters.");
        String gstin = blankToNull(upper(c.gstin()));
        String trn = blankToNull(c.trn());
        String state = blankToNull(c.stateCode());
        if ("IN".equals(country)) {
            if (state == null || !com.leads.signup.SignupRules.validIndianState(state)) throw validation("Choose the GST state (2-digit code).");
            if (gstin != null && !BillingRules.validGstin(gstin)) throw validation("The GSTIN is not valid (format or check character).");
            if (gstin != null && !BillingRules.gstinMatchesState(gstin, state)) throw validation("The GSTIN's first two digits must be the state code.");
            trn = null;
        } else {
            state = null;
            gstin = null;
            if (trn != null && !BillingRules.validTrn(trn)) throw validation("The TRN must have 15 digits.");
        }
        if (c.email() != null && !c.email().isBlank() && !com.leads.signup.SignupRules.validEmail(c.email().trim().toLowerCase(Locale.ROOT)))
            throw validation("The billing email is not valid.");
        long entity = ((Number) current.get("issuing_entity_id")).longValue();
        if (allowEntity && c.issuingEntityId() != null) {
            if (jdbc.queryForList("SELECT id FROM issuing_entities WHERE id = ? AND active = 1", c.issuingEntityId()).isEmpty())
                throw validation("Unknown or inactive issuing entity.");
            entity = c.issuingEntityId();
        }
        jdbc.update("UPDATE billing_profiles SET issuing_entity_id = ?, legal_name = ?, address = ?, city = ?, postal_code = ?, country = ?, state_code = ?, "
                        + "gstin = ?, trn = ?, email = ?, updated_at = ? WHERE organization_id = ?", entity, c.legalName().trim(), trim(c.address(), 500),
                trim(c.city(), 100), trim(c.postalCode(), 20), country, state, gstin, trn, blankToNull(c.email()), java.time.LocalDateTime.now(clock), org);
        return profile(org);
    }

    // ================================================================= tax rules

    public record RuleChange(String entityCountry, String customerCountry, String supplyType, String customerKind, Boolean requiresLut,
                             List<Map<String, Object>> components, Boolean reverseCharge, String invoiceNote, LocalDate validFrom, LocalDate validTo,
                             Boolean draft) { }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> rules() {
        return jdbc.queryForList("SELECT * FROM tax_rules ORDER BY entity_country, customer_country, supply_type, valid_from DESC");
    }

    @Transactional
    public Map<String, Object> addRule(PlatformTokens.Principal me, RuleChange r) {
        if (r == null) throw validation("A body is required.");
        String ec = upper(r.entityCountry()), cc = upper(r.customerCountry()), st = upper(r.supplyType()), kind = r.customerKind() == null ? "ANY" : upper(r.customerKind());
        if (!Set.of("IN", "AE").contains(ec)) throw validation("entityCountry must be IN or AE.");
        if (!Set.of("IN", "AE", "OTHER").contains(cc)) throw validation("customerCountry must be IN, AE or OTHER.");
        if (!Set.of("INTRA_STATE", "INTER_STATE", "EXPORT", "DOMESTIC", "INTERNATIONAL").contains(st)) throw validation("Unknown supplyType.");
        if (!Set.of("B2B", "B2C", "ANY").contains(kind)) throw validation("customerKind must be B2B, B2C or ANY.");
        if (r.validFrom() == null) throw validation("validFrom is required.");
        List<Map<String, Object>> comps = r.components() == null ? List.of() : r.components();
        for (Map<String, Object> c : comps) {
            Object name = c.get("name"), rate = c.get("rate");
            if (!(name instanceof String s) || s.isBlank() || s.length() > 20 || !(rate instanceof Number n) || n.doubleValue() < 0 || n.doubleValue() > 100)
                throw validation("Each component needs a name (1-20 characters) and a rate from 0 to 100.");
        }
        String componentsJson;
        try { componentsJson = json.writeValueAsString(comps); } catch (Exception e) { throw validation("components could not be read."); }
        long id = insert("INSERT INTO tax_rules (entity_country, customer_country, supply_type, customer_kind, requires_lut, components_json, reverse_charge, "
                        + "invoice_note, valid_from, valid_to, draft, created_by) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)", ec, cc, st, kind,
                Boolean.TRUE.equals(r.requiresLut()), componentsJson, Boolean.TRUE.equals(r.reverseCharge()), trim(r.invoiceNote(), 255), r.validFrom(),
                r.validTo(), r.draft() == null || r.draft(), me.id());
        audit.record(null, me.id(), "POST /platform/billing/tax-rules", "tax-rule", id, Map.of("rule", ec + "->" + cc + " " + st + " " + kind, "components", componentsJson));
        return jdbc.queryForMap("SELECT * FROM tax_rules WHERE id = ?", id);
    }

    List<TaxEngine.Rule> loadRules(String entityCountry) {
        return jdbc.query("SELECT * FROM tax_rules WHERE entity_country = ?", (rs, i) -> new TaxEngine.Rule(rs.getLong("id"), rs.getString("entity_country"),
                rs.getString("customer_country"), rs.getString("supply_type"), rs.getString("customer_kind"), rs.getBoolean("requires_lut"),
                components(rs.getString("components_json")), rs.getBoolean("reverse_charge"), rs.getString("invoice_note"),
                rs.getDate("valid_from").toLocalDate(), rs.getDate("valid_to") == null ? null : rs.getDate("valid_to").toLocalDate()), entityCountry);
    }

    private List<TaxEngine.Component> components(String jsonText) {
        try {
            List<Map<String, Object>> raw = json.readValue(jsonText, new TypeReference<>() { });
            List<TaxEngine.Component> out = new ArrayList<>();
            for (Map<String, Object> c : raw) out.add(new TaxEngine.Component((String) c.get("name"), new BigDecimal(String.valueOf(c.get("rate")))));
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("A tax rule's components are not valid JSON.", e);
        }
    }

    // ================================================================= invoices

    public record LineRequest(String description, String sacCode, BigDecimal quantity, BigDecimal unitPrice, String source) { }

    public record DraftRequest(Long organizationId, List<LineRequest> lines, Integer dueDays) { }

    public record IssueRequest(LocalDate issueDate, LocalDate supplyDate) { }

    public record CreditLine(Long invoiceLineId, BigDecimal net) { }

    public record CreditRequest(String reason, List<CreditLine> lines, Boolean fullInvoice) { }

    @Transactional
    public Map<String, Object> createDraft(PlatformTokens.Principal me, DraftRequest r) {
        return createDraft(me.id(), r, null);
    }

    /** A subscription period an invoice covers (the monthly job); unique per subscription, so a period is invoiced once. */
    public record Period(long subscriptionId, LocalDate start, LocalDate end) { }

    /** {@code actor} null = the monthly invoice job (no platform user; recorded in the job log instead of the audit). */
    @Transactional
    public Map<String, Object> createDraft(Long actor, DraftRequest r, Period period) {
        if (r == null || r.organizationId() == null) throw validation("organizationId is required.");
        if (r.lines() == null || r.lines().isEmpty() || r.lines().size() > 100) throw validation("Give 1 to 100 lines.");
        Map<String, Object> profile = profile(r.organizationId());
        Map<String, Object> entity = jdbc.queryForMap("SELECT * FROM issuing_entities WHERE id = ?", profile.get("issuing_entity_id"));
        String currency = (String) entity.get("default_currency");
        if (r.dueDays() != null && (r.dueDays() < 0 || r.dueDays() > 90)) throw validation("dueDays must be 0 to 90.");
        long id = insert("INSERT INTO invoices (organization_id, issuing_entity_id, status, currency, due_days, created_by, subscription_id, "
                        + "billing_period_start, billing_period_end) VALUES (?, ?, 'DRAFT', ?, ?, ?, ?, ?, ?)",
                r.organizationId(), entity.get("id"), currency, r.dueDays() == null ? 7 : r.dueDays(), actor,
                period == null ? null : period.subscriptionId(), period == null ? null : period.start(), period == null ? null : period.end());
        int no = 1;
        BigDecimal netTotal = BigDecimal.ZERO.setScale(2);
        for (LineRequest l : r.lines()) {
            if (l == null || l.description() == null || l.description().isBlank() || l.description().length() > 300) throw validation("Each line needs a description (1-300 characters).");
            if (l.quantity() == null || l.quantity().signum() <= 0) throw validation("Each line needs a quantity above 0.");
            if (l.unitPrice() == null || l.unitPrice().signum() < 0) throw validation("Each line needs a unit price of 0 or more.");
            String sac = l.sacCode() == null || l.sacCode().isBlank() ? DEFAULT_SAC : l.sacCode().trim();
            if (!sac.matches("\\d{4,8}")) throw validation("A SAC code has 4 to 8 digits.");
            String source = l.source() == null ? "OTHER" : upper(l.source());
            if (!SOURCES.contains(source)) throw validation("source must be SUBSCRIPTION, AI_USAGE or OTHER.");
            BigDecimal net = BillingRules.money(l.quantity().multiply(l.unitPrice()));
            jdbc.update("INSERT INTO invoice_lines (invoice_id, line_no, description, sac_code, quantity, unit_price, net, gross, source) VALUES (?,?,?,?,?,?,?,?,?)",
                    id, no++, l.description().trim(), sac, l.quantity(), BillingRules.money(l.unitPrice()), net, net, source);
            netTotal = netTotal.add(net);
        }
        jdbc.update("UPDATE invoices SET net_total = ?, gross_total = ? WHERE id = ?", netTotal, netTotal, id);
        if (actor != null) audit.record(r.organizationId(), actor, "POST /platform/billing/invoices", "invoice", id, Map.of("lines", r.lines().size(), "net", netTotal));
        return invoice(id);
    }

    /**
     * Issues a draft: the tax decision and both parties are fixed, every line's tax is snapshotted and the number is
     * taken from the sequence, all in this transaction.
     */
    @Transactional
    public Map<String, Object> issue(PlatformTokens.Principal me, long invoiceId, IssueRequest req) {
        return issue(me.id(), invoiceId, req);
    }

    /** {@code actor} null = the monthly invoice job. */
    @Transactional
    public Map<String, Object> issue(Long actor, long invoiceId, IssueRequest req) {
        Map<String, Object> inv = lockInvoice(invoiceId);
        long org = ((Number) inv.get("organization_id")).longValue();
        requireInvoicing(org);
        if (!"DRAFT".equals(inv.get("status"))) throw new ApiException(ErrorCode.CONFLICT, "Only a draft can be issued (this invoice is " + inv.get("status") + ").");
        Map<String, Object> entity = jdbc.queryForMap("SELECT * FROM issuing_entities WHERE id = ?", inv.get("issuing_entity_id"));
        Map<String, Object> profile = profile(org);
        ZoneId zone = ZoneId.of((String) entity.get("timezone"));
        LocalDate today = LocalDate.now(clock.withZone(zone));
        LocalDate issueDate = req == null || req.issueDate() == null ? today : req.issueDate();
        if (issueDate.isAfter(today)) throw validation("The issue date cannot be in the future (" + today + " for the issuing entity).");

        TaxEngine.Entity e = new TaxEngine.Entity((String) entity.get("country"), (String) entity.get("state_code"), (String) entity.get("lut_reference"),
                localDate(entity.get("lut_valid_from")), localDate(entity.get("lut_valid_to")));
        TaxEngine.Customer c = new TaxEngine.Customer((String) profile.get("country"), (String) profile.get("state_code"), (String) profile.get("gstin"),
                (String) profile.get("trn"));
        TaxEngine.Decision d;
        try { d = TaxEngine.decide(e, c, issueDate, loadRules(e.country())); }
        catch (IllegalArgumentException ex) { throw validation(ex.getMessage()); }

        BigDecimal net = BigDecimal.ZERO.setScale(2), tax = BigDecimal.ZERO.setScale(2);
        for (Map<String, Object> line : jdbc.queryForList("SELECT id, net FROM invoice_lines WHERE invoice_id = ? ORDER BY line_no", invoiceId)) {
            TaxEngine.LineTax lt = TaxEngine.lineTax((BigDecimal) line.get("net"), d.rule());
            jdbc.update("UPDATE invoice_lines SET tax_components = ?, tax_amount = ?, gross = ? WHERE id = ?", write(lt.components()), lt.tax(), lt.gross(), line.get("id"));
            net = net.add(lt.net());
            tax = tax.add(lt.tax());
        }

        String series = (String) entity.get("invoice_series_prefix");
        String[] number = nextNumber(entity, series, issueDate);
        String supplier = (String) entity.get("tax_id");
        String recipient = c.b2b() ? ("IN".equals(c.country()) ? c.gstin() : c.trn()) : null;
        int due = ((Number) inv.get("due_days")).intValue();
        jdbc.update("UPDATE invoices SET status = 'ISSUED', series = ?, period_key = ?, seq_no = ?, number = ?, issue_date = ?, supply_date = ?, due_date = ?, "
                        + "customer_name = ?, customer_address = ?, customer_country = ?, customer_kind = ?, supplier_tax_id = ?, recipient_tax_id = ?, "
                        + "place_of_supply_state = ?, supply_type = ?, tax_rule_id = ?, reverse_charge = ?, lut_reference = ?, invoice_note = ?, "
                        + "net_total = ?, tax_total = ?, gross_total = ?, updated_at = ? WHERE id = ?",
                series, number[1], Integer.parseInt(number[2]), number[0], issueDate, req == null || req.supplyDate() == null ? issueDate : req.supplyDate(),
                issueDate.plusDays(due), profile.get("legal_name"), address(profile), c.country(), d.customerKind(), supplier, recipient,
                d.placeOfSupplyState(), d.supplyType(), d.rule().id(), d.rule().reverseCharge(), d.lutApplied() ? entity.get("lut_reference") : null,
                d.rule().invoiceNote() == null ? null : d.rule().invoiceNote() + (d.lutApplied() ? " (LUT " + entity.get("lut_reference") + ")" : ""),
                net, tax, net.add(tax), java.time.LocalDateTime.now(clock), invoiceId);
        if (actor != null) audit.record(org, actor, "POST /platform/billing/invoices/{id}/issue", "invoice", invoiceId,
                Map.of("number", number[0], "supplyType", d.supplyType(), "gross", net.add(tax)));
        return invoice(invoiceId);
    }

    @Transactional
    public Map<String, Object> voidInvoice(PlatformTokens.Principal me, long invoiceId, String reason) {
        Map<String, Object> inv = lockInvoice(invoiceId);
        if (reason == null || reason.trim().length() < 3 || reason.length() > 255) throw validation("Give a reason of 3 to 255 characters.");
        if (!"ISSUED".equals(inv.get("status"))) throw new ApiException(ErrorCode.CONFLICT, "Only an issued, unpaid invoice can be voided.");
        if (((BigDecimal) inv.get("credited_total")).signum() > 0) throw new ApiException(ErrorCode.CONFLICT, "An invoice with credit notes cannot be voided.");
        if (((BigDecimal) inv.get("paid_total")).signum() > 0) throw new ApiException(ErrorCode.CONFLICT, "An invoice with payments cannot be voided; issue a credit note.");
        jdbc.update("UPDATE invoices SET status = 'VOID', void_reason = ?, voided_at = ?, updated_at = ? WHERE id = ?", reason.trim(),
                java.time.LocalDateTime.now(clock), java.time.LocalDateTime.now(clock), invoiceId);
        audit.record(((Number) inv.get("organization_id")).longValue(), me.id(), "POST /platform/billing/invoices/{id}/void", "invoice", invoiceId,
                Map.of("number", inv.get("number"), "reason", reason.trim()));
        return invoice(invoiceId);
    }

    /**
     * Module 22 P3 (owner 2026-12-07): the tenant cancels or replaces a plan it chose before paying; its unpaid invoice
     * is voided with the same rules as {@link #voidInvoice}. The caller's transaction holds the invoice lock; the tenant
     * request itself is audited by the controller ({@code @Audited}).
     */
    @Transactional
    public void voidUnpaidPlanInvoice(long invoiceId, String reason) {
        Map<String, Object> inv = lockInvoice(invoiceId);
        if ("VOID".equals(inv.get("status"))) return;
        if (!"ISSUED".equals(inv.get("status"))) throw new ApiException(ErrorCode.CONFLICT, "Only an issued, unpaid invoice can be voided.");
        if (((BigDecimal) inv.get("credited_total")).signum() > 0 || ((BigDecimal) inv.get("paid_total")).signum() > 0)
            throw new ApiException(ErrorCode.CONFLICT, "A payment is already recorded for this plan's invoice. Contact us to change the plan.");
        java.time.LocalDateTime now = java.time.LocalDateTime.now(clock);
        jdbc.update("UPDATE invoices SET status = 'VOID', void_reason = ?, voided_at = ?, updated_at = ? WHERE id = ?", reason, now, now, invoiceId);
    }

    /** A drafts-only delete (nothing has been numbered or sent). */
    @Transactional
    public void deleteDraft(PlatformTokens.Principal me, long invoiceId) {
        Map<String, Object> inv = lockInvoice(invoiceId);
        if (!"DRAFT".equals(inv.get("status"))) throw new ApiException(ErrorCode.CONFLICT, "Only a draft can be deleted; an issued invoice is voided or credited.");
        jdbc.update("DELETE FROM invoice_lines WHERE invoice_id = ?", invoiceId);
        jdbc.update("DELETE FROM invoices WHERE id = ?", invoiceId);
        audit.record(((Number) inv.get("organization_id")).longValue(), me.id(), "DELETE /platform/billing/invoices/{id}", "invoice", invoiceId, null);
    }

    /** A credit note against an issued (or paid) invoice: per line, never more than is left; the tax reverses with it. */
    @Transactional
    public Map<String, Object> creditNote(PlatformTokens.Principal me, long invoiceId, CreditRequest r) {
        Map<String, Object> inv = lockInvoice(invoiceId);
        long org = ((Number) inv.get("organization_id")).longValue();
        requireInvoicing(org);
        if (!Set.of("ISSUED", "PAID").contains((String) inv.get("status"))) throw new ApiException(ErrorCode.CONFLICT, "Only an issued or paid invoice can be credited.");
        if (r == null || r.reason() == null || r.reason().trim().length() < 3 || r.reason().length() > 255) throw validation("Give a reason of 3 to 255 characters.");
        List<Map<String, Object>> lines = jdbc.queryForList("SELECT * FROM invoice_lines WHERE invoice_id = ? ORDER BY line_no FOR UPDATE", invoiceId);
        Map<Long, BigDecimal> wanted = new LinkedHashMap<>();
        if (Boolean.TRUE.equals(r.fullInvoice())) {
            for (Map<String, Object> l : lines) wanted.put(((Number) l.get("id")).longValue(), ((BigDecimal) l.get("net")).subtract((BigDecimal) l.get("credited_net")));
        } else {
            if (r.lines() == null || r.lines().isEmpty()) throw validation("Give the lines to credit, or fullInvoice: true.");
            for (CreditLine cl : r.lines()) {
                if (cl == null || cl.invoiceLineId() == null || cl.net() == null || cl.net().signum() <= 0) throw validation("Each credit line needs an invoice line and an amount above 0.");
                wanted.merge(cl.invoiceLineId(), BillingRules.money(cl.net()), BigDecimal::add);
            }
        }
        Map<String, Object> entity = jdbc.queryForMap("SELECT * FROM issuing_entities WHERE id = ?", inv.get("issuing_entity_id"));
        LocalDate issueDate = LocalDate.now(clock.withZone(ZoneId.of((String) entity.get("timezone"))));
        List<Object[]> rows = new ArrayList<>();
        BigDecimal net = BigDecimal.ZERO.setScale(2), tax = BigDecimal.ZERO.setScale(2);
        for (Map.Entry<Long, BigDecimal> w : wanted.entrySet()) {
            Map<String, Object> line = lines.stream().filter(l -> ((Number) l.get("id")).longValue() == w.getKey()).findFirst()
                    .orElseThrow(() -> validation("Line " + w.getKey() + " is not on this invoice."));
            BigDecimal lineNet = (BigDecimal) line.get("net");
            BigDecimal left = lineNet.subtract((BigDecimal) line.get("credited_net"));
            if (w.getValue().signum() == 0) continue;
            if (w.getValue().compareTo(left) > 0) throw validation("Line " + line.get("line_no") + " has only " + left + " left to credit.");
            List<TaxEngine.ComponentAmount> original = readComponents((String) line.get("tax_components"));
            // The whole line at once reverses the original components exactly; anything else is pro rata.
            boolean exact = w.getValue().compareTo(lineNet) == 0 && ((BigDecimal) line.get("credited_net")).signum() == 0;
            TaxEngine.LineTax lt = TaxEngine.creditTax(w.getValue(), exact, original);
            rows.add(new Object[]{line.get("id"), line.get("description"), line.get("sac_code"), lt});
            net = net.add(lt.net());
            tax = tax.add(lt.tax());
        }
        if (rows.isEmpty()) throw validation("Nothing is left to credit on this invoice.");
        String series = (String) entity.get("credit_note_series_prefix");
        String[] number = nextNumber(entity, series, issueDate);
        jdbc.update("INSERT INTO credit_notes (organization_id, issuing_entity_id, original_invoice_id, status, series, period_key, seq_no, number, issue_date, "
                        + "currency, reason, net_total, tax_total, gross_total, created_by) VALUES (?,?,?, 'ISSUED', ?,?,?,?,?,?,?,?,?,?,?)",
                org, entity.get("id"), invoiceId, series, number[1], Integer.parseInt(number[2]), number[0], issueDate, inv.get("currency"), r.reason().trim(),
                net, tax, net.add(tax), me.id());
        long cn = jdbc.queryForObject("SELECT id FROM credit_notes WHERE issuing_entity_id = ? AND number = ?", Long.class, entity.get("id"), number[0]);
        for (Object[] row : rows) {
            TaxEngine.LineTax lt = (TaxEngine.LineTax) row[3];
            jdbc.update("INSERT INTO credit_note_lines (credit_note_id, invoice_line_id, description, sac_code, net, tax_components, tax_amount, gross) VALUES (?,?,?,?,?,?,?,?)",
                    cn, row[0], row[1], row[2], lt.net(), write(lt.components()), lt.tax(), lt.gross());
            jdbc.update("UPDATE invoice_lines SET credited_net = credited_net + ? WHERE id = ?", lt.net(), row[0]);
        }
        jdbc.update("UPDATE invoices SET credited_total = credited_total + ?, updated_at = ? WHERE id = ?", net.add(tax), java.time.LocalDateTime.now(clock), invoiceId);
        audit.record(org, me.id(), "POST /platform/billing/invoices/{id}/credit-notes", "credit-note", cn, Map.of("number", number[0], "invoice", inv.get("number"),
                "gross", net.add(tax)));
        return creditNoteDetail(cn);
    }

    // ================================================================= reads

    public Map<String, Object> invoice(long id) {
        List<Map<String, Object>> inv = jdbc.queryForList("SELECT * FROM invoices WHERE id = ?", id);
        if (inv.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Invoice not found.");
        Map<String, Object> out = new LinkedHashMap<>(inv.get(0));
        out.put("lines", jdbc.queryForList("SELECT * FROM invoice_lines WHERE invoice_id = ? ORDER BY line_no", id));
        out.put("creditNotes", jdbc.queryForList("SELECT id, number, issue_date, gross_total, reason FROM credit_notes WHERE original_invoice_id = ? ORDER BY id", id));
        out.put("payments", jdbc.queryForList("SELECT id, provider, reference, amount, currency, paid_on, created_at FROM invoice_payments WHERE invoice_id = ? ORDER BY id", id));
        out.put("balanceDue", balanceDue(inv.get(0)));
        List<Map<String, Object>> e = jdbc.queryForList("SELECT provider, status, irn, ack_no, ack_date, error, attempts FROM einvoice_records WHERE invoice_id = ?", id);
        out.put("einvoice", e.isEmpty() ? null : e.get(0));
        return out;
    }

    public Map<String, Object> creditNoteDetail(long id) {
        List<Map<String, Object>> cn = jdbc.queryForList("SELECT c.*, i.number AS invoice_number FROM credit_notes c JOIN invoices i ON i.id = c.original_invoice_id WHERE c.id = ?", id);
        if (cn.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Credit note not found.");
        Map<String, Object> out = new LinkedHashMap<>(cn.get(0));
        out.put("lines", jdbc.queryForList("SELECT * FROM credit_note_lines WHERE credit_note_id = ? ORDER BY id", id));
        return out;
    }

    /** {@code org} null = every organization (platform); {@code issuedOnly}: the tenant never sees drafts. */
    public List<Map<String, Object>> invoices(Long org, String status, boolean issuedOnly) {
        StringBuilder sql = new StringBuilder("SELECT id, organization_id, number, status, issue_date, due_date, currency, net_total, tax_total, gross_total, "
                + "credited_total, paid_total, supply_type, paid_at, billing_period_start, billing_period_end FROM invoices WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (org != null) { sql.append(" AND organization_id = ?"); args.add(org); }
        if (issuedOnly) sql.append(" AND status <> 'DRAFT'");
        if (status != null && !status.isBlank()) { sql.append(" AND status = ?"); args.add(upper(status)); }
        sql.append(" ORDER BY COALESCE(issue_date, DATE(created_at)) DESC, id DESC LIMIT 500");
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public List<Map<String, Object>> creditNotes(Long org) {
        return org == null
                ? jdbc.queryForList("SELECT c.id, c.organization_id, c.number, c.issue_date, c.currency, c.gross_total, c.reason, i.number AS invoice_number "
                        + "FROM credit_notes c JOIN invoices i ON i.id = c.original_invoice_id ORDER BY c.id DESC LIMIT 500")
                : jdbc.queryForList("SELECT c.id, c.organization_id, c.number, c.issue_date, c.currency, c.gross_total, c.reason, i.number AS invoice_number "
                        + "FROM credit_notes c JOIN invoices i ON i.id = c.original_invoice_id WHERE c.organization_id = ? ORDER BY c.id DESC LIMIT 500", org);
    }

    // ================================================================= helpers

    /** What is still owed: gross - credited - paid (never below 0); 0 for drafts and void invoices. */
    public static BigDecimal balanceDue(Map<String, Object> inv) {
        if (!Set.of("ISSUED", "PAID").contains((String) inv.get("status"))) return BigDecimal.ZERO.setScale(2);
        BigDecimal left = ((BigDecimal) inv.get("gross_total")).subtract((BigDecimal) inv.get("credited_total")).subtract((BigDecimal) inv.get("paid_total"));
        return left.signum() < 0 ? BigDecimal.ZERO.setScale(2) : left;
    }

    /** {number, periodKey, value}: the next number of the series, locked for the rest of the transaction. Gap-free and in date order. */
    String[] nextNumber(Map<String, Object> entity, String series, LocalDate issueDate) {
        long entityId = ((Number) entity.get("id")).longValue();
        BillingRules.NumberingPeriod period = BillingRules.NumberingPeriod.valueOf((String) entity.get("numbering_period"));
        String key = BillingRules.periodKey(period, issueDate);
        // Numbering for one entity is strictly one at a time: the entity row is locked first (always after the document's
        // own row), so two issues never deadlock between the INSERT IGNORE and the FOR UPDATE below. Held for milliseconds.
        jdbc.queryForObject("SELECT id FROM issuing_entities WHERE id = ? FOR UPDATE", Long.class, entityId);
        jdbc.update("INSERT IGNORE INTO billing_sequences (issuing_entity_id, series, period_key, next_value) VALUES (?, ?, ?, 1)", entityId, series, key);
        int value = jdbc.queryForObject("SELECT next_value FROM billing_sequences WHERE issuing_entity_id = ? AND series = ? AND period_key = ? FOR UPDATE",
                Integer.class, entityId, series, key);
        // In date order within a series: a document may not be dated before the last one already issued in it.
        LocalDate last = jdbc.queryForObject("SELECT MAX(d) FROM (SELECT MAX(issue_date) AS d FROM invoices WHERE issuing_entity_id = ? AND series = ? AND period_key = ? "
                + "UNION ALL SELECT MAX(issue_date) FROM credit_notes WHERE issuing_entity_id = ? AND series = ? AND period_key = ?) x",
                LocalDate.class, entityId, series, key, entityId, series, key);
        if (last != null && issueDate.isBefore(last)) throw validation("The issue date " + issueDate + " is before the last document of this series (" + last + ").");
        String number = BillingRules.formatNumber(series, key, ((Number) entity.get("number_digits")).intValue(), value);
        String problem = BillingRules.numberProblem((String) entity.get("country"), number);
        if (problem != null) throw validation(problem);
        jdbc.update("UPDATE billing_sequences SET next_value = next_value + 1 WHERE issuing_entity_id = ? AND series = ? AND period_key = ?", entityId, series, key);
        return new String[]{number, key, String.valueOf(value)};
    }

    /** INSERT returning the generated id (never MAX(id): another insert may run at the same time). */
    private long insert(String sql, Object... args) {
        org.springframework.jdbc.support.GeneratedKeyHolder keys = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(con -> {
            java.sql.PreparedStatement ps = con.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, keys);
        return keys.getKey().longValue();
    }

    private Map<String, Object> lockInvoice(long id) {
        List<Map<String, Object>> inv = jdbc.queryForList("SELECT * FROM invoices WHERE id = ? FOR UPDATE", id);
        if (inv.isEmpty()) throw new ApiException(ErrorCode.NOT_FOUND, "Invoice not found.");
        return inv.get(0);
    }

    private void requireInvoicing(long org) {
        if (!flags.isOn(FeatureFlag.BILLING_INVOICING, org))
            throw new ApiException(ErrorCode.CONFLICT, "Invoicing is not switched on (flag billing.invoicing). Drafts can still be prepared.");
    }

    List<TaxEngine.ComponentAmount> readComponents(String jsonText) {
        if (jsonText == null || jsonText.isBlank()) return List.of();
        try {
            List<Map<String, Object>> raw = json.readValue(jsonText, new TypeReference<>() { });
            List<TaxEngine.ComponentAmount> out = new ArrayList<>();
            for (Map<String, Object> c : raw) out.add(new TaxEngine.ComponentAmount((String) c.get("name"), new BigDecimal(String.valueOf(c.get("rate"))),
                    new BigDecimal(String.valueOf(c.get("amount")))));
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("Stored tax components are not valid JSON.", e);
        }
    }

    private String write(List<TaxEngine.ComponentAmount> components) {
        try {
            List<Map<String, Object>> out = new ArrayList<>();
            for (TaxEngine.ComponentAmount c : components) out.add(Map.of("name", c.name(), "rate", c.rate(), "amount", c.amount()));
            return json.writeValueAsString(out);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String address(Map<String, Object> p) {
        StringBuilder sb = new StringBuilder();
        for (String k : new String[]{"address", "city", "postal_code"}) if (p.get(k) != null && !((String) p.get(k)).isBlank()) sb.append(sb.length() > 0 ? ", " : "").append(p.get(k));
        return sb.length() == 0 ? null : trim(sb.toString(), 500);
    }

    private static LocalDate localDate(Object o) {
        if (o == null) return null;
        if (o instanceof LocalDate d) return d;
        if (o instanceof Date d) return d.toLocalDate();
        return LocalDate.parse(String.valueOf(o));
    }

    private static String upper(String s) { return s == null ? null : s.trim().toUpperCase(Locale.ROOT); }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.trim(); }

    private static String trim(String s, int max) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    static ApiException validation(String m) { return new ApiException(ErrorCode.VALIDATION_FAILED, m); }
}
