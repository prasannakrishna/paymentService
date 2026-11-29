package com.bhagwat.scm.paymentService.wallet;

import com.bhagwat.scm.paymentService.common.WalletStatus;
import com.bhagwat.scm.paymentService.dto.wallet.PaymentMethodDto;
import com.bhagwat.scm.paymentService.entity.wallet.IndividualWallet;
import com.bhagwat.scm.paymentService.repository.EnterpriseWalletRepository;
import com.bhagwat.scm.paymentService.repository.IndividualWalletRepository;
import com.bhagwat.scm.paymentService.service.wallet.WalletService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PaymentMethodsTest {

    private WalletService service(IndividualWalletRepository repo) throws Exception {
        Constructor<?> c = WalletService.class.getDeclaredConstructors()[0];
        Object[] args = new Object[c.getParameterCount()];
        for (int i = 0; i < args.length; i++) {
            Class<?> t = c.getParameterTypes()[i];
            args[i] = t == IndividualWalletRepository.class ? repo : mock(t);
        }
        return (WalletService) c.newInstance(args);
    }

    @Test
    void customerWithActiveWalletGetsItAsDefaultMethod_andJsonUsesIsDefault() throws Exception {
        IndividualWalletRepository repo = mock(IndividualWalletRepository.class);
        IndividualWallet w = IndividualWallet.builder().walletId("W1").customerId("C1").customerName("Asha")
                .balance(new BigDecimal("250.00")).currency("INR").status(WalletStatus.ACTIVE).build();
        when(repo.findByCustomerId("C1")).thenReturn(Optional.of(w));
        List<PaymentMethodDto> m = service(repo).getPaymentMethods("C1");
        assertEquals(1, m.size());
        assertEquals("W1", m.get(0).getMethodId());
        assertEquals("WALLET", m.get(0).getType());
        String json = new ObjectMapper().writeValueAsString(m.get(0));
        assertTrue(json.contains("\"isDefault\":true"), json);
        assertTrue(json.contains("\"displayLabel\":\"Commart Wallet (INR 250.00)\""), json);
    }

    @Test
    void ensureIsIdempotent_andCleansContactDetails() throws Exception {
        IndividualWalletRepository repo = mock(IndividualWalletRepository.class);
        IndividualWallet existing = IndividualWallet.builder().walletId("W9").customerId("C9").customerName("X")
                .balance(BigDecimal.ZERO).currency("INR").status(WalletStatus.ACTIVE).build();
        when(repo.findByCustomerId("C9")).thenReturn(Optional.of(existing));
        WalletService s = service(repo);
        assertEquals("W9", s.ensureIndividualWallet("C9", "X", null, null).getWalletId());
        verify(repo, never()).save(any());

        when(repo.findByCustomerId("C10")).thenReturn(Optional.empty());
        when(repo.save(any())).thenAnswer(i -> i.getArgument(0));
        s.ensureIndividualWallet("C10", "Asha Rao", "not-an-email", "+91 98450 12345");
        org.mockito.ArgumentCaptor<IndividualWallet> saved = org.mockito.ArgumentCaptor.forClass(IndividualWallet.class);
        verify(repo).save(saved.capture());
        assertNull(saved.getValue().getCustomerEmail());
        assertEquals("9845012345", saved.getValue().getCustomerPhone());
        assertEquals(WalletStatus.ACTIVE, saved.getValue().getStatus());
    }

    @Test
    void unknownOrInactiveWalletGivesEmptyList() throws Exception {
        IndividualWalletRepository repo = mock(IndividualWalletRepository.class);
        when(repo.findByCustomerId("NONE")).thenReturn(Optional.empty());
        IndividualWallet frozen = IndividualWallet.builder().walletId("W2").customerId("C2").customerName("B")
                .balance(BigDecimal.ONE).currency("INR").status(WalletStatus.FROZEN).build();
        when(repo.findByCustomerId("C2")).thenReturn(Optional.of(frozen));
        WalletService s = service(repo);
        assertTrue(s.getPaymentMethods("NONE").isEmpty());
        assertTrue(s.getPaymentMethods("C2").isEmpty());
    }
}
