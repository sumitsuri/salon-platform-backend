package com.salonplatform.game;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The staff game's rules, worked out from paid bills each time and never stored, so an edited or cancelled bill corrects
 * points and rewards by itself. No database access here.
 */
public final class GameRules {

    static final int SERVED = 10, MULTI = 15, QUEST = 30, OWN_NUMBER = 5, FIVE_STAR = 40, LESSON = 50, FIRST_SALE = 100;
    static final int MULTI_GOAL = 2, ADDON_GOAL = 1, NUMBER_GOAL = 4;
    /** Stops a tiny line being added just for the reward. */
    static final BigDecimal MIN_ADDON_PAID = new BigDecimal("100");

    private static final int[] LEVEL_POINTS = {0, 500, 1500, 3500, 7000, 12000};
    private static final int[] LEVEL_LESSONS = {0, 1, 3, 6, 10, 10};

    private static final Pattern ADDON = Pattern.compile(
            "hair spa|tan\\b|massage|clean ?up|facial|pedicure|manicure|clear dose|scalp", Pattern.CASE_INSENSITIVE);

    private GameRules() {}

    /** One service on a paid bill. {@code paid} is what the customer paid for it after discounts. */
    public record Line(UUID bookingId, Instant at, LocalDate day, UUID staffId, String service, String category,
                       int quantity, BigDecimal paid, int billUnits, boolean ownNumber, Integer staffRating) {}

    public record Period(LocalDate from, LocalDate to) {
        boolean covers(LocalDate d) {
            return !d.isBefore(from) && (to == null || !d.isAfter(to));
        }
    }

    public record Player(UUID staffId, List<Period> periods, Set<String> usual, Map<String, LocalDate> lessons) {
        boolean playing(LocalDate d) {
            return periods.stream().anyMatch(p -> p.covers(d));
        }
    }

    public record Rate(LocalDate from, BigDecimal spot, int weeklyGoal, BigDecimal gift, int salonGoal, BigDecimal treat) {}

    public record Season(LocalDate start, LocalDate end, BigDecimal monthlyLimit) {
        boolean covers(LocalDate d) {
            return !d.isBefore(start) && (end == null || !d.isAfter(end));
        }
    }

    /** One reward earned. {@code withinLimit} is false once the month's limit is used up, and then it isn't owed. */
    public record Earned(UUID staffId, GameRewardKind kind, LocalDate day, BigDecimal amount, boolean withinLimit) {}

    public record Day(int customers, int multi, int addOns, int ownNumbers, BigDecimal sales) {
        static final Day NONE = new Day(0, 0, 0, 0, BigDecimal.ZERO);

        int quests() {
            return (multi >= MULTI_GOAL ? 1 : 0) + (addOns >= ADDON_GOAL ? 1 : 0) + (ownNumbers >= NUMBER_GOAL ? 1 : 0);
        }
    }

    public record Progress(int points, int level, Integer nextLevelPoints, int lessonsNeeded, int streak, int bestStreak,
                           LocalDate bestDay, BigDecimal bestDaySales, SortedMap<LocalDate, Day> days) {
        Day on(LocalDate d) {
            return days.getOrDefault(d, Day.NONE);
        }
    }

    public static boolean isAddOnService(String category, String service) {
        return ADDON.matcher(category == null ? "" : category).find() || ADDON.matcher(service == null ? "" : service).find();
    }

    /** An add-on came with another service, was paid for, and isn't something this person already sells all the time. */
    public static boolean isQuestAddOn(Line l, Player p) {
        return p.playing(l.day()) && l.billUnits() >= 2 && l.paid().compareTo(MIN_ADDON_PAID) >= 0
                && isAddOnService(l.category(), l.service()) && !p.usual().contains(l.category());
    }

