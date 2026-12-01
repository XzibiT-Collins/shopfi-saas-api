package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.state.BillingEvent;
import com.example.perfume_budget.platform.billing.state.BillingEventType;
import com.example.perfume_budget.platform.billing.state.BillingInterval;
import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.platform.billing.state.SubscriptionStateService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

/** Authorization of the three report routes, validation and bounds (billing.md 14.1), and the writer of the history. */
class ReportsEndpointIntegrationTest extends AbstractReportsIntegrationTest {

    @Autowired SubscriptionStateService stateService;

    private static MockHttpServletRequestBuilder req(String url) {
        return org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(url);
    }

    static final String R = "from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z&environment=LIVE";

    private List<MockHttpServletRequestBuilder> routes() {
        return List.of(req(BASE + "/summary?" + R), req(BASE + "/timeseries?metric=MRR&granularity=day&" + R), req(BASE + "/export.csv?" + R));
    }

    @Test
    void anonymous401_tenantTokens401_nonSuperAdmin403_superAdmin200() throws Exception {
        var a = tenants.ensureTenant("billrep-a");
        for (var b : routes()) {
            assertThat(call(b).getStatus()).as("anonymous " + b).isEqualTo(401);
        }
        for (String role : List.of("ADMIN", "CUSTOMER", "FRONT_DESK")) {
            String token = tenants.runAs(a, () -> jwtUtil.generateAccessToken(a.adminEmail(), role, 1L, "Someone"));
            for (var b : routes()) {
                assertThat(call(b.cookie(new Cookie("platformAccessToken", token)).header("Authorization", "Bearer " + token)).getStatus()).as(role + " " + b).isEqualTo(401);
            }
        }
        for (var b : routes()) {
            assertThat(call(b.with(user("someone").roles("ADMIN"))).getStatus()).as("non-SUPER_ADMIN " + b).isEqualTo(403);
        }
        for (var b : routes()) {
            assertThat(asAdmin(b, null).getStatus()).isEqualTo(200);
        }
    }

    private void bad(String path, String field) throws Exception {
        var r = asAdmin(req(BASE + path), null);
        assertThat(r.getStatus()).as(path).isEqualTo(400);
        assertThat(body(r).get("description").asText()).isEqualTo("Validation failed");
        assertThat(body(r).get("data").has(field)).as(path + " " + r.getContentAsString()).isTrue();
    }

