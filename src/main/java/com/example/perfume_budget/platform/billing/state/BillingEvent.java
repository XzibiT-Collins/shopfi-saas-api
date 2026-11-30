package com.example.perfume_budget.platform.billing.state;

import java.time.Instant;
import java.util.List;

/**
 * An event submitted to the state service. Only the fields the event type reads are set (the rest stay null / false).
 * {@code now} is the billing clock instant of the caller.
 */
public record BillingEvent(BillingEventType type, Instant now, boolean retryScheduled, boolean graceEnabled, boolean hasCard, boolean viaAdmin, Long planId, BillingInterval interval, Instant periodStart, Instant periodEnd, Instant trialEndsAt, Instant graceEndsAt, Instant nextBillingAt, Long lockedPricePesewas, Instant complimentaryUntil, String environment, Instant effectiveAt, Instant anchorAt, List<Instant> retrySchedule) {
    public static BillingEvent of(BillingEventType type, Instant now) {
        return new BillingEvent(type, now, false, true, false, false, null, null, null, null, null, null, null, null, null, null, null, null, List.of());
    }

    public BillingEvent withRetryScheduled(boolean v) {
        return new BillingEvent(type, now, v, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withGraceEnabled(boolean v) {
        return new BillingEvent(type, now, retryScheduled, v, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withHasCard(boolean v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, v, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withViaAdmin(boolean v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, v, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withPeriod(Instant start, Instant end) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, start, end, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withPlan(Long planId, BillingInterval interval) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withTrialEndsAt(Instant v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, v, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withGraceEndsAt(Instant v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, v, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withNextBillingAt(Instant v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, v, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withLockedPrice(Long v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, v, complimentaryUntil, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withComplimentaryUntil(Instant v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, v, environment, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withEnvironment(String v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, v, effectiveAt, anchorAt, retrySchedule);
    }

    public BillingEvent withEffectiveAt(Instant v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, v, anchorAt, retrySchedule);
    }

    public BillingEvent withAnchorAt(Instant v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, v, retrySchedule);
    }

    /** The retry schedule snapshot (attempt instants 2..n) an E5 stores with the grace start (billing.md 8.2). */
    public BillingEvent withRetrySchedule(List<Instant> v) {
        return new BillingEvent(type, now, retryScheduled, graceEnabled, hasCard, viaAdmin, planId, interval, periodStart, periodEnd, trialEndsAt, graceEndsAt, nextBillingAt, lockedPricePesewas, complimentaryUntil, environment, effectiveAt, anchorAt, v == null ? List.of() : List.copyOf(v));
    }
}
