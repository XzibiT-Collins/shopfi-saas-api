package com.example.perfume_budget.platform.billing.state;

import com.example.perfume_budget.entitlement.AccessState;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.audit.BillingAuditService;
import com.example.perfume_budget.platform.enums.SubscriptionStatus;
import com.example.perfume_budget.platform.plan.events.TenantSubscriptionChangedEvent;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * THE single writer of {@code master.tenant_subscriptions} and of the {@code tenants} projection columns
 * {@code subscription_status}, {@code trial_ends_at}, {@code access_state}, {@code billing_managed} (billing.md 3.3; the
 * {@code SoleWriterScanTest} enforces it). Callers (jobs, the webhook worker, member and admin API, the PLAN-01 bridge) submit
 * events; in ONE transaction the service locks the subscription row ({@code FOR UPDATE}), validates the transition (the pure
 * {@link SubscriptionTransitions}), writes the row and the projection, writes the audit row and publishes
 * {@link TenantSubscriptionChangedEvent} (cache eviction after commit through the generation-guarded cache).
 */
@Service
public class SubscriptionStateService {

    private final SubscriptionRepository repository;
    private final JdbcTemplate jdbc;
    private final BillingAuditService audit;
    private final SubscriptionHistoryWriter history;
    private final ApplicationEventPublisher events;
    private final com.example.perfume_budget.platform.billing.settings.BillingHealthService health;
    private final com.example.perfume_budget.platform.billing.BillingClock clock;
    /** PLAN-08g (billing.md 7.13.5): queues FIRST_PAYMENT_REQUIRED for a MANUAL store created awaiting payment while payable now. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.example.perfume_budget.platform.billing.lock.ManualAwaitingNotice manualAwaitingNotice;
    @PersistenceContext
    private EntityManager em;

    public SubscriptionStateService(SubscriptionRepository repository, JdbcTemplate jdbc, BillingAuditService audit,
                                    SubscriptionHistoryWriter history,
                                    ApplicationEventPublisher events,
                                    com.example.perfume_budget.platform.billing.settings.BillingHealthService health,
                                    com.example.perfume_budget.platform.billing.BillingClock clock) {
        this.health = health;
        this.clock = clock;
        this.repository = repository;
        this.jdbc = jdbc;
        this.audit = audit;
        this.history = history;
        this.events = events;
    }

    /** The result of an accepted event. */
    public record Applied(SubState before, SubState after, boolean changed) {
    }

    /**
     * Applies {@code event} to the tenant's subscription. A tenant without a subscription row first gets its MANUAL row
     * from the legacy projection (billing.md 3.1 item 6). Illegal transition: {@link IllegalBillingTransitionException},
     * nothing written (the transaction rolls back).
     */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Applied submit(long tenantId, BillingEvent event, BillingActor actor, String reference, String reason) {
        SubState before = lockOrCreateManual(tenantId);
        SubState next = applyEvent(before, event);
        List<String> broken = StateInvariants.violations(next);
        if (!broken.isEmpty()) {
            throw new IllegalStateException("transition " + event.type() + " would break invariant " + broken);
        }
        return persist(before, next, event.type(), actor, reference, reason, auditAction(event.type()), event.now());
    }

    /** As {@link #submit} with the audit action of the CALLER's flow (for example {@code PLAN_CHANGE_APPLIED} for a scheduled change). */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Applied submitAs(long tenantId, BillingEvent event, BillingActor actor, String reference, String reason, String auditAction) {
        SubState before = lockOrCreateManual(tenantId);
        SubState next = applyEvent(before, event);
        List<String> broken = StateInvariants.violations(next);
        if (!broken.isEmpty()) {
            throw new IllegalStateException("transition " + event.type() + " would break invariant " + broken);
        }
        return persist(before, next, event.type(), actor, reference, reason, auditAction, event.now());
    }

