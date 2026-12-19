package com.app.security;

import com.app.platform.service.OnboardingProperties.Limit;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * LOGIN-RL-01: throttles of the tenant password login {@code POST /api/v1/auth/login} (every role: ADMIN, FRONT_DESK,
 * CUSTOMER), prefix {@code application.auth.login}. Same design as the platform console login (LAUNCH-01); defaults are
 * production-safe. An "account" is one tenant + one normalised email: the same address in two stores is two accounts.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "application.auth.login")
public class StoreLoginProperties {

    /**
     * Every login attempt (success or failure), per client IP over all stores. Looser than the console's because shoppers of
     * a store often share one address (mobile carrier NAT, an office, a shop's wifi).
     */
    private Limit ip = new Limit(30, 300);
    /** FAILED logins only, per tenant + email + client IP, for a browser without a valid device cookie of that account. */
    private Limit account = new Limit(5, 900);
    /** FAILED logins only, per tenant + email over ALL addresses, for browsers without a valid device cookie. */
    private Limit accountCeiling = new Limit(10, 900);
    /** FAILED logins only, per device cookie (a browser that signed in to this account with its CURRENT password). */
    private Limit device = new Limit(5, 900);
    /** FAILED logins only, per tenant + email, summed over ALL its device cookies: many cookies cannot multiply the bound. */
    private Limit deviceCeiling = new Limit(10, 900);
    /** Lifetime of the device cookie; renewed by every completed sign-in. */
    private Duration deviceTtl = Duration.ofDays(90);
    /**
     * Keys tracked per budget. Higher than the console's: one instance serves every store and its shoppers. A full map
     * fails closed into one shared bucket per budget (see {@link com.app.platform.service.TokenBucketRateLimiter}).
     */
    private int maxTrackedKeys = 50_000;
}
