package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.console.AdminActions.Action;
import com.example.perfume_budget.platform.billing.console.AdminRequests.ActionRequest;
import com.example.perfume_budget.platform.billing.job.ChargeRunner;
import com.example.perfume_budget.platform.billing.job.RenewalService;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog.CatalogPlan;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.member.MemberBillingGate;
import com.example.perfume_budget.platform.billing.member.MemberCaller;
import com.example.perfume_budget.platform.billing.member.MemberSummaryService;
import com.example.perfume_budget.platform.billing.member.PlanChangeService;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.IllegalBillingTransitionException;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import com.example.perfume_budget.entitlement.NotPlanGated;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The manual actions of the platform console (billing.md 7.11, 11.3). Every action is a SUPER_ADMIN's decision with a reason: it runs
 * through {@code SubscriptionStateService} (the sole writer; the E-table decides legality) on the version the console loaded, is audited
 * with the real admin as actor, evicts the cache after commit, and answers with the new detail. The legal set is
 * {@link AdminActions}, the same function that lists {@code allowedActions}. The two money actions (a charged plan change and a payment
 * retry) use the normal charge paths ({@code PlanChangeService}, {@code RenewalService} + {@code ChargeRunner}); a charge in flight, and
 * above all a FLAGGED one, refuses them ({@code 409 PAYMENT_PENDING}); a flagged payment is never retried, re-sent or re-verified here.
 */
@Service
@NotPlanGated(reason = "platform-scope billing admin action: master tables and Paystack only, never a tenant schema or a gated service")
public class AdminActionService {

    /** The outcome: 200, or 202 when a charge's outcome is not known yet (it stays PENDING and is finished by verify, webhook or reconciliation). */
    public record Result(int status, ConsoleViews.SubscriptionDetail detail) {
    }

    private final SubscriptionStateService state;
    private final SubscriptionRepository subscriptions;
    private final SubscriptionConsoleService console;
    private final BillingPlanCatalog catalog;
    private final BillingClock clock;
    private final BillingOutboxService outbox;
    private final NoticeVariables notices;
    private final PlanChangeService planChanges;
    private final RenewalService renewals;
    private final ChargeRunner runner;
    private final AuthorizationStore authorizations;
    private final BillingPaymentRepository payments;
    private final BillingAuditService audit;
    private final MemberBillingGate gate;
    private final TransactionTemplate tx;

    public AdminActionService(SubscriptionStateService state, SubscriptionRepository subscriptions, SubscriptionConsoleService console,
                              BillingPlanCatalog catalog, BillingClock clock, BillingOutboxService outbox, NoticeVariables notices,
                              PlanChangeService planChanges, RenewalService renewals, ChargeRunner runner, AuthorizationStore authorizations,
                              BillingPaymentRepository payments, BillingAuditService audit, MemberBillingGate gate,
                              PlatformTransactionManager txManager) {
        this.state = state;
        this.subscriptions = subscriptions;
        this.console = console;
        this.catalog = catalog;
        this.clock = clock;
        this.outbox = outbox;
        this.notices = notices;
        this.planChanges = planChanges;
        this.renewals = renewals;
        this.runner = runner;
        this.authorizations = authorizations;
        this.payments = payments;
        this.audit = audit;
        this.gate = gate;
        this.tx = new TransactionTemplate(txManager);
    }

    public Result perform(ConsoleViews.TenantRef tenant, ActionRequest r, BillingActor admin) {
        Instant now = clock.now();
        if (r.action() == Action.RETRY_PAYMENT_NOW) {
            return retryNow(tenant, r, admin);
        }
        if (r.action() == Action.CHANGE_PLAN && r.charge()) {
            return changePlanCharged(tenant, r, admin);
        }
        Step step = switch (r.action()) {
            case ACTIVATE -> this::activate;
            case RESTRICT -> this::restrict;
            case RESTORE -> this::restore;
            case EXTEND_TRIAL -> this::extendTrial;
            case CANCEL_NOW -> this::cancelNow;
            case CANCEL_AT_PERIOD_END -> this::cancelAtPeriodEnd;
            case REACTIVATE -> this::reactivate;
            case CLEAR_PENDING_CHANGE -> this::clearPending;
            case CHANGE_PLAN -> this::changePlan;
            default -> throw new IllegalStateException("not an action of this endpoint");
        };
        return new Result(simple(tenant, r, admin, now, step), console.detail(tenant));
    }

    /** What an action does inside the transaction that holds the subscription row; returns the HTTP status (always 200 here). */
    @FunctionalInterface
    private interface Step {
        void apply(Ctx c);
    }

    private record Ctx(ConsoleViews.TenantRef tenant, ActionRequest r, BillingActor admin, Instant now, SubState before) {
    }

