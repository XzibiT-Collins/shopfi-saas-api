package com.app.security;

import com.app.exception.RateLimitExceededException;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** LOGIN-RL-01: the tenant login budgets, one by one, on a controllable clock. */
class StoreLoginRateLimiterTest {

    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    private final StoreLoginRateLimiter limiter = new StoreLoginRateLimiter(new StoreLoginProperties(), now::get);

    private void fail(String slug, String email, String ip, String device) {
        limiter.begin(slug, email, ip, device); // charged, never refunded = a failed attempt
    }

    private static void assert429(Runnable r) {
        assertThatThrownBy(r::run).isInstanceOf(RateLimitExceededException.class)
                .hasMessage("Too many attempts. Please try again later.")
                .satisfies(e -> assertThat(((RateLimitExceededException) e).getRetryAfterSeconds()).isPositive());
    }

    @Test
    void defaults() {
        StoreLoginProperties p = new StoreLoginProperties();
        assertThat(p.getIp().getCapacity()).isEqualTo(30);
        assertThat(p.getIp().getPeriodSeconds()).isEqualTo(300);
        assertThat(p.getAccount().getCapacity()).isEqualTo(5);
        assertThat(p.getAccountCeiling().getCapacity()).isEqualTo(10);
        assertThat(p.getDevice().getCapacity()).isEqualTo(5);
        assertThat(p.getDeviceCeiling().getCapacity()).isEqualTo(10);
        assertThat(p.getAccount().getPeriodSeconds()).isEqualTo(900);
    }

    @Test
    void perIp_countsEveryAttempt_anyEmail() {
        for (int i = 0; i < 30; i++) {
            limiter.checkIp("1.1.1.1");
        }
        assert429(() -> limiter.checkIp("1.1.1.1"));
        limiter.checkIp("2.2.2.2");
    }

    @Test
    void perAccountAndIp_fiveFailures_thenRefused_otherAddressUnaffected() {
        for (int i = 0; i < 5; i++) {
            fail("acme", "a@x.io", "1.1.1.1", null);
        }
        assert429(() -> limiter.begin("acme", "a@x.io", "1.1.1.1", null));
        limiter.begin("acme", "a@x.io", "2.2.2.2", null); // same account, another address
    }

    @Test
    void ceiling_tenFailuresOverAllAddresses_thenEveryNewBrowserRefused() {
        for (int i = 0; i < 10; i++) {
            fail("acme", "a@x.io", "10.0.0." + i, null);
        }
        assert429(() -> limiter.begin("acme", "a@x.io", "9.9.9.9", null));
        // a refused attempt costs the new address nothing for this account
        now.addAndGet(91_000_000_000L); // one ceiling token back (10 per 900 s)
        limiter.begin("acme", "a@x.io", "9.9.9.9", null);
    }

    @Test
    void success_isRefunded_soOnlyFailuresCount() {
        for (int i = 0; i < 50; i++) {
            limiter.begin("acme", "a@x.io", "1.1.1.1", null).succeeded();
        }
        for (int i = 0; i < 5; i++) {
            fail("acme", "a@x.io", "1.1.1.1", null);
        }
        assert429(() -> limiter.begin("acme", "a@x.io", "1.1.1.1", null));
    }

    @Test
    void emailIsNormalised_andTenantsAreSeparateAccounts() {
        for (int i = 0; i < 10; i++) {
            fail("acme", i % 2 == 0 ? " A@X.io " : "a@x.IO", "10.0.0." + i, null);
        }
        assert429(() -> limiter.begin("acme", "a@x.io", "9.9.9.9", null));
        limiter.begin("bravo", "a@x.io", "9.9.9.9", null); // the same address in another store is another account
    }

    @Test
    void deviceHolder_isNotRefusedByAnExhaustedCeiling() {
        for (int i = 0; i < 10; i++) {
            fail("acme", "a@x.io", "10.0.0." + i, null);
        }
        assert429(() -> limiter.begin("acme", "a@x.io", "9.9.9.9", null));
        limiter.begin("acme", "a@x.io", "9.9.9.9", "11111111-1111-1111-1111-111111111111").succeeded();
    }

    @Test
    void device_ownBucket_andACeilingOverAllDevices() {
        String d1 = "11111111-1111-1111-1111-111111111111";
        for (int i = 0; i < 5; i++) {
            fail("acme", "a@x.io", "1.1.1.1", d1);
        }
        assert429(() -> limiter.begin("acme", "a@x.io", "1.1.1.1", d1));
        // many valid cookies cannot multiply the bound: 10 per account over all devices
        for (int i = 0; i < 5; i++) {
            fail("acme", "a@x.io", "1.1.1.1", "22222222-2222-2222-2222-22222222222" + i);
        }
        assert429(() -> limiter.begin("acme", "a@x.io", "1.1.1.1", "33333333-3333-3333-3333-333333333333"));
        // the browsers without a cookie keep their own (untouched) budgets
        limiter.begin("acme", "a@x.io", "1.1.1.1", null);
    }

    @Test
    void longEmailsAreKeyedByDigest() {
        String key = StoreLoginRateLimiter.accountKey("acme", "x".repeat(10_000) + "@x.io");
        assertThat(key).startsWith("acme|sha256:").hasSizeLessThan(100);
        assertThat(StoreLoginRateLimiter.accountKey("acme", " A@X.io ")).isEqualTo("acme|a@x.io");
    }
}
