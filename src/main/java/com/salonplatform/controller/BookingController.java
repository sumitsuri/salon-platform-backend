package com.salonplatform.controller;

import com.salonplatform.domain.enums.BookingDateBasis;
import com.salonplatform.domain.enums.BookingStatus;
import com.salonplatform.domain.enums.PaymentMode;
import com.salonplatform.dto.ApiResponse;
import com.salonplatform.dto.billing.BillPreviewResponse;
import com.salonplatform.dto.booking.ApplyBillDiscountRequest;
import com.salonplatform.dto.booking.ApplyPromoRequest;
import com.salonplatform.dto.booking.BookingListFilter;
import com.salonplatform.dto.booking.BookingPaymentTotalResponse;
import com.salonplatform.dto.booking.BookingResponse;
import com.salonplatform.dto.booking.CreateBookingRequest;
import com.salonplatform.dto.booking.RescheduleBookingRequest;
import com.salonplatform.dto.booking.SetPendingMembershipPlanRequest;
import com.salonplatform.dto.booking.SetPendingPackagePlanRequest;
import com.salonplatform.dto.booking.UpdateBookingLinesRequest;
import com.salonplatform.dto.common.PageResponse;
import com.salonplatform.dto.invoice.AdminUpdateBillRequest;
import com.salonplatform.dto.invoice.BillEditPreviewResponse;
import com.salonplatform.dto.invoice.InvoiceDetailResponse;
import com.salonplatform.dto.payment.RecordPaymentRequest;
import com.salonplatform.service.BookingService;
import com.salonplatform.service.InvoiceAdminService;
import com.salonplatform.service.OnlineBookingService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/bookings")
@RequiredArgsConstructor
public class BookingController {

    private final BookingService bookingService;
    private final OnlineBookingService onlineBookingService;
    private final InvoiceAdminService invoiceAdminService;

    @PostMapping
    public ApiResponse<BookingResponse> create(@Valid @RequestBody CreateBookingRequest request) {
        return ApiResponse.ok(bookingService.create(request));
    }

    @GetMapping("/{id}")
    public ApiResponse<BookingResponse> get(@PathVariable UUID id) {
        return ApiResponse.ok(bookingService.getById(id));
    }

