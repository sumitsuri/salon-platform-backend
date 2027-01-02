package com.salonplatform.game;

import com.salonplatform.domain.entity.*;
import com.salonplatform.domain.enums.BookingStatus;
import com.salonplatform.domain.enums.UserRole;
import com.salonplatform.exception.BadRequestException;
import com.salonplatform.exception.ForbiddenException;
import com.salonplatform.exception.ResourceNotFoundException;
import com.salonplatform.game.GameDtos.*;
import com.salonplatform.security.UserPrincipal;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs against the local Postgres with a throwaway brand; everything is rolled back. */
@SpringBootTest
@Transactional
class GameServiceTest {

    @Autowired GameService game;
    @Autowired GameLessons lessons;
    @Autowired EntityManager em;

    private final UUID tenantId = UUID.randomUUID();
    private final UUID staffUser = UUID.randomUUID();
    private UUID branchId, otherBranchId, staffId, cut, spa;
    private int invoiceNo;

    @BeforeEach
    void setUp() {
        branchId = branch("A");
        otherBranchId = branch("B");
        Staff staff = Staff.builder().tenantId(tenantId).branchId(branchId).name("Ravi").userId(staffUser).designation("Male Hairdresser").build();
        em.persist(staff);
        staffId = staff.getId();
        cut = service("Haircut", "Hair Cut & Styling", "200");
        spa = service("Hydra Hair Spa", "Healthy Hair Spa", "800");
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void nothingShowsUntilTheOwnerTurnsItOn() {
        asStaff();
        assertThat(game.staffGame("en").enabled()).isFalse();
        assertThatThrownBy(() -> game.join()).isInstanceOf(BadRequestException.class);
    }

    @Test
    void addOnIsEarnedGivenOnceAndRecordedAsAnExpense() {
        start();
        bill("1000", cut, spa);
        asManager(branchId);
        Board board = game.board(branchId);
        assertThat(board.due()).singleElement().satisfies(d -> assertThat(d.amount()).isEqualByComparingTo("20"));

        PayoutRequest pay = new PayoutRequest(staffId, GameRewardKind.SPOT, new BigDecimal("20"));
        game.give(branchId, pay);
        em.flush();
        assertThatThrownBy(() -> game.give(branchId, pay)).as("second tap").isInstanceOf(BadRequestException.class);
        assertThat(game.board(branchId).due()).isEmpty();
        assertThat(em.createQuery("select e from BranchExpenditure e where e.tenantId = :t", BranchExpenditure.class)
                .setParameter("t", tenantId).getResultList()).singleElement()
                .satisfies(e -> assertThat(e.getAmount()).isEqualByComparingTo("20"));

        asStaff();
        RewardItem item = game.staffGame("en").rewards().get(0);
        assertThat(item.confirmed()).isFalse();
        game.confirmReceived(item.id());
        assertThat(game.staffGame("en").rewards().get(0).confirmed()).isTrue();
    }

    @Test
    void cancelledBillAfterPayoutComesOffTheNextReward() {
        start();
        Invoice first = bill("1000", cut, spa);
        asManager(branchId);
        game.give(branchId, new PayoutRequest(staffId, GameRewardKind.SPOT, new BigDecimal("20")));
        first.setDeletedAt(Instant.now());
        bill("1000", cut, spa);
        assertThat(game.board(branchId).due()).isEmpty();
        bill("1000", cut, spa);
        assertThat(game.board(branchId).due()).singleElement().satisfies(d -> assertThat(d.amount()).isEqualByComparingTo("20"));
    }

    @Test
    void wrongAmountIsRefused() {
        start();
        bill("1000", cut, spa);
        asManager(branchId);
        assertThatThrownBy(() -> game.give(branchId, new PayoutRequest(staffId, GameRewardKind.SPOT, new BigDecimal("500"))))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void joiningTwiceOrLeavingAndRejoiningTodayKeepsOneMembership() {
        start();
        asStaff();
        game.join();
        game.leave();
        em.flush();
        assertThat(em.createQuery("select count(m) from GameMembership m where m.staffId = :s", Long.class)
                .setParameter("s", staffId).getSingleResult()).isEqualTo(1);
        game.join();
        em.flush();
        assertThat(em.createQuery("select count(m) from GameMembership m where m.staffId = :s", Long.class)
                .setParameter("s", staffId).getSingleResult()).isEqualTo(1);
        assertThat(game.staffGame("en").joined()).isTrue();
    }

    @Test
    void lessonIsHiddenUntilApprovedAndNeedsAllAnswersRight() {
        start();
        String key = lessons.all().get(0).key();
        asStaff();
        assertThat(game.staffGame("en").lessons()).isEmpty();
        assertThatThrownBy(() -> game.lesson(key, "en")).isInstanceOf(ResourceNotFoundException.class);
        as(UserRole.BRAND_ADMIN, UUID.randomUUID(), null);
        lessons.all().forEach(l -> game.approveLesson(l.key(), true));
        asStaff();
        assertThat(game.staffGame("hi").lessons()).as("one new lesson a week").hasSize(1);
        List<Integer> right = lessons.all().get(0).in("en").quiz().stream().map(GameLessons.Question::answer).toList();
        assertThat(game.answerQuiz(key, List.of(9, 9, 9)).passed()).isFalse();
        int before = game.staffGame("en").points();
        assertThat(game.answerQuiz(key, right).passed()).isTrue();
        game.answerQuiz(key, right);
        assertThat(game.staffGame("en").points() - before).isEqualTo(GameRules.LESSON);
    }

    @Test
    void hindiAndEnglishQuizzesHaveTheSameAnswers() {
        for (var l : lessons.all()) {
            assertThat(l.in("hi").quiz()).extracting(GameLessons.Question::answer)
                    .isEqualTo(l.in("en").quiz().stream().map(GameLessons.Question::answer).toList());
            l.content().values().forEach(c -> c.quiz().forEach(q -> assertThat(q.answer()).isBetween(0, q.options().size() - 1)));
        }
    }

    @Test
    void usualWorkEarnsNoReward() {
        for (int i = 0; i < 9; i++) bill("800", spa).setIssuedAt(Instant.now().minusSeconds(5 * 86400));
        em.flush();
        start();
        bill("1000", cut, spa);
        asManager(branchId);
        assertThat(game.board(branchId).due()).isEmpty();
    }

    @Test
    void suggestsFaceDTanOnlyNeverOtherBodyAreas() {
        em.createQuery("update BranchService b set b.active = false where b.tenantId = :t").setParameter("t", tenantId).executeUpdate();
        service("Under Arms D-Tan / Bleach", "D-Tan & Bleach", "149");
        start();
        assertThat(game.staffGame("en").suggestService()).isNull();
        service("Face & Neck D-Tan / Bleach", "D-Tan & Bleach", "499");
        em.flush();
        assertThat(game.staffGame("en").suggestService()).startsWith("Face");
    }

    @Test
    void othersCannotSeeOrChangeTheGame() {
        start();
        asManager(otherBranchId);
        assertThatThrownBy(() -> game.board(branchId)).isInstanceOf(ForbiddenException.class);
        asManager(branchId);
        assertThatThrownBy(() -> game.saveSettings(branchId, settings(true))).isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> game.lessonsForReview()).isInstanceOf(ForbiddenException.class);
        asStaff();
        assertThatThrownBy(() -> game.board(branchId)).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void restartNeedsEarnedRewardsHandedOverFirst() {
        start();
        bill("1000", cut, spa);
        as(UserRole.BRAND_ADMIN, UUID.randomUUID(), null);
        game.saveSettings(branchId, settings(false));
        assertThat(game.board(branchId).due()).as("still owed after stopping").hasSize(1);
        assertThatThrownBy(() -> game.saveSettings(branchId, settings(true))).isInstanceOf(BadRequestException.class);
    }

    private void start() {
        as(UserRole.BRAND_ADMIN, UUID.randomUUID(), null);
        game.saveSettings(branchId, settings(true));
        asStaff();
        game.join();
        em.flush();
    }

    private static SettingsRequest settings(boolean on) {
        return new SettingsRequest(on, GameService.DEFAULT_LIMIT, GameService.DEFAULT_RATES);
    }

    private void asStaff() { as(UserRole.SALON_STAFF, staffUser, branchId); }

    private void asManager(UUID branch) { as(UserRole.BRANCH_MANAGER, UUID.randomUUID(), branch); }

    private void as(UserRole role, UUID userId, UUID branch) {
        UserPrincipal p = new UserPrincipal(User.builder().id(userId).tenantId(tenantId).branchId(branch)
                .name("T").email("t@test.local").role(role).build());
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(p, null, p.getAuthorities()));
    }

    private UUID branch(String code) {
        Branch b = Branch.builder().tenantId(tenantId).name(code).code(code + tenantId.toString().substring(0, 6)).build();
        em.persist(b);
        return b.getId();
    }

    private UUID service(String name, String category, String price) {
        ServiceCategory c = ServiceCategory.builder().tenantId(tenantId).name(category).build();
        em.persist(c);
        SalonService s = SalonService.builder().tenantId(tenantId).name(name).categoryId(c.getId())
                .listPrice(new BigDecimal(price)).gstRate(BigDecimal.ZERO).durationMinutes(30).build();
        em.persist(s);
        em.persist(BranchService.builder().tenantId(tenantId).branchId(branchId).serviceId(s.getId()).price(new BigDecimal(price)).build());
        return s.getId();
    }

    private Invoice bill(String total, UUID... services) {
        Customer customer = Customer.builder().tenantId(tenantId).branchId(branchId).name("Asha").phone("90000" + (10000 + invoiceNo))
                .visitPassId(UUID.randomUUID().toString().substring(0, 20)).build();
        em.persist(customer);
        Booking b = Booking.builder().tenantId(tenantId).branchId(branchId).customerId(customer.getId()).status(BookingStatus.COMPLETED).build();
        em.persist(b);
        for (UUID id : services) {
            SalonService s = em.find(SalonService.class, id);
            em.persist(BookingLineItem.builder().bookingId(b.getId()).branchServiceId(UUID.randomUUID()).serviceId(id).staffId(staffId)
                    .serviceName(s.getName()).unitPrice(s.getListPrice()).quantity(1).gstRate(BigDecimal.ZERO).build());
        }
        BigDecimal t = new BigDecimal(total), zero = BigDecimal.ZERO;
        Invoice i = Invoice.builder().tenantId(tenantId).branchId(branchId).bookingId(b.getId()).customerId(customer.getId())
                .invoiceNumber("T" + ++invoiceNo).subtotal(t).discountAmount(zero).taxableAmount(t).cgstAmount(zero).sgstAmount(zero)
                .grandTotal(t).branchGstin("").customerName("Asha").customerPhone("9").build();
        em.persist(i);
        em.flush();
        return i;
    }
}
