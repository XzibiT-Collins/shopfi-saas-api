package com.example.perfume_budget.contract;

import com.example.perfume_budget.contract.BillingDocExamples.Example;
import com.example.perfume_budget.platform.billing.documents.AbstractDocumentIntegrationTest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * BILL-05 (billing.md section 21 item 13): the document, history and redaction examples of docs/api/billing.md against the REAL server on
 * PostgreSQL. The story of the examples is built through the real issuing path (payment events, the clock of the example, the configured
 * formats), then every response example must validate against its schema and equal the live body (document ids are the only normalised
 * values; payment and adjustment ids are set to the example's). Every BILL-05 example of the document must be exercised by a scenario.
 */
class BillingDocumentsDocContractTest extends AbstractDocumentIntegrationTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final BillingDocExamples docs = new BillingDocExamples();
    private final Set<String> exercised = new LinkedHashSet<>();

    static final Set<String> BILL05 = Set.of("documents-page", "document-resend-result", "document-invoice", "document-receipt", "document-invoice-with-tax",
            "document-credit-note", "redaction-request", "redaction-request-short", "redaction-result", "document-invoice-redacted", "platform-documents-page",
            "payments-page", "payment-detail");

    private void assertMatches(String name, MockHttpServletResponse r) throws Exception {
        assertMatches(name, r, null);
    }

    /** Status, schema and body equal; {@code onlyNumbers} keeps only the items of those document numbers (a filtered page of the example). */
    private void assertMatches(String name, MockHttpServletResponse r, List<String> onlyNumbers) throws Exception {
        Example ex = docs.get(name);
        String raw = r.getContentAsString();
        assertThat(r.getStatus()).as(name + ": " + raw).isEqualTo(ex.status());
        JsonNode live = MAPPER.readTree(raw);
        JsonNode expected = ex.json().deepCopy();
        if (onlyNumbers != null) {
            ArrayNode kept = MAPPER.createArrayNode();
            for (JsonNode i : live.at("/data/items")) {
                if (onlyNumbers.contains(i.get("number").asText())) {
                    kept.add(i);
                }
            }
            ((ObjectNode) live.get("data")).set("items", kept);
            ((ObjectNode) live.get("data")).put("totalElements", expected.at("/data/totalElements").asInt());
            ((ObjectNode) live.get("data")).put("size", expected.at("/data/size").asInt());
        }
        assertThat(docs.validate(ex.schema(), live)).as(name + " violates " + ex.schema() + ": " + raw).isEmpty();
        normalise(expected);
        normalise(live);
        assertThat(live).as(name).isEqualTo(expected);
        exercised.add(name);
    }

    /** Document ids and the links to them are the only values a live run cannot reproduce. */
    private static void normalise(JsonNode n) {
        if (n.isObject()) {
            ObjectNode o = (ObjectNode) n;
            if (o.has("number") && o.has("type") && o.has("id")) {
                o.put("id", "<document>");
            }
            if (o.has("relatedDocumentId") && !o.get("relatedDocumentId").isNull()) {
                o.put("relatedDocumentId", "<document>");
            }
            if (o.has("tenantSlug")) {
                o.put("tenantSlug", "<slug>");
            }
            o.elements().forEachRemaining(BillingDocumentsDocContractTest::normalise);
        } else if (n.isArray()) {
            n.forEach(BillingDocumentsDocContractTest::normalise);
        }
    }

    private long payment(long id, String ref, String purpose, long amount, String status, int attempt, String periodStart, String periodEnd, String createdAt,
                         String paidAt, String failureCode) {
        return scalar("INSERT INTO master.billing_payments (id, tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, "
                + "status, attempt_no, customer_email, period_start, period_end, created_at, paid_at, failure_code) VALUES (?,?,?,?, 'LIVE', ?,?,?,?,?,?, ?::timestamptz, "
                + "?::timestamptz, ?::timestamptz, ?::timestamptz, ?) RETURNING id", id, tenantId, slug, "owner@acme.example", ref, purpose, amount, status, attempt,
                "owner@acme.example", periodStart, periodEnd, createdAt, paidAt, failureCode);
    }

    private void setPlan(long planId) {
        exec("UPDATE master.tenant_subscriptions SET plan_id = ? WHERE tenant_id = ?", planId, tenantId);
        exec("UPDATE master.tenants SET plan_id = ? WHERE id = ?", planId, tenantId);
    }

    @Test
    void everyBill05ExampleOfTheDocument_isTheLiveResponse() throws Exception {
        setUpTenantAndKeys("billdocc");
        String owner = ownerEmail();
        exec("UPDATE master.tenants SET display_name = 'Acme Perfumes', owner_email = 'owner@acme.example' WHERE id = ?", tenantId);
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        Cookie admin = adminCookie(tenants.ensureTenant("billdocc"));
        var t = tenants.ensureTenant("billdocc");
        try {
            // ---------------------------------------------------------------- the first charge and the upgrade (section 9.7 / 10)
            setPlan(com.example.perfume_budget.support.TestPlans.GROWTH_ID);
            clockAt("2026-12-11T09:30:07Z");
            long p1 = payment(9001, "sub-l-12-tc-0-1", "TRIAL_CONVERSION", 39900, "SUCCESS", 1, "2026-12-11T09:30:00Z", "2027-01-11T09:30:00Z",
                    "2026-12-11T09:30:00Z", "2026-12-11T09:30:07Z", null);
            assertThat(issue(p1)).hasSize(2);
            setPlan(com.example.perfume_budget.support.TestPlans.SCALE_ID);
            clockAt("2026-12-21T09:30:05Z");
            long p2 = payment(9002, "sub-l-12-up-1-1", "UPGRADE", 40645, "SUCCESS", 1, "2026-12-11T09:30:00Z", "2027-01-11T09:30:00Z",
                    "2026-12-21T09:30:00Z", "2026-12-21T09:30:05Z", null);
            assertThat(issue(p2)).hasSize(2);

            assertMatches("documents-page", as(t, admin, get(MEMBER + "/documents")));
            assertMatches("payment-detail", as(t, admin, get(MEMBER + "/payments/" + p2)));
            assertMatches("document-invoice", as(t, admin, get(MEMBER + "/documents/" + documentId(p1, "INVOICE"))));
            assertMatches("document-receipt", as(t, admin, get(MEMBER + "/documents/" + documentId(p1, "RECEIPT"))));

            // ---------------------------------------------------------------- the partial refund (section 6.7, 7.10)
            clockAt("2026-12-30T10:00:05Z");
            long refundId = scalar("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas, status) VALUES (?,?, 'LIVE', 'sub-rf-l-1', 10000, 'COMPLETED') RETURNING id", tenantId, p1);
            long adj = scalar("INSERT INTO master.billing_adjustments (id, tenant_id, payment_id, refund_id, type, amount_pesewas, actor_type) VALUES (7001,?,?,?, 'REFUND', -10000, 'SYSTEM') RETURNING id",
                    tenantId, p1, refundId);
            assertThat(tx(() -> issuer.issueCreditNote(adj))).isPresent();
            long creditNote = scalar("SELECT id FROM master.billing_documents WHERE adjustment_id = ?", adj);
            assertMatches("document-credit-note", as(t, admin, get(MEMBER + "/documents/" + creditNote)));

            // ---------------------------------------------------------------- another tenant's invoice with identity and tax (10.3)
            var kente = tenants.ensureTenant("billdocd");
            long kenteId = tenantIdOf("billdocd");
            exec("UPDATE master.tenants SET display_name = 'Kente Cosmetics', owner_email = 'ama@kente.example' WHERE id = ?", kenteId);
            exec("INSERT INTO master.billing_payments (id, tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, status, attempt_no, customer_email, "
                    + "period_start, period_end, paid_at) VALUES (9120,?, 'billdocd', 'ama@kente.example', 'LIVE', 'sub-l-27-rn-2-1', 'RENEWAL', 39900, 'SUCCESS', 1, 'ama@kente.example', "
                    + "'2027-02-03T08:00:00Z', '2027-03-03T08:00:00Z', '2027-02-03T08:00:03Z')", kenteId);
            exec("INSERT INTO master.billing_documents (id, type, number, tenant_id, tenant_slug, payment_id, issued_at, period_start, period_end, plan_code, plan_name, plan_interval, "
                    + "line_items, net_pesewas, tax_pesewas, total_pesewas, tax_rate_bps, tax_inclusive, tax_label, business_snapshot, member_snapshot) VALUES (2000000000, 'INVOICE', 'SUB-2027-000014', ?, 'billdocd', 9120, "
                    + "'2027-02-03T08:00:04Z', '2027-02-03T08:00:00Z', '2027-03-03T08:00:00Z', 'GROWTH', 'Growth', 'MONTHLY', "
                    + "'[{\"description\":\"Growth plan, monthly, 3 Feb 2027 to 3 Mar 2027\",\"quantity\":1,\"unitAmountPesewas\":34696,\"amountPesewas\":34696}]'::jsonb, 34696, 5204, 39900, 1500, TRUE, 'VAT', "
                    + "'{\"name\":\"Example Business Ltd\",\"address\":\"1 Example Street, Accra\",\"tin\":\"C0000000000\",\"email\":\"billing@business.example\",\"phone\":\"+233200000000\",\"footer\":\"Thank you for your business.\"}'::jsonb, "
                    + "'{\"shopName\":\"Kente Cosmetics\",\"ownerName\":\"Ama Mensah\",\"ownerEmail\":\"ama@kente.example\",\"billingAddress\":\"12 Example Road, Kumasi\"}'::jsonb)", kenteId);
            assertMatches("platform-documents-page", asAdmin(get(PLATFORM + "/documents?size=100"), null), List.of("SUB-2027-000014", "CN-2026-000001", "SUB-2026-000001"));
            assertMatches("document-invoice-with-tax", asAdmin(get(PLATFORM + "/documents/2000000000"), null));

            // ---------------------------------------------------------------- resend (9.8)
            assertMatches("document-resend-result", as(t, admin, post(MEMBER + "/documents/" + documentId(p1, "INVOICE") + "/resend")));

            // ---------------------------------------------------------------- the personal-data redaction (10.6)
            clockAt("2027-02-02T10:00:00Z");
            Example valid = docs.get("redaction-request");
            Example tooShort = docs.get("redaction-request-short");
            MockHttpServletResponse bad = asAdmin(post(PLATFORM + "/tenants/billdocc/personal-data-redaction").header("Idempotency-Key", "contract-key-0001"), tooShort.json().toString());
            assertThat(bad.getStatus()).isEqualTo(tooShort.status());
            assertThat(docs.validate(tooShort.schema(), tooShort.json())).as("the invalid example fails its schema").isNotEmpty();
            exercised.add("redaction-request-short");
            assertThat(docs.validate(valid.schema(), valid.json())).isEmpty();
            MockHttpServletResponse res = asAdmin(post(PLATFORM + "/tenants/billdocc/personal-data-redaction").header("Idempotency-Key", "contract-key-0002"), valid.json().toString());
            exercised.add("redaction-request");
            assertMatches("redaction-result", res);
            assertMatches("document-invoice-redacted", as(t, admin, get(MEMBER + "/documents/" + documentId(p1, "INVOICE"))));

            // ---------------------------------------------------------------- the retry, the failed renewal and the history (9.7)
            setPlan(com.example.perfume_budget.support.TestPlans.GROWTH_ID);
            clockAt("2027-01-12T09:30:06Z");
            payment(9003, "sub-l-12-rn-1-1", "RENEWAL", 39900, "FAILED", 1, "2027-01-11T09:30:00Z", "2027-02-11T09:30:00Z", "2027-01-11T09:30:00Z", null, "INSUFFICIENT_FUNDS");
            long p4 = payment(9004, "sub-l-12-rn-1-2", "RETRY", 39900, "SUCCESS", 2, "2027-01-11T09:30:00Z", "2027-02-11T09:30:00Z", "2027-01-12T09:30:00Z", "2027-01-12T09:30:06Z", null);
            assertThat(issue(p4)).hasSize(2);
            assertThat(numberOf(p4, "INVOICE")).isEqualTo("SUB-2027-000001");
            assertThat(numberOf(p4, "RECEIPT")).isEqualTo("REC-2027-000001");
            assertMatches("payments-page", as(t, admin, get(MEMBER + "/payments")));
        } finally {
            exec("UPDATE master.tenants SET owner_email = ? WHERE id = ?", owner, tenantId);
            exec("UPDATE master.tenants SET owner_email = 'admin@billdocd.test' WHERE slug = 'billdocd'");
        }

        Set<String> expected = new TreeSet<>();
        for (String name : docs.examples.keySet()) {
            if (name.endsWith("-error")) {
                continue;
            }
            if (name.startsWith("document-") || name.startsWith("documents-") || name.startsWith("payment") || name.startsWith("redaction-")
                    || name.startsWith("platform-documents-")) {
                expected.add(name);
            }
        }
        assertThat(expected).as("a document / history / redaction example without a scenario").isEqualTo(new TreeSet<>(BILL05));
        Set<String> missing = new TreeSet<>(BILL05);
        missing.removeAll(exercised);
        assertThat(missing).as("examples with no live scenario").isEmpty();
    }
}
