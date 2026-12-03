package com.example.perfume_budget.platform.billing.state;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.perfume_budget.entitlement.AccessState;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * PLAN-08f (billing.md 7.13.7): PAID_PLAN_ASSIGNED, the free store moved onto a paid plan. Over every state that keeps the invariants
 * (the generator of the exhaustive table test): legal ONLY from ACTIVE / MANUAL / not complimentary, and only with the new plan and a
 * locked price above 0; the result is AWAITING_PAYMENT / NONE / LOCKED on that plan and price, monthly, with no dates, no flags but
 * an admin restriction (kept, review S-M1), no
 * pending change, PAYSTACK in the event's environment while billing is on and MANUAL without one; it keeps the invariants.
 */
class PaidPlanAssignedTransitionTest {

    static final Instant NOW = Instant.parse("2026-12-03T10:00:00Z");
    static final Instant P1 = Instant.parse("2026-12-01T00:00:00Z");
    static final Instant P2 = Instant.parse("2027-01-01T00:00:00Z");

    private static List<SubState> states() {
        List<SubState> out = new ArrayList<>();
        for (LifecycleStatus l : LifecycleStatus.values()) {
            for (PaymentStatus p : PaymentStatus.values()) {
                for (AccessState a : AccessState.values()) {
                    for (BillingMode m : BillingMode.values()) {
                        for (boolean cancel : new boolean[]{false, true}) {
                            for (boolean comp : new boolean[]{false, true}) {
                                for (boolean restriction : new boolean[]{false, true}) {
                                    SubState s = SubState.of(l, p, a, m, cancel, comp, restriction);
                                    if (StateInvariants.valid(s)) {
                                        out.add(s);
                                        out.add(s.withPending(5L, BillingInterval.ANNUAL, P1).withDates(P1, P2, P1, null, P2));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return out;
    }

    private static List<BillingEvent> events() {
        BillingEvent base = BillingEvent.of(BillingEventType.PAID_PLAN_ASSIGNED, NOW);
        return List.of(
                base.withPlan(2L, BillingInterval.MONTHLY).withLockedPrice(39900L).withEnvironment("TEST"),
                base.withPlan(2L, BillingInterval.MONTHLY).withLockedPrice(39900L),
                base.withPlan(3L, BillingInterval.ANNUAL).withLockedPrice(1L).withEnvironment("LIVE"),
                base.withPlan(2L, BillingInterval.MONTHLY).withLockedPrice(0L).withEnvironment("TEST"),
                base.withPlan(2L, BillingInterval.MONTHLY).withEnvironment("TEST"),
                base.withLockedPrice(39900L).withEnvironment("TEST"),
                base);
    }

    @Test
    void legalOnlyFromAFreeStore_ACTIVE_MANUAL_notComplimentary_withAPaidPlan_andTheResultIsLocked() {
        long legal = 0;
        long illegal = 0;
        for (SubState s : states()) {
            for (BillingEvent e : events()) {
                boolean expected = s.lifecycle() == LifecycleStatus.ACTIVE && s.mode() == BillingMode.MANUAL && !s.complimentary()
                        && e.planId() != null && e.lockedPricePesewas() != null && e.lockedPricePesewas() > 0;
                String ctx = s.lifecycle() + "/" + s.payment() + "/" + s.access() + " " + s.mode() + " comp=" + s.complimentary()
                        + " event plan=" + e.planId() + " price=" + e.lockedPricePesewas() + " env=" + e.environment();
                if (!expected) {
                    illegal++;
                    assertThatThrownBy(() -> SubscriptionTransitions.apply(s, e)).as(ctx).isInstanceOf(IllegalBillingTransitionException.class);
                    continue;
                }
                legal++;
                SubState r = SubscriptionTransitions.apply(s, e);
                assertThat(StateInvariants.violations(r)).as(ctx).isEmpty();
                assertThat(r.lifecycle()).as(ctx).isEqualTo(LifecycleStatus.AWAITING_PAYMENT);
                assertThat(r.payment()).isEqualTo(PaymentStatus.NONE);
                assertThat(r.access()).as("no FULL access after the move: " + ctx).isEqualTo(AccessState.LOCKED);
                assertThat(r.mode()).isEqualTo(e.environment() != null ? BillingMode.PAYSTACK : BillingMode.MANUAL);
                assertThat(r.environment()).isEqualTo(e.environment());
                assertThat(r.planId()).isEqualTo(e.planId());
                assertThat(r.interval()).as("the first payment is monthly, as at signup").isEqualTo(BillingInterval.MONTHLY);
                assertThat(r.lockedPricePesewas()).as("the price locked at the move").isEqualTo(e.lockedPricePesewas());
                assertThat(r.periodStart()).isNull();
                assertThat(r.periodEnd()).isNull();
                assertThat(r.trialEndsAt()).isNull();
                assertThat(r.graceEndsAt()).isNull();
                assertThat(r.nextBillingAt()).as("no billing date: no job selects it").isNull();
                assertThat(r.cancelAtPeriodEnd()).isFalse();
                assertThat(r.complimentary()).isFalse();
                assertThat(r.manualRestriction()).as("review S-M1: an admin restriction is kept").isEqualTo(s.manualRestriction());
                assertThat(r.pendingPlanId()).isNull();
                assertThat(r.pastDueReason()).isNull();
                assertThat(r.tenantId()).isEqualTo(s.tenantId());
                assertThat(r.retrySchedule()).isEmpty();
                assertThat(r.graceStartedAt()).isNull();
            }
        }
        assertThat(legal).isGreaterThan(4);
        assertThat(illegal).isGreaterThan(500);
    }
}
