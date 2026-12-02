package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.entitlement.AccessState;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.StateInvariants;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionTransitions;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Billing.md 21 items 37-38, the sweep: EVERY success of every payment kind against EVERY legal subscription state (lifecycle x
 * payment x access x mode x flags x environment x period relations). A recorded SUCCESS of a charge kind either advances the
 * subscription through a LEGAL transition or is flagged: never neither, never both, and an event is never one the table refuses.
 */
class SettlementDecisionSweepTest {

    private static final Instant A = Instant.parse("2027-01-01T00:00:00Z");
    private static final Instant B = Instant.parse("2027-02-01T00:00:00Z");
    private static final Instant C = Instant.parse("2027-03-01T00:00:00Z");
    private static final Instant NOW = Instant.parse("2027-03-10T00:00:00Z");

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
                                    // no period at all / a current period / a trial end only / both
                                    out.add(base.withEnvironment(env));
                                    out.add(base.withEnvironment(env).withDates(A, B, null, null, B));
                                    out.add(base.withEnvironment(env).withDates(null, null, A, null, null));
                                    out.add(base.withEnvironment(env).withDates(B, C, A, null, C));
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
    void everyPaymentKindTimesEverySubscriptionState_neverASilentSuccess_neverAnIllegalEvent() {
        int combos = 0;
        int events = 0;
        int flags = 0;
        for (SubState s : states()) {
            List<Instant> starts = new ArrayList<>(java.util.Arrays.asList(null, A, B, C, Instant.parse("2030-01-01T00:00:00Z")));
            for (String purpose : new String[]{"TRIAL_CONVERSION", "RENEWAL", "RETRY", "UPGRADE", "MANUAL", "CARD_VERIFY"}) {
                for (String kind : new String[]{"tc", "rn", "sb", "up", "mn", "card"}) {
                    for (String env : new String[]{"TEST", "LIVE"}) {
                        for (Instant start : starts) {
                            combos++;
                            SettlementDecision.Result r = SettlementDecision.decide(s, purpose, kind, env, start);
                            String ctx = purpose + "/" + kind + "/" + env + " start=" + start + " into " + s.lifecycle() + "/" + s.payment()
                                    + "/" + s.mode() + " comp=" + s.complimentary() + " env=" + s.environment() + " period=" + s.periodStart() + ".." + s.periodEnd()
                                    + " trial=" + s.trialEndsAt();
                            if (!SettlementDecision.chargeKind(purpose)) {
                                assertThat(r.event()).as(ctx).isNull();
                                assertThat(r.flagReason()).as(ctx).isNull();
                                continue;
                            }
                            assertThat(r.event() != null ^ r.flagReason() != null).as("exactly one of event / flag: " + ctx).isTrue();
                            if (r.event() != null) {
                                events++;
                                BillingEvent e = BillingEvent.of(r.event(), NOW).withPeriod(start, start == null ? null : start.plusSeconds(2_592_000));
                                SubState after = SubscriptionTransitions.apply(s, e); // throws when the table refuses it
                                assertThat(StateInvariants.valid(after)).as(ctx).isTrue();
                            } else {
                                flags++;
                                assertThat(r.flagReason()).as(ctx).isIn(SettlementDecision.ENVIRONMENT_MISMATCH, SettlementDecision.PERIOD_MISMATCH,
                                        SettlementDecision.DUPLICATE_PERIOD, SettlementDecision.STALE_PERIOD, SettlementDecision.STATE_MISMATCH);
                            }
                        }
                    }
                }
            }
        }
        assertThat(combos).isGreaterThan(50_000);
        assertThat(events).isGreaterThan(1000);
        assertThat(flags).isGreaterThan(1000);
    }

    /** PLAN-07a review L3 (R01): a store awaiting its first payment is opened ONLY by its own new-subscription charge (sb). */
    @Test
    void anAwaitingStore_isOpenedOnlyByAnSbCharge_everyOtherChargeKindIsFlagged() {
        for (PaymentStatus p : new PaymentStatus[]{PaymentStatus.NONE, PaymentStatus.PENDING, PaymentStatus.FAILED}) {
            SubState awaiting = SubState.of(LifecycleStatus.AWAITING_PAYMENT, p, AccessState.LOCKED, BillingMode.PAYSTACK, false, false, false)
                    .withEnvironment("TEST");
            assertThat(StateInvariants.valid(awaiting)).isTrue();
            assertThat(SettlementDecision.decide(awaiting, "RENEWAL", "sb", "TEST", A).event())
                    .isEqualTo(com.example.perfume_budget.platform.billing.state.BillingEventType.FIRST_PAYMENT_SUCCEEDED);
            for (String[] pk : new String[][]{{"TRIAL_CONVERSION", "tc"}, {"RENEWAL", "rn"}, {"RETRY", "rn"}, {"RENEWAL", "up"},
                    {"RENEWAL", "mn"}, {"RETRY", "tc"}}) {
                SettlementDecision.Result r = SettlementDecision.decide(awaiting, pk[0], pk[1], "TEST", A);
                assertThat(r.event()).as(pk[0] + "/" + pk[1] + " on " + p).isNull();
                assertThat(r.flagReason()).as(pk[0] + "/" + pk[1] + " on " + p).isEqualTo(SettlementDecision.STATE_MISMATCH);
            }
        }
    }

    @Test
    void theDocumentedCases() {
        SubState active = SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.CURRENT, AccessState.FULL, BillingMode.PAYSTACK, false, false, false)
                .withDates(B, C, null, null, C);
        assertThat(SettlementDecision.decide(active, "RETRY", "rn", "TEST", B).flagReason()).isEqualTo("DUPLICATE_PERIOD");
        assertThat(SettlementDecision.decide(active, "RETRY", "rn", "TEST", A).flagReason()).isEqualTo("STALE_PERIOD");
        SubState pending = SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.PENDING, AccessState.FULL, BillingMode.PAYSTACK, false, false, false)
                .withDates(A, B, null, null, B);
        assertThat(SettlementDecision.decide(pending, "RENEWAL", "rn", "TEST", B).event()).isNotNull();
        assertThat(SettlementDecision.decide(pending, "RENEWAL", "rn", "TEST", A).flagReason()).isEqualTo("PERIOD_MISMATCH");
        SubState pastDueNoPeriod = SubState.of(LifecycleStatus.PAST_DUE, PaymentStatus.FAILED, AccessState.GRACE, BillingMode.PAYSTACK, false, false, false)
                .withDates(null, null, A, null, null);
        assertThat(SettlementDecision.decide(pastDueNoPeriod, "RETRY", "rn", "TEST", C).flagReason()).isEqualTo("PERIOD_MISMATCH");
        assertThat(SettlementDecision.decide(pastDueNoPeriod, "RETRY", "rn", "TEST", A).event()).isNotNull();
    }
}
