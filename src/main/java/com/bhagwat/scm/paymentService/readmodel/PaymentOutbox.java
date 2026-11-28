package com.bhagwat.scm.paymentService.readmodel;

import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/**
 * Change written in the same Postgres transaction as the wallet / transfer / ledger row it describes.
 * {@link ReadModelProjector} copies it to the MongoDB read model and stamps {@code publishedAt}.
 * The payload is the full row state, so applying an entry twice changes nothing.
 */
@Entity
@Table(name = "payment_outbox", indexes = @Index(name = "idx_outbox_unpublished", columnList = "published_at, id"))
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class PaymentOutbox {

    public enum Aggregate { INDIVIDUAL_WALLET, ENTERPRISE_WALLET, WALLET_TRANSFER, WALLET_TRANSACTION, PURGE }
    public enum Change { UPSERT, DELETE }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(name = "aggregate_type", nullable = false, length = 30)
    private Aggregate aggregateType;

    @Column(name = "aggregate_id", nullable = false, length = 64)
    private String aggregateId;

    @Enumerated(EnumType.STRING)
    @Column(name = "change_type", nullable = false, length = 10)
    private Change changeType;

    @Column(name = "payload", columnDefinition = "TEXT")
    private String payload;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "last_error", length = 500)
    private String lastError;
}
