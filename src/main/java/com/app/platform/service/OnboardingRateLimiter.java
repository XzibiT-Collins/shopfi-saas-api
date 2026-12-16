package com.app.platform.service;

import com.app.exception.RateLimitExceededException;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Per-IP and per-email limits for the public onboarding endpoints. Throws {@link RateLimitExceededException}. */
@Component
public class OnboardingRateLimiter {

    private final TokenBucketRateLimiter signupIp;
    private final TokenBucketRateLimiter signupEmail;
    private final TokenBucketRateLimiter verifyIp;
    private final TokenBucketRateLimiter verifyEmail;
    private final TokenBucketRateLimiter statusIp;
    private final TokenBucketRateLimiter resendIp;
    private final TokenBucketRateLimiter resendEmail;
    private final TokenBucketRateLimiter findStoreIp;
    private final TokenBucketRateLimiter findStoreSlug;
    private final TokenBucketRateLimiter plansIp;
    private final TokenBucketRateLimiter slugAvailabilityIp;
    private final TokenBucketRateLimiter cardInitIp;
    private final TokenBucketRateLimiter cardInitToken;
    private final TokenBucketRateLimiter cardVerifyIp;

    public OnboardingRateLimiter(OnboardingProperties p) {
        int max = p.getMaxTrackedKeys();
        this.signupIp = build(p.getSignupIp(), max);
        this.signupEmail = build(p.getSignupEmail(), max);
        this.verifyIp = build(p.getVerifyIp(), max);
        this.verifyEmail = build(p.getVerifyEmail(), max);
        this.statusIp = build(p.getStatusIp(), max);
        this.resendIp = build(p.getResendIp(), max);
        this.resendEmail = build(p.getResendEmail(), max);
        this.findStoreIp = build(p.getFindStoreIp(), max);
        this.findStoreSlug = build(p.getFindStoreSlug(), max);
        this.plansIp = build(p.getPlansIp(), max);
        this.slugAvailabilityIp = build(p.getSlugAvailabilityIp(), max);
        this.cardInitIp = build(p.getCardInitIp(), max);
        this.cardInitToken = build(p.getCardInitToken(), max);
        this.cardVerifyIp = build(p.getCardVerifyIp(), max);
    }

    private static TokenBucketRateLimiter build(OnboardingProperties.Limit l, int maxKeys) {
        return new TokenBucketRateLimiter(l.getCapacity(), Duration.ofSeconds(l.getPeriodSeconds()), maxKeys, System::nanoTime);
    }

    public void checkCardInitIp(String ip) {
        check(cardInitIp, ip);
    }

    /** The key is the SHA-256 of the setup token (never the token itself), so the bucket map holds no secret. */
    public void checkCardInitToken(String tokenDigest) {
        check(cardInitToken, tokenDigest);
    }

    public void checkCardVerifyIp(String ip) {
        check(cardVerifyIp, ip);
    }

    /** API-RD-04: on the request input only, BEFORE any lookup, so a 429 is identical for known and unknown stores. */
    public void checkFindStoreIp(String ip) {
        check(findStoreIp, ip);
    }

    /** The key is the typed name (stripped, lower case), never anything read from the registry. */
    public void checkFindStoreSlug(String typedSlug) {
        check(findStoreSlug, normalize(typedSlug));
    }

    public void checkResendIp(String ip) {
        check(resendIp, ip);
    }

    public void checkResendEmail(String email) {
        check(resendEmail, normalize(email));
    }

    public void checkSignupIp(String ip) {
        check(signupIp, ip);
    }

    public void checkSignupEmail(String email) {
        check(signupEmail, normalize(email));
    }

    public void checkVerifyIp(String ip) {
        check(verifyIp, ip);
    }

    public void checkVerifyEmail(String email) {
        check(verifyEmail, normalize(email));
    }

    /** PLAN-01: the public plan list, 60 per 60 s per client IP by default. */
    public void checkPlansIp(String ip) {
        check(plansIp, ip);
    }

    /** SLUG-01: on the request input only, before any lookup, so a 429 says nothing about the slug. 10 per 60 s by default. */
    public void checkSlugAvailabilityIp(String ip) {
        check(slugAvailabilityIp, ip);
    }

    public void checkStatusIp(String ip) {
        check(statusIp, ip);
    }

    private static String normalize(String email) {
        return email == null ? "" : email.strip().toLowerCase(java.util.Locale.ROOT);
    }

    private static void check(TokenBucketRateLimiter limiter, String key) {
        long retry = limiter.tryAcquire(key == null ? "unknown" : key);
        if (retry > 0) {
            throw new RateLimitExceededException("Too many requests. Please try again later.", retry);
        }
    }
}
