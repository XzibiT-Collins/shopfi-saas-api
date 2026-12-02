package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionHistoryWriter;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReportsPureTest {

    @Test
    void roundHalfUp_isHalfUpOnIntegers() {
        assertThat(ReportsService.roundHalfUp(1, 2)).isEqualTo(1);
        assertThat(ReportsService.roundHalfUp(5, 10)).isEqualTo(1);
        assertThat(ReportsService.roundHalfUp(4, 10)).isZero();
        assertThat(ReportsService.roundHalfUp(201520, 5)).isEqualTo(40304);
        assertThat(ReportsService.roundHalfUp(1 * 10000, 3)).isEqualTo(3333);
        assertThat(ReportsService.roundHalfUp(2 * 10000, 3)).isEqualTo(6667);
        assertThat(SubscriptionHistoryWriter.monthly(383040, BillingInterval.ANNUAL)).isEqualTo(31920);
        assertThat(SubscriptionHistoryWriter.monthly(18, BillingInterval.ANNUAL)).isEqualTo(2); // 1.5 rounds up
        assertThat(SubscriptionHistoryWriter.monthly(17, BillingInterval.ANNUAL)).isEqualTo(1); // 1.42
        assertThat(SubscriptionHistoryWriter.monthly(5, BillingInterval.ANNUAL)).isZero();
        assertThat(SubscriptionHistoryWriter.monthly(6, BillingInterval.ANNUAL)).isEqualTo(1);
    }

    private static SubState s(LifecycleStatus l, PaymentStatus p, BillingMode m, boolean comp) {
        return new SubState(1, 1, BillingInterval.MONTHLY, l, false, comp, null, p, com.example.perfume_budget.entitlement.AccessState.FULL, m, false, null, "LIVE",
                null, null, null, 1000L, null, null, null, 0, null, null, null, null, null, java.util.List.of(), 0);
    }

    @Test
    void mrrCountsOnlyActiveOrPastDuePaystackNonComplimentary() {
        assertThat(SubscriptionHistoryWriter.mrrOf(s(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false))).isEqualTo(1000L);
        assertThat(SubscriptionHistoryWriter.mrrOf(s(LifecycleStatus.PAST_DUE, PaymentStatus.RETRYING, BillingMode.PAYSTACK, false))).isEqualTo(1000L);
        assertThat(SubscriptionHistoryWriter.mrrOf(s(LifecycleStatus.TRIALING, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false))).isNull();
        assertThat(SubscriptionHistoryWriter.mrrOf(s(LifecycleStatus.CANCELED, PaymentStatus.NONE, BillingMode.PAYSTACK, false))).isNull();
        assertThat(SubscriptionHistoryWriter.mrrOf(s(LifecycleStatus.EXPIRED, PaymentStatus.NONE, BillingMode.PAYSTACK, false))).isNull();
        assertThat(SubscriptionHistoryWriter.mrrOf(s(LifecycleStatus.ACTIVE, PaymentStatus.NONE, BillingMode.PAYSTACK, true))).isNull();
        assertThat(SubscriptionHistoryWriter.mrrOf(s(LifecycleStatus.ACTIVE, PaymentStatus.NONE, BillingMode.MANUAL, false))).isNull();
        assertThat(SubscriptionHistoryWriter.mrrOf(null)).isNull();
        assertThat(SubscriptionHistoryWriter.riskOf(s(LifecycleStatus.PAST_DUE, PaymentStatus.RETRYING, BillingMode.PAYSTACK, false))).isEqualTo(1000L);
        assertThat(SubscriptionHistoryWriter.riskOf(s(LifecycleStatus.PAST_DUE, PaymentStatus.FAILED, BillingMode.PAYSTACK, false))).isEqualTo(1000L);
        assertThat(SubscriptionHistoryWriter.riskOf(s(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, BillingMode.PAYSTACK, false))).isNull();
        assertThat(SubscriptionHistoryWriter.riskOf(s(LifecycleStatus.PAST_DUE, PaymentStatus.RETRYING, BillingMode.MANUAL, false))).isNull();
    }

    /** PLAN-07a (14.2): a store awaiting its first payment is neither revenue nor at risk, even after a declined first payment. */
    @Test
    void aStoreAwaitingItsFirstPayment_isNotInMrr_norAtRisk() {
        assertThat(SubscriptionHistoryWriter.mrrOf(s(LifecycleStatus.AWAITING_PAYMENT, PaymentStatus.NONE, BillingMode.PAYSTACK, false))).isNull();
        assertThat(SubscriptionHistoryWriter.mrrOf(s(LifecycleStatus.AWAITING_PAYMENT, PaymentStatus.FAILED, BillingMode.PAYSTACK, false))).isNull();
        assertThat(SubscriptionHistoryWriter.riskOf(s(LifecycleStatus.AWAITING_PAYMENT, PaymentStatus.FAILED, BillingMode.PAYSTACK, false))).isNull();
        assertThat(SubscriptionHistoryWriter.riskOf(s(LifecycleStatus.AWAITING_PAYMENT, PaymentStatus.PENDING, BillingMode.PAYSTACK, false))).isNull();
    }

    @Test
    void buckets_utcBoundaries() {
        Instant from = Instant.parse("2026-12-02T13:00:00Z"), to = Instant.parse("2026-12-14T00:00:00Z");
        assertThat(ReportBuckets.WEEK.buckets(from, to)).extracting(Object::toString).containsExactly("2026-11-30T00:00", "2026-12-07T00:00");
        assertThat(ReportBuckets.MONTH.buckets(from, to)).extracting(Object::toString).containsExactly("2026-12-01T00:00");
        assertThat(ReportBuckets.DAY.buckets(from, to)).hasSize(12); // 12-02 .. 12-13
        assertThat(ReportBuckets.DAY.buckets(from, Instant.parse("2026-12-14T00:00:01Z"))).hasSize(13);
        assertThat(ReportBuckets.parse("Day")).isNull();
    }

    @Test
    void query_defaultsAndErrors() {
        ReportQuery q = ReportQuery.parse("2026-12-01T00:00:00Z", "2027-12-01T00:00:00Z", null, null, null,
                com.example.perfume_budget.platform.billing.BillingEnvironment.TEST, java.util.Map.of());
        assertThat(q.environment().name()).isEqualTo("TEST");
        assertThatThrownBy(() -> ReportQuery.parse("2026-12-01T00:00:00Z", "2028-12-01T00:00:01Z", null, null, null,
                com.example.perfume_budget.platform.billing.BillingEnvironment.TEST, java.util.Map.of())).isInstanceOf(PlanValidationException.class);
        assertThat(ReportQuery.parse("2026-12-01T02:00:00+02:00", "2026-12-02T00:00:00Z", null, null, null,
                com.example.perfume_budget.platform.billing.BillingEnvironment.TEST, java.util.Map.of()).from()).isEqualTo(Instant.parse("2026-12-01T00:00:00Z"));
    }

    @Test
    void csvTextNeutralisation() {
        assertThat(ReportsCsv.text("=1")).isEqualTo("'=1");
        assertThat(ReportsCsv.text("+1")).isEqualTo("'+1");
        assertThat(ReportsCsv.text("-1")).isEqualTo("'-1");
        assertThat(ReportsCsv.text("@a")).isEqualTo("'@a");
        assertThat(ReportsCsv.text("\tx")).isEqualTo("\"'\tx\"".replace("\"", ""));
        assertThat(ReportsCsv.text("\rx")).isEqualTo("\"'\rx\"");
        assertThat(ReportsCsv.text("a=b")).isEqualTo("a=b");
        assertThat(ReportsCsv.text(null)).isEmpty();
        assertThat(ReportsCsv.text("a,b")).isEqualTo("\"a,b\"");
        assertThat(ReportsCsv.text("a\"b")).isEqualTo("\"a\"\"b\"");
        assertThat(ReportsCsv.text("a\nb")).isEqualTo("\"a\nb\"");
    }

    /** BILL-07b AC2: the accepted instants are 1970-01-01T00:00:00Z .. 9999-12-31T23:59:59Z; a five-digit or negative year is a field error. */
    @Test
    void instantsOutside1970To9999_areFieldErrors() {
        assertThat(errors("9999-12-31T00:00:00Z", "+10000-01-01T00:00:00Z")).containsOnlyKeys("to");
        assertThat(errors("+10000-01-01T00:00:00Z", "+10000-01-02T00:00:00Z")).containsKeys("from", "to");
        assertThat(errors("-0001-01-01T00:00:00Z", "1970-01-01T00:00:00Z")).containsOnlyKeys("from");
        assertThat(errors("1969-12-31T23:59:59Z", "1970-01-01T00:00:00Z")).containsOnlyKeys("from");
        ReportQuery ok = ReportQuery.parse("1970-01-01T00:00:00Z", "1970-01-02T00:00:00Z", "LIVE", null, null, null, java.util.Map.of());
        assertThat(ok.from()).isEqualTo(ReportQuery.EARLIEST);
        assertThat(ReportQuery.parse("9999-12-30T00:00:00Z", "9999-12-31T23:59:59Z", "LIVE", null, null, null, java.util.Map.of()).to()).isEqualTo(ReportQuery.LATEST);
    }

    private static java.util.Map<String, String> errors(String from, String to) {
        try {
            ReportQuery.parse(from, to, "LIVE", null, null, null, java.util.Map.of());
            return java.util.Map.of();
        } catch (PlanValidationException e) {
            return e.fields();
        }
    }
}
