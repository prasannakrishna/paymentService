package com.bhagwat.scm.paymentService.service.wallet;

import com.bhagwat.scm.paymentService.common.*;
import com.bhagwat.scm.paymentService.dto.cashfree.payout.CfPayoutTransferRequest;
import com.bhagwat.scm.paymentService.dto.cashfree.payout.CfPayoutTransferResponse;
import com.bhagwat.scm.paymentService.entity.wallet.WalletTransaction;
import com.bhagwat.scm.paymentService.entity.wallet.WalletTransfer;
import com.bhagwat.scm.paymentService.exception.PaymentGatewayException;
import com.bhagwat.scm.paymentService.repository.WalletTransactionRepository;
import com.bhagwat.scm.paymentService.repository.WalletTransferRepository;
import com.bhagwat.scm.paymentService.rest.PayoutGateway;
import com.bhagwat.scm.paymentService.streaming.producer.PaymentEventPublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

/**
 * Sends a payout to Cashfree for a transfer that is in {@code PAYOUT_PENDING}, outside any DB transaction.
 *
 * The caller has already committed the intent (wallet debited, or payment collected, status PAYOUT_PENDING).
 * This class then:
 *   1. calls the payout provider (no transaction open);
 *   2. in a short new transaction records the result:
 *        accepted            -> PAYOUT_INITIATED
 *        definite rejection  -> W2A: wallet re-credited, REVERSED / A2A: FAILED
 *        outcome unknown     -> unchanged, PAYOUT_PENDING (the reconciliation job resolves it)
 *
 * Definite rejection = HTTP 4xx from Cashfree except 408, 409 and 429. Everything else (5xx, timeouts, network
 * errors, conflicts) is treated as unknown, because the payout may or may not exist at Cashfree. Re-sending
 * is safe because Cashfree de-duplicates on transfer_id.
 *
 * All DB work here runs in REQUIRES_NEW transactions so it is also correct when invoked from an afterCommit hook.
 */
@Slf4j
@Component
public class PayoutExecutor {

    private final WalletTransferRepository transferRepo;
    private final WalletTransactionRepository txnRepo;
    private final WalletBalanceService balanceService;
    private final WalletAuditService auditService;
    private final PayoutGateway payoutGateway;
    private final PaymentEventPublisher eventPublisher;
    private final TransactionTemplate newTx;

