package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * PLAN-08h AC3 / AC4 (owner 2026-12-04, reverses O1; onboarding.md 3, billing.md 5): the plan and interval chosen at signup decide
 * the card step, the trial, the first charge, the pay-first lock, the free-plan rule, oneTrialPerCard and the console's Approve,
 * exactly as the default plan did. Prices always come from the server catalog (GROWTH: 39900 / month, 20 % annual discount ->
 * 383040 / year in the V51 seed).
 */
class SignupPlanChoiceIntegrationTest extends AbstractCardIntegrationTest {

    private static final AtomicInteger M = new AtomicInteger();

    @Autowired com.example.perfume_budget.platform.billing.card.TrialMarks marks;

    @BeforeEach
    void setUp() throws Exception {
        enableBilling();
    }

    private static long growthAnnual() {
        return scalar("SELECT round(monthly_price_pesewas * 12 * (100 - annual_discount_percent) / 100.0) FROM master.plans WHERE code = 'GROWTH'");
    }

    private static long growthMonthly() {
        return scalar("SELECT monthly_price_pesewas FROM master.plans WHERE code = 'GROWTH'");
    }

    /** POST /signup with a plan code and an interval (null = not sent); returns the known OTP. */
    private String signup(Signup s, String plan, String interval) throws Exception {
        String extra = (plan == null ? "" : ",\"plan\":\"" + plan + "\"") + (interval == null ? "" : ",\"interval\":\"" + interval + "\"");
        MockHttpServletResponse r = call(post(ONB + "/signup").with(ip("10.19." + M.incrementAndGet() % 250 + ".1")).contentType("application/json")
                .content("{\"slug\":\"" + s.slug() + "\",\"displayName\":\"Shop " + s.slug() + "\",\"ownerEmail\":\"" + s.email()
                        + "\",\"ownerFullName\":\"Owner\",\"password\":\"" + PASSWORD + "\"" + extra + "}"));
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(201);
        return knownOtp(s.slug());
    }

    private JsonNode signupAndVerify(Signup s, String plan, String interval) throws Exception {
        MockHttpServletResponse r = verifyOtp(s, signup(s, plan, interval));
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        return body(r).get("data");
    }

    private void completeCard(Signup s, JsonNode v) throws Exception {
        String token = v.get("cardSetupToken").asText();
        MockHttpServletResponse cb = callback(checkout(s, token, FakeCard.SUCCESS), token);
        assertThat(cb.getStatus()).as(cb.getContentAsString()).isEqualTo(200);
        awaitActive(s.slug());
    }

