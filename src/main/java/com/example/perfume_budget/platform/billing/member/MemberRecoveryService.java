package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.job.ChargeRunner;
import com.example.perfume_budget.platform.billing.job.RenewalService;
import com.example.perfume_budget.platform.billing.job.TrialEndService;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog;
import com.example.perfume_budget.platform.billing.ledger.BillingReferences;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.member.MemberViews.BillingSummary;
import com.example.perfume_budget.platform.billing.member.MemberViews.PaymentView;
import com.example.perfume_budget.platform.billing.member.MemberViews.RetryPaymentResult;
import com.example.perfume_budget.platform.billing.member.MemberViews.SubscribeResult;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * Member-triggered money recovery (billing.md 7.5, 8.6): {@code retry-payment} (ONE attempt now with the card on file, the next attempt
 * number of the failed period), the immediate attempt after a card update while PAST_DUE, and {@code subscribe} (a NEW subscription
 * after the previous one ended, charged now, no trial). Every charge has its deterministic reference, its row is inserted before
 * Paystack is called, and the outcome comes from {@code verify} only ({@link ChargeRunner}); a decline of a subscribe charge starts no
 * grace (BR-04).
 */
@Service
@NotPlanGated(reason = "member billing: master tables and Paystack only, never plan-gated and answered while READ_ONLY (billing.md 17.2)")
public class MemberRecoveryService {

    private final MemberBillingGate gate;
    private final SubscriptionRepository subscriptions;
    private final RenewalService renewals;
    private final ChargeRunner runner;
    private final BillingPaymentRepository payments;
    private final BillingPlanCatalog catalog;
    private final AuthorizationStore authorizations;
    private final MemberPaymentViews paymentViews;
    private final MemberSummaryService summaries;
    private final BillingClock clock;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final com.example.perfume_budget.platform.billing.state.SubscriptionStateService state;

    public MemberRecoveryService(MemberBillingGate gate, SubscriptionRepository subscriptions, RenewalService renewals, ChargeRunner runner,
                                 BillingPaymentRepository payments, BillingPlanCatalog catalog, AuthorizationStore authorizations,
                                 MemberPaymentViews paymentViews, MemberSummaryService summaries, BillingClock clock, JdbcTemplate jdbc,
                                 PlatformTransactionManager txManager,
                                 com.example.perfume_budget.platform.billing.state.SubscriptionStateService state) {
        this.state = state;
        this.gate = gate;
        this.subscriptions = subscriptions;
        this.renewals = renewals;
        this.runner = runner;
        this.payments = payments;
        this.catalog = catalog;
        this.authorizations = authorizations;
        this.paymentViews = paymentViews;
        this.summaries = summaries;
        this.clock = clock;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
    }

    // ------------------------------------------------------------------------------------------------ retry-payment

    /** {@code POST /retry-payment}: 202 with the attempt; 409 PAYMENT_PENDING / CARD_REQUIRED / CHANGE_NOT_ALLOWED NOTHING_DUE. */
    public RetryPaymentResult retryNow(MemberCaller.Caller caller) {
        BillingSettingsData cfg = gate.require();
        long tenantId = caller.tenantId();
        SubState sub = subscriptions.find(tenantId).orElseThrow(() -> BillingErrors.changeNotAllowed("NOTHING_DUE"));
        if (sub.lifecycle() != LifecycleStatus.PAST_DUE) {
            throw BillingErrors.changeNotAllowed("NOTHING_DUE");
        }
        BillingEnvironment env = sub.environment() != null ? BillingEnvironment.valueOf(sub.environment()) : cfg.activeEnvironment();
        if (authorizations.chargeToken(tenantId, env).isEmpty()) {
            throw BillingErrors.cardRequired();
        }
        Payment attempt = startAttempt(tenantId, cfg);
        if (attempt == null) {
            throw BillingErrors.changeNotAllowed("NOTHING_DUE");
        }
        runner.run(attempt, true);
        return new RetryPaymentResult(view(tenantId, attempt), summaries.full(tenantId));
    }

    /**
     * After a card verify while PAST_DUE (8.6): ONE immediate attempt with the NEW card, as the next attempt number. @return the attempt's
     * view, or null when nothing could start (not past due, a charge in flight, a flagged charge, no usable card)
     */
    public PaymentView attemptAfterCardUpdate(MemberCaller.Caller caller, BillingSettingsData cfg) {
        Payment attempt = startAttempt(caller.tenantId(), cfg);
        if (attempt == null) {
            return null;
        }
        runner.run(attempt, true);
        return view(caller.tenantId(), attempt);
    }

