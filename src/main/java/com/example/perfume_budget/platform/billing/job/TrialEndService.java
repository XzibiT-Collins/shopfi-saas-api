package com.example.perfume_budget.platform.billing.job;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.card.Money;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingReferences;
import com.example.perfume_budget.platform.billing.ledger.FailurePolicy;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.ledger.PaymentApplyService;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.ChargeCommand;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction;
import com.example.perfume_budget.platform.billing.paystack.PaystackPlatformClient;
import com.example.perfume_budget.platform.billing.paystack.PaystackResult;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The trial-end job of the billing round (billing.md 7.2, 7.3, 7.12, 8.7). For one TRIALING subscription whose trial ended:
 * <ul>
 *   <li>{@code PAYSTACK}, cancel requested: E11 (CANCELED, READ_ONLY) and the TRIAL_ENDED notice, no charge (D5);</li>
 *   <li>{@code PAYSTACK}: the first charge. The payment row (deterministic reference {@code sub-<env>-<tenantId>-tc-0-1}, target
 *       period fixed) is inserted BEFORE Paystack is called (E3, committed), then {@code charge_authorization}, then
 *       {@code verify}; only a VERIFIED answer settles (success E2, failure E5 through the minimal {@link FailurePolicy}).
 *       A timeout, an outage or a crash leaves the row PENDING: the next round resolves it with {@code verify} and, only when
 *       Paystack has never heard of the reference, sends the SAME reference again (Paystack's idempotency key), so one
 *       subscription period can never be charged twice. A refused charge (for example a duplicate reference) is verified
 *       before the payment is marked FAILED;</li>
 *   <li>{@code MANUAL} (existing tenants, O4): never charged; the trial's end enters the failure policy with reason NO_CARD (E20:
 *       grace and reminders, zero charge attempts).</li>
 * </ul>
 * One transaction per row under {@code FOR UPDATE SKIP LOCKED}; the Paystack calls happen outside any transaction.
 */
@Service
@NotPlanGated(reason = "platform-scope billing job: master tables and Paystack only, never a tenant schema or a gated service")
public class TrialEndService {

    private static final Logger log = LoggerFactory.getLogger(TrialEndService.class);

    public enum Result { CHARGED, FAILED, STILL_PENDING, CANCELED, NO_CARD_GRACE, SKIPPED }

    private record Prepared(Result early, Payment payment, boolean charge, String environment, long tenantId) {
    }

    private final SubscriptionRepository subscriptions;
    private final BillingPaymentRepository payments;
    private final AuthorizationStore authorizations;
    private final SubscriptionStateService state;
    private final PaystackPlatformClient paystack;
    private final PaymentApplyService paymentApply;
    private final BillingOutboxService outbox;
    private final BillingClock clock;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final com.example.perfume_budget.platform.billing.ledger.FindingService findings;
    private final TransactionTemplate tx;
    private final com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog planCatalog;

    public TrialEndService(SubscriptionRepository subscriptions, BillingPaymentRepository payments, AuthorizationStore authorizations,
                           SubscriptionStateService state, PaystackPlatformClient paystack, PaymentApplyService paymentApply,
                           BillingOutboxService outbox, BillingClock clock, JdbcTemplate jdbc, MeterRegistry meters,
                           PlatformTransactionManager txManager, com.example.perfume_budget.platform.billing.ledger.FindingService findings,
                           com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog planCatalog) {
        this.planCatalog = planCatalog;
        this.findings = findings;
        this.subscriptions = subscriptions;
        this.payments = payments;
        this.authorizations = authorizations;
        this.state = state;
        this.paystack = paystack;
        this.paymentApply = paymentApply;
        this.outbox = outbox;
        this.clock = clock;
        this.jdbc = jdbc;
        this.meters = meters;
        this.tx = new TransactionTemplate(txManager);
    }

    /** Tenants whose trial ended and that are still TRIALING (a trial ending exactly now is due), oldest first. */
    public List<Long> due(Instant now, BillingEnvironment activeEnvironment, int limit) {
        return jdbc.queryForList("SELECT tenant_id FROM master.tenant_subscriptions WHERE lifecycle_status = 'TRIALING' AND NOT complimentary "
                + "AND trial_ends_at IS NOT NULL AND trial_ends_at <= ? AND (billing_mode = 'MANUAL' OR environment = ?) "
                + "ORDER BY trial_ends_at, tenant_id LIMIT ?", Long.class, Timestamp.from(now), activeEnvironment.name(), limit);
    }

    public Result process(long tenantId, Instant now, BillingSettingsData cfg) {
        Prepared p = tx.execute(s -> prepare(tenantId, now, cfg));
        if (p == null) {
            return Result.SKIPPED;
        }
        if (p.early() != null) {
            return p.early();
        }
        return resolve(p, cfg, true);
    }

    // ------------------------------------------------------------------------------------------------ transaction 1

