package com.bhagwat.scm.paymentService.finance;

import com.bhagwat.scm.paymentService.common.*;
import com.bhagwat.scm.paymentService.config.CashfreePayoutProperties;
import com.bhagwat.scm.paymentService.config.CashfreeProperties;
import com.bhagwat.scm.paymentService.dto.cashfree.CfOrderStatusResponse;
import com.bhagwat.scm.paymentService.dto.cashfree.CfPaymentDetail;
import com.bhagwat.scm.paymentService.dto.cashfree.payout.CfPayoutTransferRequest;
import com.bhagwat.scm.paymentService.dto.cashfree.payout.CfPayoutTransferResponse;
import com.bhagwat.scm.paymentService.entity.PaymentTransaction;
import com.bhagwat.scm.paymentService.entity.wallet.IndividualWallet;
import com.bhagwat.scm.paymentService.entity.wallet.WalletTransfer;
import com.bhagwat.scm.paymentService.exception.InsufficientBalanceException;
import com.bhagwat.scm.paymentService.exception.PaymentGatewayException;
import com.bhagwat.scm.paymentService.outbox.EventOutbox;
import com.bhagwat.scm.paymentService.outbox.EventOutboxRelay;
import com.bhagwat.scm.paymentService.outbox.OutboxSender;
import com.bhagwat.scm.paymentService.readmodel.OutboxWriter;
import com.bhagwat.scm.paymentService.readmodel.ReadModelChangeListener;
import com.bhagwat.scm.paymentService.repository.*;
import com.bhagwat.scm.paymentService.rest.CashfreeGatewayClient;
import com.bhagwat.scm.paymentService.rest.PayoutGateway;
import com.bhagwat.scm.paymentService.service.PaymentGatewayService;
import com.bhagwat.scm.paymentService.service.WebhookSignatureVerifier;
import com.bhagwat.scm.paymentService.service.wallet.*;
import com.bhagwat.scm.paymentService.streaming.producer.PaymentEventPublisher;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.bhagwat.scm.paymentService.finance.PaymentFlowSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/**
 * Money paths against a real Postgres. Enable with a scratch database, e.g.
 * PAY_IT_JDBC_URL=jdbc:postgresql://localhost:5432/pay_agent_scratch PAY_IT_MONGO_URI=mongodb://localhost:27017/pay_agent_scratch
 * Kafka is never contacted: the outbox relay is driven with a capturing OutboxSender.
 */
@EnabledIfEnvironmentVariable(named = "PAY_IT_JDBC_URL", matches = ".+")
@SpringBootTest(classes = FinanceFlowIT.Cfg.class, properties = {
        "spring.datasource.url=${PAY_IT_JDBC_URL}",
        "spring.datasource.username=prasannakrishnabhagwat",
        "spring.datasource.password=admin123",
        "spring.data.mongodb.uri=${PAY_IT_MONGO_URI}",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.config.name=payment-it-none",
        "spring.cloud.config.enabled=false",
        "spring.main.web-application-type=none",
        "payment.read-model.enabled=false",
        "payment.event-outbox.enabled=false",            // the test drives the relay by hand
        "cashfree.client-id=id", "cashfree.client-secret=" + FinanceFlowIT.SECRET,
        "cashfree.return-url=http://x/return", "cashfree.webhook-url=http://x/hook",
        "cashfree.payout.client-id=id", "cashfree.payout.client-secret=s",
        "cashfree.payout.webhook-url=http://x/payout",
        "cashfree.payout.reconcile.min-age-seconds=0"
})
class FinanceFlowIT {

    static final String SECRET = "it-secret";

    /** Programmable payout provider. */
    static class StubPayoutGateway implements PayoutGateway {
        volatile Object initiateOutcome = "OK";               // "OK" | RuntimeException
        volatile Optional<CfPayoutTransferResponse> status = Optional.empty();
        final AtomicInteger initiateCalls = new AtomicInteger();
        final List<String> sentIds = new CopyOnWriteArrayList<>();

        @Override
        public CfPayoutTransferResponse initiateTransfer(CfPayoutTransferRequest request) {
            initiateCalls.incrementAndGet();
            sentIds.add(request.getTransferId());
            if (initiateOutcome instanceof RuntimeException e) throw e;
            CfPayoutTransferResponse r = new CfPayoutTransferResponse();
            r.setCfTransferId("CFT-" + request.getTransferId());
            r.setTransferStatus("RECEIVED");
            return r;
        }

