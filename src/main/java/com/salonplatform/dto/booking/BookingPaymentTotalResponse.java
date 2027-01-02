package com.salonplatform.dto.booking;

import com.salonplatform.domain.enums.PaymentMode;

import java.math.BigDecimal;

/** Money received by one method across every booking that matches the list filters (not just one page). */
public record BookingPaymentTotalResponse(PaymentMode method, BigDecimal amount) {}
