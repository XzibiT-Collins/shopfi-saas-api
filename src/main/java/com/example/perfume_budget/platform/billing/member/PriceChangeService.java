package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.entitlement.NotPlanGated;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog;
import com.example.perfume_budget.platform.billing.ledger.BillingPlanCatalog.CatalogPlan;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.outbox.NoticeVariables;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionRepository;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import com.example.perfume_budget.platform.plan.PlanPricing;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Price changes of an existing plan and plan changes at the renewal (billing.md 6.4, 7.7, 7.8; BR-09, D3).
 *
 * <p>{@link #onPlansSaved} runs INSIDE the transaction of the plan save (a plan write calls it directly: a domain listener could only
 * run after the commit and would lose notices on a crash): for every live, billed subscription on a plan whose monthly price or annual
 * discount changed, the locked price of the subscription's interval is compared with the new final price. Different: a notice is
 * created (it REPLACES an earlier one, restarting the notice clock) with {@code earliestEffectiveAt = notifiedAt + priceChangeNoticeDays}
 * and a {@code PRICE_CHANGE_NOTICE} e-mail is queued; equal (the price came back to the locked value): the notice is dropped. A subscriber
 * who joins after the edit locks the current price and never has a notice. NO running subscription is touched silently: the lock only
 * changes at {@link #applyAtRenewal}.
 *
 * <p>{@link #applyAtRenewal} is what the renewal job (BILL-04) calls, in the subscription's transaction and BEFORE the renewal charge:
 * the ONE pending change (downgrade or interval change) is applied first (E14, the lock re-snapshotted from the catalog); otherwise a
 * notice whose earliest effective instant has passed re-snapshots the lock from the catalog. Renewals before that instant keep the old price.
 */
@Service
@NotPlanGated(reason = "platform-scope billing: master tables only, never a tenant schema or a gated service")
public class PriceChangeService {

    /** What the renewal charge must use. */
    public record RenewalTerms(long planId, BillingInterval interval, long lockedPricePesewas, boolean pendingChangeApplied,
                               boolean priceChangeApplied) {
    }

    private final SubscriptionRepository subscriptions;
    private final SubscriptionStateService state;
    private final BillingPlanCatalog catalog;
    private final PriceChangeNotices notices;
    private final BillingSettingsService settings;
    private final BillingOutboxService outbox;
    private final NoticeVariables vars;
    private final JdbcTemplate jdbc;

    public PriceChangeService(SubscriptionRepository subscriptions, SubscriptionStateService state, BillingPlanCatalog catalog,
                              PriceChangeNotices notices, BillingSettingsService settings, BillingOutboxService outbox, NoticeVariables vars,
                              JdbcTemplate jdbc) {
        this.subscriptions = subscriptions;
        this.state = state;
        this.catalog = catalog;
        this.notices = notices;
        this.settings = settings;
        this.outbox = outbox;
        this.vars = vars;
        this.jdbc = jdbc;
    }

    /** @param moves planId to {old monthly, old discount, new monthly, new discount}; call inside the plan-save transaction. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void onPlansSaved(Map<Long, long[]> moves, Instant savedAt) {
        if (moves.isEmpty()) {
            return;
        }
        int noticeDays = settings.current().priceChangeNoticeDays();
        for (Map.Entry<Long, long[]> m : moves.entrySet()) {
            long planId = m.getKey();
            long[] v = m.getValue();
            long newMonthly = v[2];
            long newAnnual = PlanPricing.derive(newMonthly, (int) v[3]).annualPricePesewas();
            List<Long> tenantIds = jdbc.queryForList("SELECT tenant_id FROM master.tenant_subscriptions WHERE plan_id = ? AND billing_mode = 'PAYSTACK' "
                    + "AND lifecycle_status IN ('TRIALING','ACTIVE','PAST_DUE') AND NOT complimentary ORDER BY tenant_id", Long.class, planId);
            for (long tenantId : tenantIds) {
                SubState s = subscriptions.find(tenantId).orElse(null);
                if (s == null || s.lockedPricePesewas() == null) {
                    continue;
                }
                long newPrice = s.interval() == BillingInterval.ANNUAL ? newAnnual : newMonthly;
                if (newPrice == s.lockedPricePesewas()) {
                    notices.delete(tenantId); // the price returned to the locked value: the notice is dropped
                    continue;
                }
                long id = notices.replace(tenantId, planId, s.interval(), s.lockedPricePesewas(), newPrice, savedAt,
                        savedAt.plus(Duration.ofDays(noticeDays)));
                Map<String, String> mail = new LinkedHashMap<>(vars.shop(tenantId));
                mail.put("planName", catalog.find(planId).map(CatalogPlan::name).orElse(""));
                mail.put("oldAmount", NoticeVariables.amount(s.lockedPricePesewas()));
                mail.put("newAmount", NoticeVariables.amount(newPrice));
                mail.put("effectiveAt", savedAt.plus(Duration.ofDays(noticeDays)).toString());
                outbox.enqueue(NotificationKind.PRICE_CHANGE_NOTICE, "price-change:" + tenantId + ":" + id, tenantId, mail);
            }
        }
    }

    /**
     * Applies what is due at the renewal instant {@code renewalAt} and returns the terms the renewal charge uses. Joins the caller's
     * transaction (the subscription row lock of the billing round); a subscription with nothing due returns its own terms.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public RenewalTerms applyAtRenewal(long tenantId, Instant renewalAt, BillingActor actor) {
        SubState s = subscriptions.lock(tenantId).orElseThrow(() -> new IllegalStateException("no subscription for tenant " + tenantId));
        boolean pendingApplied = false;
        boolean priceApplied = false;
        if (s.mode() == BillingMode.PAYSTACK && s.lifecycle() == LifecycleStatus.ACTIVE && !s.complimentary()) {
            if (s.pendingPlanId() != null && s.pendingEffectiveAt() != null && !s.pendingEffectiveAt().isAfter(renewalAt)) {
                CatalogPlan target = catalog.find(s.pendingPlanId()).orElseThrow();
                BillingInterval interval = s.pendingInterval();
                long lock = target.price(interval);
                // a new interval starts a new period grid at the renewal instant (6.2); the same interval keeps the anchor (no drift)
                state.submitAs(tenantId, BillingEvent.of(BillingEventType.PLAN_CHANGED, renewalAt).withPlan(target.id(), interval).withLockedPrice(lock)
                                .withAnchorAt(interval != s.interval() ? renewalAt : null),
                        actor, null, "scheduled change applied at the renewal", "PLAN_CHANGE_APPLIED");
                Map<String, String> mail = new LinkedHashMap<>(vars.shop(tenantId));
                mail.put("planName", target.name());
                mail.put("interval", interval.name());
                mail.put("amount", NoticeVariables.amount(lock));
                outbox.enqueue(NotificationKind.DOWNGRADE_APPLIED, "downgrade-applied:" + tenantId + ":" + s.pendingEffectiveAt().getEpochSecond(), tenantId, mail);
                notices.delete(tenantId); // the lock is the catalog price of NOW
                pendingApplied = true;
            } else {
                Optional<PriceChangeNotices.Notice> n = notices.find(tenantId);
                if (n.isPresent() && n.get().planId() == s.planId() && n.get().interval() == s.interval()
                        && !renewalAt.isBefore(n.get().earliestEffectiveAt())) {
                    long lock = catalog.find(s.planId()).orElseThrow().price(s.interval());
                    if (s.lockedPricePesewas() == null || lock != s.lockedPricePesewas()) {
                        state.submitAs(tenantId, BillingEvent.of(BillingEventType.PLAN_CHANGED, renewalAt).withPlan(s.planId(), s.interval()).withLockedPrice(lock),
                                actor, null, "price change applied at the first renewal after the notice", "PRICE_CHANGE_APPLIED");
                        priceApplied = true;
                    }
                    notices.delete(tenantId);
                }
            }
        }
        SubState now = subscriptions.find(tenantId).orElse(s);
        long lock = now.lockedPricePesewas() != null ? now.lockedPricePesewas() : catalog.find(now.planId()).orElseThrow().price(now.interval());
        return new RenewalTerms(now.planId(), now.interval(), lock, pendingApplied, priceApplied);
    }
}
