package com.bhagwat.scm.paymentService.service.wallet;

import com.bhagwat.scm.paymentService.common.*;
import com.bhagwat.scm.paymentService.entity.wallet.WalletTransaction;
import com.bhagwat.scm.paymentService.entity.wallet.WalletTransfer;
import com.bhagwat.scm.paymentService.repository.WalletTransactionRepository;
import com.bhagwat.scm.paymentService.repository.WalletTransferRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Debit a wallet and pay out to a bank account through Cashfree Payouts.
 *
 * Flow (no remote call inside a database transaction):
 *   1. Transaction 1: lock + debit the wallet, write the DEBIT ledger entry, save the transfer as
 *      PAYOUT_PENDING. Commit.
 *   2. PayoutExecutor calls Cashfree (no transaction).
 *   3. Transaction 2 (inside the executor): PAYOUT_INITIATED, or on a definite rejection the wallet is
 *      re-credited and the transfer is REVERSED. A timeout leaves PAYOUT_PENDING for PayoutReconciliationJob.
 *   4. Payout webhook SUCCESS -> COMPLETED; FAILED -> debit reversed (WalletWebhookHandler).
 *
 * This method is intentionally not @Transactional. Idempotency on the transfer is the caller's job (the
 * idempotency key is unique on wallet_transfers; a duplicate insert fails before any money moves).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WalletToAccountTransferService {

    private final WalletBalanceService        balanceService;
    private final WalletTransferRepository    transferRepo;
    private final WalletTransactionRepository txnRepo;
    private final WalletAuditService          auditService;
    private final PayoutExecutor              payoutExecutor;
    private final TransactionTemplate         tx;

    public WalletTransfer execute(WalletTransfer transfer) {
        log.info("W2A transfer: transferId={} srcWallet={} dstAccount={} amount={}",
                transfer.getTransferId(), transfer.getSourceWalletId(),
                transfer.getDestinationAccountNumber(), transfer.getAmount());

        // ── Transaction 1: debit + record intent ───────────────────────────────
        WalletTransfer pending = tx.execute(st -> debitAndRecordIntent(transfer));

        auditService.recordTransferEvent(AuditEventType.TRANSFER_INITIATED,
                pending.getTransferId(), null, WalletTransferStatus.PAYOUT_PENDING.name(),
                "W2A: " + pending.getAmount() + " from wallet " + pending.getSourceWalletId()
                        + " to account " + pending.getDestinationAccountNumber());

        // ── Cashfree call + transaction 2 ──────────────────────────────────────
        return payoutExecutor.dispatch(pending.getTransferId());
    }

    private WalletTransfer debitAndRecordIntent(WalletTransfer transfer) {
        BigDecimal balanceBefore = balanceService.debit(
                transfer.getSourceWalletId(),
                transfer.getSourceWalletType(),
                transfer.getAmount());

        transfer.setStatus(WalletTransferStatus.PAYOUT_PENDING);
        WalletTransfer saved = transferRepo.save(transfer);

        txnRepo.save(WalletTransaction.builder()
                .transactionId(UUID.randomUUID().toString())
                .transferId(saved.getTransferId())
                .walletId(saved.getSourceWalletId())
                .walletType(saved.getSourceWalletType())
                .transactionType(WalletTransactionType.DEBIT)
                .amount(saved.getAmount())
                .balanceBefore(balanceBefore)
                .balanceAfter(balanceBefore.subtract(saved.getAmount()))
                .currency(saved.getCurrency())
                .description("W2A debit → " + saved.getDestinationAccountNumber())
                .build());

        auditService.record(AuditEventType.BALANCE_DEBITED,
                saved.getSourceWalletId(), saved.getSourceWalletType(),
                saved.getTransferId(),
                balanceBefore.toString(), balanceBefore.subtract(saved.getAmount()).toString(),
                saved.getInitiatedBy(),
                "W2A debit: " + saved.getAmount());
        return saved;
    }
}
