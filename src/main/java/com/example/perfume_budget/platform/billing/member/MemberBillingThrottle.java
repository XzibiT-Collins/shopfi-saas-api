package com.example.perfume_budget.platform.billing.member;

import com.example.perfume_budget.exception.RateLimitExceededException;
import com.example.perfume_budget.platform.service.TokenBucketRateLimiter;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The per-tenant token buckets of the member billing API (billing.md section 18, per JVM instance, burst = capacity):
 * {@code admin-card-init} 5 / 600 s, {@code admin-card-verify} 10 / 600 s, {@code admin-change-preview} 30 / 600 s,
 * {@code admin-change} 6 / 600 s, {@code admin-cancel} 10 / 600 s. Applied after authorization and before the body is processed.
 * A throttled request is 429 with {@code Retry-After}. The key is the immutable tenant id.
 */
@Component
public class MemberBillingThrottle {

    private final TokenBucketRateLimiter cardInit;
    private final TokenBucketRateLimiter cardVerify;
    private final TokenBucketRateLimiter preview;
    private final TokenBucketRateLimiter change;
    private final TokenBucketRateLimiter cancel;
    private final TokenBucketRateLimiter retry;
    private final TokenBucketRateLimiter retrySpacing;

    public MemberBillingThrottle(
            @Value("${billing.rate.admin-card-init.capacity:5}") int cardInitCapacity,
            @Value("${billing.rate.admin-card-init.period-seconds:600}") int cardInitPeriod,
            @Value("${billing.rate.admin-card-verify.capacity:10}") int cardVerifyCapacity,
            @Value("${billing.rate.admin-card-verify.period-seconds:600}") int cardVerifyPeriod,
            @Value("${billing.rate.admin-change-preview.capacity:30}") int previewCapacity,
            @Value("${billing.rate.admin-change-preview.period-seconds:600}") int previewPeriod,
            @Value("${billing.rate.admin-change.capacity:6}") int changeCapacity,
            @Value("${billing.rate.admin-change.period-seconds:600}") int changePeriod,
            @Value("${billing.rate.admin-cancel.capacity:10}") int cancelCapacity,
            @Value("${billing.rate.admin-cancel.period-seconds:600}") int cancelPeriod,
            @Value("${billing.rate.admin-retry.capacity:3}") int retryCapacity,
            @Value("${billing.rate.admin-retry.period-seconds:600}") int retryPeriod,
            @Value("${billing.rate.admin-retry.min-spacing-seconds:60}") int retrySpacingSeconds) {
        this.cardInit = bucket(cardInitCapacity, cardInitPeriod);
        this.cardVerify = bucket(cardVerifyCapacity, cardVerifyPeriod);
        this.preview = bucket(previewCapacity, previewPeriod);
        this.change = bucket(changeCapacity, changePeriod);
        this.cancel = bucket(cancelCapacity, cancelPeriod);
        this.retry = bucket(retryCapacity, retryPeriod);
        this.retrySpacing = bucket(1, retrySpacingSeconds);
    }

    private static TokenBucketRateLimiter bucket(int capacity, int periodSeconds) {
        return new TokenBucketRateLimiter(Math.max(1, capacity), Duration.ofSeconds(Math.max(1, periodSeconds)));
    }

    public void cardInit(long tenantId) {
        take(cardInit, tenantId);
    }

    public void cardVerify(long tenantId) {
        take(cardVerify, tenantId);
    }

    public void preview(long tenantId) {
        take(preview, tenantId);
    }

    /** {@code admin-change}: also the limiter of {@code subscribe} (billing.md 18). */
    public void change(long tenantId) {
        take(change, tenantId);
    }

    public void cancel(long tenantId) {
        take(cancel, tenantId);
    }

    /** {@code admin-retry}: at most 3 per 10 minutes and at least 60 seconds apart (billing.md 18, 8.6). */
    public void retry(long tenantId) {
        take(retrySpacing, tenantId);
        take(retry, tenantId);
    }

    private static void take(TokenBucketRateLimiter limiter, long tenantId) {
        long wait = limiter.tryAcquire("tenant:" + tenantId);
        if (wait > 0) {
            throw new RateLimitExceededException("Too many requests. Please try again later.", wait);
        }
    }

    /** Test support only. */
    public void reset() {
        cardInit.reset();
        cardVerify.reset();
        preview.reset();
        change.reset();
        cancel.reset();
        retry.reset();
        retrySpacing.reset();
    }
}
