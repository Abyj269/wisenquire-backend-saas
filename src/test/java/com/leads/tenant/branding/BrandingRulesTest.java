package com.leads.tenant.branding;

import com.leads.exception.ApiException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Module 24 (Step 8.2): display branding fields. */
class BrandingRulesTest {

    @Test
    void coloursAreHexAndLowerCased() {
        assertEquals("#1f6feb", BrandingRules.color("#1F6FEB", "primaryColor"));
        assertNull(BrandingRules.color("  ", "primaryColor"), "blank = default brand");
        for (String bad : new String[]{"1f6feb", "#1f6fe", "#1f6febb", "red", "rgb(1,2,3)", "#12345g"})
            assertThrows(ApiException.class, () -> BrandingRules.color(bad, "primaryColor"), bad);
    }

    @Test
    void textIsPlainAndShort() {
        assertEquals("Acme Motors", BrandingRules.displayName("  Acme Motors "));
        assertThrows(ApiException.class, () -> BrandingRules.displayName("<b>Acme</b>"));
        assertThrows(ApiException.class, () -> BrandingRules.displayName("x".repeat(101)));
        assertEquals("Welcome back", BrandingRules.message("Welcome back"));
        assertThrows(ApiException.class, () -> BrandingRules.message("<script>x</script>"));
        assertThrows(ApiException.class, () -> BrandingRules.message("x".repeat(301)));
        assertNull(BrandingRules.message(""));
    }
}