        @Override
        public Optional<CfPayoutTransferResponse> getTransferStatus(String transferId) {
            return status;
        }
    }

    /** Captures what the relay would send; can be told to fail. */
    static class CapturingSender implements OutboxSender {
        final List<String[]> sent = new CopyOnWriteArrayList<>();
        final AtomicBoolean fail = new AtomicBoolean();

        @Override
        public void send(String topic, String key, String payload) throws Exception {
            if (fail.get()) throw new java.util.concurrent.TimeoutException("broker down");
            sent.add(new String[]{topic, key, payload});
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = {org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration.class})
    @EntityScan(basePackages = {"com.bhagwat.scm.paymentService.entity", "com.bhagwat.scm.paymentService.readmodel"})
    @EnableJpaRepositories(basePackages = "com.bhagwat.scm.paymentService.repository")
    @Import({OutboxWriter.class, ReadModelChangeListener.class, EventOutbox.class, EventOutboxRelay.class,
            PaymentEventPublisher.class, PaymentGatewayService.class, WebhookSignatureVerifier.class,
            CashfreeProperties.class, CashfreePayoutProperties.class,
            WalletBalanceService.class, WalletAuditService.class, PayoutExecutor.class,
            WalletToAccountTransferService.class, PayoutReconciliationJob.class})
    static class Cfg {
        @Bean StubPayoutGateway stubPayoutGateway() { return new StubPayoutGateway(); }
        @Bean CapturingSender capturingSender() { return new CapturingSender(); }
    }

    @MockitoBean CashfreeGatewayClient cashfreeClient;

    @Autowired PaymentGatewayService gateway;
    @Autowired PaymentTransactionRepository txnRepo;
    @Autowired IndividualWalletRepository walletRepo;
    @Autowired WalletTransferRepository transferRepo;
    @Autowired WalletTransactionRepository ledgerRepo;
    @Autowired WalletBalanceService balance;
    @Autowired WalletToAccountTransferService w2a;
    @Autowired PayoutReconciliationJob reconciliation;
    @Autowired EventOutboxRelay relay;
    @Autowired StubPayoutGateway payouts;
    @Autowired CapturingSender sender;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    @BeforeEach
    void clean() {
        jdbc.execute("DELETE FROM payment_outbox");
        jdbc.execute("DELETE FROM event_outbox");
        jdbc.execute("DELETE FROM wallet_audit_logs");
        jdbc.execute("DELETE FROM wallet_transactions");
        jdbc.execute("DELETE FROM wallet_transfers");
        jdbc.execute("DELETE FROM individual_wallets");
        jdbc.execute("DELETE FROM payment_transaction_invoice_ids");
        jdbc.execute("DELETE FROM payment_transactions");
        payouts.initiateOutcome = "OK";
        payouts.status = Optional.empty();
        payouts.initiateCalls.set(0);
        payouts.sentIds.clear();
        sender.sent.clear();
        sender.fail.set(false);
    }

    private long outboxRows(String topic) {
        return jdbc.queryForObject("SELECT count(*) FROM event_outbox WHERE topic = ?", Long.class, topic);
    }

    // ── payment.collected ────────────────────────────────────────────────────

    @Test
    void duplicateWebhooksProduceOnePaymentCollectedRowWithInvoiceIds() throws Exception {
        txnRepo.save(pendingTxn("TX-A", "ORD-A", "1180.00"));
        String body = successWebhook("ORD-A", "1180.00", "INR");

        for (int i = 0; i < 3; i++) {
            String[] s = sign(SECRET, body);
            gateway.processWebhook(body, s[1], s[0]);
        }
        // and two concurrent redeliveries of an already-settled payment
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            fs.add(pool.submit(() -> {
                String[] s = sign(SECRET, body);
                gateway.processWebhook(body, s[1], s[0]);
                return null;
            }));
        }
        for (Future<?> f : fs) f.get(20, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(1, outboxRows("payment.collected"));
        assertEquals(1, outboxRows("payment.success.events"));
        assertEquals(TransactionStatus.SUCCESS, txnRepo.findById("TX-A").orElseThrow().getStatus());

        String json = jdbc.queryForObject("SELECT payload FROM event_outbox WHERE topic = 'payment.collected'", String.class);
        JsonNode n = EventOutbox.JSON.readTree(json);
        assertEquals("pay-TX-A", n.get("eventId").asText());
        assertEquals("1180.00", n.get("amount").asText());
        assertEquals("INR", n.get("currency").asText());
        assertEquals("ESCROW", n.get("collectionAccount").asText());
        assertEquals("ORD-A", n.get("orderId").asText());
        assertEquals(List.of("INV-1", "INV-2"), List.of(n.get("invoiceIds").get(0).asText(), n.get("invoiceIds").get(1).asText()));
    }

