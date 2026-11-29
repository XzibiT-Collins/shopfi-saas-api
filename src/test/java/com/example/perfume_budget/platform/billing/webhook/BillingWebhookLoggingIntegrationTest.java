package com.example.perfume_budget.platform.billing.webhook;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.example.perfume_budget.platform.billing.AbstractLedgerIntegrationTest;
import com.example.perfume_budget.platform.billing.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * billing.md 12.1 / 21 items 3, 28: with the WHOLE JVM at TRACE, no log line of the receiver, the worker, the apply path or the
 * web layer carries a body, the customer e-mail, an authorization code, the signature header or the secret.
 */
class BillingWebhookLoggingIntegrationTest extends AbstractLedgerIntegrationTest {

    private static final String EMAIL = "tracelog.owner@trace-identity.example";
    private static final String AUTH = "AUTH_tracelogcode42";
    private static final String CARD_SIG = "SIG_tracelogcardsignature";

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billlog");
    }

    @Test
    void noBodyEmailAuthorizationSignatureOrSecretReachesAnyLogLine() throws Exception {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String ref = ref("tc", 0, 1);
        insertPayment(ref, "TRIAL_CONVERSION", 39900, "PENDING", 1);
        fake.seedTransaction(ref, 39900, ownerEmail(), "success");
        String body = "{\"event\":\"charge.success\",\"data\":{\"id\":5,\"status\":\"success\",\"reference\":\"" + ref + "\",\"amount\":39900,\"currency\":\"GHS\","
                + "\"customer\":{\"email\":\"" + EMAIL + "\"},\"authorization\":{\"authorization_code\":\"" + AUTH + "\",\"signature\":\"" + CARD_SIG + "\"}}}";
        String signature = sign(TEST_SK, body);
        try (LogCapture logs = new LogCapture(Level.TRACE)) {
            assertThat(hook(HOOK_TEST, body, signature).getStatus()).isEqualTo(200);
            assertThat(hook(HOOK_TEST, body, signature).getStatus()).isEqualTo(200);                 // duplicate
            assertThat(hook(HOOK_TEST, body, "00".repeat(64)).getStatus()).isEqualTo(401);           // bad signature
            assertThat(hook(HOOK_LIVE, body, signature).getStatus()).isEqualTo(401);                 // unconfigured environment
            assertThat(hook(HOOK_TEST, "x".repeat(70_000), signature).getStatus()).isEqualTo(413);   // oversized
            assertThat(hook(HOOK_TEST, "{\"bad\":" + EMAIL, sign(TEST_SK, "{\"bad\":" + EMAIL)).getStatus()).isEqualTo(400);
            drainWorker();
            assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
            String all = logs.text();
            assertThat(all.length()).as("the probe captured something").isGreaterThan(100);
            for (ILoggingEvent e : logs.events()) {
                String line = e.getFormattedMessage();
                String logger = e.getLoggerName();
                boolean ours = logger.startsWith("com.example") || logger.startsWith("org.springframework.web");
                if (!ours) {
                    continue;
                }
                assertThat(line).as(logger).doesNotContain(EMAIL).doesNotContain(AUTH).doesNotContain(CARD_SIG)
                        .doesNotContain(signature).doesNotContain(TEST_SK).doesNotContain("authorization_code");
            }
            // and no throwable message anywhere carries them either
            assertThat(all).doesNotContain(signature).doesNotContain(TEST_SK).doesNotContain(AUTH).doesNotContain(CARD_SIG);
            assertThat(all).doesNotContain("\"customer\"").doesNotContain("\"authorization\"");
        }
    }
}
