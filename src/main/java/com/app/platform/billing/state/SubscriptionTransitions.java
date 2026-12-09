package com.app.platform.billing.state;

import com.app.entitlement.AccessState;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The legal transition table of billing.md 3.2 (E1..E20) as a PURE function: no I/O, no clock (the event carries
 * {@code now}). An event whose source state is not listed throws {@link IllegalBillingTransitionException}.
 *
 * <p>A complimentary subscription accepts only E16 (re-grant), E17 (end) and E19 (card attached, payment stays NONE): every
 * other event would break invariant 2 (billing.md 3.2 "Complimentary subscriptions").
 */
public final class SubscriptionTransitions {

    private static final Set<LifecycleStatus> LIVE = EnumSet.of(LifecycleStatus.TRIALING, LifecycleStatus.ACTIVE, LifecycleStatus.PAST_DUE);

    private SubscriptionTransitions() {
    }

    /**
     * {@code from} is null for "none" (E1 only). After the table row is applied, the BILL-04 extras follow one rule each: the grace
     * start and the retry schedule snapshot exist exactly while the subscription is PAST_DUE (set by the event that enters it, cleared
     * by every event that leaves it or ends the retries), and the period anchor is set by the events that start a billed term.
     */
    public static SubState apply(SubState from, BillingEvent e) {
        SubState r = applyRaw(from, e);
        Instant anchor = r.anchorAt();
        BillingEventType t = e.type();
        if (t == BillingEventType.TRIAL_CHARGE_SUCCEEDED || t == BillingEventType.RESUBSCRIBED || t == BillingEventType.FIRST_PAYMENT_SUCCEEDED
                || (t == BillingEventType.COMPLIMENTARY_ENDED && e.hasCard())) {
            anchor = e.anchorAt() != null ? e.anchorAt() : (e.periodStart() != null ? e.periodStart() : anchor);
        } else if (e.anchorAt() != null) {
            anchor = e.anchorAt();
        }
        if (anchor == null && e.periodStart() != null && r.lifecycle() == LifecycleStatus.ACTIVE) {
            anchor = e.periodStart(); // a subscription from before the anchor existed: the paid period it is billed from
        }
        Instant started = r.graceStartedAt();
        List<Instant> schedule = r.retrySchedule();
        if (r.lifecycle() != LifecycleStatus.PAST_DUE) {
            started = null;
            schedule = List.of();
        } else if (from.lifecycle() != LifecycleStatus.PAST_DUE) {
            started = e.now();
            schedule = e.retrySchedule();
        } else if (t == BillingEventType.GRACE_EXPIRED) {
            schedule = List.of();
        }
        r = r.withExtras(anchor, started, schedule);
        return followsCatalog(r) && r.lockedPricePesewas() != null ? r.withPlan(r.planId(), r.interval(), null) : r;
    }

    /**
     * PLAN-08f review Q-4 (owner rule: a price change takes effect only from the next renewal after a notice; billing.md 6.1, 7.13.7):
     * a MANUAL, non-complimentary row that is TRIALING or ended gets no price notice (6.4 notifies PAYSTACK rows only), so it carries NO
     * frozen price: it follows the catalog until its first paid period. Every transition that leaves such a row there clears its locked
     * price (a bridge trial revival of a cancelled store, a cancel, a term end, a console plan change of a trial). Only an ACTIVE MANUAL
     * row (and one AWAITING_PAYMENT, or the NO_CARD grace after a complimentary term, 7.9) has its own locked price.
     */
    public static boolean followsCatalog(SubState s) {
        return s.mode() == BillingMode.MANUAL && !s.complimentary()
                && (s.lifecycle() == LifecycleStatus.TRIALING || s.lifecycle().ended());
    }

