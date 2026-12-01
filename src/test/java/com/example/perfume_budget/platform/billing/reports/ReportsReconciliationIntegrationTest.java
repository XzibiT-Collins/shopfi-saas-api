package com.example.perfume_budget.platform.billing.reports;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-07 reconciliation: the report totals equal the sum of the immutable ledger rows for a seeded scenario with an upgrade, a retry
 * that finally succeeded, failed attempts, partial and repeated refunds, a PENDING and a FAILED refund (never netted), a
 * CARD_VERIFY hold and TEST rows. The expected numbers come from independent plain SQL over the ledger tables.
 */
class ReportsReconciliationIntegrationTest extends AbstractReportsIntegrationTest {

    static final String FROM = "2026-12-01T00:00:00Z", TO = "2027-03-01T00:00:00Z";

    private void scenario() {
        payment(1, 201, "a", "LIVE", "sub-l-201-tc-0-1", "TRIAL_CONVERSION", 1, "SUCCESS", 14900, "2026-12-05T10:00:00Z", null, 120L);
        payment(2, 201, "a", "LIVE", "sub-l-201-rn-1-1", "RENEWAL", 1, "FAILED", 14900, null, "2027-01-05T10:00:00Z", null);
        payment(3, 201, "a", "LIVE", "sub-l-201-rt-1-2", "RETRY", 1, "SUCCESS", 14900, "2027-01-08T10:00:00Z", "2027-01-08T09:59:00Z", 120L);
        payment(4, 201, "a", "LIVE", "sub-l-201-up-2-1", "UPGRADE", 2, "SUCCESS", 20000, "2027-01-20T10:00:00Z", null, null);
        payment(5, 202, "b", "LIVE", "sub-l-202-tc-0-1", "TRIAL_CONVERSION", 3, "SUCCESS", 99900, "2026-12-30T23:59:59Z", null, 999L);
        payment(6, 202, "b", "LIVE", "sub-l-202-rn-1-1", "RENEWAL", 3, "SUCCESS", 99900, "2027-02-28T23:59:59Z", null, null);
        payment(7, 203, "c", "LIVE", "sub-l-203-cv-0-1", "CARD_VERIFY", 1, "SUCCESS", 100, "2027-01-02T00:00:00Z", null, null);
        payment(8, 203, "c", "LIVE", "sub-l-203-tc-0-1", "TRIAL_CONVERSION", 1, "FAILED", 14900, null, "2027-01-03T00:00:00Z", null);
        payment(9, 204, "d", "TEST", "sub-t-204-tc-0-1", "TRIAL_CONVERSION", 1, "SUCCESS", 7777, "2027-01-03T00:00:00Z", null, null);
        payment(10, 202, "b", "LIVE", "sub-l-202-rn-9-1", "RENEWAL", 3, "SUCCESS", 99900, "2027-03-01T00:00:00Z", null, null); // exactly at `to`: outside
        refund(1, 5, 202, "LIVE", 30000, "COMPLETED", "2027-01-10T00:00:00Z");
        refund(2, 5, 202, "LIVE", 20000, "COMPLETED", "2027-02-10T00:00:00Z");
        refund(3, 4, 201, "LIVE", 5000, "COMPLETED", "2027-02-11T00:00:00Z");
        refund(4, 6, 202, "LIVE", 1000, "PENDING", null);
        refund(5, 6, 202, "LIVE", 2000, "FAILED", null);
        refund(6, 9, 204, "TEST", 3000, "COMPLETED", "2027-02-11T00:00:00Z");
        refund(7, 1, 201, "LIVE", 4000, "COMPLETED", "2026-11-20T00:00:00Z"); // completed before the range
    }

