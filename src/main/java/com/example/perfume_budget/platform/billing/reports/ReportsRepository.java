package com.example.perfume_budget.platform.billing.reports;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only SQL of the billing reports (billing.md 14). Every query is a bounded range or aggregate over an indexed column
 * (V59): payments by {@code paid_at} / {@code created_at}, refunds by {@code completed_at}, subscription history by
 * {@code occurred_at}; no per-subscription or per-payment round trips. TEST and LIVE are never mixed (every query filters the
 * environment). Nothing here writes.
 */
@Repository
@Transactional(readOnly = true)
public class ReportsRepository {

    private static final String SUCCESS = "p.status = 'SUCCESS' AND p.purpose <> 'CARD_VERIFY'";
    /**
     * The refunded payment of a counted refund (BILL-07b AC1, owner decision 2026-12-01): not a CARD_VERIFY hold, and SUCCESS, so a refund of
     * a flagged payment that is not SUCCESS (in flight or released as FAILED, refunded after a Paystack verify) is in no figure, like its money.
     */
    private static final String REFUNDED_PAYMENT = " AND p.purpose <> 'CARD_VERIFY' AND p.status = 'SUCCESS'";

    private final JdbcTemplate jdbc;

    public ReportsRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** BILL-07b AC4: {@code SET LOCAL statement_timeout} for the rest of the caller's transaction (every report runs in one). */
    @Transactional(readOnly = true, propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void statementTimeout(long millis) {
        jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class, Math.max(1, millis) + "ms");
    }

    /** SQL fragment + arguments of the payment-side filters (environment, plan, interval of the payment's snapshot). */
    private static final class Where {
        final StringBuilder sql = new StringBuilder();
        final List<Object> args = new ArrayList<>();

        Where(String alias, String planColumn, String intervalColumn, ReportQuery q) {
            sql.append(alias).append("environment = ?");
            args.add(q.environment().name());
            if (q.planId() != null) {
                sql.append(" AND ").append(alias).append(planColumn).append(" = ?");
                args.add(q.planId());
            }
            if (q.interval() != null) {
                sql.append(" AND ").append(alias).append(intervalColumn).append(" = ?");
                args.add(q.interval().name());
            }
        }
    }

    private static Where payment(ReportQuery q) {
        return new Where("p.", "plan_id", "plan_interval", q);
    }

    private static Where first(ReportQuery q) {
        return new Where("f.", "plan_id", "plan_interval", q);
    }

    private static Where historyAfter(ReportQuery q) {
        return new Where("h.", "plan_id", "billing_interval", q);
    }

    private static Where historyPrev(ReportQuery q) {
        Where w = new Where("h.prev_", "plan_id", "interval", q);
        return w;
    }

    private static Object[] args(Object[]... parts) {
        List<Object> out = new ArrayList<>();
        for (Object[] p : parts) {
            out.addAll(List.of(p));
        }
        return out.toArray();
    }

    private static Timestamp ts(Instant i) {
        return Timestamp.from(i);
    }

    // ------------------------------------------------------------------------------------------------------------ revenue

    public record Money(long gross, Long fees, long refunded) {
    }

    /** Gross and fees from the per-plan sums (one range scan for both), refunded from the refund ledger. */
    public Money revenue(ReportQuery q) {
        long gross = 0;
        Long fees = null;
        for (PlanMoney p : grossByPlan(q)) {
            gross += p.amount();
            if (p.fees() != null) {
                fees = (fees == null ? 0 : fees) + p.fees();
            }
        }
        return new Money(gross, fees, refunded(q));
    }

    private long refunded(ReportQuery q) {
        Long v = jdbc.queryForObject("SELECT coalesce(sum(r.amount_pesewas), 0) FROM master.billing_refunds r JOIN master.billing_payments p ON p.id = r.payment_id "
                + "WHERE r.status = 'COMPLETED' AND r.completed_at >= ? AND r.completed_at < ? AND r.environment = ?" + REFUNDED_PAYMENT
                + (q.planId() != null ? " AND p.plan_id = ?" : "") + (q.interval() != null ? " AND p.plan_interval = ?" : ""),
                Long.class, filterArgs(q, true));
        return v == null ? 0 : v;
    }

