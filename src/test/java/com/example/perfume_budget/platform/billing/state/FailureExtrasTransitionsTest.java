package com.example.perfume_budget.platform.billing.state;

import com.example.perfume_budget.entitlement.AccessState;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-04 (billing.md 8.2, 6.2): the grace start and the retry schedule snapshot live exactly while the subscription is PAST_DUE (set by
 * the event that enters it, cleared by every event that leaves it, the schedule also cleared when the grace expires), and the period
 * anchor is set by the events that start a billed term. Pure function, every event type against the states it applies to.
 */
class FailureExtrasTransitionsTest {

    private static final Instant F = Instant.parse("2027-03-15T10:00:00Z");
    private static final Instant PS = Instant.parse("2027-02-15T09:00:00Z");
    private static final Instant PE = Instant.parse("2027-03-15T09:00:00Z");
    private static final List<Instant> SCHEDULE = List.of(F.plusSeconds(86400), F.plusSeconds(3 * 86400), F.plusSeconds(5 * 86400));

    private static SubState active() {
        return SubState.of(LifecycleStatus.ACTIVE, PaymentStatus.PENDING, AccessState.FULL, BillingMode.PAYSTACK, false, false, false)
                .withDates(PS, PE, null, null, PE).withEnvironment("TEST");
    }

    private static SubState failed() {
        return SubscriptionTransitions.apply(active(), BillingEvent.of(BillingEventType.CHARGE_FAILED, F).withGraceEnabled(true)
                .withRetryScheduled(true).withRetrySchedule(SCHEDULE).withGraceEndsAt(F.plusSeconds(7 * 86400)));
    }

    @Test
    void firstFailure_storesTheGraceStartAndTheScheduleSnapshot() {
        SubState s = failed();
        assertThat(s.lifecycle()).isEqualTo(LifecycleStatus.PAST_DUE);
        assertThat(s.graceStartedAt()).isEqualTo(F);
        assertThat(s.retrySchedule()).containsExactlyElementsOf(SCHEDULE);
        assertThat(s.graceEndsAt()).isEqualTo(F.plusSeconds(7 * 86400));
        assertThat(s.nextRetryAt(1)).isEqualTo(SCHEDULE.get(0));
        assertThat(s.nextRetryAt(3)).isEqualTo(SCHEDULE.get(2));
        assertThat(s.nextRetryAt(4)).isNull();
    }

    @Test
    void aRetryFailure_keepsTheSnapshotUntouched() {
        SubState s = SubscriptionTransitions.apply(failed().with(LifecycleStatus.PAST_DUE, PaymentStatus.PENDING, AccessState.GRACE),
                BillingEvent.of(BillingEventType.RETRY_FAILED, F.plusSeconds(86400)).withRetryScheduled(true).withNextBillingAt(SCHEDULE.get(1)));
        assertThat(s.graceStartedAt()).isEqualTo(F);
        assertThat(s.retrySchedule()).containsExactlyElementsOf(SCHEDULE);
        assertThat(s.payment()).isEqualTo(PaymentStatus.RETRYING);
        assertThat(s.nextBillingAt()).isEqualTo(SCHEDULE.get(1));
    }

    @Test
    void aFailedMemberAttemptAfterTheGrace_leavesAccessReadOnly_andPaymentFailed() {
        SubState ro = SubscriptionTransitions.apply(failed(), BillingEvent.of(BillingEventType.GRACE_EXPIRED, F.plusSeconds(7 * 86400)));
        assertThat(ro.access()).isEqualTo(AccessState.READ_ONLY);
        assertThat(ro.retrySchedule()).as("no scheduled attempt survives the grace").isEmpty();
        assertThat(ro.graceStartedAt()).as("the grace start is kept for the reminders and the banner").isEqualTo(F);
        SubState pending = ro.with(LifecycleStatus.PAST_DUE, PaymentStatus.PENDING, AccessState.READ_ONLY);
        SubState after = SubscriptionTransitions.apply(pending, BillingEvent.of(BillingEventType.RETRY_FAILED, F.plusSeconds(8 * 86400)).withRetryScheduled(true));
        assertThat(after.payment()).isEqualTo(PaymentStatus.FAILED);
        assertThat(after.access()).isEqualTo(AccessState.READ_ONLY);
    }

