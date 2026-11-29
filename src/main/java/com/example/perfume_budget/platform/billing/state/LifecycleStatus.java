package com.example.perfume_budget.platform.billing.state;

import com.example.perfume_budget.platform.enums.SubscriptionStatus;

/** billing.md 3: where the subscription is in its life. */
public enum LifecycleStatus {
    TRIALING, ACTIVE, PAST_DUE, CANCELED, EXPIRED;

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
            case PAST_DUE -> SubscriptionStatus.PAST_DUE;
            case CANCELED, EXPIRED -> SubscriptionStatus.CANCELED;
        };
    }
}
