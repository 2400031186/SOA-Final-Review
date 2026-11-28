package com.recurringflex.payment;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PaymentApi {
    private final Authorizations payments;

    PaymentApi(Authorizations payments) {
        this.payments = payments;
    }

    @PostMapping("/internal/payments/authorize")
    Authorizations.Decision authorize(@Valid @RequestBody Authorization request) {
        return payments.authorize(request.subscriptionId(), request.billingCycle(), request.amount(),
                request.currency(), request.paymentMethod());
    }

    record Authorization(
            @NotNull UUID subscriptionId,
            @NotNull @PositiveOrZero Integer billingCycle,
            @NotNull @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) BigDecimal amount,
            @NotNull @Pattern(regexp = "USD|EUR|INR") String currency,
            @NotNull Authorizations.PaymentMethod paymentMethod) {}
}