    public static Progress progress(Player player, List<Line> lines, List<GameLessons.Lesson> approvedLessons, LocalDate today) {
        Map<LocalDate, Map<UUID, List<Line>>> byDay = lines.stream()
                .filter(l -> player.staffId().equals(l.staffId()) && player.playing(l.day()))
                .collect(Collectors.groupingBy(Line::day, TreeMap::new, Collectors.groupingBy(Line::bookingId)));
        int points = 0;
        SortedMap<LocalDate, Day> days = new TreeMap<>();
        for (var e : byDay.entrySet()) {
            int multi = 0, addOns = 0, own = 0, stars = 0;
            BigDecimal sales = BigDecimal.ZERO;
            for (List<Line> bill : e.getValue().values()) {
                if (bill.stream().mapToInt(Line::quantity).sum() >= 2) multi++;
                addOns += (int) bill.stream().filter(l -> isQuestAddOn(l, player)).count();
                if (bill.get(0).ownNumber()) own++;
                if (Integer.valueOf(5).equals(bill.get(0).staffRating())) stars++;
                for (Line l : bill) sales = sales.add(l.paid());
            }
            Day day = new Day(e.getValue().size(), multi, addOns, own, sales);
            days.put(e.getKey(), day);
            points += day.customers() * SERVED + multi * MULTI + own * OWN_NUMBER + stars * FIVE_STAR + day.quests() * QUEST;
        }
        points += player.lessons().size() * LESSON;
        for (GameLessons.Lesson lesson : approvedLessons) {
            LocalDate passed = player.lessons().get(lesson.key());
            if (passed != null && lines.stream().anyMatch(l -> player.staffId().equals(l.staffId()) && player.playing(l.day())
                    && !l.day().isBefore(passed) && l.paid().compareTo(MIN_ADDON_PAID) >= 0 && lesson.matches(l.service(), l.category()))) {
                points += FIRST_SALE;
            }
        }

        // Days without a bill (weekly off, leave) are skipped, and today can't break a streak before it is over.
        int run = 0, best = 0;
        for (var e : days.entrySet()) {
            if (e.getValue().quests() > 0) best = Math.max(best, ++run);
            else if (!e.getKey().equals(today)) run = 0;
        }

        int level = 1;
        while (level < LEVEL_POINTS.length && points >= LEVEL_POINTS[level]
                && player.lessons().size() >= lessonsFor(level, approvedLessons.size())) {
            level++;
        }
        boolean top = level == LEVEL_POINTS.length;
        int lessonsNeeded = top ? 0 : Math.max(0, lessonsFor(level, approvedLessons.size()) - player.lessons().size());
        var bestDay = days.entrySet().stream().max(Comparator.comparing((Map.Entry<LocalDate, Day> e) -> e.getValue().sales()));
        return new Progress(points, level, top ? null : LEVEL_POINTS[level], lessonsNeeded, run, best,
                bestDay.map(Map.Entry::getKey).orElse(null), bestDay.map(e -> e.getValue().sales()).orElse(BigDecimal.ZERO), days);
    }

    /** Never ask for more lessons than the owner has approved. */
    private static int lessonsFor(int levelIndex, int approved) {
        return Math.min(LEVEL_LESSONS[levelIndex], approved);
    }

    /** Every reward earned in the season, oldest first, stopping at each month's limit. */
    public static List<Earned> rewards(Season season, List<Rate> rates, Collection<Player> players, List<Line> lines) {
        Map<UUID, Player> byId = players.stream().collect(Collectors.toMap(Player::staffId, p -> p));
        List<Line> addOns = lines.stream()
                .filter(l -> season.covers(l.day()) && byId.containsKey(l.staffId()) && isQuestAddOn(l, byId.get(l.staffId())))
                .sorted(Comparator.comparing(Line::at).thenComparing(l -> l.bookingId().toString()).thenComparing(Line::service))
                .toList();
        Map<String, Integer> weekCount = new HashMap<>();
        Map<YearMonth, BigDecimal> used = new HashMap<>();
        List<Earned> out = new ArrayList<>();
        for (Line l : addOns) {
            LocalDate week = weekStart(l.day());
            Rate now = rateOn(rates, l.day());
            Rate forWeek = rateOn(rates, week);
            credit(out, used, season, l.staffId(), GameRewardKind.SPOT, l.day(), now.spot());
            if (weekCount.merge(week + "|" + l.staffId(), 1, Integer::sum) == forWeek.weeklyGoal()) {
                credit(out, used, season, l.staffId(), GameRewardKind.GIFT, l.day(), forWeek.gift());
            }
            if (weekCount.merge(week + "|salon", 1, Integer::sum) == forWeek.salonGoal()) {
                credit(out, used, season, null, GameRewardKind.TREAT, l.day(), forWeek.treat());
            }
        }
        return out;
    }

    private static void credit(List<Earned> out, Map<YearMonth, BigDecimal> used, Season season, UUID staffId,
                               GameRewardKind kind, LocalDate day, BigDecimal amount) {
        if (amount.signum() <= 0) return;
        BigDecimal total = used.getOrDefault(YearMonth.from(day), BigDecimal.ZERO).add(amount);
        boolean fits = total.compareTo(season.monthlyLimit()) <= 0;
        if (fits) used.put(YearMonth.from(day), total);
        out.add(new Earned(staffId, kind, day, amount, fits));
    }

    static Rate rateOn(List<Rate> rates, LocalDate day) {
        Rate found = rates.get(0);
        for (Rate r : rates) if (!r.from().isAfter(day)) found = r;
        return found;
    }

    static LocalDate weekStart(LocalDate d) {
        return d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }
}
