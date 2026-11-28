package com.bhagwat.scm.paymentService.readmodel;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;

/**
 * Inserts outbox rows through the transaction's own JDBC connection (JpaTransactionManager exposes it to
 * JdbcTemplate), so the row commits or rolls back together with the business change.
 */
@Component
public class OutboxWriter {

    static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final JdbcTemplate jdbc;

    public OutboxWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void write(PaymentOutbox.Aggregate type, String id, PaymentOutbox.Change change, Object state) {
        String payload;
        try {
            payload = state == null ? null : JSON.writeValueAsString(state);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialise " + type + " " + id + " for the read model", e);
        }
        jdbc.update("INSERT INTO payment_outbox (aggregate_type, aggregate_id, change_type, payload, created_at, attempts) "
                        + "VALUES (?, ?, ?, ?, ?, 0)",
                type.name(), id, change.name(), payload, Timestamp.from(Instant.now()));
    }
}