    /**
     * BILL-06: an ADMIN event applied to the version the console loaded. The row is locked first, so a stale {@code expectedVersion}
     * is {@code 409 SUBSCRIPTION_VERSION_CONFLICT} and nothing is written; a tenant without a row gets its MANUAL row (version 0).
     */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Applied submitChecked(long tenantId, int expectedVersion, BillingEvent event, BillingActor actor, String reference,
                                 String reason, String auditAction) {
        SubState before = lockOrCreateManual(tenantId);
        if (before.version() != expectedVersion) {
            throw com.example.perfume_budget.platform.billing.BillingErrors.subscriptionVersionConflict(expectedVersion, before.version());
        }
        SubState next = applyEvent(before, event);
        List<String> broken = StateInvariants.violations(next);
        if (!broken.isEmpty()) {
            throw new IllegalStateException("transition " + event.type() + " would break invariant " + broken);
        }
        return persist(before, next, event.type(), actor, reference, reason, auditAction == null ? auditAction(event.type()) : auditAction, event.now());
    }

    /**
     * As {@link #submit} but an event that is illegal for the current state is NOT thrown through the transactional proxy (that
     * would mark the caller's transaction rollback-only): it is reported as an empty result and nothing is written. Used by
     * the webhook worker and reconciliation, where an out-of-order event is a normal case that must never regress state.
     */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public java.util.Optional<Applied> submitIfLegal(long tenantId, BillingEvent event, BillingActor actor, String reference, String reason) {
        return submitIfLegalAs(tenantId, event, actor, reference, reason, null);
    }

    /** As {@link #submitIfLegal} with the audit action of the caller's flow ({@code null} = the event's default action). */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public java.util.Optional<Applied> submitIfLegalAs(long tenantId, BillingEvent event, BillingActor actor, String reference,
                                                       String reason, String auditAction) {
        SubState before = lockOrCreateManual(tenantId);
        try {
            SubscriptionTransitions.apply(before, event);
        } catch (IllegalBillingTransitionException e) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(auditAction == null ? submit(tenantId, event, actor, reference, reason)
                : submitAs(tenantId, event, actor, reference, reason, auditAction));
    }

    /** E1: creates the subscription of a tenant that has none (BILL-02 provisioning with a card). */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Applied startTrial(long tenantId, BillingEvent event, BillingActor actor) {
        if (repository.lock(tenantId).isPresent()) {
            throw new IllegalBillingTransitionException(BillingEventType.TRIAL_STARTED, repository.find(tenantId).orElse(null));
        }
        SubState next = SubscriptionTransitions.trialStarted(tenantId, event);
        repository.insert(next);
        return persist(null, next, BillingEventType.TRIAL_STARTED, actor, null, null, "SUBSCRIPTION_CREATED", event.now());
    }

    /** E21 (PLAN-07a): creates the AWAITING_PAYMENT / LOCKED subscription of a store provisioned without a free trial. */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Applied startAwaitingPayment(long tenantId, BillingEvent event, BillingActor actor) {
        if (repository.lock(tenantId).isPresent()) {
            throw new IllegalBillingTransitionException(BillingEventType.AWAITING_PAYMENT_STARTED, repository.find(tenantId).orElse(null));
        }
        SubState next = SubscriptionTransitions.awaitingPaymentStarted(tenantId, event);
        List<String> broken = StateInvariants.violations(next);
        if (!broken.isEmpty()) {
            throw new IllegalStateException("AWAITING_PAYMENT_STARTED would break invariant " + broken);
        }
        repository.insert(next);
        return persist(null, next, BillingEventType.AWAITING_PAYMENT_STARTED, actor, null, null, "SUBSCRIPTION_CREATED", event.now());
    }

