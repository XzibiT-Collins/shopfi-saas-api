package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.plan.AbstractPlansIntegrationTest;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Harness of the BILL-02 tests: the real signup (OTP captured at the e-mail event) against the fake Paystack with billing ON,
 * so the card step, the hosted checkout, the callback, provisioning and the first subscription all run for real.
 */
@Import(AbstractPlansIntegrationTest.EventCapture.class)
@TestPropertySource(properties = {
        "onboarding.signup-ip.capacity=1000", "onboarding.signup-email.capacity=1000", "onboarding.verify-ip.capacity=1000",
        "onboarding.verify-email.capacity=1000", "onboarding.status-ip.capacity=100000", "onboarding.resend-ip.capacity=1000",
        "onboarding.resend-email.capacity=1000", "onboarding.resend-cooldown-seconds=0", "onboarding.card-init-ip.capacity=1000",
        "onboarding.card-init-token.capacity=1000", "onboarding.card-verify-ip.capacity=1000",
        "billing.paystack.read-timeout-ms=700"
})
public abstract class AbstractCardIntegrationTest extends AbstractLedgerIntegrationTest {

    protected static final String PASSWORD = "Onb0ard!ng-pass";
    protected static final String TOKEN_HEADER = "X-Card-Setup-Token";
    protected static final String ONB = "/api/v1/platform/onboarding";
    private static final AtomicInteger N = new AtomicInteger();
    private static final String RUN = Long.toString(System.nanoTime() % 100000, 36);

    @Autowired protected com.example.perfume_budget.platform.billing.card.CardSetupRepository setups;
    @Autowired protected com.example.perfume_budget.platform.billing.card.AuthorizationStore authorizations;
    @Autowired protected com.example.perfume_budget.platform.billing.card.CardStepLimits limits;
    @Autowired protected com.example.perfume_budget.platform.billing.card.CardHasher hasher;

    /** A fresh signup identity: slug and e-mail unique to this run (tenant rows outlive a test). */
    protected record Signup(String slug, String email) {
    }

    protected Signup newSignup() {
        int n = N.incrementAndGet();
        return new Signup("billc" + RUN + n, "owner" + n + "." + RUN + "@card.test");
    }

    protected static org.springframework.test.web.servlet.request.RequestPostProcessor ip(String addr) {
        return r -> {
            r.setRemoteAddr(addr);
            return r;
        };
    }

    /** Stores TEST keys the fake accepts, verifies them and switches billing ON (the card step now applies). */
    protected void enableBilling() throws Exception {
        fake.acceptSecret(TEST_SK);
        assertThat(putCredentials("test", TEST_PK, TEST_SK).getStatus()).isEqualTo(200);
        assertThat(verifyCredentials("test").getStatus()).isEqualTo(200);
        var on = settingsBody();
        on.put("billingEnabled", true);
        assertThat(putSettings(on).getStatus()).isEqualTo(200);
    }

    protected void setting(String name, Object value) throws Exception {
        var o = settingsBody();
        if (value instanceof Boolean b) {
            o.put(name, b);
        } else if (value instanceof Integer i) {
            o.put(name, i);
        } else if (value instanceof Long l) {
            o.put(name, l);
        } else {
            o.set(name, JSON.valueToTree(value));
        }
        MockHttpServletResponse r = putSettings(o);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
    }

    /** POST /signup, returns the captured OTP. */
    protected String signup(Signup s) throws Exception {
        MockHttpServletResponse r = call(post(ONB + "/signup").with(ip("10.9." + N.incrementAndGet() % 250 + ".1")).contentType("application/json")
                .content("{\"slug\":\"" + s.slug() + "\",\"displayName\":\"Shop " + s.slug() + "\",\"ownerEmail\":\"" + s.email()
                        + "\",\"ownerFullName\":\"Owner\",\"password\":\"" + PASSWORD + "\"}"));
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(201);
        return knownOtp(s.slug());
    }

