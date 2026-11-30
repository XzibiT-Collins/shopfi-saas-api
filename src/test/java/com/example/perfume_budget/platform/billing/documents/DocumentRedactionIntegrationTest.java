package com.example.perfume_budget.platform.billing.documents;

import ch.qos.logback.classic.Level;
import com.example.perfume_budget.platform.billing.LogCapture;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * BILL-05 / billing.md 10.6, 21 item 27: the personal-data redaction overlay. SUPER_ADMIN, Idempotency-Key, reason, throttled, audited,
 * irreversible; masks ONLY the member identity block, in the JSON and the PDF, for the member and the console; stored rows never change.
 */
class DocumentRedactionIntegrationTest extends AbstractDocumentIntegrationTest {

    private static final String REASON = "Erasure request received from the owner on 2027-02-02";
    private Seed a;
    private Seed b;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billred");
        clockAt("2026-12-01T10:00:00Z");
        exec("UPDATE master.billing_settings SET business_name = 'Example Business Ltd', business_tin = 'C0000000000'");
        a = seed("billred", 39900);
        b = seed("billredb", 14900);
    }

    private MockHttpServletResponse redact(String slugName, String key, String body) throws Exception {
        var req = post(PLATFORM + "/tenants/" + slugName + "/personal-data-redaction");
        if (key != null) {
            req = req.header("Idempotency-Key", key);
        }
        return asAdmin(req, body);
    }

    private static String reason(String r) {
        return "{\"reason\":\"" + r + "\"}";
    }

    private String rowsHash() {
        return string("SELECT md5(string_agg(row_to_json(d)::text, '|' ORDER BY id)) FROM master.billing_documents d WHERE tenant_id = ?", a.tenantId())
                + string("SELECT md5(coalesce(string_agg(row_to_json(p)::text, '|' ORDER BY id), '')) FROM master.billing_payments p WHERE tenant_id = ?", a.tenantId())
                + string("SELECT md5(coalesce(string_agg(row_to_json(x)::text, '|' ORDER BY id), '')) FROM master.billing_adjustments x WHERE tenant_id = ?", a.tenantId());
    }

    @Test
    void theOverlay_masksOnlyTheMemberBlock_inJsonAndPdf_forMemberAndConsole_andNoStoredRowChanges() throws Exception {
        var adminA = adminCookie(a.t());
        String before = rowsHash();
        JsonNode plainView = body(as(a.t(), adminA, get(MEMBER + "/documents/" + a.invoiceId()))).get("data");
        assertThat(plainView.get("member").get("ownerEmail").asText()).isEqualTo(a.owner());
        MockHttpServletResponse r = redact("billred", "key-redact-0001", reason(REASON));
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        JsonNode res = body(r).get("data");
        assertThat(res.fieldNames()).toIterable().containsExactly("tenantSlug", "documentsRedacted", "adjustmentsRedacted", "redactedAt");
        assertThat(res.get("tenantSlug").asText()).isEqualTo("billred");
        assertThat(res.get("documentsRedacted").asInt()).isEqualTo(2);
        assertThat(res.get("adjustmentsRedacted").asInt()).isZero();
        assertThat(res.get("redactedAt").asText()).isEqualTo("2026-12-01T10:00:00Z");
        assertThat(rowsHash()).as("the stored rows are untouched").isEqualTo(before);
        for (String json : new String[]{body(as(a.t(), adminA, get(MEMBER + "/documents/" + a.invoiceId()))).get("data").toString(),
                body(asAdmin(get(PLATFORM + "/documents/" + a.invoiceId()), null)).get("data").toString(),
                body(as(a.t(), adminA, get(MEMBER + "/documents?size=100"))).get("data").toString()}) {
            assertThat(json).contains("\"member\":{\"redacted\":true}").doesNotContain(a.owner()).doesNotContain("billred admin");
            assertThat(json).contains("Example Business Ltd").contains("SUB-2026-000001").contains("39900");
        }
        for (MockHttpServletResponse pdf : new MockHttpServletResponse[]{as(a.t(), adminA, get(MEMBER + "/documents/" + a.receiptId() + "/pdf")),
                asAdmin(get(PLATFORM + "/documents/" + a.invoiceId() + "/pdf"), null)}) {
            try (var doc = Loader.loadPDF(pdf.getContentAsByteArray())) {
                String t = new PDFTextStripper().getText(doc);
                assertThat(t).contains("Personal data redacted").doesNotContain(a.owner()).doesNotContain("billred admin").doesNotContain("billred");
                assertThat(t).contains("Example Business Ltd").contains("C0000000000").contains("GHS 399.00");
            }
        }
        // another tenant is unaffected
        assertThat(body(as(b.t(), adminCookie(b.t()), get(MEMBER + "/documents/" + b.invoiceId()))).at("/data/member/ownerEmail").asText()).isEqualTo(b.owner());
        // the attachment mails render the overlay too
        assertThat(string("SELECT payload::text FROM master.billing_outbox WHERE dedupe_key = ?", "invoice-available:" + a.invoiceId())).doesNotContain("shopName");
        // new documents of the tenant are redacted from their first view
        long p = payment(a.tenantId(), a.slug(), a.owner(), "sub-t-" + a.tenantId() + "-rn-1-1", "RENEWAL", 5000, "SUCCESS", null, null);
        issue(p);
        assertThat(body(as(a.t(), adminA, get(MEMBER + "/documents/" + documentId(p, "INVOICE")))).at("/data/member/redacted").asBoolean()).isTrue();
    }

    @Test
    void aResendOfARedactedTenantsDocument_keepsTheShopNameOutOfTheOutbox() throws Exception {
        assertThat(redact("billred", "key-redact-0001", reason(REASON)).getStatus()).isEqualTo(200);
        assertThat(as(a.t(), adminCookie(a.t()), post(MEMBER + "/documents/" + a.invoiceId() + "/resend")).getStatus()).isEqualTo(202);
        String payload = string("SELECT payload::text FROM master.billing_outbox WHERE dedupe_key LIKE 'invoice-available:" + a.invoiceId() + ":resend:%'");
        assertThat(payload).doesNotContain("shopName").doesNotContain("\"billred\"").doesNotContain(a.owner());
        assertThat(payload).contains("SUB-2026-000001");
        assertThat(asAdmin(post(PLATFORM + "/documents/" + a.receiptId() + "/resend"), null).getStatus()).isEqualTo(202);
        assertThat(string("SELECT payload::text FROM master.billing_outbox WHERE dedupe_key LIKE 'invoice-available:" + a.receiptId() + ":resend:%'"))
                .doesNotContain("shopName").doesNotContain("\"billred\"");
    }

    @Test
    void auditedWithTheReason_thenIdempotent_noSecondAuditRow_theSameResultForANewKey() throws Exception {
        assertThat(redact("billred", "key-redact-0001", reason(REASON)).getStatus()).isEqualTo(200);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PERSONAL_DATA_REDACTED' AND tenant_id = ?", a.tenantId())).isEqualTo(1);
        assertThat(string("SELECT reason || '|' || actor_type || '|' || actor_email || '|' || tenant_slug FROM master.billing_audit_log WHERE action = 'PERSONAL_DATA_REDACTED'"))
                .isEqualTo(REASON + "|PLATFORM_ADMIN|" + admin.getEmail() + "|billred");
        assertThat(string("SELECT after_state::text FROM master.billing_audit_log WHERE action = 'PERSONAL_DATA_REDACTED'")).contains("\"documentsRedacted\": 2");
        MockHttpServletResponse replay = redact("billred", "key-redact-0001", reason(REASON));
        MockHttpServletResponse otherKey = redact("billred", "key-redact-0002", reason("A different reason, same tenant"));
        assertThat(replay.getStatus()).isEqualTo(200);
        assertThat(body(replay)).isEqualTo(body(redact("billred", "key-redact-0001", reason(REASON))));
        assertThat(otherKey.getStatus()).as("irreversible: already redacted answers the stored result").isEqualTo(200);
        assertThat(body(otherKey).at("/data/redactedAt")).isEqualTo(body(replay).at("/data/redactedAt"));
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PERSONAL_DATA_REDACTED'")).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_redactions")).isEqualTo(1);
    }

    @Test
    void theKeyIsBoundToItsRequest_anotherTenantOrAnotherReasonIs409() throws Exception {
        assertThat(redact("billred", "key-redact-0001", reason(REASON)).getStatus()).isEqualTo(200);
        MockHttpServletResponse otherTenant = redact("billredb", "key-redact-0001", reason(REASON));
        assertThat(otherTenant.getStatus()).isEqualTo(409);
        assertThat(body(otherTenant).at("/data/code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
        assertThat(redact("billred", "key-redact-0001", reason("A different reason entirely")).getStatus()).isEqualTo(409);
        assertThat(scalar("SELECT count(*) FROM master.billing_redactions WHERE tenant_id = ?", b.tenantId())).isZero();
    }

    @Test
    void validation_beforeAnyEffect() throws Exception {
        MockHttpServletResponse none = redact("billred", null, reason(REASON));
        assertThat(none.getStatus()).isEqualTo(400);
        assertThat(body(none).at("/data/code").asText()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        MockHttpServletResponse bad = redact("billred", "short", reason(REASON));
        assertThat(bad.getStatus()).isEqualTo(400);
        assertThat(body(bad).at("/data/code").asText()).isEqualTo("IDEMPOTENCY_KEY_INVALID");
        MockHttpServletResponse tiny = redact("billred", "key-redact-0001", reason("x"));
        assertThat(tiny.getStatus()).isEqualTo(400);
        assertThat(body(tiny).get("data").get("reason").asText()).isEqualTo("must be 5 to 500 characters of plain text");
        assertThat(redact("billred", "key-redact-0001", "{}").getStatus()).isEqualTo(400);
        assertThat(redact("billred", "key-redact-0001", "[]").getStatus()).isEqualTo(400);
        assertThat(redact("billred", "key-redact-0001", "{\"reason\":\"" + REASON + "\",\"force\":true}").getStatus()).isEqualTo(400);
        assertThat(redact("billred", "key-redact-0001", "{\"reason\":\"" + "y".repeat(501) + "\"}").getStatus()).isEqualTo(400);
        assertThat(redact("billred", "key-redact-0001", "{\"reason\":12345}").getStatus()).isEqualTo(400);
        assertThat(redact("billred", "key-redact-0001", "{\"reason\":\"line one\\nline two\"}").getStatus()).as("control characters").isEqualTo(400);
        assertThat(redact("no-such-tenant", "key-redact-0001", reason(REASON)).getStatus()).isEqualTo(404);
        assertThat(scalar("SELECT count(*) FROM master.billing_redactions")).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PERSONAL_DATA_REDACTED'")).isZero();
    }

    @Test
    void onlyTheSuperAdmin_anonymousAndTenantTokensAre401_andTheWritesAreJsonOnly() throws Exception {
        var anon = post(PLATFORM + "/tenants/billred/personal-data-redaction").header("Idempotency-Key", "key-redact-0001").header("Origin", CONSOLE)
                .contentType("application/json").content(reason(REASON));
        assertThat(call(anon).getStatus()).isEqualTo(401);
        var tenant = post(PLATFORM + "/tenants/billred/personal-data-redaction").header("Idempotency-Key", "key-redact-0001").header("Origin", CONSOLE)
                .cookie(adminCookie(a.t())).header("X-Tenant-ID", a.slug()).contentType("application/json").content(reason(REASON));
        assertThat(call(tenant).getStatus()).isIn(401, 403);
        var form = post(PLATFORM + "/tenants/billred/personal-data-redaction").header("Idempotency-Key", "key-redact-0001").cookie(adminCookie).header("Origin", CONSOLE)
                .contentType("application/x-www-form-urlencoded").content("reason=" + REASON.replace(' ', '+'));
        assertThat(call(form).getStatus()).isEqualTo(415);
        assertThat(scalar("SELECT count(*) FROM master.billing_redactions")).isZero();
    }

    @Test
    void theRedactionIsThrottledPerAdmin() throws Exception {
        int last = 200;
        for (int i = 0; i < 40 && last != 429; i++) {
            last = redact("billred", "key-redact-" + String.format("%04d", i), reason("Reason number " + i + " for the throttle")).getStatus();
        }
        assertThat(last).isEqualTo(429);
    }

    @Test
    void theRedactionRowIsIrreversible_noUpdateNoDeleteNoTruncate_andTheOutboxLosesTheMemberVariables() throws Exception {
        exec("UPDATE master.billing_outbox SET payload = payload || '{\"ownerEmail\":\"leak@x.example\",\"ownerName\":\"Leaky\"}'::jsonb WHERE tenant_id = ?", a.tenantId());
        assertThat(redact("billred", "key-redact-0001", reason(REASON)).getStatus()).isEqualTo(200);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND (jsonb_exists(payload, 'ownerEmail') OR jsonb_exists(payload, 'ownerName') OR jsonb_exists(payload, 'shopName'))", a.tenantId())).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND jsonb_exists(payload, 'invoiceNumber')", a.tenantId())).as("numbers are the issuer's records").isEqualTo(2);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE tenant_id = ? AND jsonb_exists(payload, 'ownerEmail')", b.tenantId())).isZero();
        for (String sql : new String[]{"UPDATE master.billing_redactions SET reason = 'x'", "DELETE FROM master.billing_redactions", "TRUNCATE master.billing_redactions"}) {
            assertThatThrownBy(() -> exec(sql)).as(sql).hasMessageContaining("append-only");
        }
    }

    @Test
    void atTraceLevel_neitherTheReasonNorTheMembersPersonalDataReachesAnyLogLine() throws Exception {
        var adminA = adminCookie(a.t());
        try (LogCapture logs = new LogCapture(Level.TRACE)) {
            redact("billred", "key-redact-0001", reason(REASON));
            as(a.t(), adminA, get(MEMBER + "/documents/" + a.invoiceId() + "/pdf"));
            asAdmin(get(PLATFORM + "/documents/" + a.invoiceId() + "/pdf"), null);
            as(b.t(), adminCookie(b.t()), get(MEMBER + "/documents/" + b.invoiceId() + "/pdf"));
            as(b.t(), adminCookie(b.t()), get(MEMBER + "/documents"));
            as(b.t(), adminCookie(b.t()), post(MEMBER + "/documents/" + b.invoiceId() + "/resend"));
            String all = logs.text();
            assertThat(all).as("the probe captured the web layer").contains("RedactedBody[**redacted**]");
            for (var e : logs.events()) {
                String n = e.getLoggerName();
                if (n.startsWith("org.springframework.web") || n.startsWith("com.example") || n.startsWith("org.apache.pdfbox") || n.startsWith("org.apache.fontbox")) {
                    String line = e.getFormattedMessage();
                    assertThat(line).as(n).doesNotContain(REASON).doesNotContain("Erasure request").doesNotContain(a.owner()).doesNotContain(b.owner())
                            .doesNotContain("billred admin").doesNotContain("Example Business Ltd").doesNotContain("C0000000000");
                }
            }
        }
    }
}
