package com.recurringflex.subscriptions;

import java.util.UUID;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "recurringflex.demo-plan", havingValue = "true")
class DemoPlan implements ApplicationRunner {
    private static final UUID ID = UUID.fromString("00000000-0000-4000-8000-000000000009");
    private final JdbcClient db;

    DemoPlan(JdbcClient db) {
        this.db = db;
    }

    @Override
    public void run(ApplicationArguments arguments) {
        db.sql("""
                INSERT INTO plan (id, name, description, amount, currency, billing_interval_seconds)
                SELECT ?, 'Quick Lifecycle Demo', 'A 15-second interval for exercising scheduled billing', 1.00, 'USD', 15
                WHERE NOT EXISTS (SELECT 1 FROM plan WHERE id = ?)
                """).params(ID, ID).update();
    }
}