    @Test
    void settlement_clearsTheWholeSnapshot() {
        SubState s = SubscriptionTransitions.apply(failed(), BillingEvent.of(BillingEventType.PAYMENT_SETTLED, F.plusSeconds(86400))
                .withPeriod(PE, PE.plusSeconds(30 * 86400)));
        assertThat(s.lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
        assertThat(s.graceStartedAt()).isNull();
        assertThat(s.retrySchedule()).isEmpty();
        assertThat(s.graceEndsAt()).isNull();
    }

    @Test
    void endingTheSubscription_clearsTheWholeSnapshot() {
        SubState s = SubscriptionTransitions.apply(failed(), BillingEvent.of(BillingEventType.CANCEL_EFFECTIVE, F.plusSeconds(86400)));
        assertThat(s.lifecycle()).isEqualTo(LifecycleStatus.CANCELED);
        assertThat(s.graceStartedAt()).isNull();
        assertThat(s.retrySchedule()).isEmpty();
    }

    @Test
    void graceExpiryOfACancelledSubscription_endsItAndClearsTheSnapshot() {
        SubState s = SubscriptionTransitions.apply(failed().withFlags(true, false, false, BillingMode.PAYSTACK),
                BillingEvent.of(BillingEventType.GRACE_EXPIRED, F.plusSeconds(7 * 86400)));
        assertThat(s.lifecycle()).isEqualTo(LifecycleStatus.CANCELED);
        assertThat(s.graceStartedAt()).isNull();
        assertThat(s.retrySchedule()).isEmpty();
    }

    @Test
    void noCardEntry_storesTheGraceStart_withNoSchedule() {
        SubState manualTrial = SubState.of(LifecycleStatus.TRIALING, PaymentStatus.NONE, AccessState.FULL, BillingMode.MANUAL, false, false, false);
        SubState s = SubscriptionTransitions.apply(manualTrial, BillingEvent.of(BillingEventType.TRIAL_NO_CARD_REACHED, F).withGraceEndsAt(F.plusSeconds(7 * 86400)));
        assertThat(s.graceStartedAt()).isEqualTo(F);
        assertThat(s.retrySchedule()).isEmpty();
    }

    @Test
    void anchor_isSetByTheEventsThatStartABilledTerm_andKeptByRenewals() {
        SubState trialing = SubState.of(LifecycleStatus.TRIALING, PaymentStatus.PENDING, AccessState.FULL, BillingMode.PAYSTACK, false, false, false);
        SubState e2 = SubscriptionTransitions.apply(trialing, BillingEvent.of(BillingEventType.TRIAL_CHARGE_SUCCEEDED, F).withPeriod(PS, PE));
        assertThat(e2.anchorAt()).as("E2: the trial end, the start of the first paid period").isEqualTo(PS);
        SubState e4 = SubscriptionTransitions.apply(e2.with(LifecycleStatus.ACTIVE, PaymentStatus.PENDING, AccessState.FULL),
                BillingEvent.of(BillingEventType.RENEWAL_SUCCEEDED, F).withPeriod(PE, PE.plusSeconds(30 * 86400)));
        assertThat(e4.anchorAt()).as("E4 keeps the anchor: the day of the month never drifts").isEqualTo(PS);
        SubState ended = SubState.of(LifecycleStatus.CANCELED, PaymentStatus.NONE, AccessState.READ_ONLY, BillingMode.PAYSTACK, false, false, false);
        SubState e13 = SubscriptionTransitions.apply(ended, BillingEvent.of(BillingEventType.RESUBSCRIBED, F).withPeriod(F, F.plusSeconds(30 * 86400)));
        assertThat(e13.anchorAt()).as("E13: the payment instant").isEqualTo(F);
        SubState reanchored = SubscriptionTransitions.apply(e4, BillingEvent.of(BillingEventType.PLAN_CHANGED, F).withPlan(9L, BillingInterval.ANNUAL).withAnchorAt(PE));
        assertThat(reanchored.anchorAt()).as("an interval change at the renewal starts a new period grid").isEqualTo(PE);
    }

    @Test
    void noOtherState_everCarriesAGraceSnapshot() {
        for (LifecycleStatus l : LifecycleStatus.values()) {
            if (l == LifecycleStatus.PAST_DUE) {
                continue;
            }
            for (BillingEventType t : List.of(BillingEventType.TRIAL_CHARGE_SUCCEEDED, BillingEventType.RENEWAL_SUCCEEDED, BillingEventType.CANCEL_REQUESTED,
                    BillingEventType.PLAN_CHANGED, BillingEventType.COMPLIMENTARY_GRANTED)) {
                SubState from = SubState.of(l, l == LifecycleStatus.ACTIVE ? PaymentStatus.CURRENT : l == LifecycleStatus.TRIALING ? PaymentStatus.CURRENT : PaymentStatus.NONE,
                        l.ended() ? AccessState.READ_ONLY : AccessState.FULL, BillingMode.PAYSTACK, false, false, false);
                try {
                    SubState r = SubscriptionTransitions.apply(from, BillingEvent.of(t, F).withPeriod(PS, PE));
                    assertThat(r.graceStartedAt()).as(l + " " + t).isNull();
                    assertThat(r.retrySchedule()).as(l + " " + t).isEmpty();
                } catch (IllegalBillingTransitionException expected) {
                    // an illegal pair writes nothing
                }
            }
        }
    }
}