    private Prepared prepare(long tenantId, Instant now, BillingSettingsData cfg) {
        SubState s = subscriptions.lockSkipLocked(tenantId).orElse(null);
        if (s == null || s.lifecycle() != LifecycleStatus.TRIALING || s.complimentary() || s.trialEndsAt() == null
                || s.trialEndsAt().isAfter(now)) {
            return null;
        }
        if (s.mode() == BillingMode.MANUAL) {
            return new Prepared(manualTrialEnded(s, now, cfg), null, false, null, tenantId);
        }
        BillingEnvironment env = BillingEnvironment.valueOf(s.environment());
        if (s.cancelAtPeriodEnd()) {
            state.submit(tenantId, BillingEvent.of(BillingEventType.CANCEL_EFFECTIVE, now), BillingActor.SYSTEM, null, "trial ended, cancellation");
            enqueueTrialEnded(tenantId, s.trialEndsAt());
            return new Prepared(Result.CANCELED, null, false, null, tenantId);
        }
        String reference = "sub-" + BillingReferences.letter(env) + "-" + tenantId + "-tc-0-1";
        Optional<Payment> existing = payments.find(env, reference);
        if (existing.isPresent()) {
            Payment p = existing.get();
            return p.inFlight() ? new Prepared(null, p, false, env.name(), tenantId) : null; // SUCCESS / FAILED: the state machine owns it
        }
        long price = s.lockedPricePesewas() == null ? 0 : s.lockedPricePesewas();
        Instant periodEnd = addInterval(s.trialEndsAt(), s.interval());
        if (price <= 0) { // a free plan: nothing to charge, the first period simply starts (E2) at the trial end
            state.submit(tenantId, BillingEvent.of(BillingEventType.TRIAL_CHARGE_SUCCEEDED, now).withPeriod(s.trialEndsAt(), periodEnd)
                    .withNextBillingAt(periodEnd), BillingActor.SYSTEM, null, "free plan, no charge");
            return new Prepared(Result.CHARGED, null, false, null, tenantId);
        }
        if (authorizations.chargeToken(tenantId, env).isEmpty()) {
            meters.counter("shopfi.billing.charge.no-card").increment(); // a PAYSTACK subscription always has a card: alert
            log.error("Subscription {} is due with no usable card authorization", tenantId);
            return new Prepared(Result.SKIPPED, null, false, null, tenantId);
        }
        Map<String, Object> t = jdbc.queryForMap("SELECT slug, owner_email FROM master.tenants WHERE id = ?", tenantId);
        long amount = withTax(price, cfg);
        long id = payments.insertInitiated(tenantId, (String) t.get("slug"), (String) t.get("owner_email"), env, reference,
                "TRIAL_CONVERSION", amount, 1, (String) t.get("owner_email"), s.trialEndsAt(), periodEnd,
                planCatalog.snapshot(s.planId(), s.interval(), price));
        state.submit(tenantId, BillingEvent.of(BillingEventType.CHARGE_STARTED, now), BillingActor.SYSTEM, reference, null);
        payments.markPending(id);
        return new Prepared(null, payments.findById(id).orElseThrow(), true, env.name(), tenantId);
    }

    private Result manualTrialEnded(SubState s, Instant now, BillingSettingsData cfg) {
        Instant graceEnd = FailurePolicy.graceEnd(cfg, now);
        state.submit(s.tenantId(), BillingEvent.of(BillingEventType.TRIAL_NO_CARD_REACHED, now).withGraceEndsAt(graceEnd), BillingActor.SYSTEM,
                null, "trial ended without a card");
        enqueueTrialEnded(s.tenantId(), s.trialEndsAt());
        Map<String, String> vars = new LinkedHashMap<>(shop(s.tenantId()));
        if (graceEnd != null) {
            vars.put("graceEndsAt", graceEnd.toString());
        }
        outbox.enqueue(NotificationKind.GRACE_STARTED, "grace-started:" + s.tenantId() + ":" + now.getEpochSecond(), s.tenantId(), vars);
        return Result.NO_CARD_GRACE;
    }

    private void enqueueTrialEnded(long tenantId, Instant trialEndsAt) {
        Map<String, String> vars = new LinkedHashMap<>(shop(tenantId));
        vars.put("trialEndsAt", trialEndsAt.toString());
        outbox.enqueue(NotificationKind.TRIAL_ENDED, "trial-ended:" + tenantId + ":" + trialEndsAt.getEpochSecond(), tenantId, vars);
    }

