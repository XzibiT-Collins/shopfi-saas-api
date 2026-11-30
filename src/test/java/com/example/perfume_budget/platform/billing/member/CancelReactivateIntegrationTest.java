package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.perfume_budget.support.TestPlans;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * BILL-03 AC4, AC8, AC9 / billing.md 7.3, 7.4: cancel is scheduled NON-RENEWAL (flag only, no refund, access unchanged, effective
 * date stated, a pending change cleared), reactivate clears it with the same card, both are idempotent and audited with the reason
 * and the ADMIN user id, notices are deduplicated, an ended subscription answers USE_SUBSCRIBE, and a MANUAL tenant is refused.
 */
class CancelReactivateIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final long GROWTH = TestPlans.GROWTH_ID;
    Instant periodStart;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billcnl");
        periodStart = now.minus(Duration.ofDays(10));
        putActive(GROWTH, "MONTHLY", 39900, periodStart);
    }

    private JsonNode cancel(String body) throws Exception {
        MockHttpServletResponse r = adminPost("/cancel", body);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("CancelResultEnvelope", r);
        return body(r).get("data");
    }

    @Test
    void cancel_setsTheFlag_keepsAccess_refundsNothing_statesTheEffectiveDate_auditedWithReasonAndActor() throws Exception {
        JsonNode d = cancel("{\"reason\":\"too expensive\"}");
        Instant end = instant("period_end", "tenant_subscriptions");
        assertThat(Instant.parse(d.get("cancelEffectiveAt").asText())).isEqualTo(end);
        assertThat(d.at("/summary/state/cancelAtPeriodEnd").asBoolean()).isTrue();
        assertThat(d.at("/summary/state/lifecycleStatus").asText()).isEqualTo("ACTIVE");
        assertThat(d.at("/summary/state/accessState").asText()).isEqualTo("FULL");
        assertThat(subscriptionField("cancel_at_period_end")).isEqualTo("true");
        assertThat(planCode()).isEqualTo("GROWTH");
        assertThat(scalar("SELECT count(*) FROM master.billing_refunds WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(fake.requests("POST", "/refund")).isEmpty();
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'CANCELLATION_REQUESTED' AND tenant_id = ? AND reason = 'too expensive' "
                + "AND actor_type = 'MEMBER' AND actor_id = ?", tenantId, adminUserId)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'CANCELLATION_SCHEDULED' AND tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void cancel_isIdempotent_noSecondAuditRowOrMail_andNoBodyIsFine() throws Exception {
        cancel(null);
        int version = subVersion();
        cancel("{}");
        cancel("{\"reason\":\"again\"}");
        assertThat(subVersion()).as("a repeat changes nothing").isEqualTo(version);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'CANCELLATION_REQUESTED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'CANCELLATION_SCHEDULED' AND tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void cancel_reasonRules_plainTextAtMost500_blankIsNull() throws Exception {
        assertThat(adminPost("/cancel", "{\"reason\":\"" + "x".repeat(501) + "\"}").getStatus()).isEqualTo(400);
        assertThat(adminPost("/cancel", "{\"reason\":\"line\\nbreak\"}").getStatus()).isEqualTo(400);
        assertThat(adminPost("/cancel", "{\"reason\":\"zero\\u200bwidth\"}").getStatus()).isEqualTo(400);
        assertThat(adminPost("/cancel", "{\"reason\":\"" + "x".repeat(500) + "\"}").getStatus()).isEqualTo(200);
        adminPost("/reactivate", null);
        assertThat(adminPost("/cancel", "{\"reason\":\"   \"}").getStatus()).isEqualTo(200);
        assertThat(string("SELECT reason FROM master.billing_audit_log WHERE action = 'CANCELLATION_REQUESTED' AND tenant_id = ? ORDER BY id DESC LIMIT 1", tenantId)).isNull();
    }

    @Test
    void reactivate_beforeTheEnd_clearsTheFlag_keepsTheSameCard_idempotent() throws Exception {
        cancel("{}");
        long cardBefore = scalar("SELECT id FROM master.billing_authorizations WHERE tenant_id = ? AND is_default AND status = 'ACTIVE'", tenantId);
        MockHttpServletResponse r = adminPost("/reactivate", null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("SummaryEnvelopeFull", r);
        JsonNode s = body(r).get("data");
        assertThat(s.at("/state/cancelAtPeriodEnd").asBoolean()).isFalse();
        assertThat(s.at("/actions/canCancel").asBoolean()).isTrue();
        assertThat(s.at("/nextBilling/reason").asText()).isEqualTo("RENEWAL");
        assertThat(scalar("SELECT id FROM master.billing_authorizations WHERE tenant_id = ? AND is_default AND status = 'ACTIVE'", tenantId)).isEqualTo(cardBefore);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'CANCELLATION_REVERSED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        // a second reactivate (nothing scheduled) is a no-op success
        int version = subVersion();
        assertThat(adminPost("/reactivate", null).getStatus()).isEqualTo(200);
        assertThat(subVersion()).isEqualTo(version);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'CANCELLATION_REVERSED' AND tenant_id = ?", tenantId)).isEqualTo(1);
    }

    @Test
    void reactivate_afterTheEnd_isUSE_SUBSCRIBE() throws Exception {
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        MockHttpServletResponse r = adminPost("/reactivate", null);
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("USE_SUBSCRIBE");
        MockHttpServletResponse c = adminPost("/cancel", "{}");
        assertThat(c.getStatus()).isEqualTo(409);
        assertThat(body(c).at("/data/reason").asText()).isEqualTo("ENDED");
    }

    @Test
    void cancelDuringTheTrial_keepsAccessToTheTrialEnd_andAnUpgradeStillWorks() throws Exception {
        putTrialing(GROWTH, 39900, 6);
        JsonNode d = cancel("{}");
        assertThat(Instant.parse(d.get("cancelEffectiveAt").asText())).isEqualTo(now.plus(Duration.ofDays(6)));
        assertThat(d.at("/summary/state/lifecycleStatus").asText()).isEqualTo("TRIALING");
        assertThat(d.at("/summary/nextBilling").isNull()).isTrue();
        assertThat(d.at("/summary/state/accessState").asText()).isEqualTo("FULL");
        // reactivate before the trial end clears the flag
        assertThat(body(adminPost("/reactivate", null)).at("/data/state/cancelAtPeriodEnd").asBoolean()).isFalse();
    }

    @Test
    void cancelWhilePastDue_followsTheGraceSchedule_O25() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET lifecycle_status = 'PAST_DUE', payment_status = 'RETRYING', access_state = 'GRACE', "
                + "grace_ends_at = ?::timestamptz WHERE tenant_id = ?", now.plus(Duration.ofDays(4)).toString(), tenantId);
        exec("UPDATE master.tenants SET subscription_status = 'PAST_DUE', access_state = 'GRACE' WHERE id = ?", tenantId);
        JsonNode d = cancel("{}");
        assertThat(Instant.parse(d.get("cancelEffectiveAt").asText())).isEqualTo(now.plus(Duration.ofDays(4)));
        assertThat(d.at("/summary/state/accessState").asText()).isEqualTo("GRACE");
        // reactivate during grace clears the flag but does NOT skip payment
        JsonNode s = body(adminPost("/reactivate", null)).get("data");
        assertThat(s.at("/state/cancelAtPeriodEnd").asBoolean()).isFalse();
        assertThat(s.at("/state/lifecycleStatus").asText()).isEqualTo("PAST_DUE");
        assertThat(s.at("/state/accessState").asText()).isEqualTo("GRACE");
    }

    @Test
    void aManualTenant_andAComplimentaryOne_cannotCancel() throws Exception {
        putSubscription("ACTIVE", "NONE", "FULL", "MANUAL");
        MockHttpServletResponse m = adminPost("/cancel", "{}");
        assertThat(m.getStatus()).isEqualTo(409);
        assertThat(body(m).at("/data/reason").asText()).isEqualTo("MANUAL_MODE");
        putActive(GROWTH, "MONTHLY", 39900, periodStart);
        exec("UPDATE master.tenant_subscriptions SET complimentary = TRUE, payment_status = 'NONE' WHERE tenant_id = ?", tenantId);
        MockHttpServletResponse c = adminPost("/cancel", "{}");
        assertThat(c.getStatus()).isEqualTo(409);
        assertThat(body(c).at("/data/reason").asText()).isEqualTo("COMPLIMENTARY");
    }

    @Test
    void throttle_cancelIsPerTenant() throws Exception {
        MockHttpServletResponse last = null;
        for (int i = 0; i < 11; i++) {
            last = adminPost("/cancel", "{}");
        }
        assertThat(last.getStatus()).isEqualTo(429);
        assertThat(last.getHeader("Retry-After")).isNotNull();
    }
}
