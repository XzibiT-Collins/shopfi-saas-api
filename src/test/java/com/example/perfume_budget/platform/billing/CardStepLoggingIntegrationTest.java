package com.example.perfume_budget.platform.billing;

import ch.qos.logback.classic.Level;
import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-02 / billing.md 21 items 1, 22, 28, 41: with the WHOLE JVM at TRACE, the card setup token (header only), the Paystack
 * authorization code, the card fingerprint and every keyed hash never reach a log line, a message, an MDC value or a stack
 * trace, through the whole card step, the first charge and the deactivation of the card.
 */
class CardStepLoggingIntegrationTest extends AbstractCardIntegrationTest {

    @BeforeEach
    void setUp() throws Exception {
        enableBilling();
    }

    @Test
    void noTokenAuthorizationFingerprintOrHashReachesAnyLogLine_atTrace() throws Exception {
        try (LogCapture logs = new LogCapture(Level.TRACE)) {
            Signup s = newSignup();
            JsonNode v = signupAndVerify(s);
            String token = v.get("cardSetupToken").asText();
            String reference = checkout(s, token, FakeCard.SUCCESS);
            MockHttpServletResponse ok = callback(reference, token);
            assertThat(ok.getStatus()).isEqualTo(200);
            awaitActive(s.slug());
            long t = tenantIdOf(s.slug());
            String code = authorizations.chargeToken(t, BillingEnvironment.TEST).orElseThrow().chargeCode();
            String fingerprintHmac = string("SELECT signature_hmac FROM master.billing_authorizations WHERE tenant_id = ?", t);
            String emailHmac = hasher.email(BillingEnvironment.TEST, s.email());
            // failures too: a declined card, an unknown token, the token in a query string
            Signup d = newSignup();
            String td = signupAndVerify(d).get("cardSetupToken").asText();
            callback(checkout(d, td, FakeCard.DECLINED), td);
            initialize(d.slug(), "cst_" + "Z".repeat(30));
            // the first charge and the deactivation of the card
            round.runOnce(billingClock.now().plusSeconds(40L * 86400));
            exec("UPDATE master.billing_authorizations SET status = 'REPLACED' WHERE tenant_id = ?", t);
            round.runOnce(billingClock.now().plusSeconds(40L * 86400));

            String all = logs.text();
            assertThat(logs.events().size()).as("the probe really captured the JVM at TRACE").isGreaterThan(100);
            // framework SQL parameter logs are the documented ops exception (billing.md 21 item 42b): hashes are held to OUR code
            // and the web layer; the token, the authorization code and the raw fingerprint are held everywhere
            String ours = logs.events().stream().filter(e -> e.getLoggerName().startsWith("com.example") || e.getLoggerName().startsWith("org.springframework.web"))
                    .map(e -> e.getFormattedMessage() + " " + java.util.Arrays.toString(e.getArgumentArray())).collect(java.util.stream.Collectors.joining("\n"));
            assertThat(logs.events().size()).isGreaterThan(100);
            assertThat(all).doesNotContain(token).doesNotContain(td).doesNotContain(code).doesNotContain("SIG_" + FakeCard.SUCCESS.name());
            assertThat(ours).doesNotContain(fingerprintHmac).doesNotContain(emailHmac).doesNotContain(hasher.emailForCounters(s.email()))
                    .doesNotContain(hasher.card(BillingEnvironment.TEST, "SIG_" + FakeCard.SUCCESS.name()))
                    .doesNotContain(com.example.perfume_budget.platform.billing.card.CardHasher.sha256(token));
            assertThat(all).as("the card setup token prefix is never printed either").doesNotContain("cst_");
            assertThat(all).doesNotContain(TEST_SK);
        }
    }
}
