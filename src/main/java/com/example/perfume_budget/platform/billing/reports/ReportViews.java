package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.BillingEnvironment;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The response shapes of billing.md 14 / {@code billing.schema.json} ReportsSummary and Timeseries (field order = schema order). */
public final class ReportViews {

    private ReportViews() {
    }

    public record Range(String from, String to) {
    }

    public record Filters(BillingEnvironment environment, Long planId, String interval) {
    }

    public record Revenue(long grossCollectedPesewas, long refundedPesewas, long netRevenuePesewas, Long feesPesewas) {
    }

    public record Cancellations(long scheduled, long effective) {
    }

    public record FailedPayments(long count, long amountPesewas) {
    }

    public record TrialConversion(long trialsEnded, long converted, Integer rateBps) {
    }

    public record Outstanding(long subscriptions, long amountAtRiskPesewas) {
    }

    public record PlanRevenue(String planCode, String planName, long grossPesewas, long refundedPesewas, long netPesewas) {
    }

    public record Summary(Range range, Filters filters, Revenue revenue, long mrrPesewas, long activeSubscriptions, long newSubscriptions,
                          Cancellations cancellations, FailedPayments failedPayments, TrialConversion trialConversion,
                          Outstanding outstanding, List<PlanRevenue> revenueByPlan, Long arpuPesewas, Map<String, String> definitions) {
    }

    public record Point(String bucketStart, Long value) {
    }

    public record Series(String metric, String granularity, String unit, Range range, List<Point> points) {
    }

    /** The exact definitions of billing.md 14.2 as the console's info popover shows them. */
    public static Map<String, String> definitions() {
        Map<String, String> d = new LinkedHashMap<>();
        d.put("revenue", "Gross: sum of SUCCESS payments with paidAt in [from, to), purposes other than CARD_VERIFY, in the filtered environment; refunded: sum of COMPLETED refunds of SUCCESS payments (CARD_VERIFY excluded) with completedAt in the range; net = gross - refunded.");
        d.put("mrr", "As at `to`: sum over subscriptions that are ACTIVE or PAST_DUE, billingMode PAYSTACK, not complimentary, of the locked price per month (ANNUAL: round_half_up(locked / 12)). Trialing, ended and MANUAL subscriptions are excluded.");
        d.put("activeSubscriptions", "As at `to`: the count of the subscriptions counted in MRR.");
        d.put("newSubscriptions", "Subscriptions whose first successful non-verification payment is in the range.");
        d.put("cancellations", "scheduled: cancellation requests recorded in the range; effective: subscriptions that became CANCELED or EXPIRED in the range.");
        d.put("failedPayments", "Payment attempts with status FAILED created in the range (count and amount).");
        d.put("trialConversion", "Of the trials whose trialEndsAt is in the range (zero-length trials of signups without a free trial excluded): converted = those with a successful TRIAL_CONVERSION payment; rateBps = round_half_up(converted x 10000 / trialsEnded), null when no trial ended.");
        d.put("outstanding", "As at `to`: subscriptions with payment status RETRYING or FAILED and the amount of their open charge.");
        d.put("arpu", "round_half_up(mrr / activeSubscriptions), null when there are none.");
        return d;
    }
}
