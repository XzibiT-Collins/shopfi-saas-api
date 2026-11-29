package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.events.PaymentFailed;
import com.example.perfume_budget.platform.billing.events.PaymentSucceeded;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * THE apply path of a VERIFIED charge result (billing.md 12.5, 12.6): the webhook worker and reconciliation both call it
 * with the transaction Paystack itself reported for the reference (never with a payload). In ONE transaction that starts with
 * {@code SELECT ... FOR UPDATE} on the subscription row it checks the field rules, records the payment, advances the
 * subscription through {@link SubscriptionStateService} and publishes the payment event. Idempotent and monotonic: a SUCCESS
 * is terminal and beats a late failure; an event that is illegal for the current state changes no subscription state.
 */
@Service
public class PaymentApplyService {

    public enum Outcome { SUCCEEDED, FAILED, ALREADY_APPLIED, STILL_PENDING, VERIFY_MISMATCH, UNKNOWN_REFERENCE, FOREIGN_REFERENCE }

    private final BillingPaymentRepository payments;
    private final SubscriptionRepository subscriptions;
    private final SubscriptionStateService state;
    private final BillingAuditService audit;
    private final BillingSettingsService settings;
    private final BillingClock clock;
    private final ApplicationEventPublisher events;
    private final MeterRegistry meters;

    public PaymentApplyService(BillingPaymentRepository payments, SubscriptionRepository subscriptions, SubscriptionStateService state,
                               BillingAuditService audit, BillingSettingsService settings, BillingClock clock,
                               ApplicationEventPublisher events, MeterRegistry meters) {
        this.payments = payments;
        this.subscriptions = subscriptions;
        this.state = state;
        this.audit = audit;
        this.settings = settings;
        this.clock = clock;
        this.events = events;
        this.meters = meters;
    }

    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Outcome applyVerifiedCharge(BillingEnvironment env, Transaction tx, BillingActor actor) {
        String reference = tx.reference();
        if (!BillingReferences.hasBillingPrefix(reference)) {
            return Outcome.FOREIGN_REFERENCE; // something else on the same Paystack account
        }
        if (!BillingReferences.matchesEnvironment(reference, env)) {
            audit.write(actor, null, null, "PAYMENT_FLAGGED", reference, "ENVIRONMENT_MISMATCH", null, null);
            meters.counter("shopfi.billing.payment.flagged", "reason", "ENVIRONMENT_MISMATCH").increment();
            return Outcome.VERIFY_MISMATCH;
        }
        Optional<Payment> peek = payments.find(env, reference);
        if (peek.isEmpty()) {
            return Outcome.UNKNOWN_REFERENCE;
        }
        // lock order: the subscription row first, then the payment row (every writer follows it: no deadlock)
        subscriptions.lock(peek.get().tenantId());
        Payment p = payments.lock(env, reference).orElseThrow();

        String mismatch = mismatch(p, tx);
        if (mismatch != null) {
            if (!p.flagged()) {
                payments.flag(p.id(), mismatch);
                Map<String, Object> after = new LinkedHashMap<>();
                after.put("flagReason", mismatch);
                audit.write(actor, p.tenantId(), p.tenantSlug(), "PAYMENT_FLAGGED", reference, mismatch, null, after);
            }
            meters.counter("shopfi.billing.payment.flagged", "reason", mismatch).increment();
            return Outcome.VERIFY_MISMATCH;
        }
        Instant now = clock.now();
        String status = tx.status() == null ? "" : tx.status();
        if (status.equals("success")) {
            if (p.status().equals("SUCCESS")) {
                return Outcome.ALREADY_APPLIED;
            }
            payments.markSuccess(p.id(), tx.id(), tx.paidAt(), now);
            audit.write(actor, p.tenantId(), p.tenantSlug(), "PAYMENT_SUCCEEDED", reference, null,
                    Map.of("status", p.status()), Map.of("status", "SUCCESS"));
            advanceOnSuccess(p, actor, now);
            events.publishEvent(new PaymentSucceeded(p.id(), p.tenantId(), reference, p.purpose(), p.amountPesewas()));
            return Outcome.SUCCEEDED;
        }
        if (status.equals("failed") || status.equals("abandoned") || status.equals("reversed")) {
            if (p.status().equals("SUCCESS") || p.status().equals("FAILED")) {
                return Outcome.ALREADY_APPLIED; // SUCCESS is terminal and beats a late FAILED
            }
            payments.markFailed(p.id(), "DECLINED", now);
            audit.write(actor, p.tenantId(), p.tenantSlug(), "PAYMENT_FAILED", reference, null,
                    Map.of("status", p.status()), Map.of("status", "FAILED"));
            advanceOnFailure(p, actor, now);
            events.publishEvent(new PaymentFailed(p.id(), p.tenantId(), reference, p.purpose(), "DECLINED"));
            return Outcome.FAILED;
        }
        return Outcome.STILL_PENDING; // pending / ongoing at Paystack: the caller retries later
    }

