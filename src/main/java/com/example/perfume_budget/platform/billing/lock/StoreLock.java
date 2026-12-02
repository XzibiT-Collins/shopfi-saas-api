package com.example.perfume_budget.platform.billing.lock;

import com.example.perfume_budget.entitlement.AccessState;
import com.example.perfume_budget.entitlement.TenantAccessStateReader;
import com.example.perfume_budget.exception.ApiCodeException;
import com.example.perfume_budget.platform.billing.member.MemberBillingGate;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * PLAN-07a (billing.md 7.13.2): whether the request's store is locked NOW. The lock is the access state LOCKED (read through the
 * generation-guarded entitlement cache, tenant from TenantContext only, so one tenant's state can never lock or unlock another)
 * AND billing being usable: with billing switched off or our own Paystack keys not VERIFIED (a platform fault, 20.6 Option A) the
 * member could not pay, so the lock is lifted (nothing is written; it applies again when billing works again).
 */
@Component
public class StoreLock {

    public static final String CODE = "FIRST_PAYMENT_REQUIRED";
    public static final String MESSAGE = "Complete your first payment to open your store.";

    private final TenantAccessStateReader entitlements;
    private final MemberBillingGate gate;
    private final BillingSettingsService settings;

    public StoreLock(TenantAccessStateReader entitlements, MemberBillingGate gate, BillingSettingsService settings) {
        this.entitlements = entitlements;
        this.gate = gate;
        this.settings = settings;
    }

    /** True when the current tenant's store is LOCKED and the member could pay now (the lock is enforced). */
    public boolean enforcedForCurrentTenant() {
        return entitlements.currentAccessState() == AccessState.LOCKED && gate.usable(settings.current());
    }

    /** The one error of every refused request: {@code 402 FIRST_PAYMENT_REQUIRED} (errors.md, billing.md 17.3). */
    public static ApiCodeException refusal() {
        return new ApiCodeException(HttpStatus.PAYMENT_REQUIRED, CODE, MESSAGE);
    }
}
