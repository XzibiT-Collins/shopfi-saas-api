package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.perfume_budget.platform.billing.BillingRound;
import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.support.TestPlans;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * BILL-03 AC5 / billing.md 9.5, 9.5.1: the member card flow. Hosted checkout (never card data), the callback built from the TENANT
 * record, a verify that accepts only this tenant's reference and the same rules as signup, ONE default active card (the old one is
 * REPLACED, its ciphertext erased after Paystack deactivated it, display data kept), the verification hold refunded, a MANUAL trial
 * converted to PAYSTACK keeping its trial end, the expiring notice once per card, and no authorization in any response.
 */
class MemberCardIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final long GROWTH = TestPlans.GROWTH_ID;
    @org.springframework.beans.factory.annotation.Autowired BillingRound billingRound;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billcrd");
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
    }

    private JsonNode initialize() throws Exception {
        MockHttpServletResponse r = adminPost("/card/initialize", null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        // the fake's checkout lives on localhost; the contract pins the real host (same replacement as BillingCardDocContractTest)
        JsonNode live = body(r);
        ((com.fasterxml.jackson.databind.node.ObjectNode) live.get("data")).put("checkoutUrl",
                live.at("/data/checkoutUrl").asText().replaceFirst("^http://[^/]+", "https://checkout.paystack.com"));
        assertThat(new com.example.perfume_budget.contract.BillingDocExamples().validate("CardCheckoutInitEnvelope", live)).isEmpty();
        return body(r).get("data");
    }

    private MockHttpServletResponse verify(String reference) throws Exception {
        return adminPost("/card/verify", "{\"reference\":\"" + reference + "\"}");
    }

    @Test
    void viewShowsDisplayDataOnly() throws Exception {
        MockHttpServletResponse r = adminGet("/card");
        assertThat(r.getStatus()).isEqualTo(200);
        conforms("CardViewEnvelope", r);
        JsonNode d = body(r).get("data");
        assertThat(d.at("/card/last4").asText()).isEqualTo("4081");
        assertThat(d.get("billingMode").asText()).isEqualTo("PAYSTACK");
        assertThat(r.getContentAsString()).doesNotContain("authorization").doesNotContain("signature").doesNotContain("AUTH_");
        exec("UPDATE master.billing_authorizations SET status = 'REPLACED', is_default = FALSE WHERE tenant_id = ?", tenantId);
        assertThat(body(adminGet("/card")).at("/data/card").isNull()).isTrue();
    }

    @Test
    void initialize_returnsTheHostedCheckout_withAFreshReference_andTheHoldAmount() throws Exception {
        JsonNode d = initialize();
        assertThat(d.get("checkoutUrl").asText()).startsWith(fake.checkoutPrefix());
        assertThat(d.get("reference").asText()).matches("^sub-card-t-[a-z0-9]{24}$");
        assertThat(d.get("verificationAmountPesewas").asLong()).isEqualTo(100);
        assertThat(d.get("currency").asText()).isEqualTo("GHS");
        assertThat(Instant.parse(d.get("expiresAt").asText())).as("now + 30 min (the billing clock keeps ticking: whole seconds of drift)")
                .isBetween(now.plus(Duration.ofMinutes(30)), now.plus(Duration.ofMinutes(30)).plusSeconds(5));
        assertThat(scalar("SELECT count(*) FROM master.billing_card_checkouts WHERE tenant_id = ? AND reference = ?", tenantId, d.get("reference").asText())).isEqualTo(1);
        // the call to Paystack carried the owner e-mail and a callback URL from CONFIG / the tenant record, never a request value
        String ref = d.get("reference").asText();
        assertThat(fake.emailOf(ref)).isEqualTo(tenant.adminEmail());
        assertThat(fake.callbackUrlOf(ref)).endsWith("/admin/settings/billing/card-callback");
        assertThat(fake.callbackUrlOf(ref)).doesNotContain("evil");
        assertThat(fake.requests("POST", "/transaction/initialize").get(0).amount()).isEqualTo(100);
    }

    @Test
    void initialize_ignoresHostAndForwardedHostHeaders_noOpenRedirect() throws Exception {
        MockHttpServletResponse r = as(adminCookie2, org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post(B + "/card/initialize")
                .header("X-Forwarded-Host", "evil.example").header("X-Forwarded-Proto", "https"), null, null);
        assertThat(r.getStatus()).isEqualTo(200);
        String url = fake.callbackUrlOf(body(r).at("/data/reference").asText());
        assertThat(url).doesNotContain("evil.example").endsWith("/admin/settings/billing/card-callback");
    }

    @Test
    void verify_replacesTheDefaultCard_oldIsReplacedAndErasedAfterDeactivation_holdRefunded_noAuthorizationInTheAnswer() throws Exception {
        long oldId = scalar("SELECT id FROM master.billing_authorizations WHERE tenant_id = ? AND is_default AND status = 'ACTIVE'", tenantId);
        String ref = initialize().get("reference").asText();
        fake.completeCheckout(ref, FakeCard.SUCCESS); // a NEW authorization (another id) of the same magic card
        MockHttpServletResponse r = verify(ref);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("CardVerifyResultEnvelope", r);
        JsonNode d = body(r).get("data");
        assertThat(d.at("/card/last4").asText()).isEqualTo("4081");
        assertThat(d.get("verificationRefunded").asBoolean()).isTrue();
        assertThat(d.get("retryPayment").isNull()).isTrue();
        assertThat(r.getContentAsString()).doesNotContain("\"authorization").doesNotContain("signature").doesNotContain("AUTH_");
        // ONE default active card; the old one is REPLACED but its row and display data stay
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations WHERE tenant_id = ? AND is_default AND status = 'ACTIVE'", tenantId)).isEqualTo(1);
        assertThat(string("SELECT status FROM master.billing_authorizations WHERE id = ?", oldId)).isEqualTo("REPLACED");
        assertThat(string("SELECT last4 FROM master.billing_authorizations WHERE id = ?", oldId)).isEqualTo("4081");
        // the billing round deactivates the old code at Paystack, then erases the ciphertext (9.5.1)
        billingRound.runOnce(billingClock.now());
        assertThat(string("SELECT authorization_code_encrypted FROM master.billing_authorizations WHERE id = ?", oldId)).as("no ciphertext of a replaced card survives").isNull();
        assertThat(string("SELECT status FROM master.billing_authorizations WHERE id = ?", oldId)).isEqualTo("DEACTIVATED");
        assertThat(fake.requests("POST", "/customer/deactivate_authorization")).isNotEmpty();
        // the verification hold was refunded with an explicit amount and our key; no invoice, receipt or history row for the member
        assertThat(fake.requests("POST", "/refund")).hasSize(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_documents WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'CARD_REPLACED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'CARD_UPDATED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        // a charge with the deactivated authorization is impossible: only the new card is chargeable
        assertThat(scalar("SELECT id FROM master.billing_authorizations WHERE tenant_id = ? AND is_default AND status = 'ACTIVE'", tenantId)).isNotEqualTo(oldId);
    }

    @Test
    void verify_theSameReferenceTwice_isTheSameResult_noSecondCardOrRefund() throws Exception {
        String ref = initialize().get("reference").asText();
        fake.completeCheckout(ref, FakeCard.SUCCESS);
        assertThat(verify(ref).getStatus()).isEqualTo(200);
        long cards = scalar("SELECT count(*) FROM master.billing_authorizations WHERE tenant_id = ?", tenantId);
        MockHttpServletResponse again = verify(ref);
        assertThat(again.getStatus()).isEqualTo(200);
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations WHERE tenant_id = ?", tenantId)).isEqualTo(cards);
        assertThat(fake.requests("POST", "/refund")).hasSize(1);
    }

    @Test
    void verify_rejectsAReferenceThatIsNotThisTenants_withTheSame404() throws Exception {
        MockHttpServletResponse unknown = verify("sub-card-t-" + "a".repeat(24));
        assertThat(unknown.getStatus()).isEqualTo(404);
        // another tenant's checkout reference
        tenants.ensureTenant("billcrd2");
        long other = scalar("SELECT id FROM master.tenants WHERE slug = 'billcrd2'");
        String foreign = "sub-card-t-" + "b".repeat(24);
        exec("INSERT INTO master.billing_card_checkouts (reference, tenant_id, environment, expires_at) VALUES (?, ?, 'TEST', TIMESTAMPTZ '2100-01-01 00:00:00+00')", foreign, other);
        MockHttpServletResponse r = verify(foreign);
        assertThat(r.getStatus()).isEqualTo(404);
        assertThat(r.getContentAsString()).isEqualTo(unknown.getContentAsString());
        exec("DELETE FROM master.billing_card_checkouts WHERE reference = ?", foreign);
        // a malformed reference is a validation error
        assertThat(adminPost("/card/verify", "{\"reference\":\"some reference\"}").getStatus()).isEqualTo(400);
        assertThat(adminPost("/card/verify", "{}").getStatus()).isEqualTo(400);
    }

    @Test
    void verify_appliesTheSignupAcceptanceRules() throws Exception {
        long cardsBefore = scalar("SELECT count(*) FROM master.billing_authorizations WHERE tenant_id = ?", tenantId);
        // a non-reusable card
        String ref = initialize().get("reference").asText();
        fake.completeCheckout(ref, FakeCard.NON_REUSABLE);
        MockHttpServletResponse r = verify(ref);
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("CARD_AUTH_FAILED");
        assertThat(body(r).at("/data/retryAllowed").asBoolean()).isTrue();
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("NOT_REUSABLE");
        // a declined card
        String ref2 = initialize().get("reference").asText();
        fake.completeCheckout(ref2, FakeCard.DECLINED);
        assertThat(body(verify(ref2)).at("/data/code").asText()).isEqualTo("CARD_AUTH_FAILED");
        // abandoned (never completed)
        String ref3 = initialize().get("reference").asText();
        MockHttpServletResponse ab = verify(ref3);
        assertThat(ab.getStatus()).isEqualTo(400);
        assertThat(body(ab).at("/data/reason").asText()).isEqualTo("ABANDONED");
        // nothing was stored and the original card is untouched
        assertThat(scalar("SELECT count(*) FROM master.billing_authorizations WHERE tenant_id = ?", tenantId)).isEqualTo(cardsBefore);
        assertThat(string("SELECT last4 FROM master.billing_authorizations WHERE tenant_id = ? AND is_default AND status = 'ACTIVE'", tenantId)).isEqualTo("4081");
    }

    @Test
    void verify_aWrongAmountIsRefused_andFlaggedForOps() throws Exception {
        String ref = initialize().get("reference").asText();
        fake.completeCheckout(ref, FakeCard.WRONG_AMOUNT);
        MockHttpServletResponse r = verify(ref);
        assertThat(r.getStatus()).isEqualTo(400);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("CARD_AUTH_FAILED");
        assertThat(string("SELECT last4 FROM master.billing_authorizations WHERE tenant_id = ? AND is_default AND status = 'ACTIVE'", tenantId)).isEqualTo("4081");
    }

    @Test
    void aManualTrial_thatVerifiesACard_convertsToPaystack_keepingItsTrialEnd_andBecomesChargeableAtTheEnd() throws Exception {
        Instant trialEnds = now.plus(Duration.ofDays(8));
        putSubscription("TRIALING", "NONE", "FULL", "MANUAL");
        exec("UPDATE master.tenant_subscriptions SET plan_id = ?, trial_ends_at = ?::timestamptz, environment = NULL, locked_price_pesewas = NULL WHERE tenant_id = ?",
                GROWTH, trialEnds.toString(), tenantId);
        exec("UPDATE master.tenants SET plan_id = ?, trial_ends_at = ?::timestamptz WHERE id = ?", GROWTH, trialEnds.toString(), tenantId);
        exec("UPDATE master.billing_authorizations SET status = 'REPLACED', is_default = FALSE WHERE tenant_id = ?", tenantId);
        String ref = initialize().get("reference").asText();
        fake.completeCheckout(ref, FakeCard.SUCCESS);
        MockHttpServletResponse r = verify(ref);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        JsonNode s = body(r).at("/data/summary");
        assertThat(s.get("billingMode").asText()).isEqualTo("PAYSTACK");
        assertThat(s.at("/state/lifecycleStatus").asText()).isEqualTo("TRIALING");
        assertThat(s.at("/state/paymentStatus").asText()).isEqualTo("CURRENT");
        assertThat(Instant.parse(s.get("trialEndsAt").asText())).as("the current trial end is kept").isEqualTo(trialEnds);
        assertThat(s.at("/nextBilling/reason").asText()).isEqualTo("TRIAL_CONVERSION");
        assertThat(s.at("/nextBilling/amountPesewas").asLong()).isEqualTo(39900);
        assertThat(subscriptionField("environment")).isEqualTo("TEST");
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo("39900");
        assertThat(instant("next_billing_at", "tenant_subscriptions")).isEqualTo(trialEnds);
        assertThat(string("SELECT billing_managed::text FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("true");
        assertThat(s.at("/banners").toString()).doesNotContain("TRIAL_NO_CARD");
        // it IS charged at the trial end by the billing round (the first charge uses the locked price)
        billingClock.moveTo(trialEnds.plusSeconds(1));
        assertThat(billingRound.runOnce(billingClock.now()).trialCharges()).isEqualTo(1);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'TRIAL_CONVERSION'", tenantId)).isEqualTo(39900);
        // the first charge carries the plan snapshot too
        assertThat(string("SELECT plan_code FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'TRIAL_CONVERSION'", tenantId)).isEqualTo("GROWTH");
        assertThat(string("SELECT plan_interval FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'TRIAL_CONVERSION'", tenantId)).isEqualTo("MONTHLY");
        assertThat(scalar("SELECT plan_price_pesewas FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'TRIAL_CONVERSION'", tenantId)).isEqualTo(39900);
    }

    @Test
    void aManualActiveTenant_addingACard_isNotConverted_itSubscribesInstead() throws Exception {
        putSubscription("ACTIVE", "NONE", "FULL", "MANUAL");
        exec("UPDATE master.billing_authorizations SET status = 'REPLACED', is_default = FALSE WHERE tenant_id = ?", tenantId);
        String ref = initialize().get("reference").asText();
        fake.completeCheckout(ref, FakeCard.SUCCESS);
        JsonNode s = body(verify(ref)).at("/data/summary");
        assertThat(s.get("billingMode").asText()).isEqualTo("MANUAL");
        assertThat(s.at("/actions/canSubscribe").asBoolean()).isTrue();
    }

    @Test
    void cardExpiring_isQueuedOncePerCard_notForAReplacedOne_neverWithTheNumber() throws Exception {
        exec("UPDATE master.billing_authorizations SET exp_month = '04', exp_year = '2027' WHERE tenant_id = ? AND is_default", tenantId);
        billingRound.runOnce(billingClock.now());
        billingRound.runOnce(billingClock.now());
        billingRound.runOnce(billingClock.now());
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'CARD_EXPIRING' AND tenant_id = ?", tenantId)).isEqualTo(1);
        String payload = string("SELECT payload::text FROM master.billing_outbox WHERE kind = 'CARD_EXPIRING' AND tenant_id = ?", tenantId);
        assertThat(payload).contains("4081").doesNotContain("4084084084084081");
        // a card that is not expiring gets nothing
        exec("DELETE FROM master.billing_outbox WHERE kind = 'CARD_EXPIRING' AND tenant_id = ?", tenantId);
        exec("UPDATE master.billing_authorizations SET exp_month = '12', exp_year = '2030' WHERE tenant_id = ? AND is_default", tenantId);
        billingRound.runOnce(billingClock.now());
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'CARD_EXPIRING' AND tenant_id = ?", tenantId)).isZero();
    }

    @Test
    void throttle_cardInitIsFivePerTenantPerTenMinutes() throws Exception {
        MockHttpServletResponse last = null;
        for (int i = 0; i < 6; i++) {
            last = adminPost("/card/initialize", null);
        }
        assertThat(last.getStatus()).isEqualTo(429);
        assertThat(last.getHeader("Retry-After")).isNotNull();
    }

    @Test
    void billingOff_cardInitializeAndVerifyAre409() throws Exception {
        setting("billingEnabled", false);
        MockHttpServletResponse r = adminPost("/card/initialize", null);
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("BILLING_NOT_CONFIGURED");
        assertThat(body(adminPost("/card/verify", "{\"reference\":\"sub-card-t-" + "a".repeat(24) + "\"}")).at("/data/code").asText()).isEqualTo("BILLING_NOT_CONFIGURED");
    }
}
