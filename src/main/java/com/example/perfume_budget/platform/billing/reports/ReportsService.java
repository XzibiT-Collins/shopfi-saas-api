package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.state.SubscriptionHistoryWriter;
import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The billing reports of billing.md 14 (SUPER_ADMIN only, platform-wide). Money is integer pesewas; every division is
 * {@code round_half_up} on integers; time is the request's own range (the clock never enters a report, so a past range gives the
 * same answer later). Figures come from the immutable payment / refund ledger and the subscription history.
 */
@Service
public class ReportsService {

    private final ReportsRepository repo;
    /** BILL-07b AC4: the statement timeout of every report query ({@code shopfi.billing.reports.statement-timeout-ms}, default 15 s). */
    private volatile long statementTimeoutMs;

    public ReportsService(ReportsRepository repo, @Value("${shopfi.billing.reports.statement-timeout-ms:15000}") long statementTimeoutMs) {
        this.repo = repo;
        this.statementTimeoutMs = statementTimeoutMs;
    }

    public long statementTimeoutMs() {
        return statementTimeoutMs;
    }

    /** Tests only (a short timeout to provoke the 503); the configured value otherwise. */
    void statementTimeoutMs(long millis) {
        this.statementTimeoutMs = millis;
    }

    /** {@code 503 REPORT_TIMEOUT} (billing.md 17.3): a report query ran past the statement timeout (PostgreSQL {@code 57014}). */
    public static ApiCodeException timeout() {
        return new ApiCodeException(HttpStatus.SERVICE_UNAVAILABLE, "REPORT_TIMEOUT", "The report took too long. Try a shorter range or try again later.");
    }

    static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.sql.SQLException s && "57014".equals(s.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private <T> T limited(java.util.function.Supplier<T> report) {
        repo.statementTimeout(statementTimeoutMs);
        try {
            return report.get();
        } catch (DataAccessException e) {
            if (isTimeout(e)) {
                throw timeout();
            }
            throw e;
        }
    }

    /** {@code round_half_up(numerator / denominator)} for non-negative numerator and positive denominator, on integers. */
    static long roundHalfUp(long numerator, long denominator) {
        return BigInteger.valueOf(numerator).multiply(BigInteger.TWO).add(BigInteger.valueOf(denominator))
                .divide(BigInteger.valueOf(denominator).multiply(BigInteger.TWO)).longValueExact();
    }

    private static ReportViews.Range range(ReportQuery q) {
        return new ReportViews.Range(q.from().toString(), q.to().toString());
    }

    @Transactional(readOnly = true)
    public ReportViews.Summary summary(ReportQuery q) {
        return limited(() -> summaryIn(q));
    }

    private ReportViews.Summary summaryIn(ReportQuery q) {
        // one range scan per ledger table: the totals are the sums of the per-plan rows (which add up to them by construction)
        List<ReportsRepository.PlanMoney> grossRows = repo.grossByPlan(q);
        List<ReportsRepository.PlanMoney> refundRows = repo.refundedByPlan(q);
        ReportsRepository.Trials trials = repo.trials(q);
        ReportsRepository.AsAt asAt = repo.asAt(q, q.to());
        ReportsRepository.Cancels cancels = repo.cancellations(q);
        ReportsRepository.Failed failed = repo.failed(q);
        long newSubscriptions = repo.newSubscriptions(q);
        long gross = 0;
        Long fees = null;
        for (ReportsRepository.PlanMoney g : grossRows) {
            gross += g.amount();
            if (g.fees() != null) {
                fees = (fees == null ? 0 : fees) + g.fees();
            }
        }
        long refunded = refundRows.stream().mapToLong(ReportsRepository.PlanMoney::amount).sum();
        ReportsRepository.Money money = new ReportsRepository.Money(gross, fees, refunded);
        Integer rate = trials.ended() == 0 ? null : (int) roundHalfUp(trials.converted() * 10000L, trials.ended());
        Long arpu = asAt.active() <= 0 ? null : roundHalfUp(asAt.mrr(), asAt.active());
        return new ReportViews.Summary(range(q), new ReportViews.Filters(q.environment(), q.planId(), q.interval() == null ? null : q.interval().name()),
                new ReportViews.Revenue(money.gross(), money.refunded(), money.gross() - money.refunded(), money.fees()),
                asAt.mrr(), asAt.active(), newSubscriptions, new ReportViews.Cancellations(cancels.scheduled(), cancels.effective()),
                new ReportViews.FailedPayments(failed.count(), failed.amount()), new ReportViews.TrialConversion(trials.ended(), trials.converted(), rate),
                new ReportViews.Outstanding(asAt.riskSubscriptions(), asAt.riskAmount()), byPlan(grossRows, refundRows), arpu, ReportViews.definitions());
    }

    /** Display name of the group of payments without a plan snapshot ({@code planCode} is {@code null}; billing.md 14.5). */
    public static final String UNKNOWN_PLAN_NAME = "Unknown plan";

    /**
     * Revenue by plan CODE: gross and refunds of the same code are ADDED into one row (a code is one row whatever its names were),
     * so the rows add up to the totals. Ordered by the plan's sortOrder, then code; the no-snapshot group ({@code null} code) last.
     */
    private static List<ReportViews.PlanRevenue> byPlan(List<ReportsRepository.PlanMoney> grossRows, List<ReportsRepository.PlanMoney> refundRows) {
        final class Acc {
            String name;
            Integer sort;
            long gross;
            long refunded;
        }
        Map<String, Acc> m = new java.util.HashMap<>(); // HashMap: the null code is a key of its own
        for (ReportsRepository.PlanMoney g : grossRows) {
            Acc a = m.computeIfAbsent(g.code(), k -> new Acc());
            a.gross += g.amount();
            a.name = a.name == null ? g.name() : a.name;
            a.sort = a.sort == null ? g.sortOrder() : a.sort;
        }
        for (ReportsRepository.PlanMoney r : refundRows) {
            Acc a = m.computeIfAbsent(r.code(), k -> new Acc());
            a.refunded += r.amount();
            a.name = a.name == null ? r.name() : a.name;
            a.sort = a.sort == null ? r.sortOrder() : a.sort;
        }
        return m.entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<String, Acc> e) -> e.getKey() == null)
                        .thenComparing(e -> e.getValue().sort, Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Map.Entry::getKey, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(e -> new ReportViews.PlanRevenue(e.getKey(), e.getKey() == null ? UNKNOWN_PLAN_NAME : e.getValue().name, e.getValue().gross,
                        e.getValue().refunded, e.getValue().gross - e.getValue().refunded)).toList();
    }

