package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * A charge that Paystack never received must not hold the subscription's ONE in-flight slot for ever (billing.md 21 item 23): a payment
 * that is still INITIATED / PENDING, older than {@link #MIN_AGE} and for which {@code verify} has answered "unknown reference" at least
 * {@link #MIN_UNKNOWN_ANSWERS} times (each recorded as a {@code PAYMENT_UNCONFIRMED} audit row by the reconciliation) is released in ONE
 * transaction: the payment becomes FAILED ({@code NOT_RECEIVED}), the subscription's in-flight marker goes back through
 * {@link SubscriptionStateService} (the sole writer) and the release is audited. A refusal or an ambiguity alone never proves failure
 * (item 30), which is why this needs time AND repeated answers. A LATE success of the same reference still settles through the normal
 * apply path (FAILED may move to SUCCESS; the settlement either advances the subscription or flags the payment, item 43).
 *
 * <p>Generic over the charge kind: the release event of each purpose is declared in {@link #releaseEvent}; only UPGRADE is wired today
 * (BILL-04 adds the trial conversion, renewal and retry kinds with their own failure handling).
 */
@Service
@NotPlanGated(reason = "platform-scope billing: master tables only, never a tenant schema or a gated service")
public class UnreceivedChargeRelease {

    public static final Duration MIN_AGE = Duration.ofHours(1);
    public static final int MIN_UNKNOWN_ANSWERS = 2;

    private final BillingPaymentRepository payments;
    private final SubscriptionRepository subscriptions;
    private final SubscriptionStateService state;
    private final BillingAuditService audit;
    private final BillingClock clock;
    private final MeterRegistry meters;

    public UnreceivedChargeRelease(BillingPaymentRepository payments, SubscriptionRepository subscriptions, SubscriptionStateService state,
                                   BillingAuditService audit, BillingClock clock, MeterRegistry meters) {
        this.payments = payments;
        this.subscriptions = subscriptions;
        this.state = state;
        this.audit = audit;
        this.clock = clock;
        this.meters = meters;
    }

    /** The event that puts the subscription back when a charge of this purpose never reached Paystack; null: not releasable (yet). */
    static BillingEventType releaseEvent(String purpose) {
        return purpose.equals("UPGRADE") ? BillingEventType.CHARGE_RELEASED : null;
    }

    /** Records one "unknown reference" answer for an in-flight payment and releases it when the rule is met. @return true when released */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public boolean onUnknownReference(BillingEnvironment env, Payment peek) {
        BillingEventType release = releaseEvent(peek.purpose());
        if (release == null) {
            return false;
        }
        subscriptions.lock(peek.tenantId()); // lock order: the subscription row, then the payment row
        Payment p = payments.lock(env, peek.reference()).orElse(null);
        if (p == null || !p.inFlight()) {
            return false;
        }
        Instant now = clock.now();
        audit.write(BillingActor.SYSTEM, p.tenantId(), p.tenantSlug(), "PAYMENT_UNCONFIRMED", p.reference(), "verify answered unknown reference", null, null);
        long answers = payments.countAudit(p.reference(), "PAYMENT_UNCONFIRMED");
        if (!p.createdAt().plus(MIN_AGE).isBefore(now) || answers < MIN_UNKNOWN_ANSWERS) {
            return false;
        }
        payments.markFailed(p.id(), "NOT_RECEIVED", now);
        state.submitIfLegal(p.tenantId(), BillingEvent.of(release, now), BillingActor.SYSTEM, p.reference(),
                "the charge never reached Paystack: released after " + answers + " unknown-reference answers");
        audit.write(BillingActor.SYSTEM, p.tenantId(), p.tenantSlug(), "PAYMENT_FAILED", p.reference(), "NOT_RECEIVED",
                Map.of("status", p.status()), Map.of("status", "FAILED"));
        meters.counter("shopfi.billing.charge.released", "purpose", p.purpose()).increment();
        return true;
    }
}
