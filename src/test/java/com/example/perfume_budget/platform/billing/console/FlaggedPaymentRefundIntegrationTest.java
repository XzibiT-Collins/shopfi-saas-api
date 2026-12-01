package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-06b AC1 (PR #84 review L1, owner decision 2026-12-01): the console refunds a FLAGGED payment once a FRESH Paystack verify shows a GHS
 * success of its reference: SUPER_ADMIN, Idempotency-Key, audited with the verification (amount, currency, customer), within
 * {@code refundMaxDays}, capped by the VERIFIED remote amount minus what was refunded or is pending. Before and after a release, and after
 * a second charge for the same period (which stays refundable too). Nothing refunds automatically, nothing changes the payment or the state.
 */
class FlaggedPaymentRefundIntegrationTest extends AbstractConsoleIntegrationTest {

    String tc;
    long paymentId;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billfrf");
    }

    /** The first charge after the trial: charged 14900 at Paystack, verify reports 14901 (the fake's WRONG_AMOUNT): flagged, PENDING. */
    void flaggedFirstCharge(FakeCard card) {
        putTrialing(GROWTH, 14900, 0);
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz, next_billing_at = ?::timestamptz WHERE tenant_id = ?", now.minusSeconds(60).toString(),
                now.minusSeconds(60).toString(), tenantId);
        exec("UPDATE master.tenants SET trial_ends_at = ?::timestamptz WHERE id = ?", now.minusSeconds(60).toString(), tenantId);
        storeCard(tenantId, card);
        billingClock.moveTo(now);
        round.runOnce(now);
        tc = "sub-t-" + tenantId + "-tc-0-1";
        paymentId = scalar("SELECT id FROM master.billing_payments WHERE reference = ?", tc);
        assertThat(string("SELECT flagged::text FROM master.billing_payments WHERE id = ?", paymentId)).isEqualTo("true");
        assertThat(paymentStatus(tc)).isEqualTo("PENDING");
    }

    MockHttpServletResponse refund(long id, long amount, String key) throws Exception {
        return cPost("/payments/" + id + "/refund", "{\"amountPesewas\":" + amount + ",\"reason\":\"Mismatched charge refunded after Paystack check\"}", key);
    }

    int verifies() {
        return fake.requests("GET", "/transaction/verify/").size();
    }

    int refundCalls() {
        return fake.requests("POST", "/refund").size();
    }

    @Test
    void aFlaggedChargeThatMovedMoney_isRefundableBeforeAndAfterTheRelease_andAfterASecondChargeForThePeriod() throws Exception {
        flaggedFirstCharge(FakeCard.WRONG_AMOUNT);
        fake.refundsAre("processed");
        int version = subVersion();
        // the cap is the VERIFIED remote amount (14901), never the local amount
        int v0 = verifies();
        MockHttpServletResponse over = refund(paymentId, 14902, idem());
        assertThat(over.getStatus()).as(over.getContentAsString()).isEqualTo(409);
        assertThat(body(over).at("/data/code").asText()).isEqualTo("REFUND_EXCEEDS_REMAINING");
        assertThat(body(over).at("/data/remainingPesewas").asLong()).isEqualTo(14901);
        assertThat(verifies()).as("a fresh verify for the request").isEqualTo(v0 + 1);
        assertThat(refundCalls()).isZero();
        // before the release: a partial refund completes, the payment keeps its status and flag, no state moves
        MockHttpServletResponse first = refund(paymentId, 5000, idem());
        assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(200);
        conforms("RefundResultEnvelope", first);
        JsonNode d = body(first).get("data");
        assertThat(d.at("/refund/status").asText()).isEqualTo("COMPLETED");
        assertThat(d.at("/refund/creditNoteId").isNull()).isFalse();
        assertThat(d.at("/payment/status").asText()).isEqualTo("PENDING");
        assertThat(d.at("/payment/flagged").asBoolean()).isTrue();
        assertThat(d.at("/payment/refundedPesewas").asLong()).isEqualTo(5000);
        assertThat(paymentStatus(tc)).isEqualTo("PENDING");
        assertThat(subVersion()).as("a refund changes no state").isEqualTo(version);
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_adjustments WHERE payment_id = ? AND type = 'REFUND'", paymentId)).isEqualTo(-5000);
        assertThat(fake.requests("POST", "/refund").get(0).toString()).contains("amount=5000");
        // the audit records the verification
        var req = lastAudit("REFUND_REQUESTED");
        assertThat(req.get("actor_email")).isEqualTo(adminEmail());
        assertThat(String.valueOf(req.get("after"))).contains("\"verifiedAtPaystack\"").contains("\"amountPesewas\": 14901").contains("\"currency\": \"GHS\"")
                .contains("\"customerMatches\": true").contains("\"localAmountPesewas\": 14900").contains("\"paymentStatus\": \"PENDING\"").contains("\"verifiedAt\"");
        // the release, then the member pays the period a second time
        MockHttpServletResponse rel = cPost("/payments/" + paymentId + "/release", "{\"reason\":\"Checked at Paystack: wrong amount\"}", idem());
        assertThat(rel.getStatus()).as(rel.getContentAsString()).isEqualTo(200);
        storeCard(tenantId, FakeCard.SUCCESS);
        memberThrottle.reset();
        assertThat(adminPost("/retry-payment", null).getStatus()).isEqualTo(202);
        String second = "sub-t-" + tenantId + "-rn-0-2";
        assertThat(paymentStatus(second)).isEqualTo("SUCCESS");
        // the first charge stays refundable after the release and the second charge, up to the verified amount
        MockHttpServletResponse rest = refund(paymentId, 9900, idem());
        assertThat(rest.getStatus()).as(rest.getContentAsString()).isEqualTo(200);
        assertThat(body(rest).at("/data/refund/status").asText()).isEqualTo("COMPLETED");
        assertThat(body(rest).at("/data/payment/status").asText()).isEqualTo("FAILED");
        MockHttpServletResponse more = refund(paymentId, 2, idem());
        assertThat(body(more).at("/data/code").asText()).isEqualTo("REFUND_EXCEEDS_REMAINING");
        assertThat(body(more).at("/data/remainingPesewas").asLong()).isEqualTo(1);
        // and the second charge is refundable as any successful payment (its paid_at comes from the fake's wall clock, so the billing
        // clock is moved next to it for the window; the flagged refunds above use the billing clock's created_at)
        long secondId = scalar("SELECT id FROM master.billing_payments WHERE reference = ?", second);
        billingClock.moveTo(java.time.Instant.now().plus(Duration.ofDays(1)));
        MockHttpServletResponse secondRefund = refund(secondId, 100, idem());
        assertThat(secondRefund.getStatus()).as(secondRefund.getContentAsString()).isEqualTo(200);
        // nothing refunded by itself: exactly the three refunds asked for
        assertThat(refundCalls()).isEqualTo(3);
        assertThat(audit("REFUND_COMPLETED")).isEqualTo(3);
    }

    /**
     * BILL-07c AC6 (PO decision 2026-12-01, FE-04 Q1): the refund of a flagged payment never moves the subscription (11.6.1), so
     * {@code cancelSubscription: true} is refused as body validation: 400 on that field, before any verify, any row, any audit, any state
     * change, and before the Idempotency-Key is taken (the same key then works for the valid request). Before and after the release.
     */
    @Test
    void aFlaggedRefundWithCancelSubscription_is400OnTheField_beforeAnyVerify_writesNothing_andLeavesTheKeyFree() throws Exception {
        flaggedFirstCharge(FakeCard.WRONG_AMOUNT);
        fake.refundsAre("processed");
        int version = subVersion();
        String cancelAtEnd = string("SELECT cancel_at_period_end::text FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        int v0 = verifies();
        String key = idem();
        String cancel = "{\"amountPesewas\":100,\"reason\":\"Mismatched charge refunded after Paystack check\",\"cancelSubscription\":true}";
        MockHttpServletResponse r = cPost("/payments/" + paymentId + "/refund", cancel, key);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(400);
        conforms("ValidationErrorEnvelope", r);
        assertThat(body(r).at("/data/cancelSubscription").asText()).contains("flagged");
        assertThat(verifies()).as("no verify: refused before any provider call").isEqualTo(v0);
        assertThat(refundCalls()).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds WHERE payment_id = ?", paymentId)).isZero();
        assertThat(audit("REFUND_REQUESTED")).isZero();
        assertThat(audit("CANCELLATION_REQUESTED")).isZero();
        assertThat(subVersion()).as("the subscription does not move").isEqualTo(version);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'CANCELLATION_SCHEDULED'", tenantId)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_idempotency_keys WHERE idem_key = ?", key)).as("the key was never taken").isZero();
        // the same key, now without the cancellation: a fresh request (never IDEMPOTENCY_KEY_REUSED), the refund completes, nothing moves
        MockHttpServletResponse ok = cPost("/payments/" + paymentId + "/refund",
                "{\"amountPesewas\":100,\"reason\":\"Mismatched charge refunded after Paystack check\",\"cancelSubscription\":false}", key);
        assertThat(ok.getStatus()).as(ok.getContentAsString()).isEqualTo(200);
        assertThat(body(ok).at("/data/refund/status").asText()).isEqualTo("COMPLETED");
        assertThat(body(ok).at("/data/refund/cancelledSubscription").asBoolean()).isFalse();
        assertThat(subVersion()).isEqualTo(version);
        assertThat(string("SELECT cancel_at_period_end::text FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).isEqualTo(cancelAtEnd);
        // released (FAILED, still flagged): still refused, still nothing sent
        MockHttpServletResponse rel = cPost("/payments/" + paymentId + "/release", "{\"reason\":\"Checked at Paystack: wrong amount\"}", idem());
        assertThat(rel.getStatus()).as(rel.getContentAsString()).isEqualTo(200);
        int v1 = verifies();
        MockHttpServletResponse after = cPost("/payments/" + paymentId + "/refund", cancel, idem());
        assertThat(after.getStatus()).as(after.getContentAsString()).isEqualTo(400);
        assertThat(body(after).at("/data/cancelSubscription").isTextual()).isTrue();
        assertThat(verifies()).isEqualTo(v1);
        assertThat(refundCalls()).as("only the valid refund was sent").isEqualTo(1);
        assertThat(audit("CANCELLATION_REQUESTED")).isZero();
        // an UNFLAGGED failed payment is not a flagged refund: its answer stays the 409 of 7.10, whatever cancelSubscription says
        long failed = insertPayment("sub-t-" + tenantId + "-rn-7-1", "RENEWAL", 39900, "FAILED", 1);
        MockHttpServletResponse plain = cPost("/payments/" + failed + "/refund", cancel, idem());
        assertThat(plain.getStatus()).as(plain.getContentAsString()).isEqualTo(409);
        assertThat(body(plain).at("/data/reason").asText()).isEqualTo("PAYMENT_NOT_SUCCESSFUL");
    }

    @Test
    void aFlaggedPayment_thatPaystackDoesNotShowAsAGhsSuccess_isRefused_writesNothing_andSendsNoRefund() throws Exception {
        flaggedFirstCharge(FakeCard.WRONG_CURRENCY);
        int v0 = verifies();
        MockHttpServletResponse r = refund(paymentId, 100, idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("REFUND_NOT_ALLOWED");
        assertThat(body(r).at("/data/reason").asText()).isEqualTo("PAYMENT_NOT_SUCCESSFUL");
        conforms("RefundNotAllowedEnvelope", r);
        assertThat(verifies()).isEqualTo(v0 + 1);
        assertThat(refundCalls()).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds WHERE payment_id = ?", paymentId)).isZero();
        assertThat(audit("REFUND_REQUESTED")).isZero();
    }

    /** BILL-06b M1 (kills Q1, Q2, Q3): only a verified {@code success} of the SAME reference with an amount above 0 opens the refund. */
    @Test
    void aVerifyThatIsNotASuccessOfThisReferenceWithAnAmount_isRefused_writesNothing_andSendsNoRefund() throws Exception {
        flaggedFirstCharge(FakeCard.WRONG_AMOUNT);
        fake.refundsAre("processed"); // the fake WOULD refund the transaction: only our gate stops it
        String[][] reports = {{"abandoned", null, null}, {"reversed", null, null}, {"pending", null, null}, {"failed", null, null},
                {"success", tc + "-other", null}, {"success", null, "0"}};
        for (String[] rep : reports) {
            fake.verifyReports(tc, rep[0], rep[1], rep[2] == null ? null : Long.parseLong(rep[2]));
            int v0 = verifies();
            MockHttpServletResponse r = refund(paymentId, 100, idem());
            String what = String.join("/", java.util.Arrays.stream(rep).map(String::valueOf).toList());
            assertThat(r.getStatus()).as(what + " " + r.getContentAsString()).isEqualTo(409);
            assertThat(body(r).at("/data/code").asText()).as(what).isEqualTo("REFUND_NOT_ALLOWED");
            assertThat(body(r).at("/data/reason").asText()).as(what).isEqualTo("PAYMENT_NOT_SUCCESSFUL");
            assertThat(verifies()).as(what + ": verified afresh").isEqualTo(v0 + 1);
        }
        assertThat(refundCalls()).as("no POST /refund for any of them").isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds WHERE payment_id = ?", paymentId)).isZero();
        assertThat(audit("REFUND_REQUESTED")).isZero();
    }

    /** BILL-06b M1 (kills Q8): Paystack took LESS than we expected: the cap is what Paystack took, never the local amount. */
    @Test
    void aRemoteAmountBelowTheLocalAmount_capsTheRefundAtTheRemoteAmount() throws Exception {
        flaggedFirstCharge(FakeCard.WRONG_AMOUNT);
        fake.refundsAre("processed");
        fake.verifyReports(tc, "success", null, 10000L); // local 14900
        MockHttpServletResponse over = refund(paymentId, 10001, idem());
        assertThat(over.getStatus()).as(over.getContentAsString()).isEqualTo(409);
        assertThat(body(over).at("/data/code").asText()).isEqualTo("REFUND_EXCEEDS_REMAINING");
        assertThat(body(over).at("/data/remainingPesewas").asLong()).isEqualTo(10000);
        assertThat(refundCalls()).isZero();
        MockHttpServletResponse all = refund(paymentId, 10000, idem());
        assertThat(all.getStatus()).as(all.getContentAsString()).isEqualTo(200);
        assertThat(String.valueOf(lastAudit("REFUND_REQUESTED").get("after"))).contains("\"amountPesewas\": 10000").contains("\"localAmountPesewas\": 14900");
        MockHttpServletResponse more = refund(paymentId, 1, idem());
        assertThat(body(more).at("/data/code").asText()).as(more.getContentAsString()).isEqualTo("REFUND_NOT_ALLOWED");
        assertThat(body(more).at("/data/reason").asText()).as("nothing left of what Paystack took").isEqualTo("NOTHING_REFUNDABLE");
        assertThat(refundCalls()).isEqualTo(1);
    }

    @Test
    void anOutageDuringTheVerify_is503_writesNothing_freesTheKey_andAnUnflaggedFailedPaymentIsNeverVerified() throws Exception {
        flaggedFirstCharge(FakeCard.WRONG_AMOUNT);
        fake.refundsAre("processed");
        String key = idem();
        fake.outage(503, "down");
        MockHttpServletResponse down = refund(paymentId, 100, key);
        fake.outage(0);
        assertThat(down.getStatus()).as(down.getContentAsString()).isEqualTo(503);
        assertThat(body(down).at("/data/code").asText()).isEqualTo("PROVIDER_UNAVAILABLE");
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds WHERE payment_id = ?", paymentId)).isZero();
        MockHttpServletResponse again = refund(paymentId, 100, key);
        assertThat(again.getStatus()).as("the same key works once Paystack answers " + again.getContentAsString()).isEqualTo(200);
        // an unflagged FAILED payment: refused without any provider call
        long failed = insertPayment("sub-t-" + tenantId + "-rn-7-1", "RENEWAL", 39900, "FAILED", 1);
        int v0 = verifies();
        MockHttpServletResponse plain = refund(failed, 100, idem());
        assertThat(body(plain).at("/data/reason").asText()).isEqualTo("PAYMENT_NOT_SUCCESSFUL");
        assertThat(verifies()).isEqualTo(v0);
    }

    @Test
    void outsideTheWindow_orInAnotherEnvironment_aFlaggedPaymentIsRefusedBeforeAnyVerify() throws Exception {
        flaggedFirstCharge(FakeCard.WRONG_AMOUNT);
        int v0 = verifies();
        billingClock.moveTo(now.plus(Duration.ofDays(90)).plusSeconds(60));
        MockHttpServletResponse late = refund(paymentId, 100, idem());
        assertThat(late.getStatus()).as(late.getContentAsString()).isEqualTo(409);
        assertThat(body(late).at("/data/reason").asText()).isEqualTo("WINDOW_EXPIRED");
        billingClock.moveTo(now);
        long liveId = scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, attempt_no, "
                + "customer_email, period_start, period_end, flagged, flag_reason, created_at) VALUES (?,?,?, 'LIVE', ?, 'RENEWAL', 39900, 'FAILED', 1, ?, ?::timestamptz, "
                + "?::timestamptz, TRUE, 'AMOUNT_MISMATCH', ?::timestamptz) RETURNING id", tenantId, slug, ownerEmail(), "sub-l-" + tenantId + "-rn-9-1", ownerEmail(),
                now.minus(Duration.ofDays(31)).toString(), now.minus(Duration.ofDays(1)).toString(), now.minus(Duration.ofDays(1)).toString());
        MockHttpServletResponse live = refund(liveId, 100, idem());
        assertThat(body(live).at("/data/reason").asText()).as(live.getContentAsString()).isEqualTo("WRONG_ENVIRONMENT");
        assertThat(verifies()).as("no verify for a refusal that needs no provider data").isEqualTo(v0);
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds WHERE payment_id IN (?, ?)", paymentId, liveId)).isZero();
    }
}
