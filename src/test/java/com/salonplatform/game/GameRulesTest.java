package com.salonplatform.game;

import com.salonplatform.game.GameRules.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

class GameRulesTest {

    private static final LocalDate MON = LocalDate.of(2027, 1, 4);
    private final UUID rehan = UUID.randomUUID();
    private final List<Line> lines = new ArrayList<>();
    private final List<Rate> rates = new ArrayList<>(List.of(rate(MON, "20")));

    @Test
    void addOnNeedsAnotherServiceARealPriceAndToBeNewForThisPerson() {
        Player p = player(Set.of("Pedicure"));
        assertThat(GameRules.isQuestAddOn(line(MON, "Hair Spa", "Healthy Hair Spa", "500", 2), p)).isTrue();
        assertThat(GameRules.isQuestAddOn(line(MON, "Hair Spa", "Healthy Hair Spa", "500", 1), p)).as("only service").isFalse();
        assertThat(GameRules.isQuestAddOn(line(MON, "Hair Spa", "Healthy Hair Spa", "0", 2), p)).as("free or package").isFalse();
        assertThat(GameRules.isQuestAddOn(line(MON, "Spa Pedicure", "Pedicure", "500", 2), p)).as("usual work").isFalse();
        assertThat(GameRules.isQuestAddOn(line(MON, "Clean Shave", "Shave & Beard Grooming", "150", 2), p)).as("not an add-on").isFalse();
        assertThat(GameRules.isQuestAddOn(line(MON.minusDays(1), "Hair Spa", "Healthy Hair Spa", "500", 2), p)).as("before joining").isFalse();
    }

    @Test
    void pointsAddUpForOneDay() {
        bill(MON, "Haircut", "Hair Cut & Styling", "Hair Spa", "Healthy Hair Spa");
        bill(MON, "Haircut", "Hair Cut & Styling", "Clean Shave", "Shave & Beard Grooming");
        Progress p = progress(player(Set.of()), MON);
        // 2 customers x10, 2 multi x15, own numbers 2x5, quests: multi and add-on x30
        assertThat(p.points()).isEqualTo(20 + 30 + 10 + 60);
        assertThat(p.on(MON).sales()).isEqualByComparingTo("1000");
    }

    @Test
    void streakSkipsDaysOffAndTodayDoesNotBreakIt() {
        addOnDay(MON); addOnDay(MON.plusDays(1));
        addOnDay(MON.plusDays(4)); // two days off in between
        plainDay(MON.plusDays(5));
        assertThat(progress(player(Set.of()), MON.plusDays(5)).streak()).as("today still open").isEqualTo(3);
        Progress next = progress(player(Set.of()), MON.plusDays(6));
        assertThat(next.streak()).as("day finished without a quest").isZero();
        assertThat(next.bestStreak()).isEqualTo(3);
    }

    @Test
    void levelNeedsLessonsButNeverMoreThanTheOwnerApproved() {
        for (int i = 0; i < 12; i++) addOnDay(MON.plusDays(i));
        var lesson = new GameLessons.Lesson("x", "nothing", Map.of());
        LocalDate end = MON.plusDays(20);
        assertThat(GameRules.progress(player(Set.of()), lines, List.of(), end).level()).isEqualTo(2);
        Progress blocked = GameRules.progress(player(Set.of()), lines, List.of(lesson), end);
        assertThat(blocked.level()).isEqualTo(1);
        assertThat(blocked.lessonsNeeded()).isEqualTo(1);
    }

    @Test
    void weeklyGiftAndSalonTreatArePaidOnceAndMoneyStopsAtTheLimit() {
        for (int i = 0; i < 9; i++) bill(MON.plusDays(i % 6), "Haircut", "Cut", "Hair Spa", "Spa");
        rates.set(0, new Rate(MON, bd("20"), 7, bd("100"), 8, bd("1000")));
        assertThat(total("5000")).isEqualByComparingTo("1280"); // 9x20 + 100 + 1000
        assertThat(total("300")).as("treat doesn't fit, small rewards still do").isEqualByComparingTo("280");
        assertThat(total("50")).isEqualByComparingTo("40");
    }

    @Test
    void newAmountsDoNotChangeRewardsAlreadyEarned() {
        bill(MON, "Haircut", "Cut", "Hair Spa", "Spa");
        bill(MON.plusDays(2), "Haircut", "Cut", "Hair Spa", "Spa");
        rates.add(rate(MON.plusDays(1), "50"));
        assertThat(total("5000")).isEqualByComparingTo("70");
    }

    @Test
    void nothingIsEarnedAfterTheGameEnds() {
        bill(MON, "Haircut", "Cut", "Hair Spa", "Spa");
        bill(MON.plusDays(2), "Haircut", "Cut", "Hair Spa", "Spa");
        var earned = GameRules.rewards(new Season(MON, MON.plusDays(1), bd("5000")), rates, List.of(player(Set.of())), lines);
        assertThat(earned).hasSize(1);
    }

    private BigDecimal total(String limit) {
        return GameRules.rewards(new Season(MON, null, bd(limit)), rates, List.of(player(Set.of())), lines).stream()
                .filter(Earned::withinLimit).map(Earned::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private Progress progress(Player p, LocalDate today) {
        return GameRules.progress(p, lines, List.of(), today);
    }

    private Player player(Set<String> usual) {
        return new Player(rehan, List.of(new Period(MON, null)), usual, Map.of());
    }

    private void addOnDay(LocalDate d) { bill(d, "Haircut", "Cut", "Hair Spa", "Spa"); }

    private void plainDay(LocalDate d) { lines.add(line(d, "Haircut", "Cut", "200", 1)); }

    private void bill(LocalDate d, String s1, String c1, String s2, String c2) {
        UUID id = UUID.randomUUID();
        var at = d.atTime(12, 0).atZone(GameDataReader.ZONE).toInstant().plusSeconds(lines.size());
        lines.add(new Line(id, at, d, rehan, s1, c1, 1, bd("250"), 2, true, null));
        lines.add(new Line(id, at, d, rehan, s2, c2, 1, bd("250"), 2, true, null));
    }

    private Line line(LocalDate d, String service, String category, String paid, int units) {
        return new Line(UUID.randomUUID(), d.atTime(12, 0).atZone(GameDataReader.ZONE).toInstant(), d, rehan, service, category, 1, bd(paid), units, true, null);
    }

    private static Rate rate(LocalDate from, String spot) { return new Rate(from, bd(spot), 99, bd("100"), 99, bd("1000")); }

    private static BigDecimal bd(String s) { return new BigDecimal(s); }
}
