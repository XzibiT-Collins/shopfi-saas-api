package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.documents.DocumentIssuer;
import com.example.perfume_budget.platform.billing.recon.ReconciliationService;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-06b AC2 / AC3 (PR #84 review L2, L3; billing.md 11.6, 13): a console refund never stays PENDING silently. (L3) when applying
 * Paystack's accepted answer fails here, the answer is 202 PENDING and stored with the key (a retry sends nothing), and reconciliation
 * applies it later. (L2) a refund Paystack never received is released by reconciliation as FAILED (NOT_RECEIVED, amount freed) only after
 * the window and two complete listings without it; one Paystack holds but never settles raises a finding after 24 hours; the gauge the
 * alert watches counts refunds PENDING for over an hour; a refund Paystack processes after we released it is reported, never moved back.
 */
class ConsoleRefundRecoveryIntegrationTest extends AbstractConsoleIntegrationTest {

    @Autowired DocumentIssuer issuer;
    @Autowired ReconciliationService recon;
    @Autowired MeterRegistry meters;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billrfr");
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
    }

    @AfterEach
    void dropFault() {
        exec("DROP TRIGGER IF EXISTS trg_bill06b_fail_adjustment ON master.billing_adjustments");
        exec("DROP FUNCTION IF EXISTS master.bill06b_fail_adjustment()");
    }

    String ref(int n) {
        return "sub-t-" + tenantId + "-rn-" + n + "-1";
    }

    long refundable(int n, long amount) {
        long id = successPayment(ref(n), amount, now.minus(Duration.ofDays(5)));
        new TransactionTemplate(cardTxm).executeWithoutResult(s -> issuer.issueForPayment(id));
        fake.seedTransaction(ref(n), amount, ownerEmail(), "success");
        return id;
    }

    String json(long amount) {
        return "{\"amountPesewas\":" + amount + ",\"reason\":\"Customer overcharged during onboarding\"}";
    }

    void reconcileAt(Instant at) {
        billingClock.moveTo(at);
        recon.execute(recon.start(BillingEnvironment.TEST, false, "MANUAL"));
    }

    static String query(com.example.perfume_budget.platform.billing.fake.RecordedRequest q) {
        return q.query() == null ? "" : java.net.URLDecoder.decode(q.query(), java.nio.charset.StandardCharsets.UTF_8);
    }

    String refundStatus(long id) {
        return string("SELECT status FROM master.billing_refunds WHERE id = ?", id);
    }

    double stale() {
        return meters.get("shopfi.billing.refund.pending.stale").tag("env", "TEST").gauge().value();
    }

    /** The gauge counts every TEST refund PENDING for over an hour (other classes may have left some): what it must show now. */
    long expectedStale() {
        return scalar("SELECT count(*) FROM master.billing_refunds WHERE environment = 'TEST' AND status = 'PENDING' AND created_at < ?::timestamptz",
                billingClock.now().minus(Duration.ofHours(1)).toString());
    }

    boolean counted(long refundId) {
        return scalar("SELECT count(*) FROM master.billing_refunds WHERE id = ? AND status = 'PENDING' AND created_at < ?::timestamptz", refundId,
                billingClock.now().minus(Duration.ofHours(1)).toString()) == 1;
    }

    @Test
    void whenApplyingAnAcceptedRefundFails_theAnswerIs202Pending_theKeyKeepsIt_aRetrySendsNothing_andReconciliationCompletesIt() throws Exception {
        long p = refundable(1, 39900);
        fake.refundsAre("processed");
        // the database refuses the adjustment of THIS tenant: the apply step fails after Paystack accepted the refund
        exec("CREATE FUNCTION master.bill06b_fail_adjustment() RETURNS trigger AS $$ BEGIN RAISE EXCEPTION 'simulated failure'; END; $$ LANGUAGE plpgsql");
        exec("CREATE TRIGGER trg_bill06b_fail_adjustment BEFORE INSERT ON master.billing_adjustments FOR EACH ROW WHEN (NEW.tenant_id = " + tenantId
                + ") EXECUTE FUNCTION master.bill06b_fail_adjustment()");
        double unresolved = meters.counter("shopfi.billing.refund.unresolved").count();
        String key = idem();
        MockHttpServletResponse r = cPost("/payments/" + p + "/refund", json(5000), key);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        conforms("RefundResultEnvelope", r);
        assertThat(body(r).at("/data/refund/status").asText()).isEqualTo("PENDING");
        assertThat(body(r).at("/data/payment/pendingRefundPesewas").asLong()).isEqualTo(5000);
        assertThat(meters.counter("shopfi.billing.refund.unresolved").count()).isEqualTo(unresolved + 1);
        long refundId = body(r).at("/data/refund/id").asLong();
        assertThat(refundStatus(refundId)).isEqualTo("PENDING");
        assertThat(fake.requests("POST", "/refund")).hasSize(1);
        // a retry with the same key is the stored answer: no second refund request, at Paystack or here
        MockHttpServletResponse replay = cPost("/payments/" + p + "/refund", json(5000), key);
        assertThat(replay.getStatus()).isEqualTo(202);
        assertThat(replay.getContentAsString()).isEqualTo(r.getContentAsString());
        assertThat(fake.requests("POST", "/refund")).as("never a second refund").hasSize(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds WHERE payment_id = ?", p)).isEqualTo(1);
        // the fault is gone: reconciliation finds the refund at Paystack and applies it through the shared path
        dropFault();
        reconcileAt(now.plus(Duration.ofMinutes(30)));
        assertThat(refundStatus(refundId)).isEqualTo("COMPLETED");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments WHERE refund_id = ? AND amount_pesewas = -5000", refundId)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_documents WHERE tenant_id = ? AND type = 'CREDIT_NOTE'", tenantId)).isEqualTo(1);
    }

    @Test
    void aRefundPaystackNeverReceived_isReleasedAsFailedByReconciliation_afterTheWindowAndTwoListings_andALateProcessedOneIsReported() throws Exception {
        long p = refundable(1, 39900);
        fake.outage(503, "down"); // the fake processes nothing on a 5xx: Paystack never received it
        MockHttpServletResponse r = cPost("/payments/" + p + "/refund", json(7000), idem());
        fake.outage(0);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        long refundId = body(r).at("/data/refund/id").asLong();
        String key = string("SELECT refund_key FROM master.billing_refunds WHERE id = ?", refundId);
        // inside the window: the absences are recorded (two of them), nothing is released
        reconcileAt(now.plus(Duration.ofMinutes(30)));
        reconcileAt(now.plus(Duration.ofMinutes(45)));
        assertThat(refundStatus(refundId)).as("two answers, but both inside the hour").isEqualTo("PENDING");
        assertThat(audit("REFUND_UNCONFIRMED")).isEqualTo(2);
        assertThat(counted(refundId)).as("not yet an hour old").isFalse();
        assertThat(stale()).isEqualTo((double) expectedStale());
        // a listing Paystack cannot give proves nothing and counts nothing
        fake.outage(503, "down");
        reconcileAt(now.plus(Duration.ofMinutes(50)));
        fake.outage(0);
        assertThat(audit("REFUND_UNCONFIRMED")).isEqualTo(2);
        // after the window, another complete listing without it: FAILED, NOT_RECEIVED, the amount is free again
        double released = meters.counter("shopfi.billing.refund.released").count();
        reconcileAt(now.plus(Duration.ofHours(2)));
        assertThat(refundStatus(refundId)).isEqualTo("FAILED");
        assertThat(audit("REFUND_UNCONFIRMED")).isEqualTo(3);
        assertThat(lastAudit("REFUND_FAILED").get("reason")).isEqualTo("NOT_RECEIVED");
        assertThat(lastAudit("REFUND_FAILED").get("actor_type")).isEqualTo("SYSTEM");
        assertThat(meters.counter("shopfi.billing.refund.released").count()).isEqualTo(released + 1);
        assertThat(scalar("SELECT coalesce(sum(amount_pesewas), 0) FROM master.billing_refunds WHERE payment_id = ? AND status IN ('COMPLETED','PENDING')", p)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments WHERE payment_id = ?", p)).isZero();
        assertThat(counted(refundId)).isFalse();
        assertThat(stale()).isEqualTo((double) expectedStale());
        // if Paystack processes it after all, nothing moves back: a finding reports it
        fake.createRefundAtPaystack(ref(1), 7000, key, "processed");
        reconcileAt(now.plus(Duration.ofHours(3)));
        assertThat(refundStatus(refundId)).isEqualTo("FAILED");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE type = 'STATUS_MISMATCH' AND reference = ? AND finding_key = ?",
                ref(1), "refund-processed-after-failed:" + key)).isEqualTo(1);
    }

    @Test
    void oneAbsenceAfterTheWindowIsNotEnough_theSecondReleasesIt() throws Exception {
        long p = refundable(1, 39900);
        fake.outage(503, "down");
        MockHttpServletResponse r = cPost("/payments/" + p + "/refund", json(2000), idem());
        fake.outage(0);
        long refundId = body(r).at("/data/refund/id").asLong();
        reconcileAt(now.plus(Duration.ofHours(2)));
        assertThat(refundStatus(refundId)).as("one complete listing without it proves too little").isEqualTo("PENDING");
        assertThat(counted(refundId)).isTrue();
        assertThat(stale()).isEqualTo((double) expectedStale()).isGreaterThanOrEqualTo(1.0);
        reconcileAt(now.plus(Duration.ofHours(2)).plus(Duration.ofMinutes(20)));
        assertThat(refundStatus(refundId)).isEqualTo("FAILED");
        assertThat(audit("REFUND_UNCONFIRMED")).isEqualTo(2);
    }

    /**
     * BILL-06b M2 (kills Q5): the listing must be READ TO THE END before an absence counts. A refund Paystack holds that sits on page 2,
     * behind 100 newer refunds, is never counted absent and never released.
     */
    @Test
    void aRefundPaystackHoldsOnPageTwo_isNeverCountedAbsent_norReleased() throws Exception {
        long p = refundable(1, 39900);
        fake.refundsAre("pending");
        MockHttpServletResponse r = cPost("/payments/" + p + "/refund", json(3000), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        long refundId = body(r).at("/data/refund/id").asLong();
        fake.seedTransaction(ref(2), 10_000_000, ownerEmail(), "success");
        for (int i = 0; i < 100; i++) {
            fake.createRefundAtPaystack(ref(2), 100, null, "processed", now.plusSeconds(60 + i)); // newer: they fill page 1
        }
        reconcileAt(now.plus(Duration.ofHours(2)));
        reconcileAt(now.plus(Duration.ofHours(2)).plus(Duration.ofMinutes(20)));
        assertThat(fake.requests("GET", "/refund").stream().anyMatch(q -> query(q).contains("page=2"))).as("page 2 was read").isTrue();
        assertThat(refundStatus(refundId)).as("Paystack holds it (page 2): never released").isEqualTo("PENDING");
        assertThat(audit("REFUND_UNCONFIRMED")).isZero();
    }

    /**
     * BILL-06b M2 (kills Q4): the listing starts before the OLDEST stuck request, so a refund Paystack received later than an older stuck
     * one is still found; the older one, which Paystack never received, is released.
     */
    @Test
    void theListingStartsBeforeTheOldestStuckRequest_aLaterRefundPaystackHoldsIsFound_theOlderUnreceivedOneIsReleased() throws Exception {
        long p = refundable(1, 39900);
        fake.outage(503, "down");
        MockHttpServletResponse lost = cPost("/payments/" + p + "/refund", json(2000), idem());
        fake.outage(0);
        long lostId = body(lost).at("/data/refund/id").asLong();
        billingClock.moveTo(now.plus(Duration.ofMinutes(5)));
        fake.refundsAre("pending");
        MockHttpServletResponse held = cPost("/payments/" + p + "/refund", json(3000), idem());
        assertThat(held.getStatus()).as(held.getContentAsString()).isEqualTo(202);
        long heldId = body(held).at("/data/refund/id").asLong();
        reconcileAt(now.plus(Duration.ofHours(2)));
        reconcileAt(now.plus(Duration.ofHours(2)).plus(Duration.ofMinutes(20)));
        assertThat(refundStatus(lostId)).as("never received: released").isEqualTo("FAILED");
        assertThat(refundStatus(heldId)).as("received 5 minutes later: found, never released").isEqualTo("PENDING");
        Instant earliest = now.minus(Duration.ofMinutes(10));
        assertThat(fake.requests("GET", "/refund").stream().map(ConsoleRefundRecoveryIntegrationTest::query).filter(q -> q.contains("page=") && q.contains("from="))
                .map(q -> Instant.parse(q.replaceAll(".*from=([^&]+).*", "$1"))).anyMatch(f -> !f.isAfter(earliest)))
                .as("a listing starts at least 10 minutes before the oldest stuck request").isTrue();
    }

    @Test
    void aRefundPaystackHoldsButNeverSettles_staysPending_isCountedByTheGauge_andRaisesAFindingAfter24Hours() throws Exception {
        long p = refundable(1, 39900);
        fake.refundsAre("pending");
        MockHttpServletResponse r = cPost("/payments/" + p + "/refund", json(3000), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        long refundId = body(r).at("/data/refund/id").asLong();
        String key = string("SELECT refund_key FROM master.billing_refunds WHERE id = ?", refundId);
        String findingKey = "refund-unresolved:" + key;
        reconcileAt(now.plus(Duration.ofHours(2)));
        assertThat(refundStatus(refundId)).as("Paystack lists it: never released").isEqualTo("PENDING");
        assertThat(audit("REFUND_UNCONFIRMED")).isZero();
        assertThat(counted(refundId)).isTrue();
        assertThat(stale()).isEqualTo((double) expectedStale()).isGreaterThanOrEqualTo(1.0);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE finding_key = ?", findingKey)).isZero();
        reconcileAt(now.plus(Duration.ofHours(25)));
        assertThat(refundStatus(refundId)).isEqualTo("PENDING");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE type = 'STATUS_MISMATCH' AND status = 'OPEN' AND reference = ? AND finding_key = ?",
                ref(1), findingKey)).isEqualTo(1);
        assertThat(counted(refundId)).isTrue();
        assertThat(stale()).isEqualTo((double) expectedStale()).isGreaterThanOrEqualTo(1.0);
        // Paystack settles it: the next run completes it and the gauge drops
        fake.setRefundStatus(fake.lastRefundId(), "processed");
        reconcileAt(now.plus(Duration.ofHours(26)));
        assertThat(refundStatus(refundId)).isEqualTo("COMPLETED");
        assertThat(counted(refundId)).isFalse();
        assertThat(stale()).isEqualTo((double) expectedStale());
    }
}
