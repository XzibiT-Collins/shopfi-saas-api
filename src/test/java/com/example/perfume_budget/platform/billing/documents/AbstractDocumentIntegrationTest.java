package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.platform.billing.AbstractLedgerIntegrationTest;
import com.example.perfume_budget.support.TestTenant;
import jakarta.servlet.http.Cookie;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

/**
 * Harness of the BILL-05 tests: payments in an exact state, the issuer driven by hand (inside a transaction, as the event listener runs
 * it), ADMIN and FRONT_DESK cookies of a tenant, and a second tenant for the cross-tenant attempts. The billing clock is fixed in
 * December 2026 so the numbers of the contract story (SUB-2026-000001) are reproducible.
 */
public abstract class AbstractDocumentIntegrationTest extends AbstractLedgerIntegrationTest {

    protected static final String MEMBER = "/api/v1/admin/billing";
    protected static final String PLATFORM = "/api/v1/platform/billing";

    @Autowired protected DocumentIssuer issuer;
    @Autowired protected PlatformTransactionManager txm;
    @Autowired protected BillingDocumentNumbers numbers;

    protected <T> T tx(Supplier<T> work) {
        return new TransactionTemplate(txm).execute(s -> work.get());
    }

    private java.time.Clock originalBase;

    /** Freezes the billing clock at {@code instant} (a moving offset would make issue seconds drift between runs). */
    protected void clockAt(String instant) {
        if (originalBase == null) {
            originalBase = (java.time.Clock) org.springframework.test.util.ReflectionTestUtils.getField(billingClock, "base");
        }
        org.springframework.test.util.ReflectionTestUtils.setField(billingClock, "base", java.time.Clock.fixed(Instant.parse(instant), java.time.ZoneOffset.UTC));
    }

    @org.junit.jupiter.api.AfterEach
    void restoreBillingClock() {
        if (originalBase != null) {
            org.springframework.test.util.ReflectionTestUtils.setField(billingClock, "base", originalBase);
            originalBase = null;
        }
    }

    /** A SUCCESS payment of this test's tenant (inserted as SUCCESS directly; the ledger apply path is covered elsewhere). */
    protected long successPayment(String reference, String purpose, long amount) {
        return payment(tenantId, slug, ownerEmail(), reference, purpose, amount, "SUCCESS", "2027-01-01T00:00:00Z", "2027-02-01T00:00:00Z");
    }

    protected long payment(long tid, String tenantSlug, String owner, String reference, String purpose, long amount, String status, String from, String to) {
        boolean charge = purpose.equals("TRIAL_CONVERSION") || purpose.equals("RENEWAL") || purpose.equals("RETRY");
        String f = from == null && charge ? "2027-01-01T00:00:00Z" : from;
        String t = to == null && charge ? "2027-02-01T00:00:00Z" : to;
        return scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, "
                + "amount_pesewas, status, attempt_no, customer_email, period_start, period_end, paid_at) VALUES (?,?,?, 'TEST', ?,?,?,?, 1, ?, ?::timestamptz, ?::timestamptz, "
                + "CASE WHEN ? = 'SUCCESS' THEN now() END) RETURNING id", tid, tenantSlug, owner, reference, purpose, amount, status, owner, f, t, status);
    }

    protected List<Long> issue(long paymentId) {
        return tx(() -> issuer.issueForPayment(paymentId));
    }

    protected long documents(String where, Object... args) {
        return scalar("SELECT count(*) FROM master.billing_documents WHERE " + where, args);
    }

    protected String numberOf(long paymentId, String type) {
        return string("SELECT number FROM master.billing_documents WHERE payment_id = ? AND type = ?", paymentId, type);
    }

    protected long documentId(long paymentId, String type) {
        return scalar("SELECT id FROM master.billing_documents WHERE payment_id = ? AND type = ?", paymentId, type);
    }

    // ------------------------------------------------------------------------------------------ tenant users

    protected Cookie cookie(TestTenant t, String email, String role, long userId) {
        return new Cookie("accessToken", tenants.runAs(t, () -> jwtUtil.generateAccessToken(email, role, userId, "Doc Test")));
    }

    protected Cookie adminCookie(TestTenant t) {
        long id = scalar("SELECT id FROM " + t.schemaName() + ".users WHERE email = ?", t.adminEmail());
        return cookie(t, t.adminEmail(), "ADMIN", id);
    }

    protected Cookie userCookie(TestTenant t, String role) {
        String email = "doc-" + role.toLowerCase() + "-" + SEQ.incrementAndGet() + "@" + t.slug() + ".test";
        long id = scalar("INSERT INTO " + t.schemaName() + ".users (full_name, email, password, roles, is_active, email_verified, created_at) "
                + "VALUES ('Doc Test', ?, 'x', ?, true, true, now()) RETURNING id", email, role);
        return cookie(t, email, role, id);
    }

    /** A request to a tenant route as {@code who} (null = anonymous) on the tenant's own host header. */
    protected MockHttpServletResponse as(TestTenant t, Cookie who, MockHttpServletRequestBuilder b) throws Exception {
        b.header("X-Tenant-ID", t.slug());
        if (who != null) {
            b.cookie(who);
        }
        return call(b);
    }

    /** A tenant with one successful payment and its invoice and receipt, for the endpoint tests. */
    protected record Seed(TestTenant t, long tenantId, String slug, String owner, long paymentId, long invoiceId, long receiptId) {
    }

    protected Seed seed(String tenantSlug, long amount) {
        TestTenant t = tenants.ensureTenant(tenantSlug);
        long tid = tenantIdOf(tenantSlug);
        String owner = string("SELECT owner_email FROM master.tenants WHERE id = ?", tid);
        long p = payment(tid, tenantSlug, owner, "sub-t-" + tid + "-tc-0-1", "TRIAL_CONVERSION", amount, "SUCCESS", null, null);
        tx(() -> issuer.issueForPayment(p));
        return new Seed(t, tid, tenantSlug, owner, p, documentId(p, "INVOICE"), documentId(p, "RECEIPT"));
    }

    protected long tenantIdOf(String tenantSlug) {
        return scalar("SELECT id FROM master.tenants WHERE slug = ?", tenantSlug);
    }
}
