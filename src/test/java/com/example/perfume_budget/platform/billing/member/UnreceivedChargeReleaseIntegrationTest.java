package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository;
import com.example.perfume_budget.platform.billing.ledger.Payment;
import com.example.perfume_budget.platform.billing.ledger.UnreceivedChargeRelease;
import com.example.perfume_budget.platform.billing.recon.ReconciliationService;
import com.example.perfume_budget.support.TestPlans;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * BILL-04 / billing.md 21 items 23, 30, 43: the generic release of a charge Paystack never received, wired for the trial conversion,
 * the renewal and the retry (the upgrade is BILL-03's), with the review Lows of PR #82: ONE time source (the billing clock writes
 * {@code created_at} and the instant of every counted answer), at least one unknown answer after the window (L3), a verify that fails
 * with a 5xx / timeout past the window never releases (R3), a payment that settles between the stuck scan and the release gets no FAILED
 * audit row (R4), and a FLAGGED payment is never verified, counted or released (Q-L6).
 */
class UnreceivedChargeReleaseIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final long GROWTH = TestPlans.GROWTH_ID;
    static final BillingEnvironment TEST = BillingEnvironment.TEST;

    @Autowired ReconciliationService recon;
    @Autowired UnreceivedChargeRelease release;
    @Autowired BillingPaymentRepository paymentRepo;

    Instant end;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billrelease");
        end = Instant.parse("2027-03-15T09:00:00Z");
    }

    String rn(int n, int attempt) {
        return "sub-t-" + tenantId + "-rn-" + n + "-" + attempt;
    }

    void reconcile() {
        recon.execute(recon.start(TEST, false, "MANUAL"));
    }

    void createdAt(String reference, Instant at) {
        exec("UPDATE master.billing_payments SET created_at = ?::timestamptz WHERE reference = ?", at.toString(), reference);
    }

    long outbox(String kind) {
        return scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = ?", tenantId, kind);
    }

    long audit(String reference, String action) {
        return scalar("SELECT count(*) FROM master.billing_audit_log WHERE reference = ? AND action = ?", reference, action);
    }

    /** ACTIVE / PENDING with a renewal payment Paystack never received, created two hours ago. */
    void unreceivedRenewal() {
        putActive(GROWTH, "MONTHLY", 39900, Instant.parse("2027-02-15T09:00:00Z"));
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        insertPayment(rn(1, 1), "RENEWAL", 39900, "PENDING", 1, end.toString(), "2027-04-15T09:00:00Z");
        createdAt(rn(1, 1), now.minus(Duration.ofHours(2)));
    }

    // ------------------------------------------------------------------------------------------------ wired kinds

    @Test
    void renewal_neverReceived_isReleasedAfterTheWindowAndRepeatedUnknownAnswers_andFollowsTheFailurePolicy() throws Exception {
        unreceivedRenewal();
        reconcile();
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 1))).as("one answer is not enough").isEqualTo("PENDING");
        reconcile();
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("FAILED");
        assertThat(string("SELECT failure_code FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("NOT_RECEIVED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("payment_status")).isEqualTo("RETRYING");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        assertThat(subscriptionField("retry_schedule")).isNotNull();
        assertThat(outbox("PAYMENT_FAILED")).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE reference = ? AND action = 'PAYMENT_FAILED' AND reason = 'NOT_RECEIVED'", rn(1, 1))).isEqualTo(1);
        // the slot is free: the member can retry (a NEW reference)
        MockHttp r = new MockHttp(adminPost("/retry-payment", null));
        assertThat(r.status()).isEqualTo(202);
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 2))).isEqualTo("SUCCESS");
    }

    @Test
    void renewal_aLateSuccessAfterTheRelease_stillSettlesExactlyOnce_andRestoresAccess() throws Exception {
        unreceivedRenewal();
        reconcile();
        reconcile();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        fake.seedTransaction(rn(1, 1), 39900, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 8301, rn(1, 1), 39900, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(string("SELECT flagged::text FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("false");
    }

    @Test
    void retry_neverReceived_isReleased_theNextScheduledAttemptStaysAvailable() throws Exception {
        putActive(GROWTH, "MONTHLY", 39900, Instant.parse("2027-02-15T09:00:00Z"));
        fake.script("sub-t-" + tenantId + "-rn", FakeOutcome.DECLINED);
        round.runOnce(now);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        insertPayment(rn(1, 2), "RETRY", 39900, "PENDING", 2, end.toString(), "2027-04-15T09:00:00Z");
        createdAt(rn(1, 2), now.minus(Duration.ofHours(2)));
        reconcile();
        reconcile();
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 2))).isEqualTo("FAILED");
        assertThat(subscriptionField("payment_status")).isEqualTo("RETRYING");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        assertThat(outbox("RETRY_SCHEDULED")).isEqualTo(1);
        Instant f = Instant.parse(string("SELECT to_char(grace_started_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId));
        billingClock.moveTo(f.plus(Duration.ofDays(3)));
        round.runOnce(f.plus(Duration.ofDays(3)));
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 3))).as("attempt 3 is next").isEqualTo("SUCCESS");
    }

    @Test
    void trialConversion_neverReceived_isReleased_theSubscriptionLeavesTheTrialIntoTheGrace() throws Exception {
        putTrialing(GROWTH, 14900, 0);
        Instant ends = now.minus(Duration.ofHours(3));
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz, payment_status = 'PENDING' WHERE tenant_id = ?", ends.toString(), tenantId);
        String tc = "sub-t-" + tenantId + "-tc-0-1";
        insertPayment(tc, "TRIAL_CONVERSION", 14900, "PENDING", 1, ends.toString(), ends.plus(Duration.ofDays(30)).toString());
        createdAt(tc, now.minus(Duration.ofHours(2)));
        reconcile();
        reconcile();
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", tc)).isEqualTo("FAILED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
    }

    // ------------------------------------------------------------------------------------------------ the window and the evidence

    @Test
    void aYoungCharge_isNeverReleased_howeverManyUnknownAnswers_evenWhenTheBillingClockIsFarFromTheDatabaseClock() throws Exception {
        unreceivedRenewal();
        createdAt(rn(1, 1), now.minus(Duration.ofMinutes(40))); // past the reconciliation interval, inside the 1 h window; the billing clock is months ahead of the DB clock
        for (int i = 0; i < 4; i++) {
            reconcile();
        }
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("PENDING");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void oneTimeSource_aPaymentRowIsCreatedAtTheBillingClockInstant_notTheDatabaseClock() throws Exception {
        putActive(GROWTH, "MONTHLY", 39900, Instant.parse("2027-02-15T09:00:00Z"));
        long id = new TransactionTemplate(cardTxm).execute(s -> paymentRepo.insertInitiated(tenantId, slug, ownerEmail(), TEST, rn(7, 1), "RENEWAL",
                39900, 1, ownerEmail(), end, Instant.parse("2027-04-15T09:00:00Z")));
        Instant created = paymentRepo.findById(id).orElseThrow().createdAt();
        assertThat(Duration.between(created, billingClock.now()).abs()).isLessThan(Duration.ofSeconds(5));
        assertThat(created.isAfter(Instant.now().plus(Duration.ofDays(30)))).as("months ahead of the real clock, like the billing clock").isTrue();
    }

    @Test
    void theAnswerInstantsAreBillingClockInstants_andTheLateAnswerAfterTheWindowIsWhatReleases() throws Exception {
        unreceivedRenewal();
        createdAt(rn(1, 1), now.minus(Duration.ofMinutes(50)));
        reconcile(); // inside the window
        reconcile();
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("PENDING");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE reference = ? AND action = 'PAYMENT_UNCONFIRMED' AND (after_state->>'at')::timestamptz >= ?::timestamptz AND (after_state->>'at')::timestamptz < ?::timestamptz",
                rn(1, 1), now.toString(), now.plusSeconds(60).toString())).isEqualTo(2);
        billingClock.moveTo(now.plus(Duration.ofMinutes(20))); // now past the window: this answer is after it
        reconcile();
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("FAILED");
    }

    @Test
    void aVerifyThatFailsWithA5xxOrATimeoutPastTheWindow_neverReleases_R3() throws Exception {
        unreceivedRenewal();
        fake.outage(503);
        for (int i = 0; i < 4; i++) {
            reconcile();
        }
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("PENDING");
        assertThat(audit(rn(1, 1), "PAYMENT_UNCONFIRMED")).as("an outage is not an unknown-reference answer").isZero();
        assertThat(audit(rn(1, 1), "PAYMENT_FAILED")).isZero();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void aPaymentThatSettlesBetweenTheStuckScanAndTheRelease_getsNoFailedAudit_R4() throws Exception {
        unreceivedRenewal();
        Payment stale = paymentRepo.find(TEST, rn(1, 1)).orElseThrow(); // what the scan saw: in flight
        fake.seedTransaction(rn(1, 1), 39900, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 8302, rn(1, 1), 39900, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("SUCCESS");
        boolean released = new TransactionTemplate(cardTxm).execute(s -> release.onUnknownReference(TEST, stale));
        assertThat(released).isFalse();
        assertThat(audit(rn(1, 1), "PAYMENT_FAILED")).as("no FAILED audit row for a settled payment").isZero();
        assertThat(audit(rn(1, 1), "PAYMENT_UNCONFIRMED")).isZero();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
    }

    @Test
    void aFlaggedInFlightPayment_isNeverVerifiedCountedOrReleased() throws Exception {
        unreceivedRenewal();
        exec("UPDATE master.billing_payments SET flagged = TRUE, flag_reason = 'AMOUNT_MISMATCH' WHERE reference = ?", rn(1, 1));
        for (int i = 0; i < 3; i++) {
            reconcile();
        }
        assertThat(fake.requests("GET", "/transaction/verify")).as("a flagged charge is already reported: not re-verified").isEmpty();
        assertThat(audit(rn(1, 1), "PAYMENT_UNCONFIRMED")).isZero();
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("PENDING");
        Payment p = paymentRepo.find(TEST, rn(1, 1)).orElseThrow();
        for (int i = 0; i < 3; i++) {
            assertThat(releaseNow(p)).as("however many times it is asked").isFalse();
        }
        assertThat(audit(rn(1, 1), "PAYMENT_UNCONFIRMED")).isZero();
        assertThat(paymentRepo.findById(p.id()).orElseThrow().status()).isEqualTo("PENDING");
    }

    @Test
    void aCardHoldOrAManualPayment_isNeverReleasedByTheRule() throws Exception {
        putActive(GROWTH, "MONTHLY", 39900, Instant.parse("2027-02-15T09:00:00Z"));
        insertPayment("sub-t-" + tenantId + "-mn-1-1", "MANUAL", 100, "PENDING", 1);
        createdAt("sub-t-" + tenantId + "-mn-1-1", now.minus(Duration.ofHours(5)));
        Payment p = paymentRepo.find(TEST, "sub-t-" + tenantId + "-mn-1-1").orElseThrow();
        for (int i = 0; i < 3; i++) {
            assertThat(releaseNow(p)).isFalse();
        }
        assertThat(paymentRepo.findById(p.id()).orElseThrow().status()).isEqualTo("PENDING");
    }

    boolean releaseNow(Payment p) {
        Boolean b = new TransactionTemplate(cardTxm).execute(s -> release.onUnknownReference(TEST, p));
        return Boolean.TRUE.equals(b);
    }

    /** Tiny wrapper so a test reads {@code r.status()}. */
    record MockHttp(org.springframework.mock.web.MockHttpServletResponse r) {
        int status() {
            return r.getStatus();
        }
    }
}
