package com.example.perfume_budget.platform.billing.ops;

import com.example.perfume_budget.platform.billing.AbstractLedgerIntegrationTest;
import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.recon.ReconciliationService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** AC9, AC7, contract 11.5 / 12.7 / 13: authorization of every new route, the audit endpoints, webhook events, findings and runs. */
class BillingOpsEndpointsIntegrationTest extends AbstractLedgerIntegrationTest {

    private static final String BASE = "/api/v1/platform/billing";
    @Autowired ReconciliationService reconciliation;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billops");
    }

    private List<MockHttpServletRequestBuilder> routes() {
        String json = "application/json";
        return List.of(get(BASE + "/audit"), get("/api/v1/platform/tenants/" + slug + "/billing-audit"), get(BASE + "/webhook-events"),
                post(BASE + "/webhook-events/1/retry"), get(BASE + "/reconciliation/findings"),
                post(BASE + "/reconciliation/findings/1/resolve").contentType(json).content("{\"reason\":\"checked in the dashboard\"}"),
                get(BASE + "/reconciliation/runs"), post(BASE + "/reconciliation/run").contentType(json).content("{}"));
    }

    @Test
    void everyRoute_anonymous401_tenantTokens401_nonSuperAdmin403_andNothingChanged() throws Exception {
        var a = tenants.ensureTenant("billops-a");
        long rows = scalar("SELECT count(*) FROM master.billing_audit_log");
        for (MockHttpServletRequestBuilder b : routes()) {
            assertThat(call(b).getStatus()).as("anonymous " + b).isEqualTo(401);
        }
        for (String role : List.of("ADMIN", "CUSTOMER", "FRONT_DESK")) {
            String token = tenants.runAs(a, () -> jwtUtil.generateAccessToken(a.adminEmail(), role, 1L, "Someone"));
            for (MockHttpServletRequestBuilder b : routes()) {
                assertThat(call(b.cookie(new Cookie("platformAccessToken", token)).header("Authorization", "Bearer " + token)).getStatus())
                        .as(role + " " + b).isEqualTo(401);
            }
        }
        for (MockHttpServletRequestBuilder b : routes()) {
            assertThat(call(b.with(user("someone").roles("ADMIN"))).getStatus()).as("non-SUPER_ADMIN " + b).isEqualTo(403);
        }
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log")).isEqualTo(rows);
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_runs")).isZero();
        assertThat(fake.requests()).as("no Paystack call without a SUPER_ADMIN").isEmpty();
    }

    @Test
    void auditEndpoint_pagesNewestFirst_filtersByTenantActionAndDate_andShowsBeforeAfter() throws Exception {
        exec("INSERT INTO master.billing_audit_log (actor_type, tenant_id, tenant_slug, action, reference, before_state, after_state) "
                + "VALUES ('SYSTEM', ?, ?, 'PAYMENT_FAILED', 'sub-t-1-rn-1-1', '{\"accessState\":\"FULL\"}'::jsonb, '{\"accessState\":\"GRACE\"}'::jsonb)", tenantId, slug);
        exec("INSERT INTO master.billing_audit_log (actor_type, tenant_id, tenant_slug, action) VALUES ('SYSTEM', ?, ?, 'GRACE_STARTED')", tenantId, slug);
        exec("INSERT INTO master.billing_audit_log (actor_type, tenant_id, tenant_slug, action) VALUES ('SYSTEM', 999999, 'other', 'GRACE_STARTED')");
        JsonNode all = body(asAdmin(get(BASE + "/audit"), null)).get("data");
        assertThat(all.get("totalElements").asLong()).isEqualTo(3);
        assertThat(all.get("items").get(0).get("action").asText()).isEqualTo("GRACE_STARTED");
        JsonNode mine = body(asAdmin(get(BASE + "/audit?tenant=" + slug + "&action=PAYMENT_FAILED"), null)).get("data");
        assertThat(mine.get("items")).hasSize(1);
        JsonNode row = mine.get("items").get(0);
        assertThat(row.get("before").get("accessState").asText()).isEqualTo("FULL");
        assertThat(row.get("after").get("accessState").asText()).isEqualTo("GRACE");
        assertThat(row.fieldNames()).toIterable().containsExactly("id", "occurredAt", "actorType", "actorId", "actorEmail", "tenantId", "tenantSlug",
                "action", "reference", "reason", "before", "after");
        assertThat(body(asAdmin(get("/api/v1/platform/tenants/" + slug + "/billing-audit"), null)).get("data").get("totalElements").asLong()).isEqualTo(2);
        assertThat(body(asAdmin(get(BASE + "/audit?from=2999-01-01T00:00:00Z"), null)).get("data").get("totalElements").asLong()).isZero();
        assertThat(asAdmin(get(BASE + "/audit?page=-1"), null).getStatus()).isEqualTo(400);
        assertThat(asAdmin(get(BASE + "/audit?size=0"), null).getStatus()).isEqualTo(400);
        assertThat(body(asAdmin(get(BASE + "/audit?size=1000"), null)).get("data").get("size").asInt()).isEqualTo(100);
    }

    @Test
    void webhookEvents_listNoPayload_andOnlyAFailedEventCanBeRetried() throws Exception {
        String bodyJson = chargeBody("charge.success", 7, "sub-t-1-tc-0-1", 100, "success");
        assertThat(signedHook(bodyJson).getStatus()).isEqualTo(200);
        JsonNode list = body(asAdmin(get(BASE + "/webhook-events?status=RECEIVED&environment=TEST"), null)).get("data");
        assertThat(list.get("items")).hasSize(1);
        JsonNode item = list.get("items").get(0);
        assertThat(item.fieldNames()).toIterable().containsExactly("id", "environment", "eventType", "status", "attempts", "failureClass",
                "reference", "dedupeKey", "receivedAt", "processedAt");
        assertThat(item.toString()).doesNotContain("amount").doesNotContain("payload");
        long id = item.get("id").asLong();
        var notRetryable = asAdmin(post(BASE + "/webhook-events/" + id + "/retry"), null);
        assertThat(notRetryable.getStatus()).isEqualTo(409);
        assertThat(body(notRetryable).get("data").get("code").asText()).isEqualTo("WEBHOOK_EVENT_NOT_RETRYABLE");
        exec("UPDATE master.billing_webhook_events SET status = 'FAILED', failure_class = 'POISON', attempts = 5");
        var retried = asAdmin(post(BASE + "/webhook-events/" + id + "/retry"), null);
        assertThat(retried.getStatus()).isEqualTo(202);
        assertThat(body(retried).get("data").get("status").asText()).isEqualTo("RECEIVED");
        assertThat(body(retried).get("data").get("attempts").asInt()).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'WEBHOOK_EVENT_RETRIED' AND actor_email = ?", admin.getEmail())).isEqualTo(1);
        assertThat(asAdmin(post(BASE + "/webhook-events/999999/retry"), null).getStatus()).isEqualTo(404);
    }

    @Test
    void findings_listFilter_andResolveNeedsAReason_isAuditedAndOnlyOnce() throws Exception {
        fake.seedTransaction("sub-t-" + tenantId + "-rn-5-1", 14900, ownerEmail(), "success");
        ReconciliationService.Run run = reconciliation.execute(reconciliation.start(BillingEnvironment.TEST, false, "MANUAL"));
        JsonNode open = body(asAdmin(get(BASE + "/reconciliation/findings?status=OPEN&type=MISSING_LOCAL&environment=TEST"), null)).get("data");
        assertThat(open.get("items")).hasSize(1);
        JsonNode f = open.get("items").get(0);
        // BILL-10 AC1: a finding raised by a reconciliation run carries that run's id (runId is set only for these)
        assertThat(f.get("runId").asLong()).isEqualTo(run.id());
        assertThat(f.get("local").isNull()).isTrue();
        assertThat(f.get("remote").get("amountPesewas").asLong()).isEqualTo(14900);
        long id = f.get("id").asLong();
        // PLAN-08e (review of PR #90): a side with an amount but no status says "unknown", never a null status (FindingSide.status)
        exec("UPDATE master.billing_reconciliation_findings SET remote_status = NULL WHERE id = ?", id);
        JsonNode remote = body(asAdmin(get(BASE + "/reconciliation/findings?status=OPEN"), null)).at("/data/items/0/remote");
        assertThat(remote.get("status").isTextual()).as(remote.toString()).isTrue();
        assertThat(remote.get("status").asText()).isEqualTo("unknown");
        assertThat(remote.get("amountPesewas").asLong()).isEqualTo(14900);
        exec("UPDATE master.billing_reconciliation_findings SET remote_status = 'success' WHERE id = ?", id);
        String url = BASE + "/reconciliation/findings/" + id + "/resolve";
        assertThat(asAdmin(post(url), "{\"reason\":\"ok\"}").getStatus()).as("too short").isEqualTo(400);
        assertThat(asAdmin(post(url), "{\"reason\":\"" + "x".repeat(501) + "\"}").getStatus()).isEqualTo(400);
        assertThat(asAdmin(post(url), "{\"reason\":\"line\\nbreak in the reason\"}").getStatus()).isEqualTo(400);
        assertThat(asAdmin(post(url), "{}").getStatus()).isEqualTo(400);
        var ok = asAdmin(post(url), "{\"reason\":\"Checked in the Paystack dashboard, charge belongs to another product\"}");
        assertThat(ok.getStatus()).isEqualTo(200);
        assertThat(body(ok).get("data").get("status").asText()).isEqualTo("RESOLVED");
        assertThat(body(ok).get("data").get("resolvedBy").asText()).isEqualTo(admin.getEmail());
        var again = asAdmin(post(url), "{\"reason\":\"Checked again by someone else\"}");
        assertThat(again.getStatus()).isEqualTo(409);
        assertThat(body(again).get("data").get("code").asText()).isEqualTo("FINDING_ALREADY_RESOLVED");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'RECONCILIATION_FINDING_RESOLVED' AND reason LIKE 'Checked in%'")).isEqualTo(1);
        // a resolved finding is not raised again for the same reference and state
        reconciliation.execute(reconciliation.start(BillingEnvironment.TEST, false, "MANUAL"));
        assertThat(scalar("SELECT count(*) FROM master.billing_reconciliation_findings")).isEqualTo(1);
        assertThat(asAdmin(post(BASE + "/reconciliation/findings/999999/resolve"), "{\"reason\":\"does not exist here\"}").getStatus()).isEqualTo(404);
    }

    @Test
    void manualRun_is202Running_thenOneAtATime409_andRunsListOpenFindings() throws Exception {
        assertThat(asAdmin(post(BASE + "/reconciliation/run"), "{\"environment\":\"STAGING\"}").getStatus()).isEqualTo(400);
        assertThat(asAdmin(post(BASE + "/reconciliation/run"), "{\"full\":\"yes\"}").getStatus()).isEqualTo(400);
        throttle.reset(); // the two 400s above counted against the per-admin throttle (it runs before the body is processed)
        // hold the slot with a registered run so the answer is deterministic
        var held = reconciliation.start(BillingEnvironment.TEST, false, "SCHEDULE");
        MockHttpServletResponse busy = asAdmin(post(BASE + "/reconciliation/run"), "{\"environment\":\"TEST\"}");
        assertThat(busy.getStatus()).isEqualTo(409);
        assertThat(body(busy).get("data").get("code").asText()).isEqualTo("RECONCILIATION_IN_PROGRESS");
        reconciliation.execute(held);
        throttle.reset();
        MockHttpServletResponse started = asAdmin(post(BASE + "/reconciliation/run"), "{\"environment\":\"TEST\",\"full\":false}");
        assertThat(started.getStatus()).isEqualTo(202);
        JsonNode run = body(started).get("data");
        assertThat(run.fieldNames()).toIterable().containsExactly("id", "kind", "environment", "trigger", "startedAt", "finishedAt", "status", "checked", "healed", "findings");
        assertThat(run.get("trigger").asText()).isEqualTo("MANUAL");
        // wait for the background run to finish, then it is listed
        for (int i = 0; i < 100 && scalar("SELECT count(*) FROM master.billing_reconciliation_runs WHERE status = 'RUNNING'") > 0; i++) {
            Thread.sleep(100);
        }
        JsonNode runs = body(asAdmin(get(BASE + "/reconciliation/runs"), null)).get("data");
        assertThat(runs.get("runs").size()).isGreaterThanOrEqualTo(2);
        assertThat(runs.has("openFindings")).isTrue();
    }

    @Test
    void theManualRun_isThrottledTwoPerWindow() throws Exception {
        throttle.reset();
        assertThat(asAdmin(post(BASE + "/reconciliation/run"), "{\"environment\":\"TEST\"}").getStatus()).isEqualTo(202);
        for (int i = 0; i < 100 && scalar("SELECT count(*) FROM master.billing_reconciliation_runs WHERE status = 'RUNNING'") > 0; i++) {
            Thread.sleep(100);
        }
        assertThat(asAdmin(post(BASE + "/reconciliation/run"), "{\"environment\":\"TEST\"}").getStatus()).isEqualTo(202);
        for (int i = 0; i < 100 && scalar("SELECT count(*) FROM master.billing_reconciliation_runs WHERE status = 'RUNNING'") > 0; i++) {
            Thread.sleep(100);
        }
        MockHttpServletResponse third = asAdmin(post(BASE + "/reconciliation/run"), "{\"environment\":\"TEST\"}");
        assertThat(third.getStatus()).isEqualTo(429);
        assertThat(third.getHeader("Retry-After")).isNotNull();
    }
}
