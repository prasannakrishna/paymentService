package com.bhagwat.scm.paymentService.readmodel;

import com.bhagwat.scm.paymentService.batch.PurgeChunkService;
import com.bhagwat.scm.paymentService.common.*;
import com.bhagwat.scm.paymentService.entity.wallet.IndividualWallet;
import com.bhagwat.scm.paymentService.entity.wallet.WalletTransaction;
import com.bhagwat.scm.paymentService.entity.wallet.WalletTransfer;
import com.bhagwat.scm.paymentService.readmodel.Views.*;
import com.bhagwat.scm.paymentService.repository.*;
import com.bhagwat.scm.paymentService.service.wallet.WalletBalanceService;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Postgres outbox -> MongoDB projection against real databases. Enable with scratch databases, e.g.
 * PAY_IT_JDBC_URL=jdbc:postgresql://localhost:5432/pay_scratch PAY_IT_MONGO_URI=mongodb://localhost:27017/pay_scratch
 */
@EnabledIfEnvironmentVariable(named = "PAY_IT_JDBC_URL", matches = ".+")
@SpringBootTest(classes = ReadModelIT.Cfg.class, properties = {
        "spring.datasource.url=${PAY_IT_JDBC_URL}",
        "spring.datasource.username=prasannakrishnabhagwat",
        "spring.datasource.password=admin123",
        "spring.data.mongodb.uri=${PAY_IT_MONGO_URI}",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.config.name=payment-it-none",
        "spring.cloud.config.enabled=false",
        "spring.main.web-application-type=none",
        "payment.read-model.enabled=false" // tests call the projector directly
})
class ReadModelIT {

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration.class})
    @EntityScan(basePackages = {"com.bhagwat.scm.paymentService.entity", "com.bhagwat.scm.paymentService.readmodel"})
    @EnableJpaRepositories(basePackages = "com.bhagwat.scm.paymentService.repository")
    @Import({OutboxWriter.class, ReadModelChangeListener.class, ReadModelProjector.class, ReadModelMaintenance.class,
            WalletReadService.class, WalletBalanceService.class, PurgeChunkService.class})
    static class Cfg { }

    @Autowired IndividualWalletRepository walletRepo;
    @Autowired WalletTransactionRepository txnRepo;
    @Autowired WalletTransferRepository transferRepo;
    @Autowired WalletBalanceService balance;
    @Autowired ReadModelProjector projector;
    @Autowired ReadModelMaintenance maintenance;
    @Autowired WalletReadService reads;
    @Autowired PurgeChunkService purge;
    @Autowired MongoTemplate mongo;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    @BeforeEach
    void clean() {
        jdbc.execute("DELETE FROM payment_outbox");
        jdbc.execute("DELETE FROM wallet_audit_logs");
        jdbc.execute("DELETE FROM wallet_transactions");
        jdbc.execute("DELETE FROM wallet_transfers");
        jdbc.execute("DELETE FROM individual_wallets");
        mongo.getDb().drop();
    }

    private void project() {
        while (tx.execute(s -> projector.projectBatch()) > 0) { }
    }

    private long unpublished() {
        return jdbc.queryForObject("SELECT count(*) FROM payment_outbox WHERE published_at IS NULL", Long.class);
    }

    private IndividualWallet newWallet(String amount) {
        return walletRepo.save(IndividualWallet.builder().walletId(UUID.randomUUID().toString())
                .customerId("C-" + UUID.randomUUID()).customerName("Asha").balance(new BigDecimal(amount))
                .currency("INR").status(WalletStatus.ACTIVE).build());
    }

    private WalletTransfer transfer(String walletId) {
        return transferRepo.save(WalletTransfer.builder().transferId(UUID.randomUUID().toString())
                .idempotencyKey(UUID.randomUUID().toString()).transferType(TransferType.WALLET_TO_ACCOUNT)
                .sourceWalletId(walletId).sourceWalletType(WalletType.INDIVIDUAL)
                .amount(new BigDecimal("40.00")).netAmount(new BigDecimal("40.00"))
                .initiatedAt(LocalDateTime.now()).build());
    }

    private void ledger(String walletId, String transferId, String amount, String before, String after) {
        txnRepo.save(WalletTransaction.builder().transactionId(UUID.randomUUID().toString()).transferId(transferId)
                .walletId(walletId).walletType(WalletType.INDIVIDUAL).transactionType(WalletTransactionType.DEBIT)
                .amount(new BigDecimal(amount)).balanceBefore(new BigDecimal(before)).balanceAfter(new BigDecimal(after))
                .description("order").build());
    }

    @Test
    void writesAreProjected_withDecimalAmounts_andStatementComesFromMongo() {
        IndividualWallet w = newWallet("100.00");
        WalletTransfer t = transfer(w.getWalletId());
        balance.debit(w.getWalletId(), WalletType.INDIVIDUAL, new BigDecimal("40.00"));
        ledger(w.getWalletId(), t.getTransferId(), "40.00", "100.00", "60.00");
        assertTrue(unpublished() >= 4);

        project();
        assertEquals(0, unpublished());
        WalletView v = mongo.findById(w.getWalletId(), WalletView.class);
        assertEquals(0, new BigDecimal("60.00").compareTo(v.getBalance()));
        assertEquals(w.getCustomerId(), v.getOwnerId());
        assertEquals(1L, v.getVersion());
        Document raw = mongo.getCollection("wallet_views").find().first();
        assertEquals(org.bson.types.Decimal128.class, raw.get("balance").getClass());
        assertNotNull(mongo.findById(t.getTransferId(), WalletTransferView.class));

        var page = reads.statement(w.getWalletId(), WalletType.INDIVIDUAL, 0, 20);
        assertEquals(1, page.getTotalElements());
        assertEquals(0, new BigDecimal("60.00").compareTo(page.getContent().get(0).getBalanceAfter()));
    }

    @Test
    void failedBusinessTransactionLeavesNoOutboxRow() {
        IndividualWallet w = newWallet("10.00");
        long before = jdbc.queryForObject("SELECT count(*) FROM payment_outbox", Long.class);
        assertThrows(RuntimeException.class, () -> balance.debit(w.getWalletId(), WalletType.INDIVIDUAL, new BigDecimal("50.00")));
        try {
            tx.executeWithoutResult(s -> {
                IndividualWallet x = walletRepo.findById(w.getWalletId()).orElseThrow();
                x.setBalance(BigDecimal.ONE);
                walletRepo.saveAndFlush(x);
                throw new IllegalStateException("rollback");
            });
        } catch (IllegalStateException expected) { }
        assertEquals(before, jdbc.queryForObject("SELECT count(*) FROM payment_outbox", Long.class));
    }

    @Test
    void olderStateNeverOverwritesNewer_andReplayIsHarmless() {
        IndividualWallet w = newWallet("100.00");
        balance.debit(w.getWalletId(), WalletType.INDIVIDUAL, new BigDecimal("30.00"));
        project();
        // replay everything (as a rebuild or a retry would) plus a stale version-0 state at the end
        jdbc.update("UPDATE payment_outbox SET published_at = NULL");
        IndividualWallet stale = IndividualWallet.builder().walletId(w.getWalletId()).customerId(w.getCustomerId())
                .customerName("Asha").balance(new BigDecimal("100.00")).currency("INR").status(WalletStatus.ACTIVE).version(0L).build();
        tx.executeWithoutResult(s -> new OutboxWriter(jdbc).write(PaymentOutbox.Aggregate.INDIVIDUAL_WALLET, w.getWalletId(),
                PaymentOutbox.Change.UPSERT, stale));
        project();
        WalletView v = mongo.findById(w.getWalletId(), WalletView.class);
        assertEquals(0, new BigDecimal("70.00").compareTo(v.getBalance()));
        assertEquals(1L, v.getVersion());
    }

    @Test
    void purgeRemovesHistoryFromReadModel() {
        IndividualWallet w = newWallet("100.00");
        WalletTransfer t = transfer(w.getWalletId());
        ledger(w.getWalletId(), t.getTransferId(), "40.00", "100.00", "60.00");
        project();
        assertEquals(1, mongo.count(new Query(), WalletTransactionView.class));
        purge.purgeChunk(List.of(t.getTransferId()));
        project();
        assertEquals(0, mongo.count(new Query(), WalletTransactionView.class));
        assertEquals(0, mongo.count(new Query(), WalletTransferView.class));
    }

    @Test
    void driftCheckRepairsTamperedOrMissingViews() {
        IndividualWallet w = newWallet("100.00");
        WalletTransfer t = transfer(w.getWalletId());
        ledger(w.getWalletId(), t.getTransferId(), "40.00", "100.00", "60.00");
        project();
        mongo.updateFirst(Query.query(Criteria.where("_id").is(w.getWalletId())),
                new org.springframework.data.mongodb.core.query.Update().set("balance", new org.bson.types.Decimal128(new BigDecimal("999"))),
                WalletView.class);
        mongo.remove(new Query(), WalletTransactionView.class);

        var report = maintenance.checkDrift();
        assertEquals(1, report.walletsRequeued());
        assertTrue(report.rebuilt());
        project();
        assertEquals(0, new BigDecimal("100.00").compareTo(mongo.findById(w.getWalletId(), WalletView.class).getBalance()));
        assertEquals(1, mongo.count(new Query(), WalletTransactionView.class));
        assertFalse(maintenance.checkDrift().rebuilt());
    }
}
