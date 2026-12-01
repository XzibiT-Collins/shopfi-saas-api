package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.contract.BillingDocExamples;
import com.example.perfume_budget.contract.BillingDocExamples.Example;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * BILL-06 (billing.md section 21 item 13): the console examples of docs/api/billing.md against the REAL server. A request example is
 * sent verbatim (a {@code valid} one must be parsed and validated, never a {@code 400}; an {@code invalid} one is refused with its
 * status), every response example is produced by a scenario and must validate against its schema AND have the same shape (every key,
 * the type of every value) as the live body; the small error envelopes are equal to the byte. A new example under these prefixes with no
 * scenario fails here.
 */
class BillingConsoleDocContractTest extends AbstractConsoleIntegrationTest {

    static final BillingDocExamples DOC = new BillingDocExamples();
    static final Set<String> PREFIXES = Set.of("action-", "complimentary-", "refund-", "release-", "subscription-", "subscriptions-", "not-complimentary", "payment-under-review");
    final Set<String> exercised = new LinkedHashSet<>();
    @Autowired com.example.perfume_budget.platform.billing.documents.DocumentIssuer issuer;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billdoc6");
        now = Instant.parse("2026-12-30T10:00:00Z"); // the story's date: the examples' dates are future of it
        billingClock.moveTo(now);
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
    }

    // ------------------------------------------------------------------------------------------ helpers

    String req(String name) {
        return DOC.get(name).json().toString();
    }

    /** The request example is parsed and validated by the server: anything but a 400 (a stale version or a state is a 409). */
    void accepted(String name, MockHttpServletResponse r) throws Exception {
        assertThat(DOC.validate(DOC.get(name).schema(), DOC.get(name).json())).as(name).isEmpty();
        assertThat(r.getStatus()).as(name + " " + r.getContentAsString()).isNotIn(400, 415);
        exercised.add(name);
    }

    void refused(String name, MockHttpServletResponse r) throws Exception {
        Example ex = DOC.get(name);
        assertThat(DOC.validate(ex.schema(), ex.json())).as(name + " must fail its schema").isNotEmpty();
        assertThat(r.getStatus()).as(name + " " + r.getContentAsString()).isEqualTo(ex.status());
        exercised.add(name);
    }

    void shape(String name, MockHttpServletResponse r) throws Exception {
        Example ex = DOC.get(name);
        assertThat(r.getStatus()).as(name + " " + r.getContentAsString()).isEqualTo(ex.status());
        JsonNode live = body(r);
        assertThat(DOC.validate(ex.schema(), live)).as(name + " violates " + ex.schema() + ": " + r.getContentAsString()).isEmpty();
        assertThat(DOC.validate(ex.schema(), ex.json())).as(name + " (the document)").isEmpty();
        sameShape(name, "$", ex.json(), live);
        exercised.add(name);
    }

    void exact(String name, MockHttpServletResponse r) throws Exception {
        Example ex = DOC.get(name);
        assertThat(r.getStatus()).isEqualTo(ex.status());
        assertThat(DOC.validate(ex.schema(), body(r))).as(name).isEmpty();
        assertThat(body(r)).as(name).isEqualTo(ex.json());
        exercised.add(name);
    }

    static void sameShape(String name, String path, JsonNode expected, JsonNode live) {
        if (expected.isNull() || live.isNull() || path.endsWith(".before") || path.endsWith(".after")) {
            return; // a nullable field, or the free-form changed-fields object of an audit row: the schema validation above decides
        }
        assertThat(live.getNodeType()).as(name + " " + path).isEqualTo(expected.getNodeType());
        if (expected.isObject()) {
            Set<String> e = new TreeSet<>();
            expected.fieldNames().forEachRemaining(e::add);
            Set<String> l = new TreeSet<>();
            live.fieldNames().forEachRemaining(l::add);
            assertThat(l).as(name + " " + path + " keys").isEqualTo(e);
            for (Iterator<String> it = expected.fieldNames(); it.hasNext(); ) {
                String f = it.next();
                sameShape(name, path + "." + f, expected.get(f), live.get(f));
            }
        } else if (expected.isArray() && expected.size() > 0 && live.size() > 0) {
            sameShape(name, path + "[0]", expected.get(0), live.get(0));
        }
    }

    // ------------------------------------------------------------------------------------------ the scenarios

    @Test
    void theRequestExamples_areParsedAndValidatedByTheServer() throws Exception {
        String p = "/subscriptions/" + slug + "/actions";
        for (String n : new String[]{"action-activate-request", "action-restrict-request", "action-restore-request", "action-extend-trial-request",
                "action-change-plan-request", "action-cancel-now-request", "action-cancel-at-period-end-request", "action-reactivate-request",
                "action-retry-payment-request", "action-clear-pending-change-request"}) {
            accepted(n, cPost(p, req(n), idem()));
            throttle.reset();
        }
        for (String n : new String[]{"complimentary-request", "complimentary-request-open-ended"}) {
            accepted(n, cPost("/subscriptions/" + slug + "/complimentary", req(n), idem()));
        }
        accepted("complimentary-end-request", cDelete("/subscriptions/" + slug + "/complimentary", req("complimentary-end-request"), idem()));
        for (String n : new String[]{"refund-request", "refund-request-cancel", "refund-request-large"}) {
            accepted(n, cPost("/payments/1/refund", req(n), idem()));
        }
        accepted("release-request", cPost("/payments/1/release", req("release-request"), idem()));
        for (String n : new String[]{"action-missing-reason", "action-short-reason", "action-unknown"}) {
            refused(n, cPost(p, req(n), idem()));
        }
        refused("complimentary-request-missing-until", cPost("/subscriptions/" + slug + "/complimentary", req("complimentary-request-missing-until"), idem()));
        refused("refund-request-zero", cPost("/payments/1/refund", req("refund-request-zero"), idem()));
        refused("refund-request-no-reason", cPost("/payments/1/refund", req("refund-request-no-reason"), idem()));
        refused("release-request-short", cPost("/payments/1/release", req("release-request-short"), idem()));
        exact("refund-confirmation-required", cPost("/payments/1/refund", "{\"amountPesewas\":150000,\"reason\":\"Duplicate annual charge, full refund\"}", idem()));
    }

    @Test
    void theResponseExamples_matchTheLiveServer() throws Exception {
        // list, detail, history
        long p1 = successPayment("sub-t-" + tenantId + "-rn-1-1", 39900, now.minus(Duration.ofDays(2)));
        new TransactionTemplate(cardTxm).executeWithoutResult(s -> issuer.issueForPayment(p1));
        fake.seedTransaction("sub-t-" + tenantId + "-rn-1-1", 39900, ownerEmail(), "success");
        shape("subscriptions-page", cGet("/subscriptions?search=billdoc6"));
        shape("subscription-detail", cGet("/subscriptions/" + slug));
        // actions
        exact("action-not-allowed", act("EXTEND_TRIAL", ",\"trialEndsAt\":\"" + now.plus(Duration.ofDays(20)) + "\""));
        shape("action-result-restrict", act("RESTRICT", null));
        act("RESTORE", null);
        shape("subscription-version-conflict", cPost("/subscriptions/" + slug + "/actions", "{\"action\":\"RESTRICT\",\"reason\":\"Stale console\",\"expectedVersion\":" + (subVersion() - 1) + "}", idem()));
        putTrialing(GROWTH, 39900, 5);
        shape("action-result-extend-trial", act("EXTEND_TRIAL", ",\"trialEndsAt\":\"" + now.plus(Duration.ofDays(20)) + "\""));
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
        var bridge = asAdmin(put("/api/v1/platform/tenants/" + slug + "/plan"), "{\"subscriptionStatus\":\"CANCELED\"}");
        assertThat(bridge.getStatus()).isEqualTo(409);
        exact("action-billing-managed", bridge);
        // complimentary
        throttle.reset();
        MockHttpServletResponse grant = cPost("/subscriptions/" + slug + "/complimentary", "{\"planId\":" + SCALE + ",\"until\":\"" + now.plus(Duration.ofDays(60)) + "\",\"reason\":\"Launch partner, six months free\",\"expectedVersion\":" + subVersion() + "}", idem());
        shape("complimentary-result", grant);
        shape("complimentary-end-result", cDelete("/subscriptions/" + slug + "/complimentary", "{\"reason\":\"Partnership ended early\",\"expectedVersion\":" + subVersion() + "}", idem()));
        exact("not-complimentary-error", cDelete("/subscriptions/" + slug + "/complimentary", "{\"reason\":\"Partnership ended early\",\"expectedVersion\":" + subVersion() + "}", idem()));
        // refunds
        throttle.reset();
        fake.refundsAre("processed");
        shape("refund-result-completed", cPost("/payments/" + p1 + "/refund", "{\"amountPesewas\":10000,\"reason\":\"Customer overcharged during onboarding\"}", idem()));
        exact("refund-exceeds-remaining", cPost("/payments/" + p1 + "/refund", "{\"amountPesewas\":29901,\"reason\":\"Customer overcharged during onboarding\"}", idem()));
        long hold = scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, attempt_no, "
                + "customer_email, paid_at) VALUES (?,?,?, 'TEST', ?, 'CARD_VERIFY', 100, 'SUCCESS', 1, ?, ?::timestamptz) RETURNING id", tenantId, slug, ownerEmail(),
                "sub-card-t-" + "c".repeat(24), ownerEmail(), now.toString());
        exact("refund-not-allowed-verify", cPost("/payments/" + hold + "/refund", "{\"amountPesewas\":100,\"reason\":\"A card verification hold\"}", idem()));
        long old = successPayment("sub-t-" + tenantId + "-rn-7-1", 39900, now.minus(Duration.ofDays(100)));
        exact("refund-not-allowed-window", cPost("/payments/" + old + "/refund", "{\"amountPesewas\":100,\"reason\":\"Outside the window\"}", idem()));
        fake.refundsAre("pending");
        long p2 = successPayment("sub-t-" + tenantId + "-rn-8-1", 39900, now.minus(Duration.ofDays(1)));
        new TransactionTemplate(cardTxm).executeWithoutResult(s -> issuer.issueForPayment(p2));
        fake.seedTransaction("sub-t-" + tenantId + "-rn-8-1", 39900, ownerEmail(), "success");
        shape("refund-result-pending", cPost("/payments/" + p2 + "/refund", "{\"amountPesewas\":5000,\"reason\":\"Goodwill refund after the failed renewal\"}", idem()));
        // BILL-07c: the degraded 202 (the answer cannot be read after Paystack accepted: payment null) and the flagged cancelSubscription 400
        long p3 = successPayment("sub-t-" + tenantId + "-rn-11-1", 39900, now.minus(Duration.ofDays(1)));
        fake.seedTransaction("sub-t-" + tenantId + "-rn-11-1", 39900, ownerEmail(), "success");
        MockHttpServletResponse degraded;
        exec("ALTER TABLE master.billing_documents RENAME TO billing_documents_bill07c");
        try {
            degraded = cPost("/payments/" + p3 + "/refund", "{\"amountPesewas\":3000,\"reason\":\"Customer overcharged during onboarding\"}", idem());
        } finally {
            exec("ALTER TABLE master.billing_documents_bill07c RENAME TO billing_documents");
        }
        assertThat(body(degraded).at("/data/payment").isNull()).as(degraded.getContentAsString()).isTrue();
        shape("refund-result-degraded", degraded);
        long flaggedFailed = insertPayment("sub-t-" + tenantId + "-rn-12-1", "RENEWAL", 39900, "FAILED", 1);
        exec("UPDATE master.billing_payments SET flagged = TRUE, flag_reason = 'AMOUNT_MISMATCH' WHERE id = ?", flaggedFailed);
        exact("refund-flagged-cancel-refused", cPost("/payments/" + flaggedFailed + "/refund",
                "{\"amountPesewas\":5000,\"reason\":\"Goodwill refund and closing the account\",\"cancelSubscription\":true}", idem()));
        // history
        shape("subscription-history", cGet("/subscriptions/" + slug + "/history"));
        // release: a payment younger than 24 hours that is not flagged is the jobs' to resolve
        throttle.reset();
        long young = insertPayment("sub-t-" + tenantId + "-rn-9-1", "RENEWAL", 39900, "PENDING", 1);
        exec("UPDATE master.billing_payments SET created_at = ?::timestamptz WHERE id = ?", now.minus(Duration.ofHours(1)).toString(), young);
        exact("release-not-releasable", cPost("/payments/" + young + "/release", req("release-request"), idem()));
        exec("UPDATE master.billing_payments SET status = 'FAILED', failure_code = 'DECLINED' WHERE id = ?", young);
        // a flagged first charge: the member is told it is under review, the console releases it
        putTrialing(GROWTH, 14900, 0);
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz, next_billing_at = ?::timestamptz WHERE tenant_id = ?", now.minusSeconds(60).toString(), now.minusSeconds(60).toString(), tenantId);
        exec("UPDATE master.tenants SET trial_ends_at = ?::timestamptz WHERE id = ?", now.minusSeconds(60).toString(), tenantId);
        storeCard(tenantId, com.example.perfume_budget.platform.billing.fake.FakeCard.WRONG_AMOUNT);
        round.runOnce(now);
        long flagged = scalar("SELECT id FROM master.billing_payments WHERE reference = ?", "sub-t-" + tenantId + "-tc-0-1");
        memberThrottle.reset();
        MockHttpServletResponse review = adminPost("/retry-payment", null);
        assertThat(review.getStatus()).isEqualTo(409);
        assertThat(DOC.validate("PaymentPendingEnvelope", body(review))).as(review.getContentAsString()).isEmpty();
        sameShape("payment-under-review-error", "$", DOC.get("payment-under-review-error").json(), body(review));
        assertThat(body(review).at("/data/reason").asText()).isEqualTo("PAYMENT_UNDER_REVIEW");
        assertThat(body(review).at("/description").asText()).isEqualTo(DOC.get("payment-under-review-error").json().at("/description").asText());
        exercised.add("payment-under-review-error");
        throttle.reset();
        shape("release-result", cPost("/payments/" + flagged + "/release", req("release-request"), idem()));
    }

    @Test
    void everyBill06ExampleOfTheDocumentHasAScenario() throws Exception {
        theRequestExamples_areParsedAndValidatedByTheServer();
        resetBillingTables();
        setUp();
        theResponseExamples_matchTheLiveServer();
        Set<String> all = new TreeSet<>();
        for (String name : DOC.examples.keySet()) {
            if (PREFIXES.stream().anyMatch(name::startsWith) && !name.startsWith("subscription-detail-")) {
                all.add(name);
            }
        }
        assertThat(all).as("BILL-06 examples of the document").hasSizeGreaterThanOrEqualTo(40);
        Set<String> missing = new TreeSet<>(all);
        missing.removeAll(exercised);
        assertThat(missing).as("examples with no live scenario").isEmpty();
    }
}
