package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * QA-H1 (PR #81): a document number collision must never block a payment, and the settings must not accept the formats that cause one.
 * The probes go through the REAL webhook path; the colliding formats are put in by SQL (the database CHECK only needs the counter token),
 * as the reviewer's probe did.
 */
class DocumentNumberCollisionIntegrationTest extends AbstractDocumentIntegrationTest {

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billcoll");
    }

    private String charge(String kind, int n, long amount, String periodStart, String periodEnd, String eventId, long remoteId) throws Exception {
        String ref = ref(kind, n, 1);
        insertPayment(ref, kind.equals("tc") ? "TRIAL_CONVERSION" : "RENEWAL", amount, "PENDING", 1, periodStart, periodEnd);
        fake.seedTransaction(ref, amount, ownerEmail(), "success");
        assertThat(signedHook(chargeBody("charge.success", remoteId, ref, amount, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        return ref;
    }

    @Test
    void aFormatWithoutTheYear_2026ChargeThen2027Renewal_neverBlocksThePayment_nextNumberIsTaken_collisionAudited() throws Exception {
        exec("UPDATE master.billing_settings SET invoice_number_format = 'INVC-{NNNNNN}', receipt_number_format = 'RCPT-{NNNNNN}'"); // bypass: SQL
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        clockAt("2026-12-20T10:00:00Z");
        String first = charge("tc", 0, 39900, "2027-01-01T00:00:00Z", "2027-02-01T00:00:00Z", "e1", 21);
        long p1 = scalar("SELECT id FROM master.billing_payments WHERE reference = ?", first);
        assertThat(paymentStatus(first)).isEqualTo("SUCCESS");
        assertThat(numberOf(p1, "INVOICE")).isEqualTo("INVC-000001");

        clockAt("2027-02-01T00:00:10Z"); // the yearly counter resets: INVC-000001 would be issued again
        String second = charge("rn", 1, 39900, "2027-02-01T00:00:00Z", "2027-03-01T00:00:00Z", "e2", 22);
        long p2 = scalar("SELECT id FROM master.billing_payments WHERE reference = ?", second);
        assertThat(paymentStatus(second)).as("the customer's payment is recorded").isEqualTo("SUCCESS");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events WHERE status = 'PROCESSED'")).isEqualTo(2);
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events WHERE status = 'FAILED'")).isZero();
        assertThat(numberOf(p2, "INVOICE")).isEqualTo("INVC-000002");
        assertThat(numberOf(p2, "RECEIPT")).isEqualTo("RCPT-000002");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'DOCUMENT_NUMBER_COLLISION' AND tenant_id = ?", tenantId)).isEqualTo(2);
        assertThat(string("SELECT reason FROM master.billing_audit_log WHERE action = 'DOCUMENT_NUMBER_COLLISION' ORDER BY id LIMIT 1")).isEqualTo("INVOICE INVC-000001");
        assertThat(scalar("SELECT count(DISTINCT number) FROM master.billing_documents")).isEqualTo(4);
    }

    @Test
    void aFormatThatReusesAnotherTypesPrefix_receiptCollidesWithTheInvoice_paymentStillRecorded() throws Exception {
        exec("UPDATE master.billing_settings SET receipt_number_format = 'SUB-{YYYY}-{NNNNNN}'"); // the receipt now numbers like invoices
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        clockAt("2026-12-20T10:00:00Z");
        String ref = charge("tc", 0, 39900, "2027-01-01T00:00:00Z", "2027-02-01T00:00:00Z", "e1", 31);
        long p = scalar("SELECT id FROM master.billing_payments WHERE reference = ?", ref);
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
        assertThat(numberOf(p, "INVOICE")).isEqualTo("SUB-2026-000001");
        assertThat(numberOf(p, "RECEIPT")).isEqualTo("SUB-2026-000002");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'DOCUMENT_NUMBER_COLLISION'")).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events WHERE status = 'PROCESSED'")).isEqualTo(1);
    }

    @Test
    void aCreditNoteNumberCollision_doesNotBlockTheRefund() throws Exception {
        exec("UPDATE master.billing_settings SET credit_note_number_format = 'SUB-{YYYY}-{NNNNNN}'");
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        clockAt("2026-12-20T10:00:00Z");
        String ref = ref("tc", 0, 1);
        long pid = successPayment(ref, "TRIAL_CONVERSION", 39900);
        issue(pid);
        fake.seedTransaction(ref, 39900, ownerEmail(), "success");
        scalar("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas) VALUES (?,?, 'TEST', 'sub-rf-t-901', 10000) RETURNING id", tenantId, pid);
        long rid = fake.createRefundAtPaystack(ref, 10000, "sub-rf-t-901", "processed");
        String body = "{\"event\":\"refund.processed\",\"data\":{\"status\":\"processed\",\"transaction_reference\":\"" + ref + "\",\"refund_reference\":\"" + rid
                + "\",\"amount\":10000,\"currency\":\"GHS\"}}";
        assertThat(signedHook(body).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(string("SELECT status FROM master.billing_refunds WHERE refund_key = 'sub-rf-t-901'")).isEqualTo("COMPLETED");
        assertThat(string("SELECT number FROM master.billing_documents WHERE type = 'CREDIT_NOTE'")).isEqualTo("SUB-2026-000002");
    }

    // ------------------------------------------------------------------------------------------ the settings refuse the cause

    @Test
    void theSettingsRefuseAFormatWithoutTheYear_onEveryFormat() throws Exception {
        for (String field : new String[]{"invoiceNumberFormat", "receiptNumberFormat", "creditNoteNumberFormat"}) {
            ObjectNode b = settingsBody();
            b.put(field, "NOYR-{NNNNNN}");
            MockHttpServletResponse r = putSettings(b);
            assertThat(r.getStatus()).as(field).isEqualTo(400);
            assertThat(body(r).at("/data/" + field).asText()).isEqualTo("must contain {YYYY} and {NNNNNN} and only letters, digits and - / _ . { }");
        }
        assertThat(scalar("SELECT version FROM master.billing_settings")).isZero();
    }

    @Test
    void theSettingsRefuseANewFormatThatReusesNumbersAlreadyIssuedAsAnotherType() throws Exception {
        long p = successPayment(ref("rn", 1, 1), "RENEWAL", 10000);
        issue(p); // SUB-2026-000001 (invoice) and REC-2026-000001 (receipt) exist
        ObjectNode b = settingsBody();
        b.put("creditNoteNumberFormat", "SUB-{YYYY}-{NNNNNN}"); // would also trip "formats must differ" only while the invoice format is SUB
        b.put("invoiceNumberFormat", "INV-{YYYY}-{NNNNNN}");      // the invoice moves away, so only the history can object
        MockHttpServletResponse r = putSettings(b);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(400);
        assertThat(body(r).at("/data/creditNoteNumberFormat").asText()).isEqualTo("would reuse numbers already issued as another document type");
        assertThat(body(r).at("/data/invoiceNumberFormat").isMissingNode()).isTrue();
        // the receipt prefix of the past is as good as the invoice one
        ObjectNode c = settingsBody();
        c.put("invoiceNumberFormat", "REC-{YYYY}-{NNNNNN}");
        c.put("receiptNumberFormat", "R2-{YYYY}-{NNNNNN}");
        assertThat(body(putSettings(c)).at("/data/invoiceNumberFormat").asText()).isEqualTo("would reuse numbers already issued as another document type");
        // an unused prefix, and re-saving an unchanged format, are fine
        ObjectNode ok = settingsBody();
        ok.put("creditNoteNumberFormat", "CRN-{YYYY}-{NNNNNN}");
        assertThat(putSettings(ok).getStatus()).isEqualTo(200);
        assertThat(putSettings(settingsBody()).getStatus()).isEqualTo(200);
        // the same type may keep an old prefix (its own numbers never collide with themselves across a format change back)
        ObjectNode back = settingsBody();
        back.put("invoiceNumberFormat", "SUB-{YYYY}-{NNNNNN}");
        assertThat(putSettings(back).getStatus()).isEqualTo(200);
    }

    @Test
    void thePostgresRegexOfAFormat_matchesItsOwnNumbersAndNothingElse() {
        String re = com.example.perfume_budget.platform.billing.settings.NumberFormats.postgresRegex("A.b/{YYYY}-{NNNNNN}");
        assertThat(re).isEqualTo("^A\\.b\\/[0-9]{4}\\-[0-9]{6,}$");
        assertThat(BillingActor.SYSTEM.type()).isEqualTo("SYSTEM");
    }
}
