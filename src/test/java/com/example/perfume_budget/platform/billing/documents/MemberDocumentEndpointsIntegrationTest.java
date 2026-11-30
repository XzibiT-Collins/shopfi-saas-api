package com.example.perfume_budget.platform.billing.documents;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * BILL-05 AC5 (member endpoints, ADMIN only), billing.md 9.7, 9.8, 10.4, 17.1, 21 items 5 and 25: authorization on every route, the tenant
 * only from the TenantContext, a foreign id is a 404 identical to a missing one, the PDF headers, the history shape, paging, resend and its
 * throttle, and "never gated": every route answers while the tenant is READ_ONLY.
 */
class MemberDocumentEndpointsIntegrationTest extends AbstractDocumentIntegrationTest {

    private Seed a;
    private Seed b;
    private Cookie adminA;
    private Cookie adminB;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billdocm");
        clockAt("2026-12-01T10:00:00Z");
        a = seed("billdocm", 39900);
        b = seed("billdocn", 14900);
        adminA = adminCookie(a.t());
        adminB = adminCookie(b.t());
    }

    private List<String> routes(long docId, long payId) {
        return List.of("GET " + MEMBER + "/payments", "GET " + MEMBER + "/payments/" + payId, "GET " + MEMBER + "/documents",
                "GET " + MEMBER + "/documents/" + docId, "GET " + MEMBER + "/documents/" + docId + "/pdf", "POST " + MEMBER + "/documents/" + docId + "/resend");
    }

    private MockHttpServletResponse hit(Seed t, Cookie who, String route) throws Exception {
        String[] p = route.split(" ");
        return as(t.t(), who, p[0].equals("GET") ? get(p[1]) : post(p[1]));
    }

    // ------------------------------------------------------------------------------------------ authorization

    @Test
    void everyRoute_anonymous401_frontDesk403_customer403_admin2xx() throws Exception {
        Cookie frontDesk = userCookie(a.t(), "FRONT_DESK");
        Cookie customer = userCookie(a.t(), "CUSTOMER");
        for (String route : routes(a.invoiceId(), a.paymentId())) {
            assertThat(hit(a, null, route).getStatus()).as("anonymous " + route).isEqualTo(401);
            assertThat(hit(a, frontDesk, route).getStatus()).as("front desk " + route).isEqualTo(403);
            assertThat(hit(a, customer, route).getStatus()).as("customer " + route).isEqualTo(403);
            assertThat(hit(a, adminA, route).getStatus()).as("admin " + route).isIn(200, 202);
        }
    }

    @Test
    void anAdminTokenOfAnotherTenant_isNeverAccepted_onThisTenantsHost() throws Exception {
        for (String route : routes(a.invoiceId(), a.paymentId())) {
            int status = hit(a, adminB, route).getStatus();
            assertThat(status).as(route).isIn(401, 403);
        }
    }

    @Test
    void aPlatformTokenIsNotATenantToken() throws Exception {
        for (String route : routes(a.invoiceId(), a.paymentId())) {
            String[] p = route.split(" ");
            var req = p[0].equals("GET") ? get(p[1]) : post(p[1]);
            req.header("X-Tenant-ID", a.slug()).cookie(adminCookie);
            assertThat(call(req).getStatus()).as(route).isIn(401, 403);
        }
    }

    // ------------------------------------------------------------------------------------------ IDOR

    @Test
    void anotherTenantsDocumentAndPaymentIds_are404_identicalToAMissingOne_onEveryRoute() throws Exception {
        List<long[]> foreign = List.of(new long[]{b.invoiceId(), b.paymentId()}, new long[]{b.receiptId(), b.paymentId()});
        long missing = 987_654_321L;
        for (long[] f : foreign) {
            for (String suffix : List.of("/documents/" + f[0], "/documents/" + f[0] + "/pdf")) {
                MockHttpServletResponse r = as(a.t(), adminA, get(MEMBER + suffix));
                MockHttpServletResponse m = as(a.t(), adminA, get(MEMBER + suffix.replace(Long.toString(f[0]), Long.toString(missing))));
                assertThat(r.getStatus()).as(suffix).isEqualTo(404);
                assertThat(body(r)).as(suffix).isEqualTo(body(m));
            }
            MockHttpServletResponse resend = as(a.t(), adminA, post(MEMBER + "/documents/" + f[0] + "/resend"));
            assertThat(resend.getStatus()).isEqualTo(404);
            assertThat(body(resend)).isEqualTo(body(as(a.t(), adminA, post(MEMBER + "/documents/" + missing + "/resend"))));
            MockHttpServletResponse pay = as(a.t(), adminA, get(MEMBER + "/payments/" + f[1]));
            assertThat(pay.getStatus()).isEqualTo(404);
            assertThat(body(pay)).isEqualTo(body(as(a.t(), adminA, get(MEMBER + "/payments/" + missing))));
        }
        // nothing was queued for the foreign document, and the foreign tenant sees its own
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE dedupe_key LIKE 'invoice-available:%:resend:%'")).isZero();
        assertThat(as(b.t(), adminB, get(MEMBER + "/documents/" + b.invoiceId())).getStatus()).isEqualTo(200);
    }

    @Test
    void theListsContainOnlyTheCallersTenant_theTenantIsNeverAParameter() throws Exception {
        JsonNode docs = body(as(a.t(), adminA, get(MEMBER + "/documents?tenant=billdocn&tenantId=" + b.tenantId() + "&size=100"))).get("data");
        assertThat(docs.get("totalElements").asInt()).isEqualTo(2);
        for (JsonNode d : docs.get("items")) {
            assertThat(d.get("member").get("shopName").asText()).isEqualTo("billdocm");
            assertThat(d.get("paymentId").asLong()).isEqualTo(a.paymentId());
        }
        JsonNode pays = body(as(a.t(), adminA, get(MEMBER + "/payments?tenant=billdocn"))).get("data");
        assertThat(pays.get("totalElements").asInt()).isEqualTo(1);
        assertThat(pays.get("items").get(0).get("id").asLong()).isEqualTo(a.paymentId());
    }

    // ------------------------------------------------------------------------------------------ the PDF

    @Test
    void thePdf_hasTheContractHeaders_aSanitisedFileName_andTheNumberAndTotalInItsText() throws Exception {
        MockHttpServletResponse r = as(a.t(), adminA, get(MEMBER + "/documents/" + a.invoiceId() + "/pdf"));
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getHeader("Content-Type")).isEqualTo("application/pdf");
        assertThat(r.getHeader("Content-Disposition")).isEqualTo("attachment; filename=\"SUB-2026-000001.pdf\"");
        assertThat(r.getHeader("Cache-Control")).isEqualTo("private, no-store");
        assertThat(r.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        byte[] pdf = r.getContentAsByteArray();
        assertThat(new String(pdf, 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
        try (var d = Loader.loadPDF(pdf)) {
            String t = new PDFTextStripper().getText(d).replaceAll("\\s+", " ");
            assertThat(t).contains("INVOICE").contains("SUB-2026-000001").contains("GHS 399.00").contains("1 Jan 2027 to 1 Feb 2027")
                    .contains(string("SELECT reference FROM master.billing_payments WHERE id = ?", a.paymentId())).contains("billdocm");
        }
        // the receipt is a different document
        MockHttpServletResponse rec = as(a.t(), adminA, get(MEMBER + "/documents/" + a.receiptId() + "/pdf"));
        assertThat(rec.getHeader("Content-Disposition")).isEqualTo("attachment; filename=\"REC-2026-000001.pdf\"");
        try (var d = Loader.loadPDF(rec.getContentAsByteArray())) {
            assertThat(new PDFTextStripper().getText(d)).contains("RECEIPT").contains("PAID");
        }
        assertThat(rec.getContentAsByteArray()).isNotEqualTo(pdf);
    }

    @Test
    void aHostileNumberFormat_neverReachesTheContentDispositionHeader() throws Exception {
        exec("UPDATE master.billing_settings SET invoice_number_format = '../../{NNNNNN}', receipt_number_format = '{NNNNNN}{NNNNNN}.{YYYY}{YYYY}'");
        long p = payment(a.tenantId(), a.slug(), a.owner(), "sub-t-" + a.tenantId() + "-rn-1-1", "RENEWAL", 5000, "SUCCESS", null, null);
        issue(p);
        for (String type : List.of("INVOICE", "RECEIPT")) {
            MockHttpServletResponse r = as(a.t(), adminA, get(MEMBER + "/documents/" + documentId(p, type) + "/pdf"));
            assertThat(r.getStatus()).isEqualTo(200);
            assertThat(r.getHeader("Content-Disposition")).matches("attachment; filename=\"[A-Za-z0-9._-]+\\.pdf\"").doesNotContain("..", "/");
        }
        assertThat(as(a.t(), adminA, get(MEMBER + "/documents/" + documentId(p, "INVOICE") + "/pdf")).getHeader("Content-Disposition"))
                .isEqualTo("attachment; filename=\"____000003.pdf\"");
    }

    @Test
    void theJsonDetail_isTheContractShape_andPrivateNoStore() throws Exception {
        MockHttpServletResponse r = as(a.t(), adminA, get(MEMBER + "/documents/" + a.invoiceId()));
        assertThat(r.getHeader("Cache-Control")).contains("no-store");
        JsonNode d = body(r).get("data");
        assertThat(body(r).get("description").isNull()).isTrue();
        assertThat(d.fieldNames()).toIterable().containsExactly("id", "type", "number", "issuedAt", "currency", "reference", "paymentId", "adjustmentId",
                "relatedDocumentId", "status", "periodStart", "periodEnd", "plan", "lineItems", "amounts", "business", "member");
        assertThat(d.get("type").asText()).isEqualTo("INVOICE");
        assertThat(d.get("status").asText()).isEqualTo("PAID");
        assertThat(d.get("business").size()).isZero();
        assertThat(d.get("amounts").get("taxRateBps").isNull()).isTrue();
        assertThat(d.get("amounts").get("taxInclusive").isNull()).isTrue();
        assertThat(d.get("amounts").get("taxLabel").isNull()).isTrue();
        assertThat(d.get("adjustmentId").isNull()).isTrue();
        assertThat(d.get("issuedAt").asText()).isEqualTo("2026-12-01T10:00:00Z");
        assertThat(d.get("member").fieldNames()).toIterable().containsExactly("shopName", "ownerEmail");
        assertThat(d.toString()).doesNotContain("authorization").doesNotContain("secret");
    }

    // ------------------------------------------------------------------------------------------ history

    @Test
    void theHistory_listsEveryAttemptNewestFirst_failedAndPendingWithoutDocuments_noCardHolds_refundsSummed() throws Exception {
        long failed = payment(a.tenantId(), a.slug(), a.owner(), "sub-t-" + a.tenantId() + "-rn-1-1", "RENEWAL", 39900, "FAILED", null, null);
        exec("UPDATE master.billing_payments SET failure_code = 'INSUFFICIENT_FUNDS' WHERE id = ?", failed);
        long pending = payment(a.tenantId(), a.slug(), a.owner(), "sub-t-" + a.tenantId() + "-rn-1-2", "RETRY", 39900, "PENDING", null, null);
        payment(a.tenantId(), a.slug(), a.owner(), "sub-card-t-abcdefghijklmnopqrstuvwx", "CARD_VERIFY", 100, "SUCCESS", null, null);
        exec("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas, status) VALUES (?,?, 'TEST', 'sub-rf-t-77', 10000, 'COMPLETED')", a.tenantId(), a.paymentId());
        exec("INSERT INTO master.billing_adjustments (tenant_id, payment_id, refund_id, type, amount_pesewas, actor_type) "
                + "VALUES (?,?, (SELECT id FROM master.billing_refunds WHERE refund_key = 'sub-rf-t-77'), 'REFUND', -10000, 'SYSTEM')", a.tenantId(), a.paymentId());
        JsonNode data = body(as(a.t(), adminA, get(MEMBER + "/payments"))).get("data");
        assertThat(data.get("totalElements").asInt()).as("the card hold is not listed").isEqualTo(3);
        List<Long> ids = new ArrayList<>();
        data.get("items").forEach(i -> ids.add(i.get("id").asLong()));
        assertThat(ids).containsExactly(pending, failed, a.paymentId());
        JsonNode f = data.get("items").get(1);
        assertThat(f.get("status").asText()).isEqualTo("FAILED");
        assertThat(f.get("failureCode").asText()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(f.get("documents")).isEmpty();
        assertThat(data.get("items").get(0).get("documents")).isEmpty();
        assertThat(data.get("items").get(0).get("paidAt").isNull()).isTrue();
        JsonNode ok = data.get("items").get(2);
        assertThat(ok.get("refundedPesewas").asLong()).isEqualTo(10000);
        assertThat(ok.get("documents").get(0).get("type").asText()).isEqualTo("INVOICE");
        assertThat(ok.get("documents").get(1).get("type").asText()).isEqualTo("RECEIPT");
        assertThat(ok.get("documents").get(0).fieldNames()).toIterable().containsExactly("id", "type", "number");
        assertThat(ok.get("planCode").isNull()).isFalse();
        assertThat(ok.get("interval").asText()).isEqualTo("MONTHLY");
        // a verification hold by id is a 404 as well
        long hold = scalar("SELECT id FROM master.billing_payments WHERE purpose = 'CARD_VERIFY' AND tenant_id = ?", a.tenantId());
        assertThat(as(a.t(), adminA, get(MEMBER + "/payments/" + hold)).getStatus()).isEqualTo(404);
        JsonNode one = body(as(a.t(), adminA, get(MEMBER + "/payments/" + a.paymentId()))).get("data");
        assertThat(one.get("amountPesewas").asLong()).isEqualTo(39900);
        assertThat(one.toString()).doesNotContain("customer").doesNotContain("paystack").doesNotContain("fees").doesNotContain("flag");
    }

    @Test
    void paging_typeFilter_andTheValidationErrors() throws Exception {
        for (int i = 0; i < 5; i++) {
            issue(payment(a.tenantId(), a.slug(), a.owner(), "sub-t-" + a.tenantId() + "-rn-" + (i + 2) + "-1", "RENEWAL", 1000 + i, "SUCCESS", null, null));
        }
        JsonNode p0 = body(as(a.t(), adminA, get(MEMBER + "/documents?size=4&page=0"))).get("data");
        assertThat(p0.get("totalElements").asInt()).isEqualTo(12);
        assertThat(p0.get("totalPages").asInt()).isEqualTo(3);
        assertThat(p0.get("size").asInt()).isEqualTo(4);
        assertThat(p0.get("items")).hasSize(4);
        JsonNode p2 = body(as(a.t(), adminA, get(MEMBER + "/documents?size=4&page=2"))).get("data");
        assertThat(p2.get("items")).hasSize(4);
        assertThat(p0.get("items").get(0).get("id").asLong()).isGreaterThan(p2.get("items").get(0).get("id").asLong());
        assertThat(body(as(a.t(), adminA, get(MEMBER + "/documents?type=RECEIPT&size=100"))).at("/data/totalElements").asInt()).isEqualTo(6);
        assertThat(body(as(a.t(), adminA, get(MEMBER + "/documents?type=CREDIT_NOTE"))).at("/data/totalElements").asInt()).isZero();
        assertThat(body(as(a.t(), adminA, get(MEMBER + "/documents?size=5000"))).at("/data/size").asInt()).isEqualTo(100);
        for (String bad : List.of("/documents?type=BOGUS", "/documents?page=-1", "/documents?size=0", "/payments?page=-3", "/payments?size=0", "/documents?size=abc")) {
            MockHttpServletResponse r = as(a.t(), adminA, get(MEMBER + bad));
            assertThat(r.getStatus()).as(bad).isEqualTo(400);
        }
        MockHttpServletResponse bad = as(a.t(), adminA, get(MEMBER + "/documents?type=BOGUS"));
        assertThat(body(bad).at("/data/type").asText()).isEqualTo("must be INVOICE, RECEIPT or CREDIT_NOTE");
        assertThat(as(a.t(), adminA, get(MEMBER + "/documents/abc")).getStatus()).isEqualTo(400);
    }

    @org.springframework.beans.factory.annotation.Autowired PdfDocumentRenderer renderer;

    @Test
    void aSaturatedRenderer_answers503WithRetryAfter_neverA500_andRecoversWhenPermitsReturn() throws Exception {
        java.util.concurrent.Semaphore permits = renderer.permits;
        permits.acquire(PdfDocumentRenderer.MAX_CONCURRENT);
        try {
            MockHttpServletResponse r = as(a.t(), adminA, get(MEMBER + "/documents/" + a.invoiceId() + "/pdf"));
            assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(503);
            assertThat(r.getHeader("Retry-After")).isNotNull();
            assertThat(body(r).at("/data/code").asText()).isEqualTo("TRY_AGAIN");
            assertThat(as(a.t(), adminA, get(MEMBER + "/documents/" + a.invoiceId())).getStatus()).as("JSON reads are not affected").isEqualTo(200);
        } finally {
            permits.release(PdfDocumentRenderer.MAX_CONCURRENT);
        }
        assertThat(as(a.t(), adminA, get(MEMBER + "/documents/" + a.invoiceId() + "/pdf")).getStatus()).isEqualTo(200);
    }

    // ------------------------------------------------------------------------------------------ never gated

    @Test
    void everyRouteAnswersWhileTheTenantIsReadOnly_neverA402() throws Exception {
        for (String sql : List.of("UPDATE master.tenants SET subscription_status = 'CANCELED' WHERE id = ?",
                "UPDATE master.tenants SET access_state = 'READ_ONLY', billing_managed = TRUE WHERE id = ?")) {
            exec("UPDATE master.tenants SET subscription_status = 'TRIALING', access_state = 'FULL', billing_managed = FALSE WHERE id = ?", a.tenantId());
            exec(sql, a.tenantId());
            for (String route : routes(a.invoiceId(), a.paymentId())) {
                MockHttpServletResponse r = hit(a, adminA, route);
                assertThat(r.getStatus()).as(sql + " " + route + " " + r.getContentAsString().length()).isIn(200, 202);
            }
            throttle.reset();
        }
    }

    // ------------------------------------------------------------------------------------------ resend

    @Test
    void resend_queuesTheMailAgain_with202_andIsThrottledPerTenant() throws Exception {
        MockHttpServletResponse r = as(a.t(), adminA, post(MEMBER + "/documents/" + a.invoiceId() + "/resend"));
        assertThat(r.getStatus()).isEqualTo(202);
        assertThat(body(r).at("/data/queued").asBoolean()).isTrue();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE dedupe_key LIKE 'invoice-available:" + a.invoiceId() + ":resend:%'")).isEqualTo(1);
        assertThat(string("SELECT payload->>'invoiceNumber' || '/' || (payload->>'documentType') FROM master.billing_outbox WHERE dedupe_key LIKE 'invoice-available:"
                + a.invoiceId() + ":resend:%'")).isEqualTo("SUB-2026-000001/INVOICE");
        for (int i = 0; i < 4; i++) {
            assertThat(as(a.t(), adminA, post(MEMBER + "/documents/" + a.invoiceId() + "/resend")).getStatus()).isEqualTo(202);
        }
        MockHttpServletResponse limited = as(a.t(), adminA, post(MEMBER + "/documents/" + a.invoiceId() + "/resend"));
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader("Retry-After")).isNotNull();
        assertThat(as(a.t(), adminA, post(MEMBER + "/documents/" + a.receiptId() + "/resend")).getStatus()).as("the limit is per tenant").isEqualTo(429);
        assertThat(as(b.t(), adminB, post(MEMBER + "/documents/" + b.invoiceId() + "/resend")).getStatus()).as("another tenant has its own quota").isEqualTo(202);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE dedupe_key LIKE 'invoice-available:" + a.invoiceId() + ":resend:%'")).isEqualTo(5);
        // reads are not throttled by the resend limit
        assertThat(as(a.t(), adminA, get(MEMBER + "/documents")).getStatus()).isEqualTo(200);
    }
}
