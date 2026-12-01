package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.AbstractBillingIntegrationTest;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.state.BillingMode;
import com.example.perfume_budget.platform.billing.state.LifecycleStatus;
import com.example.perfume_budget.platform.billing.state.PaymentStatus;
import com.example.perfume_budget.platform.billing.state.SubState;
import com.example.perfume_budget.platform.billing.state.SubscriptionHistoryWriter;
import com.example.perfume_budget.entitlement.AccessState;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/** Harness of the BILL-07 tests: direct ledger / history seeding (the ledger is the source of truth the reports are checked against). */
abstract class AbstractReportsIntegrationTest extends AbstractBillingIntegrationTest {

    static final String BASE = "/api/v1/platform/billing/reports";
    @Autowired protected SubscriptionHistoryWriter history;

    static void clearHistory() {
        try (java.sql.Connection c = com.example.perfume_budget.support.PostgresTestDatabase.connect(); java.sql.Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("ALTER TABLE master.billing_subscription_history DISABLE TRIGGER USER");
            s.execute("DELETE FROM master.billing_subscription_history");
            s.execute("DELETE FROM master.billing_report_first_payments"); // derived from the ledger, which the billing harness empties
            s.execute("ALTER TABLE master.billing_subscription_history ENABLE TRIGGER USER");
            c.commit();
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    @org.junit.jupiter.api.BeforeEach
    void cleanHistoryBefore() {
        clearHistory();
    }

    @org.junit.jupiter.api.AfterEach
    void cleanHistoryAfter() {
        clearHistory();
    }

    static Instant at(String s) {
        return Instant.parse(s);
    }

    static SubState state(long tenant, long plan, BillingInterval iv, LifecycleStatus l, PaymentStatus p, BillingMode m, boolean comp,
                          String env, Long locked, String trialEnds) {
        return new SubState(tenant, plan, iv, l, false, comp, null, p, l.ended() ? AccessState.READ_ONLY : AccessState.FULL, m, false, null, env, null, null,
                trialEnds == null ? null : at(trialEnds), locked, null, null, null, 0, null, null, null, null, null, List.of(), 0);
    }

    void hist(SubState before, SubState after, BillingEventType t, String when) {
        history.record(before, after, t, at(when));
    }

    long payment(long id, long tenant, String slug, String env, String ref, String purpose, long plan, String status, long amount, String paidAt, String createdAt, Long fees) {
        return payment(id, tenant, slug, env, ref, purpose, plan, status, amount, paidAt, createdAt, fees, "2026-01-01T00:00:00Z");
    }

    /** As above with the start of the billed period (a first charge bills the period that starts at the trial end). */
    long payment(long id, long tenant, String slug, String env, String ref, String purpose, long plan, String status, long amount, String paidAt, String createdAt, Long fees,
                 String periodStart) {
        String code = plan == 1 ? "STARTER" : plan == 2 ? "GROWTH" : "SCALE";
        String name = plan == 1 ? "Starter" : plan == 2 ? "Growth" : "Scale";
        boolean charge = purpose.equals("TRIAL_CONVERSION") || purpose.equals("RENEWAL") || purpose.equals("RETRY");
        exec("INSERT INTO master.billing_payments (id, tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, "
                + "attempt_no, customer_email, paid_at, created_at, fees_pesewas, plan_id, plan_code, plan_name, plan_interval, plan_price_pesewas, period_start, period_end) "
                + "VALUES (?,?,?,?,?,?,?,?,?,1,?,?::timestamptz,?::timestamptz,?,?,?,?, 'MONTHLY', ?, ?::timestamptz, ?::timestamptz)",
                id, tenant, slug, slug + "@x.test", env, ref, purpose, amount, status, slug + "@x.test", paidAt, createdAt != null ? createdAt : paidAt, fees,
                plan, code, name, amount, charge ? periodStart : null, charge ? java.time.Instant.parse(periodStart).plusSeconds(30L * 86400).toString() : null);
        return id;
    }

    void refund(long id, long paymentId, long tenant, String env, long amount, String status, String completedAt) {
        exec("INSERT INTO master.billing_refunds (id, tenant_id, payment_id, environment, refund_key, amount_pesewas, status, completed_at) VALUES (?,?,?,?,?,?,?,?::timestamptz)",
                id, tenant, paymentId, env, "rk-" + id, amount, status, completedAt);
    }

    /** The {@code data} node of a contract example block of billing.md. */
    static JsonNode example(String name) throws Exception {
        String md = Files.readString(Path.of("docs/api/billing.md"));
        int i = md.indexOf("<!-- example: " + name + " ");
        int s = md.indexOf("```json", i) + 7;
        int e = md.indexOf("```", s);
        return JSON.readTree(md.substring(s, e)).get("data");
    }

    JsonNode get(String path) throws Exception {
        var r = asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(BASE + path), null);
        org.assertj.core.api.Assertions.assertThat(r.getStatus()).as(path + " " + r.getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }
}