    /** from, to, environment of the refund, then plan / interval of the refunded payment. */
    private static Object[] filterArgs(ReportQuery q, boolean refund) {
        List<Object> a = new ArrayList<>();
        a.add(ts(q.from()));
        a.add(ts(q.to()));
        a.add(q.environment().name());
        if (q.planId() != null) {
            a.add(q.planId());
        }
        if (q.interval() != null) {
            a.add(q.interval().name());
        }
        return a.toArray();
    }

    /** {@code fees} is the sum of the recorded Paystack fees of the group, {@code null} when none of its payments has one. */
    /**
     * One group of revenue by plan. {@code code} is the plan CODE of the payment's snapshot, {@code null} for a payment without a
     * snapshot (never a placeholder string, which a real plan code could take). The group is the code alone: a plan renamed between
     * two payments of the range stays ONE row, named by the current plan (else the latest snapshot of the group), so the rows always
     * add up to the totals. {@code fees} is the sum of the recorded Paystack fees, {@code null} when none of the group has one.
     */
    public record PlanMoney(String code, String name, Integer sortOrder, long amount, Long fees) {
    }

    /** Name and sort order of a group: the current plan with that code, else the snapshot name of the group's latest payment. */
    private static final String PLAN_LOOKUP = " LEFT JOIN master.plans pl ON pl.code = g.code LEFT JOIN master.billing_payments lp ON lp.id = g.last_id";

    private static PlanMoney planMoney(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new PlanMoney(rs.getString(1), rs.getString(2), (Integer) rs.getObject(3), rs.getLong(4), rs.getObject(5) == null ? null : rs.getLong(5));
    }

    public List<PlanMoney> grossByPlan(ReportQuery q) {
        Where w = payment(q);
        return jdbc.query("SELECT g.code, coalesce(pl.name, lp.plan_name), pl.sort_order, g.amount, g.fees FROM (SELECT p.plan_code AS code, max(p.id) AS last_id, "
                + "sum(p.amount_pesewas) AS amount, sum(p.fees_pesewas)::bigint AS fees "
                + "FROM master.billing_payments p WHERE " + SUCCESS + " AND p.paid_at >= ? AND p.paid_at < ? AND " + w.sql + " GROUP BY p.plan_code) g"
                + PLAN_LOOKUP, (rs, i) -> planMoney(rs), args(new Object[]{ts(q.from()), ts(q.to())}, w.args.toArray()));
    }

    /** Completed refunds of the range grouped by the plan code of the refunded payment (same grouping and naming as the gross). */
    public List<PlanMoney> refundedByPlan(ReportQuery q) {
        return jdbc.query("SELECT g.code, coalesce(pl.name, lp.plan_name), pl.sort_order, g.amount, NULL FROM (SELECT p.plan_code AS code, max(p.id) AS last_id, "
                + "sum(r.amount_pesewas) AS amount FROM master.billing_refunds r JOIN master.billing_payments p ON p.id = r.payment_id "
                + "WHERE r.status = 'COMPLETED' AND r.completed_at >= ? AND r.completed_at < ? AND r.environment = ?" + REFUNDED_PAYMENT
                + (q.planId() != null ? " AND p.plan_id = ?" : "") + (q.interval() != null ? " AND p.plan_interval = ?" : "") + " GROUP BY p.plan_code) g"
                + PLAN_LOOKUP, (rs, i) -> planMoney(rs), filterArgs(q, true));
    }

    // ------------------------------------------------------------------------------------------------------ payment counts

    /**
     * Subscriptions whose FIRST successful non-verification payment (per tenant and environment) is in the range: one row per tenant in
     * {@code billing_report_first_payments} (V59, kept by a ledger trigger), filtered by that payment's plan and interval snapshot.
     */
    public long newSubscriptions(ReportQuery q) {
        Where w = first(q);
        Long v = jdbc.queryForObject("SELECT count(*) FROM master.billing_report_first_payments f WHERE f.paid_at >= ? AND f.paid_at < ? AND " + w.sql,
                Long.class, args(new Object[]{ts(q.from()), ts(q.to())}, w.args.toArray()));
        return v == null ? 0 : v;
    }

