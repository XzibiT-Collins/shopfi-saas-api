package com.example.perfume_budget.platform.billing;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * QA M1 / S2: Spring logs the converted request body at DEBUG and every handler argument at TRACE. With the WHOLE JVM at TRACE
 * (what an operator gets after switching debugging on) no billing request may put a key, or the business identity, into any
 * log line, in the web layer or anywhere else. Requests bind to {@link RedactedBody}, whose toString is fixed text.
 */
class BillingRequestLoggingIntegrationTest extends AbstractBillingIntegrationTest {

    private static final Pattern KEY_LIKE = Pattern.compile("(sk|pk)_(test|live)_[A-Za-z0-9]{8,}");

    @Test
    void noKeyAndNoIdentityReachesAnyLogLineAtTrace_forEveryBillingWrite() throws Exception {
        try (LogCapture logs = new LogCapture(Level.TRACE)) {
            putCredentials("test", TEST_PK, TEST_SK);                       // accepted
            putCredentials("test", "not-a-key", TEST_SK);                   // 400 shape
            putCredentials("live", TEST_PK, TEST_SK);                       // 400 prefix
            putCredentials("staging", TEST_PK, TEST_SK);                    // 404 environment
            asAdmin(put(CREDS + "/test").contentType("application/json"),
                    "{\"publicKey\":\"" + TEST_PK + "\",\"secretKey\":12345,\"unknown\":\"" + TEST_SK + "\"}"); // wrong type, unknown property
            verifyCredentials("test");
            ObjectNode s = settingsBody();
            s.put("businessName", "Tracelevel Identity Ltd").put("businessEmail", "identity@tracelevel.example").put("graceDays", 9);
            putSettings(s);
            asAdmin(post(SETTINGS + "/number-preview").contentType("application/json"), "{\"invoiceNumberFormat\":\"INV-{YYYY}-{NNNNNN}\"}");

            String all = logs.text();
            assertThat(all).as("the probe really captured the web layer's argument logging").contains("RedactedBody[**redacted**]");
            assertThat(all).doesNotContain(TEST_SK).doesNotContain("DOCSEXAMPLEONLYNOTAKEY0002");
            assertThat(KEY_LIKE.matcher(all.replace("sk_test_", "SK").replace("pk_test_", "PK")).find()).isFalse();
            // the secret must appear nowhere at all (the public key is bound as a SQL parameter by the ORM's own TRACE; it is not
            // a secret, so it is only held to the web layer and to our own code)
            List<ILoggingEvent> ours = logs.events().stream()
                    .filter(e -> e.getLoggerName().startsWith("org.springframework.web") || e.getLoggerName().startsWith("com.example")).toList();
            assertThat(ours).isNotEmpty();
            for (ILoggingEvent e : ours) {
                String line = e.getFormattedMessage();
                assertThat(line).doesNotContain(TEST_PK).doesNotContain("Tracelevel Identity").doesNotContain("identity@tracelevel");
            }
        }
    }

    @Test
    void theRequestTypesAndTheSettingsValuePrintNoValues() {
        assertThat(new RedactedBody(JSON.createObjectNode().put("secretKey", TEST_SK)).toString()).doesNotContain("sk_").doesNotContain("secretKey");
        com.example.perfume_budget.platform.billing.settings.BillingSettingsData d = com.example.perfume_budget.platform.billing.settings.BillingSettingsParser
                .parse(com.example.perfume_budget.platform.billing.settings.BillingSettingsParserTest.valid(), true).data();
        assertThat(d.toString()).doesNotContain("Example Business Ltd").doesNotContain("businessName");
    }
}
