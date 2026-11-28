package com.recurringflex.subscriptions;

import static com.recurringflex.subscriptions.Subscriptions.PaymentMethod.MOCK_APPROVE;
import static com.recurringflex.subscriptions.Subscriptions.PaymentMethod.MOCK_DECLINE;
import static com.recurringflex.subscriptions.Subscriptions.State.ACTIVE;
import static com.recurringflex.subscriptions.Subscriptions.State.CANCELLED;
import static com.recurringflex.subscriptions.Subscriptions.State.EXPIRED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.HttpStatus.PAYMENT_REQUIRED;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

class SubscriptionsTest {
    private final UUID owner = UUID.randomUUID();
    private final MutableClock clock = new MutableClock();
    private final ConcurrentHashMap<String, UUID> approvals = new ConcurrentHashMap<>();
    private final AtomicBoolean loseReply = new AtomicBoolean();
    private final AtomicReference<Consumer<UUID>> beforePayment = new AtomicReference<>(ignored -> {});
    private EmbeddedDatabase database;
    private Subscriptions subscriptions;
    private UUID planId;

    @BeforeEach
    void setUp() {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                .addScript("schema.sql").build();
        var jdbc = JdbcClient.create(database);
        var plans = new PlanService(jdbc);
        planId = plans.create("Test plan", "A 15-second test interval", new BigDecimal("1.00"), "USD", 15).id();
        var transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
        subscriptions = new Subscriptions(jdbc, transaction, plans, (id, cycle, amount, currency, method) -> {
            beforePayment.get().accept(id);
            var key = id + ":" + cycle;
            if (method == MOCK_APPROVE) {
                var authorizationId = approvals.computeIfAbsent(key, ignored -> UUID.randomUUID());
                if (loseReply.getAndSet(false)) {
                    throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Simulated lost payment response");
                }
                return new PaymentClient.Decision(true, authorizationId);
            }
            return new PaymentClient.Decision(false, null);
        }, clock);
    }

    @AfterEach
    void tearDown() {
        database.shutdown();
    }

