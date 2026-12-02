package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * BILL-02 AC1..AC4, AC10 / billing.md 5: the signup card step end to end on the fake Paystack (real OTP, real hosted-checkout
 * flow, real provisioning): success, declined, abandoned, non-reusable, non-card channel, wrong amount, wrong e-mail, replayed
 * and foreign tokens, expired tokens, the 15 minute replay, the 5 attempt limit, billing off / card not required, and the
 * subscription created in the transaction that activates the tenant.
 */
class CardStepIntegrationTest extends AbstractCardIntegrationTest {

    @BeforeEach
    void setUp() throws Exception {
        enableBilling();
    }

    private static String code(MockHttpServletResponse r) throws Exception {
        return body(r).at("/data/code").asText();
    }

    // ------------------------------------------------------------------------------------------ the happy path

    @Test
    void success_verifyGivesATokenAndPhase_cardIsStoredEncrypted_holdIsRefunded_provisioningRuns_subscriptionIsTrialingWithRealDates() throws Exception {
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s);
        assertThat(v.get("status").asText()).isEqualTo("PROVISIONING");
        assertThat(v.get("phase").asText()).isEqualTo("AWAITING_CARD");
        assertThat(v.get("cardRequired").asBoolean()).isTrue();
        String token = v.get("cardSetupToken").asText();
        assertThat(token).startsWith("cst_").hasSizeGreaterThanOrEqualTo(32);
        assertThat(v.at("/cardSetup/trialEligible").asBoolean()).isTrue();
        assertThat(v.at("/cardSetup/trialDays").asInt()).isEqualTo(scalar("SELECT trial_days FROM master.plans WHERE is_default_for_signup"));
        assertThat(v.at("/cardSetup/verificationAmountPesewas").asInt()).isEqualTo(100);
        assertThat(v.at("/cardSetup/currency").asText()).isEqualTo("GHS");
        assertThat(v.at("/cardSetup/firstPaymentRequired").asBoolean()).isFalse();
        // the token exists only as its SHA-256 and the status endpoint never returns it
        assertThat(string("SELECT token_hash FROM master.billing_card_setups")).isEqualTo(com.example.perfume_budget.platform.billing.card.CardHasher.sha256(token));
        assertThat(status(s.slug())).contains("AWAITING_CARD").doesNotContain(token).doesNotContain("cardSetupToken");
        assertThat(provisionedTenants(s.slug())).as("provisioning is NOT queued before the card").isZero();

        MockHttpServletResponse init = initialize(s.slug(), token);
        assertThat(init.getStatus()).isEqualTo(200);
        assertThat(init.getHeader("Cache-Control")).contains("no-store");
        String reference = body(init).at("/data/reference").asText();
        assertThat(reference).matches("sub-card-t-[a-z0-9]{24}");
        assertThat(body(init).at("/data/checkoutUrl").asText()).startsWith(fake.checkoutPrefix());
        var initReq = fake.requests("POST", "/transaction/initialize").get(0);
        assertThat(initReq.amount()).isEqualTo(100L);
        assertThat(initReq.reference()).isEqualTo(reference);
        fake.completeCheckout(reference, FakeCard.SUCCESS);

        MockHttpServletResponse ok = callback(reference, token);
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
        JsonNode d = body(ok).get("data");
        assertThat(d.get("phase").asText()).isEqualTo("PROVISIONING");
        assertThat(d.get("cardRequired").asBoolean()).isFalse();
        assertThat(d.at("/card/last4").asText()).isEqualTo("4081");
        assertThat(d.at("/card/brand").asText()).isEqualTo("visa");
        assertThat(d.get("trialGranted").asBoolean()).isTrue();
        assertThat(d.get("firstPaymentRequired").asBoolean()).as("PLAN-07a: a trial: nothing to pay first").isFalse();
        assertThat(ok.getContentAsString()).doesNotContain("AUTH_").doesNotContain("SIG_").doesNotContain("authorization");
        long tenant = tenantIdOf(s.slug());

