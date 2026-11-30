package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/**
 * The money and classification rules of billing.md 6.2, 6.3 and 6.6 as PURE functions (no I/O, no clock): the period maths, the
 * classification of a requested change, the proration (BigDecimal, {@code HALF_UP}, whole seconds) and the tax split. Every
 * amount a member is charged comes from here, computed from server state, never from a client value.
 */
public final class ChangeMath {

    /** A charge amount stays at or below the plan price bound (billing.md 6.5). */
    public static final long MAX_CHARGE_PESEWAS = 100_000_000L;

    private ChangeMath() {
    }

    public enum Classification { UPGRADE, DOWNGRADE, INTERVAL_CHANGE, SAME }

    /**
     * 6.3: same plan and interval is SAME; same plan, other interval INTERVAL_CHANGE; another plan with a higher catalog monthly
     * price UPGRADE, otherwise (lower OR EQUAL) DOWNGRADE.
     */
    public static Classification classify(long currentPlanId, BillingInterval currentInterval, long currentMonthlyPrice,
                                          long targetPlanId, BillingInterval targetInterval, long targetMonthlyPrice) {
        if (currentPlanId == targetPlanId) {
            return currentInterval == targetInterval ? Classification.SAME : Classification.INTERVAL_CHANGE;
        }
        return targetMonthlyPrice > currentMonthlyPrice ? Classification.UPGRADE : Classification.DOWNGRADE;
    }

    /** 6.2: period {@code n} ends at {@code anchor + n intervals} (UTC, from the anchor, so the day of month never drifts). */
    public static Instant periodEnd(Instant anchor, BillingInterval interval, int n) {
        ZonedDateTime z = anchor.atZone(ZoneOffset.UTC);
        return (interval == BillingInterval.ANNUAL ? z.plusYears(n) : z.plusMonths(n)).toInstant();
    }

    /** The proration of an immediate change (6.3); all values in whole seconds and pesewas. */
    public record Proration(Instant periodStart, Instant periodEnd, Instant changeAt, long periodSeconds, long remainingSeconds,
                            long priceDifferencePesewas, long deltaPesewas) {
    }

    /**
     * {@code delta = round_half_up((newPrice - oldPrice) x remainingSeconds / periodSeconds)}; the remaining time is clamped to
     * {@code [0, periodSeconds]} (a change before the period starts or after it ends never charges more than the full period).
     */
    public static Proration prorate(long oldPrice, long newPrice, Instant periodStart, Instant periodEnd, Instant changeAt) {
        long periodSeconds = Duration.between(periodStart, periodEnd).getSeconds();
        if (periodSeconds <= 0) {
            throw new IllegalArgumentException("a billing period has a positive length");
        }
        long remaining = Duration.between(changeAt, periodEnd).getSeconds();
        remaining = Math.max(0, Math.min(periodSeconds, remaining));
        long diff = newPrice - oldPrice;
        BigDecimal exact = BigDecimal.valueOf(diff).multiply(BigDecimal.valueOf(remaining))
                .divide(BigDecimal.valueOf(periodSeconds), 0, RoundingMode.HALF_UP);
        return new Proration(periodStart, periodEnd, changeAt, periodSeconds, remaining, diff, exact.longValueExact());
    }

    /** net, tax and the amount the card is charged (6.6). */
    public record Split(long netPesewas, long taxPesewas, long totalPesewas) {
    }

    /**
     * No rate (null or 0): no tax. INCLUSIVE: the price is final, the tax is extracted ({@code net = round(price x 10000 /
     * (10000 + bps))}). EXCLUSIVE: the tax is added to the price ({@code tax = round(net x bps / 10000)}).
     */
    public static Split split(long price, BillingSettingsData cfg) {
        Integer bps = cfg.taxRateBps();
        if (bps == null || bps <= 0) {
            return new Split(price, 0, price);
        }
        if (cfg.taxInclusive()) {
            long net = BigDecimal.valueOf(price).multiply(BigDecimal.valueOf(10000))
                    .divide(BigDecimal.valueOf(10000L + bps), 0, RoundingMode.HALF_UP).longValueExact();
            return new Split(net, price - net, price);
        }
        long tax = BigDecimal.valueOf(price).multiply(BigDecimal.valueOf(bps)).divide(BigDecimal.valueOf(10000), 0, RoundingMode.HALF_UP)
                .longValueExact();
        return new Split(price, tax, price + tax);
    }

    /** What the card pays for a price: the price itself unless the tax is exclusive (then price plus tax). */
    public static long charged(long price, BillingSettingsData cfg) {
        return split(price, cfg).totalPesewas();
    }
}
