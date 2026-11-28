package com.bhagwat.scm.paymentService.readmodel;

import com.bhagwat.scm.paymentService.readmodel.Views.WalletTransactionView;
import com.bhagwat.scm.paymentService.readmodel.Views.WalletTransferView;
import com.bhagwat.scm.paymentService.readmodel.Views.WalletView;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Copies outbox entries to MongoDB in id order. Rows are claimed with FOR UPDATE SKIP LOCKED, so several
 * instances can run without applying the same row twice at the same time. Wallets and transfers carry the
 * JPA @Version and an older state never replaces a newer one, so retries and re-projection are safe.
 * A row that fails stays unpublished and is retried on the next tick; later rows keep flowing.
 */
@Component
@Slf4j
public class ReadModelProjector {

    static final ObjectMapper JSON = OutboxWriter.JSON.copy()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private final JdbcTemplate jdbc;
    private final MongoTemplate mongo;
    private final TransactionTemplate tx;
    private final int batchSize;
    private final boolean enabled;

    public ReadModelProjector(JdbcTemplate jdbc, MongoTemplate mongo, TransactionTemplate tx,
                              @Value("${payment.read-model.batch-size:500}") int batchSize,
                              @Value("${payment.read-model.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.mongo = mongo;
        this.tx = tx;
        this.batchSize = batchSize;
        this.enabled = enabled;
    }

    record Row(long id, PaymentOutbox.Aggregate type, String aggregateId, PaymentOutbox.Change change, String payload) { }

    @Scheduled(fixedDelayString = "${payment.read-model.poll-ms:250}")
    public void poll() {
        if (!enabled) return;
        int n;
        do {
            Integer done = tx.execute(s -> projectBatch());
            n = done == null ? 0 : done;
        } while (n == batchSize);
    }

    /** @return number of rows claimed. */
    int projectBatch() {
        List<Row> rows = jdbc.query(
                "SELECT id, aggregate_type, aggregate_id, change_type, payload FROM payment_outbox "
                        + "WHERE published_at IS NULL ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, i) -> new Row(rs.getLong(1), PaymentOutbox.Aggregate.valueOf(rs.getString(2)), rs.getString(3),
                        PaymentOutbox.Change.valueOf(rs.getString(4)), rs.getString(5)),
                batchSize);
        List<Long> ok = new ArrayList<>();
        for (Row r : rows) {
            try {
                apply(r);
                ok.add(r.id());
            } catch (Exception e) {
                log.warn("Read model projection failed for outbox {} ({} {}): {}", r.id(), r.type(), r.aggregateId(), e.getMessage());
                String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                jdbc.update("UPDATE payment_outbox SET attempts = attempts + 1, last_error = ? WHERE id = ?",
                        msg.length() > 500 ? msg.substring(0, 500) : msg, r.id());
            }
        }
        if (!ok.isEmpty()) {
            Timestamp now = Timestamp.from(Instant.now());
            jdbc.batchUpdate("UPDATE payment_outbox SET published_at = ? WHERE id = ?",
                    ok.stream().map(id -> new Object[]{now, id}).toList());
        }
        return rows.size();
    }

    void apply(Row r) throws Exception {
        switch (r.type()) {
            case INDIVIDUAL_WALLET, ENTERPRISE_WALLET -> {
                if (r.change() == PaymentOutbox.Change.DELETE) { deleteById(r.aggregateId(), WalletView.class); return; }
                upsertWallet(r.type(), JSON.readTree(r.payload()));
            }
            case WALLET_TRANSFER -> {
                if (r.change() == PaymentOutbox.Change.DELETE) { deleteById(r.aggregateId(), WalletTransferView.class); return; }
                WalletTransferView v = JSON.readValue(r.payload(), WalletTransferView.class);
                v.setProjectedAt(Instant.now());
                saveIfNewer(v, v.getTransferId(), v.getVersion(), WalletTransferView.class);
            }
            case WALLET_TRANSACTION -> {
                if (r.change() == PaymentOutbox.Change.DELETE) { deleteById(r.aggregateId(), WalletTransactionView.class); return; }
                WalletTransactionView v = JSON.readValue(r.payload(), WalletTransactionView.class);
                v.setProjectedAt(Instant.now());
                mongo.save(v); // ledger rows never change
            }
            case PURGE -> {
                List<String> ids = JSON.readValue(r.payload(), JSON.getTypeFactory().constructCollectionType(List.class, String.class));
                mongo.remove(Query.query(Criteria.where("transferId").in(ids)), WalletTransactionView.class);
                mongo.remove(Query.query(Criteria.where("_id").in(ids)), WalletTransferView.class);
            }
        }
    }

