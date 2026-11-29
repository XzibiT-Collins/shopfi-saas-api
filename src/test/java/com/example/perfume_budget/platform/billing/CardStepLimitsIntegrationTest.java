package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * BILL-02 / billing.md 5.8 and Security's BILL-00 low: the per-e-mail daily cap, the decline-velocity alert and the platform
 * stop. The stop counts ONLY Paystack declines and not-reusable outcomes (initializations and abandoned checkouts never do), so
 * throwaway e-mails cannot trip it; it latches until an audited SUPER_ADMIN resume.
 */
class CardStepLimitsIntegrationTest extends AbstractCardIntegrationTest {

    static final String CARD_SETUP = "/api/v1/platform/billing/card-setup";
    @Autowired MeterRegistry meters;

    @BeforeEach
    void setUp() throws Exception {
        enableBilling();
    }

    private String tokenFor(Signup s) throws Exception {
        return signupAndVerify(s).get("cardSetupToken").asText();
    }

    @Test
    void perEmailDailyCap_countsInitializationsAcrossTokensAndResends_429WithRetryAfter_resetsNextUtcDay() throws Exception {
        setting("cardAttemptsPerEmailPerDay", 2);
        Signup s = newSignup();
        String t1 = tokenFor(s);
        assertThat(initialize(s.slug(), t1).getStatus()).isEqualTo(200);
        assertThat(initialize(s.slug(), t1).getStatus()).isEqualTo(200);
        MockHttpServletResponse third = initialize(s.slug(), t1);
        assertThat(third.getStatus()).isEqualTo(429);
        assertThat(Long.parseLong(third.getHeader("Retry-After"))).isBetween(1L, 86400L);
        // a resend gives a fresh token: the cap is per e-mail, not per token
        call(post(ONB + "/resend").with(ip("10.4.1.1")).contentType("application/json").content("{\"slug\":\"" + s.slug() + "\",\"email\":\"" + s.email() + "\"}"));
        String t2 = body(verifyOtp(s, OtpCapture.OTPS.get(s.email()))).at("/data/cardSetupToken").asText();
        assertThat(initialize(s.slug(), t2).getStatus()).isEqualTo(429);
        // another e-mail is unaffected
        Signup other = newSignup();
        assertThat(initialize(other.slug(), tokenFor(other)).getStatus()).isEqualTo(200);
        billingClock.advanceSeconds(86400 + 1); // the next UTC day (the token expiry also passed: a new verify)
        call(post(ONB + "/resend").with(ip("10.4.1.2")).contentType("application/json").content("{\"slug\":\"" + s.slug() + "\",\"email\":\"" + s.email() + "\"}"));
        String t3 = body(verifyOtp(s, OtpCapture.OTPS.get(s.email()))).at("/data/cardSetupToken").asText();
        assertThat(initialize(s.slug(), t3).getStatus()).isEqualTo(200);
    }

    @Test
    void throwawayEmails_initializingAndAbandoning_neverTripThePlatformStop() throws Exception {
        setting("cardDeclineAlertThresholdPerHour", 1);
        setting("cardSetupStopThresholdPerHour", 2);
        for (int i = 0; i < 8; i++) { // far above the stop threshold in attempts, zero declines
            Signup s = newSignup();
            String t = tokenFor(s);
            String ref = checkout(s, t, null);
            assertThat(callback(ref, t).getStatus()).isEqualTo(400); // ABANDONED
        }
        assertThat(limits.paused()).isFalse();
        assertThat(scalar("SELECT count(*) FROM master.billing_card_step_events WHERE kind = 'ATTEMPT'")).isEqualTo(8);
        assertThat(scalar("SELECT count(*) FROM master.billing_card_step_events WHERE kind = 'DECLINE'")).isZero();
        Signup ok = newSignup();
        assertThat(initialize(ok.slug(), tokenFor(ok)).getStatus()).isEqualTo(200);
    }

    @Test
    void declinesAndNotReusable_raiseTheAlert_thenTheStopLatches_503_noNewTokens_andAnAuditedResumeLiftsIt() throws Exception {
        setting("cardDeclineAlertThresholdPerHour", 1);
        setting("cardSetupStopThresholdPerHour", 3);
        double alertsBefore = meters.counter("shopfi.billing.card.decline.alert").count();
        FakeCard[] cards = {FakeCard.DECLINED, FakeCard.NON_REUSABLE, FakeCard.DECLINED, FakeCard.DECLINED};
        for (int i = 0; i < cards.length; i++) {
            Signup s = newSignup();
            String t = tokenFor(s);
            assertThat(callback(checkout(s, t, cards[i]), t).getStatus()).isEqualTo(400);
        }
        assertThat(meters.counter("shopfi.billing.card.decline.alert").count()).isGreaterThan(alertsBefore);
        assertThat(limits.paused()).as("4 declines > stop threshold 3").isTrue();
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'CARD_SETUP_PAUSED'")).isEqualTo(1);
        // no new token is issued (before the OTP is burned) and no new checkout
        Signup late = newSignup();
        MockHttpServletResponse v = verifyOtp(late, signup(late));
        assertThat(v.getStatus()).isEqualTo(503);
        assertThat(body(v).at("/data/code").asText()).isEqualTo("CARD_SETUP_PAUSED");
        assertThat(string("SELECT verified_at::text FROM master.tenant_signups ts JOIN master.tenants t ON t.id = ts.tenant_id WHERE t.slug = ?", late.slug()))
                .as("the OTP was not consumed").isNull();
        // the console shows it; resume needs a reason and is audited
        assertThat(body(asAdmin(get(CARD_SETUP), null)).at("/data/paused").asBoolean()).isTrue();
        assertThat(asAdmin(post(CARD_SETUP + "/resume").contentType("application/json"), "{}").getStatus()).isEqualTo(400);
        assertThat(limits.paused()).isTrue();
        MockHttpServletResponse resumed = asAdmin(post(CARD_SETUP + "/resume").contentType("application/json"), "{\"reason\":\"Reviewed the declines: a test campaign\"}");
        assertThat(resumed.getStatus()).isEqualTo(200);
        assertThat(body(resumed).at("/data/wasPaused").asBoolean()).isTrue();
        assertThat(limits.paused()).isFalse();
        assertThat(string("SELECT reason FROM master.billing_audit_log WHERE action = 'CARD_SETUP_RESUMED'")).contains("test campaign");
        assertThat(string("SELECT actor_email FROM master.billing_audit_log WHERE action = 'CARD_SETUP_RESUMED'")).isEqualTo(admin.getEmail());
        // the declines before the resume no longer count: one more decline does not re-trip it
        assertThat(verifyOtp(late, OtpCapture.OTPS.get(late.email())).getStatus()).isEqualTo(202);
        Signup s = newSignup();
        String t = tokenFor(s);
        callback(checkout(s, t, FakeCard.DECLINED), t);
        assertThat(limits.paused()).isFalse();
    }

    @Test
    void resumeAndStateEndpoints_areSuperAdminOnly() throws Exception {
        assertThat(call(get(CARD_SETUP)).getStatus()).isEqualTo(401);
        assertThat(call(post(CARD_SETUP + "/resume").contentType("application/json").content("{\"reason\":\"anonymous attempt\"}")).getStatus()).isEqualTo(401);
        assertThat(call(post(CARD_SETUP + "/resume").contentType("application/json").content("{\"reason\":\"as a shop admin\"}")
                .with(org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user("x").roles("ADMIN"))).getStatus()).isEqualTo(403);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'CARD_SETUP_RESUMED'")).isZero();
    }
}