    public static final List<String> METRICS = List.of("MRR", "REVENUE", "NEW", "CANCELLED", "FAILED", "CONVERSION");

    /** The field errors of {@code metric} and {@code granularity}, reported in ONE map with the range errors (billing.md 14.5). */
    public static Map<String, String> seriesErrors(String metric, String granularity) {
        Map<String, String> errors = new LinkedHashMap<>();
        if (metric == null || !METRICS.contains(metric)) {
            errors.put("metric", "must be one of " + String.join(", ", METRICS));
        }
        if (ReportBuckets.parse(granularity) == null) {
            errors.put("granularity", "must be one of day, week, month");
        }
        return errors;
    }

    @Transactional(readOnly = true)
    public ReportViews.Series timeseries(ReportQuery q, String metric, String granularity) {
        Map<String, String> errors = seriesErrors(metric, granularity);
        ReportBuckets g = ReportBuckets.parse(granularity);
        if (!errors.isEmpty()) {
            throw new PlanValidationException(errors);
        }
        return limited(() -> series(q, metric, g));
    }

    private ReportViews.Series series(ReportQuery q, String metric, ReportBuckets g) {
        List<LocalDateTime> buckets = g.buckets(q.from(), q.to());
        List<ReportViews.Point> points = new ArrayList<>();
        String unit;
        switch (metric) {
            case "MRR" -> {
                unit = "PESEWAS";
                Map<LocalDateTime, long[]> d = repo.mrrDeltasByBucket(q, g);
                long running = 0;
                for (LocalDateTime b : buckets) {
                    running += d.getOrDefault(b, new long[2])[0];
                    points.add(new ReportViews.Point(ReportBuckets.instant(b).toString(), running));
                }
            }
            case "REVENUE" -> {
                unit = "PESEWAS";
                Map<LocalDateTime, long[]> gross = repo.grossByBucket(q, g);
                Map<LocalDateTime, long[]> refunded = repo.refundedByBucket(q, g);
                for (LocalDateTime b : buckets) {
                    points.add(point(b, gross.getOrDefault(b, new long[1])[0] - refunded.getOrDefault(b, new long[1])[0]));
                }
            }
            case "NEW" -> {
                unit = "COUNT";
                counts(points, buckets, repo.newByBucket(q, g));
            }
            case "CANCELLED" -> {
                unit = "COUNT";
                counts(points, buckets, repo.cancelledByBucket(q, g));
            }
            case "FAILED" -> {
                unit = "COUNT";
                counts(points, buckets, repo.failedByBucket(q, g));
            }
            default -> {
                unit = "BPS";
                Map<LocalDateTime, long[]> t = repo.trialsByBucket(q, g);
                for (LocalDateTime b : buckets) {
                    long[] v = t.get(b);
                    points.add(new ReportViews.Point(ReportBuckets.instant(b).toString(), v == null || v[0] == 0 ? null : roundHalfUp(v[1] * 10000L, v[0])));
                }
            }
        }
        return new ReportViews.Series(metric, g.key(), unit, range(q), points);
    }

    private static ReportViews.Point point(LocalDateTime b, long value) {
        return new ReportViews.Point(ReportBuckets.instant(b).toString(), value);
    }

    private static void counts(List<ReportViews.Point> points, List<LocalDateTime> buckets, Map<LocalDateTime, long[]> m) {
        for (LocalDateTime b : buckets) {
            points.add(point(b, m.getOrDefault(b, new long[1])[0]));
        }
    }

    // ----------------------------------------------------------------------------------------------------------------- CSV

    public static final String CSV_HEADER = "kind,id,reference,tenantSlug,planCode,purpose,amountPesewas,currency,occurredAt\r\n";

    /** Streams the export (billing.md 14.4) to {@code out}; the caller has validated the query and set the headers. */
    @Transactional(readOnly = true)
    public void exportCsv(ReportQuery q, OutputStream out) {
        limited(() -> {
            csv(q, out);
            return null;
        });
    }

    private void csv(ReportQuery q, OutputStream out) {
        try {
            out.write(CSV_HEADER.getBytes(StandardCharsets.UTF_8));
            repo.export(q, r -> {
                try {
                    out.write(ReportsCsv.line(r).getBytes(StandardCharsets.UTF_8));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
            out.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The CSV file name of a range (billing.md 14.4 {@code billing-<from>-<to>.csv}); instants are compact UTC so the name has no colon. */
    public static String fileName(ReportQuery q) {
        java.time.format.DateTimeFormatter f = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(java.time.ZoneOffset.UTC);
        return "billing-" + f.format(q.from().truncatedTo(ChronoUnit.SECONDS)) + "-" + f.format(q.to().truncatedTo(ChronoUnit.SECONDS)) + ".csv";
    }

}