    void upsertWallet(PaymentOutbox.Aggregate type, JsonNode n) {
        WalletView v = new WalletView();
        v.setWalletId(n.path("walletId").asText());
        v.setWalletType(text(n, "walletType"));
        if (type == PaymentOutbox.Aggregate.INDIVIDUAL_WALLET) {
            v.setOwnerId(text(n, "customerId"));
            v.setName(text(n, "customerName"));
            v.setCustomerEmail(text(n, "customerEmail"));
            v.setCustomerPhone(text(n, "customerPhone"));
        } else {
            v.setOwnerId(text(n, "orgId"));
            v.setDivisionId(text(n, "divisionId"));
            v.setName(text(n, "walletName"));
        }
        v.setBalance(n.hasNonNull("balance") ? n.get("balance").decimalValue() : null);
        v.setCurrency(text(n, "currency"));
        v.setStatus(text(n, "status"));
        v.setCreatedAt(n.hasNonNull("createdAt") ? JSON.convertValue(n.get("createdAt"), java.time.LocalDateTime.class) : null);
        v.setUpdatedAt(n.hasNonNull("updatedAt") ? JSON.convertValue(n.get("updatedAt"), java.time.LocalDateTime.class) : null);
        v.setVersion(n.hasNonNull("version") ? n.get("version").asLong() : null);
        v.setProjectedAt(Instant.now());
        saveIfNewer(v, v.getWalletId(), v.getVersion(), WalletView.class);
    }

    private static String text(JsonNode n, String f) {
        return n.hasNonNull(f) ? n.get(f).asText() : null;
    }

    /**
     * Atomic "replace unless newer": the filter matches a missing document or one with the same or a lower
     * version (same version = same Postgres state, so replacing repairs a tampered copy). If a newer one exists
     * the upsert tries to insert the same _id and Mongo rejects it, which means skip.
     */
    <T> void saveIfNewer(T view, String id, Long version, Class<T> type) {
        if (version == null) { mongo.save(view); return; }
        Query q = Query.query(Criteria.where("_id").is(id).orOperator(
                Criteria.where("version").lte(version), Criteria.where("version").exists(false)));
        try {
            mongo.findAndReplace(q, view, org.springframework.data.mongodb.core.FindAndReplaceOptions.options().upsert(), type,
                    mongo.getCollectionName(type), type);
        } catch (org.springframework.dao.DuplicateKeyException newerExists) {
            // equal or newer version already projected
        }
    }

    private <T> void deleteById(String id, Class<T> type) {
        mongo.remove(Query.query(Criteria.where("_id").is(id)), type);
    }

    /** Published rows are kept a few days for troubleshooting, then removed. */
    @Scheduled(cron = "${payment.read-model.outbox-cleanup-cron:0 30 3 * * *}")
    public void cleanup() {
        int n = jdbc.update("DELETE FROM payment_outbox WHERE published_at < ?",
                Timestamp.from(Instant.now().minus(7, ChronoUnit.DAYS)));
        if (n > 0) log.info("Removed {} published outbox rows", n);
    }

    /** Rows that keep failing; exposed for monitoring. */
    public long stuckCount() {
        Long c = jdbc.queryForObject("SELECT count(*) FROM payment_outbox WHERE published_at IS NULL AND attempts >= 5", Long.class);
        return c == null ? 0 : c;
    }
}
