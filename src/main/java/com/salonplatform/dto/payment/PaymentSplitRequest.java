package com.salonplatform.dto.payment;

import com.salonplatform.domain.enums.PaymentMode;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

@Data
@NoArgsConstructor
@AllArgsConstructor
public class PaymentSplitRequest {
    @NotNull
    private PaymentMode mode;
    @NotNull
    private BigDecimal amount;
    private String reference;
}
