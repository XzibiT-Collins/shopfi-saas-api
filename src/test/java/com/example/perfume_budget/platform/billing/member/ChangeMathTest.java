package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import java.time.Instant;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** BILL-03 AC10: the proration table of billing.md 6.3 (every row, HALF_UP), the period table of 6.2, the tax table of 6.6 and the classification matrix. */
class ChangeMathTest {

    static Stream<Arguments> prorationRows() {
        return Stream.of(
                row("day1-31d", 39900, 99900, "2026-12-11T09:30:00Z", "2027-01-11T09:30:00Z", "2026-12-11T10:30:00Z", 2678400, 2674800, 59919),
                row("start-instant-31d", 39900, 99900, "2026-12-11T09:30:00Z", "2027-01-11T09:30:00Z", "2026-12-11T09:30:00Z", 2678400, 2678400, 60000),
                row("mid-31d", 39900, 99900, "2026-12-11T09:30:00Z", "2027-01-11T09:30:00Z", "2026-12-21T09:30:00Z", 2678400, 1814400, 40645),
                row("last-day-31d", 39900, 99900, "2026-12-11T09:30:00Z", "2027-01-11T09:30:00Z", "2027-01-10T09:30:00Z", 2678400, 86400, 1935),
                row("31d-march", 39900, 99900, "2027-03-11T09:30:00Z", "2027-04-11T09:30:00Z", "2027-03-12T09:30:00Z", 2678400, 2592000, 58065),
                row("28d-february-half", 14900, 39900, "2027-02-11T09:30:00Z", "2027-03-11T09:30:00Z", "2027-02-25T09:30:00Z", 2419200, 1209600, 12500),
                row("28d-half-pesewa", 14899, 39900, "2027-02-11T09:30:00Z", "2027-03-11T09:30:00Z", "2027-02-25T09:30:00Z", 2419200, 1209600, 12501),
                row("30d-april", 14900, 39900, "2027-04-11T09:30:00Z", "2027-05-11T09:30:00Z", "2027-04-21T09:30:00Z", 2592000, 1728000, 16667),
                row("anchor-31-clamped", 39900, 99900, "2027-01-31T08:00:00Z", "2027-02-28T08:00:00Z", "2027-02-14T08:00:00Z", 2419200, 1209600, 30000),
                row("free-to-paid", 0, 14900, "2026-12-11T09:30:00Z", "2027-01-11T09:30:00Z", "2026-12-21T09:30:00Z", 2678400, 1814400, 10094),
                row("annual-365d", 383040, 959040, "2026-12-11T09:30:00Z", "2027-12-11T09:30:00Z", "2027-06-11T09:30:00Z", 31536000, 15811200, 288789),
                row("annual-leap-366d", 383040, 959040, "2027-12-11T09:30:00Z", "2028-12-11T09:30:00Z", "2028-03-11T09:30:00Z", 31622400, 23760000, 432787),
                row("annual-last-day", 383040, 959040, "2027-12-11T09:30:00Z", "2028-12-11T09:30:00Z", "2028-12-10T09:30:00Z", 31622400, 86400, 1574));
    }

