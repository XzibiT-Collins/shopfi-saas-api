package com.example.perfume_budget.platform.billing.lock;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.BillingErrors;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.NotificationKind;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.card.AuthorizationStore;
import com.example.perfume_budget.platform.billing.card.Money;
import com.example.perfume_budget.platform.billing.member.MemberBillingGate;
import com.example.perfume_budget.platform.billing.outbox.BillingOutboxService;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * PLAN-08f (owner decision 2026-12-03, "lock it until the owner pays"; billing.md 7.13.7). The PLAN-01 bridge
 * ({@code PUT /platform/tenants/{slug}/plan}) moving a provisioned FREE store onto a PAID plan locks it until its first payment,
 * exactly like a signup without a trial:
 * <ul>
 * <li>a free store is ACTIVE / MANUAL / not complimentary and pays 0: its locked price is 0 (no locked price: its plan's catalog
 * price is 0); the target plan's catalog price is above 0;</li>
 * <li>refused with 409 PAYMENT_PENDING while a member charge is in flight (nothing written);</li>
 * <li>an admin restriction ({@code manualRestriction}) is kept: the store opens READ_ONLY after its first payment until RESTORE;</li>
 * <li>billing on: a PAYSTACK row in the active environment (lockReason PAYMENT_REQUIRED, or PAYMENTS_UNAVAILABLE while our keys are not
 * verified); billing off: a MANUAL row (ACTIVATION_REQUIRED);</li>
 * <li>the price is locked at the move (the member pays it with first-payment, never the catalog price changed later);</li>
 * <li>the FIRST_PAYMENT_REQUIRED e-mail (reason {@code PLAN_CHANGED_TO_PAID}) only while the store can be paid now.</li>
 * </ul>
 * Free to free, paid stores, complimentary grants, a status change to CANCELED and a member's own subscribe are untouched.
 */
@Component
public class FreeToPaidLock {

    public static final String REASON = "PLAN_CHANGED_TO_PAID";

    private final SubscriptionStateService state;
    private final BillingSettingsService settings;
    private final MemberBillingGate gate;
    private final BillingOutboxService outbox;
    private final AuthorizationStore authorizations;
    private final JdbcTemplate jdbc;
    private final BillingPaymentRepository payments;

    public FreeToPaidLock(SubscriptionStateService state, BillingSettingsService settings, MemberBillingGate gate,
                          BillingOutboxService outbox, AuthorizationStore authorizations, JdbcTemplate jdbc,
                          BillingPaymentRepository payments) {
        this.payments = payments;
        this.state = state;
        this.settings = settings;
        this.gate = gate;
        this.outbox = outbox;
        this.authorizations = authorizations;
        this.jdbc = jdbc;
    }

    /** True when moving this tenant onto {@code targetPlanId} is a free store moving onto a paid plan (the caller holds the row lock). */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean applies(long tenantId, long targetPlanId) {
        // review S-1: lock the subscription row FIRST (a member subscribe locks it before its own checks), so the decision here and
        // the in-flight check in lock() see every charge committed before us, and a later subscribe sees the locked store
        // review Q-3 / S-3: a legacy tenant without a row gets it here, locked as it is created, and is decided exactly like the row case
        SubState s = state.lockOrCreateRow(tenantId);
        if (s.lifecycle() != LifecycleStatus.ACTIVE || s.mode() != BillingMode.MANUAL || s.complimentary() || s.planId() == targetPlanId) {
            return false;
        }
        // review M1 / Q-1: "free" is what the store pays: the row's locked price, authoritative on ACTIVE MANUAL rows (the free store
        // writes 0, a materialised ACTIVE row and every bridge plan move write the catalog price, V62 backfilled the rest); only a row
        // without one uses the catalog
        long current = s.lockedPricePesewas() != null ? s.lockedPricePesewas() : price(s.planId());
        return current <= 0 && price(targetPlanId) > 0;
    }

    /** Locks the store on the paid plan (one audited transition) and queues the e-mail when the member can pay now. */
    @Transactional(propagation = Propagation.MANDATORY)
    public SubscriptionStateService.Applied lock(long tenantId, long targetPlanId, Instant now, BillingActor actor) {
        // review M2 / S-1: a member charge in flight (subscribe) would settle onto its own plan and silently undo the move: refuse it,
        // nothing written, no mail (409 PAYMENT_PENDING; PAYMENT_UNDER_REVIEW when that payment is flagged). Read only after the row
        // lock taken in applies() (same transaction; re-taken here for a caller that did not ask applies() first)
        state.lockRow(tenantId);
        Optional<Long> inFlight = payments.inFlightId(tenantId);
        if (inFlight.isPresent()) {
            throw BillingErrors.paymentPending(inFlight.get(), payments);
        }
        BillingSettingsData cfg = settings.current();
        long price = price(targetPlanId);
        String environment = cfg.billingEnabled() ? cfg.activeEnvironment().name() : null;
        SubscriptionStateService.Applied applied = state.lockForPaidPlan(tenantId, targetPlanId, price, environment, now, actor,
                "PLAN-08f: free store moved onto a paid plan, locked until its first payment");
        if (StoreLock.reason(applied.after(), cfg.billingEnabled(), gate.usable(cfg)) == LockReason.PAYMENT_REQUIRED) {
            Map<String, Object> t = jdbc.queryForMap("SELECT t.display_name, p.name FROM master.tenants t JOIN master.plans p ON p.id = ? "
                    + "WHERE t.id = ?", targetPlanId, tenantId);
            Map<String, String> vars = new LinkedHashMap<>();
            vars.put("shopName", String.valueOf(t.get("display_name")));
            vars.put("planName", String.valueOf(t.get("name")));
            vars.put("amount", Money.decimal(price));
            authorizations.defaultCard(tenantId, BillingEnvironment.valueOf(environment)).ifPresent(c -> vars.put("cardLast4", c.last4()));
            vars.put("reason", REASON);
            vars.put("billingUrl", "/admin/settings/billing");
            // one notice per move: the row version makes the key unique for a later move (after a downgrade to free)
            outbox.enqueue(NotificationKind.FIRST_PAYMENT_REQUIRED, "first-payment-required:" + tenantId + ":v" + applied.after().version(),
                    tenantId, vars);
        }
        return applied;
    }

    private long price(long planId) {
        List<Long> p = jdbc.queryForList("SELECT monthly_price_pesewas FROM master.plans WHERE id = ?", Long.class, planId);
        return p.isEmpty() ? 0 : p.get(0);
    }
}