    @Test
    void concurrentFirstDeliveriesStillYieldOneRow() throws Exception {
        txnRepo.save(pendingTxn("TX-C", "ORD-C", "99.00"));
        String body = successWebhook("ORD-C", "99.00", "INR");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Boolean>> fs = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            fs.add(pool.submit(() -> {
                go.await();
                try {
                    String[] s = sign(SECRET, body);
                    gateway.processWebhook(body, s[1], s[0]);
                    return true;
                } catch (RuntimeException optimisticLockLoser) {
                    return false;
                }
            }));
        }
        go.countDown();
        for (Future<Boolean> f : fs) f.get(30, TimeUnit.SECONDS);
        pool.shutdownNow();
        assertEquals(1, outboxRows("payment.collected"));
        assertEquals(1, outboxRows("payment.success.events"));
    }

    @Test
    void webhookThenStatusCheckStillOneRow_andStatusCheckAloneSettles() {
        txnRepo.save(pendingTxn("TX-S", "ORD-S", "500.00"));
        CfPaymentDetail d = new CfPaymentDetail();
        d.setCfPaymentId("CFP-S");
        d.setPaymentStatus("SUCCESS");
        d.setPaymentAmount(new BigDecimal("500.00"));
        d.setPaymentCurrency("INR");
        d.setBankReference("BR-S");
        CfOrderStatusResponse live = new CfOrderStatusResponse();
        live.setOrderStatus("PAID");
        live.setOrderCurrency("INR");
        live.setPayments(List.of(d));
        when(cashfreeClient.getOrderStatus("ORD-S")).thenReturn(live);

        gateway.getStatus("TX-S");
        gateway.getStatus("TX-S");

        assertEquals(1, outboxRows("payment.collected"));
        assertEquals(TransactionStatus.SUCCESS, txnRepo.findById("TX-S").orElseThrow().getStatus());
    }

    @Test
    void amountMismatchWritesNoOutboxRows() throws Exception {
        txnRepo.save(pendingTxn("TX-M", "ORD-M", "1180.00"));
        String body = successWebhook("ORD-M", "1.00", "INR");
        String[] s = sign(SECRET, body);
        gateway.processWebhook(body, s[1], s[0]);

        PaymentTransaction t = txnRepo.findById("TX-M").orElseThrow();
        assertNotEquals(TransactionStatus.SUCCESS, t.getStatus());
        assertTrue(t.isReviewFlagged());
        assertEquals(0, outboxRows("payment.collected"));
        assertEquals(0, outboxRows("payment.success.events"));
    }

    @Test
    void relayMarksSentOnlyAfterAck_andRetriesAfterFailure() throws Exception {
        txnRepo.save(pendingTxn("TX-R", "ORD-R", "10.00"));
        String body = successWebhook("ORD-R", "10.00", "INR");
        String[] s = sign(SECRET, body);
        gateway.processWebhook(body, s[1], s[0]);
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM event_outbox WHERE sent_at IS NULL", Long.class));

        sender.fail.set(true);
        relay.relayBatch();
        assertEquals(2, jdbc.queryForObject("SELECT count(*) FROM event_outbox WHERE sent_at IS NULL", Long.class));
        assertTrue(jdbc.queryForObject("SELECT max(attempts) FROM event_outbox", Integer.class) >= 1);
        assertTrue(sender.sent.isEmpty());

        sender.fail.set(false);
        relay.relayBatch();
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM event_outbox WHERE sent_at IS NULL", Long.class));
        assertEquals(2, sender.sent.size());
        relay.relayBatch();
        assertEquals(2, sender.sent.size(), "sent rows are not re-sent");
    }

    // ── wallet concurrency ───────────────────────────────────────────────────