    @Test
    void reportTotalsEqualTheLedger() throws Exception {
        scenario();
        long gross = scalar("SELECT coalesce(sum(amount_pesewas),0) FROM master.billing_payments WHERE environment='LIVE' AND status='SUCCESS' AND purpose<>'CARD_VERIFY' "
                + "AND paid_at >= ?::timestamptz AND paid_at < ?::timestamptz", FROM, TO);
        long refunded = scalar("SELECT coalesce(sum(r.amount_pesewas),0) FROM master.billing_refunds r WHERE r.environment='LIVE' AND r.status='COMPLETED' "
                + "AND r.completed_at >= ?::timestamptz AND r.completed_at < ?::timestamptz", FROM, TO);
        assertThat(gross).isEqualTo(14900 + 14900 + 20000 + 99900 + 99900);
        assertThat(refunded).isEqualTo(55000);

        JsonNode s = get("/summary?from=" + FROM + "&to=" + TO + "&environment=LIVE");
        JsonNode rev = s.get("revenue");
        assertThat(rev.get("grossCollectedPesewas").asLong()).isEqualTo(gross);
        assertThat(rev.get("refundedPesewas").asLong()).isEqualTo(refunded);
        assertThat(rev.get("netRevenuePesewas").asLong()).isEqualTo(gross - refunded);
        assertThat(rev.get("feesPesewas").asLong()).isEqualTo(120 + 120 + 999);
        assertThat(s.get("failedPayments").get("count").asLong()).isEqualTo(2);
        assertThat(s.get("failedPayments").get("amountPesewas").asLong()).isEqualTo(29800);

        long planGross = 0, planRefunded = 0, planNet = 0;
        for (JsonNode p : s.get("revenueByPlan")) {
            planGross += p.get("grossPesewas").asLong();
            planRefunded += p.get("refundedPesewas").asLong();
            planNet += p.get("netPesewas").asLong();
        }
        assertThat(planGross).isEqualTo(gross);
        assertThat(planRefunded).isEqualTo(refunded);
        assertThat(planNet).isEqualTo(gross - refunded);
        // the upgrade (plan 2) is revenue of GROWTH and its refund nets against GROWTH
        for (JsonNode p : s.get("revenueByPlan")) {
            if (p.get("planCode").asText().equals("GROWTH")) {
                assertThat(p.get("grossPesewas").asLong()).isEqualTo(20000);
                assertThat(p.get("refundedPesewas").asLong()).isEqualTo(5000);
            }
        }

        for (String g : new String[]{"day", "week", "month"}) {
            long sum = 0;
            for (JsonNode p : get("/timeseries?metric=REVENUE&granularity=" + g + "&from=2026-12-01T00:00:00Z&to=2027-02-01T00:00:00Z&environment=LIVE").get("points")) {
                sum += p.get("value").asLong();
            }
            long expected = scalar("SELECT coalesce(sum(amount_pesewas),0) FROM master.billing_payments WHERE environment='LIVE' AND status='SUCCESS' AND purpose<>'CARD_VERIFY' "
                    + "AND paid_at >= '2026-12-01T00:00:00Z' AND paid_at < '2027-02-01T00:00:00Z'")
                    - scalar("SELECT coalesce(sum(amount_pesewas),0) FROM master.billing_refunds WHERE environment='LIVE' AND status='COMPLETED' "
                    + "AND completed_at >= '2026-12-01T00:00:00Z' AND completed_at < '2027-02-01T00:00:00Z'");
            assertThat(sum).as("series " + g).isEqualTo(expected);
        }

        var csv = asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(BASE + "/export.csv?from=" + FROM + "&to=" + TO + "&environment=LIVE"), null);
        long csvSum = 0;
        int rows = 0;
        String[] lines = csv.getContentAsString().split("\r\n");
        for (int i = 1; i < lines.length; i++) {
            csvSum += Long.parseLong(lines[i].split(",")[6]);
            rows++;
        }
        assertThat(csvSum).isEqualTo(gross - refunded);
        assertThat(rows).isEqualTo(5 + 3);
    }

    @Test
    void newSubscriptions_countTheFirstSuccessfulPaymentOnly() throws Exception {
        scenario();
        // 201 first paid 12-05, 202 first paid 12-30; 203 only a verification hold and a failure
        assertThat(get("/summary?from=" + FROM + "&to=" + TO + "&environment=LIVE").get("newSubscriptions").asLong()).isEqualTo(2);
        assertThat(get("/summary?from=2027-01-01T00:00:00Z&to=" + TO + "&environment=LIVE").get("newSubscriptions").asLong()).isZero();
    }

    @Test
    void theFirstPaymentIsTheEarliest_whateverTheOrderPaymentsBecomeSuccessful() throws Exception {
        // tenant 205: a payment in the range succeeds first, then an OLDER one (paid before the range) is recorded: not new in the range
        payment(20, 205, "e", "LIVE", "sub-l-205-rn-1-1", "RENEWAL", 1, "SUCCESS", 14900, "2027-01-15T00:00:00Z", null, null);
        assertThat(get("/summary?from=" + FROM + "&to=" + TO + "&environment=LIVE").get("newSubscriptions").asLong()).isEqualTo(1);
        payment(21, 205, "e", "LIVE", "sub-l-205-tc-0-1", "TRIAL_CONVERSION", 1, "SUCCESS", 14900, "2026-11-15T00:00:00Z", null, null);
        assertThat(get("/summary?from=" + FROM + "&to=" + TO + "&environment=LIVE").get("newSubscriptions").asLong()).isZero();
        // tenant 206: INITIATED -> SUCCESS through the ledger's forward move; a failure and a hold never count
        payment(22, 206, "f", "LIVE", "sub-l-206-tc-0-1", "TRIAL_CONVERSION", 1, "INITIATED", 14900, null, "2027-01-20T00:00:00Z", null);
        payment(23, 206, "f", "LIVE", "sub-l-206-cv-0-1", "CARD_VERIFY", 1, "SUCCESS", 100, "2026-11-01T00:00:00Z", null, null);
        payment(24, 206, "f", "LIVE", "sub-l-206-rn-9-1", "RENEWAL", 1, "FAILED", 14900, null, "2026-11-02T00:00:00Z", null);
        assertThat(get("/summary?from=" + FROM + "&to=" + TO + "&environment=LIVE").get("newSubscriptions").asLong()).isZero();
        exec("UPDATE master.billing_payments SET status = 'SUCCESS', paid_at = '2027-01-20T00:00:05Z', verified_at = now() WHERE id = 22");
        assertThat(get("/summary?from=" + FROM + "&to=" + TO + "&environment=LIVE").get("newSubscriptions").asLong()).isEqualTo(1);
        assertThat(get("/summary?from=" + FROM + "&to=" + TO + "&environment=TEST").get("newSubscriptions").asLong()).isZero();
    }

    @Test
    void emptyLedger_isZerosAndNulls() throws Exception {
        JsonNode s = get("/summary?from=" + FROM + "&to=" + TO + "&environment=LIVE");
        assertThat(s.get("revenue").get("netRevenuePesewas").asLong()).isZero();
        assertThat(s.get("trialConversion").get("rateBps").isNull()).isTrue();
        assertThat(s.get("arpuPesewas").isNull()).isTrue();
        assertThat(s.get("revenueByPlan")).isEmpty();
    }
}
