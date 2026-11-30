package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.example.perfume_budget.platform.billing.job.TrialEndService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-02 AC5, AC6, AC9, AC10 / billing.md 7.2, 7.3, 7.12, 8.7: the trial-end job against the fake Paystack with REAL periods:
 * a charge with a deterministic reference whose payment row exists before the call, success settling [trialEndsAt, +1 month),
 * failure into the state machine, no second charge after a timeout / outage / crash / duplicate run / race, a refused charge
 * verified before it is failed, cancel at trial end, and the existing MANUAL tenants (never charged, E20 NO_CARD grace only).
 */
class TrialChargeIntegrationTest extends AbstractCardIntegrationTest {

    @Autowired TrialEndService trialEnd;
    @Autowired com.example.perfume_budget.platform.billing.settings.BillingSettingsService settingsService;

    static final long PRICE = 14900;
    Instant trialEnds;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billtrialchg");
        enableBilling();
        trialEnds = billingClock.now().minus(5, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
        trialing("PAYSTACK", trialEnds, PRICE, false);
        storeCard(tenantId, FakeCard.SUCCESS);
        fake.hangMillis(1500);
    }

    /** A TRIALING subscription whose trial ends at {@code ends}. */
    private void trialing(String mode, Instant ends, long price, boolean cancel) {
        putSubscription("TRIALING", mode.equals("PAYSTACK") ? "CURRENT" : "NONE", "FULL", mode);
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz, next_billing_at = ?::timestamptz, locked_price_pesewas = ?, "
                + "cancel_at_period_end = ? WHERE tenant_id = ?", ends.toString(), mode.equals("PAYSTACK") ? ends.toString() : null, price, cancel, tenantId);
        exec("UPDATE master.tenants SET trial_ends_at = ?::timestamptz WHERE id = ?", ends.toString(), tenantId);
    }

    /** The key ping of enableBilling aside, no charge, verify or refund went to Paystack. */
    private void noMoneyCalls() {
        assertThat(fake.requests().stream().filter(r -> r.path().startsWith("/transaction/charge_authorization") || r.path().startsWith("/transaction/verify")
                || r.path().startsWith("/refund")).toList()).as("no money call at all").isEmpty();
    }

    private String ref() {
        return "sub-t-" + tenantId + "-tc-0-1";
    }

    private BillingRound.Result run() {
        return round.runOnce(billingClock.now());
    }

    private String ts(String column) {
        return string("SELECT to_char(" + column + " AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
    }

    // ------------------------------------------------------------------------------------------ success

    @Test
    void firstCharge_chargesTheLockedPriceOnce_settlesWithRealPeriods_nextBillingIsThePeriodEnd() throws Exception {
        assertThat(run().trialCharges()).isEqualTo(1);
        assertThat(paymentStatus(ref())).isEqualTo("SUCCESS");
        assertThat(string("SELECT purpose FROM master.billing_payments WHERE reference = ?", ref())).isEqualTo("TRIAL_CONVERSION");
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", ref())).isEqualTo(PRICE);
        assertThat(scalar("SELECT attempt_no FROM master.billing_payments WHERE reference = ?", ref())).isEqualTo(1);
        String end = trialEnds.atZone(java.time.ZoneOffset.UTC).plusMonths(1).toInstant().toString();
        assertThat(string("SELECT to_char(period_start AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master.billing_payments WHERE reference = ?", ref()))
                .isEqualTo(trialEnds.toString());
        assertThat(string("SELECT to_char(period_end AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master.billing_payments WHERE reference = ?", ref()))
                .isEqualTo(end);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(ts("period_start")).as("the period starts at the TRIAL END, not at the charge time").isEqualTo(trialEnds.toString());
        assertThat(ts("period_end")).isEqualTo(end);
        assertThat(ts("next_billing_at")).isEqualTo(end);
        assertThat(ts("trial_ends_at")).isEqualTo(trialEnds.toString());
        assertThat(fake.chargesCreated(ref())).isEqualTo(1);
        var charge = fake.requests("POST", "/transaction/charge_authorization").get(0);
        assertThat(charge.amount()).isEqualTo(PRICE);
        assertThat(charge.reference()).isEqualTo(ref());
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'TRIAL_CHARGE_SUCCEEDED' AND tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void aDuplicateRun_neverChargesTwice() throws Exception {
        run();
        run();
        run();
        assertThat(fake.chargesCreated(ref())).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void twoWorkersOnTheSameSubscription_oneCharge() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        var cfg = settingsService.current();
        try {
            List<Future<TrialEndService.Result>> fs = List.of(
                    pool.submit(() -> { go.await(); return trialEnd.process(tenantId, billingClock.now(), cfg); }),
                    pool.submit(() -> { go.await(); return trialEnd.process(tenantId, billingClock.now(), cfg); }));
            go.countDown();
            for (Future<TrialEndService.Result> f : fs) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(fake.chargesCreated(ref())).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void atExactlyTheTrialEnd_theTrialIsDue_oneSecondBefore_itIsNot() throws Exception {
        round.runOnce(trialEnds.minusSeconds(1));
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        round.runOnce(trialEnds);
        assertThat(paymentStatus(ref())).isEqualTo("SUCCESS");
    }

    @Test
    void exclusiveTax_isAddedHalfUp_inIntegerPesewas() throws Exception {
        setting("taxRateBps", 1500);
        setting("taxInclusive", false);
        trialing("PAYSTACK", trialEnds, 14905, false); // 14905 * 15% = 2235.75: HALF_UP is 2236 (a truncation would say 2235)
        run();
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", ref())).isEqualTo(14905 + 2236);
    }

    @Test
    void aFreePlan_startsThePeriodWithoutAnyCharge() throws Exception {
        trialing("PAYSTACK", trialEnds, 0, false);
        run();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(ts("period_start")).isEqualTo(trialEnds.toString());
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(fake.totalChargesCreated()).isZero();
    }

    // ------------------------------------------------------------------------------------------ failure

    @Test
    void aDeclinedFirstCharge_entersTheFailurePolicy_graceAndRetrying_noSecondAttemptInTheSameRound() throws Exception {
        fake.script("sub-t-" + tenantId + "-tc", FakeOutcome.DECLINED);
        run();
        assertThat(paymentStatus(ref())).isEqualTo("FAILED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        assertThat(subscriptionField("payment_status")).isEqualTo("RETRYING");
        assertThat(subscriptionField("past_due_reason")).isEqualTo("CHARGE_FAILED");
        assertThat(subscriptionField("grace_ends_at")).isNotNull();
        assertThat(subscriptionField("trial_ends_at")).isNotNull();
        assertThat(subscriptionField("period_start")).as("a failed first charge starts no period").isNull();
        assertThat(fake.chargesCreated(ref())).isEqualTo(1);
        run();
        assertThat(fake.totalChargesCreated()).as("BILL-04 owns the retries; this round never charges again").isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PAYMENT_FAILED' AND tenant_id = ?", tenantId))
                .as("the payment row and the state change: once each").isEqualTo(2);
    }

    @Test
    void aTimeoutAfterTheChargeProcessed_isResolvedByVerify_neverByChargingAgain() throws Exception {
        fake.script("sub-t-" + tenantId + "-tc", FakeOutcome.TIMEOUT);
        run();
        assertThat(fake.chargesCreated(ref())).isEqualTo(1);
        assertThat(paymentStatus(ref())).isEqualTo("SUCCESS");
        assertThat(fake.requests("GET", "/transaction/verify/")).isNotEmpty();
        run();
        assertThat(fake.chargesCreated(ref())).isEqualTo(1);
    }

    @Test
    void anOutageBeforeTheCharge_leavesThePaymentPending_theNextRoundSendsTheSameReference_exactlyOneCharge() throws Exception {
        fake.script("sub-t-" + tenantId + "-tc", FakeOutcome.SERVER_ERROR);
        run();
        assertThat(paymentStatus(ref())).as("row inserted BEFORE the call, still pending").isEqualTo("PENDING");
        assertThat(subscriptionField("payment_status")).isEqualTo("PENDING");
        assertThat(fake.chargesCreated(ref())).isZero();
        run();
        assertThat(paymentStatus(ref())).isEqualTo("SUCCESS");
        assertThat(fake.chargesCreated(ref())).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void aCrashAfterTheRowButBeforeTheCall_isRecovered_withOneCharge() throws Exception {
        long id = insertPayment(ref(), "TRIAL_CONVERSION", PRICE, "PENDING", 1, trialEnds.toString(),
                trialEnds.atZone(java.time.ZoneOffset.UTC).plusMonths(1).toInstant().toString());
        assertThat(id).isPositive();
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        run();
        assertThat(paymentStatus(ref())).isEqualTo("SUCCESS");
        assertThat(fake.chargesCreated(ref())).isEqualTo(1);
    }

    @Test
    void aLostAnswerThatActuallyCharged_isFoundByVerify_theCardIsNotChargedAgain() throws Exception {
        // the first attempt charged at Paystack, our process died before it saw the answer: the row is PENDING
        String code = mintCard(ownerEmail());
        paystackClient.chargeAuthorization(BillingEnvironment.TEST,
                new com.example.perfume_budget.platform.billing.paystack.PaystackModels.ChargeCommand(ownerEmail(), PRICE, code, ref()));
        insertPayment(ref(), "TRIAL_CONVERSION", PRICE, "PENDING", 1, trialEnds.toString(),
                trialEnds.atZone(java.time.ZoneOffset.UTC).plusMonths(1).toInstant().toString());
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        run();
        assertThat(paymentStatus(ref())).isEqualTo("SUCCESS");
        assertThat(fake.chargesCreated(ref())).as("exactly the one charge that already existed").isEqualTo(1);
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
    }

    @Test
    void aRefusedCharge_isVerifiedBeforeItIsFailed_aDuplicateReferenceThatSucceededSettlesAsSuccess() throws Exception {
        fake.seedTransaction(ref(), PRICE, ownerEmail(), "success"); // an earlier attempt succeeded; Paystack answers 400 duplicate
        run();
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).hasSize(1);
        assertThat(paymentStatus(ref())).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void aRefusedChargeUnknownToPaystack_isFailed_afterAVerifyConfirmedItNeverExisted() throws Exception {
        // the stored authorization was deactivated at Paystack: the charge is refused (400) and the reference does not exist
        var token = authorizations.chargeToken(tenantId, BillingEnvironment.TEST).orElseThrow();
        paystackClient.deactivateAuthorization(BillingEnvironment.TEST, token.chargeCode());
        run();
        assertThat(fake.requests("GET", "/transaction/verify/")).as("verified before failing").isNotEmpty();
        assertThat(paymentStatus(ref())).isEqualTo("FAILED");
        assertThat(string("SELECT failure_code FROM master.billing_payments WHERE reference = ?", ref())).isEqualTo("REJECTED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(fake.chargesCreated(ref())).isZero();
    }

    // ------------------------------------------------------------------------------------------ cancel, no card, existing tenants

    @Test
    void cancelDuringTheTrial_noCharge_atTrialEndTheSubscriptionIsCanceledAndReadOnly() throws Exception {
        trialing("PAYSTACK", trialEnds, PRICE, true);
        run();
        assertThat(fake.totalChargesCreated()).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(subscriptionField("payment_status")).isEqualTo("NONE");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'TRIAL_ENDED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        run();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'TRIAL_ENDED' AND tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void aTrialThatHasNotEnded_isNeverTouched_evenWithACancelFlag() throws Exception {
        Instant future = billingClock.now().plus(3, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        trialing("PAYSTACK", future, PRICE, true);
        run();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
    }

    @Test
    void manualTrialWithoutACard_endsInNoCardGrace_zeroChargeAttempts_neverReadOnly() throws Exception {
        trialing("MANUAL", trialEnds, PRICE, false);
        exec("DELETE FROM master.billing_authorizations WHERE tenant_id = ?", tenantId);
        run();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("past_due_reason")).isEqualTo("NO_CARD");
        assertThat(subscriptionField("payment_status")).isEqualTo("FAILED");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("GRACE");
        noMoneyCalls();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind IN ('TRIAL_ENDED','GRACE_STARTED')", tenantId)).isEqualTo(2);
        run();
        assertThat(subscriptionField("lifecycle_status")).as("once").isEqualTo("PAST_DUE");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE tenant_id = ? AND action = 'GRACE_STARTED'", tenantId)).isEqualTo(1);
    }

    @Test
    void aBackfilledExpiredManualTrial_isPickedUpOnTheFirstRun_butNeverChargedAndStillFullyUsable() throws Exception {
        trialing("MANUAL", billingClock.now().minus(90, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS), 0, false);
        run();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("access_state")).as("grace is full access: nothing moves an existing tenant to READ_ONLY").isEqualTo("GRACE");
        noMoneyCalls();
    }

    @Test
    void manualActiveAndManualCanceledTenants_areNeverTouched() throws Exception {
        putSubscription("ACTIVE", "NONE", "FULL", "MANUAL");
        run();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        putSubscription("CANCELED", "NONE", "READ_ONLY", "MANUAL");
        run();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        noMoneyCalls();
    }

    @Test
    void billingNotEnabled_nothingIsChargedEndedOrReminded_evenForDueTrials() throws Exception {
        setting("billingEnabled", false);
        trialing("MANUAL", trialEnds, PRICE, false);
        run();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        trialing("PAYSTACK", trialEnds, PRICE, false);
        run();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox")).isZero();
    }

    @Test
    void aSubscriptionOfAnotherEnvironment_isNotChargedWithTheActiveKeys() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET environment = 'LIVE' WHERE tenant_id = ?", tenantId);
        // a usable LIVE card exists: only the environment filter keeps the job away from it
        String liveCode = fake.mintAuthorization(FakeCard.SUCCESS, ownerEmail());
        new org.springframework.transaction.support.TransactionTemplate(cardTxm).executeWithoutResult(st -> authorizations.storeDefault(tenantId,
                BillingEnvironment.LIVE, "sub-card-l-livecardlivecardlivecard", new com.example.perfume_budget.platform.billing.paystack.PaystackModels.Authorization(
                        liveCode, "SIG_LIVE", "visa", "4081", "12", "2030", "B", "card", true)));
        run();
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).as("no payment row either").isZero();
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
    }

    @Test
    void aPaystackSubscriptionWithoutAUsableCard_isNeverChargedAndIsReported() throws Exception {
        exec("UPDATE master.billing_authorizations SET status = 'REPLACED', is_default = FALSE WHERE tenant_id = ?", tenantId);
        run();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(fake.requests("POST", "/transaction/charge_authorization")).isEmpty();
    }

    @Test
    void theJobUsesTheBillingClock_notTheGlobalOne() throws Exception {
        Instant future = billingClock.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        trialing("PAYSTACK", future, PRICE, false);
        run();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        billingClock.advanceSeconds(3 * 86400);
        run();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(ts("period_start")).isEqualTo(future.toString());
    }

    // ------------------------------------------------------------------------------------------ Q-M1: verified amount / currency mismatch

    private void mismatchLeavesTheTrial(FakeOutcome outcome, String flag) throws Exception {
        fake.script("sub-t-" + tenantId + "-tc", outcome);
        run();
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE reference = ?", ref())).isEqualTo(flag);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE reference = ? AND type = 'STATUS_MISMATCH'", ref())).isEqualTo(1);
        assertThat(subscriptionField("lifecycle_status")).as("no endless free trial").isEqualTo("PAST_DUE");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        int verifies = fake.requests("GET", "/transaction/verify/").size();
        run();
        run();
        assertThat(fake.requests("GET", "/transaction/verify/")).as("no more verify calls every round").hasSize(verifies);
        assertThat(fake.chargesCreated(ref())).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE reference = ?", ref())).isEqualTo(1);
    }

    @Test
    void aVerifiedWrongAmount_raisesAFinding_leavesTheTrialIntoGrace_andIsNotVerifiedAgain() throws Exception {
        mismatchLeavesTheTrial(FakeOutcome.WRONG_AMOUNT, "AMOUNT_MISMATCH");
    }

    @Test
    void aVerifiedWrongCurrency_raisesAFinding_leavesTheTrialIntoGrace_andIsNotVerifiedAgain() throws Exception {
        mismatchLeavesTheTrial(FakeOutcome.WRONG_CURRENCY, "CURRENCY_MISMATCH");
    }
}
