package com.example.perfume_budget.platform.billing.ledger;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * BILL-03 / billing.md 7.6, 21 item 43: a VERIFIED successful UPGRADE charge against EVERY legal subscription state: it either
 * changes the plan through a LEGAL transition or is flagged with exactly one reason (money was taken, nothing may change, ops
 * refunds); never neither, never both. A plan changes ONLY for the live, billed, ACTIVE subscription of the same environment whose
 * current period is the one the charge was made in, and only when it is not already on the target.
 */
class UpgradeSettlementSweepTest {

    private static final Instant A = Instant.parse("2027-03-01T00:00:00Z");
    private static final Instant B = Instant.parse("2027-04-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2027-03-15T00:00:00Z");
    private static final PlanSnapshot TARGET = new PlanSnapshot(3L, "SCALE", "Scale", BillingInterval.MONTHLY, 99900);

    private static List<SubState> states() {
        List<SubState> out = new ArrayList<>();
        for (LifecycleStatus l : LifecycleStatus.values()) {
            for (PaymentStatus p : PaymentStatus.values()) {
                for (AccessState a : AccessState.values()) {
                    for (BillingMode m : BillingMode.values()) {
                        for (boolean cancel : new boolean[]{false, true}) {
                            for (boolean comp : new boolean[]{false, true}) {
                                SubState base = SubState.of(l, p, a, m, cancel, comp, false);
                                if (!StateInvariants.valid(base)) {
                                    continue;
                                }
                                for (String env : new String[]{null, "TEST", "LIVE"}) {
                                    for (long plan : new long[]{2L, 3L}) {
                                        out.add(base.withEnvironment(env).withPlan(plan, BillingInterval.MONTHLY, 39900L).withDates(A, B, null, null, B));
                                        out.add(base.withEnvironment(env).withPlan(plan, BillingInterval.MONTHLY, 39900L).withDates(null, null, A, null, null));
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

    @Test
    void everyStateTimesEveryInput_exactlyOneOfEventOrFlag_andTheEventIsLegal() {
        int events = 0;
        int flags = 0;
        int combos = 0;
        for (SubState s : states()) {
            for (String env : new String[]{"TEST", "LIVE"}) {
                for (Instant start : new Instant[]{null, A, B}) {
                    for (PlanSnapshot snap : new PlanSnapshot[]{null, TARGET}) {
                        for (boolean otherInFlight : new boolean[]{false, true}) {
                            combos++;
                            SettlementDecision.Result r = SettlementDecision.decideUpgrade(s, env, start, snap, otherInFlight);
                            String ctx = "into " + s.lifecycle() + "/" + s.payment() + "/" + s.mode() + " comp=" + s.complimentary() + " env=" + s.environment()
                                    + " plan=" + s.planId() + " payenv=" + env + " start=" + start + " snap=" + (snap != null) + " other=" + otherInFlight;
                            assertThat(r.event() != null ^ r.flagReason() != null).as("exactly one: " + ctx).isTrue();
                            if (r.event() != null) {
                                events++;
                                assertThat(r.event()).isIn(BillingEventType.UPGRADE_APPLIED, BillingEventType.PLAN_CHANGED);
                                BillingEvent e = BillingEvent.of(r.event(), NOW).withPlan(TARGET.planId(), TARGET.interval()).withLockedPrice(TARGET.pricePesewas());
                                SubState after = SubscriptionTransitions.apply(s, e); // throws when the table refuses it
                                assertThat(StateInvariants.valid(after)).as(ctx).isTrue();
                                assertThat(after.planId()).isEqualTo(TARGET.planId());
                                // the strict conditions of a settle
                                assertThat(s.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
                                assertThat(s.mode()).isEqualTo(BillingMode.PAYSTACK);
                                assertThat(s.complimentary()).isFalse();
                                assertThat(snap).isNotNull();
                                assertThat(start).isEqualTo(s.periodStart());
                                assertThat(s.planId()).isNotEqualTo(TARGET.planId());
                                if (s.environment() != null) {
                                    assertThat(s.environment()).isEqualTo(env);
                                }
                                // the in-flight marker survives when ANOTHER payment is the one in flight
                                if (r.event() == BillingEventType.UPGRADE_APPLIED) {
                                    assertThat(otherInFlight).isFalse();
                                    assertThat(s.payment()).isEqualTo(PaymentStatus.PENDING);
                                }
                            } else {
                                flags++;
                                assertThat(r.flagReason()).as(ctx).isIn(SettlementDecision.ENVIRONMENT_MISMATCH, SettlementDecision.PERIOD_MISMATCH,
                                        SettlementDecision.DUPLICATE_PERIOD, SettlementDecision.STATE_MISMATCH);
                            }
                        }
                    }
                }
            }
        }
        assertThat(combos).isGreaterThan(10_000);
        assertThat(events).isGreaterThan(10);
        assertThat(flags).isGreaterThan(1000);
    }

    @Test
    void theDocumentedCases() {
        SubState active = SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.PENDING, AccessState.FULL, BillingMode.PAYSTACK, false, false, false)
                .withEnvironment("TEST").withPlan(2L, BillingInterval.MONTHLY, 39900L).withDates(A, B, null, null, B);
        assertThat(SettlementDecision.decideUpgrade(active, "TEST", A, TARGET, false).event()).isEqualTo(BillingEventType.UPGRADE_APPLIED);
        // the renewal moved the period on since the charge: refund review
        assertThat(SettlementDecision.decideUpgrade(active, "TEST", Instant.parse("2027-02-01T00:00:00Z"), TARGET, false).flagReason()).isEqualTo("PERIOD_MISMATCH");
        // already on the target: a second success of the same upgrade
        assertThat(SettlementDecision.decideUpgrade(active.withPlan(3L, BillingInterval.MONTHLY, 99900L), "TEST", A, TARGET, false).flagReason()).isEqualTo("DUPLICATE_PERIOD");
        // wrong environment
        assertThat(SettlementDecision.decideUpgrade(active, "LIVE", A, TARGET, false).flagReason()).isEqualTo("ENVIRONMENT_MISMATCH");
        // another payment in flight: the plan changes, the marker stays
        assertThat(SettlementDecision.decideUpgrade(active, "TEST", A, TARGET, true).event()).isEqualTo(BillingEventType.PLAN_CHANGED);
        // a settled subscription (the earlier failure released the marker, the success arrived late)
        assertThat(SettlementDecision.decideUpgrade(active.with(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, AccessState.FULL), "TEST", A, TARGET, false).event())
                .isEqualTo(BillingEventType.PLAN_CHANGED);
        // past due, ended, complimentary, manual, trialing: the money is taken, nothing changes
        assertThat(SettlementDecision.decideUpgrade(active.with(LifecycleStatus.PAST_DUE, PaymentStatus.RETRYING, AccessState.GRACE), "TEST", A, TARGET, false).flagReason()).isEqualTo("STATE_MISMATCH");
        assertThat(SettlementDecision.decideUpgrade(active.with(LifecycleStatus.CANCELED, PaymentStatus.NONE, AccessState.READ_ONLY), "TEST", A, TARGET, false).flagReason()).isEqualTo("STATE_MISMATCH");
        assertThat(SettlementDecision.decideUpgrade(active.withFlags(false, true, false, BillingMode.PAYSTACK).with(LifecycleStatus.ACTIVE, PaymentStatus.NONE, AccessState.FULL), "TEST", A, TARGET, false).flagReason()).isEqualTo("STATE_MISMATCH");
        assertThat(SettlementDecision.decideUpgrade(active.withFlags(false, false, false, BillingMode.MANUAL), "TEST", A, TARGET, false).flagReason()).isEqualTo("STATE_MISMATCH");
        // no snapshot on the payment row: nothing to apply
        assertThat(SettlementDecision.decideUpgrade(active, "TEST", A, null, false).flagReason()).isEqualTo("STATE_MISMATCH");
    }
}