    private Payment startAttempt(long tenantId, BillingSettingsData cfg) {
        RenewalService.Started started = renewals.startMemberAttempt(tenantId, clock.now(), cfg);
        if (started.payment() != null) {
            return started.payment();
        }
        if ("PAYMENT_UNDER_REVIEW".equals(started.refusal())) {
            throw BillingErrors.paymentUnderReview(started.blockingPaymentId());
        }
        if ("PAYMENT_PENDING".equals(started.refusal())) {
            throw BillingErrors.paymentPending(started.blockingPaymentId(), payments);
        }
        return null;
    }

    /** True when a card verify must be refused because a charge is already in flight for a PAST_DUE subscription (409 PAYMENT_PENDING). */
    public Long inFlightWhilePastDue(long tenantId) {
        Optional<SubState> sub = subscriptions.find(tenantId);
        if (sub.isEmpty() || sub.get().lifecycle() != LifecycleStatus.PAST_DUE) {
            return null;
        }
        return payments.inFlightId(tenantId).orElse(null);
    }

    // ------------------------------------------------------------------------------------------------ subscribe

    /** {@code POST /subscribe} (7.5). The caller maps {@code outcome} to 200 / 202; a decline is {@code 409 PAYMENT_FAILED}. */
    public SubscribeResult subscribe(MemberCaller.Caller caller, long planId, BillingInterval interval) {
        BillingSettingsData cfg = gate.require();
        long tenantId = caller.tenantId();
        Payment inserted = tx.execute(s -> {
            SubState sub = subscriptions.lock(tenantId).orElse(null);
            boolean allowed = sub != null && (sub.lifecycle().ended()
                    || (sub.mode() == BillingMode.MANUAL && sub.lifecycle() == LifecycleStatus.ACTIVE && !sub.complimentary()));
            if (!allowed) {
                throw BillingErrors.alreadySubscribed();
            }
            BillingEnvironment env = cfg.activeEnvironment();
            if (authorizations.chargeToken(tenantId, env).isEmpty()) {
                throw BillingErrors.cardRequired();
            }
            var plan = catalog.find(planId).filter(p -> p.active() && p.isPublic()).orElseThrow(() -> BillingErrors.changeNotAllowed("PLAN_NOT_PURCHASABLE"));
            Optional<Long> inFlight = payments.inFlightId(tenantId);
            if (inFlight.isPresent()) {
                throw BillingErrors.paymentPending(inFlight.get(), payments);
            }
            long price = plan.price(interval);
            if (price <= 0) { // the free plan: nothing to charge, no card needed to run it; refused here (a paid subscription is what subscribe starts)
                throw BillingErrors.changeNotAllowed("PLAN_NOT_PURCHASABLE");
            }
            long amount = TrialEndService.withTax(price, cfg);
            if (amount > com.example.perfume_budget.platform.billing.member.ChangeMath.MAX_CHARGE_PESEWAS) {
                throw BillingErrors.changeNotAllowed("PLAN_NOT_PURCHASABLE");
            }
            int[] ref = payments.nextSubscribeReference(tenantId, env);
            String reference = BillingReferences.charge(env, tenantId, "sb", ref[0], ref[1]);
            Instant now = clock.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
            Map<String, Object> t = jdbc.queryForMap("SELECT slug, owner_email FROM master.tenants WHERE id = ?", tenantId);
            long id;
            try {
                id = payments.insertInitiated(tenantId, (String) t.get("slug"), (String) t.get("owner_email"), env, reference, "RENEWAL", amount,
                        ref[1], (String) t.get("owner_email"), now, TrialEndService.addInterval(now, interval), catalog.snapshot(planId, interval, price));
            } catch (DuplicateKeyException e) {
                throw BillingErrors.paymentPending(null);
            }
            payments.markPending(id);
            return payments.findById(id).orElseThrow();
        });
        ChargeRunner.Outcome outcome = runner.run(inserted, true);
        PaymentView view = view(tenantId, inserted);
        switch (outcome) {
            case SUCCEEDED:
                return new SubscribeResult("APPLIED", view, summaries.full(tenantId));
            case FAILED:
            case MISMATCH:
                throw BillingErrors.paymentFailed(view == null ? Map.of() : view);
            default:
                return new SubscribeResult("PAYMENT_PENDING", view, summaries.full(tenantId));
        }
    }

    // ------------------------------------------------------------------------------------------------ first payment (PLAN-07a)

