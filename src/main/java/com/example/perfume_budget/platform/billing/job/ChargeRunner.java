package com.example.perfume_budget.platform.billing.job;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.FailureHandler;
import com.example.perfume_budget.platform.billing.ledger.FindingService;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.ledger.PaymentApplyService;
import com.example.perfume_budget.platform.billing.ledger.UnreceivedChargeRelease;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.ChargeCommand;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction;
import com.example.perfume_budget.platform.billing.paystack.PaystackPlatformClient;
import com.example.perfume_budget.platform.billing.paystack.PaystackResult;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;

/**
 * Sends and resolves ONE charge attempt whose payment row already exists (inserted INITIATED / PENDING and committed BEFORE this
 * runs, with its deterministic reference: S4). Used by the renewal, the retry, the member "retry now" and the new-subscription charge.
 * Runs outside any transaction; every database step is its own short transaction.
 *
 * <p>Rules (billing.md 8.4, 21 items 4, 30, 39, 43):
 * <ul>
 *   <li>the outcome is decided by {@code verify} only. A refusal, a timeout, a 5xx, an open circuit or a full bulkhead NEVER proves a
 *       failure and never aborts the attempt: the row stays PENDING and the next round resolves it;</li>
 *   <li>a reference Paystack has never heard of (a crash before the call, a connect failure) is sent AGAIN with the SAME reference at most
 *       once per call: the reference is Paystack's idempotency key, so one attempt can never charge twice. Every "unknown" answer is
 *       counted toward {@link UnreceivedChargeRelease};</li>
 *   <li>refused AND unknown to Paystack = the charge never existed: failed through the apply path;</li>
 *   <li>a FLAGGED payment is never sent, verified or retried (Q-L6);</li>
 *   <li>OUR key rejected or missing is a platform fault: nothing fails, the member keeps access (Option A, 20.6).</li>
 * </ul>
 */
@Service
@NotPlanGated(reason = "platform-scope billing job: master tables and Paystack only, never a tenant schema or a gated service")
public class ChargeRunner {

    public enum Outcome { SUCCEEDED, FAILED, PENDING, MISMATCH, HELD }

    private final AuthorizationStore authorizations;
    private final PaystackPlatformClient paystack;
    private final PaymentApplyService paymentApply;
    private final UnreceivedChargeRelease unreceived;
    private final BillingPaymentRepository payments;
    private final SubscriptionRepository subscriptions;
    private final FindingService findings;
    private final FailureHandler failures;
    private final BillingClock clock;
    private final MeterRegistry meters;
    private final TransactionTemplate tx;

    public ChargeRunner(AuthorizationStore authorizations, PaystackPlatformClient paystack, PaymentApplyService paymentApply,
                        UnreceivedChargeRelease unreceived, BillingPaymentRepository payments, SubscriptionRepository subscriptions,
                        FindingService findings, FailureHandler failures, BillingClock clock, MeterRegistry meters,
                        PlatformTransactionManager txManager) {
        this.authorizations = authorizations;
        this.paystack = paystack;
        this.paymentApply = paymentApply;
        this.unreceived = unreceived;
        this.payments = payments;
        this.subscriptions = subscriptions;
        this.findings = findings;
        this.failures = failures;
        this.clock = clock;
        this.meters = meters;
        this.tx = new TransactionTemplate(txManager);
    }

    /**
     * @param send true for an attempt whose row was just inserted (the charge has not been sent yet); false for a row found in flight
     *             (resolved with {@code verify} first, sent again only when Paystack has never heard of the reference)
     */
    public Outcome run(Payment pay, boolean send) {
        return resolve(pay, send, !send);
    }

