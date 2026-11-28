package com.recurringflex.subscriptions;

import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.PAYMENT_REQUIRED;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class Subscriptions {
    private static final Logger log = LoggerFactory.getLogger(Subscriptions.class);
    private static final long AUTOMATIC_RENEWAL_LEAD_SECONDS = 2;
    private static final String SELECT_SUBSCRIPTION = """
            SELECT id, owner_id AS "ownerId", plan_id AS "planId", amount, currency,
                   billing_interval_seconds AS "billingIntervalSeconds", lifecycle_status AS "lifecycleStatus",
                   current_period_start AS "currentPeriodStart", current_period_end AS "currentPeriodEnd",
                   auto_renew AS "autoRenew", payment_method AS "paymentMethod", cancelled_at AS "cancelledAt",
                   next_billing_cycle AS "nextBillingCycle", pending_attempt_id AS "pendingAttemptId",
                   automatic_attempt_period_end AS "automaticAttemptPeriodEnd"
            FROM subscription
            """;
    private final JdbcClient db;
    private final TransactionTemplate transaction;
    private final PlanService plans;
    private final PaymentClient payments;
    private final Clock clock;

    Subscriptions(JdbcClient db, TransactionTemplate transaction, PlanService plans, PaymentClient payments,
                  Clock clock) {
        this.db = db;
        this.transaction = transaction;
        this.plans = plans;
        this.payments = payments;
        this.clock = clock;
    }

    View activate(UUID ownerId, UUID planId, boolean autoRenew, PaymentMethod method) {
        UUID attempt = transaction.execute(status -> {
            var plan = plans.find(planId, true);
            var existing = db.sql(SELECT_SUBSCRIPTION + "WHERE owner_id = ? AND plan_id = ? FOR UPDATE")
                    .params(ownerId, planId).query(Subscription.class).optional().orElse(null);
            if (existing != null) {
                if (existing.currentPeriodEnd() != null) {
                    throw new ResponseStatusException(CONFLICT, "A subscription already exists for this plan");
                }
                if (existing.pendingAttemptId() != null) {
                    return existing.pendingAttemptId();
                }
            }
            if (plan.retired()) {
                throw new ResponseStatusException(CONFLICT, "This plan is retired");
            }

            UUID id;
            if (existing == null) {
                id = UUID.randomUUID();
                db.sql("""
                        INSERT INTO subscription (id, owner_id, plan_id, amount, currency, billing_interval_seconds,
                                                  lifecycle_status, auto_renew, payment_method)
                        VALUES (?, ?, ?, ?, ?, ?, 'EXPIRED', ?, ?)
                        """).params(id, ownerId, planId, plan.amount(), plan.currency(), plan.billingIntervalSeconds(),
                        autoRenew, method.name()).update();
            } else {
                id = existing.id();
                savePreferences(id, autoRenew, method);
            }
            return reserve(id, method);
        });
        return requireApproval(attempt);
    }

    List<View> list(UUID ownerId) {
        OffsetDateTime now = databaseNow();
        return db.sql(SELECT_SUBSCRIPTION + """
                WHERE owner_id = ? AND current_period_end IS NOT NULL
                ORDER BY current_period_start DESC, id
                """).param(ownerId).query(Subscription.class).list().stream()
                .map(subscription -> subscription.view(now)).toList();
    }

    View get(UUID ownerId, UUID id) {
        return findOwned(ownerId, id, false).view(databaseNow());
    }

    View preferences(UUID ownerId, UUID id, boolean autoRenew, PaymentMethod paymentMethod) {
        return transaction.execute(status -> {
            var subscription = findOwned(ownerId, id, true);
            requireOpen(subscription);
            requireNoPendingPayment(subscription);
            savePreferences(id, autoRenew, paymentMethod);
            return find(id, false).view(databaseNow());
        });
    }

    View renew(UUID ownerId, UUID id, Instant expectedPeriodEnd) {
        UUID attempt = transaction.execute(status -> {
            var subscription = findOwned(ownerId, id, true);
            requireOpen(subscription);
            if (!expectedPeriodEnd.equals(subscription.currentPeriodEnd().toInstant())) {
                throw new ResponseStatusException(CONFLICT, "Paid period changed. Fetch the subscription again.");
            }
            if (subscription.pendingAttemptId() != null) {
                return subscription.pendingAttemptId();
            }
            return reserve(id, subscription.paymentMethod());
        });
        return requireApproval(attempt);
    }

    View cancel(UUID ownerId, UUID id) {
        return transaction.execute(status -> {
            var subscription = findOwned(ownerId, id, true);
            OffsetDateTime now = databaseNow();
            if (subscription.lifecycleStatus() != State.CANCELLED) {
                requireNoPendingPayment(subscription);
                db.sql("""
                        UPDATE subscription SET lifecycle_status = 'CANCELLED', auto_renew = FALSE, cancelled_at = ?
                        WHERE id = ?
                        """).params(now, id).update();
            }
            return find(id, false).view(now);
        });
    }

    @Scheduled(fixedDelayString = "${recurringflex.scheduler-delay-ms:1000}")
    void advanceDueSubscriptions() {
        OffsetDateTime now = databaseNow();
        var due = db.sql("""
                SELECT id FROM subscription
                WHERE pending_attempt_id IS NOT NULL
                   OR (lifecycle_status = 'ACTIVE' AND (current_period_end <= ?
                       OR (auto_renew = TRUE AND current_period_end <= ?
                           AND automatic_attempt_period_end IS DISTINCT FROM current_period_end)))
                """).params(now, now.plusSeconds(AUTOMATIC_RENEWAL_LEAD_SECONDS)).query(UUID.class).list();
        for (UUID id : due) {
            try {
                UUID pending = transaction.execute(status -> advance(id));
                if (pending != null) {
                    complete(pending);
                }
            } catch (ResponseStatusException exception) {
                if (exception.getStatusCode().equals(SERVICE_UNAVAILABLE)) {
                    log.debug("Payment service unavailable while processing subscription {}", id);
                } else {
                    log.error("Could not process subscription {}", id, exception);
                }
            } catch (RuntimeException exception) {
                log.error("Could not process subscription {}", id, exception);
            }
        }
    }

    // Called under the subscription row lock. Reserve before contacting a separate database.
    private UUID reserve(UUID id, PaymentMethod method) {
        UUID attempt = UUID.randomUUID();
        db.sql("""
                INSERT INTO billing_attempt (id, subscription_id, payment_method, outcome)
                VALUES (?, ?, ?, 'PENDING')
                """).params(attempt, id, method.name()).update();
        db.sql("UPDATE subscription SET pending_attempt_id = ? WHERE id = ?").params(attempt, id).update();
        return attempt;
    }

    private UUID advance(UUID id) {
        var subscription = find(id, true);
        if (subscription.pendingAttemptId() != null) {
            return subscription.pendingAttemptId();
        }
        if (subscription.lifecycleStatus() != State.ACTIVE) {
            return null;
        }

        OffsetDateTime now = databaseNow();
        OffsetDateTime end = subscription.currentPeriodEnd();
        if (subscription.autoRenew() && !now.plusSeconds(AUTOMATIC_RENEWAL_LEAD_SECONDS).isBefore(end)
                && !end.equals(subscription.automaticAttemptPeriodEnd())) {
            db.sql("UPDATE subscription SET automatic_attempt_period_end = ? WHERE id = ?")
                    .params(end, id).update();
            return reserve(id, subscription.paymentMethod());
        }
        if (!now.isBefore(end)) {
            db.sql("UPDATE subscription SET lifecycle_status = 'EXPIRED' WHERE id = ?").param(id).update();
        }
        return null;
    }

    private View requireApproval(UUID id) {
        var completed = complete(id);
        if (completed.outcome() == Outcome.DECLINED) {
            throw new ResponseStatusException(PAYMENT_REQUIRED, "Mock payment was declined");
        }
        return completed.view();
    }

    private Completed complete(UUID id) {
        var attempt = findAttempt(id);
        var subscription = find(attempt.subscriptionId(), false);
        if (!id.equals(subscription.pendingAttemptId())) {
            // The pending ID is cleared in the same commit that records the outcome.
            return new Completed(findAttempt(id).outcome(), subscription.view(databaseNow()));
        }

        // Payment deduplicates concurrent requests for the same subscription and billing cycle.
        var decision = payments.authorize(subscription.id(), subscription.nextBillingCycle(), subscription.amount(),
                subscription.currency(), attempt.paymentMethod());
        return transaction.execute(status -> settleAttempt(id, subscription.id(), decision));
    }

    private Completed settleAttempt(UUID id, UUID subscriptionId, PaymentClient.Decision decision) {
        var subscription = find(subscriptionId, true);
        var outcome = findAttempt(id).outcome();
        OffsetDateTime now = databaseNow();
        if (outcome != Outcome.PENDING) {
            return new Completed(outcome, subscription.view(now));
        }

        if (decision.approved()) {
            boolean stillPaid = subscription.isPaid(now);
            OffsetDateTime start = stillPaid ? subscription.currentPeriodStart() : now;
            OffsetDateTime end = (stillPaid ? subscription.currentPeriodEnd() : now)
                    .plusSeconds(subscription.billingIntervalSeconds());
            db.sql("""
                    UPDATE subscription SET lifecycle_status = 'ACTIVE', current_period_start = ?,
                        current_period_end = ?, next_billing_cycle = ?, pending_attempt_id = NULL
                    WHERE id = ?
                    """).params(start, end, subscription.nextBillingCycle() + 1, subscriptionId).update();
            outcome = Outcome.APPROVED;
        } else {
            db.sql("""
                    UPDATE subscription SET lifecycle_status = ?, pending_attempt_id = NULL WHERE id = ?
                    """).params(subscription.effectiveState(now).name(), subscriptionId).update();
            outcome = Outcome.DECLINED;
        }
        db.sql("UPDATE billing_attempt SET outcome = ?, authorization_id = ? WHERE id = ?")
                .params(outcome.name(), decision.authorizationId(), id).update();
        return new Completed(outcome, find(subscriptionId, false).view(now));
    }

    private Attempt findAttempt(UUID id) {
        return db.sql("""
                SELECT subscription_id AS "subscriptionId", payment_method AS "paymentMethod", outcome
                FROM billing_attempt WHERE id = ?
                """)
                .param(id).query(Attempt.class).single();
    }

    private Subscription find(UUID id, boolean lock) {
        String sql = SELECT_SUBSCRIPTION + "WHERE id = ?" + (lock ? " FOR UPDATE" : "");
        return db.sql(sql).param(id).query(Subscription.class).single();
    }

    private Subscription findOwned(UUID ownerId, UUID id, boolean lock) {
        String sql = SELECT_SUBSCRIPTION + "WHERE id = ? AND owner_id = ? AND current_period_end IS NOT NULL"
                + (lock ? " FOR UPDATE" : "");
        return db.sql(sql).params(id, ownerId).query(Subscription.class).optional()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "Subscription not found"));
    }

    private OffsetDateTime databaseNow() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    private void savePreferences(UUID id, boolean autoRenew, PaymentMethod method) {
        db.sql("UPDATE subscription SET auto_renew = ?, payment_method = ? WHERE id = ?")
                .params(autoRenew, method.name(), id).update();
    }

    private static void requireOpen(Subscription subscription) {
        if (subscription.lifecycleStatus() == State.CANCELLED) {
            throw new ResponseStatusException(CONFLICT, "This subscription is cancelled");
        }
    }

    private static void requireNoPendingPayment(Subscription subscription) {
        if (subscription.pendingAttemptId() != null) {
            throw new ResponseStatusException(CONFLICT, "A payment is in progress. Try again shortly.");
        }
    }

    enum State { ACTIVE, EXPIRED, CANCELLED }
    enum PaymentMethod { MOCK_APPROVE, MOCK_DECLINE }
    enum Outcome { PENDING, APPROVED, DECLINED }

    record Attempt(UUID subscriptionId, PaymentMethod paymentMethod, Outcome outcome) {}
    record Completed(Outcome outcome, View view) {}

    record View(UUID id, UUID planId, State status, Instant currentPeriodStart, Instant currentPeriodEnd,
                boolean accessActive, boolean autoRenew, PaymentMethod paymentMethod, Instant cancelledAt) {}

    record Subscription(UUID id, UUID ownerId, UUID planId, BigDecimal amount, String currency,
                        int billingIntervalSeconds, State lifecycleStatus, OffsetDateTime currentPeriodStart,
                        OffsetDateTime currentPeriodEnd, boolean autoRenew, PaymentMethod paymentMethod,
                        OffsetDateTime cancelledAt, int nextBillingCycle, UUID pendingAttemptId,
                        OffsetDateTime automaticAttemptPeriodEnd) {
        State effectiveState(OffsetDateTime now) {
            if (lifecycleStatus == State.CANCELLED) {
                return State.CANCELLED;
            }
            return isPaid(now) ? State.ACTIVE : State.EXPIRED;
        }

        View view(OffsetDateTime now) {
            return new View(id, planId, effectiveState(now), asInstant(currentPeriodStart),
                    asInstant(currentPeriodEnd), isPaid(now), autoRenew, paymentMethod, asInstant(cancelledAt));
        }

        private static Instant asInstant(OffsetDateTime value) {
            return value == null ? null : value.toInstant();
        }

        private boolean isPaid(OffsetDateTime now) {
            return currentPeriodEnd != null && now.isBefore(currentPeriodEnd);
        }
    }
}
