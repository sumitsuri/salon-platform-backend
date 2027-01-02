package com.salonplatform.dto.booking;

import com.salonplatform.domain.enums.BookingStatus;
import com.salonplatform.domain.enums.DiscountType;
import com.salonplatform.dto.billing.BillPreviewResponse;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Data
@Builder
public class BookingResponse {
    private UUID id;
    private UUID branchId;
    private String branchName;
    private UUID customerId;
    private String customerName;
    private String customerPhone;
    private BookingStatus status;
    private List<BookingLineResponse> lines;
    private DiscountType billDiscountType;
    private BigDecimal billDiscountValue;
    private String billDiscountNote;
    private UUID couponId;
    private UUID offerId;
    private UUID membershipSubscriptionId;
    private UUID pendingMembershipPlanId;
    private UUID pendingPackagePlanId;
    private UUID pendingPackageSoldByStaffId;
    private UUID pendingMembershipSoldByStaffId;
    private String notes;
    private BillPreviewResponse billPreview;
    /** How the bill was paid, one entry per method; empty until payment is recorded. */
    private List<BookingPaymentResponse> payments;
    private Instant createdAt;
    private Instant serviceStartedAt;
    private Instant estimatedEndAt;
    private Instant completedAt;
    private Integer actualDurationMinutes;
    private UUID invoiceId;
    private Boolean receiptQueued;
    /** SENT, SKIPPED, FAILED — WhatsApp bill receipt delivery outcome. */
    private String receiptDeliveryStatus;
    private String receiptDeliveryError;
    private String reviewInvitationUrl;
    private String reviewInvitationToken;
}