    private static Arguments row(String id, long oldP, long newP, String start, String end, String at, long period, long remaining, long delta) {
        return Arguments.of(id, oldP, newP, Instant.parse(start), Instant.parse(end), Instant.parse(at), period, remaining, delta);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("prorationRows")
    void prorationTable(String id, long oldP, long newP, Instant start, Instant end, Instant at, long period, long remaining, long delta) {
        ChangeMath.Proration p = ChangeMath.prorate(oldP, newP, start, end, at);
        assertThat(p.periodSeconds()).isEqualTo(period);
        assertThat(p.remainingSeconds()).isEqualTo(remaining);
        assertThat(p.deltaPesewas()).isEqualTo(delta);
        assertThat(p.priceDifferencePesewas()).isEqualTo(newP - oldP);
    }

    @Test
    void roundingIsHalfUpNotHalfEven_atTheBound() {
        // 12500.5 exactly: HALF_UP gives 12501, HALF_EVEN would give 12500
        ChangeMath.Proration p = ChangeMath.prorate(14899, 39900, Instant.parse("2027-02-11T09:30:00Z"), Instant.parse("2027-03-11T09:30:00Z"),
                Instant.parse("2027-02-25T09:30:00Z"));
        assertThat(p.deltaPesewas()).isEqualTo(12501);
        // a fraction just below .5 rounds down
        assertThat(ChangeMath.prorate(0, 1, Instant.parse("2027-01-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:10Z"),
                Instant.parse("2027-01-01T00:00:06Z")).deltaPesewas()).isEqualTo(0); // 4/10 = 0.4
        assertThat(ChangeMath.prorate(0, 1, Instant.parse("2027-01-01T00:00:00Z"), Instant.parse("2027-01-01T00:00:10Z"),
                Instant.parse("2027-01-01T00:00:05Z")).deltaPesewas()).isEqualTo(1); // 5/10 = 0.5 rounds away from zero
    }

    @Test
    void aChangeOutsideThePeriodIsClamped_neverMoreThanTheFullPeriodDifference() {
        Instant s = Instant.parse("2026-12-11T09:30:00Z");
        Instant e = Instant.parse("2027-01-11T09:30:00Z");
        assertThat(ChangeMath.prorate(39900, 99900, s, e, s.minusSeconds(3600)).deltaPesewas()).isEqualTo(60000);
        assertThat(ChangeMath.prorate(39900, 99900, s, e, e.plusSeconds(3600)).deltaPesewas()).isEqualTo(0);
        assertThat(ChangeMath.prorate(39900, 99900, s, e, e).remainingSeconds()).isEqualTo(0);
    }

    @Test
    void aTargetNotAboveTheLockedPriceGivesZeroOrNegativeDelta() {
        Instant s = Instant.parse("2026-12-11T09:30:00Z");
        Instant e = Instant.parse("2027-01-11T09:30:00Z");
        assertThat(ChangeMath.prorate(99900, 99900, s, e, s.plusSeconds(100)).deltaPesewas()).isEqualTo(0);
        assertThat(ChangeMath.prorate(99900, 39900, s, e, s.plusSeconds(100)).deltaPesewas()).isNegative();
    }

    @Test
    void periodEnd_neverDrifts_andClampsTheDayOfMonth() {
        Instant jan31 = Instant.parse("2026-01-31T08:00:00Z");
        assertThat(ChangeMath.periodEnd(jan31, BillingInterval.MONTHLY, 1)).isEqualTo(Instant.parse("2026-02-28T08:00:00Z"));
        assertThat(ChangeMath.periodEnd(jan31, BillingInterval.MONTHLY, 2)).isEqualTo(Instant.parse("2026-03-31T08:00:00Z"));
        assertThat(ChangeMath.periodEnd(jan31, BillingInterval.MONTHLY, 3)).isEqualTo(Instant.parse("2026-04-30T08:00:00Z"));
        assertThat(ChangeMath.periodEnd(jan31, BillingInterval.MONTHLY, 13)).isEqualTo(Instant.parse("2027-02-28T08:00:00Z"));
        assertThat(ChangeMath.periodEnd(Instant.parse("2028-02-29T00:00:00Z"), BillingInterval.ANNUAL, 1)).isEqualTo(Instant.parse("2029-02-28T00:00:00Z"));
        assertThat(ChangeMath.periodEnd(Instant.parse("2028-02-29T00:00:00Z"), BillingInterval.ANNUAL, 4)).isEqualTo(Instant.parse("2032-02-29T00:00:00Z"));
    }

    @Test
    void classification_matrix() {
        // current plan 2 (monthly 39900) MONTHLY
        assertThat(ChangeMath.classify(2, BillingInterval.MONTHLY, 39900, 2, BillingInterval.MONTHLY, 39900)).isEqualTo(ChangeMath.Classification.SAME);
        assertThat(ChangeMath.classify(2, BillingInterval.MONTHLY, 39900, 2, BillingInterval.ANNUAL, 39900)).isEqualTo(ChangeMath.Classification.INTERVAL_CHANGE);
        assertThat(ChangeMath.classify(2, BillingInterval.ANNUAL, 39900, 2, BillingInterval.MONTHLY, 39900)).isEqualTo(ChangeMath.Classification.INTERVAL_CHANGE);
        assertThat(ChangeMath.classify(2, BillingInterval.MONTHLY, 39900, 3, BillingInterval.MONTHLY, 99900)).isEqualTo(ChangeMath.Classification.UPGRADE);
        assertThat(ChangeMath.classify(3, BillingInterval.MONTHLY, 99900, 2, BillingInterval.MONTHLY, 39900)).isEqualTo(ChangeMath.Classification.DOWNGRADE);
        // an EQUAL catalog price counts as a downgrade: a deferred change never charges
        assertThat(ChangeMath.classify(2, BillingInterval.MONTHLY, 39900, 5, BillingInterval.MONTHLY, 39900)).isEqualTo(ChangeMath.Classification.DOWNGRADE);
        // one kobo above is an upgrade
        assertThat(ChangeMath.classify(2, BillingInterval.MONTHLY, 39900, 5, BillingInterval.MONTHLY, 39901)).isEqualTo(ChangeMath.Classification.UPGRADE);
        // a free plan to a paid one
        assertThat(ChangeMath.classify(1, BillingInterval.MONTHLY, 0, 2, BillingInterval.MONTHLY, 14900)).isEqualTo(ChangeMath.Classification.UPGRADE);
    }

    private static BillingSettingsData tax(Integer bps, boolean inclusive) {
        BillingSettingsData d = org.mockito.Mockito.mock(BillingSettingsData.class);
        org.mockito.Mockito.when(d.taxRateBps()).thenReturn(bps);
        org.mockito.Mockito.when(d.taxInclusive()).thenReturn(inclusive);
        return d;
    }

    @ParameterizedTest(name = "{0} {1} bps {2}")
    @MethodSource("taxRows")
    void taxTable(boolean inclusive, long input, Integer bps, long net, long tax, long total) {
        ChangeMath.Split s = ChangeMath.split(input, tax(bps, inclusive));
        assertThat(s.netPesewas()).isEqualTo(net);
        assertThat(s.taxPesewas()).isEqualTo(tax);
        assertThat(s.totalPesewas()).isEqualTo(total);
        assertThat(s.netPesewas() + s.taxPesewas()).isEqualTo(s.totalPesewas());
    }

    static Stream<Arguments> taxRows() {
        return Stream.of(
                Arguments.of(true, 39900L, 1500, 34696L, 5204L, 39900L), Arguments.of(true, 14900L, 1500, 12957L, 1943L, 14900L),
                Arguments.of(true, 39900L, 250, 38927L, 973L, 39900L), Arguments.of(true, 1L, 1500, 1L, 0L, 1L),
                Arguments.of(true, 39900L, 0, 39900L, 0L, 39900L), Arguments.of(false, 39900L, 1500, 39900L, 5985L, 45885L),
                Arguments.of(false, 14901L, 1250, 14901L, 1863L, 16764L), Arguments.of(false, 1L, 5000, 1L, 1L, 2L),
                Arguments.of(false, 10L, 5000, 10L, 5L, 15L), Arguments.of(false, 39900L, null, 39900L, 0L, 39900L),
                Arguments.of(true, 39900L, null, 39900L, 0L, 39900L));
    }

    @Test
    void charged_isThePriceUnlessTheTaxIsExclusive() {
        assertThat(ChangeMath.charged(39900, tax(1500, true))).isEqualTo(39900);
        assertThat(ChangeMath.charged(39900, tax(1500, false))).isEqualTo(45885);
        assertThat(ChangeMath.charged(39900, tax(null, false))).isEqualTo(39900);
    }
}
