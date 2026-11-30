package com.example.perfume_budget.platform.billing.state;

import java.util.List;

import com.example.perfume_budget.entitlement.AccessState;

import java.time.Instant;

/** The state of one subscription (billing.md 3) as the pure transition function sees it. */
public record SubState(long tenantId, long planId, BillingInterval interval, LifecycleStatus lifecycle, boolean cancelAtPeriodEnd,
                       boolean complimentary, Instant complimentaryUntil, PaymentStatus payment, AccessState access,
                       BillingMode mode, boolean manualRestriction, String pastDueReason, String environment,
                       Instant periodStart, Instant periodEnd, Instant trialEndsAt, Long lockedPricePesewas,
                       Long pendingPlanId, BillingInterval pendingInterval, Instant pendingEffectiveAt, int changeSequence,
                       Instant graceEndsAt, Instant nextBillingAt, String authorizationReference, Instant anchorAt,
                       Instant graceStartedAt, List<Instant> retrySchedule, int version) {

    /** A minimal state for tests and the exhaustive generator. */
    public static SubState of(LifecycleStatus l, PaymentStatus p, AccessState a, BillingMode m, boolean cancel, boolean comp,
                              boolean restriction) {
        return new SubState(1, 1, BillingInterval.MONTHLY, l, cancel, comp, null, p, a, m, restriction, null, null, null, null,
                null, null, null, null, null, 0, null, null, null, null, null, List.of(), 0);
    }

    public SubState with(LifecycleStatus l, PaymentStatus p, AccessState a) {
        return new SubState(tenantId, planId, interval, l, cancelAtPeriodEnd, complimentary, complimentaryUntil, p, a, mode,
                manualRestriction, pastDueReason, environment, periodStart, periodEnd, trialEndsAt, lockedPricePesewas,
                pendingPlanId, pendingInterval, pendingEffectiveAt, changeSequence, graceEndsAt, nextBillingAt,
                authorizationReference, anchorAt, graceStartedAt, retrySchedule, version);
    }

    public SubState withFlags(boolean cancel, boolean comp, boolean restriction, BillingMode m) {
        return new SubState(tenantId, planId, interval, lifecycle, cancel, comp, complimentaryUntil, payment, access, m,
                restriction, pastDueReason, environment, periodStart, periodEnd, trialEndsAt, lockedPricePesewas,
                pendingPlanId, pendingInterval, pendingEffectiveAt, changeSequence, graceEndsAt, nextBillingAt,
                authorizationReference, anchorAt, graceStartedAt, retrySchedule, version);
    }

    public SubState withDates(Instant periodStart, Instant periodEnd, Instant trialEndsAt, Instant graceEndsAt, Instant nextBillingAt) {
        return new SubState(tenantId, planId, interval, lifecycle, cancelAtPeriodEnd, complimentary, complimentaryUntil, payment,
                access, mode, manualRestriction, pastDueReason, environment, periodStart, periodEnd, trialEndsAt,
                lockedPricePesewas, pendingPlanId, pendingInterval, pendingEffectiveAt, changeSequence, graceEndsAt,
                nextBillingAt, authorizationReference, anchorAt, graceStartedAt, retrySchedule, version);
    }

    public SubState withPlan(long planId, BillingInterval interval, Long lockedPrice) {
        return new SubState(tenantId, planId, interval, lifecycle, cancelAtPeriodEnd, complimentary, complimentaryUntil, payment,
                access, mode, manualRestriction, pastDueReason, environment, periodStart, periodEnd, trialEndsAt, lockedPrice,
                pendingPlanId, pendingInterval, pendingEffectiveAt, changeSequence, graceEndsAt, nextBillingAt,
                authorizationReference, anchorAt, graceStartedAt, retrySchedule, version);
    }

    public SubState withReason(String reason) {
        return new SubState(tenantId, planId, interval, lifecycle, cancelAtPeriodEnd, complimentary, complimentaryUntil, payment,
                access, mode, manualRestriction, reason, environment, periodStart, periodEnd, trialEndsAt, lockedPricePesewas,
                pendingPlanId, pendingInterval, pendingEffectiveAt, changeSequence, graceEndsAt, nextBillingAt,
                authorizationReference, anchorAt, graceStartedAt, retrySchedule, version);
    }

    public SubState withComplimentaryUntil(Instant until) {
        return new SubState(tenantId, planId, interval, lifecycle, cancelAtPeriodEnd, complimentary, until, payment, access, mode,
                manualRestriction, pastDueReason, environment, periodStart, periodEnd, trialEndsAt, lockedPricePesewas,
                pendingPlanId, pendingInterval, pendingEffectiveAt, changeSequence, graceEndsAt, nextBillingAt,
                authorizationReference, anchorAt, graceStartedAt, retrySchedule, version);
    }

    public SubState withEnvironment(String env) {
        return new SubState(tenantId, planId, interval, lifecycle, cancelAtPeriodEnd, complimentary, complimentaryUntil, payment,
                access, mode, manualRestriction, pastDueReason, env, periodStart, periodEnd, trialEndsAt, lockedPricePesewas,
                pendingPlanId, pendingInterval, pendingEffectiveAt, changeSequence, graceEndsAt, nextBillingAt,
                authorizationReference, anchorAt, graceStartedAt, retrySchedule, version);
    }

    /** Clears the pending plan change (E11, E13, E16). */
    public SubState withoutPendingChange() {
        return new SubState(tenantId, planId, interval, lifecycle, cancelAtPeriodEnd, complimentary, complimentaryUntil, payment,
                access, mode, manualRestriction, pastDueReason, environment, periodStart, periodEnd, trialEndsAt,
                lockedPricePesewas, null, null, null, changeSequence, graceEndsAt, nextBillingAt, authorizationReference, anchorAt, graceStartedAt, retrySchedule, version);
    }

    public SubState withPending(Long planId, BillingInterval interval, Instant effectiveAt) {
        return new SubState(tenantId, this.planId, this.interval, lifecycle, cancelAtPeriodEnd, complimentary, complimentaryUntil, payment,
                access, mode, manualRestriction, pastDueReason, environment, periodStart, periodEnd, trialEndsAt, lockedPricePesewas,
                planId, interval, effectiveAt, changeSequence, graceEndsAt, nextBillingAt, authorizationReference, anchorAt, graceStartedAt, retrySchedule, version);
    }
    /** E3 of an upgrade charge: the per-subscription change sequence of the next {@code up} reference. */
    public SubState withChangeSequence(int seq) {
        return new SubState(tenantId, planId, interval, lifecycle, cancelAtPeriodEnd, complimentary, complimentaryUntil, payment,
                access, mode, manualRestriction, pastDueReason, environment, periodStart, periodEnd, trialEndsAt, lockedPricePesewas,
                pendingPlanId, pendingInterval, pendingEffectiveAt, seq, graceEndsAt, nextBillingAt, authorizationReference, anchorAt, graceStartedAt, retrySchedule, version);
    }

    /** BILL-04: the grace start, the retry schedule snapshot (attempts 2..n) and the period anchor. */
    public SubState withExtras(Instant anchorAt, Instant graceStartedAt, List<Instant> retrySchedule) {
        return new SubState(tenantId, planId, interval, lifecycle, cancelAtPeriodEnd, complimentary, complimentaryUntil, payment,
                access, mode, manualRestriction, pastDueReason, environment, periodStart, periodEnd, trialEndsAt, lockedPricePesewas,
                pendingPlanId, pendingInterval, pendingEffectiveAt, changeSequence, graceEndsAt, nextBillingAt, authorizationReference,
                anchorAt, graceStartedAt, retrySchedule == null ? List.of() : List.copyOf(retrySchedule), version);
    }

    /** The first scheduled attempt instant still ahead of the attempts already made ({@code lastAttemptNo} = 1 for the first charge). */
    public Instant nextRetryAt(int lastAttemptNo) {
        int idx = lastAttemptNo - 1;
        return idx >= 0 && idx < retrySchedule.size() ? retrySchedule.get(idx) : null;
    }
}
