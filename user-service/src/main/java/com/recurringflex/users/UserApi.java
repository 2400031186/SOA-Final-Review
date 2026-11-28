package com.recurringflex.users;

import com.recurringflex.support.PublicOpenApi;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.models.OpenAPI;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
class UserApi {
    private final Accounts accounts;

    UserApi(Accounts accounts) {
        this.accounts = accounts;
    }

    @Bean
    OpenAPI userOpenApi() {
        return PublicOpenApi.forService("RecurringFlex Users", "Register, sign in, and read your profile.");
    }

    @PostMapping("/api/auth/register")
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "Register a regular user")
    Accounts.Profile register(@Valid @RequestBody Registration request) {
        return accounts.register(request.email(), request.displayName(), request.password());
    }

    @PostMapping("/api/auth/login")
    @Operation(summary = "Get a JWT for a user or administrator")
    Accounts.Token login(@Valid @RequestBody Credentials request) {
        return accounts.login(request.email(), request.password());
    }

    @GetMapping("/api/users/me")
    @Operation(summary = "Read your profile", security = @SecurityRequirement(name = "bearerAuth"))
    Accounts.Profile profile(@AuthenticationPrincipal Jwt jwt) {
        return accounts.profile(UUID.fromString(jwt.getSubject()));
    }

    record Registration(
            @Email @NotBlank @Size(max = 254) @Schema(example = "sam@example.test") String email,
            @NotBlank @Size(max = 100) @Schema(example = "Sam") String displayName,
            @NotBlank @Size(min = 12, max = 72)
            @Schema(accessMode = Schema.AccessMode.WRITE_ONLY, example = "LocalDemoPass-123") String password) {}

    record Credentials(
            @Email @NotBlank @Size(max = 254) @Schema(example = "sam@example.test") String email,
            @NotBlank @Size(max = 72)
            @Schema(accessMode = Schema.AccessMode.WRITE_ONLY, example = "LocalDemoPass-123") String password) {}
}
