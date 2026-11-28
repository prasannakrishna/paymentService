package com.bhagwat.scm.paymentService.service.wallet;

import com.bhagwat.scm.paymentService.common.WalletStatus;
import com.bhagwat.scm.paymentService.common.WalletType;
import com.bhagwat.scm.paymentService.entity.wallet.EnterpriseWallet;
import com.bhagwat.scm.paymentService.entity.wallet.IndividualWallet;
import com.bhagwat.scm.paymentService.exception.InsufficientBalanceException;
import com.bhagwat.scm.paymentService.exception.WalletFrozenException;
import com.bhagwat.scm.paymentService.exception.WalletNotFoundException;
import com.bhagwat.scm.paymentService.repository.EnterpriseWalletRepository;
import com.bhagwat.scm.paymentService.repository.IndividualWalletRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/**
 * Low-level balance mutation service.
 *
 * ALL balance changes in the system must go through {@code debit()} or {@code credit()}.
 * Both methods take a pessimistic row lock; the entities keep @Version as a second guard.
 *
 * Returns the balance BEFORE the change (needed for WalletTransaction ledger entries).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WalletBalanceService {

    private final EnterpriseWalletRepository enterpriseRepo;
    private final IndividualWalletRepository  individualRepo;

    // ── Debit / Credit ────────────────────────────────────────────────────────

    /**
     * Debit {@code amount} from a wallet. Returns balance BEFORE debit.
     * Takes a pessimistic row lock (SELECT ... FOR UPDATE) so concurrent debits serialize
     * and the balance check cannot be overdrawn. Joins the caller's transaction.
     */
    @Transactional
    public BigDecimal debit(String walletId, WalletType walletType, BigDecimal amount) {
        return applyDebit(walletId, walletType, amount);
    }

    /**
     * Credit {@code amount} to a wallet. Returns balance BEFORE credit.
     * Takes a pessimistic row lock. Joins the caller's transaction.
     */
    @Transactional
    public BigDecimal credit(String walletId, WalletType walletType, BigDecimal amount) {
        return applyCredit(walletId, walletType, amount);
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    private BigDecimal applyDebit(String walletId, WalletType walletType, BigDecimal amount) {
        if (walletType == WalletType.ENTERPRISE) {
            EnterpriseWallet wallet = enterpriseRepo.findByIdWithLock(walletId)
                    .orElseThrow(() -> new WalletNotFoundException(walletId));
            assertActive(wallet.getStatus(), walletId);
            if (wallet.getBalance().compareTo(amount) < 0) {
                throw new InsufficientBalanceException(walletId, wallet.getBalance(), amount);
            }
            BigDecimal before = wallet.getBalance();
            wallet.setBalance(before.subtract(amount));
            enterpriseRepo.save(wallet);
            log.debug("DEBIT enterprise wallet: walletId={} amount={} newBalance={}", walletId, amount, wallet.getBalance());
            return before;
        } else {
            IndividualWallet wallet = individualRepo.findByIdWithLock(walletId)
                    .orElseThrow(() -> new WalletNotFoundException(walletId));
            assertActive(wallet.getStatus(), walletId);
            if (wallet.getBalance().compareTo(amount) < 0) {
                throw new InsufficientBalanceException(walletId, wallet.getBalance(), amount);
            }
            BigDecimal before = wallet.getBalance();
            wallet.setBalance(before.subtract(amount));
            individualRepo.save(wallet);
            log.debug("DEBIT individual wallet: walletId={} amount={} newBalance={}", walletId, amount, wallet.getBalance());
            return before;
        }
    }

    private BigDecimal applyCredit(String walletId, WalletType walletType, BigDecimal amount) {
        if (walletType == WalletType.ENTERPRISE) {
            EnterpriseWallet wallet = enterpriseRepo.findByIdWithLock(walletId)
                    .orElseThrow(() -> new WalletNotFoundException(walletId));
            assertActive(wallet.getStatus(), walletId);
            BigDecimal before = wallet.getBalance();
            wallet.setBalance(before.add(amount));
            enterpriseRepo.save(wallet);
            log.debug("CREDIT enterprise wallet: walletId={} amount={} newBalance={}", walletId, amount, wallet.getBalance());
            return before;
        } else {
            IndividualWallet wallet = individualRepo.findByIdWithLock(walletId)
                    .orElseThrow(() -> new WalletNotFoundException(walletId));
            assertActive(wallet.getStatus(), walletId);
            BigDecimal before = wallet.getBalance();
            wallet.setBalance(before.add(amount));
            individualRepo.save(wallet);
            log.debug("CREDIT individual wallet: walletId={} amount={} newBalance={}", walletId, amount, wallet.getBalance());
            return before;
        }
    }

    private void assertActive(WalletStatus status, String walletId) {
        if (status == WalletStatus.FROZEN || status == WalletStatus.CLOSED) {
            throw new WalletFrozenException(walletId);
        }
    }
}
