package com.bhagwat.scm.paymentService.service.wallet;

import com.bhagwat.scm.paymentService.common.WalletTransferStatus;
import com.bhagwat.scm.paymentService.config.CashfreePayoutProperties;
import com.bhagwat.scm.paymentService.entity.wallet.WalletTransfer;
import com.bhagwat.scm.paymentService.repository.WalletTransferRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Resolves transfers stuck in PAYOUT_PENDING (payout call timed out, or the process died between commit and the
 * Cashfree call) by asking Cashfree for the transfer status. See {@link PayoutExecutor#reconcile(String)}.
 * Only PAYOUT_PENDING is handled here; PAYOUT_INITIATED is finished by the payout webhook.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PayoutReconciliationJob {

    private final WalletTransferRepository transferRepo;
    private final PayoutExecutor executor;
    private final CashfreePayoutProperties props;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    /** Arbitrary constant identifying this job in pg_try_advisory_xact_lock. */
    static final long ADVISORY_LOCK_KEY = 7_204_001L;

    @Scheduled(fixedDelayString = "${cashfree.payout.reconcile.poll-ms:60000}",
               initialDelayString = "${cashfree.payout.reconcile.initial-delay-ms:60000}")
    public void run() {
        if (!props.getReconcile().isEnabled()) return;
        reconcileOnce();
    }

    /**
     * Runs one pass while holding a transaction-scoped Postgres advisory lock, so only one instance reconciles at
     * a time. The lock transaction touches no money state; each payout is finished in its own REQUIRES_NEW
     * transaction inside {@link PayoutExecutor}.
     *
     * @return number of transfers examined, or 0 when another instance holds the lock
     */
    public int reconcileOnce() {
        Integer n = tx.execute(st -> {
            Boolean got = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, ADVISORY_LOCK_KEY);
            if (!Boolean.TRUE.equals(got)) {
                log.debug("Payout reconciliation skipped: another instance holds the advisory lock");
                return 0;
            }
            return reconcileLocked();
        });
        return n == null ? 0 : n;
    }
    private int reconcileLocked() {
        LocalDateTime cutoff = LocalDateTime.now().minusSeconds(props.getReconcile().getMinAgeSeconds());
        List<WalletTransfer> stuck = transferRepo.findByStatusAndUpdatedAtBeforeOrderByUpdatedAtAsc(
                WalletTransferStatus.PAYOUT_PENDING, cutoff, PageRequest.of(0, props.getReconcile().getBatchSize()));
        for (WalletTransfer t : stuck) {
            try {
                executor.reconcile(t.getTransferId());
            } catch (Exception e) {
                log.error("Payout reconciliation failed for transferId={}: {}", t.getTransferId(), e.toString());
            }
        }
        if (!stuck.isEmpty()) log.info("Payout reconciliation examined {} transfer(s)", stuck.size());
        return stuck.size();
    }
}
