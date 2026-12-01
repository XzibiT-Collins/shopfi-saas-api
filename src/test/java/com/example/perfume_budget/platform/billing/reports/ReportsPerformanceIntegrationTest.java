package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-07 AC4 (billing.md 14.4): on a generated 50k-subscription / 500k-payment ledger the summary and a time series of a typical
 * (one to three month) range answer in <= 300 ms (best of 3 warm calls, in-process), the range queries use the report indexes and
 * never scan the payment table, and the export streams.
 */
class ReportsPerformanceIntegrationTest extends AbstractReportsIntegrationTest {

    @Autowired ReportsService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired ReportsRepository repo;

    private void generate() {
        exec("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, attempt_no, "
                + "customer_email, paid_at, created_at, plan_id, plan_code, plan_name, plan_interval, plan_price_pesewas) "
                + "SELECT 100000 + (g % 50000), 'perf', 'p@x.test', 'LIVE', 'sub-l-perf-' || g, 'UPGRADE', 14900 + (g % 5) * 1000, "
                + "CASE WHEN g % 20 = 0 THEN 'FAILED' ELSE 'SUCCESS' END, 1, 'p@x.test', timestamptz '2025-01-01' + (g % 700) * interval '1 day' + (g % 86400) * interval '1 second', "
                + "timestamptz '2025-01-01' + (g % 700) * interval '1 day', 1 + (g % 3), 'STARTER', 'Starter', 'MONTHLY', 14900 FROM generate_series(1, 500000) g");
        exec("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas, status, completed_at) "
                + "SELECT tenant_id, id, 'LIVE', 'rk-perf-' || id, 1000, 'COMPLETED', paid_at + interval '3 days' FROM master.billing_payments WHERE reference LIKE 'sub-l-perf-%' AND status = 'SUCCESS' AND id % 50 = 0");
        exec("INSERT INTO master.billing_subscription_history (tenant_id, occurred_at, event_type, environment, plan_id, billing_interval, lifecycle_status, billing_mode, "
                + "complimentary, payment_status, locked_price_pesewas, trial_ends_at, mrr_pesewas, prev_lifecycle_status, prev_environment, prev_plan_id, prev_interval, prev_trial_ends_at) "
                + "SELECT 100000 + (g % 50000), timestamptz '2025-01-01' + (g % 700) * interval '1 day', 'TRIAL_CHARGE_SUCCEEDED', 'LIVE', 1 + (g % 3), 'MONTHLY', 'ACTIVE', 'PAYSTACK', FALSE, 'CURRENT', "
                + "14900, timestamptz '2025-01-01' + (g % 700) * interval '1 day', 14900, 'TRIALING', 'LIVE', 1 + (g % 3), 'MONTHLY', timestamptz '2025-01-01' + (g % 700) * interval '1 day' FROM generate_series(1, 150000) g");
        // the steady state autovacuum keeps in production: statistics and the visibility map (index-only scans)
        jdbc.execute("VACUUM ANALYZE master.billing_payments");
        jdbc.execute("VACUUM ANALYZE master.billing_refunds");
        jdbc.execute("VACUUM ANALYZE master.billing_subscription_history");
    }

    private static long bestOf3(Runnable r) {
        long best = Long.MAX_VALUE;
        for (int i = 0; i < 4; i++) { // the first call warms the plan cache
            long t = System.nanoTime();
            r.run();
            long ms = (System.nanoTime() - t) / 1_000_000;
            if (i > 0) {
                best = Math.min(best, ms);
            }
        }
        return best;
    }

