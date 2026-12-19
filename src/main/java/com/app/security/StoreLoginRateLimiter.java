package com.app.security;

import com.app.exception.RateLimitExceededException;
import com.app.platform.service.OnboardingProperties.Limit;
import com.app.platform.service.TokenBucketRateLimiter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * LOGIN-RL-01: throttles of the tenant password login, the design of the platform console login (LAUNCH-01,
 * {@code PlatformLoginRateLimiter}) applied per store. An account is tenant slug + normalised email. Every budget applies to
 * unknown emails exactly like known ones (keys come from the request, never from a lookup), so a 429 reveals nothing.
 * <ul>
 *   <li>per client IP: every attempt costs a token;</li>
 *   <li>a browser with a valid device cookie of this account (issued by an earlier sign-in there, bound to the tenant, the
 *       email and the CURRENT password hash, see {@link StoreDeviceTokens}) is counted in its own per-device bucket and in a
 *       per-account device ceiling: failures from browsers without such a cookie never refuse it, and many collected cookies
 *       cannot multiply the bound;</li>
 *   <li>any other browser is counted per account + IP and in a per-account ceiling over all addresses.</li>
 * </ul>
 * The per-account buckets are charged BEFORE the password compare (atomic: parallel requests cannot overshoot) and refunded
 * when the password turns out right, so only failures count.
 */
@Slf4j
@Component
public class StoreLoginRateLimiter {

    static final String MESSAGE = "Too many attempts. Please try again later.";
    /** RFC 5321 path limit; a longer "email" is keyed by its digest so a key never grows with the request. */
    private static final int MAX_RAW_EMAIL_KEY = 254;

    private final TokenBucketRateLimiter ip;
    private final TokenBucketRateLimiter account;
    private final TokenBucketRateLimiter accountCeiling;
    private final TokenBucketRateLimiter device;
    private final TokenBucketRateLimiter deviceCeiling;
    private final AtomicLong lastCeilingWarnNanos = new AtomicLong(System.nanoTime() - 120_000_000_000L);

    @org.springframework.beans.factory.annotation.Autowired
    public StoreLoginRateLimiter(StoreLoginProperties p) {
        this(p, System::nanoTime);
    }

    StoreLoginRateLimiter(StoreLoginProperties p, LongSupplier clock) {
        this.ip = build(p.getIp(), p.getMaxTrackedKeys(), clock);
        this.account = build(p.getAccount(), p.getMaxTrackedKeys(), clock);
        this.accountCeiling = build(p.getAccountCeiling(), p.getMaxTrackedKeys(), clock);
        this.device = build(p.getDevice(), p.getMaxTrackedKeys(), clock);
        this.deviceCeiling = build(p.getDeviceCeiling(), p.getMaxTrackedKeys(), clock);
    }

    private static TokenBucketRateLimiter build(Limit l, int maxKeys, LongSupplier clock) {
        return new TokenBucketRateLimiter(l.getCapacity(), Duration.ofSeconds(l.getPeriodSeconds()), maxKeys, clock);
    }

    /** Every attempt, before anything else. @throws RateLimitExceededException 429 + Retry-After */
    public void checkIp(String ipKey) {
        check(ip, ipKey == null ? "unknown" : ipKey);
    }

    /** The tokens one login attempt holds; {@link #succeeded()} gives them back (only failures are counted). */
    public static final class LoginAttempt {
        private final List<TokenBucketRateLimiter> limiters = new ArrayList<>(2);
        private final List<String> keys = new ArrayList<>(2);

        private void add(TokenBucketRateLimiter limiter, String key) {
            limiters.add(limiter);
            keys.add(key);
        }

        /** Idempotent: the second call gives nothing back. */
        public void succeeded() {
            for (int i = 0; i < limiters.size(); i++) {
                limiters.get(i).refund(keys.get(i));
            }
            limiters.clear();
            keys.clear();
        }
    }

    /**
     * Charges the per-account budgets of one attempt (AFTER {@link #checkIp}, BEFORE the password compare).
     *
     * @param tenantSlug the resolved tenant (accounts of two stores never share a budget)
     * @param deviceId   the id of a VERIFIED device cookie of exactly this tenant + email + current password, or null
     * @throws RateLimitExceededException 429 when a relevant budget is empty (nothing stays charged then)
     */
    public LoginAttempt begin(String tenantSlug, String email, String ipKey, String deviceId) {
        LoginAttempt attempt = new LoginAttempt();
        String acct = accountKey(tenantSlug, email);
        if (deviceId != null) {
            String key = acct + "|device:" + deviceId;
            check(device, key);
            long retry = deviceCeiling.tryAcquire(acct);
            if (retry > 0) {
                device.refund(key);
                throw new RateLimitExceededException(MESSAGE, retry);
            }
            attempt.add(device, key);
            attempt.add(deviceCeiling, acct);
            return attempt;
        }
        String ipAcct = (ipKey == null ? "unknown" : ipKey) + "|" + acct;
        check(account, ipAcct);
        long retry = accountCeiling.tryAcquire(acct);
        if (retry > 0) {
            account.refund(ipAcct); // refused before any compare: costs the address nothing for this account
            warnCeiling();
            throw new RateLimitExceededException(MESSAGE, retry);
        }
        attempt.add(account, ipAcct);
        attempt.add(accountCeiling, acct);
        return attempt;
    }

    /** {@code slug|email}, the email normalised (strip, lower case) and digested when implausibly long. */
    static String accountKey(String tenantSlug, String email) {
        String e = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
        if (e.length() > MAX_RAW_EMAIL_KEY) {
            try {
                e = "sha256:" + HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(e.getBytes(StandardCharsets.UTF_8)));
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException(ex);
            }
        }
        return (tenantSlug == null ? "-" : tenantSlug) + "|" + e;
    }

    /** At most one line a minute, never the email, store or address. */
    private void warnCeiling() {
        long now = System.nanoTime();
        long last = lastCeilingWarnNanos.get();
        if (now - last >= 60_000_000_000L && lastCeilingWarnNanos.compareAndSet(last, now)) {
            log.warn("Store login: the failed-attempt ceiling of an account is exhausted; sign-in from browsers without a "
                    + "device cookie for it is refused until it refills (browsers that signed in before are not affected)");
        }
    }

    private static void check(TokenBucketRateLimiter limiter, String key) {
        long retry = limiter.tryAcquire(key);
        if (retry > 0) {
            throw new RateLimitExceededException(MESSAGE, retry);
        }
    }

    /** Test support only: forgets every bucket. */
    public void reset() {
        ip.reset();
        account.reset();
        accountCeiling.reset();
        device.reset();
        deviceCeiling.reset();
    }
}
