package com.example.perfume_budget.platform.billing.job;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog;
import com.example.perfume_budget.platform.billing.ledger.BillingReferences;
import com.example.perfume_budget.platform.billing.ledger.FailurePolicy;
import com.example.perfume_budget.platform.billing.ledger.FindingService;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.ledger.PlanSnapshot;
import com.example.perfume_budget.platform.billing.member.ChangeMath;
import com.example.perfume_budget.platform.billing.member.PriceChangeService;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.entitlement.AccessState;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The renewal, retry and grace-expiry jobs of the billing round (billing.md 7.2, 7.7, 8, 15). Each subscription is handled in
 * ONE short transaction under {@code FOR UPDATE SKIP LOCKED}; Paystack is called outside any transaction by {@link ChargeRunner}.
 * <ul>
 *   <li><b>Renewal</b> (ACTIVE, PAYSTACK, period ended): a scheduled cancellation ends the subscription (E11, no charge); otherwise
 *       {@link PriceChangeService#applyAtRenewal} runs FIRST (the scheduled downgrade / interval change, then a due price change), then the
 *       charge of the stored default card: the row {@code sub-<env>-<tenantId>-rn-<n>-1} is inserted and E3 committed BEFORE Paystack is
 *       called, the period is fixed from the anchor (no day-of-month drift), the amount is the lock (plus exclusive tax);</li>
 *   <li><b>Retry</b> (PAST_DUE, GRACE, RETRYING, the stored schedule says an attempt is due): a new row {@code rn-<n>-<attempt>} with the
 *       period of the failed charge, never while one is in flight (that one is resolved first), never for a FLAGGED charge (Q-L6), never
 *       without a card, never in a NO_CARD grace (zero attempts);</li>
 *   <li><b>Grace expiry</b> (PAST_DUE, GRACE, {@code graceEndsAt <= now}): E7, access READ_ONLY (or the end of a cancelled subscription).</li>
 * </ul>
 * An in-flight payment that blocks a renewal (the {@code uq_bpay_one_in_flight} slot is taken by something this job must not resolve)
 * raises a finding and a metric: the renewal waits, it is never skipped silently.
 */
@Service
@NotPlanGated(reason = "platform-scope billing job: master tables and Paystack only, never a tenant schema or a gated service")
public class RenewalService {

    private static final Logger log = LoggerFactory.getLogger(RenewalService.class);

    /** How long after the grace end an attempt still in flight may defer the restriction (billing.md 8.4): 24 hours. */
    public static final java.time.Duration MAX_GRACE_DEFERRAL = java.time.Duration.ofHours(24);

    public enum Result { CHARGED, FAILED, PENDING, CANCELED, EXPIRED, BLOCKED, SKIPPED }

    private record Prepared(Result early, Payment payment, boolean send) {
    }

    /** What a member-triggered attempt started: a payment to run, or the reason none could start. */
    public record Started(Payment payment, String refusal, Long blockingPaymentId) {
        static Started refused(String why, Long id) {
            return new Started(null, why, id);
        }
    }

    private final SubscriptionRepository subscriptions;
    private final BillingPaymentRepository payments;
    private final AuthorizationStore authorizations;
    private final SubscriptionStateService state;
    private final PriceChangeService priceChanges;
    private final BillingPlanCatalog catalog;
    private final ChargeRunner runner;
    private final FindingService findings;
    private final BillingOutboxService outbox;
    private final NoticeVariables notices;
    private final BillingClock clock;
    private final JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final TransactionTemplate tx;

    public RenewalService(SubscriptionRepository subscriptions, BillingPaymentRepository payments, AuthorizationStore authorizations,
                          SubscriptionStateService state, PriceChangeService priceChanges, BillingPlanCatalog catalog, ChargeRunner runner,
                          FindingService findings, BillingOutboxService outbox, NoticeVariables notices, BillingClock clock,
                          JdbcTemplate jdbc, MeterRegistry meters, PlatformTransactionManager txManager) {
        this.subscriptions = subscriptions;
        this.payments = payments;
        this.authorizations = authorizations;
        this.state = state;
        this.priceChanges = priceChanges;
        this.catalog = catalog;
        this.runner = runner;
        this.findings = findings;
        this.outbox = outbox;
        this.notices = notices;
        this.clock = clock;
        this.jdbc = jdbc;
        this.meters = meters;
        this.tx = new TransactionTemplate(txManager);
    }

    // ------------------------------------------------------------------------------------------------ due queries

    /** ACTIVE, billed, period over (an unresolved renewal in flight is picked up again until it settles), oldest first. */
    public List<Long> dueRenewals(Instant now, BillingEnvironment env, int limit) {
        return jdbc.queryForList("SELECT tenant_id FROM master.tenant_subscriptions WHERE lifecycle_status = 'ACTIVE' AND billing_mode = 'PAYSTACK' "
                + "AND NOT complimentary AND environment = ? AND period_end IS NOT NULL AND period_end <= ? "
                + "AND payment_status IN ('CURRENT','PENDING') ORDER BY period_end, tenant_id LIMIT ?", Long.class, env.name(), Timestamp.from(now), limit);
    }

    /** PAST_DUE in grace whose next stored attempt instant (kept in {@code next_billing_at}) has come. */
    public List<Long> dueRetries(Instant now, BillingEnvironment env, int limit) {
        return jdbc.queryForList("SELECT tenant_id FROM master.tenant_subscriptions WHERE lifecycle_status = 'PAST_DUE' AND access_state = 'GRACE' "
                + "AND billing_mode = 'PAYSTACK' AND NOT complimentary AND environment = ? AND payment_status IN ('RETRYING','PENDING') "
                + "AND next_billing_at IS NOT NULL AND next_billing_at <= ? ORDER BY next_billing_at, tenant_id LIMIT ?", Long.class,
                env.name(), Timestamp.from(now), limit);
    }

    /** PAST_DUE in grace whose grace has ended (retries run BEFORE this in a round, so an attempt clamped to the grace end goes first). */
    public List<Long> dueGraceExpiry(Instant now, int limit) {
        return jdbc.queryForList("SELECT tenant_id FROM master.tenant_subscriptions WHERE lifecycle_status = 'PAST_DUE' AND access_state = 'GRACE' "
                + "AND grace_ends_at IS NOT NULL AND grace_ends_at <= ? ORDER BY grace_ends_at, tenant_id LIMIT ?", Long.class, Timestamp.from(now), limit);
    }

    // ------------------------------------------------------------------------------------------------ renewal

    public Result renew(long tenantId, Instant now, BillingSettingsData cfg) {
        Prepared p = tx.execute(s -> prepareRenewal(tenantId, now, cfg));
        return finish(p);
    }

    private Result finish(Prepared p) {
        if (p == null) {
            return Result.SKIPPED;
        }
        if (p.early() != null) {
            return p.early();
        }
        return switch (runner.run(p.payment(), p.send())) {
            case SUCCEEDED -> Result.CHARGED;
            case FAILED, MISMATCH -> Result.FAILED;
            case PENDING, HELD -> Result.PENDING;
        };
    }

    private Prepared prepareRenewal(long tenantId, Instant now, BillingSettingsData cfg) {
        SubState s = subscriptions.lockSkipLocked(tenantId).orElse(null);
        if (s == null || s.lifecycle() != LifecycleStatus.ACTIVE || s.mode() != BillingMode.PAYSTACK || s.complimentary()
                || s.environment() == null || s.periodEnd() == null || s.periodEnd().isAfter(now)) {
            return null;
        }
        BillingEnvironment env = BillingEnvironment.valueOf(s.environment());
        if (s.cancelAtPeriodEnd()) { // BR-05: scheduled non-renewal reaches its end: no charge
            state.submit(tenantId, BillingEvent.of(BillingEventType.CANCEL_EFFECTIVE, now), BillingActor.SYSTEM, null, "period ended, cancellation");
            Map<String, String> vars = new LinkedHashMap<>(notices.shop(tenantId));
            vars.put("effectiveAt", s.periodEnd().toString());
            outbox.enqueue(NotificationKind.SUBSCRIPTION_ENDED, "subscription-ended:" + tenantId + ":" + s.periodEnd().getEpochSecond(), tenantId, vars);
            return new Prepared(Result.CANCELED, null, false);
        }
        Optional<Long> inFlight = payments.inFlightId(tenantId);
        if (inFlight.isPresent()) {
            Payment blocking = payments.findById(inFlight.get()).orElseThrow();
            boolean ours = (blocking.purpose().equals("RENEWAL") || blocking.purpose().equals("RETRY")) && s.periodEnd().equals(blocking.periodStart());
            if (ours && !blocking.flagged()) {
                return new Prepared(null, blocking, false); // an unresolved renewal: resolved by verify first, never charged again
            }
            return new Prepared(blocked(env, s, blocking), null, false);
        }
        // the scheduled change and the price change apply BEFORE the charge, inside this transaction (7.7, 6.4)
        PriceChangeService.RenewalTerms terms = priceChanges.applyAtRenewal(tenantId, s.periodEnd(), BillingActor.SYSTEM);
        SubState cur = subscriptions.find(tenantId).orElse(s);
        long price = terms.lockedPricePesewas();
        Instant periodStart = s.periodEnd();
        Instant periodEnd = nextPeriodEnd(cur.anchorAt(), terms.interval(), periodStart);
        if (price <= 0) { // a free plan: nothing to charge, the next period simply starts (E4)
            state.submit(tenantId, BillingEvent.of(BillingEventType.RENEWAL_SUCCEEDED, now).withPeriod(periodStart, periodEnd).withNextBillingAt(periodEnd),
                    BillingActor.SYSTEM, null, "free plan, no charge");
            return new Prepared(Result.CHARGED, null, false);
        }
        long amount = TrialEndService.withTax(price, cfg);
        if (authorizations.chargeToken(tenantId, env).isEmpty()) {
            return new Prepared(noCard(tenantId, cur, periodStart, amount, now, cfg), null, false);
        }
        Map<String, Object> t = jdbc.queryForMap("SELECT slug, owner_email FROM master.tenants WHERE id = ?", tenantId);
        String reference = BillingReferences.charge(env, tenantId, "rn", payments.nextPeriodIndex(tenantId, env), 1);
        if (payments.find(env, reference).isPresent()) {
            meters.counter("shopfi.billing.renewal.reference-reused").increment();
            log.error("Renewal reference of subscription {} already exists; not charging", tenantId);
            return new Prepared(Result.SKIPPED, null, false);
        }
        long id;
        try {
            id = payments.insertInitiated(tenantId, (String) t.get("slug"), (String) t.get("owner_email"), env, reference, "RENEWAL", amount, 1,
                    (String) t.get("owner_email"), periodStart, periodEnd, catalog.snapshot(terms.planId(), terms.interval(), price));
        } catch (DuplicateKeyException e) { // the one-in-flight slot was taken in between
            return new Prepared(Result.BLOCKED, null, false);
        }
        state.submit(tenantId, BillingEvent.of(BillingEventType.CHARGE_STARTED, now), BillingActor.SYSTEM, reference, null);
        payments.markPending(id);
        return new Prepared(null, payments.findById(id).orElseThrow(), true);
    }

    /** The anchor-based period end (6.2): the first {@code anchor + k intervals} after {@code currentEnd}; no anchor: one interval from it. */
    static Instant nextPeriodEnd(Instant anchor, BillingInterval interval, Instant currentEnd) {
        if (anchor != null) {
            for (int k = 1; k <= 1200; k++) {
                Instant e = ChangeMath.periodEnd(anchor, interval, k);
                if (e.isAfter(currentEnd)) {
                    return e;
                }
            }
        }
        return TrialEndService.addInterval(currentEnd, interval);
    }

    /** Something this job must not resolve holds the one in-flight slot: alert (finding + metric + log), skip, try again next round. */
    private Result blocked(BillingEnvironment env, SubState s, Payment blocking) {
        findings.raise(env, "STATUS_MISMATCH", blocking.reference(), "in-flight-blocks-renewal", blocking.tenantId(), blocking.tenantSlug(),
                blocking.status(), blocking.amountPesewas(), null, null, null);
        meters.counter("shopfi.billing.renewal.blocked", "purpose", blocking.purpose()).increment();
        log.error("Renewal of subscription {} is blocked by an in-flight {} payment ({})", s.tenantId(), blocking.purpose(), blocking.reference());
        return Result.BLOCKED;
    }

    /** A billed subscription without a usable card at its renewal: the failure policy starts with zero attempts to make (E5, no schedule). */
    private Result noCard(long tenantId, SubState cur, Instant periodStart, long amount, Instant now, BillingSettingsData cfg) {
        meters.counter("shopfi.billing.charge.no-card").increment();
        log.error("Subscription {} is due with no usable card authorization", tenantId);
        Instant graceEnd = FailurePolicy.graceEnd(cfg, now);
        state.submit(tenantId, BillingEvent.of(BillingEventType.CHARGE_FAILED, now).withGraceEnabled(FailurePolicy.graceEnabled(cfg))
                .withRetryScheduled(false).withGraceEndsAt(graceEnd), BillingActor.SYSTEM, null, "renewal due with no usable card");
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(tenantId));
        vars.put("amount", NoticeVariables.amount(amount));
        if (graceEnd != null) {
            vars.put("graceEndsAt", graceEnd.toString());
        }
        vars.put("billingUrl", "/admin/settings/billing");
        outbox.enqueue(NotificationKind.PAYMENT_FAILED, "payment-failed:nocard:" + tenantId + ":" + periodStart.getEpochSecond(), tenantId, vars);
        return Result.FAILED;
    }

    // ------------------------------------------------------------------------------------------------ retry

    public Result retry(long tenantId, Instant now, BillingSettingsData cfg) {
        Prepared p = tx.execute(s -> prepareRetry(tenantId, now, false, cfg));
        return finish(p);
    }

    /**
     * A member "retry now" / the immediate attempt after a card update (8.6): ONE attempt now with the next attempt number, in the
     * member's request. The caller runs the payment with {@link ChargeRunner} outside the transaction.
     */
    public Started startMemberAttempt(long tenantId, Instant now, BillingSettingsData cfg) {
        Prepared p = tx.execute(s -> prepareRetry(tenantId, now, true, cfg));
        if (p == null) {
            return Started.refused("NOTHING_DUE", null);
        }
        if (p.early() == Result.BLOCKED) {
            return Started.refused("PAYMENT_PENDING", payments.inFlightId(tenantId).orElse(null));
        }
        if (p.early() == Result.PENDING && p.payment() != null && p.payment().flagged()) {
            return Started.refused("PAYMENT_UNDER_REVIEW", p.payment().id());
        }
        if (p.early() != null) {
            return Started.refused(p.early() == Result.SKIPPED ? "NOTHING_DUE" : "PAYMENT_PENDING", null);
        }
        return new Started(p.payment(), null, null);
    }

    /** A flagged charge blocks every attempt unless the console RELEASED it (FAILED with a PAYMENT_RELEASED audit row, billing.md 11.10). */
    private boolean isBlockingFlag(Payment p) {
        return p.flagged() && !(p.status().equals("FAILED") && payments.countAudit(p.reference(), "PAYMENT_RELEASED") > 0);
    }

    private Prepared prepareRetry(long tenantId, Instant now, boolean member, BillingSettingsData cfg) {
        SubState s = subscriptions.lockSkipLocked(tenantId).orElse(null);
        if (s == null || s.lifecycle() != LifecycleStatus.PAST_DUE || s.complimentary()
                || (s.mode() != BillingMode.PAYSTACK && !(member && "NO_CARD".equals(s.pastDueReason())))) {
            return null;
        }
        boolean noCard = "NO_CARD".equals(s.pastDueReason());
        if (noCard && !member) {
            return null; // a NO_CARD grace makes ZERO charge attempts on its own (8.7)
        }
        if (!member && (s.access() != AccessState.GRACE || s.payment() == PaymentStatus.FAILED)) {
            return null;
        }
        BillingEnvironment env = s.environment() != null ? BillingEnvironment.valueOf(s.environment()) : cfg.activeEnvironment();
        Instant billed = s.periodEnd() != null ? s.periodEnd() : s.trialEndsAt();
        if (billed == null) {
            return noCard && member ? new Prepared(Result.SKIPPED, null, false) : null;
        }
        List<Payment> period = payments.forPeriod(tenantId, env, billed);
        // a flagged charge that is still in flight, or that was SETTLED (money may have been taken for this period), blocks every attempt; one the
        // console RELEASED (FAILED, billing.md 11.10) no longer does: the platform decided it was never going to settle
        if (period.stream().anyMatch(p -> isBlockingFlag(p))) {
            // a flagged charge is never retried (Q-L6): ops resolves it; the member is told it is under review (billing.md 17.3)
            return member ? new Prepared(Result.PENDING, period.stream().filter(p -> isBlockingFlag(p)).findFirst().orElse(null), false) : null;
        }
        Optional<Long> inFlight = payments.inFlightId(tenantId);
        if (inFlight.isPresent()) {
            Payment blocking = payments.findById(inFlight.get()).orElseThrow();
            boolean ours = (blocking.purpose().equals("RENEWAL") || blocking.purpose().equals("RETRY") || blocking.purpose().equals("TRIAL_CONVERSION"))
                    && billed.equals(blocking.periodStart());
            if (ours && !blocking.flagged() && !member) {
                return new Prepared(null, blocking, false); // resolved by verify first; never a second attempt while one is unresolved
            }
            return new Prepared(Result.BLOCKED, null, false);
        }
        int last = payments.lastAttemptNo(tenantId, env, billed);
        if (!member) {
            Instant due = s.nextRetryAt(last);
            if (due == null || due.isAfter(now)) {
                return null;
            }
        }
        if (authorizations.chargeToken(tenantId, env).isEmpty()) {
            meters.counter("shopfi.billing.retry.no-card").increment();
            return new Prepared(Result.SKIPPED, null, false); // the member must add a card; the grace runs its course
        }
        Payment first = period.isEmpty() ? null : period.get(0);
        long amount;
        PlanSnapshot snap;
        Instant periodStart;
        Instant periodEnd;
        String kind;
        int n;
        String purpose;
        if (first != null) { // the retry reuses the failed charge: same period, same amount, same plan snapshot
            amount = first.amountPesewas();
            snap = payments.snapshot(first.id()).orElse(null);
            periodStart = first.periodStart();
            periodEnd = first.periodEnd();
            n = BillingReferences.parseIndex(first.reference()).orElse(0);
            kind = "rn";
            purpose = "RETRY";
        } else if (noCard && s.periodEnd() != null && s.periodStart() != null && s.periodStart().equals(s.periodEnd())) {
            // NO_CARD after a complimentary plan ended (billing.md 7.9, 8.7): the billed point is the end instant (period start = end = it).
            // A card added during the grace is charged ONE renewal of the granted plan, at its price lock, for the term that starts there.
            long price = s.lockedPricePesewas() != null ? s.lockedPricePesewas() : catalog.find(s.planId()).orElseThrow().price(s.interval());
            if (price <= 0) {
                return new Prepared(Result.SKIPPED, null, false);
            }
            amount = TrialEndService.withTax(price, cfg);
            snap = catalog.snapshot(s.planId(), s.interval(), price);
            periodStart = s.periodEnd();
            periodEnd = nextPeriodEnd(s.anchorAt(), s.interval(), periodStart);
            n = payments.nextPeriodIndex(tenantId, env);
            kind = "rn";
            purpose = "RENEWAL";
        } else if (noCard && s.periodEnd() == null && s.trialEndsAt() != null) {
            // NO_CARD: the first charge was never attempted; a card added during the grace is charged ONCE now (8.7)
            long price = s.lockedPricePesewas() != null ? s.lockedPricePesewas() : catalog.find(s.planId()).orElseThrow().price(s.interval());
            if (price <= 0) {
                return new Prepared(Result.SKIPPED, null, false);
            }
            amount = TrialEndService.withTax(price, cfg);
            snap = catalog.snapshot(s.planId(), s.interval(), price);
            periodStart = s.trialEndsAt();
            periodEnd = TrialEndService.addInterval(periodStart, s.interval());
            n = 0;
            kind = "tc";
            purpose = "TRIAL_CONVERSION";
        } else {
            return new Prepared(Result.SKIPPED, null, false);
        }
        Map<String, Object> t = jdbc.queryForMap("SELECT slug, owner_email FROM master.tenants WHERE id = ?", tenantId);
        String reference = BillingReferences.charge(env, tenantId, kind, n, last + 1);
        long id;
        try {
            id = payments.insertInitiated(tenantId, (String) t.get("slug"), (String) t.get("owner_email"), env, reference, purpose, amount, last + 1,
                    (String) t.get("owner_email"), periodStart, periodEnd, snap);
        } catch (DuplicateKeyException e) {
            return new Prepared(Result.BLOCKED, null, false);
        }
        state.submit(tenantId, BillingEvent.of(BillingEventType.CHARGE_STARTED, now), BillingActor.SYSTEM, reference, null);
        payments.markPending(id);
        return new Prepared(null, payments.findById(id).orElseThrow(), true);
    }

    // ------------------------------------------------------------------------------------------------ grace expiry

    public Result expireGrace(long tenantId, Instant now, BillingSettingsData cfg) {
        Prepared p = tx.execute(s -> prepareExpiry(tenantId, now));
        if (p == null) {
            return Result.SKIPPED;
        }
        if (p.early() != null) {
            return p.early();
        }
        // an attempt is in flight: resolve it BEFORE restricting (it may be paid)
        runner.run(p.payment(), false);
        Prepared again = tx.execute(s -> prepareExpiry(tenantId, now));
        return again == null ? Result.SKIPPED : again.early() != null ? again.early() : Result.PENDING;
    }

    private Prepared prepareExpiry(long tenantId, Instant now) {
        SubState s = subscriptions.lockSkipLocked(tenantId).orElse(null);
        if (s == null || s.lifecycle() != LifecycleStatus.PAST_DUE || s.access() != AccessState.GRACE || s.graceEndsAt() == null
                || s.graceEndsAt().isAfter(now)) {
            return null;
        }
        Optional<Long> inFlight = payments.inFlightId(tenantId);
        if (inFlight.isPresent()) {
            Payment p = payments.findById(inFlight.get()).orElseThrow();
            if (!p.flagged()) {
                if (now.isBefore(s.graceEndsAt().plus(MAX_GRACE_DEFERRAL))) { // it may still be paid: resolve it first, but only for a bounded time
                    findings.raise(p.environment(), "STATUS_MISMATCH", p.reference(), "grace-expiry-deferred", p.tenantId(), p.tenantSlug(), p.status(),
                            p.amountPesewas(), null, null, null);
                    meters.counter("shopfi.billing.grace.expiry-deferred").increment();
                    return new Prepared(null, p, false);
                }
                // a known-but-pending charge that never completes must not keep write access for ever: restrict anyway; a later verified success restores (E8)
                findings.raise(p.environment(), "STATUS_MISMATCH", p.reference(), "grace-expiry-forced", p.tenantId(), p.tenantSlug(), p.status(),
                        p.amountPesewas(), null, null, null);
                meters.counter("shopfi.billing.grace.expiry-forced").increment();
            }
        }
        boolean cancelling = s.cancelAtPeriodEnd();
        state.submit(tenantId, BillingEvent.of(BillingEventType.GRACE_EXPIRED, now), BillingActor.SYSTEM, null, "grace ended unpaid");
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(tenantId));
        vars.put("billingUrl", "/admin/settings/billing");
        long epoch = s.graceStartedAt() == null ? s.graceEndsAt().getEpochSecond() : s.graceStartedAt().getEpochSecond();
        if (cancelling) {
            vars.put("effectiveAt", now.toString());
            outbox.enqueue(NotificationKind.SUBSCRIPTION_ENDED, "subscription-ended:" + tenantId + ":" + now.getEpochSecond(), tenantId, vars);
        } else {
            outbox.enqueue(NotificationKind.ACCESS_RESTRICTED, "access-restricted:" + tenantId + ":" + epoch, tenantId, vars);
        }
        return new Prepared(Result.EXPIRED, null, false);
    }
}
