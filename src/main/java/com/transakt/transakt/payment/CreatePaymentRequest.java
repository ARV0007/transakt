package com.transakt.transakt.payment;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

public class CreatePaymentRequest {

    @NotNull(message = "amountPaise is required")
    @Positive(message = "amountPaise must be greater than zero")
    // Rs 1,000 crore. No real payment comes near it, and it keeps sums of many far from overflow.
    @Max(value = 1_000_000_000_000L, message = "amountPaise is too large")
    private Long amountPaise;

    @NotBlank(message = "currency is required")
    @Pattern(regexp = "^[A-Z]{3}$", message = "currency must be a three-letter code, e.g. INR")
    private String currency;

    public Long getAmountPaise() {
        return amountPaise;
    }

    public void setAmountPaise(Long amountPaise) {
        this.amountPaise = amountPaise;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }
}