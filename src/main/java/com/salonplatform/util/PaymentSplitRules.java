package com.salonplatform.util;

import com.salonplatform.domain.enums.PaymentMode;
import com.salonplatform.dto.payment.PaymentSplitRequest;
import com.salonplatform.exception.BadRequestException;

import java.math.BigDecimal;
import java.util.List;

/** The parts of a split payment must add up to the bill, or Payment Mix stops matching the money received. */
public final class PaymentSplitRules {

    /** Same one-paisa allowance as the billing screen, so a payment it accepts is never refused here. */
    private static final BigDecimal TOLERANCE = new BigDecimal("0.01");

    private PaymentSplitRules() {
    }

    public static void assertAddsUpTo(List<PaymentSplitRequest> splits, BigDecimal total) {
        if (splits == null || splits.isEmpty()) {
            throw new BadRequestException("error.booking.splitMismatch");
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (PaymentSplitRequest split : splits) {
            if (split.getMode() == null || split.getMode() == PaymentMode.SPLIT
                    || split.getAmount() == null || split.getAmount().signum() < 0) {
                throw new BadRequestException("error.booking.splitInvalid");
            }
            sum = sum.add(split.getAmount());
        }
        if (!matches(sum, total)) {
            throw new BadRequestException("error.booking.splitMismatch");
        }
    }

    public static boolean matches(BigDecimal splitSum, BigDecimal total) {
        return splitSum.subtract(total).abs().compareTo(TOLERANCE) <= 0;
    }
}
