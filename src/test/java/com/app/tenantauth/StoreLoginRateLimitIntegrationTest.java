package com.app.tenantauth;

import com.app.enums.AuthProvider;
import com.app.enums.UserRole;
import com.app.model.User;
import com.app.repository.UserRepository;
import com.app.security.StoreDeviceTokens;
import com.app.support.TestTenant;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * LOGIN-RL-01: the store password login {@code POST /api/v1/auth/login} on the real filter chain and Postgres, with the
 * production default budgets (the test profile raises them for every other test class): per IP, failures per store
 * account + IP, the per-account ceiling, the device cookie and its own budgets, refunds, password change, and tenant
 * isolation.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(properties = {
        "tenant.base-domain=rl.login.test",
        "spring.datasource.hikari.maximum-pool-size=4",
        "application.auth.login.ip.capacity=30",
        "application.auth.login.ip.period-seconds=300",
        "application.auth.login.account.capacity=5",
        "application.auth.login.account.period-seconds=900",
        "application.auth.login.account-ceiling.capacity=10",
        "application.auth.login.account-ceiling.period-seconds=900",
        "application.auth.login.device.capacity=5",
        "application.auth.login.device.period-seconds=900",
        "application.auth.login.device-ceiling.capacity=10",
        "application.auth.login.device-ceiling.period-seconds=900",
        "application.auth.rate-limit.change-password-ip.capacity=1000"
})
class StoreLoginRateLimitIntegrationTest extends AbstractTenantWebTest {

    static final String ACME = "https://acme.rl.login.test";
    static final String BRAVO = "https://bravo.rl.login.test";
    static final String PW = "R4te-Limit!pw";
    static final String WRONG = "Wr0ng-guess!pw";
    static final String THROTTLED = "Too many attempts. Please try again later.";
    static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired UserRepository users;
    @Autowired PasswordEncoder encoder;

    private static String nextIp() {
        int n = SEQ.incrementAndGet();
        return "10.77." + (n / 250) + "." + (n % 250 + 1);
    }

    private String email(String p) {
        return p + SEQ.incrementAndGet() + "@rl.test";
    }

    private void newUser(TestTenant t, String email, UserRole role) {
        tenants.runAs(t, () -> users.save(User.builder().fullName("Rate Limit").email(email)
                .password(encoder.encode(PW)).roles(role).isActive(true).emailVerified(true)
                .authProvider(AuthProvider.LOCAL).build()));
    }

