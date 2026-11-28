package com.recurringflex.subscriptions;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/plans")
@SecurityRequirement(name = "bearerAuth")
class PlanApi {
    private final PlanService plans;

    PlanApi(PlanService plans) {
        this.plans = plans;
    }

    @GetMapping
    @Operation(summary = "Browse available plans")
    List<PlanService.Plan> browse() {
        return plans.availablePlans();
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Create a plan as administrator")
    PlanService.Plan create(@Valid @RequestBody PlanInput request) {
        return plans.create(request.name(), request.description(), request.amount(), request.currency(),
                request.billingIntervalSeconds());
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Update a plan as administrator")
    PlanService.Plan update(@PathVariable UUID id, @Valid @RequestBody PlanInput request) {
        return plans.update(id, request.name(), request.description(), request.amount(), request.currency(),
                request.billingIntervalSeconds());
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Retire a plan as administrator")
    PlanService.Plan retire(@PathVariable UUID id) {
        return plans.retire(id);
    }

    record PlanInput(
            @NotBlank @Size(max = 100) @Schema(example = "Walkthrough Monthly") String name,
            @NotBlank @Size(max = 500) @Schema(example = "A sample plan for the Swagger walkthrough") String description,
            @NotNull @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) @Schema(example = "9.99") BigDecimal amount,
            @NotNull @Pattern(regexp = "USD|EUR|INR") @Schema(allowableValues = {"USD", "EUR", "INR"}, example = "USD")
            String currency,
            @NotNull @Min(5) @Max(31_536_000) @Schema(example = "2592000") Integer billingIntervalSeconds) {}
}
