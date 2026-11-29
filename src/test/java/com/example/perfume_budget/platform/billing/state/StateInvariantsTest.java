package com.example.perfume_budget.platform.billing.state;

import com.example.perfume_budget.entitlement.AccessState;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** billing.md 3.1: one test per invariant line (a violation is reported, a valid combination is not). */
class StateInvariantsTest {

    private static SubState s(LifecycleStatus l, PaymentStatus p, AccessState a, boolean cancel, boolean comp) {
        return SubState.of(l, p, a, BillingMode.PAYSTACK, cancel, comp, false);
    }

    @Test
    void inv1_graceImpliesPastDue() {
        assertThat(StateInvariants.valid(s(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, AccessState.GRACE, false, false))).isFalse();
        assertThat(StateInvariants.valid(s(LifecycleStatus.PAST_DUE, PaymentStatus.RETRYING, AccessState.GRACE, false, false))).isTrue();
    }

    @Test
    void inv1_endedImpliesReadOnlyAndPaymentNone() {
        for (LifecycleStatus l : new LifecycleStatus[]{LifecycleStatus.CANCELED, LifecycleStatus.EXPIRED}) {
            assertThat(StateInvariants.valid(s(l, PaymentStatus.NONE, AccessState.READ_ONLY, false, false))).isTrue();
            assertThat(StateInvariants.valid(s(l, PaymentStatus.NONE, AccessState.FULL, false, false))).isFalse();
            assertThat(StateInvariants.valid(s(l, PaymentStatus.CURRENT, AccessState.READ_ONLY, false, false))).isFalse();
        }
    }

    @Test
    void inv2_complimentaryImpliesActiveNoneFullNoCancel() {
        assertThat(StateInvariants.valid(s(LifecycleStatus.ACTIVE, PaymentStatus.NONE, AccessState.FULL, false, true))).isTrue();
        assertThat(StateInvariants.valid(s(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, AccessState.FULL, false, true))).isFalse();
        assertThat(StateInvariants.valid(s(LifecycleStatus.ACTIVE, PaymentStatus.NONE, AccessState.FULL, true, true))).isFalse();
        assertThat(StateInvariants.valid(s(LifecycleStatus.TRIALING, PaymentStatus.NONE, AccessState.FULL, false, true))).isFalse();
        assertThat(StateInvariants.valid(s(LifecycleStatus.ACTIVE, PaymentStatus.NONE, AccessState.READ_ONLY, false, true))).isFalse();
    }

    @Test
    void inv3_pastDueAndTrialingPaymentSets() {
        assertThat(StateInvariants.valid(s(LifecycleStatus.PAST_DUE, PaymentStatus.CURRENT, AccessState.READ_ONLY, false, false))).isFalse();
        assertThat(StateInvariants.valid(s(LifecycleStatus.PAST_DUE, PaymentStatus.PENDING, AccessState.GRACE, false, false))).isTrue();
        assertThat(StateInvariants.valid(s(LifecycleStatus.TRIALING, PaymentStatus.RETRYING, AccessState.FULL, false, false))).isFalse();
        assertThat(StateInvariants.valid(s(LifecycleStatus.TRIALING, PaymentStatus.NONE, AccessState.FULL, false, false))).isTrue();
    }

    @Test
    void inv4_cancelAtPeriodEndImpliesLive() {
        assertThat(StateInvariants.valid(s(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, AccessState.FULL, true, false))).isTrue();
        assertThat(StateInvariants.valid(s(LifecycleStatus.CANCELED, PaymentStatus.NONE, AccessState.READ_ONLY, true, false))).isFalse();
    }
}
