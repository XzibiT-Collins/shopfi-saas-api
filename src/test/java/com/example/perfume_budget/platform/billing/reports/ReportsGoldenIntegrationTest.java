package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-07 AC3: the golden dataset of billing.md 14.3 (hand-computed there), seeded as ledger rows and subscription history, must
 * give exactly the documented summary and weekly series: a refund, an upgrade mid-period, a complimentary tenant, a MANUAL tenant,
 * a TEST row that must not appear in LIVE, a CARD_VERIFY hold and a zero-length trial.
 */
class ReportsGoldenIntegrationTest extends AbstractReportsIntegrationTest {

    static final String Q = "from=2026-11-30T00:00:00Z&to=2027-01-04T00:00:00Z&environment=LIVE";
    static final BillingInterval M = BillingInterval.MONTHLY, A = BillingInterval.ANNUAL;
    static final LifecycleStatus TR = LifecycleStatus.TRIALING, AC = LifecycleStatus.ACTIVE;

    @BeforeEach
    void seed() {
        // acme 101: GROWTH trial -> active -> upgraded to SCALE
        SubState acmeT = state(101, 2, M, TR, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 39900L, "2026-12-11T09:30:00Z");
        hist(null, acmeT, BillingEventType.TRIAL_STARTED, "2026-11-27T09:30:00Z");
        SubState acmeA = state(101, 2, M, AC, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 39900L, "2026-12-11T09:30:00Z");
        hist(acmeT, acmeA, BillingEventType.TRIAL_CHARGE_SUCCEEDED, "2026-12-11T09:30:07Z");
        hist(acmeA, state(101, 3, M, AC, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 99900L, "2026-12-11T09:30:00Z"), BillingEventType.UPGRADE_APPLIED, "2026-12-21T09:30:05Z");
        // dora 102: zero-length trial (no free trial), STARTER
        SubState doraT = state(102, 1, M, TR, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 14900L, "2026-12-15T10:00:00Z");
        hist(null, doraT, BillingEventType.TRIAL_STARTED, "2026-12-15T10:00:00Z");
        hist(doraT, state(102, 1, M, AC, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 14900L, "2026-12-15T10:00:00Z"), BillingEventType.TRIAL_CHARGE_SUCCEEDED, "2026-12-15T10:00:04Z");
        // lumen 103: converts, then requests cancellation
        SubState lumT = state(103, 1, M, TR, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 14900L, "2026-12-05T10:00:00Z");
        hist(null, lumT, BillingEventType.TRIAL_STARTED, "2026-11-21T10:00:00Z");
        SubState lumA = state(103, 1, M, AC, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 14900L, "2026-12-05T10:00:00Z");
        hist(lumT, lumA, BillingEventType.TRIAL_CHARGE_SUCCEEDED, "2026-12-05T10:00:06Z");
        hist(lumA, lumA, BillingEventType.CANCEL_REQUESTED, "2026-12-27T10:00:00Z");
        // kente 104: converted in October (before the range), switched to ANNUAL on 12-03
        SubState kenT = state(104, 2, M, TR, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 39900L, "2026-09-19T08:00:00Z");
        hist(null, kenT, BillingEventType.TRIAL_STARTED, "2026-09-05T08:00:00Z");
        SubState kenA = state(104, 2, M, AC, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 39900L, "2026-09-19T08:00:00Z");
        hist(kenT, kenA, BillingEventType.TRIAL_CHARGE_SUCCEEDED, "2026-10-03T08:00:05Z");
        hist(kenA, state(104, 2, A, AC, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 383040L, "2026-09-19T08:00:00Z"), BillingEventType.UPGRADE_APPLIED, "2026-12-03T08:00:05Z");
        // zuri 105: first charge declined -> PAST_DUE / RETRYING
        SubState zurT = state(105, 2, M, TR, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 39900L, "2026-12-28T10:00:00Z");
        hist(null, zurT, BillingEventType.TRIAL_STARTED, "2026-12-14T10:00:00Z");
        hist(zurT, state(105, 2, M, LifecycleStatus.PAST_DUE, PaymentStatus.RETRYING, BillingMode.PAYSTACK, false, "LIVE", 39900L, "2026-12-28T10:00:00Z"), BillingEventType.CHARGE_FAILED, "2026-12-28T10:00:03Z");
        // quin 106: cancels during the trial, ends at trial end
        SubState quiT = state(106, 1, M, TR, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 14900L, "2026-12-20T10:00:00Z");
        hist(null, quiT, BillingEventType.TRIAL_STARTED, "2026-12-06T10:00:00Z");
        hist(quiT, quiT, BillingEventType.CANCEL_REQUESTED, "2026-12-15T10:00:00Z");
        hist(quiT, state(106, 1, M, LifecycleStatus.CANCELED, PaymentStatus.NONE, BillingMode.PAYSTACK, false, "LIVE", 14900L, "2026-12-20T10:00:00Z"), BillingEventType.CANCEL_EFFECTIVE, "2026-12-20T10:00:00Z");
        // nana 107: complimentary, olu 108: MANUAL, tori 109: trialing
        hist(null, state(107, 3, M, AC, PaymentStatus.NONE, BillingMode.PAYSTACK, true, "LIVE", 99900L, null), BillingEventType.COMPLIMENTARY_GRANTED, "2026-12-01T10:00:00Z");
        hist(null, state(108, 2, M, AC, PaymentStatus.NONE, BillingMode.MANUAL, false, null, null, null), BillingEventType.BRIDGE_ACTIVATED, "2026-12-02T10:00:00Z");
        hist(null, state(109, 1, M, TR, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 14900L, "2027-01-10T10:00:00Z"), BillingEventType.TRIAL_STARTED, "2026-12-20T10:00:00Z");

        payment(9200, 104, "kente", "LIVE", "sub-l-104-tc-0-1", "TRIAL_CONVERSION", 2, "SUCCESS", 39900, "2026-10-03T08:00:05Z", null, 599L, "2026-09-19T08:00:00Z");
        payment(9201, 104, "kente", "LIVE", "sub-l-104-rn-1-1", "RENEWAL", 2, "SUCCESS", 383040, "2026-12-03T08:00:05Z", null, null);
        payment(9207, 102, "dora", "LIVE", "sub-l-102-tc-0-1", "TRIAL_CONVERSION", 1, "SUCCESS", 14900, "2026-12-15T10:00:04Z", null, null, "2026-12-15T10:00:00Z");
        payment(9202, 103, "lumen", "LIVE", "sub-l-103-tc-0-1", "TRIAL_CONVERSION", 1, "SUCCESS", 14900, "2026-12-05T10:00:06Z", null, null, "2026-12-05T10:00:00Z");
        payment(9001, 101, "acme", "LIVE", "sub-l-12-tc-0-1", "TRIAL_CONVERSION", 2, "SUCCESS", 39900, "2026-12-11T09:30:07Z", null, null, "2026-12-11T09:30:00Z");
        payment(9206, 109, "tori", "LIVE", "sub-l-109-cv-0-1", "CARD_VERIFY", 1, "SUCCESS", 100, "2026-12-20T10:00:04Z", null, null);
        payment(9002, 101, "acme", "LIVE", "sub-l-12-up-1-1", "UPGRADE", 3, "SUCCESS", 40645, "2026-12-21T09:30:05Z", null, null);
        payment(9203, 105, "zuri", "LIVE", "sub-l-105-tc-0-1", "TRIAL_CONVERSION", 2, "FAILED", 39900, null, "2026-12-28T10:00:03Z", null, "2026-12-28T10:00:00Z");
        payment(9205, 108, "olu", "TEST", "sub-t-108-rn-1-1", "RENEWAL", 2, "SUCCESS", 12345, "2026-12-09T11:00:00Z", null, null);
        refund(3001, 9001, 101, "LIVE", 10000, "COMPLETED", "2026-12-30T10:00:05Z");
    }

