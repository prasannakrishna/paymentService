package com.bhagwat.scm.paymentService.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.support.JacksonUtils;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;

/**
 * Writes Kafka events to the {@code event_outbox} table through the current transaction's JDBC connection, so the
 * event commits or rolls back with the business change. Never sends to Kafka itself.
 *
 * Enqueue is idempotent per (topic, eventId): a second write of the same fact is ignored.
 */
@Component
public class EventOutbox {

    /**
     * Same ObjectMapper configuration as spring-kafka's JsonSerializer (the serializer the service used before),
     * so topics consumed with JsonSerde keep the exact JSON shape.
     */
    public static final ObjectMapper JSON = JacksonUtils.enhancedObjectMapper();

    private final JdbcTemplate jdbc;

    public EventOutbox(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** @return true if a new row was queued, false if this (topic, eventId) was already queued */
    public boolean enqueue(String topic, String key, String eventId, String eventType, Object payload) {
        String json;
        try {
            json = payload instanceof String s ? s : JSON.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialise event " + eventId + " for " + topic, e);
        }
        int n = jdbc.update("INSERT INTO event_outbox (event_id, topic, message_key, event_type, payload, created_at, attempts) "
                        + "VALUES (?, ?, ?, ?, ?, ?, 0) ON CONFLICT (topic, event_id) DO NOTHING",
                eventId, topic, key, eventType, json, Timestamp.from(Instant.now()));
        return n > 0;
    }
}
