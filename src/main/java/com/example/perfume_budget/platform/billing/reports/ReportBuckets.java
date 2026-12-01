package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.plan.PlanValidationException;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.List;

/**
 * UTC time-series buckets (billing.md 14.1): {@code day} = 00:00Z, {@code week} = Monday 00:00Z, {@code month} = the 1st 00:00Z. The
 * first bucket is the one containing {@code from}, the last the one containing {@code to - 1 s}; point counts are bounded
 * (day <= 92 days, week <= 104 weeks, month <= 24 months).
 */
public enum ReportBuckets {
    DAY("day", 92), WEEK("week", 104), MONTH("month", 24);

    private final String key;
    private final int maxPoints;

    ReportBuckets(String key, int maxPoints) {
        this.key = key;
        this.maxPoints = maxPoints;
    }

    public String key() {
        return key;
    }

    /** The parsed granularity, or {@code null} when it is not exactly day, week or month. */
    public static ReportBuckets parse(String value) {
        for (ReportBuckets b : values()) {
            if (b.key.equals(value)) {
                return b;
            }
        }
        return null;
    }

    public LocalDateTime start(Instant i) {
        LocalDateTime t = LocalDateTime.ofInstant(i, ZoneOffset.UTC);
        return switch (this) {
            case DAY -> t.toLocalDate().atStartOfDay();
            case WEEK -> t.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).atStartOfDay();
            case MONTH -> t.toLocalDate().withDayOfMonth(1).atStartOfDay();
        };
    }

    public LocalDateTime next(LocalDateTime start) {
        return switch (this) {
            case DAY -> start.plusDays(1);
            case WEEK -> start.plusWeeks(1);
            case MONTH -> start.plusMonths(1);
        };
    }

    /** The bucket starts covering {@code [from, to)}; more than the bound is a 400 on {@code granularity}. */
    public List<LocalDateTime> buckets(Instant from, Instant to) {
        List<LocalDateTime> out = new ArrayList<>();
        LocalDateTime last = start(to.minusSeconds(1));
        LocalDateTime b = start(from);
        while (!b.isAfter(last)) {
            out.add(b);
            if (out.size() > maxPoints) {
                throw new PlanValidationException("granularity", "too many points: " + key + " allows at most " + maxPoints + " buckets, use a coarser granularity or a shorter range");
            }
            b = next(b);
        }
        return out;
    }

    public static Instant instant(LocalDateTime t) {
        return t.toInstant(ZoneOffset.UTC);
    }
}
