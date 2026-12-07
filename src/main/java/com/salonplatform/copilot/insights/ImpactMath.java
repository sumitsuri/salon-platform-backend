package com.salonplatform.copilot.insights;

import java.time.LocalDate;
import java.util.List;

/**
 * How much a person's late days cost, worked out in code so the assistant never estimates it.
 *
 * <p>A late day is compared with that person's own on-time days <em>and</em> with their colleagues at the same branch on
 * the same dates. Without the second comparison a quiet weekday would be blamed on the person who happened to be late
 * on it. The result is still an association, not proof that lateness caused the gap, and the assistant says so.
 */
public final class ImpactMath {

    /** Fewest late days, and fewest on-time days, before any rupee figure is given. */
    public static final int MIN_LATE_DAYS = 5;
    public static final int MIN_ON_TIME_DAYS = 5;
    /** A late rate at or above this share of days present is a habit rather than an off day. */
    static final double HABIT_RATE = 0.20;

    private ImpactMath() {}

    /**
     * One day the person was present.
     *
     * @param colleagueAvg what each colleague present at the same branch that day took on average; null when nobody else was in
     */
    public record DayPoint(LocalDate date, boolean late, double revenue, Double colleagueAvg) {}

    public record Impact(int lateDays, int onTimeDays, double lateDayAvg, double onTimeDayAvg, Double onTimeVsColleaguesPercent,
                         Double lateVsColleaguesPercent, double estimatedLoss, String confidence, String note) {}

    public static Impact impact(List<DayPoint> days) {
        List<DayPoint> late = days.stream().filter(DayPoint::late).toList();
        List<DayPoint> onTime = days.stream().filter(d -> !d.late()).toList();
        double lateAvg = avg(late);
        double onTimeAvg = avg(onTime);
        if (late.size() < MIN_LATE_DAYS || onTime.size() < MIN_ON_TIME_DAYS) {
            return new Impact(late.size(), onTime.size(), lateAvg, onTimeAvg, null, null, 0, null,
                    "Too few days to put a rupee figure on it (needs at least " + MIN_LATE_DAYS + " late and " + MIN_ON_TIME_DAYS
                            + " on-time days).");
        }
        List<DayPoint> lateWith = late.stream().filter(d -> d.colleagueAvg() != null).toList();
        List<DayPoint> onTimeWith = onTime.stream().filter(d -> d.colleagueAvg() != null).toList();
        double colleaguesOnTime = onTimeWith.stream().mapToDouble(DayPoint::colleagueAvg).sum();
        double colleaguesLate = lateWith.stream().mapToDouble(DayPoint::colleagueAvg).sum();

        double loss;
        Double onTimeVs = null;
        Double lateVs = null;
        String note = "Compared with the same person's on-time days and with colleagues at the same branch on the same dates.";
        if (colleaguesOnTime > 0 && colleaguesLate > 0) {
            double ratioOnTime = onTimeWith.stream().mapToDouble(DayPoint::revenue).sum() / colleaguesOnTime;
            double actualLate = lateWith.stream().mapToDouble(DayPoint::revenue).sum();
            double ratioLate = actualLate / colleaguesLate;
            onTimeVs = round1(ratioOnTime * 100);
            lateVs = round1(ratioLate * 100);
            loss = Math.max(0, ratioOnTime * colleaguesLate - actualLate);
            // Scale from the days that had colleagues to all late days, if a few had none.
            if (lateWith.size() < late.size()) {
                loss = loss * late.size() / lateWith.size();
            }
        } else {
            loss = Math.max(0, (onTimeAvg - lateAvg) * late.size());
            note = "No colleagues to compare with on those days, so this is only against the person's own on-time days.";
        }
        String confidence = late.size() >= 15 ? "HIGH" : late.size() >= 8 ? "MEDIUM" : "LOW";
        return new Impact(late.size(), onTime.size(), lateAvg, onTimeAvg, onTimeVs, lateVs, loss, confidence, note);
    }

    /** CONSISTENT, OCCASIONAL, ON_TIME or NOT_ENOUGH_DATA, from the late rate and how many months it showed up in. */
    public static String pattern(int presentDays, int lateDays, int monthsObserved, int monthsLate) {
        if (presentDays < 10) {
            return "NOT_ENOUGH_DATA";
        }
        double rate = lateDays / (double) presentDays;
        if (rate >= HABIT_RATE && monthsObserved > 0 && monthsLate * 3 >= monthsObserved * 2) {
            return "CONSISTENT";
        }
        if (lateDays >= 3 || rate >= 0.10) {
            return "OCCASIONAL";
        }
        return "ON_TIME";
    }

    private static double avg(List<DayPoint> days) {
        return days.isEmpty() ? 0 : days.stream().mapToDouble(DayPoint::revenue).average().orElse(0);
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }
}
