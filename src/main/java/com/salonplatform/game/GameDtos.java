package com.salonplatform.game;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class GameDtos {

    private GameDtos() {}

    public record Rates(@NotNull @DecimalMin("0") @DecimalMax("1000") BigDecimal spotAmount,
                        @Min(1) @Max(200) int weeklyGoal,
                        @NotNull @DecimalMin("0") @DecimalMax("10000") BigDecimal giftAmount,
                        @Min(1) @Max(1000) int salonGoal,
                        @NotNull @DecimalMin("0") @DecimalMax("50000") BigDecimal treatAmount) {}

    public record SettingsRequest(boolean enabled, @NotNull @DecimalMin("0") @DecimalMax("500000") BigDecimal monthlyLimit,
                                  @NotNull @Valid Rates rates) {}

    public record Quest(String key, int done, int goal) {}

    public record LessonCard(String key, String title, boolean passed) {}

    public record RewardItem(UUID id, GameRewardKind kind, BigDecimal amount, Instant givenAt, boolean confirmed) {}

    /** What an employee sees. {@code enabled} false means this branch isn't playing and nothing is shown. */
    public record StaffGame(boolean enabled, boolean joined, Rates rates, int points, int level, Integer nextLevelPoints,
                            int lessonsNeeded, int streak, int bestStreak, LocalDate bestDay, BigDecimal bestDaySales,
                            List<Quest> quests, String suggestService, String suggestCategory, BigDecimal suggestPrice,
                            int weekAddOns, int salonWeekAddOns, BigDecimal earnedThisWeek, BigDecimal toCollect,
                            boolean limitReached, List<RewardItem> rewards, List<LessonCard> lessons) {
        static StaffGame off() {
            return new StaffGame(false, false, null, 0, 0, null, 0, 0, 0, null, null, List.of(), null, null, null,
                    0, 0, null, null, false, List.of(), List.of());
        }
    }

    public record QuizQuestion(String q, List<String> options) {}

    public record LessonView(String key, String title, String what, String who, String how, String careful, String say,
                             List<QuizQuestion> quiz, boolean passed) {}

    public record QuizRequest(@NotNull List<Integer> answers) {}

    public record QuizResult(boolean passed, List<Integer> wrong) {}

    public record LessonReview(String key, Map<String, GameLessons.Content> content, boolean approved) {}

    public record PlayerRow(UUID staffId, String name, boolean hasLogin, boolean playing, int points, int level, int streak,
                            int customers, int multiCustomers, int addOnsThisWeek, int lessonsPassed) {}

    public record Due(UUID staffId, String name, GameRewardKind kind, BigDecimal amount) {}

    public record Given(UUID id, String name, GameRewardKind kind, BigDecimal amount, Instant givenAt, boolean confirmed) {}

    /** What a manager or owner sees for one branch. */
    public record Board(UUID branchId, String branchName, boolean enabled, LocalDate seasonStart, LocalDate endedOn,
                        BigDecimal monthlyLimit, BigDecimal earnedThisMonth, boolean limitReached, Rates rates,
                        LocalDate ratesFrom, int salonWeekAddOns, int approvedLessons, List<PlayerRow> players,
                        List<Due> due, List<Given> given) {}

    /** The amount on screen is sent back, so a balance that changed meanwhile is never paid blindly. */
    public record PayoutRequest(UUID staffId, @NotNull GameRewardKind kind, @NotNull BigDecimal amount) {}
}
