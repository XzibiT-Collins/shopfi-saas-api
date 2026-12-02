package com.example.perfume_budget.platform.billing.state;

/** The events E1..E20 of billing.md 3.2 (E15 is two events) plus the PLAN-01 bridge events (MANUAL tenants only). */
public enum BillingEventType {
    TRIAL_STARTED("E1"), TRIAL_CHARGE_SUCCEEDED("E2"), CHARGE_STARTED("E3"), RENEWAL_SUCCEEDED("E4"), CHARGE_FAILED("E5"),
    RETRY_FAILED("E6"), GRACE_EXPIRED("E7"), PAYMENT_SETTLED("E8"), CANCEL_REQUESTED("E9"), CANCEL_REVERSED("E10"),
    CANCEL_EFFECTIVE("E11"), TERM_ENDED("E12"), RESUBSCRIBED("E13"), PLAN_CHANGED("E14"), ACCESS_RESTRICTED_MANUAL("E15"),
    ACCESS_RESTORED_MANUAL("E15"), COMPLIMENTARY_GRANTED("E16"), COMPLIMENTARY_ENDED("E17"), TRIAL_EXTENDED("E18"),
    CARD_ATTACHED("E19"), TRIAL_NO_CARD_REACHED("E20"),
    /** PLAN-01 bridge ({@code PUT /platform/tenants/{slug}/plan}): sets ACTIVE on a MANUAL (or ended) subscription. */
    BRIDGE_ACTIVATED("BRIDGE"),
    BRIDGE_CANCELED("BRIDGE"),
    /** Bridge trial extension: TRIALING (revives a CANCELED trial). */
    BRIDGE_TRIAL_SET("BRIDGE"),
    /**
     * BILL-03 (billing.md 7.6, 7.7; not rows of the E1..E20 table, which stays as the contract has it): the plan-change charge.
     * {@code UPGRADE_CHARGE_STARTED} is E3 for an upgrade (payment PENDING, the change sequence moves so a retry never reuses a
     * reference), {@code CHARGE_RELEASED} puts the payment status back when that charge failed (no grace, no plan change, 8.8),
     * {@code UPGRADE_APPLIED} is E14 of a VERIFIED upgrade (plan, interval and lock change, payment CURRENT again, pending
     * change cleared), {@code PENDING_CHANGE_SET} / {@code PENDING_CHANGE_CLEARED} record and clear the ONE pending change.
     */
    UPGRADE_CHARGE_STARTED("BILL03"), CHARGE_RELEASED("BILL03"), UPGRADE_APPLIED("BILL03"), PENDING_CHANGE_SET("BILL03"),
    PENDING_CHANGE_CLEARED("BILL03"),
    /** BILL-06 (billing.md 7.11): the admin {@code ACTIVATE} action (not a row of the E1..E20 table): MANUAL, open-ended or a fixed term. */
    ADMIN_ACTIVATED("BILL06"),
    /**
     * PLAN-07a (billing.md 3.2 E21..E24, 7.13): the store is created without a trial (E21 AWAITING_PAYMENT / LOCKED), the member's
     * first payment is sent (E22, payment PENDING), declined (E23, payment FAILED, still LOCKED: no grace) or verified (E24: ACTIVE,
     * FULL, the paid period starts at the payment attempt).
     */
    AWAITING_PAYMENT_STARTED("E21"), FIRST_PAYMENT_STARTED("E22"), FIRST_PAYMENT_FAILED("E23"), FIRST_PAYMENT_SUCCEEDED("E24");

    private final String tableId;

    BillingEventType(String tableId) {
        this.tableId = tableId;
    }

    public String tableId() {
        return tableId;
    }
}
