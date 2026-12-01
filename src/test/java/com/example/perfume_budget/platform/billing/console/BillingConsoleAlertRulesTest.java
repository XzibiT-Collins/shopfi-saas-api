package com.example.perfume_budget.platform.billing.console;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-06 (BILL-04 L5): the Prometheus alert on {@code shopfi.billing.grace.expiry-forced} exists, watches the metric the billing round
 * emits (the exact name, dots as underscores plus {@code _total}) and fires on ANY increase; the release metric has its own rule; the source
 * still names both metrics (a rename of the metric in code fails here until the rule follows).
 */
class BillingConsoleAlertRulesTest {

    @SuppressWarnings("unchecked")
    static Map<String, Object> rule(String name) throws IOException {
        Map<String, Object> rules = new Yaml().load(Files.readString(Path.of("prometheus-alerts.yml")));
        return ((List<Map<String, Object>>) rules.get("groups")).stream().flatMap(g -> ((List<Map<String, Object>>) g.get("rules")).stream())
                .filter(a -> name.equals(a.get("alert"))).findFirst().orElseThrow(() -> new AssertionError("no alert " + name));
    }

    @Test
    void theForcedGraceExpiryAlertWatchesTheMetricTheRoundEmits() throws IOException {
        Map<String, Object> r = rule("BillingGraceExpiryForced");
        assertThat((String) r.get("expr")).contains("shopfi_billing_grace_expiry_forced_total").contains("> 0");
        assertThat(((Map<?, ?>) r.get("labels")).get("severity")).isEqualTo("critical");
        assertThat(String.valueOf(((Map<?, ?>) r.get("annotations")).get("description"))).contains("release");
        assertThat(Files.readString(Path.of("src/main/java/com/example/perfume_budget/platform/billing/job/RenewalService.java")))
                .contains("\"shopfi.billing.grace.expiry-forced\"");
    }

    @Test
    void theReleaseHasItsOwnAlert() throws IOException {
        Map<String, Object> r = rule("BillingPaymentReleased");
        assertThat((String) r.get("expr")).contains("shopfi_billing_payment_released_total");
        assertThat(Files.readString(Path.of("src/main/java/com/example/perfume_budget/platform/billing/console/PaymentReleaseService.java")))
                .contains("\"shopfi.billing.payment.released\"");
    }

    @Test
    void unresolvedAndStalePendingRefundsHaveAlerts_onTheMetricsTheCodeEmits() throws IOException {
        Map<String, Object> unresolved = rule("BillingRefundUnresolved");
        assertThat((String) unresolved.get("expr")).contains("shopfi_billing_refund_unresolved_total").contains("> 0");
        Map<String, Object> stale = rule("BillingRefundPendingStale");
        assertThat((String) stale.get("expr")).contains("shopfi_billing_refund_pending_stale").contains("> 0");
        assertThat(((Map<?, ?>) stale.get("labels")).get("severity")).isEqualTo("critical");
        assertThat(Files.readString(Path.of("src/main/java/com/example/perfume_budget/platform/billing/console/PlatformRefundService.java")))
                .contains("\"shopfi.billing.refund.unresolved\"");
        assertThat(Files.readString(Path.of("src/main/java/com/example/perfume_budget/platform/billing/recon/ReconciliationService.java")))
                .contains("\"shopfi.billing.refund.pending.stale\"");
    }

    @Test
    void theRulesAreLoadedByPrometheus() throws IOException {
        assertThat(Files.readString(Path.of("prometheus.yml"))).contains("prometheus-alerts.yml");
    }
}