    @Test
    void activationAuthorizesPaymentAndGrantsAccessOnlyToTheOwner() {
        var view = subscriptions.activate(owner, planId, false, MOCK_APPROVE);
        assertThat(view.status()).isEqualTo(ACTIVE);
        assertThat(view.accessActive()).isTrue();
        assertThat(view.currentPeriodStart()).isEqualTo(clock.instant());
        assertThat(view.currentPeriodEnd()).isEqualTo(clock.instant().plusSeconds(15));
        assertThat(approvals).hasSize(1);
        assertThat(subscriptions.list(owner)).containsExactly(view);
        assertThatThrownBy(() -> subscriptions.get(UUID.randomUUID(), view.id()))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(NOT_FOUND));
    }

    @Test
    void declineGrantsNoSubscriptionAndActivationCanBeRetried() {
        assertThatThrownBy(() -> subscriptions.activate(owner, planId, false, MOCK_DECLINE))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(PAYMENT_REQUIRED));
        assertThat(subscriptions.list(owner)).isEmpty();
        assertThat(approvals).isEmpty();
        assertThat(subscriptions.activate(owner, planId, false, MOCK_APPROVE).status()).isEqualTo(ACTIVE);
    }

    @Test
    void earlyRenewalAddsOneIntervalAndRejectsStaleRetry() {
        var activated = subscriptions.activate(owner, planId, false, MOCK_APPROVE);
        clock.advance(5);
        var renewed = subscriptions.renew(owner, activated.id(), activated.currentPeriodEnd());
        assertThat(renewed.currentPeriodStart()).isEqualTo(activated.currentPeriodStart());
        assertThat(renewed.currentPeriodEnd()).isEqualTo(activated.currentPeriodEnd().plusSeconds(15));
        assertThatThrownBy(() -> subscriptions.renew(owner, activated.id(), activated.currentPeriodEnd()))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(CONFLICT));
        assertThat(approvals).hasSize(2);
    }

    @Test
    void earlyDeclineKeepsAccessUntilPaidThroughAndThenExpires() {
        var activated = subscriptions.activate(owner, planId, true, MOCK_APPROVE);
        subscriptions.preferences(owner, activated.id(), true, MOCK_DECLINE);
        clock.advance(5);
        assertThatThrownBy(() -> subscriptions.renew(owner, activated.id(), activated.currentPeriodEnd()))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(PAYMENT_REQUIRED));
        var stillActive = subscriptions.get(owner, activated.id());
        assertThat(stillActive.status()).isEqualTo(ACTIVE);
        assertThat(stillActive.currentPeriodEnd()).isEqualTo(activated.currentPeriodEnd());
        clock.advance(10);
        subscriptions.advanceDueSubscriptions();
        var expired = subscriptions.get(owner, activated.id());
        assertThat(expired.status()).isEqualTo(EXPIRED);
        assertThat(expired.accessActive()).isFalse();
        assertThat(expired.currentPeriodEnd()).isEqualTo(activated.currentPeriodEnd());
        assertThat(approvals).hasSize(1);
    }

    @Test
    void schedulerRenewsEligibleSubscriptionsAndExpiresOptedOutSubscriptions() {
        var eligible = subscriptions.activate(owner, planId, true, MOCK_APPROVE);
        var secondOwner = UUID.randomUUID();
        var optedOut = subscriptions.activate(secondOwner, planId, false, MOCK_APPROVE);
        clock.advance(12);
        subscriptions.advanceDueSubscriptions();
        assertThat(subscriptions.get(owner, eligible.id())).isEqualTo(eligible);

        clock.advance(1);
        subscriptions.advanceDueSubscriptions();
        var renewed = subscriptions.get(owner, eligible.id());
        assertThat(renewed.status()).isEqualTo(ACTIVE);
        assertThat(renewed.currentPeriodStart()).isEqualTo(eligible.currentPeriodStart());
        assertThat(renewed.currentPeriodEnd()).isEqualTo(eligible.currentPeriodEnd().plusSeconds(15));

        clock.advance(2);
        subscriptions.advanceDueSubscriptions();
        assertThat(subscriptions.get(owner, eligible.id())).isEqualTo(renewed);
        assertThat(subscriptions.get(secondOwner, optedOut.id()).status()).isEqualTo(EXPIRED);
        assertThat(approvals).hasSize(3);
    }

    @Test
    void declinedAutomaticRenewalLeavesAccessActiveUntilExpiryAndIsNotRepeated() {
        var activated = subscriptions.activate(owner, planId, true, MOCK_APPROVE);
        subscriptions.preferences(owner, activated.id(), true, MOCK_DECLINE);
        var paymentCalls = new AtomicInteger();
        beforePayment.set(id -> paymentCalls.incrementAndGet());

        clock.advance(13);
        subscriptions.advanceDueSubscriptions();
        subscriptions.advanceDueSubscriptions();
        var stillPaid = subscriptions.get(owner, activated.id());
        assertThat(stillPaid.currentPeriodEnd()).isEqualTo(activated.currentPeriodEnd());
        assertThat(stillPaid.accessActive()).isTrue();

        clock.advance(2);
        subscriptions.advanceDueSubscriptions();
        var expired = subscriptions.get(owner, activated.id());
        assertThat(expired.status()).isEqualTo(EXPIRED);
        assertThat(expired.accessActive()).isFalse();
        assertThat(paymentCalls.get()).isEqualTo(1);
    }

    @Test
    void paidAccessAndPendingConflictAreAvailableWhilePaymentIsInFlight() throws Exception {
        var activated = subscriptions.activate(owner, planId, false, MOCK_APPROVE);
        var paymentStarted = new CountDownLatch(1);
        var releasePayment = new CompletableFuture<Void>();
        beforePayment.set(id -> {
            paymentStarted.countDown();
            releasePayment.orTimeout(10, TimeUnit.SECONDS).join();
        });

        try (var threads = Executors.newFixedThreadPool(2)) {
            var renewal = threads.submit(() -> subscriptions.renew(owner, activated.id(), activated.currentPeriodEnd()));
            try {
                assertThat(paymentStarted.await(5, TimeUnit.SECONDS)).isTrue();
                var read = threads.submit(() -> subscriptions.get(owner, activated.id()));
                assertThat(read.get(2, TimeUnit.SECONDS)).isEqualTo(activated);
                var change = threads.submit(() ->
                        assertThatThrownBy(() -> subscriptions.preferences(owner, activated.id(), true, MOCK_DECLINE))
                                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                                        assertThat(error.getStatusCode()).isEqualTo(CONFLICT)));
                change.get(2, TimeUnit.SECONDS);
            } finally {
                releasePayment.complete(null);
            }
            assertThat(renewal.get(5, TimeUnit.SECONDS).currentPeriodEnd())
                    .isEqualTo(activated.currentPeriodEnd().plusSeconds(15));
        }
    }

    @Test
    void cancellationDisablesRenewalsAndAccessEndsAtThePaidBoundary() {
        var activated = subscriptions.activate(owner, planId, true, MOCK_APPROVE);
        var cancelled = subscriptions.cancel(owner, activated.id());
        assertThat(cancelled.status()).isEqualTo(CANCELLED);
        assertThat(cancelled.autoRenew()).isFalse();
        assertThat(cancelled.accessActive()).isTrue();
        assertThat(cancelled.currentPeriodEnd()).isEqualTo(activated.currentPeriodEnd());
        clock.advance(15);
        subscriptions.advanceDueSubscriptions();
        var ended = subscriptions.get(owner, activated.id());
        assertThat(ended.status()).isEqualTo(CANCELLED);
        assertThat(ended.accessActive()).isFalse();
        assertThatThrownBy(() -> subscriptions.renew(owner, activated.id(), ended.currentPeriodEnd()))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(CONFLICT));
        assertThat(approvals).hasSize(1);
    }

    @Test
    void pendingApprovalIsRecoveredAfterALostReply() {
        loseReply.set(true);
        assertThatThrownBy(() -> subscriptions.activate(owner, planId, false, MOCK_APPROVE))
                .isInstanceOfSatisfying(ResponseStatusException.class, error ->
                        assertThat(error.getStatusCode()).isEqualTo(SERVICE_UNAVAILABLE));
        assertThat(subscriptions.list(owner)).isEmpty();
        subscriptions.advanceDueSubscriptions();
        assertThat(subscriptions.list(owner)).singleElement().satisfies(view ->
                assertThat(view.status()).isEqualTo(ACTIVE));
        assertThat(approvals).hasSize(1);
    }

    @Test
    void concurrentRenewalsForTheSamePaidThroughDateGrantOneInterval() throws Exception {
        var activated = subscriptions.activate(owner, planId, false, MOCK_APPROVE);
        var start = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> renewAtSameTime(start, activated));
            var second = threads.submit(() -> renewAtSameTime(start, activated));
            start.countDown();
            assertThat(first.get(10, TimeUnit.SECONDS) || second.get(10, TimeUnit.SECONDS)).isTrue();
            second.get(10, TimeUnit.SECONDS);
        }
        assertThat(subscriptions.get(owner, activated.id()).currentPeriodEnd())
                .isEqualTo(activated.currentPeriodEnd().plusSeconds(15));
        assertThat(approvals).hasSize(2);
    }

    private boolean renewAtSameTime(CountDownLatch start, Subscriptions.View view) throws InterruptedException {
        start.await();
        try {
            subscriptions.renew(owner, view.id(), view.currentPeriodEnd());
            return true;
        } catch (ResponseStatusException exception) {
            assertThat(exception.getStatusCode()).isEqualTo(CONFLICT);
            return false;
        }
    }

    private static class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-01-01T00:00:00Z");

        void advance(int seconds) {
            now = now.plusSeconds(seconds);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            if (!zone.equals(ZoneOffset.UTC)) {
                throw new UnsupportedOperationException("Test clock uses UTC");
            }
            return this;
        }
    }
}
