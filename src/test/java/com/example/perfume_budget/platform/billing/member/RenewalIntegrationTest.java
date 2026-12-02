package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.example.perfume_budget.platform.billing.BillingRound;
import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.example.perfume_budget.support.TestPlans;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * BILL-04 AC1-AC4, AC7, AC9, AC11 / billing.md 7.7, 8: the renewal job and the whole failure timeline against the fake Paystack on an
 * injected clock: the renewal charge (anchor periods, the scheduled change applied FIRST, a scheduled cancellation ends it), the first
 * failure (grace, the stored retry schedule, the dunning mail), the retries on days 1, 3 and 5, the grace expiry (read-only, seen from
 * a tenant request), the automatic restore, and the summary fields the earlier tickets left null.
 */
class RenewalIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final long GROWTH = TestPlans.GROWTH_ID;
    static final long SCALE = TestPlans.SCALE_ID;
    static final AtomicInteger COUPONS = new AtomicInteger();

    Instant start;
    Instant end;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billrenew");
        start = Instant.parse("2027-02-15T09:00:00Z");
        end = Instant.parse("2027-03-15T09:00:00Z"); // due at "now" (2027-03-15T10:00Z)
        putActive(GROWTH, "MONTHLY", 39900, start);
        fake.hangMillis(1500);
        exec("DELETE FROM " + tenant.schemaName() + ".coupons");
    }

    // ------------------------------------------------------------------------------------------------ helpers

    String rn(int n, int attempt) {
        return "sub-t-" + tenantId + "-rn-" + n + "-" + attempt;
    }

    String rnPrefix() {
        return "sub-t-" + tenantId + "-rn";
    }

    BillingRound.Result runAt(Instant at) {
        billingClock.moveTo(at);
        return round.runOnce(at);
    }

    /** The instant of the first failure as STORED (whole seconds of the billing clock), so day(n) is exactly the n-th day of the grace. */
    Instant failedAt;

    Instant f() {
        String v = ts("grace_started_at");
        if (v != null) {
            failedAt = Instant.parse(v); // remembered: the settlement clears it
        }
        return failedAt;
    }

    Instant day(int n) {
        return f().plus(Duration.ofDays(n));
    }

    String ts(String column) {
        return string("SELECT to_char(" + column + " AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
    }

    String pts(String column, String reference) {
        return string("SELECT to_char(" + column + " AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master.billing_payments WHERE reference = ?", reference);
    }

    long outbox(String kind) {
        return scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = ?", tenantId, kind);
    }

    int chargeCalls() {
        return fake.requests("POST", "/transaction/charge_authorization").size();
    }

    int verifyCalls() {
        return fake.requests("GET", "/transaction/verify").size();
    }

    int couponWrite() throws Exception {
        MockHttpServletResponse r = as(adminCookie2, post("/api/v1/coupon/add-coupon"), "{\"couponCode\":\"BL4" + COUPONS.incrementAndGet()
                + Long.toString(System.nanoTime() % 100000, 36).toUpperCase() + "\",\"discountType\":\"FLAT\",\"discountValue\":5,\"usageLimit\":10,"
                + "\"isActive\":true,\"startDate\":\"2026-01-01\",\"expirationDate\":\"2099-12-31\"}", null);
        if (r.getStatus() == 402) {
            assertThat(body(r).at("/data/reason").asText()).isEqualTo("SUBSCRIPTION_INACTIVE");
        }
        return r.getStatus();
    }

    boolean readOnlyFlag() throws Exception {
        MockHttpServletResponse r = as(adminCookie2, get("/api/v1/admin/subscription"), null, null);
        assertThat(r.getStatus()).isEqualTo(200);
        return body(r).at("/data/readOnly").asBoolean();
    }

    void graceSettings(int graceDays, java.util.List<Integer> offsets) throws Exception {
        var o = settingsBody();
        o.put("graceDays", graceDays);
        o.set("retryOffsetsDays", JSON.valueToTree(offsets));
        MockHttpServletResponse r = putSettings(o);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
    }

    /** The renewal fails on its first attempt: PAST_DUE / RETRYING / GRACE at {@code now}. */
    void failFirstRenewal() {
        fake.script(rnPrefix(), FakeOutcome.DECLINED);
        runAt(now);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
    }

    // ------------------------------------------------------------------------------------------------ the renewal charge

    @Test
    void renewal_chargesTheLockedPriceOnce_withARealPeriod_andAdvancesTheSubscription() throws Exception {
        assertThat(runAt(now).renewals()).isEqualTo(1);
        assertThat(paymentStatus(rn(1, 1))).isEqualTo("SUCCESS");
        assertThat(string("SELECT purpose FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("RENEWAL");
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo(39900);
        assertThat(pts("period_start", rn(1, 1))).isEqualTo(end.toString());
        assertThat(pts("period_end", rn(1, 1))).isEqualTo("2027-04-15T09:00:00Z");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(ts("period_start")).isEqualTo(end.toString());
        assertThat(ts("period_end")).isEqualTo("2027-04-15T09:00:00Z");
        assertThat(ts("next_billing_at")).isEqualTo("2027-04-15T09:00:00Z");
        assertThat(fake.chargesCreated(rn(1, 1))).isEqualTo(1);
        assertThat(fake.requests("POST", "/transaction/charge_authorization").get(0).amount()).isEqualTo(39900);
        assertThat(outbox("PAYMENT_SUCCEEDED")).isEqualTo(1);
        assertThat(outbox("ACCESS_RESTORED")).isZero();
    }

    @Test
    void renewal_isDueAtExactlyThePeriodEnd_notOneSecondBefore() throws Exception {
        assertThat(runAt(end.minusSeconds(1)).renewals()).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(runAt(end).renewals()).isEqualTo(1);
        assertThat(paymentStatus(rn(1, 1))).isEqualTo("SUCCESS");
    }

    @Test
    void renewal_aDuplicateRound_neverChargesTwice() throws Exception {
        runAt(now);
        runAt(now);
        runAt(now.plusSeconds(60));
        assertThat(fake.chargesCreated(rn(1, 1))).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void renewal_periodsComeFromTheAnchor_theDayOfTheMonthNeverDrifts() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET anchor_at = '2027-01-31T08:00:00Z', period_start = '2027-01-31T08:00:00Z', "
                + "period_end = '2027-02-28T08:00:00Z', next_billing_at = '2027-02-28T08:00:00Z' WHERE tenant_id = ?", tenantId);
        runAt(Instant.parse("2027-02-28T08:00:00Z"));
        assertThat(ts("period_end")).as("Jan 31 + 2 months, not Feb 28 + 1 month").isEqualTo("2027-03-31T08:00:00Z");
        runAt(Instant.parse("2027-03-31T08:00:00Z"));
        assertThat(ts("period_end")).isEqualTo("2027-04-30T08:00:00Z");
        runAt(Instant.parse("2027-04-30T08:00:00Z"));
        assertThat(ts("period_end")).as("back to the 31st").isEqualTo("2027-05-31T08:00:00Z");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND status = 'SUCCESS'", tenantId)).isEqualTo(3);
    }

    @Test
    void renewal_theScheduledDowngradeIsAppliedBEFORETheCharge_theNewPriceIsWhatIsCharged() throws Exception {
        putActive(SCALE, "MONTHLY", 99900, start);
        exec("UPDATE master.tenant_subscriptions SET pending_plan_id = ?, pending_interval = 'MONTHLY', pending_effective_at = ?::timestamptz WHERE tenant_id = ?",
                GROWTH, end.toString(), tenantId);
        runAt(now);
        assertThat(fake.requests("POST", "/transaction/charge_authorization").get(0).amount()).as("the downgrade's price, not the old plan's").isEqualTo(39900);
        assertThat(planCode()).isEqualTo("GROWTH");
        assertThat(subscriptionField("pending_plan_id")).isNull();
        assertThat(scalar("SELECT locked_price_pesewas FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).isEqualTo(39900);
        assertThat(string("SELECT plan_code FROM master.billing_payments WHERE reference = ?", rn(1, 1))).isEqualTo("GROWTH");
        assertThat(outbox("DOWNGRADE_APPLIED")).isEqualTo(1);
    }

    @Test
    void renewal_anIntervalChangeAtTheRenewalStartsANewPeriodGrid() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET pending_plan_id = ?, pending_interval = 'ANNUAL', pending_effective_at = ?::timestamptz WHERE tenant_id = ?",
                GROWTH, end.toString(), tenantId);
        runAt(now);
        assertThat(ts("period_end")).isEqualTo("2028-03-15T09:00:00Z");
        assertThat(ts("anchor_at")).isEqualTo(end.toString());
        assertThat(fake.requests("POST", "/transaction/charge_authorization").get(0).amount()).isEqualTo(383040);
    }

    @Test
    void renewal_aScheduledCancellationEndsTheSubscriptionAtTheEnd_noCharge() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET cancel_at_period_end = TRUE WHERE tenant_id = ?", tenantId);
        runAt(now);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(subscriptionField("payment_status")).isEqualTo("NONE");
        assertThat(chargeCalls()).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(outbox("SUBSCRIPTION_ENDED")).isEqualTo(1);
        assertThat(readOnlyFlag()).isTrue();
    }

    @Test
    void renewal_aComplimentaryOrManualOrOtherEnvironmentSubscription_isNeverCharged() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET environment = 'LIVE' WHERE tenant_id = ?", tenantId);
        runAt(now);
        assertThat(chargeCalls()).as("an environment that is not the active one is never charged (O17)").isZero();
        exec("UPDATE master.tenant_subscriptions SET environment = 'TEST', billing_mode = 'MANUAL' WHERE tenant_id = ?", tenantId);
        runAt(now);
        assertThat(chargeCalls()).isZero();
    }

    @Test
    void renewal_aFreePlan_justStartsTheNextPeriod() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET locked_price_pesewas = 0 WHERE tenant_id = ?", tenantId);
        runAt(now);
        assertThat(chargeCalls()).isZero();
        assertThat(ts("period_start")).isEqualTo(end.toString());
        assertThat(ts("period_end")).isEqualTo("2027-04-15T09:00:00Z");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
    }

    // ------------------------------------------------------------------------------------------------ crashes and unknown outcomes

    @Test
    void renewal_aCrashAfterTheRowBeforeTheCall_isResolvedByVerify_thenSentOnceWithTheSameReference() throws Exception {
        insertPayment(rn(1, 1), "RENEWAL", 39900, "PENDING", 1, end.toString(), "2027-04-15T09:00:00Z");
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        runAt(now);
        assertThat(paymentStatus(rn(1, 1))).isEqualTo("SUCCESS");
        assertThat(fake.chargesCreated(rn(1, 1))).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).as("no second reference").isEqualTo(1);
    }

    @Test
    void renewal_aTimeout_isResolvedByVerify_neverChargedAgain() throws Exception {
        fake.script(rnPrefix(), FakeOutcome.TIMEOUT);
        runAt(now);
        runAt(now.plusSeconds(30));
        assertThat(fake.chargesCreated(rn(1, 1))).isEqualTo(1);
        assertThat(paymentStatus(rn(1, 1))).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void renewal_aServerError_staysPending_andIsSentAgainOnlyWithTheSameReference() throws Exception {
        fake.script(rnPrefix(), FakeOutcome.SERVER_ERROR);
        runAt(now);
        assertThat(paymentStatus(rn(1, 1))).as("a 5xx is never a failure").isEqualTo("PENDING");
        assertThat(subscriptionField("payment_status")).isEqualTo("PENDING");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        runAt(now.plusSeconds(30));
        assertThat(paymentStatus(rn(1, 1))).isEqualTo("SUCCESS");
        assertThat(fake.chargesCreated(rn(1, 1))).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(fake.requests("POST", "/transaction/charge_authorization").stream().map(r -> r.reference()).distinct().toList()).containsExactly(rn(1, 1));
    }

    @Test
    void renewal_ourKeyRejected_isAPlatformFault_nothingFails_theMemberKeepsAccess() throws Exception {
        fake.outage(403, "Invalid key");
        runAt(now);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(paymentStatus(rn(1, 1))).isIn("PENDING", "INITIATED");
        assertThat(outbox("PAYMENT_FAILED")).isZero();
    }

    @Test
    void renewal_anInFlightPaymentThatIsNotOurs_blocksTheRenewal_withAFindingAndAMetric_neverASilentSkip() throws Exception {
        insertPayment(rn(0, 9).replace("-rn-", "-up-"), "UPGRADE", 5000, "PENDING", 1);
        exec("UPDATE master.tenant_subscriptions SET payment_status = 'PENDING' WHERE tenant_id = ?", tenantId);
        runAt(now);
        runAt(now.plusSeconds(60));
        assertThat(chargeCalls()).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'RENEWAL'", tenantId)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE tenant_id = ? AND finding_key = 'in-flight-blocks-renewal'", tenantId))
                .as("one finding, not one per round").isEqualTo(1);
        assertThat(meterRegistry().counter("shopfi.billing.renewal.blocked", "purpose", "UPGRADE").count()).isGreaterThanOrEqualTo(1.0);
        // BILL-10 AC1: raised by the renewal job (live processing), not by a reconciliation run: runId null, valid per the schema
        JsonNode page = body(asAdmin(get("/api/v1/platform/billing/reconciliation/findings?type=STATUS_MISMATCH"), null));
        JsonNode finding = null;
        for (JsonNode f : page.at("/data/items")) {
            if (f.get("reference").asText().equals(rn(0, 9).replace("-rn-", "-up-"))) {
                finding = f;
            }
        }
        assertThat(finding).as(page.toString()).isNotNull();
        assertThat(finding.has("runId")).isTrue();
        assertThat(finding.get("runId").isNull()).as("raised by the renewal job, not by a reconciliation run").isTrue();
        assertThat(new com.example.perfume_budget.contract.BillingDocExamples().validate("ReconciliationFindingPageEnvelope", page))
                .as(page.toString()).isEmpty();
    }

    // ------------------------------------------------------------------------------------------------ the first failure

    @Test
    void firstFailure_startsGrace_storesTheScheduleSnapshot_queuesTheDunningMail_andFillsTheSummary() throws Exception {
        failFirstRenewal();
        assertThat(paymentStatus(rn(1, 1))).isEqualTo("FAILED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("payment_status")).isEqualTo("RETRYING");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        assertThat(Duration.between(now, f()).abs()).as("the failure instant").isLessThan(Duration.ofSeconds(5));
        assertThat(ts("grace_ends_at")).isEqualTo(day(7).toString());
        assertThat(subscriptionField("retry_schedule")).isEqualTo(String.join(",", day(1).toString(),
                day(3).toString(), day(5).toString()));
        assertThat(ts("next_billing_at")).isEqualTo(day(1).toString());
        assertThat(ts("period_end")).as("the period being billed is untouched until paid").isEqualTo(end.toString());
        assertThat(outbox("PAYMENT_FAILED")).isEqualTo(1);
        String vars = string("SELECT payload::text FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'PAYMENT_FAILED'", tenantId);
        assertThat(vars).contains(day(1).toString()).contains(day(7).toString()).contains("/admin/settings/billing");
        assertThat(vars).doesNotContain("AUTH_").doesNotContain("authorization");
        JsonNode s = summary();
        assertThat(s.at("/grace/nextRetryAt").asText()).isEqualTo(day(1).toString());
        assertThat(s.at("/grace/retriesRemaining").asInt()).isEqualTo(3);
        assertThat(s.at("/grace/startedAt").asText()).isEqualTo(f().toString());
        assertThat(s.at("/nextBilling/reason").asText()).isEqualTo("RETRY");
        assertThat(s.at("/nextBilling/at").asText()).isEqualTo(day(1).toString());
        assertThat(s.at("/nextBilling/amountPesewas").asLong()).isEqualTo(39900);
        assertThat(s.at("/banners/0/kind").asText()).isEqualTo("PAYMENT_FAILED_GRACE");
        assertThat(s.at("/banners/0/params/nextRetryAt").asText()).isEqualTo(day(1).toString());
        assertThat(s.at("/actions/canRetryPayment").asBoolean()).isTrue();
        assertThat(readOnlyFlag()).as("full access during the grace").isFalse();
        assertThat(couponWrite()).as("no 402 in grace").isNotEqualTo(402);
    }

    @Test
    void firstFailure_aLaterSettingsEdit_changesOnlyFutureFailures_theStoredScheduleAndGraceEndStay() throws Exception {
        failFirstRenewal();
        String schedule = subscriptionField("retry_schedule");
        String graceEnd = ts("grace_ends_at");
        graceSettings(2, java.util.List.of(1));
        assertThat(subscriptionField("retry_schedule")).isEqualTo(schedule);
        fake.script(rnPrefix(), FakeOutcome.DECLINED, FakeOutcome.DECLINED);
        runAt(day(1));
        runAt(day(3));
        assertThat(paymentStatus(rn(1, 2))).isEqualTo("FAILED");
        assertThat(paymentStatus(rn(1, 3))).as("the stored schedule still has day 3: " + subscriptionField("retry_schedule") + " next=" + ts("next_billing_at")
                + " " + subscriptionField("payment_status") + "/" + subscriptionField("access_state") + " ends=" + ts("grace_ends_at")).isEqualTo("FAILED");
        assertThat(ts("grace_ends_at")).isEqualTo(graceEnd);
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
    }

    @Test
    void firstFailure_withNoGraceConfigured_isReadOnlyAtOnce_andNoRetryIsScheduled() throws Exception {
        graceSettings(0, java.util.List.of());
        failFirstRenewal();
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(subscriptionField("payment_status")).isEqualTo("FAILED");
        assertThat(subscriptionField("retry_schedule")).isNull();
        assertThat(subscriptionField("grace_ends_at")).as("no grace end").isNull();
        assertThat(outbox("ACCESS_RESTRICTED")).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------------ the whole timeline

    @Test
    void timeline_day0Fails_retriesOnDays1_3_5Fail_graceEndRestricts_day6PaymentRestores_notLater() throws Exception {
        fake.script(rnPrefix(), FakeOutcome.DECLINED, FakeOutcome.DECLINED, FakeOutcome.DECLINED, FakeOutcome.DECLINED);
        runAt(now); // day 0
        assertThat(subscriptionField("payment_status")).isEqualTo("RETRYING");
        runAt(f().plus(Duration.ofHours(23))); // nothing due yet
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isEqualTo(1);

        runAt(day(1)); // day 1
        assertThat(paymentStatus(rn(1, 2))).isEqualTo("FAILED");
        assertThat(string("SELECT purpose FROM master.billing_payments WHERE reference = ?", rn(1, 2))).isEqualTo("RETRY");
        assertThat(pts("period_start", rn(1, 2))).as("a retry reuses the failed charge's period").isEqualTo(end.toString());
        assertThat(pts("period_end", rn(1, 2))).isEqualTo("2027-04-15T09:00:00Z");
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", rn(1, 2))).as("the failed charge's amount").isEqualTo(39900);
        assertThat(fake.requests("POST", "/transaction/charge_authorization").get(1).amount()).isEqualTo(39900);
        assertThat(subscriptionField("payment_status")).isEqualTo("RETRYING");
        assertThat(ts("next_billing_at")).isEqualTo(day(3).toString());
        assertThat(outbox("RETRY_SCHEDULED")).isEqualTo(1);
        JsonNode s = summary();
        assertThat(s.at("/grace/retriesRemaining").asInt()).isEqualTo(2);
        assertThat(s.at("/grace/nextRetryAt").asText()).isEqualTo(day(3).toString());

        runAt(day(3)); // day 3
        assertThat(paymentStatus(rn(1, 3))).isEqualTo("FAILED");
        runAt(day(5)); // day 5: the last attempt
        assertThat(paymentStatus(rn(1, 4))).isEqualTo("FAILED");
        assertThat(subscriptionField("payment_status")).as("retries used up").isEqualTo("FAILED");
        assertThat(subscriptionField("access_state")).as("still full access until the grace ends").isEqualTo("GRACE");
        s = summary();
        assertThat(s.at("/grace/nextRetryAt").isNull()).isTrue();
        assertThat(s.at("/grace/retriesRemaining").asInt()).isZero();
        assertThat(s.get("nextBilling").isNull()).isTrue();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'RETRY'", tenantId)).isEqualTo(3);

        runAt(day(6)); // day 6: nothing more is attempted
        assertThat(chargeCalls()).isEqualTo(4);
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        assertThat(couponWrite()).isNotEqualTo(402);

        runAt(day(7)); // grace end
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("payment_status")).isEqualTo("FAILED");
        assertThat(outbox("ACCESS_RESTRICTED")).isEqualTo(1);
        // the VERY NEXT request of the tenant is read-only (cache evicted at once): gated write 402, read and storefront-side reads fine
        assertThat(couponWrite()).isEqualTo(402);
        assertThat(readOnlyFlag()).isTrue();
        assertThat(summary().at("/banners/0/kind").asText()).isEqualTo("ACCESS_RESTRICTED");

        // the member pays with the card on file (the fake now succeeds): access returns in the same transaction
        MockHttpServletResponse r = adminPost("/retry-payment", null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        assertThat(paymentStatus(rn(1, 5))).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("grace_started_at")).isNull();
        assertThat(subscriptionField("retry_schedule")).isNull();
        assertThat(ts("period_start")).as("the unpaid period is the one that is paid (O28)").isEqualTo(end.toString());
        assertThat(ts("period_end")).isEqualTo("2027-04-15T09:00:00Z");
        assertThat(outbox("ACCESS_RESTORED")).isEqualTo(1);
        assertThat(readOnlyFlag()).isFalse();
        assertThat(couponWrite()).isNotEqualTo(402);
    }

    @Test
    void timeline_aRetrySucceedsOnDay3_accessIsFullAgain_noFurtherAttempt_noRestoredMailForGraceNeverRestricted() throws Exception {
        fake.script(rnPrefix(), FakeOutcome.DECLINED, FakeOutcome.DECLINED, FakeOutcome.SUCCESS);
        runAt(now);
        runAt(day(1));
        runAt(day(3));
        assertThat(paymentStatus(rn(1, 3))).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(ts("period_end")).isEqualTo("2027-04-15T09:00:00Z");
        runAt(day(5));
        runAt(day(8));
        assertThat(chargeCalls()).as("settled: no further attempt, no grace expiry").isEqualTo(3);
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(string("SELECT status FROM master.billing_payments WHERE reference = ?", rn(1, 3))).isEqualTo("SUCCESS");
    }

    @Test
    void timeline_aRetryIsNeverMadeTwice_twoRoundsAtTheSameInstant_oneAttempt() throws Exception {
        failFirstRenewal();
        fake.script(rnPrefix(), FakeOutcome.DECLINED);
        runAt(day(1));
        runAt(day(1));
        runAt(day(1).plusSeconds(5));
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'RETRY'", tenantId)).isEqualTo(1);
        assertThat(fake.chargesCreated(rn(1, 2))).isEqualTo(1);
    }

    @Test
    void timeline_aRetryTimeout_staysPendingResolvedByVerify_noSecondAttemptWhileItIsUnresolved() throws Exception {
        failFirstRenewal();
        fake.script(rnPrefix(), FakeOutcome.DELAYED); // pending at Paystack for a while
        fake.delayedSeconds(3600);
        runAt(day(1));
        assertThat(paymentStatus(rn(1, 2))).isEqualTo("PENDING");
        assertThat(subscriptionField("payment_status")).isEqualTo("PENDING");
        runAt(day(1).plusSeconds(30));
        runAt(day(3));
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'RETRY'", tenantId))
                .as("never an attempt while one is unresolved").isEqualTo(1);
        assertThat(fake.chargesCreated(rn(1, 2))).isEqualTo(1);
    }

    @Test
    void timeline_graceEndsWhileAnAttemptIsStillInFlight_itIsResolvedFirst_thenTheAccessIsRestricted() throws Exception {
        failFirstRenewal();
        fake.script(rnPrefix(), FakeOutcome.DELAYED);
        fake.delayedSeconds(10 * 86400);
        runAt(day(1));
        assertThat(paymentStatus(rn(1, 2))).isEqualTo("PENDING");
        runAt(day(7));
        assertThat(subscriptionField("access_state")).as("an unresolved attempt may still be paid: not restricted yet").isEqualTo("GRACE");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE tenant_id = ? AND finding_key = 'grace-expiry-deferred'", tenantId)).isEqualTo(1);
        runAt(day(7).plus(Duration.ofHours(23)));
        assertThat(subscriptionField("access_state")).as("still inside the 24 h cap").isEqualTo("GRACE");
        // QA-M1: a known-but-pending charge that never completes must not keep write access for ever
        runAt(day(8).plusSeconds(1));
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(subscriptionField("payment_status")).as("E7 sets FAILED; the attempt row itself stays in flight").isEqualTo("FAILED");
        assertThat(paymentStatus(rn(1, 2))).isEqualTo("PENDING");
        assertThat(outbox("ACCESS_RESTRICTED")).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE tenant_id = ? AND finding_key = 'grace-expiry-forced'", tenantId)).isEqualTo(1);
        assertThat(couponWrite()).isEqualTo(402);
        runAt(day(30));
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        // the attempt completes later: a verified success restores access (E8)
        fake.seedTransaction(rn(1, 2), 39900, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 8301, rn(1, 2), 39900, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    @Test
    void aLateDeclineOfAPaymentThatIsNoLongerTheInFlightOne_leavesAnActiveCurrentSubscriptionUnchanged() throws Exception {
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(5)));
        String ref = "sub-t-" + tenantId + "-rn-5-1";
        long id = insertPayment(ref, "RENEWAL", 39900, "PENDING", 1, "2027-01-15T09:00:00Z", "2027-02-15T09:00:00Z");
        fake.seedTransaction(ref, 39900, ownerEmail(), "failed");
        assertThat(signedHook(chargeBody("charge.failed", 8302, ref, 39900, "failed")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(string("SELECT status FROM master.billing_payments WHERE id = ?", id)).isEqualTo("FAILED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("grace_started_at")).isNull();
        assertThat(outbox("PAYMENT_FAILED")).isZero();
    }

    @Test
    void anInFlightRenewalOfAnOlderPeriod_blocksTheNextRenewal_withTheFinding() throws Exception {
        insertPayment(rn(1, 1), "RENEWAL", 39900, "PENDING", 1, "2027-01-15T09:00:00Z", "2027-02-15T09:00:00Z");
        runAt(now);
        assertThat(chargeCalls()).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND reference <> ?", tenantId, rn(1, 1))).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE tenant_id = ? AND finding_key = 'in-flight-blocks-renewal'", tenantId)).isEqualTo(1);
    }

    @Test
    void graceExpiry_ofACancelledSubscription_endsItInsteadOfRestrictingIt() throws Exception {
        failFirstRenewal();
        MockHttpServletResponse c = adminPost("/cancel", "{}");
        assertThat(c.getStatus()).as(c.getContentAsString()).isEqualTo(200);
        assertThat(body(c).at("/data/cancelEffectiveAt").asText()).as("the grace end (O25)").isEqualTo(day(7).toString());
        fake.script(rnPrefix(), FakeOutcome.DECLINED, FakeOutcome.DECLINED, FakeOutcome.DECLINED);
        runAt(day(7));
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(subscriptionField("cancel_at_period_end")).isEqualTo("false");
        assertThat(outbox("SUBSCRIPTION_ENDED")).isEqualTo(1);
        assertThat(subscriptionField("retry_schedule")).isNull();
    }

    @Test
    void reactivateDuringGrace_clearsTheFlag_butDoesNotSkipPayment() throws Exception {
        failFirstRenewal();
        assertThat(adminPost("/cancel", "{}").getStatus()).isEqualTo(200);
        assertThat(adminPost("/reactivate", null).getStatus()).isEqualTo(200);
        assertThat(subscriptionField("cancel_at_period_end")).isEqualTo("false");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        runAt(day(1));
        assertThat(paymentStatus(rn(1, 2))).isEqualTo("SUCCESS");
    }

    @Test
    void aLateChargeSuccessWebhookAfterTheGraceExpired_restoresAccess() throws Exception {
        fake.script(rnPrefix(), FakeOutcome.DECLINED, FakeOutcome.DECLINED, FakeOutcome.DECLINED, FakeOutcome.DECLINED);
        runAt(now);
        for (int d : new int[]{1, 3, 5, 7}) {
            runAt(day(d));
        }
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        // Paystack had actually taken the day-5 attempt after all: the verified success settles through the normal path
        fake.seedTransaction(rn(1, 4), 39900, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 8123, rn(1, 4), 39900, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(paymentStatus(rn(1, 4))).isEqualTo("SUCCESS");
        assertThat(couponWrite()).isNotEqualTo(402);
    }

    @Test
    void aPaymentForAnOldSupersededPeriod_isRecordedAndFlagged_itNeverExtendsAccess() throws Exception {
        failFirstRenewal(); // billing the period that ended Mar 15
        long id = insertPayment("sub-t-" + tenantId + "-rn-9-1", "RENEWAL", 39900, "PENDING", 1, "2027-01-15T09:00:00Z", "2027-02-15T09:00:00Z");
        fake.seedTransaction("sub-t-" + tenantId + "-rn-9-1", 39900, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 8124, "sub-t-" + tenantId + "-rn-9-1", 39900, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(string("SELECT status FROM master.billing_payments WHERE id = ?", id)).isEqualTo("SUCCESS");
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE id = ?", id)).isEqualTo("PERIOD_MISMATCH");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(ts("period_end")).isEqualTo(end.toString());
    }

    // ------------------------------------------------------------------------------------------------ never retry a flagged first charge (Q-L6)

    @Test
    void aFlaggedMismatchedFirstCharge_isNeverRetriedSentOrVerifiedAgain_thenTheGraceRunsOut() throws Exception {
        putTrialing(GROWTH, 14900, 0);
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz, next_billing_at = ?::timestamptz WHERE tenant_id = ?", now.minusSeconds(60).toString(),
                now.minusSeconds(60).toString(), tenantId);
        storeCard(tenantId, FakeCard.WRONG_AMOUNT);
        runAt(now);
        String tc = "sub-t-" + tenantId + "-tc-0-1";
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE reference = ?", tc)).isEqualTo("AMOUNT_MISMATCH");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("retry_schedule")).as("no retry is ever scheduled for a flagged charge").isNull();
        int charges = chargeCalls();
        int verifies = verifyCalls();
        for (int d : new int[]{1, 3, 5}) {
            runAt(day(d));
        }
        reconcileNow();
        assertThat(chargeCalls()).as("not re-sent").isEqualTo(charges);
        assertThat(verifyCalls()).as("not re-verified by the round or the reconciliation").isEqualTo(verifies);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isEqualTo(1);
        // the member cannot retry it either; the card update does not start an attempt on it
        MockHttpServletResponse r = adminPost("/retry-payment", null);
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(chargeCalls()).isEqualTo(charges);
        runAt(day(7));
        assertThat(subscriptionField("access_state")).as("graceEnds=" + ts("grace_ends_at") + " started=" + ts("grace_started_at") + " state=" + subscriptionField("lifecycle_status")
                + "/" + subscriptionField("payment_status")).isEqualTo("READ_ONLY");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE tenant_id = ? AND finding_key = 'verify-mismatch'", tenantId)).isEqualTo(1);
    }

    @Test
    void aFlaggedChargeThatIsNotInFlight_isNeverRetried_byTheMemberEither() throws Exception {
        failFirstRenewal();
        exec("UPDATE master.billing_payments SET flagged = TRUE, flag_reason = 'AMOUNT_MISMATCH' WHERE reference = ?", rn(1, 1));
        int charges = chargeCalls();
        MockHttpServletResponse r = adminPost("/retry-payment", null);
        assertThat(r.getStatus()).isEqualTo(409);
        billingClock.moveTo(day(1));
        round.runOnce(day(1));
        assertThat(chargeCalls()).as("neither the member nor the scheduled retry sends anything for a flagged period").isEqualTo(charges);
    }

    @org.springframework.beans.factory.annotation.Autowired com.example.perfume_budget.platform.billing.job.RenewalService renewals;
    @org.springframework.beans.factory.annotation.Autowired com.example.perfume_budget.platform.billing.job.ChargeRunner runner;
    @org.springframework.beans.factory.annotation.Autowired com.example.perfume_budget.platform.billing.settings.BillingSettingsService settingsService;

    @Test
    void theJobsThemselvesRefuseWhatIsNotDueYet_independentlyOfTheDueQuery() throws Exception {
        failFirstRenewal();
        int charges = chargeCalls();
        // called directly, bypassing the due queries: a retry before its stored instant and a grace expiry before the grace end do nothing
        assertThat(renewals.retry(tenantId, f().plus(Duration.ofHours(23)), settingsService.current())).isEqualTo(com.example.perfume_budget.platform.billing.job.RenewalService.Result.SKIPPED);
        assertThat(renewals.expireGrace(tenantId, day(7).minusSeconds(1), settingsService.current())).isEqualTo(com.example.perfume_budget.platform.billing.job.RenewalService.Result.SKIPPED);
        assertThat(chargeCalls()).isEqualTo(charges);
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void theChargeRunner_neverSendsOrVerifiesAFlaggedPayment() throws Exception {
        long id = insertPayment(rn(1, 1), "RENEWAL", 39900, "PENDING", 1, end.toString(), "2027-04-15T09:00:00Z");
        exec("UPDATE master.billing_payments SET flagged = TRUE, flag_reason = 'AMOUNT_MISMATCH' WHERE id = ?", id);
        com.example.perfume_budget.platform.billing.ledger.Payment p = paymentRepoForRunner.findById(id).orElseThrow();
        assertThat(runner.run(p, false)).isEqualTo(com.example.perfume_budget.platform.billing.job.ChargeRunner.Outcome.HELD);
        assertThat(runner.run(p, true)).isEqualTo(com.example.perfume_budget.platform.billing.job.ChargeRunner.Outcome.HELD);
        assertThat(chargeCalls()).isZero();
        assertThat(verifyCalls()).isZero();
    }

    @org.springframework.beans.factory.annotation.Autowired com.example.perfume_budget.platform.billing.ledger.BillingPaymentRepository paymentRepoForRunner;

    @org.springframework.beans.factory.annotation.Autowired com.example.perfume_budget.platform.billing.recon.ReconciliationService recon;
    @org.springframework.beans.factory.annotation.Autowired io.micrometer.core.instrument.MeterRegistry meters;

    io.micrometer.core.instrument.MeterRegistry meterRegistry() {
        return meters;
    }

    void reconcileNow() {
        recon.execute(recon.start(com.example.perfume_budget.platform.billing.BillingEnvironment.TEST, false, "MANUAL"));
    }
}
