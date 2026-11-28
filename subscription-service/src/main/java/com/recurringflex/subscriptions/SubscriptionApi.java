package com.recurringflex.subscriptions;

import com.recurringflex.subscriptions.Subscriptions.PaymentMethod;
import com.recurringflex.support.PublicOpenApi;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.models.OpenAPI;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/subscriptions")
@SecurityRequirement(name = "bearerAuth")
class SubscriptionApi {
    private final Subscriptions subscriptions;

    SubscriptionApi(Subscriptions subscriptions) {
        this.subscriptions = subscriptions;
    }

    @Bean
    OpenAPI subscriptionOpenApi() {
        return PublicOpenApi.forService("RecurringFlex Subscriptions", "Manage plans, paid access, and renewals.");
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Activate a subscription after payment", responses = {
            @ApiResponse(responseCode = "402", description = "Payment declined",
                    content = @io.swagger.v3.oas.annotations.media.Content)})
    Subscriptions.View activate(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Activation request) {
        return subscriptions.activate(owner(jwt), request.planId(), request.autoRenew(), request.paymentMethod());
    }

    @GetMapping
    @Operation(summary = "List your subscriptions")
    List<Subscriptions.View> list(@AuthenticationPrincipal Jwt jwt) {
        return subscriptions.list(owner(jwt));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Read your subscription")
    Subscriptions.View get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return subscriptions.get(owner(jwt), id);
    }

    @PutMapping("/{id}/billing")
    @Operation(summary = "Change automatic renewal and payment method")
    Subscriptions.View billing(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                               @Valid @RequestBody BillingPreferences request) {
        return subscriptions.preferences(owner(jwt), id, request.autoRenew(), request.paymentMethod());
    }

    @PostMapping("/{id}/renew")
    @Operation(summary = "Pay for another period using the saved payment method", responses = {
            @ApiResponse(responseCode = "402", description = "Payment declined",
                    content = @io.swagger.v3.oas.annotations.media.Content),
            @ApiResponse(responseCode = "409", description = "Paid period changed or subscription is cancelled",
                    content = @io.swagger.v3.oas.annotations.media.Content)})
    Subscriptions.View renew(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
                             @Valid @RequestBody Renewal request) {
        return subscriptions.renew(owner(jwt), id, request.expectedPeriodEnd());
    }

    @PostMapping("/{id}/cancel")
    @Operation(summary = "Cancel renewal and keep access until the paid period ends")
    Subscriptions.View cancel(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        return subscriptions.cancel(owner(jwt), id);
    }

    private static UUID owner(Jwt jwt) {
        return UUID.fromString(jwt.getSubject());
    }

    record Activation(
            @NotNull @Schema(example = "00000000-0000-4000-8000-000000000009") UUID planId,
            @NotNull @Schema(example = "false") Boolean autoRenew,
            @NotNull @Schema(example = "MOCK_APPROVE") PaymentMethod paymentMethod) {}

    record BillingPreferences(@NotNull @Schema(example = "false") Boolean autoRenew,
                              @NotNull @Schema(example = "MOCK_DECLINE") PaymentMethod paymentMethod) {}

    record Renewal(@NotNull @Schema(description = "Copy currentPeriodEnd from the latest subscription response")
                   Instant expectedPeriodEnd) {}
}
