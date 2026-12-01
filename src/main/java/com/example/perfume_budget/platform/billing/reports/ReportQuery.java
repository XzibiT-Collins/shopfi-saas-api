package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.plan.PlanValidationException;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The validated query of a report (billing.md 14.1): the range {@code [from, to)} in UTC (both required, {@code from < to}, at most
 * 24 months), the environment (the active one when absent), and the optional plan and interval filters. A bad value is a
 * {@code 400} with the field map ({@link PlanValidationException}); nothing is read before validation passes.
 */
public record ReportQuery(Instant from, Instant to, BillingEnvironment environment, Long planId, BillingInterval interval) {

    public static final int MAX_MONTHS = 24;
    /** BILL-07b AC2: the instants a report accepts (a negative or five-digit year is a 400, never a query). */
    public static final Instant EARLIEST = Instant.parse("1970-01-01T00:00:00Z");
    public static final Instant LATEST = Instant.parse("9999-12-31T23:59:59Z");

    /** Raw request parameters in, a valid query (or the full field map) out. {@code activeEnvironment} fills a missing environment. */
    public static ReportQuery parse(String from, String to, String environment, String planId, String interval,
                                    BillingEnvironment activeEnvironment, Map<String, String> extraErrors) {
        Map<String, String> errors = new LinkedHashMap<>(extraErrors);
        Instant f = instant("from", from, errors);
        Instant t = instant("to", to, errors);
        if (f != null && t != null) {
            if (!f.isBefore(t)) {
                errors.put("to", "must be after from");
            } else if (t.isAfter(f.atOffset(ZoneOffset.UTC).plusMonths(MAX_MONTHS).toInstant())) {
                errors.put("to", "range must not exceed 24 months");
            }
        }
        BillingEnvironment env = activeEnvironment;
        if (environment != null && !environment.isEmpty()) {
            if (environment.equals("TEST") || environment.equals("LIVE")) {
                env = BillingEnvironment.valueOf(environment);
            } else {
                errors.put("environment", "must be TEST or LIVE");
            }
        }
        Long plan = null;
        if (planId != null && !planId.isEmpty()) {
            try {
                plan = Long.parseLong(planId);
                if (plan < 1) {
                    errors.put("planId", "must be a positive integer");
                }
            } catch (NumberFormatException e) {
                errors.put("planId", "must be a positive integer");
            }
        }
        BillingInterval iv = null;
        if (interval != null && !interval.isEmpty()) {
            if (interval.equals("MONTHLY") || interval.equals("ANNUAL")) {
                iv = BillingInterval.valueOf(interval);
            } else {
                errors.put("interval", "must be MONTHLY or ANNUAL");
            }
        }
        if (!errors.isEmpty()) {
            throw new PlanValidationException(errors);
        }
        return new ReportQuery(f, t, env, plan, iv);
    }

    private static Instant instant(String field, String value, Map<String, String> errors) {
        if (value == null || value.isEmpty()) {
            errors.put(field, "is required");
            return null;
        }
        try {
            Instant i = OffsetDateTime.parse(value).toInstant();
            if (i.isBefore(EARLIEST) || i.isAfter(LATEST)) {
                errors.put(field, "must be between 1970-01-01T00:00:00Z and 9999-12-31T23:59:59Z");
                return null;
            }
            return i;
        } catch (DateTimeParseException e) {
            errors.put(field, "must be an ISO-8601 instant such as 2026-11-30T00:00:00Z");
            return null;
        }
    }
}
