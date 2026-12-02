package com.example.perfume_budget.entitlement;

/**
 * Billing access state of a tenant (billing.md 3, BILL-01b projection column {@code tenants.access_state}): FULL, GRACE
 * (payment overdue, everything still works), READ_ONLY (paid features read-only exactly as plans.md 13) or LOCKED (PLAN-07a,
 * billing.md 7.13: the store awaits its first payment; the staff of the store reach only the lock-exempt routes, every other
 * tenant staff request is {@code 402 FIRST_PAYMENT_REQUIRED}; enforced by the store lock, not by {@code readOnly}).
 */
public enum AccessState {
    FULL, GRACE, READ_ONLY, LOCKED
}
