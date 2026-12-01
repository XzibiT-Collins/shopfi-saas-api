package com.example.perfume_budget.platform.billing.webhook;

import com.example.perfume_budget.platform.billing.AbstractLedgerIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * billing.md 12.5 Security M3 / 21 item 18: a refund event is never trusted from its payload. The refund is FETCHED from Paystack
 * and matched on OUR refund key, transaction reference, amount, currency, environment and the PENDING state.
 */
class RefundEventIntegrationTest extends AbstractLedgerIntegrationTest {

    private String ref;
    private long paymentId;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billrefund");
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        ref = ref("tc", 0, 1);
        paymentId = insertPayment(ref, "TRIAL_CONVERSION", 39900, "SUCCESS", 1);
        fake.seedTransaction(ref, 39900, ownerEmail(), "success");
    }

    private long localRefund(String key, long amount, String env) {
        return scalar("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas) VALUES (?,?,?,?,?) RETURNING id",
                tenantId, paymentId, env, key, amount);
    }

    private void refundEvent(String event, long paystackRefundId, String status) throws Exception {
        String body = "{\"event\":\"" + event + "\",\"data\":{\"status\":\"" + status + "\",\"transaction_reference\":\"" + ref
                + "\",\"refund_reference\":\"" + paystackRefundId + "\",\"amount\":10000,\"currency\":\"GHS\"}}";
        assertThat(signedHook(body).getStatus()).isEqualTo(200);
        drainWorker();
    }

    @Test
    void aMatchingProcessedRefund_completesTheRequest_insertsOneNegativeAdjustment_andNeverTwice() throws Exception {
        long local = localRefund("sub-rf-t-1", 10000, "TEST");
        long id = fake.createRefundAtPaystack(ref, 10000, "sub-rf-t-1", "processed");
        refundEvent("refund.processed", id, "processed");
        assertThat(string("SELECT status FROM master.billing_refunds WHERE id = ?", local)).isEqualTo("COMPLETED");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments WHERE refund_id = ?", local)).isEqualTo(1);
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_adjustments WHERE refund_id = ?", local)).isEqualTo(-10000);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'REFUND_COMPLETED'")).isEqualTo(1);
        assertThat(string("SELECT status FROM master.billing_webhook_events")).isEqualTo("PROCESSED");
        // a redelivery is a duplicate; even a re-queued event applies nothing twice
        refundEvent("refund.processed", id, "processed");
        exec("UPDATE master.billing_webhook_events SET status = 'RECEIVED', next_attempt_at = now()");
        drainWorker();
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments WHERE refund_id = ?", local)).isEqualTo(1);
    }

    @Test
    void aForgedRefundEvent_forARefundThatMatchesNoLocalRequest_isNeverApplied_itIsAnOrphanFinding() throws Exception {
        long id = fake.createRefundAtPaystack(ref, 10000, "made-in-the-dashboard", "processed");
        refundEvent("refund.processed", id, "processed");
        assertThat(string("SELECT status || '/' || failure_class FROM master.billing_webhook_events")).isEqualTo("FAILED/UNKNOWN_REFERENCE");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments")).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE type = 'ORPHAN_REFUND'")).isEqualTo(1);
    }

    @Test
    void aWrongAmountAtPaystack_flagsTheRequest_changesNothing_failsVerifyMismatch() throws Exception {
        long local = localRefund("sub-rf-t-2", 10000, "TEST");
        long id = fake.createRefundAtPaystack(ref, 39900, "sub-rf-t-2", "processed"); // the event says 10000, Paystack refunded all
        refundEvent("refund.processed", id, "processed");
        assertThat(string("SELECT status || '/' || flagged FROM master.billing_refunds WHERE id = ?", local)).isEqualTo("PENDING/true");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments")).isZero();
        assertThat(string("SELECT status || '/' || failure_class FROM master.billing_webhook_events")).isEqualTo("FAILED/VERIFY_MISMATCH");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'REFUND_MISMATCH'")).isEqualTo(1);
    }

    @Test
    void aRefundOfAnotherTransactionOfTheSameTenant_withOurKey_cannotCompleteTheWrongRequest() throws Exception {
        long local = localRefund("sub-rf-t-3", 10000, "TEST");
        String other = ref("rn", 1, 1);
        insertPayment(other, "RENEWAL", 39900, "SUCCESS", 1);
        fake.seedTransaction(other, 39900, ownerEmail(), "success");
        long id = fake.createRefundAtPaystack(other, 10000, "sub-rf-t-3", "processed"); // our key, but a different transaction
        refundEvent("refund.processed", id, "processed");
        assertThat(string("SELECT status || '/' || flagged FROM master.billing_refunds WHERE id = ?", local)).isEqualTo("PENDING/true");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments")).isZero();
    }

    @Test
    void aRequestOfAnotherEnvironment_isNotCompletedByATestPathEvent() throws Exception {
        long local = localRefund("sub-rf-l-4", 10000, "LIVE");
        long id = fake.createRefundAtPaystack(ref, 10000, "sub-rf-l-4", "processed");
        refundEvent("refund.processed", id, "processed");
        assertThat(string("SELECT status FROM master.billing_refunds WHERE id = ?", local)).isEqualTo("PENDING");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments")).isZero();
    }

    @Test
    void aRefundFailed_afterTheFetchAndMatch_marksTheRequestFailed_andFreesTheAmount() throws Exception {
        long local = localRefund("sub-rf-t-5", 10000, "TEST");
        long id = fake.createRefundAtPaystack(ref, 10000, "sub-rf-t-5", "failed");
        refundEvent("refund.failed", id, "failed");
        assertThat(string("SELECT status FROM master.billing_refunds WHERE id = ?", local)).isEqualTo("FAILED");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments")).isZero();
    }

    @Test
    void aProcessedEvent_whenPaystackStillSaysPending_isRetried_notApplied() throws Exception {
        long local = localRefund("sub-rf-t-6", 10000, "TEST");
        long id = fake.createRefundAtPaystack(ref, 10000, "sub-rf-t-6", "pending");
        refundEvent("refund.processed", id, "processed");
        assertThat(string("SELECT status FROM master.billing_refunds WHERE id = ?", local)).isEqualTo("PENDING");
        assertThat(string("SELECT status FROM master.billing_webhook_events")).isEqualTo("RECEIVED");
    }

    @Test
    void aRefundBeforeItsPaymentIsSettledLocally_staysReceived_thenAppliesWhenThePaymentIsSuccess() throws Exception {
        String pending = ref("rn", 2, 1);
        long pid = insertPayment(pending, "RENEWAL", 39900, "PENDING", 1);
        fake.seedTransaction(pending, 39900, ownerEmail(), "success");
        long local = scalar("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas) VALUES (?,?,'TEST','sub-rf-t-7',10000) RETURNING id",
                tenantId, pid);
        long id = fake.createRefundAtPaystack(pending, 10000, "sub-rf-t-7", "processed");
        refundEvent("refund.processed", id, "processed");
        assertThat(string("SELECT status FROM master.billing_webhook_events")).isEqualTo("RECEIVED");
        assertThat(string("SELECT status FROM master.billing_refunds WHERE id = ?", local)).isEqualTo("PENDING");
        exec("UPDATE master.billing_payments SET status = 'SUCCESS' WHERE id = ?", pid);
        exec("UPDATE master.billing_webhook_events SET next_attempt_at = now()");
        drainWorker();
        assertThat(string("SELECT status FROM master.billing_refunds WHERE id = ?", local)).isEqualTo("COMPLETED");
    }

    /** BILL-07b QA-L2 (billing.md 11.6.1): a late refund.processed for a refund we hold as FAILED is reported, never moved back. */
    @Test
    void aLateProcessedEvent_forARefundWeHoldAsFailed_raisesTheFinding_andMovesNothingBack() throws Exception {
        long local = localRefund("sub-rf-t-8", 10000, "TEST");
        exec("UPDATE master.billing_refunds SET status = 'FAILED', completed_at = now() WHERE id = ?", local); // released as NOT_RECEIVED
        long id = fake.createRefundAtPaystack(ref, 10000, "sub-rf-t-8", "processed");
        refundEvent("refund.processed", id, "processed");
        assertThat(string("SELECT status FROM master.billing_refunds WHERE id = ?", local)).isEqualTo("FAILED");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments")).isZero();
        assertThat(string("SELECT status FROM master.billing_webhook_events")).isEqualTo("PROCESSED");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE type = 'STATUS_MISMATCH' AND reference = ? AND finding_key = ? "
                + "AND local_status = 'FAILED'", ref, "refund-processed-after-failed:sub-rf-t-8")).isEqualTo(1);
    }

    /** The control: an already COMPLETED refund replayed raises nothing. */
    @Test
    void aProcessedEvent_forARefundAlreadyCompleted_raisesNoFinding() throws Exception {
        long local = localRefund("sub-rf-t-9", 10000, "TEST");
        long id = fake.createRefundAtPaystack(ref, 10000, "sub-rf-t-9", "processed");
        refundEvent("refund.processed", id, "processed");
        exec("UPDATE master.billing_webhook_events SET status = 'RECEIVED', next_attempt_at = now()");
        drainWorker();
        assertThat(string("SELECT status FROM master.billing_refunds WHERE id = ?", local)).isEqualTo("COMPLETED");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE finding_key LIKE 'refund-processed-after-failed:%'")).isZero();
    }
}
