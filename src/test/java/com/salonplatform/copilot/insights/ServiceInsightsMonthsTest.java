package com.salonplatform.copilot.insights;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class ServiceInsightsMonthsTest {

    @Test
    void wholeCalendarMonthsCountAsOneEachWhateverTheirLength() {
        assertThat(ServiceInsightsService.calendarMonths(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 30))).isCloseTo(1.0, within(1e-9));
        assertThat(ServiceInsightsService.calendarMonths(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28))).isCloseTo(1.0, within(1e-9));
        assertThat(ServiceInsightsService.calendarMonths(LocalDate.of(2026, 8, 1), LocalDate.of(2026, 10, 31))).isCloseTo(3.0, within(1e-9));
    }

    @Test
    void aPartMonthIsTheShareOfItsDays() {
        assertThat(ServiceInsightsService.calendarMonths(LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 15))).isCloseTo(0.5, within(1e-9));
    }
}