    /**
     * Gives the signup a code the test knows (the stored OTP is a salted hash): "123456" with a 10 minute validity, exactly the
     * salted SHA-256 the onboarding service stores. Called after every signup and resend.
     */
    protected String knownOtp(String slug) {
        String salt = "testsalt" + N.incrementAndGet();
        String hash;
        try {
            hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest((salt + ":123456").getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        exec("UPDATE master.tenant_signups SET otp_salt = ?, otp_hash = ?, otp_expires_at = now() + interval '10 minutes', failed_attempts = 0, "
                + "locked_until = NULL WHERE tenant_id = (SELECT id FROM master.tenants WHERE slug = ?)", salt, hash, slug);
        return "123456";
    }

    protected MockHttpServletResponse verifyOtp(Signup s, String otp) throws Exception {
        return call(post(ONB + "/verify").with(ip("10.8." + N.incrementAndGet() % 250 + ".1")).contentType("application/json")
                .content("{\"slug\":\"" + s.slug() + "\",\"email\":\"" + s.email() + "\",\"otp\":\"" + otp + "\"}"));
    }

    /** Signup + verify; returns the verify data (carries the card token while the card step applies). */
    protected JsonNode signupAndVerify(Signup s) throws Exception {
        MockHttpServletResponse r = verifyOtp(s, signup(s));
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        return body(r).get("data");
    }

    protected MockHttpServletResponse initialize(String slug, String token) throws Exception {
        MockHttpServletRequestBuilder b = post(ONB + "/card/initialize").with(ip("10.7." + N.incrementAndGet() % 250 + ".1"))
                .contentType("application/json").content("{\"slug\":\"" + slug + "\"}");
        if (token != null) {
            b = b.header(TOKEN_HEADER, token);
        }
        return call(b);
    }

    protected MockHttpServletResponse callback(String reference, String token) throws Exception {
        MockHttpServletRequestBuilder b = get(ONB + "/card/callback-verify").param("reference", reference)
                .with(ip("10.6." + N.incrementAndGet() % 250 + ".1"));
        if (token != null) {
            b = b.header(TOKEN_HEADER, token);
        }
        return call(b);
    }

    protected String status(String slug) throws Exception {
        return call(get(ONB + "/status").param("slug", slug)).getContentAsString();
    }

    /** Initializes the checkout and completes it as {@code card} would; returns the reference. */
    protected String checkout(Signup s, String token, FakeCard card) throws Exception {
        MockHttpServletResponse r = initialize(s.slug(), token);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        String reference = body(r).at("/data/reference").asText();
        if (card != null) {
            fake.completeCheckout(reference, card);
        }
        return reference;
    }

    protected void awaitActive(String slug) throws Exception {
        long end = System.currentTimeMillis() + 90_000;
        while (System.currentTimeMillis() < end) {
            if (body(call(get(ONB + "/status").param("slug", slug))).at("/data/status").asText().equals("ACTIVE")) {
                return;
            }
            Thread.sleep(300);
        }
        throw new AssertionError("tenant " + slug + " did not become ACTIVE: " + status(slug));
    }

    protected long tenantIdOf(String slug) {
        return scalar("SELECT id FROM master.tenants WHERE slug = ?", slug);
    }

    @Autowired protected org.springframework.transaction.PlatformTransactionManager cardTxm;
    @Autowired protected com.example.perfume_budget.platform.billing.BillingRound round;

    /** Stores a card for the tenant as its default authorization (a code the fake knows); returns the authorization id. */
    protected long storeCard(long tenant, FakeCard card) {
        String email = string("SELECT owner_email FROM master.tenants WHERE id = ?", tenant);
        String code = fake.mintAuthorization(card, email);
        var auth = new com.example.perfume_budget.platform.billing.paystack.PaystackModels.Authorization(code, "SIG_" + card.name(), card.brand,
                card.last4, "12", "2030", "TEST BANK", "card", card.reusable);
        return new org.springframework.transaction.support.TransactionTemplate(cardTxm).execute(st ->
                authorizations.storeDefault(tenant, BillingEnvironment.TEST, "sub-card-t-" + String.format("%24s", Long.toString(System.nanoTime(), 36)).replace(' ', 'x'), auth));
    }

    protected String sub(long tenant, String column) {
        return string("SELECT " + column + "::text FROM master.tenant_subscriptions WHERE tenant_id = ?", tenant);
    }
}
