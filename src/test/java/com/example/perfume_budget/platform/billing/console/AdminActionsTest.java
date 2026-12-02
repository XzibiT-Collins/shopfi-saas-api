package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.entitlement.AccessState;
import com.example.perfume_budget.platform.billing.console.AdminActions.Action;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.IllegalBillingTransitionException;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.StateInvariants;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionTransitions;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-06 AC2 (billing.md 7.11, 11.2): the legal set of console actions, {@code allowedActions}, is ONE pure function. Written out
 * independently here as the table of the contract; every state of the model is checked against it, and every ALLOWED action must also be
 * LEGAL for the transition table (the console never offers what the state machine would refuse).
 */
class AdminActionsTest {

    static final Instant NOW = Instant.parse("2027-01-15T10:00:00Z");

    static List<SubState> states() {
        List<SubState> out = new ArrayList<>();
        for (LifecycleStatus l : LifecycleStatus.values()) {
            for (PaymentStatus p : PaymentStatus.values()) {
                for (AccessState a : AccessState.values()) {
                    for (BillingMode m : BillingMode.values()) {
                        for (boolean cancel : new boolean[]{false, true}) {
                            for (boolean comp : new boolean[]{false, true}) {
                                for (boolean restricted : new boolean[]{false, true}) {
                                    SubState s = SubState.of(l, p, a, m, cancel, comp, restricted);
                                    if (StateInvariants.valid(s)) {
                                        out.add(s);
                                        out.add(s.withPending(5L, BillingInterval.ANNUAL, NOW));
                                        out.add(s.withReason("NO_CARD"));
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

    /** The contract table of 7.11 written out again, state by state (not the production switch). */
    static Set<Action> expected(SubState s, boolean releasable) {
        Set<Action> out = EnumSet.noneOf(Action.class);
        boolean live = s.lifecycle() == LifecycleStatus.TRIALING || s.lifecycle() == LifecycleStatus.ACTIVE || s.lifecycle() == LifecycleStatus.PAST_DUE;
        out.add(Action.GRANT_COMPLIMENTARY);
        if (s.complimentary()) {
            out.add(Action.END_COMPLIMENTARY);
        } else {
            out.add(Action.ACTIVATE);
            if (live && !s.manualRestriction()) {
                out.add(Action.RESTRICT);
            }
            if (live && s.manualRestriction()) {
                out.add(Action.RESTORE);
            }
            if (s.lifecycle() == LifecycleStatus.TRIALING) {
                out.add(Action.EXTEND_TRIAL);
            }
            if (live) {
                out.add(Action.CHANGE_PLAN);
                out.add(Action.CANCEL_NOW);
            }
            if (s.lifecycle() == LifecycleStatus.AWAITING_PAYMENT) {
                out.add(Action.CANCEL_NOW); // PLAN-07a (7.13.5): a store that never paid can be ended; nothing else is billed
            }
            if (live && !s.cancelAtPeriodEnd()) {
                out.add(Action.CANCEL_AT_PERIOD_END);
            }
            if (live && s.cancelAtPeriodEnd()) {
                out.add(Action.REACTIVATE);
            }
            if (s.lifecycle() == LifecycleStatus.PAST_DUE && (s.mode() == BillingMode.PAYSTACK || "NO_CARD".equals(s.pastDueReason()))) {
                out.add(Action.RETRY_PAYMENT_NOW);
            }
            if (live && s.pendingPlanId() != null) {
                out.add(Action.CLEAR_PENDING_CHANGE);
            }
        }
        if (releasable) {
            out.add(Action.RELEASE_PAYMENT);
        }
        return out;
    }

    @Test
    void everyStateMatchesTheContractTable() {
        List<SubState> all = states();
        assertThat(all.size()).isGreaterThan(300);
        for (SubState s : all) {
            for (boolean releasable : new boolean[]{false, true}) {
                assertThat(Set.copyOf(AdminActions.allowed(s, releasable))).as(describe(s) + " releasable=" + releasable)
                        .isEqualTo(expected(s, releasable));
            }
        }
    }

    @Test
    void aComplimentarySubscriptionOffersOnlyTheComplimentaryActions() {
        for (SubState s : states()) {
            if (s.complimentary()) {
                assertThat(AdminActions.allowed(s, false)).as(describe(s)).containsExactly(Action.GRANT_COMPLIMENTARY, Action.END_COMPLIMENTARY);
            }
        }
    }

    @Test
    void theListIsInTheOrderOfTheContract_andEveryAllowedActionIsLegalForTheTransitionTable() {
        for (SubState s : states()) {
            List<Action> allowed = AdminActions.allowed(s, false);
            assertThat(allowed).as(describe(s)).isSorted();
            for (Action a : allowed) {
                BillingEvent e = eventOf(a);
                if (e == null) {
                    continue; // RETRY_PAYMENT_NOW starts a charge (E3 / E8 are their own tests), RELEASE_PAYMENT is not a transition
                }
                try {
                    SubState r = SubscriptionTransitions.apply(s, e);
                    assertThat(StateInvariants.violations(r)).as(a + " from " + describe(s)).isEmpty();
                } catch (IllegalBillingTransitionException ex) {
                    throw new AssertionError(a + " is offered in " + describe(s) + " but the transition table refuses it", ex);
                }
            }
        }
    }

    static BillingEvent eventOf(Action a) {
        return switch (a) {
            case ACTIVATE -> BillingEvent.of(BillingEventType.ADMIN_ACTIVATED, NOW);
            case RESTRICT -> BillingEvent.of(BillingEventType.ACCESS_RESTRICTED_MANUAL, NOW);
            case RESTORE -> BillingEvent.of(BillingEventType.ACCESS_RESTORED_MANUAL, NOW);
            case EXTEND_TRIAL -> BillingEvent.of(BillingEventType.TRIAL_EXTENDED, NOW).withTrialEndsAt(NOW.plusSeconds(86400));
            case CHANGE_PLAN -> BillingEvent.of(BillingEventType.PLAN_CHANGED, NOW).withViaAdmin(true).withPlan(9L, BillingInterval.MONTHLY).withLockedPrice(100L);
            case CANCEL_NOW -> BillingEvent.of(BillingEventType.CANCEL_EFFECTIVE, NOW);
            case CANCEL_AT_PERIOD_END -> BillingEvent.of(BillingEventType.CANCEL_REQUESTED, NOW);
            case REACTIVATE -> BillingEvent.of(BillingEventType.CANCEL_REVERSED, NOW);
            case CLEAR_PENDING_CHANGE -> BillingEvent.of(BillingEventType.PENDING_CHANGE_CLEARED, NOW);
            case GRANT_COMPLIMENTARY -> BillingEvent.of(BillingEventType.COMPLIMENTARY_GRANTED, NOW).withPlan(9L, BillingInterval.MONTHLY);
            case END_COMPLIMENTARY -> BillingEvent.of(BillingEventType.COMPLIMENTARY_ENDED, NOW).withGraceEndsAt(NOW.plusSeconds(86400));
            default -> null;
        };
    }

    @Test
    void onlyTheActionsEndpointActionsAreAccepted_theOthersHaveTheirOwnRoute() {
        assertThat(java.util.Arrays.stream(Action.values()).filter(Action::viaActionsEndpoint).toList()).containsExactly(Action.ACTIVATE, Action.RESTRICT,
                Action.RESTORE, Action.EXTEND_TRIAL, Action.CHANGE_PLAN, Action.CANCEL_NOW, Action.CANCEL_AT_PERIOD_END, Action.REACTIVATE,
                Action.RETRY_PAYMENT_NOW, Action.CLEAR_PENDING_CHANGE);
    }

    static String describe(SubState s) {
        return s.lifecycle() + "/" + s.payment() + "/" + s.access() + " " + s.mode() + " cancel=" + s.cancelAtPeriodEnd() + " comp=" + s.complimentary()
                + " restricted=" + s.manualRestriction() + " pending=" + s.pendingPlanId() + " reason=" + s.pastDueReason();
    }
}
