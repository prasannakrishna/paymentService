package com.bhagwat.scm.paymentService.service;

import com.bhagwat.scm.paymentService.config.CashfreePayoutProperties;
import com.bhagwat.scm.paymentService.config.CashfreeProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;

/**
 * Verifies the HMAC-SHA256 signature on Cashfree webhooks.
 *
 * Cashfree signs each webhook as:
 *   signature = Base64( HMAC-SHA256( timestamp + rawBody, secret ) )
 * sent in {@code x-webhook-signature}, with the timestamp in {@code x-webhook-timestamp}.
 *
 * Checks, in order: headers present, timestamp parses and is within
 * {@code cashfree.webhook.max-age-seconds} of now (replay protection), signature equal in constant time.
 * The expected signature is never logged.
 *
 * PG webhooks use the PG client secret; payout webhooks use {@code cashfree.payout.webhook-secret}, falling back
 * to the PG client secret when it is blank.
 */
@Slf4j
@Component
public class WebhookSignatureVerifier {

    private final CashfreeProperties cashfreeProps;
    private final CashfreePayoutProperties payoutProps;
    private final Clock clock;

    @Autowired
    public WebhookSignatureVerifier(CashfreeProperties cashfreeProps, CashfreePayoutProperties payoutProps) {
        this(cashfreeProps, payoutProps, Clock.systemUTC());
    }

    public WebhookSignatureVerifier(CashfreeProperties cashfreeProps, CashfreePayoutProperties payoutProps, Clock clock) {
        this.cashfreeProps = cashfreeProps;
        this.payoutProps = payoutProps;
        this.clock = clock;
    }

    /** PG payment webhook. */
    public boolean verify(String timestamp, String rawBody, String signature) {
        return verify(timestamp, rawBody, signature, cashfreeProps.getClientSecret(), "pg");
    }

    /** Payout webhook (separate secret, falls back to the PG secret). */
    public boolean verifyPayout(String timestamp, String rawBody, String signature) {
        String secret = payoutProps.getWebhookSecret();
        if (secret == null || secret.isBlank()) secret = cashfreeProps.getClientSecret();
        return verify(timestamp, rawBody, signature, secret, "payout");
    }

    private boolean verify(String timestamp, String rawBody, String signature, String secret, String kind) {
        if (timestamp == null || rawBody == null || signature == null) {
            log.warn("{} webhook rejected: missing timestamp, body or signature header", kind);
            return false;
        }
        if (!withinMaxAge(timestamp, kind)) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] computed = Base64.getEncoder().encode(
                    mac.doFinal((timestamp + rawBody).getBytes(StandardCharsets.UTF_8)));
            boolean valid = MessageDigest.isEqual(computed, signature.getBytes(StandardCharsets.UTF_8));
            if (!valid) {
                log.warn("{} webhook rejected: signature mismatch (timestamp={})", kind, timestamp);
            }
            return valid;
        } catch (Exception e) {
            log.error("Error computing {} webhook signature: {}", kind, e.getMessage());
            return false;
        }
    }

    /** Timestamp is epoch seconds or epoch millis (Cashfree has used both). */
    private boolean withinMaxAge(String timestamp, String kind) {
        long ts;
        try {
            ts = Long.parseLong(timestamp.trim());
        } catch (NumberFormatException e) {
            log.warn("{} webhook rejected: unparseable timestamp", kind);
            return false;
        }
        long tsMillis = ts < 100_000_000_000L ? ts * 1000L : ts;
        long skewSeconds = Math.abs(clock.millis() - tsMillis) / 1000L;
        long max = cashfreeProps.getWebhook().getMaxAgeSeconds();
        if (skewSeconds > max) {
            log.warn("{} webhook rejected: timestamp {}s away from now (max {}s)", kind, skewSeconds, max);
            return false;
        }
        return true;
    }
}
