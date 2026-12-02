package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.SubState;

import java.util.ArrayList;
import java.util.List;

/**
 * The legal set of console actions for a subscription state (billing.md 7.11, 11.2): ONE pure function, used both to list
 * {@code allowedActions} and to validate an action, so the console never derives it and an action outside the set is
 * {@code 409 ACTION_NOT_ALLOWED}. The state transition table (E1..E20) stays the second line: an event it refuses is also a 409.
 */
public final class AdminActions {

    /** In the order the console lists them. {@code RELEASE_PAYMENT}, {@code GRANT_COMPLIMENTARY} and {@code END_COMPLIMENTARY} have their own routes. */
    public enum Action {
        ACTIVATE, RESTRICT, RESTORE, EXTEND_TRIAL, CHANGE_PLAN, CANCEL_NOW, CANCEL_AT_PERIOD_END, REACTIVATE, RETRY_PAYMENT_NOW,
        CLEAR_PENDING_CHANGE, GRANT_COMPLIMENTARY, END_COMPLIMENTARY, RELEASE_PAYMENT;

        /** The actions the {@code actions} endpoint accepts (the others have a route of their own). */
        public boolean viaActionsEndpoint() {
            return this != GRANT_COMPLIMENTARY && this != END_COMPLIMENTARY && this != RELEASE_PAYMENT;
        }
    }

    private AdminActions() {
    }

    /** @param holdsReleasablePayment an in-flight payment exists that the release action may free (see {@link PaymentReleaseService}) */
    public static List<Action> allowed(SubState s, boolean holdsReleasablePayment) {
        List<Action> out = new ArrayList<>();
        for (Action a : Action.values()) {
            if (isAllowed(a, s, holdsReleasablePayment)) {
                out.add(a);
            }
        }
        return out;
    }

    public static boolean isAllowed(Action a, SubState s, boolean holdsReleasablePayment) {
        boolean live = s.lifecycle().live();
        if (a == Action.RELEASE_PAYMENT) {
            return holdsReleasablePayment;
        }
        if (a == Action.GRANT_COMPLIMENTARY) {
            return true; // E16: any live or ended state, flag set or not; a re-grant of a complimentary plan too
        }
        if (a == Action.END_COMPLIMENTARY) {
            return s.complimentary();
        }
        if (s.complimentary()) {
            return false; // end the complimentary plan first (7.9)
        }
        return switch (a) {
            case ACTIVATE -> true;
            case RESTRICT -> live && !s.manualRestriction();
            case RESTORE -> live && s.manualRestriction();
            case EXTEND_TRIAL -> s.lifecycle() == LifecycleStatus.TRIALING;
            case CHANGE_PLAN -> live;
            case CANCEL_NOW -> live || s.lifecycle() == LifecycleStatus.AWAITING_PAYMENT; // PLAN-07a: end a store that never paid
            case CANCEL_AT_PERIOD_END -> live && !s.cancelAtPeriodEnd();
            case REACTIVATE -> live && s.cancelAtPeriodEnd();
            case RETRY_PAYMENT_NOW -> s.lifecycle() == LifecycleStatus.PAST_DUE
                    && (s.mode() == BillingMode.PAYSTACK || "NO_CARD".equals(s.pastDueReason()));
            case CLEAR_PENDING_CHANGE -> live && s.pendingPlanId() != null;
            default -> false;
        };
    }
}
