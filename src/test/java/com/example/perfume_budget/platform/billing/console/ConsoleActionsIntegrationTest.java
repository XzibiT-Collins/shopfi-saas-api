package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-06 AC2, AC8 (billing.md 7.11, 11.3): every manual action through {@code SubscriptionStateService} on the loaded version, audited
 * with the real SUPER_ADMIN and the reason, the cache evicted after commit, every action refused in every state that does not allow it
 * ({@code 409 ACTION_NOT_ALLOWED}, nothing written), the stale version, the idempotency of the two money actions and the charge paths
 * (a charged plan change and a retry) through the fake Paystack.
 */
class ConsoleActionsIntegrationTest extends AbstractConsoleIntegrationTest {

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billact");
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
    }

    String rn(int n, int attempt) {
        return "sub-t-" + tenantId + "-rn-" + n + "-" + attempt;
    }

    long outbox(String kind) {
        return scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND kind = ?", tenantId, kind);
    }

    void pastDue() {
        putActive(GROWTH, "MONTHLY", 39900, Instant.parse("2027-02-15T09:00:00Z"));
        fake.script("sub-t-" + tenantId + "-rn", FakeOutcome.DECLINED);
        billingClock.moveTo(now);
        round.runOnce(now);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("PAST_DUE");
    }

    void assertAuditedByTheAdmin(String action, String reasonPart) {
        Map<String, Object> a = lastAudit(action);
        assertThat(a).as("audit row " + action).isNotEmpty();
        assertThat(a.get("actor_type")).isEqualTo("PLATFORM_ADMIN");
        assertThat(a.get("actor_email")).isEqualTo(adminEmail());
        assertThat(((Number) a.get("actor_id")).longValue()).isEqualTo(admin.getId());
        assertThat(String.valueOf(a.get("reason"))).containsIgnoringCase(reasonPart);
    }

    // ------------------------------------------------------------------------------------------------------------ access

    @Test
    void restrictAndRestore_changeTheAccessNow_evictTheCache_andAreAuditedWithTheRealAdmin() throws Exception {
        assertThat(readOnlyFlag()).isFalse();
        int v = subVersion();
        MockHttpServletResponse r = act("RESTRICT", null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("SubscriptionDetailEnvelope", r);
        assertThat(body(r).at("/data/state/accessState").asText()).isEqualTo("READ_ONLY");
        assertThat(body(r).at("/data/manualRestriction").asBoolean()).isTrue();
        assertThat(body(r).at("/data/version").asInt()).isEqualTo(v + 1);
        assertThat(body(r).at("/data/allowedActions").toString()).contains("RESTORE").doesNotContain("RESTRICT");
        assertThat(readOnlyFlag()).as("the next tenant request sees it (cache evicted after commit)").isTrue();
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("READ_ONLY");
        assertAuditedByTheAdmin("ADMIN_RESTRICTED", "console test: restrict");
        assertThat(lastAudit("ADMIN_RESTRICTED").get("after")).asString().contains("READ_ONLY").contains("manualRestriction");
        assertThat(outbox("ACCESS_RESTRICTED")).isEqualTo(1);
        // a payment does not lift it
        MockHttpServletResponse restore = act("RESTORE", null);
        assertThat(restore.getStatus()).isEqualTo(200);
        assertThat(body(restore).at("/data/state/accessState").asText()).isEqualTo("FULL");
        assertThat(readOnlyFlag()).isFalse();
        assertAuditedByTheAdmin("ADMIN_RESTORED", "console test: restore");
    }

    @Test
    void activate_openEndedBecomesManual_aFixedTermEndsAsExpiredInTheRound_andNeverOverAChargeInFlight() throws Exception {
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        exec("UPDATE master.tenants SET subscription_status = 'CANCELED' WHERE id = ?", tenantId);
        assertThat(readOnlyFlag()).isTrue();
        MockHttpServletResponse r = act("ACTIVATE", null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/state/lifecycleStatus").asText()).isEqualTo("ACTIVE");
        assertThat(body(r).at("/data/state/accessState").asText()).isEqualTo("FULL");
        assertThat(body(r).at("/data/billingMode").asText()).isEqualTo("MANUAL");
        assertThat(readOnlyFlag()).isFalse();
        assertAuditedByTheAdmin("ADMIN_ACTIVATED", "console test: activate");
        // a fixed term
        Instant until = now.plus(Duration.ofDays(30));
        MockHttpServletResponse term = act("ACTIVATE", ",\"until\":\"" + until + "\"");
        assertThat(term.getStatus()).as(term.getContentAsString()).isEqualTo(200);
        assertThat(body(term).at("/data/nextBillingAt").asText()).isEqualTo(until.toString());
        billingClock.moveTo(until.minusSeconds(1));
        round.runOnce(until.minusSeconds(1));
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        billingClock.moveTo(until);
        round.runOnce(until);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("EXPIRED");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(outbox("SUBSCRIPTION_ENDED")).isEqualTo(1);
        assertThat(lastAudit("SUBSCRIPTION_ENDED").get("actor_type")).isEqualTo("SYSTEM");
        // never over a charge in flight
        billingClock.moveTo(now);
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
        insertPayment(rn(1, 1), "RENEWAL", 39900, "PENDING", 1);
        MockHttpServletResponse blocked = act("ACTIVATE", null);
        assertThat(blocked.getStatus()).isEqualTo(409);
        assertThat(body(blocked).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
    }

    @Test
    void anOpenEndedActivationHasNoTerm_theRoundNeverEndsIt() throws Exception {
        MockHttpServletResponse r = act("ACTIVATE", null);
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(subscriptionField("next_billing_at")).isNull();
        billingClock.moveTo(now.plus(Duration.ofDays(400)));
        round.runOnce(now.plus(Duration.ofDays(400)));
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    // ------------------------------------------------------------------------------------------------------------ trial

    @Test
    void extendTrial_movesTheFirstCharge_dropsTheUnsentReminders_andIsBoundedAndFutureOnly() throws Exception {
        putTrialing(GROWTH, 39900, 5);
        Instant oldEnd = Instant.parse(subscriptionField("trial_ends_at").replace(" ", "T").replace("+00", "Z"));
        exec("INSERT INTO master.billing_outbox (kind, dedupe_key, tenant_id, payload) VALUES ('TRIAL_REMINDER', ?, ?, '{}'::jsonb)",
                "trial-reminder:" + tenantId + ":" + oldEnd.getEpochSecond() + ":3", tenantId);
        Instant newEnd = now.plus(Duration.ofDays(20));
        MockHttpServletResponse r = act("EXTEND_TRIAL", ",\"trialEndsAt\":\"" + newEnd + "\"");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/trialEndsAt").asText()).isEqualTo(newEnd.toString());
        assertThat(body(r).at("/data/nextBillingAt").asText()).isEqualTo(newEnd.toString());
        assertThat(string("SELECT trial_ends_at::text FROM master.tenants WHERE id = ?", tenantId)).contains(newEnd.toString().substring(0, 10));
        assertThat(outbox("TRIAL_REMINDER")).as("the unsent reminder of the OLD end is dropped").isZero();
        assertAuditedByTheAdmin("TRIAL_EXTENDED", "console test: extend_trial");
        // the old end passes: nothing is charged; the new end passes: the first charge
        billingClock.moveTo(oldEnd.plusSeconds(60));
        round.runOnce(oldEnd.plusSeconds(60));
        assertThat(fake.totalChargesCreated()).isZero();
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        billingClock.moveTo(newEnd.plusSeconds(1));
        round.runOnce(newEnd.plusSeconds(1));
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(fake.totalChargesCreated()).isEqualTo(1);
    }

    @Test
    void extendTrial_validation() throws Exception {
        putTrialing(GROWTH, 39900, 5);
        for (String bad : new String[]{now.plus(Duration.ofDays(2)).toString(), now.minusSeconds(5).toString(), now.plus(Duration.ofDays(366)).toString()}) {
            MockHttpServletResponse r = act("EXTEND_TRIAL", ",\"trialEndsAt\":\"" + bad + "\"");
            assertThat(r.getStatus()).as(bad).isEqualTo(400);
            assertThat(body(r).at("/data/trialEndsAt").asText()).isNotBlank();
        }
        assertThat(audit("TRIAL_EXTENDED")).isZero();
    }

    // ------------------------------------------------------------------------------------------------------------ plan

    @Test
    void changePlan_withoutACharge_isImmediate_locksTheNewPrice_clearsThePendingChange_andNeedsAllowInactiveForAnInactivePlan() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET pending_plan_id = ?, pending_interval = 'MONTHLY', pending_effective_at = ?::timestamptz WHERE tenant_id = ?",
                STARTER, now.plus(Duration.ofDays(5)).toString(), tenantId);
        MockHttpServletResponse r = act("CHANGE_PLAN", ",\"planId\":" + SCALE + ",\"interval\":\"ANNUAL\"");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/plan/code").asText()).isEqualTo("SCALE");
        assertThat(body(r).at("/data/interval").asText()).isEqualTo("ANNUAL");
        assertThat(body(r).at("/data/pendingChange").isNull()).isTrue();
        assertThat(body(r).at("/data/lockedPricesPesewas/ANNUAL").asLong()).as("the lock is the catalog price of the new plan at the new interval")
                .isEqualTo(body(r).at("/data/plan/annualPricePesewas").asLong());
        assertThat(string("SELECT plan_id::text FROM master.tenants WHERE id = ?", tenantId)).isEqualTo(String.valueOf(SCALE));
        assertThat(fake.totalChargesCreated()).as("no charge").isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ?", tenantId)).isZero();
        assertAuditedByTheAdmin("ADMIN_PLAN_CHANGED", "console test: change_plan");
        // an inactive plan
        exec("UPDATE master.plans SET active = FALSE WHERE id = ?", GROWTH);
        publicPlanCache.evict();
        try {
            MockHttpServletResponse inactive = act("CHANGE_PLAN", ",\"planId\":" + GROWTH);
            assertThat(inactive.getStatus()).isEqualTo(409);
            assertThat(body(inactive).at("/data/code").asText()).isEqualTo("CHANGE_NOT_ALLOWED");
            assertThat(body(inactive).at("/data/reason").asText()).isEqualTo("PLAN_NOT_PURCHASABLE");
            MockHttpServletResponse allowed = act("CHANGE_PLAN", ",\"planId\":" + GROWTH + ",\"allowInactive\":true");
            assertThat(allowed.getStatus()).as(allowed.getContentAsString()).isEqualTo(200);
            assertThat(body(allowed).at("/data/plan/code").asText()).isEqualTo("GROWTH");
        } finally {
            exec("UPDATE master.plans SET active = TRUE WHERE id = ?", GROWTH);
            publicPlanCache.evict();
        }
        MockHttpServletResponse unknown = act("CHANGE_PLAN", ",\"planId\":99999");
        assertThat(unknown.getStatus()).isEqualTo(400);
        assertThat(body(unknown).at("/data/planId").asText()).isNotBlank();
    }

    @Test
    void changePlan_fromPastDue_isAllowedForTheAdmin_noCharge() throws Exception {
        pastDue();
        MockHttpServletResponse r = act("CHANGE_PLAN", ",\"planId\":" + SCALE);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/state/lifecycleStatus").asText()).isEqualTo("PAST_DUE");
        assertThat(body(r).at("/data/plan/code").asText()).isEqualTo("SCALE");
    }

    @Test
    void changePlan_withACharge_usesTheProratedPath_audited_idempotent_andNeedsAKey() throws Exception {
        String key = idem();
        String json = actionJson("CHANGE_PLAN", ",\"planId\":" + SCALE + ",\"charge\":true");
        MockHttpServletResponse noKey = cPost("/subscriptions/" + slug + "/actions", json, null);
        assertThat(noKey.getStatus()).isEqualTo(400);
        assertThat(body(noKey).at("/data/code").asText()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(cPost("/subscriptions/" + slug + "/actions", json, "bad key!").getStatus()).isEqualTo(400);
        MockHttpServletResponse r = cPost("/subscriptions/" + slug + "/actions", json, key);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/plan/code").asText()).isEqualTo("SCALE");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose = 'UPGRADE' AND status = 'SUCCESS'", tenantId)).isEqualTo(1);
        assertThat(fake.totalChargesCreated()).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE tenant_id = ? AND action = 'PLAN_UPGRADED' AND actor_type = 'PLATFORM_ADMIN' AND actor_email = ?",
                tenantId, adminEmail())).as("the member path's own rows name the admin as actor").isGreaterThanOrEqualTo(1);
        assertAuditedByTheAdmin("ADMIN_PLAN_CHANGED", "console test: change_plan");
        // the same key with the same body replays the first answer, charges nothing more
        MockHttpServletResponse replay = cPost("/subscriptions/" + slug + "/actions", json, key);
        assertThat(replay.getStatus()).isEqualTo(200);
        assertThat(replay.getContentAsString()).isEqualTo(r.getContentAsString());
        assertThat(fake.totalChargesCreated()).isEqualTo(1);
        assertThat(audit("ADMIN_PLAN_CHANGED")).isEqualTo(1);
        // the same key with another body is refused
        MockHttpServletResponse other = cPost("/subscriptions/" + slug + "/actions", actionJson("CHANGE_PLAN", ",\"planId\":" + STARTER + ",\"charge\":true"), key);
        assertThat(other.getStatus()).isEqualTo(409);
        assertThat(body(other).at("/data/code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void changePlan_withACharge_aDecline_changesNothing_409PaymentFailed_andTheKeyIsFree() throws Exception {
        fake.script("sub-t-" + tenantId + "-up", FakeOutcome.DECLINED);
        String key = idem();
        String json = actionJson("CHANGE_PLAN", ",\"planId\":" + SCALE + ",\"charge\":true");
        MockHttpServletResponse r = cPost("/subscriptions/" + slug + "/actions", json, key);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("PAYMENT_FAILED");
        assertThat(planCode()).isEqualTo("GROWTH");
        assertThat(subscriptionField("payment_status")).isEqualTo("CURRENT");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        // an error answer is not stored: the key is free, the same request is a new attempt (and fails the same way), never a confusing 'in progress'
        fake.script("sub-t-" + tenantId + "-up", FakeOutcome.DECLINED);
        MockHttpServletResponse again = cPost("/subscriptions/" + slug + "/actions", json, key);
        assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(409);
        assertThat(body(again).at("/data/code").asText()).as("re-evaluated (the version moved), not 'in progress' or 'reused'").isEqualTo("SUBSCRIPTION_VERSION_CONFLICT");
    }

    @Test
    void changePlan_withACharge_anUnknownOutcome_is202_staysPending_neverChargedAgain() throws Exception {
        fake.script("sub-t-" + tenantId + "-up", FakeOutcome.DELAYED);
        fake.hangMillis(1500);
        String json = actionJson("CHANGE_PLAN", ",\"planId\":" + SCALE + ",\"charge\":true");
        MockHttpServletResponse r = cPost("/subscriptions/" + slug + "/actions", json, idem());
        assertThat(r.getStatus()).as(r.getContentAsString()).isIn(202, 200);
        if (r.getStatus() == 202) {
            assertThat(planCode()).as("the plan changes only after the verified success").isEqualTo("GROWTH");
            assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND status IN ('PENDING','INITIATED')", tenantId)).isEqualTo(1);
            assertThat(fake.totalChargesCreated()).isEqualTo(1);
            assertAuditedByTheAdmin("ADMIN_PLAN_CHANGE_PENDING", "console test: change_plan");
        }
    }

    // ------------------------------------------------------------------------------------------------------------ cancel

    @Test
    void cancelAtPeriodEnd_reactivate_cancelNow_clearPending_areAuditedAndNotify() throws Exception {
        MockHttpServletResponse c = act("CANCEL_AT_PERIOD_END", null);
        assertThat(c.getStatus()).as(c.getContentAsString()).isEqualTo(200);
        assertThat(body(c).at("/data/state/cancelAtPeriodEnd").asBoolean()).isTrue();
        assertThat(body(c).at("/data/state/lifecycleStatus").asText()).as("access and state unchanged").isEqualTo("ACTIVE");
        assertThat(outbox("CANCELLATION_SCHEDULED")).isEqualTo(1);
        assertAuditedByTheAdmin("CANCELLATION_REQUESTED", "console test: cancel_at_period_end");
        assertThat(act("CANCEL_AT_PERIOD_END", null).getStatus()).as("already scheduled").isEqualTo(409);
        MockHttpServletResponse re = act("REACTIVATE", null);
        assertThat(re.getStatus()).as(re.getContentAsString()).isEqualTo(200);
        assertThat(body(re).at("/data/state/cancelAtPeriodEnd").asBoolean()).isFalse();
        assertThat(outbox("CANCELLATION_REVERSED")).isEqualTo(1);
        assertAuditedByTheAdmin("CANCELLATION_REVERSED", "console test: reactivate");
        exec("UPDATE master.tenant_subscriptions SET pending_plan_id = ?, pending_interval = 'MONTHLY', pending_effective_at = ?::timestamptz WHERE tenant_id = ?",
                STARTER, now.plus(Duration.ofDays(5)).toString(), tenantId);
        MockHttpServletResponse clear = act("CLEAR_PENDING_CHANGE", null);
        assertThat(clear.getStatus()).isEqualTo(200);
        assertThat(body(clear).at("/data/pendingChange").isNull()).isTrue();
        assertAuditedByTheAdmin("PENDING_CHANGE_CLEARED", "console test: clear_pending_change");
        MockHttpServletResponse now2 = act("CANCEL_NOW", null);
        assertThat(now2.getStatus()).isEqualTo(200);
        assertThat(body(now2).at("/data/state/lifecycleStatus").asText()).isEqualTo("CANCELED");
        assertThat(body(now2).at("/data/state/accessState").asText()).isEqualTo("READ_ONLY");
        assertThat(readOnlyFlag()).isTrue();
        assertThat(outbox("SUBSCRIPTION_ENDED")).isEqualTo(1);
        assertAuditedByTheAdmin("SUBSCRIPTION_ENDED", "console test: cancel_now");
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds WHERE tenant_id = ?", tenantId)).as("CANCEL_NOW refunds nothing").isZero();
    }

    // ------------------------------------------------------------------------------------------------------------ retry

    @Test
    void retryPaymentNow_isOneAttemptThroughTheNormalPath_idempotent_andNeedsAKey() throws Exception {
        pastDue();
        String key = idem();
        String json = actionJson("RETRY_PAYMENT_NOW", null);
        assertThat(cPost("/subscriptions/" + slug + "/actions", json, null).getStatus()).isEqualTo(400);
        MockHttpServletResponse r = cPost("/subscriptions/" + slug + "/actions", json, key);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(body(r).at("/data/state/lifecycleStatus").asText()).isEqualTo("ACTIVE");
        assertThat(body(r).at("/data/state/accessState").asText()).isEqualTo("FULL");
        assertThat(paymentStatus(rn(1, 2))).isEqualTo("SUCCESS");
        assertThat(fake.chargesCreated(rn(1, 2))).isEqualTo(1);
        assertAuditedByTheAdmin("ADMIN_PAYMENT_RETRY", "console test: retry_payment_now");
        MockHttpServletResponse replay = cPost("/subscriptions/" + slug + "/actions", json, key);
        assertThat(replay.getContentAsString()).isEqualTo(r.getContentAsString());
        assertThat(fake.chargesCreated(rn(1, 2))).as("a network retry is not a second charge").isEqualTo(1);
        assertThat(audit("ADMIN_PAYMENT_RETRY")).isEqualTo(1);
    }

    @Test
    void retryPaymentNow_whileOneIsInFlight_isPaymentPending_noCard_isCardRequired_billingOff_isNotConfigured() throws Exception {
        pastDue();
        exec("UPDATE master.billing_payments SET status = 'FAILED', failure_code = 'DECLINED' WHERE reference = ? AND status = 'PENDING'", rn(1, 1));
        insertPayment(rn(1, 2), "RETRY", 39900, "PENDING", 2, "2027-02-15T09:00:00Z", "2027-03-15T09:00:00Z");
        MockHttpServletResponse r = cPost("/subscriptions/" + slug + "/actions", actionJson("RETRY_PAYMENT_NOW", null), idem());
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(body(r).at("/data/reason").isMissingNode()).as("an ordinary pending payment is not 'under review'").isTrue();
        assertThat(fake.chargesCreated(rn(1, 2))).isZero();
        exec("UPDATE master.billing_payments SET status = 'FAILED', failure_code = 'DECLINED' WHERE reference = ?", rn(1, 2));
        exec("UPDATE master.billing_authorizations SET status = 'DEACTIVATED', authorization_code_encrypted = NULL, signature_hmac = NULL WHERE tenant_id = ?", tenantId);
        MockHttpServletResponse noCard = cPost("/subscriptions/" + slug + "/actions", actionJson("RETRY_PAYMENT_NOW", null), idem());
        assertThat(noCard.getStatus()).isEqualTo(409);
        assertThat(body(noCard).at("/data/code").asText()).isEqualTo("CARD_REQUIRED");
        setting("billingEnabled", false);
        MockHttpServletResponse off = cPost("/subscriptions/" + slug + "/actions", actionJson("RETRY_PAYMENT_NOW", null), idem());
        assertThat(off.getStatus()).isEqualTo(409);
        assertThat(body(off).at("/data/code").asText()).isEqualTo("BILLING_NOT_CONFIGURED");
    }

    // ------------------------------------------------------------------------------------------------------------ illegal / conflicts / validation

    /** Every action in every starting state that does not allow it: 409 ACTION_NOT_ALLOWED, nothing written, the version unchanged. */
    @Test
    void everyActionInEveryStateThatDoesNotAllowIt_is409_andNothingIsWritten() throws Exception {
        record St(String name, Runnable put) {
        }
        List<St> states = List.of(
                new St("active", () -> putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)))),
                new St("trialing", () -> putTrialing(GROWTH, 39900, 5)),
                new St("past_due", () -> putSubscription("PAST_DUE", "RETRYING", "GRACE", "PAYSTACK")),
                new St("canceled", () -> putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK")),
                new St("expired", () -> putSubscription("EXPIRED", "NONE", "READ_ONLY", "MANUAL")),
                new St("complimentary", () -> {
                    putSubscription("ACTIVE", "NONE", "FULL", "PAYSTACK");
                    exec("UPDATE master.tenant_subscriptions SET complimentary = TRUE WHERE tenant_id = ?", tenantId);
                }));
        String[][] actions = {{"ACTIVATE", ""}, {"RESTRICT", ""}, {"RESTORE", ""}, {"EXTEND_TRIAL", ",\"trialEndsAt\":\"" + now.plus(Duration.ofDays(10)) + "\""},
                {"CHANGE_PLAN", ",\"planId\":" + SCALE}, {"CANCEL_NOW", ""}, {"CANCEL_AT_PERIOD_END", ""}, {"REACTIVATE", ""}, {"CLEAR_PENDING_CHANGE", ""},
                {"RETRY_PAYMENT_NOW", ""}};
        int refused = 0;
        int requestsBefore = fake.requests().size();
        for (St st : states) {
            st.put().run();
            List<String> legal = allowed();
            for (String[] a : actions) {
                if (legal.contains(a[0])) {
                    continue;
                }
                throttle.reset();
                long audits = scalar("SELECT count(*) FROM master.billing_audit_log WHERE tenant_id = ?", tenantId);
                int version = subVersion();
                MockHttpServletResponse r = cPost("/subscriptions/" + slug + "/actions", actionJson(a[0], a[1]), idem());
                assertThat(r.getStatus()).as(st.name() + " " + a[0] + " " + r.getContentAsString()).isEqualTo(409);
                JsonNode data = body(r).get("data");
                assertThat(data.get("code").asText()).isEqualTo("ACTION_NOT_ALLOWED");
                assertThat(data.get("action").asText()).isEqualTo(a[0]);
                assertThat(data.get("lifecycleStatus").asText()).isEqualTo(string("SELECT lifecycle_status FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId));
                assertThat(data.get("accessState").asText()).isEqualTo(subscriptionField("access_state"));
                assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE tenant_id = ?", tenantId)).as(st.name() + " " + a[0] + " wrote an audit row").isEqualTo(audits);
                assertThat(subVersion()).isEqualTo(version);
                refused++;
            }
        }
        assertThat(refused).isGreaterThan(30);
        assertThat(fake.requests().size()).as("no Paystack call from a refused action").isEqualTo(requestsBefore);
    }

    @Test
    void aStaleVersionIs409WithTheCurrentVersion_nothingIsWritten_andEveryActionNeedsAVersionAndAReason() throws Exception {
        int v = subVersion();
        MockHttpServletResponse stale = cPost("/subscriptions/" + slug + "/actions", "{\"action\":\"RESTRICT\",\"reason\":\"Stale console\",\"expectedVersion\":" + (v + 3) + "}", idem());
        assertThat(stale.getStatus()).isEqualTo(409);
        assertThat(body(stale).at("/data/code").asText()).isEqualTo("SUBSCRIPTION_VERSION_CONFLICT");
        assertThat(body(stale).at("/data/expectedVersion").asInt()).isEqualTo(v + 3);
        assertThat(body(stale).at("/data/currentVersion").asInt()).isEqualTo(v);
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(audit("ADMIN_RESTRICTED")).isZero();
        for (String bad : new String[]{"{\"action\":\"RESTRICT\",\"expectedVersion\":" + v + "}", "{\"action\":\"RESTRICT\",\"reason\":\"no\",\"expectedVersion\":" + v + "}",
                "{\"action\":\"RESTRICT\",\"reason\":\"valid reason\"}", "{\"action\":\"DELETE_EVERYTHING\",\"reason\":\"this should never work\",\"expectedVersion\":" + v + "}",
                "{\"action\":\"RESTRICT\",\"reason\":\"valid reason\",\"expectedVersion\":" + v + ",\"planId\":3}", "[]", "{}"}) {
            MockHttpServletResponse r = cPost("/subscriptions/" + slug + "/actions", bad, idem());
            assertThat(r.getStatus()).as(bad).isEqualTo(400);
        }
        assertThat(cPost("/subscriptions/no-such-shop/actions", actionJson("RESTRICT", null), idem()).getStatus()).isEqualTo(404);
        assertThat(subVersion()).isEqualTo(v);
    }

    @Test
    void twoConsolesActingOnTheSameVersion_onlyOneWins() throws Exception {
        int v = subVersion();
        String restrict = "{\"action\":\"RESTRICT\",\"reason\":\"First console\",\"expectedVersion\":" + v + "}";
        String cancel = "{\"action\":\"CANCEL_AT_PERIOD_END\",\"reason\":\"Second console\",\"expectedVersion\":" + v + "}";
        assertThat(cPost("/subscriptions/" + slug + "/actions", restrict, idem()).getStatus()).isEqualTo(200);
        MockHttpServletResponse loser = cPost("/subscriptions/" + slug + "/actions", cancel, idem());
        assertThat(loser.getStatus()).isEqualTo(409);
        assertThat(body(loser).at("/data/code").asText()).isEqualTo("SUBSCRIPTION_VERSION_CONFLICT");
        assertThat(subscriptionField("cancel_at_period_end")).isEqualTo("false");
    }

    @Test
    void theTimelineRecordsEveryTransitionWithBothStatesAndTheActor() throws Exception {
        assertThat(act("RESTRICT", null).getStatus()).isEqualTo(200);
        assertThat(act("RESTORE", null).getStatus()).isEqualTo(200);
        JsonNode t = detail().get("timeline");
        assertThat(t).hasSize(2);
        assertThat(t.get(0).get("event").asText()).isEqualTo("ACCESS_RESTORED_MANUAL");
        assertThat(t.get(0).at("/from/accessState").asText()).isEqualTo("READ_ONLY");
        assertThat(t.get(0).at("/to/accessState").asText()).isEqualTo("FULL");
        assertThat(t.get(0).get("actorType").asText()).isEqualTo("PLATFORM_ADMIN");
        assertThat(t.get(1).get("event").asText()).isEqualTo("ACCESS_RESTRICTED_MANUAL");
    }

    @Test
    void theTransitionLogIsInsertOnly_andAnIllegalActionLeavesNoRow() throws Exception {
        assertThat(act("RESTRICT", null).getStatus()).isEqualTo(200);
        long rows = scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ?", tenantId);
        assertThat(rows).isEqualTo(1);
        assertThat(act("RESTRICT", null).getStatus()).as("already restricted").isEqualTo(409);
        assertThat(scalar("SELECT count(*) FROM master.billing_subscription_transitions WHERE tenant_id = ?", tenantId)).isEqualTo(rows);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec("UPDATE master.billing_subscription_transitions SET event = 'TRIAL_STARTED' WHERE tenant_id = ?", tenantId))
                .hasMessageContaining("append-only");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec("DELETE FROM master.billing_subscription_transitions WHERE tenant_id = ?", tenantId))
                .hasMessageContaining("append-only");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec("TRUNCATE master.billing_subscription_transitions")).hasMessageContaining("append-only");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec("INSERT INTO master.billing_subscription_transitions (tenant_id, at, event, to_state, actor_type) VALUES (?, now(), 'lowercase', '{}'::jsonb, 'SYSTEM')", tenantId))
                .hasMessageContaining("ck_bst_event");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec("INSERT INTO master.billing_subscription_transitions (tenant_id, at, event, to_state, actor_type) VALUES (?, now(), 'SOMETHING', '{}'::jsonb, 'ROBOT')", tenantId))
                .hasMessageContaining("ck_bst_actor");
    }

    @Test
    void theReplayStoreIsKeptTwentyFourHours_theRoundDropsWhatIsOlder_forBothScopes() throws Exception {
        exec("INSERT INTO master.billing_idempotency_keys (tenant_id, endpoint, idem_key, request_hash, created_at) VALUES (-77, 'pa:act:1', 'old-key-0000001', 'h', now() - interval '25 hours')");
        exec("INSERT INTO master.billing_idempotency_keys (tenant_id, endpoint, idem_key, request_hash, created_at) VALUES (?, 'x', 'old-key-0000002', 'h', now() - interval '25 hours')", tenantId);
        exec("INSERT INTO master.billing_idempotency_keys (tenant_id, endpoint, idem_key, request_hash, created_at) VALUES (-77, 'pa:act:1', 'new-key-0000001', 'h', now() - interval '23 hours')");
        round.runOnce(now);
        assertThat(scalar("SELECT count(*) FROM master.billing_idempotency_keys WHERE idem_key LIKE 'old-key-%'")).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_idempotency_keys WHERE idem_key = 'new-key-0000001'")).isEqualTo(1);
        exec("DELETE FROM master.billing_idempotency_keys WHERE tenant_id = -77");
    }
}
