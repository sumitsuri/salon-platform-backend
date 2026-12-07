package com.salonplatform.copilot.insights;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;

/**
 * Arithmetic for one person's day against their branch's opening hours: hours worked, overtime, less time, lateness.
 * Pure and static so every rule can be tested without a database. The branch's open and close times are the shift,
 * exactly as the staff app measures overtime and less time, and "late" uses the branch's grace period exactly as the
 * Attendance screen does.
 */
public final class ShiftMath {

    static final LocalTime DEFAULT_OPEN = LocalTime.of(9, 30);
    static final LocalTime DEFAULT_CLOSE = LocalTime.of(18, 0);
    static final int DEFAULT_GRACE_MINUTES = 15;

    private ShiftMath() {}

    /** A branch's working day. */
    public record Shift(LocalTime open, LocalTime close, int graceMinutes) {

        public static Shift of(String openTime, String closeTime, Integer graceMinutes) {
            return new Shift(parse(openTime, DEFAULT_OPEN), parse(closeTime, DEFAULT_CLOSE),
                    graceMinutes == null ? DEFAULT_GRACE_MINUTES : graceMinutes);
        }

        public long expectedMinutes() {
            return Math.max(0, Duration.between(open, close).toMinutes());
        }
    }

    /**
     * What one attendance record says.
     *
     * @param present      checked in
     * @param complete     checked in and out, so hours are known
     * @param workedMin    minutes between check-in and check-out (0 unless complete)
     * @param overtimeMin  minutes beyond the shift on a complete day
     * @param lessMin      minutes short of the shift on a complete day
     * @param late         checked in more than the grace period after opening
     * @param minutesLate  minutes after the scheduled opening time (0 unless late)
     */
    public record Day(boolean present, boolean complete, long workedMin, long overtimeMin, long lessMin, boolean late,
                      long minutesLate) {}

    public static Day day(Instant entry, Instant exit, Shift shift, ZoneId zone) {
        if (entry == null) {
            return new Day(false, false, 0, 0, 0, false, 0);
        }
        LocalTime in = entry.atZone(zone).toLocalTime();
        boolean late = in.isAfter(shift.open().plusMinutes(shift.graceMinutes()));
        long minutesLate = late ? Duration.between(shift.open(), in).toMinutes() : 0;
        if (exit == null || exit.isBefore(entry)) {
            return new Day(true, false, 0, 0, 0, late, minutesLate);
        }
        long worked = Duration.between(entry, exit).toMinutes();
        long expected = shift.expectedMinutes();
        return new Day(true, true, worked, Math.max(0, worked - expected), Math.max(0, expected - worked), late, minutesLate);
    }

    /** Monthly salary spread over the days of the month and then over the shift, which is how the salary is pro-rated. */
    public static double hourlyRate(double monthlySalary, int daysInMonth, double shiftHours) {
        if (monthlySalary <= 0 || daysInMonth <= 0 || shiftHours <= 0) {
            return 0;
        }
        return monthlySalary / daysInMonth / shiftHours;
    }

    public static double hours(long minutes) {
        return Math.round(minutes / 60.0 * 10) / 10.0;
    }

    static LocalTime parse(String value, LocalTime fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return LocalTime.parse(value.length() <= 5 ? value : value.substring(0, 5));
        } catch (Exception e) {
            return fallback;
        }
    }
}
