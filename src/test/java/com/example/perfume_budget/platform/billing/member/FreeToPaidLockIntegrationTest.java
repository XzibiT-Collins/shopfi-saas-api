package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.example.perfume_budget.entitlement.EntitlementCache;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.example.perfume_budget.support.TestPlans;
import com.example.perfume_budget.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * PLAN-08f (owner decision 2026-12-03, "lock it until the owner pays"; billing.md 7.13.7): the platform admin moving a provisioned FREE
 * store (ACTIVE / FULL / MANUAL, no clock) onto a PAID plan through {@code PUT /platform/tenants/{slug}/plan} locks it
 * (AWAITING_PAYMENT / LOCKED) on the new plan at the price of the move, with the lockReason of its billing mode, the
 * FIRST_PAYMENT_REQUIRED e-mail (reason PLAN_CHANGED_TO_PAID) only while it can be paid, the audit rows, and the member pays with
 * first-payment. Free to free, paid stores, complimentary grants and a move with CANCELED are unchanged; other tenants never move.
 */
class FreeToPaidLockIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final long FREE = TestPlans.STARTER_ID;
    static final long PAID = TestPlans.GROWTH_ID;
    static final long OTHER = TestPlans.SCALE_ID;
    static final String ADMIN_ROUTE = "/api/v1/admin/front-desk/users";

    @Autowired EntitlementCache entitlementCache;

    long paidPrice;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billfreepaid");
        exec("UPDATE master.plans SET monthly_price_pesewas = 0, trial_days = 0 WHERE id = ?", FREE);
        paidPrice = scalar("SELECT monthly_price_pesewas FROM master.plans WHERE id = ?", PAID);
        assertThat(paidPrice).isPositive();
        putFree(tenantId);
    }

    @AfterEach
    void cleanup() {
        // review M2: never leave a charge in flight for the next test
        exec("UPDATE master.billing_payments SET status = 'FAILED' WHERE tenant_id = ? AND status IN ('INITIATED','PENDING')", tenantId);
        exec("UPDATE master.billing_paystack_credentials SET status = 'VERIFIED', failure_code = NULL WHERE environment = 'TEST'");
        exec("UPDATE master.tenants SET access_state = 'FULL', subscription_status = 'TRIALING' WHERE id = ?", tenantId);
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        entitlementCache.evictTenant(tenantId);
    }

    /** The free store of PLAN-08d (7.13.1): ACTIVE / NONE / FULL, MANUAL, no environment, no dates, on the free plan. */
    void putFree(long tenant) {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenant);
        exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, billing_interval, lifecycle_status, payment_status, access_state, "
                + "billing_mode, locked_price_pesewas) VALUES (?, ?, 'MONTHLY', 'ACTIVE', 'NONE', 'FULL', 'MANUAL', 0)", tenant, FREE);
        exec("UPDATE master.tenants SET plan_id = ?, subscription_status = 'ACTIVE', access_state = 'FULL', billing_managed = FALSE, "
                + "trial_ends_at = NULL WHERE id = ?", FREE, tenant);
        entitlementCache.evictTenant(tenant);
    }

    MockHttpServletResponse move(String json) throws Exception {
        return asAdmin(put("/api/v1/platform/tenants/" + slug + "/plan").contentType("application/json"), json);
    }

    MockHttpServletResponse at(String path) throws Exception {
        return as(adminCookie2, get(path), null, null);
    }

    void assertLockedOn(String mode, String environment) throws Exception {
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(subscriptionField("payment_status")).isEqualTo("NONE");
        assertThat(subscriptionField("access_state")).isEqualTo("LOCKED");
        assertThat(subscriptionField("billing_mode")).isEqualTo(mode);
        assertThat(subscriptionField("environment")).isEqualTo(environment);
        assertThat(subscriptionField("plan_id")).isEqualTo(String.valueOf(PAID));
        assertThat(subscriptionField("billing_interval")).isEqualTo("MONTHLY");
        assertThat(subscriptionField("locked_price_pesewas")).as("the price locked at the move").isEqualTo(String.valueOf(paidPrice));
        assertThat(subscriptionField("next_billing_at")).as("no billing date: no job selects it").isNull();
        assertThat(subscriptionField("period_end")).isNull();
        assertThat(subscriptionField("trial_ends_at")).isNull();
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).as("no FULL access left").isEqualTo("LOCKED");
        assertThat(string("SELECT subscription_status FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("PAST_DUE");
        assertThat(scalar("SELECT plan_id FROM master.tenants WHERE id = ?", tenantId)).isEqualTo(PAID);
        MockHttpServletResponse refused = at(ADMIN_ROUTE);
        assertThat(refused.getStatus()).as("the admin is locked at once: " + refused.getContentAsString()).isEqualTo(402);
        assertThat(body(refused).at("/data/code").asText()).isEqualTo("FIRST_PAYMENT_REQUIRED");
        assertThat(scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ? AND event = 'PAID_PLAN_ASSIGNED'", tenantId))
                .isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE tenant_id = ? AND action = 'PLAN_CHANGED_TO_PAID'", tenantId))
                .as("the billing audit row").isEqualTo(1);
    }

    long firstPaymentMails() {
        return scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'FIRST_PAYMENT_REQUIRED'", tenantId);
    }

    @Test
    void billingOn_aFreeStoreMovedOntoAPaidPlan_isLocked_paymentRequired_mailed_audited_andPaysThePriceOfTheMove() throws Exception {
        assertThat(at(ADMIN_ROUTE).getStatus()).as("the free store is open").isEqualTo(200);
        long planAudit = scalar("SELECT count(*) FROM master.plan_audit_log WHERE tenant_id = ?", tenantId);
        MockHttpServletResponse r = move("{\"planId\":" + PAID + "}");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        JsonNode d = body(r).get("data");
        assertThat(d.get("subscriptionStatus").asText()).isEqualTo("PAST_DUE");
        assertThat(d.get("billingStatus").asText()).isEqualTo("AWAITING_PAYMENT");
        assertThat(d.get("accessState").asText()).isEqualTo("LOCKED");
        assertThat(d.get("billingMode").asText()).isEqualTo("PAYSTACK");
        assertLockedOn("PAYSTACK", "TEST");
        JsonNode s = summary();
        assertThat(FirstPaymentLockIntegrationTest.lockReason(s)).isEqualTo("PAYMENT_REQUIRED");
        assertThat(s.at("/actions/canMakeFirstPayment").asBoolean()).isTrue();
        assertThat(s.at("/banners/0/kind").asText()).isEqualTo("FIRST_PAYMENT_REQUIRED");
        assertThat(s.at("/nextBilling/amountPesewas").asLong()).isEqualTo(paidPrice);
        // the e-mail: once, with the reason of the move
        assertThat(firstPaymentMails()).isEqualTo(1);
        assertThat(string("SELECT payload->>'reason' FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'FIRST_PAYMENT_REQUIRED'", tenantId))
                .isEqualTo("PLAN_CHANGED_TO_PAID");
        assertThat(string("SELECT payload->>'amount' FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'FIRST_PAYMENT_REQUIRED'", tenantId))
                .isEqualTo(com.example.perfume_budget.platform.billing.card.Money.decimal(paidPrice));
        // review L4 (R09): the card the member will pay with
        String last4 = string("SELECT last4 FROM master.billing_authorizations WHERE tenant_id = ? AND status = 'ACTIVE' AND is_default", tenantId);
        assertThat(last4).isNotBlank();
        assertThat(string("SELECT payload->>'cardLast4' FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'FIRST_PAYMENT_REQUIRED'", tenantId))
                .isEqualTo(last4);
        // the audit rows: one plan audit row with the plan and the lock, one tenant audit row
        assertThat(scalar("SELECT count(*) FROM master.plan_audit_log WHERE tenant_id = ?", tenantId)).isEqualTo(planAudit + 1);
        String changes = string("SELECT changes::text FROM master.plan_audit_log WHERE tenant_id = ? ORDER BY id DESC LIMIT 1", tenantId);
        assertThat(changes).contains("planCode").contains("\"PAST_DUE\"").contains("\"LOCKED\"");
        assertThat(scalar("SELECT count(*) FROM master.tenant_audit_log WHERE tenant_slug = ? AND action = 'CHANGE_PLAN'", slug)).isPositive();
        // the catalog price changes later: the member still pays the price locked at the move
        exec("UPDATE master.plans SET monthly_price_pesewas = monthly_price_pesewas + 10000 WHERE id = ?", PAID);
        MockHttpServletResponse paid = adminPost("/first-payment", null, idem());
        assertThat(paid.getStatus()).as(paid.getContentAsString()).isEqualTo(200);
        assertThat(body(paid).at("/data/payment/amountPesewas").asLong()).isEqualTo(paidPrice);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("billing_mode")).isEqualTo("PAYSTACK");
        assertThat(at(ADMIN_ROUTE).getStatus()).as("open again after the payment").isEqualTo(200);
        // a second request that changes nothing writes nothing and never mails again
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200); // the same plan: nothing changes
        assertThat(firstPaymentMails()).isEqualTo(1);
    }

    @Test
    void platformFault_theLockReasonIsPaymentsUnavailable_noMail_andPayableAgainWhenBillingWorks() throws Exception {
        exec("UPDATE master.billing_paystack_credentials SET status = 'FAILED', failure_code = 'KEY_REJECTED' WHERE environment = 'TEST'");
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        assertLockedOn("PAYSTACK", "TEST");
        assertThat(FirstPaymentLockIntegrationTest.lockReason(summary())).isEqualTo("PAYMENTS_UNAVAILABLE");
        assertThat(firstPaymentMails()).as("not payable now: no e-mail").isZero();
        exec("UPDATE master.billing_paystack_credentials SET status = 'VERIFIED', failure_code = NULL WHERE environment = 'TEST'");
        assertThat(FirstPaymentLockIntegrationTest.lockReason(summary())).isEqualTo("PAYMENT_REQUIRED");
    }

    @Test
    void billingOff_theStoreAwaitsActivation_MANUAL_noMail() throws Exception {
        setting("billingEnabled", false);
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        assertLockedOn("MANUAL", null);
        assertThat(FirstPaymentLockIntegrationTest.lockReason(summary())).isEqualTo("ACTIVATION_REQUIRED");
        assertThat(firstPaymentMails()).isZero();
        assertThat(string("SELECT billing_managed::text FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("false");
        setting("billingEnabled", true);
    }

    @Test
    void unchanged_freeToFree_paidStores_complimentary_andAMoveThatCancels() throws Exception {
        // free to free: still open
        exec("UPDATE master.plans SET monthly_price_pesewas = 0 WHERE id = ?", OTHER);
        assertThat(move("{\"planId\":" + OTHER + "}").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("plan_id")).isEqualTo(String.valueOf(OTHER));
        exec("UPDATE master.plans SET monthly_price_pesewas = 99900 WHERE id = ?", OTHER);
        // a paid store (admin-activated on a paid plan) moved onto another paid plan: the bridge as before, still open
        putFree(tenantId);
        exec("UPDATE master.tenant_subscriptions SET plan_id = ?, locked_price_pesewas = ? WHERE tenant_id = ?", PAID, paidPrice, tenantId);
        exec("UPDATE master.tenants SET plan_id = ? WHERE id = ?", PAID, tenantId);
        assertThat(move("{\"planId\":" + OTHER + "}").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        // a complimentary free store: never locked by a move
        putFree(tenantId);
        exec("UPDATE master.tenant_subscriptions SET complimentary = TRUE WHERE tenant_id = ?", tenantId);
        // unchanged from before PLAN-08f: the bridge refuses a complimentary row (end the grant first), nothing is written
        var comp = move("{\"planId\":" + PAID + "}");
        assertThat(comp.getStatus()).as(comp.getContentAsString()).isEqualTo(409);
        assertThat(body(comp).at("/data/code").asText()).isEqualTo("ACTION_NOT_ALLOWED");
        assertThat(subscriptionField("plan_id")).isEqualTo(String.valueOf(FREE));
        assertThat(scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ? AND event = 'PAID_PLAN_ASSIGNED'", tenantId))
                .isZero();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("complimentary")).isEqualTo("true");
        // a move that also cancels: canceled (read-only), never locked
        putFree(tenantId);
        assertThat(move("{\"planId\":" + PAID + ",\"subscriptionStatus\":\"CANCELED\"}").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        assertThat(scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ? AND event = 'PAID_PLAN_ASSIGNED'", tenantId))
                .isZero();
        assertThat(firstPaymentMails()).isZero();
    }

    @Test
    void anExplicitActiveStatusWithThePaidPlan_stillLocks_onlyTheBillingConsoleOpensAStoreWithoutPayment() throws Exception {
        assertThat(move("{\"planId\":" + PAID + ",\"subscriptionStatus\":\"ACTIVE\"}").getStatus()).isEqualTo(200);
        assertLockedOn("PAYSTACK", "TEST");
    }

    @Test
    void crossTenant_movingOneFreeStore_neverLocksAnother() throws Exception {
        TestTenant mine = tenant;
        TestTenant other = tenants.ensureTenant("billfreeother");
        long otherId = scalar("SELECT id FROM master.tenants WHERE slug = ?", other.slug());
        putFree(otherId);
        long otherAdmin = scalar("SELECT id FROM " + other.schemaName() + ".users WHERE email = ?", other.adminEmail());
        tenant = other;
        Cookie otherCookie = cookieFor(other.adminEmail(), "ADMIN", otherAdmin);
        tenant = mine;
        try {
            assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
            assertLockedOn("PAYSTACK", "TEST");
            assertThat(string("SELECT lifecycle_status FROM master.tenant_subscriptions WHERE tenant_id = ?", otherId)).isEqualTo("ACTIVE");
            assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", otherId)).isEqualTo("FULL");
            assertThat(scalar("SELECT plan_id FROM master.tenants WHERE id = ?", otherId)).isEqualTo(FREE);
            assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ?", otherId)).isZero();
            tenant = other;
            assertThat(as(otherCookie, get(ADMIN_ROUTE), null, null).getStatus()).as("the other store stays open").isEqualTo(200);
        } finally {
            tenant = mine;
            exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", otherId);
            exec("UPDATE master.tenants SET access_state = 'FULL', subscription_status = 'TRIALING' WHERE id = ?", otherId);
            entitlementCache.evictTenant(otherId);
        }
    }

    String row() {
        return string("SELECT lifecycle_status || '/' || access_state || '/' || billing_mode || '/plan=' || plan_id || '/price=' "
                + "|| coalesce(locked_price_pesewas::text,'null') || '/v=' || version FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
    }

    long assigned() {
        return scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ? AND event = 'PAID_PLAN_ASSIGNED'", tenantId);
    }

    /** Review L4 (probe p1, R01/R02 context) and L3: a locked store moved again is 409 BILLING_MANAGED, nothing written, no mail. */
    @Test
    void lockedStore_movedAgain_toAnotherPaidPlanOrBackToFree_is409BillingManaged_nothingWritten() throws Exception {
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        String locked = row();
        MockHttpServletResponse other = move("{\"planId\":" + OTHER + "}");
        assertThat(other.getStatus()).isEqualTo(409);
        assertThat(body(other).at("/data/code").asText()).isEqualTo("BILLING_MANAGED");
        MockHttpServletResponse back = move("{\"planId\":" + FREE + "}");
        assertThat(back.getStatus()).isEqualTo(409);
        assertThat(body(back).at("/data/code").asText()).isEqualTo("BILLING_MANAGED");
        // L3 (documented): the same move retried WITH subscriptionStatus ACTIVE is not a no-op on a locked store
        MockHttpServletResponse retry = move("{\"planId\":" + PAID + ",\"subscriptionStatus\":\"ACTIVE\"}");
        assertThat(retry.getStatus()).isEqualTo(409);
        assertThat(body(retry).at("/data/code").asText()).isEqualTo("BILLING_MANAGED");
        assertThat(row()).isEqualTo(locked);
        assertThat(firstPaymentMails()).isEqualTo(1);
        assertThat(assigned()).isEqualTo(1);
    }

    /** Review L4 (probe p2, R04): a store free again and moved again is mailed again, with a distinct key. */
    @Test
    void aSecondMoveAfterTheStoreWasFreeAgain_isMailedAgain_withADistinctKey() throws Exception {
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        exec("UPDATE master.tenant_subscriptions SET lifecycle_status = 'ACTIVE', access_state = 'FULL', billing_mode = 'MANUAL', environment = NULL, "
                + "plan_id = ?, locked_price_pesewas = 0, version = version + 1 WHERE tenant_id = ?", FREE, tenantId);
        exec("UPDATE master.tenants SET plan_id = ?, subscription_status = 'ACTIVE', access_state = 'FULL', billing_managed = FALSE WHERE id = ?", FREE, tenantId);
        entitlementCache.evictTenant(tenantId);
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        assertThat(firstPaymentMails()).isEqualTo(2);
        assertThat(scalar("SELECT count(DISTINCT dedupe_key) FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'FIRST_PAYMENT_REQUIRED'", tenantId))
                .isEqualTo(2);
        assertThat(assigned()).isEqualTo(2);
    }

    /**
     * Review L4 (probe p7, R01/R02) and L2: a PAYSTACK free store (card step E21 + E24) is billing-managed (409 BILLING_MANAGED, as
     * before); a MANUAL free store in its trial stays in its trial on the paid plan (only ACTIVE free stores are locked).
     */
    @Test
    void aPaystackFreeStore_is409BillingManaged_andATrialingFreeStore_staysInItsTrial() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET billing_mode = 'PAYSTACK', environment = 'TEST', payment_status = 'CURRENT', "
                + "period_start = now(), period_end = now() + interval '30 days', next_billing_at = now() + interval '30 days' WHERE tenant_id = ?", tenantId);
        MockHttpServletResponse a = move("{\"planId\":" + PAID + "}");
        assertThat(a.getStatus()).as(a.getContentAsString()).isEqualTo(409);
        assertThat(body(a).at("/data/code").asText()).isEqualTo("BILLING_MANAGED");
        putFree(tenantId);
        exec("UPDATE master.tenant_subscriptions SET lifecycle_status = 'TRIALING', trial_ends_at = now() + interval '5 days' WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET subscription_status = 'TRIALING', trial_ends_at = now() + interval '5 days' WHERE id = ?", tenantId);
        MockHttpServletResponse b = move("{\"planId\":" + PAID + "}");
        assertThat(b.getStatus()).as(b.getContentAsString()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("plan_id")).isEqualTo(String.valueOf(PAID));
        assertThat(assigned()).isZero();
        assertThat(firstPaymentMails()).isZero();
    }

    /** Review L4 (R06): the plan audit row records the status the store really gets, once. */
    @Test
    void thePlanAudit_recordsTheResultingStatusOnce_evenWhenAStatusWasRequested() throws Exception {
        exec("UPDATE master.tenants SET subscription_status = 'TRIALING' WHERE id = ?", tenantId); // a stale projection: ACTIVE is a change
        assertThat(move("{\"planId\":" + PAID + ",\"subscriptionStatus\":\"ACTIVE\"}").getStatus()).isEqualTo(200);
        long id = scalar("SELECT max(id) FROM master.plan_audit_log WHERE tenant_id = ?", tenantId);
        assertThat(scalar("SELECT count(*) FROM master.plan_audit_log p, jsonb_array_elements(p.changes) c WHERE p.id = ? "
                + "AND c->>'field' = 'subscriptionStatus'", id)).isEqualTo(1);
        assertThat(string("SELECT c->>'after' FROM master.plan_audit_log p, jsonb_array_elements(p.changes) c WHERE p.id = ? "
                + "AND c->>'field' = 'subscriptionStatus'", id)).isEqualTo("PAST_DUE");
    }

    /** Review M2: a member charge in flight refuses the move (409 PAYMENT_PENDING): nothing written, no mail. */
    @Test
    void aMemberChargeInFlight_refusesTheMove_409PaymentPending_nothingWritten_noMail() throws Exception {
        fake.script("sub-t-" + tenantId + "-sb", FakeOutcome.DELAYED);
        fake.delayedSeconds(3600);
        MockHttpServletResponse sub = adminPost("/subscribe", "{\"planId\":" + OTHER + ",\"interval\":\"MONTHLY\"}", idem());
        assertThat(sub.getStatus()).as(sub.getContentAsString()).isEqualTo(202);
        String before = row();
        long planAudit = scalar("SELECT count(*) FROM master.plan_audit_log WHERE tenant_id = ?", tenantId);
        MockHttpServletResponse m = move("{\"planId\":" + PAID + "}");
        assertThat(m.getStatus()).as(m.getContentAsString()).isEqualTo(409);
        assertThat(body(m).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(row()).isEqualTo(before);
        assertThat(scalar("SELECT plan_id FROM master.tenants WHERE id = ?", tenantId)).isEqualTo(FREE);
        assertThat(assigned()).isZero();
        assertThat(firstPaymentMails()).isZero();
        assertThat(scalar("SELECT count(*) FROM master.plan_audit_log WHERE tenant_id = ?", tenantId)).isEqualTo(planAudit);
        assertThat(at(ADMIN_ROUTE).getStatus()).as("still open").isEqualTo(200);
    }

    /** Review S-M1: an admin restriction survives the lock and the first payment: the store opens READ_ONLY until an admin lifts it. */
    @Test
    void anAdminRestrictedFreeStore_movedAndPaid_staysRestricted() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET manual_restriction = TRUE, access_state = 'READ_ONLY' WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET access_state = 'READ_ONLY' WHERE id = ?", tenantId);
        entitlementCache.evictTenant(tenantId);
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(subscriptionField("access_state")).isEqualTo("LOCKED");
        assertThat(subscriptionField("manual_restriction")).as("kept through the lock").isEqualTo("true");
        MockHttpServletResponse paid = adminPost("/first-payment", null, idem());
        assertThat(paid.getStatus()).as(paid.getContentAsString()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).as("still restricted after the payment").isEqualTo("READ_ONLY");
        assertThat(subscriptionField("manual_restriction")).isEqualTo("true");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("READ_ONLY");
    }

    /** Review M1: "free" is the price the row pays; the row's locked price wins over the catalog in both directions. */
    @Test
    void theRowsLockedPriceDecides_aGrandfatheredFreeRowLocks_aRowPayingMoreDoesNot() throws Exception {
        // the free plan is priced later; the row still pays 0: moved onto a paid plan, it is locked
        exec("UPDATE master.plans SET monthly_price_pesewas = 5000 WHERE id = ?", FREE);
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        assertLockedOn("PAYSTACK", "TEST");
        // a row that pays a price on a plan whose catalog price is 0 is not a free store: the bridge as before
        exec("UPDATE master.plans SET monthly_price_pesewas = 0 WHERE id = ?", FREE);
        putFree(tenantId);
        exec("UPDATE master.tenant_subscriptions SET locked_price_pesewas = 1000 WHERE tenant_id = ?", tenantId);
        long before = assigned();
        assertThat(move("{\"planId\":" + OTHER + "}").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(assigned()).isEqualTo(before);
    }
}
