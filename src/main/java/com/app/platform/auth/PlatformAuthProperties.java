package com.app.platform.auth;

import com.app.platform.service.OnboardingProperties.Limit;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Tunables for platform super-admin auth (prefix {@code platform.auth}). Defaults are production-safe. */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "platform.auth")
public class PlatformAuthProperties {

    /** Platform sessions are deliberately shorter lived than tenant sessions. */
    private Duration accessTtl = Duration.ofMinutes(15);
    private Duration refreshTtl = Duration.ofHours(12);

    /** Every login attempt (success or failure) consumes a token. */
    private Limit loginIp = new Limit(10, 300);
    /**
     * LAUNCH-01 (PLAT-03 AC2): FAILED logins only, per email + client IP, for a browser without a valid device cookie. A
     * success gives its token back, and failures from one address never spend another address's budget.
     */
    private Limit loginEmail = new Limit(5, 900);
    /**
     * FAILED logins only, per email over ALL addresses, for browsers without a valid device cookie: the bound on guessing one
     * account from many addresses. A browser holding a device cookie of that email does not use (or feel) this budget.
     */
    private Limit loginEmailCeiling = new Limit(10, 900);
    /**
     * FAILED logins only, per device cookie (a browser that signed in to this email with its CURRENT password; a password
     * change unbinds every older cookie).
     */
    private Limit loginDevice = new Limit(5, 900);
    /**
     * FAILED logins only, per email, summed over ALL its device cookies (review B1): however many valid cookies someone holds,
     * guesses through them stay bounded. Only holders of a cookie bound to the current password can spend it.
     */
    private Limit loginDeviceCeiling = new Limit(10, 900);
    /** Lifetime of the device cookie; renewed by every successful login. */
    private Duration deviceTtl = Duration.ofDays(90);
    private Limit refreshIp = new Limit(30, 300);
    /** API-RD-07: every change-password attempt (success or failure) consumes a token. */
    private Limit changePasswordIp = new Limit(10, 900);
    /** Failed current-password attempts only, per admin + client IP; and a looser per-admin ceiling over all addresses. */
    private Limit changePasswordAdmin = new Limit(5, 900);
    private Limit changePasswordAdminCeiling = new Limit(30, 900);
    private int maxTrackedKeys = 10_000;
}