    @GetMapping
    public ApiResponse<PageResponse<BookingResponse>> list(
            @RequestParam(required = false) UUID branchId,
            @RequestParam(required = false) List<UUID> branchIds,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) String customer,
            @RequestParam(required = false) String branch,
            @RequestParam(required = false) String service,
            @RequestParam(required = false) String stylist,
            @RequestParam(required = false) BookingStatus status,
            @RequestParam(required = false) PaymentMode paymentMethod,
            @RequestParam(defaultValue = "VISIT") BookingDateBasis dateBasis,
            @RequestParam(required = false) BigDecimal minAmount,
            @RequestParam(required = false) BigDecimal maxAmount,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        BookingListFilter filter = BookingListFilter.builder()
                .branchId(branchId)
                .branchIds(branchIds)
                .customerId(customerId)
                .customer(customer)
                .branch(branch)
                .service(service)
                .stylist(stylist)
                .status(status)
                .paymentMethod(paymentMethod)
                .dateBasis(dateBasis)
                .minAmount(minAmount)
                .maxAmount(maxAmount)
                .dateFrom(dateFrom)
                .dateTo(dateTo)
                .page(page)
                .size(size)
                .build();
        return ApiResponse.ok(bookingService.listPaged(filter));
    }

    /** Total received by one payment method over all bookings matching the same filters as the list. */
    @GetMapping("/payment-total")
    public ApiResponse<BookingPaymentTotalResponse> paymentTotal(
            @RequestParam(required = false) UUID branchId,
            @RequestParam(required = false) List<UUID> branchIds,
            @RequestParam(required = false) UUID customerId,
            @RequestParam(required = false) String customer,
            @RequestParam(required = false) String branch,
            @RequestParam(required = false) String service,
            @RequestParam(required = false) String stylist,
            @RequestParam(required = false) BookingStatus status,
            @RequestParam(required = false) PaymentMode paymentMethod,
            @RequestParam(defaultValue = "VISIT") BookingDateBasis dateBasis,
            @RequestParam(required = false) BigDecimal minAmount,
            @RequestParam(required = false) BigDecimal maxAmount,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dateTo) {
        BookingListFilter filter = BookingListFilter.builder()
                .branchId(branchId)
                .branchIds(branchIds)
                .customerId(customerId)
                .customer(customer)
                .branch(branch)
                .service(service)
                .stylist(stylist)
                .status(status)
                .paymentMethod(paymentMethod)
                .dateBasis(dateBasis)
                .minAmount(minAmount)
                .maxAmount(maxAmount)
                .dateFrom(dateFrom)
                .dateTo(dateTo)
                .build();
        return ApiResponse.ok(bookingService.paymentTotal(filter));
    }

    @GetMapping("/{id}/bill-preview")
    public ApiResponse<BillPreviewResponse> billPreview(@PathVariable UUID id) {
        return ApiResponse.ok(bookingService.previewBill(id));
    }

    @PostMapping("/{id}/promotions")
    public ApiResponse<BookingResponse> applyPromo(@PathVariable UUID id, @RequestBody ApplyPromoRequest request) {
        return ApiResponse.ok(bookingService.applyPromo(id, request));
    }

    @PutMapping("/{id}/lines")
    public ApiResponse<BookingResponse> replaceLines(
            @PathVariable UUID id, @Valid @RequestBody UpdateBookingLinesRequest request) {
        return ApiResponse.ok(bookingService.replaceLines(id, request));
    }

    @PostMapping("/{id}/ready-for-billing")
    public ApiResponse<BookingResponse> markReady(@PathVariable UUID id) {
        return ApiResponse.ok(bookingService.markReadyForBilling(id));
    }

    @PostMapping("/{id}/reopen")
    public ApiResponse<BookingResponse> reopen(@PathVariable UUID id) {
        return ApiResponse.ok(bookingService.reopenVisit(id));
    }

    @PostMapping("/{id}/bill-discount")
    public ApiResponse<BookingResponse> applyBillDiscount(
            @PathVariable UUID id, @RequestBody ApplyBillDiscountRequest request) {
        return ApiResponse.ok(bookingService.applyBillDiscount(id, request));
    }

    @PostMapping("/{id}/pending-membership")
    public ApiResponse<BookingResponse> setPendingMembership(
            @PathVariable UUID id, @RequestBody SetPendingMembershipPlanRequest request) {
        return ApiResponse.ok(bookingService.setPendingMembershipPlan(id, request));
    }

    @PostMapping("/{id}/pending-package")
    public ApiResponse<BookingResponse> setPendingPackage(
            @PathVariable UUID id, @RequestBody SetPendingPackagePlanRequest request) {
        return ApiResponse.ok(bookingService.setPendingPackagePlan(id, request));
    }

    @PostMapping("/{id}/payments")
    public ApiResponse<BookingResponse> pay(@PathVariable UUID id, @Valid @RequestBody RecordPaymentRequest request) {
        return ApiResponse.ok(bookingService.completePayment(id, request));
    }

    @PostMapping("/{id}/check-in")
    public ApiResponse<Void> checkIn(@PathVariable UUID id) {
        onlineBookingService.checkInOnlineBooking(id);
        return ApiResponse.ok("Checked in", null);
    }

    @PostMapping("/{id}/cancel")
    public ApiResponse<Void> cancel(@PathVariable UUID id) {
        bookingService.cancel(id);
        return ApiResponse.ok("Booking cancelled", null);
    }

    @PatchMapping("/{id}/reschedule")
    public ApiResponse<BookingResponse> reschedule(
            @PathVariable UUID id, @Valid @RequestBody RescheduleBookingRequest request) {
        return ApiResponse.ok(bookingService.reschedule(id, request));
    }

    @PutMapping("/{id}/admin/bill")
    public ApiResponse<InvoiceDetailResponse> adminUpdateBill(
            @PathVariable UUID id, @Valid @RequestBody AdminUpdateBillRequest request) {
        return ApiResponse.ok(invoiceAdminService.updateBill(id, request));
    }

    /** Total this edit would give, without saving it. */
    @PostMapping("/{id}/admin/bill/preview")
    public ApiResponse<BillEditPreviewResponse> previewAdminBillUpdate(
            @PathVariable UUID id, @Valid @RequestBody AdminUpdateBillRequest request) {
        return ApiResponse.ok(invoiceAdminService.previewBillUpdate(id, request));
    }
}
