package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.exception.RateLimitExceededException;
import com.example.perfume_budget.platform.auth.PlatformPrincipal;
import com.example.perfume_budget.platform.service.TokenBucketRateLimiter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Per platform-admin throttles of the billing console (billing.md section 18, token buckets per JVM): credentials
 * verification (a Paystack call: {@code platform-verify-credentials}, 5 per 600 s) and every settings or credentials
 * write ({@code platform-settings-write}, 30 per 600 s). A throttled request is 429 with {@code Retry-After}.
 */
@Component
public class BillingAdminThrottle {

    private final TokenBucketRateLimiter verify;
    private final TokenBucketRateLimiter write;
    private final TokenBucketRateLimiter reconcileRun;
    private final TokenBucketRateLimiter action;
    private final TokenBucketRateLimiter documentResend;
    private final TokenBucketRateLimiter refund;

    public BillingAdminThrottle(
            @Value("${billing.rate.platform-verify-credentials.capacity:5}") int verifyCapacity,
            @Value("${billing.rate.platform-verify-credentials.period-seconds:600}") int verifyPeriod,
            @Value("${billing.rate.platform-settings-write.capacity:30}") int writeCapacity,
            @Value("${billing.rate.platform-settings-write.period-seconds:600}") int writePeriod,
            @Value("${billing.rate.platform-reconcile-run.capacity:2}") int runCapacity,
            @Value("${billing.rate.platform-reconcile-run.period-seconds:600}") int runPeriod,
            @Value("${billing.rate.platform-action.capacity:30}") int actionCapacity,
            @Value("${billing.rate.platform-action.period-seconds:600}") int actionPeriod,
            @Value("${billing.rate.admin-document-resend.capacity:5}") int resendCapacity,
            @Value("${billing.rate.admin-document-resend.period-seconds:3600}") int resendPeriod,
            @Value("${billing.rate.platform-refund.capacity:10}") int refundCapacity,
            @Value("${billing.rate.platform-refund.period-seconds:600}") int refundPeriod) {
        this.refund = new TokenBucketRateLimiter(Math.max(1, refundCapacity), Duration.ofSeconds(Math.max(1, refundPeriod)));
        this.documentResend = new TokenBucketRateLimiter(Math.max(1, resendCapacity), Duration.ofSeconds(Math.max(1, resendPeriod)));
        this.reconcileRun = new TokenBucketRateLimiter(Math.max(1, runCapacity), Duration.ofSeconds(Math.max(1, runPeriod)));
        this.action = new TokenBucketRateLimiter(Math.max(1, actionCapacity), Duration.ofSeconds(Math.max(1, actionPeriod)));
        this.verify = new TokenBucketRateLimiter(Math.max(1, verifyCapacity), Duration.ofSeconds(Math.max(1, verifyPeriod)));
        this.write = new TokenBucketRateLimiter(Math.max(1, writeCapacity), Duration.ofSeconds(Math.max(1, writePeriod)));
    }

    public void verifyCredentials(PlatformPrincipal actor) {
        take(verify, actor);
    }

    /** billing.md 18 {@code platform-reconcile-run}: 2 per 600 s per platform admin. */
    public void reconcileRun(PlatformPrincipal actor) {
        take(reconcileRun, actor);
    }

    /** billing.md 18 {@code platform-action}: 30 per 600 s per platform admin (finding resolve, event retry). */
    public void action(PlatformPrincipal actor) {
        take(action, actor);
    }

    /** billing.md 18 {@code admin-document-resend}: 5 per 3600 s per TENANT (the member's resend of an invoice e-mail). */
    public void documentResend(long tenantId) {
        long wait = documentResend.tryAcquire("tenant:" + tenantId);
        if (wait > 0) {
            throw new RateLimitExceededException("Too many requests. Please try again later.", wait);
        }
    }

    /** billing.md 18 {@code platform-refund}: 10 per 600 s per platform admin (a refund moves money). */
    public void refund(PlatformPrincipal actor) {
        take(refund, actor);
    }

    public void write(PlatformPrincipal actor) {
        take(write, actor);
    }

    private static void take(TokenBucketRateLimiter limiter, PlatformPrincipal actor) {
        long wait = limiter.tryAcquire("admin:" + actor.id());
        if (wait > 0) {
            throw new RateLimitExceededException("Too many requests. Please try again later.", wait);
        }
    }

    /** Test support only: forget every bucket. */
    public void reset() {
        verify.reset();
        write.reset();
        reconcileRun.reset();
        action.reset();
        documentResend.reset();
        refund.reset();
    }
}