    @Test
    void validation() throws Exception {
        bad("/summary", "from");
        bad("/summary?from=2026-12-01T00:00:00Z", "to");
        bad("/summary?from=yesterday&to=2027-01-01T00:00:00Z", "from");
        bad("/summary?from=2027-01-01T00:00:00Z&to=2026-12-01T00:00:00Z", "to");
        bad("/summary?from=2026-12-01T00:00:00Z&to=2026-12-01T00:00:00Z", "to");
        bad("/summary?from=2024-12-01T00:00:00Z&to=2026-12-02T00:00:00Z", "to");
        String noEnv = "from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z";
        bad("/summary?" + noEnv + "&environment=PROD", "environment");
        bad("/summary?" + noEnv + "&environment=live", "environment");
        bad("/summary?" + noEnv + "&environment=Test", "environment");
        bad("/summary?" + noEnv + "&interval=monthly", "interval");
        bad("/summary?" + R + "&planId=abc", "planId");
        bad("/summary?" + R + "&planId=0", "planId");
        bad("/summary?" + R + "&interval=WEEKLY", "interval");
        bad("/timeseries?granularity=day&" + R, "metric");
        bad("/timeseries?metric=MRR&" + R, "granularity");
        bad("/timeseries?metric=MRR&granularity=hour&" + R, "granularity");
        bad("/timeseries?metric=BOGUS&granularity=day&" + R, "metric");
        bad("/export.csv?from=x&to=y", "from");
        // BILL-07b AC2: years outside 1970..9999 are 400 on every route (five-digit years: ReportsPureTest, a '+' cannot be sent in this URL template)
        for (String route : new String[]{"/summary?", "/timeseries?metric=MRR&granularity=day&", "/export.csv?"}) {
            bad(route + "from=-0001-01-01T00:00:00Z&to=-0001-01-02T00:00:00Z", "from");
            bad(route + "from=-0001-01-01T00:00:00Z&to=-0001-01-02T00:00:00Z", "to");
            bad(route + "from=1969-12-31T00:00:00Z&to=1970-01-01T00:00:00Z", "from");
        }
        assertThat(asAdmin(req(BASE + "/summary?from=1970-01-01T00:00:00Z&to=1970-01-02T00:00:00Z"), null).getStatus()).as("the lower bound passes").isEqualTo(200);
        assertThat(asAdmin(req(BASE + "/summary?from=9999-12-30T00:00:00Z&to=9999-12-31T23:59:59Z"), null).getStatus()).as("the upper bound passes").isEqualTo(200);
        // point bounds inside a valid 24-month range: 93 day buckets, 105 week buckets (unaligned ends), 25 month buckets
        bad("/timeseries?metric=MRR&granularity=day&from=2026-01-01T00:00:00Z&to=2026-04-04T00:00:00Z", "granularity");
        bad("/timeseries?metric=MRR&granularity=week&from=2025-01-12T00:00:00Z&to=2027-01-11T00:00:00Z", "granularity");
        bad("/timeseries?metric=MRR&granularity=month&from=2025-01-15T00:00:00Z&to=2027-01-15T00:00:00Z", "granularity");
        // exactly 104 aligned weeks passes
        assertThat(asAdmin(req(BASE + "/timeseries?metric=MRR&granularity=week&from=2025-01-06T00:00:00Z&to=2027-01-04T00:00:00Z"), null).getStatus()).isEqualTo(200);
        // exactly at the bounds passes
        assertThat(asAdmin(req(BASE + "/timeseries?metric=MRR&granularity=day&from=2026-01-01T00:00:00Z&to=2026-04-03T00:00:00Z"), null).getStatus()).isEqualTo(200);
        assertThat(asAdmin(req(BASE + "/timeseries?metric=MRR&granularity=month&from=2025-01-01T00:00:00Z&to=2027-01-01T00:00:00Z"), null).getStatus()).isEqualTo(200);
        assertThat(asAdmin(req(BASE + "/summary?from=2025-01-01T00:00:00Z&to=2027-01-01T00:00:00Z"), null).getStatus()).isEqualTo(200);
    }

    @Autowired ReportsService reportsService;
    @Autowired javax.sql.DataSource dataSource;

