package com.salonplatform.game;

import com.salonplatform.domain.entity.Branch;
import com.salonplatform.domain.entity.BranchExpenditure;
import com.salonplatform.domain.entity.Staff;
import com.salonplatform.domain.enums.ExpenditureCategory;
import com.salonplatform.domain.repository.BranchExpenditureRepository;
import com.salonplatform.domain.repository.BranchRepository;
import com.salonplatform.domain.repository.StaffRepository;
import com.salonplatform.exception.BadRequestException;
import com.salonplatform.exception.ForbiddenException;
import com.salonplatform.exception.ResourceNotFoundException;
import com.salonplatform.game.GameDtos.*;
import com.salonplatform.security.SecurityUtils;
import com.salonplatform.service.StaffSalesBoostCatalog;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@RequiredArgsConstructor
public class GameService {

    static final Rates DEFAULT_RATES =
            new Rates(new BigDecimal("20"), 7, new BigDecimal("100"), 40, new BigDecimal("1000"));
    static final BigDecimal DEFAULT_LIMIT = new BigDecimal("3000");
    private static final ZoneId ZONE = GameDataReader.ZONE;

    private final GameBranchRepository branches;
    private final GameRateRepository rates;
    private final GameMembershipRepository memberships;
    private final GameLessonPassRepository passes;
    private final GameLessonApprovalRepository approvals;
    private final GamePayoutRepository payouts;
    private final GameLessons lessons;
    private final GameDataReader reader;
    private final StaffRepository staffRepository;
    private final BranchRepository branchRepository;
    private final BranchExpenditureRepository expenditures;

