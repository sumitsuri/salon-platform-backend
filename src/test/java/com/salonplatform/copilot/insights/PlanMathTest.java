package com.salonplatform.copilot.insights;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class PlanMathTest {

    @Test
    void whatIsStillNeededIsSharedInProportionToTheUsualBusyAndQuietDays() {
        List<Double> quota = PlanMath.spread(90_000, List.of(1.0, 2.0, 3.0));
        assertThat(quota).containsExactly(15_000.0, 30_000.0, 45_000.0);
        assertThat(quota.stream().mapToDouble(Double::doubleValue).sum()).isEqualTo(90_000.0);
    }

    @Test
    void withNoWeekdayPatternTheDaysShareEqually() {
        assertThat(PlanMath.spread(60_000, List.of(0.0, 0.0, 0.0))).containsExactly(20_000.0, 20_000.0, 20_000.0);
    }

    @Test
    void nothingIsNeededOnceTheTargetIsMet() {
        assertThat(PlanMath.spread(0, List.of(1.0, 1.0))).containsExactly(0.0, 0.0);
    }

    @Test
    void workingDaysLeftFollowRecentAttendanceAndSubtractApprovedLeaveAhead() {
        assertThat(PlanMath.expectedWorkingDays(10, 0.9, 0)).isCloseTo(9.0, within(1e-9));
        assertThat(PlanMath.expectedWorkingDays(10, 0.9, 2)).isCloseTo(7.0, within(1e-9));
        assertThat(PlanMath.expectedWorkingDays(2, 0.9, 5)).isZero();
        assertThat(PlanMath.expectedWorkingDays(10, 0.0, 0)).isCloseTo(3.0, within(1e-9));   // never assumes less than 30%
    }

    @Test
    void theOutlookComparesWhatIsNeededPerDayWithWhatThePersonHasAveraged() {
        // 50,000 still needed over 10 working days = 5,000 a day
        assertThat(PlanMath.feasibility(true, 50_000, 10, 6_000)).isEqualTo("ON_TRACK");
        assertThat(PlanMath.feasibility(true, 50_000, 10, 4_500)).isEqualTo("STRETCH");    // needs 11% more
        assertThat(PlanMath.feasibility(true, 50_000, 10, 3_000)).isEqualTo("UNLIKELY");   // needs 67% more
        assertThat(PlanMath.feasibility(true, -1_000, 10, 3_000)).isEqualTo("ACHIEVED");
        assertThat(PlanMath.feasibility(false, 50_000, 10, 3_000)).isEqualTo("NO_TARGET");
        assertThat(PlanMath.feasibility(true, 50_000, 0, 3_000)).isEqualTo("NO_DAYS_LEFT");
        assertThat(PlanMath.feasibility(true, 50_000, 10, 0)).isEqualTo("UNKNOWN");
    }

    @Test
    void theStraightLinePlanMatchesTheTargetsScreens() {
        assertThat(PlanMath.straightLine(300_000, 10, 30)).isCloseTo(100_000.0, within(1e-6));
        assertThat(PlanMath.straightLine(300_000, 0, 30)).isZero();
    }
}
