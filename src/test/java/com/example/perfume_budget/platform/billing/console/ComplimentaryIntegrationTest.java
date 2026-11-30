package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * BILL-06 AC3, AC8 (billing.md 7.9, 8.7, 11.4): the complimentary lifecycle with the injected billing clock. A grant pauses billing (no
 * charge, no reminder, no state change by any job), the end by the admin or by the round at {@code until} resumes the paid subscription
 * with a card (ONE renewal due at the end instant) or starts the NO_CARD grace without one (zero attempts, then ONE charge when a card is
 * added: the BILL-04 deferral), a grant is refused over a charge in flight, every error is coded, every write is audited and idempotent.
 */
class ComplimentaryIntegrationTest extends AbstractConsoleIntegrationTest {

    Instant until;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billcomp");
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
        until = now.plus(Duration.ofDays(30));
    }

    String grantJson(String untilText, String extra) {
        return "{\"planId\":" + SCALE + ",\"until\":" + untilText + ",\"reason\":\"Launch partner, free for a month\",\"expectedVersion\":" + subVersion()
                + (extra == null ? "" : extra) + "}";
    }

    MockHttpServletResponse grant(String untilText) throws Exception {
        return cPost("/subscriptions/" + slug + "/complimentary", grantJson(untilText, null), idem());
    }

    MockHttpServletResponse end() throws Exception {
        return cDelete("/subscriptions/" + slug + "/complimentary", "{\"reason\":\"Partnership ended early\",\"expectedVersion\":" + subVersion() + "}", idem());
    }

    long scalePrice() {
        return scalar("SELECT monthly_price_pesewas FROM master.plans WHERE id = ?", SCALE);
    }

    long outbox(String kind) {
        return scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = ?", tenantId, kind);
    }

    long payments() {
        return scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId);
    }

    void roundAt(Instant at) {
        billingClock.moveTo(at);
        round.runOnce(at);
    }

    void noCard() {
        exec("UPDATE master.billing_authorizations SET status = 'DEACTIVATED', authorization_code_encrypted = NULL, signature_hmac = NULL WHERE tenant_id = ?", tenantId);
    }

    // ------------------------------------------------------------------------------------------------------------ grant

    @Test
    void grant_validationAndErrors_everyOneCoded_nothingWritten() throws Exception {
        String path = "/subscriptions/" + slug + "/complimentary";
        long audits = scalar("SELECT count(*) FROM master.billing_audit_log WHERE tenant_id = ?", tenantId);
        assertThat(cPost(path, grantJson("\"" + until + "\"", null), null).getStatus()).as("no key").isEqualTo(400);
        for (String bad : new String[]{grantJson("\"" + now.minusSeconds(10) + "\"", null), grantJson("\"" + now.plus(Duration.ofDays(2000)) + "\"", null),
                grantJson("\"soon\"", null), "{\"planId\":" + SCALE + ",\"reason\":\"Launch partner\",\"expectedVersion\":" + subVersion() + "}",
                grantJson("null", ",\"extra\":1"), grantJson("null", ",\"allowInactive\":\"yes\""),
                "{\"planId\":" + SCALE + ",\"until\":null,\"reason\":\"no\",\"expectedVersion\":" + subVersion() + "}"}) {
            MockHttpServletResponse r = cPost(path, bad, idem());
            assertThat(r.getStatus()).as(bad).isEqualTo(400);
            assertThat(body(r).at("/description").asText()).isEqualTo("Validation failed");
        }
        MockHttpServletResponse unknownPlan = cPost(path, grantJson("null", "").replace("\"planId\":" + SCALE, "\"planId\":99999"), idem());
        assertThat(unknownPlan.getStatus()).isEqualTo(400);
        assertThat(body(unknownPlan).at("/data/planId").asText()).isNotBlank();
        MockHttpServletResponse stale = cPost(path, grantJson("null", "").replace("\"expectedVersion\":" + subVersion(), "\"expectedVersion\":" + (subVersion() + 4)), idem());
        assertThat(stale.getStatus()).isEqualTo(409);
        assertThat(body(stale).at("/data/code").asText()).isEqualTo("SUBSCRIPTION_VERSION_CONFLICT");
        assertThat(cPost("/subscriptions/no-such-shop/complimentary", grantJson("null", null), idem()).getStatus()).isEqualTo(404);
        exec("UPDATE master.plans SET active = FALSE WHERE id = ?", SCALE);
        publicPlanCache.evict();
        try {
            MockHttpServletResponse inactive = cPost(path, grantJson("null", null), idem());
            assertThat(inactive.getStatus()).isEqualTo(409);
            assertThat(body(inactive).at("/data/reason").asText()).isEqualTo("PLAN_NOT_PURCHASABLE");
            assertThat(cPost(path, grantJson("null", ",\"allowInactive\":true"), idem()).getStatus()).as("allowInactive").isEqualTo(200);
        } finally {
            exec("UPDATE master.plans SET active = TRUE WHERE id = ?", SCALE);
            publicPlanCache.evict();
        }
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE tenant_id = ?", tenantId)).as("only the one accepted grant wrote").isGreaterThan(audits);
        assertThat(audit("COMPLIMENTARY_GRANTED")).isEqualTo(1);
    }

    @Test
    void grant_overAChargeInFlight_isPaymentPending() throws Exception {
        insertPayment("sub-t-" + tenantId + "-rn-1-1", "RENEWAL", 39900, "PENDING", 1);
        MockHttpServletResponse r = grant("null");
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(subscriptionField("complimentary")).isEqualTo("false");
    }

    @Test
    void grant_pausesBilling_noCharge_noReminder_noStateChange_acrossPeriods_andIsAuditedAndIdempotent() throws Exception {
        String key = idem();
        String json = grantJson("\"" + until + "\"", null);
        MockHttpServletResponse r = cPost("/subscriptions/" + slug + "/complimentary", json, key);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("SubscriptionDetailEnvelope", r);
        JsonNode d = body(r).get("data");
        assertThat(d.at("/state/complimentary").asBoolean()).isTrue();
        assertThat(d.at("/state/lifecycleStatus").asText()).isEqualTo("ACTIVE");
        assertThat(d.at("/state/accessState").asText()).isEqualTo("FULL");
        assertThat(d.at("/state/paymentStatus").asText()).isEqualTo("NONE");
        assertThat(d.at("/plan/code").asText()).isEqualTo("SCALE");
        assertThat(d.at("/nextBillingAt").isNull()).isTrue();
        assertThat(d.at("/complimentary/planCode").asText()).isEqualTo("SCALE");
        assertThat(d.at("/complimentary/until").asText()).isEqualTo(until.toString());
        assertThat(d.at("/complimentary/grantedBy").asText()).isEqualTo(adminEmail());
        assertThat(d.at("/complimentary/reason").asText()).isEqualTo("Launch partner, free for a month");
        assertThat(d.at("/allowedActions").toString()).isEqualTo("[\"GRANT_COMPLIMENTARY\",\"END_COMPLIMENTARY\"]");
        assertThat(string("SELECT plan_id::text FROM master.tenants WHERE id = ?", tenantId)).isEqualTo(String.valueOf(SCALE));
        assertThat(readOnlyFlag()).isFalse();
        assertThat(outbox("COMPLIMENTARY_STARTED")).isEqualTo(1);
        assertThat(lastAudit("COMPLIMENTARY_GRANTED").get("actor_email")).isEqualTo(adminEmail());
        assertThat(String.valueOf(lastAudit("COMPLIMENTARY_GRANTED").get("reason"))).isEqualTo("Launch partner, free for a month");
        // replay: the stored first answer, no second grant, no second audit row
        MockHttpServletResponse replay = cPost("/subscriptions/" + slug + "/complimentary", json, key);
        assertThat(replay.getContentAsString()).isEqualTo(r.getContentAsString());
        assertThat(audit("COMPLIMENTARY_GRANTED")).isEqualTo(1);
        MockHttpServletResponse reused = cPost("/subscriptions/" + slug + "/complimentary", grantJson("null", null), key);
        assertThat(reused.getStatus()).isEqualTo(409);
        assertThat(body(reused).at("/data/code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        // billing is paused: rounds over several would-be periods charge nothing, change nothing, send no reminder
        long outboxBefore = scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ?", tenantId);
        for (int day : new int[]{1, 12, 25, 29}) {
            roundAt(now.plus(Duration.ofDays(day)));
        }
        assertThat(payments()).isZero();
        assertThat(fake.totalChargesCreated()).isZero();
        assertThat(subscriptionField("complimentary")).isEqualTo("true");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind IN ('TRIAL_REMINDER','TRIAL_ENDS_TODAY','RENEWAL_REMINDER','PAYMENT_FAILED')", tenantId)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ?", tenantId)).isGreaterThanOrEqualTo(outboxBefore);
    }

    @Test
    void aGrantOverACanceledSubscription_andAReGrant_workAndReplaceThePlanAndTheEnd() throws Exception {
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        assertThat(readOnlyFlag()).isTrue();
        assertThat(grant("null").getStatus()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(readOnlyFlag()).isFalse();
        MockHttpServletResponse again = cPost("/subscriptions/" + slug + "/complimentary", "{\"planId\":" + STARTER + ",\"until\":\"" + until + "\",\"reason\":\"Shorter partnership\",\"expectedVersion\":" + subVersion() + "}", idem());
        assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(200);
        assertThat(body(again).at("/data/plan/code").asText()).isEqualTo("STARTER");
        assertThat(body(again).at("/data/complimentary/until").asText()).isEqualTo(until.toString());
        assertThat(audit("COMPLIMENTARY_GRANTED")).isEqualTo(2);
    }

    // ------------------------------------------------------------------------------------------------------------ end

    @Test
    void endByTheAdmin_withACard_resumesThePaidSubscription_oneRenewalDueAtTheEndInstant() throws Exception {
        assertThat(grant("\"" + until + "\"").getStatus()).isEqualTo(200);
        Instant endAt = now.plus(Duration.ofDays(3));
        billingClock.moveTo(endAt);
        MockHttpServletResponse r = end();
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("SubscriptionDetailEnvelope", r);
        assertThat(body(r).at("/data/state/complimentary").asBoolean()).isFalse();
        assertThat(body(r).at("/data/state/lifecycleStatus").asText()).isEqualTo("ACTIVE");
        assertThat(body(r).at("/data/nextBillingAt").asText()).isEqualTo(endAt.toString());
        assertThat(body(r).at("/data/anchorAt").asText()).isEqualTo(endAt.toString());
        assertThat(payments()).as("the end itself charges nothing").isZero();
        assertThat(outbox("COMPLIMENTARY_ENDED")).isEqualTo(1);
        assertThat(lastAudit("COMPLIMENTARY_ENDED").get("actor_email")).isEqualTo(adminEmail());
        roundAt(endAt);
        String ref = "sub-t-" + tenantId + "-rn-1-1";
        assertThat(paymentStatus(ref)).as("row " + jdbcRow("SELECT lifecycle_status, payment_status, access_state, billing_mode, environment, period_start::text, period_end::text, next_billing_at::text, complimentary FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)
                + " payments " + payments() + " clock " + billingClock.now()).isEqualTo("SUCCESS");
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", ref)).as("the granted plan at its grant-time lock").isEqualTo(scalePrice());
        assertThat(fake.chargesCreated(ref)).isEqualTo(1);
        assertThat(planCode()).isEqualTo("SCALE");
        assertThat(subscriptionField("period_start")).contains(endAt.toString().substring(0, 10));
        roundAt(endAt.plusSeconds(60));
        assertThat(payments()).as("one renewal for the term, not a second").isEqualTo(1);
    }

    @Test
    void endAtUntil_isDoneByTheRound_withTheSystemAsActor_andNotBefore() throws Exception {
        assertThat(grant("\"" + until + "\"").getStatus()).isEqualTo(200);
        roundAt(until.minusSeconds(1));
        assertThat(subscriptionField("complimentary")).isEqualTo("true");
        roundAt(until);
        assertThat(subscriptionField("complimentary")).isEqualTo("false");
        assertThat(lastAudit("COMPLIMENTARY_ENDED").get("actor_type")).isEqualTo("SYSTEM");
        assertThat(String.valueOf(lastAudit("COMPLIMENTARY_ENDED").get("reason"))).isEqualTo("complimentary term ended");
        assertThat(paymentStatus("sub-t-" + tenantId + "-rn-1-1")).as("the renewal due at the end instant is charged in the same round").isEqualTo("SUCCESS");
    }

    @Test
    void endAtUntil_runsWithBillingOffToo_anAdminDecisionIsNotABillingCharge() throws Exception {
        assertThat(grant("\"" + until + "\"").getStatus()).isEqualTo(200);
        setting("billingEnabled", false);
        roundAt(until.plusSeconds(1));
        assertThat(subscriptionField("complimentary")).isEqualTo("false");
        assertThat(payments()).as("nothing is charged while billing is off").isZero();
    }

    @Test
    void endWithoutACard_startsTheNoCardGrace_zeroAttempts_thenONEChargeWhenACardIsAdded() throws Exception {
        assertThat(grant("\"" + until + "\"").getStatus()).isEqualTo(200);
        noCard();
        exec("UPDATE master.tenant_subscriptions SET billing_mode = 'MANUAL', environment = NULL WHERE tenant_id = ?", tenantId);
        roundAt(until);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(subscriptionField("past_due_reason")).isEqualTo("NO_CARD");
        assertThat(subscriptionField("payment_status")).isEqualTo("FAILED");
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        assertThat(subscriptionField("period_end")).as("the billed point is the end instant").contains(until.toString().substring(0, 10));
        assertThat(readOnlyFlag()).as("full access during the grace").isFalse();
        assertThat(outbox("GRACE_STARTED")).isEqualTo(1);
        assertThat(outbox("COMPLIMENTARY_ENDED")).isEqualTo(1);
        JsonNode d = detail();
        assertThat(d.at("/grace/reason").asText()).isEqualTo("NO_CARD");
        assertThat(d.at("/grace/retrySchedule")).isEmpty();
        for (int day : new int[]{1, 3, 5}) {
            roundAt(until.plus(Duration.ofDays(day)));
        }
        assertThat(payments()).as("ZERO charge attempts during a NO_CARD grace").isZero();
        assertThat(fake.totalChargesCreated()).isZero();
        // a card is added during the grace: ONE immediate charge of the renewal for the term that starts at the end instant
        billingClock.moveTo(until.plus(Duration.ofDays(5)));
        storeCard(tenantId, FakeCard.SUCCESS);
        MockHttpServletResponse retry = adminPost("/retry-payment", null);
        assertThat(retry.getStatus()).as(retry.getContentAsString()).isEqualTo(202);
        String ref = "sub-t-" + tenantId + "-rn-1-1";
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments WHERE reference = ?", ref)).isEqualTo(scalePrice());
        assertThat(string("SELECT purpose FROM master.billing_payments WHERE reference = ?", ref)).isEqualTo("RENEWAL");
        assertThat(fake.chargesCreated(ref)).isEqualTo(1);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("billing_mode")).isEqualTo("PAYSTACK");
        assertThat(subscriptionField("period_start")).contains(until.toString().substring(0, 10));
        assertThat(subscriptionField("grace_ends_at")).isNull();
        roundAt(until.plus(Duration.ofDays(6)));
        assertThat(payments()).isEqualTo(1);
    }

    @Test
    void endWithoutACard_whenTheGraceRunsOut_theAccessIsRestricted_andWithZeroGraceDaysAtTheNextRound() throws Exception {
        assertThat(grant("\"" + until + "\"").getStatus()).isEqualTo(200);
        noCard();
        exec("UPDATE master.tenant_subscriptions SET billing_mode = 'MANUAL', environment = NULL WHERE tenant_id = ?", tenantId);
        roundAt(until);
        assertThat(subscriptionField("access_state")).isEqualTo("GRACE");
        roundAt(until.plus(Duration.ofDays(8)));
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(readOnlyFlag()).isTrue();
        // no grace configured: restricted by the next round
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
        billingClock.moveTo(now);
        setting("retryOffsetsDays", java.util.List.of());
        setting("graceDays", 0);
        assertThat(grant("null").getStatus()).isEqualTo(200);
        exec("UPDATE master.tenant_subscriptions SET billing_mode = 'MANUAL', environment = NULL WHERE tenant_id = ?", tenantId);
        assertThat(end().getStatus()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
        roundAt(now.plusSeconds(60));
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
    }

    @Test
    void end_ofAPaidSubscription_isNotComplimentary409_staleVersion409_needsAKey_andAReplayIsOneEnd() throws Exception {
        MockHttpServletResponse r = end();
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("NOT_COMPLIMENTARY");
        assertThat(grant("null").getStatus()).isEqualTo(200);
        String path = "/subscriptions/" + slug + "/complimentary";
        assertThat(cDelete(path, "{\"reason\":\"Partnership ended early\",\"expectedVersion\":" + subVersion() + "}", null).getStatus()).isEqualTo(400);
        assertThat(cDelete(path, "{\"reason\":\"no\",\"expectedVersion\":" + subVersion() + "}", idem()).getStatus()).isEqualTo(400);
        assertThat(cDelete(path, "{\"reason\":\"Partnership ended early\",\"expectedVersion\":" + subVersion() + ",\"x\":1}", idem()).getStatus()).isEqualTo(400);
        MockHttpServletResponse stale = cDelete(path, "{\"reason\":\"Partnership ended early\",\"expectedVersion\":" + (subVersion() + 2) + "}", idem());
        assertThat(stale.getStatus()).isEqualTo(409);
        assertThat(body(stale).at("/data/code").asText()).isEqualTo("SUBSCRIPTION_VERSION_CONFLICT");
        String key = idem();
        String json = "{\"reason\":\"Partnership ended early\",\"expectedVersion\":" + subVersion() + "}";
        MockHttpServletResponse first = cDelete(path, json, key);
        assertThat(first.getStatus()).isEqualTo(200);
        assertThat(cDelete(path, json, key).getContentAsString()).isEqualTo(first.getContentAsString());
        assertThat(audit("COMPLIMENTARY_ENDED")).isEqualTo(1);
        assertThat(cDelete("/subscriptions/no-such-shop/complimentary", json, idem()).getStatus()).isEqualTo(404);
    }

    @Test
    void aVerifiedPaymentForAComplimentarySubscription_changesNothing_isFlagged() throws Exception {
        assertThat(grant("null").getStatus()).isEqualTo(200);
        String ref = "sub-t-" + tenantId + "-rn-1-1";
        insertPayment(ref, "RENEWAL", 39900, "PENDING", 1);
        fake.seedTransaction(ref, 39900, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", 11, ref, 39900, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(subscriptionField("complimentary")).isEqualTo("true");
        assertThat(subscriptionField("payment_status")).isEqualTo("NONE");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE reference = ? AND flagged", ref)).isEqualTo(1);
    }

    @Test
    void theHarnessPostBuilderIsAvailable() throws Exception {
        assertThat(post("/x")).isNotNull();
    }
}
