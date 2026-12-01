package com.example.perfume_budget.platform.billing.console;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.example.perfume_budget.platform.billing.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-06 (billing.md 21 items 28 and 41; no secrets or PII in logs, audit or responses): with the whole JVM at TRACE, a console write puts
 * neither its reason (free text that can carry personal data) nor an amount note into any log line of the web layer or of our own code;
 * the request binds to RedactedBody. The reason is stored in the audit row (that is its purpose) and nowhere in the logs.
 */
class ConsoleRequestLoggingIntegrationTest extends AbstractConsoleIntegrationTest {

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billlog6");
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
    }

    @Test
    void noReasonReachesAnyLogLineAtTrace_forEveryConsoleWrite() throws Exception {
        String marker = "Ama Mensah asked on 0244000111 about her shop";
        try (LogCapture logs = new LogCapture(Level.TRACE)) {
            long p = successPayment("sub-t-" + tenantId + "-rn-1-1", 39900, now.minusSeconds(3600));
            fake.seedTransaction("sub-t-" + tenantId + "-rn-1-1", 39900, ownerEmail(), "success");
            assertThat(cPost("/subscriptions/" + slug + "/actions", "{\"action\":\"RESTRICT\",\"reason\":\"" + marker + "\",\"expectedVersion\":" + subVersion() + "}", idem()).getStatus()).isEqualTo(200);
            assertThat(cPost("/subscriptions/" + slug + "/actions", "{\"action\":\"RESTRICT\",\"reason\":\"" + marker + "\",\"expectedVersion\":" + subVersion() + ",\"bogus\":1}", idem()).getStatus()).isEqualTo(400);
            assertThat(cPost("/subscriptions/" + slug + "/complimentary", "{\"planId\":" + SCALE + ",\"until\":null,\"reason\":\"" + marker + "\",\"expectedVersion\":" + subVersion() + "}", idem()).getStatus()).isEqualTo(200);
            assertThat(cDelete("/subscriptions/" + slug + "/complimentary", "{\"reason\":\"" + marker + "\",\"expectedVersion\":" + subVersion() + "}", idem()).getStatus()).isEqualTo(200);
            assertThat(cPost("/payments/" + p + "/refund", "{\"amountPesewas\":100,\"reason\":\"" + marker + "\"}", idem()).getStatus()).isIn(200, 202);
            assertThat(cPost("/payments/" + p + "/release", "{\"reason\":\"" + marker + "\"}", idem()).getStatus()).isEqualTo(409);
            String all = logs.text();
            assertThat(all).as("the probe really captured the web layer's argument logging").contains("RedactedBody[**redacted**]");
            for (ILoggingEvent e : logs.events()) {
                boolean responseWrite = e.getFormattedMessage().startsWith("Writing ["); // the response of an audited admin view carries the stored reasons by design
                if (!responseWrite && (e.getLoggerName().startsWith("org.springframework.web") || e.getLoggerName().startsWith("com.example"))) {
                    assertThat(e.getFormattedMessage()).doesNotContain("Ama Mensah").doesNotContain("0244000111");
                }
            }
        }
        assertThat(String.valueOf(lastAudit("COMPLIMENTARY_GRANTED").get("reason"))).as("the reason belongs in the audit row").isEqualTo(marker);
    }
}