    /**
     * The PLAN-01 bridge: plan, status and trial end of a MANUAL (or ended) subscription, ONE audited change. Refused with
     * an ApiCodeException BILLING_MANAGED for a PAYSTACK subscription that is still live (409 BILLING_MANAGED).
     */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Applied applyBridge(long tenantId, long planId, SubscriptionStatus targetStatus, Instant trialEndsAt, Instant now,
                               BillingActor actor, String reason) {
        SubState before = lockOrCreateManual(tenantId);
        // a store awaiting its first payment is opened by the billing console only (ACTIVATE / GRANT_COMPLIMENTARY), whatever its mode
        if ((before.mode() == BillingMode.PAYSTACK && before.lifecycle().live()) || before.lifecycle() == LifecycleStatus.AWAITING_PAYMENT) {
            throw com.example.perfume_budget.platform.billing.BillingErrors.billingManaged();
        }
        SubState cur = before;
        BillingEventType type = null;
        if (targetStatus == SubscriptionStatus.ACTIVE && !(before.lifecycle() == LifecycleStatus.ACTIVE && !before.complimentary())) {
            type = BillingEventType.BRIDGE_ACTIVATED;
        } else if (targetStatus == SubscriptionStatus.CANCELED && before.lifecycle() != LifecycleStatus.CANCELED) {
            type = BillingEventType.BRIDGE_CANCELED;
        } else if (trialEndsAt != null && !Objects.equals(trialEndsAt, before.trialEndsAt())) {
            type = BillingEventType.BRIDGE_TRIAL_SET;
        }
        if (type != null) {
            cur = SubscriptionTransitions.apply(before, BillingEvent.of(type, now).withTrialEndsAt(trialEndsAt));
        }
        boolean planMoved = planId != cur.planId();
        if (planMoved) {
            cur = cur.withPlan(planId, cur.interval(), cur.lockedPricePesewas());
        }
        if (cur.mode() == BillingMode.MANUAL) {
            cur = cur.withPlan(planId, cur.interval(), manualPrice(cur, planMoved));
        }
        if (trialEndsAt != null && type != BillingEventType.BRIDGE_TRIAL_SET && !Objects.equals(trialEndsAt, cur.trialEndsAt())) {
            cur = cur.withDates(cur.periodStart(), cur.periodEnd(), trialEndsAt, cur.graceEndsAt(), cur.nextBillingAt());
        }
        return persist(before, cur, type == null ? BillingEventType.PLAN_CHANGED : type, actor, null, reason, "MANUAL_STATUS_BRIDGE", now);
    }

    /**
     * PLAN-08f (owner decision 2026-12-03, billing.md 7.13.7): the PLAN-01 bridge moves a FREE store (ACTIVE / MANUAL, not
     * complimentary) onto a PAID plan: PAID_PLAN_ASSIGNED locks it (AWAITING_PAYMENT / NONE / LOCKED) on the new plan at
     * {@code lockedPricePesewas}, the price at the move. {@code environment} is the active environment while billing is on (a PAYSTACK
     * row the member pays with first-payment), null while it is off (a MANUAL row awaiting activation). One audited change, same
     * transaction as the caller's.
     */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public Applied lockForPaidPlan(long tenantId, long planId, long lockedPricePesewas, String environment, Instant now,
                                   BillingActor actor, String reason) {
        SubState before = repository.lock(tenantId)
                .orElseThrow(() -> new IllegalBillingTransitionException(BillingEventType.PAID_PLAN_ASSIGNED, null));
        BillingEvent e = BillingEvent.of(BillingEventType.PAID_PLAN_ASSIGNED, now).withPlan(planId, BillingInterval.MONTHLY)
                .withLockedPrice(lockedPricePesewas).withEnvironment(environment);
        SubState next = SubscriptionTransitions.apply(before, e);
        List<String> broken = StateInvariants.violations(next);
        if (!broken.isEmpty()) {
            throw new IllegalStateException("PAID_PLAN_ASSIGNED would break invariant " + broken);
        }
        return persist(before, next, BillingEventType.PAID_PLAN_ASSIGNED, actor, null, reason, "PLAN_CHANGED_TO_PAID", now);
    }

