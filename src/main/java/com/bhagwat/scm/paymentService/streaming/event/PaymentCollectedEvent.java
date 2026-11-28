package com.bhagwat.scm.paymentService.streaming.event;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * {@code payment.collected} (FINANCE-CONTRACTS v1 §2). Published once when a gateway payment reaches SUCCESS.
 * {@code amount} is a decimal string ("1180.00"), never a JSON number.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class PaymentCollectedEvent {
    /** pay-&lt;transactionId&gt; : stable for the same fact. */
    private String eventId;
    @Builder.Default
    private String eventType = "PAYMENT_COLLECTED";
    @Builder.Default
    private int schemaVersion = 1;
    /** ISO-8601 UTC. */
    private String occurredAt;
    private String paymentId;
    private String pgOrderId;
    private String cfPaymentId;
    private String amount;
    private String currency;
    private String method;
    private String payerPartyId;
    private String payerType;
    /** ESCROW | OPERATING */
    private String collectionAccount;
    private List<String> invoiceIds;
    private String orderId;
    private String bankReference;
}
