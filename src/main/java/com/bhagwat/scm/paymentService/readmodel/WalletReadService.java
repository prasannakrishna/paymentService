package com.bhagwat.scm.paymentService.readmodel;

import com.bhagwat.scm.paymentService.common.WalletTransactionType;
import com.bhagwat.scm.paymentService.common.WalletType;
import com.bhagwat.scm.paymentService.dto.wallet.WalletTransactionDto;
import com.bhagwat.scm.paymentService.readmodel.Views.WalletTransactionView;
import com.bhagwat.scm.paymentService.repository.WalletTransactionRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Read-only queries for screens and reports, served from MongoDB. Can lag Postgres by the projector delay
 * (about 250 ms). Set payment.read-model.serve-reads=false to serve from Postgres instead.
 */
@Service
public class WalletReadService {

    private final MongoTemplate mongo;
    private final WalletTransactionRepository txnRepo;
    private final boolean fromMongo;

    public WalletReadService(MongoTemplate mongo, WalletTransactionRepository txnRepo,
                             @Value("${payment.read-model.serve-reads:true}") boolean fromMongo) {
        this.mongo = mongo;
        this.txnRepo = txnRepo;
        this.fromMongo = fromMongo;
    }

    public Page<WalletTransactionDto> statement(String walletId, WalletType walletType, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        if (!fromMongo) {
            return txnRepo.findByWalletIdAndWalletTypeOrderByCreatedAtDesc(walletId, walletType, pageable)
                    .map(t -> WalletTransactionDto.builder()
                            .transactionId(t.getTransactionId()).transferId(t.getTransferId())
                            .transactionType(t.getTransactionType()).amount(t.getAmount())
                            .balanceBefore(t.getBalanceBefore()).balanceAfter(t.getBalanceAfter())
                            .currency(t.getCurrency()).description(t.getDescription()).createdAt(t.getCreatedAt())
                            .build());
        }
        Query q = Query.query(Criteria.where("walletId").is(walletId).and("walletType").is(walletType.name()));
        long total = mongo.count(q, WalletTransactionView.class);
        List<WalletTransactionDto> rows = mongo.find(q.with(pageable), WalletTransactionView.class).stream()
                .map(v -> WalletTransactionDto.builder()
                        .transactionId(v.getTransactionId()).transferId(v.getTransferId())
                        .transactionType(v.getTransactionType() == null ? null : WalletTransactionType.valueOf(v.getTransactionType()))
                        .amount(v.getAmount()).balanceBefore(v.getBalanceBefore()).balanceAfter(v.getBalanceAfter())
                        .currency(v.getCurrency()).description(v.getDescription()).createdAt(v.getCreatedAt())
                        .build())
                .toList();
        return new PageImpl<>(rows, pageable, total);
    }
}
