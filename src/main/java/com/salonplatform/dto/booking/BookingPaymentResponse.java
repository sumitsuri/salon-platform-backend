package com.salonplatform.dto.booking;

import com.salonplatform.domain.enums.PaymentMode;

import java.math.BigDecimal;
import java.time.Instant;

/** One method's share of a bill. A split bill has one entry per method. */
public record BookingPaymentResponse(PaymentMode method, BigDecimal amount, String reference, Instant paidAt) {}
