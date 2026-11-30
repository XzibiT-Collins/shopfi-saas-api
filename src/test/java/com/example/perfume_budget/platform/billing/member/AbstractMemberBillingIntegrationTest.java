package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.example.perfume_budget.platform.billing.AbstractCardIntegrationTest;
import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.support.TestPlans;
import com.example.perfume_budget.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Harness of the BILL-03 member billing HTTP tests: a billing tenant ({@code bill...}) with TEST keys, billing switched ON, a card on
 * file at the fake Paystack, a PAYSTACK subscription put in an exact state with SQL, and calls as the tenant ADMIN / FRONT_DESK /
 * CUSTOMER of that tenant through the real filter chain. The billing clock is moved to a fixed instant so periods are exact.
 */
public abstract class AbstractMemberBillingIntegrationTest extends AbstractCardIntegrationTest {

    protected static final String B = "/api/v1/admin/billing";
    private static final AtomicInteger USERS = new AtomicInteger();

    @Autowired protected MemberBillingThrottle memberThrottle;
    @Autowired protected PlanChangeService planChanges;

    protected TestTenant tenant;
    protected Cookie adminCookie2;
    protected long adminUserId;
    /** The fixed "now" of a test: the billing clock is moved here. */
    protected Instant now;

    /** Creates the tenant, stores keys, enables billing, parks the billing clock at {@link #now}, stores a SUCCESS card. */
    protected void setUpMember(String slug) throws Exception {
        setUpTenantAndKeys(slug);
        enableBilling();
        tenant = tenants.ensureTenant(slug);
        adminUserId = scalar("SELECT id FROM " + tenant.schemaName() + ".users WHERE email = ?", tenant.adminEmail());
        adminCookie2 = cookieFor(tenant.adminEmail(), "ADMIN", adminUserId);
        memberThrottle.reset();
        publicPlanCache.evict();
        // a fixed instant a few days into a month, whole seconds
        now = Instant.parse("2027-03-15T10:00:00Z");
        billingClock.moveTo(now);
        storeCard(tenantId, FakeCard.SUCCESS);
        exec("UPDATE master.tenants SET owner_email = ? WHERE id = ?", tenant.adminEmail(), tenantId);
    }

