package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.member.AbstractMemberBillingIntegrationTest;
import com.example.perfume_budget.support.TestPlans;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** Harness of the BILL-06 console tests: the member harness (tenant, card, billing ON, fixed billing clock) plus the SUPER_ADMIN console calls. */
abstract class AbstractConsoleIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final String C = "/api/v1/platform/billing";
    static final long STARTER = TestPlans.STARTER_ID;
    static final long GROWTH = TestPlans.GROWTH_ID;
    static final long SCALE = TestPlans.SCALE_ID;

    MockHttpServletResponse cGet(String path) throws Exception {
        return asAdmin(get(C + path), null);
    }

    MockHttpServletResponse cPost(String path, String json, String key) throws Exception {
        var b = post(C + path);
        if (key != null) {
            b = b.header("Idempotency-Key", key);
        }
        return asAdmin(b, json);
    }

    MockHttpServletResponse cDelete(String path, String json, String key) throws Exception {
        var b = delete(C + path);
        if (key != null) {
            b = b.header("Idempotency-Key", key);
        }
        return asAdmin(b, json);
    }

    /** {@code {"action":..., "reason":..., "expectedVersion": <current>, extra}}; {@code extra} starts with a comma when present. */
    String actionJson(String action, String extra) {
        return "{\"action\":\"" + action + "\",\"reason\":\"Console test: " + action.toLowerCase(java.util.Locale.ROOT) + "\",\"expectedVersion\":" + subVersion()
                + (extra == null ? "" : extra) + "}";
    }

    MockHttpServletResponse act(String action, String extra) throws Exception {
        return cPost("/subscriptions/" + slug + "/actions", actionJson(action, extra), idem());
    }

    JsonNode detail() throws Exception {
        MockHttpServletResponse r = cGet("/subscriptions/" + slug);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("SubscriptionDetailEnvelope", r);
        return body(r).get("data");
    }

    List<String> allowed() throws Exception {
        List<String> out = new ArrayList<>();
        detail().get("allowedActions").forEach(n -> out.add(n.asText()));
        return out;
    }

    long audit(String action) {
        return scalar("SELECT count(*) FROM master.billing_audit_log WHERE tenant_id = ? AND action = ?", tenantId, action);
    }

    /** The newest audit row of the action: actor type, id, e-mail and reason (the console writes the real SUPER_ADMIN). */
    java.util.Map<String, Object> lastAudit(String action) {
        return jdbcRow("SELECT actor_type, actor_id, actor_email, reason, reference, before_state::text AS before, after_state::text AS after FROM master.billing_audit_log "
                + "WHERE tenant_id = ? AND action = ? ORDER BY id DESC LIMIT 1", tenantId, action);
    }

    static java.util.Map<String, Object> jdbcRow(String sql, Object... args) {
        try (java.sql.Connection c = com.example.perfume_budget.support.PostgresTestDatabase.connect();
             java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
                if (rs.next()) {
                    for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                        m.put(rs.getMetaData().getColumnLabel(i), rs.getObject(i));
                    }
                }
                return m;
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A SUCCESS payment paid at {@code paidAt} (a SUCCESS row is terminal: its times are written with it, the period is the month before). */
    long successPayment(String reference, long amount, Instant paidAt) {
        return scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, "
                + "attempt_no, customer_email, period_start, period_end, paid_at, verified_at, created_at) VALUES (?,?,?, 'TEST', ?, 'RENEWAL', ?, 'SUCCESS', 1, ?, "
                + "?::timestamptz, ?::timestamptz, ?::timestamptz, ?::timestamptz, ?::timestamptz) RETURNING id", tenantId, slug, ownerEmail(), reference, amount,
                ownerEmail(), paidAt.minus(Duration.ofDays(30)).toString(), paidAt.toString(), paidAt.toString(), paidAt.toString(), paidAt.toString());
    }

    String adminEmail() {
        return admin.getEmail();
    }

    boolean readOnlyFlag() throws Exception {
        MockHttpServletResponse r = as(adminCookie2, get("/api/v1/admin/subscription"), null, null);
        assertThat(r.getStatus()).isEqualTo(200);
        return body(r).at("/data/readOnly").asBoolean();
    }
}
