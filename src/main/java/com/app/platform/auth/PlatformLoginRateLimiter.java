package com.app.platform.auth;

import com.app.exception.RateLimitExceededException;
import com.app.platform.service.OnboardingProperties.Limit;
import com.app.platform.service.TokenBucketRateLimiter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-IP and per-account throttles for platform login/refresh (bounded {@link TokenBucketRateLimiter}s). Every email bucket
 * applies to unknown emails exactly like known ones, so a 429 reveals nothing about existence.
 *
 * <p><b>Login (LAUNCH-01, PLAT-03 AC2).</b> The old per-email bucket was spent by every attempt before the password check, so
 * anyone who knew the super-admin's email could keep them out. Now:
 * <ul>
 *   <li>per client IP: every attempt costs a token (unchanged);</li>
 *   <li>a browser with a valid device cookie for this email (issued by an earlier successful login there, bound to the
 *       CURRENT password hash) is counted in its own per-device bucket and in a per-email device ceiling: failures from
 *       browsers without such a cookie never refuse it, and many collected cookies cannot multiply the bound;</li>
 *   <li>any other browser is counted per email + IP and in a per-email ceiling over all addresses (the bound on guessing
 *       from many addresses).</li>
 * </ul>
 * Each relevant bucket is charged BEFORE the password compare (atomic, no peek-then-charge overshoot under parallel
 * requests) and the token is given back when the login succeeds, so only failures count.
 */
@Slf4j
@Component
public class PlatformLoginRateLimiter {

    private static final String MESSAGE = "Too many attempts. Please try again later.";

    private final TokenBucketRateLimiter loginIp;
    private final TokenBucketRateLimiter loginEmail;
    private final TokenBucketRateLimiter loginEmailCeiling;
    private final TokenBucketRateLimiter loginDevice;
    private final TokenBucketRateLimiter loginDeviceCeiling;
    private final AtomicLong lastCeilingWarnNanos = new AtomicLong(System.nanoTime() - 120_000_000_000L);
    private final TokenBucketRateLimiter refreshIp;
    private final TokenBucketRateLimiter changePasswordIp;
    private final TokenBucketRateLimiter changePasswordAdmin;
    private final TokenBucketRateLimiter changePasswordAdminCeiling;

    public PlatformLoginRateLimiter(PlatformAuthProperties p) {
        this.loginIp = build(p.getLoginIp(), p.getMaxTrackedKeys());
        this.loginEmail = build(p.getLoginEmail(), p.getMaxTrackedKeys());
        this.loginEmailCeiling = build(p.getLoginEmailCeiling(), p.getMaxTrackedKeys());
        this.loginDevice = build(p.getLoginDevice(), p.getMaxTrackedKeys());
        this.loginDeviceCeiling = build(p.getLoginDeviceCeiling(), p.getMaxTrackedKeys());
        this.refreshIp = build(p.getRefreshIp(), p.getMaxTrackedKeys());
        this.changePasswordIp = build(p.getChangePasswordIp(), p.getMaxTrackedKeys());
        this.changePasswordAdmin = build(p.getChangePasswordAdmin(), p.getMaxTrackedKeys());
        this.changePasswordAdminCeiling = build(p.getChangePasswordAdminCeiling(), p.getMaxTrackedKeys());
    }

    private static TokenBucketRateLimiter build(Limit l, int maxKeys) {
        return new TokenBucketRateLimiter(l.getCapacity(), Duration.ofSeconds(l.getPeriodSeconds()), maxKeys, System::nanoTime);
    }

    public void checkLoginIp(String ipKey) {
        check(loginIp, ipKey);
    }

    /** The tokens one login attempt holds; {@link #succeeded()} gives them back (only failures are counted). */
    public static final class LoginAttempt {
        private final List<TokenBucketRateLimiter> limiters = new ArrayList<>(2);
        private final List<String> keys = new ArrayList<>(2);

