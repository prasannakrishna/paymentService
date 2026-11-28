package com.bhagwat.scm.paymentService.rest;

import com.bhagwat.scm.paymentService.dto.cashfree.payout.CfPayoutTransferRequest;
import com.bhagwat.scm.paymentService.dto.cashfree.payout.CfPayoutTransferResponse;

import java.util.Optional;

/** What the payout flows need from the payout provider. Implemented by {@link CashfreePayoutClient}. */
public interface PayoutGateway {

    /**
     * Sends a payout. The provider treats {@code transfer_id} as the idempotency key, so repeating a call for
     * the same id is safe.
     *
     * @throws com.bhagwat.scm.paymentService.exception.PaymentGatewayException 4xx = rejected (definite);
     *         5xx or network problems = outcome unknown
     */
    CfPayoutTransferResponse initiateTransfer(CfPayoutTransferRequest request);

    /** Looks a transfer up by our transfer id. Empty when the provider has no such transfer. */
    Optional<CfPayoutTransferResponse> getTransferStatus(String transferId);
}
