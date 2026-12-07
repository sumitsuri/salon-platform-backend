package com.salonplatform.copilot.insights;

import java.util.ArrayList;
import java.util.List;

/**
 * Arithmetic for a price review: how much each service's price could rise to close a branch's gap to its sales target,
 * and what that would earn if some customers buy less because of it. In code so the owner gets the same, checkable
 * numbers every time.
 *
 * <p>The model of demand is deliberately plain: for a price rise of p, units sold fall by elasticity x p (linear). The
 * business has no history of price changes to measure elasticity from, so it is an assumption the owner can vary, and
 * every result is also shown at a low and a high assumption.
 */
public final class PriceMath {

    /** A service at one branch, over a typical month, counting only sales that are exposed to the price (not prepaid packages). */
    public record Line(String service, double price, double unitsPerMonth, double trendPercent, double brandMedianPrice) {}

    /** The recommended price for one service. */
    public record Change(Line line, double newPrice, double increasePercent, double unitsChangePercent, double extraMonthlyRevenue,
                         List<String> reasons) {}

    public record Plan(double basePercent, boolean reachesTarget, double extraMonthlyRevenue, double maxPossibleExtra, List<Change> changes) {}

    private PriceMath() {}

    /** How strongly a service should move compared with the base rise, and why. */
    static double weight(Line l, List<String> reasons) {
        double w = 1.0;
        if (l.brandMedianPrice() > 0 && l.price() < 0.98 * l.brandMedianPrice()) {
            w += 0.5;
            reasons.add("priced below the brand median");
        }
        if (l.trendPercent() >= 5) {
            w += 0.3;
            reasons.add("demand growing");
        }
        if (l.trendPercent() <= -10) {
            w -= 0.5;
            reasons.add("demand softening, so a smaller rise");
        }
        return Math.max(0.25, w);
    }

    /** Menu prices move in neat steps: to the nearest 10 rupees, or the nearest 50 from 10,000 up. */
    public static double roundPrice(double p) {
        double step = stepOf(p);
        return Math.round(p / step) * step;
    }

    private static double stepOf(double p) {
        return p < 10_000 ? 10 : 50;
    }

    static Change change(Line l, double base, double cap, double elasticity) {
        List<String> reasons = new ArrayList<>();
        double rise = Math.min(cap, base * weight(l, reasons));
        double np = rise <= 0 ? l.price() : roundPrice(l.price() * (1 + rise));
        if (np > l.price() * (1 + cap) + 1e-9) np = Math.floor(l.price() * (1 + cap) / stepOf(l.price() * (1 + cap))) * stepOf(l.price() * (1 + cap));
        if (np < l.price()) np = l.price();
        double actual = l.price() <= 0 ? 0 : np / l.price() - 1;
        double unitsFactor = Math.max(0, 1 - elasticity * actual);
        double extra = l.unitsPerMonth() * (unitsFactor * np - l.price());
        return new Change(l, np, actual * 100, (unitsFactor - 1) * 100, extra, reasons);
    }

    static double extra(List<Line> lines, double base, double cap, double elasticity) {
        double sum = 0;
        for (Line l : lines) sum += change(l, base, cap, elasticity).extraMonthlyRevenue();
        return sum;
    }

    /**
     * Finds the smallest base rise whose total extra monthly revenue reaches {@code needed}. If none within the cap does, returns
     * the rise that earns the most (it may earn less than {@code needed}, and {@code reachesTarget} is false).
     */
    public static Plan solve(List<Line> lines, double needed, double cap, double elasticity) {
        double bestBase = 0, bestExtra = 0;
        double hi = cap / 0.25;   // the lightest-weighted service reaches the cap here
        int steps = 480;
        for (int i = 0; i <= steps; i++) {
            double base = hi * i / steps;
            double e = extra(lines, base, cap, elasticity);
            if (needed > 0 && e >= needed) {
                return plan(lines, base, cap, elasticity, true, e);
            }
            if (e > bestExtra) {
                bestExtra = e;
                bestBase = base;
            }
        }
        // needed <= 0: nothing has to be raised to hit the target; otherwise this is the most that price alone can earn
        return plan(lines, needed <= 0 ? 0 : bestBase, cap, elasticity, needed <= 0, needed <= 0 ? 0 : bestExtra);
    }

    /** The same recommended prices, valued under a different demand assumption. */
    public static double extraAt(Plan plan, double elasticity) {
        double sum = 0;
        for (Change c : plan.changes()) {
            double actual = c.line().price() <= 0 ? 0 : c.newPrice() / c.line().price() - 1;
            double factor = Math.max(0, 1 - elasticity * actual);
            sum += c.line().unitsPerMonth() * (factor * c.newPrice() - c.line().price());
        }
        return sum;
    }

    /** What the same percentage rise on every service would add in a month, with prices rounded as in the recommendation. */
    public static double uniformExtra(List<Line> lines, double rise, double elasticity) {
        double sum = 0;
        for (Line l : lines) {
            double np = Math.max(l.price(), roundPrice(l.price() * (1 + rise)));
            double actual = l.price() <= 0 ? 0 : np / l.price() - 1;
            sum += l.unitsPerMonth() * (Math.max(0, 1 - elasticity * actual) * np - l.price());
        }
        return sum;
    }

    private static Plan plan(List<Line> lines, double base, double cap, double elasticity, boolean reaches, double extra) {
        List<Change> changes = new ArrayList<>();
        for (Line l : lines) changes.add(change(l, base, cap, elasticity));
        double max = 0;
        for (int i = 0; i <= 480; i++) max = Math.max(max, extra(lines, cap / 0.25 * i / 480, cap, elasticity));
        return new Plan(base * 100, reaches, extra, max, changes);
    }
}
