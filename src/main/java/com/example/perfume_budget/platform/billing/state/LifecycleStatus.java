package com.example.perfume_budget.platform.billing.state;

import com.example.perfume_budget.platform.enums.SubscriptionStatus;

/**
 * billing.md 3: where the subscription is in its life. {@code AWAITING_PAYMENT} (PLAN-07a, billing.md 7.13): the store was created
 * without a free trial (the plan has none, or oneTrialPerCard withheld it) and the member's first payment has not succeeded yet. It
 * is not {@link #live()} (nothing is billed, cancelled or renewed) and not {@link #ended()}.
 */
public enum LifecycleStatus {
    TRIALING, ACTIVE, PAST_DUE, CANCELED, EXPIRED, AWAITING_PAYMENT;

    public boolean live() {
        return this == TRIALING || this == ACTIVE || this == PAST_DUE;
    }

    public boolean ended() {
        return this == CANCELED || this == EXPIRED;
    }

    /** billing.md 3.4: the unchanged legacy enum of {@code tenants.subscription_status}. */
    public SubscriptionStatus projection() {
        return switch (this) {
            case TRIALING -> SubscriptionStatus.TRIALING;
            case ACTIVE -> SubscriptionStatus.ACTIVE;
            case PAST_DUE, AWAITING_PAYMENT -> SubscriptionStatus.PAST_DUE; // money is owed; the lock is the access state LOCKED
            case CANCELED, EXPIRED -> SubscriptionStatus.CANCELED;
        };
    }
}
