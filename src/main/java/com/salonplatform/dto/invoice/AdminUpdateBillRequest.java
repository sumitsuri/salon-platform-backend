package com.salonplatform.dto.invoice;

import com.salonplatform.dto.booking.BookingLineRequest;
import com.salonplatform.dto.payment.PaymentSplitRequest;
import jakarta.validation.Valid;
import lombok.Data;

import java.util.List;

@Data
public class AdminUpdateBillRequest {
    @Valid
    private List<BookingLineRequest> lines;

    /** New amounts per method for a split bill; required when the edit changes its total. */
    @Valid
    private List<PaymentSplitRequest> splits;

    /** Optional note stored in audit log. */
    private String reason;
}
