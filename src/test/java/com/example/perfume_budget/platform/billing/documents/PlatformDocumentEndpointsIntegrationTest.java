package com.example.perfume_budget.platform.billing.documents;

import com.fasterxml.jackson.databind.JsonNode;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * BILL-05 AC7 (billing.md 11.7): the console's documents of every tenant, the PDF and the resend, SUPER_ADMIN only; the filters; never gated
 * and never confused with a tenant token.
 */
class PlatformDocumentEndpointsIntegrationTest extends AbstractDocumentIntegrationTest {

    private Seed a;
    private Seed b;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billplat");
        clockAt("2026-12-01T10:00:00Z");
        a = seed("billplat", 39900);
        clockAt("2027-02-03T08:00:04Z");
        b = seed("billplatb", 14900);
    }

    private List<String> routes() {
        return List.of("GET " + PLATFORM + "/documents", "GET " + PLATFORM + "/documents/" + a.invoiceId(), "GET " + PLATFORM + "/documents/" + a.invoiceId() + "/pdf",
                "POST " + PLATFORM + "/documents/" + a.invoiceId() + "/resend");
    }

    @Test
    void everyRoute_anonymous401_tenantAdmin401_superAdmin2xx() throws Exception {
        var tenantAdmin = adminCookie(a.t());
        for (String route : routes()) {
            String[] p = route.split(" ");
            var anon = p[0].equals("GET") ? get(p[1]) : post(p[1]);
            assertThat(call(anon.header("Origin", CONSOLE)).getStatus()).as("anonymous " + route).isEqualTo(401);
            var tenant = p[0].equals("GET") ? get(p[1]) : post(p[1]);
            assertThat(call(tenant.cookie(tenantAdmin).header("X-Tenant-ID", a.slug()).header("Origin", CONSOLE)).getStatus()).as("tenant admin " + route).isIn(401, 403);
            var su = p[0].equals("GET") ? get(p[1]) : post(p[1]);
            assertThat(asAdmin(su, null).getStatus()).as("super admin " + route).isIn(200, 202);
        }
    }

    @Test
    void theListAcrossTenants_filtersByTenantTypeNumberAndDate() throws Exception {
        JsonNode all = body(asAdmin(get(PLATFORM + "/documents?size=100"), null)).get("data");
        assertThat(all.get("totalElements").asInt()).isEqualTo(4);
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?tenant=billplatb"), null))).containsExactly(b.receiptId(), b.invoiceId());
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?tenant=billplat"), null))).containsExactly(a.receiptId(), a.invoiceId());
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?type=INVOICE"), null))).containsExactly(b.invoiceId(), a.invoiceId());
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?number=SUB-2026-000001"), null))).containsExactly(a.invoiceId());
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?number=SUB-2027"), null))).containsExactly(b.invoiceId());
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?number=SUB-"), null))).containsExactly(b.invoiceId(), a.invoiceId());
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?number=%25"), null))).as("a wildcard is escaped, never a pattern").isEmpty();
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?number=SUB_2026"), null))).as("underscore is literal").isEmpty();
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?from=2027-01-01&to=2027-12-31"), null))).containsExactly(b.receiptId(), b.invoiceId());
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?to=2026-12-01"), null))).as("a date `to` includes that day").containsExactly(a.receiptId(), a.invoiceId());
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?from=2027-02-03T08:00:04Z&to=2027-02-03T08:00:04Z"), null))).as("`to` is exclusive").isEmpty();
        assertThat(ids(asAdmin(get(PLATFORM + "/documents?tenant=nobody"), null))).isEmpty();
        for (String bad : List.of("type=X", "from=yesterday", "to=2027-13-45", "tenant=A%20B", "page=-1", "size=0")) {
            assertThat(asAdmin(get(PLATFORM + "/documents?" + bad), null).getStatus()).as(bad).isEqualTo(400);
        }
    }

    private List<Long> ids(MockHttpServletResponse r) throws Exception {
        assertThat(r.getStatus()).isEqualTo(200);
        List<Long> out = new ArrayList<>();
        body(r).at("/data/items").forEach(i -> out.add(i.get("id").asLong()));
        return out;
    }

    @Test
    void detailAndPdf_ofAnyTenant_andA404ForAMissingId() throws Exception {
        JsonNode d = body(asAdmin(get(PLATFORM + "/documents/" + b.invoiceId()), null)).get("data");
        assertThat(d.get("number").asText()).isEqualTo("SUB-2027-000001");
        assertThat(d.get("member").get("shopName").asText()).isEqualTo("billplatb");
        MockHttpServletResponse pdf = asAdmin(get(PLATFORM + "/documents/" + b.invoiceId() + "/pdf"), null);
        assertThat(pdf.getHeader("Content-Type")).isEqualTo("application/pdf");
        assertThat(pdf.getHeader("Content-Disposition")).isEqualTo("attachment; filename=\"SUB-2027-000001.pdf\"");
        assertThat(pdf.getHeader("Cache-Control")).isEqualTo("private, no-store");
        assertThat(pdf.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        try (var doc = Loader.loadPDF(pdf.getContentAsByteArray())) {
            assertThat(new PDFTextStripper().getText(doc)).contains("SUB-2027-000001").contains("GHS 149.00");
        }
        assertThat(asAdmin(get(PLATFORM + "/documents/987654321"), null).getStatus()).isEqualTo(404);
        assertThat(asAdmin(get(PLATFORM + "/documents/987654321/pdf"), null).getStatus()).isEqualTo(404);
        assertThat(asAdmin(post(PLATFORM + "/documents/987654321/resend"), null).getStatus()).isEqualTo(404);
    }

    @Test
    void resend_queuesTheMailForTheDocumentsTenant_andIsThrottledPerAdmin() throws Exception {
        MockHttpServletResponse r = asAdmin(post(PLATFORM + "/documents/" + b.invoiceId() + "/resend"), null);
        assertThat(r.getStatus()).isEqualTo(202);
        assertThat(body(r).at("/data/queued").asBoolean()).isTrue();
        assertThat(scalar("SELECT tenant_id FROM master.billing_outbox WHERE dedupe_key LIKE 'invoice-available:" + b.invoiceId() + ":resend:%'")).isEqualTo(b.tenantId());
        int last = 202;
        for (int i = 0; i < 40 && last == 202; i++) {
            last = asAdmin(post(PLATFORM + "/documents/" + b.invoiceId() + "/resend"), null).getStatus();
        }
        assertThat(last).as("platform-action: 30 per 600 s").isEqualTo(429);
    }

    @Test
    void everyRouteAnswersForAReadOnlyTenantsDocuments_theConsoleIsNeverGated() throws Exception {
        exec("UPDATE master.tenants SET subscription_status = 'CANCELED', access_state = 'READ_ONLY', billing_managed = TRUE WHERE id = ?", a.tenantId());
        for (String route : routes()) {
            String[] p = route.split(" ");
            assertThat(asAdmin(p[0].equals("GET") ? get(p[1]) : post(p[1]), null).getStatus()).as(route).isIn(200, 202);
        }
    }
}
