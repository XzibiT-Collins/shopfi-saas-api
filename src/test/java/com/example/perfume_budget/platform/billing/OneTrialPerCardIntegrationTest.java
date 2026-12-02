package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * BILL-02 / billing.md 5.7 (Security M4), 21 item 19: one free trial per card and owner e-mail per environment, kept as keyed
 * HMAC marks. A repeat owner (or a repeat card) gets NO free trial. PLAN-07a (7.13): the store is then created locked
 * (AWAITING_PAYMENT / LOCKED), the FIRST_PAYMENT_REQUIRED notice is queued and nothing is charged until the member pays.
 */
class OneTrialPerCardIntegrationTest extends AbstractCardIntegrationTest {

    @Autowired com.example.perfume_budget.platform.billing.card.TrialMarks marks;

    @BeforeEach
    void setUp() throws Exception {
        enableBilling();
    }

    private JsonNode completeSignup(Signup s, FakeCard card) throws Exception {
        JsonNode v = signupAndVerify(s);
        String token = v.get("cardSetupToken").asText();
        String reference = checkout(s, token, card);
        JsonNode cb = body(callback(reference, token)).get("data");
        awaitActive(s.slug());
        com.fasterxml.jackson.databind.node.ObjectNode both = JSON.createObjectNode();
        both.set("verify", v);
        both.set("callback", cb);
        return both;
    }