    /**
     * {@code POST /first-payment} (billing.md 7.13): the member pays to open a store that was created without a free trial
     * (AWAITING_PAYMENT / LOCKED). ONE charge of the subscription's locked price (plus tax in exclusive mode) for its interval, with
     * the card on file, as a new-subscription charge {@code sb-<generation>-<attempt>} (purpose RENEWAL; the period is
     * {@code [attempt instant, + 1 interval)}). The row is inserted and E22 (payment PENDING) recorded BEFORE Paystack is called; the
     * outcome comes from {@code verify} only. Success: E24 (ACTIVE / FULL, the lock is gone at once); a decline: E23 (still LOCKED, no
     * grace) and {@code 409 PAYMENT_FAILED}; unknown: {@code PAYMENT_PENDING}. Never a second attempt while one is in flight (also a
     * flagged one: {@code 409 PAYMENT_PENDING} reason PAYMENT_UNDER_REVIEW), never anything once the store is open. PLAN-08c: a store
     * that cannot be paid now (lockReason ACTIVATION_REQUIRED or PAYMENTS_UNAVAILABLE) is {@code 409 BILLING_NOT_CONFIGURED}. PLAN-08g: a
     * MANUAL store is paid the same way (E19 converts it to PAYSTACK first, in the same transaction).
     */
    public SubscribeResult firstPayment(MemberCaller.Caller caller) {
        BillingSettingsData cfg = gate.require();
        long tenantId = caller.tenantId();
        Payment inserted = tx.execute(s -> {
            SubState sub = subscriptions.lock(tenantId).orElse(null);
            if (sub == null || sub.lifecycle() != LifecycleStatus.AWAITING_PAYMENT) {
                throw BillingErrors.changeNotAllowed("NOTHING_DUE");
            }
            // PLAN-08g (billing.md 7.13.3): a MANUAL store (created without the card step) is payable too: gate.require() above already
            // refused billing off / keys not verified (409 BILLING_NOT_CONFIGURED); its card lives in the ACTIVE environment
            boolean manual = sub.mode() != BillingMode.PAYSTACK;
            BillingEnvironment env = !manual && sub.environment() != null ? BillingEnvironment.valueOf(sub.environment()) : cfg.activeEnvironment();
            Optional<Long> inFlight = payments.inFlightId(tenantId);
            if (inFlight.isPresent()) {
                throw BillingErrors.paymentPending(inFlight.get(), payments);
            }
            if (authorizations.chargeToken(tenantId, env).isEmpty()) {
                throw BillingErrors.cardRequired();
            }
            long price = sub.lockedPricePesewas() == null ? 0 : sub.lockedPricePesewas();
            if (price <= 0) {
                throw BillingErrors.changeNotAllowed("NOTHING_DUE");
            }
            long amount = TrialEndService.withTax(price, cfg);
            if (amount > ChangeMath.MAX_CHARGE_PESEWAS) { // the same cap as subscribe (PLAN-07a review L2)
                throw BillingErrors.changeNotAllowed("PLAN_NOT_PURCHASABLE");
            }
            if (manual) { // E19 under the same row lock, before the payment row: PAYSTACK in the active environment, locked price kept
                state.submit(tenantId, com.example.perfume_budget.platform.billing.state.BillingEvent.of(
                        com.example.perfume_budget.platform.billing.state.BillingEventType.CARD_ATTACHED, clock.now()).withEnvironment(env.name()),
                        caller.actor(), null, "PLAN-08g: first payment of a MANUAL store, converted to PAYSTACK mode");
            }
            int[] ref = payments.nextSubscribeReference(tenantId, env);
            String reference = BillingReferences.charge(env, tenantId, "sb", ref[0], ref[1]);
            Instant now = clock.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
            Map<String, Object> t = jdbc.queryForMap("SELECT slug, owner_email FROM master.tenants WHERE id = ?", tenantId);
            long id;
            try {
                id = payments.insertInitiated(tenantId, (String) t.get("slug"), (String) t.get("owner_email"), env, reference, "RENEWAL", amount,
                        ref[1], (String) t.get("owner_email"), now, TrialEndService.addInterval(now, sub.interval()),
                        catalog.snapshot(sub.planId(), sub.interval(), price));
            } catch (DuplicateKeyException e) {
                throw BillingErrors.paymentPending(null);
            }
            payments.markPending(id);
            state.submit(tenantId, com.example.perfume_budget.platform.billing.state.BillingEvent.of(
                    com.example.perfume_budget.platform.billing.state.BillingEventType.FIRST_PAYMENT_STARTED, now), caller.actor(), reference, null);
            return payments.findById(id).orElseThrow();
        });
        ChargeRunner.Outcome outcome = runner.run(inserted, true);
        PaymentView view = view(tenantId, inserted);
        switch (outcome) {
            case SUCCEEDED:
                return new SubscribeResult("APPLIED", view, summaries.full(tenantId));
            case FAILED:
                throw BillingErrors.firstPaymentFailed(view == null ? Map.of() : view);
            case MISMATCH: // verified but flagged (11.6.1): under review, released by ops only; the summary shows PAYMENT_UNDER_REVIEW
                return new SubscribeResult("PAYMENT_PENDING", view, summaries.full(tenantId));
            default:
                return new SubscribeResult("PAYMENT_PENDING", view, summaries.full(tenantId));
        }
    }

    private PaymentView view(long tenantId, Payment pay) {
        return paymentViews.view(tenantId, pay.id()).orElse(null);
    }
}