        private void add(TokenBucketRateLimiter limiter, String key) {
            limiters.add(limiter);
            keys.add(key);
        }

        public void succeeded() {
            for (int i = 0; i < limiters.size(); i++) {
                limiters.get(i).refund(keys.get(i));
            }
            limiters.clear();
            keys.clear();
        }
    }

    /**
     * Charges the per-account budgets of one login attempt (call AFTER {@link #checkLoginIp}, BEFORE the password compare).
     *
     * @param deviceId the id of a VERIFIED device cookie for exactly this email, or null
     * @throws RateLimitExceededException 429 when a relevant budget is empty (nothing stays charged then)
     */
    public LoginAttempt beginLogin(String email, String ipKey, String deviceId) {
        LoginAttempt attempt = new LoginAttempt();
        String e = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
        if (deviceId != null) {
            String key = "device:" + deviceId;
            check(loginDevice, key);
            long retry = loginDeviceCeiling.tryAcquire(e);
            if (retry > 0) {
                loginDevice.refund(key);
                throw new RateLimitExceededException(MESSAGE, retry);
            }
            attempt.add(loginDevice, key);
            attempt.add(loginDeviceCeiling, e);
            return attempt;
        }
        String ipEmail = (ipKey == null ? "unknown" : ipKey) + "|" + e;
        check(loginEmail, ipEmail);
        long retry = loginEmailCeiling.tryAcquire(e);
        if (retry > 0) {
            loginEmail.refund(ipEmail); // refused before any compare: this attempt costs the address nothing per email
            warnCeiling();
            throw new RateLimitExceededException(MESSAGE, retry);
        }
        attempt.add(loginEmail, ipEmail);
        attempt.add(loginEmailCeiling, e);
        return attempt;
    }

    /** At most one line a minute, and never the email or the address (no values in logs). */
    private void warnCeiling() {
        long now = System.nanoTime();
        long last = lastCeilingWarnNanos.get();
        if (now - last >= 60_000_000_000L && lastCeilingWarnNanos.compareAndSet(last, now)) {
            log.warn("Platform login: the failed-attempt ceiling of an account is exhausted; sign-in from browsers without a "
                    + "device cookie for it is refused until it refills (browsers that signed in before are not affected)");
        }
    }

    public void checkRefreshIp(String ipKey) {
        check(refreshIp, ipKey);
    }

    /**
     * API-RD-07: change-password guesses the CURRENT password. Every attempt consumes the per-IP bucket; the per-admin+IP
     * bucket and the per-admin ceiling are only PEEKED here and charged by {@link #recordChangePasswordFailure} for a wrong
     * current password, so a stolen-session attacker's failures from his address never spend the real admin's budget.
     * Trade-off: an attacker with many addresses can still exhaust the ceiling (30 failures per window) and block
     * change-password for the admin until it refills (platform admins have no self-service reset).
     */
    public void checkChangePassword(String ipKey, Long adminId) {
        check(changePasswordIp, ipKey);
        String ip = ipKey == null ? "unknown" : ipKey;
        peek(changePasswordAdmin, "admin:" + adminId + "|" + ip);
        peek(changePasswordAdminCeiling, "admin:" + adminId);
    }

    public void recordChangePasswordFailure(String ipKey, Long adminId) {
        changePasswordAdmin.tryAcquire("admin:" + adminId + "|" + (ipKey == null ? "unknown" : ipKey));
        changePasswordAdminCeiling.tryAcquire("admin:" + adminId);
    }

    private static void peek(TokenBucketRateLimiter limiter, String key) {
        long retry = limiter.peek(key);
        if (retry > 0) {
            throw new RateLimitExceededException(MESSAGE, retry);
        }
    }

    private static void check(TokenBucketRateLimiter limiter, String key) {
        long retry = limiter.tryAcquire(key == null ? "unknown" : key);
        if (retry > 0) {
            throw new RateLimitExceededException(MESSAGE, retry);
        }
    }
}
