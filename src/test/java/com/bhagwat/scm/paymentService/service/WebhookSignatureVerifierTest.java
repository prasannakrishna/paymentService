package com.bhagwat.scm.paymentService.service;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.bhagwat.scm.paymentService.config.CashfreePayoutProperties;
import com.bhagwat.scm.paymentService.config.CashfreeProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

public class WebhookSignatureVerifierTest {

    static final Instant NOW = Instant.parse("2025-01-01T10:00:00Z");
    static final String PG_SECRET = "pg-secret-value";
    static final String PAYOUT_SECRET = "payout-secret-value";

    CashfreeProperties pg = new CashfreeProperties();
    CashfreePayoutProperties payout = new CashfreePayoutProperties();
    WebhookSignatureVerifier verifier;
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    Logger logger = (Logger) LoggerFactory.getLogger(WebhookSignatureVerifier.class);

    @BeforeEach
    void setUp() {
        pg.setClientSecret(PG_SECRET);
        payout.setWebhookSecret(PAYOUT_SECRET);
        verifier = new WebhookSignatureVerifier(pg, payout, Clock.fixed(NOW, ZoneOffset.UTC));
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    public static String sign(String secret, String ts, String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal((ts + body).getBytes(StandardCharsets.UTF_8)));
    }

    String ts(long offsetSeconds) {
        return String.valueOf(NOW.getEpochSecond() + offsetSeconds);
    }

    @Test
    void goodSignatureWithinWindowIsAccepted() throws Exception {
        String t = ts(-10), body = "{\"a\":1}";
        assertTrue(verifier.verify(t, body, sign(PG_SECRET, t, body)));
    }

    @Test
    void epochMillisTimestampIsAccepted() throws Exception {
        String t = String.valueOf(NOW.toEpochMilli() - 5000), body = "{}";
        assertTrue(verifier.verify(t, body, sign(PG_SECRET, t, body)));
    }

    @Test
    void wrongSignatureOrTamperedBodyIsRejected() throws Exception {
        String t = ts(0), body = "{\"a\":1}";
        assertFalse(verifier.verify(t, body, sign("other-secret", t, body)));
        assertFalse(verifier.verify(t, "{\"a\":2}", sign(PG_SECRET, t, body)));
    }

    @Test
    void staleOrFutureTimestampIsRejectedEvenWithValidSignature() throws Exception {
        String body = "{}";
        String old = ts(-301), future = ts(301);
        assertFalse(verifier.verify(old, body, sign(PG_SECRET, old, body)));
        assertFalse(verifier.verify(future, body, sign(PG_SECRET, future, body)));
        String edge = ts(-300);
        assertTrue(verifier.verify(edge, body, sign(PG_SECRET, edge, body)));
    }

    @Test
    void maxAgeIsConfigurable() throws Exception {
        pg.getWebhook().setMaxAgeSeconds(30);
        String t = ts(-60), body = "{}";
        assertFalse(verifier.verify(t, body, sign(PG_SECRET, t, body)));
    }

    @Test
    void missingHeadersOrGarbageTimestampAreRejected() throws Exception {
        assertFalse(verifier.verify(null, "{}", "x"));
        assertFalse(verifier.verify(ts(0), null, "x"));
        assertFalse(verifier.verify(ts(0), "{}", null));
        assertFalse(verifier.verify("not-a-number", "{}", sign(PG_SECRET, "not-a-number", "{}")));
    }

    @Test
    void payoutUsesItsOwnSecret_andFallsBackToPgSecretWhenBlank() throws Exception {
        String t = ts(0), body = "{}";
        assertTrue(verifier.verifyPayout(t, body, sign(PAYOUT_SECRET, t, body)));
        assertFalse(verifier.verifyPayout(t, body, sign(PG_SECRET, t, body)));
        assertFalse(verifier.verify(t, body, sign(PAYOUT_SECRET, t, body)));
        payout.setWebhookSecret("");
        assertTrue(verifier.verifyPayout(t, body, sign(PG_SECRET, t, body)));
    }

    @Test
    void neverLogsTheExpectedSignatureOrSecret() throws Exception {
        String t = ts(0), body = "{\"x\":1}";
        String expected = sign(PG_SECRET, t, body);
        assertFalse(verifier.verify(t, body, "bad-signature-value"));
        assertFalse(verifier.verify(ts(-1000), body, "bad-signature-value"));
        assertFalse(logs.list.isEmpty(), "rejections must still be logged");
        for (ILoggingEvent e : logs.list) {
            String m = e.getFormattedMessage();
            assertFalse(m.contains(expected), "expected signature leaked: " + m);
            assertFalse(m.contains(PG_SECRET), "secret leaked: " + m);
        }
    }
}