    public PayoutExecutor(WalletTransferRepository transferRepo, WalletTransactionRepository txnRepo,
                          WalletBalanceService balanceService, WalletAuditService auditService,
                          PayoutGateway payoutGateway, PaymentEventPublisher eventPublisher,
                          PlatformTransactionManager txManager) {
        this.transferRepo = transferRepo;
        this.txnRepo = txnRepo;
        this.balanceService = balanceService;
        this.auditService = auditService;
        this.payoutGateway = payoutGateway;
        this.eventPublisher = eventPublisher;
        this.newTx = new TransactionTemplate(txManager);
        this.newTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Dispatches once the surrounding transaction (if any) has committed. Never throws. */
    public void dispatchAfterCommit(String transferId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    safeDispatch(transferId);
                }
            });
        } else {
            safeDispatch(transferId);
        }
    }

    private void safeDispatch(String transferId) {
        try {
            dispatch(transferId);
        } catch (Exception e) {
            log.error("Payout dispatch failed unexpectedly, left PAYOUT_PENDING for reconciliation: transferId={}",
                    transferId, e);
        }
    }

    /** Calls the provider for a PAYOUT_PENDING transfer and records the outcome. Returns the transfer as stored. */
    public WalletTransfer dispatch(String transferId) {
        WalletTransfer transfer = newTx.execute(st -> transferRepo.findById(transferId).orElse(null));
        if (transfer == null) {
            throw new IllegalArgumentException("Transfer not found: " + transferId);
        }
        if (transfer.getStatus() != WalletTransferStatus.PAYOUT_PENDING) {
            log.info("Payout dispatch skipped, transfer not PAYOUT_PENDING: transferId={} status={}",
                    transferId, transfer.getStatus());
            return transfer;
        }
        CfPayoutTransferRequest request = buildRequest(transfer);

        CfPayoutTransferResponse response;
        try {
            response = payoutGateway.initiateTransfer(request);      // no DB transaction open here
        } catch (PaymentGatewayException e) {
            if (isDefiniteRejection(e)) {
                log.error("Payout rejected by Cashfree: transferId={} status={} msg={}",
                        transferId, e.getHttpStatus(), e.getMessage());
                return newTx.execute(st -> failPayout(transferId, "Payout rejected: " + e.getMessage()));
            }
            log.warn("Payout outcome unknown, staying PAYOUT_PENDING for reconciliation: transferId={} cause={}",
                    transferId, e.getMessage());
            return transfer;
        } catch (RuntimeException e) {
            log.warn("Payout outcome unknown (unexpected error), staying PAYOUT_PENDING: transferId={} cause={}",
                    transferId, e.toString());
            return transfer;
        }
        return newTx.execute(st -> markInitiated(transferId, response));
    }

    /**
     * Resolves a stuck PAYOUT_PENDING transfer by asking Cashfree what it knows. Never throws for provider errors.
     */
    public WalletTransfer reconcile(String transferId) {
        WalletTransfer transfer = newTx.execute(st -> transferRepo.findById(transferId).orElse(null));
        if (transfer == null || transfer.getStatus() != WalletTransferStatus.PAYOUT_PENDING) {
            return transfer;
        }
        Optional<CfPayoutTransferResponse> remote;
        try {
            remote = payoutGateway.getTransferStatus(payoutTransferId(transfer));
        } catch (Exception e) {
            log.warn("Payout status query failed, will retry later: transferId={} cause={}", transferId, e.toString());
            return transfer;
        }
        if (remote.isEmpty()) {
            log.info("Cashfree has no record of payout, re-sending (idempotent on transfer_id): transferId={}", transferId);
            return dispatch(transferId);
        }
        CfPayoutTransferResponse r = remote.get();
        String status = r.getTransferStatus() == null ? "" : r.getTransferStatus().toUpperCase();
        log.info("Payout reconciliation: transferId={} cashfreeStatus={}", transferId, status);
        return switch (status) {
            case "SUCCESS" -> newTx.execute(st -> markCompleted(transferId, r));
            case "FAILED", "REJECTED", "REVERSED", "CANCELLED" ->
                    newTx.execute(st -> failPayout(transferId, "Payout " + status.toLowerCase() + " at Cashfree"
                            + (r.getMessage() != null ? ": " + r.getMessage() : "")));
            default -> newTx.execute(st -> markInitiated(transferId, r));   // RECEIVED / PENDING / PROCESSING
        };
    }

    // ── Outcome recording (each runs inside a REQUIRES_NEW transaction) ──────────────────────────────

    private WalletTransfer markInitiated(String transferId, CfPayoutTransferResponse response) {
        WalletTransfer t = transferRepo.findById(transferId).orElseThrow();
        if (t.getStatus() != WalletTransferStatus.PAYOUT_PENDING) {
            return t;   // a webhook got there first
        }
        t.setCfPayoutId(response.getCfTransferId());
        t.setStatus(WalletTransferStatus.PAYOUT_INITIATED);
        t = transferRepo.save(t);
        auditService.recordTransferEvent(AuditEventType.TRANSFER_PAYOUT_INITIATED, transferId,
                WalletTransferStatus.PAYOUT_PENDING.name(), WalletTransferStatus.PAYOUT_INITIATED.name(),
                "Payout initiated: cfTransferId=" + response.getCfTransferId());
        return t;
    }

    private WalletTransfer markCompleted(String transferId, CfPayoutTransferResponse response) {
        WalletTransfer t = transferRepo.findById(transferId).orElseThrow();
        if (t.getStatus() != WalletTransferStatus.PAYOUT_PENDING) {
            return t;
        }
        t.setCfPayoutId(response.getCfTransferId());
        t.setBankReference(response.getTransferUtr());
        t.setStatus(WalletTransferStatus.COMPLETED);
        t = transferRepo.save(t);
        auditService.recordTransferEvent(AuditEventType.TRANSFER_COMPLETED, transferId,
                WalletTransferStatus.PAYOUT_PENDING.name(), WalletTransferStatus.COMPLETED.name(),
                "Payout settled (found by reconciliation): utr=" + response.getTransferUtr());
        eventPublisher.publishWalletPaymentSuccess(t);
        return t;
    }

    /** W2A: give the money back to the source wallet and mark REVERSED. A2A: mark FAILED (funds were collected). */
    private WalletTransfer failPayout(String transferId, String reason) {
        WalletTransfer t = transferRepo.findById(transferId).orElseThrow();
        if (t.getStatus() != WalletTransferStatus.PAYOUT_PENDING) {
            return t;
        }
        String r = reason.length() > 490 ? reason.substring(0, 490) : reason;
        if (t.getTransferType() == TransferType.WALLET_TO_ACCOUNT) {
            java.math.BigDecimal before = balanceService.credit(t.getSourceWalletId(), t.getSourceWalletType(), t.getAmount());
            txnRepo.save(WalletTransaction.builder()
                    .transactionId(UUID.randomUUID().toString())
                    .transferId(t.getTransferId())
                    .walletId(t.getSourceWalletId())
                    .walletType(t.getSourceWalletType())
                    .transactionType(WalletTransactionType.CREDIT)
                    .amount(t.getAmount())
                    .balanceBefore(before)
                    .balanceAfter(before.add(t.getAmount()))
                    .currency(t.getCurrency())
                    .description("W2A reversal: payout failed")
                    .build());
            t.setStatus(WalletTransferStatus.REVERSED);
            t.setFailureReason(r);
            t = transferRepo.save(t);
            auditService.recordTransferEvent(AuditEventType.TRANSFER_REVERSED, transferId,
                    WalletTransferStatus.PAYOUT_PENDING.name(), WalletTransferStatus.REVERSED.name(),
                    "Debit reversed: " + r);
        } else {
            t.setStatus(WalletTransferStatus.FAILED);
            t.setFailureReason(r);
            t = transferRepo.save(t);
            auditService.recordTransferEvent(AuditEventType.TRANSFER_FAILED, transferId,
                    WalletTransferStatus.PAYOUT_PENDING.name(), WalletTransferStatus.FAILED.name(), r);
        }
        return t;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    static boolean isDefiniteRejection(PaymentGatewayException e) {
        int code = e.getHttpStatus() == null ? 0 : e.getHttpStatus().value();
        return code >= 400 && code < 500 && code != 408 && code != 409 && code != 429;
    }

    /** The id Cashfree knows the payout by (A2A payouts carry a PAYOUT- prefix). */
    static String payoutTransferId(WalletTransfer t) {
        return t.getTransferType() == TransferType.ACCOUNT_TO_ACCOUNT ? "PAYOUT-" + t.getTransferId() : t.getTransferId();
    }

    private CfPayoutTransferRequest buildRequest(WalletTransfer t) {
        return CfPayoutTransferRequest.builder()
                .transferId(payoutTransferId(t))
                .transferAmount(t.getNetAmount())
                .transferRemarks(t.getDescription())
                .beneficiary(CfPayoutTransferRequest.CfPayoutBeneficiary.builder()
                        .beneficiaryName(t.getDestinationAccountName())
                        .bankAccount(CfPayoutTransferRequest.CfPayoutBeneficiary.BankAccount.builder()
                                .accountNumber(t.getDestinationAccountNumber())
                                .accountIfsc(t.getDestinationIfsc())
                                .build())
                        .build())
                .build();
    }
}