    private static SubState applyRaw(SubState from, BillingEvent e) {
        BillingEventType t = e.type();
        if (from == null) {
            if (t != BillingEventType.TRIAL_STARTED && t != BillingEventType.AWAITING_PAYMENT_STARTED) {
                throw new IllegalBillingTransitionException(t, null);
            }
            throw new IllegalStateException(t + " needs the new row: use trialStarted(...) / awaitingPaymentStarted(...)");
        }
        if (from.complimentary() && t != BillingEventType.COMPLIMENTARY_GRANTED && t != BillingEventType.COMPLIMENTARY_ENDED
                && t != BillingEventType.CARD_ATTACHED) {
            throw illegal(t, from);
        }
        LifecycleStatus l = from.lifecycle();
        AccessState fullOrRestricted = from.manualRestriction() ? AccessState.READ_ONLY : AccessState.FULL;
        switch (t) {
            case TRIAL_STARTED:
                throw illegal(t, from);
            case TRIAL_CHARGE_SUCCEEDED: // E2
                require(l == LifecycleStatus.TRIALING, t, from);
                return adopt(from.with(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, fullOrRestricted).withReason(null), e, from.graceEndsAt());
            case CHARGE_STARTED: // E3
                require(LIVE.contains(l), t, from);
                return from.with(l, PaymentStatus.PENDING, from.access());
            case RENEWAL_SUCCEEDED: // E4
                require(l == LifecycleStatus.ACTIVE, t, from);
                return adopt(from.with(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, fullOrRestricted), e, from.graceEndsAt());
            case CHARGE_FAILED: { // E5
                require(l == LifecycleStatus.TRIALING || l == LifecycleStatus.ACTIVE, t, from);
                AccessState a = from.manualRestriction() ? AccessState.READ_ONLY : (e.graceEnabled() ? AccessState.GRACE : AccessState.READ_ONLY);
                return from.with(LifecycleStatus.PAST_DUE, e.retryScheduled() ? PaymentStatus.RETRYING : PaymentStatus.FAILED, a)
                        .withReason("CHARGE_FAILED").withDates(from.periodStart(), from.periodEnd(), from.trialEndsAt(),
                                e.graceEndsAt() != null ? e.graceEndsAt() : from.graceEndsAt(), e.nextBillingAt() != null ? e.nextBillingAt() : from.nextBillingAt());
            }
            case RETRY_FAILED: // E6 (BILL-04: also the failed attempt a member started after the grace ended; the access stays as it is)
                require(l == LifecycleStatus.PAST_DUE, t, from);
                return from.with(LifecycleStatus.PAST_DUE, e.retryScheduled() && from.access() == AccessState.GRACE ? PaymentStatus.RETRYING
                                : PaymentStatus.FAILED, from.access())
                        .withDates(from.periodStart(), from.periodEnd(), from.trialEndsAt(), from.graceEndsAt(),
                                e.nextBillingAt() != null ? e.nextBillingAt() : from.nextBillingAt());
            case GRACE_EXPIRED: // E7
                require(l == LifecycleStatus.PAST_DUE && from.access() == AccessState.GRACE, t, from);
                if (from.cancelAtPeriodEnd()) {
                    return ended(from, LifecycleStatus.CANCELED);
                }
                return from.with(LifecycleStatus.PAST_DUE, PaymentStatus.FAILED, AccessState.READ_ONLY);
            case PAYMENT_SETTLED: // E8
                require(l == LifecycleStatus.PAST_DUE, t, from);
            {
                SubState settled = adopt(from.with(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, fullOrRestricted).withReason(null), e, null);
                if (from.mode() == BillingMode.MANUAL && e.environment() != null) { // a NO_CARD grace paid by a card added during it (8.7)
                    settled = settled.withFlags(settled.cancelAtPeriodEnd(), settled.complimentary(), settled.manualRestriction(), BillingMode.PAYSTACK)
                            .withEnvironment(e.environment());
                    if (e.lockedPricePesewas() != null) {
                        settled = settled.withPlan(settled.planId(), settled.interval(), e.lockedPricePesewas());
                    }
                }
                return settled;
            }
            case CANCEL_REQUESTED: // E9
                require(LIVE.contains(l), t, from);
                return from.withFlags(true, from.complimentary(), from.manualRestriction(), from.mode()).withoutPendingChange(); // 7.4: clears a pending change
            case CANCEL_REVERSED: // E10
                require(LIVE.contains(l) && from.cancelAtPeriodEnd(), t, from);
                return from.withFlags(false, from.complimentary(), from.manualRestriction(), from.mode());
            case CANCEL_EFFECTIVE: // E11 (PLAN-07a: also the admin CANCEL_NOW of a store that never paid; no job selects AWAITING_PAYMENT)
                require(LIVE.contains(l) || l == LifecycleStatus.AWAITING_PAYMENT, t, from);
                return ended(from, LifecycleStatus.CANCELED);
            case TERM_ENDED: // E12
                require(l == LifecycleStatus.ACTIVE && from.mode() == BillingMode.MANUAL, t, from);
                return ended(from, LifecycleStatus.EXPIRED);
            case RESUBSCRIBED: // E13
                require(l.ended() || (l == LifecycleStatus.ACTIVE && from.mode() == BillingMode.MANUAL), t, from);
            {
                // BILL-11: resubscribing never lifts an admin restriction; the store opens READ_ONLY until RESTORE (as E24)
                SubState r = from.with(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT,
                                from.manualRestriction() ? AccessState.READ_ONLY : AccessState.FULL)
                        .withFlags(false, false, from.manualRestriction(), BillingMode.PAYSTACK).withoutPendingChange().withReason(null)
                        .withComplimentaryUntil(null)
                        .withDates(e.periodStart(), e.periodEnd(), from.trialEndsAt(), null, e.nextBillingAt());
                if (e.planId() != null) { // the plan, interval and price the new-subscription charge snapshotted (7.5)
                    r = r.withPlan(e.planId(), e.interval() != null ? e.interval() : from.interval(),
                            e.lockedPricePesewas() != null ? e.lockedPricePesewas() : from.lockedPricePesewas());
                }
                return e.environment() != null ? r.withEnvironment(e.environment()) : r;
            }
            case PLAN_CHANGED: // E14
                require(l == LifecycleStatus.TRIALING || l == LifecycleStatus.ACTIVE || (l == LifecycleStatus.PAST_DUE && e.viaAdmin()), t, from);
                return e.planId() == null ? from : from.withPlan(e.planId(), e.interval() == null ? from.interval() : e.interval(),
                        e.lockedPricePesewas() != null ? e.lockedPricePesewas() : from.lockedPricePesewas()).withoutPendingChange();
            case ACCESS_RESTRICTED_MANUAL: // E15
                require(LIVE.contains(l), t, from);
                return from.with(l, from.payment(), AccessState.READ_ONLY).withFlags(from.cancelAtPeriodEnd(), false, true, from.mode());
            case ACCESS_RESTORED_MANUAL: { // E15
                require(LIVE.contains(l), t, from);
                return from.with(l, from.payment(), recompute(from, e.now())).withFlags(from.cancelAtPeriodEnd(), false, false, from.mode());
            }
            case COMPLIMENTARY_GRANTED: { // E16
                SubState granted = from.with(LifecycleStatus.ACTIVE, PaymentStatus.NONE, AccessState.FULL)
                        .withFlags(false, true, false, from.mode()).withoutPendingChange().withReason(null)
                        .withComplimentaryUntil(e.complimentaryUntil())
                        .withDates(from.periodStart(), from.periodEnd(), from.trialEndsAt(), null, null);
                if (e.planId() != null) { // BILL-06 (7.9): the granted plan; its price lock is the catalog price at the grant
                    granted = granted.withPlan(e.planId(), e.interval() != null ? e.interval() : from.interval(),
                            e.lockedPricePesewas() != null ? e.lockedPricePesewas() : from.lockedPricePesewas());
                }
                return granted;
            }
            case COMPLIMENTARY_ENDED: { // E17
                require(l == LifecycleStatus.ACTIVE && from.complimentary(), t, from);
                if (e.hasCard()) {
                    SubState resumed = from.with(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, AccessState.FULL)
                            .withFlags(false, false, false, from.mode()).withComplimentaryUntil(null)
                            .withDates(e.periodStart() != null ? e.periodStart() : e.now(), e.periodEnd(), from.trialEndsAt(), null,
                                    e.nextBillingAt() != null ? e.nextBillingAt() : e.now());
                    return e.environment() != null ? resumed.withEnvironment(e.environment()) : resumed;
                }
                // BILL-06 (8.7): no card. The billed point is the end instant (period start = period end = it), so a card added during the
                // grace is charged ONE renewal for the term that starts there; nothing else about the old period survives
                return from.with(LifecycleStatus.PAST_DUE, PaymentStatus.FAILED, AccessState.GRACE)
                        .withFlags(false, false, false, from.mode()).withComplimentaryUntil(null).withReason("NO_CARD")
                        .withDates(e.now(), e.now(), from.trialEndsAt(), e.graceEndsAt(), null);
            }
            case TRIAL_EXTENDED: // E18
                require(l == LifecycleStatus.TRIALING, t, from);
                // the first charge moves with the trial end (a PAYSTACK trial's next_billing_at IS its trial end, 11.1)
                return from.withDates(from.periodStart(), from.periodEnd(), e.trialEndsAt() != null ? e.trialEndsAt() : from.trialEndsAt(),
                        from.graceEndsAt(), from.mode() == BillingMode.PAYSTACK && e.trialEndsAt() != null ? e.trialEndsAt() : from.nextBillingAt());
            case CARD_ATTACHED: { // E19
                if (l == LifecycleStatus.AWAITING_PAYMENT) {
                    // PLAN-08g (billing.md 7.13.3): the member's first payment of a MANUAL store awaiting it: PAYSTACK in the active
                    // environment, still AWAITING_PAYMENT / NONE / LOCKED, plan, interval and locked price kept (E22 follows at once)
                    require(from.mode() == BillingMode.MANUAL && from.payment() == PaymentStatus.NONE && e.environment() != null
                            && from.lockedPricePesewas() != null && from.lockedPricePesewas() > 0, t, from);
                    return from.withFlags(from.cancelAtPeriodEnd(), from.complimentary(), from.manualRestriction(), BillingMode.PAYSTACK)
                            .withEnvironment(e.environment());
                }
                require((l == LifecycleStatus.TRIALING || l == LifecycleStatus.ACTIVE) && from.mode() == BillingMode.MANUAL, t, from);
                PaymentStatus p = from.payment() == PaymentStatus.NONE && !from.complimentary() ? PaymentStatus.CURRENT : from.payment();
                SubState r = from.with(l, p, from.access()).withFlags(from.cancelAtPeriodEnd(), from.complimentary(), from.manualRestriction(), BillingMode.PAYSTACK);
                if (e.environment() != null && l == LifecycleStatus.TRIALING) {
                    // BILL-03 (7.12): the conversion of a MANUAL trial carries what the trial-end job needs to charge it at its end
                    r = r.withEnvironment(e.environment());
                    if (e.lockedPricePesewas() != null) {
                        r = r.withPlan(r.planId(), r.interval(), e.lockedPricePesewas());
                    }
                    if (e.nextBillingAt() != null) {
                        r = r.withDates(r.periodStart(), r.periodEnd(), r.trialEndsAt(), r.graceEndsAt(), e.nextBillingAt());
                    }
                }
                return r;
            }
            case TRIAL_NO_CARD_REACHED: // E20
                require(l == LifecycleStatus.TRIALING && from.mode() == BillingMode.MANUAL, t, from);
                return from.with(LifecycleStatus.PAST_DUE, PaymentStatus.FAILED, AccessState.GRACE).withReason("NO_CARD")
                        .withDates(from.periodStart(), from.periodEnd(), from.trialEndsAt(), e.graceEndsAt(), null);
            case UPGRADE_CHARGE_STARTED: // E3 of an upgrade: only a settled, billed (PAYSTACK) ACTIVE subscription
                require(l == LifecycleStatus.ACTIVE && from.mode() == BillingMode.PAYSTACK && from.payment() == PaymentStatus.CURRENT, t, from);
                return from.with(l, PaymentStatus.PENDING, from.access()).withChangeSequence(from.changeSequence() + 1);
            case CHARGE_RELEASED: // the plan-change charge failed: back to CURRENT, nothing else moves (8.8)
                require(l == LifecycleStatus.ACTIVE && from.payment() == PaymentStatus.PENDING, t, from);
                return from.with(l, PaymentStatus.CURRENT, from.access());
            case UPGRADE_APPLIED: // E14 of a verified upgrade
                require(l == LifecycleStatus.ACTIVE && from.payment() == PaymentStatus.PENDING && e.planId() != null
                        && e.interval() != null && e.lockedPricePesewas() != null, t, from);
                return from.with(l, PaymentStatus.CURRENT, from.access()).withPlan(e.planId(), e.interval(), e.lockedPricePesewas())
                        .withoutPendingChange();
            case PENDING_CHANGE_SET:
                require(l == LifecycleStatus.ACTIVE && e.planId() != null && e.interval() != null && e.effectiveAt() != null, t, from);
                return from.withPending(e.planId(), e.interval(), e.effectiveAt());
            case PENDING_CHANGE_CLEARED:
                require(LIVE.contains(l) && from.pendingPlanId() != null, t, from);
                return from.withoutPendingChange();
            case ADMIN_ACTIVATED: // BILL-06 (7.11 ACTIVATE): any live or ended state; never complimentary (guard above)
                // MANUAL and open-ended, or a fixed term whose end is next_billing_at (E12 job); the paid period of the old life is gone
                return from.with(LifecycleStatus.ACTIVE, PaymentStatus.NONE, AccessState.FULL)
                        .withFlags(false, false, false, BillingMode.MANUAL).withoutPendingChange().withReason(null)
                        .withComplimentaryUntil(null)
                        .withDates(from.periodStart(), null, from.trialEndsAt(), null, e.nextBillingAt());
            case AWAITING_PAYMENT_STARTED: // E21: only as the first state of a new row (awaitingPaymentStarted)
                throw illegal(t, from);
            case PAID_PLAN_ASSIGNED: { // PLAN-08f (7.13.7): a free store moved onto a paid plan is locked until its first payment
                require(l == LifecycleStatus.ACTIVE && from.mode() == BillingMode.MANUAL && e.planId() != null
                        && e.lockedPricePesewas() != null && e.lockedPricePesewas() > 0, t, from);
                // review S-M1: an admin restriction survives the lock (and the first payment, E24) until an admin lifts it
                SubState r = from.with(LifecycleStatus.AWAITING_PAYMENT, PaymentStatus.NONE, AccessState.LOCKED)
                        .withFlags(false, false, from.manualRestriction(), e.environment() != null ? BillingMode.PAYSTACK : BillingMode.MANUAL)
                        .withoutPendingChange().withReason(null).withComplimentaryUntil(null)
                        .withDates(null, null, null, null, null)
                        .withPlan(e.planId(), BillingInterval.MONTHLY, e.lockedPricePesewas());
                return r.withEnvironment(e.environment());
            }
            case FIRST_PAYMENT_STARTED: // E22: the member's first-payment charge is about to be sent (never by a job)
                require(l == LifecycleStatus.AWAITING_PAYMENT && from.payment() != PaymentStatus.PENDING && from.mode() == BillingMode.PAYSTACK, t, from);
                return from.with(l, PaymentStatus.PENDING, AccessState.LOCKED);
            case FIRST_PAYMENT_FAILED: // E23: declined (or released by ops): still LOCKED, no grace, no retry schedule
                require(l == LifecycleStatus.AWAITING_PAYMENT && from.payment() == PaymentStatus.PENDING, t, from);
                return from.with(l, PaymentStatus.FAILED, AccessState.LOCKED);
            case FIRST_PAYMENT_SUCCEEDED: { // E24: a VERIFIED first payment (also a late success after E23): the store opens
                require(l == LifecycleStatus.AWAITING_PAYMENT, t, from);
                // PLAN-08f review S-M1: a store restricted by an admin (kept by PAID_PLAN_ASSIGNED) opens READ_ONLY until RESTORE
                SubState r = from.with(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT,
                                from.manualRestriction() ? AccessState.READ_ONLY : AccessState.FULL)
                        .withFlags(false, false, from.manualRestriction(), BillingMode.PAYSTACK).withoutPendingChange().withReason(null)
                        .withComplimentaryUntil(null)
                        .withDates(e.periodStart(), e.periodEnd(), from.trialEndsAt(), null, e.nextBillingAt());
                if (e.planId() != null) { // the plan, interval and price the charge snapshotted (never the live catalog)
                    r = r.withPlan(e.planId(), e.interval() != null ? e.interval() : from.interval(),
                            e.lockedPricePesewas() != null ? e.lockedPricePesewas() : from.lockedPricePesewas());
                }
                return e.environment() != null ? r.withEnvironment(e.environment()) : r;
            }
            case BRIDGE_ACTIVATED:
                requireBridge(from, t);
                return from.with(LifecycleStatus.ACTIVE, PaymentStatus.NONE, AccessState.FULL)
                        .withFlags(false, false, false, BillingMode.MANUAL).withoutPendingChange().withReason(null)
                        .withDates(from.periodStart(), from.periodEnd(), from.trialEndsAt(), null, null);
            case BRIDGE_CANCELED:
                requireBridge(from, t);
                return ended(from, LifecycleStatus.CANCELED).withFlags(false, false, false, BillingMode.MANUAL);
            case BRIDGE_TRIAL_SET:
                requireBridge(from, t);
                require(l == LifecycleStatus.TRIALING || l == LifecycleStatus.CANCELED, t, from);
                return from.with(LifecycleStatus.TRIALING, PaymentStatus.NONE, AccessState.FULL)
                        .withFlags(false, false, false, BillingMode.MANUAL).withoutPendingChange().withReason(null)
                        .withDates(from.periodStart(), from.periodEnd(), e.trialEndsAt() != null ? e.trialEndsAt() : from.trialEndsAt(), null, null);
            default:
                throw illegal(t, from);
        }
    }

