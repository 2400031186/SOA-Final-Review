package com.recurringflex.subscriptions;

import com.recurringflex.subscriptions.Subscriptions.PaymentMethod;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

@FunctionalInterface
interface PaymentClient {
    Decision authorize(UUID subscriptionId, int billingCycle, BigDecimal amount, String currency, PaymentMethod method);

    record Authorization(UUID subscriptionId, int billingCycle, BigDecimal amount, String currency,
                         PaymentMethod paymentMethod) {}
    record Decision(boolean approved, UUID authorizationId) {}
}

@Configuration
class BillingConfiguration {
    @Bean
    Clock billingClock() {
        return Clock.systemUTC();
    }

    @Bean
    @LoadBalanced
    RestClient.Builder billingRestClientBuilder() {
        var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(Duration.ofSeconds(2));
        requests.setReadTimeout(Duration.ofSeconds(3));
        return RestClient.builder().requestFactory(requests);
    }

    @Bean
    PaymentClient paymentClient(@LoadBalanced RestClient.Builder builder,
                                @Value("${recurringflex.payment-secret}") String secret) {
        if (secret.length() < 32) {
            throw new IllegalArgumentException("RF_PAYMENT_SECRET must be at least 32 characters");
        }
        var client = builder.baseUrl("http://mock-payment-service")
                .defaultHeader("X-Internal-Token", secret).build();
        return (id, cycle, amount, currency, method) -> {
            try {
                var decision = client.post().uri("/internal/payments/authorize")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(new PaymentClient.Authorization(id, cycle, amount, currency, method))
                        .retrieve().body(PaymentClient.Decision.class);
                if (decision == null || decision.approved() != (decision.authorizationId() != null)) {
                    throw new RestClientException("Invalid authorization response");
                }
                return decision;
            } catch (RestClientException | IllegalStateException exception) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "Payment outcome is pending. Try again shortly.", exception);
            }
        };
    }
}
