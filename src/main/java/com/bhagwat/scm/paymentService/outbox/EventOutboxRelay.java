package com.bhagwat.scm.paymentService.outbox;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Relays {@code event_outbox} rows to Kafka.
 *
 * Each batch runs in one DB transaction: rows are locked with FOR UPDATE SKIP LOCKED (several instances can run
 * the relay), sent in id order, and marked sent only after the broker acknowledged. On the first failure the
 * batch stops (keeps per-topic order), the failure is recorded on the row and the row is retried on the next
 * tick. Delivery is at-least-once; consumers dedupe on eventId.
 */
@Slf4j
@Component
public class EventOutboxRelay {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OutboxSender sender;
    private final int batchSize;
    private final boolean enabled;

    public EventOutboxRelay(JdbcTemplate jdbc, TransactionTemplate tx, OutboxSender sender,
                            @Value("${payment.event-outbox.batch-size:100}") int batchSize,
                            @Value("${payment.event-outbox.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.sender = sender;
        this.batchSize = batchSize;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString = "${payment.event-outbox.poll-ms:1000}")
    public void tick() {
        if (!enabled) return;
        try {
            while (relayBatch() == batchSize) { /* drain */ }
        } catch (Exception e) {
            log.error("event_outbox relay tick failed: {}", e.getMessage(), e);
        }
    }

    /** @return number of rows fetched in this batch (sent or not) */
    public int relayBatch() {
        Integer fetched = tx.execute(status -> {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT id, topic, message_key, payload FROM event_outbox WHERE sent_at IS NULL "
                            + "ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED", batchSize);
            for (Map<String, Object> row : rows) {
                long id = ((Number) row.get("id")).longValue();
                try {
                    sender.send((String) row.get("topic"), (String) row.get("message_key"), (String) row.get("payload"));
                    jdbc.update("UPDATE event_outbox SET sent_at = ?, attempts = attempts + 1, last_error = NULL WHERE id = ?",
                            Timestamp.from(Instant.now()), id);
                } catch (Exception e) {
                    String msg = String.valueOf(e.getMessage());
                    jdbc.update("UPDATE event_outbox SET attempts = attempts + 1, last_error = ? WHERE id = ?",
                            msg.length() > 480 ? msg.substring(0, 480) : msg, id);
                    log.warn("event_outbox send failed (will retry): id={} topic={}: {}", id, row.get("topic"), msg);
                    return -1 - rows.size(); // stop the batch; encode "failed" so the caller does not spin
                }
            }
            return rows.size();
        });
        return fetched == null || fetched < 0 ? 0 : fetched;
    }
}