    /**
     * PLAN-08d (review D-L1, plans.md 11): the plan of a store that is not provisioned yet and has no subscription row is only
     * recorded on the tenant; no row is created, so provisioning later applies the normal rule for that plan (a paid plan
     * without a trial ends LOCKED in every billing mode, a free one ACTIVE). The caller holds the tenant row lock.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordPlanBeforeProvisioning(long tenantId, long planId) {
        if (repository.lock(tenantId).isPresent()) {
            throw new IllegalStateException("tenant " + tenantId + " already has a subscription");
        }
        jdbc.update("UPDATE master.tenants SET plan_id = ?, updated_at = now() WHERE id = ?", planId, tenantId);
        if (em != null) {
            em.clear();
        }
        events.publishEvent(new TenantSubscriptionChangedEvent(tenantId));
    }

    /**
     * PLAN-01 (plans.md 15, Security L5): the trial starts when provisioning FIRST completes: {@code trial_ends_at} = now + the
     * plan's trial days, ONLY while it is null (a reprovision or re-approve never resets it). Same transaction as the caller's.
     */
    @Transactional(propagation = Propagation.REQUIRED, rollbackFor = Exception.class)
    public void startTrialIfUnset(long tenantId) {
        if (repository.lock(tenantId).isEmpty() && startAwaitingActivationIfNoTrial(tenantId)) {
            return;
        }
        SubState before = lockOrCreateManual(tenantId);
        if (before.lifecycle() == LifecycleStatus.AWAITING_PAYMENT) {
            return; // reprovisioned while awaiting: the store stays locked, no trial clock (PLAN-08c)
        }
        if (before.lifecycle() == LifecycleStatus.ACTIVE) {
            return; // an open store (a free plan, PLAN-08d) never gets a trial clock: it would never be read
        }
        List<java.sql.Timestamp> set = jdbc.query("UPDATE master.tenants t SET trial_ends_at = now() + make_interval(days => p.trial_days) "
                + "FROM master.plans p WHERE t.id = ? AND p.id = t.plan_id AND t.trial_ends_at IS NULL RETURNING t.trial_ends_at",
                (rs, i) -> rs.getTimestamp(1), tenantId);
        if (set.isEmpty()) {
            return;
        }
        SubState next = before.withDates(before.periodStart(), before.periodEnd(), set.get(0).toInstant(), before.graceEndsAt(),
                before.nextBillingAt());
        persist(before, next, BillingEventType.TRIAL_EXTENDED, BillingActor.SYSTEM, null, "trial clock started", "TRIAL_STARTED", clock.now());
    }

    /**
     * The first provisioning of a store without the card step (billing off, or the step does not apply) whose plan has no free
     * trial (no subscription row and no trial clock yet). Billing.md 7.13.1:
     * <ul>
     * <li>PLAN-08c (owner decision 2026-12-02): a plan priced above 0 is an unpaid store: never read-only, never full access, it
     * is created AWAITING_PAYMENT / LOCKED as a MANUAL row (E21 without an environment, lockReason ACTIVATION_REQUIRED) and
     * only the platform admin opens it (ACTIVATE or GRANT_COMPLIMENTARY).</li>
     * <li>PLAN-08d (owner decision 2026-12-02): a FREE plan (price 0) has nothing to pay: the store opens ACTIVE with full access
     * as a MANUAL row with no trial clock, no period and no billing date, so no job ever selects it and nothing is sent.</li>
     * </ul>
     * A plan with a trial keeps the pre-billing trial rule.
     *
     * @return true when the subscription was created here
     */
    private boolean startAwaitingActivationIfNoTrial(long tenantId) {
        List<Object[]> rows = jdbc.query("SELECT t.plan_id, p.trial_days, p.monthly_price_pesewas, t.signup_interval FROM master.tenants t "
                + "JOIN master.plans p ON p.id = t.plan_id WHERE t.id = ? AND t.trial_ends_at IS NULL",
                (rs, i) -> new Object[] {rs.getLong(1), rs.getInt(2), rs.getLong(3), BillingInterval.valueOf(rs.getString(4))}, tenantId);
        if (rows.isEmpty() || (int) rows.get(0)[1] > 0) {
            return false;
        }
        if ((long) rows.get(0)[2] <= 0) {
            openFreePlan(tenantId);
            return true;
        }
        // PLAN-08h: the interval chosen at signup and the plan's catalog price for it
        BillingInterval interval = (BillingInterval) rows.get(0)[3];
        long planId = (long) rows.get(0)[0];
        long price = catalogPrice(planId, interval);
        BillingEvent e = BillingEvent.of(BillingEventType.AWAITING_PAYMENT_STARTED, clock.now())
                .withPlan(planId, interval).withLockedPrice(price);
        Applied created = startAwaitingPayment(tenantId, e, BillingActor.SYSTEM);
        if (manualAwaitingNotice != null) { // PLAN-08g: the e-mail when the store can be paid now (billing on, keys verified)
            manualAwaitingNotice.created(tenantId, created.after());
        }
        return true;
    }

