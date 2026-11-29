package com.example.perfume_budget.platform.billing.state;

import com.example.perfume_budget.entitlement.AccessState;

import java.util.ArrayList;
import java.util.List;

/** The invariants of billing.md 3.1 as a pure function (a unit test per line). */
public final class StateInvariants {

    private StateInvariants() {
    }

    /** The violated invariants (empty = the state is valid). Invariants 5 and 6 are about rows, not about one state. */
    public static List<String> violations(SubState s) {
        List<String> v = new ArrayList<>();
        if (s.access() == AccessState.GRACE && s.lifecycle() != LifecycleStatus.PAST_DUE) {
            v.add("1: GRACE implies PAST_DUE");
        }
        if (s.lifecycle().ended() && (s.access() != AccessState.READ_ONLY || s.payment() != PaymentStatus.NONE)) {
            v.add("1: an ended subscription is READ_ONLY with payment NONE");
        }
        if (s.complimentary() && (s.lifecycle() != LifecycleStatus.ACTIVE || s.payment() != PaymentStatus.NONE
                || s.access() != AccessState.FULL || s.cancelAtPeriodEnd())) {
            v.add("2: complimentary implies ACTIVE / NONE / FULL / no cancelAtPeriodEnd");
        }
        if (s.lifecycle() == LifecycleStatus.PAST_DUE && !(s.payment() == PaymentStatus.RETRYING
                || s.payment() == PaymentStatus.FAILED || s.payment() == PaymentStatus.PENDING)) {
            v.add("3: PAST_DUE implies RETRYING, FAILED or PENDING");
        }
        if (s.lifecycle() == LifecycleStatus.TRIALING && !(s.payment() == PaymentStatus.CURRENT
                || s.payment() == PaymentStatus.NONE || s.payment() == PaymentStatus.PENDING)) {
            v.add("3: TRIALING implies CURRENT, NONE or PENDING");
        }
        if (s.cancelAtPeriodEnd() && !s.lifecycle().live()) {
            v.add("4: cancelAtPeriodEnd implies TRIALING, ACTIVE or PAST_DUE");
        }
        return v;
    }

    public static boolean valid(SubState s) {
        return violations(s).isEmpty();
    }
}
