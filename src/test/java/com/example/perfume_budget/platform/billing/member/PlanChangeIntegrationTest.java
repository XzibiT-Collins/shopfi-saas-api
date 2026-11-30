package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.plan.events.TenantSubscriptionChangedEvent;
import com.example.perfume_budget.support.TestPlans;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * BILL-03 AC1-AC3, AC6, AC9, AC10 (billing.md 6.3, 7.6, 7.7, 9.6): the preview (classification, exact charge, what changes, a bound
 * single-use token), the prorated UPGRADE (payment row first, charged through the fake Paystack, applied ONLY after the verified
 * success), a declined / unknown charge (plan unchanged, no grace), the scheduled DOWNGRADE / INTERVAL_CHANGE (one pending change),
 * the multi-change matrix of FR-12 and the idempotency, stale-preview and concurrency rules.
 */
class PlanChangeIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final long GROWTH = TestPlans.GROWTH_ID;
    static final long SCALE = TestPlans.SCALE_ID;
    static final long STARTER = TestPlans.STARTER_ID;
    @org.springframework.beans.factory.annotation.Autowired com.example.perfume_budget.platform.billing.documents.DocumentIssuer documentIssuer;
    Instant periodStart;
    Instant periodEnd;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billchg");
        fake.hangMillis(1500);
        periodStart = now.minus(Duration.ofDays(10));
        putActive(GROWTH, "MONTHLY", 39900, periodStart);
        periodEnd = instant("period_end", "tenant_subscriptions");
    }

    private static long prorate(long oldP, long newP, long period, long remaining) {
        return BigDecimal.valueOf(newP - oldP).multiply(BigDecimal.valueOf(remaining)).divide(BigDecimal.valueOf(period), 0, RoundingMode.HALF_UP).longValue();
    }

    private String upRef(int seq) {
        return "sub-t-" + tenantId + "-up-" + seq + "-1";
    }

    private long paymentRows() {
        return scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'UPGRADE'", tenantId);
    }

    // ------------------------------------------------------------------------------------------ preview

    @Test
    void previewUpgrade_isTheExactChargeOfThePeriodMaths_andChangesNothing() throws Exception {
        int version = subVersion();
        JsonNode p = preview(SCALE, "MONTHLY");
        assertThat(p.get("classification").asText()).isEqualTo("UPGRADE");
        assertThat(p.get("timing").asText()).isEqualTo("IMMEDIATE");
        assertThat(p.get("inTrial").asBoolean()).isFalse();
        JsonNode pr = p.get("proration");
        long period = pr.get("periodSeconds").asLong();
        long remaining = pr.get("remainingSeconds").asLong();
        assertThat(period).isEqualTo(Duration.between(periodStart, periodEnd).getSeconds());
        assertThat(Instant.parse(pr.get("periodStart").asText())).isEqualTo(periodStart);
        assertThat(Instant.parse(pr.get("periodEnd").asText())).isEqualTo(periodEnd);
        assertThat(pr.get("priceDifferencePesewas").asLong()).isEqualTo(60000);
        long expected = prorate(39900, 99900, period, remaining);
        assertThat(pr.get("chargeNowPesewas").asLong()).isEqualTo(expected);
        assertThat(p.get("chargeNowPesewas").asLong()).isEqualTo(expected);
        assertThat(pr.get("chargeNetPesewas").asLong()).isEqualTo(expected);
        assertThat(pr.get("chargeTaxPesewas").asLong()).isZero();
        assertThat(p.at("/from/planCode").asText()).isEqualTo("GROWTH");
        assertThat(p.at("/from/pricePesewas").asLong()).isEqualTo(39900);
        assertThat(p.at("/to/planCode").asText()).isEqualTo("SCALE");
        assertThat(p.at("/to/pricePesewas").asLong()).isEqualTo(99900);
        assertThat(p.at("/nextBilling/amountPesewas").asLong()).isEqualTo(99900);
        assertThat(p.at("/nextBilling/reason").asText()).isEqualTo("RENEWAL");
        assertThat(p.at("/entitlementChanges/gained")).isNotEmpty();
        assertThat(p.get("previewToken").asText()).matches("^pv_[A-Za-z0-9_-]{32}$");
        assertThat(p.get("subscriptionVersion").asInt()).isEqualTo(version);
        assertThat(Instant.parse(p.get("expiresAt").asText())).isEqualTo(Instant.parse(p.at("/proration/changeAt").asText()).plus(Duration.ofMinutes(10)));
        // a preview changes no state: no payment, no version bump, no Paystack call, same plan
        assertThat(subVersion()).isEqualTo(version);
        assertThat(planCode()).isEqualTo("GROWTH");
        assertThat(paymentRows()).isZero();
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
    }

    @Test
    void previewDowngradeAndIntervalChange_chargeNothing_effectiveAtThePeriodEnd() throws Exception {
        JsonNode d = preview(STARTER, "MONTHLY");
        assertThat(d.get("classification").asText()).isEqualTo("DOWNGRADE");
        assertThat(d.get("timing").asText()).isEqualTo("AT_PERIOD_END");
        assertThat(Instant.parse(d.get("effectiveAt").asText())).isEqualTo(periodEnd);
        assertThat(d.get("chargeNowPesewas").asLong()).isZero();
        assertThat(d.get("proration").isNull()).isTrue();
        assertThat(d.at("/entitlementChanges/lost")).isNotEmpty();
        assertThat(d.at("/nextBilling/amountPesewas").asLong()).isEqualTo(14900);
        JsonNode i = preview(GROWTH, "ANNUAL");
        assertThat(i.get("classification").asText()).isEqualTo("INTERVAL_CHANGE");
        assertThat(i.get("timing").asText()).isEqualTo("AT_PERIOD_END");
        assertThat(i.get("chargeNowPesewas").asLong()).isZero();
        assertThat(i.at("/to/pricePesewas").asLong()).isEqualTo(383040);
        JsonNode same = preview(GROWTH, "MONTHLY");
        assertThat(same.get("classification").asText()).isEqualTo("SAME");
        assertThat(same.get("timing").asText()).isEqualTo("NONE");
        assertThat(same.get("clearsPendingChange").asBoolean()).isFalse();
    }

    @Test
    void previewOverLimitDowngrade_warnsThatDataIsKeptAndNewCreatesBlocked() throws Exception {
        // Growth has 3 staff; Starter has a lower limit than the usage below
        exec("INSERT INTO " + tenant.schemaName() + ".users (full_name, email, password, roles, is_active, email_verified, created_at) "
                + "SELECT 'Fill', 'cl-' || g || '@fill.test', 'x', 'FRONT_DESK', true, true, now() FROM generate_series(1, 4) g");
        JsonNode d = preview(STARTER, "MONTHLY");
        boolean any = false;
        for (JsonNode l : d.at("/entitlementChanges/limitChanges")) {
            if (l.get("overLimit").asBoolean()) {
                any = true;
                assertThat(l.get("used").asLong()).isGreaterThan(l.get("to").asLong());
                assertThat(d.get("overLimitFeatures").toString()).contains(l.get("featureKey").asText());
            }
        }
        assertThat(any).as("at least one limit is below the current usage").isTrue();
        exec("DELETE FROM " + tenant.schemaName() + ".users WHERE email LIKE 'cl-%@fill.test'");
    }

    @Test
    void previewStateRefusals_everyReason() throws Exception {
        // MANUAL
        putSubscription("ACTIVE", "NONE", "FULL", "MANUAL");
        assertReason(SCALE, "MONTHLY", 409, "MANUAL_MODE");
        // ended
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        assertReason(SCALE, "MONTHLY", 409, "ENDED");
        // past due: pay first
        putActive(GROWTH, "MONTHLY", 39900, periodStart);
        exec("UPDATE master.tenant_subscriptions SET lifecycle_status = 'PAST_DUE', payment_status = 'RETRYING', access_state = 'GRACE', "
                + "grace_ends_at = ?::timestamptz WHERE tenant_id = ?", now.plus(Duration.ofDays(3)).toString(), tenantId);
        assertReason(SCALE, "MONTHLY", 409, "PAYMENT_OVERDUE");
        // complimentary
        putActive(GROWTH, "MONTHLY", 39900, periodStart);
        exec("UPDATE master.tenant_subscriptions SET complimentary = TRUE, payment_status = 'NONE' WHERE tenant_id = ?", tenantId);
        assertReason(SCALE, "MONTHLY", 409, "COMPLIMENTARY");
        // upgrade AND another interval at once
        putActive(GROWTH, "MONTHLY", 39900, periodStart);
        assertReason(SCALE, "ANNUAL", 409, "UPGRADE_WITH_INTERVAL_CHANGE");
        // a plan that is not purchasable (inactive)
        exec("UPDATE master.plans SET active = FALSE WHERE id = ?", SCALE);
        publicPlanCache.evict();
        try {
            assertReason(SCALE, "MONTHLY", 409, "PLAN_NOT_PURCHASABLE");
        } finally {
            exec("UPDATE master.plans SET active = TRUE WHERE id = ?", SCALE);
            publicPlanCache.evict();
        }
        // a charge in flight
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        MockHttpServletResponse r = adminPost("/changes/preview", "{\"planId\":" + SCALE + ",\"interval\":\"MONTHLY\"}");
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        // unknown plan: 404
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'CURRENT' WHERE tenant_id = ?", tenantId);
        r = adminPost("/changes/preview", "{\"planId\":99999,\"interval\":\"MONTHLY\"}");
        assertThat(r.getStatus()).isEqualTo(404);
    }

    private void assertReason(long planId, String interval, int status, String reason) throws Exception {
        MockHttpServletResponse r = adminPost("/changes/preview", "{\"planId\":" + planId + ",\"interval\":\"" + interval + "\"}");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(status);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("CHANGE_NOT_ALLOWED");
        assertThat(body(r).at("/data/reason").asText()).isEqualTo(reason);
        conforms("ChangeNotAllowedEnvelope", r);
    }

    // ------------------------------------------------------------------------------------------ upgrade

    @Test
    void upgrade_createsThePaymentRowFirst_chargesTheStoredCard_appliesOnlyAfterVerifiedSuccess() throws Exception {
        JsonNode p = preview(SCALE, "MONTHLY");
        long charge = p.get("chargeNowPesewas").asLong();
        EventSink.clear();
        MockHttpServletResponse r = applyChange(p.get("previewToken").asText(), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        JsonNode d = body(r).get("data");
        assertThat(d.get("outcome").asText()).isEqualTo("APPLIED");
        assertThat(d.get("classification").asText()).isEqualTo("UPGRADE");
        assertThat(d.at("/payment/status").asText()).isEqualTo("SUCCESS");
        assertThat(d.at("/payment/amountPesewas").asLong()).isEqualTo(charge);
        assertThat(d.at("/payment/reference").asText()).isEqualTo(upRef(1));
        assertThat(d.at("/payment/planCode").asText()).isEqualTo("SCALE");
        assertThat(d.at("/payment/purpose").asText()).isEqualTo("UPGRADE");
        assertThat(d.at("/summary/plan/code").asText()).isEqualTo("SCALE");
        assertThat(d.at("/summary/lockedPricePesewas").asLong()).isEqualTo(99900);
        // the payment-level plan snapshot (what was charged for)
        assertThat(string("SELECT plan_code FROM master.billing_payments WHERE reference = ?", upRef(1))).isEqualTo("SCALE");
        assertThat(string("SELECT plan_name FROM master.billing_payments WHERE reference = ?", upRef(1))).isEqualTo("Scale");
        assertThat(string("SELECT plan_interval FROM master.billing_payments WHERE reference = ?", upRef(1))).isEqualTo("MONTHLY");
        assertThat(scalar("SELECT plan_price_pesewas FROM master.billing_payments WHERE reference = ?", upRef(1))).isEqualTo(99900);
        assertThat(string("SELECT purpose FROM master.billing_payments WHERE reference = ?", upRef(1))).isEqualTo("UPGRADE");
        assertThat(instant("period_start", "tenant_subscriptions")).as("the period does not move").isEqualTo(periodStart);
        assertThat(instant("period_end", "tenant_subscriptions")).isEqualTo(periodEnd);
        assertThat(planCode()).isEqualTo("SCALE");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(scalar("SELECT change_sequence FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(string("SELECT plan_id::text FROM master.tenants WHERE id = ?", tenantId)).isEqualTo(String.valueOf(SCALE));
        // exactly one charge at Paystack, for exactly the previewed amount
        assertThat(fake.chargesCreated(upRef(1))).isEqualTo(1);
        assertThat(fake.requests("POST", "/transaction/charge_authorization").get(0).amount()).isEqualTo(charge);
        // audited with the ADMIN user id (same transaction as the change), and the cache is evicted AFTER the commit
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PLAN_UPGRADED' AND tenant_id = ? AND actor_type = 'MEMBER' "
                + "AND actor_id = ?", tenantId, adminUserId)).isEqualTo(1);
        assertThat(EventSink.tenantEvictions(tenantId)).as("TenantSubscriptionChangedEvent reached an AFTER_COMMIT listener").isGreaterThanOrEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'UPGRADE_APPLIED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        // BILL-05 documents of the upgrade charge name the plan the payment was made for (its snapshot) and are listed on the payment
        assertThat(scalar("SELECT count(*) FROM master.billing_documents WHERE tenant_id = ? AND payment_id IS NOT NULL AND plan_code = 'SCALE'", tenantId)).isEqualTo(2);
        assertThat(d.at("/payment/documents")).hasSize(2);
        // the token of a charged upgrade is spent: reusing it under a NEW key is an invalid token (not a version conflict)
        assertThat(code(applyChange(p.get("previewToken").asText(), idem()), 400)).isEqualTo("PREVIEW_TOKEN_INVALID");
        assertThat(fake.totalChargesCreated()).isEqualTo(1);
    }

    @Test
    void upgradeProration_usesThePriceLockOfTheSubscription_notTheLiveCatalogPrice() throws Exception {
        // the member locked an older, cheaper price (29900); the catalog now says 39900: the delta is against the LOCK (BR-09)
        putActive(GROWTH, "MONTHLY", 29900, periodStart);
        JsonNode p = preview(SCALE, "MONTHLY");
        assertThat(p.at("/from/pricePesewas").asLong()).isEqualTo(29900);
        assertThat(p.at("/proration/priceDifferencePesewas").asLong()).isEqualTo(70000);
        long expected = prorate(29900, 99900, p.at("/proration/periodSeconds").asLong(), p.at("/proration/remainingSeconds").asLong());
        assertThat(p.get("chargeNowPesewas").asLong()).isEqualTo(expected);
        MockHttpServletResponse r = applyChange(p.get("previewToken").asText(), idem());
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(fake.requests("POST", "/transaction/charge_authorization").get(0).amount()).isEqualTo(expected);
    }

    @Test
    void upgrade_aServerErrorWithAnUnknownReference_staysPending_neverAbortedNeverRetriedAsNew_lateSuccessSettlesExactlyOnce() throws Exception {
        storeCard(tenantId, FakeCard.SERVER_ERROR); // HTTP 500 on the charge, verify says the reference is unknown
        JsonNode p = preview(SCALE, "MONTHLY");
        MockHttpServletResponse r = applyChange(p.get("previewToken").asText(), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        assertThat(body(r).at("/data/outcome").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(paymentStatus(upRef(1))).isEqualTo("PENDING");
        assertThat(subscriptionField("payment_status")).isEqualTo("PENDING");
        assertThat(planCode()).isEqualTo("GROWTH");
        // the member cannot start a second attempt (a new reference) while the first is unresolved
        MockHttpServletResponse again = adminPost("/changes/preview", "{\"planId\":" + SCALE + ",\"interval\":\"MONTHLY\"}");
        assertThat(again.getStatus()).isEqualTo(409);
        assertThat(body(again).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'UPGRADE'", tenantId)).isEqualTo(1);
        // Paystack confirms the FIRST charge later: it settles exactly once and the plan changes
        long amount = scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", upRef(1));
        fake.seedTransaction(upRef(1), amount, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 7003, upRef(1), amount, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(paymentStatus(upRef(1))).isEqualTo("SUCCESS");
        assertThat(planCode()).isEqualTo("SCALE");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND flagged", tenantId)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'UPGRADE'", tenantId)).isEqualTo(1);
    }

    @Test
    void classification_isAgainstThePriceLock_aCatalogPriceEditCannotTurnADowngradeIntoAnUpgrade() throws Exception {
        // the member pays 39900 (lock) on Growth; the catalog price of Growth is edited up to 120000, above Scale's 99900
        exec("UPDATE master.plans SET monthly_price_pesewas = 120000 WHERE id = ?", GROWTH);
        publicPlanCache.evict();
        try {
            JsonNode p = preview(SCALE, "MONTHLY");
            assertThat(p.get("classification").asText()).as("Scale costs more than the 39900 the member pays").isEqualTo("UPGRADE");
        } finally {
            exec("UPDATE master.plans SET monthly_price_pesewas = 39900 WHERE id = ?", GROWTH);
            publicPlanCache.evict();
        }
    }

    @Test
    void documentsNameThePlanOfThePaymentSnapshot_notTheSubscriptionsCurrentPlan() throws Exception {
        // the subscription is on SCALE now, but this payment (a late / flagged one) was made for GROWTH: its invoice says GROWTH
        putActive(SCALE, "MONTHLY", 99900, periodStart);
        long id = scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, "
                + "status, attempt_no, customer_email, period_start, period_end, paid_at, verified_at, plan_id, plan_code, plan_name, plan_interval, plan_price_pesewas) "
                + "VALUES (?,?,?, 'TEST', ?, 'UPGRADE', 5000, 'SUCCESS', 1, ?, ?::timestamptz, ?::timestamptz, now(), now(), 2, 'GROWTH', 'Growth', 'MONTHLY', 39900) RETURNING id",
                tenantId, slug, ownerEmail(), upRef(9), ownerEmail(), periodStart.toString(), periodEnd.toString());
        new org.springframework.transaction.support.TransactionTemplate(cardTxm).executeWithoutResult(st -> documentIssuer.issueForPayment(id));
        assertThat(scalar("SELECT count(*) FROM master.billing_documents WHERE payment_id = ? AND plan_code = 'GROWTH'", id)).isEqualTo(2);
    }

    @org.springframework.beans.factory.annotation.Autowired com.example.perfume_budget.platform.billing.recon.ReconciliationService recon;

    private void reconcile() {
        recon.execute(recon.start(com.example.perfume_budget.platform.billing.BillingEnvironment.TEST, false, "MANUAL"));
    }

    private void createdAt(String reference, Instant at) {
        exec("UPDATE master.billing_payments SET created_at = ?::timestamptz WHERE reference = ?", at.toString(), reference);
    }

    /** QA-M2: an upgrade charge Paystack never received must not hold the in-flight slot for ever. */
    @Test
    void upgrade_neverReceivedByPaystack_isReleasedAfterTheWindowAndRepeatedUnknownAnswers_thenANewUpgradeIsAccepted() throws Exception {
        storeCard(tenantId, FakeCard.SERVER_ERROR); // HTTP 500, nothing processed: verify answers 404
        JsonNode p = preview(SCALE, "MONTHLY");
        assertThat(applyChange(p.get("previewToken").asText(), idem()).getStatus()).isEqualTo(202);
        createdAt(upRef(1), now.minus(Duration.ofHours(2))); // older than the window
        reconcile(); // first unknown answer: not enough
        assertThat(paymentStatus(upRef(1))).isEqualTo("PENDING");
        assertThat(subscriptionField("payment_status")).isEqualTo("PENDING");
        assertThat(code(adminPost("/changes/preview", "{\"planId\":" + SCALE + ",\"interval\":\"MONTHLY\"}"), 409)).isEqualTo("PAYMENT_PENDING");
        reconcile(); // second unknown answer: released
        assertThat(paymentStatus(upRef(1))).isEqualTo("FAILED");
        assertThat(string("SELECT failure_code FROM master.billing_payments WHERE reference = ?", upRef(1))).isEqualTo("NOT_RECEIVED");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).as("no grace").isEqualTo("FULL");
        assertThat(planCode()).isEqualTo("GROWTH");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE reference = ? AND action = 'PAYMENT_FAILED' AND reason = 'NOT_RECEIVED'", upRef(1))).isEqualTo(1);
        // the member can change plan again (a NEW reference)
        storeCard(tenantId, FakeCard.SUCCESS);
        MockHttpServletResponse ok = applyChange(preview(SCALE, "MONTHLY").get("previewToken").asText(), idem());
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
        assertThat(body(ok).at("/data/payment/reference").asText()).isEqualTo(upRef(2));
        // a later round never touches a settled payment
        reconcile();
        assertThat(paymentStatus(upRef(2))).isEqualTo("SUCCESS");
    }

    @Test
    void upgrade_aYoungUnreceivedCharge_isNeverReleased_howeverManyUnknownAnswers() throws Exception {
        storeCard(tenantId, FakeCard.SERVER_ERROR);
        JsonNode p = preview(SCALE, "MONTHLY");
        assertThat(applyChange(p.get("previewToken").asText(), idem()).getStatus()).isEqualTo(202);
        createdAt(upRef(1), now.minus(Duration.ofMinutes(40))); // past the reconciliation interval (15 min) but inside the 1 h release window
        for (int i = 0; i < 4; i++) {
            reconcile();
        }
        assertThat(paymentStatus(upRef(1))).isEqualTo("PENDING");
        assertThat(subscriptionField("payment_status")).isEqualTo("PENDING");
    }

    @Test
    void upgrade_aLateSuccessAfterTheRelease_stillSettlesExactlyOnce_planChanges_notFlagged() throws Exception {
        storeCard(tenantId, FakeCard.SERVER_ERROR);
        JsonNode p = preview(SCALE, "MONTHLY");
        assertThat(applyChange(p.get("previewToken").asText(), idem()).getStatus()).isEqualTo(202);
        createdAt(upRef(1), now.minus(Duration.ofHours(3)));
        reconcile();
        reconcile();
        assertThat(paymentStatus(upRef(1))).isEqualTo("FAILED");
        // Paystack had it after all: the verified success settles through the normal apply path (billing.md 21 item 43: advance or flag)
        long amount = scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", upRef(1));
        fake.seedTransaction(upRef(1), amount, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 7004, upRef(1), amount, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(paymentStatus(upRef(1))).isEqualTo("SUCCESS");
        assertThat(planCode()).isEqualTo("SCALE");
        assertThat(string("SELECT flagged::text FROM master.billing_payments WHERE reference = ?", upRef(1))).isEqualTo("false");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'UPGRADE' AND status = 'SUCCESS'", tenantId)).isEqualTo(1);
    }

    @Test
    void upgrade_entitlementsChangeOnTheVeryNextRequest() throws Exception {
        // Growth has no ACCOUNTING; Scale has: the plan page of the tenant shows the new plan right after the upgrade
        JsonNode p = preview(SCALE, "MONTHLY");
        assertThat(applyChange(p.get("previewToken").asText(), idem()).getStatus()).isEqualTo(200);
        MockHttpServletResponse sub = as(adminCookie2, org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/admin/subscription"), null, null);
        assertThat(sub.getStatus()).isEqualTo(200);
        assertThat(body(sub).at("/data/plan/code").asText()).isEqualTo("SCALE");
    }

    @Test
    void upgrade_declinedCard_409_planUnchanged_noGrace_noStateChange_thenARetryWorksWithANewReference() throws Exception {
        storeCard(tenantId, FakeCard.DECLINED);
        JsonNode p = preview(SCALE, "MONTHLY");
        MockHttpServletResponse r = applyChange(p.get("previewToken").asText(), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("PAYMENT_FAILED");
        conforms("PaymentFailedEnvelope", r);
        assertThat(body(r).at("/data/payment/status").asText()).isEqualTo("FAILED");
        assertThat(body(r).at("/data/payment/documents")).isEmpty();
        assertThat(planCode()).isEqualTo("GROWTH");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("payment_status")).as("a failed plan-change charge starts no grace and leaves no marker").isEqualTo("CURRENT");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("grace_ends_at")).isNull();
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo("39900");
        assertThat(paymentStatus(upRef(1))).isEqualTo("FAILED");
        // a good card now: a NEW preview and a NEW reference (the failed one is never reused)
        storeCard(tenantId, FakeCard.SUCCESS);
        JsonNode p2 = preview(SCALE, "MONTHLY");
        MockHttpServletResponse ok = applyChange(p2.get("previewToken").asText(), idem());
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
        assertThat(body(ok).at("/data/payment/reference").asText()).isEqualTo(upRef(2));
        assertThat(planCode()).isEqualTo("SCALE");
        assertThat(fake.chargesCreated(upRef(1)) + fake.chargesCreated(upRef(2))).isEqualTo(1 + 1); // one failed attempt, one good charge
    }

    @Test
    void upgrade_unknownOutcome_202_planUnchanged_noSecondCharge_andALateVerifiedSuccessAppliesIt() throws Exception {
        storeCard(tenantId, FakeCard.DELAYED);
        fake.delayedSeconds(2);
        JsonNode p = preview(SCALE, "MONTHLY");
        MockHttpServletResponse r = applyChange(p.get("previewToken").asText(), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        JsonNode d = body(r).get("data");
        assertThat(d.get("outcome").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(d.at("/payment/status").asText()).isEqualTo("PENDING");
        assertThat(d.at("/summary/state/paymentStatus").asText()).isEqualTo("PENDING");
        assertThat(d.at("/summary/plan/code").asText()).as("plan unchanged until verified").isEqualTo("GROWTH");
        assertThat(planCode()).isEqualTo("GROWTH");
        assertThat(fake.chargesCreated(upRef(1))).isEqualTo(1);
        MockHttpServletResponse again = adminPost("/changes/preview", "{\"planId\":" + SCALE + ",\"interval\":\"MONTHLY\"}");
        assertThat(again.getStatus()).isEqualTo(409);
        assertThat(body(again).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        conforms("PaymentPendingEnvelope", again);
        assertThat(fake.chargesCreated(upRef(1))).isEqualTo(1);
        // the confirmation arrives after Paystack settled it (webhook -> worker -> verify -> the SAME apply path)
        Thread.sleep(2600);
        long amount = scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", upRef(1));
        assertThat(signedHook(chargeBody("charge.success", 7001, upRef(1), amount, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(paymentStatus(upRef(1))).isEqualTo("SUCCESS");
        assertThat(planCode()).isEqualTo("SCALE");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(scalar("SELECT locked_price_pesewas FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).isEqualTo(99900);
        assertThat(fake.chargesCreated(upRef(1))).isEqualTo(1);
    }

    @Test
    void upgrade_aFailureClaimThatPaystackDoesNotConfirm_appliesNothing_changesNoPlan() throws Exception {
        storeCard(tenantId, FakeCard.DELAYED);
        fake.delayedSeconds(60);
        JsonNode p = preview(SCALE, "MONTHLY");
        assertThat(applyChange(p.get("previewToken").asText(), idem()).getStatus()).isEqualTo(202);
        long amount = scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", upRef(1));
        assertThat(signedHook(chargeBody("charge.failed", 7002, upRef(1), amount, "failed")).getStatus()).isEqualTo(200);
        drainWorker();
        // state only ever follows the VERIFIED status: still pending, plan unchanged, no grace
        assertThat(planCode()).isEqualTo("GROWTH");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(paymentStatus(upRef(1))).isIn("PENDING", "INITIATED");
    }

    @Test
    void upgrade_sameIdempotencyKey_replaysTheFirstResult_oneCharge_oneAuditRow() throws Exception {
        JsonNode p = preview(SCALE, "MONTHLY");
        String token = p.get("previewToken").asText();
        String key = idem();
        MockHttpServletResponse a = applyChange(token, key);
        MockHttpServletResponse b = applyChange(token, key);
        assertThat(a.getStatus()).isEqualTo(200);
        assertThat(b.getStatus()).isEqualTo(200);
        assertThat(b.getContentAsString()).isEqualTo(a.getContentAsString());
        assertThat(fake.totalChargesCreated()).isEqualTo(1);
        assertThat(paymentRows()).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PLAN_UPGRADED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        // the same key with a DIFFERENT request is refused
        JsonNode other = preview(STARTER, "MONTHLY");
        MockHttpServletResponse c = applyChange(other.get("previewToken").asText(), key);
        assertThat(c.getStatus()).isEqualTo(409);
        assertThat(body(c).at("/data/code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        // header rules
        assertThat(code(adminPost("/changes", "{\"previewToken\":\"" + token + "\"}", null), 400)).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(code(adminPost("/changes", "{\"previewToken\":\"" + token + "\"}", "short"), 400)).isEqualTo("IDEMPOTENCY_KEY_INVALID");
        assertThat(code(adminPost("/changes", "{\"previewToken\":\"" + token + "\"}", "has space in the key"), 400)).isEqualTo("IDEMPOTENCY_KEY_INVALID");
    }

    @Test
    void upgrade_doubleClick_twoConcurrentRequestsWithTheSameKey_oneCharge() throws Exception {
        JsonNode p = preview(SCALE, "MONTHLY");
        String token = p.get("previewToken").asText();
        String key = idem();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        try {
            Future<MockHttpServletResponse> f1 = pool.submit(() -> { go.await(); return applyChange(token, key); });
            Future<MockHttpServletResponse> f2 = pool.submit(() -> { go.await(); return applyChange(token, key); });
            go.countDown();
            int s1 = f1.get().getStatus();
            int s2 = f2.get().getStatus();
            assertThat(s1 == 200 || s2 == 200).as("one of them applied: %s / %s", s1, s2).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(fake.totalChargesCreated()).as("never two charges").isEqualTo(1);
        assertThat(paymentRows()).isEqualTo(1);
        assertThat(planCode()).isEqualTo("SCALE");
    }

    @Test
    void upgrade_twoTabsWithDifferentKeys_theSecondFindsANewerVersion_neverTwoCharges() throws Exception {
        JsonNode p1 = preview(SCALE, "MONTHLY");
        JsonNode p2 = preview(SCALE, "MONTHLY");
        assertThat(applyChange(p1.get("previewToken").asText(), idem()).getStatus()).isEqualTo(200);
        MockHttpServletResponse second = applyChange(p2.get("previewToken").asText(), idem());
        assertThat(second.getStatus()).isEqualTo(409);
        assertThat(body(second).at("/data/code").asText()).isEqualTo("SUBSCRIPTION_VERSION_CONFLICT");
        conforms("VersionConflictEnvelope", second);
        assertThat(body(second).at("/data/expectedVersion").asInt()).isEqualTo(p2.get("subscriptionVersion").asInt());
        assertThat(fake.totalChargesCreated()).isEqualTo(1);
    }

    @Test
    void stalePreview_priceChanged_409_withTheNewNumbers_andNoCharge() throws Exception {
        JsonNode p = preview(SCALE, "MONTHLY");
        exec("UPDATE master.plans SET monthly_price_pesewas = 104900 WHERE id = ?", SCALE);
        publicPlanCache.evict();
        try {
            MockHttpServletResponse r = applyChange(p.get("previewToken").asText(), idem());
            assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(409);
            assertThat(body(r).at("/data/code").asText()).isEqualTo("PRICE_CHANGED");
            conforms("PriceChangedEnvelope", r);
            assertThat(body(r).at("/data/reason").asText()).isEqualTo("PRICE");
            assertThat(body(r).at("/data/newPricePesewas").asLong()).isEqualTo(104900);
            assertThat(body(r).at("/data/chargeNowPesewas").asLong()).isGreaterThan(p.get("chargeNowPesewas").asLong());
            assertThat(fake.totalChargesCreated()).isZero();
            assertThat(paymentRows()).isZero();
            assertThat(planCode()).isEqualTo("GROWTH");
        } finally {
            exec("UPDATE master.plans SET monthly_price_pesewas = 99900 WHERE id = ?", SCALE);
            publicPlanCache.evict();
        }
    }

    @Test
    void stalePreview_planNoLongerOffered_409_PLAN() throws Exception {
        JsonNode p = preview(SCALE, "MONTHLY");
        exec("UPDATE master.plans SET is_public = FALSE WHERE id = ?", SCALE);
        publicPlanCache.evict();
        try {
            MockHttpServletResponse r = applyChange(p.get("previewToken").asText(), idem());
            assertThat(r.getStatus()).isEqualTo(409);
            assertThat(body(r).at("/data/code").asText()).isEqualTo("PRICE_CHANGED");
            assertThat(body(r).at("/data/reason").asText()).isEqualTo("PLAN");
        } finally {
            exec("UPDATE master.plans SET is_public = TRUE WHERE id = ?", SCALE);
            publicPlanCache.evict();
        }
    }

    @Test
    void anyOtherChangeOfTheSubscription_makesAPreviewStale_409Version() throws Exception {
        JsonNode p = preview(SCALE, "MONTHLY");
        assertThat(adminPost("/cancel", "{}").getStatus()).isEqualTo(200); // bumps the version
        MockHttpServletResponse r = applyChange(p.get("previewToken").asText(), idem());
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("SUBSCRIPTION_VERSION_CONFLICT");
        assertThat(fake.totalChargesCreated()).isZero();
    }

    @Test
    void previewToken_isBoundSingleUseShortLived_andForeignOrTamperedIsInvalid() throws Exception {
        JsonNode p = preview(SCALE, "MONTHLY");
        String token = p.get("previewToken").asText();
        // tampered
        String tampered = token.substring(0, token.length() - 1) + (token.endsWith("A") ? "B" : "A");
        assertThat(code(applyChange(tampered, idem()), 400)).isEqualTo("PREVIEW_TOKEN_INVALID");
        assertThat(code(applyChange("pv_short", idem()), 400)).isEqualTo("PREVIEW_TOKEN_INVALID");
        assertThat(code(adminPost("/changes", "{}", idem()), 400)).isEqualTo("PREVIEW_TOKEN_INVALID");
        // another tenant's token (the same string under another tenant's id) is simply unknown
        exec("UPDATE master.billing_change_previews SET tenant_id = tenant_id + 1000000 WHERE tenant_id = ?", tenantId);
        assertThat(code(applyChange(token, idem()), 400)).isEqualTo("PREVIEW_TOKEN_INVALID");
        exec("UPDATE master.billing_change_previews SET tenant_id = ? WHERE tenant_id = ?", tenantId, tenantId + 1000000);
        // expired (10 minutes)
        billingClock.moveTo(now.plus(Duration.ofMinutes(10)).plusSeconds(1));
        assertThat(code(applyChange(token, idem()), 400)).isEqualTo("PREVIEW_TOKEN_INVALID");
        billingClock.moveTo(now);
        // single use: a fresh token applies once, the same token again is invalid
        JsonNode p2 = preview(STARTER, "MONTHLY");
        assertThat(applyChange(p2.get("previewToken").asText(), idem()).getStatus()).isEqualTo(200);
        assertThat(code(applyChange(p2.get("previewToken").asText(), idem()), 400)).isEqualTo("PREVIEW_TOKEN_INVALID");
    }

    // ------------------------------------------------------------------------------------------ downgrade, interval, pending

    @Test
    void downgrade_recordsOnePendingChange_accessAndPaidPeriodUntouched_noCharge() throws Exception {
        MockHttpServletResponse r = applyChange(preview(STARTER, "MONTHLY").get("previewToken").asText(), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        JsonNode d = body(r).get("data");
        assertThat(d.get("outcome").asText()).isEqualTo("SCHEDULED");
        assertThat(d.at("/summary/pendingChange/kind").asText()).isEqualTo("DOWNGRADE");
        assertThat(d.at("/summary/pendingChange/planCode").asText()).isEqualTo("STARTER");
        assertThat(Instant.parse(d.at("/summary/pendingChange/effectiveAt").asText())).isEqualTo(periodEnd);
        assertThat(d.at("/summary/plan/code").asText()).as("BR-06: the paid plan stays until the period end").isEqualTo("GROWTH");
        assertThat(d.at("/summary/nextBilling/planCode").asText()).isEqualTo("STARTER");
        assertThat(d.at("/summary/nextBilling/amountPesewas").asLong()).isEqualTo(14900);
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(instant("period_end", "tenant_subscriptions")).isEqualTo(periodEnd);
        assertThat(paymentRows()).isZero();
        assertThat(fake.totalChargesCreated()).isZero();
        assertThat(subscriptionField("pending_plan_id")).isEqualTo(String.valueOf(STARTER));
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'DOWNGRADE_SCHEDULED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'DOWNGRADE_SCHEDULED' AND tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void intervalChange_annualToMonthly_isScheduledNotCharged() throws Exception {
        putActive(GROWTH, "ANNUAL", 383040, periodStart);
        JsonNode d = body(applyChange(preview(GROWTH, "MONTHLY").get("previewToken").asText(), idem())).get("data");
        assertThat(d.get("outcome").asText()).isEqualTo("SCHEDULED");
        assertThat(d.get("classification").asText()).isEqualTo("INTERVAL_CHANGE");
        assertThat(d.at("/summary/pendingChange/kind").asText()).isEqualTo("INTERVAL_CHANGE");
        assertThat(d.at("/summary/pendingChange/interval").asText()).isEqualTo("MONTHLY");
        assertThat(d.at("/summary/interval").asText()).isEqualTo("ANNUAL");
        assertThat(fake.totalChargesCreated()).isZero();
    }

    @Test
    void aSecondChangeReplacesThePending_anUpgradeCancelsIt_choosingTheCurrentPlanClearsIt_cancelClearsIt() throws Exception {
        // downgrade, then another downgrade (interval change) REPLACES the one pending change
        applyChange(preview(STARTER, "MONTHLY").get("previewToken").asText(), idem());
        assertThat(subscriptionField("pending_plan_id")).isEqualTo(String.valueOf(STARTER));
        JsonNode p = preview(GROWTH, "ANNUAL");
        assertThat(p.at("/replacesPendingChange/planCode").asText()).isEqualTo("STARTER");
        applyChange(p.get("previewToken").asText(), idem());
        assertThat(subscriptionField("pending_plan_id")).isEqualTo(String.valueOf(GROWTH));
        assertThat(subscriptionField("pending_interval")).isEqualTo("ANNUAL");
        assertThat(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).as("one row per tenant").isEqualTo(1);
        // choosing the current plan and interval clears it
        JsonNode same = preview(GROWTH, "MONTHLY");
        assertThat(same.get("clearsPendingChange").asBoolean()).isTrue();
        JsonNode cleared = body(applyChange(same.get("previewToken").asText(), idem())).get("data");
        assertThat(cleared.get("outcome").asText()).isEqualTo("PENDING_CLEARED");
        assertThat(cleared.at("/summary/pendingChange").isNull()).isTrue();
        assertThat(subscriptionField("pending_plan_id")).isNull();
        // downgrade then UPGRADE: the upgrade applies now and cancels the pending downgrade
        applyChange(preview(STARTER, "MONTHLY").get("previewToken").asText(), idem());
        JsonNode up = body(applyChange(preview(SCALE, "MONTHLY").get("previewToken").asText(), idem())).get("data");
        assertThat(up.get("outcome").asText()).isEqualTo("APPLIED");
        assertThat(subscriptionField("pending_plan_id")).as("no orphan pending change").isNull();
        // downgrade then cancel: the cancellation clears the pending change
        applyChange(preview(STARTER, "MONTHLY").get("previewToken").asText(), idem());
        assertThat(subscriptionField("pending_plan_id")).isNotNull();
        assertThat(adminPost("/cancel", "{}").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("pending_plan_id")).isNull();
        assertThat(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void sequences_upgradeThenUpgrade_totalChargedIsTheSumOfTheTwoProrations_secondUsesTheNewLock() throws Exception {
        putActive(STARTER, "MONTHLY", 14900, periodStart);
        JsonNode first = preview(GROWTH, "MONTHLY");
        long c1 = first.get("chargeNowPesewas").asLong();
        assertThat(applyChange(first.get("previewToken").asText(), idem()).getStatus()).isEqualTo(200);
        JsonNode second = preview(SCALE, "MONTHLY");
        assertThat(second.at("/from/pricePesewas").asLong()).as("oldPrice of the second is the lock written by the first").isEqualTo(39900);
        long c2 = second.get("chargeNowPesewas").asLong();
        MockHttpServletResponse r = applyChange(second.get("previewToken").asText(), idem());
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(scalar("SELECT coalesce(sum(amount_pesewas), 0) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'UPGRADE' AND status = 'SUCCESS'", tenantId))
                .isEqualTo(c1 + c2);
        assertThat(string("SELECT reference FROM master.billing_payments WHERE tenant_id = ? ORDER BY id DESC LIMIT 1", tenantId)).isEqualTo(upRef(2));
        assertThat(planCode()).isEqualTo("SCALE");
        assertThat(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void sequences_upgradeThenDowngrade_noRefundOfTheEarlierCharge() throws Exception {
        applyChange(preview(SCALE, "MONTHLY").get("previewToken").asText(), idem());
        long charged = scalar("SELECT sum(amount_pesewas) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'UPGRADE'", tenantId);
        JsonNode d = body(applyChange(preview(GROWTH, "MONTHLY").get("previewToken").asText(), idem())).get("data");
        assertThat(d.get("outcome").asText()).isEqualTo("SCHEDULED");
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(scalar("SELECT sum(amount_pesewas) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'UPGRADE'", tenantId)).isEqualTo(charged);
        assertThat(planCode()).as("the upgraded plan stays until the period end").isEqualTo("SCALE");
    }

    @Test
    void sequences_cancelThenUpgrade_isAllowed_theFlagStays() throws Exception {
        assertThat(adminPost("/cancel", "{}").getStatus()).isEqualTo(200);
        JsonNode d = body(applyChange(preview(SCALE, "MONTHLY").get("previewToken").asText(), idem())).get("data");
        assertThat(d.get("outcome").asText()).isEqualTo("APPLIED");
        assertThat(d.at("/summary/state/cancelAtPeriodEnd").asBoolean()).isTrue();
        assertThat(d.at("/summary/plan/code").asText()).isEqualTo("SCALE");
        assertThat(d.at("/summary/nextBilling").isNull()).isTrue();
    }

    // ------------------------------------------------------------------------------------------ trial and a free upgrade

    @Test
    void inTheTrial_anyChangeIsImmediateAndFree_theFirstChargeUsesTheNewPrice() throws Exception {
        putTrialing(GROWTH, 39900, 5);
        JsonNode p = preview(SCALE, "MONTHLY");
        assertThat(p.get("inTrial").asBoolean()).isTrue();
        assertThat(p.get("chargeNowPesewas").asLong()).isZero();
        assertThat(p.get("proration").isNull()).isTrue();
        assertThat(p.at("/nextBilling/reason").asText()).isEqualTo("TRIAL_CONVERSION");
        assertThat(p.at("/nextBilling/amountPesewas").asLong()).isEqualTo(99900);
        JsonNode d = body(applyChange(p.get("previewToken").asText(), idem())).get("data");
        assertThat(d.get("outcome").asText()).isEqualTo("APPLIED");
        assertThat(d.at("/summary/plan/code").asText()).isEqualTo("SCALE");
        assertThat(d.at("/summary/lockedPricePesewas").asLong()).isEqualTo(99900);
        assertThat(d.at("/summary/state/lifecycleStatus").asText()).isEqualTo("TRIALING");
        assertThat(paymentRows()).isZero();
        assertThat(fake.totalChargesCreated()).isZero();
        // and a downgrade in the trial is immediate as well
        JsonNode down = body(applyChange(preview(STARTER, "MONTHLY").get("previewToken").asText(), idem())).get("data");
        assertThat(down.get("outcome").asText()).isEqualTo("APPLIED");
        assertThat(down.at("/summary/plan/code").asText()).isEqualTo("STARTER");
        assertThat(down.at("/summary/pendingChange").isNull()).isTrue();
        assertThat(down.at("/summary/nextBilling/amountPesewas").asLong()).isEqualTo(14900);
    }

    @Test
    void anUpgradeAtTheLastSecond_chargesNothing_appliesAtOnce_noPaymentRow() throws Exception {
        // the period ends in 0 remaining seconds relative to the preview instant: delta rounds to 0
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(31)));
        exec("UPDATE master.tenant_subscriptions SET period_end = ?::timestamptz, next_billing_at = ?::timestamptz WHERE tenant_id = ?",
                now.plusSeconds(2).toString(), now.plusSeconds(2).toString(), tenantId);
        // 60000 pesewas over 2 of 2678400 seconds is 0.04: rounds to zero
        JsonNode p = preview(SCALE, "MONTHLY");
        assertThat(p.get("chargeNowPesewas").asLong()).isZero();
        JsonNode d = body(applyChange(p.get("previewToken").asText(), idem())).get("data");
        assertThat(d.get("outcome").asText()).isEqualTo("APPLIED");
        assertThat(d.get("payment").isNull()).isTrue();
        assertThat(paymentRows()).isZero();
        assertThat(fake.totalChargesCreated()).isZero();
        assertThat(planCode()).isEqualTo("SCALE");
    }

    @Test
    void anUpgradeWithoutACard_isCardRequired_andNothingIsWritten() throws Exception {
        exec("UPDATE master.billing_authorizations SET status = 'REPLACED', is_default = FALSE WHERE tenant_id = ?", tenantId);
        JsonNode p = preview(SCALE, "MONTHLY");
        MockHttpServletResponse r = applyChange(p.get("previewToken").asText(), idem());
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("CARD_REQUIRED");
        assertThat(paymentRows()).isZero();
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
    }

    // ------------------------------------------------------------------------------------------ misc

    @Test
    void billingNotEnabled_everyChangeEndpointIs409BillingNotConfigured() throws Exception {
        setting("billingEnabled", false);
        MockHttpServletResponse r = adminPost("/changes/preview", "{\"planId\":" + SCALE + ",\"interval\":\"MONTHLY\"}");
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("BILLING_NOT_CONFIGURED");
    }

    @Test
    void throttle_previewsAndChangesArePerTenant_429WithRetryAfter() throws Exception {
        MockHttpServletResponse last = null;
        for (int i = 0; i < 31; i++) {
            last = adminPost("/changes/preview", "{\"planId\":" + SCALE + ",\"interval\":\"MONTHLY\"}");
        }
        assertThat(last.getStatus()).isEqualTo(429);
        assertThat(last.getHeader("Retry-After")).isNotNull();
        assertThat(Integer.parseInt(last.getHeader("Retry-After"))).isGreaterThanOrEqualTo(1);
    }

    private String code(MockHttpServletResponse r, int status) throws Exception {
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(status);
        return body(r).at("/data/code").asText();
    }

    /** Records which tenants had a subscription-changed event reach an AFTER_COMMIT listener (the cache eviction seam). */
    static final class EventSink {
        static void clear() {
            com.example.perfume_budget.platform.plan.AbstractPlansIntegrationTest.EventCapture.COMMITTED.clear();
        }

        static long tenantEvictions(long tenantId) {
            return com.example.perfume_budget.platform.plan.AbstractPlansIntegrationTest.EventCapture.COMMITTED.stream()
                    .filter(e -> e instanceof TenantSubscriptionChangedEvent t && t.tenantId() == tenantId).count();
        }
    }
}
