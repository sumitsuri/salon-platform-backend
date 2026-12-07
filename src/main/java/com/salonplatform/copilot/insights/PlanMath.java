package com.salonplatform.copilot.insights;

import java.util.ArrayList;
import java.util.List;

/**
 * The arithmetic behind a target plan: what is still needed, per day, and whether that is realistic. In code so the
 * numbers an owner sees are exact and the same every time they ask.
 */
public final class PlanMath {

    private PlanMath() {}

    /** Share the remaining amount across days in proportion to the weights; equal shares if the weights carry no signal. */
    public static List<Double> spread(double remaining, List<Double> weights) {
        List<Double> out = new ArrayList<>();
        if (weights.isEmpty()) {
            return out;
        }
        double sum = weights.stream().mapToDouble(Double::doubleValue).sum();
        for (double w : weights) {
            out.add(remaining <= 0 ? 0.0 : sum <= 0 ? remaining / weights.size() : remaining * w / sum);
        }
        return out;
    }

    /** Days a person is likely to work in what is left of the month: their recent attendance rate, less approved leave ahead. */
    public static double expectedWorkingDays(int daysLeft, double attendanceRate, int approvedLeaveDaysAhead) {
        double rate = Math.max(0.3, Math.min(1.0, attendanceRate));
        return Math.max(0, daysLeft * rate - approvedLeaveDaysAhead);
    }

    /**
     * ACHIEVED, ON_TRACK, STRETCH, UNLIKELY, NO_TARGET, NO_DAYS_LEFT or UNKNOWN.
     * Compares the daily amount still needed with what the person has averaged on the days they worked this month.
     */
    public static String feasibility(boolean hasTarget, double remaining, double expectedWorkingDaysLeft, double avgPerWorkingDay) {
        if (!hasTarget) return "NO_TARGET";
        if (remaining <= 0) return "ACHIEVED";
        if (expectedWorkingDaysLeft < 0.5) return "NO_DAYS_LEFT";
        if (avgPerWorkingDay <= 0) return "UNKNOWN";
        double ratio = remaining / expectedWorkingDaysLeft / avgPerWorkingDay;
        if (ratio <= 1.0) return "ON_TRACK";
        if (ratio <= 1.25) return "STRETCH";
        return "UNLIKELY";
    }

    /** Where the month should be by now if the target were earned evenly, as the Targets screens show it. */
    public static double straightLine(double target, int dayOfMonth, int daysInMonth) {
        return daysInMonth <= 0 ? 0 : target * dayOfMonth / daysInMonth;
    }
}
