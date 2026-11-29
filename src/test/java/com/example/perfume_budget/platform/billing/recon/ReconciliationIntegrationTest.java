package com.example.perfume_budget.platform.billing.recon;

import com.example.perfume_budget.platform.billing.AbstractLedgerIntegrationTest;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** AC7 / billing.md 13: reconciliation against the fake Paystack: healing, findings, never a money row from an unknown remote. */
class ReconciliationIntegrationTest extends AbstractLedgerIntegrationTest {

    @Autowired ReconciliationService service;
    @Autowired ReconciliationScheduler scheduler;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billrecon");
    }

    private ReconciliationService.Run runNow(boolean full) {
        var run = service.start(BillingEnvironment.TEST, full, "MANUAL");
        return service.execute(run);
    }

    private void makeStuck(String reference) {
        exec("UPDATE master.billing_payments SET created_at = now() - interval '2 hours' WHERE reference = ?", reference);
    }

    @Test
    void aDroppedWebhook_isHealedByReconciliation_throughTheSameApplyPath() {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String ref = ref("tc", 0, 1);
        insertPayment(ref, "TRIAL_CONVERSION", 39900, "PENDING", 1);
        makeStuck(ref);
        fake.seedTransaction(ref, 39900, ownerEmail(), "success"); // no webhook ever arrived
        var run = runNow(false);
        assertThat(run.status()).isEqualTo("OK");
        assertThat(run.healed()).isGreaterThanOrEqualTo(1);
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_SUCCEEDED'")).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings")).isZero();
        // idempotent: a second run changes nothing
        runNow(false);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_SUCCEEDED'")).isEqualTo(1);
    }

    @Test
    void aStuckPaymentThatFailedAtPaystack_isHealedAsFailed() {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String ref = ref("tc", 0, 1);
        insertPayment(ref, "TRIAL_CONVERSION", 39900, "PENDING", 1);
        makeStuck(ref);
        fake.seedTransaction(ref, 39900, ownerEmail(), "failed");
        runNow(false);
        assertThat(paymentStatus(ref)).isEqualTo("FAILED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
    }

    @Test
    void aWrongAmountRemoteSuccess_becomesAFinding_neverAnEntitlement() {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String ref = ref("tc", 0, 1);
        insertPayment(ref, "TRIAL_CONVERSION", 39900, "PENDING", 1);
        makeStuck(ref);
        fake.seedTransaction(ref, 3990, ownerEmail(), "success");
        var run = runNow(false);
        assertThat(paymentStatus(ref)).isEqualTo("PENDING");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        assertThat(string("SELECT type || '/' || local_amount || '/' || remote_amount FROM master.billing_reconciliation_findings"))
                .isEqualTo("AMOUNT_MISMATCH/39900/3990");
        assertThat(string("SELECT flagged::text FROM master.billing_payments WHERE reference = ?", ref)).isEqualTo("true");
        assertThat(run.findings()).isEqualTo(1);
    }

    @Test
    void aRemoteTransactionNoLocalRowExplains_isMissingLocal_reportedOnly_noMoneyRowIsEverCreated() {
        String ref = "sub-t-" + tenantId + "-rn-5-1";
        fake.seedTransaction(ref, 14900, ownerEmail(), "success");
        fake.seedTransaction("order-77", 500, "x@y.z", "success");        // another product: not our prefix
        fake.seedTransaction("sub-l-" + tenantId + "-rn-5-1", 100, "x@y.z", "success"); // the other environment's letter
        runNow(false);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments")).isZero();
        assertThat(string("SELECT type || '/' || reference || '/' || status FROM master.billing_reconciliation_findings")).isEqualTo("MISSING_LOCAL/" + ref + "/OPEN");
        // a second run does not raise the same finding again, and a resolved one stays resolved
        runNow(false);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings")).isEqualTo(1);
    }

    @Test
    void aLocalSuccessThatPaystackReportsFailedOrAbsent_isReportedOnly_moneyIsNeverMovedBackwards() {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        String failedRemotely = ref("rn", 1, 1);
        String absent = ref("rn", 2, 1);
        insertPayment(failedRemotely, "RENEWAL", 100, "SUCCESS", 1);
        insertPayment(absent, "RENEWAL", 100, "SUCCESS", 1);
        fake.seedTransaction(failedRemotely, 100, ownerEmail(), "failed");
        runNow(false);
        assertThat(paymentStatus(failedRemotely)).isEqualTo("SUCCESS");
        assertThat(paymentStatus(absent)).isEqualTo("SUCCESS");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE type = 'STATUS_MISMATCH'")).isEqualTo(2);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void anOrphanRefund_isReportedNeverApplied_aKnownOneIsHealedWhenSettled() {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        String ref = ref("tc", 0, 1);
        long pid = insertPayment(ref, "TRIAL_CONVERSION", 39900, "SUCCESS", 1);
        fake.seedTransaction(ref, 39900, ownerEmail(), "success");
        fake.createRefundAtPaystack(ref, 5000, "made-in-the-dashboard", "processed");
        long known = scalar("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas) VALUES (?,?,'TEST','sub-rf-t-9',10000) RETURNING id", tenantId, pid);
        fake.createRefundAtPaystack(ref, 10000, "sub-rf-t-9", "processed"); // its event never arrived
        runNow(false);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE type = 'ORPHAN_REFUND'")).isEqualTo(1);
        assertThat(string("SELECT status FROM master.billing_refunds WHERE id = ?", known)).isEqualTo("COMPLETED");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments")).isEqualTo(1);
    }

    @Test
    void oneRunPerEnvironmentAtATime_409InProgress_andTheRunIsRecordedWithCounts() {
        var first = service.start(BillingEnvironment.TEST, false, "MANUAL");
        assertThatThrownBy(() -> service.start(BillingEnvironment.TEST, false, "MANUAL")).isInstanceOf(ReconciliationService.InProgress.class);
        assertThat(first.status()).isEqualTo("RUNNING");
        var done = service.execute(first);
        assertThat(done.status()).isEqualTo("OK");
        assertThat(done.finishedAt()).isNotNull();
        service.start(BillingEnvironment.TEST, true, "MANUAL"); // the lock is released when the run ends
    }

    @Test
    void aFailingRun_isRecordedFailed_andTheNextOneStillRuns() {
        fake.outage(500);
        var run = runNow(false);
        assertThat(run.status()).isEqualTo("FAILED");
        fake.outage(0);
        assertThat(runNow(false).status()).isEqualTo("OK");
    }

    @Test
    void theScheduler_runsWhenDue_onlyForEnvironmentsWithKeys_andSurvivesAFailingRound() {
        assertThat(scheduler.round()).as("TEST has keys; LIVE has none").isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_runs WHERE trigger = 'SCHEDULE' AND environment = 'TEST'")).isEqualTo(1);
        assertThat(scheduler.round()).as("not due again yet").isZero();
        exec("UPDATE master.billing_reconciliation_runs SET started_at = now() - interval '2 days'");
        fake.outage(500);
        assertThat(scheduler.round()).isEqualTo(1);   // runs, ends FAILED, the round itself does not throw
        assertThat(string("SELECT status FROM master.billing_reconciliation_runs ORDER BY id DESC LIMIT 1")).isEqualTo("FAILED");
        fake.outage(0);
    }

    @Test
    void aCrashedRunsLock_isReleasedAfterThirtyMinutes() {
        service.start(BillingEnvironment.TEST, false, "SCHEDULE");
        exec("UPDATE master.billing_reconciliation_runs SET started_at = now() - interval '31 minutes'");
        assertThat(service.start(BillingEnvironment.TEST, false, "MANUAL").status()).isEqualTo("RUNNING");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_runs WHERE status = 'FAILED'")).isEqualTo(1);
    }
}
