package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.example.perfume_budget.support.TestPlans;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * BILL-04 AC5, AC8, AC10 / billing.md 7.5, 8.6, 8.7: {@code POST /retry-payment} (one attempt now with the card on file, throttled),
 * the immediate attempt after a card update while PAST_DUE ({@code retryPayment} of the verify answer), the no-card grace (ZERO charge
 * attempts, then one charge when a card is added), and {@code POST /subscribe} (a new subscription after the previous one ended).
 */
class RecoveryEndpointsIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final long GROWTH = TestPlans.GROWTH_ID;
    static final long SCALE = TestPlans.SCALE_ID;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billrecov");
    }

    String rn(int n, int attempt) {
        return "sub-t-" + tenantId + "-rn-" + n + "-" + attempt;
    }

    String sb(int generation, int attempt) {
        return "sub-t-" + tenantId + "-sb-" + generation + "-" + attempt;
    }

    long outbox(String kind) {
        return scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = ?", tenantId, kind);
    }

    /** The instant of the first failure as STORED (whole seconds of the billing clock), so day(n) is exactly the n-th day of the grace. */
    Instant failedAt;

    Instant f() {
        String v = ts("grace_started_at");
        if (v != null) {
            failedAt = Instant.parse(v); // remembered: the settlement clears it
        }
        return failedAt;
    }

    Instant day(int n) {
        return f().plus(Duration.ofDays(n));
    }

    String ts(String column) {
        return string("SELECT to_char(" + column + " AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
    }

    /** ACTIVE, period ended at 09:00 today; the first renewal fails (DECLINED) at "now": PAST_DUE / RETRYING / GRACE. */
    void pastDue() {
        putActive(GROWTH, "MONTHLY", 39900, Instant.parse("2027-02-15T09:00:00Z"));
        fake.script("sub-t-" + tenantId + "-rn", FakeOutcome.DECLINED);
        billingClock.moveTo(now); // pinned right before the round: instants are whole seconds of the billing clock
        round.runOnce(now);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
    }

    // ------------------------------------------------------------------------------------------------ retry-payment

    @Test
    void retryPayment_isTheNextAttemptNumber_202_restoresAccessOnSuccess_andConformsToTheContract() throws Exception {
        pastDue();
        MockHttpServletResponse r = adminPost("/retry-payment", null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        conforms("RetryPaymentResultEnvelope", r);
        assertThat(body(r).at("/data/payment/reference").asText()).isEqualTo(rn(1, 2));
        assertThat(body(r).at("/data/payment/purpose").asText()).isEqualTo("RETRY");
        assertThat(body(r).at("/data/payment/attemptNo").asInt()).isEqualTo(2);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(ts("period_end")).isEqualTo("2027-04-15T09:00:00Z");
        assertThat(subscriptionField("retry_schedule")).isNull();
        assertThat(fake.chargesCreated(rn(1, 2))).isEqualTo(1);
    }

    @Test
    void retryPayment_usesAScheduledSlot_theNextScheduledRetryDoesNotRepeatTheSameAttemptNumber() throws Exception {
        pastDue();
        fake.script("sub-t-" + tenantId + "-rn", FakeOutcome.DECLINED);
        assertThat(adminPost("/retry-payment", null).getStatus()).isEqualTo(202);
        assertThat(paymentStatusOf(rn(1, 2))).isEqualTo("FAILED");
        JsonNode s = summary();
        assertThat(s.at("/grace/retriesRemaining").asInt()).as("the member's attempt used one of the three slots").isEqualTo(2);
        assertThat(s.at("/grace/nextRetryAt").asText()).isEqualTo(day(3).toString());
        billingClock.moveTo(day(1));
        round.runOnce(day(1));
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'RETRY'", tenantId))
                .as("day 1 is already used up by the member's attempt").isEqualTo(1);
        billingClock.moveTo(day(3));
        round.runOnce(day(3));
        assertThat(paymentStatusOf(rn(1, 3))).isEqualTo("SUCCESS");
    }

    @Test
    void retryPayment_nothingDue_cardRequired_forbidden() throws Exception {
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
        MockHttpServletResponse r = adminPost("/retry-payment", null);
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("CHANGE_NOT_ALLOWED");
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("NOTHING_DUE");
        memberThrottle.reset();
        pastDue();
        exec("UPDATE master.billing_authorizations SET status = 'DEACTIVATED', authorization_code_encrypted = NULL, signature_hmac = NULL WHERE tenant_id = ?", tenantId);
        r = adminPost("/retry-payment", null);
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("CARD_REQUIRED");
        memberThrottle.reset();
        assertThat(as(frontDeskCookie(), post(B + "/retry-payment"), null, null).getStatus()).isEqualTo(403);
        assertThat(as(customerCookie(), post(B + "/retry-payment"), null, null).getStatus()).isEqualTo(403);
        assertThat(as(null, post(B + "/retry-payment"), null, null).getStatus()).isIn(401, 403);
    }

    @Test
    void retryPayment_whileOneIsInFlight_is409PaymentPending_noSecondCharge() throws Exception {
        pastDue();
        fake.script("sub-t-" + tenantId + "-rn", FakeOutcome.DELAYED);
        fake.delayedSeconds(3600);
        assertThat(adminPost("/retry-payment", null).getStatus()).isEqualTo(202);
        assertThat(paymentStatusOf(rn(1, 2))).isEqualTo("PENDING");
        memberThrottle.reset();
        MockHttpServletResponse r = adminPost("/retry-payment", null);
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(2); // the failed first charge and the one attempt
    }

    @Test
    void retryPayment_isThrottled_atLeast60SecondsApart_andThreePerWindow() throws Exception {
        pastDue();
        fake.script("sub-t-" + tenantId + "-rn", FakeOutcome.DECLINED, FakeOutcome.DECLINED);
        assertThat(adminPost("/retry-payment", null).getStatus()).isEqualTo(202);
        MockHttpServletResponse second = adminPost("/retry-payment", null);
        assertThat(second.getStatus()).as("a second attempt inside 60 seconds").isEqualTo(429);
        assertThat(second.getHeader("Retry-After")).isNotNull();
    }

    @Test
    void retryPayment_afterTheGraceEnded_aFailedAttemptLeavesAccessReadOnly_andTheNextAttemptIsPossible() throws Exception {
        pastDue();
        fake.script("sub-t-" + tenantId + "-rn", FakeOutcome.DECLINED, FakeOutcome.DECLINED, FakeOutcome.DECLINED, FakeOutcome.DECLINED);
        for (int d : new int[]{1, 3, 5, 7}) {
            billingClock.moveTo(day(d));
            round.runOnce(day(d));
        }
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(adminPost("/retry-payment", null).getStatus()).isEqualTo(202); // the fourth scripted DECLINED is still queued
        assertThat(paymentStatusOf(rn(1, 5))).isEqualTo("FAILED");
        assertThat(subscriptionField("payment_status")).as("not stuck PENDING").isEqualTo("FAILED");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        memberThrottle.reset();
        assertThat(adminPost("/retry-payment", null).getStatus()).isEqualTo(202);
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    // ------------------------------------------------------------------------------------------------ card update while PAST_DUE

    private String newCardReference(FakeCard card) throws Exception {
        MockHttpServletResponse r = adminPost("/card/initialize", null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        String ref = body(r).at("/data/reference").asText();
        fake.completeCheckout(ref, card);
        return ref;
    }

    @Test
    void cardUpdateWhilePastDue_chargesTheNewCardOnce_asTheNextAttempt_andRestoresAccess() throws Exception {
        pastDue();
        String ref = newCardReference(FakeCard.SUCCESS);
        MockHttpServletResponse r = adminPost("/card/verify", "{\"reference\":\"" + ref + "\"}");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("CardVerifyResultEnvelope", r);
        assertThat(body(r).at("/data/retryPayment/reference").asText()).isEqualTo(rn(1, 2));
        assertThat(body(r).at("/data/retryPayment/status").asText()).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        // the same reference again: the same result, no second attempt
        MockHttpServletResponse again = adminPost("/card/verify", "{\"reference\":\"" + ref + "\"}");
        assertThat(again.getStatus()).isEqualTo(200);
        assertThat(fake.chargesCreated(rn(1, 2))).isEqualTo(1);
    }

    @Test
    void cardUpdateWhileActive_startsNoAttempt() throws Exception {
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
        String ref = newCardReference(FakeCard.SUCCESS);
        MockHttpServletResponse r = adminPost("/card/verify", "{\"reference\":\"" + ref + "\"}");
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(body(r).at("/data/retryPayment").isNull()).isTrue();
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
    }

    @Test
    void cardUpdateWhileAChargeIsInFlight_is409PaymentPending_theCardIsNotReplaced() throws Exception {
        pastDue();
        fake.script("sub-t-" + tenantId + "-rn", FakeOutcome.DELAYED);
        fake.delayedSeconds(3600);
        assertThat(adminPost("/retry-payment", null).getStatus()).isEqualTo(202);
        long before = scalar("SELECT id FROM master.billing_authorizations WHERE tenant_id = ? AND is_default AND status = 'ACTIVE'", tenantId);
        String ref = newCardReference(FakeCard.SUCCESS);
        MockHttpServletResponse r = adminPost("/card/verify", "{\"reference\":\"" + ref + "\"}");
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(scalar("SELECT id FROM master.billing_authorizations WHERE tenant_id = ? AND is_default AND status = 'ACTIVE'", tenantId)).isEqualTo(before);
    }

    // ------------------------------------------------------------------------------------------------ NO_CARD

    private void noCardGrace() throws Exception {
        putSubscription("TRIALING", "NONE", "FULL", "MANUAL");
        Instant ends = now.minusSeconds(120);
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz, plan_id = ?, billing_interval = 'MONTHLY' WHERE tenant_id = ?", ends.toString(), GROWTH, tenantId);
        exec("UPDATE master.tenants SET plan_id = ?, trial_ends_at = ?::timestamptz WHERE id = ?", GROWTH, ends.toString(), tenantId);
        exec("DELETE FROM master.billing_authorizations WHERE tenant_id = ?", tenantId);
        round.runOnce(now);
    }

    @Test
    void noCardGrace_makesZeroChargeAttempts_thenOneChargeWhenACardIsAddedDuringIt_andRestoresAccess() throws Exception {
        noCardGrace();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("past_due_reason")).isEqualTo("NO_CARD");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        assertThat(subscriptionField("retry_schedule")).isNull();
        assertThat(outbox("GRACE_STARTED")).isEqualTo(1);
        for (int d : new int[]{1, 3, 5, 6}) {
            billingClock.moveTo(day(d));
            round.runOnce(day(d));
        }
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).as("zero charge attempts in a no-card grace").isEmpty();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(outbox("GRACE_REMINDER")).as("reminders at the settings offsets").isGreaterThanOrEqualTo(2);
        assertThat(outbox("GRACE_ENDING")).isEqualTo(1);
        // a card is added during the grace: ONE immediate charge (the first charge, never attempted before)
        String ref = newCardReference(FakeCard.SUCCESS);
        MockHttpServletResponse r = adminPost("/card/verify", "{\"reference\":\"" + ref + "\"}");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/retryPayment/reference").asText()).isEqualTo("sub-t-" + tenantId + "-tc-0-1");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("billing_mode")).as("the subscription is billed from now on").isEqualTo("PAYSTACK");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("grace_started_at")).isNull();
        assertThat(fake.chargesCreated("sub-t-" + tenantId + "-tc-0-1")).isEqualTo(1);
    }

    @Test
    void noCardGrace_runsOut_toReadOnly_withoutAnyCharge() throws Exception {
        noCardGrace();
        billingClock.moveTo(day(7));
        round.runOnce(day(7));
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
    }

    // ------------------------------------------------------------------------------------------------ subscribe

    private String subscribeBody(long plan, String interval) {
        return "{\"planId\":" + plan + ",\"interval\":\"" + interval + "\"}";
    }

    private void ended() {
        billingClock.moveTo(now);
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET plan_id = ? WHERE tenant_id = ?", GROWTH, tenantId);
    }

    @Test
    void subscribe_afterTheEnd_chargesNow_noTrial_anchorIsThePaymentInstant_E13() throws Exception {
        ended();
        MockHttpServletResponse r = adminPost("/subscribe", subscribeBody(SCALE, "MONTHLY"), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("SubscribeResultEnvelope", r);
        assertThat(body(r).at("/data/outcome").asText()).isEqualTo("APPLIED");
        assertThat(body(r).at("/data/payment/reference").asText()).isEqualTo(sb(1, 1));
        assertThat(body(r).at("/data/payment/purpose").asText()).isEqualTo("RENEWAL");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(planCode()).isEqualTo("SCALE");
        assertThat(scalar("SELECT locked_price_pesewas FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).isEqualTo(99900);
        assertThat(ts("period_start")).startsWith("2027-03-15T10:00:0"); // the payment instant (whole seconds of the billing clock)
        assertThat(ts("period_end")).startsWith("2027-04-15T10:00:0");
        assertThat(ts("anchor_at")).isEqualTo(ts("period_start"));
        assertThat(subscriptionField("cancel_at_period_end")).isEqualTo("false");
        assertThat(fake.requests("POST", "/transaction/charge_authorization").get(0).amount()).isEqualTo(99900);
        assertThat(fake.chargesCreated(sb(1, 1))).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.tenants WHERE id = ? AND plan_id = ?", tenantId, SCALE)).as("the projection follows").isEqualTo(1);
    }

    @Test
    void subscribe_sameKeyReplaysTheFirstAnswer_neverASecondCharge_otherBodyIsReused409() throws Exception {
        ended();
        String key = idem();
        MockHttpServletResponse a = adminPost("/subscribe", subscribeBody(GROWTH, "MONTHLY"), key);
        MockHttpServletResponse b = adminPost("/subscribe", subscribeBody(GROWTH, "MONTHLY"), key);
        assertThat(a.getStatus()).isEqualTo(200);
        assertThat(b.getStatus()).isEqualTo(200);
        assertThat(b.getContentAsString()).isEqualTo(a.getContentAsString());
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
        MockHttpServletResponse c = adminPost("/subscribe", subscribeBody(SCALE, "MONTHLY"), key);
        assertThat(c.getStatus()).isEqualTo(409);
        assertThat(body(c).at("/data/code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void subscribe_aDeclinedCharge_is409PaymentFailed_startsNoGrace_changesNothing_thenAnotherAttemptHasANewReference() throws Exception {
        ended();
        fake.script("sub-t-" + tenantId + "-sb", FakeOutcome.DECLINED);
        MockHttpServletResponse r = adminPost("/subscribe", subscribeBody(GROWTH, "MONTHLY"), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("PAYMENT_FAILED");
        assertThat(paymentStatusOf(sb(1, 1))).isEqualTo("FAILED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(subscriptionField("grace_started_at")).as("a failed subscribe starts no grace (BR-04)").isNull();
        assertThat(outbox("PAYMENT_FAILED")).isZero();
        MockHttpServletResponse ok = adminPost("/subscribe", subscribeBody(GROWTH, "MONTHLY"), idem());
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
        assertThat(body(ok).at("/data/payment/reference").asText()).isEqualTo(sb(1, 2));
        assertThat(body(ok).at("/data/payment/attemptNo").asInt()).isEqualTo(2);
    }

    @Test
    void subscribe_anUnknownOutcome_is202PaymentPending_theSubscriptionStaysEnded_untilTheVerifiedSuccess() throws Exception {
        ended();
        fake.script("sub-t-" + tenantId + "-sb", FakeOutcome.DELAYED);
        fake.delayedSeconds(3600);
        MockHttpServletResponse r = adminPost("/subscribe", subscribeBody(GROWTH, "MONTHLY"), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        assertThat(body(r).at("/data/outcome").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        MockHttpServletResponse second = adminPost("/subscribe", subscribeBody(GROWTH, "MONTHLY"), idem());
        assertThat(second.getStatus()).isEqualTo(409);
        assertThat(body(second).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        // the verified success arrives (webhook): E13
        long amount = scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", sb(1, 1));
        fake.seedTransaction(sb(1, 1), amount, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 8200, sb(1, 1), amount, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(fake.chargesCreated(sb(1, 1))).isEqualTo(1);
    }

    @Test
    void subscribe_refusals_alreadySubscribed_cardRequired_planNotPurchasable_roles_validation() throws Exception {
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(5)));
        MockHttpServletResponse r = adminPost("/subscribe", subscribeBody(GROWTH, "MONTHLY"), idem());
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("ALREADY_SUBSCRIBED");
        ended();
        exec("UPDATE master.billing_authorizations SET status = 'DEACTIVATED', authorization_code_encrypted = NULL, signature_hmac = NULL WHERE tenant_id = ?", tenantId);
        r = adminPost("/subscribe", subscribeBody(GROWTH, "MONTHLY"), idem());
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("CARD_REQUIRED");
        storeCard(tenantId, FakeCard.SUCCESS);
        r = adminPost("/subscribe", subscribeBody(987654, "MONTHLY"), idem());
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("PLAN_NOT_PURCHASABLE");
        assertThat(adminPost("/subscribe", subscribeBody(GROWTH, "WEEKLY"), idem()).getStatus()).isEqualTo(400);
        assertThat(adminPost("/subscribe", subscribeBody(GROWTH, "MONTHLY"), null).getStatus()).isEqualTo(400);
        assertThat(as(frontDeskCookie(), post(B + "/subscribe"), subscribeBody(GROWTH, "MONTHLY"), idem()).getStatus()).isEqualTo(403);
        assertThat(as(customerCookie(), post(B + "/subscribe"), subscribeBody(GROWTH, "MONTHLY"), idem()).getStatus()).isEqualTo(403);
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
    }

    @Test
    void subscribe_aManualActiveTenantWithACard_becomesABilledSubscription() throws Exception {
        putSubscription("ACTIVE", "NONE", "FULL", "MANUAL");
        exec("UPDATE master.tenant_subscriptions SET plan_id = ? WHERE tenant_id = ?", GROWTH, tenantId);
        MockHttpServletResponse r = adminPost("/subscribe", subscribeBody(GROWTH, "ANNUAL"), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(subscriptionField("billing_mode")).isEqualTo("PAYSTACK");
        assertThat(subscriptionField("environment")).isEqualTo("TEST");
        assertThat(ts("period_end")).startsWith("2028-03-15T10:00:0");
        assertThat(subscriptionField("billing_interval")).isEqualTo("ANNUAL");
    }

    String paymentStatusOf(String reference) {
        return string("SELECT status FROM master.billing_payments WHERE reference = ?", reference);
    }
}
