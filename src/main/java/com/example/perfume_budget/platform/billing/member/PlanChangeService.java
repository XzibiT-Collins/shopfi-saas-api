package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.entitlement.UsageCounter;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog.CatalogPlan;
import com.example.perfume_budget.platform.billing.ledger.BillingReferences;
import com.example.perfume_budget.platform.billing.ledger.FindingService;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.ledger.PaymentApplyService;
import com.example.perfume_budget.platform.billing.member.ChangeMath.Classification;
import com.example.perfume_budget.platform.billing.member.MemberViews.ChangePreview;
import com.example.perfume_budget.platform.billing.member.MemberViews.ChangeResult;
import com.example.perfume_budget.platform.billing.member.MemberViews.EntitlementChanges;
import com.example.perfume_budget.platform.billing.member.MemberViews.LimitChange;
import com.example.perfume_budget.platform.billing.member.MemberViews.NextBilling;
import com.example.perfume_budget.platform.billing.member.MemberViews.PaymentView;
import com.example.perfume_budget.platform.billing.member.MemberViews.PendingChange;
import com.example.perfume_budget.platform.billing.member.MemberViews.PlanSide;
import com.example.perfume_budget.platform.billing.member.MemberViews.Proration;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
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
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import com.example.perfume_budget.platform.plan.FeatureKind;
import com.example.perfume_budget.platform.plan.PlanFeature;
import com.example.perfume_budget.platform.plan.dto.EntitlementView;
import com.example.perfume_budget.platform.plan.service.PlanService;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Plan changes of the signed-in tenant owner (billing.md 6.3, 7.6, 7.7, 9.6): {@link #preview} classifies a requested (plan,
 * interval), shows the exact charge and what changes, and issues a single-use preview token; {@link #apply} executes it.
 *
 * <p>UPGRADE (immediate, prorated): in ONE transaction under the subscription row lock the payment row (deterministic reference
 * {@code sub-<t|l>-<tenantId>-up-<change sequence>-1}, with the plan snapshot of the TARGET) is inserted BEFORE the Paystack call and
 * E3 marks the charge in flight; the stored authorization is charged outside any transaction and the outcome is resolved by
 * {@code verify} only (a refusal, a timeout or an outage never proves a failure and never triggers a second charge). The new plan
 * applies ONLY from the verified success, through {@link PaymentApplyService} (the same path a late webhook or reconciliation
 * takes), so entitlements change after the commit that applied it (BR-07). A failed or unknown charge starts NO grace and changes
 * NO plan (8.8). DOWNGRADE / INTERVAL_CHANGE record the ONE pending change for the period end (BR-06); SAME clears it; inside the
 * trial every change is immediate and free.
 */
@Service
@NotPlanGated(reason = "member billing: master tables and Paystack only, never plan-gated and answered while READ_ONLY (billing.md 17.2)")
public class PlanChangeService {

    private static final Logger log = LoggerFactory.getLogger(PlanChangeService.class);

    /** The HTTP status the controller answers with (200 or 202) and the body. */
    public record Result(int status, ChangeResult body) {
    }

    private record Eval(SubState sub, CatalogPlan current, CatalogPlan target, Classification classification, boolean inTrial) {
    }

    /** What the first transaction decided: either a finished outcome, or a charge in flight to resolve outside any transaction. */
    private record Prep(Result done, Payment payment, BillingEnvironment env) {
    }

    private final SubscriptionRepository subscriptions;
    private final SubscriptionStateService state;
    private final BillingPlanCatalog catalog;
    private final PlanService planService;
    private final UsageCounter usage;
    private final MemberBillingGate gate;
    private final BillingClock clock;
    private final PreviewTokens tokens;
    private final BillingPaymentRepository payments;
    private final AuthorizationStore authorizations;
    private final PaystackPlatformClient paystack;
    private final PaymentApplyService paymentApply;
    private final BillingOutboxService outbox;
    private final NoticeVariables notices;
    private final MemberSummaryService summaries;
    private final MemberPaymentViews paymentViews;
    private final FindingService findings;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final MeterRegistry meters;
    private final TransactionTemplate tx;

    public PlanChangeService(SubscriptionRepository subscriptions, SubscriptionStateService state, BillingPlanCatalog catalog,
                             PlanService planService, UsageCounter usage, MemberBillingGate gate, BillingClock clock, PreviewTokens tokens,
                             BillingPaymentRepository payments, AuthorizationStore authorizations, PaystackPlatformClient paystack,
                             PaymentApplyService paymentApply, BillingOutboxService outbox, NoticeVariables notices,
                             MemberSummaryService summaries, MemberPaymentViews paymentViews, FindingService findings,
                             org.springframework.jdbc.core.JdbcTemplate jdbc, MeterRegistry meters, PlatformTransactionManager txManager) {
        this.subscriptions = subscriptions;
        this.state = state;
        this.catalog = catalog;
        this.planService = planService;
        this.usage = usage;
        this.gate = gate;
        this.clock = clock;
        this.tokens = tokens;
        this.payments = payments;
        this.authorizations = authorizations;
        this.paystack = paystack;
        this.paymentApply = paymentApply;
        this.outbox = outbox;
        this.notices = notices;
        this.summaries = summaries;
        this.paymentViews = paymentViews;
        this.findings = findings;
        this.jdbc = jdbc;
        this.meters = meters;
        this.tx = new TransactionTemplate(txManager);
    }

    // ------------------------------------------------------------------------------------------------------------ preview

    /** {@code POST /changes/preview}: no state change; issues a token bound to what it shows. */
    public ChangePreview preview(MemberCaller.Caller caller, long planId, BillingInterval interval) {
        BillingSettingsData cfg = gate.require();
        Instant now = clock.now().truncatedTo(ChronoUnit.SECONDS);
        CatalogPlan target = catalog.find(planId).orElseThrow(BillingErrors::notFound);
        SubState sub = subscriptions.find(caller.tenantId()).orElseThrow(() -> BillingErrors.changeNotAllowed("MANUAL_MODE"));
        Eval ev = evaluate(sub, target, interval, now, caller.tenantId());
        long lock = lockOf(sub, ev.current());
        PlanSide from = new PlanSide(ev.current().id(), ev.current().code(), ev.current().name(), sub.interval().name(), lock);
        PlanSide to = new PlanSide(target.id(), target.code(), target.name(), interval.name(), target.price(interval));
        PendingChange pending = sub.pendingPlanId() == null ? null : summaries.pendingView(sub);
        Classification cls = ev.classification();
        long chargeNow = 0;
        Proration proration = null;
        String timing;
        Instant effectiveAt;
        NextBilling next;
        boolean clears = false;
        if (cls == Classification.SAME) {
            timing = "NONE";
            effectiveAt = now;
            clears = pending != null;
            next = currentNext(sub, ev.current(), cfg, lock);
        } else if (ev.inTrial()) {
            timing = "IMMEDIATE";
            effectiveAt = now;
            next = new NextBilling(sec(sub.trialEndsAt()), ChangeMath.charged(target.price(interval), cfg), target.code(), interval.name(), "TRIAL_CONVERSION");
        } else if (cls == Classification.UPGRADE) {
            timing = "IMMEDIATE";
            effectiveAt = now;
            ChangeMath.Proration p = ChangeMath.prorate(lock, target.price(interval), sub.periodStart(), sub.periodEnd(), now);
            ChangeMath.Split split = p.deltaPesewas() > 0 ? ChangeMath.split(p.deltaPesewas(), cfg) : new ChangeMath.Split(0, 0, 0);
            chargeNow = split.totalPesewas();
            proration = new Proration(sec(p.periodStart()), sec(p.periodEnd()), sec(p.changeAt()), p.periodSeconds(), p.remainingSeconds(),
                    p.priceDifferencePesewas(), split.netPesewas(), split.taxPesewas(), chargeNow);
            clears = pending != null;
            next = sub.cancelAtPeriodEnd() ? null : new NextBilling(sec(sub.periodEnd()), ChangeMath.charged(target.price(interval), cfg),
                    target.code(), interval.name(), "RENEWAL");
        } else {
            timing = "AT_PERIOD_END";
            effectiveAt = sub.periodEnd();
            next = sub.cancelAtPeriodEnd() ? null : new NextBilling(sec(sub.periodEnd()), ChangeMath.charged(target.price(interval), cfg),
                    target.code(), interval.name(), "RENEWAL");
        }
        EntitlementChanges changes = cls == Classification.SAME ? new EntitlementChanges(List.of(), List.of(), List.of())
                : entitlementChanges(ev.current().id(), target.id());
        List<String> over = new ArrayList<>();
        for (LimitChange l : changes.limitChanges()) {
            if (l.overLimit()) {
                over.add(l.featureKey());
            }
        }
        Instant expires = now.plus(PreviewTokens.TTL);
        PreviewTokens.Bound bound = new PreviewTokens.Bound(caller.tenantId(), target.id(), interval, cls, chargeNow, now, sub.version(), expires);
        String token = tx.execute(st -> tokens.issue(bound));
        return new ChangePreview(cls.name(), timing, sec(effectiveAt), ev.inTrial(), from, to, chargeNow, proration, next, changes, over, clears,
                pending, token, sec(expires), sub.version());
    }

    private NextBilling currentNext(SubState sub, CatalogPlan current, BillingSettingsData cfg, long lock) {
        if (sub.cancelAtPeriodEnd()) {
            return null;
        }
        if (sub.lifecycle() == LifecycleStatus.TRIALING) {
            return sub.trialEndsAt() == null ? null : new NextBilling(sec(sub.trialEndsAt()), ChangeMath.charged(lock, cfg), current.code(),
                    sub.interval().name(), "TRIAL_CONVERSION");
        }
        return sub.periodEnd() == null ? null : new NextBilling(sec(sub.periodEnd()), ChangeMath.charged(lock, cfg), current.code(),
                sub.interval().name(), "RENEWAL");
    }

    /** The state and target rules of 7.6 / 7.7 / 9.6 (409 {@code CHANGE_NOT_ALLOWED} reasons, {@code PAYMENT_PENDING}). */
    private Eval evaluate(SubState sub, CatalogPlan target, BillingInterval interval, Instant now, long tenantId) {
        return evaluate(sub, target, interval, now, tenantId, false);
    }

    private Eval evaluate(SubState sub, CatalogPlan target, BillingInterval interval, Instant now, long tenantId, boolean allowInactive) {
        if (sub.mode() != BillingMode.PAYSTACK) {
            throw BillingErrors.changeNotAllowed("MANUAL_MODE");
        }
        if (sub.complimentary()) {
            throw BillingErrors.changeNotAllowed("COMPLIMENTARY");
        }
        if (sub.lifecycle().ended()) {
            throw BillingErrors.changeNotAllowed("ENDED");
        }
        if (sub.lifecycle() == LifecycleStatus.PAST_DUE) {
            throw BillingErrors.changeNotAllowed("PAYMENT_OVERDUE");
        }
        if (sub.payment() == PaymentStatus.PENDING) {
            throw BillingErrors.paymentPending(payments.inFlightId(tenantId).orElse(null), payments);
        }
        boolean inTrial = sub.lifecycle() == LifecycleStatus.TRIALING;
        if (inTrial && (sub.trialEndsAt() == null || !now.isBefore(sub.trialEndsAt()))) {
            throw BillingErrors.changeNotAllowed("TRIAL_ENDED");
        }
        if (!inTrial && (sub.lifecycle() != LifecycleStatus.ACTIVE || sub.periodStart() == null || sub.periodEnd() == null)) {
            throw BillingErrors.changeNotAllowed("NOT_ACTIVE");
        }
        CatalogPlan current = catalog.find(sub.planId()).orElseThrow(() -> new IllegalStateException("the subscription's plan does not exist"));
        // classified against what the member PAYS (the price lock) and what the target costs at the same interval, not against the
        // live catalog price of the current plan (a price edit must not turn a downgrade into an upgrade)
        Classification cls = ChangeMath.classify(sub.planId(), sub.interval(), lockOf(sub, current), target.id(), interval,
                target.price(sub.interval()));
        if (!allowInactive && cls != Classification.SAME && target.id() != sub.planId() && !(target.active() && target.isPublic())) {
            throw BillingErrors.changeNotAllowed("PLAN_NOT_PURCHASABLE");
        }
        if (cls == Classification.UPGRADE && interval != sub.interval()) {
            throw BillingErrors.changeNotAllowed("UPGRADE_WITH_INTERVAL_CHANGE");
        }
        return new Eval(sub, current, target, cls, inTrial);
    }

    private static long lockOf(SubState sub, CatalogPlan current) {
        return sub.lockedPricePesewas() != null ? sub.lockedPricePesewas() : current.price(sub.interval());
    }

    /** Features gained and lost and the limits that change, each limit with the usage now and whether it is over the new limit. */
    private EntitlementChanges entitlementChanges(long fromPlanId, long toPlanId) {
        Map<PlanFeature, EntitlementView> from = byFeature(fromPlanId);
        Map<PlanFeature, EntitlementView> to = byFeature(toPlanId);
        List<String> gained = new ArrayList<>();
        List<String> lost = new ArrayList<>();
        List<LimitChange> limits = new ArrayList<>();
        for (PlanFeature f : PlanFeature.values()) {
            if (f.kind() == FeatureKind.BOOLEAN) {
                boolean a = from.containsKey(f) && from.get(f).enabled();
                boolean b = to.containsKey(f) && to.get(f).enabled();
                if (!a && b) {
                    gained.add(f.name());
                } else if (a && !b) {
                    lost.add(f.name());
                }
            } else {
                Integer a = limitOf(from, f);
                Integer b = limitOf(to, f);
                if (java.util.Objects.equals(a, b)) {
                    continue;
                }
                long used = usage.count(f);
                limits.add(new LimitChange(f.name(), a, b, used, b != null && used > b));
            }
        }
        return new EntitlementChanges(gained, lost, limits);
    }

    private Map<PlanFeature, EntitlementView> byFeature(long planId) {
        Map<PlanFeature, EntitlementView> m = new EnumMap<>(PlanFeature.class);
        for (EntitlementView e : planService.entitlements(planId).orElse(List.of())) {
            PlanFeature.fromKey(e.featureKey()).ifPresent(f -> m.put(f, e));
        }
        return m;
    }

    private static Integer limitOf(Map<PlanFeature, EntitlementView> m, PlanFeature f) {
        EntitlementView e = m.get(f);
        return e == null ? Integer.valueOf(0) : e.limitValue(); // a key without a row reads as 0, never unlimited (plans.md 15)
    }

    // ------------------------------------------------------------------------------------------------------------ apply

    /** {@code POST /changes}: executes a previewed change; see the class comment for the upgrade charge. */
    public Result apply(MemberCaller.Caller caller, String previewToken) {
        BillingSettingsData cfg = gate.require();
        Instant now = clock.now();
        Prep prep = tx.execute(st -> prepare(caller, previewToken, cfg, now));
        if (prep == null) {
            throw new IllegalStateException("prepare returned nothing");
        }
        if (prep.done() != null) {
            return prep.done();
        }
        return resolveCharge(caller, prep);
    }

    private Prep prepare(MemberCaller.Caller caller, String token, BillingSettingsData cfg, Instant now) {
        long tenantId = caller.tenantId();
        SubState sub = subscriptions.lock(tenantId).orElseThrow(() -> BillingErrors.changeNotAllowed("MANUAL_MODE"));
        PreviewTokens.Bound b = tokens.find(tenantId, token, now).orElseThrow(BillingErrors::previewTokenInvalid);
        CatalogPlan target = catalog.find(b.planId()).orElseThrow(() -> BillingErrors.priceChanged("PLAN", null, null));
        if (b.classification() != Classification.SAME && target.id() != sub.planId() && !(target.active() && target.isPublic())) {
            throw BillingErrors.priceChanged("PLAN", null, null); // the plan stopped being offered since the preview
        }
        if (sub.version() != b.subscriptionVersion()) {
            throw BillingErrors.subscriptionVersionConflict(b.subscriptionVersion(), sub.version());
        }
        return prepareBound(caller, sub, target, b, token, cfg, now, false);
    }

    /**
     * BILL-06 (billing.md 7.11, CHANGE_PLAN with {@code charge: true}): the SAME prorated path as the member's apply, for the tenant the
     * console named, with no preview token. The classification and the charge are computed here from server state; the audit actor of
     * every row is the SUPER_ADMIN ({@code admin.actor()}). The caller has checked authorization and rate limits.
     */
    public Result applyByAdmin(MemberCaller.Caller admin, long planId, BillingInterval interval, int expectedVersion, boolean allowInactive) {
        BillingSettingsData cfg = gate.require();
        Instant now = clock.now();
        Prep prep = tx.execute(st -> prepareByAdmin(admin, planId, interval, expectedVersion, allowInactive, cfg, now));
        if (prep == null) {
            throw new IllegalStateException("prepare returned nothing");
        }
        if (prep.done() != null) {
            return prep.done();
        }
        return resolveCharge(admin, prep);
    }

    private Prep prepareByAdmin(MemberCaller.Caller admin, long planId, BillingInterval interval, int expectedVersion, boolean allowInactive,
                                BillingSettingsData cfg, Instant now0) {
        long tenantId = admin.tenantId();
        Instant now = now0.truncatedTo(ChronoUnit.SECONDS);
        SubState sub = subscriptions.lock(tenantId).orElseThrow(() -> BillingErrors.changeNotAllowed("MANUAL_MODE"));
        CatalogPlan target = catalog.find(planId).orElseThrow(BillingErrors::notFound);
        if (sub.version() != expectedVersion) {
            throw BillingErrors.subscriptionVersionConflict(expectedVersion, sub.version());
        }
        Eval ev = evaluate(sub, target, interval, now, tenantId, allowInactive);
        long charge = 0;
        if (ev.classification() == Classification.UPGRADE && !ev.inTrial()) {
            long lock = lockOf(sub, ev.current());
            ChangeMath.Proration p = ChangeMath.prorate(lock, target.price(interval), sub.periodStart(), sub.periodEnd(), now);
            charge = p.deltaPesewas() > 0 ? ChangeMath.split(p.deltaPesewas(), cfg).totalPesewas() : 0;
        }
        PreviewTokens.Bound b = new PreviewTokens.Bound(tenantId, target.id(), interval, ev.classification(), charge, now, sub.version(), now);
        return prepareBound(admin, sub, target, b, null, cfg, now, allowInactive);
    }

    /** The decision of a validated change: the part of {@code prepare} after the token and version checks (token null = the console). */
    private Prep prepareBound(MemberCaller.Caller caller, SubState sub, CatalogPlan target, PreviewTokens.Bound b, String token,
                              BillingSettingsData cfg, Instant now, boolean allowInactive) {
        long tenantId = caller.tenantId();
        Eval ev = evaluate(sub, target, b.interval(), now, tenantId, allowInactive);
        if (ev.classification() != b.classification()) {
            throw BillingErrors.priceChanged("PLAN", target.price(b.interval()), null); // the catalog moved the plans' order
        }
        BillingActor actor = caller.actor();
        Classification cls = ev.classification();
        if (cls == Classification.SAME) {
            consume(token);
            if (sub.pendingPlanId() == null) {
                return done(200, "APPLIED", cls, null, tenantId);
            }
            state.submit(tenantId, BillingEvent.of(BillingEventType.PENDING_CHANGE_CLEARED, now), actor, null, "pending change cleared by choosing the current plan");
            return done(200, "PENDING_CLEARED", cls, null, tenantId);
        }
        long newPrice = target.price(b.interval());
        if (ev.inTrial()) {
            consume(token);
            state.submitAs(tenantId, BillingEvent.of(BillingEventType.PLAN_CHANGED, now).withPlan(target.id(), b.interval()).withLockedPrice(newPrice),
                    actor, null, "plan changed during the trial", "PLAN_CHANGE_APPLIED");
            notifyApplied(tenantId, cls, target, b.interval(), 0, "trial:" + tenantId + ":" + (sub.version() + 1));
            return done(200, "APPLIED", cls, null, tenantId);
        }
        if (cls != Classification.UPGRADE) { // DOWNGRADE, INTERVAL_CHANGE: ONE pending change effective at the period end (BR-06)
            consume(token);
            state.submit(tenantId, BillingEvent.of(BillingEventType.PENDING_CHANGE_SET, now).withPlan(target.id(), b.interval())
                    .withEffectiveAt(sub.periodEnd()), actor, null, "scheduled for the end of the period");
            Map<String, String> vars = new LinkedHashMap<>(notices.shop(tenantId));
            vars.put("planName", target.name());
            vars.put("interval", b.interval().name());
            vars.put("effectiveAt", sub.periodEnd().toString());
            outbox.enqueue(NotificationKind.DOWNGRADE_SCHEDULED, "downgrade-scheduled:" + tenantId + ":" + (sub.version() + 1), tenantId, vars);
            return done(200, "SCHEDULED", cls, null, tenantId);
        }
        // UPGRADE: recompute the charge from server state at the previewed instant; the amount shown is the amount charged
        long oldPrice = lockOf(sub, ev.current());
        ChangeMath.Proration p = ChangeMath.prorate(oldPrice, newPrice, sub.periodStart(), sub.periodEnd(), b.changeAt());
        long charge = p.deltaPesewas() > 0 ? ChangeMath.split(p.deltaPesewas(), cfg).totalPesewas() : 0;
        if (charge != b.chargeNowPesewas()) {
            throw BillingErrors.priceChanged("PRICE", newPrice, charge);
        }
        if (charge == 0) { // a change at the last second, or a target not above the locked price: applies at once, no payment row
            consume(token);
            state.submitAs(tenantId, BillingEvent.of(BillingEventType.PLAN_CHANGED, now).withPlan(target.id(), b.interval()).withLockedPrice(newPrice),
                    actor, null, "upgrade with nothing to charge", "PLAN_UPGRADED");
            notifyApplied(tenantId, cls, target, b.interval(), 0, "free:" + tenantId + ":" + (sub.version() + 1));
            return done(200, "APPLIED", cls, null, tenantId);
        }
        if (charge > ChangeMath.MAX_CHARGE_PESEWAS) {
            throw BillingErrors.changeNotAllowed("PLAN_NOT_PURCHASABLE");
        }
        BillingEnvironment env = BillingEnvironment.valueOf(sub.environment());
        if (env != cfg.activeEnvironment()) {
            throw BillingErrors.billingNotConfigured(); // an environment that is not the active one is never charged (O17)
        }
        if (authorizations.chargeToken(tenantId, env).isEmpty()) {
            throw BillingErrors.cardRequired();
        }
        Map<String, Object> t = jdbc.queryForMap("SELECT slug, owner_email FROM master.tenants WHERE id = ?", tenantId);
        String reference = "sub-" + BillingReferences.letter(env) + "-" + tenantId + "-up-" + (sub.changeSequence() + 1) + "-1";
        long id = payments.insertInitiated(tenantId, (String) t.get("slug"), (String) t.get("owner_email"), env, reference, "UPGRADE", charge, 1,
                (String) t.get("owner_email"), sub.periodStart(), sub.periodEnd(), catalog.snapshot(target.id(), b.interval(), newPrice));
        state.submit(tenantId, BillingEvent.of(BillingEventType.UPGRADE_CHARGE_STARTED, now), actor, reference, null);
        payments.markPending(id);
        consume(token);
        return new Prep(null, payments.findById(id).orElseThrow(), env);
    }

    private void consume(String token) {
        if (token != null) {
            tokens.consume(token);
        }
    }

    private void notifyApplied(long tenantId, Classification cls, CatalogPlan target, BillingInterval interval, long amount, String dedupe) {
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(tenantId));
        vars.put("planName", target.name());
        if (cls == Classification.UPGRADE) {
            vars.put("amount", NoticeVariables.amount(amount));
            outbox.enqueue(NotificationKind.UPGRADE_APPLIED, "upgrade-applied:" + dedupe, tenantId, vars);
        } else {
            vars.put("interval", interval.name());
            vars.put("amount", NoticeVariables.amount(target.price(interval)));
            outbox.enqueue(NotificationKind.DOWNGRADE_APPLIED, "downgrade-applied:" + dedupe, tenantId, vars);
        }
    }

    /** A finished outcome with a fresh summary. Reads after the state change inside the same transaction. */
    private Prep done(int status, String outcome, Classification cls, Payment payment, long tenantId) {
        PaymentView view = payment == null ? null : paymentViews.view(tenantId, payment.id()).orElse(null);
        return new Prep(new Result(status, new ChangeResult(outcome, cls.name(), view, summaries.build(tenantId, clock.now()))), null, null);
    }

    // ------------------------------------------------------------------------------------------------ charge (no transaction)

    private Result resolveCharge(MemberCaller.Caller caller, Prep prep) {
        Payment pay = prep.payment();
        BillingEnvironment env = prep.env();
        boolean refused = false;
        PaystackResult<Transaction> r = sendCharge(env, pay);
        if (r instanceof PaystackResult.KeyRejected<Transaction> || r instanceof PaystackResult.NotConfigured<Transaction>) {
            abortNotSent(pay, caller.actor());
            throw BillingErrors.billingNotConfigured(); // OUR key is wrong: a platform fault, nothing was charged
        }
        if (r instanceof PaystackResult.Unavailable<Transaction> u) {
            if (u.reason() == PaystackResult.Reason.CIRCUIT_OPEN || u.reason() == PaystackResult.Reason.BULKHEAD_FULL
                    || u.reason() == PaystackResult.Reason.CONNECT_FAILED) {
                abortNotSent(pay, caller.actor());
                throw BillingErrors.providerUnavailable(); // nothing was sent: retry freely
            }
            // a 5xx or a rate limit: the charge MAY have been processed. It is never aborted here, not even when verify says the reference is
            // unknown (billing.md 21 item 30): it stays PENDING (202), blocks every other change, and the webhook / reconciliation decide
        }
        refused = r instanceof PaystackResult.Rejected<Transaction>;
        PaystackResult<Transaction> v = paystack.verify(env, pay.reference());
        if (v instanceof PaystackResult.Ok<Transaction> ok && ok.value() != null) {
            return applyVerified(caller, env, pay, ok.value());
        }
        if (v instanceof PaystackResult.Rejected<Transaction> rej && rej.httpStatus() == 404) {
            if (refused) { // refused AND unknown to Paystack: the charge never existed (billing.md 21 item 30)
                tx.executeWithoutResult(s -> paymentApply.applyRejectedCharge(env, pay.reference(), caller.actor()));
                throw BillingErrors.paymentFailed(failedView(caller.tenantId(), pay));
            }
        }
        meters.counter("shopfi.billing.charge.unresolved").increment();
        return pending(caller, pay);
    }

    private PaystackResult<Transaction> sendCharge(BillingEnvironment env, Payment pay) {
        Optional<AuthorizationStore.ChargeToken> token = authorizations.chargeToken(pay.tenantId(), env);
        if (token.isEmpty()) {
            return new PaystackResult.Rejected<>(0); // no usable card: verified below like any refusal (a Rejected is never proof)
        }
        return paystack.chargeAuthorization(env, new ChargeCommand(pay.customerEmail(), pay.amountPesewas(), token.get().chargeCode(), pay.reference()));
    }

    private Result applyVerified(MemberCaller.Caller caller, BillingEnvironment env, Payment pay, Transaction t) {
        PaymentApplyService.Outcome o = tx.execute(s -> paymentApply.applyVerifiedCharge(env, t, caller.actor()));
        if (o == PaymentApplyService.Outcome.VERIFY_MISMATCH) {
            return mismatched(caller, env, pay, t);
        }
        if (o == PaymentApplyService.Outcome.SUCCEEDED || o == PaymentApplyService.Outcome.ALREADY_APPLIED) {
            if ("success".equals(t.status())) {
                return new Result(200, new ChangeResult("APPLIED", Classification.UPGRADE.name(), view(caller.tenantId(), pay), summary(caller)));
            }
            throw BillingErrors.paymentFailed(failedView(caller.tenantId(), pay));
        }
        if (o == PaymentApplyService.Outcome.FAILED) {
            throw BillingErrors.paymentFailed(failedView(caller.tenantId(), pay));
        }
        return pending(caller, pay);
    }

    /**
     * Paystack's verified answer disagrees with our row (amount, currency or customer): the payment was flagged by the apply path;
     * a finding is raised for ops, the payment ends FAILED (it must not block the subscription's one in-flight slot for ever) and
     * the in-flight marker goes back. Nothing about the plan changes.
     */
    private Result mismatched(MemberCaller.Caller caller, BillingEnvironment env, Payment pay, Transaction t) {
        tx.executeWithoutResult(s -> {
            subscriptions.lock(pay.tenantId());
            findings.raise(env, "STATUS_MISMATCH", pay.reference(), "verify-mismatch", pay.tenantId(), pay.tenantSlug(), pay.status(),
                    pay.amountPesewas(), t.status(), t.amountPesewas(), null);
            payments.markFailed(pay.id(), "VERIFICATION_MISMATCH", clock.now());
            state.submitIfLegal(pay.tenantId(), BillingEvent.of(BillingEventType.CHARGE_RELEASED, clock.now()), caller.actor(), pay.reference(),
                    "upgrade charge verified with a different amount, currency or customer");
        });
        meters.counter("shopfi.billing.charge.verify-mismatch").increment();
        throw BillingErrors.paymentFailed(failedView(caller.tenantId(), pay));
    }

    /** Nothing reached Paystack: the payment row ends FAILED and the in-flight marker goes back, in one transaction. */
    private void abortNotSent(Payment pay, BillingActor actor) {
        tx.executeWithoutResult(s -> {
            subscriptions.lock(pay.tenantId());
            payments.markFailed(pay.id(), "PROVIDER_ERROR", clock.now());
            state.submitIfLegal(pay.tenantId(), BillingEvent.of(BillingEventType.CHARGE_RELEASED, clock.now()), actor, pay.reference(),
                    "the upgrade charge was never sent");
        });
        meters.counter("shopfi.billing.charge.not-sent").increment();
    }

    private Result pending(MemberCaller.Caller caller, Payment pay) {
        return new Result(202, new ChangeResult("PAYMENT_PENDING", Classification.UPGRADE.name(), view(caller.tenantId(), pay), summary(caller)));
    }

    private PaymentView view(long tenantId, Payment pay) {
        return paymentViews.view(tenantId, pay.id()).orElse(null);
    }

    private Object failedView(long tenantId, Payment pay) {
        PaymentView v = view(tenantId, pay);
        return v == null ? Map.of() : v;
    }

    private MemberViews.BillingSummary summary(MemberCaller.Caller caller) {
        return summaries.full(caller.tenantId());
    }

    private static Instant sec(Instant i) {
        return i == null ? null : i.truncatedTo(ChronoUnit.SECONDS);
    }
}
