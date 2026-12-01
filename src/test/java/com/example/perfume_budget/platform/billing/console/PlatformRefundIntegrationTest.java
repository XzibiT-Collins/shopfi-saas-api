package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.documents.DocumentIssuer;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-06 AC4, AC8 (billing.md 6.7, 7.10, 11.6, 21 items 31, 32): platform-initiated refunds through the existing ledger and
 * {@code RefundApplyService}: full, partial and repeated up to the bound, every refusal coded and writing nothing, the second
 * confirmation, the explicit amount and the deterministic key sent to Paystack, pending refunds finished by the webhook, failures that
 * free the amount, the double click, the concurrency bound, the credit note, the audit and the isolation of TEST from LIVE.
 */
class PlatformRefundIntegrationTest extends AbstractConsoleIntegrationTest {

    @Autowired DocumentIssuer issuer;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billrf");
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
    }

    String ref(int n) {
        return "sub-t-" + tenantId + "-rn-" + n + "-1";
    }

    /** A SUCCESS payment with its invoice, receipt and the transaction at the fake (so Paystack can refund it). */
    long refundable(int n, long amount, Instant paidAt) {
        long id = successPayment(ref(n), amount, paidAt);
        new TransactionTemplate(cardTxm).executeWithoutResult(s -> issuer.issueForPayment(id));
        fake.seedTransaction(ref(n), amount, ownerEmail(), "success");
        return id;
    }

    String refundJson(long amount, String extra) {
        return "{\"amountPesewas\":" + amount + ",\"reason\":\"Customer overcharged during onboarding\"" + (extra == null ? "" : extra) + "}";
    }

    MockHttpServletResponse refund(long paymentId, long amount) throws Exception {
        return cPost("/payments/" + paymentId + "/refund", refundJson(amount, null), idem());
    }

    long refundRows(long paymentId, String status) {
        return scalar("SELECT count(*) FROM master.billing_refunds WHERE payment_id = ?" + (status == null ? "" : " AND status = '" + status + "'"), paymentId);
    }

    long held(long paymentId) {
        return scalar("SELECT coalesce(sum(amount_pesewas), 0) FROM master.billing_refunds WHERE payment_id = ? AND status IN ('COMPLETED','PENDING')", paymentId);
    }

    int refundCalls() {
        return fake.requests("POST", "/refund").size();
    }

    // ------------------------------------------------------------------------------------------------------------ completed

    @Test
    void aPartialRefund_completes_writesTheAdjustmentAndTheCreditNote_changesNoState_andSendsAnExplicitBoundedAmount() throws Exception {
        fake.refundsAre("processed");
        long p = refundable(1, 39900, now.minus(Duration.ofDays(5)));
        int version = subVersion();
        MockHttpServletResponse r = refund(p, 10000);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("RefundResultEnvelope", r);
        JsonNode d = body(r).get("data");
        assertThat(d.at("/refund/status").asText()).isEqualTo("COMPLETED");
        assertThat(d.at("/refund/amountPesewas").asLong()).isEqualTo(10000);
        assertThat(d.at("/refund/requestedBy").asText()).isEqualTo(adminEmail());
        assertThat(d.at("/refund/reason").asText()).isEqualTo("Customer overcharged during onboarding");
        assertThat(d.at("/refund/cancelledSubscription").asBoolean()).isFalse();
        assertThat(d.at("/refund/adjustmentId").isNull()).isFalse();
        assertThat(d.at("/refund/creditNoteId").isNull()).isFalse();
        assertThat(d.at("/payment/refundedPesewas").asLong()).isEqualTo(10000);
        assertThat(d.at("/payment/pendingRefundPesewas").asLong()).isZero();
        assertThat(d.at("/payment/refundableRemainingPesewas").asLong()).isEqualTo(29900);
        assertThat(d.at("/payment/status").asText()).as("the original payment is never edited").isEqualTo("SUCCESS");
        // the ledger
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_adjustments WHERE payment_id = ? AND type = 'REFUND'", p)).isEqualTo(-10000);
        assertThat(string("SELECT actor_email FROM master.billing_adjustments WHERE payment_id = ?", p)).isEqualTo(adminEmail());
        assertThat(string("SELECT reason FROM master.billing_adjustments WHERE payment_id = ?", p)).isEqualTo("Customer overcharged during onboarding");
        assertThat(scalar("SELECT count(*) FROM master.billing_documents WHERE tenant_id = ? AND type = 'CREDIT_NOTE'", tenantId)).isEqualTo(1);
        assertThat(scalar("SELECT total_pesewas FROM master.billing_documents WHERE tenant_id = ? AND type = 'CREDIT_NOTE'", tenantId)).as("a credit note is negative").isEqualTo(-10000);
        // the provider call: explicit amount, our deterministic key as the merchant note
        var calls = fake.requests("POST", "/refund");
        assertThat(calls).hasSize(1);
        long refundId = d.at("/refund/id").asLong();
        assertThat(string("SELECT refund_key FROM master.billing_refunds WHERE id = ?", refundId)).isEqualTo("sub-rf-t-" + refundId);
        assertThat(calls.get(0).toString()).contains("amount=10000");
        // no state change, no access change
        assertThat(subVersion()).isEqualTo(version);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(readOnlyFlag()).isFalse();
        // audited with the real admin, in the ledger's terms
        assertThat(audit("REFUND_REQUESTED")).isEqualTo(1);
        assertThat(audit("REFUND_COMPLETED")).isEqualTo(1);
        assertThat(lastAudit("REFUND_REQUESTED").get("actor_email")).isEqualTo(adminEmail());
        assertThat(lastAudit("REFUND_REQUESTED").get("reason")).isEqualTo("Customer overcharged during onboarding");
        assertThat(lastAudit("REFUND_REQUESTED").get("reference")).isEqualTo(ref(1));
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = 'REFUND_ISSUED'", tenantId)).isEqualTo(1);
        String json = r.getContentAsString();
        assertThat(json).doesNotContain("AUTH_").doesNotContain("authorization").doesNotContain("sk_test");
    }

    @Test
    void repeatedAndPartialRefunds_addUpToTheBound_theCreditNotesAddUpToTheInvoice_andNothingMoreIsRefundable() throws Exception {
        fake.refundsAre("processed");
        long p = refundable(1, 39900, now.minus(Duration.ofDays(5)));
        long invoiceTotal = scalar("SELECT total_pesewas FROM master.billing_documents WHERE payment_id = ? AND type = 'INVOICE'", p);
        assertThat(refund(p, 10000).getStatus()).isEqualTo(200);
        assertThat(refund(p, 15000).getStatus()).isEqualTo(200);
        MockHttpServletResponse over = refund(p, 14901);
        assertThat(over.getStatus()).isEqualTo(409);
        assertThat(body(over).at("/data/code").asText()).isEqualTo("REFUND_EXCEEDS_REMAINING");
        assertThat(body(over).at("/data/remainingPesewas").asLong()).isEqualTo(14900);
        conforms("RefundExceedsEnvelope", over);
        MockHttpServletResponse exact = refund(p, 14900);
        assertThat(exact.getStatus()).as("exactly the remaining is allowed").isEqualTo(200);
        assertThat(body(exact).at("/data/payment/refundableRemainingPesewas").asLong()).isZero();
        MockHttpServletResponse none = refund(p, 1);
        assertThat(none.getStatus()).isEqualTo(409);
        assertThat(body(none).at("/data/code").asText()).isEqualTo("REFUND_NOT_ALLOWED");
        assertThat(body(none).at("/data/reason").asText()).isEqualTo("NOTHING_REFUNDABLE");
        assertThat(held(p)).isEqualTo(39900);
        assertThat(scalar("SELECT -sum(amount_pesewas) FROM master.billing_adjustments WHERE payment_id = ? AND type = 'REFUND'", p)).isEqualTo(39900);
        assertThat(-scalar("SELECT sum(total_pesewas) FROM master.billing_documents WHERE tenant_id = ? AND type = 'CREDIT_NOTE'", tenantId))
                .as("the credit notes add up exactly to the invoice").isEqualTo(invoiceTotal);
        assertThat(refundCalls()).as("the refused ones never reached Paystack").isEqualTo(3);
    }

    // ------------------------------------------------------------------------------------------------------------ pending / failed

    @Test
    void aPendingRefund_is202_countsAgainstTheRemaining_andTheWebhookCompletesIt() throws Exception {
        long p = refundable(1, 39900, now.minus(Duration.ofDays(5)));
        MockHttpServletResponse r = refund(p, 5000);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(202);
        conforms("RefundResultEnvelope", r);
        assertThat(body(r).at("/data/refund/status").asText()).isEqualTo("PENDING");
        assertThat(body(r).at("/data/refund/adjustmentId").isNull()).isTrue();
        assertThat(body(r).at("/data/payment/pendingRefundPesewas").asLong()).isEqualTo(5000);
        assertThat(body(r).at("/data/payment/refundableRemainingPesewas").asLong()).isEqualTo(34900);
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments WHERE payment_id = ?", p)).as("the adjustment is written only when Paystack confirms").isZero();
        MockHttpServletResponse over = refund(p, 34901);
        assertThat(body(over).at("/data/code").asText()).isEqualTo("REFUND_EXCEEDS_REMAINING");
        assertThat(body(over).at("/data/remainingPesewas").asLong()).isEqualTo(34900);
        // Paystack finishes it: the refund.processed webhook (fetched and matched on our key)
        long refundId = body(r).at("/data/refund/id").asLong();
        long at = fake.lastRefundId();
        fake.setRefundStatus(at, "processed");
        String hook = "{\"event\":\"refund.processed\",\"data\":{\"id\":" + at + ",\"status\":\"processed\",\"transaction_reference\":\"" + ref(1)
                + "\",\"refund_reference\":\"" + at + "\",\"amount\":5000,\"currency\":\"GHS\"}}";
        assertThat(signedHook(hook).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(string("SELECT status FROM master.billing_refunds WHERE id = ?", refundId)).isEqualTo("COMPLETED");
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments WHERE payment_id = ? AND amount_pesewas = -5000", p)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_documents WHERE tenant_id = ? AND type = 'CREDIT_NOTE'", tenantId)).isEqualTo(1);
        assertThat(string("SELECT actor_email FROM master.billing_adjustments WHERE payment_id = ?", p)).as("the admin who asked, also when the webhook completes it").isEqualTo(adminEmail());
    }

    @Test
    void aRefundPaystackFails_orRefuses_freesTheAmount_andAnUnknownOutcomeStaysPendingAndIsNeverSentAgain() throws Exception {
        // a transaction Paystack does not know as successful: a 4xx refusal, no refund exists
        long p = successPayment(ref(1), 39900, now.minus(Duration.ofDays(5)));
        new TransactionTemplate(cardTxm).executeWithoutResult(s -> issuer.issueForPayment(p));
        MockHttpServletResponse refused = refund(p, 5000);
        assertThat(refused.getStatus()).as(refused.getContentAsString()).isEqualTo(200);
        assertThat(body(refused).at("/data/refund/status").asText()).isEqualTo("FAILED");
        assertThat(body(refused).at("/data/payment/refundableRemainingPesewas").asLong()).as("the amount is free again").isEqualTo(39900);
        assertThat(audit("REFUND_FAILED")).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_adjustments WHERE payment_id = ?", p)).isZero();
        // Paystack reports the refund failed
        fake.seedTransaction(ref(1), 39900, ownerEmail(), "success");
        fake.refundsAre("failed");
        MockHttpServletResponse failed = refund(p, 5000);
        assertThat(body(failed).at("/data/refund/status").asText()).isEqualTo("FAILED");
        assertThat(body(failed).at("/data/payment/refundableRemainingPesewas").asLong()).isEqualTo(39900);
        // an unknown outcome (timeout): PENDING, counted against the remaining, and a replay of the same key does NOT send it again
        fake.refundsAre("pending");
        fake.outage(503, "down"); // a 5xx: the request may or may not have been processed (the Ok-pending answer of the fake is NOT this path)
        String key = idem();
        String json = refundJson(7000, null);
        int before = refundCalls();
        MockHttpServletResponse unknown = cPost("/payments/" + p + "/refund", json, key);
        assertThat(unknown.getStatus()).as(unknown.getContentAsString()).isEqualTo(202);
        assertThat(body(unknown).at("/data/refund/status").asText()).isEqualTo("PENDING");
        assertThat(body(unknown).at("/data/payment/pendingRefundPesewas").asLong()).isEqualTo(7000);
        fake.outage(0);
        assertThat(refundRows(p, "PENDING")).as("an unknown outcome keeps its row PENDING").isEqualTo(1);
        assertThat(held(p)).as("and its amount stays held").isEqualTo(7000);
        assertThat(audit("REFUND_FAILED")).as("no failure was recorded for an unknown outcome").isEqualTo(2);
        MockHttpServletResponse over = refund(p, 39900 - 6999);
        assertThat(body(over).at("/data/code").asText()).as("the held amount still counts").isEqualTo("REFUND_EXCEEDS_REMAINING");
        MockHttpServletResponse replay = cPost("/payments/" + p + "/refund", json, key);
        assertThat(replay.getContentAsString()).isEqualTo(unknown.getContentAsString());
        assertThat(refundCalls()).as("one send, never a second one").isEqualTo(before + 1);
    }

    @Test
    void keysPaystackRejects_failTheRequest_409BillingNotConfigured_nothingStaysPending() throws Exception {
        long p = refundable(1, 39900, now.minus(Duration.ofDays(5)));
        fake.outage(403, "Invalid key");
        MockHttpServletResponse r = refund(p, 5000);
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("BILLING_NOT_CONFIGURED");
        fake.outage(0);
        assertThat(refundRows(p, "PENDING")).isZero();
        assertThat(refundRows(p, "FAILED")).isEqualTo(1);
        assertThat(held(p)).isZero();
    }

    // ------------------------------------------------------------------------------------------------------------ refusals

    @Test
    void everyRefusalIsCoded_andWritesNothing_andNeverReachesPaystack() throws Exception {
        long ok = refundable(1, 39900, now.minus(Duration.ofDays(5)));
        long failed = insertPayment(ref(2), "RENEWAL", 39900, "FAILED", 1);
        long hold = scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, attempt_no, "
                + "customer_email, paid_at) VALUES (?,?,?, 'TEST', ?, 'CARD_VERIFY', 100, 'SUCCESS', 1, ?, now()) RETURNING id", tenantId, slug, ownerEmail(),
                "sub-card-t-" + "a".repeat(24), ownerEmail());
        long old = refundable(3, 39900, now.minus(Duration.ofDays(91)));
        long edge = refundable(4, 39900, now.minus(Duration.ofDays(90)).plusSeconds(60));
        long live = scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, attempt_no, "
                + "customer_email, period_start, period_end, paid_at) VALUES (?,?,?, 'LIVE', ?, 'RENEWAL', 39900, 'SUCCESS', 1, ?, ?::timestamptz, ?::timestamptz, ?::timestamptz) RETURNING id",
                tenantId, slug, ownerEmail(), "sub-l-" + tenantId + "-rn-9-1", ownerEmail(), now.minus(Duration.ofDays(31)).toString(), now.minus(Duration.ofDays(1)).toString(), now.minus(Duration.ofDays(1)).toString());
        int calls = refundCalls();
        Object[][] cases = {{failed, "PAYMENT_NOT_SUCCESSFUL"}, {hold, "CARD_VERIFY"}, {old, "WINDOW_EXPIRED"}, {live, "WRONG_ENVIRONMENT"}};
        for (Object[] c : cases) {
            MockHttpServletResponse r = refund((long) c[0], 100);
            assertThat(r.getStatus()).as(c[1] + " " + r.getContentAsString()).isEqualTo(409);
            assertThat(body(r).at("/data/code").asText()).isEqualTo("REFUND_NOT_ALLOWED");
            assertThat(body(r).at("/data/reason").asText()).isEqualTo(c[1]);
            conforms("RefundNotAllowedEnvelope", r);
            assertThat(refundRows((long) c[0], null)).isZero();
        }
        assertThat(refundCalls()).isEqualTo(calls);
        fake.refundsAre("processed");
        assertThat(refund(edge, 100).getStatus()).as("inside the window by a minute").isEqualTo(200);
        assertThat(refund(ok, 100).getStatus()).isEqualTo(200);
        assertThat(refund(987654321L, 100).getStatus()).as("an unknown payment").isEqualTo(404);
        assertThat(body(refund(987654321L, 100)).toString()).isEqualTo(body(cGet("/subscriptions/no-such-shop")).toString().replace("Tenant not found", "Billing record not found"));
    }

    @Test
    void validationAndTheSecondConfirmation_beforeAnyLookup() throws Exception {
        long p = refundable(1, 399000, now.minus(Duration.ofDays(5)));
        String path = "/payments/" + p + "/refund";
        assertThat(cPost(path, refundJson(100, null), null).getStatus()).as("no key").isEqualTo(400);
        assertThat(cPost(path, refundJson(100, null), "bad key").getStatus()).isEqualTo(400);
        for (String bad : new String[]{"{}", "[]", refundJson(0, null), refundJson(-5, null), "{\"amountPesewas\":1.5,\"reason\":\"Customer overcharged\"}",
                "{\"amountPesewas\":\"100\",\"reason\":\"Customer overcharged\"}", "{\"amountPesewas\":100,\"reason\":\"no\"}", "{\"amountPesewas\":100}",
                refundJson(100, ",\"cancelSubscription\":\"yes\""), refundJson(100, ",\"extra\":1"), refundJson(100, ",\"confirmAmountPesewas\":0")}) {
            throttle.reset();
            assertThat(cPost(path, bad, idem()).getStatus()).as(bad).isEqualTo(400);
        }
        throttle.reset();
        assertThat(cPost("/payments/987654321/refund", "{}", idem()).getStatus()).as("400 comes before 404").isEqualTo(400);
        // above the threshold (default GHS 1,000 = 100000 pesewas) the amount must be typed again
        MockHttpServletResponse missing = cPost(path, refundJson(150000, null), idem());
        assertThat(missing.getStatus()).isEqualTo(400);
        assertThat(body(missing).at("/data/confirmAmountPesewas").asText()).isEqualTo("must repeat the amount for refunds above the confirmation threshold");
        assertThat(cPost(path, refundJson(150000, ",\"confirmAmountPesewas\":149999"), idem()).getStatus()).isEqualTo(400);
        // BILL-06b L5 (kills Z9): one pesewa above the threshold already needs the amount typed again
        MockHttpServletResponse plusOne = cPost(path, refundJson(100001, null), idem());
        assertThat(plusOne.getStatus()).as("threshold + 1 " + plusOne.getContentAsString()).isEqualTo(400);
        assertThat(body(plusOne).at("/data/confirmAmountPesewas").asText()).isEqualTo("must repeat the amount for refunds above the confirmation threshold");
        assertThat(refundRows(p, null)).isZero();
        fake.refundsAre("processed");
        assertThat(cPost(path, refundJson(150000, ",\"confirmAmountPesewas\":150000"), idem()).getStatus()).isEqualTo(200);
        assertThat(cPost(path, refundJson(100000, null), idem()).getStatus()).as("exactly the threshold needs no confirmation").isEqualTo(200);
        setting("refundConfirmThresholdPesewas", 0L);
        assertThat(cPost(path, refundJson(5, null), idem()).getStatus()).as("threshold 0: every refund").isEqualTo(400);
        assertThat(cPost(path, refundJson(5, ",\"confirmAmountPesewas\":5"), idem()).getStatus()).isEqualTo(200);
    }

    // ------------------------------------------------------------------------------------------------------------ double click and concurrency

    @Test
    void aDoubleClick_isOneRefund_andTheSameKeyWithAnotherAmountIsRefused() throws Exception {
        fake.refundsAre("processed");
        long p = refundable(1, 39900, now.minus(Duration.ofDays(5)));
        String key = idem();
        String path = "/payments/" + p + "/refund";
        MockHttpServletResponse first = cPost(path, refundJson(10000, null), key);
        MockHttpServletResponse second = cPost(path, refundJson(10000, null), key);
        assertThat(first.getStatus()).isEqualTo(200);
        assertThat(second.getStatus()).isEqualTo(200);
        assertThat(second.getContentAsString()).isEqualTo(first.getContentAsString());
        assertThat(refundRows(p, null)).isEqualTo(1);
        assertThat(refundCalls()).isEqualTo(1);
        assertThat(audit("REFUND_REQUESTED")).isEqualTo(1);
        MockHttpServletResponse other = cPost(path, refundJson(20000, null), key);
        assertThat(other.getStatus()).isEqualTo(409);
        assertThat(body(other).at("/data/code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        // the same key on ANOTHER payment is another request
        long p2 = refundable(2, 39900, now.minus(Duration.ofDays(5)));
        assertThat(cPost("/payments/" + p2 + "/refund", refundJson(10000, null), key).getStatus()).isEqualTo(200);
        assertThat(refundRows(p2, null)).isEqualTo(1);
    }

    @Test
    void parallelRefunds_neverExceedWhatWasPaid_theBoundIsTheLedgerNotMemory() throws Exception {
        long p = refundable(1, 10000, now.minus(Duration.ofDays(5)));
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    go.await();
                    return cPost("/payments/" + p + "/refund", refundJson(3000, null), idem());
                }));
            }
            go.countDown();
            int accepted = 0;
            int refused = 0;
            for (Future<MockHttpServletResponse> f : futures) {
                MockHttpServletResponse r = f.get();
                if (r.getStatus() == 200 || r.getStatus() == 202) {
                    accepted++;
                } else if (r.getStatus() == 409 || r.getStatus() == 429) {
                    refused++;
                } else {
                    throw new AssertionError("unexpected " + r.getStatus() + " " + r.getContentAsString());
                }
            }
            assertThat(accepted).as("10000 / 3000: at most three can ever fit").isLessThanOrEqualTo(3);
            assertThat(accepted + refused).isEqualTo(threads);
        } finally {
            pool.shutdownNow();
        }
        assertThat(held(p)).as("never more than the payment").isLessThanOrEqualTo(10000);
        assertThat(refundCalls()).isEqualTo((int) refundRows(p, null));
        long perRefund = scalar("SELECT count(*) FROM master.billing_refunds WHERE payment_id = ? AND amount_pesewas = 3000", p);
        assertThat(perRefund).isEqualTo(refundRows(p, null));
    }

    // ------------------------------------------------------------------------------------------------------------ the subscription

    @Test
    void cancelSubscription_schedulesTheNonRenewalWithTheRequest_andNothingEndsNow() throws Exception {
        fake.refundsAre("processed");
        long p = refundable(1, 39900, now.minus(Duration.ofDays(5)));
        MockHttpServletResponse r = cPost("/payments/" + p + "/refund", refundJson(5000, ",\"cancelSubscription\":true"), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/refund/cancelledSubscription").asBoolean()).isTrue();
        assertThat(subscriptionField("cancel_at_period_end")).isEqualTo("true");
        assertThat(subscriptionField("lifecycle_status")).as("access and state unchanged").isEqualTo("ACTIVE");
        assertThat(readOnlyFlag()).isFalse();
        assertThat(string("SELECT cancel_subscription::text FROM master.billing_refunds WHERE payment_id = ?", p)).isEqualTo("true");
        assertThat(lastAudit("CANCELLATION_REQUESTED").get("actor_email")).isEqualTo(adminEmail());
        // an ended subscription cannot take it: the refund still goes through
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        MockHttpServletResponse again = cPost("/payments/" + p + "/refund", refundJson(5000, ",\"cancelSubscription\":true"), idem());
        assertThat(again.getStatus()).isEqualTo(200);
        assertThat(body(again).at("/data/refund/cancelledSubscription").asBoolean()).isFalse();
    }

    @Test
    void aFlaggedDuplicatePeriodPayment_canBeRefundedFromTheConsole() throws Exception {
        fake.refundsAre("processed");
        long p = refundable(1, 39900, now.minus(Duration.ofDays(2)));
        exec("UPDATE master.billing_payments SET flagged = TRUE, flag_reason = 'DUPLICATE_PERIOD' WHERE id = ?", p);
        MockHttpServletResponse r = refund(p, 39900);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/payment/flagged").asBoolean()).isTrue();
        assertThat(body(r).at("/data/payment/refundableRemainingPesewas").asLong()).isZero();
    }

    /** BILL-07c AC6: only a flagged payment that is NOT SUCCESS refuses cancelSubscription; a flagged SUCCESS one keeps the 7.10 rule. */
    @Test
    void aFlaggedSuccessPayment_withCancelSubscription_keepsTheRule_theNonRenewalIsScheduled() throws Exception {
        fake.refundsAre("processed");
        long p = refundable(1, 39900, now.minus(Duration.ofDays(2)));
        exec("UPDATE master.billing_payments SET flagged = TRUE, flag_reason = 'DUPLICATE_PERIOD' WHERE id = ?", p);
        MockHttpServletResponse r = cPost("/payments/" + p + "/refund", refundJson(5000, ",\"cancelSubscription\":true"), idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/refund/cancelledSubscription").asBoolean()).isTrue();
        assertThat(subscriptionField("cancel_at_period_end")).isEqualTo("true");
    }

    @Test
    void theLedgerRefusesToEditARefundOrItsAdjustment_evenThroughSql() throws Exception {
        fake.refundsAre("processed");
        long p = refundable(1, 39900, now.minus(Duration.ofDays(2)));
        assertThat(refund(p, 5000).getStatus()).isEqualTo(200);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec("UPDATE master.billing_refunds SET amount_pesewas = 9 WHERE payment_id = ?", p))
                .hasMessageContaining("never change");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec("UPDATE master.billing_adjustments SET amount_pesewas = -9 WHERE payment_id = ?", p))
                .hasMessageContaining("append-only");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec("DELETE FROM master.billing_refunds WHERE payment_id = ?", p)).hasMessageContaining("never deleted");
    }

    @Test
    void refundsAreThrottledPerAdmin_429WithRetryAfter_afterTenInTenMinutes() throws Exception {
        long p = refundable(1, 399000, now.minus(Duration.ofDays(2)));
        fake.refundsAre("processed");
        for (int i = 0; i < 10; i++) {
            MockHttpServletResponse r = refund(p, 100);
            assertThat(r.getStatus()).as("refund " + i).isEqualTo(200);
        }
        MockHttpServletResponse throttled = refund(p, 100);
        assertThat(throttled.getStatus()).isEqualTo(429);
        assertThat(Integer.parseInt(throttled.getHeader("Retry-After"))).isGreaterThanOrEqualTo(1);
        assertThat(refundRows(p, null)).as("the throttled request wrote nothing").isEqualTo(10);
    }
}
