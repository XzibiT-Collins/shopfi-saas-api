package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.member.MemberViews.BillingSummary;
import com.example.perfume_budget.platform.billing.member.MemberViews.CancelResult;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Cancel and reactivate by the tenant owner (billing.md 7.3, 7.4, FR-19, FR-20, BR-05). Cancelling schedules NON-RENEWAL: it sets
 * {@code cancelAtPeriodEnd} (E9), refunds nothing, changes neither access nor payment now and clears a pending plan change; the
 * response states the effective date (the trial end while TRIALING, the period end while ACTIVE, the grace end while PAST_DUE, O25).
 * Reactivating before the end clears the flag (E10) and keeps the same authorization; after the end it is {@code 409 USE_SUBSCRIBE}.
 * Both are idempotent (a repeat changes nothing and writes no second audit row or e-mail) and audited with the reason and the ADMIN
 * user id, in the same transaction as the state change (SubscriptionStateService is the only writer).
 */
@Service
@NotPlanGated(reason = "member billing: master tables only, never plan-gated and answered while READ_ONLY (billing.md 17.2)")
public class MemberLifecycleService {

    private final SubscriptionRepository subscriptions;
    private final SubscriptionStateService state;
    private final MemberBillingGate gate;
    private final MemberSummaryService summaries;
    private final BillingOutboxService outbox;
    private final NoticeVariables notices;
    private final BillingClock clock;

    public MemberLifecycleService(SubscriptionRepository subscriptions, SubscriptionStateService state, MemberBillingGate gate,
                                  MemberSummaryService summaries, BillingOutboxService outbox, NoticeVariables notices, BillingClock clock) {
        this.subscriptions = subscriptions;
        this.state = state;
        this.gate = gate;
        this.summaries = summaries;
        this.outbox = outbox;
        this.notices = notices;
        this.clock = clock;
    }

    @Transactional(rollbackFor = Exception.class)
    public CancelResult cancel(MemberCaller.Caller caller, String reason) {
        gate.require();
        long tenantId = caller.tenantId();
        SubState sub = subscriptions.lock(tenantId).orElseThrow(() -> BillingErrors.changeNotAllowed("MANUAL_MODE"));
        requireBilled(sub);
        Instant now = clock.now();
        if (!sub.cancelAtPeriodEnd()) {
            SubscriptionStateService.Applied a = state.submit(tenantId, BillingEvent.of(BillingEventType.CANCEL_REQUESTED, now), caller.actor(),
                    null, reason);
            Map<String, String> vars = new LinkedHashMap<>(notices.shop(tenantId));
            vars.put("effectiveAt", String.valueOf(MemberSummaryService.cancelEffectiveAt(a.after())));
            outbox.enqueue(NotificationKind.CANCELLATION_SCHEDULED, "cancellation-scheduled:" + tenantId + ":" + a.after().version(), tenantId, vars);
        }
        BillingSummary summary = summaries.build(tenantId, now);
        Instant effective = summary.cancelEffectiveAt() != null ? summary.cancelEffectiveAt() : now.truncatedTo(ChronoUnit.SECONDS);
        return new CancelResult(effective, summary);
    }

    @Transactional(rollbackFor = Exception.class)
    public BillingSummary reactivate(MemberCaller.Caller caller) {
        gate.require();
        long tenantId = caller.tenantId();
        SubState sub = subscriptions.lock(tenantId).orElseThrow(() -> BillingErrors.changeNotAllowed("MANUAL_MODE"));
        if (sub.lifecycle().ended()) {
            throw BillingErrors.useSubscribe();
        }
        requireBilled(sub);
        Instant now = clock.now();
        if (sub.cancelAtPeriodEnd()) {
            SubscriptionStateService.Applied a = state.submit(tenantId, BillingEvent.of(BillingEventType.CANCEL_REVERSED, now), caller.actor(), null,
                    "reactivated before the end");
            Map<String, String> vars = new LinkedHashMap<>(notices.shop(tenantId));
            vars.put("planName", planName(sub));
            outbox.enqueue(NotificationKind.CANCELLATION_REVERSED, "cancellation-reversed:" + tenantId + ":" + a.after().version(), tenantId, vars);
        }
        return summaries.build(tenantId, now);
    }

    private String planName(SubState sub) {
        return summaries.planName(sub.planId());
    }

    /** A MANUAL tenant is not billed (nothing to cancel), a complimentary plan is ended by the platform, an ended one cannot be cancelled. */
    private static void requireBilled(SubState sub) {
        if (sub.mode() != BillingMode.PAYSTACK) {
            throw BillingErrors.changeNotAllowed("MANUAL_MODE");
        }
        if (sub.complimentary()) {
            throw BillingErrors.changeNotAllowed("COMPLIMENTARY");
        }
        if (sub.lifecycle() == LifecycleStatus.CANCELED || sub.lifecycle() == LifecycleStatus.EXPIRED) {
            throw BillingErrors.changeNotAllowed("ENDED");
        }
        if (sub.lifecycle() == LifecycleStatus.AWAITING_PAYMENT) {
            throw BillingErrors.changeNotAllowed("NOT_ACTIVE"); // PLAN-07a: nothing runs yet, so nothing to cancel (7.13)
        }
    }
}
