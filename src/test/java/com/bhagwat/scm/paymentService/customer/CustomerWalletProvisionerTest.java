package com.bhagwat.scm.paymentService.customer;

import com.bhagwat.scm.paymentService.service.wallet.WalletService;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CustomerWalletProvisionerTest {

    // the exact shape customerService publishes (api-kafka envelope around CustomerEvent)
    private static final String CREATED = "{\"eventId\":\"e1\",\"eventType\":\"CUSTOMER_CREATED\",\"source\":\"customerService\","
            + "\"timestamp\":\"2026-11-29T01:00:00Z\",\"payload\":{\"eventId\":\"p1\",\"customerId\":\"C-1\",\"eventType\":\"CUSTOMER_CREATED\","
            + "\"customerPayload\":{\"id\":\"C-1\",\"username\":\"asha\",\"fname\":\"Asha\",\"mname\":null,\"lname\":\"Rao\","
            + "\"email\":\"asha@example.com\",\"mobileNumber\":\"+91 98450 12345\"}},\"retryCount\":0,\"headers\":{}}";

    @Test
    void createdEventEnsuresWalletWithCustomerDetails() throws Exception {
        WalletService ws = mock(WalletService.class);
        assertTrue(new CustomerWalletProvisioner(ws).handle(CREATED));
        verify(ws).ensureIndividualWallet("C-1", "Asha Rao", "asha@example.com", "+91 98450 12345");
    }

    @Test
    void updatedEventAlsoEnsures_deletedAndOthersIgnored() throws Exception {
        WalletService ws = mock(WalletService.class);
        CustomerWalletProvisioner p = new CustomerWalletProvisioner(ws);
        assertTrue(p.handle(CREATED.replace("CUSTOMER_CREATED", "CUSTOMER_UPDATED")));
        assertFalse(p.handle(CREATED.replace("CUSTOMER_CREATED", "CUSTOMER_DELETED")));
        verify(ws, times(1)).ensureIndividualWallet(any(), any(), any(), any());
    }

    @Test
    void nameFallsBackToUsernameThenId_andMissingIdIsRejected() throws Exception {
        assertEquals("asha", CustomerWalletProvisioner.displayName(null, " ", null, "asha", "C-1"));
        assertEquals("C-1", CustomerWalletProvisioner.displayName(null, null, null, null, "C-1"));
        WalletService ws = mock(WalletService.class);
        String noId = CREATED.replace("\"customerId\":\"C-1\",", "").replace("\"id\":\"C-1\",", "");
        assertThrows(IllegalArgumentException.class, () -> new CustomerWalletProvisioner(ws).handle(noId));
    }
}