    private MockHttpServletResponse call(HttpMethod m, String path, String origin, String ip, Object body, Cookie... cookies)
            throws Exception {
        MockHttpServletRequestBuilder b = MockMvcRequestBuilders.request(m, path).header("Origin", origin)
                .with(r -> {
                    r.setRemoteAddr(ip);
                    return r;
                });
        if (body != null) {
            b.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        if (cookies.length > 0) {
            b.cookie(cookies);
        }
        return mvc.perform(b).andReturn().getResponse();
    }

    private MockHttpServletResponse login(String origin, String email, String pw, String ip, Cookie... cookies) throws Exception {
        return call(HttpMethod.POST, "/api/v1/auth/login", origin, ip, Map.of("email", email, "password", pw), cookies);
    }

    private static Cookie device(MockHttpServletResponse r, String slug) {
        Cookie c = r.getCookie(StoreDeviceTokens.cookieName(slug));
        assertThat(c).as("device cookie of " + slug).isNotNull();
        return new Cookie(c.getName(), c.getValue());
    }

    private void assertThrottled(MockHttpServletResponse r) throws Exception {
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(429);
        assertThat(Long.parseLong(r.getHeader("Retry-After"))).isPositive();
        assertThat(json.readTree(r.getContentAsString()).at("/description").asText()).isEqualTo(THROTTLED);
        assertThat(r.getCookie("accessToken")).isNull();
    }

    /** Ten failures from ten addresses: the per-account ceiling for browsers without a device cookie is empty. */
    private void exhaustCeiling(String origin, String email) throws Exception {
        for (int i = 0; i < 10; i++) {
            assertThat(login(origin, email, WRONG, nextIp()).getStatus()).isEqualTo(401);
        }
    }

    @Test
    void success_setsAPerStoreDeviceCookie_onTheAuthPathOnly() throws Exception {
        String e = email("ok");
        newUser(acme, e, UserRole.ADMIN);
        MockHttpServletResponse r = login(ACME, e, PW, nextIp());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        Cookie c = r.getCookie(StoreDeviceTokens.cookieName("acme"));
        assertThat(c).isNotNull();
        assertThat(c.getPath()).isEqualTo("/api/v1/auth");
        assertThat(c.isHttpOnly()).isTrue();
        assertThat(c.getSecure()).isTrue();
        assertThat(jwtUtil.extractTenant(r.getCookie("accessToken").getValue())).isEqualTo("acme");
        // not a session: it authenticates nothing
        assertThat(call(HttpMethod.GET, "/api/v1/auth/me", ACME, nextIp(), null,
                new Cookie("accessToken", c.getValue())).getStatus()).isEqualTo(401);
        // logout does not clear it
        MockHttpServletResponse out = call(HttpMethod.POST, "/api/v1/auth/logout", ACME, nextIp(), null);
        assertThat(out.getHeaders("Set-Cookie")).noneMatch(h -> h.startsWith(StoreDeviceTokens.COOKIE_PREFIX));
    }

    @Test
    void perIp_everyAttemptCounts_thenThrottledAlikeForKnownAndUnknownEmails() throws Exception {
        String ip = nextIp();
        String known = email("known");
        newUser(acme, known, UserRole.CUSTOMER);
        // 30 per 300 s refills one token every 10 s: on a slow machine the loop itself may earn one or two more
        long start = System.nanoTime();
        int allowed = 0;
        for (int i = 0; ; i++) {
            boolean ok = i % 5 == 0;
            MockHttpServletResponse r = login(ACME, ok ? known : email("ghost"), ok ? PW : WRONG, ip);
            if (r.getStatus() == 429) {
                break;
            }
            assertThat(r.getStatus()).isEqualTo(ok ? 200 : 401);
            allowed++;
        }
        long refilled = (System.nanoTime() - start) / 10_000_000_000L + 1;
        assertThat(allowed).isBetween(30, 30 + (int) refilled);
        assertThrottled(login(ACME, known, PW, ip));
        assertThrottled(login(ACME, email("ghost"), PW, ip));
        assertThat(login(ACME, known, PW, nextIp()).getStatus()).isEqualTo(200);
    }

    @Test
    void perAccountAndIp_fiveFailures_thenEvenTheRightPasswordWaits_otherAddressesUnaffected() throws Exception {
        String e = email("acct");
        newUser(acme, e, UserRole.FRONT_DESK);
        String ip = nextIp();
        for (int i = 0; i < 5; i++) {
            assertThat(login(ACME, e, WRONG, ip).getStatus()).isEqualTo(401);
        }
        assertThrottled(login(ACME, e, PW, ip));
        assertThat(login(ACME, e, PW, nextIp()).getStatus()).isEqualTo(200);
        // another account from the throttled address is not affected
        String other = email("other");
        newUser(acme, other, UserRole.CUSTOMER);
        assertThat(login(ACME, other, PW, ip).getStatus()).isEqualTo(200);
    }

    @Test
    void ceiling_tenFailuresOverAllAddresses_blockNewBrowsers_andUnknownEmailsLookTheSame() throws Exception {
        String e = email("ceil");
        newUser(acme, e, UserRole.ADMIN);
        exhaustCeiling(ACME, e);
        MockHttpServletResponse known = login(ACME, e, PW, nextIp());
        assertThrottled(known);

        String ghost = email("ghost");
        exhaustCeiling(ACME, ghost);
        MockHttpServletResponse unknown = login(ACME, ghost, PW, nextIp());
        assertThrottled(unknown);
        assertThat(unknown.getContentAsString()).isEqualTo(known.getContentAsString());
    }

    @Test
    void attackerLockedOutNewBrowsers_butTheRememberedBrowserWithTheRightPasswordStillSignsIn() throws Exception {
        String e = email("victim");
        newUser(acme, e, UserRole.ADMIN);
        Cookie remembered = device(login(ACME, e, PW, nextIp()), "acme");

        exhaustCeiling(ACME, e);
        for (int i = 0; i < 5; i++) { // the attacker keeps going: refused, never reaching the password check
            assertThrottled(login(ACME, e, WRONG, nextIp()));
        }
        assertThrottled(login(ACME, e, PW, nextIp())); // a browser that never signed in waits (documented trade-off)

        // the owner's remembered browser, from yet another address: a typo, then the right password
        assertThat(login(ACME, e, WRONG, nextIp(), remembered).getStatus()).isEqualTo(401);
        MockHttpServletResponse ok = login(ACME, e, PW, nextIp(), remembered);
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
        // a cookie forged or taken from another account does not count
        assertThrottled(login(ACME, e, PW, nextIp(), new Cookie(remembered.getName(), remembered.getValue() + "x")));
    }

    @Test
    void passwordChange_voidsEveryOlderDeviceCookie_andThisBrowserGetsANewOne() throws Exception {
        String e = email("chg");
        newUser(acme, e, UserRole.CUSTOMER);
        MockHttpServletResponse first = login(ACME, e, PW, nextIp());
        Cookie old = device(first, "acme");
        Cookie[] session = {first.getCookie("accessToken"), first.getCookie("refreshToken")};
        String next = "N3w-Passw0rd!x";
        MockHttpServletResponse changed = call(HttpMethod.POST, "/api/v1/auth/change-password", ACME, nextIp(),
                Map.of("currentPassword", PW, "newPassword", next, "confirmPassword", next), session);
        assertThat(changed.getStatus()).as(changed.getContentAsString()).isEqualTo(200);
        Cookie fresh = device(changed, "acme");

        exhaustCeiling(ACME, e);
        assertThrottled(login(ACME, e, next, nextIp(), old)); // the old cookie counts as none now
        MockHttpServletResponse ok = login(ACME, e, next, nextIp(), fresh);
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
    }

    @Test
    void manyValidDeviceCookies_areStillBoundedByTheDeviceCeiling() throws Exception {
        String e = email("many");
        newUser(acme, e, UserRole.ADMIN);
        List<Cookie> cookies = new ArrayList<>();
        for (int i = 0; i < 4; i++) { // four browsers that signed in: four device ids
            cookies.add(device(login(ACME, e, PW, nextIp()), "acme"));
        }
        assertThat(cookies.stream().map(Cookie::getValue).distinct()).hasSize(4);
        int failures = 0;
        for (Cookie c : cookies) {
            for (int i = 0; i < 5 && failures < 10; i++, failures++) {
                assertThat(login(ACME, e, WRONG, nextIp(), c).getStatus()).isEqualTo(401);
            }
        }
        for (Cookie c : cookies) {
            assertThrottled(login(ACME, e, PW, nextIp(), c));
        }
        // the budget for browsers without a cookie is separate (and untouched)
        assertThat(login(ACME, e, PW, nextIp()).getStatus()).isEqualTo(200);
    }

    @Test
    void storesAreIsolated_theSameEmailInAnotherStoreIsAnotherAccount() throws Exception {
        String e = email("both");
        newUser(acme, e, UserRole.CUSTOMER);
        newUser(bravo, e, UserRole.CUSTOMER);
        Cookie acmeDevice = device(login(ACME, e, PW, nextIp()), "acme");
        exhaustCeiling(ACME, e);
        assertThrottled(login(ACME, e, PW, nextIp()));

        MockHttpServletResponse b = login(BRAVO, e, PW, nextIp(), acmeDevice);
        assertThat(b.getStatus()).as(b.getContentAsString()).isEqualTo(200);
        assertThat(jwtUtil.extractTenant(b.getCookie("accessToken").getValue())).isEqualTo("bravo");
        assertThat(StoreDeviceTokens.cookieName("bravo")).isNotEqualTo(acmeDevice.getName());
        // an acme device token presented under bravo's cookie name counts as none there
        exhaustCeiling(BRAVO, e);
        assertThrottled(login(BRAVO, e, PW, nextIp(), new Cookie(StoreDeviceTokens.cookieName("bravo"), acmeDevice.getValue())));
        // and acme's remembered browser is unaffected by bravo
        assertThat(login(ACME, e, PW, nextIp(), acmeDevice).getStatus()).isEqualTo(200);
    }

    @Test
    void aCorrectLoginIsRefunded_onlyFailuresCount() throws Exception {
        String e = email("refund");
        newUser(acme, e, UserRole.FRONT_DESK);
        String ip = nextIp();
        for (int i = 0; i < 4; i++) {
            assertThat(login(ACME, e, WRONG, ip).getStatus()).isEqualTo(401);
            assertThat(login(ACME, e, PW, ip).getStatus()).isEqualTo(200);
            assertThat(login(ACME, e, PW, ip).getStatus()).isEqualTo(200);
        }
        assertThat(login(ACME, e, PW, ip).getStatus()).isEqualTo(200); // 4 failures + 9 successes: still open
        assertThat(login(ACME, e, WRONG, ip).getStatus()).isEqualTo(401); // the 5th failure
        assertThrottled(login(ACME, e, PW, ip));
    }

    @Test
    void inactiveAccountAndWrongPasswordAndUnknownEmail_answerTheSame() throws Exception {
        String off = email("off");
        tenants.runAs(acme, () -> users.save(User.builder().fullName("Off").email(off).password(encoder.encode(PW))
                .roles(UserRole.FRONT_DESK).isActive(false).emailVerified(true).authProvider(AuthProvider.LOCAL).build()));
        String e = email("live");
        newUser(acme, e, UserRole.CUSTOMER);
        MockHttpServletResponse inactive = login(ACME, off, PW, nextIp());
        MockHttpServletResponse wrong = login(ACME, e, WRONG, nextIp());
        MockHttpServletResponse unknown = login(ACME, email("ghost"), PW, nextIp());
        for (MockHttpServletResponse r : List.of(inactive, wrong, unknown)) {
            assertThat(r.getStatus()).isEqualTo(401);
            assertThat(r.getContentAsString()).isEqualTo(wrong.getContentAsString());
            assertThat(r.getHeaders("Set-Cookie")).isEmpty();
        }
    }
}
