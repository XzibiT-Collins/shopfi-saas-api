package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.entitlement.AccessState;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.StateInvariants;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionTransitions;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** BILL-06: the transition effects the console relies on (ACTIVATE, the granted plan of E16, E17 with and without a card, E18's first charge). */
class AdminTransitionsTest {

    static final Instant NOW = Instant.parse("2027-01-15T10:00:00Z");
    static final Instant END = NOW.plusSeconds(86400L * 30);

    private static SubState active(BillingMode mode) {
        return SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, AccessState.FULL, mode, false, false, false)
                .withDates(NOW.minusSeconds(86400), NOW.plusSeconds(86400), null, null, NOW.plusSeconds(86400));
    }

    @Test
    void activate_makesAnyStateManualActiveFull_withoutTermOrWithOne_andClearsWhatTheOldLifeLeft() {
        for (LifecycleStatus l : LifecycleStatus.values()) {
            SubState from = SubState.of(l, l.ended() ? PaymentStatus.NONE : l == LifecycleStatus.PAST_DUE ? PaymentStatus.FAILED : PaymentStatus.CURRENT,
                    l.ended() || l == LifecycleStatus.PAST_DUE ? AccessState.READ_ONLY : AccessState.FULL, BillingMode.PAYSTACK, false, false, true)
                    .withDates(NOW.minusSeconds(100), NOW.plusSeconds(100), null, null, NOW.plusSeconds(100)).withPending(7L, BillingInterval.ANNUAL, NOW);
            if (!StateInvariants.valid(from)) {
                continue;
            }
            SubState open = SubscriptionTransitions.apply(from, BillingEvent.of(BillingEventType.ADMIN_ACTIVATED, NOW));
            assertThat(open.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
            assertThat(open.payment()).isEqualTo(PaymentStatus.NONE);
            assertThat(open.access()).isEqualTo(AccessState.FULL);
            assertThat(open.mode()).isEqualTo(BillingMode.MANUAL);
            assertThat(open.manualRestriction()).isFalse();
            assertThat(open.cancelAtPeriodEnd()).isFalse();
            assertThat(open.pendingPlanId()).isNull();
            assertThat(open.periodEnd()).as("no stale paid period survives").isNull();
            assertThat(open.nextBillingAt()).as("open-ended: no term end").isNull();
            assertThat(StateInvariants.violations(open)).isEmpty();
            SubState term = SubscriptionTransitions.apply(from, BillingEvent.of(BillingEventType.ADMIN_ACTIVATED, NOW).withNextBillingAt(END));
            assertThat(term.nextBillingAt()).as("a fixed term ends at next_billing_at").isEqualTo(END);
            assertThat(term.mode()).isEqualTo(BillingMode.MANUAL);
        }
    }

    @Test
    void activate_isRefusedForAComplimentarySubscription() {
        SubState comp = SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.NONE, AccessState.FULL, BillingMode.PAYSTACK, false, true, false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> SubscriptionTransitions.apply(comp, BillingEvent.of(BillingEventType.ADMIN_ACTIVATED, NOW)))
                .isInstanceOf(com.example.perfume_budget.platform.billing.state.IllegalBillingTransitionException.class);
    }

    @Test
    void aFixedTermEndsAsExpired_E12() {
        SubState term = SubscriptionTransitions.apply(active(BillingMode.PAYSTACK), BillingEvent.of(BillingEventType.ADMIN_ACTIVATED, NOW).withNextBillingAt(END));
        SubState ended = SubscriptionTransitions.apply(term, BillingEvent.of(BillingEventType.TERM_ENDED, END));
        assertThat(ended.lifecycle()).isEqualTo(LifecycleStatus.EXPIRED);
        assertThat(ended.access()).isEqualTo(AccessState.READ_ONLY);
    }

    @Test
    void grantTakesTheGrantedPlanAndItsLock_andClearsPendingGraceAndRestriction() {
        SubState from = SubState.of(LifecycleStatus.PAST_DUE, PaymentStatus.FAILED, AccessState.READ_ONLY, BillingMode.PAYSTACK, true, false, true)
                .withPending(5L, BillingInterval.ANNUAL, NOW);
        SubState r = SubscriptionTransitions.apply(from, BillingEvent.of(BillingEventType.COMPLIMENTARY_GRANTED, NOW)
                .withPlan(9L, BillingInterval.MONTHLY).withLockedPrice(99900L).withComplimentaryUntil(END));
        assertThat(r.planId()).isEqualTo(9L);
        assertThat(r.lockedPricePesewas()).isEqualTo(99900L);
        assertThat(r.complimentary()).isTrue();
        assertThat(r.complimentaryUntil()).isEqualTo(END);
        assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
        assertThat(r.access()).isEqualTo(AccessState.FULL);
        assertThat(r.payment()).isEqualTo(PaymentStatus.NONE);
        assertThat(r.pendingPlanId()).isNull();
        assertThat(r.nextBillingAt()).isNull();
        assertThat(r.graceEndsAt()).isNull();
        assertThat(r.manualRestriction()).isFalse();
        assertThat(r.cancelAtPeriodEnd()).isFalse();
        assertThat(StateInvariants.violations(r)).isEmpty();
    }

    @Test
    void endWithACard_isDueAtOnce_theBilledPointAndTheAnchorAreTheEndInstant() {
        SubState comp = SubscriptionTransitions.apply(active(BillingMode.PAYSTACK), BillingEvent.of(BillingEventType.COMPLIMENTARY_GRANTED, NOW).withComplimentaryUntil(END));
        SubState r = SubscriptionTransitions.apply(comp, BillingEvent.of(BillingEventType.COMPLIMENTARY_ENDED, END).withHasCard(true).withAnchorAt(END)
                .withPeriod(END, END).withNextBillingAt(END).withEnvironment("LIVE"));
        assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
        assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
        assertThat(r.complimentary()).isFalse();
        assertThat(r.periodEnd()).isEqualTo(END);
        assertThat(r.nextBillingAt()).isEqualTo(END);
        assertThat(r.anchorAt()).isEqualTo(END);
        assertThat(r.environment()).isEqualTo("LIVE");
        assertThat(r.complimentaryUntil()).isNull();
    }

    @Test
    void endWithoutACard_startsTheNoCardGrace_withTheEndInstantAsTheBilledPoint_noAttemptScheduled() {
        SubState comp = SubscriptionTransitions.apply(active(BillingMode.MANUAL), BillingEvent.of(BillingEventType.COMPLIMENTARY_GRANTED, NOW).withComplimentaryUntil(END));
        Instant graceEnd = END.plusSeconds(86400L * 7);
        SubState r = SubscriptionTransitions.apply(comp, BillingEvent.of(BillingEventType.COMPLIMENTARY_ENDED, END).withHasCard(false).withAnchorAt(END)
                .withGraceEndsAt(graceEnd));
        assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.PAST_DUE);
        assertThat(r.payment()).isEqualTo(PaymentStatus.FAILED);
        assertThat(r.access()).isEqualTo(AccessState.GRACE);
        assertThat(r.pastDueReason()).isEqualTo("NO_CARD");
        assertThat(r.graceEndsAt()).isEqualTo(graceEnd);
        assertThat(r.periodStart()).isEqualTo(END);
        assertThat(r.periodEnd()).as("the billed point: a card added during the grace is charged the term that starts here").isEqualTo(END);
        assertThat(r.anchorAt()).isEqualTo(END);
        assertThat(r.retrySchedule()).as("zero charge attempts").isEmpty();
        assertThat(r.nextBillingAt()).isNull();
        assertThat(StateInvariants.violations(r)).isEmpty();
    }

    @Test
    void extendTrial_movesTheFirstCharge_ofAPaystackTrial_butNotOfAManualOne() {
        SubState pay = SubState.of(LifecycleStatus.TRIALING, PaymentStatus.CURRENT, AccessState.FULL, BillingMode.PAYSTACK, false, false, false)
                .withDates(null, null, NOW.plusSeconds(100), null, NOW.plusSeconds(100));
        SubState moved = SubscriptionTransitions.apply(pay, BillingEvent.of(BillingEventType.TRIAL_EXTENDED, NOW).withTrialEndsAt(END));
        assertThat(moved.trialEndsAt()).isEqualTo(END);
        assertThat(moved.nextBillingAt()).isEqualTo(END);
        SubState manual = SubState.of(LifecycleStatus.TRIALING, PaymentStatus.NONE, AccessState.FULL, BillingMode.MANUAL, false, false, false)
                .withDates(null, null, NOW.plusSeconds(100), null, null);
        SubState m2 = SubscriptionTransitions.apply(manual, BillingEvent.of(BillingEventType.TRIAL_EXTENDED, NOW).withTrialEndsAt(END));
        assertThat(m2.trialEndsAt()).isEqualTo(END);
        assertThat(m2.nextBillingAt()).isNull();
        assertThat(List.of(moved, m2)).allSatisfy(x -> assertThat(StateInvariants.violations(x)).isEmpty());
    }
}
