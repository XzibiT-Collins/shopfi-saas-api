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
    BRIDGE_TRIAL_SET("BRIDGE");

    private final String tableId;

    BillingEventType(String tableId) {
        this.tableId = tableId;
    }

    public String tableId() {
        return tableId;
    }
}
