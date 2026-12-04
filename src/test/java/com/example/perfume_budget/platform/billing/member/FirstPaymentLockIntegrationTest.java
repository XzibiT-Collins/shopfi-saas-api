package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.example.perfume_budget.entitlement.EntitlementCache;
import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.example.perfume_budget.support.TestPlans;
import com.example.perfume_budget.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * PLAN-07a (billing.md 7.13): a store created without a free trial is AWAITING_PAYMENT / LOCKED. Its staff get ONE error,
 * {@code 402 FIRST_PAYMENT_REQUIRED}, everywhere except billing, the plan panel, sign-in/out and own profile, and the public storefront
 * reads; customers and anonymous callers are never affected; billing off or our keys not verified keep the lock (PLAN-08c), only the
 * summary's lockReason changes. The
 * member pays with {@code POST /first-payment}: idempotent, never two charges, verify-only outcome, the period starts at the payment,
 * a decline keeps the lock, a flagged charge waits for ops. The billing round never charges it.
 */
class FirstPaymentLockIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final long GROWTH = TestPlans.GROWTH_ID;
    static final long LOCK = 39900;
    static final String ADMIN_ROUTE = "/api/v1/admin/front-desk/users";
    static final String STAFF_ROUTE = "/api/v1/admin/notifications/unread-count";

    @Autowired EntitlementCache entitlementCache;
    @Autowired com.example.perfume_budget.platform.billing.state.SubscriptionStateService stateService;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billfirstpay");
    }

    @AfterEach
    void unlock() {
        exec("UPDATE master.billing_paystack_credentials SET status = 'VERIFIED', failure_code = NULL WHERE environment = 'TEST'");
        exec("UPDATE master.tenants SET access_state = 'FULL', subscription_status = 'TRIALING' WHERE id = ?", tenantId);
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        entitlementCache.evictTenant(tenantId);
    }

    /** The state E21 writes (5.5 item 3): AWAITING_PAYMENT / NONE / LOCKED, PAYSTACK, Growth monthly at 399.00, no dates. */
    void putAwaiting() {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, billing_interval, lifecycle_status, payment_status, access_state, "
                + "billing_mode, environment, locked_price_pesewas) VALUES (?, ?, 'MONTHLY', 'AWAITING_PAYMENT', 'NONE', 'LOCKED', 'PAYSTACK', 'TEST', ?)",
                tenantId, GROWTH, LOCK);
        exec("UPDATE master.tenants SET plan_id = ?, subscription_status = 'PAST_DUE', access_state = 'LOCKED', billing_managed = TRUE, "
                + "trial_ends_at = NULL WHERE id = ?", GROWTH, tenantId);
        entitlementCache.evictTenant(tenantId);
    }

    /** PLAN-08c: the state E21 writes without the card step (billing off at signup): a MANUAL row, no environment, awaiting activation. */
    void putAwaitingManual() {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, billing_interval, lifecycle_status, payment_status, access_state, "
                + "billing_mode, locked_price_pesewas) VALUES (?, ?, 'MONTHLY', 'AWAITING_PAYMENT', 'NONE', 'LOCKED', 'MANUAL', ?)",
                tenantId, GROWTH, LOCK);
        exec("UPDATE master.tenants SET plan_id = ?, subscription_status = 'PAST_DUE', access_state = 'LOCKED', billing_managed = FALSE, "
                + "trial_ends_at = NULL WHERE id = ?", GROWTH, tenantId);
        entitlementCache.evictTenant(tenantId);
    }

    String sb(int generation, int attempt) {
        return "sub-t-" + tenantId + "-sb-" + generation + "-" + attempt;
    }

    MockHttpServletResponse at(Cookie who, String path) throws Exception {
        return as(who, get(path), null, null);
    }

    void assertLocked(MockHttpServletResponse r) throws Exception {
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(402);
        assertThat(r.getContentAsString()).isEqualTo("{\"description\":\"Complete your first payment to open your store.\",\"data\":{\"code\":\"FIRST_PAYMENT_REQUIRED\"}}");
        conforms("CodeErrorEnvelope", r);
    }

    MockHttpServletResponse pay(String key) throws Exception {
        return adminPost("/first-payment", null, key);
    }

    // ------------------------------------------------------------------------------------------------ the lock

    @Test
    void aLockedStore_refusesEveryAdminRouteWithTheOneCode_butBillingPlanPanelAuthAndStorefrontReadsWork() throws Exception {
        assertThat(at(adminCookie2, ADMIN_ROUTE).getStatus()).as("unlocked first").isEqualTo(200);
        putAwaiting();
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        assertLocked(at(adminCookie2, STAFF_ROUTE));
        assertLocked(as(adminCookie2, post("/api/v1/category/add-category"), "{\"name\":\"X\"}", null));
        assertLocked(at(adminCookie2, "/api/v1/product/admin/listing"));
        // exempt: billing, the plan panel, the own profile, the public storefront reads
        assertThat(adminGet("/summary").getStatus()).isEqualTo(200);
        assertThat(adminGet("/card").getStatus()).isEqualTo(200);
        assertThat(adminGet("/payments").getStatus()).isEqualTo(200);
        MockHttpServletResponse panel = at(adminCookie2, "/api/v1/admin/subscription");
        assertThat(panel.getStatus()).isEqualTo(200);
        assertThat(body(panel).at("/data/readOnly").asBoolean()).as("the lock is not read-only mode (3.4)").isFalse();
        assertThat(body(panel).at("/data/status").asText()).isEqualTo("PAST_DUE");
        assertThat(at(adminCookie2, "/api/v1/auth/me").getStatus()).isEqualTo(200);
        for (String read : List.of("/api/v1/product/listing", "/api/v1/product/featured", "/api/v1/category/all", "/api/v1/theme")) {
            assertThat(at(adminCookie2, read).getStatus()).as("staff cookie on " + read).isNotEqualTo(402);
            assertThat(at(null, read).getStatus()).as("anonymous " + read).isNotEqualTo(402);
        }
    }

    @Test
    void frontDesk_isLockedToo_evenOnAnAdminOnlyRoute_402BeforeTheMethod403_andSeesTheBannerOnly() throws Exception {
        Cookie fd = frontDeskCookie();
        assertThat(at(fd, ADMIN_ROUTE).getStatus()).as("unlocked: the method rule").isEqualTo(403);
        putAwaiting();
        assertLocked(at(fd, STAFF_ROUTE));
        assertLocked(at(fd, ADMIN_ROUTE));
        MockHttpServletResponse s = at(fd, B + "/summary");
        assertThat(s.getStatus()).isEqualTo(200);
        conforms("BillingSummaryEnvelope", s);
        assertThat(body(s).at("/data/view").asText()).isEqualTo("BANNER");
        assertThat(body(s).at("/data/accessState").asText()).isEqualTo("LOCKED");
        assertThat(body(s).at("/data/banners/0/kind").asText()).isEqualTo("FIRST_PAYMENT_REQUIRED");
        assertThat(body(s).at("/data/banners/0/params").size()).as("no amount, no card for FRONT_DESK").isZero();
        assertThat(as(fd, post(B + "/first-payment"), null, idem()).getStatus()).as("only the owner pays").isEqualTo(403);
    }

    @Test
    void customersAndAnonymousCallers_areNeverLocked() throws Exception {
        putAwaiting();
        Cookie customer = customerCookie();
        assertThat(at(customer, "/api/v1/cart").getStatus()).isNotEqualTo(402);
        assertThat(at(customer, "/api/v1/auth/me").getStatus()).isEqualTo(200);
        assertThat(at(customer, "/api/v1/product/listing").getStatus()).isEqualTo(200);
        assertThat(at(null, "/api/v1/product/listing").getStatus()).isEqualTo(200);
        assertThat(at(null, ADMIN_ROUTE).getStatus()).as("anonymous: 401 as ever").isEqualTo(401);
    }

    /**
     * PLAN-08c AC2 / AC3 (owner decision 2026-12-02): an UNPAID store is always LOCKED. A platform fault (our keys not VERIFIED) keeps
     * the lock with lockReason PAYMENTS_UNAVAILABLE and nothing to pay; billing off keeps it with ACTIVATION_REQUIRED; it is payable
     * (PAYMENT_REQUIRED) again as soon as billing works. Same 402 and exemptions in every case; nothing is written.
     */
    @Test
    void anUnpaidStore_staysLocked_duringAPlatformFault_andWithBillingOff_onlyTheLockReasonChanges() throws Exception {
        putAwaiting();
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        assertThat(lockReason(summary())).isEqualTo("PAYMENT_REQUIRED");
        exec("UPDATE master.billing_paystack_credentials SET status = 'FAILED', failure_code = 'KEY_REJECTED' WHERE environment = 'TEST'");
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        assertLocked(at(adminCookie2, STAFF_ROUTE));
        assertThat(adminGet("/summary").getStatus()).as("the exemptions are unchanged").isEqualTo(200);
        JsonNode fault = summary();
        assertThat(lockReason(fault)).isEqualTo("PAYMENTS_UNAVAILABLE");
        assertThat(fault.at("/actions/canMakeFirstPayment").asBoolean()).isFalse();
        assertThat(fault.at("/banners/0/kind").asText()).isEqualTo("FIRST_PAYMENT_REQUIRED");
        MockHttpServletResponse refused = pay(idem());
        assertThat(refused.getStatus()).as("the member cannot pay now").isEqualTo(409);
        assertThat(body(refused).at("/data/code").asText()).isEqualTo("BILLING_NOT_CONFIGURED");
        exec("UPDATE master.billing_paystack_credentials SET status = 'VERIFIED', failure_code = NULL WHERE environment = 'TEST'");
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        JsonNode back = summary();
        assertThat(lockReason(back)).as("payable again as soon as billing works").isEqualTo("PAYMENT_REQUIRED");
        assertThat(back.at("/actions/canMakeFirstPayment").asBoolean()).isTrue();
        setting("billingEnabled", false);
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        JsonNode off = summary();
        assertThat(lockReason(off)).isEqualTo("ACTIVATION_REQUIRED");
        assertThat(off.at("/actions/canMakeFirstPayment").asBoolean()).isFalse();
        assertThat(off.at("/state/accessState").asText()).isEqualTo("LOCKED");
        MockHttpServletResponse offPay = pay(idem());
        assertThat(offPay.getStatus()).isEqualTo(409);
        assertThat(body(offPay).at("/data/code").asText()).isEqualTo("BILLING_NOT_CONFIGURED");
        assertThat(subscriptionField("lifecycle_status")).as("nothing was written").isEqualTo("AWAITING_PAYMENT");
        assertThat(subscriptionField("access_state")).isEqualTo("LOCKED");
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
        setting("billingEnabled", true);
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        assertThat(lockReason(summary())).isEqualTo("PAYMENT_REQUIRED");
    }

    /** PLAN-08c AC2: a store that has ALREADY paid keeps the 2026-11-28 rule: full access during our outage (and with billing off). */
    @Test
    void aPaidStore_keepsFullAccess_duringAPlatformFault_andWithBillingOff() throws Exception {
        putAwaiting();
        assertThat(pay(idem()).getStatus()).isEqualTo(200);
        assertThat(at(adminCookie2, ADMIN_ROUTE).getStatus()).isEqualTo(200);
        exec("UPDATE master.billing_paystack_credentials SET status = 'FAILED', failure_code = 'KEY_REJECTED' WHERE environment = 'TEST'");
        entitlementCache.evictTenant(tenantId);
        MockHttpServletResponse r = at(adminCookie2, ADMIN_ROUTE);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(lockReason(summary())).as("not awaiting: no lock reason").isNull();
        setting("billingEnabled", false);
        assertThat(at(adminCookie2, ADMIN_ROUTE).getStatus()).isEqualTo(200);
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    /**
     * PLAN-08c AC1 as amended by PLAN-08g (owner request 2026-12-03): a store created without the card step (MANUAL) and no trial is
     * LOCKED, never read-only or open. While billing is on and the keys are VERIFIED its owner can pay it (lockReason PAYMENT_REQUIRED,
     * canMakeFirstPayment with a card on file); keys not verified give PAYMENTS_UNAVAILABLE and billing off ACTIVATION_REQUIRED, both
     * with nothing to pay (409 BILLING_NOT_CONFIGURED) and nothing written. The billing round never charges it.
     */
    @Test
    void aManualStoreAwaitingItsFirstPayment_isLocked_payableOnlyWhileBillingWorks_neverChargedByTheRound() throws Exception {
        putAwaitingManual();
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        assertLocked(as(adminCookie2, post("/api/v1/category/add-category"), "{\"name\":\"X\"}", null));
        assertThat(adminGet("/summary").getStatus()).isEqualTo(200);
        assertThat(at(adminCookie2, "/api/v1/auth/me").getStatus()).isEqualTo(200);
        MockHttpServletResponse panel = at(adminCookie2, "/api/v1/admin/subscription");
        assertThat(panel.getStatus()).isEqualTo(200);
        assertThat(body(panel).at("/data/readOnly").asBoolean()).as("locked, never read-only").isFalse();
        JsonNode s = summary();
        assertThat(s.get("billingMode").asText()).isEqualTo("MANUAL");
        assertThat(s.at("/state/accessState").asText()).isEqualTo("LOCKED");
        assertThat(lockReason(s)).as("PLAN-08g: payable by its owner").isEqualTo("PAYMENT_REQUIRED");
        assertThat(s.at("/actions/canMakeFirstPayment").asBoolean()).as("a card is on file").isTrue();
        assertThat(s.at("/actions/canSubscribe").asBoolean()).isFalse();
        assertThat(s.at("/banners/0/kind").asText()).isEqualTo("FIRST_PAYMENT_REQUIRED");
        round.runOnce(billingClock.now().plus(Duration.ofDays(40)));
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).as("never charged by the round").isEmpty();
        // keys not verified: a platform fault, nothing to pay
        exec("UPDATE master.billing_paystack_credentials SET status = 'FAILED', failure_code = 'KEY_REJECTED' WHERE environment = 'TEST'");
        JsonNode fault = summary();
        assertThat(lockReason(fault)).isEqualTo("PAYMENTS_UNAVAILABLE");
        assertThat(fault.at("/actions/canMakeFirstPayment").asBoolean()).isFalse();
        MockHttpServletResponse refused = pay(idem());
        assertThat(refused.getStatus()).isEqualTo(409);
        assertThat(body(refused).at("/data/code").asText()).isEqualTo("BILLING_NOT_CONFIGURED");
        conforms("CodeErrorEnvelope", refused);
        exec("UPDATE master.billing_paystack_credentials SET status = 'VERIFIED', failure_code = NULL WHERE environment = 'TEST'");
        // billing off: only the platform admin opens it
        setting("billingEnabled", false);
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        JsonNode off = summary();
        assertThat(lockReason(off)).isEqualTo("ACTIVATION_REQUIRED");
        assertThat(off.at("/actions/canMakeFirstPayment").asBoolean()).isFalse();
        MockHttpServletResponse offPay = pay(idem());
        assertThat(offPay.getStatus()).isEqualTo(409);
        assertThat(body(offPay).at("/data/code").asText()).isEqualTo("BILLING_NOT_CONFIGURED");
        assertThat(subscriptionField("payment_status")).as("nothing written").isEqualTo("NONE");
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
        assertThat(subscriptionField("environment")).isNull();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose <> 'CARD_VERIFY'", tenantId)).isZero();
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
        setting("billingEnabled", true);
        assertThat(lockReason(summary())).isEqualTo("PAYMENT_REQUIRED");
    }

    /** PLAN-07a review L3 (R04): the PLAN-01 bridge never rewrites a store awaiting its first payment, PAYSTACK or MANUAL. */
    @Test
    void thePlan01Bridge_refusesAStoreAwaitingItsFirstPayment_inBothModes() throws Exception {
        for (boolean manual : new boolean[]{false, true}) {
            if (manual) {
                putAwaitingManual();
            } else {
                putAwaiting();
            }
            for (var target : com.example.perfume_budget.platform.enums.SubscriptionStatus.values()) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> stateService.applyBridge(tenantId, GROWTH, target, null,
                                billingClock.now(), com.example.perfume_budget.platform.billing.audit.BillingActor.SYSTEM, "bridge"))
                        .as(target + (manual ? " MANUAL" : " PAYSTACK"))
                        .isInstanceOfSatisfying(com.example.perfume_budget.exception.ApiCodeException.class,
                                e -> assertThat(e.getCode()).isEqualTo("BILLING_MANAGED"));
            }
            assertThat(subscriptionField("lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
            assertThat(subscriptionField("access_state")).isEqualTo("LOCKED");
            assertLocked(at(adminCookie2, ADMIN_ROUTE));
        }
    }

    /**
     * PLAN-08c (coordinator point 2): the FIRST_PAYMENT_REQUIRED banner is present for all three reasons and for both roles; the
     * FRONT_DESK banner view carries no reason and no actions; first-payment answers 409 BILLING_NOT_CONFIGURED whenever it cannot pay.
     */
    @Test
    void theLockBanner_isShownForEveryReason_toAdminAndFrontDesk() throws Exception {
        Cookie fd = frontDeskCookie();
        String[] reasons = {"PAYMENT_REQUIRED", "PAYMENTS_UNAVAILABLE", "ACTIVATION_REQUIRED", "PAYMENT_REQUIRED"}; // PLAN-08g: MANUAL, billing on
        for (int i = 0; i < reasons.length; i++) {
            if (i == 3) {
                setting("billingEnabled", true);
                putAwaitingManual();
            } else {
                putAwaiting();
            }
            if (i == 1) {
                exec("UPDATE master.billing_paystack_credentials SET status = 'FAILED', failure_code = 'KEY_REJECTED' WHERE environment = 'TEST'");
            }
            if (i == 2) {
                exec("UPDATE master.billing_paystack_credentials SET status = 'VERIFIED', failure_code = NULL WHERE environment = 'TEST'");
                setting("billingEnabled", false);
            }
            JsonNode admin = summary();
            assertThat(lockReason(admin)).as("case " + i).isEqualTo(reasons[i]);
            assertThat(admin.at("/banners/0/kind").asText()).as("ADMIN, " + reasons[i]).isEqualTo("FIRST_PAYMENT_REQUIRED");
            MockHttpServletResponse front = at(fd, B + "/summary");
            assertThat(front.getStatus()).isEqualTo(200);
            conforms("BillingSummaryEnvelope", front);
            JsonNode f = body(front).get("data");
            assertThat(f.get("view").asText()).isEqualTo("BANNER");
            assertThat(f.get("accessState").asText()).isEqualTo("LOCKED");
            assertThat(f.at("/banners/0/kind").asText()).as("FRONT_DESK, " + reasons[i]).isEqualTo("FIRST_PAYMENT_REQUIRED");
            assertThat(f.has("actions")).as("FRONT_DESK gets no reason").isFalse();
            assertThat(f.toString()).doesNotContain("lockReason");
            if (i == 1 || i == 2) {
                MockHttpServletResponse r = pay(idem());
                assertThat(r.getStatus()).as(reasons[i]).isEqualTo(409);
                assertThat(body(r).at("/data/code").asText()).as(reasons[i]).isEqualTo("BILLING_NOT_CONFIGURED");
            }
        }
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
    }

    /** PLAN-08c: lockReason is null for every store that is not awaiting its first payment, in every billing mode. */
    static String lockReason(JsonNode summary) {
        JsonNode r = summary.at("/actions/lockReason");
        assertThat(r.isMissingNode()).as("lockReason is always present (null when not locked)").isFalse();
        return r.isNull() ? null : r.asText();
    }

    /** Only LOCKED is the lock: a store in grace or read-only (an unpaid renewal, billing.md 3.4) keeps its own rules, never the 402. */
    @Test
    void graceAndReadOnlyStores_areNeverAnsweredWithTheFirstPaymentLock() throws Exception {
        for (String access : List.of("GRACE", "READ_ONLY")) {
            exec("UPDATE master.tenants SET access_state = ?, billing_managed = TRUE WHERE id = ?", access, tenantId);
            entitlementCache.evictTenant(tenantId);
            MockHttpServletResponse r = at(adminCookie2, ADMIN_ROUTE);
            assertThat(r.getStatus()).as(access + " -> " + r.getContentAsString()).isEqualTo(200);
            assertThat(r.getContentAsString()).doesNotContain("FIRST_PAYMENT_REQUIRED");
        }
    }

    @Test
    void oneTenantsLock_neverLocksOrUnlocksAnother() throws Exception {
        TestTenant mine = tenant;
        TestTenant other = tenants.ensureTenant("billfirstother");
        long otherAdmin = scalar("SELECT id FROM " + other.schemaName() + ".users WHERE email = ?", other.adminEmail());
        tenant = other;
        Cookie otherCookie = cookieFor(other.adminEmail(), "ADMIN", otherAdmin);
        tenant = mine;
        putAwaiting();
        try {
            tenant = other;
            assertThat(at(otherCookie, ADMIN_ROUTE).getStatus()).as("the other store is open").isEqualTo(200);
            tenant = mine;
            assertLocked(at(adminCookie2, ADMIN_ROUTE));
            // my cookie on the other store's host is not a staff session there (401), never its lock or mine
            tenant = other;
            assertThat(at(adminCookie2, ADMIN_ROUTE).getStatus()).isEqualTo(401);
        } finally {
            tenant = mine;
        }
    }

    // ------------------------------------------------------------------------------------------------ the summary

    @Test
    void theSummaryOfALockedStore_exposesTheState_theBanner_theAmount_andTheAction() throws Exception {
        putAwaiting();
        JsonNode s = summary();
        assertThat(s.at("/state/lifecycleStatus").asText()).isEqualTo("AWAITING_PAYMENT");
        assertThat(s.at("/state/accessState").asText()).isEqualTo("LOCKED");
        assertThat(s.at("/state/paymentStatus").asText()).isEqualTo("NONE");
        assertThat(s.at("/banners/0/kind").asText()).isEqualTo("FIRST_PAYMENT_REQUIRED");
        assertThat(s.at("/banners/0/severity").asText()).isEqualTo("CRITICAL");
        assertThat(s.at("/banners/0/dismissible").asBoolean()).isFalse();
        assertThat(s.at("/banners/0/params/amountPesewas").asLong()).isEqualTo(LOCK);
        assertThat(s.at("/banners/0/params/cardOnFile").asBoolean()).isTrue();
        assertThat(s.at("/nextBilling/reason").asText()).isEqualTo("FIRST_PAYMENT");
        assertThat(s.at("/nextBilling/amountPesewas").asLong()).isEqualTo(LOCK);
        assertThat(s.at("/actions/canMakeFirstPayment").asBoolean()).isTrue();
        assertThat(lockReason(s)).isEqualTo("PAYMENT_REQUIRED");
        for (String flag : List.of("canChangePlan", "canCancel", "canReactivate", "canRetryPayment", "canSubscribe")) {
            assertThat(s.at("/actions/" + flag).asBoolean()).as(flag).isFalse();
        }
        exec("UPDATE master.billing_authorizations SET status = 'DEACTIVATED', authorization_code_encrypted = NULL, signature_hmac = NULL WHERE tenant_id = ?", tenantId);
        JsonNode noCard = summary();
        assertThat(noCard.at("/actions/canMakeFirstPayment").asBoolean()).isFalse();
        assertThat(noCard.at("/banners/0/params/cardOnFile").asBoolean()).isFalse();
    }

    // ------------------------------------------------------------------------------------------------ the first payment

    @Test
    void firstPayment_success_opensTheStoreAtOnce_periodStartsAtThePayment_E24() throws Exception {
        putAwaiting();
        MockHttpServletResponse r = pay(idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("SubscribeResultEnvelope", r);
        assertThat(body(r).at("/data/outcome").asText()).isEqualTo("APPLIED");
        assertThat(body(r).at("/data/payment/reference").asText()).isEqualTo(sb(1, 1));
        assertThat(body(r).at("/data/payment/purpose").asText()).isEqualTo("RENEWAL");
        assertThat(body(r).at("/data/payment/amountPesewas").asLong()).isEqualTo(LOCK);
        assertThat(body(r).at("/data/summary/state/accessState").asText()).isEqualTo("FULL");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("FULL");
        assertThat(string("SELECT subscription_status FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("ACTIVE");
        assertThat(instant("period_start", "tenant_subscriptions")).isBetween(now, now.plusSeconds(5));
        assertThat(instant("period_end", "tenant_subscriptions")).isEqualTo(instant("period_start", "tenant_subscriptions")
                .atZone(java.time.ZoneOffset.UTC).plusMonths(1).toInstant());
        assertThat(instant("next_billing_at", "tenant_subscriptions")).isEqualTo(instant("period_end", "tenant_subscriptions"));
        assertThat(fake.chargesCreated(sb(1, 1))).isEqualTo(1);
        assertThat(at(adminCookie2, ADMIN_ROUTE).getStatus()).as("full access at once: the cache was evicted on commit").isEqualTo(200);
        assertThat(summary().get("banners").toString()).doesNotContain("FIRST_PAYMENT_REQUIRED");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'PAYMENT_SUCCEEDED'", tenantId)).isEqualTo(1);
        // after success: nothing due, never a second charge
        MockHttpServletResponse again = pay(idem());
        assertThat(again.getStatus()).isEqualTo(409);
        assertThat(body(again).at("/data/reason").asText()).isEqualTo("NOTHING_DUE");
        conforms("ChangeNotAllowedEnvelope", again);
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND status = 'SUCCESS' AND purpose <> 'CARD_VERIFY'", tenantId)).isEqualTo(1);
    }

    /** PLAN-07a review L3 (R11): the first payment charges the price LOCKED at signup, never the live catalog price. */
    @Test
    void firstPayment_chargesThePriceLockedAtSignup_notTheCatalogPriceChangedSince() throws Exception {
        putAwaiting();
        exec("UPDATE master.plans SET monthly_price_pesewas = 59900 WHERE id = ?", GROWTH);
        publicPlanCache.evict();
        assertThat(summary().at("/nextBilling/amountPesewas").asLong()).isEqualTo(LOCK);
        MockHttpServletResponse r = pay(idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/payment/amountPesewas").asLong()).isEqualTo(LOCK);
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", sb(1, 1))).isEqualTo(LOCK);
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo(String.valueOf(LOCK));
    }

    /** PLAN-07a review L2: the first payment has the same MAX_CHARGE_PESEWAS cap as subscribe: nothing is charged above it. */
    @Test
    void firstPayment_aboveTheChargeCap_isRefused_nothingCharged() throws Exception {
        putAwaiting();
        exec("UPDATE master.tenant_subscriptions SET locked_price_pesewas = ? WHERE tenant_id = ?", ChangeMath.MAX_CHARGE_PESEWAS + 1, tenantId);
        MockHttpServletResponse r = pay(idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(409);
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("PLAN_NOT_PURCHASABLE");
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
        assertThat(subscriptionField("payment_status")).isEqualTo("NONE");
        exec("UPDATE master.tenant_subscriptions SET locked_price_pesewas = ? WHERE tenant_id = ?", ChangeMath.MAX_CHARGE_PESEWAS, tenantId);
        assertThat(pay(idem()).getStatus()).as("exactly the cap is allowed").isEqualTo(200);
    }

    @Test
    void firstPayment_sameKey_replaysTheAnswer_neverASecondCharge() throws Exception {
        putAwaiting();
        String key = idem();
        MockHttpServletResponse a = pay(key);
        MockHttpServletResponse b = pay(key);
        assertThat(a.getStatus()).isEqualTo(200);
        assertThat(b.getStatus()).isEqualTo(200);
        assertThat(b.getContentAsString()).isEqualTo(a.getContentAsString());
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
        assertThat(pay(null).getStatus()).as("Idempotency-Key required").isEqualTo(400);
    }

    @Test
    void firstPayment_declined_keepsTheLock_noGrace_replayedForTheKey_thenANewAttemptOpensTheStore() throws Exception {
        putAwaiting();
        fake.script("sub-t-" + tenantId + "-sb", FakeOutcome.DECLINED);
        String key = idem();
        MockHttpServletResponse r = pay(key);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(409);
        conforms("PaymentFailedEnvelope", r);
        assertThat(body(r).get("description").asText()).isEqualTo("The payment was declined. Your store stays locked until a payment succeeds. Update your card and try again.");
        assertThat(body(r).at("/data/payment/status").asText()).isEqualTo("FAILED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(subscriptionField("payment_status")).isEqualTo("FAILED");
        assertThat(subscriptionField("access_state")).isEqualTo("LOCKED");
        assertThat(subscriptionField("grace_started_at")).as("a declined first payment starts no grace").isNull();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'PAYMENT_FAILED'", tenantId)).isZero();
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        // the same key replays the decline, never charges again
        MockHttpServletResponse replay = pay(key);
        assertThat(replay.getStatus()).isEqualTo(409);
        assertThat(replay.getContentAsString()).isEqualTo(r.getContentAsString());
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
        assertThat(summary().at("/actions/canMakeFirstPayment").asBoolean()).as("the member may pay again").isTrue();
        // a new key: the next attempt of the same generation, and the store opens
        MockHttpServletResponse ok = pay(idem());
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
        assertThat(body(ok).at("/data/payment/reference").asText()).isEqualTo(sb(1, 2));
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(at(adminCookie2, ADMIN_ROUTE).getStatus()).isEqualTo(200);
    }

    @Test
    void firstPayment_unknownOutcome_is202_staysLocked_noSecondChargeInFlight_thenTheVerifiedWebhookOpensTheStore() throws Exception {
        putAwaiting();
        fake.script("sub-t-" + tenantId + "-sb", FakeOutcome.DELAYED);
        fake.delayedSeconds(3600);
        MockHttpServletResponse r = pay(idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        conforms("SubscribeResultEnvelope", r);
        assertThat(body(r).at("/data/outcome").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(subscriptionField("payment_status")).isEqualTo("PENDING");
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        MockHttpServletResponse second = pay(idem());
        assertThat(second.getStatus()).isEqualTo(409);
        assertThat(body(second).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(summary().at("/actions/canMakeFirstPayment").asBoolean()).isFalse();
        // nothing else charges it in the meantime
        round.runOnce(now.plus(Duration.ofDays(2)));
        assertThat(fake.chargesCreated(sb(1, 1))).isEqualTo(1);
        long amount = scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", sb(1, 1));
        fake.seedTransaction(sb(1, 1), amount, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 8301, sb(1, 1), amount, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(at(adminCookie2, ADMIN_ROUTE).getStatus()).isEqualTo(200);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND status = 'SUCCESS' AND purpose <> 'CARD_VERIFY'", tenantId)).isEqualTo(1);
    }

    @Test
    void firstPayment_verifiedButFlagged_isUnderReview_staysLocked_andIsNeverChargedAgain() throws Exception {
        putAwaiting();
        fake.script("sub-t-" + tenantId + "-sb", FakeOutcome.WRONG_AMOUNT);
        MockHttpServletResponse r = pay(idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        assertThat(body(r).at("/data/outcome").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE reference = ? AND flagged", sb(1, 1))).isEqualTo(1);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(subscriptionField("access_state")).isEqualTo("LOCKED");
        assertLocked(at(adminCookie2, ADMIN_ROUTE));
        JsonNode s = summary();
        assertThat(s.get("banners").toString()).contains("PAYMENT_UNDER_REVIEW").contains("FIRST_PAYMENT_REQUIRED");
        assertThat(s.at("/actions/canMakeFirstPayment").asBoolean()).isFalse();
        MockHttpServletResponse again = pay(idem());
        assertThat(again.getStatus()).isEqualTo(409);
        assertThat(body(again).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(body(again).at("/data/reason").asText()).isEqualTo("PAYMENT_UNDER_REVIEW");
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
    }

    @Test
    void firstPayment_refusals_noCard_roles_andTheOtherMemberActions() throws Exception {
        putAwaiting();
        assertThat(as(customerCookie(), post(B + "/first-payment"), null, idem()).getStatus()).isEqualTo(403);
        // the other member actions while awaiting (7.13.4)
        MockHttpServletResponse cancel = adminPost("/cancel", "{\"reason\":\"no\"}");
        assertThat(cancel.getStatus()).as(cancel.getContentAsString()).isEqualTo(409);
        assertThat(body(cancel).at("/data/reason").asText()).isEqualTo("NOT_ACTIVE");
        MockHttpServletResponse retry = adminPost("/retry-payment", null);
        assertThat(retry.getStatus()).isEqualTo(409);
        assertThat(body(retry).at("/data/reason").asText()).isEqualTo("NOTHING_DUE");
        MockHttpServletResponse sub = adminPost("/subscribe", "{\"planId\":" + GROWTH + ",\"interval\":\"MONTHLY\"}", idem());
        assertThat(sub.getStatus()).isEqualTo(409);
        assertThat(body(sub).at("/data/code").asText()).isEqualTo("ALREADY_SUBSCRIBED");
        MockHttpServletResponse change = adminPost("/changes/preview", "{\"planId\":" + TestPlans.SCALE_ID + ",\"interval\":\"MONTHLY\"}");
        assertThat(change.getStatus()).isEqualTo(409);
        assertThat(body(change).at("/data/code").asText()).isEqualTo("CHANGE_NOT_ALLOWED");
        // no card on file
        exec("UPDATE master.billing_authorizations SET status = 'DEACTIVATED', authorization_code_encrypted = NULL, signature_hmac = NULL WHERE tenant_id = ?", tenantId);
        MockHttpServletResponse noCard = pay(idem());
        assertThat(noCard.getStatus()).isEqualTo(409);
        assertThat(body(noCard).at("/data/code").asText()).isEqualTo("CARD_REQUIRED");
        // a store that is open has nothing to pay
        storeCard(tenantId, FakeCard.SUCCESS);
        putActive(GROWTH, "MONTHLY", LOCK, now.minus(Duration.ofDays(3)));
        MockHttpServletResponse open = pay(idem());
        assertThat(open.getStatus()).isEqualTo(409);
        assertThat(body(open).at("/data/reason").asText()).isEqualTo("NOTHING_DUE");
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
    }

    @Test
    void replacingTheCardWhileLocked_onlyReplacesIt_nothingIsChargedUntilTheMemberPays() throws Exception {
        putAwaiting();
        MockHttpServletResponse init = adminPost("/card/initialize", null);
        assertThat(init.getStatus()).as(init.getContentAsString()).isEqualTo(200);
        String reference = body(init).at("/data/reference").asText();
        fake.completeCheckout(reference, FakeCard.SUCCESS);
        MockHttpServletResponse verify = adminPost("/card/verify", "{\"reference\":\"" + reference + "\"}");
        assertThat(verify.getStatus()).as(verify.getContentAsString()).isEqualTo(200);
        assertThat(body(verify).at("/data/retryPayment").isNull() || body(verify).at("/data/retryPayment").isMissingNode()).isTrue();
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).as("a card change is not a payment").isEmpty();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(pay(idem()).getStatus()).isEqualTo(200);
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    // ------------------------------------------------------------------------------------------------ jobs and legacy rows

    @Test
    void theBillingRound_neverChargesAStoreAwaitingItsFirstPayment() throws Exception {
        putAwaiting();
        List<Object> results = new ArrayList<>();
        for (int days : new int[]{0, 1, 14, 31, 400}) {
            results.add(round.runOnce(now.plus(Duration.ofDays(days))));
        }
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).as(results.toString()).isEmpty();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(subscriptionField("access_state")).isEqualTo("LOCKED");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ?", tenantId)).as("no reminder, no dunning").isZero();
    }

    /** AC7: a zero-length TRIALING row created before PLAN-07a is not migrated: the trial-end job charges it as before. */
    @Test
    void aLegacyZeroLengthTrial_isStillChargedByTheTrialEndJob_asBefore() throws Exception {
        putSubscription("TRIALING", "CURRENT", "FULL", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET plan_id = ?, billing_interval = 'MONTHLY', locked_price_pesewas = ?, trial_ends_at = ?::timestamptz, "
                + "next_billing_at = ?::timestamptz WHERE tenant_id = ?", GROWTH, LOCK, now.toString(), now.toString(), tenantId);
        round.runOnce(now.plusSeconds(1));
        assertThat(paymentStatus("sub-t-" + tenantId + "-tc-0-1")).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }
}