    /**
     * PLAN-08f (review Q-1 / Q-2, billing.md 7.13.7): the locked price of a MANUAL row after a bridge change. An ACTIVE row pays what
     * its row says: a plan move writes the target plan's current catalog price for the row's interval (a paid store moved to free
     * then pays 0), and an activation of a row without one writes its plan's price. Any other MANUAL row (a trial, a NO_CARD grace, an
     * ended row) gets no price notice, so it has no frozen price: a plan move clears it, a trial or an ended row never keeps one
     * (review Q-4, SubscriptionTransitions.followsCatalog: a bridge cancel and a trial revival included), and it follows the catalog until its first paid period (the NO_CARD charge and E19 then charge the catalog price of that moment). A complimentary row never gets here
     * (the bridge refuses it, and every bridge transition clears the flag).
     */
    private Long manualPrice(SubState s, boolean planMoved) {
        if (s.lifecycle() != LifecycleStatus.ACTIVE) {
            // review Q-4: a trial or an ended MANUAL row reaches here without a price already (SubscriptionTransitions.apply clears it)
            return planMoved ? null : s.lockedPricePesewas();
        }
        if (planMoved || s.lockedPricePesewas() == null) {
            return catalogPrice(s.planId(), s.interval());
        }
        return s.lockedPricePesewas();
    }

    /**
     * The table transition of {@code event}, plus the one rule that needs the catalog (PLAN-08f review Q-5, billing.md 7.13.7): the
     * console ACTIVATE of a MANUAL row without a price (a trial, an ended row) writes its plan's current catalog price for the row's
     * interval, as the bridge activation does, so an ACTIVE MANUAL row always says what it pays (a free trial activated pays 0).
     */
    private SubState applyEvent(SubState before, BillingEvent event) {
        SubState next = SubscriptionTransitions.apply(before, event);
        if (event.type() == BillingEventType.ADMIN_ACTIVATED && next.mode() == BillingMode.MANUAL && !next.complimentary()
                && next.lockedPricePesewas() == null) {
            next = next.withPlan(next.planId(), next.interval(), catalogPrice(next.planId(), next.interval()));
        }
        return next;
    }

    /**
     * The plan's current catalog price for an interval (PLAN-08f review Q-1: written as the locked price of MANUAL rows). The annual
     * price is derived by the one server function (plans.md, owner O5).
     */
    private long catalogPrice(long planId, BillingInterval interval) {
        return jdbc.query("SELECT monthly_price_pesewas, annual_discount_percent FROM master.plans WHERE id = ?", rs -> {
            if (!rs.next()) {
                return 0L;
            }
            long monthly = rs.getLong(1);
            return interval == BillingInterval.ANNUAL
                    ? com.example.perfume_budget.platform.plan.PlanPricing.derive(monthly, rs.getInt(2)).annualPricePesewas() : monthly;
        }, planId);
    }

    /**
     * PLAN-08f (review S-1): the subscription row, locked FOR UPDATE in the caller's transaction, so a decision taken on it (and a
     * read of the in-flight payments after it) cannot interleave with a member charge, which locks the same row first.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public java.util.Optional<SubState> lockRow(long tenantId) {
        return repository.lock(tenantId);
    }

    /**
     * PLAN-08f (review Q-3 / S-3): the subscription row locked FOR UPDATE in the caller's transaction, created first for a legacy
     * tenant that has none (as every bridge change creates it), so the free-to-paid decision is taken on the same row, under the same
     * lock, whether or not an earlier change materialised it. Same lock order as {@link #applyBridge}.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public SubState lockOrCreateRow(long tenantId) {
        return lockOrCreateManual(tenantId);
    }

    /** PLAN-08d: the MANUAL row of a free store, opened at once (the bridge activation, by SYSTEM): ACTIVE / NONE / FULL, no dates. */
    private void openFreePlan(long tenantId) {
        SubState before = lockOrCreateManual(tenantId);
        Instant now = clock.now();
        // PLAN-08f (review Q-1): the free store's row says it pays 0 (the locked price is authoritative on MANUAL rows)
        SubState next = SubscriptionTransitions.apply(before, BillingEvent.of(BillingEventType.BRIDGE_ACTIVATED, now))
                .withPlan(before.planId(), before.interval(), 0L);
        persist(before, next, BillingEventType.BRIDGE_ACTIVATED, BillingActor.SYSTEM, null, "free plan without a trial, nothing to pay",
                "SUBSCRIPTION_CREATED", now);
    }

