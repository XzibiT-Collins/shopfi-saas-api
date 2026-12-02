package com.example.perfume_budget.platform.billing.webhook;

import com.example.perfume_budget.platform.billing.AbstractLedgerIntegrationTest;
import com.example.perfume_budget.platform.billing.ledger.PaymentApplyService;
import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.plan.events.TenantSubscriptionChangedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * billing.md 12.5 / 12.6, AC6, AC4: the worker verifies with Paystack FIRST and applies only the verified result; mismatches flag
 * and change nothing; duplicates, reorder, delay, retries and concurrency all end in one final state with one effect.
 */
class WebhookProcessingIntegrationTest extends AbstractLedgerIntegrationTest {

    @Autowired PaymentApplyService apply;
    @Autowired SubscriptionStateService state;
    @Autowired org.springframework.transaction.PlatformTransactionManager txm;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billproc");
    }

    private String reference() {
        return ref("tc", 0, 1);
    }

    /** A trialing PAYSTACK tenant whose first charge is in flight, with the local payment row and the remote transaction. */
    private String chargeInFlight(String remoteStatus) {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        insertPayment(reference(), "TRIAL_CONVERSION", 39900, "PENDING", 1);
        fake.seedTransaction(reference(), 39900, ownerEmail(), remoteStatus);
        return reference();
    }

    private void deliver(String event, long id, String reference, long payloadAmount, String payloadStatus) throws Exception {
        assertThat(signedHook(chargeBody(event, id, reference, payloadAmount, payloadStatus)).getStatus()).isEqualTo(200);
    }

    // ------------------------------------------------------------------------------------------ success and failure

    @Test
    void chargeSuccess_isVerifiedThenApplied_paymentSuccess_subscriptionActive_projectionAuditAndEventInOneCommit() throws Exception {
        String ref = chargeInFlight("success");
        deliver("charge.success", 11, ref, 39900, "success");
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(string("SELECT subscription_status FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("ACTIVE");
        assertThat(string("SELECT billing_managed::text FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("true");
        assertThat(string("SELECT status FROM master.billing_webhook_events")).isEqualTo("PROCESSED");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_SUCCEEDED' AND reference = ?", ref)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'TRIAL_CHARGE_SUCCEEDED' AND actor_type = 'WEBHOOK'")).isEqualTo(1);
        assertThat(EventCapture.COMMITTED).anyMatch(e -> e instanceof TenantSubscriptionChangedEvent t && t.tenantId() == tenantId);
        assertThat(fake.requests("GET", "/transaction/verify/")).as("Paystack was asked").hasSize(1);
    }

    @Test
    void thePayloadIsNeverTrusted_aLyingEventAmountOrStatusChangesNothing_theVerifiedResultDecides() throws Exception {
        // the payload claims 100 pesewas and success; Paystack says the real 39900 charge FAILED
        String ref = chargeInFlight("failed");
        deliver("charge.success", 12, ref, 100, "success");
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("FAILED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
    }

    @Test
    void chargeFailed_isVerifiedThenAppliedAsE5_graceAndRetriesFromTheSettings() throws Exception {
        String ref = chargeInFlight("failed");
        deliver("charge.failed", 13, ref, 39900, "failed");
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("FAILED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("payment_status")).isEqualTo("RETRYING");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        assertThat(subscriptionField("grace_ends_at")).isNotNull();
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("GRACE");
    }

    @Test
    void anUpgradeCharge_thatFails_startsNoGrace() throws Exception {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        String ref = ref("up", 1, 1);
        insertPayment(ref, "UPGRADE", 5000, "PENDING", 1);
        fake.seedTransaction(ref, 5000, ownerEmail(), "failed");
        deliver("charge.failed", 14, ref, 5000, "failed");
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("FAILED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    // ------------------------------------------------------------------------------------------ verify mismatches

    @Test
    void amountMismatch_flagsThePayment_changesNoState_endsFailedVerifyMismatch_andAuditsIt() throws Exception {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String ref = reference();
        insertPayment(ref, "TRIAL_CONVERSION", 39900, "PENDING", 1);
        fake.seedTransaction(ref, 3990, ownerEmail(), "success"); // Paystack really charged only 3990
        deliver("charge.success", 15, ref, 39900, "success");
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("PENDING");
        assertThat(string("SELECT flagged::text FROM master.billing_payments WHERE reference = ?", ref)).isEqualTo("true");
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE reference = ?", ref)).isEqualTo("AMOUNT_MISMATCH");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        assertThat(string("SELECT status || '/' || failure_class FROM master.billing_webhook_events")).isEqualTo("FAILED/VERIFY_MISMATCH");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_FLAGGED' AND reference = ?", ref)).isEqualTo(1);
    }

    @Test
    void currencyAndCustomerMismatches_areFlagged_andGrantNothing() throws Exception {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String ref = reference();
        insertPayment(ref, "TRIAL_CONVERSION", 39900, "PENDING", 1);
        fake.seedTransaction(ref, 39900, "someone-else@example.test", "success"); // a foreign customer e-mail
        deliver("charge.success", 16, ref, 39900, "success");
        drainWorker();
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE reference = ?", ref)).isEqualTo("CUSTOMER_MISMATCH");
        assertThat(paymentStatus(ref)).isEqualTo("PENDING");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
    }

    @Test
    void aVerifiedTransactionInAnotherCurrency_isFlagged_viaTheSharedApplyPath() {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String ref = reference();
        insertPayment(ref, "TRIAL_CONVERSION", 39900, "PENDING", 1);
        var tx = new com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction(9, ref, "success", 39900, "USD", "card",
                Instant.now(), null, ownerEmail(), null);
        var out = new TransactionTemplate(txm).execute(s -> apply.applyVerifiedCharge(
                com.example.perfume_budget.platform.billing.BillingEnvironment.TEST, tx, BillingActor.WEBHOOK));
        assertThat(out).isEqualTo(PaymentApplyService.Outcome.VERIFY_MISMATCH);
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE reference = ?", ref)).isEqualTo("CURRENCY_MISMATCH");
        assertThat(paymentStatus(ref)).isEqualTo("PENDING");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
    }

    @Test
    void aReferenceOfTheOtherEnvironment_onThisPath_isRejected_liveDataOnATestUrl() throws Exception {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String liveRef = "sub-l-" + tenantId + "-tc-0-1";
        fake.seedTransaction(liveRef, 39900, ownerEmail(), "success");
        deliver("charge.success", 17, liveRef, 39900, "success");
        drainWorker();
        assertThat(string("SELECT status || '/' || failure_class FROM master.billing_webhook_events")).isEqualTo("FAILED/VERIFY_MISMATCH");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments")).isZero();
    }

    @Test
    void anUnknownBillingReference_isKeptFailed_andRaisesAMissingLocalFinding_neverAMoneyRow() throws Exception {
        String ref = "sub-t-" + tenantId + "-rn-9-1";
        fake.seedTransaction(ref, 14900, ownerEmail(), "success");
        deliver("charge.success", 18, ref, 14900, "success");
        drainWorker();
        assertThat(string("SELECT status || '/' || failure_class FROM master.billing_webhook_events")).isEqualTo("FAILED/UNKNOWN_REFERENCE");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE type = 'MISSING_LOCAL' AND reference = ?", ref)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments")).isZero();
        // BILL-10 AC1: runId is set only for a finding of a reconciliation run; one raised by live processing (here the webhook)
        // has runId null, and the console page is valid per the schema
        com.fasterxml.jackson.databind.JsonNode page = body(asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/api/v1/platform/billing/reconciliation/findings?type=MISSING_LOCAL&environment=TEST"), null));
        assertThat(page.at("/data/items")).hasSize(1);
        com.fasterxml.jackson.databind.JsonNode finding = page.at("/data/items/0");
        assertThat(finding.get("reference").asText()).isEqualTo(ref);
        assertThat(finding.has("runId")).as("the key is always present").isTrue();
        assertThat(finding.get("runId").isNull()).as("raised by the webhook, not by a reconciliation run").isTrue();
        assertThat(new com.example.perfume_budget.contract.BillingDocExamples().validate("ReconciliationFindingPageEnvelope", page))
                .as(page.toString()).isEmpty();
    }

    @Test
    void aReferenceWithoutTheBillingPrefix_isIgnored_itBelongsToSomethingElse() throws Exception {
        deliver("charge.success", 19, "order-12345", 1000, "success");
        drainWorker();
        assertThat(string("SELECT status FROM master.billing_webhook_events")).isEqualTo("IGNORED");
        assertThat(fake.requests("GET", "/transaction/verify/")).isEmpty();
    }

    @Test
    void aReferenceOfAnotherTenant_canNeverBeAppliedToThisOne_theLocalRowDecides() throws Exception {
        tenants.ensureTenant("billproc2");
        long other = scalar("SELECT id FROM master.tenants WHERE slug = 'billproc2'");
        String foreign = "sub-t-" + other + "-tc-0-1";
        // only tenant A has a row; the event names tenant B's reference
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        insertPayment(reference(), "TRIAL_CONVERSION", 39900, "PENDING", 1);
        fake.seedTransaction(foreign, 39900, ownerEmail(), "success");
        deliver("charge.success", 20, foreign, 39900, "success");
        drainWorker();
        assertThat(string("SELECT failure_class FROM master.billing_webhook_events")).isEqualTo("UNKNOWN_REFERENCE");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        assertThat(paymentStatus(reference())).isEqualTo("PENDING");
    }

    // ------------------------------------------------------------------------------------------ ordering

    @Test
    void successThenALateFailedEvent_neverRegresses_failedThenSuccess_endsSuccess() throws Exception {
        String ref = chargeInFlight("success");
        deliver("charge.failed", 21, ref, 39900, "failed");   // arrives first, but Paystack's truth is success
        deliver("charge.success", 22, ref, 39900, "success");
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_SUCCEEDED'")).isEqualTo(1);
        // a failed event for a payment that is already SUCCESS locally, even when the provider now says failed
        fake.seedTransaction(ref, 39900, ownerEmail(), "failed");
        deliver("charge.failed", 23, ref, 39900, "failed");
        drainWorker();
        assertThat(paymentStatus(ref)).as("SUCCESS is terminal").isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void failedThenLaterSuccessOfTheSameReference_failedToSuccessThroughVerifiedData() throws Exception {
        String ref = chargeInFlight("failed");
        deliver("charge.failed", 24, ref, 39900, "failed");
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("FAILED");
        fake.seedTransaction(ref, 39900, ownerEmail(), "success"); // a delayed confirmation: the card was charged after all
        deliver("charge.success", 25, ref, 39900, "success");
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).as("PAST_DUE settled by the success").isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    @Test
    void aDelayedConfirmation_pendingAtPaystack_isRetriedLater_notFailed() throws Exception {
        String ref = chargeInFlight("pending");
        deliver("charge.success", 26, ref, 39900, "success");
        worker.round();
        assertThat(string("SELECT status || '/' || attempts FROM master.billing_webhook_events")).isEqualTo("RECEIVED/1");
        assertThat(paymentStatus(ref)).isEqualTo("PENDING");
        exec("UPDATE master.billing_webhook_events SET next_attempt_at = now()");
        fake.seedTransaction(ref, 39900, ownerEmail(), "success");
        worker.round();
        assertThat(string("SELECT status FROM master.billing_webhook_events")).isEqualTo("PROCESSED");
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
    }

    // ------------------------------------------------------------------------------------------ failure and retry

    @Test
    void paystackDown_theEventIsRetriedWithBackoff_thenProcessedOnceItIsBack_andFiveFailuresArePoison() throws Exception {
        String ref = chargeInFlight("success");
        deliver("charge.success", 27, ref, 39900, "success");
        fake.outage(503);
        worker.round();
        assertThat(string("SELECT status || '/' || failure_class || '/' || attempts FROM master.billing_webhook_events"))
                .isEqualTo("RECEIVED/PROVIDER_UNAVAILABLE/1");
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events WHERE next_attempt_at > now()")).as("backoff").isEqualTo(1);
        worker.round();
        assertThat(string("SELECT attempts::text FROM master.billing_webhook_events")).as("not due yet: not retried").isEqualTo("1");
        fake.outage(0);
        exec("UPDATE master.billing_webhook_events SET next_attempt_at = now()");
        worker.round();
        assertThat(string("SELECT status FROM master.billing_webhook_events")).isEqualTo("PROCESSED");
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");

        // a different event that keeps failing ends FAILED / POISON after 5 attempts and never blocks the next one
        String ref2 = ref("rn", 1, 1);
        putSubscription("ACTIVE", "PENDING", "FULL", "PAYSTACK");
        insertPayment(ref2, "RENEWAL", 100, "PENDING", 1);
        deliver("charge.success", 28, ref2, 100, "success");
        fake.outage(503);
        for (int i = 0; i < 5; i++) {
            exec("UPDATE master.billing_webhook_events SET next_attempt_at = now() WHERE status = 'RECEIVED'");
            worker.round();
        }
        assertThat(string("SELECT status || '/' || failure_class || '/' || attempts FROM master.billing_webhook_events WHERE reference = ?", ref2))
                .isEqualTo("FAILED/POISON/5");
        fake.outage(0);
    }

    @Test
    void aHandlerThatFailsHalfway_leavesNoPartialState_andIsRetried() throws Exception {
        String ref = chargeInFlight("success");
        deliver("charge.success", 29, ref, 39900, "success");
        // make the apply transaction fail AFTER the payment row was written: the audit insert violates a check
        exec("ALTER TABLE master.billing_audit_log ADD CONSTRAINT ck_test_boom CHECK (action <> 'PAYMENT_SUCCEEDED') NOT VALID");
        try {
            worker.round();
            assertThat(paymentStatus(ref)).as("the whole apply rolled back").isEqualTo("PENDING");
            assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
            assertThat(string("SELECT status || '/' || failure_class FROM master.billing_webhook_events")).isEqualTo("RECEIVED/INTERNAL");
        } finally {
            exec("ALTER TABLE master.billing_audit_log DROP CONSTRAINT ck_test_boom");
        }
        exec("UPDATE master.billing_webhook_events SET next_attempt_at = now()");
        worker.round();
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void anEventClaimedByACrashedWorker_isReclaimedAfterItsLease() throws Exception {
        String ref = chargeInFlight("success");
        deliver("charge.success", 30, ref, 39900, "success");
        exec("UPDATE master.billing_webhook_events SET status = 'PROCESSING', attempts = 1, next_attempt_at = now() + interval '1 minute'");
        assertThat(worker.round()).as("lease still valid: not taken twice").isZero();
        exec("UPDATE master.billing_webhook_events SET next_attempt_at = now() - interval '1 second'");
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
    }

    // ------------------------------------------------------------------------------------------ concurrency

    @Test
    void concurrentDuplicatesAndAUserAction_endInOneConsistentState_withOneEffectPerReference() throws Exception {
        String ref = chargeInFlight("success");
        var verified = paystackClient.verify(com.example.perfume_budget.platform.billing.BillingEnvironment.TEST, ref);
        var tx = ((com.example.perfume_budget.platform.billing.paystack.PaystackResult.Ok<com.example.perfume_budget.platform.billing.paystack.PaystackModels.Transaction>) verified).value();
        TransactionTemplate tt = new TransactionTemplate(txm);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        List<Callable<Object>> jobs = new ArrayList<>();
        for (int i = 0; i < 4; i++) { // webhooks and reconciliation racing on the same reference
            jobs.add(() -> tt.execute(s -> apply.applyVerifiedCharge(com.example.perfume_budget.platform.billing.BillingEnvironment.TEST, tx, BillingActor.WEBHOOK)));
        }
        jobs.add(() -> state.submitIfLegal(tenantId, BillingEvent.of(BillingEventType.CANCEL_REQUESTED, Instant.now()), BillingActor.SYSTEM, null, "user cancel"));
        jobs.add(() -> state.submitIfLegal(tenantId, BillingEvent.of(BillingEventType.ACCESS_RESTRICTED_MANUAL, Instant.now()), BillingActor.SYSTEM, null, "admin"));
        jobs.add(() -> state.submitIfLegal(tenantId, BillingEvent.of(BillingEventType.ACCESS_RESTORED_MANUAL, Instant.now()), BillingActor.SYSTEM, null, "admin"));
        jobs.add(() -> state.submitIfLegal(tenantId, BillingEvent.of(BillingEventType.CANCEL_REVERSED, Instant.now()), BillingActor.SYSTEM, null, "user"));
        List<Future<Object>> futures = pool.invokeAll(jobs, 60, TimeUnit.SECONDS);
        for (Future<Object> f : futures) {
            f.get(); // no deadlock, no exception
        }
        pool.shutdown();
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_SUCCEEDED' AND reference = ?", ref)).as("ONE success effect").isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'TRIAL_CHARGE_SUCCEEDED'")).isEqualTo(1);
        String lifecycle = subscriptionField("lifecycle_status");
        assertThat(lifecycle).isEqualTo("ACTIVE");
        // the final access state agrees with the projection and the invariants of the table (the CHECK constraints would have refused otherwise)
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo(subscriptionField("access_state"));
        assertThat(subscriptionField("version")).isNotNull();
    }

    @Test
    void twoWorkersOnTheSameEvents_processEachOnce_skipLockedKeepsThemApart() throws Exception {
        String ref = chargeInFlight("success");
        deliver("charge.success", 31, ref, 39900, "success");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<Integer>> f = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            f.add(pool.submit(() -> worker.round()));
        }
        int claimed = f.get(0).get(30, TimeUnit.SECONDS) + f.get(1).get(30, TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(claimed).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_SUCCEEDED'")).isEqualTo(1);
    }

    @Test
    void theMemberCanPayWhileRestricted_aVerifiedSuccessSettlesAReadOnlySubscription_billingIsNeverBlockedByReadOnly() throws Exception {
        putSubscription("PAST_DUE", "FAILED", "READ_ONLY", "PAYSTACK");
        String ref = ref("rn", 3, 2);
        insertPayment(ref, "RETRY", 39900, "PENDING", 2);
        fake.seedTransaction(ref, 39900, ownerEmail(), "success");
        deliver("charge.success", 40, ref, 39900, "success");
        drainWorker();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).as("E8 restores FULL").isEqualTo("FULL");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("FULL");
        assertThat(string("SELECT action FROM master.billing_audit_log WHERE tenant_id = ? AND action = 'ACCESS_RESTORED'", tenantId)).isEqualTo("ACCESS_RESTORED");
    }

    @Test
    void aManualRestriction_isNotLiftedByAPayment() throws Exception {
        putSubscription("PAST_DUE", "FAILED", "READ_ONLY", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET manual_restriction = TRUE WHERE tenant_id = ?", tenantId);
        String ref = ref("rn", 3, 2);
        insertPayment(ref, "RETRY", 39900, "PENDING", 2);
        fake.seedTransaction(ref, 39900, ownerEmail(), "success");
        deliver("charge.success", 41, ref, 39900, "success");
        drainWorker();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
    }

    private static final String T0 = "2027-01-01T00:00:00Z", T1 = "2027-02-01T00:00:00Z", T2 = "2027-03-01T00:00:00Z", T3 = "2027-04-01T00:00:00Z";

    private void success(String reference, long eventId, long amount) throws Exception {
        fake.seedTransaction(reference, amount, ownerEmail(), "success");
        deliver("charge.success", eventId, reference, amount, "success");
        drainWorker();
    }

    private String periodOf() {
        return subscriptionField("period_start") + ".." + subscriptionField("period_end") + " next=" + subscriptionField("next_billing_at");
    }

    @Test
    void realPeriods_trialConversionThenRenewalThenFailureAndRetry_everyPaidPeriodSettlesAndAdvancesTheDates() throws Exception {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz WHERE tenant_id = ?", T0, tenantId);
        // trial conversion [T0, T1): E2 adopts the period and next_billing_at = the period end
        String tc = ref("tc", 0, 1);
        long tcId = insertPayment(tc, "TRIAL_CONVERSION", 39900, "PENDING", 1, T0, T1);
        success(tc, 60, 39900);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("period_start")).startsWith("2027-01-01");
        assertThat(subscriptionField("period_end")).startsWith("2027-02-01");
        assertThat(subscriptionField("next_billing_at")).startsWith("2027-02-01");
        assertThat(string("SELECT flagged::text FROM master.billing_payments WHERE id = ?", tcId)).isEqualTo("false");
        // renewal [T1, T2): E3 then success: E4 moves the period and next_billing_at
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        String rn = ref("rn", 1, 1);
        insertPayment(rn, "RENEWAL", 39900, "PENDING", 1, T1, T2);
        success(rn, 61, 39900);
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("period_end")).startsWith("2027-03-01");
        assertThat(subscriptionField("next_billing_at")).startsWith("2027-03-01");
        // renewal [T2, T3) FAILS (E5: the period is not advanced), then the retry of the SAME period succeeds (E8)
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        String rn2 = ref("rn", 2, 1);
        insertPayment(rn2, "RENEWAL", 39900, "PENDING", 1, T2, T3);
        fake.seedTransaction(rn2, 39900, ownerEmail(), "failed");
        deliver("charge.failed", 62, rn2, 39900, "failed");
        drainWorker();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("period_end")).as("a failed charge does not advance the period").startsWith("2027-03-01");
        String retry = ref("rn", 2, 2);
        insertPayment(retry, "RETRY", 39900, "PENDING", 2, T2, T3);
        success(retry, 63, 39900);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("grace_ends_at")).isNull();
        assertThat(subscriptionField("period_start")).startsWith("2027-03-01");
        assertThat(subscriptionField("period_end")).startsWith("2027-04-01");
        assertThat(subscriptionField("next_billing_at")).startsWith("2027-04-01");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE flagged")).isZero();
        // a stale success of an OLD period (the trial conversion again) is flagged and changes nothing
        String stale = ref("rn", 1, 2);
        long staleId = insertPayment(stale, "RETRY", 100, "PENDING", 2, T1, T2);
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        success(stale, 64, 100);
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE id = ?", staleId)).isEqualTo("PERIOD_MISMATCH");
        assertThat(subscriptionField("period_end")).startsWith("2027-04-01");
        assertThat(subscriptionField("payment_status")).isEqualTo("PENDING");
    }

    /** Trial conversion [T0,T1), renewal [T1,T2), renewal [T2,T3) failed then paid by its retry: ACTIVE/CURRENT, period [T2,T3). */
    private void chainToPaidThirdPeriod() throws Exception {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz WHERE tenant_id = ?", T0, tenantId);
        insertPayment(ref("tc", 0, 1), "TRIAL_CONVERSION", 39900, "PENDING", 1, T0, T1);
        success(ref("tc", 0, 1), 70, 39900);
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        insertPayment(ref("rn", 1, 1), "RENEWAL", 39900, "PENDING", 1, T1, T2);
        success(ref("rn", 1, 1), 71, 39900);
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        insertPayment(ref("rn", 2, 1), "RENEWAL", 39900, "PENDING", 1, T2, T3);
        fake.seedTransaction(ref("rn", 2, 1), 39900, ownerEmail(), "failed");
        deliver("charge.failed", 72, ref("rn", 2, 1), 39900, "failed");
        drainWorker();
        insertPayment(ref("rn", 2, 2), "RETRY", 39900, "PENDING", 2, T2, T3);
        success(ref("rn", 2, 2), 73, 39900);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("period_end")).startsWith("2027-04-01");
    }

    @Test
    void aStalePaymentOfAnOldPeriod_whileNothingIsInFlight_isFlaggedStalePeriod_withAFindingAndTheRealReasonInTheAudit() throws Exception {
        chainToPaidThirdPeriod();
        String old = ref("rn", 1, 3);
        long id = insertPayment(old, "RETRY", 39900, "PENDING", 3, T0, T1);
        success(old, 74, 39900);
        assertThat(paymentStatus(old)).isEqualTo("SUCCESS");
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE id = ?", id)).isEqualTo("STALE_PERIOD");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_FLAGGED' AND reason = 'STALE_PERIOD' AND reference = ?", old)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE type = 'STATUS_MISMATCH' AND reference = ?", old)).as("refund review").isEqualTo(1);
        assertThat(subscriptionField("period_end")).startsWith("2027-04-01");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        // replay-safe: the same event again, and a re-queued one, change and flag nothing more
        deliver("charge.success", 74, old, 39900, "success");
        exec("UPDATE master.billing_webhook_events SET status = 'RECEIVED', next_attempt_at = now()");
        drainWorker();
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_FLAGGED' AND reference = ?", old)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE reference = ?", old)).isEqualTo(1);
    }

    @Test
    void aFailedChargeConfirmedLateAfterItsRetryPaid_isADoubleCharge_flaggedDuplicatePeriod() throws Exception {
        chainToPaidThirdPeriod();
        String failed = ref("rn", 2, 1); // FAILED locally; Paystack now says it succeeded after all
        fake.seedTransaction(failed, 39900, ownerEmail(), "success");
        deliver("charge.success", 75, failed, 39900, "success");
        drainWorker();
        assertThat(paymentStatus(failed)).isEqualTo("SUCCESS");
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE reference = ?", failed)).isEqualTo("DUPLICATE_PERIOD");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE reference = ?", failed)).isEqualTo(1);
        assertThat(subscriptionField("period_end")).startsWith("2027-04-01");
    }

    @Test
    void aPastDueSubscriptionWithoutAPeriod_compares_theRetryWithTheTrialEnd_notWithAnything() throws Exception {
        putSubscription("PAST_DUE", "FAILED", "GRACE", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz WHERE tenant_id = ?", T0, tenantId);
        String wrong = ref("rn", 5, 2);
        long wid = insertPayment(wrong, "RETRY", 100, "PENDING", 2, "2030-05-01T00:00:00Z", "2030-06-01T00:00:00Z");
        success(wrong, 76, 100);
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE id = ?", wid)).isEqualTo("PERIOD_MISMATCH");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        String right = ref("tc", 0, 2);
        insertPayment(right, "RETRY", 100, "PENDING", 2, T0, T1);
        success(right, 77, 100);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("period_end")).startsWith("2027-02-01");
    }

    @Test
    void whenTheFlagWasAlreadySet_theAuditNeverClaimsAnotherReason() throws Exception {
        chainToPaidThirdPeriod();
        String old = ref("rn", 1, 3);
        long id = insertPayment(old, "RETRY", 39900, "PENDING", 3, T0, T1);
        exec("UPDATE master.billing_payments SET flagged = TRUE, flag_reason = 'AMOUNT_MISMATCH' WHERE id = ?", id);
        success(old, 78, 39900);
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE id = ?", id)).isEqualTo("AMOUNT_MISMATCH");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_FLAGGED' AND reference = ?", old)).isZero();
    }

    @Test
    void aTrialConversionPaymentOfAnotherPeriodStart_isFlagged_andTheTrialStays() throws Exception {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz WHERE tenant_id = ?", T1, tenantId);
        String tc = ref("tc", 0, 1);
        long id = insertPayment(tc, "TRIAL_CONVERSION", 100, "PENDING", 1, T0, T1);
        success(tc, 65, 100);
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE id = ?", id)).isEqualTo("PERIOD_MISMATCH");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
    }

    @Test
    void anUpgradeCharge_withARealPeriod_isRecorded_appliesItsSnapshotPlan_changesNoDatesAndIsNotFlagged() throws Exception {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET plan_id = 2, billing_interval = 'MONTHLY', locked_price_pesewas = 39900, period_start = ?::timestamptz, "
                + "period_end = ?::timestamptz, next_billing_at = ?::timestamptz WHERE tenant_id = ?", T0, T1, T1, tenantId);
        String up = ref("up", 1, 1);
        // BILL-03: an upgrade payment carries the plan snapshot it was made for (the apply path never reads the live catalog)
        long id = scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, "
                + "status, attempt_no, customer_email, period_start, period_end, plan_id, plan_code, plan_name, plan_interval, plan_price_pesewas) "
                + "VALUES (?,?,?, 'TEST', ?, 'UPGRADE', 5000, 'PENDING', 1, ?, ?::timestamptz, ?::timestamptz, 3, 'SCALE', 'Scale', 'MONTHLY', 99900) RETURNING id",
                tenantId, slug, ownerEmail(), up, ownerEmail(), T0, T1);
        success(up, 66, 5000);
        assertThat(paymentStatus(up)).isEqualTo("SUCCESS");
        assertThat(string("SELECT flagged::text FROM master.billing_payments WHERE id = ?", id)).isEqualTo("false");
        assertThat(subscriptionField("plan_id")).isEqualTo("3");
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo("99900");
        assertThat(subscriptionField("period_end")).startsWith("2027-02-01");
        assertThat(subscriptionField("next_billing_at")).startsWith("2027-02-01");
    }

    @Test
    void anUpgradeSuccessThatNoLongerFitsTheSubscription_isFlagged_nothingChanges() throws Exception {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET plan_id = 2, period_start = ?::timestamptz, period_end = ?::timestamptz, next_billing_at = ?::timestamptz "
                + "WHERE tenant_id = ?", T0, T1, T1, tenantId);
        String up = ref("up", 2, 1);
        // a payment row with NO snapshot (a row from before BILL-03): money taken, nothing may change, refund review
        long id = insertPayment(up, "UPGRADE", 5000, "PENDING", 1, T0, T1);
        success(up, 67, 5000);
        assertThat(paymentStatus(up)).isEqualTo("SUCCESS");
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE id = ?", id)).isEqualTo("STATE_MISMATCH");
        assertThat(subscriptionField("plan_id")).isEqualTo("2");
    }

    @Test
    void aRefundThatPaystackSaysDoesNotExist_isAnOrphanFinding_notFiveRetries() throws Exception {
        String body = "{\"event\":\"refund.processed\",\"data\":{\"status\":\"processed\",\"transaction_reference\":\"sub-t-1-tc-0-1\",\"refund_reference\":\"987654\"}}";
        assertThat(signedHook(body).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(string("SELECT status || '/' || failure_class || '/' || attempts FROM master.billing_webhook_events")).isEqualTo("FAILED/UNKNOWN_REFERENCE/1");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE type = 'ORPHAN_REFUND'")).isEqualTo(1);
    }

    @Test
    void aChargeEventForATransactionPaystackDoesNotKnow_isReported_notRetriedAsAnOutage() throws Exception {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String r = reference();
        insertPayment(r, "TRIAL_CONVERSION", 100, "PENDING", 1);
        deliver("charge.success", 67, r, 100, "success"); // the fake has no such transaction: 404
        drainWorker();
        assertThat(string("SELECT status || '/' || failure_class FROM master.billing_webhook_events")).isEqualTo("FAILED/UNKNOWN_REFERENCE");
        assertThat(paymentStatus(r)).isEqualTo("PENDING");
    }

    @Test
    void aPaymentOfAnotherEnvironment_cannotSettleASubscriptionOfThisOne() throws Exception {
        putSubscription("PAST_DUE", "FAILED", "READ_ONLY", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET environment = 'LIVE' WHERE tenant_id = ?", tenantId);
        String r = ref("rn", 1, 2);
        long id = insertPayment(r, "RETRY", 100, "PENDING", 2);
        fake.seedTransaction(r, 100, ownerEmail(), "success");
        deliver("charge.success", 52, r, 100, "success");
        drainWorker();
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE id = ?", id)).isEqualTo("ENVIRONMENT_MISMATCH");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
    }

    // ------------------------------------------------------------------------------------------ dispute

    @Test
    void aDispute_isAnAlertOnly_noStateAccessOrMoneyChange() throws Exception {
        String ref = chargeInFlight("success");
        String body = "{\"event\":\"charge.dispute.create\",\"data\":{\"id\":4411,\"refund_amount\":39900,\"currency\":\"GHS\","
                + "\"transaction\":{\"reference\":\"" + ref + "\",\"amount\":39900},\"status\":\"awaiting-merchant-response\"}}";
        assertThat(signedHook(body).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(string("SELECT status FROM master.billing_webhook_events")).isEqualTo("PROCESSED");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'DISPUTE_RECEIVED'")).isEqualTo(1);
        assertThat(paymentStatus(ref)).isEqualTo("PENDING");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
    }
}
