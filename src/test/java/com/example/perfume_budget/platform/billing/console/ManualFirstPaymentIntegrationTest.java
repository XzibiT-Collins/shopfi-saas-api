package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.entitlement.EntitlementCache;
import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.example.perfume_budget.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * PLAN-08g (owner request 2026-12-03, billing.md 7.13.3): a MANUAL store awaiting its first payment (created without the card step:
 * billing off at provisioning, cardRequiredAtSignup off, or a signup whose card step expired and was approved in the console) is paid by
 * its owner as soon as billing is on and the keys are verified: card endpoints, then {@code POST /first-payment} at the row's LOCKED
 * price. E19 converts the row to PAYSTACK in the active environment under the row lock, in the same transaction as the payment row and
 * E22; a decline keeps the lock; Activate and the payment race cleanly (whichever comes first wins); nothing crosses tenants.
 */
class ManualFirstPaymentIntegrationTest extends AbstractConsoleIntegrationTest {

    static final long LOCK = 39900;
    static final String ADMIN_ROUTE = "/api/v1/admin/front-desk/users";

    @Autowired EntitlementCache entitlementCache;

    TestTenant other;
    long otherId;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billmanfp");
        other = tenants.ensureTenant("billmanfpb");
        otherId = tenantIdOf("billmanfpb");
    }

    @AfterEach
    void reset() {
        exec("UPDATE master.billing_paystack_credentials SET status = 'VERIFIED', failure_code = NULL WHERE environment = 'TEST'");
        for (long t : new long[]{tenantId, otherId}) {
            exec("UPDATE master.tenants SET access_state = 'FULL', subscription_status = 'TRIALING', billing_managed = FALSE WHERE id = ?", t);
            exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", t);
            entitlementCache.evictTenant(t);
        }
    }

    /** The row E21 writes without the card step (PLAN-08c): MANUAL, no environment, payment NONE, the locked Growth monthly price. */
    void putAwaitingManual(long t) {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", t);
        exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, billing_interval, lifecycle_status, payment_status, access_state, "
                + "billing_mode, locked_price_pesewas) VALUES (?, ?, 'MONTHLY', 'AWAITING_PAYMENT', 'NONE', 'LOCKED', 'MANUAL', ?)", t, GROWTH, LOCK);
        exec("UPDATE master.tenants SET plan_id = ?, subscription_status = 'PAST_DUE', access_state = 'LOCKED', billing_managed = FALSE, "
                + "trial_ends_at = NULL WHERE id = ?", GROWTH, t);
        entitlementCache.evictTenant(t);
    }

    MockHttpServletResponse pay(String key) throws Exception {
        return adminPost("/first-payment", null, key);
    }

    String sb(int generation, int attempt) {
        return "sub-t-" + tenantId + "-sb-" + generation + "-" + attempt;
    }

    long trialMarks() {
        return scalar("SELECT count(*) FROM master.billing_trial_marks");
    }

    @Test
    void addCardThenPay_chargesTheLockedPrice_convertsToPaystack_opensTheStore_noTrialMark_noRetroactiveMail() throws Exception {
        putAwaitingManual(tenantId);
        // the card stored by the harness is replaced through the member card endpoints, as a MANUAL owner would add one
        exec("UPDATE master.billing_authorizations SET status = 'DEACTIVATED', authorization_code_encrypted = NULL, signature_hmac = NULL WHERE tenant_id = ?", tenantId);
        JsonNode before = summary();
        assertThat(before.at("/actions/lockReason").asText()).isEqualTo("PAYMENT_REQUIRED");
        assertThat(before.at("/actions/canMakeFirstPayment").asBoolean()).as("no card yet").isFalse();
        assertThat(before.at("/actions/canUpdateCard").asBoolean()).as("Add card and pay").isTrue();
        MockHttpServletResponse noCard = pay(idem());
        assertThat(noCard.getStatus()).isEqualTo(409);
        assertThat(body(noCard).at("/data/code").asText()).isEqualTo("CARD_REQUIRED");
        assertThat(subscriptionField("billing_mode")).as("a refusal converts nothing").isEqualTo("MANUAL");
        assertThat(subscriptionField("environment")).isNull();
        int v0 = subVersion();
        MockHttpServletResponse init = adminPost("/card/initialize", null);
        assertThat(init.getStatus()).as(init.getContentAsString()).isEqualTo(200);
        String reference = body(init).at("/data/reference").asText();
        fake.completeCheckout(reference, FakeCard.SUCCESS);
        MockHttpServletResponse verify = adminPost("/card/verify", "{\"reference\":\"" + reference + "\"}");
        assertThat(verify.getStatus()).as(verify.getContentAsString()).isEqualTo(200);
        assertThat(subscriptionField("billing_mode")).as("a card alone converts nothing").isEqualTo("MANUAL");
        assertThat(subVersion()).isEqualTo(v0);
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).as("a card is not a payment").isEmpty();
        assertThat(summary().at("/actions/canMakeFirstPayment").asBoolean()).isTrue();
        // the catalog price moves: the LOCKED price is charged
        exec("UPDATE master.plans SET monthly_price_pesewas = 59900 WHERE id = ?", GROWTH);
        publicPlanCache.evict();
        long marks = trialMarks();
        MockHttpServletResponse r = pay(idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("SubscribeResultEnvelope", r);
        assertThat(body(r).at("/data/outcome").asText()).isEqualTo("APPLIED");
        assertThat(body(r).at("/data/payment/amountPesewas").asLong()).isEqualTo(LOCK);
        assertThat(body(r).at("/data/payment/reference").asText()).isEqualTo(sb(1, 1));
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", sb(1, 1))).isEqualTo(LOCK);
        assertThat(string("SELECT environment FROM master.billing_payments WHERE reference = ?", sb(1, 1))).isEqualTo("TEST");
        assertThat(subscriptionField("billing_mode")).isEqualTo("PAYSTACK");
        assertThat(subscriptionField("environment")).isEqualTo("TEST");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo(String.valueOf(LOCK));
        assertThat(subscriptionField("trial_ends_at")).isNull();
        assertThat(string("SELECT billing_managed::text FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("true");
        assertThat(instant("period_start", "tenant_subscriptions")).isBetween(now, now.plusSeconds(5));
        assertThat(instant("period_end", "tenant_subscriptions"))
                .isEqualTo(instant("period_start", "tenant_subscriptions").atZone(ZoneOffset.UTC).plusMonths(1).toInstant());
        assertThat(trialMarks()).as("a first payment writes no trial mark").isEqualTo(marks);
        assertThat(as(adminCookie2, get(ADMIN_ROUTE), null, null).getStatus()).isEqualTo(200);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'FIRST_PAYMENT_REQUIRED'", tenantId))
                .as("nothing retroactive: a store locked before the release gets no e-mail").isZero();
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
        MockHttpServletResponse again = pay(idem());
        assertThat(again.getStatus()).isEqualTo(409);
        assertThat(body(again).at("/data/reason").asText()).isEqualTo("NOTHING_DUE");
    }

    @Test
    void aDecline_keepsTheLock_theRowStaysPayable_andTheSameKeyNeverChargesTwice() throws Exception {
        putAwaitingManual(tenantId);
        fake.script("sub-t-" + tenantId + "-sb", FakeOutcome.DECLINED);
        String key = idem();
        MockHttpServletResponse r = pay(key);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(409);
        conforms("PaymentFailedEnvelope", r);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(subscriptionField("access_state")).isEqualTo("LOCKED");
        assertThat(subscriptionField("grace_started_at")).isNull();
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo(String.valueOf(LOCK));
        assertThat(pay(key).getContentAsString()).as("replayed").isEqualTo(r.getContentAsString());
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
        JsonNode s = summary();
        assertThat(s.at("/actions/lockReason").asText()).isEqualTo("PAYMENT_REQUIRED");
        assertThat(s.at("/actions/canMakeFirstPayment").asBoolean()).isTrue();
        MockHttpServletResponse ok = pay(idem());
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
        assertThat(body(ok).at("/data/payment/reference").asText()).isEqualTo(sb(1, 2));
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    @Test
    void aPendingPayment_is202_aSecondPayIs409_andTheConsoleActivateIsRefusedWithPaymentPending_staleVersionConflicts() throws Exception {
        putAwaitingManual(tenantId);
        int consoleVersion = subVersion(); // what an open console page holds
        fake.script("sub-t-" + tenantId + "-sb", FakeOutcome.DELAYED);
        fake.delayedSeconds(3600);
        MockHttpServletResponse r = pay(idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        assertThat(body(r).at("/data/outcome").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(subscriptionField("payment_status")).isEqualTo("PENDING");
        assertThat(subscriptionField("billing_mode")).isEqualTo("PAYSTACK");
        MockHttpServletResponse second = pay(idem());
        assertThat(second.getStatus()).isEqualTo(409);
        assertThat(body(second).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        // the stale console page: version conflict, nothing written
        MockHttpServletResponse stale = cPost("/subscriptions/" + slug + "/actions",
                "{\"action\":\"ACTIVATE\",\"reason\":\"Open it\",\"expectedVersion\":" + consoleVersion + "}", idem());
        assertThat(stale.getStatus()).as(stale.getContentAsString()).isEqualTo(409);
        assertThat(body(stale).at("/data/code").asText()).isEqualTo("SUBSCRIPTION_VERSION_CONFLICT");
        // a fresh console page: the payment in flight wins
        MockHttpServletResponse activate = act("ACTIVATE", null);
        assertThat(activate.getStatus()).as(activate.getContentAsString()).isEqualTo(409);
        assertThat(body(activate).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(subscriptionField("access_state")).isEqualTo("LOCKED");
        assertThat(audit("ADMIN_ACTIVATED")).isZero();
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
    }

    @Test
    void activateFirst_wins_thenTheMemberHasNothingToPay_andNothingIsCharged() throws Exception {
        putAwaitingManual(tenantId);
        MockHttpServletResponse activate = act("ACTIVATE", null);
        assertThat(activate.getStatus()).as(activate.getContentAsString()).isEqualTo(200);
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
        MockHttpServletResponse r = pay(idem());
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("NOTHING_DUE");
        assertThat(subscriptionField("billing_mode")).as("never converted").isEqualTo("MANUAL");
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
    }

    @Test
    void onlyTheOwnerPays_frontDeskAndCustomersAre403_andNothingIsConverted() throws Exception {
        putAwaitingManual(tenantId);
        Cookie fd = frontDeskCookie();
        assertThat(as(fd, post(B + "/first-payment"), null, idem()).getStatus()).isEqualTo(403);
        assertThat(as(customerCookie(), post(B + "/first-payment"), null, idem()).getStatus()).isEqualTo(403);
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
        assertThat(subscriptionField("payment_status")).isEqualTo("NONE");
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
    }

    /** Two tenants: one owner's payment converts and opens only its own store; the other's row, card and lock are untouched. */
    @Test
    void onePayment_neverTouchesAnotherTenant_andAnotherTenantsTokenCannotPayForIt() throws Exception {
        putAwaitingManual(tenantId);
        putAwaitingManual(otherId);
        long otherAdmin = scalar("SELECT id FROM " + other.schemaName() + ".users WHERE email = ?", other.adminEmail());
        Cookie otherCookie = new Cookie("accessToken", tenants.runAs(other, () -> jwtUtil.generateAccessToken(other.adminEmail(), "ADMIN", otherAdmin, "Other")));
        // the other tenant's owner token, sent for this tenant: refused, nothing charged
        MockHttpServletResponse cross = call(post(B + "/first-payment").header("X-Tenant-ID", tenant.slug()).cookie(otherCookie).header("Idempotency-Key", idem()));
        assertThat(cross.getStatus()).as(cross.getContentAsString()).isIn(401, 403);
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
        // the other owner pays its own store: it has no card, so nothing is converted there either
        MockHttpServletResponse otherPay = call(post(B + "/first-payment").header("X-Tenant-ID", other.slug()).cookie(otherCookie).header("Idempotency-Key", idem()));
        assertThat(otherPay.getStatus()).as(otherPay.getContentAsString()).isEqualTo(409);
        assertThat(body(otherPay).at("/data/code").asText()).isEqualTo("CARD_REQUIRED");
        // this owner pays: only this row moves
        assertThat(pay(idem()).getStatus()).isEqualTo(200);
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(string("SELECT billing_mode || '/' || lifecycle_status || '/' || access_state || '/' || payment_status FROM master.tenant_subscriptions WHERE tenant_id = ?", otherId))
                .isEqualTo("MANUAL/AWAITING_PAYMENT/LOCKED/NONE");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", otherId)).isZero();
        assertThat(call(get(ADMIN_ROUTE).header("X-Tenant-ID", other.slug()).cookie(otherCookie)).getStatus()).as("the other store stays locked").isEqualTo(402);
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
    }

    /** A paid PAYSTACK store is unaffected: first-payment has nothing due and its row is not rewritten. */
    @Test
    void aPaidStore_isUnaffected() throws Exception {
        putActive(GROWTH, "MONTHLY", LOCK, now.minus(Duration.ofDays(3)));
        int v = subVersion();
        MockHttpServletResponse r = pay(idem());
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("NOTHING_DUE");
        assertThat(subVersion()).isEqualTo(v);
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
    }
}
