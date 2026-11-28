package com.recurringflex.payment;

import java.math.BigDecimal;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class Authorizations {
    private final JdbcClient db;

    Authorizations(JdbcClient db) {
        this.db = db;
    }

    @Transactional
    Decision authorize(UUID subscriptionId, int cycle, BigDecimal amount, String currency, PaymentMethod method) {
        db.sql("""
                INSERT INTO billing_authorization (subscription_id, billing_cycle, amount, currency)
                VALUES (?, ?, ?, ?)
                ON CONFLICT DO NOTHING
                """).params(subscriptionId, cycle, amount, currency).update();

        var billing = db.sql("""
                SELECT amount, currency, authorization_id AS "authorizationId"
                FROM billing_authorization WHERE subscription_id = ? AND billing_cycle = ? FOR UPDATE
                """).params(subscriptionId, cycle).query(Billing.class).single();
        if (billing.amount().compareTo(amount) != 0 || !billing.currency().equals(currency)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Billing cycle amount or currency differs");
        }
        if (billing.authorizationId() != null) {
            return new Decision(true, billing.authorizationId());
        }
        if (method == PaymentMethod.MOCK_DECLINE) {
            return new Decision(false, null);
        }
        var authorizationId = UUID.randomUUID();
        db.sql("""
                UPDATE billing_authorization SET authorization_id = ?
                WHERE subscription_id = ? AND billing_cycle = ?
                """).params(authorizationId, subscriptionId, cycle).update();
        return new Decision(true, authorizationId);
    }

    enum PaymentMethod { MOCK_APPROVE, MOCK_DECLINE }

    record Decision(boolean approved, UUID authorizationId) {}
    record Billing(BigDecimal amount, String currency, UUID authorizationId) {}
}