    /** The five billing keys of the platform tenant summary for a page of tenants (one query); tenants without a row are absent. */
    @Transactional(readOnly = true)
    public Map<Long, com.example.perfume_budget.platform.dto.PlatformTenantSummary.BillingFields> billingFields(java.util.Collection<Long> tenantIds) {
        Map<Long, com.example.perfume_budget.platform.dto.PlatformTenantSummary.BillingFields> out = new java.util.HashMap<>();
        if (tenantIds.isEmpty()) {
            return out;
        }
        String in = tenantIds.stream().map(x -> "?").collect(java.util.stream.Collectors.joining(","));
        jdbc.query("SELECT s.tenant_id, s.lifecycle_status, s.access_state, s.payment_status, s.billing_mode, EXISTS (SELECT 1 FROM "
                + "master.billing_authorizations a WHERE a.tenant_id = s.tenant_id AND a.status = 'ACTIVE' AND a.is_default) "
                + "FROM master.tenant_subscriptions s WHERE s.tenant_id IN (" + in + ")", rs -> {
            out.put(rs.getLong(1), new com.example.perfume_budget.platform.dto.PlatformTenantSummary.BillingFields(rs.getString(2),
                    rs.getString(3), rs.getString(4), rs.getBoolean(6), rs.getString(5)));
        }, tenantIds.toArray());
        return out;
    }

    @Transactional(readOnly = true)
    public java.util.Optional<SubState> find(long tenantId) {
        return repository.find(tenantId);
    }

    // ------------------------------------------------------------------------------------------------------ internals

    private SubState lockOrCreateManual(long tenantId) {
        var locked = repository.lock(tenantId);
        if (locked.isPresent()) {
            return locked.get();
        }
        // advisory lock so two first events of a legacy tenant cannot both insert the synthesized row
        jdbc.query("SELECT pg_advisory_xact_lock(" + com.example.perfume_budget.service.AdvisoryLocks.BILLING + ", hashtext(?))",
                rs -> null, "sub:" + tenantId);
        locked = repository.lock(tenantId);
        if (locked.isPresent()) {
            return locked.get();
        }
        Map<String, Object> t = jdbc.queryForMap("SELECT plan_id, subscription_status, trial_ends_at, signup_interval FROM master.tenants WHERE id = ? FOR UPDATE", tenantId);
        // PLAN-08h: the interval chosen at signup (MONTHLY for every tenant from before V63)
        BillingInterval interval = BillingInterval.valueOf(String.valueOf(t.get("signup_interval")));
        String status = String.valueOf(t.get("subscription_status"));
        LifecycleStatus l = switch (status) {
            case "CANCELED" -> LifecycleStatus.CANCELED;
            case "ACTIVE", "PAST_DUE" -> LifecycleStatus.ACTIVE;
            default -> LifecycleStatus.TRIALING;
        };
        Object trial = t.get("trial_ends_at");
        SubState s = new SubState(tenantId, ((Number) t.get("plan_id")).longValue(), interval, l, false, false, null,
                PaymentStatus.NONE, l == LifecycleStatus.CANCELED ? AccessState.READ_ONLY : AccessState.FULL, BillingMode.MANUAL, false,
                null, null, null, null, trial == null ? null : ((java.sql.Timestamp) trial).toInstant(),
                // review Q-1 / Q-2: an ACTIVE row says what it pays; a trial or an ended row has no frozen price (it follows the catalog)
                l == LifecycleStatus.ACTIVE ? catalogPrice(((Number) t.get("plan_id")).longValue(), interval) : null,
                null, null, null, 0,
                null, null, null, null, null, java.util.List.of(), 0);
        repository.insert(s);
        return s;
    }