    /** Everything about one branch's game, worked out once per request. */
    private record State(GameBranch game, List<GameRules.Rate> rates, Map<UUID, GameRules.Player> players,
                         List<GameRules.Line> lines, List<GameRules.Earned> earned, List<GamePayout> payouts,
                         List<GameLessons.Lesson> approved, LocalDate today) {

        GameRules.Progress progress(UUID staffId) {
            return GameRules.progress(players.get(staffId), lines, approved, today);
        }

        BigDecimal balance(UUID staffId, GameRewardKind kind) {
            return sum(earned.stream().filter(e -> e.withinLimit() && e.kind() == kind && Objects.equals(e.staffId(), staffId))
                    .map(GameRules.Earned::amount))
                    .subtract(sum(payouts.stream().filter(p -> p.getKind() == kind && Objects.equals(p.getStaffId(), staffId))
                            .map(GamePayout::getAmount)));
        }

        BigDecimal earnedThisMonth() {
            return sum(earned.stream().filter(e -> e.withinLimit() && YearMonth.from(e.day()).equals(YearMonth.from(today)))
                    .map(GameRules.Earned::amount));
        }

        boolean limitReached() {
            return earned.stream().anyMatch(e -> !e.withinLimit() && YearMonth.from(e.day()).equals(YearMonth.from(today)));
        }

        /** Add-ons since Monday, for one person or (null) the whole salon. */
        int weekAddOns(UUID staffId) {
            LocalDate week = GameRules.weekStart(today);
            return (int) lines.stream().filter(l -> !l.day().isBefore(week) && seasonCovers(l.day())
                    && (staffId == null || staffId.equals(l.staffId())) && players.containsKey(l.staffId())
                    && GameRules.isQuestAddOn(l, players.get(l.staffId()))).count();
        }

        private boolean seasonCovers(LocalDate d) {
            return !d.isBefore(game.getSeasonStart()) && (game.getEndedOn() == null || !d.isAfter(game.getEndedOn()));
        }

        private static BigDecimal sum(Stream<BigDecimal> amounts) {
            return amounts.reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    // ---- Employee ----

    @Transactional(readOnly = true)
    public StaffGame staffGame(String lang) {
        Staff staff = currentStaff();
        GameBranch game = branches.findByBranchId(staff.getBranchId()).orElse(null);
        if (!running(game)) return StaffGame.off();
        State s = load(game);
        Rates current = toRates(GameRules.rateOn(s.rates(), s.today()));
        GameRules.Player me = s.players().get(staff.getId());
        if (me == null || !me.playing(s.today())) {
            return new StaffGame(true, false, current, 0, 1, null, 0, 0, 0, null, null, List.of(), null, null, null,
                    0, 0, null, null, false, List.of(), List.of());
        }
        GameRules.Progress p = s.progress(staff.getId());
        GameRules.Day day = p.on(s.today());
        GameDataReader.MenuItem suggestion = suggest(staff, me, s.today());
        BigDecimal week = s.earned().stream()
                .filter(e -> e.withinLimit() && staff.getId().equals(e.staffId()) && !e.day().isBefore(GameRules.weekStart(s.today())))
                .map(GameRules.Earned::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal toCollect = s.balance(staff.getId(), GameRewardKind.SPOT).max(BigDecimal.ZERO)
                .add(s.balance(staff.getId(), GameRewardKind.GIFT).max(BigDecimal.ZERO));
        return new StaffGame(true, true, current, p.points(), p.level(), p.nextLevelPoints(), p.lessonsNeeded(),
                p.streak(), p.bestStreak(), p.bestDay(), p.bestDaySales(),
                List.of(new Quest("MULTI", day.multi(), GameRules.MULTI_GOAL),
                        new Quest("ADDON", day.addOns(), GameRules.ADDON_GOAL),
                        new Quest("NUMBER", day.ownNumbers(), GameRules.NUMBER_GOAL)),
                suggestion == null ? null : suggestion.service(), suggestion == null ? null : suggestion.category(),
                suggestion == null ? null : suggestion.price(),
                s.weekAddOns(staff.getId()), s.weekAddOns(null), week, toCollect, s.limitReached(),
                s.payouts().stream().filter(x -> staff.getId().equals(x.getStaffId())).limit(10)
                        .map(x -> new RewardItem(x.getId(), x.getKind(), x.getAmount(), x.getGivenAt(), x.getConfirmedAt() != null)).toList(),
                unlocked(s, me).stream().map(l -> new LessonCard(l.key(), l.in(lang).title(), me.lessons().containsKey(l.key()))).toList());
    }

    @Transactional
    public void join() {
        Staff staff = currentStaff();
        // Locking the branch row stops a double tap from joining twice.
        GameBranch game = branches.lockByBranchId(staff.getBranchId()).orElse(null);
        if (!running(game)) throw new BadRequestException("error.game.notRunning");
        LocalDate today = LocalDate.now(ZONE);
        List<GameMembership> mine = memberships.findByStaffIdOrderByJoinedOn(staff.getId()).stream()
                .filter(m -> m.getBranchId().equals(staff.getBranchId())).toList();
        if (mine.stream().anyMatch(m -> m.getLeftOn() == null)) return;
        GameMembership leftToday = mine.stream().filter(m -> today.equals(m.getLeftOn())).findFirst().orElse(null);
        if (leftToday != null) {
            leftToday.setLeftOn(null);
            return;
        }
        // Keep the first snapshot, so leaving and rejoining can't change what counts as usual work.
        String usual = mine.isEmpty()
                ? String.join("\n", reader.usualCategories(staff.getTenantId(), staff.getId(), today))
                : mine.get(0).getUsualCategories();
        memberships.save(GameMembership.builder().tenantId(staff.getTenantId()).branchId(staff.getBranchId())
                .staffId(staff.getId()).joinedOn(today).usualCategories(usual).build());
    }

    @Transactional
    public void leave() {
        Staff staff = currentStaff();
        memberships.findByStaffIdOrderByJoinedOn(staff.getId()).stream().filter(m -> m.getLeftOn() == null)
                .forEach(m -> m.setLeftOn(LocalDate.now(ZONE)));
    }

    @Transactional(readOnly = true)
    public LessonView lesson(String key, String lang) {
        Staff staff = currentStaff();
        GameLessons.Lesson lesson = requireUnlocked(staff, key);
        GameLessons.Content c = lesson.in(lang);
        return new LessonView(key, c.title(), c.what(), c.who(), c.how(), c.careful(), c.say(),
                c.quiz().stream().map(q -> new QuizQuestion(q.q(), q.options())).toList(),
                passes.existsByStaffIdAndLessonKey(staff.getId(), key));
    }

    @Transactional
    public QuizResult answerQuiz(String key, List<Integer> answers) {
        Staff staff = currentStaff();
        List<GameLessons.Question> quiz = requireUnlocked(staff, key).in("en").quiz();
        List<Integer> wrong = new ArrayList<>();
        for (int i = 0; i < quiz.size(); i++) {
            if (i >= answers.size() || !Integer.valueOf(quiz.get(i).answer()).equals(answers.get(i))) wrong.add(i);
        }
        if (wrong.isEmpty() && !passes.existsByStaffIdAndLessonKey(staff.getId(), key)) {
            passes.save(GameLessonPass.builder().tenantId(staff.getTenantId()).staffId(staff.getId())
                    .lessonKey(key).passedOn(LocalDate.now(ZONE)).build());
        }
        return new QuizResult(wrong.isEmpty(), wrong);
    }

    @Transactional
    public void confirmReceived(UUID payoutId) {
        Staff staff = currentStaff();
        GamePayout payout = payouts.findById(payoutId).filter(p -> staff.getId().equals(p.getStaffId()))
                .orElseThrow(() -> new ResourceNotFoundException("Reward not found"));
        if (payout.getConfirmedAt() == null) payout.setConfirmedAt(Instant.now());
    }

    // ---- Manager and owner ----

    @Transactional(readOnly = true)
    public Board board(UUID branchId) {
        Branch branch = requireBranch(branchId);
        GameBranch game = branches.findByBranchId(branchId).orElse(null);
        int approvedCount = approvedLessons(branch.getTenantId()).size();
        if (game == null) {
            return new Board(branchId, branch.getName(), false, null, null, DEFAULT_LIMIT, BigDecimal.ZERO, false,
                    DEFAULT_RATES, null, 0, approvedCount, List.of(), List.of(), List.of());
        }
        State s = load(game);
        List<Staff> team = staffRepository.findByTenantIdAndBranchId(branch.getTenantId(), branchId);
        Map<UUID, String> names = team.stream().collect(Collectors.toMap(Staff::getId, Staff::getName));
        List<PlayerRow> rows = team.stream().filter(st -> st.isActive() || s.players().containsKey(st.getId()))
                .map(st -> playerRow(s, st)).sorted(Comparator.comparing(PlayerRow::name)).toList();

        List<Due> due = new ArrayList<>();
        for (UUID staffId : s.players().keySet()) {
            for (GameRewardKind kind : List.of(GameRewardKind.SPOT, GameRewardKind.GIFT)) {
                BigDecimal owed = s.balance(staffId, kind);
                if (owed.signum() > 0) due.add(new Due(staffId, names.getOrDefault(staffId, ""), kind, owed));
            }
        }
        due.sort(Comparator.comparing(Due::name).thenComparing(Due::kind));
        BigDecimal treat = s.balance(null, GameRewardKind.TREAT);
        if (treat.signum() > 0) due.add(new Due(null, null, GameRewardKind.TREAT, treat));

        GameRules.Rate latest = s.rates().get(s.rates().size() - 1);
        return new Board(branchId, branch.getName(), game.isEnabled(), game.getSeasonStart(), game.getEndedOn(),
                game.getMonthlyLimit(), s.earnedThisMonth(), s.limitReached(), toRates(latest), latest.from(),
                s.weekAddOns(null), approvedCount, rows, due,
                s.payouts().stream().limit(20).map(p -> new Given(p.getId(), p.getStaffId() == null ? null : names.getOrDefault(p.getStaffId(), ""),
                        p.getKind(), p.getAmount(), p.getGivenAt(), p.getConfirmedAt() != null)).toList());
    }

    @Transactional
    public void give(UUID branchId, PayoutRequest request) {
        Branch branch = requireBranch(branchId);
        GameBranch game = branches.lockByBranchId(branchId)
                .orElseThrow(() -> new BadRequestException("error.game.notRunning"));
        State s = load(game);
        if ((request.staffId() == null) != (request.kind() == GameRewardKind.TREAT)) {
            throw new BadRequestException("error.game.rewardChanged");
        }
        BigDecimal owed = s.balance(request.staffId(), request.kind());
        if (owed.signum() <= 0 || owed.compareTo(request.amount()) != 0) {
            throw new BadRequestException("error.game.rewardChanged");
        }
        String who = request.staffId() == null ? "whole salon"
                : staffRepository.findById(request.staffId()).map(Staff::getName).orElse("staff");
        BranchExpenditure expense = expenditures.save(BranchExpenditure.builder()
                .tenantId(branch.getTenantId()).branchId(branchId).category(ExpenditureCategory.MISCELLANEOUS)
                .expenseMonth(s.today().withDayOfMonth(1)).amount(owed)
                .description("Staff game reward: " + who + " (" + request.kind().name().toLowerCase(Locale.ROOT) + ")")
                .managerRecorded(true).build());
        payouts.save(GamePayout.builder().tenantId(branch.getTenantId()).branchId(branchId).staffId(request.staffId())
                .kind(request.kind()).seasonStart(game.getSeasonStart()).amount(owed)
                .givenByUserId(SecurityUtils.currentUserId()).expenditureId(expense.getId()).build());
    }

    @Transactional
    public void saveSettings(UUID branchId, SettingsRequest request) {
        SecurityUtils.assertBrandAdminOrAbove();
        Branch branch = requireBranch(branchId);
        LocalDate today = LocalDate.now(ZONE);
        GameBranch game = branches.lockByBranchId(branchId).orElse(null);
        if (game == null) {
            if (!request.enabled()) return;
            game = branches.save(GameBranch.builder().tenantId(branch.getTenantId()).branchId(branchId).enabled(true)
                    .seasonStart(today).monthlyLimit(request.monthlyLimit()).build());
            saveRates(game, request.rates(), today);
            return;
        }
        if (game.isEnabled() && !request.enabled()) {
            game.setEnabled(false);
            game.setEndedOn(today);
        } else if (!game.isEnabled() && request.enabled()) {
            // A new season clears balances, so everything already earned has to be handed over first.
            State s = load(game);
            boolean unpaid = s.balance(null, GameRewardKind.TREAT).signum() > 0 || s.players().keySet().stream().anyMatch(id ->
                    s.balance(id, GameRewardKind.SPOT).signum() > 0 || s.balance(id, GameRewardKind.GIFT).signum() > 0);
            if (unpaid) throw new BadRequestException("error.game.unpaidRewards");
            game.setEnabled(true);
            game.setSeasonStart(today.isAfter(game.getEndedOn()) ? today : game.getEndedOn().plusDays(1));
            game.setEndedOn(null);
        }
        game.setMonthlyLimit(request.monthlyLimit());
        List<GameRate> existing = rates.findByBranchIdOrderByEffectiveFrom(branchId);
        if (!sameRates(toRates(toRate(existing.get(existing.size() - 1))), request.rates())) {
            saveRates(game, request.rates(), today.plusDays(1));
        }
    }

    @Transactional(readOnly = true)
    public List<LessonReview> lessonsForReview() {
        SecurityUtils.assertBrandAdminOrAbove();
        Set<String> approved = approvals.findByTenantId(SecurityUtils.requireTenantId()).stream()
                .map(GameLessonApproval::getLessonKey).collect(Collectors.toSet());
        return lessons.all().stream().map(l -> new LessonReview(l.key(), l.content(), approved.contains(l.key()))).toList();
    }

    @Transactional
    public void approveLesson(String key, boolean approve) {
        SecurityUtils.assertBrandAdminOrAbove();
        UUID tenantId = SecurityUtils.requireTenantId();
        if (lessons.find(key).isEmpty()) throw new ResourceNotFoundException("Lesson not found");
        Optional<GameLessonApproval> existing = approvals.findByTenantIdAndLessonKey(tenantId, key);
        if (!approve) existing.ifPresent(approvals::delete);
        else if (existing.isEmpty()) approvals.save(GameLessonApproval.builder().tenantId(tenantId).lessonKey(key)
                .approvedByUserId(SecurityUtils.currentUserId()).build());
    }

    // ---- Shared ----

    private State load(GameBranch game) {
        LocalDate today = LocalDate.now(ZONE);
        Map<UUID, List<GameMembership>> byStaff = memberships.findByBranchIdOrderByJoinedOn(game.getBranchId()).stream()
                .collect(Collectors.groupingBy(GameMembership::getStaffId));
        Map<UUID, Map<String, LocalDate>> passed = byStaff.isEmpty() ? Map.of() : passes.findByStaffIdIn(byStaff.keySet()).stream()
                .collect(Collectors.groupingBy(GameLessonPass::getStaffId,
                        Collectors.toMap(GameLessonPass::getLessonKey, GameLessonPass::getPassedOn)));
        Map<UUID, GameRules.Player> players = new HashMap<>();
        byStaff.forEach((id, list) -> players.put(id, new GameRules.Player(id,
                list.stream().map(m -> new GameRules.Period(m.getJoinedOn(), m.getLeftOn())).toList(),
                usual(list.get(0)), passed.getOrDefault(id, Map.of()))));
        List<GameRules.Line> lines = byStaff.isEmpty() ? List.of() : reader.lines(game.getTenantId(), game.getBranchId(),
                byStaff.values().stream().map(l -> l.get(0).getJoinedOn()).min(Comparator.naturalOrder()).orElse(today));
        List<GameRules.Rate> rateList = rates.findByBranchIdOrderByEffectiveFrom(game.getBranchId()).stream().map(GameService::toRate).toList();
        List<GameRules.Earned> earned = GameRules.rewards(
                new GameRules.Season(game.getSeasonStart(), game.getEndedOn(), game.getMonthlyLimit()), rateList, players.values(), lines);
        return new State(game, rateList, players, lines, earned,
                payouts.findByBranchIdAndSeasonStartOrderByGivenAtDesc(game.getBranchId(), game.getSeasonStart()),
                approvedLessons(game.getTenantId()), today);
    }

    private PlayerRow playerRow(State s, Staff staff) {
        GameRules.Player player = s.players().get(staff.getId());
        if (player == null) {
            return new PlayerRow(staff.getId(), staff.getName(), staff.getUserId() != null, false, 0, 1, 0, 0, 0, 0, 0);
        }
        GameRules.Progress p = s.progress(staff.getId());
        return new PlayerRow(staff.getId(), staff.getName(), staff.getUserId() != null, player.playing(s.today()),
                p.points(), p.level(), p.streak(), p.days().values().stream().mapToInt(GameRules.Day::customers).sum(),
                p.days().values().stream().mapToInt(GameRules.Day::multi).sum(), s.weekAddOns(staff.getId()), player.lessons().size());
    }

    /** A different affordable add-on each day, from this branch's own menu and this person's line of work. */
    private GameDataReader.MenuItem suggest(Staff staff, GameRules.Player me, LocalDate today) {
        boolean hair = StaffSalesBoostCatalog.trackForDesignation(staff.getDesignation()) == StaffSalesBoostCatalog.Track.HAIR
                || me.usual().stream().anyMatch(c -> c.toLowerCase(Locale.ROOT).matches(".*(hair cut|haircut|shave).*"));
        List<GameDataReader.MenuItem> menu = reader.addOnMenu(staff.getTenantId(), staff.getBranchId()).stream()
                .filter(m -> !me.usual().contains(m.category()))
                .filter(m -> !hair || (m.service() + " " + m.category()).toLowerCase(Locale.ROOT).matches(".*(hair spa|clear dose|scalp|massage|tan\\b).*"))
                // The suggested line talks about a tanned face, and body areas are awkward to offer out of the blue.
                .filter(m -> !m.service().toLowerCase(Locale.ROOT).matches(".*\\btan\\b.*") || m.service().toLowerCase(Locale.ROOT).contains("face"))
                .toList();
        if (menu.isEmpty()) return null;
        // One per category first, so the suggestion varies instead of cycling through lengths of the same spa.
        List<GameDataReader.MenuItem> cheapest = new ArrayList<>(menu.stream()
                .collect(Collectors.toMap(GameDataReader.MenuItem::category, m -> m, (a, b) -> a, LinkedHashMap::new)).values());
        return cheapest.get((int) (today.toEpochDay() % cheapest.size()));
    }

    /** One new lesson a week, in order, counted from the day the person first joined. */
    private List<GameLessons.Lesson> unlocked(State s, GameRules.Player me) {
        return unlocked(s.approved(), me.periods().get(0).from(), s.today());
    }

    private static List<GameLessons.Lesson> unlocked(List<GameLessons.Lesson> approved, LocalDate joined, LocalDate today) {
        return approved.stream().limit(1 + Math.max(0, ChronoUnit.WEEKS.between(joined, today))).toList();
    }

    private GameLessons.Lesson requireUnlocked(Staff staff, String key) {
        GameBranch game = branches.findByBranchId(staff.getBranchId()).orElse(null);
        List<GameMembership> mine = memberships.findByStaffIdOrderByJoinedOn(staff.getId()).stream()
                .filter(m -> m.getBranchId().equals(staff.getBranchId())).toList();
        if (!running(game) || mine.stream().noneMatch(m -> m.getLeftOn() == null)) {
            throw new BadRequestException("error.game.notRunning");
        }
        return unlocked(approvedLessons(staff.getTenantId()), mine.get(0).getJoinedOn(), LocalDate.now(ZONE)).stream()
                .filter(l -> l.key().equals(key)).findFirst().orElseThrow(() -> new ResourceNotFoundException("Lesson not found"));
    }

    private List<GameLessons.Lesson> approvedLessons(UUID tenantId) {
        Set<String> keys = approvals.findByTenantId(tenantId).stream().map(GameLessonApproval::getLessonKey).collect(Collectors.toSet());
        return lessons.all().stream().filter(l -> keys.contains(l.key())).toList();
    }

    private static boolean running(GameBranch game) {
        return game != null && game.isEnabled() && !game.getSeasonStart().isAfter(LocalDate.now(ZONE));
    }

    private void saveRates(GameBranch game, Rates r, LocalDate from) {
        GameRate row = rates.findByBranchIdOrderByEffectiveFrom(game.getBranchId()).stream()
                .filter(x -> x.getEffectiveFrom().equals(from)).findFirst()
                .orElseGet(() -> GameRate.builder().tenantId(game.getTenantId()).branchId(game.getBranchId()).effectiveFrom(from).build());
        row.setSpotAmount(r.spotAmount());
        row.setWeeklyGoal(r.weeklyGoal());
        row.setGiftAmount(r.giftAmount());
        row.setSalonGoal(r.salonGoal());
        row.setTreatAmount(r.treatAmount());
        rates.save(row);
    }

    private static boolean sameRates(Rates a, Rates b) {
        return a.spotAmount().compareTo(b.spotAmount()) == 0 && a.weeklyGoal() == b.weeklyGoal()
                && a.giftAmount().compareTo(b.giftAmount()) == 0 && a.salonGoal() == b.salonGoal()
                && a.treatAmount().compareTo(b.treatAmount()) == 0;
    }

    private static GameRules.Rate toRate(GameRate r) {
        return new GameRules.Rate(r.getEffectiveFrom(), r.getSpotAmount(), r.getWeeklyGoal(), r.getGiftAmount(), r.getSalonGoal(), r.getTreatAmount());
    }

    private static Rates toRates(GameRules.Rate r) {
        return new Rates(r.spot(), r.weeklyGoal(), r.gift(), r.salonGoal(), r.treat());
    }

    private static Set<String> usual(GameMembership m) {
        return m.getUsualCategories() == null || m.getUsualCategories().isBlank() ? Set.of()
                : Set.of(m.getUsualCategories().split("\n"));
    }

    private Staff currentStaff() {
        if (!SecurityUtils.isSalonStaff()) throw new ForbiddenException("Staff access only");
        return staffRepository.findByUserId(SecurityUtils.currentUserId())
                .orElseThrow(() -> new ResourceNotFoundException("Staff profile not found"));
    }

    private Branch requireBranch(UUID branchId) {
        SecurityUtils.assertManagerOrBrandAdmin();
        SecurityUtils.assertBranchAccess(branchId);
        return branchRepository.findById(branchId).filter(b -> b.getTenantId().equals(SecurityUtils.requireTenantId()))
                .orElseThrow(() -> new ResourceNotFoundException("Branch not found"));
    }
}
