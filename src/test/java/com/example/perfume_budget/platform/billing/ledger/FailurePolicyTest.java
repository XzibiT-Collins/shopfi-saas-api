package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * billing.md 8.2: the retry schedule snapshot, the table of the contract row by row (offsets from the failure instant, the time of
 * day of the failure or {@code retryTimeOfDayUtc}, clamped to the grace end), and the "is another attempt left" rule.
 */
class FailurePolicyTest {

    private static BillingSettingsData cfg(int graceDays, List<Integer> offsets, String timeOfDay) {
        BillingSettingsData s = Mockito.mock(BillingSettingsData.class);
        Mockito.when(s.graceDays()).thenReturn(graceDays);
        Mockito.when(s.retryOffsetsDays()).thenReturn(offsets);
        Mockito.when(s.retryTimeOfDayUtc()).thenReturn(timeOfDay);
        return s;
    }

    private static List<Instant> at(String... iso) {
        return java.util.Arrays.stream(iso).map(Instant::parse).toList();
    }

    @Test
    void contractTable_row1_defaults() {
        assertThat(FailurePolicy.schedule(cfg(7, List.of(1, 3, 5), null), Instant.parse("2027-01-11T09:30:00Z")))
                .containsExactlyElementsOf(at("2027-01-12T09:30:00Z", "2027-01-14T09:30:00Z", "2027-01-16T09:30:00Z"));
        assertThat(FailurePolicy.graceEnd(cfg(7, List.of(1, 3, 5), null), Instant.parse("2027-01-11T09:30:00Z"))).isEqualTo(Instant.parse("2027-01-18T09:30:00Z"));
    }

    @Test
    void contractTable_row2_timeOfDayOfTheSetting() {
        assertThat(FailurePolicy.schedule(cfg(7, List.of(1, 3, 5), "06:00"), Instant.parse("2027-01-11T09:30:00Z")))
                .containsExactlyElementsOf(at("2027-01-12T06:00:00Z", "2027-01-14T06:00:00Z", "2027-01-16T06:00:00Z"));
    }

    @Test
    void contractTable_row3_tenDaysFourOffsets() {
        assertThat(FailurePolicy.schedule(cfg(10, List.of(1, 3, 5, 8), "23:00"), Instant.parse("2027-01-11T09:30:00Z")))
                .containsExactlyElementsOf(at("2027-01-12T23:00:00Z", "2027-01-14T23:00:00Z", "2027-01-16T23:00:00Z", "2027-01-19T23:00:00Z"));
    }

    @Test
    void contractTable_row4_anAttemptIsNeverLaterThanTheGraceEnd() {
        assertThat(FailurePolicy.schedule(cfg(7, List.of(7), "23:00"), Instant.parse("2027-01-11T09:30:00Z")))
                .containsExactly(Instant.parse("2027-01-18T09:30:00Z"));
        assertThat(FailurePolicy.schedule(cfg(7, List.of(1, 9), null), Instant.parse("2027-01-11T09:30:00Z")))
                .containsExactly(Instant.parse("2027-01-12T09:30:00Z"), Instant.parse("2027-01-18T09:30:00Z"));
    }

    @Test
    void contractTable_row5_secondsOfTheFailureAreKept() {
        assertThat(FailurePolicy.schedule(cfg(7, List.of(1, 3, 5), null), Instant.parse("2027-01-31T18:45:10Z")))
                .containsExactlyElementsOf(at("2027-02-01T18:45:10Z", "2027-02-03T18:45:10Z", "2027-02-05T18:45:10Z"));
    }

    @Test
    void noGrace_orNoOffsets_meansNoRetryAndNoGraceEnd() {
        Instant f = Instant.parse("2027-01-11T09:30:00Z");
        assertThat(FailurePolicy.schedule(cfg(0, List.of(1, 3), null), f)).isEmpty();
        assertThat(FailurePolicy.graceEnd(cfg(0, List.of(1, 3), null), f)).isNull();
        assertThat(FailurePolicy.schedule(cfg(7, List.of(), null), f)).isEmpty();
    }

    @Test
    void retryLeft_isAttemptsAlreadyMadeAgainstTheStoredScheduleSize() {
        assertThat(FailurePolicy.retryLeft(3, 1)).isTrue();
        assertThat(FailurePolicy.retryLeft(3, 3)).isTrue();
        assertThat(FailurePolicy.retryLeft(3, 4)).as("attempt 4 was the last scheduled one").isFalse();
        assertThat(FailurePolicy.retryLeft(0, 1)).isFalse();
    }
}
