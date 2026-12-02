package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;

import java.time.Instant;

/**
 * What a VERIFIED successful charge does to its subscription (billing.md 7.2, 8, 21 items 37 and 38), as a pure function so that
 * the sweep test can enumerate every payment kind against every subscription state. The invariant it keeps: a recorded SUCCESS of
 * a charge kind ({@code TRIAL_CONVERSION}, {@code RENEWAL}, {@code RETRY}) EITHER advances the subscription (an event) OR is
 * flagged with a reason (money was taken but nothing may change, a refund review is needed): never neither.
 *
 * <p>The period being billed: the first period starts at the trial end; a renewal or retry starts where the current period ends;
 * a subscription that is PAST_DUE without a current period (a failed first charge, E20) is compared with the trial end.
 */
public final class SettlementDecision {

    public static final String ENVIRONMENT_MISMATCH = "ENVIRONMENT_MISMATCH";
    public static final String PERIOD_MISMATCH = "PERIOD_MISMATCH";
    /** The same period was already paid (for example a failed charge confirmed late after its retry paid): a double charge. */
    public static final String DUPLICATE_PERIOD = "DUPLICATE_PERIOD";
    /** A payment of an older period arrived while the subscription is not waiting for one. */
    public static final String STALE_PERIOD = "STALE_PERIOD";
    /** The subscription is in a state that cannot take this payment (ended, wrong lifecycle). */
    public static final String STATE_MISMATCH = "STATE_MISMATCH";

    /** Exactly one of {@code event} and {@code flagReason} is set for a charge kind; both null for a kind that carries no event here. */
    public record Result(BillingEventType event, String flagReason) {
    }

    private SettlementDecision() {
    }

    public static boolean chargeKind(String purpose) {
        return purpose.equals("TRIAL_CONVERSION") || purpose.equals("RENEWAL") || purpose.equals("RETRY");
    }

    /** @param kind the reference kind ({@code tc rn up sb mn}, {@code card}) */
    public static Result decide(SubState s, String purpose, String kind, String paymentEnvironment, Instant periodStart) {
        if (!chargeKind(purpose)) {
            return new Result(null, null); // UPGRADE (BILL-03), MANUAL and CARD_VERIFY are applied by their own tickets
        }
        if (s.environment() != null && !s.environment().equals(paymentEnvironment)) {
            return flag(ENVIRONMENT_MISMATCH);
        }
        if (s.complimentary()) {
            return flag(STATE_MISMATCH); // a complimentary subscription accepts no payment event (billing.md 3.2)
        }
        if (kind.equals("sb")) {
            if (s.lifecycle() == com.example.perfume_budget.platform.billing.state.LifecycleStatus.AWAITING_PAYMENT) {
                return ok(BillingEventType.FIRST_PAYMENT_SUCCEEDED); // PLAN-07a: the store's first payment (7.13)
            }
            if (s.lifecycle().ended() || (s.lifecycle() == com.example.perfume_budget.platform.billing.state.LifecycleStatus.ACTIVE
                    && s.mode() == BillingMode.MANUAL)) {
                return ok(BillingEventType.RESUBSCRIBED);
            }
            return flag(s.lifecycle() == com.example.perfume_budget.platform.billing.state.LifecycleStatus.ACTIVE ? DUPLICATE_PERIOD : STATE_MISMATCH);
        }
        switch (s.lifecycle()) {
            case CANCELED, EXPIRED, AWAITING_PAYMENT: // a store awaiting its first payment is paid only by an sb charge (7.13)
                return flag(STATE_MISMATCH);
            case TRIALING:
                if (!purpose.equals("TRIAL_CONVERSION")) {
                    return flag(STATE_MISMATCH);
                }
                if (s.trialEndsAt() != null && !s.trialEndsAt().equals(periodStart)) {
                    return flag(PERIOD_MISMATCH);
                }
                return ok(BillingEventType.TRIAL_CHARGE_SUCCEEDED);
            case PAST_DUE: {
                Instant billed = s.periodEnd() != null ? s.periodEnd() : s.trialEndsAt();
                if (billed != null && !billed.equals(periodStart)) {
                    return flag(PERIOD_MISMATCH);
                }
                return ok(BillingEventType.PAYMENT_SETTLED);
            }
            case ACTIVE:
            default:
                if (purpose.equals("TRIAL_CONVERSION")) {
                    return flag(periodStart != null && periodStart.equals(s.periodStart()) ? DUPLICATE_PERIOD : STALE_PERIOD);
                }
                if (s.payment() == PaymentStatus.PENDING) {
                    if (s.periodEnd() != null && !s.periodEnd().equals(periodStart)) {
                        return flag(PERIOD_MISMATCH);
                    }
                    return ok(BillingEventType.RENEWAL_SUCCEEDED);
                }
                // nothing is in flight: the period was already paid, or this is an older one
                return flag(periodStart != null && periodStart.equals(s.periodStart()) ? DUPLICATE_PERIOD : STALE_PERIOD);
        }
    }

    /**
     * BILL-03: what a VERIFIED successful UPGRADE charge does (billing.md 7.6): the plan changes ONLY when the subscription is
     * still the live, billed, ACTIVE one the charge was made for (same environment, same current period, plan not already the
     * target); otherwise the money is taken and nothing changes: flagged for refund review, never silent (item 43).
     *
     * @param otherInFlight another payment of the subscription is in flight (its PENDING marker must survive)
     */
    public static Result decideUpgrade(SubState s, String paymentEnvironment, Instant periodStart, PlanSnapshot target, boolean otherInFlight) {
        if (target == null) {
            return flag(STATE_MISMATCH);
        }
        if (s.environment() != null && !s.environment().equals(paymentEnvironment)) {
            return flag(ENVIRONMENT_MISMATCH);
        }
        if (s.complimentary() || s.mode() != BillingMode.PAYSTACK
                || s.lifecycle() != com.example.perfume_budget.platform.billing.state.LifecycleStatus.ACTIVE) {
            return flag(STATE_MISMATCH); // ended, past due, trialing, manual or complimentary: nothing may change
        }
        if (periodStart == null || !periodStart.equals(s.periodStart())) {
            return flag(PERIOD_MISMATCH); // the period moved on (a renewal) since the charge: refund review
        }
        if (s.planId() == target.planId() && s.interval() == target.interval()) {
            return flag(DUPLICATE_PERIOD); // already on the target (a second success of the same upgrade)
        }
        if (s.payment() == PaymentStatus.PENDING && !otherInFlight) {
            return ok(BillingEventType.UPGRADE_APPLIED);
        }
        return ok(BillingEventType.PLAN_CHANGED);
    }

    private static Result ok(BillingEventType t) {
        return new Result(t, null);
    }

    private static Result flag(String reason) {
        return new Result(null, reason);
    }
}
