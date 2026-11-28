package com.bhagwat.scm.paymentService.readmodel;

import com.bhagwat.scm.paymentService.entity.wallet.EnterpriseWallet;
import com.bhagwat.scm.paymentService.entity.wallet.IndividualWallet;
import com.bhagwat.scm.paymentService.readmodel.Views.WalletTransactionView;
import com.bhagwat.scm.paymentService.readmodel.Views.WalletTransferView;
import com.bhagwat.scm.paymentService.readmodel.Views.WalletView;
import com.bhagwat.scm.paymentService.repository.EnterpriseWalletRepository;
import com.bhagwat.scm.paymentService.repository.IndividualWalletRepository;
import com.bhagwat.scm.paymentService.repository.WalletTransactionRepository;
import com.bhagwat.scm.paymentService.repository.WalletTransferRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps the MongoDB read model honest.
 * <ul>
 *   <li>rebuild: re-queues every wallet, transfer and ledger row into the outbox; the projector applies
 *       them with the usual version check, so a rebuild never overwrites a newer state.</li>
 *   <li>drift check: compares every wallet's balance and version, and the row counts of transfers and
 *       ledger entries; mismatching wallets are re-queued, count mismatches trigger a full rebuild.</li>
 * </ul>
 */
@Service
@Slf4j
public class ReadModelMaintenance {

    private static final int PAGE = 1000;

    private final IndividualWalletRepository individualRepo;
    private final EnterpriseWalletRepository enterpriseRepo;
    private final WalletTransferRepository transferRepo;
    private final WalletTransactionRepository txnRepo;
    private final OutboxWriter outbox;
    private final MongoTemplate mongo;
    private final AtomicBoolean running = new AtomicBoolean();

    public ReadModelMaintenance(IndividualWalletRepository individualRepo, EnterpriseWalletRepository enterpriseRepo,
                                WalletTransferRepository transferRepo, WalletTransactionRepository txnRepo,
                                OutboxWriter outbox, MongoTemplate mongo) {
        this.individualRepo = individualRepo;
        this.enterpriseRepo = enterpriseRepo;
        this.transferRepo = transferRepo;
        this.txnRepo = txnRepo;
        this.outbox = outbox;
        this.mongo = mongo;
    }

    public record DriftReport(int walletsChecked, int walletsRequeued, long transfersPg, long transfersMongo,
                              long txnsPg, long txnsMongo, boolean rebuilt) { }

    /** @return number of rows queued, or -1 if a rebuild is already running. */
    @Transactional
    public long rebuildAll() {
        if (!running.compareAndSet(false, true)) return -1;
        try {
            long n = 0;
            n += queueAll(individualRepo, PaymentOutbox.Aggregate.INDIVIDUAL_WALLET, w -> ((IndividualWallet) w).getWalletId(), "walletId");
            n += queueAll(enterpriseRepo, PaymentOutbox.Aggregate.ENTERPRISE_WALLET, w -> ((EnterpriseWallet) w).getWalletId(), "walletId");
            n += queueAll(transferRepo, PaymentOutbox.Aggregate.WALLET_TRANSFER,
                    t -> ((com.bhagwat.scm.paymentService.entity.wallet.WalletTransfer) t).getTransferId(), "transferId");
            n += queueAll(txnRepo, PaymentOutbox.Aggregate.WALLET_TRANSACTION,
                    t -> ((com.bhagwat.scm.paymentService.entity.wallet.WalletTransaction) t).getTransactionId(), "transactionId");
            log.info("Read model rebuild queued {} rows", n);
            return n;
        } finally {
            running.set(false);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private long queueAll(org.springframework.data.jpa.repository.JpaRepository repo, PaymentOutbox.Aggregate type,
                          java.util.function.Function<Object, String> id, String sortBy) {
        long n = 0;
        int page = 0;
        Page<Object> p;
        do {
            p = repo.findAll(PageRequest.of(page++, PAGE, Sort.by(sortBy)));
            for (Object e : p.getContent()) {
                outbox.write(type, id.apply(e), PaymentOutbox.Change.UPSERT, e);
                n++;
            }
        } while (p.hasNext());
        return n;
    }

    @Scheduled(fixedDelayString = "${payment.read-model.drift-check-ms:900000}", initialDelayString = "${payment.read-model.drift-check-initial-ms:120000}")
    @Transactional
    public DriftReport checkDrift() {
        Map<String, WalletView> views = new HashMap<>();
        mongo.findAll(WalletView.class).forEach(v -> views.put(v.getWalletId(), v));
        int checked = 0, requeued = 0;
        for (IndividualWallet w : individualRepo.findAll()) {
            checked++;
            if (differs(views.get(w.getWalletId()), w.getBalance(), w.getVersion())) {
                outbox.write(PaymentOutbox.Aggregate.INDIVIDUAL_WALLET, w.getWalletId(), PaymentOutbox.Change.UPSERT, w);
                requeued++;
            }
        }
        for (EnterpriseWallet w : enterpriseRepo.findAll()) {
            checked++;
            if (differs(views.get(w.getWalletId()), w.getBalance(), w.getVersion())) {
                outbox.write(PaymentOutbox.Aggregate.ENTERPRISE_WALLET, w.getWalletId(), PaymentOutbox.Change.UPSERT, w);
                requeued++;
            }
        }
        long tPg = transferRepo.count(), tMg = mongo.count(new Query(), WalletTransferView.class);
        long xPg = txnRepo.count(), xMg = mongo.count(new Query(), WalletTransactionView.class);
        boolean rebuild = tPg != tMg || xPg != xMg;
        if (requeued > 0 || rebuild) {
            log.warn("Read model drift: wallets requeued={}/{}, transfers pg={} mongo={}, ledger pg={} mongo={}",
                    requeued, checked, tPg, tMg, xPg, xMg);
        }
        if (rebuild) {
            // documents purged from Postgres but still in Mongo are removed; missing ones are re-queued
            removeOrphans();
            rebuildAll();
        }
        return new DriftReport(checked, requeued, tPg, tMg, xPg, xMg, rebuild);
    }

    /** Pending (unpublished) changes make counts differ briefly; this only removes docs whose row is gone. */
    private void removeOrphans() {
        Set<String> transferIds = new HashSet<>();
        transferRepo.findAll().forEach(t -> transferIds.add(t.getTransferId()));
        List<String> orphanTransfers = mongo.findAll(WalletTransferView.class).stream()
                .map(WalletTransferView::getTransferId).filter(id -> !transferIds.contains(id)).toList();
        if (!orphanTransfers.isEmpty()) {
            mongo.remove(Query.query(Criteria.where("_id").in(orphanTransfers)), WalletTransferView.class);
            mongo.remove(Query.query(Criteria.where("transferId").in(orphanTransfers)), WalletTransactionView.class);
        }
    }

    private static boolean differs(WalletView v, BigDecimal balance, Long version) {
        if (v == null) return true;
        if (!Objects.equals(v.getVersion(), version)) return true;
        return v.getBalance() == null ? balance != null : balance == null || v.getBalance().compareTo(balance) != 0;
    }
}
