package com.bhagwat.scm.paymentService.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Kafka event outbox (FINANCE-CONTRACTS v1 §1). Rows are inserted in the same DB transaction as the business
 * change (see outbox.EventOutbox) and relayed to Kafka after commit by outbox.EventOutboxRelay.
 * Separate from payment_outbox, which feeds the Mongo read views.
 */
@Entity
@Table(name = "event_outbox",
        uniqueConstraints = @UniqueConstraint(name = "uq_event_outbox_topic_event", columnNames = {"topic", "event_id"}),
        indexes = @Index(name = "idx_event_outbox_unsent", columnList = "sent_at,id"))
@Getter
@NoArgsConstructor
public class EventOutboxRow {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "event_id", nullable = false, length = 150)
    private String eventId;
    @Column(nullable = false, length = 200)
    private String topic;
    @Column(name = "message_key", length = 200)
    private String messageKey;
    @Column(name = "event_type", length = 60)
    private String eventType;
    @Column(nullable = false, columnDefinition = "text")
    private String payload;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "sent_at")
    private Instant sentAt;
    @Column(nullable = false)
    private int attempts;
    @Column(name = "last_error", length = 500)
    private String lastError;
}
