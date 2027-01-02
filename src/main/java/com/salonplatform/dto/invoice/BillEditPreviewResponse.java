package com.salonplatform.dto.invoice;

import com.salonplatform.dto.payment.PaymentSplitRequest;

import java.math.BigDecimal;
import java.util.List;

/**
 * What a bill would come to after an edit.
 *
 * @param splits how the bill was paid, when it was a split payment; {@code null} otherwise
 */
public record BillEditPreviewResponse(BigDecimal grandTotal, List<PaymentSplitRequest> splits) {
}
