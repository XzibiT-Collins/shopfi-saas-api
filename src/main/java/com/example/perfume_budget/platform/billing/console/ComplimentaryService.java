package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.platform.billing.BillingClock;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog.CatalogPlan;
import com.example.perfume_budget.platform.billing.ledger.FailurePolicy;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.IllegalBillingTransitionException;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import com.example.perfume_budget.platform.plan.PlanValidationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Complimentary plans and the two timed ends of the console's states (billing.md 7.9, 7.11). Grant (E16) and end (E17) are SUPER_ADMIN
 * actions on the version the console loaded; the SAME end runs from the billing round when {@code until} passes, with the system as
 * actor. A manual fixed term ({@code ACTIVATE} with {@code until}, E12) is ended by the round too.
 *
 * <p><b>The end of a complimentary plan.</b> With a usable card in the subscription's environment the paid subscription resumes: ACTIVE,
 * PAYSTACK, the period start and end are the end instant (the billed point), {@code next_billing_at} and the anchor are the end instant,
 * so the renewal job charges ONE renewal of the granted plan at its price lock (the price of the grant) in its next round, under the
 * normal failure policy. Without a card the failure policy {@code NO_CARD} starts (PAST_DUE, FAILED, GRACE, the grace from the settings,
 * the billed point is the end instant): zero attempts, reminders ask for a card, and a card verified during the grace is charged ONE
 * renewal for the term that starts at the end instant (billing.md 8.7, {@code RenewalService.prepareRetry}). With {@code graceDays = 0}
 * the access is restricted by the next round. Nothing is charged by the end itself.
 */
@Service
@NotPlanGated(reason = "platform-scope billing admin action and job: master tables only, never a tenant schema or a gated service")
public class ComplimentaryService {

    private static final int BATCH = 50;

    private final SubscriptionStateService state;
    private final SubscriptionRepository subscriptions;
    private final SubscriptionConsoleService console;
    private final BillingPlanCatalog catalog;
    private final BillingClock clock;
    private final BillingSettingsService settings;
    private final BillingOutboxService outbox;
    private final NoticeVariables notices;
    private final AuthorizationStore authorizations;
    private final BillingPaymentRepository payments;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public ComplimentaryService(SubscriptionStateService state, SubscriptionRepository subscriptions, SubscriptionConsoleService console,
                                BillingPlanCatalog catalog, BillingClock clock, BillingSettingsService settings, BillingOutboxService outbox,
                                NoticeVariables notices, AuthorizationStore authorizations, BillingPaymentRepository payments, JdbcTemplate jdbc,
                                PlatformTransactionManager txManager) {
        this.state = state;
        this.subscriptions = subscriptions;
        this.console = console;
        this.catalog = catalog;
        this.clock = clock;
        this.settings = settings;
        this.outbox = outbox;
        this.notices = notices;
        this.authorizations = authorizations;
        this.payments = payments;
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
    }

    // ------------------------------------------------------------------------------------------------------------ grant

