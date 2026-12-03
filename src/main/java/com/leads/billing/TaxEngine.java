package com.leads.billing;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Module 22 P3 section 3.3 (Step 7.2): which tax applies to an invoice and how much, from data (tax_rules), never from
 * code. Pure (unit-tested in TaxEngineTest); the caller loads the rules and the parties.
 * <ul>
 *   <li>Supply type: an Indian entity and an Indian customer in the same GST state = INTRA_STATE (CGST + SGST), another
 *   state = INTER_STATE (IGST); a customer outside India = EXPORT (zero-rated with a valid LUT, else IGST). A UAE entity
 *   and a UAE customer = DOMESTIC (VAT 5%), else INTERNATIONAL.</li>
 *   <li>Place of supply (India): the GSTIN's state for a B2B customer, else the billing address state.</li>
 *   <li>Each component is rounded to 2 decimals per line; the invoice totals are the sums of the lines.</li>
 * </ul>
 */
public final class TaxEngine {

    private TaxEngine() { }

    public record Entity(String country, String stateCode, String lutReference, LocalDate lutValidFrom, LocalDate lutValidTo) { }

    public record Customer(String country, String stateCode, String gstin, String trn) {
        public boolean b2b() { return notBlank(gstin) || notBlank(trn); }
        public String kind() { return b2b() ? "B2B" : "B2C"; }
    }

    public record Component(String name, BigDecimal rate) { }

    public record Rule(long id, String entityCountry, String customerCountry, String supplyType, String customerKind, boolean requiresLut,
                       List<Component> components, boolean reverseCharge, String invoiceNote, LocalDate validFrom, LocalDate validTo) { }

    public record Decision(String supplyType, String placeOfSupplyState, String customerKind, boolean lutApplied, Rule rule) { }

    public record LineTax(BigDecimal net, List<ComponentAmount> components, BigDecimal tax, BigDecimal gross) { }

    public record ComponentAmount(String name, BigDecimal rate, BigDecimal amount) { }

    /** The GST state that decides intra- vs inter-state: the GSTIN's state for B2B, else the billing address state. */
    public static String placeOfSupply(Customer c) {
        if (!"IN".equals(c.country())) return null;
        if (notBlank(c.gstin()) && c.gstin().length() >= 2) return c.gstin().substring(0, 2);
        return notBlank(c.stateCode()) ? c.stateCode() : null;
    }

    public static boolean lutValid(Entity e, LocalDate on) {
        return notBlank(e.lutReference()) && (e.lutValidFrom() == null || !on.isBefore(e.lutValidFrom()))
                && (e.lutValidTo() == null || !on.isAfter(e.lutValidTo()));
    }

    /**
     * Picks the rule for the parties on {@code issueDate}. Throws {@link IllegalArgumentException} with a reason when the
     * data is incomplete (e.g. an Indian customer without a state) or no rule applies.
     */
    public static Decision decide(Entity e, Customer c, LocalDate issueDate, List<Rule> rules) {
        String supplyType;
        String pos = null;
        String customerCountry;
        if ("IN".equals(e.country())) {
            if ("IN".equals(c.country())) {
                pos = placeOfSupply(c);
                if (pos == null) throw new IllegalArgumentException("The customer's Indian state (or GSTIN) is required for the place of supply.");
                if (!notBlank(e.stateCode())) throw new IllegalArgumentException("The issuing entity's GST state is not set.");
                supplyType = pos.equals(e.stateCode()) ? "INTRA_STATE" : "INTER_STATE";
                customerCountry = "IN";
            } else {
                supplyType = "EXPORT";
                customerCountry = "OTHER";
            }
        } else if ("AE".equals(e.country())) {
            supplyType = "AE".equals(c.country()) ? "DOMESTIC" : "INTERNATIONAL";
            customerCountry = "AE".equals(c.country()) ? "AE" : "OTHER";
        } else {
            throw new IllegalArgumentException("Unsupported issuing entity country: " + e.country());
        }
        boolean lut = "EXPORT".equals(supplyType) && lutValid(e, issueDate);
        String kind = c.kind();
        final String st = supplyType, cc = customerCountry;
        Optional<Rule> rule = rules.stream()
                .filter(r -> r.entityCountry().equals(e.country()) && r.customerCountry().equals(cc) && r.supplyType().equals(st))
                .filter(r -> "ANY".equals(r.customerKind()) || r.customerKind().equals(kind))
                .filter(r -> !r.requiresLut() || lut)
                .filter(r -> !issueDate.isBefore(r.validFrom()) && (r.validTo() == null || issueDate.isBefore(r.validTo())))
                // An LUT rule wins over the plain export rule; a specific customer kind over ANY; the newest rule last.
                .max(Comparator.<Rule>comparingInt(r -> r.requiresLut() ? 1 : 0)
                        .thenComparingInt(r -> "ANY".equals(r.customerKind()) ? 0 : 1)
                        .thenComparing(Rule::validFrom));
        if (rule.isEmpty()) throw new IllegalArgumentException("No tax rule applies to " + e.country() + " -> " + cc + " " + st + " " + kind + " on " + issueDate + ".");
        return new Decision(supplyType, pos, kind, lut && rule.get().requiresLut(), rule.get());
    }

    /** One line's tax: each component rounded to 2 decimals. */
    public static LineTax lineTax(BigDecimal net, Rule rule) {
        BigDecimal n = BillingRules.money(net);
        List<ComponentAmount> out = new ArrayList<>();
        BigDecimal tax = BigDecimal.ZERO.setScale(2);
        for (Component c : rule.components()) {
            BigDecimal amount = BillingRules.tax(n, c.rate());
            out.add(new ComponentAmount(c.name(), c.rate(), amount));
            tax = tax.add(amount);
        }
        return new LineTax(n, out, tax, n.add(tax));
    }

    /**
     * A credit of {@code net} against a line: {@code exact} (the whole line, nothing credited before) reverses each
     * original component exactly; otherwise each component is taken pro rata (net x rate, rounded).
     */
    public static LineTax creditTax(BigDecimal net, boolean exact, List<ComponentAmount> original) {
        BigDecimal n = BillingRules.money(net);
        List<ComponentAmount> out = new ArrayList<>();
        BigDecimal tax = BigDecimal.ZERO.setScale(2);
        boolean full = exact;
        for (ComponentAmount c : original) {
            BigDecimal amount = full ? c.amount() : BillingRules.tax(n, c.rate());
            out.add(new ComponentAmount(c.name(), c.rate(), amount));
            tax = tax.add(amount);
        }
        return new LineTax(n, out, tax, n.add(tax));
    }

    private static boolean notBlank(String s) { return s != null && !s.isBlank(); }
}
