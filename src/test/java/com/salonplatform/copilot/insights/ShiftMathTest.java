package com.salonplatform.copilot.insights;

import com.salonplatform.copilot.insights.ShiftMath.Day;
import com.salonplatform.copilot.insights.ShiftMath.Shift;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThat;

class ShiftMathTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Shift SHIFT = Shift.of("10:00", "21:00", 15);   // 11-hour day, 15 minutes grace

    private static Instant at(String time) {
        return LocalDate.of(2026, 9, 14).atTime(LocalTime.parse(time)).atZone(IST).toInstant();
    }

    @Test
    void theShiftIsOpeningToClosing() {
        assertThat(SHIFT.expectedMinutes()).isEqualTo(660);
    }

    @Test
    void overtimeIsTimeBeyondTheShiftAndLessTimeIsTimeShortOfIt() {
        Day longDay = ShiftMath.day(at("09:50"), at("21:40"), SHIFT, IST);        // 11h50 worked
        assertThat(longDay.workedMin()).isEqualTo(710);
        assertThat(longDay.overtimeMin()).isEqualTo(50);
        assertThat(longDay.lessMin()).isZero();

        Day shortDay = ShiftMath.day(at("10:05"), at("19:35"), SHIFT, IST);       // 9h30 worked
        assertThat(shortDay.overtimeMin()).isZero();
        assertThat(shortDay.lessMin()).isEqualTo(90);
    }

    @Test
    void aDayWithoutACheckOutHasNoHoursAndNoOvertimeOrLessTime() {
        Day open = ShiftMath.day(at("10:00"), null, SHIFT, IST);
        assertThat(open.present()).isTrue();
        assertThat(open.complete()).isFalse();
        assertThat(open.workedMin()).isZero();
        assertThat(open.overtimeMin()).isZero();
        assertThat(open.lessMin()).isZero();
    }

    @Test
    void aCheckOutBeforeTheCheckInIsTreatedAsMissing() {
        assertThat(ShiftMath.day(at("10:00"), at("09:00"), SHIFT, IST).complete()).isFalse();
    }

    @Test
    void lateMeansMoreThanTheGracePeriodAfterOpeningAndMinutesLateRunFromOpening() {
        assertThat(ShiftMath.day(at("10:15"), at("21:00"), SHIFT, IST).late()).isFalse();   // exactly at the grace limit
        Day late = ShiftMath.day(at("10:40"), at("21:00"), SHIFT, IST);
        assertThat(late.late()).isTrue();
        assertThat(late.minutesLate()).isEqualTo(40);
        assertThat(ShiftMath.day(at("09:55"), at("21:00"), SHIFT, IST).minutesLate()).isZero();
    }

    @Test
    void noCheckInMeansNotPresent() {
        assertThat(ShiftMath.day(null, null, SHIFT, IST).present()).isFalse();
    }

    @Test
    void theHourlyRateSpreadsTheMonthlySalaryOverTheDaysOfTheMonthAndTheShift() {
        // 30,000 a month, 30 days, 10-hour shift: 1,000 a day, 100 an hour
        assertThat(ShiftMath.hourlyRate(30_000, 30, 10)).isEqualTo(100.0);
        assertThat(ShiftMath.hourlyRate(0, 30, 10)).isZero();
        assertThat(ShiftMath.hourlyRate(30_000, 30, 0)).isZero();
    }

    @Test
    void anUnreadableTimeFallsBackToTheDefaultsTheAttendanceScreenUses() {
        Shift s = Shift.of("not a time", null, null);
        assertThat(s.open()).isEqualTo(LocalTime.of(9, 30));
        assertThat(s.close()).isEqualTo(LocalTime.of(18, 0));
        assertThat(s.graceMinutes()).isEqualTo(15);
    }
}