    private Outcome resolve(Payment pay, boolean send, boolean allowResend) {
        BillingEnvironment env = pay.environment();
        Payment fresh = payments.findById(pay.id()).orElse(pay);
        if (fresh.flagged()) {
            return Outcome.HELD; // a reported mismatch: never sent, re-sent or re-verified (Q-L6); ops resolves it through the finding
        }
        if (!fresh.inFlight()) {
            return fresh.status().equals("SUCCESS") ? Outcome.SUCCEEDED : Outcome.FAILED;
        }
        boolean sent = false;
        boolean refused = false;
        if (send) {
            sent = true;
            PaystackResult<Transaction> r = sendCharge(env, pay);
            if (r instanceof PaystackResult.KeyRejected<Transaction> || r instanceof PaystackResult.NotConfigured<Transaction>) {
                return Outcome.PENDING; // OUR key is wrong: a platform fault (health handles it), the payment stays PENDING
            }
            refused = r instanceof PaystackResult.Rejected<Transaction>;
        }
        PaystackResult<Transaction> v = paystack.verify(env, pay.reference());
        if (v instanceof PaystackResult.Ok<Transaction> ok && ok.value() != null) {
            return applyVerified(env, pay, ok.value());
        }
        if (v instanceof PaystackResult.Rejected<Transaction> rej && rej.httpStatus() == 404) {
            if (refused) { // refused AND unknown to Paystack: the charge never existed (item 30)
                tx.executeWithoutResult(s -> paymentApply.applyRejectedCharge(env, pay.reference(), BillingActor.SYSTEM));
                return Outcome.FAILED;
            }
            if (Boolean.TRUE.equals(tx.execute(s -> unreceived.onUnknownReference(env, pay)))) {
                return Outcome.FAILED; // never received: released after the window and repeated answers
            }
            if (!sent && allowResend) { // a crash before the call, or an outage: the same reference is Paystack's idempotency key
                return resolve(pay, true, false);
            }
        }
        meters.counter("shopfi.billing.charge.unresolved").increment();
        return Outcome.PENDING;
    }

    private PaystackResult<Transaction> sendCharge(BillingEnvironment env, Payment pay) {
        Optional<AuthorizationStore.ChargeToken> token = authorizations.chargeToken(pay.tenantId(), env);
        if (token.isEmpty()) {
            return new PaystackResult.Rejected<>(0); // no usable card: verified below like any refusal (a Rejected is never proof)
        }
        return paystack.chargeAuthorization(env, new ChargeCommand(pay.customerEmail(), pay.amountPesewas(), token.get().chargeCode(), pay.reference()));
    }

    private Outcome applyVerified(BillingEnvironment env, Payment pay, Transaction t) {
        PaymentApplyService.Outcome o = tx.execute(s -> paymentApply.applyVerifiedCharge(env, t, BillingActor.SYSTEM));
        if (o == PaymentApplyService.Outcome.VERIFY_MISMATCH) {
            return mismatched(env, pay, t);
        }
        if (o == null) {
            return Outcome.PENDING;
        }
        return switch (o) {
            case SUCCEEDED, ALREADY_APPLIED -> "success".equals(t.status()) ? Outcome.SUCCEEDED : Outcome.FAILED;
            case FAILED -> Outcome.FAILED;
            default -> Outcome.PENDING;
        };
    }

    /**
     * The verified answer disagrees with our row (amount, currency, customer, environment): the payment was flagged by the apply path, a
     * STATUS_MISMATCH finding goes to ops, and the subscription follows the failure policy WITHOUT any retry of this charge (Q-L6), so it
     * can neither stay in flight for ever nor be verified again every round. The row itself stays flagged for ops.
     */
    private Outcome mismatched(BillingEnvironment env, Payment pay, Transaction t) {
        tx.executeWithoutResult(s -> payments.find(env, pay.reference()).ifPresent(p -> {
            subscriptions.lock(p.tenantId());
            findings.raise(env, "STATUS_MISMATCH", p.reference(), "verify-mismatch", p.tenantId(), p.tenantSlug(), p.status(),
                    p.amountPesewas(), t.status(), t.amountPesewas(), null);
            failures.onChargeFailed(p, BillingActor.SYSTEM, clock.now(), false);
        }));
        meters.counter("shopfi.billing.charge.verify-mismatch").increment();
        return Outcome.MISMATCH;
    }
}
