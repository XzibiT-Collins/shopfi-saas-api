package com.example.perfume_budget.platform.billing.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.perfume_budget.entitlement.AccessState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * BILL-03 AC10: the five self-service events (not rows of the contract's E1..E20 table) against EVERY legal starting state: the
 * charge marker of an upgrade, its release, the verified upgrade, the one pending change set and cleared; and the two behaviours
 * the contract text gives to E9 (a cancellation clears a pending change, 7.4) and E19 (a MANUAL trial converting to PAYSTACK).
 */
class SelfServiceTransitionsTest {

    private static final Instant NOW = Instant.parse("2027-03-15T10:00:00Z");
    private static final Instant A = Instant.parse("2027-03-01T00:00:00Z");
    private static final Instant B = Instant.parse("2027-04-01T00:00:00Z");

    private static List<SubState> states() {
        List<SubState> out = new ArrayList<>();
        for (LifecycleStatus l : LifecycleStatus.values()) {
            for (PaymentStatus p : PaymentStatus.values()) {
                for (AccessState a : AccessState.values()) {
                    for (BillingMode m : BillingMode.values()) {
                        for (boolean cancel : new boolean[]{false, true}) {
                            for (boolean comp : new boolean[]{false, true}) {
                                for (boolean restricted : new boolean[]{false, true}) {
                                    SubState base = SubState.of(l, p, a, m, cancel, comp, restricted);
                                    if (!StateInvariants.valid(base)) {
                                        continue;
                                    }
                                    SubState dated = base.withDates(A, B, null, null, B).withEnvironment("TEST");
                                    out.add(dated);
                                    out.add(dated.withPending(5L, BillingInterval.ANNUAL, B));
                                }
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    private static BillingEvent plan(BillingEventType t) {
        return BillingEvent.of(t, NOW).withPlan(7L, BillingInterval.ANNUAL).withLockedPrice(383040L).withEffectiveAt(B);
    }

    private static boolean paystackActive(SubState s) {
        return !s.complimentary() && s.lifecycle() == LifecycleStatus.ACTIVE;
    }

    @Test
    void upgradeChargeStarted_onlyFromABilledActiveSettledSubscription() {
        int legal = 0;
        for (SubState s : states()) {
            boolean expected = paystackActive(s) && s.mode() == BillingMode.PAYSTACK && s.payment() == PaymentStatus.CURRENT;
            if (!expected) {
                assertThatThrownBy(() -> SubscriptionTransitions.apply(s, BillingEvent.of(BillingEventType.UPGRADE_CHARGE_STARTED, NOW)))
                        .isInstanceOf(IllegalBillingTransitionException.class);
                continue;
            }
            legal++;
            SubState r = SubscriptionTransitions.apply(s, BillingEvent.of(BillingEventType.UPGRADE_CHARGE_STARTED, NOW));
            assertThat(r.payment()).isEqualTo(PaymentStatus.PENDING);
            assertThat(r.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
            assertThat(r.access()).isEqualTo(s.access());
            assertThat(r.changeSequence()).as("the next reference never reuses a failed one").isEqualTo(s.changeSequence() + 1);
            assertThat(r.planId()).isEqualTo(s.planId());
            assertThat(r.lockedPricePesewas()).isEqualTo(s.lockedPricePesewas());
            assertThat(r.pendingPlanId()).isEqualTo(s.pendingPlanId());
            assertThat(StateInvariants.violations(r)).isEmpty();
        }
        assertThat(legal).isGreaterThan(0);
    }

    @Test
    void chargeReleased_putsTheMarkerBack_nothingElseMoves() {
        int legal = 0;
        for (SubState s : states()) {
            boolean expected = paystackActive(s) && s.payment() == PaymentStatus.PENDING;
            BillingEvent e = BillingEvent.of(BillingEventType.CHARGE_RELEASED, NOW);
            if (!expected) {
                assertThatThrownBy(() -> SubscriptionTransitions.apply(s, e)).isInstanceOf(IllegalBillingTransitionException.class);
                continue;
            }
            legal++;
            SubState r = SubscriptionTransitions.apply(s, e);
            assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
            assertThat(r.lifecycle()).isEqualTo(s.lifecycle());
            assertThat(r.access()).as("a failed plan-change charge starts no grace and changes no access").isEqualTo(s.access());
            assertThat(r.graceEndsAt()).isNull();
            assertThat(r.planId()).isEqualTo(s.planId());
            assertThat(r.changeSequence()).isEqualTo(s.changeSequence());
            assertThat(StateInvariants.violations(r)).isEmpty();
        }
        assertThat(legal).isGreaterThan(0);
    }

    @Test
    void upgradeApplied_changesPlanIntervalAndLock_clearsPending_periodUntouched() {
        int legal = 0;
        for (SubState s : states()) {
            boolean expected = paystackActive(s) && s.payment() == PaymentStatus.PENDING;
            BillingEvent e = plan(BillingEventType.UPGRADE_APPLIED);
            if (!expected) {
                assertThatThrownBy(() -> SubscriptionTransitions.apply(s, e)).isInstanceOf(IllegalBillingTransitionException.class);
                continue;
            }
            legal++;
            SubState r = SubscriptionTransitions.apply(s, e);
            assertThat(r.planId()).isEqualTo(7L);
            assertThat(r.interval()).isEqualTo(BillingInterval.ANNUAL);
            assertThat(r.lockedPricePesewas()).isEqualTo(383040L);
            assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
            assertThat(r.pendingPlanId()).as("an upgrade cancels the pending downgrade").isNull();
            assertThat(r.periodStart()).isEqualTo(s.periodStart());
            assertThat(r.periodEnd()).isEqualTo(s.periodEnd());
            assertThat(r.nextBillingAt()).isEqualTo(s.nextBillingAt());
            assertThat(r.access()).isEqualTo(s.access());
            assertThat(r.cancelAtPeriodEnd()).as("cancel then upgrade: the flag stays").isEqualTo(s.cancelAtPeriodEnd());
            assertThat(StateInvariants.violations(r)).isEmpty();
        }
        assertThat(legal).isGreaterThan(0);
        // an incomplete event (no plan, interval or price) is refused even from a legal state
        SubState ok = SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.PENDING, AccessState.FULL, BillingMode.PAYSTACK, false, false, false);
        for (BillingEvent bad : List.of(BillingEvent.of(BillingEventType.UPGRADE_APPLIED, NOW),
                BillingEvent.of(BillingEventType.UPGRADE_APPLIED, NOW).withPlan(7L, BillingInterval.ANNUAL),
                BillingEvent.of(BillingEventType.UPGRADE_APPLIED, NOW).withPlan(7L, null).withLockedPrice(1L))) {
            assertThatThrownBy(() -> SubscriptionTransitions.apply(ok, bad)).isInstanceOf(IllegalBillingTransitionException.class);
        }
    }

    @Test
    void pendingChangeSet_onlyFromActive_replacesTheOneSlot_neverChangesTheLivePlan() {
        int legal = 0;
        for (SubState s : states()) {
            boolean expected = paystackActive(s);
            BillingEvent e = plan(BillingEventType.PENDING_CHANGE_SET);
            if (!expected) {
                assertThatThrownBy(() -> SubscriptionTransitions.apply(s, e)).isInstanceOf(IllegalBillingTransitionException.class);
                continue;
            }
            legal++;
            SubState r = SubscriptionTransitions.apply(s, e);
            assertThat(r.pendingPlanId()).isEqualTo(7L);
            assertThat(r.pendingInterval()).isEqualTo(BillingInterval.ANNUAL);
            assertThat(r.pendingEffectiveAt()).isEqualTo(B);
            assertThat(r.planId()).as("BR-06: the paid plan stays until the period end").isEqualTo(s.planId());
            assertThat(r.interval()).isEqualTo(s.interval());
            assertThat(r.lockedPricePesewas()).isEqualTo(s.lockedPricePesewas());
            assertThat(r.access()).isEqualTo(s.access());
            assertThat(r.payment()).isEqualTo(s.payment());
            assertThat(StateInvariants.violations(r)).isEmpty();
        }
        assertThat(legal).isGreaterThan(0);
        SubState ok = SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, AccessState.FULL, BillingMode.PAYSTACK, false, false, false);
        assertThatThrownBy(() -> SubscriptionTransitions.apply(ok, BillingEvent.of(BillingEventType.PENDING_CHANGE_SET, NOW).withPlan(7L, BillingInterval.ANNUAL)))
                .isInstanceOf(IllegalBillingTransitionException.class); // no effective instant
    }

    @Test
    void pendingChangeCleared_onlyWhenThereIsOne_fromALiveState() {
        for (SubState s : states()) {
            boolean expected = s.lifecycle().live() && !s.complimentary() && s.pendingPlanId() != null;
            BillingEvent e = BillingEvent.of(BillingEventType.PENDING_CHANGE_CLEARED, NOW);
            if (!expected) {
                assertThatThrownBy(() -> SubscriptionTransitions.apply(s, e)).isInstanceOf(IllegalBillingTransitionException.class);
                continue;
            }
            SubState r = SubscriptionTransitions.apply(s, e);
            assertThat(r.pendingPlanId()).isNull();
            assertThat(r.pendingInterval()).isNull();
            assertThat(r.pendingEffectiveAt()).isNull();
            assertThat(r.planId()).isEqualTo(s.planId());
        }
    }

    @Test
    void cancelRequested_clearsThePendingChange_everyLiveState() {
        for (SubState s : states()) {
            if (!s.lifecycle().live() || s.complimentary()) {
                continue;
            }
            SubState r = SubscriptionTransitions.apply(s, BillingEvent.of(BillingEventType.CANCEL_REQUESTED, NOW));
            assertThat(r.cancelAtPeriodEnd()).isTrue();
            assertThat(r.pendingPlanId()).isNull();
            assertThat(r.access()).as("cancel changes no access").isEqualTo(s.access());
            assertThat(r.payment()).isEqualTo(s.payment());
        }
    }

    @Test
    void planChanged_spendsThePendingChange() {
        SubState s = SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, AccessState.FULL, BillingMode.PAYSTACK, false, false, false)
                .withDates(A, B, null, null, B).withPending(5L, BillingInterval.MONTHLY, B);
        SubState r = SubscriptionTransitions.apply(s, BillingEvent.of(BillingEventType.PLAN_CHANGED, B).withPlan(5L, BillingInterval.MONTHLY).withLockedPrice(14900L));
        assertThat(r.planId()).isEqualTo(5L);
        assertThat(r.lockedPricePesewas()).isEqualTo(14900L);
        assertThat(r.pendingPlanId()).isNull();
        assertThat(r.payment()).as("E14 leaves the payment status").isEqualTo(PaymentStatus.CURRENT);
    }

    @Test
    void cardAttached_conversionOfAManualTrial_carriesEnvironmentLockAndNextBilling() {
        SubState manual = SubState.of(LifecycleStatus.TRIALING, PaymentStatus.NONE, AccessState.FULL, BillingMode.MANUAL, false, false, false)
                .withDates(null, null, B, null, null);
        SubState r = SubscriptionTransitions.apply(manual, BillingEvent.of(BillingEventType.CARD_ATTACHED, NOW).withEnvironment("TEST")
                .withLockedPrice(39900L).withNextBillingAt(B));
        assertThat(r.mode()).isEqualTo(BillingMode.PAYSTACK);
        assertThat(r.environment()).isEqualTo("TEST");
        assertThat(r.lockedPricePesewas()).isEqualTo(39900L);
        assertThat(r.nextBillingAt()).isEqualTo(B);
        assertThat(r.trialEndsAt()).isEqualTo(B);
        assertThat(r.payment()).isEqualTo(PaymentStatus.CURRENT);
        // an event without the conversion marker (the plain E19 of the contract table) moves nothing else
        SubState plain = SubscriptionTransitions.apply(manual, BillingEvent.of(BillingEventType.CARD_ATTACHED, NOW).withLockedPrice(1L).withNextBillingAt(A));
        assertThat(plain.lockedPricePesewas()).isNull();
        assertThat(plain.nextBillingAt()).isNull();
        // an ACTIVE manual subscription converts its mode only: no environment, lock or next billing is invented
        SubState activeManual = SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.NONE, AccessState.FULL, BillingMode.MANUAL, false, false, false);
        SubState ra = SubscriptionTransitions.apply(activeManual, BillingEvent.of(BillingEventType.CARD_ATTACHED, NOW).withEnvironment("TEST")
                .withLockedPrice(39900L).withNextBillingAt(B));
        assertThat(ra.environment()).isNull();
        assertThat(ra.lockedPricePesewas()).isNull();
    }
}
