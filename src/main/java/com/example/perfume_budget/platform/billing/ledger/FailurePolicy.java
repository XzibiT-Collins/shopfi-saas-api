package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * The one failed-payment policy (billing.md 8.1, 8.2): grace on or off, the grace end, and the retry schedule computed at the first
 * failure {@code F} from the settings of that moment and then stored on the subscription (a later settings edit changes only future
 * failures). The attempt for offset {@code o} is {@code F + o days} at the time of day of {@code F} (or {@code retryTimeOfDayUtc}
 * when set), CLAMPED to {@code graceEndsAt}: an attempt is never later than the grace end. Attempts are numbered 2, 3, ...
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

    /** The attempt instants 2..n for a failure at {@code failedAt}; empty without grace or without offsets. */
    public static List<Instant> schedule(BillingSettingsData s, Instant failedAt) {
        if (!graceEnabled(s) || s.retryOffsetsDays() == null || s.retryOffsetsDays().isEmpty()) {
            return List.of();
        }
        Instant graceEnd = graceEnd(s, failedAt);
        LocalTime time = s.retryTimeOfDayUtc() == null || s.retryTimeOfDayUtc().isBlank() ? null : LocalTime.parse(s.retryTimeOfDayUtc());
        List<Instant> out = new ArrayList<>();
        for (int offset : s.retryOffsetsDays()) {
            Instant day = failedAt.plus(Duration.ofDays(offset));
            Instant at = time == null ? day : day.atZone(ZoneOffset.UTC).toLocalDate().atTime(time).toInstant(ZoneOffset.UTC);
            out.add(at.isAfter(graceEnd) ? graceEnd : at);
        }
        return out;
    }

    /** After attempt {@code attemptNo} failed (1 = the first charge): is another attempt left in the stored schedule of size {@code scheduled}? */
    public static boolean retryLeft(int scheduled, int attemptNo) {
        return attemptNo <= scheduled;
    }
}
