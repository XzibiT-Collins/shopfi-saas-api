package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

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
        // PLAN-08e L3 (Q10): a PAID default plan without a trial still has the card step, so the pricing page says a card is required
        assertThat(body(call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(PUBLIC))).at("/data/cardRequired").asBoolean())
                .as("a paid no-trial default plan: card required").isTrue();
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

    /**
     * PLAN-08d AC1 (owner decision 2026-12-02): a FREE plan (price 0) without a trial has nothing to pay, so the card step does
     * not apply (no card, no hold, no payment wording): the store opens ACTIVE with full access, a MANUAL row with no period, no
     * billing date and no trial clock, so neither the trial-end nor the renewal job ever selects it; no e-mail, no payment.
     */
    @Test
    void aFreeDefaultPlanWithoutATrial_hasNoCardStep_opensActiveWithFullAccess_neverPickedUpByTheJobs() throws Exception {
        assertThat(body(call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(PUBLIC))).at("/data/cardRequired").asBoolean())
                .as("a paid default plan: the card step applies").isTrue();
        exec("UPDATE master.plans SET trial_days = 0, monthly_price_pesewas = 0 WHERE is_default_for_signup");
        publicPlanCache.evict();
        assertThat(body(call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(PUBLIC))).at("/data").has("cardRequired"))
                .as("a free default plan without a trial: no card claim on the pricing page").isFalse();
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s);
        assertThat(v.has("cardSetupToken")).as("nothing to pay: no card step").isFalse();
        assertThat(v.has("cardSetup")).isFalse();
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertFreeStore(t);
        assertThat(scalar("SELECT count(*) FROM master.billing_card_setups WHERE tenant_id = ?", t)).isZero();
        long transitions = scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ?", t);
        round.runOnce(billingClock.now().plus(java.time.Duration.ofDays(40)));
        round.runOnce(billingClock.now().plus(java.time.Duration.ofDays(400)));
        assertFreeStore(t);
        assertThat(scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ?", t))
                .as("no job ever touches it").isEqualTo(transitions);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", t)).as("no charge, no hold").isZero();
    }

    /** PLAN-08d AC1: the same free store whatever the billing mode (billing off, keys not verified). */
    @Test
    void aFreePlanWithoutATrial_opensActiveWithFullAccess_inEveryBillingMode() throws Exception {
        exec("UPDATE master.plans SET trial_days = 0, monthly_price_pesewas = 0 WHERE is_default_for_signup");
        publicPlanCache.evict();
        setting("billingEnabled", false);
        Signup off = newSignup();
        assertThat(signupAndVerify(off).has("cardSetupToken")).isFalse();
        awaitActive(off.slug());
        setting("billingEnabled", true);
        assertThat(putCredentials("test", TEST_PK, TEST_SK).getStatus()).isEqualTo(200); // UNVERIFIED: the step does not apply
        Signup unverified = newSignup();
        assertThat(signupAndVerify(unverified).has("cardSetupToken")).isFalse();
        awaitActive(unverified.slug());
        for (Signup s : java.util.List.of(off, unverified)) {
            assertFreeStore(tenantIdOf(s.slug()));
        }
        assertThat(verifyCredentials("test").getStatus()).isEqualTo(200);
        round.runOnce(billingClock.now().plus(java.time.Duration.ofDays(400)));
        for (Signup s : java.util.List.of(off, unverified)) {
            assertFreeStore(tenantIdOf(s.slug()));
        }
        assertThat(scalar("SELECT count(*) FROM master.billing_payments")).isZero();
    }

    /** A free store (PLAN-08d): ACTIVE, FULL, MANUAL, never locked or read-only, no dates any job selects, no e-mail. */
    private void assertFreeStore(long t) {
        assertThat(sub(t, "lifecycle_status")).as("tenant " + t).isEqualTo("ACTIVE");
        assertThat(sub(t, "access_state")).isEqualTo("FULL");
        assertThat(sub(t, "billing_mode")).isEqualTo("MANUAL");
        assertThat(sub(t, "payment_status")).isEqualTo("NONE");
        assertThat(sub(t, "complimentary")).isEqualTo("false");
        assertThat(sub(t, "trial_ends_at")).isNull();
        assertThat(sub(t, "period_end")).isNull();
        assertThat(sub(t, "next_billing_at")).isNull();
        assertThat(string("SELECT subscription_status FROM master.tenants WHERE id = ?", t)).isEqualTo("ACTIVE");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", t)).isEqualTo("FULL");
        assertThat(string("SELECT trial_ends_at::text FROM master.tenants WHERE id = ?", t)).isNull();
        assertThat(readOnly(t)).as("never read-only").isFalse();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ?", t)).as("no e-mail").isZero();
    }

    /** The entitlement read-only rule (plans.md 13 / TenantPlanState) on the tenant's projection, now and a year later. */
    private boolean readOnly(long t) {
        String trial = string("SELECT to_char(trial_ends_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') FROM master.tenants WHERE id = ?", t);
        var state = new com.example.perfume_budget.entitlement.TenantPlanState(t, 0,
                com.example.perfume_budget.platform.enums.SubscriptionStatus.valueOf(string("SELECT subscription_status FROM master.tenants WHERE id = ?", t)),
                trial == null ? null : java.time.Instant.parse(trial),
                com.example.perfume_budget.entitlement.AccessState.valueOf(string("SELECT access_state FROM master.tenants WHERE id = ?", t)),
                Boolean.parseBoolean(string("SELECT billing_managed::text FROM master.tenants WHERE id = ?", t)));
        java.time.Instant now = java.time.Instant.now();
        return state.readOnlyAt(now) || state.readOnlyAt(now.plus(java.time.Duration.ofDays(365)));
    }

    /**
     * PLAN-08d AC5 (review D-L1): a platform admin moves a signup that is not provisioned yet onto a paid plan without a trial.
     * Before provisioning the change records the plan only (no subscription row, no bridge), so provisioning applies the normal
     * rule in both billing modes: billing off ends LOCKED awaiting activation (never a read-only 0-day MANUAL trial), billing on
     * ends LOCKED awaiting the first payment (provisioning no longer finds a bridged MANUAL row).
     */
    @Test
    void dL1_aPlanChangeBeforeProvisioning_toAPaidPlanWithoutATrial_endsLocked_inBothBillingModes() throws Exception {
        exec("UPDATE master.plans SET trial_days = 0 WHERE id = 3");
        long price = scalar("SELECT monthly_price_pesewas FROM master.plans WHERE id = 3");
        assertThat(price).isPositive();
        // billing off: signed up, not verified yet (PENDING)
        setting("billingEnabled", false);
        Signup off = newSignup();
        String otp = signup(off);
        long t = tenantIdOf(off.slug());
        assertThat(changePlan(off.slug(), "{\"subscriptionStatus\":\"ACTIVE\"}").getStatus()).as("no status before provisioning").isEqualTo(400);
        MockHttpServletResponse moved = changePlan(off.slug(), "{\"planId\":3}");
        assertThat(moved.getStatus()).as(moved.getContentAsString()).isEqualTo(200);
        assertThat(scalar("SELECT plan_id FROM master.tenants WHERE id = ?", t)).isEqualTo(3);
        assertThat(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE tenant_id = ?", t)).as("the plan only, no row").isZero();
        assertThat(verifyOtp(off, otp).getStatus()).isEqualTo(202);
        awaitActive(off.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(t, "access_state")).isEqualTo("LOCKED");
        assertThat(sub(t, "billing_mode")).isEqualTo("MANUAL");
        assertThat(sub(t, "plan_id")).isEqualTo("3");
        assertThat(sub(t, "locked_price_pesewas")).isEqualTo(String.valueOf(price));
        assertThat(sub(t, "trial_ends_at")).isNull();
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", t)).isEqualTo("LOCKED");
        assertThat(readOnly(t)).as("locked, never read-only").isFalse();
        // billing on: the card step is open (the default plan's trial was offered), then the plan changes
        setting("billingEnabled", true);
        Signup on = newSignup();
        JsonNode v = signupAndVerify(on);
        String token = v.get("cardSetupToken").asText();
        long u = tenantIdOf(on.slug());
        assertThat(changePlan(on.slug(), "{\"planId\":3}").getStatus()).isEqualTo(200);
        assertThat(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE tenant_id = ?", u)).isZero();
        body(callback(checkout(on, token, FakeCard.SUCCESS), token));
        awaitActive(on.slug());
        assertThat(sub(u, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(u, "access_state")).isEqualTo("LOCKED");
        assertThat(sub(u, "billing_mode")).isEqualTo("PAYSTACK");
        assertThat(sub(u, "plan_id")).isEqualTo("3");
        assertThat(sub(u, "trial_ends_at")).isNull();
        assertThat(string("SELECT payload->>'reason' FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED' AND tenant_id = ?", u))
                .isEqualTo("NO_TRIAL_ON_PLAN");
        assertThat(scalar("SELECT count(*) FROM master.billing_trial_marks")).as("no trial started").isZero();
    }

    /** PLAN-08e L3 (Q11, PLAN-08d AC2): a free plan WITH a trial keeps the card step and today's trial (E1). */
    @Test
    void aFreePlanWithATrial_keepsTheCardStep_andItsTrial() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14, monthly_price_pesewas = 0 WHERE is_default_for_signup");
        publicPlanCache.evict();
        assertThat(body(call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(PUBLIC))).at("/data/cardRequired").asBoolean())
                .as("a free plan with a trial still asks for a card").isTrue();
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s);
        assertThat(v.get("cardSetupToken").asText()).as("the card step applies").startsWith("cst_");
        assertThat(v.at("/cardSetup/trialDays").asInt()).isEqualTo(14);
        String token = v.get("cardSetupToken").asText();
        body(callback(checkout(s, token, FakeCard.SUCCESS), token));
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("TRIALING");
        assertThat(sub(t, "billing_mode")).isEqualTo("PAYSTACK");
        assertThat(sub(t, "trial_ends_at")).isNotNull();
    }

    /**
     * PLAN-08e L1 (review of PR #90): the card step done on a paid plan, then the platform admin moves the signup to a free plan without
     * a trial before provisioning: the store is the free store of 7.13.1 (MANUAL, no period, no billing date), never a PAYSTACK row with
     * a period that the renewal job picks up every month.
     */
    @Test
    void cardStepDone_thenMovedToAFreePlanBeforeProvisioning_isTheFreeStore_neverPickedUpByTheRenewalJob() throws Exception {
        exec("UPDATE master.plans SET trial_days = 0, monthly_price_pesewas = 0 WHERE id = 3");
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s);
        String token = v.get("cardSetupToken").asText();
        long t = tenantIdOf(s.slug());
        String reference = checkout(s, token, FakeCard.SUCCESS);
        assertThat(changePlan(s.slug(), "{\"planId\":3}").getStatus()).isEqualTo(200);
        body(callback(reference, token));
        awaitActive(s.slug());
        assertFreeStore(t);
        assertThat(sub(t, "plan_id")).isEqualTo("3");
        long transitions = scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ?", t);
        round.runOnce(billingClock.now().plus(java.time.Duration.ofDays(40)));
        round.runOnce(billingClock.now().plus(java.time.Duration.ofDays(75)));
        assertFreeStore(t);
        assertThat(scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ?", t))
                .as("no renewal ever selects it").isEqualTo(transitions);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose <> 'CARD_VERIFY'", t)).isZero();
    }

    private MockHttpServletResponse changePlan(String slug, String json) throws Exception {
        return asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/platform/tenants/" + slug + "/plan")
                .contentType("application/json"), json);
    }

    /**
     * PLAN-08c AC1 (owner decision 2026-12-02): billing OFF, or the card step not applying (keys not verified), and a default plan
     * without a trial: the unpaid store is created LOCKED (E21 without an environment: a MANUAL row awaiting activation), never the
     * read-only manual store of the pre-billing rule; nothing is ever charged; no e-mail (billing is not running).
     */
    @Test
    void withoutTheCardStep_aDefaultPlanWithoutATrial_createsALockedStoreAwaitingActivation_neverReadOnly() throws Exception {
        exec("UPDATE master.plans SET trial_days = 0 WHERE is_default_for_signup");
        publicPlanCache.evict();
        setting("billingEnabled", false);
        Signup off = newSignup();
        assertThat(signupAndVerify(off).has("cardSetupToken")).as("billing off: no card step").isFalse();
        awaitActive(off.slug());
        setting("billingEnabled", true);
        assertThat(putCredentials("test", TEST_PK, TEST_SK).getStatus()).isEqualTo(200); // UNVERIFIED: the step does not apply
        Signup unverified = newSignup();
        assertThat(signupAndVerify(unverified).has("cardSetupToken")).isFalse();
        awaitActive(unverified.slug());
        for (Signup s : java.util.List.of(off, unverified)) {
            long t = tenantIdOf(s.slug());
            assertThat(sub(t, "lifecycle_status")).as(s.slug()).isEqualTo("AWAITING_PAYMENT");
            assertThat(sub(t, "access_state")).isEqualTo("LOCKED");
            assertThat(sub(t, "billing_mode")).isEqualTo("MANUAL");
            assertThat(sub(t, "payment_status")).isEqualTo("NONE");
            assertThat(sub(t, "environment")).isNull();
            assertThat(sub(t, "trial_ends_at")).isNull();
            assertThat(sub(t, "next_billing_at")).isNull();
            assertThat(sub(t, "locked_price_pesewas")).isEqualTo(String.valueOf(scalar("SELECT monthly_price_pesewas FROM master.plans WHERE is_default_for_signup")));
            assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", t)).isEqualTo("LOCKED");
            assertThat(string("SELECT subscription_status FROM master.tenants WHERE id = ?", t)).as("the projection of E21 (R10)").isEqualTo("PAST_DUE");
            assertThat(string("SELECT trial_ends_at::text FROM master.tenants WHERE id = ?", t)).as("no trial clock: never read-only").isNull();
            assertThat(scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ? AND event = 'AWAITING_PAYMENT_STARTED'", t)).isEqualTo(1);
            assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ?", t)).isZero();
        }
        assertThat(verifyCredentials("test").getStatus()).isEqualTo(200);
        round.runOnce(billingClock.now().plus(java.time.Duration.ofDays(40)));
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE purpose <> 'CARD_VERIFY'")).isZero();
        assertThat(sub(tenantIdOf(off.slug()), "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
    }

    /** PLAN-08c: a plan WITH a trial keeps the pre-billing trial rule without the card step; PLAN-08d: a free plan opens ACTIVE. */
    @Test
    void withoutTheCardStep_aPlanWithATrial_keepsThePreBillingTrialRule() throws Exception {
        setting("billingEnabled", false);
        Signup s = newSignup();
        signupAndVerify(s);
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("TRIALING");
        assertThat(sub(t, "billing_mode")).isEqualTo("MANUAL");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", t)).isEqualTo("FULL");
        // a free plan without a trial has nothing to pay: ACTIVE with full access (PLAN-08d), never locked or read-only
        exec("UPDATE master.plans SET trial_days = 0, monthly_price_pesewas = 0 WHERE is_default_for_signup");
        publicPlanCache.evict();
        Signup free = newSignup();
        signupAndVerify(free);
        awaitActive(free.slug());
        assertFreeStore(tenantIdOf(free.slug()));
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
