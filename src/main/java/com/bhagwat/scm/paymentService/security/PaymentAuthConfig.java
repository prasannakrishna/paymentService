package com.bhagwat.scm.paymentService.security;

import com.bhagwat.scm.paymentService.security.PaymentTokenFilter.Mode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Keycloak bearer-token check for the payment API.
 *
 *   commart.auth.mode         off | shadow | enforce   (default shadow)
 *   commart.auth.issuer-uris  comma-separated issuers  (default http://localhost:8181/realms/scm,http://localhost:8181/realms/commart)
 *   commart.auth.jwk-set-uri  optional override applied to every issuer; default {issuer}/protocol/openid-connect/certs
 *
 * Decoders do not contact Keycloak until the first token is decoded.
 */
@Configuration
public class PaymentAuthConfig {

    @Bean
    public FilterRegistrationBean<PaymentTokenFilter> paymentTokenFilterRegistration(
            @Value("${commart.auth.mode:shadow}") String mode,
            @Value("${commart.auth.issuer-uris:http://localhost:8181/realms/scm,http://localhost:8181/realms/commart}") String issuerUris,
            @Value("${commart.auth.jwk-set-uri:}") String jwkSetUri) {
        Mode parsed = Mode.valueOf(mode.trim().toUpperCase(Locale.ROOT));
        List<JwtDecoder> decoders = new ArrayList<>();
        for (String issuer : issuerUris.split(",")) {
            String iss = issuer.trim();
            if (iss.isEmpty()) continue;
            String jwks = jwkSetUri.isBlank() ? iss + "/protocol/openid-connect/certs" : jwkSetUri;
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withJwkSetUri(jwks).build();
            decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(iss)));
            decoders.add(decoder);
        }
        FilterRegistrationBean<PaymentTokenFilter> bean =
                new FilterRegistrationBean<>(new PaymentTokenFilter(parsed, decoders));
        bean.addUrlPatterns("/api/*");
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return bean;
    }
}
