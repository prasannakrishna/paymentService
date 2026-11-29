package com.bhagwat.scm.paymentService.customer;

import com.bhagwat.scm.paymentService.service.wallet.WalletService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Creates a customer's individual wallet when customerService registers the customer.
 * <p>
 * Consumes {@code customer-events} (api-kafka envelope: {@code {eventType, payload: {customerId,
 * customerPayload: {id, username, fname, mname, lname, email, mobileNumber}}}}). CUSTOMER_UPDATED also
 * ensures the wallet, so a customer whose CREATED event was missed still gets one on the next profile change.
 * Creating a wallet is idempotent (one per customerId), so redelivery is harmless.
 */
@Slf4j
@Component
public class CustomerWalletProvisioner {

    static final String TOPIC = "customer-events";
    private static final Set<String> ENSURE_ON = Set.of("CUSTOMER_CREATED", "CUSTOMER_UPDATED");

    private final WalletService walletService;
    private final ObjectMapper mapper = new ObjectMapper();

    public CustomerWalletProvisioner(WalletService walletService) {
        this.walletService = walletService;
    }

    @KafkaListener(topics = TOPIC, groupId = "payment-customer-wallets",
            containerFactory = CustomerEventsKafkaConfig.FACTORY)
    public void onCustomerEvent(String message) throws Exception {
        handle(message);
    }

    /** @return true if a wallet was ensured for this event */
    boolean handle(String message) throws Exception {
        JsonNode n = mapper.readTree(message);
        if (n.isTextual()) n = mapper.readTree(n.asText());
        String type = text(n, "eventType");
        JsonNode payload = n.path("payload");
        if (type == null) type = text(payload, "eventType");
        if (type == null || !ENSURE_ON.contains(type)) return false;
        JsonNode c = payload.path("customerPayload");
        String customerId = firstNonBlank(text(c, "id"), text(payload, "customerId"));
        if (customerId == null) {
            throw new IllegalArgumentException("customer event without customer id: " + message);
        }
        walletService.ensureIndividualWallet(customerId,
                displayName(text(c, "fname"), text(c, "mname"), text(c, "lname"), text(c, "username"), customerId),
                text(c, "email"), text(c, "mobileNumber"));
        return true;
    }

    static String displayName(String f, String m, String l, String username, String fallback) {
        String name = String.join(" ", java.util.stream.Stream.of(f, m, l)
                .filter(s -> s != null && !s.isBlank()).map(String::trim).toList());
        return !name.isBlank() ? name : firstNonBlank(username, fallback);
    }

    private static String text(JsonNode n, String f) {
        JsonNode v = n == null ? null : n.get(f);
        return v == null || v.isNull() || v.asText().isBlank() ? null : v.asText();
    }

    private static String firstNonBlank(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }
}