    @Test
    void aChosenPlanAndAnnualInterval_drivesTheCardStep_theTrial_andTheFirstChargeAtTheTrialEnd() throws Exception {
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s, "growth", "annual");
        assertThat(v.at("/cardSetup/plan/code").asText()).isEqualTo("GROWTH");
        assertThat(v.at("/cardSetup/interval").asText()).isEqualTo("ANNUAL");
        assertThat(v.at("/cardSetup/firstChargePesewas").asLong()).as("the annual price from the catalog").isEqualTo(growthAnnual());
        assertThat(v.at("/cardSetup/trialDays").asInt()).isEqualTo(scalar("SELECT trial_days FROM master.plans WHERE code = 'GROWTH'"));
        assertThat(v.at("/cardSetup/firstPaymentRequired").asBoolean()).isFalse();
        assertThat(new com.example.perfume_budget.contract.BillingDocExamples().validate("OnboardingCardEnvelope",
                JSON.readTree("{\"description\":\"x\",\"data\":" + v + "}"))).isEmpty();
        completeCard(s, v);
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("TRIALING");
        assertThat(sub(t, "billing_interval")).isEqualTo("ANNUAL");
        assertThat(sub(t, "plan_id")).isEqualTo(String.valueOf(scalar("SELECT id FROM master.plans WHERE code = 'GROWTH'")));
        assertThat(sub(t, "locked_price_pesewas")).isEqualTo(String.valueOf(growthAnnual()));
        assertThat(sub(t, "next_billing_at")).isEqualTo(sub(t, "trial_ends_at"));
        // the first charge at the trial end is the annual price and buys one year
        long trialEndEpoch = scalar("SELECT extract(epoch FROM trial_ends_at)::bigint FROM master.tenant_subscriptions WHERE tenant_id = ?", t);
        round.runOnce(Instant.ofEpochSecond(trialEndEpoch).plusSeconds(1));
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments WHERE tenant_id = ? AND purpose <> 'CARD_VERIFY'", t)).isEqualTo(growthAnnual());
        long days = scalar("SELECT round(extract(epoch FROM (period_end - period_start)) / 86400) FROM master.billing_payments WHERE tenant_id = ? AND purpose <> 'CARD_VERIFY'", t);
        assertThat(days).as("one year").isBetween(365L, 366L);
    }

    @Test
    void aChosenPlanWithoutATrial_paysFirst_atTheChosenIntervalsPrice() throws Exception {
        exec("UPDATE master.plans SET trial_days = 0 WHERE code = 'GROWTH'");
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s, "GROWTH", "ANNUAL");
        assertThat(v.at("/cardSetup/trialDays").asInt()).isZero();
        assertThat(v.at("/cardSetup/firstPaymentRequired").asBoolean()).isTrue();
        assertThat(v.at("/cardSetup/firstChargePesewas").asLong()).isEqualTo(growthAnnual());
        completeCard(s, v);
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(t, "billing_interval")).isEqualTo("ANNUAL");
        assertThat(sub(t, "locked_price_pesewas")).isEqualTo(String.valueOf(growthAnnual()));
        assertThat(string("SELECT payload->>'reason' FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED' AND tenant_id = ?", t))
                .isEqualTo("NO_TRIAL_ON_PLAN");
        // the default plan (STARTER, 14 days) still has its trial: the chosen plan decided, not the default
        Signup d = newSignup();
        assertThat(signupAndVerify(d, null, null).at("/cardSetup/trialDays").asInt()).isPositive();
    }

    @Test
    void oneTrialPerCard_appliesToTheChosenPlan_monthlyByDefault() throws Exception {
        Signup s = newSignup();
        marks.mark(BillingEnvironment.TEST, hasher.email(BillingEnvironment.TEST, s.email()), null);
        JsonNode v = signupAndVerify(s, "GROWTH", null);
        assertThat(v.at("/cardSetup/interval").asText()).isEqualTo("MONTHLY");
        assertThat(v.at("/cardSetup/trialEligible").asBoolean()).isFalse();
        assertThat(v.at("/cardSetup/firstChargePesewas").asLong()).isEqualTo(growthMonthly());
        completeCard(s, v);
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(t, "locked_price_pesewas")).isEqualTo(String.valueOf(growthMonthly()));
        assertThat(string("SELECT payload->>'reason' FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED' AND tenant_id = ?", t))
                .isEqualTo("TRIAL_ALREADY_USED");
    }

    @Test
    void aChosenFreePlanWithoutATrial_hasNoCardStep_andOpensAtOnce_annualOrNot() throws Exception {
        exec("INSERT INTO master.plans (code, name, monthly_price_pesewas, annual_discount_percent, currency, trial_days, transaction_fee_bps, "
                + "is_public, is_default_for_signup, highlighted, marketing_bullets, sort_order, active, version, updated_at) VALUES "
                + "('TRY_OUT','Try out',0,0,'GHS',0,0,true,false,false,'[]'::jsonb,5,true,0,now())");
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s, "TRY_OUT", "ANNUAL");
        assertThat(v.has("cardSetup")).as("nothing to pay: no card step").isFalse();
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(sub(t, "access_state")).isEqualTo("FULL");
        assertThat(sub(t, "billing_mode")).isEqualTo("MANUAL");
        assertThat(sub(t, "locked_price_pesewas")).isEqualTo("0");
        assertThat(sub(t, "billing_interval")).isEqualTo("ANNUAL");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", t)).isZero();
    }

    @Test
    void withoutTheCardStep_aChosenNoTrialPlan_isLockedAtTheChosenIntervalsPrice_billingOff_noMail() throws Exception {
        exec("UPDATE master.plans SET trial_days = 0 WHERE code = 'GROWTH'");
        setting("billingEnabled", false);
        Signup s = newSignup();
        assertThat(signupAndVerify(s, "GROWTH", "ANNUAL").has("cardSetupToken")).isFalse();
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(t, "billing_mode")).isEqualTo("MANUAL");
        assertThat(sub(t, "billing_interval")).isEqualTo("ANNUAL");
        assertThat(sub(t, "locked_price_pesewas")).isEqualTo(String.valueOf(growthAnnual()));
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ?", t)).as("billing off: not payable now, no mail").isZero();
    }

    @Test
    void withoutTheCardStep_aChosenPlanWithATrial_isAManualTrialOnThatPlanAndInterval_aCardThenLocksTheIntervalsPrice() throws Exception {
        setting("cardRequiredAtSignup", false);
        Signup s = newSignup();
        assertThat(signupAndVerify(s, "GROWTH", "ANNUAL").has("cardSetupToken")).isFalse();
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("TRIALING");
        assertThat(sub(t, "billing_mode")).isEqualTo("MANUAL");
        assertThat(sub(t, "billing_interval")).isEqualTo("ANNUAL");
        assertThat(sub(t, "locked_price_pesewas")).as("a MANUAL trial follows the catalog").isNull();
    }

    /**
     * PLAN-08h + PLAN-08g: a signup whose card step expired, approved in the console, is provisioned on the CHOSEN plan and interval
     * as a MANUAL store awaiting its first payment; billing on with verified keys makes it payable now, so FIRST_PAYMENT_REQUIRED is
     * queued once (reason NO_TRIAL_ON_PLAN, the locked annual price). With billing off the same approve sends nothing.
     */
    @Test
    void consoleApproveOfAnExpiredCardStep_usesTheChosenPlanAndInterval_andMailsWhenPayableNow() throws Exception {
        exec("UPDATE master.plans SET trial_days = 0 WHERE code = 'GROWTH'");
        Signup s = newSignup();
        JsonNode v = signupAndVerify(s, "GROWTH", "ANNUAL");
        assertThat(v.get("phase").asText()).isEqualTo("AWAITING_CARD");
        exec("UPDATE master.billing_card_setups SET token_expires_at = now() - interval '1 hour' WHERE tenant_id = (SELECT id FROM master.tenants WHERE slug = ?)", s.slug());
        MockHttpServletResponse approved = asAdmin(post("/api/v1/platform/tenants/" + s.slug() + "/approve"), null);
        assertThat(approved.getStatus()).as(approved.getContentAsString()).isIn(200, 202);
        awaitActive(s.slug());
        long t = tenantIdOf(s.slug());
        assertThat(sub(t, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(t, "billing_mode")).isEqualTo("MANUAL");
        assertThat(sub(t, "billing_interval")).isEqualTo("ANNUAL");
        assertThat(sub(t, "locked_price_pesewas")).isEqualTo(String.valueOf(growthAnnual()));
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED' AND tenant_id = ?", t)).isEqualTo(1);
        assertThat(string("SELECT payload->>'reason' FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED' AND tenant_id = ?", t))
                .isEqualTo("NO_TRIAL_ON_PLAN");
        assertThat(string("SELECT payload->>'planName' FROM master.billing_outbox WHERE kind = 'FIRST_PAYMENT_REQUIRED' AND tenant_id = ?", t))
                .isEqualTo("Growth");

        Signup off = newSignup();
        JsonNode v2 = signupAndVerify(off, "GROWTH", null);
        assertThat(v2.get("phase").asText()).isEqualTo("AWAITING_CARD");
        setting("billingEnabled", false);
        MockHttpServletResponse approvedOff = asAdmin(post("/api/v1/platform/tenants/" + off.slug() + "/approve"), null);
        assertThat(approvedOff.getStatus()).as(approvedOff.getContentAsString()).isIn(200, 202);
        awaitActive(off.slug());
        long t2 = tenantIdOf(off.slug());
        assertThat(sub(t2, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(t2, "billing_interval")).isEqualTo("MONTHLY");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ?", t2)).as("billing off: no mail").isZero();
    }
}
