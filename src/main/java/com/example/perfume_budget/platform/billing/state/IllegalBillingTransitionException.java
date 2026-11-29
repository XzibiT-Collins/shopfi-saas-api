package com.example.perfume_budget.platform.billing.state;

/** An event whose source state is not in the table of billing.md 3.2: nothing is written. */
public class IllegalBillingTransitionException extends RuntimeException {

    private final BillingEventType event;
    private final LifecycleStatus lifecycleStatus;
    private final com.example.perfume_budget.entitlement.AccessState accessState;

    public IllegalBillingTransitionException(BillingEventType event, SubState from) {
        super("illegal billing transition " + event + " from " + (from == null ? "none" : from.lifecycle() + "/" + from.access()));
        this.event = event;
        this.lifecycleStatus = from == null ? null : from.lifecycle();
        this.accessState = from == null ? null : from.access();
    }

    public BillingEventType event() {
        return event;
    }

    public LifecycleStatus lifecycleStatus() {
        return lifecycleStatus;
    }

    public com.example.perfume_budget.entitlement.AccessState accessState() {
        return accessState;
    }
}