    @Test
    void summaryEqualsTheContractExample() throws Exception {
        JsonNode got = get("/summary?" + Q);
        assertThat(got).isEqualTo(example("reports-summary"));
    }

    /**
     * BILL-07b AC1 (owner decision 2026-12-01, option 1): a refund of a payment that is not SUCCESS (a flagged payment, in flight or released
     * as FAILED, refunded after a Paystack verify, BILL-06b) is in no figure, as its money is never in gross: summary, revenue by plan, the
     * series and the CSV are exactly the golden ones.
     */
    @Test
    void aRefundOfAPaymentThatIsNotSuccess_isInNoFigure() throws Exception {
        String csvBefore = csv();
        payment(9300, 105, "zuri", "LIVE", "sub-l-105-rt-1-1", "RETRY", 2, "PENDING", 39900, null, "2026-11-20T10:00:00Z", null, "2026-11-28T10:00:00Z");
        payment(9301, 106, "quin", "LIVE", "sub-l-106-rn-1-1", "RENEWAL", 1, "FAILED", 14900, null, "2026-11-20T10:00:00Z", null);
        refund(3300, 9300, 105, "LIVE", 39900, "COMPLETED", "2026-12-29T10:00:00Z");
        refund(3301, 9301, 106, "LIVE", 14900, "COMPLETED", "2026-12-16T10:00:00Z");
        assertThat(get("/summary?" + Q)).isEqualTo(example("reports-summary"));
        assertThat(get("/timeseries?metric=REVENUE&granularity=week&" + Q)).isEqualTo(example("reports-timeseries"));
        assertThat(get("/summary?" + Q + "&planId=2").get("revenue").get("refundedPesewas").asLong()).isEqualTo(10000);
        assertThat(csv()).isEqualTo(csvBefore).doesNotContain("3300").doesNotContain("3301");
        // the control: once the payment is SUCCESS (a late verified success), its refund counts like any other
        exec("UPDATE master.billing_payments SET status = 'SUCCESS', paid_at = '2026-11-20T10:00:00Z' WHERE id = 9300");
        assertThat(get("/summary?" + Q).get("revenue").get("refundedPesewas").asLong()).isEqualTo(10000 + 39900);
        assertThat(csv()).contains("REFUND,3300,");
    }