    private Applied persist(SubState before, SubState next, BillingEventType type, BillingActor actor, String reference,
                            String reason, String action, Instant at) {
        boolean changed = before == null || !comparable(before).equals(comparable(next));
        if (!changed) {
            return new Applied(before, before, false);
        }
        int version;
        if (before == null) {
            version = 0;
        } else {
            version = repository.update(next);
        }
        SubState saved = withVersion(next, version);
        project(saved);
        history.record(before, saved, type, at == null ? clock.now() : at);
        Map<String, Object> b = before == null ? null : diff(before, next, true);
        Map<String, Object> a = diff(before, next, false);
        String slug = jdbc.queryForObject("SELECT slug FROM master.tenants WHERE id = ?", String.class, next.tenantId());
        audit.write(actor, next.tenantId(), slug, action, reference, reason, b, a);
        // the console timeline (11.2): both full states and the event code, insert-only, same transaction
        jdbc.update("INSERT INTO master.billing_subscription_transitions (tenant_id, at, event, from_state, to_state, actor_type, reference) "
                        + "VALUES (?,?,?,?::jsonb,?::jsonb,?,?)", next.tenantId(), java.sql.Timestamp.from(at == null ? clock.now() : at),
                type.name(), before == null ? null : stateJson(before), stateJson(next), actor.type(), reference);
        if (before == null || before.mode() != next.mode()) {
            health.refresh(actor); // a subscription entering or leaving PAYSTACK mode can start or end a BILLING_DISABLED pause
        }
        events.publishEvent(new TenantSubscriptionChangedEvent(next.tenantId()));
        return new Applied(before, saved, true);
    }

    private void project(SubState s) {
        jdbc.update("UPDATE master.tenants SET subscription_status = ?, trial_ends_at = ?, access_state = ?, billing_managed = ?, "
                        + "plan_id = ?, updated_at = now() WHERE id = ?", s.lifecycle().projection().name(),
                s.trialEndsAt() == null ? null : java.sql.Timestamp.from(s.trialEndsAt()), s.access().name(),
                s.mode() == BillingMode.PAYSTACK, s.planId(), s.tenantId());
        if (em != null) {
            em.clear(); // the JPA tenant entity would otherwise serve the pre-change row
        }
    }

    private static SubState withVersion(SubState s, int version) {
        return new SubState(s.tenantId(), s.planId(), s.interval(), s.lifecycle(), s.cancelAtPeriodEnd(), s.complimentary(),
                s.complimentaryUntil(), s.payment(), s.access(), s.mode(), s.manualRestriction(), s.pastDueReason(), s.environment(),
                s.periodStart(), s.periodEnd(), s.trialEndsAt(), s.lockedPricePesewas(), s.pendingPlanId(), s.pendingInterval(),
                s.pendingEffectiveAt(), s.changeSequence(), s.graceEndsAt(), s.nextBillingAt(), s.authorizationReference(), s.anchorAt(),
                s.graceStartedAt(), s.retrySchedule(), version);
    }

    private static Map<String, Object> comparable(SubState s) {
        return fields(s);
    }

    static Map<String, Object> fields(SubState s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("planId", s.planId());
        m.put("interval", s.interval().name());
        m.put("lifecycleStatus", s.lifecycle().name());
        m.put("cancelAtPeriodEnd", s.cancelAtPeriodEnd());
        m.put("complimentary", s.complimentary());
        m.put("complimentaryUntil", str(s.complimentaryUntil()));
        m.put("paymentStatus", s.payment().name());
        m.put("accessState", s.access().name());
        m.put("billingMode", s.mode().name());
        m.put("manualRestriction", s.manualRestriction());
        m.put("pastDueReason", s.pastDueReason());
        m.put("periodStart", str(s.periodStart()));
        m.put("periodEnd", str(s.periodEnd()));
        m.put("trialEndsAt", str(s.trialEndsAt()));
        m.put("graceEndsAt", str(s.graceEndsAt()));
        m.put("nextBillingAt", str(s.nextBillingAt()));
        m.put("lockedPricePesewas", s.lockedPricePesewas());
        m.put("pendingPlanId", s.pendingPlanId());
        m.put("pendingInterval", s.pendingInterval() == null ? null : s.pendingInterval().name());
        m.put("pendingEffectiveAt", str(s.pendingEffectiveAt()));
        m.put("changeSequence", s.changeSequence());
        m.put("graceStartedAt", str(s.graceStartedAt()));
        m.put("retrySchedule", s.retrySchedule().stream().map(Instant::toString).toList());
        m.put("anchorAt", str(s.anchorAt()));
        return m;
    }

