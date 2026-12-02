package com.example.perfume_budget.platform.billing.lock;

/**
 * PLAN-08c (billing.md 7.13.2): why a store awaiting its first payment is locked, so the lock screen can say what to do. The lock
 * itself ({@code 402 FIRST_PAYMENT_REQUIRED} and its exemptions) is the same in all three cases.
 */
public enum LockReason {
    /** Billing works: the member pays ({@code POST /first-payment}). */
    PAYMENT_REQUIRED,
    /** Billing is off, or the store was created without the card step (a MANUAL store): only the platform admin opens it. */
    ACTIVATION_REQUIRED,
    /** Billing is on but our own Paystack keys are not VERIFIED (a platform fault): nothing to do until billing works again. */
    PAYMENTS_UNAVAILABLE
}