    @AfterEach
    void memberCleanup() {
        memberThrottle.reset();
        billingClock.reset();
        exec("DELETE FROM master.billing_change_previews WHERE tenant_id = ?", tenantId);
        exec("DELETE FROM master.billing_idempotency_keys WHERE tenant_id = ?", tenantId);
        exec("DELETE FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId);
        exec("DELETE FROM master.billing_card_checkouts WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET plan_id = ? WHERE id = ?", TestPlans.SCALE_ID, tenantId);
        // payments / audit are append only and are cleared by the billing harness (clearLedger) before the next test
    }

    protected Cookie cookieFor(String email, String role, long userId) {
        return new Cookie("accessToken", tenants.runAs(tenant, () -> jwtUtil.generateAccessToken(email, role, userId, "Billing Test")));
    }

    protected Cookie frontDeskCookie() {
        String email = "fd" + USERS.incrementAndGet() + "@" + tenant.slug() + ".test";
        long id = scalar("INSERT INTO " + tenant.schemaName() + ".users (full_name, email, password, roles, is_active, email_verified, created_at) "
                + "VALUES ('FD', ?, 'x', 'FRONT_DESK', true, true, now()) RETURNING id", email);
        return cookieFor(email, "FRONT_DESK", id);
    }

    protected Cookie customerCookie() {
        String email = "cu" + USERS.incrementAndGet() + "@" + tenant.slug() + ".test";
        long id = scalar("INSERT INTO " + tenant.schemaName() + ".users (full_name, email, password, roles, is_active, email_verified, created_at) "
                + "VALUES ('CU', ?, 'x', 'CUSTOMER', true, true, now()) RETURNING id", email);
        return cookieFor(email, "CUSTOMER", id);
    }

    // ------------------------------------------------------------------------------------------ requests

    protected MockHttpServletResponse as(Cookie who, MockHttpServletRequestBuilder b, String body, String idemKey) throws Exception {
        b.header("X-Tenant-ID", tenant.slug());
        if (who != null) {
            b.cookie(who);
        }
        if (idemKey != null) {
            b.header("Idempotency-Key", idemKey);
        }
        if (body != null) {
            b.contentType("application/json").content(body);
        }
        return call(b);
    }

    protected MockHttpServletResponse adminGet(String path) throws Exception {
        return as(adminCookie2, get(B + path), null, null);
    }

    protected MockHttpServletResponse adminPost(String path, String body) throws Exception {
        return as(adminCookie2, post(B + path), body, null);
    }

    protected MockHttpServletResponse adminPost(String path, String body, String idemKey) throws Exception {
        return as(adminCookie2, post(B + path), body, idemKey);
    }

    private static final com.example.perfume_budget.contract.BillingDocExamples DOCS = new com.example.perfume_budget.contract.BillingDocExamples();

    /** The live response validates against its definition in docs/api/billing.schema.json (the contract's shape, every key and type). */
    protected static void conforms(String definition, MockHttpServletResponse r) throws Exception {
        assertThat(DOCS.validate(definition, body(r))).as(definition + " violated by " + r.getContentAsString()).isEmpty();
    }

    protected JsonNode summary() throws Exception {
        MockHttpServletResponse r = adminGet("/summary");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("BillingSummaryEnvelope", r);
        return body(r).get("data");
    }

    protected JsonNode preview(long planId, String interval) throws Exception {
        MockHttpServletResponse r = adminPost("/changes/preview", "{\"planId\":" + planId + ",\"interval\":\"" + interval + "\"}");
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        conforms("ChangePreviewEnvelope", r);
        return body(r).get("data");
    }

    protected MockHttpServletResponse applyChange(String token, String idemKey) throws Exception {
        MockHttpServletResponse r = adminPost("/changes", "{\"previewToken\":\"" + token + "\"}", idemKey);
        if (r.getStatus() == 200 || r.getStatus() == 202) {
            conforms("ChangeResultEnvelope", r);
        }
        return r;
    }

    // ------------------------------------------------------------------------------------------ state

    /**
     * Puts the tenant on plan {@code planId}, ACTIVE / CURRENT / FULL, PAYSTACK mode in TEST, with the given interval, price lock and
     * the period {@code [periodStart, periodStart + 1 interval)}, {@code next_billing_at} = the period end.
     */
    protected void putActive(long planId, String interval, long lock, Instant periodStart) {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        Instant end = interval.equals("ANNUAL") ? periodStart.atZone(ZoneOffset.UTC).plusYears(1).toInstant()
                : periodStart.atZone(ZoneOffset.UTC).plusMonths(1).toInstant();
        exec("UPDATE master.tenant_subscriptions SET plan_id = ?, billing_interval = ?, locked_price_pesewas = ?, period_start = ?::timestamptz, "
                + "period_end = ?::timestamptz, next_billing_at = ?::timestamptz, trial_ends_at = NULL WHERE tenant_id = ?",
                planId, interval, lock, periodStart.toString(), end.toString(), end.toString(), tenantId);
        exec("UPDATE master.tenants SET plan_id = ?, trial_ends_at = NULL WHERE id = ?", planId, tenantId);
    }

    /** TRIALING / PAYSTACK, trial ends {@code days} from now on {@code planId}. */
    protected void putTrialing(long planId, long lock, int days) {
        putSubscription("TRIALING", "CURRENT", "FULL", "PAYSTACK");
        Instant ends = now.plus(days, ChronoUnit.DAYS);
        exec("UPDATE master.tenant_subscriptions SET plan_id = ?, billing_interval = 'MONTHLY', locked_price_pesewas = ?, trial_ends_at = ?::timestamptz, "
                + "next_billing_at = ?::timestamptz WHERE tenant_id = ?", planId, lock, ends.toString(), ends.toString(), tenantId);
        exec("UPDATE master.tenants SET plan_id = ?, trial_ends_at = ?::timestamptz WHERE id = ?", planId, ends.toString(), tenantId);
    }

    protected int subVersion() {
        return (int) scalar("SELECT version FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
    }

    protected String planCode() {
        return string("SELECT p.code FROM master.tenant_subscriptions s JOIN master.plans p ON p.id = s.plan_id WHERE s.tenant_id = ?", tenantId);
    }

    protected static String idem() {
        return "idem-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    protected Instant instant(String column, String table) {
        return Instant.parse(string("SELECT to_char(" + column + " AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master." + table
                + " WHERE tenant_id = ?", tenantId));
    }
}
