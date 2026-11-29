package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;

import java.time.Duration;
import java.time.Instant;

/**
 * The inputs of E5 / E6 derived from the settings (billing.md 8.2): grace on or off, the grace end, and whether another retry
 * attempt is scheduled. BILL-04 owns the policy proper (the retry schedule, clamping to {@code graceEndsAt}); this is only the
 * projection the state machine needs when a verified failure arrives.
 */
public final class FailurePolicy {

    private FailurePolicy() {
    }

    public static boolean graceEnabled(BillingSettingsData s) {
        return s.graceDays() > 0;
    }

    public static Instant graceEnd(BillingSettingsData s, Instant now) {
        return graceEnabled(s) ? now.plus(Duration.ofDays(s.graceDays())) : null;
    }

    /** {@code attemptNo} is the attempt that just failed (1 = the first charge); retries are attempts 2..N+1. */
    public static boolean retryScheduled(BillingSettingsData s, int attemptNo) {
        return graceEnabled(s) && s.retryOffsetsDays() != null && attemptNo <= s.retryOffsetsDays().size();
    }
}