    private int simple(ConsoleViews.TenantRef tenant, ActionRequest r, BillingActor admin, Instant now, Step step) {
        tx.executeWithoutResult(s -> {
            SubState before = subscriptions.lock(tenant.id()).orElse(null);
            requireVersion(before, r.expectedVersion());
            require(r.action(), before != null ? before : synth(tenant.id()), releasable(tenant.id(), now));
            step.apply(new Ctx(tenant, r, admin, now, before));
        });
        return 200;
    }

    /** A tenant without a row: the state function runs on the legacy projection; the first event creates the MANUAL row (version 0). */
    private SubState synth(long tenantId) {
        return console.legacyState(tenantId);
    }

    private boolean releasable(long tenantId, Instant now) {
        return console.releasable(tenantId, now).isPresent();
    }

    private void require(Action action, SubState s, boolean releasable) {
        if (!AdminActions.isAllowed(action, s, releasable)) {
            throw BillingErrors.actionNotAllowed(action.name(), s.lifecycle().name(), s.access().name());
        }
    }

    private static void requireVersion(SubState s, int expected) {
        int current = s == null ? 0 : s.version();
        if (current != expected) {
            throw BillingErrors.subscriptionVersionConflict(expected, current);
        }
    }

    private void noPaymentInFlight(long tenantId) {
        payments.inFlightId(tenantId).ifPresent(id -> {
            throw BillingErrors.paymentPending(id, payments);
        });
    }

    private SubscriptionStateService.Applied submit(Ctx c, BillingEvent e, String auditAction) {
        try {
            return state.submitChecked(c.tenant().id(), c.r().expectedVersion(), e, c.admin(), null, c.r().reason(), auditAction);
        } catch (IllegalBillingTransitionException ex) {
            SubState s = c.before() != null ? c.before() : synth(c.tenant().id());
            throw BillingErrors.actionNotAllowed(c.r().action().name(), s.lifecycle().name(), s.access().name());
        }
    }

    // ------------------------------------------------------------------------------------------------------------ the actions

    private void activate(Ctx c) {
        noPaymentInFlight(c.tenant().id());
        submit(c, BillingEvent.of(BillingEventType.ADMIN_ACTIVATED, c.now()).withNextBillingAt(c.r().until()), "ADMIN_ACTIVATED");
    }

