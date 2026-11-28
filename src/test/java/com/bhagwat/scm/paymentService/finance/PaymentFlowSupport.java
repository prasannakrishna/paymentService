package com.bhagwat.scm.paymentService.finance;

import com.bhagwat.scm.paymentService.common.TransactionStatus;
import com.bhagwat.scm.paymentService.entity.PaymentTransaction;
import com.bhagwat.scm.paymentService.service.WebhookSignatureVerifierTest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** Shared builders for the payment.collected tests. */
final class PaymentFlowSupport {
    private PaymentFlowSupport() { }

    static PaymentTransaction pendingTxn(String id, String orderId, String amount) {
        return PaymentTransaction.builder()
                .transactionId(id).orderId(orderId).idempotencyKey(orderId)
                .status(TransactionStatus.PENDING_PAYMENT)
                .amount(new BigDecimal(amount)).currency("INR")
                .debitorId("CUST-1").creditorId("SELLER-1")
                .cfOrderId("cf-" + id)
                .invoiceIds(new ArrayList<>(List.of("INV-1", "INV-2")))
                .payerPartyId("CUST-1").payerType("CUSTOMER").collectionAccount("ESCROW")
                .build();
    }

    static String successWebhook(String orderId, String amount, String currency) {
        return "{\"type\":\"PAYMENT_SUCCESS_WEBHOOK\",\"event_time\":\"2025-01-01T10:00:00+05:30\",\"data\":{"
                + "\"order\":{\"order_id\":\"" + orderId + "\",\"order_amount\":" + amount + ",\"order_currency\":\"INR\"},"
                + "\"payment\":{\"cf_payment_id\":\"CFP-9\",\"payment_status\":\"SUCCESS\",\"payment_amount\":" + amount
                + ",\"payment_currency\":\"" + currency + "\",\"bank_reference\":\"BANK-REF-1\",\"payment_group\":\"upi\"}}}";
    }

    /** Returns {timestamp, signature}: a fresh epoch-seconds timestamp and its HMAC for the secret. */
    static String[] sign(String secret, String body) throws Exception {
        String ts = String.valueOf(Instant.now().getEpochSecond());
        return new String[]{ts, WebhookSignatureVerifierTest.sign(secret, ts, body)};
    }
}