    private IndividualWallet newWallet(String amount) {
        return walletRepo.save(IndividualWallet.builder().walletId(UUID.randomUUID().toString())
                .customerId("C-" + UUID.randomUUID()).customerName("Asha").balance(new BigDecimal(amount))
                .currency("INR").status(WalletStatus.ACTIVE).build());
    }

    @Test
    void concurrentDebitsCannotOverdraw() throws Exception {
        IndividualWallet w = newWallet("100.00");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier barrier = new CyclicBarrier(2);
        List<Future<String>> fs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            fs.add(pool.submit(() -> {
                barrier.await();
                try {
                    tx.executeWithoutResult(st -> {
                        balance.debit(w.getWalletId(), WalletType.INDIVIDUAL, new BigDecimal("80.00"));
                        try { Thread.sleep(200); } catch (InterruptedException ignored) { }   // hold the lock
                    });
                    return "OK";
                } catch (InsufficientBalanceException e) {
                    return "INSUFFICIENT";
                }
            }));
        }
        List<String> results = new ArrayList<>();
        for (Future<String> f : fs) results.add(f.get(30, TimeUnit.SECONDS));
        pool.shutdownNow();

        Collections.sort(results);
        assertEquals(List.of("INSUFFICIENT", "OK"), results);
        assertEquals(0, new BigDecimal("20.00").compareTo(walletRepo.findById(w.getWalletId()).orElseThrow().getBalance()));
    }

    @Test
    void manyConcurrentSmallDebitsNeverGoNegative() throws Exception {
        IndividualWallet w = newWallet("100.00");
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Future<Boolean>> fs = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            fs.add(pool.submit(() -> {
                try {
                    tx.executeWithoutResult(st -> balance.debit(w.getWalletId(), WalletType.INDIVIDUAL, new BigDecimal("10.00")));
                    return true;
                } catch (InsufficientBalanceException e) {
                    return false;
                }
            }));
        }
        int ok = 0;
        for (Future<Boolean> f : fs) if (f.get(60, TimeUnit.SECONDS)) ok++;
        pool.shutdownNow();
        assertEquals(10, ok);
        assertEquals(0, BigDecimal.ZERO.compareTo(walletRepo.findById(w.getWalletId()).orElseThrow().getBalance()));
    }

    // ── payout states ────────────────────────────────────────────────────────

    private WalletTransfer w2aTransfer(String walletId, String amount) {
        return WalletTransfer.builder().transferId(UUID.randomUUID().toString())
                .idempotencyKey(UUID.randomUUID().toString()).transferType(TransferType.WALLET_TO_ACCOUNT)
                .sourceWalletId(walletId).sourceWalletType(WalletType.INDIVIDUAL)
                .destinationAccountNumber("123456789").destinationIfsc("HDFC0000001").destinationAccountName("Seller")
                .amount(new BigDecimal(amount)).netAmount(new BigDecimal(amount))
                .initiatedBy("tester").initiatedAt(LocalDateTime.now()).build();
    }

    private BigDecimal balanceOf(IndividualWallet w) {
        return walletRepo.findById(w.getWalletId()).orElseThrow().getBalance();
    }

    @Test
    void payoutAccepted_goesToPayoutInitiated_walletStaysDebited() {
        IndividualWallet w = newWallet("100.00");
        WalletTransfer t = w2a.execute(w2aTransfer(w.getWalletId(), "40.00"));

        assertEquals(WalletTransferStatus.PAYOUT_INITIATED, transferRepo.findById(t.getTransferId()).orElseThrow().getStatus());
        assertEquals("CFT-" + t.getTransferId(), transferRepo.findById(t.getTransferId()).orElseThrow().getCfPayoutId());
        assertEquals(0, new BigDecimal("60.00").compareTo(balanceOf(w)));
        assertEquals(1, payouts.initiateCalls.get());
    }

    @Test
    void definiteRejection_reversesDebit_andPersistsReversal() {
        IndividualWallet w = newWallet("100.00");
        payouts.initiateOutcome = new PaymentGatewayException("invalid ifsc", HttpStatus.BAD_REQUEST);

        WalletTransfer t = w2a.execute(w2aTransfer(w.getWalletId(), "40.00"));

        WalletTransfer stored = transferRepo.findById(t.getTransferId()).orElseThrow();
        assertEquals(WalletTransferStatus.REVERSED, stored.getStatus());
        assertNotNull(stored.getFailureReason());
        assertEquals(0, new BigDecimal("100.00").compareTo(balanceOf(w)), "money returned");
        long credits = ledgerRepo.findAll().stream()
                .filter(x -> t.getTransferId().equals(x.getTransferId()) && x.getTransactionType() == WalletTransactionType.CREDIT).count();
        long debits = ledgerRepo.findAll().stream()
                .filter(x -> t.getTransferId().equals(x.getTransferId()) && x.getTransactionType() == WalletTransactionType.DEBIT).count();
        assertEquals(1, credits);
        assertEquals(1, debits);
    }

    @Test
    void timeoutStaysPending_thenReconciliationFinalises() {
        IndividualWallet w = newWallet("100.00");
        payouts.initiateOutcome = new PaymentGatewayException("timeout", HttpStatus.SERVICE_UNAVAILABLE);

        WalletTransfer t = w2a.execute(w2aTransfer(w.getWalletId(), "40.00"));

        assertEquals(WalletTransferStatus.PAYOUT_PENDING, transferRepo.findById(t.getTransferId()).orElseThrow().getStatus());
        assertEquals(0, new BigDecimal("60.00").compareTo(balanceOf(w)), "debit committed, not reversed on unknown outcome");

        // Cashfree did receive and settle it
        CfPayoutTransferResponse remote = new CfPayoutTransferResponse();
        remote.setCfTransferId("CFT-9");
        remote.setTransferStatus("SUCCESS");
        remote.setTransferUtr("UTR-1");
        payouts.status = Optional.of(remote);

        assertEquals(1, reconciliation.reconcileOnce());

        WalletTransfer stored = transferRepo.findById(t.getTransferId()).orElseThrow();
        assertEquals(WalletTransferStatus.COMPLETED, stored.getStatus());
        assertEquals("UTR-1", stored.getBankReference());
        assertEquals(0, new BigDecimal("60.00").compareTo(balanceOf(w)));
        assertEquals(1, outboxRows("payment.success.events"));
        assertEquals(0, reconciliation.reconcileOnce(), "nothing left to reconcile");
    }

    @Test
    void timeoutThenCashfreeReportsFailed_reconciliationReverses() {
        IndividualWallet w = newWallet("100.00");
        payouts.initiateOutcome = new PaymentGatewayException("timeout", HttpStatus.GATEWAY_TIMEOUT);
        WalletTransfer t = w2a.execute(w2aTransfer(w.getWalletId(), "40.00"));

        CfPayoutTransferResponse remote = new CfPayoutTransferResponse();
        remote.setTransferStatus("FAILED");
        payouts.status = Optional.of(remote);
        reconciliation.reconcileOnce();

        assertEquals(WalletTransferStatus.REVERSED, transferRepo.findById(t.getTransferId()).orElseThrow().getStatus());
        assertEquals(0, new BigDecimal("100.00").compareTo(balanceOf(w)));
    }

    @Test
    void timeoutThenCashfreeNeverSawIt_reconciliationResendsWithSameTransferId() {
        IndividualWallet w = newWallet("100.00");
        payouts.initiateOutcome = new PaymentGatewayException("timeout", HttpStatus.SERVICE_UNAVAILABLE);
        WalletTransfer t = w2a.execute(w2aTransfer(w.getWalletId(), "40.00"));

        payouts.initiateOutcome = "OK";
        payouts.status = Optional.empty();
        reconciliation.reconcileOnce();

        assertEquals(WalletTransferStatus.PAYOUT_INITIATED, transferRepo.findById(t.getTransferId()).orElseThrow().getStatus());
        assertEquals(List.of(t.getTransferId(), t.getTransferId()), payouts.sentIds, "same idempotent transfer id both times");
        assertEquals(0, new BigDecimal("60.00").compareTo(balanceOf(w)), "debited exactly once");
    }

    @Test
    void sameIdempotencyKeyCannotDebitTwice() {
        IndividualWallet w = newWallet("100.00");
        WalletTransfer first = w2aTransfer(w.getWalletId(), "40.00");
        w2a.execute(first);
        WalletTransfer dup = w2aTransfer(w.getWalletId(), "40.00");
        dup.setIdempotencyKey(first.getIdempotencyKey());
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> w2a.execute(dup));
        assertEquals(0, new BigDecimal("60.00").compareTo(balanceOf(w)), "second attempt rolled back its debit");
        assertEquals(1, payouts.initiateCalls.get());
    }
}