    private void restrict(Ctx c) {
        SubscriptionStateService.Applied a = submit(c, BillingEvent.of(BillingEventType.ACCESS_RESTRICTED_MANUAL, c.now()), "ADMIN_RESTRICTED");
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(c.tenant().id()));
        vars.put("billingUrl", "/admin/settings/billing");
        outbox.enqueue(NotificationKind.ACCESS_RESTRICTED, "access-restricted:" + c.tenant().id() + ":admin" + a.after().version(), c.tenant().id(), vars);
    }

    private void restore(Ctx c) {
        submit(c, BillingEvent.of(BillingEventType.ACCESS_RESTORED_MANUAL, c.now()), "ADMIN_RESTORED");
    }

    private void extendTrial(Ctx c) {
        SubState s = c.before();
        Instant current = s == null ? null : s.trialEndsAt();
        if (current != null && !c.r().trialEndsAt().isAfter(current)) {
            throw new PlanValidationException("trialEndsAt", "must be later than the current trial end");
        }
        submit(c, BillingEvent.of(BillingEventType.TRIAL_EXTENDED, c.now()).withTrialEndsAt(c.r().trialEndsAt()), "TRIAL_EXTENDED");
        outbox.cancelUnsentTrialNotices(c.tenant().id(), current);
    }

    private void changePlan(Ctx c) {
        long planId = c.r().planId();
        CatalogPlan target = catalog.find(planId).orElseThrow(() -> new PlanValidationException("planId", "unknown plan"));
        SubState s = c.before() != null ? c.before() : synth(c.tenant().id());
        BillingInterval interval = c.r().interval() != null ? c.r().interval() : s.interval();
        if (!c.r().allowInactive() && !(target.active() && target.isPublic()) && target.id() != s.planId()) {
            throw BillingErrors.changeNotAllowed("PLAN_NOT_PURCHASABLE");
        }
        submit(c, BillingEvent.of(BillingEventType.PLAN_CHANGED, c.now()).withViaAdmin(true).withPlan(target.id(), interval)
                .withLockedPrice(target.price(interval)), "ADMIN_PLAN_CHANGED");
    }

    private void cancelNow(Ctx c) {
        submit(c, BillingEvent.of(BillingEventType.CANCEL_EFFECTIVE, c.now()), "SUBSCRIPTION_ENDED");
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(c.tenant().id()));
        vars.put("effectiveAt", c.now().toString());
        outbox.enqueue(NotificationKind.SUBSCRIPTION_ENDED, "subscription-ended:" + c.tenant().id() + ":" + c.now().getEpochSecond(), c.tenant().id(), vars);
    }

    private void cancelAtPeriodEnd(Ctx c) {
        SubscriptionStateService.Applied a = submit(c, BillingEvent.of(BillingEventType.CANCEL_REQUESTED, c.now()), "CANCELLATION_REQUESTED");
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(c.tenant().id()));
        vars.put("effectiveAt", String.valueOf(MemberSummaryService.cancelEffectiveAt(a.after())));
        outbox.enqueue(NotificationKind.CANCELLATION_SCHEDULED, "cancellation-scheduled:" + c.tenant().id() + ":" + a.after().version(), c.tenant().id(), vars);
    }

    private void reactivate(Ctx c) {
        SubscriptionStateService.Applied a = submit(c, BillingEvent.of(BillingEventType.CANCEL_REVERSED, c.now()), "CANCELLATION_REVERSED");
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(c.tenant().id()));
        vars.put("planName", catalog.find(a.after().planId()).map(CatalogPlan::name).orElse(""));
        outbox.enqueue(NotificationKind.CANCELLATION_REVERSED, "cancellation-reversed:" + c.tenant().id() + ":" + a.after().version(), c.tenant().id(), vars);
    }

    private void clearPending(Ctx c) {
        submit(c, BillingEvent.of(BillingEventType.PENDING_CHANGE_CLEARED, c.now()), "PENDING_CHANGE_CLEARED");
    }

    // ------------------------------------------------------------------------------------------------------------ money actions

    /**
     * CHANGE_PLAN with {@code charge: true}: the member's prorated path with the console as caller. Its own rows are audited with the admin
     * as actor; one more row records the admin's REASON and the plan before and after (the member path has no reason to record).
     */
    private Result changePlanCharged(ConsoleViews.TenantRef tenant, ActionRequest r, BillingActor admin) {
        SubState before = subscriptions.find(tenant.id()).orElse(null);
        require(Action.CHANGE_PLAN, before == null ? synth(tenant.id()) : before, false);
        BillingInterval interval = r.interval() != null ? r.interval() : (before == null ? BillingInterval.MONTHLY : before.interval());
        PlanChangeService.Result res = planChanges.applyByAdmin(MemberCaller.Caller.byAdmin(tenant.id(), tenant.slug(), admin), r.planId(), interval,
                r.expectedVersion(), r.allowInactive());
        String outcome = res.body().outcome();
        tx.executeWithoutResult(s -> {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("planId", before == null ? null : before.planId());
            b.put("interval", before == null ? null : before.interval().name());
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("planId", r.planId());
            a.put("interval", interval.name());
            a.put("outcome", outcome);
            audit.write(admin, tenant.id(), tenant.slug(), outcome.equals("PAYMENT_PENDING") ? "ADMIN_PLAN_CHANGE_PENDING" : "ADMIN_PLAN_CHANGED", null,
                    r.reason(), b, a);
        });
        return new Result(res.status() == 202 ? 202 : 200, console.detail(tenant));
    }

    /** RETRY_PAYMENT_NOW: ONE attempt through the section 8 path with the card on file; never over a payment in flight or a flagged one. */
    private Result retryNow(ConsoleViews.TenantRef tenant, ActionRequest r, BillingActor admin) {
        BillingSettingsData cfg = gate.require();
        Instant now = clock.now();
        RenewalService.Started started = tx.execute(s -> {
            SubState sub = subscriptions.lock(tenant.id()).orElse(null);
            requireVersion(sub, r.expectedVersion());
            SubState view = sub != null ? sub : synth(tenant.id());
            require(Action.RETRY_PAYMENT_NOW, view, releasable(tenant.id(), now));
            BillingEnvironment env = view.environment() != null ? BillingEnvironment.valueOf(view.environment()) : cfg.activeEnvironment();
            payments.inFlightId(tenant.id()).ifPresent(id -> {
                throw BillingErrors.paymentPending(id, payments);
            });
            if (authorizations.chargeToken(tenant.id(), env).isEmpty()) {
                throw BillingErrors.cardRequired();
            }
            RenewalService.Started st = renewals.startMemberAttempt(tenant.id(), now, cfg);
            if (st.payment() == null) {
                if ("PAYMENT_UNDER_REVIEW".equals(st.refusal())) {
                    throw BillingErrors.paymentUnderReview(st.blockingPaymentId());
                }
                if ("PAYMENT_PENDING".equals(st.refusal())) {
                    throw BillingErrors.paymentPending(st.blockingPaymentId(), payments);
                }
                throw BillingErrors.actionNotAllowed(Action.RETRY_PAYMENT_NOW.name(), view.lifecycle().name(), view.access().name());
            }
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("attemptNo", st.payment().attemptNo());
            audit.write(admin, tenant.id(), tenant.slug(), "ADMIN_PAYMENT_RETRY", st.payment().reference(), r.reason(), null, after);
            return st;
        });
        Payment attempt = started.payment();
        runner.run(attempt, true);
        boolean unresolved = payments.findById(attempt.id()).map(Payment::inFlight).orElse(false);
        return new Result(unresolved ? 202 : 200, console.detail(tenant));
    }

    static boolean live(SubState s) {
        return s.lifecycle() != LifecycleStatus.CANCELED && s.lifecycle() != LifecycleStatus.EXPIRED;
    }
}
