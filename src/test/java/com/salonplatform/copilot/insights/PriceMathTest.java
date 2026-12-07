package com.salonplatform.copilot.insights;

import com.salonplatform.copilot.insights.PriceMath.Change;
import com.salonplatform.copilot.insights.PriceMath.Line;
import com.salonplatform.copilot.insights.PriceMath.Plan;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class PriceMathTest {

    private static Line line(String name, double price, double units, double trend, double median) {
        return new Line(name, price, units, trend, median);
    }

    @Test
    void pricesMoveInNeatSteps() {
        assertThat(PriceMath.roundPrice(1234)).isEqualTo(1230);
        assertThat(PriceMath.roundPrice(1236)).isEqualTo(1240);
        assertThat(PriceMath.roundPrice(2634)).isEqualTo(2630);
        assertThat(PriceMath.roundPrice(12320)).isEqualTo(12300);
        assertThat(PriceMath.roundPrice(12340)).isEqualTo(12350);
    }

    @Test
    void anExtraRupeeIsValuedAfterTheCustomersWhoLeave() {
        // 1000 -> 1100 is +10%; with elasticity 0.5 units fall 5%: 100 units become 95. Revenue 100,000 -> 104,500.
        List<Line> lines = List.of(line("Cut", 1000, 100, 0, 1000));
        Change c = PriceMath.change(lines.get(0), 0.10, 0.30, 0.5);
        assertThat(c.newPrice()).isEqualTo(1100);
        assertThat(c.unitsChangePercent()).isCloseTo(-5.0, within(0.001));
        assertThat(c.extraMonthlyRevenue()).isCloseTo(4500.0, within(0.001));
    }

    @Test
    void theRiseOnAnyServiceIsCapped() {
        Change c = PriceMath.change(line("Cut", 1000, 100, 0, 2000), 0.40, 0.15, 0.5);   // would be 40% x 1.5, cap is 15%
        assertThat(c.increasePercent()).isCloseTo(15.0, within(0.01));
    }

    @Test
    void roundingNeverTakesAPriceOverTheCap() {
        Change c = PriceMath.change(line("Hair Spa", 1580, 50, 0, 1580), 0.40, 0.15, 0.5);   // 15% of 1580 is 1817; the neat price is 1810
        assertThat(c.newPrice()).isEqualTo(1810);
        assertThat(c.increasePercent()).isLessThanOrEqualTo(15.0);
    }

    @Test
    void servicesBelowTheMedianAndGrowingRiseMoreAndSofteningOnesRiseLess() {
        Change base = PriceMath.change(line("A", 1000, 50, 0, 1000), 0.10, 0.30, 0.5);
        Change below = PriceMath.change(line("B", 1000, 50, 0, 1500), 0.10, 0.30, 0.5);
        Change growing = PriceMath.change(line("C", 1000, 50, 10, 1000), 0.10, 0.30, 0.5);
        Change falling = PriceMath.change(line("D", 1000, 50, -20, 1000), 0.10, 0.30, 0.5);
        assertThat(below.newPrice()).isGreaterThan(base.newPrice());
        assertThat(growing.newPrice()).isGreaterThan(base.newPrice());
        assertThat(falling.newPrice()).isLessThan(base.newPrice());
        assertThat(below.reasons()).contains("priced below the brand median");
        assertThat(falling.reasons()).anyMatch(r -> r.contains("softening"));
    }

    @Test
    void theSolverFindsTheSmallestRiseThatClosesTheGap() {
        List<Line> lines = new ArrayList<>();
        for (int i = 0; i < 10; i++) lines.add(line("S" + i, 1000 + i * 100, 40, 0, 0));
        Plan plan = PriceMath.solve(lines, 30_000, 0.15, 0.5);
        assertThat(plan.reachesTarget()).isTrue();
        assertThat(plan.extraMonthlyRevenue()).isGreaterThanOrEqualTo(30_000);
        // a rise one step smaller does not get there
        double smaller = PriceMath.extra(lines, plan.basePercent() / 100.0 - 0.003, 0.15, 0.5);
        assertThat(smaller).isLessThan(30_000);
        // the figure agrees with adding up the individual changes
        assertThat(plan.changes().stream().mapToDouble(Change::extraMonthlyRevenue).sum())
                .isCloseTo(plan.extraMonthlyRevenue(), within(0.01));
    }

    @Test
    void whenTheGapIsTooBigTheSolverSaysSoAndReturnsTheBestItCan() {
        List<Line> lines = List.of(line("Cut", 1000, 100, 0, 1000));
        Plan plan = PriceMath.solve(lines, 1_000_000, 0.15, 0.5);
        assertThat(plan.reachesTarget()).isFalse();
        assertThat(plan.extraMonthlyRevenue()).isPositive().isLessThan(1_000_000);
        assertThat(plan.maxPossibleExtra()).isGreaterThanOrEqualTo(plan.extraMonthlyRevenue() - 0.01);
    }

    @Test
    void aPriceThatIsNotRaisedIsNeverRounded() {
        Change c = PriceMath.change(line("Facial", 2635, 40, 0, 2635), 0, 0.15, 0.5);
        assertThat(c.newPrice()).isEqualTo(2635);
        assertThat(c.extraMonthlyRevenue()).isZero();
    }

    @Test
    void noGapMeansNoRise() {
        Plan plan = PriceMath.solve(List.of(line("Cut", 1000, 100, 0, 1000)), 0, 0.15, 0.5);
        assertThat(plan.changes().get(0).newPrice()).isEqualTo(1000);
        assertThat(plan.extraMonthlyRevenue()).isZero();
    }

    @Test
    void ifCustomersReactStronglyEnoughARiseEarnsLess() {
        Plan plan = PriceMath.solve(List.of(line("Cut", 1000, 100, 0, 1000)), 5_000, 0.15, 0.5);
        double calm = PriceMath.extraAt(plan, 0.3);
        double harsh = PriceMath.extraAt(plan, 1.2);
        assertThat(calm).isGreaterThan(harsh);
        assertThat(PriceMath.extraAt(plan, 0.5)).isCloseTo(plan.extraMonthlyRevenue(), within(0.01));
    }

    @Test
    void aUniformRiseIsValuedTheSameWay() {
        // +10% on 1000 with 100 units at elasticity 0.5: 4,500 extra
        assertThat(PriceMath.uniformExtra(List.of(line("Cut", 1000, 100, 0, 1000)), 0.10, 0.5)).isCloseTo(4500.0, within(0.001));
    }
}
