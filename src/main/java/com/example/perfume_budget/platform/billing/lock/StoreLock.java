package com.example.perfume_budget.platform.billing.lock;

import com.example.perfume_budget.entitlement.AccessState;
import com.example.perfume_budget.entitlement.TenantAccessStateReader;
import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.platform.billing.member.MemberBillingGate;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * PLAN-07a (billing.md 7.13.2): whether the request's store is locked NOW, and why. The lock is the access state LOCKED (read through
 * the generation-guarded entitlement cache, tenant from TenantContext only, so one tenant's state can never lock or unlock another).
 * PLAN-08c (owner decision 2026-12-02): an UNPAID store is ALWAYS locked, whatever the billing mode: billing off, a store created
 * without the card step and a platform fault (our keys not VERIFIED) never fall back to read-only or full access; only the
 * {@link LockReason} the summary shows differs. A store that has already paid is never LOCKED (its access follows the grace rules,
 * and a platform fault never takes it away: 20.6 Option A).
 */
@Component
public class StoreLock {

    public static final String CODE = "FIRST_PAYMENT_REQUIRED";
    public static final String MESSAGE = "Complete your first payment to open your store.";

    private final TenantAccessStateReader entitlements;
    private final MemberBillingGate gate;

    public StoreLock(TenantAccessStateReader entitlements, MemberBillingGate gate) {
        this.entitlements = entitlements;
        this.gate = gate;
    }

    /** True when the current tenant's store is LOCKED (awaiting its first payment): the lock is enforced, in every billing mode. */
    public boolean enforcedForCurrentTenant() {
        return entitlements.currentAccessState() == AccessState.LOCKED;
    }

    /** The reason of a store awaiting its first payment under the current settings; null for any other store. */
    public LockReason reason(SubState s, BillingSettingsData cfg) {
        return reason(s, cfg.billingEnabled(), gate.usable(cfg));
    }

    /**
     * Billing off: ACTIVATION_REQUIRED (only the platform admin opens the store). Billing on but our keys not VERIFIED:
     * PAYMENTS_UNAVAILABLE (back to PAYMENT_REQUIRED as soon as billing works). Otherwise PAYMENT_REQUIRED, whatever the billing mode:
     * PLAN-08g (owner request 2026-12-03, billing.md 7.13.2) a MANUAL store created without the card step is payable by its owner
     * too (add a card, then first-payment at the row's locked price, which converts it to PAYSTACK).
     */
    public static LockReason reason(SubState s, boolean billingEnabled, boolean billingUsable) {
        if (s == null || s.lifecycle() != LifecycleStatus.AWAITING_PAYMENT) {
            return null;
        }
        if (!billingEnabled) {
            return LockReason.ACTIVATION_REQUIRED;
        }
        return billingUsable ? LockReason.PAYMENT_REQUIRED : LockReason.PAYMENTS_UNAVAILABLE;
    }

    /** The one error of every refused request: {@code 402 FIRST_PAYMENT_REQUIRED} (errors.md, billing.md 17.3). */
    public static ApiCodeException refusal() {
        return new ApiCodeException(HttpStatus.PAYMENT_REQUIRED, CODE, MESSAGE);
    }
}