    public record Failed(long count, long amount) {
    }

    public Failed failed(ReportQuery q) {
        Where w = payment(q);
        Map<String, Object> m = jdbc.queryForMap("SELECT count(*) AS c, coalesce(sum(p.amount_pesewas), 0) AS a FROM master.billing_payments p "
                + "WHERE p.status = 'FAILED' AND p.created_at >= ? AND p.created_at < ? AND " + w.sql, args(new Object[]{ts(q.from()), ts(q.to())}, w.args.toArray()));
        return new Failed(((Number) m.get("c")).longValue(), ((Number) m.get("a")).longValue());
    }

    // ------------------------------------------------------------------------------------------------- subscription history

    public record AsAt(long mrr, long active, long riskSubscriptions, long riskAmount) {
    }

    private static final String DELTAS = "coalesce(sum(CASE WHEN h.mrr_pesewas IS NOT NULL AND %1$s THEN h.mrr_pesewas ELSE 0 END), 0) "
            + "- coalesce(sum(CASE WHEN h.prev_mrr_pesewas IS NOT NULL AND %2$s THEN h.prev_mrr_pesewas ELSE 0 END), 0), "
            + "coalesce(sum(CASE WHEN h.mrr_pesewas IS NOT NULL AND %1$s THEN 1 ELSE 0 END), 0) "
            + "- coalesce(sum(CASE WHEN h.prev_mrr_pesewas IS NOT NULL AND %2$s THEN 1 ELSE 0 END), 0), "
            + "coalesce(sum(CASE WHEN h.risk_pesewas IS NOT NULL AND %1$s THEN 1 ELSE 0 END), 0) "
            + "- coalesce(sum(CASE WHEN h.prev_risk_pesewas IS NOT NULL AND %2$s THEN 1 ELSE 0 END), 0), "
            + "coalesce(sum(CASE WHEN h.risk_pesewas IS NOT NULL AND %1$s THEN h.risk_pesewas ELSE 0 END), 0) "
            + "- coalesce(sum(CASE WHEN h.prev_risk_pesewas IS NOT NULL AND %2$s THEN h.prev_risk_pesewas ELSE 0 END), 0)";

    /** Arguments in placeholder order of {@link #DELTAS}: after x4 filters, prev x4 (each of the four sums uses both). */
    private static Object[] deltaArgs(ReportQuery q) {
        Where a = historyAfter(q);
        Where p = historyPrev(q);
        List<Object> out = new ArrayList<>();
        // order of appearance in DELTAS: after(mrr), prev(mrr), after(active), prev(active), after(risk n), prev(risk n), after(risk sum), prev(risk sum)
        for (int i = 0; i < 4; i++) {
            out.addAll(a.args);
            out.addAll(p.args);
        }
        return out.toArray();
    }

    private static String deltas(ReportQuery q) {
        return String.format(DELTAS, "(" + historyAfter(q).sql + ")", "(" + historyPrev(q).sql + ")");
    }

