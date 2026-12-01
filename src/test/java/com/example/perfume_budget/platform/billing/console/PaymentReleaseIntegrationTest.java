package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * BILL-06 AC (BILL-02 Q-L6, BILL-04 L4 / L5; billing.md 8.4, 11.10, 21 item 44): the audited console RELEASE of a payment held in flight.
 * A flagged mismatched first charge is never retried, re-sent or re-verified by anyone (the member, the admin's retry, the round, the
 * reconciliation) until the platform releases it; a release makes no provider call, resolves the findings, is audited with the real
 * SUPER_ADMIN and idempotent, and then the member can pay; a charge kept pending for 24 hours is releasable too.
 */
class PaymentReleaseIntegrationTest extends AbstractConsoleIntegrationTest {

    @Autowired MeterRegistry meters;
    String tc;
    long paymentId;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billrel");
    }

    /** The first charge after the trial is verified with a WRONG amount: flagged, PENDING for ever, the subscription in grace. */
    void flaggedFirstCharge() {
        putTrialing(GROWTH, 14900, 0);
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz, next_billing_at = ?::timestamptz WHERE tenant_id = ?", now.minusSeconds(60).toString(),
                now.minusSeconds(60).toString(), tenantId);
        exec("UPDATE master.tenants SET trial_ends_at = ?::timestamptz WHERE id = ?", now.minusSeconds(60).toString(), tenantId);
        storeCard(tenantId, FakeCard.WRONG_AMOUNT);
        billingClock.moveTo(now);
        round.runOnce(now);
        tc = "sub-t-" + tenantId + "-tc-0-1";
        paymentId = scalar("SELECT id FROM master.billing_payments WHERE reference = ?", tc);
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE reference = ?", tc)).isEqualTo("AMOUNT_MISMATCH");
        assertThat(paymentStatus(tc)).isEqualTo("PENDING");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
    }

    int calls() {
        return fake.requests().size();
    }

    MockHttpServletResponse release(long id, String reason, String key) throws Exception {
        return cPost("/payments/" + id + "/release", "{\"reason\":\"" + reason + "\"}", key);
    }

    @Test
    void aFlaggedFirstCharge_blocksEveryoneWith409PaymentUnderReview_untilTheConsoleReleasesIt() throws Exception {
        flaggedFirstCharge();
        int before = calls();
        // the member: 409 PAYMENT_PENDING with the reason, never an attempt
        MockHttpServletResponse member = adminPost("/retry-payment", null);
        assertThat(member.getStatus()).isEqualTo(409);
        assertThat(body(member).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(body(member).at("/data/reason").asText()).isEqualTo("PAYMENT_UNDER_REVIEW");
        assertThat(body(member).at("/data/paymentId").asLong()).isEqualTo(paymentId);
        conforms("PaymentPendingEnvelope", member);
        // the console's own retry too
        MockHttpServletResponse admin = cPost("/subscriptions/" + slug + "/actions", actionJson("RETRY_PAYMENT_NOW", null), idem());
        assertThat(admin.getStatus()).isEqualTo(409);
        assertThat(body(admin).at("/data/reason").asText()).isEqualTo("PAYMENT_UNDER_REVIEW");
        // the round and the reconciliation, days later
        for (int d : new int[]{1, 3, 5}) {
            Instant at = now.plus(Duration.ofDays(d));
            billingClock.moveTo(at);
            round.runOnce(at);
        }
        assertThat(calls()).as("not re-sent, not re-verified by anything").isEqualTo(before);
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isEqualTo(1);
        // the console offers the release
        billingClock.moveTo(now);
        assertThat(allowed()).contains("RELEASE_PAYMENT");
    }

    @Test
    void aFlaggedPayment_tellsTheMemberOnce_inAppAndByMail_noReasonNoProviderData_andAReplayOrALateWebhookSendsNothingMore() throws Exception {
        flaggedFirstCharge();
        String key = "payment-under-review:" + paymentId;
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND dedupe_key = ?", tenantId, key)).isEqualTo(1);
        String payload = string("SELECT payload::text FROM master.billing_outbox WHERE dedupe_key = ?", key);
        assertThat(payload).contains("\"underReview\": \"true\"").contains("\"amount\"").contains("shopName");
        assertThat(payload).doesNotContain("AMOUNT_MISMATCH").doesNotContain("mismatch").doesNotContain("AUTH_").doesNotContain("reference").doesNotContain(tc);
        // the in-app banner
        JsonNode banners = summary().get("banners");
        boolean found = false;
        for (JsonNode b : banners) {
            if (b.get("kind").asText().equals("PAYMENT_UNDER_REVIEW")) {
                found = true;
                assertThat(b.get("severity").asText()).isEqualTo("INFO");
                assertThat(b.get("dismissible").asBoolean()).isFalse();
            }
        }
        assertThat(found).as("banner " + banners).isTrue();
        // rounds, a reconciliation and a late webhook for the same reference: still ONE mail
        for (int d : new int[]{1, 2}) {
            Instant at = now.plus(Duration.ofDays(d));
            billingClock.moveTo(at);
            round.runOnce(at);
        }
        fake.seedTransaction(tc, 14900, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 55, tc, 14900, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE dedupe_key LIKE 'payment-under-review:%' AND tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(act("RESTRICT", null).getStatus()).isIn(200, 409);
    }

    @Test
    void theRelease_failsThePayment_makesNoProviderCall_resolvesTheFindings_isAudited_andThenTheMemberCanPay() throws Exception {
        flaggedFirstCharge();
        int before = calls();
        long finding = scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE reference = ? AND status = 'OPEN'", tc);
        assertThat(finding).isGreaterThanOrEqualTo(1);
        String key = idem();
        String path = "/payments/" + paymentId + "/release";
        // validation and lookups first
        assertThat(cPost(path, "{\"reason\":\"ok\"}", key).getStatus()).isEqualTo(400);
        assertThat(cPost(path, "{\"reason\":\"Checked at Paystack\",\"force\":true}", key).getStatus()).isEqualTo(400);
        assertThat(cPost(path, "{\"reason\":\"Checked at Paystack\"}", null).getStatus()).isEqualTo(400);
        assertThat(release(987654321L, "Checked at Paystack", idem()).getStatus()).isEqualTo(404);
        assertThat(paymentStatus(tc)).as("nothing happened yet").isEqualTo("PENDING");
        MockHttpServletResponse r = release(paymentId, "Checked at Paystack: wrong amount, customer to retry", key);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("AdminPaymentEnvelope", r);
        JsonNode d = body(r).get("data");
        assertThat(d.get("status").asText()).isEqualTo("FAILED");
        assertThat(d.get("failureCode").asText()).isEqualTo("VERIFICATION_MISMATCH");
        assertThat(d.get("flagged").asBoolean()).as("the flag stays for ever").isTrue();
        assertThat(calls()).as("a release makes no Paystack call").isEqualTo(before);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE reference = ? AND status = 'OPEN'", tc)).isZero();
        assertThat(string("SELECT resolution FROM master.billing_reconciliation_findings WHERE reference = ? LIMIT 1", tc)).isEqualTo("Checked at Paystack: wrong amount, customer to retry");
        assertThat(lastAudit("PAYMENT_RELEASED").get("actor_email")).isEqualTo(adminEmail());
        assertThat(lastAudit("PAYMENT_RELEASED").get("reason")).isEqualTo("Checked at Paystack: wrong amount, customer to retry");
        assertThat(lastAudit("PAYMENT_RELEASED").get("reference")).isEqualTo(tc);
        assertThat(String.valueOf(lastAudit("PAYMENT_RELEASED").get("before"))).contains("PENDING");
        assertThat(String.valueOf(lastAudit("PAYMENT_RELEASED").get("after"))).contains("FAILED");
        assertThat(subscriptionField("retry_schedule")).as("a flagged charge schedules no automatic retry").isNull();
        assertThat(allowed()).doesNotContain("RELEASE_PAYMENT");
        // a replay of the same key is the stored answer, one audit row
        assertThat(release(paymentId, "Checked at Paystack: wrong amount, customer to retry", key).getContentAsString()).isEqualTo(r.getContentAsString());
        assertThat(audit("PAYMENT_RELEASED")).isEqualTo(1);
        // releasing it again is not possible
        MockHttpServletResponse again = release(paymentId, "Checked at Paystack: wrong amount, customer to retry", idem());
        assertThat(again.getStatus()).isEqualTo(409);
        assertThat(body(again).at("/data/code").asText()).isEqualTo("PAYMENT_NOT_RELEASABLE");
        assertThat(body(again).at("/data/reason").asText()).isEqualTo("NOT_IN_FLIGHT");
        conforms("PaymentNotReleasableEnvelope", again);
        // the member can pay now: ONE new attempt, the next attempt number of the first period (rn-0-2), with a good card
        storeCard(tenantId, FakeCard.SUCCESS);
        memberThrottle.reset();
        MockHttpServletResponse retry = adminPost("/retry-payment", null);
        assertThat(retry.getStatus()).as(retry.getContentAsString()).isEqualTo(202);
        assertThat(paymentStatus("sub-t-" + tenantId + "-rn-0-2")).isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    @Test
    void aReleasedFlaggedPayment_neverMovesBackToInFlight_andAnUnreleasedSuccessStillBlocks() throws Exception {
        flaggedFirstCharge();
        assertThat(release(paymentId, "Checked at Paystack: nothing was taken", idem()).getStatus()).isEqualTo(200);
        assertThat(paymentStatus(tc)).isEqualTo("FAILED");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec("UPDATE master.billing_payments SET status = 'PENDING' WHERE id = ?", paymentId))
                .hasMessageContaining("forward");
        // a flagged payment that SUCCEEDED (money taken for the period) still blocks a retry of that period
        exec("UPDATE master.billing_payments SET status = 'SUCCESS', paid_at = ?::timestamptz, verified_at = ?::timestamptz WHERE id = ?", now.toString(), now.toString(), paymentId);
        storeCard(tenantId, FakeCard.SUCCESS);
        memberThrottle.reset();
        MockHttpServletResponse retry = adminPost("/retry-payment", null);
        assertThat(retry.getStatus()).isEqualTo(409);
        assertThat(body(retry).at("/data/reason").asText()).isEqualTo("PAYMENT_UNDER_REVIEW");
    }

    @Test
    void anUnflaggedPendingCharge_isReleasableOnlyAfter24Hours_thenFailsAndTheMemberCanPay() throws Exception {
        putActive(GROWTH, "MONTHLY", 39900, Instant.parse("2027-02-15T09:00:00Z"));
        putSubscription("PAST_DUE", "FAILED", "READ_ONLY", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET plan_id = ?, environment = 'TEST', period_start = '2027-02-15T09:00:00Z', period_end = '2027-03-15T09:00:00Z', "
                + "anchor_at = '2027-02-15T09:00:00Z', grace_ends_at = ?::timestamptz, grace_started_at = ?::timestamptz, past_due_reason = 'CHARGE_FAILED' WHERE tenant_id = ?",
                GROWTH, now.minus(Duration.ofDays(2)).toString(), now.minus(Duration.ofDays(9)).toString(), tenantId);
        long id = insertPayment("sub-t-" + tenantId + "-rn-1-2", "RETRY", 39900, "PENDING", 2, "2027-03-15T09:00:00Z", "2027-04-15T09:00:00Z");
        exec("UPDATE master.billing_payments SET created_at = ?::timestamptz WHERE id = ?", now.minus(Duration.ofHours(23)).toString(), id);
        assertThat(allowed()).doesNotContain("RELEASE_PAYMENT");
        MockHttpServletResponse early = release(id, "Pending at Paystack for a day", idem());
        assertThat(early.getStatus()).isEqualTo(409);
        assertThat(body(early).at("/data/reason").asText()).isEqualTo("TOO_RECENT");
        assertThat(paymentStatus("sub-t-" + tenantId + "-rn-1-2")).isEqualTo("PENDING");
        exec("UPDATE master.billing_payments SET created_at = ?::timestamptz WHERE id = ?", now.minus(Duration.ofHours(24)).toString(), id);
        assertThat(allowed()).contains("RELEASE_PAYMENT");
        int before = calls();
        MockHttpServletResponse r = release(id, "Pending at Paystack for a day", idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/status").asText()).isEqualTo("FAILED");
        assertThat(body(r).at("/data/failureCode").asText()).isEqualTo("UNKNOWN");
        assertThat(body(r).at("/data/flagged").asBoolean()).isFalse();
        assertThat(calls()).isEqualTo(before);
        assertThat(subscriptionField("lifecycle_status")).as("the failure policy continues").isEqualTo("PAST_DUE");
        memberThrottle.reset();
        MockHttpServletResponse retry = adminPost("/retry-payment", null);
        assertThat(retry.getStatus()).as(retry.getContentAsString()).isEqualTo(202);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    /**
     * BILL-07c AC7 (FE-04 Q2): the subscription detail names the payment the console may release ({@code releasablePaymentId}), by the same
     * rule as {@code RELEASE_PAYMENT} (the in-flight payment, INITIATED or PENDING, never a card hold; flagged, or 24 hours old); null otherwise.
     */
    @Test
    void theDetailNamesTheReleasablePayment_exactlyWhenReleasePaymentIsAllowed() throws Exception {
        assertThat(detail().get("releasablePaymentId").isNull()).as("nothing in flight").isTrue();
        // the flagged first charge: releasable at once
        flaggedFirstCharge();
        JsonNode d = detail();
        assertThat(d.get("allowedActions").toString()).contains("RELEASE_PAYMENT");
        assertThat(d.get("releasablePaymentId").asLong()).isEqualTo(paymentId);
        assertThat(release(paymentId, "Checked at Paystack: wrong amount", idem()).getStatus()).isEqualTo(200);
        assertThat(detail().get("releasablePaymentId").isNull()).as("released: no longer in flight").isTrue();
        // a card verification hold in flight for days is never releasable (and never the in-flight payment)
        exec("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, attempt_no, "
                + "customer_email, created_at) VALUES (?,?,?, 'TEST', ?, 'CARD_VERIFY', 100, 'PENDING', 1, ?, ?::timestamptz)", tenantId, slug, ownerEmail(),
                "sub-card-t-" + "c".repeat(24), ownerEmail(), now.minus(Duration.ofDays(3)).toString());
        assertThat(detail().get("releasablePaymentId").isNull()).as("a card hold").isTrue();
        // an unflagged charge (INITIATED here) becomes releasable after 24 hours only
        long id = insertPayment("sub-t-" + tenantId + "-rn-0-3", "RETRY", 14900, "INITIATED", 3);
        exec("UPDATE master.billing_payments SET created_at = ?::timestamptz WHERE id = ?", now.minus(Duration.ofHours(23)).toString(), id);
        assertThat(detail().get("releasablePaymentId").isNull()).as("23 hours old, unflagged").isTrue();
        assertThat(allowed()).doesNotContain("RELEASE_PAYMENT");
        exec("UPDATE master.billing_payments SET created_at = ?::timestamptz WHERE id = ?", now.minus(Duration.ofHours(24)).toString(), id);
        assertThat(detail().get("releasablePaymentId").asLong()).isEqualTo(id);
        assertThat(allowed()).contains("RELEASE_PAYMENT");
    }

    @Test
    void notReleasable_aSettledPayment_aCardHold_anUnknownId() throws Exception {
        long ok = successPayment("sub-t-" + tenantId + "-rn-1-1", 39900, now.minus(Duration.ofDays(1)));
        MockHttpServletResponse settled = release(ok, "Not in flight at all", idem());
        assertThat(settled.getStatus()).isEqualTo(409);
        assertThat(body(settled).at("/data/reason").asText()).isEqualTo("NOT_IN_FLIGHT");
        long hold = scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, attempt_no, "
                + "customer_email, created_at) VALUES (?,?,?, 'TEST', ?, 'CARD_VERIFY', 100, 'PENDING', 1, ?, ?::timestamptz) RETURNING id", tenantId, slug, ownerEmail(),
                "sub-card-t-" + "b".repeat(24), ownerEmail(), now.minus(Duration.ofDays(3)).toString());
        MockHttpServletResponse h = release(hold, "A verification hold", idem());
        assertThat(h.getStatus()).isEqualTo(409);
        assertThat(body(h).at("/data/reason").asText()).isEqualTo("CARD_VERIFY");
        assertThat(paymentStatus("sub-card-t-" + "b".repeat(24))).isEqualTo("PENDING");
        assertThat(audit("PAYMENT_RELEASED")).isZero();
    }

    @Test
    void theForcedGraceExpiry_raisesTheFindingAndTheMetricThatTheAlertWatches_andTheConsoleReleasesThePendingCharge() throws Exception {
        putActive(GROWTH, "MONTHLY", 39900, Instant.parse("2027-02-15T09:00:00Z"));
        String rn = "sub-t-" + tenantId + "-rn";
        fake.script(rn, com.example.perfume_budget.platform.billing.fake.FakeOutcome.DECLINED);
        billingClock.moveTo(now);
        round.runOnce(now);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        Instant failed = Instant.parse(string("SELECT to_char(grace_started_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId));
        fake.script(rn, com.example.perfume_budget.platform.billing.fake.FakeOutcome.DELAYED);
        fake.delayedSeconds(10 * 86400);
        double before = meters.counter("shopfi.billing.grace.expiry-forced").count();
        Instant d1 = failed.plus(Duration.ofDays(1));
        billingClock.moveTo(d1);
        round.runOnce(d1);
        String attempt = rn + "-1-2";
        assertThat(paymentStatus(attempt)).isEqualTo("PENDING");
        Instant forced = failed.plus(Duration.ofDays(8)).plusSeconds(1);
        for (Instant at : new Instant[]{failed.plus(Duration.ofDays(7)), forced}) {
            billingClock.moveTo(at);
            round.runOnce(at);
        }
        assertThat(subscriptionField("access_state")).as("restricted although a charge is still pending").isEqualTo("READ_ONLY");
        assertThat(meters.counter("shopfi.billing.grace.expiry-forced").count()).isGreaterThan(before);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE tenant_id = ? AND finding_key = 'grace-expiry-forced'", tenantId)).isEqualTo(1);
        // the console frees the slot of the charge that never completes
        assertThat(allowed()).contains("RELEASE_PAYMENT");
        long id = scalar("SELECT id FROM master.billing_payments WHERE reference = ?", attempt);
        MockHttpServletResponse r = release(id, "Pending at Paystack for a week, never completed", idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(paymentStatus(attempt)).isEqualTo("FAILED");
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings WHERE tenant_id = ? AND finding_key = 'grace-expiry-forced' AND status = 'OPEN'", tenantId)).isZero();
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        fake.delayedSeconds(0);
        memberThrottle.reset();
        MockHttpServletResponse retry = adminPost("/retry-payment", null);
        assertThat(retry.getStatus()).as(retry.getContentAsString()).isEqualTo(202);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    /**
     * BILL-06b L4 (kills Z14): a FLAGGED retry released while retries are still left schedules NO automatic retry: the payment state is FAILED (not
     * RETRYING), no RETRY_SCHEDULED notice, and the rounds of the following days charge nothing (only the member or the console may pay again).
     */
    @Test
    void releasingAFlaggedRetry_withRetriesLeft_schedulesNoAutomaticRetry_andTheRoundsChargeNothing() throws Exception {
        putActive(GROWTH, "MONTHLY", 39900, Instant.parse("2027-02-15T09:00:00Z"));
        String rn = "sub-t-" + tenantId + "-rn";
        fake.script(rn, com.example.perfume_budget.platform.billing.fake.FakeOutcome.DECLINED);
        billingClock.moveTo(now);
        round.runOnce(now);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("retry_schedule")).as("retries are scheduled after the declined renewal").isNotNull();
        Instant failed = Instant.parse(string("SELECT to_char(grace_started_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId));
        // the first retry is charged, but verify reports another amount: flagged, held in flight
        fake.script(rn, com.example.perfume_budget.platform.billing.fake.FakeOutcome.WRONG_AMOUNT);
        Instant d1 = failed.plus(Duration.ofDays(1));
        billingClock.moveTo(d1);
        round.runOnce(d1);
        String attempt = rn + "-1-2";
        assertThat(paymentStatus(attempt)).isEqualTo("PENDING");
        assertThat(string("SELECT flag_reason FROM master.billing_payments WHERE reference = ?", attempt)).isEqualTo("AMOUNT_MISMATCH");
        long id = scalar("SELECT id FROM master.billing_payments WHERE reference = ?", attempt);
        MockHttpServletResponse r = release(id, "Checked at Paystack: wrong amount on the retry", idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/status").asText()).isEqualTo("FAILED");
        assertThat(subscriptionField("payment_status")).as("no automatic retry after a released flagged charge: FAILED, not RETRYING").isEqualTo("FAILED");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND dedupe_key = ?", tenantId, "retry-scheduled:" + id))
                .as("no RETRY_SCHEDULED notice").isZero();
        int charges = fake.totalChargesCreated();
        for (int d : new int[]{2, 3, 5, 6}) {
            Instant at = failed.plus(Duration.ofDays(d));
            billingClock.moveTo(at);
            round.runOnce(at);
        }
        assertThat(fake.totalChargesCreated()).as("the rounds never charge again by themselves").isEqualTo(charges);
    }

    @Test
    void theHarnessPostBuilderIsAvailable() {
        assertThat(post("/x")).isNotNull();
    }
}
