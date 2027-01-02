package com.salonplatform.dto.booking;

import com.salonplatform.domain.enums.BookingDateBasis;
import com.salonplatform.domain.enums.BookingStatus;
import com.salonplatform.domain.enums.PaymentMode;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@Data
@Builder
public class BookingListFilter {
    private UUID branchId;
    /** Several branches at once (brand admin); ignored when branchId is set. */
    private List<UUID> branchIds;
    private UUID customerId;
    private String branch;
    private String customer;
    private String service;
    private String stylist;
    private BookingStatus status;
    private BigDecimal minAmount;
    private BigDecimal maxAmount;
    /** CASH/UPI/CARD also match split bills partly paid that way; SPLIT matches split bills. */
    private PaymentMode paymentMethod;
    /** Null means VISIT. */
    private BookingDateBasis dateBasis;
    private LocalDate dateFrom;
    private LocalDate dateTo;
    private int page;
    private int size;
}