    private String csv() throws Exception {
        var r = asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(BASE + "/export.csv?" + Q), null);
        assertThat(r.getStatus()).isEqualTo(200);
        return r.getContentAsString();
    }

    @Test
    void weeklyRevenueEqualsTheContractExample() throws Exception {
        assertThat(get("/timeseries?metric=REVENUE&granularity=week&" + Q)).isEqualTo(example("reports-timeseries"));
    }

    private static String values(JsonNode series) {
        StringBuilder b = new StringBuilder();
        series.get("points").forEach(p -> b.append(b.length() == 0 ? "" : ",").append(p.get("value").isNull() ? "null" : p.get("value").asText()));
        return b.toString();
    }

    @Test
    void otherWeeklySeries_handComputed() throws Exception {
        assertThat(values(get("/timeseries?metric=MRR&granularity=week&" + Q))).isEqualTo("46820,86720,101620,161620,201520");
        assertThat(values(get("/timeseries?metric=NEW&granularity=week&" + Q))).isEqualTo("1,1,1,0,0");
        assertThat(values(get("/timeseries?metric=CANCELLED&granularity=week&" + Q))).isEqualTo("0,0,1,0,0");
        assertThat(values(get("/timeseries?metric=FAILED&granularity=week&" + Q))).isEqualTo("0,0,0,0,1");
        assertThat(values(get("/timeseries?metric=CONVERSION&granularity=week&" + Q))).isEqualTo("10000,10000,0,null,0");
        assertThat(get("/timeseries?metric=MRR&granularity=week&" + Q).get("unit").asText()).isEqualTo("PESEWAS");
    }

    @Test
    void testEnvironmentIsNeverMixedIntoLive_andViceVersa() throws Exception {
        JsonNode test = get("/summary?from=2026-11-30T00:00:00Z&to=2027-01-04T00:00:00Z&environment=TEST");
        assertThat(test.get("revenue").get("grossCollectedPesewas").asLong()).isEqualTo(12345);
        assertThat(test.get("mrrPesewas").asLong()).isZero();
        assertThat(test.get("newSubscriptions").asLong()).isEqualTo(1);
    }

    @Test
    void planAndIntervalFilters() throws Exception {
        JsonNode growth = get("/summary?" + Q + "&planId=2");
        assertThat(growth.get("revenue").get("grossCollectedPesewas").asLong()).isEqualTo(422940);
        assertThat(growth.get("revenue").get("refundedPesewas").asLong()).isEqualTo(10000);
        assertThat(growth.get("mrrPesewas").asLong()).isEqualTo(31920 + 39900);
        JsonNode annual = get("/summary?" + Q + "&interval=ANNUAL");
        assertThat(annual.get("mrrPesewas").asLong()).isEqualTo(31920);
        assertThat(annual.get("activeSubscriptions").asLong()).isEqualTo(1);
        // the upgraded acme left GROWTH when it moved to SCALE: the GROWTH MRR as at `to` does not include it
        assertThat(get("/summary?" + Q + "&planId=3").get("mrrPesewas").asLong()).isEqualTo(99900);
    }

    @Test
    void aSuccessfulRetryOfTheFirstCharge_convertsTheTrial_evenWhenPaidAfterTheRange() throws Exception {
        assertThat(get("/summary?" + Q).at("/trialConversion/converted").asLong()).isEqualTo(2);
        payment(9400, 105, "zuri", "LIVE", "sub-l-105-rn-0-2", "RETRY", 2, "SUCCESS", 39900, "2027-01-06T10:00:00Z", null, null, "2026-12-28T10:00:00Z");
        JsonNode s = get("/summary?" + Q);
        assertThat(s.at("/trialConversion/converted").asLong()).isEqualTo(3);
        assertThat(s.at("/trialConversion/rateBps").asInt()).isEqualTo(7500);
        assertThat(s.at("/revenue/grossCollectedPesewas").asLong()).as("paid after `to`: not revenue of the range").isEqualTo(493385);
        // a failed retry, or a success for another period, converts nothing
        payment(9401, 106, "quin", "LIVE", "sub-l-106-rn-0-2", "RETRY", 1, "FAILED", 14900, null, "2026-12-21T10:00:00Z", null, "2026-12-20T10:00:00Z");
        payment(9402, 106, "quin", "LIVE", "sub-l-106-rn-1-1", "RENEWAL", 1, "SUCCESS", 14900, "2026-12-22T10:00:00Z", null, null, "2027-01-20T10:00:00Z");
        assertThat(get("/summary?" + Q).at("/trialConversion/converted").asLong()).isEqualTo(3);
        // a successful RETRY of a LATER period is not the trial's first period: quin stays unconverted
        payment(9403, 106, "quin", "LIVE", "sub-l-106-rn-1-2", "RETRY", 1, "SUCCESS", 14900, "2027-01-21T10:00:00Z", null, null, "2027-01-20T10:00:00Z");
        assertThat(get("/summary?" + Q).at("/trialConversion/converted").asLong()).isEqualTo(3);
    }

    @Test
    void manualSubscriptions_areNotBillingCancellations() throws Exception {
        // a subscription an admin moved to MANUAL keeps its LIVE environment: still not a billing cancellation
        var olu = state(108, 2, M, AC, PaymentStatus.NONE, BillingMode.MANUAL, false, "LIVE", null, null);
        var oluEnded = state(108, 2, M, LifecycleStatus.CANCELED, PaymentStatus.NONE, BillingMode.MANUAL, false, "LIVE", null, null);
        hist(olu, olu, BillingEventType.CANCEL_REQUESTED, "2026-12-22T10:00:00Z");
        hist(olu, oluEnded, BillingEventType.BRIDGE_CANCELED, "2026-12-23T10:00:00Z");
        JsonNode s = get("/summary?" + Q);
        assertThat(s.at("/cancellations/scheduled").asLong()).isEqualTo(2);
        assertThat(s.at("/cancellations/effective").asLong()).isEqualTo(1);
    }

    /** A payment row with an explicit plan snapshot (code and name), or none at all ({@code code == null}). */
    private void snapshotPayment(long id, long tenant, String slug, String ref, String code, String name, long amount, String paidAt) {
        exec("INSERT INTO master.billing_payments (id, tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, "
                + "attempt_no, customer_email, paid_at, created_at, plan_id, plan_code, plan_name, plan_interval, plan_price_pesewas) "
                + "VALUES (?,?,?,?,'LIVE',?,'UPGRADE',?,'SUCCESS',1,?,?::timestamptz,?::timestamptz,?,?,?,?,?)",
                id, tenant, slug, slug + "@x.test", ref, amount, slug + "@x.test", paidAt, paidAt, code == null ? null : 2L, code, name,
                code == null ? null : "MONTHLY", code == null ? null : amount);
    }

    @Test
    void aRenamedPlanIsOneRow_andAPaymentWithoutSnapshotIsANullCodeRow_rowsAddUpToTheTotals() throws Exception {
        // GROWTH was called "Growth Classic" when this payment was taken (the name is editable; the payment keeps its snapshot)
        snapshotPayment(9500, 104, "kente", "sub-l-104-up-7-1", "GROWTH", "Growth Classic", 5000, "2026-12-04T10:00:00Z");
        refund(3500, 9500, 104, "LIVE", 2000, "COMPLETED", "2026-12-06T10:00:00Z");
        // a payment from before the plan snapshot existed (V56): no code, no name
        snapshotPayment(9501, 104, "kente", "sub-l-104-up-8-1", null, null, 700, "2026-12-05T10:00:00Z");
        refund(3501, 9501, 104, "LIVE", 300, "COMPLETED", "2026-12-07T10:00:00Z");
        // a real plan whose code is the old placeholder must stay its own row
        snapshotPayment(9502, 104, "kente", "sub-l-104-up-9-1", "UNKNOWN", "Unknown Co", 400, "2026-12-05T11:00:00Z");

        var r = asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(BASE + "/summary?" + Q), null);
        assertThat(new com.example.perfume_budget.contract.BillingDocExamples().validate("ReportsSummaryEnvelope", body(r))).as(r.getContentAsString()).isEmpty();
        JsonNode s = body(r).get("data");
        long gross = 0, refunded = 0, net = 0;
        java.util.List<String> codes = new java.util.ArrayList<>();
        for (JsonNode p : s.get("revenueByPlan")) {
            gross += p.get("grossPesewas").asLong();
            refunded += p.get("refundedPesewas").asLong();
            net += p.get("netPesewas").asLong();
            codes.add(p.get("planCode").isNull() ? null : p.get("planCode").asText());
        }
        assertThat(gross).isEqualTo(s.at("/revenue/grossCollectedPesewas").asLong()).isEqualTo(493385 + 5000 + 700 + 400);
        assertThat(refunded).isEqualTo(s.at("/revenue/refundedPesewas").asLong()).isEqualTo(10000 + 2000 + 300);
        assertThat(net).isEqualTo(s.at("/revenue/netRevenuePesewas").asLong());
        assertThat(codes).containsExactly("STARTER", "GROWTH", "SCALE", "UNKNOWN", null);
        JsonNode growth = s.get("revenueByPlan").get(1);
        assertThat(growth.get("planName").asText()).as("the current name of the plan").isEqualTo("Growth");
        assertThat(growth.get("grossPesewas").asLong()).isEqualTo(422940 + 5000);
        assertThat(growth.get("refundedPesewas").asLong()).isEqualTo(10000 + 2000);
        assertThat(s.get("revenueByPlan").get(3).get("planName").asText()).as("no current plan: the snapshot name").isEqualTo("Unknown Co");
        JsonNode none = s.get("revenueByPlan").get(4);
        assertThat(none.get("planName").asText()).isEqualTo("Unknown plan");
        assertThat(none.get("grossPesewas").asLong()).isEqualTo(700);
        assertThat(none.get("refundedPesewas").asLong()).isEqualTo(300);
    }

    @Test
    void feesAreSeparateAndNullWhenUnknown() throws Exception {
        assertThat(get("/summary?" + Q).get("revenue").get("feesPesewas").isNull()).isTrue();
        JsonNode oct = get("/summary?from=2026-10-01T00:00:00Z&to=2026-11-01T00:00:00Z&environment=LIVE");
        assertThat(oct.get("revenue").get("feesPesewas").asLong()).isEqualTo(599);
        assertThat(oct.get("revenue").get("netRevenuePesewas").asLong()).isEqualTo(39900);
    }

    @Test
    void aPastRangeGivesTheSameAnswerAfterLaterActivity() throws Exception {
        JsonNode before = get("/summary?from=2026-11-30T00:00:00Z&to=2026-12-08T00:00:00Z&environment=LIVE");
        hist(state(104, 2, A, AC, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false, "LIVE", 383040L, null),
                state(104, 2, A, LifecycleStatus.CANCELED, PaymentStatus.NONE, BillingMode.PAYSTACK, false, "LIVE", 383040L, null), BillingEventType.CANCEL_EFFECTIVE, "2027-02-01T00:00:00Z");
        payment(9300, 104, "kente", "LIVE", "sub-l-104-rn-9-1", "RENEWAL", 2, "SUCCESS", 5000, "2027-02-02T00:00:00Z", null, null);
        assertThat(get("/summary?from=2026-11-30T00:00:00Z&to=2026-12-08T00:00:00Z&environment=LIVE")).isEqualTo(before);
    }

    @Test
    void csvListsPaymentsAndRefundsOfTheRange_withNegativeRefund() throws Exception {
        var r = asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(BASE + "/export.csv?" + Q), null);
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getContentType()).startsWith("text/csv");
        assertThat(r.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(r.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(r.getHeader("Content-Disposition")).startsWith("attachment; filename=\"billing-20261130T000000Z-20270104T000000Z.csv\"");
        String[] lines = r.getContentAsString().split("\r\n");
        assertThat(lines[0]).isEqualTo("kind,id,reference,tenantSlug,planCode,purpose,amountPesewas,currency,occurredAt");
        assertThat(lines).hasSize(1 + 5 + 1);
        assertThat(lines[3]).isEqualTo("PAYMENT,9001,sub-l-12-tc-0-1,acme,GROWTH,TRIAL_CONVERSION,39900,GHS,2026-12-11T09:30:07Z");
        assertThat(lines[6]).isEqualTo("REFUND,3001,sub-l-12-tc-0-1,acme,GROWTH,TRIAL_CONVERSION,-10000,GHS,2026-12-30T10:00:05Z");
    }
}
