package com.recurringflex.subscriptions;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class PlanService {
    private static final String SELECT_PLAN = """
            SELECT id, name, description, amount, currency, billing_interval_seconds AS "billingIntervalSeconds", retired
            FROM plan
            """;
    private final JdbcClient db;

    PlanService(JdbcClient db) {
        this.db = db;
    }

    List<Plan> availablePlans() {
        return db.sql(SELECT_PLAN + "WHERE retired = FALSE ORDER BY name, id").query(Plan.class).list();
    }

    Plan create(String name, String description, BigDecimal amount, String currency, int seconds) {
        var id = UUID.randomUUID();
        db.sql("""
                INSERT INTO plan (id, name, description, amount, currency, billing_interval_seconds)
                VALUES (?, ?, ?, ?, ?, ?)
                """).params(id, name.strip(), description.strip(), amount, currency, seconds).update();
        return find(id, false);
    }

    Plan update(UUID id, String name, String description, BigDecimal amount, String currency, int seconds) {
        int updated = db.sql("""
                UPDATE plan SET name = ?, description = ?, amount = ?, currency = ?, billing_interval_seconds = ?
                WHERE id = ? AND retired = FALSE
                """).params(name.strip(), description.strip(), amount, currency, seconds, id).update();
        if (updated == 0) {
            find(id, false);
            throw new ResponseStatusException(HttpStatus.CONFLICT, "A retired plan cannot be edited");
        }
        return find(id, false);
    }

    Plan retire(UUID id) {
        db.sql("UPDATE plan SET retired = TRUE WHERE id = ?").param(id).update();
        return find(id, false);
    }

    Plan find(UUID id, boolean lock) {
        String query = SELECT_PLAN + "WHERE id = ?" + (lock ? " FOR UPDATE" : "");
        return db.sql(query).param(id).query(Plan.class).optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Plan not found"));
    }

    record Plan(UUID id, String name, String description, BigDecimal amount, String currency,
                int billingIntervalSeconds, boolean retired) {}
}
