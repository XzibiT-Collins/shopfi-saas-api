package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
    @Autowired com.example.perfume_budget.platform.billing.state.SubscriptionStateService stateService;
    @Autowired javax.sql.DataSource dataSource;

    long paidPrice;
    /** The catalog rows of PAID and OTHER as found (price, trial days), put back after each test. */
    long[][] catalog;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billfreepaid");
        catalog = new long[][] {{PAID, scalar("SELECT monthly_price_pesewas FROM master.plans WHERE id = ?", PAID),
                scalar("SELECT trial_days FROM master.plans WHERE id = ?", PAID)}, {OTHER, scalar("SELECT monthly_price_pesewas FROM master.plans "
                + "WHERE id = ?", OTHER), scalar("SELECT trial_days FROM master.plans WHERE id = ?", OTHER)}};
        exec("UPDATE master.plans SET monthly_price_pesewas = 0, trial_days = 0 WHERE id = ?", FREE);
        paidPrice = scalar("SELECT monthly_price_pesewas FROM master.plans WHERE id = ?", PAID);
        assertThat(paidPrice).isPositive();
        putFree(tenantId);
    }

    @AfterEach
    void cleanup() {
        for (long[] c : catalog) {
            exec("UPDATE master.plans SET monthly_price_pesewas = ?, trial_days = ? WHERE id = ?", c[1], (int) c[2], c[0]);
        }
        exec("UPDATE master.plans SET monthly_price_pesewas = 0, trial_days = 0 WHERE id = ?", FREE);
        // review M2: never leave a charge in flight for the next test
        exec("UPDATE master.billing_payments SET status = 'FAILED' WHERE tenant_id = ? AND status IN ('INITIATED','PENDING')", tenantId);
        exec("UPDATE master.billing_paystack_credentials SET status = 'VERIFIED', failure_code = NULL WHERE environment = 'TEST'");
        exec("UPDATE master.tenants SET access_state = 'FULL', subscription_status = 'TRIALING' WHERE id = ?", tenantId);
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        entitlementCache.evictTenant(tenantId);
    }

    /**
     * The free store of PLAN-08d (7.13.1) as production creates it (review Q-1: no hand-written row price): the provisioning step
     * {@code startTrialIfUnset} on the free plan without a trial opens it ACTIVE / NONE / FULL, MANUAL, no dates, locked price 0.
     */
    void putFree(long tenant) {
        openOn(tenant, FREE);
        assertThat(string("SELECT lifecycle_status || '/' || billing_mode || '/' || locked_price_pesewas FROM master.tenant_subscriptions "
                + "WHERE tenant_id = ?", tenant)).isEqualTo("ACTIVE/MANUAL/0");
    }

    /** Provisioning's subscription step for {@code plan} (no trial): free opens ACTIVE, paid is E21 MANUAL awaiting activation. */
    void openOn(long tenant, long plan) {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenant);
        exec("UPDATE master.tenants SET plan_id = ?, subscription_status = 'TRIALING', access_state = 'FULL', billing_managed = FALSE, "
                + "trial_ends_at = NULL WHERE id = ?", plan, tenant);
        stateService.startTrialIfUnset(tenant);
        entitlementCache.evictTenant(tenant);
    }

    /** A MANUAL paid store as production creates it: E21 (no card step, paid plan, no trial), then the console ACTIVATE. */
    void putPaidManual(long plan) throws Exception {
        exec("UPDATE master.plans SET trial_days = 0 WHERE id = ?", plan);
        openOn(tenantId, plan);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        MockHttpServletResponse act = asAdmin(post("/api/v1/platform/billing/subscriptions/" + slug + "/actions").header("Idempotency-Key", idem())
                .contentType("application/json"), "{\"action\":\"ACTIVATE\",\"reason\":\"Opened by the platform for the test\",\"expectedVersion\":"
                + subVersion() + "}");
        assertThat(act.getStatus()).as(act.getContentAsString()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
        entitlementCache.evictTenant(tenantId);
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
        putPaidManual(PAID);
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
        // a move that also cancels: canceled (read-only), never locked, no mail. (PLAN-08g: the paid store set up above was provisioned
        // as a MANUAL store awaiting payment while payable, which rightly queued its own FIRST_PAYMENT_REQUIRED: counted from here.)
        putFree(tenantId);
        long mailsBefore = firstPaymentMails();
        assertThat(move("{\"planId\":" + PAID + ",\"subscriptionStatus\":\"CANCELED\"}").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        assertThat(scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ? AND event = 'PAID_PLAN_ASSIGNED'", tenantId))
                .isZero();
        assertThat(firstPaymentMails()).as("the cancelling move sends nothing").isEqualTo(mailsBefore);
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

    /**
     * Review M1 / Q-1 (probe d2): a REAL free store (created by provisioning, locked price 0) whose free plan is priced later is still
     * free: moved onto a paid plan it is locked. And a MANUAL store that pays a price (E21 + ACTIVATE) on a plan whose catalog price
     * became 0 is not free: the bridge as before.
     */
    @Test
    void theRowsLockedPriceDecides_aRealFreeStoreWhosePlanWasPricedLater_isLocked_aPayingRowIsNot() throws Exception {
        exec("UPDATE master.plans SET monthly_price_pesewas = 5000 WHERE id = ?", FREE);
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        assertLockedOn("PAYSTACK", "TEST");
        exec("UPDATE master.plans SET monthly_price_pesewas = 0 WHERE id = ?", FREE);
        // a paying MANUAL store whose plan's catalog price later became 0
        putPaidManual(OTHER);
        long otherPrice = scalar("SELECT locked_price_pesewas FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        assertThat(otherPrice).isPositive();
        exec("UPDATE master.plans SET monthly_price_pesewas = 0 WHERE id = ?", OTHER);
        long before = assigned();
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(assigned()).isEqualTo(before);
    }

    /**
     * Review Q-1 (probe d1, the regression at edb9a6b): a MANUAL paid store (E21 + ACTIVATE) moved paid to free now pays 0 (the bridge
     * writes the target's catalog price), so a later move onto a paid plan locks it.
     */
    @Test
    void aPaidManualStore_movedToFree_thenToPaid_isLocked() throws Exception {
        putPaidManual(PAID);
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo(String.valueOf(paidPrice));
        assertThat(move("{\"planId\":" + FREE + "}").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("plan_id")).isEqualTo(String.valueOf(FREE));
        assertThat(subscriptionField("locked_price_pesewas")).as("the bridge writes the free plan's price").isEqualTo("0");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        assertLockedOn("PAYSTACK", "TEST");
        // and a paid-to-paid bridge move writes the new plan's price (the row says what the store pays)
        putPaidManual(PAID);
        long otherPrice = scalar("SELECT monthly_price_pesewas FROM master.plans WHERE id = ?", OTHER);
        assertThat(move("{\"planId\":" + OTHER + "}").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo(String.valueOf(otherPrice));
    }

    /**
     * Review Q-1: a legacy MANUAL tenant without a subscription row (before BILL-01) whose row the bridge materialises gets its plan's
     * current price as its locked price, so no new MANUAL row is written without one.
     */
    @Test
    void aMaterialisedActiveLegacyRow_getsItsPlansPrice_andABridgeCancelClearsIt() throws Exception {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET plan_id = ?, subscription_status = 'ACTIVE', access_state = 'FULL', billing_managed = FALSE, "
                + "trial_ends_at = NULL WHERE id = ?", PAID, tenantId);
        entitlementCache.evictTenant(tenantId);
        // the first change of a row-less tenant materialises its row (a console RESTRICT, version 0 of the legacy projection)
        MockHttpServletResponse r = asAdmin(post("/api/v1/platform/billing/subscriptions/" + slug + "/actions").header("Idempotency-Key", idem())
                .contentType("application/json"), "{\"action\":\"RESTRICT\",\"reason\":\"Restricted by the platform for the test\",\"expectedVersion\":0}");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
        assertThat(row()).startsWith("ACTIVE/READ_ONLY/MANUAL/plan=" + PAID + "/price=" + paidPrice + "/");
        // review Q-4: cancelled, the ended MANUAL row keeps no frozen price
        r = move("{\"subscriptionStatus\":\"CANCELED\"}");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(row()).startsWith("CANCELED/READ_ONLY/MANUAL/plan=" + PAID + "/price=null/");
    }

    /** Review Q-1: V62 backfills MANUAL non-complimentary rows without a locked price with their plan's catalog price, nothing else. */
    @Test
    void theV62Backfill_writesTheCatalogPriceOnManualRowsWithoutOne_only() throws Exception {
        String sql = v62();
        long annualDiscount = scalar("SELECT annual_discount_percent FROM master.plans WHERE id = ?", PAID);
        long annual = com.example.perfume_budget.platform.plan.PlanPricing.derive(paidPrice, (int) annualDiscount).annualPricePesewas();
        // a legacy MANUAL row (no price), monthly then annual; a complimentary one; a PAYSTACK one
        String[][] cases = {{"MONTHLY", "MANUAL", "false", String.valueOf(paidPrice)}, {"ANNUAL", "MANUAL", "false", String.valueOf(annual)},
                {"MONTHLY", "MANUAL", "true", null}, {"MONTHLY", "PAYSTACK", "false", null}};
        for (String[] c : cases) {
            exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
            exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, billing_interval, lifecycle_status, payment_status, access_state, "
                    + "billing_mode, complimentary, environment) VALUES (?, ?, ?, 'ACTIVE', ?, 'FULL', ?, ?::boolean, ?)", tenantId, PAID, c[0],
                    c[1].equals("PAYSTACK") ? "CURRENT" : "NONE", c[1], c[2], c[1].equals("PAYSTACK") ? "TEST" : null);
            exec(sql);
            assertThat(subscriptionField("locked_price_pesewas")).as(String.join("/", c[0], c[1], "comp=" + c[2])).isEqualTo(c[3]);
        }
        putFree(tenantId);
        exec(sql);
        assertThat(subscriptionField("locked_price_pesewas")).as("a row with a price is untouched").isEqualTo("0");
    }

    /** The in-flight payment shape: a delayed subscribe, then failed (forward only) so it is a template, not in flight. */
    long paymentTemplate() throws Exception {
        fake.script("sub-t-" + tenantId + "-sb", FakeOutcome.DELAYED);
        fake.delayedSeconds(3600);
        assertThat(adminPost("/subscribe", "{\"planId\":" + OTHER + ",\"interval\":\"MONTHLY\"}", idem()).getStatus()).isEqualTo(202);
        long template = scalar("SELECT max(id) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'RENEWAL'", tenantId);
        exec("UPDATE master.billing_payments SET status = 'FAILED' WHERE id = ?", template);
        return template;
    }

    String copyAsPendingSql() throws Exception {
        java.util.List<String> cols = new java.util.ArrayList<>();
        try (java.sql.Connection c = dataSource.getConnection();
             java.sql.ResultSet rs = c.getMetaData().getColumns(null, "master", "billing_payments", null)) {
            while (rs.next()) {
                cols.add(rs.getString("COLUMN_NAME"));
            }
        }
        cols.remove("id");
        StringBuilder sel = new StringBuilder();
        for (String col : cols) {
            String v = switch (col) {
                case "reference" -> "reference || '-race'";
                case "status" -> "'PENDING'";
                case "attempt_no" -> "attempt_no + 1";
                default -> col;
            };
            sel.append(sel.length() == 0 ? "" : ", ").append(v);
        }
        return "INSERT INTO master.billing_payments (" + String.join(", ", cols) + ") SELECT " + sel + " FROM master.billing_payments WHERE id = ?";
    }

    long inFlight() {
        return scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND status IN ('INITIATED','PENDING') AND purpose <> 'CARD_VERIFY'", tenantId);
    }

    /** Waits until {@code n} sessions of this database wait on a lock (the interleaving is then fixed). */
    void awaitLockWaiters(int n) throws Exception {
        long deadline = System.currentTimeMillis() + 20000;
        while (scalar("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'") < n) {
            assertThat(System.currentTimeMillis()).as("lock waiters").isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    /**
     * Review S-1 (probe d3), order 1: the member's subscribe transaction holds the subscription row and has inserted its payment, not
     * committed yet; the bridge waits for the row, then sees the committed payment: 409 PAYMENT_PENDING, nothing written, no mail.
     */
    @Test
    void race_subscribeHoldsTheRowFirst_thenTheMoveIs409PaymentPending() throws Exception {
        long template = paymentTemplate();
        String insert = copyAsPendingSql();
        assertThat(inFlight()).isZero();
        String before = row();
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<String> member = pool.submit(() -> {
                try (java.sql.Connection c = dataSource.getConnection()) {
                    c.setAutoCommit(false);
                    try (java.sql.PreparedStatement p = c.prepareStatement("SELECT 1 FROM master.tenant_subscriptions WHERE tenant_id = ? FOR UPDATE")) {
                        p.setLong(1, tenantId);
                        p.executeQuery();
                    }
                    try (java.sql.PreparedStatement p = c.prepareStatement(insert)) {
                        p.setLong(1, template);
                        p.executeUpdate();
                    }
                    held.countDown();
                    release.await();
                    c.commit();
                    return "committed";
                }
            });
            held.await();
            java.util.concurrent.Future<MockHttpServletResponse> bridge = pool.submit(() -> move("{\"planId\":" + PAID + "}"));
            awaitLockWaiters(1); // the bridge waits for the subscription row
            release.countDown();
            assertThat(member.get()).isEqualTo("committed");
            MockHttpServletResponse m = bridge.get();
            assertThat(m.getStatus()).as(m.getContentAsString()).isEqualTo(409);
            assertThat(body(m).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(row()).isEqualTo(before);
        assertThat(assigned()).isZero();
        assertThat(firstPaymentMails()).isZero();
        assertThat(scalar("SELECT plan_id FROM master.tenants WHERE id = ?", tenantId)).isEqualTo(FREE);
    }

    /**
     * Review S-1 (probe d3), order 2: the bridge gets the subscription row first and locks the store; the member's subscribe, waiting
     * for the same row, then sees AWAITING_PAYMENT: 409 ALREADY_SUBSCRIBED, no payment row, so nothing can settle onto its plan. The
     * store stays locked on the admin's plan at the price of the move (first-payment pays exactly that).
     */
    @Test
    void race_theMoveHoldsTheRowFirst_thenTheMembersSubscribeIsRefused_noCharge() throws Exception {
        long paymentsBefore = scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId);
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(3);
        try {
            // a gate holding the row so that both requests queue on it in a known order
            java.util.concurrent.Future<String> gate = pool.submit(() -> {
                try (java.sql.Connection c = dataSource.getConnection()) {
                    c.setAutoCommit(false);
                    try (java.sql.PreparedStatement p = c.prepareStatement("SELECT 1 FROM master.tenant_subscriptions WHERE tenant_id = ? FOR UPDATE")) {
                        p.setLong(1, tenantId);
                        p.executeQuery();
                    }
                    held.countDown();
                    release.await();
                    c.commit();
                    return "released";
                }
            });
            held.await();
            java.util.concurrent.Future<MockHttpServletResponse> bridge = pool.submit(() -> move("{\"planId\":" + PAID + "}"));
            awaitLockWaiters(1); // the bridge is first in the row's queue
            java.util.concurrent.Future<MockHttpServletResponse> member = pool.submit(() ->
                    adminPost("/subscribe", "{\"planId\":" + OTHER + ",\"interval\":\"MONTHLY\"}", idem()));
            awaitLockWaiters(2); // the subscribe queues behind it
            release.countDown();
            assertThat(gate.get()).isEqualTo("released");
            MockHttpServletResponse m = bridge.get();
            assertThat(m.getStatus()).as(m.getContentAsString()).isEqualTo(200);
            MockHttpServletResponse sub = member.get();
            assertThat(sub.getStatus()).as(sub.getContentAsString()).isEqualTo(409);
            assertThat(body(sub).at("/data/code").asText()).isEqualTo("ALREADY_SUBSCRIBED");
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertLockedOn("PAYSTACK", "TEST");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).as("no charge started").isEqualTo(paymentsBefore);
        assertThat(inFlight()).isZero();
        // the only way out is the first payment, at the price locked at the move, on the admin's plan
        MockHttpServletResponse paid = adminPost("/first-payment", null, idem());
        assertThat(paid.getStatus()).as(paid.getContentAsString()).isEqualTo(200);
        assertThat(body(paid).at("/data/payment/amountPesewas").asLong()).isEqualTo(paidPrice);
        assertThat(subscriptionField("plan_id")).isEqualTo(String.valueOf(PAID));
    }

    /** V62 as Flyway runs it, on the master schema. */
    static String v62() throws Exception {
        return new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(
                "src/main/resources/db/migrations/master/V62__manual_locked_price.sql")))
                .replace("UPDATE tenant_subscriptions", "UPDATE master.tenant_subscriptions").replace("FROM plans", "FROM master.plans");
    }

    /** A legacy tenant without a subscription row (billing.md 11.2, never converted), on {@code plan} with {@code status}. */
    void putRowless(long plan, String status) {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET plan_id = ?, subscription_status = ?, access_state = 'FULL', billing_managed = FALSE, "
                + "trial_ends_at = NULL WHERE id = ?", plan, status, tenantId);
        entitlementCache.evictTenant(tenantId);
        assertThat(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).isZero();
    }

    /**
     * Review Q-3 / S-3 (probe d6): a legacy free store WITHOUT a subscription row, ACTIVE, moved onto a paid plan is locked exactly like
     * one with a row: the row is created under the lock inside the decision. A row-less legacy store on a PAID plan moved to another
     * paid plan is not (its materialised row pays its plan's price).
     */
    @Test
    void aRowlessLegacyFreeStore_movedOntoAPaidPlan_isLocked_402_mailed() throws Exception {
        putRowless(FREE, "ACTIVE");
        assertThat(at(ADMIN_ROUTE).getStatus()).isEqualTo(200);
        MockHttpServletResponse m = move("{\"planId\":" + PAID + "}");
        assertThat(m.getStatus()).as(m.getContentAsString()).isEqualTo(200);
        entitlementCache.evictTenant(tenantId);
        assertLockedOn("PAYSTACK", "TEST");
        assertThat(firstPaymentMails()).isEqualTo(1);
        // a row-less legacy store already on a paid plan: a paid-to-paid move, not locked
        putRowless(PAID, "ACTIVE");
        long before = assigned();
        assertThat(move("{\"planId\":" + OTHER + "}").getStatus()).isEqualTo(200);
        assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + OTHER + "/price="
                + scalar("SELECT monthly_price_pesewas FROM master.plans WHERE id = ?", OTHER) + "/");
        assertThat(assigned()).isEqualTo(before);
    }

    /** Review Q-3 (probe d6b): the same legacy store whose row an earlier bridge change materialised is locked the same way. */
    @Test
    void aLegacyFreeStore_whoseRowWasMaterialisedFirst_movedOntoAPaidPlan_isLocked() throws Exception {
        putRowless(FREE, "ACTIVE");
        assertThat(move("{\"planId\":" + FREE + ",\"subscriptionStatus\":\"CANCELED\"}").getStatus()).isEqualTo(200);
        assertThat(move("{\"subscriptionStatus\":\"ACTIVE\"}").getStatus()).isEqualTo(200);
        assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + FREE + "/price=0/");
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        entitlementCache.evictTenant(tenantId);
        assertLockedOn("PAYSTACK", "TEST");
    }

    /**
     * Review Q-2 (probe d8a): a MANUAL trial (paid plan with a trial, no card step) gets no frozen price: not at provisioning, not from
     * V62, not from a bridge plan move. It gets no price-change notice, so it follows the catalog until its first paid period.
     */
    @Test
    void aManualTrial_hasNoFrozenPrice_atProvisioning_fromV62_orAfterABridgeMove() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14 WHERE id = ?", PAID);
        openOn(tenantId, PAID);
        assertThat(row()).startsWith("TRIALING/FULL/MANUAL/plan=" + PAID + "/price=null/");
        exec(v62());
        assertThat(subscriptionField("locked_price_pesewas")).as("V62 skips a MANUAL trial").isNull();
        exec("UPDATE master.plans SET monthly_price_pesewas = ? WHERE id = ?", paidPrice - 10000, PAID);
        assertThat(move("{\"planId\":" + OTHER + "}").getStatus()).isEqualTo(200);
        assertThat(row()).startsWith("TRIALING/FULL/MANUAL/plan=" + OTHER + "/price=null/");
        assertThat(assigned()).isZero();
    }

    /** Adds a card as the member does (initialize, checkout, verify), the old cards retired first. */
    MockHttpServletResponse addCard() throws Exception {
        exec("UPDATE master.billing_authorizations SET status = 'REPLACED', is_default = FALSE WHERE tenant_id = ?", tenantId);
        entitlementCache.evictTenant(tenantId);
        MockHttpServletResponse init = adminPost("/card/initialize", null);
        assertThat(init.getStatus()).as(init.getContentAsString()).isEqualTo(200);
        String ref = body(init).at("/data/reference").asText();
        fake.completeCheckout(ref, com.example.perfume_budget.platform.billing.fake.FakeCard.SUCCESS);
        MockHttpServletResponse v = adminPost("/card/verify", "{\"reference\":\"" + ref + "\"}");
        assertThat(v.getStatus()).as(v.getContentAsString()).isEqualTo(200);
        return v;
    }

    /**
     * Review Q-2 (probes d8b/d8c, NO_CARD path): a MANUAL trial that ended without a card (E20, NO_CARD grace) and whose plan's catalog
     * price was cut, paying with a card added during the grace, is charged the catalog price of that moment (billing.md 8.7), as on main.
     */
    @Test
    void aManualTrialEndedWithoutACard_cardAddedInTheGrace_isChargedTheCatalogPriceAfterACut() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14 WHERE id = ?", PAID);
        openOn(tenantId, PAID);
        String ended = now.minus(java.time.Duration.ofDays(1)).toString();
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz WHERE tenant_id = ?", ended, tenantId);
        exec("UPDATE master.tenants SET trial_ends_at = ?::timestamptz WHERE id = ?", ended, tenantId);
        stateService.submit(tenantId, com.example.perfume_budget.platform.billing.state.BillingEvent.of(
                com.example.perfume_budget.platform.billing.state.BillingEventType.TRIAL_NO_CARD_REACHED, now)
                .withGraceEndsAt(now.plus(java.time.Duration.ofDays(6))), com.example.perfume_budget.platform.billing.audit.BillingActor.SYSTEM,
                null, "trial ended without a card");
        assertThat(row()).startsWith("PAST_DUE/GRACE/MANUAL/plan=" + PAID + "/price=null/");
        assertThat(subscriptionField("past_due_reason")).isEqualTo("NO_CARD");
        exec(v62());
        assertThat(subscriptionField("locked_price_pesewas")).as("V62 skips a NO_CARD grace").isNull();
        long cut = paidPrice - 10000;
        exec("UPDATE master.plans SET monthly_price_pesewas = ? WHERE id = ?", cut, PAID);
        addCard();
        assertThat(string("SELECT purpose || ':' || status || ':' || amount_pesewas || ':' || plan_price_pesewas FROM master.billing_payments "
                + "WHERE tenant_id = ? AND purpose = 'TRIAL_CONVERSION'", tenantId)).isEqualTo("TRIAL_CONVERSION:SUCCESS:" + cut + ":" + cut);
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo(String.valueOf(cut));
    }

    /** Review Q-2 (E19 path): the same trial adding its card BEFORE the trial ends locks the same catalog price of that moment. */
    @Test
    void aManualTrial_cardAddedBeforeTheTrialEnds_locksTheCatalogPriceAfterACut() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14 WHERE id = ?", PAID);
        openOn(tenantId, PAID);
        long cut = paidPrice - 10000;
        exec("UPDATE master.plans SET monthly_price_pesewas = ? WHERE id = ?", cut, PAID);
        addCard();
        assertThat(row()).startsWith("TRIALING/FULL/PAYSTACK/plan=" + PAID + "/price=" + cut + "/");
    }

    /**
     * Review Q-1 (activation): a MANUAL trial on a free plan activated by the bridge then pays 0 on its row, so its plan priced later
     * does not make it a paying store: a move onto a paid plan locks it.
     */
    @Test
    void aFreeManualTrial_activatedByTheBridge_paysZero_andAPaidMoveLaterLocks() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14 WHERE id = ?", FREE);
        openOn(tenantId, FREE);
        assertThat(row()).startsWith("TRIALING/FULL/MANUAL/plan=" + FREE + "/price=null/");
        assertThat(move("{\"subscriptionStatus\":\"ACTIVE\"}").getStatus()).isEqualTo(200);
        assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + FREE + "/price=0/");
        exec("UPDATE master.plans SET monthly_price_pesewas = 5000 WHERE id = ?", FREE);
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        entitlementCache.evictTenant(tenantId);
        assertLockedOn("PAYSTACK", "TEST");
    }

    /**
     * Review L-3 (mutants X4 / X6): a bridge plan move of an ANNUAL MANUAL row writes the target plan's ANNUAL price, with its discount
     * (PlanPricing.derive, the one server function).
     */
    @Test
    void anAnnualManualRow_movedByTheBridge_paysTheTargetsDiscountedAnnualPrice() throws Exception {
        long discount = scalar("SELECT annual_discount_percent FROM master.plans WHERE id = ?", OTHER);
        try {
            exec("UPDATE master.plans SET annual_discount_percent = 15 WHERE id = ?", OTHER);
            putPaidManual(PAID);
            exec("UPDATE master.tenant_subscriptions SET billing_interval = 'ANNUAL' WHERE tenant_id = ?", tenantId);
            long otherMonthly = scalar("SELECT monthly_price_pesewas FROM master.plans WHERE id = ?", OTHER);
            long annual = com.example.perfume_budget.platform.plan.PlanPricing.derive(otherMonthly, 15).annualPricePesewas();
            assertThat(annual).isNotEqualTo(otherMonthly * 12).isNotEqualTo(otherMonthly);
            assertThat(move("{\"planId\":" + OTHER + "}").getStatus()).isEqualTo(200);
            assertThat(subscriptionField("billing_interval")).isEqualTo("ANNUAL");
            assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + OTHER + "/price=" + annual + "/");
        } finally {
            exec("UPDATE master.plans SET annual_discount_percent = ? WHERE id = ?", (int) discount, OTHER);
        }
    }

    /**
     * Review L-2 (mutants S1a / X10): the free-to-paid decision is taken on the row read UNDER its lock. A console write (a CHANGE_PLAN
     * giving the free store a paid plan and its price) holds the row while the bridge moves the store: the bridge waits, then sees the
     * committed paying row, so the move is paid to paid: not locked, no PAID_PLAN_ASSIGNED.
     */
    @Test
    void theDecisionIsTakenUnderTheRowLock_aConsoleWriteHoldingTheRowIsSeen_notLocked() throws Exception {
        long otherPrice = scalar("SELECT monthly_price_pesewas FROM master.plans WHERE id = ?", OTHER);
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<String> console = pool.submit(() -> {
                try (java.sql.Connection c = dataSource.getConnection()) {
                    c.setAutoCommit(false);
                    try (java.sql.PreparedStatement p = c.prepareStatement("SELECT 1 FROM master.tenant_subscriptions WHERE tenant_id = ? FOR UPDATE")) {
                        p.setLong(1, tenantId);
                        p.executeQuery();
                    }
                    try (java.sql.PreparedStatement p = c.prepareStatement("UPDATE master.tenant_subscriptions SET plan_id = ?, "
                            + "locked_price_pesewas = ?, version = version + 1 WHERE tenant_id = ?")) {
                        p.setLong(1, PAID);
                        p.setLong(2, paidPrice);
                        p.setLong(3, tenantId);
                        p.executeUpdate();
                    }
                    held.countDown();
                    release.await();
                    c.commit();
                    return "committed";
                }
            });
            held.await();
            java.util.concurrent.Future<MockHttpServletResponse> bridge = pool.submit(() -> move("{\"planId\":" + OTHER + "}"));
            awaitLockWaiters(1); // the bridge waits for the subscription row
            release.countDown();
            assertThat(console.get()).isEqualTo("committed");
            MockHttpServletResponse m = bridge.get();
            assertThat(m.getStatus()).as(m.getContentAsString()).isEqualTo(200);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + OTHER + "/price=" + otherPrice + "/");
        assertThat(assigned()).isZero();
        assertThat(firstPaymentMails()).isZero();
    }

    // ------------------------------------------------------------------------------------------------ review Q-4 / Q-5 (delta 3)

    /** The trial of the MANUAL row ends without a card: E20 (as the trial-end job submits it), NO_CARD grace of 6 days. */
    void endTrialWithoutCard() {
        String ended = now.minus(java.time.Duration.ofDays(1)).toString();
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz WHERE tenant_id = ?", ended, tenantId);
        exec("UPDATE master.tenants SET trial_ends_at = ?::timestamptz WHERE id = ?", ended, tenantId);
        stateService.submit(tenantId, com.example.perfume_budget.platform.billing.state.BillingEvent.of(
                com.example.perfume_budget.platform.billing.state.BillingEventType.TRIAL_NO_CARD_REACHED, now)
                .withGraceEndsAt(now.plus(java.time.Duration.ofDays(6))), com.example.perfume_budget.platform.billing.audit.BillingActor.SYSTEM,
                null, "trial ended without a card");
    }

    String charges() {
        return string("SELECT coalesce(string_agg(purpose || ':' || status || ':' || amount_pesewas || ':' || plan_price_pesewas, ','), 'none') "
                + "FROM master.billing_payments WHERE tenant_id = ? AND purpose <> 'CARD_VERIFY'", tenantId);
    }

    /**
     * Probes d9 / d9c set-up, every step a real path: a provisioned MANUAL trial on PAID, opened by the bridge (ACTIVE, the catalog
     * price written), cancelled by the bridge (an ended MANUAL row: no frozen price), the catalog cut without any notice, then the
     * bridge revives the trial (trialEndsAt): the revived trial follows the catalog, so it carries no price.
     */
    long reviveACancelledManualTrialAfterACut() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14 WHERE id = ?", PAID);
        openOn(tenantId, PAID);
        assertThat(move("{\"subscriptionStatus\":\"ACTIVE\"}").getStatus()).isEqualTo(200);
        assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + PAID + "/price=" + paidPrice + "/");
        assertThat(move("{\"subscriptionStatus\":\"CANCELED\"}").getStatus()).isEqualTo(200);
        assertThat(row()).as("an ended MANUAL row has no frozen price").startsWith("CANCELED/READ_ONLY/MANUAL/plan=" + PAID + "/price=null/");
        long cut = paidPrice - 10000;
        exec("UPDATE master.plans SET monthly_price_pesewas = ? WHERE id = ?", cut, PAID);
        assertThat(move("{\"trialEndsAt\":\"2027-06-01T10:00:00Z\"}").getStatus()).isEqualTo(200);
        assertThat(row()).as("the revived MANUAL trial follows the catalog").startsWith("TRIALING/FULL/MANUAL/plan=" + PAID + "/price=null/");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'PRICE_CHANGE_NOTICE'", tenantId)).isZero();
        return cut;
    }

    /** Review Q-4 (probe d9): the revived trial ends without a card; a card added in the NO_CARD grace is charged the CUT price. */
    @Test
    void aBridgeRevivedManualTrial_hasNoFrozenPrice_aCardInTheNoCardGraceIsChargedTheCatalogPriceAfterACut() throws Exception {
        long cut = reviveACancelledManualTrialAfterACut();
        endTrialWithoutCard();
        assertThat(row()).startsWith("PAST_DUE/GRACE/MANUAL/plan=" + PAID + "/price=null/");
        addCard();
        assertThat(charges()).isEqualTo("TRIAL_CONVERSION:SUCCESS:" + cut + ":" + cut);
        assertThat(row()).startsWith("ACTIVE/FULL/PAYSTACK/plan=" + PAID + "/price=" + cut + "/");
    }

    /** Review Q-4 (probe d9c): the same revived trial adding its card BEFORE the trial ends (E19) locks the same cut price. */
    @Test
    void aBridgeRevivedManualTrial_cardAddedBeforeTheTrialEnds_locksTheCatalogPriceAfterACut() throws Exception {
        long cut = reviveACancelledManualTrialAfterACut();
        addCard();
        assertThat(row()).startsWith("TRIALING/FULL/PAYSTACK/plan=" + PAID + "/price=" + cut + "/");
    }

    /**
     * Review Q-4 (probe d9z): a FREE trial opened by the bridge pays 0, is cancelled, its plan is priced later, and the bridge revives
     * the trial: the revived trial has no price (not the old 0), so after its NO_CARD end a card added in the grace is charged the
     * plan's catalog price and the store pays its way out of the grace.
     */
    @Test
    void aFreeTrialActivatedCancelledThenRevivedAfterThePlanWasPriced_isChargedTheCatalogPriceInTheNoCardGrace() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14 WHERE id = ?", FREE);
        openOn(tenantId, FREE);
        assertThat(move("{\"subscriptionStatus\":\"ACTIVE\"}").getStatus()).isEqualTo(200);
        assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + FREE + "/price=0/");
        assertThat(move("{\"subscriptionStatus\":\"CANCELED\"}").getStatus()).isEqualTo(200);
        assertThat(row()).startsWith("CANCELED/READ_ONLY/MANUAL/plan=" + FREE + "/price=null/");
        exec("UPDATE master.plans SET monthly_price_pesewas = 5000 WHERE id = ?", FREE);
        assertThat(move("{\"trialEndsAt\":\"2027-06-01T10:00:00Z\"}").getStatus()).isEqualTo(200);
        assertThat(row()).startsWith("TRIALING/FULL/MANUAL/plan=" + FREE + "/price=null/");
        endTrialWithoutCard();
        assertThat(row()).startsWith("PAST_DUE/GRACE/MANUAL/plan=" + FREE + "/price=null/");
        addCard();
        assertThat(charges()).isEqualTo("TRIAL_CONVERSION:SUCCESS:5000:5000");
        assertThat(row()).startsWith("ACTIVE/FULL/PAYSTACK/plan=" + FREE + "/price=5000/");
        assertThat(subscriptionField("past_due_reason")).isNull();
    }

    /**
     * Review Q-5 (probe d10): the console ACTIVATE of a free MANUAL trial writes its plan's catalog price (0) on the ACTIVE row, as the
     * bridge activation does; its plan priced later does not make it a paying store, so a bridge move onto a paid plan locks it.
     */
    @Test
    void aFreeManualTrial_activatedByTheConsole_paysZero_andAPaidMoveLaterLocks() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14 WHERE id = ?", FREE);
        openOn(tenantId, FREE);
        assertThat(row()).startsWith("TRIALING/FULL/MANUAL/plan=" + FREE + "/price=null/");
        MockHttpServletResponse act = asAdmin(post("/api/v1/platform/billing/subscriptions/" + slug + "/actions").header("Idempotency-Key", idem())
                .contentType("application/json"), "{\"action\":\"ACTIVATE\",\"reason\":\"Opened by the platform for the test\",\"expectedVersion\":"
                + subVersion() + "}");
        assertThat(act.getStatus()).as(act.getContentAsString()).isEqualTo(200);
        assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + FREE + "/price=0/");
        exec("UPDATE master.plans SET monthly_price_pesewas = 5000 WHERE id = ?", FREE);
        assertThat(move("{\"planId\":" + PAID + "}").getStatus()).isEqualTo(200);
        entitlementCache.evictTenant(tenantId);
        assertLockedOn("PAYSTACK", "TEST");
    }

    /** Review Q-5: the console ACTIVATE of an ANNUAL MANUAL trial on a paid plan writes the plan's discounted annual catalog price. */
    @Test
    void aPaidAnnualManualTrial_activatedByTheConsole_paysItsPlansAnnualCatalogPrice() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14 WHERE id = ?", PAID);
        openOn(tenantId, PAID);
        exec("UPDATE master.tenant_subscriptions SET billing_interval = 'ANNUAL' WHERE tenant_id = ?", tenantId);
        long annual = com.example.perfume_budget.platform.plan.PlanPricing.derive(paidPrice,
                (int) scalar("SELECT annual_discount_percent FROM master.plans WHERE id = ?", PAID)).annualPricePesewas();
        MockHttpServletResponse act = asAdmin(post("/api/v1/platform/billing/subscriptions/" + slug + "/actions").header("Idempotency-Key", idem())
                .contentType("application/json"), "{\"action\":\"ACTIVATE\",\"reason\":\"Opened by the platform for the test\",\"expectedVersion\":"
                + subVersion() + "}");
        assertThat(act.getStatus()).as(act.getContentAsString()).isEqualTo(200);
        assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + PAID + "/price=" + annual + "/");
    }

    MockHttpServletResponse console(String action, String extra) throws Exception {
        return asAdmin(post("/api/v1/platform/billing/subscriptions/" + slug + "/actions").header("Idempotency-Key", idem())
                .contentType("application/json"), "{\"action\":\"" + action + "\",\"reason\":\"Changed by the platform for the test\","
                + extra + "\"expectedVersion\":" + subVersion() + "}");
    }

    /**
     * Review Q-4 (every path, not only the bridge): the console CHANGE_PLAN of a MANUAL trial leaves it TRIALING with no frozen price,
     * and the console CANCEL_NOW of an ACTIVE MANUAL row at a price leaves an ended row with none.
     */
    @Test
    void theConsoleChangePlanOfAManualTrial_andTheCancelOfAManualRow_leaveNoFrozenPrice() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14 WHERE id = ?", PAID);
        openOn(tenantId, PAID);
        MockHttpServletResponse change = console("CHANGE_PLAN", "\"planId\":" + OTHER + ",");
        assertThat(change.getStatus()).as(change.getContentAsString()).isEqualTo(200);
        assertThat(row()).startsWith("TRIALING/FULL/MANUAL/plan=" + OTHER + "/price=null/");
        putPaidManual(PAID);
        assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + PAID + "/price=" + paidPrice + "/");
        MockHttpServletResponse cancel = console("CANCEL_NOW", "");
        assertThat(cancel.getStatus()).as(cancel.getContentAsString()).isEqualTo(200);
        assertThat(row()).startsWith("CANCELED/READ_ONLY/MANUAL/plan=" + PAID + "/price=null/");
    }

    /**
     * The NO_CARD grace after a complimentary term keeps the grant's price (7.9, 8.7: it is charged that price), and a bridge plan
     * move of that MANUAL grace clears it (review Q-2, mutant Y2): it then follows the new plan's catalog.
     */
    @Test
    void aNoCardGraceAfterAComplimentaryTerm_keepsTheGrantsPrice_untilABridgePlanMoveClearsIt() throws Exception {
        exec("UPDATE master.plans SET trial_days = 14 WHERE id = ?", PAID);
        openOn(tenantId, PAID);
        com.example.perfume_budget.platform.billing.audit.BillingActor sys = com.example.perfume_budget.platform.billing.audit.BillingActor.SYSTEM;
        stateService.submit(tenantId, com.example.perfume_budget.platform.billing.state.BillingEvent.of(
                com.example.perfume_budget.platform.billing.state.BillingEventType.COMPLIMENTARY_GRANTED, now)
                .withPlan(PAID, com.example.perfume_budget.platform.billing.state.BillingInterval.MONTHLY).withLockedPrice(paidPrice), sys, null, "grant");
        stateService.submit(tenantId, com.example.perfume_budget.platform.billing.state.BillingEvent.of(
                com.example.perfume_budget.platform.billing.state.BillingEventType.COMPLIMENTARY_ENDED, now).withHasCard(false)
                .withGraceEndsAt(now.plus(java.time.Duration.ofDays(6))), sys, null, "grant ended");
        assertThat(row()).startsWith("PAST_DUE/GRACE/MANUAL/plan=" + PAID + "/price=" + paidPrice + "/");
        assertThat(move("{\"planId\":" + OTHER + "}").getStatus()).isEqualTo(200);
        assertThat(row()).startsWith("PAST_DUE/GRACE/MANUAL/plan=" + OTHER + "/price=null/");
        assertThat(assigned()).isZero();
    }

    /** Review Q-5: the console ACTIVATE of a row that has a price (a store awaiting activation, E21) keeps it after a catalog cut. */
    @Test
    void theConsoleActivateOfAStoreAwaitingActivation_keepsThePriceLockedAtSignup() throws Exception {
        exec("UPDATE master.plans SET trial_days = 0 WHERE id = ?", PAID);
        openOn(tenantId, PAID);
        assertThat(row()).startsWith("AWAITING_PAYMENT/LOCKED/MANUAL/plan=" + PAID + "/price=" + paidPrice + "/");
        exec("UPDATE master.plans SET monthly_price_pesewas = ? WHERE id = ?", paidPrice - 10000, PAID);
        MockHttpServletResponse act = console("ACTIVATE", "");
        assertThat(act.getStatus()).as(act.getContentAsString()).isEqualTo(200);
        assertThat(row()).startsWith("ACTIVE/FULL/MANUAL/plan=" + PAID + "/price=" + paidPrice + "/");
    }
}
