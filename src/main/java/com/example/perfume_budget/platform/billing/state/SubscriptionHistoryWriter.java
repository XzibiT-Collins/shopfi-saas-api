package com.example.perfume_budget.platform.billing.state;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Objects;

/**
 * Appends the {@code master.billing_subscription_history} row of an accepted transition (billing.md 14: the reports are computed
 * from the ledger and the subscription HISTORY, so a past range gives the same answer later). Called only by
 * {@link SubscriptionStateService}, inside its transaction, so a history row exists if and only if the state change committed.
 * <p>
 * Each row carries the MRR and at-risk contribution of the state after AND before the transition; "as at T" is then
 * {@code sum(after) - sum(before)} over the rows before T (one indexed range sum, see {@code ReportsRepository}).
 */
@Component
public class SubscriptionHistoryWriter {

    private final JdbcTemplate jdbc;

    public SubscriptionHistoryWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** MRR of one subscription in pesewas, or {@code null} when it is not counted (billing.md 14.2 "MRR"). */
    public static Long mrrOf(SubState s) {
        if (s == null || s.mode() != BillingMode.PAYSTACK || s.complimentary()
                || !(s.lifecycle() == LifecycleStatus.ACTIVE || s.lifecycle() == LifecycleStatus.PAST_DUE)) {
            return null;
        }
        return monthly(s.lockedPricePesewas() == null ? 0L : s.lockedPricePesewas(), s.interval());
    }

    /** The locked amount per month: ANNUAL is {@code round_half_up(locked / 12)} on integers (billing.md 14.2). */
    public static long monthly(long locked, BillingInterval interval) {
        return interval == BillingInterval.ANNUAL ? (locked + 6) / 12 : locked;
    }

    /**
     * Amount of the open charge of a subscription whose payment status is RETRYING or FAILED, else {@code null} (14.2 "outstanding").
     * A store AWAITING_PAYMENT owes nothing yet (it never had a paid period; PLAN-07a, 14.5): a declined first payment is not at risk.
     */
    public static Long riskOf(SubState s) {
        if (s == null || s.mode() != BillingMode.PAYSTACK || s.complimentary() || s.lifecycle() == LifecycleStatus.AWAITING_PAYMENT
                || !(s.payment() == PaymentStatus.RETRYING || s.payment() == PaymentStatus.FAILED)) {
            return null;
        }
        return s.lockedPricePesewas() == null ? 0L : s.lockedPricePesewas();
    }

    /** True when nothing a report reads changed (the row would only repeat the previous one). */
    static boolean sameFacts(SubState a, SubState b) {
        return a != null && b != null && a.planId() == b.planId() && a.interval() == b.interval() && a.lifecycle() == b.lifecycle()
                && a.mode() == b.mode() && a.complimentary() == b.complimentary() && a.payment() == b.payment()
                && Objects.equals(a.lockedPricePesewas(), b.lockedPricePesewas()) && Objects.equals(a.environment(), b.environment())
                && Objects.equals(a.trialEndsAt(), b.trialEndsAt());
    }

    public void record(SubState before, SubState after, BillingEventType type, Instant at) {
        if (sameFacts(before, after) && type != BillingEventType.CANCEL_REQUESTED) {
            return;
        }
        boolean zeroLengthTrial = type == BillingEventType.TRIAL_STARTED && before == null && after.trialEndsAt() != null
                && !after.trialEndsAt().isAfter(at);
        // "as at T" telescopes (each row subtracts the state the previous row of the tenant added), so a tenant's rows must be in
        // time order: an event dated before the tenant's last row (a renewal applied at its due instant after a later change, a
        // clock step back) is recorded at that last row's instant. The caller holds the subscription row lock, so this is serial.
        Timestamp last = jdbc.queryForObject("SELECT max(occurred_at) FROM master.billing_subscription_history WHERE tenant_id = ?",
                Timestamp.class, after.tenantId());
        Instant occurredAt = last != null && last.toInstant().isAfter(at) ? last.toInstant() : at;
        jdbc.update("INSERT INTO master.billing_subscription_history (tenant_id, occurred_at, event_type, environment, plan_id, "
                        + "billing_interval, lifecycle_status, billing_mode, complimentary, payment_status, locked_price_pesewas, trial_ends_at, "
                        + "trial_zero_length, mrr_pesewas, risk_pesewas, prev_lifecycle_status, prev_environment, prev_plan_id, prev_interval, "
                        + "prev_trial_ends_at, prev_mrr_pesewas, prev_risk_pesewas) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                after.tenantId(), Timestamp.from(occurredAt), type.name(), after.environment(), after.planId(), after.interval().name(),
                after.lifecycle().name(), after.mode().name(), after.complimentary(), after.payment().name(), after.lockedPricePesewas(),
                ts(after.trialEndsAt()), zeroLengthTrial, mrrOf(after), riskOf(after),
                before == null ? null : before.lifecycle().name(), before == null ? null : before.environment(),
                before == null ? null : before.planId(), before == null ? null : before.interval().name(), before == null ? null : ts(before.trialEndsAt()),
                mrrOf(before), riskOf(before));
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }
}
