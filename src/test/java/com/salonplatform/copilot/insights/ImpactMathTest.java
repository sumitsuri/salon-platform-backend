package com.salonplatform.copilot.insights;

import com.salonplatform.copilot.insights.ImpactMath.DayPoint;
import com.salonplatform.copilot.insights.ImpactMath.Impact;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ImpactMathTest {

    private static final LocalDate D = LocalDate.of(2026, 9, 1);

    private static void add(List<DayPoint> out, int n, boolean late, double revenue, Double colleagueAvg) {
        for (int i = 0; i < n; i++) out.add(new DayPoint(D.plusDays(out.size()), late, revenue, colleagueAvg));
    }

    @Test
    void lateDaysAreComparedWithColleaguesOnTheSameDatesSoQuietDaysAreNotBlamedOnTheLatecomer() {
        List<DayPoint> days = new ArrayList<>();
        add(days, 10, false, 10_000, 10_000.0);   // on time: exactly as much as colleagues
        add(days, 10, true, 6_000, 10_000.0);     // late: 60% of colleagues
        Impact i = ImpactMath.impact(days);
        assertThat(i.onTimeVsColleaguesPercent()).isEqualTo(100.0);
        assertThat(i.lateVsColleaguesPercent()).isEqualTo(60.0);
        assertThat(i.estimatedLoss()).isEqualTo(40_000.0);    // 10 late days x 4,000 short of the colleague pace
        assertThat(i.confidence()).isEqualTo("MEDIUM");
    }

    @Test
    void ifEveryoneWasQuietOnThoseDaysTheLatecomerIsNotCharged() {
        List<DayPoint> days = new ArrayList<>();
        add(days, 10, false, 10_000, 10_000.0);
        add(days, 10, true, 5_000, 5_000.0);      // colleagues also earned half that day
        assertThat(ImpactMath.impact(days).estimatedLoss()).isZero();
    }

    @Test
    void withNoColleaguesItFallsBackToTheirOwnOnTimeDays() {
        List<DayPoint> days = new ArrayList<>();
        add(days, 10, false, 8_000, null);
        add(days, 6, true, 5_000, null);
        Impact i = ImpactMath.impact(days);
        assertThat(i.estimatedLoss()).isEqualTo(18_000.0);    // (8,000 - 5,000) x 6
        assertThat(i.onTimeVsColleaguesPercent()).isNull();
        assertThat(i.note()).contains("only against the person's own");
    }

    @Test
    void tooFewDaysGivesNoRupeeFigure() {
        List<DayPoint> days = new ArrayList<>();
        add(days, 20, false, 10_000, 10_000.0);
        add(days, 3, true, 1_000, 10_000.0);
        Impact i = ImpactMath.impact(days);
        assertThat(i.estimatedLoss()).isZero();
        assertThat(i.confidence()).isNull();
        assertThat(i.note()).contains("Too few days");
    }

    @Test
    void beingBetterOnLateDaysIsNeverANegativeLoss() {
        List<DayPoint> days = new ArrayList<>();
        add(days, 10, false, 5_000, 10_000.0);
        add(days, 10, true, 9_000, 10_000.0);
        assertThat(ImpactMath.impact(days).estimatedLoss()).isZero();
    }

    @Test
    void aHabitIsLateOftenAndInMostMonths() {
        assertThat(ImpactMath.pattern(120, 40, 6, 5)).isEqualTo("CONSISTENT");
        assertThat(ImpactMath.pattern(120, 40, 6, 2)).isEqualTo("OCCASIONAL");   // many lates but bunched in two months
        assertThat(ImpactMath.pattern(150, 6, 6, 0)).isEqualTo("OCCASIONAL");
        assertThat(ImpactMath.pattern(150, 1, 6, 0)).isEqualTo("ON_TIME");
        assertThat(ImpactMath.pattern(6, 4, 1, 1)).isEqualTo("NOT_ENOUGH_DATA");
    }
}