    private Map<String, String> shop(long tenantId) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("shopName", jdbc.queryForObject("SELECT display_name FROM master.tenants WHERE id = ?", String.class, tenantId));
        return m;
    }

    // ------------------------------------------------------------------------------------------------ outside any transaction

    /**
     * Charges (when {@code charge}), verifies and applies. Re-entered at most once with {@code charge = true} for a payment that
     * was inserted earlier but never reached Paystack (verify answered 404).
     */
    Result resolve(Prepared p, BillingSettingsData cfg, boolean allowResend) {
        BillingEnvironment env = BillingEnvironment.valueOf(p.environment());
        Payment pay = p.payment();
        boolean charged = false;
        boolean refused = false;
        if (p.charge()) {
            charged = true;
            PaystackResult<Transaction> r = sendCharge(env, pay);
            if (r instanceof PaystackResult.KeyRejected<Transaction> || r instanceof PaystackResult.NotConfigured<Transaction>) {
                return Result.STILL_PENDING; // OUR key is wrong: a platform fault (health handles it), the payment stays PENDING
            }
            refused = r instanceof PaystackResult.Rejected<Transaction>;
        }
        PaystackResult<Transaction> v = paystack.verify(env, pay.reference());
        if (v instanceof PaystackResult.Ok<Transaction> ok && ok.value() != null) {
            return applyVerified(env, ok.value(), cfg);
        }
        if (v instanceof PaystackResult.Rejected<Transaction> rej && rej.httpStatus() == 404) {
            if (refused) { // refused AND unknown to Paystack: the charge never existed
                tx.executeWithoutResult(s -> paymentApply.applyRejectedCharge(env, pay.reference(), BillingActor.SYSTEM));
                return Result.FAILED;
            }
            if (!charged && allowResend) { // a crash before the call, or an outage: the same reference is Paystack's idempotency key
                return resolve(new Prepared(null, pay, true, p.environment(), p.tenantId()), cfg, false);
            }
        }
        meters.counter("shopfi.billing.charge.unresolved").increment();
        return Result.STILL_PENDING;
    }

    private PaystackResult<Transaction> sendCharge(BillingEnvironment env, Payment pay) {
        Optional<AuthorizationStore.ChargeToken> token = authorizations.chargeToken(pay.tenantId(), env);
        if (token.isEmpty()) {
            return new PaystackResult.Rejected<>(0); // no usable card: verified below like any refusal
        }
        return paystack.chargeAuthorization(env, new ChargeCommand(pay.customerEmail(), pay.amountPesewas(), token.get().chargeCode(),
                pay.reference()));
    }

    private Result applyVerified(BillingEnvironment env, Transaction t, BillingSettingsData cfg) {
        PaymentApplyService.Outcome o = tx.execute(s -> paymentApply.applyVerifiedCharge(env, t, BillingActor.SYSTEM));
        if (o == null) {
            return Result.STILL_PENDING;
        }
        if (o == PaymentApplyService.Outcome.VERIFY_MISMATCH) {
            return mismatched(env, t, cfg);
        }
        return switch (o) {
            case SUCCEEDED, ALREADY_APPLIED -> t.status().equals("success") ? Result.CHARGED : Result.FAILED;
            case FAILED -> Result.FAILED;
            default -> Result.STILL_PENDING;
        };
    }

    /**
     * Paystack's verified answer for the first charge disagrees with our row (amount or currency): the payment is flagged (by the apply
     * path), a STATUS_MISMATCH finding is raised for ops and refund review, and the subscription LEAVES the trial (E5, grace per the
     * failure policy) so it can neither stay free for ever nor be verified again every round.
     */
    private Result mismatched(BillingEnvironment env, Transaction t, BillingSettingsData cfg) {
        tx.executeWithoutResult(s -> payments.find(env, t.reference()).ifPresent(p -> {
            findings.raise(env, "STATUS_MISMATCH", p.reference(), "verify-mismatch", p.tenantId(), p.tenantSlug(), p.status(),
                    p.amountPesewas(), t.status(), t.amountPesewas(), null);
            Instant now = clock.now();
            state.submitIfLegal(p.tenantId(), BillingEvent.of(BillingEventType.CHARGE_FAILED, now).withGraceEnabled(FailurePolicy.graceEnabled(cfg))
                    .withRetryScheduled(false).withGraceEndsAt(FailurePolicy.graceEnd(cfg, now)), BillingActor.SYSTEM, p.reference(),
                    "first charge verified with a different amount or currency");
        }));
        meters.counter("shopfi.billing.charge.verify-mismatch").increment();
        return Result.FAILED;
    }

    static Instant addInterval(Instant start, BillingInterval interval) {
        ZonedDateTime z = start.atZone(ZoneOffset.UTC);
        return (interval == BillingInterval.ANNUAL ? z.plusYears(1) : z.plusMonths(1)).toInstant();
    }

    /** Tax in EXCLUSIVE mode is added HALF_UP in integer pesewas (billing.md 6.6); inclusive or no tax: the locked price. */
    static long withTax(long price, BillingSettingsData cfg) {
        Integer bps = cfg.taxRateBps();
        if (bps == null || bps <= 0 || cfg.taxInclusive()) {
            return price;
        }
        return price + (price * bps + 5000) / 10000;
    }

    /** Test seam: the e-mail amount text of a price. */
    static String amountText(long pesewas) {
        return Money.decimal(pesewas);
    }
}