    /** MRR, active subscriptions and outstanding as at {@code at} (rows before it). */
    public AsAt asAt(ReportQuery q, Instant at) {
        Object[] d = deltaArgs(q);
        return jdbc.query("SELECT " + deltas(q) + " FROM master.billing_subscription_history h WHERE h.occurred_at < ?",
                rs -> {
                    rs.next();
                    return new AsAt(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4));
                }, args(d, new Object[]{ts(at)}));
    }

    /** Per-bucket MRR / active deltas; rows before the first bucket are folded into it. Rows at or after {@code to} are excluded. */
    public Map<LocalDateTime, long[]> mrrDeltasByBucket(ReportQuery q, ReportBuckets g) {
        Object[] d = deltaArgs(q);
        Buckets b = new Buckets(q, g);
        Map<LocalDateTime, long[]> out = new LinkedHashMap<>();
        jdbc.query("SELECT " + b.sql("h.occurred_at") + " AS b, " + deltas(q) + " FROM master.billing_subscription_history h WHERE h.occurred_at < ? GROUP BY 1",
                (RowCallbackHandler) rs -> b.fill(out, rs, 2), args(d, new Object[]{ts(q.to())}));
        return out;
    }

    public record Cancels(long scheduled, long effective) {
    }

    private static final String CANCEL_SCHEDULED = "h.event_type = 'CANCEL_REQUESTED' AND h.billing_mode = 'PAYSTACK'";
    private static final String CANCEL_EFFECTIVE = "h.lifecycle_status IN ('CANCELED', 'EXPIRED') AND (h.prev_lifecycle_status IS NULL "
            + "OR h.prev_lifecycle_status NOT IN ('CANCELED', 'EXPIRED')) AND h.billing_mode = 'PAYSTACK'";

    /** Two counts, each on its own partial index of the history (V59): requests, and transitions into an ended status. */
    public Cancels cancellations(ReportQuery q) {
        Where w = historyAfter(q);
        Object[] a = args(new Object[]{ts(q.from()), ts(q.to())}, w.args.toArray());
        Long scheduled = jdbc.queryForObject("SELECT count(*) FROM master.billing_subscription_history h WHERE h.occurred_at >= ? AND h.occurred_at < ? AND "
                + CANCEL_SCHEDULED + " AND " + w.sql, Long.class, a);
        Long effective = jdbc.queryForObject("SELECT count(*) FROM master.billing_subscription_history h WHERE h.occurred_at >= ? AND h.occurred_at < ? AND "
                + CANCEL_EFFECTIVE + " AND " + w.sql, Long.class, a);
        return new Cancels(scheduled == null ? 0 : scheduled, effective == null ? 0 : effective);
    }

    public record Trials(long ended, long converted) {
    }

    private static final String TRIAL_BASE = "h.prev_lifecycle_status = 'TRIALING' AND h.lifecycle_status <> 'TRIALING' AND h.billing_mode = 'PAYSTACK' "
            + "AND h.prev_trial_ends_at >= ? AND h.prev_trial_ends_at < ? "
            + "AND NOT EXISTS (SELECT 1 FROM master.billing_subscription_history z WHERE z.tenant_id = h.tenant_id AND z.event_type = 'TRIAL_STARTED' "
            + "AND z.trial_zero_length AND z.trial_ends_at = h.prev_trial_ends_at)";
    /**
     * Converted: the first billed period of the trial was paid. Every first charge (the trial-end charge, a retry of it after a decline,
     * the NO_CARD charge) bills the period that starts AT the trial end, so the match is on {@code period_start}, not on the clock. A
     * LEFT JOIN on the distinct paid first periods (a hash join over the conversions) instead of one correlated probe per trial.
     */
    private static final String CONVERSIONS = " LEFT JOIN (SELECT DISTINCT c.tenant_id, c.environment, c.period_start FROM master.billing_payments c "
            + "WHERE c.status = 'SUCCESS' AND c.purpose IN ('TRIAL_CONVERSION', 'RETRY')) cv "
            + "ON cv.tenant_id = h.tenant_id AND cv.environment = h.prev_environment AND cv.period_start = h.prev_trial_ends_at ";

    public Trials trials(ReportQuery q) {
        Where w = historyPrev(q);
        return jdbc.query("SELECT count(*), count(cv.tenant_id) FROM master.billing_subscription_history h" + CONVERSIONS + "WHERE "
                + TRIAL_BASE + " AND " + w.sql, rs -> {
            rs.next();
            return new Trials(rs.getLong(1), rs.getLong(2));
        }, args(new Object[]{ts(q.from()), ts(q.to())}, w.args.toArray()));
    }

    // ------------------------------------------------------------------------------------------------------- bucketed flows

    /**
     * The UTC buckets of a series as one {@code width_bucket} over the bucket starts (computed by {@link ReportBuckets}, the single
     * definition of the boundaries): a binary search per row instead of a time-zone conversion and truncation, and the SQL and the
     * Java side can never disagree on a boundary. Index 0 (before the first start) folds into the first bucket (the MRR "as at" sum).
     */
    private static final class Buckets {
        final List<LocalDateTime> starts;

        Buckets(ReportQuery q, ReportBuckets g) {
            starts = g.buckets(q.from(), q.to());
        }

        String sql(String column) {
            StringBuilder b = new StringBuilder("width_bucket(").append(column).append(", '{");
            for (int i = 0; i < starts.size(); i++) {
                b.append(i == 0 ? "" : ",").append(ReportBuckets.instant(starts.get(i)));
            }
            return b.append("}'::timestamptz[])").toString();
        }

        void fill(Map<LocalDateTime, long[]> out, java.sql.ResultSet rs, int cols) throws java.sql.SQLException {
            long[] v = new long[cols];
            for (int i = 0; i < cols; i++) {
                v[i] = rs.getLong(i + 2);
            }
            LocalDateTime key = starts.get(Math.max(0, rs.getInt(1) - 1));
            long[] prev = out.get(key);
            if (prev != null) {
                for (int i = 0; i < cols; i++) {
                    v[i] += prev[i];
                }
            }
            out.put(key, v);
        }
    }

    /** gross per bucket */
    public Map<LocalDateTime, long[]> grossByBucket(ReportQuery q, ReportBuckets g) {
        Buckets b = new Buckets(q, g);
        Where w = payment(q);
        Map<LocalDateTime, long[]> out = new LinkedHashMap<>();
        jdbc.query("SELECT " + b.sql("p.paid_at") + ", coalesce(sum(p.amount_pesewas), 0) FROM master.billing_payments p WHERE " + SUCCESS
                        + " AND p.paid_at >= ? AND p.paid_at < ? AND " + w.sql + " GROUP BY 1",
                (RowCallbackHandler) rs -> b.fill(out, rs, 1), args(new Object[]{ts(q.from()), ts(q.to())}, w.args.toArray()));
        return out;
    }

    public Map<LocalDateTime, long[]> refundedByBucket(ReportQuery q, ReportBuckets g) {
        Buckets b = new Buckets(q, g);
        Map<LocalDateTime, long[]> out = new LinkedHashMap<>();
        jdbc.query("SELECT " + b.sql("r.completed_at") + ", coalesce(sum(r.amount_pesewas), 0) FROM master.billing_refunds r JOIN master.billing_payments p ON p.id = r.payment_id "
                        + "WHERE r.status = 'COMPLETED' AND r.completed_at >= ? AND r.completed_at < ? AND r.environment = ?" + REFUNDED_PAYMENT
                        + (q.planId() != null ? " AND p.plan_id = ?" : "") + (q.interval() != null ? " AND p.plan_interval = ?" : "") + " GROUP BY 1",
                (RowCallbackHandler) rs -> b.fill(out, rs, 1), filterArgs(q, true));
        return out;
    }

    public Map<LocalDateTime, long[]> newByBucket(ReportQuery q, ReportBuckets g) {
        Buckets b = new Buckets(q, g);
        Where w = first(q);
        Map<LocalDateTime, long[]> out = new LinkedHashMap<>();
        jdbc.query("SELECT " + b.sql("f.paid_at") + ", count(*) FROM master.billing_report_first_payments f WHERE f.paid_at >= ? AND f.paid_at < ? AND " + w.sql
                        + " GROUP BY 1", (RowCallbackHandler) rs -> b.fill(out, rs, 1), args(new Object[]{ts(q.from()), ts(q.to())}, w.args.toArray()));
        return out;
    }

    public Map<LocalDateTime, long[]> failedByBucket(ReportQuery q, ReportBuckets g) {
        Buckets b = new Buckets(q, g);
        Where w = payment(q);
        Map<LocalDateTime, long[]> out = new LinkedHashMap<>();
        jdbc.query("SELECT " + b.sql("p.created_at") + ", count(*) FROM master.billing_payments p WHERE p.status = 'FAILED' AND p.created_at >= ? AND p.created_at < ? AND "
                + w.sql + " GROUP BY 1", (RowCallbackHandler) rs -> b.fill(out, rs, 1), args(new Object[]{ts(q.from()), ts(q.to())}, w.args.toArray()));
        return out;
    }

    public Map<LocalDateTime, long[]> cancelledByBucket(ReportQuery q, ReportBuckets g) {
        Buckets b = new Buckets(q, g);
        Where w = historyAfter(q);
        Map<LocalDateTime, long[]> out = new LinkedHashMap<>();
        jdbc.query("SELECT " + b.sql("h.occurred_at") + ", count(*) FROM master.billing_subscription_history h WHERE h.occurred_at >= ? AND h.occurred_at < ? AND "
                + CANCEL_EFFECTIVE + " AND " + w.sql + " GROUP BY 1", (RowCallbackHandler) rs -> b.fill(out, rs, 1),
                args(new Object[]{ts(q.from()), ts(q.to())}, w.args.toArray()));
        return out;
    }

    public Map<LocalDateTime, long[]> trialsByBucket(ReportQuery q, ReportBuckets g) {
        Buckets b = new Buckets(q, g);
        Where w = historyPrev(q);
        Map<LocalDateTime, long[]> out = new LinkedHashMap<>();
        jdbc.query("SELECT " + b.sql("h.prev_trial_ends_at") + ", count(*), count(cv.tenant_id) "
                + "FROM master.billing_subscription_history h" + CONVERSIONS + "WHERE " + TRIAL_BASE + " AND " + w.sql + " GROUP BY 1", (RowCallbackHandler) rs -> b.fill(out, rs, 2),
                args(new Object[]{ts(q.from()), ts(q.to())}, w.args.toArray()));
        return out;
    }

    // ----------------------------------------------------------------------------------------------------------------- CSV

    /** One export row: payment (positive amount) or completed refund (negative amount), oldest first. */
    public record ExportRow(String kind, long id, String reference, String tenantSlug, String planCode, String purpose, long amountPesewas,
                            String currency, Instant occurredAt) {
    }

    /** Streams the rows with a cursor (fetch size 1000) so a 24-month export never sits in memory. */
    public void export(ReportQuery q, java.util.function.Consumer<ExportRow> sink) {
        Where w = payment(q);
        List<Object> a = new ArrayList<>();
        a.add(ts(q.from()));
        a.add(ts(q.to()));
        a.addAll(w.args);
        a.addAll(List.of(ts(q.from()), ts(q.to())));
        a.add(q.environment().name());
        if (q.planId() != null) {
            a.add(q.planId());
        }
        if (q.interval() != null) {
            a.add(q.interval().name());
        }
        String sql = "SELECT kind, id, reference, tenant_slug, plan_code, purpose, amount, currency, at FROM ("
                + "SELECT 'PAYMENT' AS kind, p.id, p.reference, p.tenant_slug, p.plan_code, p.purpose, p.amount_pesewas AS amount, p.currency, p.paid_at AS at "
                + "FROM master.billing_payments p WHERE " + SUCCESS + " AND p.paid_at >= ? AND p.paid_at < ? AND " + w.sql
                + " UNION ALL SELECT 'REFUND', r.id, p.reference, p.tenant_slug, p.plan_code, p.purpose, -r.amount_pesewas, p.currency, r.completed_at "
                + "FROM master.billing_refunds r JOIN master.billing_payments p ON p.id = r.payment_id WHERE r.status = 'COMPLETED' AND r.completed_at >= ? AND r.completed_at < ? "
                + "AND r.environment = ?" + REFUNDED_PAYMENT + (q.planId() != null ? " AND p.plan_id = ?" : "")
                + (q.interval() != null ? " AND p.plan_interval = ?" : "") + ") x ORDER BY at, kind, id";
        JdbcTemplate cursor = new JdbcTemplate(jdbc.getDataSource());
        cursor.setFetchSize(1000);
        cursor.query(sql, (RowCallbackHandler) rs -> sink.accept(new ExportRow(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                rs.getString(5), rs.getString(6), rs.getLong(7), rs.getString(8), rs.getTimestamp(9).toInstant())), a.toArray());
    }
}
