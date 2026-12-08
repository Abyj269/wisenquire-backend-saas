package com.leads.billing.checkout;

import com.leads.exception.ApiException;
import com.leads.exception.ErrorCode;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** Module 22 manual checkout (2026-12-07): the rules that need no database. */
class PlanCheckoutRulesTest {

    @Test
    void cycleAcceptsBothCyclesInAnyCaseAndRefusesTheRest() {
        assertEquals(PlanCheckoutRules.Cycle.MONTHLY, PlanCheckoutRules.cycle(" monthly "));
        assertEquals(PlanCheckoutRules.Cycle.YEARLY, PlanCheckoutRules.cycle("YEARLY"));
        assertValidation(() -> PlanCheckoutRules.cycle("weekly"));
        assertValidation(() -> PlanCheckoutRules.cycle(" "));
        assertValidation(() -> PlanCheckoutRules.cycle(null));
    }

    @Test
    void planCodeIsUpperCasedAndRequired() {
        assertEquals("GROWTH", PlanCheckoutRules.planCode(" growth "));
        assertValidation(() -> PlanCheckoutRules.planCode(""));
    }

    @Test
    void referenceIsOneLineOfThreeToHundredCharacters() {
        assertEquals("UTR123", PlanCheckoutRules.reference("  UTR123 "));
        assertValidation(() -> PlanCheckoutRules.reference("ab"));
        assertValidation(() -> PlanCheckoutRules.reference("x".repeat(101)));
        assertValidation(() -> PlanCheckoutRules.reference("UTR\n123"));
        assertValidation(() -> PlanCheckoutRules.reference(null));
        assertEquals(100, PlanCheckoutRules.reference("x".repeat(100)).length());
    }

    @Test
    void lineTextNamesThePlanAndTheLengthNotTheDates() {
        assertEquals("WiseNquire Growth plan (monthly), one month from the payment date",
                PlanCheckoutRules.lineText("WiseNquire", "Growth", PlanCheckoutRules.Cycle.MONTHLY));
        assertEquals("WiseNquire Business plan (yearly), one year from the payment date",
                PlanCheckoutRules.lineText("WiseNquire", "Business", PlanCheckoutRules.Cycle.YEARLY));
    }

    @Test
    void periodEndIsTheDayBeforeTheSameDateNextMonthOrYear() {
        assertEquals(LocalDate.of(2027, 1, 6), PlanCheckoutRules.periodEnd(LocalDate.of(2026, 12, 7), PlanCheckoutRules.Cycle.MONTHLY));
        assertEquals(LocalDate.of(2027, 12, 6), PlanCheckoutRules.periodEnd(LocalDate.of(2026, 12, 7), PlanCheckoutRules.Cycle.YEARLY));
        // Month end: 31 Jan + 1 month = 28 Feb, so the period ends on 27 Feb (the monthly job's rule).
        assertEquals(LocalDate.of(2027, 2, 27), PlanCheckoutRules.periodEnd(LocalDate.of(2027, 1, 31), PlanCheckoutRules.Cycle.MONTHLY));
        assertEquals(LocalDate.of(2029, 2, 27), PlanCheckoutRules.periodEnd(LocalDate.of(2028, 2, 29), PlanCheckoutRules.Cycle.YEARLY));
    }

    private static void assertValidation(Runnable r) {
        ApiException e = assertThrows(ApiException.class, r::run);
        assertEquals(ErrorCode.VALIDATION_FAILED, e.getCode());
    }
}
