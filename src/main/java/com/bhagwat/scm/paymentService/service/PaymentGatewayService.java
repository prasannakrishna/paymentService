package com.bhagwat.scm.paymentService.service;

import com.bhagwat.scm.paymentService.common.TransactionStatus;
import com.bhagwat.scm.paymentService.config.CashfreeProperties;
import com.bhagwat.scm.paymentService.dto.*;
import com.bhagwat.scm.paymentService.dto.cashfree.*;
import com.bhagwat.scm.paymentService.entity.PaymentTransaction;
import com.bhagwat.scm.paymentService.exception.DuplicatePaymentException;
import com.bhagwat.scm.paymentService.exception.PaymentGatewayException;
import com.bhagwat.scm.paymentService.repository.PaymentTransactionRepository;
import com.bhagwat.scm.paymentService.rest.CashfreeGatewayClient;
import com.bhagwat.scm.paymentService.streaming.producer.PaymentEventPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.math.BigDecimal;

import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

/**
 * Orchestrates the complete payment lifecycle with the Cashfree PG gateway.
 *
 * Flow:
 *   1. Validate request + idempotency check
 *   2. Persist PaymentTransaction (status=INITIATED)
 *   3. Call Cashfree to create order
 *   4. Update transaction (status=PENDING_PAYMENT, store cfOrderId, paymentLink)
 *   5. Return payment link to client
 *   6. On webhook: verify signature, update status, handle idempotency
 *   7. Status endpoint: merge DB record with live Cashfree order status
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaymentGatewayService {

    private final CashfreeGatewayClient cashfreeClient;
    private final PaymentTransactionRepository transactionRepo;
    private final CashfreeProperties cashfreeProps;
    private final WebhookSignatureVerifier signatureVerifier;
    private final PaymentEventPublisher paymentEventPublisher;
    private final TransactionTemplate tx;

    // ── Initiate Payment ──────────────────────────────────────────────────────

    /**
     * Initiates a payment by creating a Cashfree order and returning a hosted checkout link.
     *
     * Idempotency: if a transaction for the same {@code idempotencyKey} (defaults to orderId)
     * already exists in PENDING_PAYMENT, PROCESSING, or SUCCESS state, the existing
     * transaction details are returned without creating a new Cashfree order.
     */
    @Transactional
    public InitiatePaymentResponse initiatePayment(InitiatePaymentRequest request) {
        String idempotencyKey = resolveIdempotencyKey(request);

        // ── Idempotency check ──────────────────────────────────────────────────
        return transactionRepo.findByIdempotencyKey(idempotencyKey)
                .map(existing -> {
                    if (isTerminalOrActive(existing.getStatus())) {
                        log.info("Idempotent return for existing transaction: transactionId={} status={}",
                                existing.getTransactionId(), existing.getStatus());
                        return buildInitiateResponse(existing, "Existing payment returned (idempotent)");
                    }
                    // Was INITIATED but Cashfree call failed previously — retry below
                    return null;
                })
                .orElseGet(() -> createNewPayment(request, idempotencyKey));
    }

    private InitiatePaymentResponse createNewPayment(InitiatePaymentRequest request, String idempotencyKey) {
        // ── Persist INITIATED record ───────────────────────────────────────────
        PaymentTransaction txn = buildInitialTransaction(request, idempotencyKey);
        txn = transactionRepo.save(txn);
        log.info("Payment transaction created: transactionId={} orderId={} amount={}",
                txn.getTransactionId(), txn.getOrderId(), txn.getAmount());

        // ── Create Cashfree order ──────────────────────────────────────────────
        CfCreateOrderRequest cfRequest = buildCfOrderRequest(request, txn.getTransactionId());
        CfCreateOrderResponse cfResponse;
        try {
            cfResponse = cashfreeClient.createOrder(cfRequest);
        } catch (PaymentGatewayException e) {
            // Mark as FAILED and re-throw so the client gets an error
            txn.transitionTo(TransactionStatus.FAILED);
            txn.setFailureReason("Gateway error during order creation: " + e.getMessage());
            transactionRepo.save(txn);
            throw e;
        }

        // ── Update transaction with Cashfree details ───────────────────────────
        txn.transitionTo(TransactionStatus.PENDING_PAYMENT);
        txn.setCfOrderId(cfResponse.getCfOrderId());
        txn.setPaymentSessionId(cfResponse.getPaymentSessionId());
        txn.setPaymentLink(cfResponse.getHostedCheckoutUrl());
        txn.setOrderExpiryTime(cfResponse.getOrderExpiryTime());
        txn.setGatewayOrderStatus(cfResponse.getOrderStatus());
        txn = transactionRepo.save(txn);

        log.info("Cashfree order created and transaction updated: transactionId={} cfOrderId={} status={}",
                txn.getTransactionId(), txn.getCfOrderId(), txn.getStatus());

        return buildInitiateResponse(txn, "Payment initiated successfully");
    }

    // ── Get Status ────────────────────────────────────────────────────────────

    /**
     * Returns the current status of a payment transaction.
     * Merges locally stored data with a live Cashfree order status poll.
     */
    public PaymentStatusResponse getStatus(String transactionId) {
        PaymentTransaction txn = transactionRepo.findById(transactionId)
                .orElseThrow(() -> new IllegalArgumentException("Transaction not found: " + transactionId));

        // For terminal states, return stored data without hitting Cashfree
        if (PaymentTransaction.isTerminal(txn.getStatus())) {
            return buildStatusResponse(txn, null);
        }

        // Active state: poll Cashfree (outside any DB transaction)
        CfOrderStatusResponse liveStatus = null;
        try {
            if (txn.getCfOrderId() != null) {
                liveStatus = cashfreeClient.getOrderStatus(txn.getOrderId());
            }
        } catch (PaymentGatewayException e) {
            log.warn("Could not fetch live Cashfree status for transactionId={}: {}",
                    transactionId, e.getMessage());
        }

        // A status check that finds the order PAID settles the transaction (and emits payment.collected once).
        if (liveStatus != null && "PAID".equalsIgnoreCase(liveStatus.getOrderStatus())) {
            final CfOrderStatusResponse live = liveStatus;
            PaymentTransaction updated = tx.execute(st -> applyLiveSuccess(transactionId, live));
            if (updated != null) {
                return buildStatusResponse(updated, liveStatus);
            }
        }
        return buildStatusResponse(txn, liveStatus);
    }

    /** Runs inside a transaction. Re-loads the row so the decision uses current state. */
    private PaymentTransaction applyLiveSuccess(String transactionId, CfOrderStatusResponse live) {
        PaymentTransaction txn = transactionRepo.findById(transactionId).orElse(null);
        if (txn == null) return null;
        CfPaymentDetail ok = live.getPayments() == null ? null : live.getPayments().stream()
                .filter(p -> "SUCCESS".equalsIgnoreCase(p.getPaymentStatus()))
                .findFirst().orElse(null);
        if (ok == null) return txn;
        settleSuccess(txn, ok.getCfPaymentId(), ok.getBankReference(), ok.getPaymentAmount(),
                ok.getPaymentCurrency() != null ? ok.getPaymentCurrency() : live.getOrderCurrency(),
                null, "status-check");
        return transactionRepo.save(txn);
    }

    // ── Process Webhook ───────────────────────────────────────────────────────

    /**
     * Processes a Cashfree payment webhook.
     *
     * Steps:
     *   1. Verify HMAC-SHA256 signature
     *   2. Parse payload
     *   3. Look up transaction by orderId
     *   4. Idempotency: skip if already in terminal state from a previous webhook
     *   5. Update status based on event type
     */
    @Transactional
    public void processWebhook(String rawBody, String signature, String timestamp) {
        // ── Signature verification ─────────────────────────────────────────────
        if (!signatureVerifier.verify(timestamp, rawBody, signature)) {
            log.error("Webhook signature verification FAILED. timestamp={}", timestamp);
            throw new PaymentGatewayException(
                    "Invalid webhook signature", HttpStatus.UNAUTHORIZED);
        }

        CfWebhookPayload payload;
        try {
            payload = parseWebhookPayload(rawBody);
        } catch (Exception e) {
            log.error("Failed to parse webhook payload: {}", e.getMessage());
            throw new PaymentGatewayException(
                    "Malformed webhook payload", HttpStatus.BAD_REQUEST);
        }

        String cfOrderId    = payload.getData().getOrder().getOrderId();   // actually our orderId
        String eventType    = payload.getType();
        String paymentStatus = payload.getData().getPayment().getPaymentStatus();

        log.info("Webhook received: event={} orderId={} paymentStatus={}",
                eventType, cfOrderId, paymentStatus);

        PaymentTransaction txn = transactionRepo.findByOrderId(cfOrderId)
                .orElseGet(() -> transactionRepo.findByCfOrderId(cfOrderId).orElse(null));

        if (txn == null) {
            log.error("No transaction found for webhook orderId={}", cfOrderId);
            // Return 200 to Cashfree to prevent retries for truly unknown orders
            return;
        }

        // Idempotency / state guard: a terminal state never changes. A late SUCCESS after a failed or
        // cancelled attempt means money may have been taken for a transaction we closed: flag it for review.
        if (PaymentTransaction.isTerminal(txn.getStatus())) {
            if ("PAYMENT_SUCCESS_WEBHOOK".equals(eventType) && txn.getStatus() != TransactionStatus.SUCCESS
                    && !txn.isReviewFlagged()) {
                flagForReview(txn, "SUCCESS webhook received after transaction was " + txn.getStatus());
                transactionRepo.save(txn);
            } else {
                log.info("Ignoring duplicate webhook for terminal transaction: transactionId={} status={}",
                        txn.getTransactionId(), txn.getStatus());
            }
            return;
        }

        // ── Apply status transition ────────────────────────────────────────────
        applyWebhookStatus(txn, payload);
        transactionRepo.save(txn);
        log.info("Transaction updated from webhook: transactionId={} newStatus={} paymentStatus={}",
                txn.getTransactionId(), txn.getStatus(), paymentStatus);
    }

    // ── Builders ──────────────────────────────────────────────────────────────

    private PaymentTransaction buildInitialTransaction(InitiatePaymentRequest req, String idempotencyKey) {
        return PaymentTransaction.builder()
                .transactionId(UUID.randomUUID().toString())
                .orderId(req.getOrderId())
                .idempotencyKey(idempotencyKey)
                .status(TransactionStatus.INITIATED)
                .amount(req.getAmount())
                .currency(req.getCurrency())
                .paymentMethod(req.getPreferredPaymentMethod())
                // Debitor
                .debitorId(req.getDebitor().getDebitorId())
                .debitorName(req.getDebitor().getName())
                .debitorEmail(req.getDebitor().getEmail())
                .debitorPhone(req.getDebitor().getPhone())
                // Creditor
                .creditorId(req.getCreditor().getCreditorId())
                .creditorName(req.getCreditor().getName())
                .creditorAccount(req.getCreditor().getAccountNumber())
                .creditorIfsc(req.getCreditor().getIfscCode())
                // Finance linkage
                .invoiceIds(req.getInvoiceIds() == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(req.getInvoiceIds()))
                .payerPartyId(req.getPayerPartyId() != null ? req.getPayerPartyId() : req.getDebitor().getDebitorId())
                .payerType(req.getPayerType() != null ? req.getPayerType() : "CUSTOMER")
                .collectionAccount(req.getCollectionAccount() != null ? req.getCollectionAccount() : "ESCROW")
                .build();
    }

    private CfCreateOrderRequest buildCfOrderRequest(InitiatePaymentRequest req, String transactionId) {
        String expiryTime = ZonedDateTime.now()
                .plusMinutes(cashfreeProps.getOrderExpiryMinutes())
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);

        return CfCreateOrderRequest.builder()
                .orderId(req.getOrderId())
                .orderAmount(req.getAmount())
                .orderCurrency(req.getCurrency())
                .orderNote(req.getDescription())
                .orderExpiryTime(expiryTime)
                .customerDetails(CfCustomerDetails.builder()
                        .customerId(req.getDebitor().getDebitorId())
                        .customerName(req.getDebitor().getName())
                        .customerEmail(req.getDebitor().getEmail())
                        .customerPhone(req.getDebitor().getPhone())
                        .build())
                .orderMeta(CfOrderMeta.builder()
                        .returnUrl(cashfreeProps.getReturnUrl() + "?order_id={order_id}&txn_id=" + transactionId)
                        .notifyUrl(cashfreeProps.getWebhookUrl())
                        .build())
                .build();
    }

    private InitiatePaymentResponse buildInitiateResponse(PaymentTransaction txn, String message) {
        return InitiatePaymentResponse.builder()
                .transactionId(txn.getTransactionId())
                .orderId(txn.getOrderId())
                .cfOrderId(txn.getCfOrderId())
                .status(txn.getStatus())
                .amount(txn.getAmount())
                .currency(txn.getCurrency())
                .paymentLink(txn.getPaymentLink())
                .paymentSessionId(txn.getPaymentSessionId())
                .expiresAt(txn.getOrderExpiryTime())
                .initiatedAt(txn.getInitiatedAt())
                .message(message)
                .build();
    }

    private PaymentStatusResponse buildStatusResponse(PaymentTransaction txn, CfOrderStatusResponse live) {
        String gatewayPaymentStatus = null;
        if (live != null && live.getPayments() != null && !live.getPayments().isEmpty()) {
            gatewayPaymentStatus = live.getPayments().get(0).getPaymentStatus();
        }

        return PaymentStatusResponse.builder()
                .transactionId(txn.getTransactionId())
                .orderId(txn.getOrderId())
                .cfOrderId(txn.getCfOrderId())
                .status(txn.getStatus())
                .gatewayOrderStatus(live != null ? live.getOrderStatus() : txn.getGatewayOrderStatus())
                .gatewayPaymentStatus(gatewayPaymentStatus != null ? gatewayPaymentStatus : txn.getGatewayPaymentStatus())
                .amount(txn.getAmount())
                .currency(txn.getCurrency())
                .debitorId(txn.getDebitorId())
                .creditorId(txn.getCreditorId())
                .bankReference(txn.getBankReference())
                .failureReason(txn.getFailureReason())
                .initiatedAt(txn.getInitiatedAt())
                .updatedAt(txn.getUpdatedAt())
                .message(describeStatus(txn.getStatus()))
                .build();
    }

    // ── Webhook helpers ───────────────────────────────────────────────────────

    private void applyWebhookStatus(PaymentTransaction txn, CfWebhookPayload payload) {
        String eventType     = payload.getType();
        CfWebhookPayload.CfWebhookPayment payment = payload.getData().getPayment();
        CfWebhookPayload.CfWebhookOrder order = payload.getData().getOrder();

        txn.setWebhookReceived(true);
        txn.setWebhookEventType(eventType);
        txn.setCfPaymentId(payment.getCfPaymentId());
        txn.setGatewayPaymentStatus(payment.getPaymentStatus());

        switch (eventType) {
            case "PAYMENT_SUCCESS_WEBHOOK" -> {
                String currency = payment.getPaymentCurrency() != null
                        ? payment.getPaymentCurrency()
                        : (order != null ? order.getOrderCurrency() : null);
                settleSuccess(txn, payment.getCfPaymentId(), payment.getBankReference(),
                        payment.getPaymentAmount(), currency, payment.getPaymentGroup(), "webhook");
            }
            case "PAYMENT_FAILED_WEBHOOK" -> {
                txn.transitionTo(TransactionStatus.FAILED);
                CfPaymentDetail.CfErrorDetails err = payload.getData().getErrorDetails();
                txn.setFailureReason(err != null
                        ? err.getErrorDescription() + " [" + err.getErrorCode() + "]"
                        : payment.getPaymentMessage());
            }
            case "PAYMENT_USER_DROPPED_WEBHOOK" -> {
                txn.transitionTo(TransactionStatus.CANCELLED);
                txn.setFailureReason("User dropped payment on checkout page");
            }
            default -> {
                log.warn("Unhandled Cashfree webhook event type: {} for transactionId={}",
                        eventType, txn.getTransactionId());
                txn.transitionTo(TransactionStatus.PROCESSING);
            }
        }
    }

    /**
     * Single place where a gateway payment becomes SUCCESS. Must run inside a transaction.
     *
     * The paid amount and currency must equal the transaction's. On a mismatch the transaction is flagged for
     * manual review, stays non-terminal and nothing is emitted. On a match the status moves to SUCCESS and, in
     * the same transaction, payment.success.events and payment.collected are queued in the event outbox
     * (once: a terminal transaction never re-enters this path, and the outbox ignores a repeated eventId).
     */
    private void settleSuccess(PaymentTransaction txn, String cfPaymentId, String bankReference,
                               BigDecimal paidAmount, String paidCurrency, String paymentGroup, String source) {
        if (txn.getStatus() == TransactionStatus.SUCCESS) {
            return;
        }
        if (PaymentTransaction.isTerminal(txn.getStatus())) {
            if (!txn.isReviewFlagged()) {
                flagForReview(txn, "Success reported by " + source + " after transaction was " + txn.getStatus());
            }
            return;
        }
        if (txn.isReviewFlagged()) {
            log.error("Transaction {} is flagged for review ({}); success from {} not applied",
                    txn.getTransactionId(), txn.getReviewReason(), source);
            return;
        }
        boolean amountOk = paidAmount != null && txn.getAmount() != null
                && paidAmount.compareTo(txn.getAmount()) == 0;
        boolean currencyOk = paidCurrency != null && paidCurrency.equalsIgnoreCase(txn.getCurrency());
        if (!amountOk || !currencyOk) {
            flagForReview(txn, "Paid " + paidAmount + " " + paidCurrency + " but transaction expects "
                    + txn.getAmount() + " " + txn.getCurrency() + " (" + source + ")");
            txn.setCfPaymentId(cfPaymentId);
            txn.setGatewayPaymentStatus("SUCCESS");
            if (txn.getStatus() != TransactionStatus.PROCESSING) {
                txn.transitionTo(TransactionStatus.PROCESSING);
            }
            return;
        }
        txn.transitionTo(TransactionStatus.SUCCESS);
        txn.setCfPaymentId(cfPaymentId);
        txn.setGatewayPaymentStatus("SUCCESS");
        txn.setBankReference(bankReference);
        if (paymentGroup != null) txn.setPaymentGroup(paymentGroup);
        paymentEventPublisher.publishStandalonePaymentSuccess(txn);
        paymentEventPublisher.publishPaymentCollected(txn);
    }

    private void flagForReview(PaymentTransaction txn, String reason) {
        txn.setReviewRequired(Boolean.TRUE);
        txn.setReviewReason(reason.length() > 490 ? reason.substring(0, 490) : reason);
        log.error("PAYMENT NEEDS REVIEW: transactionId={} orderId={} reason={}",
                txn.getTransactionId(), txn.getOrderId(), reason);
    }

    private CfWebhookPayload parseWebhookPayload(String rawBody) {
        try {
            com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            return mapper.readValue(rawBody, CfWebhookPayload.class);
        } catch (Exception e) {
            throw new RuntimeException("Failed to parse webhook JSON", e);
        }
    }

    // ── Utility ───────────────────────────────────────────────────────────────

    private String resolveIdempotencyKey(InitiatePaymentRequest request) {
        return request.getIdempotencyKey() != null
                ? request.getIdempotencyKey()
                : request.getOrderId();
    }

    private boolean isTerminalOrActive(TransactionStatus status) {
        return status == TransactionStatus.PENDING_PAYMENT
                || status == TransactionStatus.PROCESSING
                || isTerminalState(status);
    }

    private boolean isTerminalState(TransactionStatus status) {
        return PaymentTransaction.isTerminal(status);
    }

    private String describeStatus(TransactionStatus status) {
        return switch (status) {
            case INITIATED        -> "Payment initiated";
            case PENDING_PAYMENT  -> "Awaiting user payment";
            case PROCESSING       -> "Payment processing";
            case SUCCESS          -> "Payment successful";
            case FAILED           -> "Payment failed";
            case EXPIRED          -> "Payment order expired";
            case CANCELLED        -> "Payment cancelled by user";
            case REFUNDED         -> "Payment refunded";
            default               -> status.name();
        };
    }
}