    /** E1: the first state of a new subscription (no source state). */
    public static SubState trialStarted(long tenantId, BillingEvent e) {
        if (e.type() != BillingEventType.TRIAL_STARTED || e.planId() == null) {
            throw new IllegalBillingTransitionException(e.type(), null);
        }
        return new SubState(tenantId, e.planId(), e.interval() == null ? BillingInterval.MONTHLY : e.interval(), LifecycleStatus.TRIALING,
                false, false, null, PaymentStatus.CURRENT, AccessState.FULL, BillingMode.PAYSTACK, false, null, e.environment(),
                e.periodStart(), e.periodEnd(), e.trialEndsAt(), e.lockedPricePesewas(), null, null, null, 0, null,
                e.nextBillingAt(), null, null, null, List.of(), 0);
    }

    /**
     * E21 (PLAN-07a, billing.md 7.13): the first state of a store created WITHOUT a free trial (the plan has 0 trial days, or
     * oneTrialPerCard withheld it): AWAITING_PAYMENT, payment NONE, access LOCKED, no trial end, no billing date (no job ever charges
     * it; only the member's first payment does), the plan's price locked at this moment. With an environment (the card step ran) the
     * row is PAYSTACK; without one (PLAN-08c: billing off or no card step) it is MANUAL and only the platform admin opens it.
     */
    public static SubState awaitingPaymentStarted(long tenantId, BillingEvent e) {
        if (e.type() != BillingEventType.AWAITING_PAYMENT_STARTED || e.planId() == null || e.lockedPricePesewas() == null) {
            throw new IllegalBillingTransitionException(e.type(), null);
        }
        return new SubState(tenantId, e.planId(), e.interval() == null ? BillingInterval.MONTHLY : e.interval(), LifecycleStatus.AWAITING_PAYMENT,
                false, false, null, PaymentStatus.NONE, AccessState.LOCKED, e.environment() == null ? BillingMode.MANUAL : BillingMode.PAYSTACK, false,
                null, e.environment(),
                null, null, null, e.lockedPricePesewas(), null, null, null, 0, null, null, null, null, null, List.of(), 0);
    }

