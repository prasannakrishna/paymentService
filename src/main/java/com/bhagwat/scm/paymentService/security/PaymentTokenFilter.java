package com.bhagwat.scm.paymentService.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Bearer-token filter for the payment API (property {@code commart.auth.mode}).
 *
 * <ul>
 *   <li>OFF: does nothing.</li>
 *   <li>SHADOW (default): validates the token, logs what it would reject, never blocks.</li>
 *   <li>ENFORCE: 401 when the token is missing or invalid.</li>
 * </ul>
 * A token is accepted when it is signed by any configured issuer (Keycloak realms scm and commart) and is not
 * expired. Webhook endpoints are excluded: they authenticate with the Cashfree HMAC signature instead.
 * The Cashfree browser return URL is excluded as well because the browser carries no token.
 */
public class PaymentTokenFilter extends OncePerRequestFilter {

    public enum Mode { OFF, SHADOW, ENFORCE }

    public static final String SUBJECT_ATTRIBUTE = "commart.subject";

    private static final Logger log = LoggerFactory.getLogger(PaymentTokenFilter.class);
    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    static final List<String> EXCLUDED = List.of(
            "/api/v1/payment/webhook/**",
            "/api/v1/wallet-transfers/webhook/**",
            "/api/v1/payment/gateway/return");

    private final Mode mode;
    private final List<JwtDecoder> decoders;

    public PaymentTokenFilter(Mode mode, List<JwtDecoder> decoders) {
        this.mode = mode;
        this.decoders = decoders;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (mode == Mode.OFF || "OPTIONS".equalsIgnoreCase(request.getMethod())) return true;
        String uri = request.getRequestURI().substring(request.getContextPath().length());
        return EXCLUDED.stream().anyMatch(p -> MATCHER.match(p, uri));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String reason = authenticate(request);
        if (reason == null) {
            chain.doFilter(request, response);
            return;
        }
        if (mode == Mode.SHADOW) {
            log.warn("[auth-shadow] would reject {} {} -> 401 ({})", request.getMethod(), request.getRequestURI(), reason);
            chain.doFilter(request, response);
            return;
        }
        log.warn("[auth] rejected {} {} -> 401 ({})", request.getMethod(), request.getRequestURI(), reason);
        response.setStatus(401);
        response.setContentType("application/json");
        response.getWriter().write("{\"error\":\"unauthorized\"}");
    }

    /** @return null when the request carries a valid token, otherwise the reason it does not */
    private String authenticate(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return "missing bearer token";
        }
        String token = header.substring(7).trim();
        String last = "no decoder configured";
        for (JwtDecoder decoder : decoders) {
            try {
                Jwt jwt = decoder.decode(token);
                request.setAttribute(SUBJECT_ATTRIBUTE, jwt.getSubject());
                return null;
            } catch (JwtException e) {
                last = "invalid token: " + e.getMessage();
            }
        }
        return last;
    }
}
