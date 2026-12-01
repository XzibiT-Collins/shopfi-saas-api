package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-07b AC5 (PR #85 review L5): the report edge cases that had no test. The JSON routes are no-store; a TEST payment never converts a
 * LIVE trial; a refund of a CARD_VERIFY hold is never netted; ended to ended is not a second cancellation; a MANUAL trial is not in the
 * conversion; a history row exactly at {@code to} is outside the range and one exactly at {@code from} inside it.
 */
class ReportsEdgeCasesIntegrationTest extends AbstractReportsIntegrationTest {

    static final String FROM = "2026-12-01T00:00:00Z", TO = "2027-01-01T00:00:00Z";
    static final String Q = "from=" + FROM + "&to=" + TO + "&environment=LIVE";
    static final BillingInterval M = BillingInterval.MONTHLY;

    static SubState s(long tenant, LifecycleStatus l, BillingMode mode, String trialEnds) {
        return state(tenant, 1, M, l, PaymentStatus.CURRENT, mode, false, "LIVE", 14900L, trialEnds);
    }

    MockHttpServletResponse raw(String path) throws Exception {
        return asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(BASE + path), null);
    }

    @Test
    void theJsonRoutesAreNoStore() throws Exception {
        for (String path : new String[]{"/summary?" + Q, "/timeseries?metric=REVENUE&granularity=week&" + Q}) {
            MockHttpServletResponse r = raw(path);
            assertThat(r.getStatus()).isEqualTo(200);
            assertThat(r.getHeader("Cache-Control")).as(path).isEqualTo("no-store");
        }
    }

    @Test
    void aTestPaymentNeverConvertsALiveTrial_aLiveOneDoes() throws Exception {
        String ends = "2026-12-10T10:00:00Z";
        hist(null, s(201, LifecycleStatus.TRIALING, BillingMode.PAYSTACK, ends), BillingEventType.TRIAL_STARTED, "2026-11-26T10:00:00Z");
        hist(s(201, LifecycleStatus.TRIALING, BillingMode.PAYSTACK, ends), s(201, LifecycleStatus.ACTIVE, BillingMode.PAYSTACK, ends),
                BillingEventType.TRIAL_CHARGE_SUCCEEDED, "2026-12-10T10:00:05Z");
        payment(9501, 201, "edge-a", "TEST", "sub-t-201-tc-0-1", "TRIAL_CONVERSION", 1, "SUCCESS", 14900, "2026-12-10T10:00:05Z", null, null, ends);
        JsonNode t = get("/summary?" + Q).get("trialConversion");
        assertThat(t.get("trialsEnded").asLong()).isEqualTo(1);
        assertThat(t.get("converted").asLong()).as("the TEST payment does not convert the LIVE trial").isZero();
        payment(9502, 201, "edge-a", "LIVE", "sub-l-201-tc-0-1", "TRIAL_CONVERSION", 1, "SUCCESS", 14900, "2026-12-10T10:00:05Z", null, null, ends);
        assertThat(get("/summary?" + Q).get("trialConversion").get("converted").asLong()).as("the control: the LIVE payment does").isEqualTo(1);
    }

    @Test
    void aRefundOfACardVerifyHold_isNeverNetted() throws Exception {
        payment(9511, 202, "edge-b", "LIVE", "sub-l-202-cv-0-1", "CARD_VERIFY", 1, "SUCCESS", 100, "2026-12-05T10:00:00Z", null, null);
        refund(3511, 9511, 202, "LIVE", 100, "COMPLETED", "2026-12-05T10:00:30Z");
        assertThat(get("/summary?" + Q).get("revenueByPlan")).as("no plan row for a hold").isEmpty();
        JsonNode r = get("/summary?" + Q).get("revenue");
        assertThat(r.get("grossCollectedPesewas").asLong()).isZero();
        assertThat(r.get("refundedPesewas").asLong()).isZero();
        assertThat(r.get("netRevenuePesewas").asLong()).isZero();
        assertThat(values(get("/timeseries?metric=REVENUE&granularity=month&" + Q))).isEqualTo("0");
        assertThat(raw("/export.csv?" + Q).getContentAsString()).doesNotContain("REFUND").doesNotContain("CARD_VERIFY");
    }

    @Test
    void endedToEnded_isNotASecondCancellation() throws Exception {
        hist(null, s(203, LifecycleStatus.ACTIVE, BillingMode.PAYSTACK, null), BillingEventType.TRIAL_CHARGE_SUCCEEDED, "2026-11-01T10:00:00Z");
        hist(s(203, LifecycleStatus.ACTIVE, BillingMode.PAYSTACK, null), s(203, LifecycleStatus.CANCELED, BillingMode.PAYSTACK, null),
                BillingEventType.CANCEL_EFFECTIVE, "2026-12-05T10:00:00Z");
        hist(s(203, LifecycleStatus.CANCELED, BillingMode.PAYSTACK, null), s(203, LifecycleStatus.EXPIRED, BillingMode.PAYSTACK, null),
                BillingEventType.TERM_ENDED, "2026-12-20T10:00:00Z");
        assertThat(get("/summary?" + Q).get("cancellations").get("effective").asLong()).isEqualTo(1);
        assertThat(values(get("/timeseries?metric=CANCELLED&granularity=month&" + Q))).isEqualTo("1");
    }

    @Test
    void aManualTrial_isNotInTheConversion() throws Exception {
        String ends = "2026-12-12T10:00:00Z";
        hist(null, s(204, LifecycleStatus.TRIALING, BillingMode.MANUAL, ends), BillingEventType.TRIAL_STARTED, "2026-11-28T10:00:00Z");
        hist(s(204, LifecycleStatus.TRIALING, BillingMode.MANUAL, ends), s(204, LifecycleStatus.ACTIVE, BillingMode.MANUAL, ends),
                BillingEventType.BRIDGE_ACTIVATED, "2026-12-12T10:00:00Z");
        JsonNode t = get("/summary?" + Q).get("trialConversion");
        assertThat(t.get("trialsEnded").asLong()).isZero();
        assertThat(t.get("rateBps").isNull()).isTrue();
    }

    @Test
    void aHistoryRowExactlyAtTo_isOutsideTheRange_oneExactlyAtFrom_isInside() throws Exception {
        // 205 becomes ACTIVE exactly at `from` (in MRR as at `to`), 206 exactly at `to` (not yet); 207 ends exactly at `to` (not a cancellation)
        hist(null, s(205, LifecycleStatus.ACTIVE, BillingMode.PAYSTACK, null), BillingEventType.TRIAL_CHARGE_SUCCEEDED, FROM);
        // 206 has another price, so including it while 207's end is also wrongly included can never balance out
        hist(null, state(206, 1, M, LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 99900L, null),
                BillingEventType.TRIAL_CHARGE_SUCCEEDED, TO);
        hist(null, s(207, LifecycleStatus.ACTIVE, BillingMode.PAYSTACK, null), BillingEventType.TRIAL_CHARGE_SUCCEEDED, "2026-11-01T10:00:00Z");
        hist(s(207, LifecycleStatus.ACTIVE, BillingMode.PAYSTACK, null), s(207, LifecycleStatus.CANCELED, BillingMode.PAYSTACK, null),
                BillingEventType.CANCEL_EFFECTIVE, TO);
        JsonNode sum = get("/summary?" + Q);
        assertThat(sum.get("activeSubscriptions").asLong()).as("205 and 207 as at `to`; 206 and 207's end are at `to`").isEqualTo(2);
        assertThat(sum.get("mrrPesewas").asLong()).isEqualTo(2 * 14900);
        assertThat(sum.get("cancellations").get("effective").asLong()).isZero();
        assertThat(values(get("/timeseries?metric=MRR&granularity=month&" + Q))).isEqualTo(String.valueOf(2 * 14900));
        // the next range starts at that instant: there both rows count
        JsonNode next = get("/summary?from=" + TO + "&to=2027-02-01T00:00:00Z&environment=LIVE");
        assertThat(next.get("activeSubscriptions").asLong()).isEqualTo(2);
        assertThat(next.get("cancellations").get("effective").asLong()).isEqualTo(1);
    }

    private static String values(JsonNode series) {
        StringBuilder b = new StringBuilder();
        series.get("points").forEach(p -> b.append(b.length() == 0 ? "" : ",").append(p.get("value").isNull() ? "null" : p.get("value").asText()));
        return b.toString();
    }
}
