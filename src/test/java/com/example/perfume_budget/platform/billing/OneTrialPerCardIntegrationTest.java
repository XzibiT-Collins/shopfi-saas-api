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
 * HMAC marks. A repeat owner (or a repeat card) gets NO free trial: a zero-length trial, the first charge at the next billing
 * round, the TRIAL_NOT_GRANTED notice, and the standard failure policy when that charge fails (accepted: recorded in the PR).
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

    @Test
    void aRepeatOwnerEmail_getsNoTrial_zeroLengthTrial_firstChargeAtTheNextRound_noticeSent() throws Exception {
        Signup s = newSignup();
        marks.mark(BillingEnvironment.TEST, hasher.email(BillingEnvironment.TEST, s.email().toUpperCase()), null); // case-insensitive
        JsonNode v = signupAndVerify(s);
        assertThat(v.at("/cardSetup/trialEligible").asBoolean()).isFalse();
        assertThat(v.at("/cardSetup/trialDays").asInt()).isZero();
        assertThat(v.get("cardSetupToken").asText()).startsWith("cst_");
        String token = v.get("cardSetupToken").asText();
        String reference = checkout(s, token, FakeCard.SUCCESS);
        assertThat(body(callback(reference, token)).at("/data/trialGranted").asBoolean()).isFalse();
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("TRIALING");
        assertThat(sub(t, "trial_ends_at")).as("a zero-length trial: the provisioning instant itself").isNotNull();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'TRIAL_NOT_GRANTED' AND tenant_id = ?", t)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_trial_marks")).as("no new marks: no trial started").isEqualTo(1);
        // the normal trial-end charge takes the first payment now, billed as a trial conversion
        assertThat(round.runOnce(billingClock.now().plusSeconds(1)).trialCharges()).isEqualTo(1);
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", "sub-t-" + t + "-tc-0-1")).isEqualTo("SUCCESS");
        assertThat(sub(t, "lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void aRepeatOwnerWhoseFirstChargeFails_followsTheStandardFailurePolicy() throws Exception {
        Signup s = newSignup();
        marks.mark(BillingEnvironment.TEST, hasher.email(BillingEnvironment.TEST, s.email()), null);
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        callback(checkout(s, token, FakeCard.SUCCESS), token);
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        fake.script("sub-t-" + t + "-tc", FakeOutcome.DECLINED);
        round.runOnce(billingClock.now().plusSeconds(1));
        assertThat(sub(t, "lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(sub(t, "access_state")).isEqualTo("GRACE");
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
        assertThat(cb.at("/card/last4").asText()).isEqualTo("4081");
        awaitActive(b.slug());
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'TRIAL_NOT_GRANTED'")).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_trial_marks")).as("still the first signup's two marks").isEqualTo(2);
    }

    @Test
    void aDifferentCardAndANewEmail_getTheTrial_aSecondMarkPair() throws Exception {
        completeSignup(newSignup(), FakeCard.SUCCESS);
        JsonNode second = completeSignup(newSignup(), FakeCard.INSUFFICIENT_FUNDS); // a different physical card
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