    public ConsoleViews.SubscriptionDetail grant(ConsoleViews.TenantRef tenant, AdminRequests.GrantRequest r, BillingActor admin) {
        Instant now = clock.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS); // schedules are whole seconds (8.2)
        CatalogPlan plan = catalog.find(r.planId()).orElseThrow(() -> new PlanValidationException("planId", "unknown plan"));
        if (!r.allowInactive() && !(plan.active() && plan.isPublic())) {
            throw BillingErrors.changeNotAllowed("PLAN_NOT_PURCHASABLE");
        }
        tx.executeWithoutResult(s -> {
            SubState before = subscriptions.lock(tenant.id()).orElse(null);
            int current = before == null ? 0 : before.version();
            if (current != r.expectedVersion()) {
                throw BillingErrors.subscriptionVersionConflict(r.expectedVersion(), current);
            }
            // a charge in flight would settle into a complimentary subscription and be flagged for refund review: resolve or release it first
            payments.inFlightId(tenant.id()).ifPresent(id -> {
                throw BillingErrors.paymentPending(id, payments);
            });
            BillingInterval interval = before == null ? BillingInterval.MONTHLY : before.interval();
            SubscriptionStateService.Applied a;
            try {
                a = state.submitChecked(tenant.id(), r.expectedVersion(), BillingEvent.of(BillingEventType.COMPLIMENTARY_GRANTED, now)
                        .withPlan(plan.id(), interval).withLockedPrice(plan.price(interval)).withComplimentaryUntil(r.until()), admin, null,
                        r.reason(), "COMPLIMENTARY_GRANTED");
            } catch (IllegalBillingTransitionException e) {
                throw BillingErrors.actionNotAllowed(AdminActions.Action.GRANT_COMPLIMENTARY.name(), before == null ? "NONE" : before.lifecycle().name(),
                        before == null ? "NONE" : before.access().name());
            }
            Map<String, String> vars = new LinkedHashMap<>(notices.shop(tenant.id()));
            vars.put("planName", plan.name());
            if (r.until() != null) {
                vars.put("effectiveAt", r.until().toString());
            }
            outbox.enqueue(NotificationKind.COMPLIMENTARY_STARTED, "complimentary-started:" + tenant.id() + ":" + a.after().version(), tenant.id(), vars);
        });
        return console.detail(tenant);
    }

    // ------------------------------------------------------------------------------------------------------------ end

    public ConsoleViews.SubscriptionDetail end(ConsoleViews.TenantRef tenant, AdminRequests.EndRequest r, BillingActor admin) {
        tx.executeWithoutResult(s -> {
            SubState before = subscriptions.lock(tenant.id()).orElse(null);
            int current = before == null ? 0 : before.version();
            if (current != r.expectedVersion()) {
                throw BillingErrors.subscriptionVersionConflict(r.expectedVersion(), current);
            }
            if (before == null || !before.complimentary()) {
                throw new ApiCodeException(HttpStatus.CONFLICT, "NOT_COMPLIMENTARY", "This subscription is not on a complimentary plan.");
            }
            endLocked(before, clock.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS), admin, r.reason());
        });
        return console.detail(tenant);
    }

    /** E17 for a locked, complimentary subscription (the caller holds the row lock in the current transaction). */
    private void endLocked(SubState s, Instant now, BillingActor actor, String reason) {
        BillingSettingsData cfg = settings.current();
        BillingEnvironment env = s.environment() != null ? BillingEnvironment.valueOf(s.environment()) : cfg.activeEnvironment();
        boolean card = s.mode() == BillingMode.PAYSTACK && authorizations.chargeToken(s.tenantId(), env).isPresent();
        BillingEvent e = BillingEvent.of(BillingEventType.COMPLIMENTARY_ENDED, now).withHasCard(card).withAnchorAt(now);
        if (card) {
            e = e.withPeriod(now, now).withNextBillingAt(now).withEnvironment(env.name());
        } else {
            Instant graceEnd = FailurePolicy.graceEnd(cfg, now);
            e = e.withGraceEndsAt(graceEnd != null ? graceEnd : now);
        }
        SubscriptionStateService.Applied a = state.submitChecked(s.tenantId(), s.version(), e, actor, null, reason, "COMPLIMENTARY_ENDED");
        CatalogPlan plan = catalog.find(a.after().planId()).orElse(null);
        Map<String, String> vars = new LinkedHashMap<>(notices.shop(s.tenantId()));
        vars.put("planName", plan == null ? "" : plan.name());
        outbox.enqueue(NotificationKind.COMPLIMENTARY_ENDED, "complimentary-ended:" + s.tenantId() + ":" + now.getEpochSecond(), s.tenantId(), vars);
        if (!card) {
            Map<String, String> grace = new LinkedHashMap<>(notices.shop(s.tenantId()));
            grace.put("graceEndsAt", String.valueOf(a.after().graceEndsAt()));
            grace.put("billingUrl", "/admin/settings/billing");
            outbox.enqueue(NotificationKind.GRACE_STARTED, "grace-started:" + s.tenantId() + ":" + now.getEpochSecond(), s.tenantId(), grace);
        }
    }

    // ------------------------------------------------------------------------------------------------------------ the round's jobs

    /** The billing round: complimentary terms whose {@code until} has passed (E17, actor SYSTEM). @return how many ended */
    public int endDueComplimentary(Instant now, int limit) {
        List<Long> due = jdbc.queryForList("SELECT tenant_id FROM master.tenant_subscriptions WHERE complimentary AND complimentary_until IS NOT NULL "
                + "AND complimentary_until <= ? ORDER BY complimentary_until LIMIT ?", Long.class, java.sql.Timestamp.from(now), limit > 0 ? limit : BATCH);
        int n = 0;
        for (Long id : due) {
            Boolean ended = tx.execute(s -> {
                SubState cur = subscriptions.lockSkipLocked(id).orElse(null);
                if (cur == null || !cur.complimentary() || cur.complimentaryUntil() == null || cur.complimentaryUntil().isAfter(now)) {
                    return false;
                }
                endLocked(cur, now, BillingActor.SYSTEM, "complimentary term ended");
                return true;
            });
            if (Boolean.TRUE.equals(ended)) {
                n++;
            }
        }
        return n;
    }

    /** The billing round: a manual fixed term ({@code ACTIVATE} with {@code until}, E12, actor SYSTEM). @return how many ended */
    public int endDueManualTerms(Instant now, int limit) {
        List<Long> due = jdbc.queryForList("SELECT tenant_id FROM master.tenant_subscriptions WHERE billing_mode = 'MANUAL' AND lifecycle_status = 'ACTIVE' "
                + "AND NOT complimentary AND next_billing_at IS NOT NULL AND next_billing_at <= ? ORDER BY next_billing_at LIMIT ?",
                Long.class, java.sql.Timestamp.from(now), limit > 0 ? limit : BATCH);
        int n = 0;
        for (Long id : due) {
            Boolean ended = tx.execute(s -> {
                SubState cur = subscriptions.lockSkipLocked(id).orElse(null);
                if (cur == null || cur.complimentary() || cur.mode() != BillingMode.MANUAL || cur.nextBillingAt() == null || cur.nextBillingAt().isAfter(now)) {
                    return false;
                }
                state.submit(id, BillingEvent.of(BillingEventType.TERM_ENDED, now), BillingActor.SYSTEM, null, "manual term ended");
                Map<String, String> vars = new LinkedHashMap<>(notices.shop(id));
                vars.put("effectiveAt", now.toString());
                outbox.enqueue(NotificationKind.SUBSCRIPTION_ENDED, "subscription-ended:" + id + ":" + now.getEpochSecond(), id, vars);
                return true;
            });
            if (Boolean.TRUE.equals(ended)) {
                n++;
            }
        }
        return n;
    }
}
