package com.bhagwat.scm.paymentService.finance;

import com.bhagwat.scm.paymentService.common.TransactionStatus;
import com.bhagwat.scm.paymentService.config.CashfreePayoutProperties;
import com.bhagwat.scm.paymentService.config.CashfreeProperties;
import com.bhagwat.scm.paymentService.entity.PaymentTransaction;
import com.bhagwat.scm.paymentService.exception.PaymentGatewayException;
import com.bhagwat.scm.paymentService.outbox.EventOutbox;
import com.bhagwat.scm.paymentService.repository.EnterpriseWalletRepository;
import com.bhagwat.scm.paymentService.repository.IndividualWalletRepository;
import com.bhagwat.scm.paymentService.repository.PaymentTransactionRepository;
import com.bhagwat.scm.paymentService.rest.CashfreeGatewayClient;
import com.bhagwat.scm.paymentService.service.PaymentGatewayService;
import com.bhagwat.scm.paymentService.service.WebhookSignatureVerifier;
import com.bhagwat.scm.paymentService.streaming.event.PaymentCollectedEvent;
import com.bhagwat.scm.paymentService.streaming.event.PaymentSuccessEvent;
import com.bhagwat.scm.paymentService.streaming.producer.PaymentEventPublisher;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.kafka.support.serializer.JsonSerde;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static com.bhagwat.scm.paymentService.finance.PaymentFlowSupport.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class PaymentCollectedUnitTest {

    static final String SECRET = "unit-secret";

    PaymentTransactionRepository repo = mock(PaymentTransactionRepository.class);
    EventOutbox outbox = mock(EventOutbox.class);
    PaymentEventPublisher publisher;
    PaymentGatewayService service;

    @BeforeEach
    void setUp() {
        CashfreeProperties props = new CashfreeProperties();
        props.setClientSecret(SECRET);
        publisher = spy(new PaymentEventPublisher(outbox, mock(IndividualWalletRepository.class),
                mock(EnterpriseWalletRepository.class)));
        // @Value fields are not injected without Spring
        ReflectionTestUtils.setField(publisher, "successTopic", "payment.success.events");
        ReflectionTestUtils.setField(publisher, "collectedTopic", "payment.collected");
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier(props, new CashfreePayoutProperties());
        service = new PaymentGatewayService(mock(CashfreeGatewayClient.class), repo, props, verifier, publisher,
                mock(TransactionTemplate.class));
    }

    private void deliver(String body) throws Exception {
        String[] s = sign(SECRET, body);
        service.processWebhook(body, s[1], s[0]);
    }

    @Test
    void amountMismatchBlocksPaymentCollectedAndFlagsForReview() throws Exception {
        PaymentTransaction txn = pendingTxn("T-1", "ORD-1", "1180.00");
        when(repo.findByOrderId("ORD-1")).thenReturn(Optional.of(txn));

        deliver(successWebhook("ORD-1", "1.00", "INR"));

        assertNotEquals(TransactionStatus.SUCCESS, txn.getStatus());
        assertTrue(txn.isReviewFlagged());
        assertTrue(txn.getReviewReason().contains("1.00"));
        verifyNoInteractions(outbox);
        verify(publisher, never()).publishPaymentCollected(any());
    }

    @Test
    void currencyMismatchAlsoBlocks() throws Exception {
        PaymentTransaction txn = pendingTxn("T-2", "ORD-2", "1180.00");
        when(repo.findByOrderId("ORD-2")).thenReturn(Optional.of(txn));

        deliver(successWebhook("ORD-2", "1180.00", "USD"));

        assertTrue(txn.isReviewFlagged());
        assertNotEquals(TransactionStatus.SUCCESS, txn.getStatus());
        verifyNoInteractions(outbox);
    }

    @Test
    void matchingAmountSettlesAndQueuesBothEvents() throws Exception {
        PaymentTransaction txn = pendingTxn("T-3", "ORD-3", "1180.00");
        when(repo.findByOrderId("ORD-3")).thenReturn(Optional.of(txn));

        deliver(successWebhook("ORD-3", "1180.00", "INR"));

        assertEquals(TransactionStatus.SUCCESS, txn.getStatus());
        assertFalse(txn.isReviewFlagged());
        verify(outbox).enqueue(eq("payment.success.events"), eq("CUST-1"), eq("pay-success-T-3"),
                eq("PAYMENT_SUCCESS"), any());
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(outbox).enqueue(eq("payment.collected"), eq("T-3"), eq("pay-T-3"), eq("PAYMENT_COLLECTED"),
                payload.capture());
        PaymentCollectedEvent e = (PaymentCollectedEvent) payload.getValue();
        assertEquals("1180.00", e.getAmount());
        assertEquals("INR", e.getCurrency());
        assertEquals(List.of("INV-1", "INV-2"), e.getInvoiceIds());
        assertEquals("ESCROW", e.getCollectionAccount());
        assertEquals("ORD-3", e.getOrderId());
        assertEquals("UPI", e.getMethod());
        assertEquals(1, e.getSchemaVersion());
    }

    @Test
    void paymentCollectedJsonHasDecimalStringAmountNotNumber() throws Exception {
        PaymentTransaction txn = pendingTxn("T-4", "ORD-4", "1180.5");
        txn.setStatus(TransactionStatus.SUCCESS);
        publisher.publishPaymentCollected(txn);
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(outbox).enqueue(eq("payment.collected"), any(), any(), any(), payload.capture());
        JsonNode n = EventOutbox.JSON.readTree(EventOutbox.JSON.writeValueAsString(payload.getValue()));
        assertTrue(n.get("amount").isTextual());
        assertEquals("1180.50", n.get("amount").asText());
        assertEquals("pay-T-4", n.get("eventId").asText());
        assertEquals("PAYMENT_COLLECTED", n.get("eventType").asText());
        assertTrue(n.get("invoiceIds").isArray());
    }

    @Test
    void successEventPayloadDeserializesWithStreamsJsonSerdeConfig() throws Exception {
        PaymentTransaction txn = pendingTxn("T-5", "ORD-5", "250.00");
        txn.setCfPaymentId("CFP-5");
        txn.setStatus(TransactionStatus.SUCCESS);
        publisher.publishStandalonePaymentSuccess(txn);
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(outbox).enqueue(eq("payment.success.events"), eq("CUST-1"), eq("pay-success-T-5"), any(),
                payload.capture());

        // The relay sends this JSON string as-is, with no type headers.
        String json = EventOutbox.JSON.writeValueAsString(payload.getValue());
        assertFalse(json.contains("__TypeId__"));
        // Exactly how KafkaStreamsTopology builds its value serde.
        JsonSerde<PaymentSuccessEvent> serde = new JsonSerde<>(PaymentSuccessEvent.class);
        serde.deserializer().setUseTypeHeaders(false);
        PaymentSuccessEvent e = serde.deserializer().deserialize("payment.success.events",
                json.getBytes(StandardCharsets.UTF_8));
        assertEquals("pay-success-T-5", e.getEventId());
        assertEquals("STANDALONE_PG", e.getSourceType());
        assertEquals("CUST-1", e.getCustomerId());
        assertEquals(0, new java.math.BigDecimal("250.00").compareTo(e.getAmount()));
        assertEquals("CFP-5", e.getCfPaymentId());
        assertNotNull(e.getSucceededAt());
    }

    @Test
    void badSignatureIsRejectedBeforeAnyLookup() {
        assertThrows(PaymentGatewayException.class, () -> service.processWebhook("{}", "bad",
                String.valueOf(java.time.Instant.now().getEpochSecond())));
        verifyNoInteractions(repo, outbox);
    }

    @Test
    void terminalTransactionIsFinal() throws Exception {
        PaymentTransaction txn = pendingTxn("T-6", "ORD-6", "10.00");
        txn.setStatus(TransactionStatus.FAILED);
        when(repo.findByOrderId("ORD-6")).thenReturn(Optional.of(txn));
        deliver(successWebhook("ORD-6", "10.00", "INR"));
        assertEquals(TransactionStatus.FAILED, txn.getStatus());
        assertTrue(txn.isReviewFlagged());
        verifyNoInteractions(outbox);
        assertThrows(IllegalStateException.class, () -> txn.transitionTo(TransactionStatus.SUCCESS));
    }
}
