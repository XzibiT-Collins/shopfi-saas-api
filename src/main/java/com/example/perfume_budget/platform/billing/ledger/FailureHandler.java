package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a charge that is KNOWN to have failed does to its subscription (billing.md 8, 3.2 E5 / E6), in the caller's transaction
 * (the subscription row is locked by the caller). Called with a VERIFIED decline, a refused-and-unknown charge, or a charge released
 * after Paystack never received it ({@link UnreceivedChargeRelease}); never with an ambiguity.
 * <ul>
 *   <li>UPGRADE: the in-flight marker goes back, NO grace, the plan is untouched (8.8, BR-07);</li>
 *   <li>a new-subscription charge ({@code sb}): no state change, no grace (BR-04, 7.5);</li>
 *   <li>first charge or renewal (attempt 1): E5, grace and the retry schedule snapshot computed from the settings of NOW and stored
 *       with the subscription (8.2), {@code PAYMENT_FAILED} queued;</li>
 *   <li>a retry: E6, the next attempt comes from the STORED schedule (a settings edit does not move it), {@code RETRY_SCHEDULED} queued.</li>
 * </ul>
 */
@Service
@NotPlanGated(reason = "platform-scope billing: master tables only, never a tenant schema or a gated service")
public class FailureHandler {

    private final SubscriptionRepository subscriptions;
    private final SubscriptionStateService state;
    private final BillingPaymentRepository payments;
    private final BillingSettingsService settings;
    private final BillingOutboxService outbox;
    private final NoticeVariables notices;
    private final AuthorizationStore authorizations;
    private final BillingClock clock;

    public FailureHandler(SubscriptionRepository subscriptions, SubscriptionStateService state, BillingPaymentRepository payments,
                          BillingSettingsService settings, BillingOutboxService outbox, NoticeVariables notices,
                          AuthorizationStore authorizations, BillingClock clock) {
        this.subscriptions = subscriptions;
        this.state = state;
        this.payments = payments;
        this.settings = settings;
        this.outbox = outbox;
        this.notices = notices;
        this.authorizations = authorizations;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void onChargeFailed(Payment p, BillingActor actor, Instant now) {
        onChargeFailed(p, actor, now, true);
    }

    /** @param retries false after a flagged (mismatched) charge: the grace runs, but NO retry is ever scheduled for it (Q-L6) */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public void onChargeFailed(Payment p, BillingActor actor, Instant at, boolean retries) {
        Instant now = at.truncatedTo(java.time.temporal.ChronoUnit.SECONDS); // schedules and graces are whole seconds (8.2)
        var sub = subscriptions.find(p.tenantId());
        if (sub.isPresent() && p.purpose().equals("UPGRADE")) {
            if (!payments.otherInFlight(p.tenantId(), p.id())) {
                state.submitIfLegal(p.tenantId(), BillingEvent.of(BillingEventType.CHARGE_RELEASED, now), actor, p.reference(), null);
            }
            return;
        }
        if (sub.isEmpty() || !SettlementDecision.chargeKind(p.purpose())) {
            return; // card holds belong to the signup
        }
        String kind = BillingReferences.parse(p.reference()).map(BillingReferences.Parsed::kind).orElse("");
        SubState s = sub.get();
        if (kind.equals("sb")) {
            // PLAN-07a (7.13): a declined first payment of a store awaiting it keeps the lock (E23), no grace, no retry schedule, no
            // e-mail (the member is on the payment screen). Only the charge in flight can fail it, and only when no other one is.
            if (s.lifecycle() == LifecycleStatus.AWAITING_PAYMENT && s.payment() == PaymentStatus.PENDING
                    && !payments.otherInFlight(p.tenantId(), p.id())) {
                state.submitIfLegal(p.tenantId(), BillingEvent.of(BillingEventType.FIRST_PAYMENT_FAILED, now), actor, p.reference(), null);
            }
            return; // a failed new-subscription charge starts no grace and changes no state (7.5, 8.8)
        }
        BillingSettingsData cfg = settings.current();
        if (s.lifecycle() == LifecycleStatus.TRIALING || s.lifecycle() == LifecycleStatus.ACTIVE) {
            if (s.payment() != PaymentStatus.PENDING) { // only the charge in flight (E3) can fail the subscription; a stale one cannot
                return;
            }
            List<Instant> schedule = retries ? FailurePolicy.schedule(cfg, now) : List.<Instant>of();
            Instant graceEnd = FailurePolicy.graceEnd(cfg, now);
            BillingEvent e = BillingEvent.of(BillingEventType.CHARGE_FAILED, now).withGraceEnabled(FailurePolicy.graceEnabled(cfg))
                    .withRetryScheduled(!schedule.isEmpty()).withRetrySchedule(schedule).withGraceEndsAt(graceEnd)
                    .withNextBillingAt(schedule.isEmpty() ? null : schedule.get(0));
            if (state.submitIfLegal(p.tenantId(), e, actor, p.reference(), null).isPresent()) {
                Map<String, String> vars = dunning(p, graceEnd, schedule.isEmpty() ? null : schedule.get(0));
                outbox.enqueue(NotificationKind.PAYMENT_FAILED, "payment-failed:" + p.id(), p.tenantId(), vars);
                if (graceEnd == null) { // no grace configured: read-only at once
                    outbox.enqueue(NotificationKind.ACCESS_RESTRICTED, "access-restricted:" + p.tenantId() + ":" + now.getEpochSecond(), p.tenantId(), vars);
                }
            }
        } else if (s.lifecycle() == LifecycleStatus.PAST_DUE) {
            boolean more = retries && FailurePolicy.retryLeft(s.retrySchedule().size(), p.attemptNo());
            BillingEvent e = BillingEvent.of(BillingEventType.RETRY_FAILED, now).withRetryScheduled(more).withNextBillingAt(more ? s.nextRetryAt(p.attemptNo()) : null);
            if (state.submitIfLegal(p.tenantId(), e, actor, p.reference(), null).isPresent() && more) {
                Instant next = s.nextRetryAt(p.attemptNo());
                outbox.enqueue(NotificationKind.RETRY_SCHEDULED, "retry-scheduled:" + p.id(), p.tenantId(), dunning(p, s.graceEndsAt(), next));
            }
        }
    }

    /** The allow-listed variables of the dunning mails (16.1): never card data beyond the last four digits. */
    Map<String, String> dunning(Payment p, Instant graceEndsAt, Instant nextRetryAt) {
        Map<String, String> v = new LinkedHashMap<>(notices.shop(p.tenantId()));
        v.put("amount", NoticeVariables.amount(p.amountPesewas()));
        if (graceEndsAt != null) {
            v.put("graceEndsAt", graceEndsAt.toString());
        }
        if (nextRetryAt != null) {
            v.put("nextRetryAt", nextRetryAt.toString());
        }
        authorizations.defaultCard(p.tenantId(), p.environment()).ifPresent(c -> v.put("cardLast4", c.last4()));
        v.put("billingUrl", "/admin/settings/billing");
        return v;
    }
}
