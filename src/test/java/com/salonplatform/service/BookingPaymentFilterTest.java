package com.salonplatform.service;

import com.salonplatform.domain.entity.Booking;
import com.salonplatform.domain.entity.Branch;
import com.salonplatform.domain.entity.Customer;
import com.salonplatform.domain.entity.Payment;
import com.salonplatform.domain.entity.PaymentSplit;
import com.salonplatform.domain.entity.User;
import com.salonplatform.domain.enums.BookingDateBasis;
import com.salonplatform.domain.enums.BookingStatus;
import com.salonplatform.domain.enums.PaymentMode;
import com.salonplatform.domain.enums.UserRole;
import com.salonplatform.dto.analytics.PaymentMix;
import com.salonplatform.dto.booking.BookingListFilter;
import com.salonplatform.dto.booking.BookingPaymentResponse;
import com.salonplatform.dto.booking.BookingResponse;
import com.salonplatform.exception.BadRequestException;
import com.salonplatform.exception.ForbiddenException;
import com.salonplatform.security.UserPrincipal;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs against the local Postgres with a throwaway tenant; everything is rolled back. */
@SpringBootTest
@Transactional
class BookingPaymentFilterTest {

    private static final LocalDate DAY = LocalDate.of(2026, 3, 10);
    private static final Instant ON_DAY = Instant.parse("2026-03-10T06:00:00Z");
    private static final Instant DAY_BEFORE = Instant.parse("2026-03-09T06:00:00Z");

    @Autowired BookingService bookingService;
    @Autowired AnalyticsService analyticsService;
    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;

    private final UUID tenantId = UUID.randomUUID();
    private UUID customerId;
    private UUID branchA;
    private UUID branchB;
    private UUID branchC;

    @BeforeEach
    void setUp() {
        loginAs(UserRole.BRAND_ADMIN, null);
        branchA = branch("A");
        branchB = branch("B");
        branchC = branch("C");
        Customer customer = Customer.builder().tenantId(tenantId).branchId(branchA).name("Asha").phone("9000000001").build();
        em.persist(customer);
        customerId = customer.getId();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void bookingsBehindEachMethodAddUpToPaymentMix() {
        seedMixedDay();

        // Empty = every branch, as the home page sends when none is singled out.
        for (List<UUID> branches : List.of(List.<UUID>of(), List.of(branchA), List.of(branchA, branchB))) {
            PaymentMix mix = analyticsService.getDashboard(DAY, DAY, branches).getPaymentMix();
            for (PaymentMode method : List.of(PaymentMode.CASH, PaymentMode.UPI, PaymentMode.CARD)) {
                BigDecimal clicked = switch (method) {
                    case CASH -> mix.getCash();
                    case UPI -> mix.getUpi();
                    default -> mix.getCard();
                };
                BookingListFilter filter = paidOnDay(method).branchIds(branches).build();
                assertThat(sumOf(method, allPages(filter))).as("%s rows, %s", method, branches).isEqualByComparingTo(clicked);
                assertThat(bookingService.paymentTotal(filter).amount()).isEqualByComparingTo(clicked);
            }
        }
        // Guards against the loop above passing on zeros.
        assertThat(analyticsService.getDashboard(DAY, DAY, null).getPaymentMix().getUpi())
                .isEqualByComparingTo("11450.00");
    }

    @Test
    void splitBillIsFoundByEachOfItsMethodsAndShowsEachAmount() {
        UUID split = booking(branchA, ON_DAY);
        pay(split, branchA, PaymentMode.SPLIT, "1000", ON_DAY, PaymentMode.UPI, "700", PaymentMode.CASH, "300");

        for (PaymentMode method : List.of(PaymentMode.UPI, PaymentMode.CASH, PaymentMode.SPLIT)) {
            assertThat(allPages(paidOnDay(method).build())).extracting(BookingResponse::getId).containsExactly(split);
        }
        assertThat(allPages(paidOnDay(PaymentMode.CARD).build())).isEmpty();

        assertThat(bookingService.paymentTotal(paidOnDay(PaymentMode.UPI).build()).amount()).isEqualByComparingTo("700");
        assertThat(bookingService.paymentTotal(paidOnDay(PaymentMode.SPLIT).build()).amount()).isEqualByComparingTo("1000");
        assertThat(bookingService.getById(split).getPayments())
                .extracting(BookingPaymentResponse::method).containsExactly(PaymentMode.UPI, PaymentMode.CASH);
        assertThat(bookingService.getById(split).getPayments())
                .extracting(p -> p.amount().intValue()).containsExactly(700, 300);
    }

    @Test
    void datesMeanPaymentDateOnlyWhenAsked() {
        UUID paidNextDay = booking(branchA, DAY_BEFORE);
        pay(paidNextDay, branchA, PaymentMode.UPI, "400", ON_DAY);

        assertThat(allPages(paidOnDay(PaymentMode.UPI).build())).extracting(BookingResponse::getId).containsExactly(paidNextDay);
        assertThat(allPages(paidOnDay(null).build())).extracting(BookingResponse::getId).containsExactly(paidNextDay);
        assertThat(allPages(paidOnDay(PaymentMode.UPI).dateBasis(null).build())).isEmpty();
        assertThat(allPages(paidOnDay(null).dateBasis(BookingDateBasis.VISIT).build())).isEmpty();
    }

    @Test
    void unpaidAndZeroBillsStayListedButNeverUnderAMethod() {
        UUID unpaid = booking(branchA, ON_DAY);
        UUID free = booking(branchA, ON_DAY);
        pay(free, branchA, PaymentMode.CASH, "0", ON_DAY);

        List<BookingResponse> all = allPages(paidOnDay(null).dateBasis(BookingDateBasis.VISIT).build());
        assertThat(all).extracting(BookingResponse::getId).containsExactlyInAnyOrder(unpaid, free);
        assertThat(all).allSatisfy(b -> assertThat(b.getPayments()).isEmpty());
        assertThat(allPages(paidOnDay(PaymentMode.CASH).build())).isEmpty();
        assertThat(bookingService.paymentTotal(paidOnDay(PaymentMode.CASH).build()).amount()).isEqualByComparingTo("0");
    }

    @Test
    void managerSeesOnlyTheirBranchAndTotalNeedsAMethod() {
        seedMixedDay();
        assertThatThrownBy(() -> bookingService.paymentTotal(paidOnDay(null).build())).isInstanceOf(BadRequestException.class);

        loginAs(UserRole.BRANCH_MANAGER, branchA);
        assertThat(bookingService.paymentTotal(paidOnDay(PaymentMode.CASH).branchId(branchA).build()).amount())
                .isEqualByComparingTo("550");
        assertThatThrownBy(() -> bookingService.paymentTotal(paidOnDay(PaymentMode.CASH).branchId(branchB).build()))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> bookingService.paymentTotal(
                        paidOnDay(PaymentMode.CASH).branchIds(List.of(branchA, branchB)).build()))
                .isInstanceOf(ForbiddenException.class);
    }