    /** PLAN-07a (billing.md 5.7, 7.13): a repeat owner gets no trial and the SAME pay-first flow as a plan without a trial. */
    @Test
    void aRepeatOwnerEmail_getsNoTrial_theStoreIsCreatedLocked_neverChargedByTheRound_noticeSent() throws Exception {
        Signup s = newSignup();
        marks.mark(BillingEnvironment.TEST, hasher.email(BillingEnvironment.TEST, s.email().toUpperCase()), null); // case-insensitive
        JsonNode v = signupAndVerify(s);
        assertThat(v.at("/cardSetup/trialEligible").asBoolean()).isFalse();
        assertThat(v.at("/cardSetup/trialDays").asInt()).isZero();
        assertThat(v.at("/cardSetup/firstPaymentRequired").asBoolean()).isTrue();
        assertThat(v.get("cardSetupToken").asText()).startsWith("cst_");
        String token = v.get("cardSetupToken").asText();
        String reference = checkout(s, token, FakeCard.SUCCESS);
        JsonNode cb = body(callback(reference, token)).get("data");
        assertThat(cb.get("trialGranted").asBoolean()).isFalse();
        assertThat(cb.get("firstPaymentRequired").asBoolean()).isTrue();
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).as("no zero-length TRIALING any more").isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(t, "access_state")).isEqualTo("LOCKED");
        assertThat(sub(t, "payment_status")).isEqualTo("NONE");
        assertThat(sub(t, "trial_ends_at")).as("no trial").isNull();
        assertThat(sub(t, "next_billing_at")).as("no billing date: no job selects it").isNull();
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", t)).isEqualTo("LOCKED");
        assertThat(string("SELECT subscription_status FROM master.tenants WHERE id = ?", t)).isEqualTo("PAST_DUE");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED' AND tenant_id = ?", t)).isEqualTo(1);
        assertThat(string("SELECT payload->>'reason' FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED' AND tenant_id = ?", t))
                .isEqualTo("TRIAL_ALREADY_USED");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'TRIAL_NOT_GRANTED'")).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_trial_marks")).as("no new marks: no trial started").isEqualTo(1);
        // the billing round never charges a store awaiting its first payment, however much later it runs
        round.runOnce(billingClock.now().plusSeconds(1));
        round.runOnce(billingClock.now().plus(java.time.Duration.ofDays(40)));
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose <> 'CARD_VERIFY'", t)).isZero();
        assertThat(sub(t, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(t, "access_state")).isEqualTo("LOCKED");
    }

    /** PLAN-07a: a default plan with 0 trial days follows the same pay-first flow; the reason says so; no mark is written. */
    @Test
    void aDefaultPlanWithoutATrial_paysFirst_theCardStepSaysSo_reasonNoTrialOnPlan() throws Exception {
        exec("UPDATE master.plans SET trial_days = 0 WHERE is_default_for_signup");
        publicPlanCache.evict();
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s);
        assertThat(v.at("/cardSetup/trialEligible").asBoolean()).as("the owner is eligible; the plan has no trial").isTrue();
        assertThat(v.at("/cardSetup/trialDays").asInt()).isZero();
        assertThat(v.at("/cardSetup/firstPaymentRequired").asBoolean()).isTrue();
        String token = v.get("cardSetupToken").asText();
        JsonNode cb = body(callback(checkout(s, token, FakeCard.SUCCESS), token)).get("data");
        assertThat(cb.get("trialGranted").asBoolean()).as("no trial starts").isFalse();
        assertThat(cb.get("firstPaymentRequired").asBoolean()).isTrue();
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(t, "access_state")).isEqualTo("LOCKED");
        assertThat(string("SELECT payload->>'reason' FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED' AND tenant_id = ?", t))
                .isEqualTo("NO_TRIAL_ON_PLAN");
        assertThat(scalar("SELECT count(*) FROM master.billing_trial_marks")).as("no trial: no mark").isZero();
    }

    /** PLAN-07a: a free plan (price 0) without a trial has nothing to pay: it opens at once (E21 then E24), no notice. */
    @Test
    void aFreeDefaultPlanWithoutATrial_opensAtOnce_nothingToPay_noNotice() throws Exception {
        exec("UPDATE master.plans SET trial_days = 0, monthly_price_pesewas = 0 WHERE is_default_for_signup");
        publicPlanCache.evict();
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s);
        assertThat(v.at("/cardSetup/firstPaymentRequired").asBoolean()).as("nothing to pay").isFalse();
        String token = v.get("cardSetupToken").asText();
        JsonNode cb = body(callback(checkout(s, token, FakeCard.SUCCESS), token)).get("data");
        assertThat(cb.get("firstPaymentRequired").asBoolean()).isFalse();
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(sub(t, "access_state")).isEqualTo("FULL");
        assertThat(sub(t, "next_billing_at")).isNotNull();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED' AND tenant_id = ?", t)).isZero();
    }

    @Test
    void theSameCardOnAnotherTenant_getsNoTrial_butTheCardIsAccepted() throws Exception {
        Signup a = newSignup();
        JsonNode first = completeSignup(a, FakeCard.SUCCESS);
        assertThat(first.at("/callback/trialGranted").asBoolean()).isTrue();
        assertThat(scalar("SELECT count(*) FROM master.billing_trial_marks")).isEqualTo(2);
        Signup b = newSignup();
        JsonNode v = signupAndVerify(b);
        assertThat(v.at("/cardSetup/trialEligible").asBoolean()).as("the e-mail is new: eligible until the card is seen").isTrue();
        String token = v.get("cardSetupToken").asText();
        JsonNode cb = body(callback(checkout(b, token, FakeCard.SUCCESS), token)).get("data");
        assertThat(cb.get("trialGranted").asBoolean()).isFalse();
        assertThat(cb.get("firstPaymentRequired").asBoolean()).isTrue();
        assertThat(cb.at("/card/last4").asText()).isEqualTo("4081");
        awaitActive(b.slug());
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED'")).isEqualTo(1);
        assertThat(sub(tenantIdOf(b.slug()), "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(scalar("SELECT count(*) FROM master.billing_trial_marks")).as("still the first signup's two marks").isEqualTo(2);
    }

    @Test
    void aDifferentCardAndANewEmail_getTheTrial_aSecondMarkPair() throws Exception {
        completeSignup(newSignup(), FakeCard.SUCCESS);
        JsonNode second = completeSignup(newSignup(), FakeCard.TIMEOUT); // a different physical card
        assertThat(second.at("/callback/trialGranted").asBoolean()).isTrue();
        assertThat(scalar("SELECT count(*) FROM master.billing_trial_marks")).isEqualTo(4);
    }

    @Test
    void aMarkInTheOtherEnvironment_neverAffectsThisOne_andTheHashesDiffer() throws Exception {
        Signup s = newSignup();
        marks.mark(BillingEnvironment.LIVE, hasher.email(BillingEnvironment.LIVE, s.email()), hasher.card(BillingEnvironment.LIVE, "SIG_" + FakeCard.SUCCESS.name()));
        assertThat(hasher.email(BillingEnvironment.TEST, s.email())).isNotEqualTo(hasher.email(BillingEnvironment.LIVE, s.email()));
        assertThat(hasher.card(BillingEnvironment.TEST, "SIG_X")).isNotEqualTo(hasher.card(BillingEnvironment.LIVE, "SIG_X"));
        JsonNode v = signupAndVerify(s);
        assertThat(v.at("/cardSetup/trialEligible").asBoolean()).isTrue();
        String token = v.get("cardSetupToken").asText();
        assertThat(body(callback(checkout(s, token, FakeCard.SUCCESS), token)).at("/data/trialGranted").asBoolean()).isTrue();
        awaitActive(s.slug());
    }

    @Test
    void withTheSettingOff_aMarkedOwnerGetsATrial_andTheMarksAreKept() throws Exception {
        Signup s = newSignup();
        marks.mark(BillingEnvironment.TEST, hasher.email(BillingEnvironment.TEST, s.email()), null);
        setting("oneTrialPerCard", false);
        JsonNode v = signupAndVerify(s);
        assertThat(v.at("/cardSetup/trialEligible").asBoolean()).isTrue();
        String token = v.get("cardSetupToken").asText();
        assertThat(body(callback(checkout(s, token, FakeCard.SUCCESS), token)).at("/data/trialGranted").asBoolean()).isTrue();
        assertThat(scalar("SELECT count(*) FROM master.billing_trial_marks WHERE kind = 'EMAIL'")).isEqualTo(1);
    }

    @Test
    void theMarksAreInsertOnly_keyedHashesOnly_andNothingReadsThemBackToTheCaller() throws Exception {
        completeSignup(newSignup(), FakeCard.SUCCESS);
        assertThatThrownBy(() -> exec("UPDATE master.billing_trial_marks SET mark_hmac = repeat('0', 64)")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> exec("DELETE FROM master.billing_trial_marks")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> exec("TRUNCATE master.billing_trial_marks")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_trial_marks (environment, kind, mark_hmac) VALUES ('TEST', 'EMAIL', 'owner@plain.example')"))
                .hasMessageContaining("ck_btm_hmac");
        // the stored values are the keyed hashes: neither an e-mail nor a plain SHA-256 of one
        assertThat(string("SELECT string_agg(mark_hmac, ',') FROM master.billing_trial_marks")).doesNotContain("@").doesNotContain("SIG_");
        assertThat(hasher.card(BillingEnvironment.TEST, "SIG_" + FakeCard.SUCCESS.name())).isNotEqualTo(com.example.perfume_budget.platform.billing.card.CardHasher.sha256("SIG_" + FakeCard.SUCCESS.name()));
    }
}
