package com.leads.billing;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;

import static com.leads.billing.BillingRules.NumberingPeriod.*;
import static org.junit.jupiter.api.Assertions.*;

/** Step 7.2 (module 22 P3): GSTIN/TRN, numbering periods and lengths, money formats and amounts in words. */
class BillingRulesTest {

    @Test
    void gstinNeedsTheRightCheckCharacterAndTrnFifteenDigits() {
        assertTrue(BillingRules.validGstin("27AAPFU0939F1ZV"), "a known valid GSTIN");
        assertTrue(BillingRules.validGstin("29AAAAA0000A1ZY"), "the placeholder entity's GSTIN");
        assertFalse(BillingRules.validGstin("27AAPFU0939F1ZW"), "wrong check character");
        assertFalse(BillingRules.validGstin("27AAPFU0939F1Z"), "too short");
        assertTrue(BillingRules.gstinMatchesState("27AAPFU0939F1ZV", "27"));
        assertFalse(BillingRules.gstinMatchesState("27AAPFU0939F1ZV", "29"));
        assertTrue(BillingRules.validTrn("100000000000003"));
        assertFalse(BillingRules.validTrn("10000000000000"));
        assertFalse(BillingRules.validTrn("10000000000000A"));
    }

    @Test
    void theIndianFinancialYearTurnsOnFirstAprilInIndia() {
        assertEquals("26-27", BillingRules.periodKey(FINANCIAL_YEAR, LocalDate.of(2027, 3, 31)));
        assertEquals("27-28", BillingRules.periodKey(FINANCIAL_YEAR, LocalDate.of(2027, 4, 1)));
        assertEquals("99-00", BillingRules.periodKey(FINANCIAL_YEAR, LocalDate.of(2099, 4, 1)));
        // 1 April 2027 00:00 IST is 31 March 22:30 server time (Asia/Dubai): the entity's own date decides.
        LocalDate indiaDate = Instant.parse("2027-03-31T18:30:00Z").atZone(ZoneId.of("Asia/Kolkata")).toLocalDate();
        LocalDate serverDate = Instant.parse("2027-03-31T18:30:00Z").atZone(ZoneId.of("Asia/Dubai")).toLocalDate();
        assertEquals("27-28", BillingRules.periodKey(FINANCIAL_YEAR, indiaDate));
        assertEquals("26-27", BillingRules.periodKey(FINANCIAL_YEAR, serverDate), "the server's date would still be the old year");
        assertEquals("2027", BillingRules.periodKey(CALENDAR_YEAR, LocalDate.of(2027, 6, 1)));
        assertEquals("ALL", BillingRules.periodKey(CONTINUOUS, LocalDate.of(2027, 6, 1)));
    }

    @Test
    void numbersAreFormattedAndAnIndianNumberHasAtMostSixteenCharacters() {
        assertEquals("INV/26-27/000123", BillingRules.formatNumber("INV/", "26-27", 6, 123));
        assertEquals(16, "INV/26-27/000123".length());
        assertNull(BillingRules.numberProblem("IN", "INV/26-27/000123"));
        assertEquals("CN/26-27/000045", BillingRules.formatNumber("CN/", "26-27", 6, 45));
        assertEquals("INV-2027-000123", BillingRules.formatNumber("INV-", "2027", 6, 123));
        assertEquals("INV-000007", BillingRules.formatNumber("INV-", "ALL", 6, 7));
        assertNotNull(BillingRules.numberProblem("IN", BillingRules.longestNumber("INVOICE/", FINANCIAL_YEAR, 6)), "INVOICE/99-00/999999 is 20 characters");
        assertNull(BillingRules.numberProblem("AE", BillingRules.longestNumber("INVOICE-", CALENDAR_YEAR, 6)), "the UAE has no 16-character rule");
        assertNotNull(BillingRules.numberProblem("IN", "INV 26"), "spaces are not allowed");
    }

    @Test
    void moneyIsRoundedPerComponentAndIndianAmountsUseLakhGrouping() {
        assertEquals(new BigDecimal("134.91"), BillingRules.tax(new BigDecimal("1499.00"), new BigDecimal("9")));
        assertEquals("1,23,45,678.50", BillingRules.format(new BigDecimal("12345678.5"), "INR"));
        assertEquals("1,499.00", BillingRules.format(new BigDecimal("1499"), "INR"));
        assertEquals("12,345,678.50", BillingRules.format(new BigDecimal("12345678.5"), "AED"));
        assertEquals("999.00", BillingRules.format(new BigDecimal("999"), "INR"));
    }

    @Test
    void amountsInWords() {
        assertEquals("Rupees One Lakh Twenty Three Thousand Four Hundred Fifty Six and Fifty Paise Only",
                BillingRules.inWords(new BigDecimal("123456.50"), "INR"));
        assertEquals("Rupees One Crore Only", BillingRules.inWords(new BigDecimal("10000000"), "INR"));
        assertEquals("Dirhams One Thousand Two Hundred Thirty Four and Five Fils Only", BillingRules.inWords(new BigDecimal("1234.05"), "AED"));
        assertEquals("Rupees Zero Only", BillingRules.inWords(BigDecimal.ZERO, "INR"));
    }
}
