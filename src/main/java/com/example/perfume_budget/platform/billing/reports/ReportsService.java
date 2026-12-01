package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.state.SubscriptionHistoryWriter;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import org.springframework.stereotype.Service;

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
@com.example.perfume_budget.entitlement.NotPlanGated(reason = "platform-scope billing reports: read-only master queries on its own threads, never a tenant schema or a gated service")
public class ReportsService {

    private final ReportsRepository repo;
    /**
     * The independent range scans of one report (the payment ledger, the refund ledger, the trial exits) run side by side so a 24-month
     * range stays inside the AC4 bound. Three platform threads at most (three extra pool connections for the few SUPER_ADMIN callers);
     * fresh threads, so no TenantContext is ever inherited; every query is read-only and schema-qualified.
     */
    private final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(3, new java.util.concurrent.ThreadFactory() {
        private final java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "billing-reports-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        }
    });

    public ReportsService(ReportsRepository repo) {
        this.repo = repo;
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    private <T> java.util.concurrent.Future<T> async(java.util.concurrent.Callable<T> task) {
        return pool.submit(task);
    }

    private static <T> T join(java.util.concurrent.Future<T> f) {
        try {
            return f.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("report interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) {
                throw re;
            }
            throw new IllegalStateException(e.getCause());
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

    public ReportViews.Summary summary(ReportQuery q) {
        // one range scan per ledger table: the totals are the sums of the per-plan rows (which add up to them by construction)
        var grossF = async(() -> repo.grossByPlan(q));
        var refundF = async(() -> repo.refundedByPlan(q));
        var trialsF = async(() -> repo.trials(q));
        ReportsRepository.AsAt asAt = repo.asAt(q, q.to());
        ReportsRepository.Cancels cancels = repo.cancellations(q);
        ReportsRepository.Failed failed = repo.failed(q);
        long newSubscriptions = repo.newSubscriptions(q);
        List<ReportsRepository.PlanMoney> grossRows = join(grossF);
        List<ReportsRepository.PlanMoney> refundRows = join(refundF);
        ReportsRepository.Trials trials = join(trialsF);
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

    private static List<ReportViews.PlanRevenue> byPlan(List<ReportsRepository.PlanMoney> grossRows, List<ReportsRepository.PlanMoney> refundRows) {
        record Acc(String name, Integer sort, long gross, long refunded) {
        }
        Map<String, Acc> m = new LinkedHashMap<>();
        for (ReportsRepository.PlanMoney g : grossRows) {
            m.put(g.code(), new Acc(g.name(), g.sortOrder(), g.amount(), 0));
        }
        for (ReportsRepository.PlanMoney r : refundRows) {
            Acc a = m.get(r.code());
            m.put(r.code(), a == null ? new Acc(r.name(), r.sortOrder(), 0, r.amount()) : new Acc(a.name(), a.sort(), a.gross(), r.amount()));
        }
        return m.entrySet().stream()
                .sorted(Comparator.comparing((Map.Entry<String, Acc> e) -> e.getValue().sort(), Comparator.nullsLast(Comparator.naturalOrder()))
                        .thenComparing(Map.Entry::getKey))
                .map(e -> new ReportViews.PlanRevenue(e.getKey(), e.getValue().name(), e.getValue().gross(), e.getValue().refunded(),
                        e.getValue().gross() - e.getValue().refunded())).toList();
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

    public ReportViews.Series timeseries(ReportQuery q, String metric, String granularity) {
        Map<String, String> errors = seriesErrors(metric, granularity);
        ReportBuckets g = ReportBuckets.parse(granularity);
        if (!errors.isEmpty()) {
            throw new PlanValidationException(errors);
        }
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
                var refundedF = async(() -> repo.refundedByBucket(q, g));
                Map<LocalDateTime, long[]> gross = repo.grossByBucket(q, g);
                Map<LocalDateTime, long[]> refunded = join(refundedF);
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
    public void exportCsv(ReportQuery q, OutputStream out) {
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
