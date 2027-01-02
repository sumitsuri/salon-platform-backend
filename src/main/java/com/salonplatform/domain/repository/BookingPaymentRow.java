package com.salonplatform.domain.repository;

import com.salonplatform.domain.enums.PaymentMode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record BookingPaymentRow(UUID bookingId, PaymentMode method, BigDecimal amount, String reference, Instant paidAt) {}
