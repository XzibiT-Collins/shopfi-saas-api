package com.app.platform.service;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Tunables for tenant onboarding (prefix {@code onboarding}). Defaults are production-safe. */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "onboarding")
public class OnboardingProperties {

    private int otpValidMinutes = 10;
    private int maxOtpAttempts = 5;
    private int lockoutMinutes = 15;
    /**
     * PENDING signups that were verified (the owner proved the e-mail; still in the card step, or a crashed provisioning queue)
     * and are older than this are purged when someone signs up with the same slug or email.
     */
    private int pendingTtlHours = 24;
    /**
     * SIGNUP-RESUME-01 AC4: a PENDING signup whose code was NEVER verified (no proof the e-mail is the signer's) holds its slug and
     * e-mail for this long only; after it the next signup with the same slug or e-mail purges it.
     */
    private int unverifiedPendingTtlMinutes = 60;
    /** Scheme and admin path used to build the ACTIVE-status URLs from {@code tenant.base-domain}. */
    private String publicScheme = "https";
    private String adminLoginPath = "/admin/login";

    /** Max OTP re-sends per signup row over its lifetime (the first code does not count). */
    private int maxResends = 3;
    /** Minimum gap between two codes for the same signup. */
    private int resendCooldownSeconds = 60;
    /** Hard cap on tracked keys per rate-limit bucket map; beyond it new keys share one overflow bucket. */
    private int maxTrackedKeys = 10_000;

    private Limit signupIp = new Limit(5, 3600);
    private Limit signupEmail = new Limit(3, 3600);
    private Limit verifyIp = new Limit(20, 600);
    private Limit verifyEmail = new Limit(10, 600);
    private Limit statusIp = new Limit(60, 60);
    private Limit resendIp = new Limit(10, 3600);
    private Limit resendEmail = new Limit(3, 3600);
    /** API-RD-04 find-store: per client IP, and per typed store name (bounds mail to one owner from any number of IPs). */
    private Limit findStoreIp = new Limit(10, 600);
    private Limit findStoreSlug = new Limit(3, 3600);
    /** PLAN-01 public plan list ({@code GET /plans}): per client IP (plans.md section 12). */
    private Limit plansIp = new Limit(60, 60);
    /** SLUG-01 {@code GET /slug-availability}: per client IP. */
    private Limit slugAvailabilityIp = new Limit(10, 60);
    /** BILL-02 card step (billing.md section 18): checkout initialization per IP and per setup token, callback verify per IP. */
    private Limit cardInitIp = new Limit(10, 600);
    private Limit cardInitToken = new Limit(5, 600);
    private Limit cardVerifyIp = new Limit(20, 600);

    /** {@code capacity} requests per {@code periodSeconds} (burst = capacity, continuous refill). */
    @Getter
    @Setter
    public static class Limit {
        private int capacity;
        private long periodSeconds;

        public Limit() {
        }

        public Limit(int capacity, long periodSeconds) {
            this.capacity = capacity;
            this.periodSeconds = periodSeconds;
        }
    }
}
