package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * A charge that Paystack never received must not hold the subscription's ONE in-flight slot for ever (billing.md 21 item 23): a payment
 * that is still INITIATED / PENDING, older than {@link #MIN_AGE} and for which {@code verify} has answered "unknown reference" at least
 * {@link #MIN_UNKNOWN_ANSWERS} times, AT LEAST ONE of them after the window ({@link #MIN_LATE_ANSWERS}: Paystack still does not know it
 * after the hour), is released in ONE transaction: the payment becomes FAILED ({@code NOT_RECEIVED}) and what a failed charge of its
 * kind does is done by {@link FailureHandler} (an upgrade puts the in-flight marker back, a trial conversion, renewal or retry enters
 * or continues the failure policy, a new-subscription charge changes nothing), all audited. A refusal or an ambiguity alone never proves
 * failure (item 30): only a 404 counts, a 5xx or a timeout never does. A LATE success of the same reference still settles through the
 * normal apply path (FAILED may move to SUCCESS; the settlement either advances the subscription or flags the payment, item 43).
 *
 * <p>ONE time source: {@code created_at} of a payment and the instant of every counted answer are both written from the
 * {@link BillingClock}, and the window is compared with the same clock. A FLAGGED payment (a verified mismatch, Q-L6) is never counted,
 * never released and never verified again: it was reported, and ops resolves it through its finding.
 */
@Service
@NotPlanGated(reason = "platform-scope billing: master tables only, never a tenant schema or a gated service")
public class UnreceivedChargeRelease {

    public static final Duration MIN_AGE = Duration.ofHours(1);
    public static final int MIN_UNKNOWN_ANSWERS = 2;
    public static final int MIN_LATE_ANSWERS = 1;

    private static final Set<String> RELEASABLE = Set.of("UPGRADE", "TRIAL_CONVERSION", "RENEWAL", "RETRY");

    private final BillingPaymentRepository payments;
    private final SubscriptionRepository subscriptions;
    private final FailureHandler failures;
    private final BillingAuditService audit;
    private final BillingClock clock;
    private final MeterRegistry meters;

    public UnreceivedChargeRelease(BillingPaymentRepository payments, SubscriptionRepository subscriptions, FailureHandler failures,
                                   BillingAuditService audit, BillingClock clock, MeterRegistry meters) {
        this.payments = payments;
        this.subscriptions = subscriptions;
        this.failures = failures;
        this.audit = audit;
        this.clock = clock;
        this.meters = meters;
    }

    /** True for a purpose whose never-received charge can be released (not a card hold, not a manual payment). */
    static boolean releasable(String purpose) {
        return RELEASABLE.contains(purpose);
    }

    /** Records one "unknown reference" answer for an in-flight payment and releases it when the rule is met. @return true when released */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public boolean onUnknownReference(BillingEnvironment env, Payment peek) {
        if (!releasable(peek.purpose())) {
            return false;
        }
        subscriptions.lock(peek.tenantId()); // lock order: the subscription row, then the payment row
        Payment p = payments.lock(env, peek.reference()).orElse(null);
        if (p == null || !p.inFlight() || p.flagged()) { // settled by a webhook since the scan, or reported already: nothing to record
            return false;
        }
        Instant now = clock.now();
        Map<String, Object> at = new LinkedHashMap<>();
        at.put("at", now.toString());
        audit.write(BillingActor.SYSTEM, p.tenantId(), p.tenantSlug(), "PAYMENT_UNCONFIRMED", p.reference(), "verify answered unknown reference", null, at);
        Instant windowEnd = p.createdAt().plus(MIN_AGE);
        long answers = payments.countUnconfirmed(p.reference(), null);
        long late = payments.countUnconfirmed(p.reference(), windowEnd);
        if (!windowEnd.isBefore(now) || answers < MIN_UNKNOWN_ANSWERS || late < MIN_LATE_ANSWERS) {
            return false;
        }
        payments.markFailed(p.id(), "NOT_RECEIVED", now);
        audit.write(BillingActor.SYSTEM, p.tenantId(), p.tenantSlug(), "PAYMENT_FAILED", p.reference(), "NOT_RECEIVED",
                Map.of("status", p.status()), Map.of("status", "FAILED"));
        failures.onChargeFailed(p, BillingActor.SYSTEM, now);
        meters.counter("shopfi.billing.charge.released", "purpose", p.purpose()).increment();
        return true;
    }
}
