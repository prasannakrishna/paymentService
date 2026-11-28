package com.bhagwat.scm.paymentService.security;

import com.bhagwat.scm.paymentService.security.PaymentTokenFilter.Mode;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PaymentTokenFilterTest {

    private static final JwtDecoder ACCEPTS_GOOD = token -> {
        if (!"good".equals(token)) throw new JwtException("bad token");
        return Jwt.withTokenValue(token).header("alg", "none").subject("user-1")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
    };

    private int run(Mode mode, String uri, String authorization) throws Exception {
        PaymentTokenFilter f = new PaymentTokenFilter(mode, List.of(ACCEPTS_GOOD));
        MockHttpServletRequest req = new MockHttpServletRequest("POST", uri);
        if (authorization != null) req.addHeader("Authorization", authorization);
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        f.doFilter(req, res, chain);
        boolean passed = chain.getRequest() != null;
        return passed ? 200 : res.getStatus();
    }

    @Test
    void enforceRejectsMissingAndBadTokens_acceptsGood() throws Exception {
        assertEquals(401, run(Mode.ENFORCE, "/api/v1/wallet-transfers/w2a", null));
        assertEquals(401, run(Mode.ENFORCE, "/api/v1/wallet-transfers/w2a", "Bearer nope"));
        assertEquals(200, run(Mode.ENFORCE, "/api/v1/wallet-transfers/w2a", "Bearer good"));
    }

    @Test
    void shadowNeverBlocks() throws Exception {
        assertEquals(200, run(Mode.SHADOW, "/api/v1/wallet-transfers/w2a", null));
        assertEquals(200, run(Mode.SHADOW, "/api/v1/wallet-transfers/w2a", "Bearer nope"));
    }

    @Test
    void offDoesNothing_andWebhooksAreAlwaysExcluded() throws Exception {
        assertEquals(200, run(Mode.OFF, "/api/v1/wallet-transfers/w2a", null));
        assertEquals(200, run(Mode.ENFORCE, "/api/v1/payment/webhook/cashfree", null));
        assertEquals(200, run(Mode.ENFORCE, "/api/v1/wallet-transfers/webhook/payout", null));
        assertEquals(200, run(Mode.ENFORCE, "/api/v1/wallet-transfers/webhook/pg-payment", null));
    }
}
