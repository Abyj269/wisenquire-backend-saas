package com.leads.billing;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Step 7.2 (module 22 P3 section 7): every row of the tax table, with the seeded (DRAFT) rules of V97. */
class TaxEngineTest {

    private static TaxEngine.Component c(String name, int rate) { return new TaxEngine.Component(name, BigDecimal.valueOf(rate)); }

    static final List<TaxEngine.Rule> RULES = List.of(
            new TaxEngine.Rule(1, "IN", "IN", "INTRA_STATE", "ANY", false, List.of(c("CGST", 9), c("SGST", 9)), false, null, LocalDate.of(2017, 7, 1), null),
            new TaxEngine.Rule(2, "IN", "IN", "INTER_STATE", "ANY", false, List.of(c("IGST", 18)), false, null, LocalDate.of(2017, 7, 1), null),
            new TaxEngine.Rule(3, "IN", "OTHER", "EXPORT", "ANY", true, List.of(), false, "Supply meant for export under LUT without payment of IGST", LocalDate.of(2017, 7, 1), null),
            new TaxEngine.Rule(4, "IN", "OTHER", "EXPORT", "ANY", false, List.of(c("IGST", 18)), false, null, LocalDate.of(2017, 7, 1), null),
            new TaxEngine.Rule(5, "AE", "AE", "DOMESTIC", "ANY", false, List.of(c("VAT", 5)), false, null, LocalDate.of(2018, 1, 1), null),
            new TaxEngine.Rule(6, "AE", "OTHER", "INTERNATIONAL", "B2B", false, List.of(), false, "Zero-rated", LocalDate.of(2018, 1, 1), null),
            new TaxEngine.Rule(7, "AE", "OTHER", "INTERNATIONAL", "B2C", false, List.of(c("VAT", 5)), false, null, LocalDate.of(2018, 1, 1), null));

    static final LocalDate DAY = LocalDate.of(2026, 12, 3);
    static final TaxEngine.Entity INDIA = new TaxEngine.Entity("IN", "29", "AD290000000001L", LocalDate.of(2026, 4, 1), LocalDate.of(2027, 3, 31));
    static final TaxEngine.Entity UAE = new TaxEngine.Entity("AE", null, null, null, null);

    @Test
    void sameStateIsCgstPlusSgst() {
        var d = TaxEngine.decide(INDIA, new TaxEngine.Customer("IN", "29", "29AABCL0000A1ZI", null), DAY, RULES);
        assertEquals("INTRA_STATE", d.supplyType());
        assertEquals("29", d.placeOfSupplyState());
        var t = TaxEngine.lineTax(new BigDecimal("1000.00"), d.rule());
        assertEquals(List.of("CGST", "SGST"), t.components().stream().map(TaxEngine.ComponentAmount::name).toList());
        assertEquals(new BigDecimal("90.00"), t.components().get(0).amount());
        assertEquals(new BigDecimal("180.00"), t.tax());
        assertEquals(new BigDecimal("1180.00"), t.gross());
    }

    @Test
    void anotherStateIsIgstAndTheGstinStateIsThePlaceOfSupply() {
        // B2B: the GSTIN's state (27) wins over a different billing address state.
        var d = TaxEngine.decide(INDIA, new TaxEngine.Customer("IN", "29", "27AAPFU0939F1ZV", null), DAY, RULES);
        assertEquals("INTER_STATE", d.supplyType());
        assertEquals("27", d.placeOfSupplyState());
        assertEquals(new BigDecimal("180.00"), TaxEngine.lineTax(new BigDecimal("1000"), d.rule()).tax());
        var b2c = TaxEngine.decide(INDIA, new TaxEngine.Customer("IN", "27", null, null), DAY, RULES);
        assertEquals("INTER_STATE", b2c.supplyType());
        assertEquals("B2C", b2c.customerKind());
    }

    @Test
    void anExportIsZeroRatedWithAValidLutAndIgstWithout() {
        var withLut = TaxEngine.decide(INDIA, new TaxEngine.Customer("AE", null, null, "100000000000003"), DAY, RULES);
        assertEquals("EXPORT", withLut.supplyType());
        assertTrue(withLut.lutApplied());
        assertEquals(BigDecimal.ZERO.setScale(2), TaxEngine.lineTax(new BigDecimal("1000"), withLut.rule()).tax());
        assertTrue(withLut.rule().invoiceNote().contains("LUT"));

        var expired = TaxEngine.decide(INDIA, new TaxEngine.Customer("AE", null, null, null), LocalDate.of(2027, 4, 1), RULES);
        assertFalse(expired.lutApplied());
        assertEquals(new BigDecimal("180.00"), TaxEngine.lineTax(new BigDecimal("1000"), expired.rule()).tax(), "LUT expired: IGST 18% (ASSUMPTION)");
    }

    @Test
    void uaeVatIsFivePercentAtHomeAndZeroForAForeignBusiness() {
        var home = TaxEngine.decide(UAE, new TaxEngine.Customer("AE", null, null, "100000000000003"), DAY, RULES);
        assertEquals("DOMESTIC", home.supplyType());
        assertEquals(new BigDecimal("50.00"), TaxEngine.lineTax(new BigDecimal("1000"), home.rule()).tax());
        var b2b = TaxEngine.decide(UAE, new TaxEngine.Customer("IN", "29", "29AABCL0000A1ZI", null), DAY, RULES);
        assertEquals("INTERNATIONAL", b2b.supplyType());
        assertEquals(6, b2b.rule().id(), "the B2B rule wins over ANY / B2C");
        assertEquals(BigDecimal.ZERO.setScale(2), TaxEngine.lineTax(new BigDecimal("1000"), b2b.rule()).tax());
    }

    @Test
    void aRateChangeAppliesOnlyFromItsStartDate() {
        var newer = new TaxEngine.Rule(8, "IN", "IN", "INTRA_STATE", "ANY", false, List.of(c("CGST", 6), c("SGST", 6)), false, null, LocalDate.of(2027, 1, 1), null);
        var rules = new java.util.ArrayList<>(RULES);
        rules.add(newer);
        var customer = new TaxEngine.Customer("IN", "29", null, null);
        assertEquals(1, TaxEngine.decide(INDIA, customer, LocalDate.of(2026, 12, 31), rules).rule().id());
        assertEquals(8, TaxEngine.decide(INDIA, customer, LocalDate.of(2027, 1, 1), rules).rule().id());
    }

    @Test
    void anIndianCustomerWithoutAStateCannotBeInvoiced() {
        assertThrows(IllegalArgumentException.class, () -> TaxEngine.decide(INDIA, new TaxEngine.Customer("IN", null, null, null), DAY, RULES));
    }

    @Test
    void aCreditReversesTheComponentsExactlyOrProRata() {
        var original = TaxEngine.lineTax(new BigDecimal("1499.00"), RULES.get(0)).components(); // CGST 134.91 + SGST 134.91
        var full = TaxEngine.creditTax(new BigDecimal("1499.00"), true, original);
        assertEquals(new BigDecimal("269.82"), full.tax());
        assertEquals(original, full.components());
        var part = TaxEngine.creditTax(new BigDecimal("500.00"), false, original);
        assertEquals(new BigDecimal("45.00"), part.components().get(0).amount());
        assertEquals(new BigDecimal("590.00"), part.gross());
    }
}