    @Test
    void summaryAndSeriesAreFastOnALargeLedger_andUseTheIndexes() {
        generate();
        ReportQuery month = new ReportQuery(Instant.parse("2026-02-01T00:00:00Z"), Instant.parse("2026-03-01T00:00:00Z"), BillingEnvironment.LIVE, null, null);
        ReportQuery quarter = new ReportQuery(Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-04-01T00:00:00Z"), BillingEnvironment.LIVE, 2L, BillingInterval.MONTHLY);
        ReportQuery all24 = new ReportQuery(Instant.parse("2025-01-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"), BillingEnvironment.LIVE, null, null);
        for (ReportQuery q : new ReportQuery[]{month, quarter, all24}) { // per-query profile (printed only, the bound is on the endpoints below)
            StringBuilder b = new StringBuilder("BILL07-PERF-QUERY " + (q == month ? "month" : q == quarter ? "quarter" : "24months"));
            b.append(" revenue=").append(bestOf3(() -> repo.revenue(q))).append("ms");
            b.append(" asAt=").append(bestOf3(() -> repo.asAt(q, q.to()))).append("ms");
            b.append(" cancellations=").append(bestOf3(() -> repo.cancellations(q))).append("ms");
            b.append(" failed=").append(bestOf3(() -> repo.failed(q))).append("ms");
            b.append(" trials=").append(bestOf3(() -> repo.trials(q))).append("ms");
            b.append(" new=").append(bestOf3(() -> repo.newSubscriptions(q))).append("ms");
            b.append(" grossByPlan=").append(bestOf3(() -> repo.grossByPlan(q))).append("ms");
            b.append(" refundedByPlan=").append(bestOf3(() -> repo.refundedByPlan(q))).append("ms");
            System.out.println(b);
        }
        long summaryMs = bestOf3(() -> service.summary(month));
        long filteredMs = bestOf3(() -> service.summary(quarter));
        long seriesMs = bestOf3(() -> service.timeseries(quarter, "REVENUE", "week"));
        long mrrMs = bestOf3(() -> service.timeseries(quarter, "MRR", "day"));
        // the widest allowed range: 24 months over the whole generated ledger, and its monthly series
        ReportQuery all = new ReportQuery(Instant.parse("2025-01-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:00Z"), BillingEnvironment.LIVE, null, null);
        long fullMs = bestOf3(() -> service.summary(all));
        long fullSeriesMs = bestOf3(() -> service.timeseries(all, "REVENUE", "month"));
        long fullMrrMs = bestOf3(() -> service.timeseries(all, "MRR", "month"));
        System.out.println("BILL07-PERF summary=" + summaryMs + "ms filtered=" + filteredMs + "ms revenueSeries=" + seriesMs + "ms mrrSeries=" + mrrMs
                + "ms summary24m=" + fullMs + "ms revenueSeries24m=" + fullSeriesMs + "ms mrrSeries24m=" + fullMrrMs + "ms");
        assertThat(fullMs).isLessThanOrEqualTo(300);
        assertThat(fullSeriesMs).isLessThanOrEqualTo(300);
        assertThat(fullMrrMs).isLessThanOrEqualTo(300);
        assertThat(summaryMs).isLessThanOrEqualTo(300);
        assertThat(filteredMs).isLessThanOrEqualTo(300);
        assertThat(seriesMs).isLessThanOrEqualTo(300);
        assertThat(mrrMs).isLessThanOrEqualTo(300);

        String grossPlan = String.join("\n", jdbc.queryForList("EXPLAIN SELECT coalesce(sum(p.amount_pesewas), 0), sum(p.fees_pesewas) FROM master.billing_payments p "
                + "WHERE p.status = 'SUCCESS' AND p.purpose <> 'CARD_VERIFY' AND p.paid_at >= '2026-02-01' AND p.paid_at < '2026-03-01' AND p.environment = 'LIVE'", String.class));
        assertThat(grossPlan).contains("idx_bpay_rep_paid").doesNotContain("Seq Scan on billing_payments");
        String failedPlan = String.join("\n", jdbc.queryForList("EXPLAIN SELECT count(*) FROM master.billing_payments p WHERE p.status = 'FAILED' AND p.created_at >= '2026-02-01' "
                + "AND p.created_at < '2026-03-01' AND p.environment = 'LIVE'", String.class));
        assertThat(failedPlan).contains("idx_bpay_rep_failed").doesNotContain("Seq Scan on billing_payments");
        String refundPlan = String.join("\n", jdbc.queryForList("EXPLAIN SELECT sum(r.amount_pesewas) FROM master.billing_refunds r WHERE r.status = 'COMPLETED' "
                + "AND r.completed_at >= '2026-02-01' AND r.completed_at < '2026-03-01' AND r.environment = 'LIVE'", String.class));
        assertThat(refundPlan).contains("idx_brefund_rep_done").doesNotContain("Seq Scan on billing_refunds");
        assertThat(String.join("\n", jdbc.queryForList("EXPLAIN SELECT count(*) FROM master.billing_report_first_payments f WHERE f.paid_at >= '2026-02-01' "
                + "AND f.paid_at < '2026-03-01' AND f.environment = 'LIVE'", String.class))).doesNotContain("Seq Scan on billing_payments");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master.billing_report_first_payments", Long.class)).as("one row per tenant with a successful payment (every 20th tenant only ever failed)").isEqualTo(47500L);

        // the export of a month of this ledger streams (generated once: 500k rows are not inserted twice)
        long[] n = {0};
        service.exportCsv(new ReportQuery(Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-02-01T00:00:00Z"), BillingEnvironment.LIVE, null, null),
                new java.io.OutputStream() {
                    @Override
                    public void write(int b) {
                        if (b == '\n') {
                            n[0]++;
                        }
                    }
                });
        assertThat(n[0]).isGreaterThan(10000);
    }
}