    /** The five state fields of the contract's {@code BillingState} (billing.md 3), nothing else. */
    static String stateJson(SubState s) {
        return "{\"lifecycleStatus\":\"" + s.lifecycle().name() + "\",\"cancelAtPeriodEnd\":" + s.cancelAtPeriodEnd()
                + ",\"complimentary\":" + s.complimentary() + ",\"paymentStatus\":\"" + s.payment().name()
                + "\",\"accessState\":\"" + s.access().name() + "\"}";
    }

    private static String str(Instant i) {
        return i == null ? null : i.toString();
    }

    /** Changed fields only (billing.md 17.5): before-side or after-side values. */
    private static Map<String, Object> diff(SubState before, SubState after, boolean beforeSide) {
        Map<String, Object> a = fields(after);
        Map<String, Object> b = before == null ? Map.of() : fields(before);
        Map<String, Object> out = new LinkedHashMap<>();
        for (var e : a.entrySet()) {
            Object old = b.get(e.getKey());
            if (before == null || !Objects.equals(old, e.getValue())) {
                out.put(e.getKey(), beforeSide ? old : e.getValue());
            }
        }
        return out;
    }

    static String auditAction(BillingEventType t) {
        return switch (t) {
            case TRIAL_STARTED -> "SUBSCRIPTION_CREATED";
            case TRIAL_CHARGE_SUCCEEDED -> "TRIAL_CHARGE_SUCCEEDED";
            case CHARGE_STARTED -> "PAYMENT_ATTEMPTED";
            case RENEWAL_SUCCEEDED -> "PAYMENT_SUCCEEDED";
            case CHARGE_FAILED -> "PAYMENT_FAILED";
            case RETRY_FAILED -> "RETRY_SCHEDULED";
            case GRACE_EXPIRED -> "ACCESS_RESTRICTED";
            case PAYMENT_SETTLED -> "ACCESS_RESTORED";
            case CANCEL_REQUESTED -> "CANCELLATION_REQUESTED";
            case CANCEL_REVERSED -> "CANCELLATION_REVERSED";
            case CANCEL_EFFECTIVE, TERM_ENDED -> "SUBSCRIPTION_ENDED";
            case RESUBSCRIBED -> "RESUBSCRIBED";
            case PLAN_CHANGED -> "ADMIN_PLAN_CHANGED";
            case ACCESS_RESTRICTED_MANUAL -> "ADMIN_RESTRICTED";
            case ACCESS_RESTORED_MANUAL -> "ADMIN_RESTORED";
            case COMPLIMENTARY_GRANTED -> "COMPLIMENTARY_GRANTED";
            case COMPLIMENTARY_ENDED -> "COMPLIMENTARY_ENDED";
            case TRIAL_EXTENDED -> "TRIAL_EXTENDED";
            case CARD_ATTACHED -> "CARD_AUTHORIZED";
            case TRIAL_NO_CARD_REACHED -> "GRACE_STARTED";
            case BRIDGE_ACTIVATED, BRIDGE_CANCELED, BRIDGE_TRIAL_SET -> "MANUAL_STATUS_BRIDGE";
            case UPGRADE_CHARGE_STARTED -> "PAYMENT_ATTEMPTED";
            case CHARGE_RELEASED -> "PAYMENT_FAILED";
            case UPGRADE_APPLIED -> "PLAN_UPGRADED";
            case PENDING_CHANGE_SET -> "DOWNGRADE_SCHEDULED";
            case PENDING_CHANGE_CLEARED -> "PENDING_CHANGE_CLEARED";
            case ADMIN_ACTIVATED -> "ADMIN_ACTIVATED";
            case AWAITING_PAYMENT_STARTED -> "SUBSCRIPTION_CREATED";
            case FIRST_PAYMENT_STARTED -> "PAYMENT_ATTEMPTED";
            case FIRST_PAYMENT_FAILED -> "PAYMENT_FAILED";
            case FIRST_PAYMENT_SUCCEEDED -> "FIRST_PAYMENT_SUCCEEDED";
            case PAID_PLAN_ASSIGNED -> "PLAN_CHANGED_TO_PAID"; // PLAN-08f (7.13.7)
        };
    }
}