        // the authorization: encrypted at rest, fingerprint only as a keyed hash, default + ACTIVE
        assertThat(string("SELECT authorization_code_encrypted FROM master.billing_authorizations WHERE tenant_id = ?", tenant)).startsWith("v1:")
                .doesNotContain("AUTH_");
        assertThat(string("SELECT signature_hmac FROM master.billing_authorizations WHERE tenant_id = ?", tenant)).matches("[0-9a-f]{64}");
        assertThat(string("SELECT status FROM master.billing_authorizations WHERE tenant_id = ?", tenant)).isEqualTo("ACTIVE");
        // the hold: a CARD_VERIFY payment SUCCESS, refunded at once with the deterministic key and an explicit amount, no invoice
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", reference)).isEqualTo("SUCCESS");
        assertThat(string("SELECT purpose FROM master.billing_payments WHERE reference = ?", reference)).isEqualTo("CARD_VERIFY");
        assertThat(string("SELECT status FROM master.billing_refunds WHERE tenant_id = ?", tenant)).as("pending until Paystack's refund.processed").isEqualTo("PENDING");
        assertThat(string("SELECT refund_key FROM master.billing_refunds WHERE tenant_id = ?", tenant)).matches("sub-rf-t-\\d+");
        var refundReq = fake.requests("POST", "/refund").get(0);
        assertThat(refundReq.amount()).as("ALWAYS an explicit amount").isEqualTo(100L);
        var listed = ((com.example.perfume_budget.platform.billing.paystack.PaystackResult.Ok<java.util.List<com.example.perfume_budget.platform.billing.paystack.PaystackModels.RefundResult>>)
                paystackClient.listRefunds(BillingEnvironment.TEST, null, null, 50, 1)).value();
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).merchantNote()).as("the refund key rides as merchant_note").isEqualTo(string("SELECT refund_key FROM master.billing_refunds WHERE tenant_id = ?", tenant));
        assertThat(scalar("SELECT count(*) FROM master.billing_documents WHERE tenant_id = ?", tenant)).isZero();
        // a later round only APPLIES the refund Paystack already has (never asks twice); processed completes it with one adjustment
        fake.setRefundStatus(listed.get(0).id(), "processed");
        billingClock.advanceSeconds(120);
        exec("UPDATE master.billing_refunds SET created_at = created_at - interval '5 minutes' WHERE tenant_id = ?", tenant);
        round.runOnce(billingClock.now());
        assertThat(fake.requests("POST", "/refund")).hasSize(1);
        assertThat(string("SELECT status FROM master.billing_refunds WHERE tenant_id = ?", tenant)).isEqualTo("COMPLETED");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments WHERE tenant_id = ? AND type = 'REFUND'", tenant)).isEqualTo(1);

        awaitActive(s.slug());
        // AC4: the subscription row exists, TRIALING / CURRENT / FULL / PAYSTACK, next_billing_at = trial_ends_at, locked price
        assertThat(sub(tenant, "lifecycle_status")).isEqualTo("TRIALING");
        assertThat(sub(tenant, "payment_status")).isEqualTo("CURRENT");
        assertThat(sub(tenant, "access_state")).isEqualTo("FULL");
        assertThat(sub(tenant, "billing_mode")).isEqualTo("PAYSTACK");
        assertThat(sub(tenant, "environment")).isEqualTo("TEST");
        assertThat(sub(tenant, "next_billing_at")).isEqualTo(sub(tenant, "trial_ends_at")).isNotNull();
        assertThat(sub(tenant, "locked_price_pesewas")).isEqualTo(string("SELECT monthly_price_pesewas::text FROM master.plans WHERE is_default_for_signup"));
        long days = scalar("SELECT round(extract(epoch FROM (trial_ends_at - created_at)) / 86400) FROM master.tenant_subscriptions WHERE tenant_id = ?", tenant);
        assertThat(days).isEqualTo(scalar("SELECT trial_days FROM master.plans WHERE is_default_for_signup"));
        assertThat(string("SELECT billing_managed::text FROM master.tenants WHERE id = ?", tenant)).isEqualTo("true");
        // the status endpoint now says READY and still never the token
        assertThat(status(s.slug())).contains("\"phase\":\"READY\"").contains("\"cardRequired\":false").doesNotContain(token);
        // one trial mark pair (e-mail and card) in this environment, keyed hashes only
        assertThat(scalar("SELECT count(*) FROM master.billing_trial_marks WHERE environment = 'TEST'")).isEqualTo(2);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'SUBSCRIPTION_CREATED' AND tenant_id = ?", tenant)).isEqualTo(1);
    }

    private long provisionedTenants(String slug) {
        return scalar("SELECT count(*) FROM master.tenants WHERE slug = ? AND status IN ('ACTIVE','PROVISIONING')", slug);
    }

    @Test
    void theCallbackIsIdempotentForFifteenMinutes_noSecondCardOrRefund_thenTheTokenIsDead() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        String reference = checkout(s, token, FakeCard.SUCCESS);
        assertThat(callback(reference, token).getStatus()).isEqualTo(200);
        long tenant = tenantIdOf(s.slug());
        MockHttpServletResponse again = callback(reference, token);
        assertThat(again.getStatus()).isEqualTo(200);
        assertThat(body(again).at("/data/trialGranted").asBoolean()).isTrue();
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations WHERE tenant_id = ?", tenant)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds WHERE tenant_id = ?", tenant)).isEqualTo(1);
        assertThat(fake.requests("POST", "/refund")).hasSize(1);
        awaitActive(s.slug());
        // a replay of the SUCCESS after the window: the token no longer authorizes anything
        billingClock.advanceSeconds(16 * 60);
        assertThat(callback(reference, token).getStatus()).isEqualTo(404);
        assertThat(initialize(s.slug(), token).getStatus()).isEqualTo(404);
    }

    // ------------------------------------------------------------------------------------------ refusals

    @Test
    void declined_isCardAuthFailed_withFixedMessage_retryAllowed_theTokenSurvives_andACounterMoves() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        String reference = checkout(s, token, FakeCard.DECLINED);
        MockHttpServletResponse r = callback(reference, token);
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(body(r).get("description").asText()).isEqualTo("We could not verify this card. Try another card.");
        assertThat(code(r)).isEqualTo("CARD_AUTH_FAILED");
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("DECLINED");
        assertThat(body(r).at("/data/retryAllowed").asBoolean()).isTrue();
        assertThat(r.getContentAsString()).doesNotContain("Declined").doesNotContain("gateway");
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations")).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_card_step_events WHERE kind = 'DECLINE'")).isEqualTo(1);
        // try another card with the same token: a fresh checkout reference abandons the old one
        String second = checkout(s, token, FakeCard.SUCCESS);
        assertThat(callback(reference, token).getStatus()).as("the abandoned reference can no longer be verified").isEqualTo(400);
        assertThat(callback(second, token).getStatus()).isEqualTo(200);
    }

    @Test
    void abandonedCheckout_isRefused_andIsNotCountedAsADecline() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        String reference = checkout(s, token, null); // the buyer never finished
        MockHttpServletResponse r = callback(reference, token);
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("ABANDONED");
        assertThat(scalar("SELECT count(*) FROM master.billing_card_step_events WHERE kind = 'DECLINE'")).isZero();
    }

    @Test
    void nonReusableAuthorization_isRefused_noCardKept_theHoldIsRefunded() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        String reference = checkout(s, token, FakeCard.NON_REUSABLE);
        MockHttpServletResponse r = callback(reference, token);
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("NOT_REUSABLE");
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations")).isZero();
        assertThat(fake.requests("POST", "/refund")).as("money moved: the hold goes back").hasSize(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_card_step_events WHERE kind = 'DECLINE'")).isEqualTo(1);
    }

    @Test
    void aNonRecurringChannel_isRefusedAsNotCard_cardOnlyRecurring() throws Exception {
        setting("allowedChannels", List.of("card", "mobile_money"));
        setting("recurringChannels", List.of("mobile_money")); // the fake's authorization channel is "card": not recurring here
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        String reference = checkout(s, token, FakeCard.SUCCESS);
        MockHttpServletResponse r = callback(reference, token);
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("NOT_CARD");
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations")).isZero();
    }

    @Test
    void amountTampering_isRefused_noCardKept_theMismatchIsFlaggedForOps() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        String reference = checkout(s, token, FakeCard.WRONG_AMOUNT);
        MockHttpServletResponse r = callback(reference, token);
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("AMOUNT_MISMATCH");
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations")).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE reference = ? AND flagged AND flag_reason = 'AMOUNT_MISMATCH'", reference)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE reference = ?", reference)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds")).as("never an automatic refund of an amount we did not ask for").isZero();
    }

    @Test
    void aDifferentCustomerEmail_isRefused() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        String reference = checkout(s, token, FakeCard.SUCCESS);
        exec("UPDATE master.tenants SET owner_email = ? WHERE slug = ?", "someone.else@card.test", s.slug()); // the paid e-mail is no longer the owner's
        MockHttpServletResponse r = callback(reference, token);
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("EMAIL_MISMATCH");
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations")).isZero();
    }

    @Test
    void fiveFailedAttempts_killTheToken_retryAllowedFalseOnTheLast() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        for (int i = 1; i <= 5; i++) {
            String reference = checkout(s, token, FakeCard.DECLINED);
            MockHttpServletResponse r = callback(reference, token);
            assertThat(r.getStatus()).isEqualTo(400);
            assertThat(body(r).at("/data/retryAllowed").asBoolean()).as("attempt " + i).isEqualTo(i < 5);
        }
        assertThat(initialize(s.slug(), token).getStatus()).as("the token is dead").isEqualTo(404);
    }

    // ------------------------------------------------------------------------------------------ the token

    @Test
    void theTokenGate_oneBodyForEveryUnknown_foreignMissingMalformedExpiredReplayedAndQueryString() throws Exception {
        Signup a = newSignup();
        Signup b = newSignup();
        String ta = signupAndVerify(a).get("cardSetupToken").asText();
        String tb = signupAndVerify(b).get("cardSetupToken").asText();
        MockHttpServletResponse unknown = initialize(a.slug(), "cst_" + "A".repeat(30));
        assertThat(unknown.getStatus()).isEqualTo(404);
        String expected = unknown.getContentAsString();
        assertThat(expected).contains("Card setup not found or expired");
        assertThat(initialize(a.slug(), null).getContentAsString()).isEqualTo(expected);          // no header
        assertThat(initialize(a.slug(), "garbage").getContentAsString()).isEqualTo(expected);     // malformed
        assertThat(initialize(b.slug(), ta).getContentAsString()).isEqualTo(expected);            // another signup's slug
        assertThat(initialize(a.slug(), tb).getContentAsString()).isEqualTo(expected);            // another signup's token
        assertThat(callback("sub-card-t-" + "a".repeat(24), tb).getStatus()).isEqualTo(400);      // own token, unknown reference
        assertThat(callback("sub-card-t-" + "a".repeat(24), null).getContentAsString()).isEqualTo(expected);
        // the token in a query string is refused before anything else, even a valid one
        assertThat(call(post(ONB + "/card/initialize?cardSetupToken=" + ta).contentType("application/json").content("{\"slug\":\"" + a.slug() + "\"}")
                .header(TOKEN_HEADER, ta)).getStatus()).isEqualTo(400);
        assertThat(call(get(ONB + "/card/callback-verify?reference=sub-card-t-" + "a".repeat(24) + "&t=" + ta).header(TOKEN_HEADER, ta)).getStatus()).isEqualTo(400);
        // expiry: 30 minutes
        billingClock.advanceSeconds(31 * 60);
        assertThat(initialize(a.slug(), ta).getContentAsString()).isEqualTo(expected);
        // the other signup is unaffected by none of this
        assertThat(scalar("SELECT count(*) FROM master.billing_card_setups")).isEqualTo(2);
    }

    @Test
    void aFreshOtp_givesAFreshToken_andTheOldOneDies_resendAndVerifyAreAllowedWhileAwaitingTheCard() throws Exception {
        Signup s = newSignup();
        String old = signupAndVerify(s).get("cardSetupToken").asText();
        assertThat(call(post(ONB + "/resend").with(ip("10.5.1.1")).contentType("application/json")
                .content("{\"slug\":\"" + s.slug() + "\",\"email\":\"" + s.email() + "\"}")).getStatus()).isEqualTo(202);
        assertThat(initialize(s.slug(), old).getStatus()).as("the old token died with the new code").isEqualTo(404);
        JsonNode v = body(verifyOtp(s, knownOtp(s.slug()))).get("data");
        String fresh = v.get("cardSetupToken").asText();
        assertThat(fresh).isNotEqualTo(old);
        assertThat(initialize(s.slug(), fresh).getStatus()).isEqualTo(200);
        assertThat(scalar("SELECT count(*) FROM master.billing_card_setups")).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------ when the step does not apply

    @Test
    void billingOff_orCardNotRequired_orKeysNotVerified_signupBehavesExactlyAsToday_noNewKeys() throws Exception {
        setting("cardRequiredAtSignup", false);
        Signup a = newSignup();
        JsonNode v = signupAndVerify(a);
        assertThat(v.has("phase")).isFalse();
        assertThat(v.has("cardRequired")).isFalse();
        assertThat(v.has("cardSetupToken")).isFalse();
        assertThat(v.has("cardSetup")).isFalse();
        awaitActive(a.slug());
        long t = tenantIdOf(a.slug());
        assertThat(sub(t, "billing_mode")).as("the pre-billing rule: a MANUAL subscription, trial from provisioning").isEqualTo("MANUAL");
        assertThat(sub(t, "lifecycle_status")).isEqualTo("TRIALING");
        assertThat(status(a.slug())).doesNotContain("phase").doesNotContain("cardRequired");

        setting("cardRequiredAtSignup", true);
        setting("billingEnabled", false);
        Signup b = newSignup();
        assertThat(signupAndVerify(b).has("cardSetupToken")).isFalse();

        setting("billingEnabled", true);
        assertThat(putCredentials("test", TEST_PK, TEST_SK).getStatus()).isEqualTo(200); // a key write drops VERIFIED (UNVERIFIED)
        assertThat(string("SELECT status FROM master.billing_paystack_credentials WHERE environment = 'TEST'")).isEqualTo("UNVERIFIED");
        Signup c = newSignup();
        assertThat(signupAndVerify(c).has("cardSetupToken")).as("unverified keys: the step does not apply").isFalse();
    }

    @Test
    void thePublicPlansEnvelope_saysCardRequiredExactlyWhenTheCardStepApplies() throws Exception {
        MockHttpServletResponse on = call(get(PUBLIC));
        assertThat(body(on).at("/data/cardRequired").asBoolean()).isTrue();
        setting("cardRequiredAtSignup", false);
        publicPlanCache.evict();
        assertThat(body(call(get(PUBLIC))).at("/data/cardRequired").asBoolean()).isFalse();
        setting("cardRequiredAtSignup", true);
        setting("billingEnabled", false);
        assertThat(body(call(get(PUBLIC))).at("/data/cardRequired").asBoolean()).isFalse();
    }

    @Test
    void theCardEndpoints_areNeverPlanGated_noTenantContext_no402_evenForACanceledPlan() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        exec("UPDATE master.tenants SET subscription_status = 'CANCELED', access_state = 'READ_ONLY' WHERE slug = ?", s.slug());
        MockHttpServletResponse i = initialize(s.slug(), token);
        assertThat(i.getStatus()).isEqualTo(200);
        fake.completeCheckout(body(i).at("/data/reference").asText(), FakeCard.SUCCESS);
        MockHttpServletResponse c = callback(body(i).at("/data/reference").asText(), token);
        assertThat(c.getStatus()).as(c.getContentAsString()).isEqualTo(200);
        assertThat(call(get(ONB + "/status").param("slug", s.slug())).getStatus()).isNotEqualTo(402);
    }

    @Test
    void headOnTheCallback_isRefused_andRunsNoSideEffect() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        String reference = checkout(s, token, FakeCard.SUCCESS);
        MockHttpServletResponse r = call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head(ONB + "/card/callback-verify")
                .param("reference", reference).header(TOKEN_HEADER, token));
        assertThat(r.getStatus()).isEqualTo(405);
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations")).isZero();
        assertThat(callback(reference, token).getStatus()).as("the GET still works").isEqualTo(200);
    }

    @Test
    void twoConcurrentCallbacks_storeOneCardAndRefundOnce() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        String reference = checkout(s, token, FakeCard.SUCCESS);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var go = new java.util.concurrent.CountDownLatch(1);
        try {
            var f1 = pool.submit(() -> { go.await(); return callback(reference, token).getStatus(); });
            var f2 = pool.submit(() -> { go.await(); return callback(reference, token).getStatus(); });
            go.countDown();
            assertThat(f1.get()).isEqualTo(200);
            assertThat(f2.get()).isEqualTo(200);
        } finally {
            pool.shutdownNow();
        }
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations")).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds")).isEqualTo(1);
        assertThat(fake.requests("POST", "/refund")).hasSize(1);
    }

    @Test
    void checkoutUrlOnAnotherHost_isRefused_nothingIsHandedOut() throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        // the guard is the client's allow-list (BillingProperties.checkoutUrlPrefix): the fake's URL is on another host, refused with 503
        org.springframework.test.util.ReflectionTestUtils.setField(paystackProps(), "checkoutUrlPrefix", "https://checkout.paystack.com/");
        try {
            MockHttpServletResponse r = initialize(s.slug(), token);
            assertThat(r.getStatus()).isEqualTo(503);
            assertThat(code(r)).isEqualTo("PROVIDER_UNAVAILABLE");
            assertThat(r.getContentAsString()).doesNotContain(fake.checkoutPrefix());
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(paystackProps(), "checkoutUrlPrefix", fake.checkoutPrefix());
        }
    }

    @org.springframework.beans.factory.annotation.Autowired BillingProperties billingProps;

    private BillingProperties paystackProps() {
        return billingProps;
    }
}
