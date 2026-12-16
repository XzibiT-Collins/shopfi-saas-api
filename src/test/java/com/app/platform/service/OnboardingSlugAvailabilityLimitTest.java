package com.app.platform.service;

import com.app.exception.RateLimitExceededException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** SLUG-01: the slug-availability limiter, 10 per 60 s per client IP by default, configurable (no Spring, no database). */
class OnboardingSlugAvailabilityLimitTest {

    @Test
    void defaultIsTenPerMinute() {
        OnboardingProperties p = new OnboardingProperties();
        assertThat(p.getSlugAvailabilityIp().getCapacity()).isEqualTo(10);
        assertThat(p.getSlugAvailabilityIp().getPeriodSeconds()).isEqualTo(60);
    }

    @Test
    void eleventhCallFromOneIpIs429WithRetryAfter_anotherIpIsUnaffected() {
        OnboardingRateLimiter limiter = new OnboardingRateLimiter(new OnboardingProperties());
        for (int i = 0; i < 10; i++) {
            limiter.checkSlugAvailabilityIp("203.0.113.1");
        }
        assertThatThrownBy(() -> limiter.checkSlugAvailabilityIp("203.0.113.1"))
                .isInstanceOfSatisfying(RateLimitExceededException.class, e -> {
                    assertThat(e.getRetryAfterSeconds()).isBetween(1L, 60L);
                    assertThat(e.getMessage()).isEqualTo("Too many requests. Please try again later.");
                });
        limiter.checkSlugAvailabilityIp("203.0.113.2");
    }

    @Test
    void capacityAndPeriodAreConfigurable_andTheBucketIsItsOwn() {
        OnboardingProperties p = new OnboardingProperties();
        p.setSlugAvailabilityIp(new OnboardingProperties.Limit(2, 600));
        OnboardingRateLimiter limiter = new OnboardingRateLimiter(p);
        limiter.checkSlugAvailabilityIp("198.51.100.9");
        limiter.checkSlugAvailabilityIp("198.51.100.9");
        assertThatThrownBy(() -> limiter.checkSlugAvailabilityIp("198.51.100.9"))
                .isInstanceOfSatisfying(RateLimitExceededException.class, e -> assertThat(e.getRetryAfterSeconds()).isGreaterThan(60L));
        // the status bucket of the same IP is untouched
        limiter.checkStatusIp("198.51.100.9");
    }
}
