package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.webhook.WebhookEventWorker;
import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.webhook.WebhookSignature;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Harness of the BILL-01b tests: a tenant per test class prefix ({@code bill...}), TEST credentials stored and accepted by the fake,
 * helpers to put a subscription row and payments in an exact state, a signed webhook POST and the worker driven by hand
 * (the timer is off in the test profile).
 */
public abstract class AbstractLedgerIntegrationTest extends AbstractBillingIntegrationTest {

    protected static final String HOOK_TEST = "/api/v1/platform/billing/webhooks/paystack/test";
    protected static final String HOOK_LIVE = "/api/v1/platform/billing/webhooks/paystack/live";
    protected static final String OWNER_EMAIL_SUFFIX = "@billing.test";

    @Autowired protected WebhookEventWorker worker;

    protected long tenantId;
    protected String slug;

    /** Creates (or reuses) the tenant and stores TEST credentials the fake accepts. */
    protected void setUpTenantAndKeys(String tenantSlug) throws Exception {
        slug = tenantSlug;
        tenants.ensureTenant(tenantSlug);
        tenantId = scalar("SELECT id FROM master.tenants WHERE slug = ?", tenantSlug);
        fake.acceptSecret(TEST_SK);
        org.assertj.core.api.Assertions.assertThat(putCredentials("test", TEST_PK, TEST_SK).getStatus()).isEqualTo(200);
    }

    protected String ownerEmail() {
        return string("SELECT owner_email FROM master.tenants WHERE id = ?", tenantId);
    }

    protected String ref(String kind, int n, int attempt) {
        return "sub-t-" + tenantId + "-" + kind + "-" + n + "-" + attempt;
    }

    /** Replaces the tenant's subscription row (and the tenants projection) with exactly this state, MANUAL or PAYSTACK. */
    protected void putSubscription(String lifecycle, String payment, String access, String mode) {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        long planId = scalar("SELECT plan_id FROM master.tenants WHERE id = ?", tenantId);
        exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, lifecycle_status, payment_status, access_state, billing_mode, environment) "
                + "VALUES (?,?,?,?,?,?,'TEST')", tenantId, planId, lifecycle, payment, access, mode);
        exec("UPDATE master.tenants SET subscription_status = ?, access_state = ?, billing_managed = ? WHERE id = ?",
                lifecycle.equals("EXPIRED") ? "CANCELED" : lifecycle, access, mode.equals("PAYSTACK"), tenantId);
    }

    protected String subscriptionField(String column) {
        return string("SELECT " + column + "::text FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
    }

    /** A charge kind always carries the period it pays (a CHECK); the default is one month starting 2027-01-01. */
    protected long insertPayment(String reference, String purpose, long amount, String status, int attemptNo) {
        boolean charge = purpose.equals("TRIAL_CONVERSION") || purpose.equals("RENEWAL") || purpose.equals("RETRY");
        return insertPayment(reference, purpose, amount, status, attemptNo, charge ? "2027-01-01T00:00:00Z" : null, charge ? "2027-02-01T00:00:00Z" : null);
    }

    protected long insertPayment(String reference, String purpose, long amount, String status, int attemptNo, String periodStart, String periodEnd) {
        return scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, "
                + "amount_pesewas, status, attempt_no, customer_email, period_start, period_end) VALUES (?,?,?, 'TEST', ?,?,?,?,?,?, ?::timestamptz, ?::timestamptz) RETURNING id",
                tenantId, slug, ownerEmail(), reference, purpose, amount, status, attemptNo, ownerEmail(), periodStart, periodEnd);
    }

    protected String paymentStatus(String reference) {
        return string("SELECT status FROM master.billing_payments WHERE environment = 'TEST' AND reference = ?", reference);
    }

    protected static String chargeBody(String event, long id, String reference, long amount, String status) {
        return "{\"event\":\"" + event + "\",\"data\":{\"id\":" + id + ",\"domain\":\"test\",\"status\":\"" + status + "\",\"reference\":\""
                + reference + "\",\"amount\":" + amount + ",\"currency\":\"GHS\"}}";
    }

    protected static String sign(String secret, String body) {
        return HexFormat.of().formatHex(WebhookSignature.hmac(secret, body.getBytes(StandardCharsets.UTF_8)));
    }

    /** A header-less server POST: no Origin, no cookie, no tenant host. */
    protected MockHttpServletResponse hook(String path, String body, String signature) throws Exception {
        var b = post(path).contentType("application/json").content(body.getBytes(StandardCharsets.UTF_8));
        if (signature != null) {
            b = b.header("x-paystack-signature", signature);
        }
        return call(b);
    }

    protected MockHttpServletResponse signedHook(String body) throws Exception {
        return hook(HOOK_TEST, body, sign(TEST_SK, body));
    }

    protected long eventsWithStatus(String status) {
        return scalar("SELECT count(*) FROM master.billing_webhook_events WHERE status = ?", status);
    }

    /** Runs the worker until nothing is due (bounded). */
    protected void drainWorker() {
        for (int i = 0; i < 20; i++) {
            if (worker.round() == 0) {
                return;
            }
        }
    }

    /** A card that exists at the fake (for tests that charge through it). */
    protected String mintCard(String email) {
        return fake.mintAuthorization(FakeCard.SUCCESS, email);
    }

    @BeforeEach
    void ledgerReset() {
        // AbstractBillingIntegrationTest.resetBilling already ran (superclass @BeforeEach first)
    }
}
