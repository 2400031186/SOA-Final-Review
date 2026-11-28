package com.recurringflex.payment;

import static com.recurringflex.payment.Authorizations.PaymentMethod.MOCK_APPROVE;
import static com.recurringflex.payment.Authorizations.PaymentMethod.MOCK_DECLINE;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.transaction.support.TransactionTemplate;

class AuthorizationsTest {
    private static final BigDecimal AMOUNT = new BigDecimal("1.00");
    private final UUID subscriptionId = UUID.randomUUID();
    private EmbeddedDatabase database;
    private JdbcClient jdbc;
    private TransactionTemplate transaction;
    private Authorizations payments;

    @BeforeEach
    void setUp() {
        database = new EmbeddedDatabaseBuilder().setType(EmbeddedDatabaseType.H2)
                .setName("payment-" + UUID.randomUUID() + ";MODE=PostgreSQL")
                .addScript("schema.sql").build();
        jdbc = JdbcClient.create(database);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(database));
        payments = new Authorizations(jdbc);
    }

    @AfterEach
    void tearDown() {
        database.shutdown();
    }

    @Test
    void declineCanBeRetriedAndAnApprovalIsThenReplayed() {
        assertThat(authorize(MOCK_DECLINE).approved()).isFalse();
        var approved = authorize(MOCK_APPROVE);
        assertThat(approved.approved()).isTrue();
        assertThat(approved.authorizationId()).isNotNull();
        assertThat(authorize(MOCK_APPROVE)).isEqualTo(approved);
        assertThat(authorize(MOCK_DECLINE)).isEqualTo(approved);
    }

    @Test
    void concurrentApprovalRequestsShareOnePersistentAuthorization() throws Exception {
        var start = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> { start.await(); return authorize(MOCK_APPROVE); });
            var second = threads.submit(() -> { start.await(); return authorize(MOCK_APPROVE); });
            start.countDown();
            var result = first.get(10, TimeUnit.SECONDS);
            assertThat(result.approved()).isTrue();
            assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo(result);
            assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_authorization WHERE authorization_id IS NOT NULL")
                    .query(Integer.class).single()).isEqualTo(1);
        }
    }

    private Authorizations.Decision authorize(Authorizations.PaymentMethod method) {
        return transaction.execute(status -> payments.authorize(subscriptionId, 0, AMOUNT, "USD", method));
    }
}
