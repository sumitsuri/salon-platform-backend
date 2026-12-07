package com.salonplatform.copilot.insights;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Customers reach the model as a first name and the last four phone digits only, never a full name or number. */
class BusinessInsightsRefTest {

    @Test
    void aCustomerIsShownAsFirstNameAndLastFourDigits() {
        assertThat(BusinessInsightsService.ref("Priya Venkataraman", "+91 98765 43210")).isEqualTo("Priya (…3210)");
    }

    @Test
    void theSurnameAndTheRestOfThePhoneNumberNeverAppear() {
        String ref = BusinessInsightsService.ref("Priya Venkataraman", "9876543210");
        assertThat(ref).doesNotContain("Venkataraman").doesNotContain("98765").doesNotContain("9876543210");
    }

    @Test
    void missingDetailsStillGiveSomethingUsable() {
        assertThat(BusinessInsightsService.ref("Asha", null)).isEqualTo("Asha");
        assertThat(BusinessInsightsService.ref(null, "9876543210")).isEqualTo("Customer (…3210)");
        assertThat(BusinessInsightsService.ref("  ", "12")).isEqualTo("Customer");
    }
}