    /**
     * BILL-07c AC3 (PR #87 L3, kills Q5; adopted from the reviewer's probe): the report statement timeout is transaction-local
     * ({@code set_config(..., true)}): after reports on every route, no pooled connection keeps it.
     */
    @Test
    void theReportTimeout_neverLeaksToThePool() throws Exception {
        String r = "from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z&environment=LIVE";
        reportsService.statementTimeoutMs(4321);
        try {
            for (String p : List.of("/summary?", "/timeseries?metric=MRR&granularity=day&", "/export.csv?")) {
                for (int i = 0; i < 3; i++) {
                    var res = asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(BASE + p + r), null);
                    assertThat(res.getStatus()).as(res.getContentAsString()).isEqualTo(200);
                }
            }
        } finally {
            reportsService.statementTimeoutMs(15000);
        }
        List<java.sql.Connection> held = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < 5; i++) {
                java.sql.Connection c = dataSource.getConnection();
                held.add(c);
                try (java.sql.ResultSet rs = c.createStatement().executeQuery("SHOW statement_timeout")) {
                    rs.next();
                    assertThat(rs.getString(1)).as("pooled connection " + i).isNotEqualTo("4321ms");
                }
            }
        } finally {
            for (java.sql.Connection c : held) {
                c.close();
            }
        }
    }

    /**
     * BILL-07b AC4: every report runs under {@code SET LOCAL statement_timeout} (configurable); a report that runs past it is a clean
     * {@code 503 REPORT_TIMEOUT} JSON answer on every route (the CSV too: nothing of the file was sent). A table locked by another session
     * makes the report wait until the timeout cancels it.
     */
    @Test
    void aReportPastTheStatementTimeout_is503ReportTimeout_onEveryRoute() throws Exception {
        assertThat(reportsService.statementTimeoutMs()).as("the configured default").isEqualTo(15000);
        try (java.sql.Connection lock = com.example.perfume_budget.support.PostgresTestDatabase.connect(); java.sql.Statement st = lock.createStatement()) {
            lock.setAutoCommit(false);
            // a safety net: without the timeout under test, the server drops this session (and its lock) after 10 s, so nothing hangs
            st.execute("SET idle_in_transaction_session_timeout = '10s'");
            st.execute("LOCK TABLE master.billing_payments, master.billing_subscription_history IN ACCESS EXCLUSIVE MODE");
            reportsService.statementTimeoutMs(300);
            try {
                for (var b : routes()) {
                    long t0 = System.nanoTime();
                    var r = asAdmin(b, null);
                    assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(503);
                    assertThat(body(r).at("/data/code").asText()).isEqualTo("REPORT_TIMEOUT");
                    assertThat(r.getContentType()).contains("json");
                    assertThat(r.getHeader("Content-Disposition")).isNull();
                    assertThat((System.nanoTime() - t0) / 1_000_000).as("cancelled by the timeout, not by the lock").isLessThan(10_000);
                }
            } finally {
                reportsService.statementTimeoutMs(15000);
                try {
                    lock.rollback();
                } catch (java.sql.SQLException dropped) {
                    // the safety net already ended the session
                }
            }
        }
        for (var b : routes()) {
            assertThat(asAdmin(b, null).getStatus()).as("no lock: 200 again").isEqualTo(200);
        }
    }

    @Test
    void multipleErrorsAreOneFieldMap() throws Exception {
        var r = asAdmin(req(BASE + "/summary?environment=X&interval=Y"), null);
        assertThat(body(r).get("data").size()).isEqualTo(4);
        // the contract's 400 example: a range error and a granularity error in the same map
        var t = asAdmin(req(BASE + "/timeseries?metric=MRR&granularity=hour&from=2024-01-01T00:00:00Z&to=2027-01-01T00:00:00Z"), null);
        assertThat(t.getStatus()).isEqualTo(400);
        assertThat(body(t).get("data").get("to").asText()).isEqualTo("range must not exceed 24 months");
        assertThat(body(t).get("data").get("granularity").asText()).isEqualTo("must be one of day, week, month");
        assertThat(body(t).get("data").size()).isEqualTo(2);
    }

    @Test
    void environmentDefaultsToTheActiveOne() throws Exception {
        payment(1, 1, "z", "TEST", "sub-t-1-tc-0-1", "TRIAL_CONVERSION", 1, "SUCCESS", 500, "2026-12-05T00:00:00Z", null, null);
        payment(2, 1, "z", "LIVE", "sub-l-1-rn-1-1", "RENEWAL", 1, "SUCCESS", 900, "2026-12-06T00:00:00Z", null, null);
        String active = string("SELECT active_environment FROM master.billing_settings");
        JsonNodeHolder h = new JsonNodeHolder(get("/summary?from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z"));
        assertThat(h.n.get("filters").get("environment").asText()).isEqualTo(active);
        assertThat(h.n.get("revenue").get("grossCollectedPesewas").asLong()).isEqualTo(active.equals("TEST") ? 500 : 900);
    }

    record JsonNodeHolder(com.fasterxml.jackson.databind.JsonNode n) {
    }

    @Test
    void csvCellsAreFormulaNeutralised_andAmountsStayIntegers() throws Exception {
        payment(1, 1, "=cmd|' /C calc'!A0", "LIVE", "sub-l-1-a", "RENEWAL", 1, "SUCCESS", 500, "2026-12-05T00:00:00Z", null, null);
        payment(2, 1, "-1+1", "LIVE", "sub-l-1-b", "RENEWAL", 1, "SUCCESS", 600, "2026-12-06T00:00:00Z", null, null);
        payment(3, 1, "@x,\"y\"", "LIVE", "sub-l-1-c", "RENEWAL", 1, "SUCCESS", 700, "2026-12-07T00:00:00Z", null, null);
        payment(4, 1, "+1", "LIVE", "sub-l-1-d", "RENEWAL", 1, "SUCCESS", 800, "2026-12-07T01:00:00Z", null, null);
        refund(1, 1, 1, "LIVE", 100, "COMPLETED", "2026-12-08T00:00:00Z");
        String csv = asAdmin(req(BASE + "/export.csv?" + R), null).getContentAsString();
        assertThat(csv).contains("PAYMENT,1,sub-l-1-a,'=cmd|' /C calc'!A0,STARTER,RENEWAL,500,GHS,2026-12-05T00:00:00Z");
        assertThat(csv).contains("PAYMENT,2,sub-l-1-b,'-1+1,STARTER,RENEWAL,600,");
        assertThat(csv).contains("PAYMENT,3,sub-l-1-c,\"'@x,\"\"y\"\"\",STARTER,RENEWAL,700,");
        assertThat(csv).contains("PAYMENT,4,sub-l-1-d,'+1,");
        assertThat(csv).contains("REFUND,1,sub-l-1-a,'=cmd|' /C calc'!A0,STARTER,RENEWAL,-100,GHS,");
        for (String line : csv.split("\r\n")) {
            assertThat(line.startsWith("=") || line.startsWith("+") || line.startsWith("-") || line.startsWith("@")).isFalse();
        }
    }

    @Test
    void theStateServiceWritesTheHistory_andMrrFollowsTheTransitions() throws Exception {
        tenants.ensureTenant("billrep-h");
        long id = scalar("SELECT id FROM master.tenants WHERE slug = 'billrep-h'");
        Instant t0 = Instant.parse("2026-12-01T00:00:00Z");
        stateService.startTrial(id, BillingEvent.of(BillingEventType.TRIAL_STARTED, t0).withPlan(2L, BillingInterval.MONTHLY)
                .withTrialEndsAt(t0.plusSeconds(86400 * 14)).withNextBillingAt(t0.plusSeconds(86400 * 14)).withLockedPrice(39900L).withEnvironment("LIVE"), BillingActor.SYSTEM);
        assertThat(scalar("SELECT count(*) FROM master.billing_subscription_history WHERE tenant_id = ?", id)).isEqualTo(1);
        assertThat(get("/summary?from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z&environment=LIVE").get("mrrPesewas").asLong()).isZero();
        Instant t1 = t0.plusSeconds(86400 * 14);
        stateService.submit(id, BillingEvent.of(BillingEventType.TRIAL_CHARGE_SUCCEEDED, t1).withPeriod(t1, t1.plusSeconds(86400 * 30)).withNextBillingAt(t1.plusSeconds(86400 * 30)), BillingActor.SYSTEM, null, null);
        assertThat(string("SELECT lifecycle_status FROM master.billing_subscription_history WHERE tenant_id = ? ORDER BY id DESC LIMIT 1", id)).isEqualTo("ACTIVE");
        assertThat(string("SELECT occurred_at::text FROM master.billing_subscription_history WHERE tenant_id = ? ORDER BY id DESC LIMIT 1", id)).startsWith("2026-12-15 00:00:00");
        var s = get("/summary?from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z&environment=LIVE");
        assertThat(s.get("mrrPesewas").asLong()).isEqualTo(39900);
        assertThat(s.get("activeSubscriptions").asLong()).isEqualTo(1);
        assertThat(get("/summary?from=2026-12-01T00:00:00Z&to=2026-12-10T00:00:00Z&environment=LIVE").get("mrrPesewas").asLong()).isZero();
        assertThat(get("/summary?from=2026-12-01T00:00:00Z&to=2027-01-01T00:00:00Z&environment=TEST").get("mrrPesewas").asLong()).isZero();
    }

    @Test
    void aLateDatedTransitionIsRecordedInTimeOrder_soAsAtNeverGoesNegative() throws Exception {
        var M = com.example.perfume_budget.platform.billing.state.BillingInterval.MONTHLY;
        var paystack = com.example.perfume_budget.platform.billing.state.BillingMode.PAYSTACK;
        var active = state(301, 1, M, com.example.perfume_budget.platform.billing.state.LifecycleStatus.ACTIVE,
                com.example.perfume_budget.platform.billing.state.PaymentStatus.CURRENT, paystack, false, "LIVE", 1000L, null);
        var ended = state(301, 1, M, com.example.perfume_budget.platform.billing.state.LifecycleStatus.CANCELED,
                com.example.perfume_budget.platform.billing.state.PaymentStatus.NONE, paystack, false, "LIVE", 1000L, null);
        hist(null, active, BillingEventType.TRIAL_CHARGE_SUCCEEDED, "2026-12-10T00:00:00Z");
        hist(active, ended, BillingEventType.CANCEL_EFFECTIVE, "2026-12-05T00:00:00Z"); // dated before the previous row
        assertThat(string("SELECT max(occurred_at)::text FROM master.billing_subscription_history WHERE tenant_id = 301")).startsWith("2026-12-10 00:00:00");
        assertThat(get("/summary?from=2026-12-01T00:00:00Z&to=2026-12-07T00:00:00Z&environment=LIVE").get("mrrPesewas").asLong()).isZero();
        assertThat(get("/summary?from=2026-12-01T00:00:00Z&to=2026-12-07T00:00:00Z&environment=LIVE").get("activeSubscriptions").asLong()).isZero();
        assertThat(get("/summary?from=2026-12-01T00:00:00Z&to=2026-12-20T00:00:00Z&environment=LIVE").get("mrrPesewas").asLong()).isZero();
    }

    @Test
    void theRealComplimentaryFlag_takesTheSubscriptionOutOfMrr_andBackWhenItEnds() throws Exception {
        tenants.ensureTenant("billrep-c");
        long id = scalar("SELECT id FROM master.tenants WHERE slug = 'billrep-c'");
        Instant t0 = Instant.parse("2026-12-01T00:00:00Z");
        Instant t1 = t0.plusSeconds(86400 * 14);
        stateService.startTrial(id, BillingEvent.of(BillingEventType.TRIAL_STARTED, t0).withPlan(2L, BillingInterval.MONTHLY)
                .withTrialEndsAt(t1).withNextBillingAt(t1).withLockedPrice(39900L).withEnvironment("LIVE"), BillingActor.SYSTEM);
        stateService.submit(id, BillingEvent.of(BillingEventType.TRIAL_CHARGE_SUCCEEDED, t1).withPeriod(t1, t1.plusSeconds(86400 * 30))
                .withNextBillingAt(t1.plusSeconds(86400 * 30)), BillingActor.SYSTEM, null, null);
        // BILL-06 grant (the event ComplimentaryService submits): SCALE, complimentary until a date
        Instant grant = Instant.parse("2026-12-20T00:00:00Z");
        int version = (int) scalar("SELECT version FROM master.tenant_subscriptions WHERE tenant_id = ?", id);
        stateService.submitChecked(id, version, BillingEvent.of(BillingEventType.COMPLIMENTARY_GRANTED, grant).withPlan(3L, BillingInterval.MONTHLY)
                .withLockedPrice(99900L).withComplimentaryUntil(Instant.parse("2027-01-10T00:00:00Z")), BillingActor.SYSTEM, null, "test", "COMPLIMENTARY_GRANTED");
        assertThat(string("SELECT complimentary::text FROM master.tenant_subscriptions WHERE tenant_id = ?", id)).isEqualTo("true");
        assertThat(get("/summary?from=2026-12-01T00:00:00Z&to=2026-12-19T00:00:00Z&environment=LIVE").get("mrrPesewas").asLong()).isEqualTo(39900);
        var during = get("/summary?from=2026-12-01T00:00:00Z&to=2026-12-25T00:00:00Z&environment=LIVE");
        assertThat(during.get("mrrPesewas").asLong()).as("complimentary is excluded from MRR").isZero();
        assertThat(during.get("activeSubscriptions").asLong()).isZero();
        // the end (with a card): the paid SCALE subscription counts again
        Instant end = Instant.parse("2027-01-10T00:00:00Z");
        version = (int) scalar("SELECT version FROM master.tenant_subscriptions WHERE tenant_id = ?", id);
        stateService.submitChecked(id, version, BillingEvent.of(BillingEventType.COMPLIMENTARY_ENDED, end).withHasCard(true).withAnchorAt(end),
                BillingActor.SYSTEM, null, "test", "COMPLIMENTARY_ENDED");
        assertThat(get("/summary?from=2026-12-01T00:00:00Z&to=2027-01-11T00:00:00Z&environment=LIVE").get("mrrPesewas").asLong()).isEqualTo(99900);
        // and the past stays as it was
        assertThat(get("/summary?from=2026-12-01T00:00:00Z&to=2026-12-25T00:00:00Z&environment=LIVE")).isEqualTo(during);
    }
}
