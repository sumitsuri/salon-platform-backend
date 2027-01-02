package com.salonplatform.service;

import com.salonplatform.domain.entity.Booking;
import com.salonplatform.domain.entity.Branch;
import com.salonplatform.domain.entity.BranchService;
import com.salonplatform.domain.entity.Customer;
import com.salonplatform.domain.entity.MessageDeliveryLog;
import com.salonplatform.domain.entity.Payment;
import com.salonplatform.domain.entity.PaymentSplit;
import com.salonplatform.domain.entity.SalonService;
import com.salonplatform.domain.entity.Staff;
import com.salonplatform.domain.entity.User;
import com.salonplatform.domain.enums.BookingStatus;
import com.salonplatform.domain.enums.MessageDeliveryStatus;
import com.salonplatform.domain.enums.PaymentMode;
import com.salonplatform.domain.enums.UserRole;
import com.salonplatform.domain.repository.PaymentRepository;
import com.salonplatform.domain.repository.PaymentSplitRepository;
import com.salonplatform.dto.analytics.PaymentMix;
import com.salonplatform.dto.booking.BookingLineRequest;
import com.salonplatform.dto.invoice.AdminUpdateBillRequest;
import com.salonplatform.dto.invoice.BillEditPreviewResponse;
import com.salonplatform.dto.payment.PaymentSplitRequest;
import com.salonplatform.dto.payment.RecordPaymentRequest;
import com.salonplatform.exception.BadRequestException;
import com.salonplatform.security.UserPrincipal;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Runs against the local Postgres with a throwaway tenant; everything is rolled back. */
@SpringBootTest
@Transactional
class SplitPaymentTotalsTest {

    @Autowired BookingService bookingService;
    @Autowired InvoiceAdminService invoiceAdminService;
    @Autowired AnalyticsService analyticsService;
    @Autowired PaymentRepository paymentRepository;
    @Autowired PaymentSplitRepository paymentSplitRepository;
    @Autowired EntityManager em;
    /** Keep receipts and PDF files out of the test run. */
    @MockitoBean BillReceiptNotificationService receipts;
    @MockitoBean InvoicePdfService pdfs;

    private final UUID tenantId = UUID.randomUUID();
    private UUID branchId;
    private UUID customerId;
    private UUID staffId;
    private UUID branchServiceId;