    private static String mismatch(Payment p, Transaction tx) {
        if (tx.amountPesewas() != p.amountPesewas()) {
            return "AMOUNT_MISMATCH";
        }
        if (!"GHS".equals(tx.currency())) {
            return "CURRENCY_MISMATCH";
        }
        if (tx.customerEmail() == null || !tx.customerEmail().equalsIgnoreCase(p.customerEmail())) {
            return "CUSTOMER_MISMATCH";
        }
        return null;
    }

    private void advanceOnSuccess(Payment p, BillingActor actor, Instant now) {
        var sub = subscriptions.find(p.tenantId());
        if (sub.isEmpty()) {
            return;
        }
        SubState s = sub.get();
        BillingEventType type = null;
        String kind = BillingReferences.parse(p.reference()).map(BillingReferences.Parsed::kind).orElse("");
        boolean charge = p.purpose().equals("TRIAL_CONVERSION") || p.purpose().equals("RENEWAL") || p.purpose().equals("RETRY");
        if (charge) { // UPGRADE (BILL-03), CARD_VERIFY and MANUAL carry no lifecycle event here
            if (kind.equals("sb") && (s.lifecycle().ended() || s.mode() == com.example.perfume_budget.platform.billing.state.BillingMode.MANUAL)) {
                type = BillingEventType.RESUBSCRIBED;
            } else if (s.lifecycle() == LifecycleStatus.PAST_DUE) {
                type = BillingEventType.PAYMENT_SETTLED; // a retry, a member retry, or a delayed confirmation of the failed charge
            } else if (s.lifecycle() == LifecycleStatus.TRIALING && p.purpose().equals("TRIAL_CONVERSION")) {
                type = BillingEventType.TRIAL_CHARGE_SUCCEEDED;
            } else if (s.lifecycle() == LifecycleStatus.ACTIVE && s.payment() == PaymentStatus.PENDING) {
                type = BillingEventType.RENEWAL_SUCCEEDED; // a stale success of an old period must not move the period back
            }
        }
        if (type == null) {
            return;
        }
        if (type == BillingEventType.TRIAL_CHARGE_SUCCEEDED || type == BillingEventType.PAYMENT_SETTLED
                || type == BillingEventType.RENEWAL_SUCCEEDED) {
            // A payment may only settle the subscription it belongs to: same environment, and the period BEING BILLED: the first
            // period starts at the trial end, a renewal / retry starts where the current period ends. Otherwise the money is
            // recorded (it was taken) but the payment is flagged and NO state changes.
            String why = null;
            if (s.environment() != null && !s.environment().equals(p.environment().name())) {
                why = "ENVIRONMENT_MISMATCH";
            } else if (type == BillingEventType.TRIAL_CHARGE_SUCCEEDED) {
                if (s.trialEndsAt() != null && p.periodStart() != null && !s.trialEndsAt().equals(p.periodStart())) {
                    why = "PERIOD_MISMATCH";
                }
            } else if (s.periodEnd() != null && !s.periodEnd().equals(p.periodStart())) {
                why = "PERIOD_MISMATCH";
            }
            if (why != null) {
                payments.flag(p.id(), why);
                audit.write(actor, p.tenantId(), p.tenantSlug(), "PAYMENT_FLAGGED", p.reference(), why, null, Map.of("flagReason", why));
                meters.counter("shopfi.billing.payment.flagged", "reason", why).increment();
                return;
            }
        }
        BillingEvent e = BillingEvent.of(type, now).withPeriod(p.periodStart(), p.periodEnd()).withNextBillingAt(p.periodEnd());
        state.submitIfLegal(p.tenantId(), e, actor, p.reference(), null);
    }

    private void advanceOnFailure(Payment p, BillingActor actor, Instant now) {
        var sub = subscriptions.find(p.tenantId());
        if (sub.isEmpty() || !(p.purpose().equals("TRIAL_CONVERSION") || p.purpose().equals("RENEWAL") || p.purpose().equals("RETRY"))) {
            return; // an upgrade charge that fails starts no grace (8.8); card holds belong to the signup
        }
        SubState s = sub.get();
        BillingSettingsData cfg = settings.current();
        BillingEvent e;
        if (s.lifecycle() == LifecycleStatus.TRIALING || s.lifecycle() == LifecycleStatus.ACTIVE) {
            if (s.payment() != PaymentStatus.PENDING) { // only the charge in flight (E3) can fail the subscription; a stale one cannot
                return;
            }
            e = BillingEvent.of(BillingEventType.CHARGE_FAILED, now).withGraceEnabled(FailurePolicy.graceEnabled(cfg))
                    .withRetryScheduled(FailurePolicy.retryScheduled(cfg, p.attemptNo())).withGraceEndsAt(FailurePolicy.graceEnd(cfg, now));
        } else if (s.lifecycle() == LifecycleStatus.PAST_DUE) {
            e = BillingEvent.of(BillingEventType.RETRY_FAILED, now).withRetryScheduled(FailurePolicy.retryScheduled(cfg, p.attemptNo()));
        } else {
            return;
        }
        state.submitIfLegal(p.tenantId(), e, actor, p.reference(), null);
    }
}