    /** Access after E15 RESTORE: the lifecycle and grace rules decide (a billing restriction after grace stays). */
    static AccessState recompute(SubState s, Instant now) {
        if (s.lifecycle() == LifecycleStatus.PAST_DUE) {
            return s.graceEndsAt() != null && now.isBefore(s.graceEndsAt()) ? AccessState.GRACE : AccessState.READ_ONLY;
        }
        return AccessState.FULL;
    }

    /**
     * E2 / E4 / E8: the paid period becomes the current one and {@code next_billing_at} is its end (billing.md 7.2, 6.2: the
     * period continues from the original due date after a late payment, O28). Without a period in the event nothing moves.
     */
    private static SubState adopt(SubState s, BillingEvent e, Instant grace) {
        Instant start = e.periodStart() != null ? e.periodStart() : s.periodStart();
        Instant end = e.periodStart() != null ? e.periodEnd() : s.periodEnd();
        Instant next = e.nextBillingAt() != null ? e.nextBillingAt() : (e.periodEnd() != null ? e.periodEnd() : s.nextBillingAt());
        return s.withDates(start, end, s.trialEndsAt(), grace, next);
    }

    private static SubState ended(SubState from, LifecycleStatus to) {
        return from.with(to, PaymentStatus.NONE, AccessState.READ_ONLY).withFlags(false, false, from.manualRestriction(), from.mode())
                .withoutPendingChange().withReason(null).withComplimentaryUntil(null)
                .withDates(from.periodStart(), from.periodEnd(), from.trialEndsAt(), null, null);
    }

    private static void requireBridge(SubState from, BillingEventType t) {
        if (!(from.mode() == BillingMode.MANUAL || from.lifecycle().ended())) {
            throw illegal(t, from);
        }
    }

    private static void require(boolean ok, BillingEventType t, SubState from) {
        if (!ok) {
            throw illegal(t, from);
        }
    }

    private static IllegalBillingTransitionException illegal(BillingEventType t, SubState from) {
        return new IllegalBillingTransitionException(t, from);
    }
}