    @BeforeEach
    void setUp() {
        when(receipts.sendAfterPayment(any(), any()))
                .thenReturn(MessageDeliveryLog.builder().status(MessageDeliveryStatus.SENT).build());
        User user = User.builder().id(UUID.randomUUID()).tenantId(tenantId)
                .name("Test").email("t@test.local").role(UserRole.BRAND_ADMIN).build();
        UserPrincipal principal = new UserPrincipal(user);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));

        Branch branch = Branch.builder().tenantId(tenantId).name("A")
                .code("A" + tenantId.toString().substring(0, 6)).gstEnabled(false).build();
        em.persist(branch);
        branchId = branch.getId();
        Customer customer = Customer.builder().tenantId(tenantId).branchId(branchId).name("Asha").phone("9000000001").build();
        em.persist(customer);
        customerId = customer.getId();
        Staff staff = Staff.builder().tenantId(tenantId).branchId(branchId).name("Ravi").build();
        em.persist(staff);
        staffId = staff.getId();
        SalonService service = SalonService.builder().tenantId(tenantId).name("Cut").categoryId(UUID.randomUUID())
                .listPrice(new BigDecimal("1000")).gstRate(BigDecimal.ZERO).durationMinutes(30).build();
        em.persist(service);
        BranchService branchService = BranchService.builder().tenantId(tenantId).branchId(branchId)
                .serviceId(service.getId()).price(new BigDecimal("1000")).build();
        em.persist(branchService);
        branchServiceId = branchService.getId();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void paymentWhoseSplitsDoNotAddUpIsRejected() {
        UUID bookingId = openVisit();
        assertThatThrownBy(() -> bookingService.completePayment(bookingId,
                pay(PaymentMode.SPLIT, "1000", split(PaymentMode.UPI, "700"), split(PaymentMode.CASH, "200"))))
                .isInstanceOf(BadRequestException.class);
    }

    @Test
    void roundingByOnePaisaIsStillAccepted() {
        UUID bookingId = openVisit();
        bookingService.completePayment(bookingId,
                pay(PaymentMode.SPLIT, "1000", split(PaymentMode.UPI, "333.33"), split(PaymentMode.CASH, "666.66")));
        assertThat(paymentRepository.findByBookingId(bookingId)).hasSize(1);
    }

    @Test
    void editedSplitBillTakesTheReenteredAmounts() {
        UUID bookingId = paidSplitBill();

        invoiceAdminService.updateBill(bookingId,
                edit("1500", split(PaymentMode.UPI, "700"), split(PaymentMode.CASH, "500"), split(PaymentMode.CARD, "300")));

        assertBooksBalance(bookingId, "1500");
    }

    @Test
    void changedTotalWithoutNewAmountsIsRejected() {
        UUID bookingId = paidSplitBill();

        assertThatThrownBy(() -> invoiceAdminService.updateBill(bookingId, edit("1500")))
                .hasMessage("error.invoice.splitReentryRequired");
        assertThatThrownBy(() -> invoiceAdminService.updateBill(bookingId,
                edit("1500", split(PaymentMode.UPI, "700"), split(PaymentMode.CASH, "300"))))
                .hasMessage("error.booking.splitMismatch");
        assertThatThrownBy(() -> invoiceAdminService.updateBill(bookingId,
                edit("1500", split(PaymentMode.UPI, "1600"), split(PaymentMode.CASH, "-100"))))
                .hasMessage("error.booking.splitInvalid");
    }

    @Test
    void editThatKeepsTheTotalKeepsTheSplit() {
        UUID bookingId = paidSplitBill();

        invoiceAdminService.updateBill(bookingId, edit("1000"));

        assertBooksBalance(bookingId, "1000");
    }

    @Test
    void singleMethodBillFollowsTheNewTotal() {
        UUID bookingId = openVisit();
        bookingService.completePayment(bookingId, pay(PaymentMode.UPI, "1000"));

        invoiceAdminService.updateBill(bookingId, edit("1500"));

        em.flush();
        em.clear();
        assertThat(paymentRepository.findByBookingId(bookingId).get(0).getAmount()).isEqualByComparingTo("1500");
    }

    @Test
    void previewReturnsTheNewTotalAndCurrentSplit() {
        UUID bookingId = paidSplitBill();

        BillEditPreviewResponse preview = invoiceAdminService.previewBillUpdate(bookingId, edit("1500"));

        assertThat(preview.grandTotal()).isEqualByComparingTo("1500");
        assertThat(preview.splits()).extracting(PaymentSplitRequest::getMode)
                .containsExactlyInAnyOrder(PaymentMode.UPI, PaymentMode.CASH);
    }

    private UUID paidSplitBill() {
        UUID bookingId = openVisit();
        bookingService.completePayment(bookingId,
                pay(PaymentMode.SPLIT, "1000", split(PaymentMode.UPI, "700"), split(PaymentMode.CASH, "300")));
        return bookingId;
    }

    private AdminUpdateBillRequest edit(String price, PaymentSplitRequest... splits) {
        AdminUpdateBillRequest edit = new AdminUpdateBillRequest();
        edit.setLines(List.of(line(price)));
        edit.setSplits(splits.length == 0 ? null : List.of(splits));
        return edit;
    }

    private void assertBooksBalance(UUID bookingId, String total) {
        em.flush();
        em.clear();
        Payment payment = paymentRepository.findByBookingId(bookingId).get(0);
        assertThat(payment.getAmount()).isEqualByComparingTo(total);
        assertThat(paymentSplitRepository.findByPaymentId(payment.getId()).stream()
                .map(PaymentSplit::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(total);
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        PaymentMix mix = analyticsService.getDashboard(today, today, List.of(branchId)).getPaymentMix();
        assertThat(mix.getCash().add(mix.getUpi()).add(mix.getCard())).isEqualByComparingTo(total);
    }

    private UUID openVisit() {
        Booking booking = Booking.builder().tenantId(tenantId).branchId(branchId).customerId(customerId)
                .status(BookingStatus.IN_PROGRESS).build();
        em.persist(booking);
        em.flush();
        com.salonplatform.dto.booking.UpdateBookingLinesRequest lines =
                new com.salonplatform.dto.booking.UpdateBookingLinesRequest();
        lines.setLines(new ArrayList<>(List.of(line("1000"))));
        bookingService.replaceLines(booking.getId(), lines);
        return booking.getId();
    }

    private BookingLineRequest line(String price) {
        BookingLineRequest line = new BookingLineRequest();
        line.setBranchServiceId(branchServiceId);
        line.setStaffId(staffId);
        line.setUnitPrice(new BigDecimal(price));
        return line;
    }

    private static RecordPaymentRequest pay(PaymentMode mode, String amount, PaymentSplitRequest... splits) {
        RecordPaymentRequest request = new RecordPaymentRequest();
        request.setMode(mode);
        request.setAmount(new BigDecimal(amount));
        request.setSplits(splits.length == 0 ? null : List.of(splits));
        return request;
    }

    private static PaymentSplitRequest split(PaymentMode mode, String amount) {
        PaymentSplitRequest split = new PaymentSplitRequest();
        split.setMode(mode);
        split.setAmount(new BigDecimal(amount));
        return split;
    }
}