    /** More UPI bills than one page, splits, a bill paid a day late, one paid outside the day, and a free bill. */
    private void seedMixedDay() {
        for (int i = 0; i < 25; i++) {
            pay(booking(branchA, ON_DAY), branchA, PaymentMode.UPI, "400", ON_DAY);
        }
        pay(booking(branchA, ON_DAY), branchA, PaymentMode.CASH, "250", ON_DAY);
        pay(booking(branchA, ON_DAY), branchA, PaymentMode.SPLIT, "1000", ON_DAY,
                PaymentMode.UPI, "700", PaymentMode.CASH, "300");
        pay(booking(branchB, ON_DAY), branchB, PaymentMode.SPLIT, "900", ON_DAY,
                PaymentMode.CARD, "650", PaymentMode.UPI, "250");
        pay(booking(branchB, DAY_BEFORE), branchB, PaymentMode.CARD, "800", ON_DAY);
        pay(booking(branchB, ON_DAY), branchB, PaymentMode.CASH, "0", ON_DAY);
        pay(booking(branchC, ON_DAY), branchC, PaymentMode.UPI, "500", ON_DAY);
        pay(booking(branchC, DAY_BEFORE), branchC, PaymentMode.UPI, "999", DAY_BEFORE);
        booking(branchC, ON_DAY);
    }

    private BookingListFilter.BookingListFilterBuilder paidOnDay(PaymentMode method) {
        return BookingListFilter.builder().paymentMethod(method).dateBasis(BookingDateBasis.PAID)
                .dateFrom(DAY).dateTo(DAY).page(0).size(20);
    }

    private List<BookingResponse> allPages(BookingListFilter filter) {
        List<BookingResponse> rows = new ArrayList<>();
        int page = 0;
        while (true) {
            filter.setPage(page++);
            var result = bookingService.listPaged(filter);
            rows.addAll(result.getContent());
            if (page >= result.getTotalPages()) {
                assertThat(rows).hasSize((int) result.getTotalElements());
                assertThat(rows).extracting(BookingResponse::getId).doesNotHaveDuplicates();
                return rows;
            }
        }
    }

    private static BigDecimal sumOf(PaymentMode method, List<BookingResponse> bookings) {
        return bookings.stream().flatMap(b -> b.getPayments().stream())
                .filter(p -> p.method() == method)
                .map(BookingPaymentResponse::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private UUID branch(String name) {
        Branch branch = Branch.builder().tenantId(tenantId).name(name).code(name + tenantId.toString().substring(0, 6)).build();
        em.persist(branch);
        return branch.getId();
    }

    private UUID booking(UUID branchId, Instant createdAt) {
        Booking booking = Booking.builder().tenantId(tenantId).branchId(branchId).customerId(customerId)
                .status(BookingStatus.COMPLETED).build();
        em.persist(booking);
        em.flush();
        jdbc.update("UPDATE bookings SET created_at = ? WHERE id = ?", Timestamp.from(createdAt), booking.getId());
        em.detach(booking);
        return booking.getId();
    }

    private void pay(UUID bookingId, UUID branchId, PaymentMode mode, String amount, Instant paidAt, Object... splits) {
        Payment payment = Payment.builder().tenantId(tenantId).branchId(branchId).bookingId(bookingId)
                .invoiceId(UUID.randomUUID()).mode(mode).amount(new BigDecimal(amount))
                .recordedByUserId(UUID.randomUUID()).build();
        em.persist(payment);
        for (int i = 0; i < splits.length; i += 2) {
            em.persist(PaymentSplit.builder().paymentId(payment.getId()).mode((PaymentMode) splits[i])
                    .amount(new BigDecimal((String) splits[i + 1])).build());
        }
        em.flush();
        jdbc.update("UPDATE payments SET paid_at = ? WHERE id = ?", Timestamp.from(paidAt), payment.getId());
        em.detach(payment);
    }

    private void loginAs(UserRole role, UUID branchId) {
        User user = User.builder().id(UUID.randomUUID()).tenantId(tenantId).branchId(branchId)
                .name("Test").email("t@test.local").role(role).build();
        UserPrincipal principal = new UserPrincipal(user);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));
    }
}
