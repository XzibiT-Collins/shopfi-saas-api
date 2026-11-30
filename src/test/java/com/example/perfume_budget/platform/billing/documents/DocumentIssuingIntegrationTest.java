package com.example.perfume_budget.platform.billing.documents;

import com.example.perfume_budget.platform.billing.settings.NextNumberSource.DocumentType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * BILL-05 AC2, AC3, AC8, AC9 (billing.md 10.1 to 10.3): the documents are issued by the payment events in the ledger transaction, exactly
 * once under replay and races, numbered gaplessly per (type, year) with the configured formats, with tax and identity as snapshots.
 */
class DocumentIssuingIntegrationTest extends AbstractDocumentIntegrationTest {

    @Autowired DocumentStore store;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billdoc");
        clockAt("2026-12-01T10:00:00Z");
    }

    private String chargeInFlight() {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String ref = ref("tc", 0, 1);
        insertPayment(ref, "TRIAL_CONVERSION", 39900, "PENDING", 1);
        fake.seedTransaction(ref, 39900, ownerEmail(), "success");
        return ref;
    }

    private void deliverSuccess(String ref) throws Exception {
        assertThat(signedHook(chargeBody("charge.success", 11, ref, 39900, "success")).getStatus()).isEqualTo(200);
        drainWorker();
    }

    // ------------------------------------------------------------------------------------------ the trigger

    @Test
    void aVerifiedSuccessfulCharge_issuesOneInvoiceAndOneReceipt_inTheLedgerTransaction_andQueuesTheNotification() throws Exception {
        String ref = chargeInFlight();
        deliverSuccess(ref);
        long pid = scalar("SELECT id FROM master.billing_payments WHERE reference = ?", ref);
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
        assertThat(documents("payment_id = ?", pid)).isEqualTo(2);
        assertThat(numberOf(pid, "INVOICE")).isEqualTo("SUB-2026-000001");
        assertThat(numberOf(pid, "RECEIPT")).isEqualTo("REC-2026-000001");
        assertThat(string("SELECT net_pesewas || '/' || tax_pesewas || '/' || total_pesewas || '/' || currency FROM master.billing_documents WHERE id = ?",
                documentId(pid, "INVOICE"))).isEqualTo("39900/0/39900/GHS");
        assertThat(string("SELECT tenant_id || '/' || tenant_slug FROM master.billing_documents WHERE id = ?", documentId(pid, "RECEIPT")))
                .isEqualTo(tenantId + "/billdoc");
        assertThat(string("SELECT plan_code || '/' || plan_interval FROM master.billing_documents WHERE id = ?", documentId(pid, "INVOICE"))).endsWith("/MONTHLY");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'INVOICE_AVAILABLE' AND tenant_id = ?", tenantId)).isEqualTo(2);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE dedupe_key IN ('invoice-available:" + documentId(pid, "INVOICE")
                + "', 'invoice-available:" + documentId(pid, "RECEIPT") + "')")).isEqualTo(2);
        assertThat(string("SELECT payload->>'documentType' || ' ' || (payload->>'invoiceNumber') FROM master.billing_outbox WHERE dedupe_key = ?",
                "invoice-available:" + documentId(pid, "INVOICE"))).isEqualTo("INVOICE SUB-2026-000001");
    }

    @Test
    void aReplayOfTheWebhook_andARequeuedEvent_issueNothingMore_noNumberIsBurnt() throws Exception {
        String ref = chargeInFlight();
        deliverSuccess(ref);
        deliverSuccess(ref);
        exec("UPDATE master.billing_webhook_events SET status = 'RECEIVED', next_attempt_at = now()");
        drainWorker();
        assertThat(documents("tenant_id = ?", tenantId)).isEqualTo(2);
        assertThat(scalar("SELECT next_value FROM master.billing_document_counters WHERE type = 'INVOICE' AND year = 2026")).isEqualTo(2);
        assertThat(scalar("SELECT next_value FROM master.billing_document_counters WHERE type = 'RECEIPT' AND year = 2026")).isEqualTo(2);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'INVOICE_AVAILABLE'")).isEqualTo(2);
    }

    @Test
    void issuingTwiceInOneTransaction_isIdempotent() {
        long pid = successPayment(ref("rn", 1, 1), "RENEWAL", 14900);
        tx(() -> {
            assertThat(issuer.issueForPayment(pid)).hasSize(2);
            assertThat(issuer.issueForPayment(pid)).isEmpty();
            return null;
        });
        assertThat(documents("payment_id = ?", pid)).isEqualTo(2);
        assertThat(scalar("SELECT next_value FROM master.billing_document_counters WHERE type = 'INVOICE'")).isEqualTo(2);
    }

    @Test
    void theListenersRunInTheCallersTransaction_aFailureRollsTheLedgerChangeBack_andReturnsTheNumbers() throws Exception {
        String ref = chargeInFlight();
        // a stranger row already holds the number the invoice would take: the insert fails, so the WHOLE apply must roll back
        long other = payment(tenantId, slug, ownerEmail(), ref("rn", 9, 1), "RENEWAL", 100, "SUCCESS", null, null);
        exec("ALTER TABLE master.billing_documents DISABLE TRIGGER USER");
        exec("INSERT INTO master.billing_documents (type, number, tenant_id, payment_id, issued_at, net_pesewas, total_pesewas, line_items) "
                + "VALUES ('INVOICE', 'SUB-2026-000001', ?, ?, now(), 100, 100, '[]'::jsonb)", tenantId, other);
        exec("ALTER TABLE master.billing_documents ENABLE TRIGGER USER");
        assertThat(signedHook(chargeBody("charge.success", 11, ref, 39900, "success")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(paymentStatus(ref)).as("the ledger change rolled back with the failed issuing").isEqualTo("PENDING");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("TRIALING");
        assertThat(documents("payment_id = (SELECT id FROM master.billing_payments WHERE reference = ?)", ref)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_document_counters WHERE type = 'RECEIPT'")).as("no number leaked").isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'INVOICE_AVAILABLE'")).isZero();
        // the stranger goes away: the retry succeeds and takes the very same number
        exec("ALTER TABLE master.billing_documents DISABLE TRIGGER USER");
        exec("DELETE FROM master.billing_documents WHERE payment_id = ?", other);
        exec("ALTER TABLE master.billing_documents ENABLE TRIGGER USER");
        exec("UPDATE master.billing_webhook_events SET status = 'RECEIVED', next_attempt_at = now(), attempts = 0");
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("SUCCESS");
        assertThat(numberOf(scalar("SELECT id FROM master.billing_payments WHERE reference = ?", ref), "INVOICE")).isEqualTo("SUB-2026-000001");
    }

    @Test
    void aCompletedRefundAtPaystack_issuesTheCreditNote_throughTheLedgerPath_andAReplayAddsNone() throws Exception {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        String ref = ref("tc", 0, 1);
        long pid = successPayment(ref, "TRIAL_CONVERSION", 39900);
        issue(pid);
        fake.seedTransaction(ref, 39900, ownerEmail(), "success");
        scalar("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas) VALUES (?,?, 'TEST', 'sub-rf-t-501', 10000) RETURNING id", tenantId, pid);
        long rid = fake.createRefundAtPaystack(ref, 10000, "sub-rf-t-501", "processed");
        String body = "{\"event\":\"refund.processed\",\"data\":{\"status\":\"processed\",\"transaction_reference\":\"" + ref + "\",\"refund_reference\":\"" + rid
                + "\",\"amount\":10000,\"currency\":\"GHS\"}}";
        assertThat(signedHook(body).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(documents("type = 'CREDIT_NOTE' AND tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(string("SELECT number || '/' || total_pesewas FROM master.billing_documents WHERE type = 'CREDIT_NOTE'")).isEqualTo("CN-2026-000001/-10000");
        exec("UPDATE master.billing_webhook_events SET status = 'RECEIVED', next_attempt_at = now()");
        drainWorker();
        assertThat(documents("type = 'CREDIT_NOTE'")).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------ never issued (BR-04)

    @Test
    void noDocumentForAFailedPendingOrAbandonedPayment_orACardVerificationHold() {
        for (String status : List.of("FAILED", "PENDING", "ABANDONED", "INITIATED")) {
            long p = payment(tenantId, slug, ownerEmail(), ref("rn", 20 + List.of("FAILED", "PENDING", "ABANDONED", "INITIATED").indexOf(status), 1), "RENEWAL", 5000, status, null, null);
            assertThat(issue(p)).as(status).isEmpty();
            exec("UPDATE master.billing_payments SET status = 'FAILED' WHERE id = ? AND status IN ('INITIATED', 'PENDING')", p);
        }
        long hold = payment(tenantId, slug, ownerEmail(), "sub-card-t-abcdefghijklmnopqrstuvwx", "CARD_VERIFY", 100, "SUCCESS", null, null);
        assertThat(issue(hold)).isEmpty();
        assertThat(issue(987654321L)).as("an unknown payment").isEmpty();
        assertThat(documents("tenant_id = ?", tenantId)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_document_counters")).isZero();
    }

    @Test
    void aFailedChargeThroughTheLedger_issuesNothing_andAMANUALTenantHasNoDocuments() throws Exception {
        putSubscription("TRIALING", "PENDING", "FULL", "PAYSTACK");
        String ref = ref("tc", 0, 1);
        insertPayment(ref, "TRIAL_CONVERSION", 39900, "PENDING", 1);
        fake.seedTransaction(ref, 39900, ownerEmail(), "failed");
        assertThat(signedHook(chargeBody("charge.failed", 13, ref, 39900, "failed")).getStatus()).isEqualTo(200);
        drainWorker();
        assertThat(paymentStatus(ref)).isEqualTo("FAILED");
        assertThat(documents("tenant_id = ?", tenantId)).isZero();
        putSubscription("ACTIVE", "NONE", "FULL", "MANUAL"); // complimentary / MANUAL: no charge, no payment, no document
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND status = 'SUCCESS'", tenantId)).isZero();
        assertThat(documents("tenant_id = ?", tenantId)).isZero();
    }

    // ------------------------------------------------------------------------------------------ concurrency and numbering

    @Test
    void twoWorkersRacingToIssueTheSamePayment_issueExactlyOneInvoiceAndOneReceipt_andBurnNoNumber() throws Exception {
        long pid = successPayment(ref("rn", 1, 1), "RENEWAL", 39900);
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CyclicBarrier go = new CyclicBarrier(threads);
        try {
            List<Future<List<Long>>> fs = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                fs.add(pool.submit(() -> {
                    go.await(20, TimeUnit.SECONDS);
                    return issue(pid);
                }));
            }
            int issuedBy = 0;
            for (Future<List<Long>> f : fs) {
                if (!f.get(60, TimeUnit.SECONDS).isEmpty()) {
                    issuedBy++;
                }
            }
            assertThat(issuedBy).as("exactly one worker issued").isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(documents("payment_id = ?", pid)).isEqualTo(2);
        assertThat(scalar("SELECT next_value FROM master.billing_document_counters WHERE type = 'INVOICE'")).isEqualTo(2);
        assertThat(scalar("SELECT next_value FROM master.billing_document_counters WHERE type = 'RECEIPT'")).isEqualTo(2);
    }

    @Test
    void fiftyParallelIssues_giveFiftyDistinctConsecutiveNumbersPerType() throws Exception {
        List<Long> payments = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            payments.add(successPayment(ref("rn", 100 + i, 1), "RENEWAL", 10000 + i));
        }
        ExecutorService pool = Executors.newFixedThreadPool(12);
        try {
            List<Future<List<Long>>> fs = new ArrayList<>();
            for (long p : payments) {
                fs.add(pool.submit(() -> issue(p)));
            }
            for (Future<List<Long>> f : fs) {
                assertThat(f.get(120, TimeUnit.SECONDS)).hasSize(2);
            }
        } finally {
            pool.shutdownNow();
        }
        for (String type : List.of("INVOICE", "RECEIPT")) {
            Set<Integer> seen = new TreeSet<>();
            for (String n : jdbcStrings("SELECT number FROM master.billing_documents WHERE type = '" + type + "'")) {
                seen.add(Integer.parseInt(n.substring(n.lastIndexOf('-') + 1)));
            }
            assertThat(seen).as(type).hasSize(50).first().isEqualTo(1);
            assertThat(seen).last().isEqualTo(50);
            assertThat(scalar("SELECT next_value FROM master.billing_document_counters WHERE type = ?", type)).isEqualTo(51);
        }
        assertThat(scalar("SELECT count(DISTINCT number) FROM master.billing_documents")).isEqualTo(100);
    }

    private static List<String> jdbcStrings(String sql) {
        List<String> out = new ArrayList<>();
        try (java.sql.Connection c = com.example.perfume_budget.support.PostgresTestDatabase.connect(); java.sql.Statement s = c.createStatement();
             java.sql.ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    @Test
    void aRolledBackAllocation_givesItsNumberBack() {
        long first = tx(() -> numbers.allocateCounter(DocumentType.INVOICE, 2026));
        assertThat(first).isEqualTo(1);
        assertThatThrownBy(() -> tx(() -> {
            assertThat(numbers.allocateCounter(DocumentType.INVOICE, 2026)).isEqualTo(2);
            throw new IllegalStateException("rolled back");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(tx(() -> numbers.allocateCounter(DocumentType.INVOICE, 2026))).as("the rolled-back number 2 is taken again").isEqualTo(2);
        assertThat(numbers.next(DocumentType.INVOICE, 2026)).isEqualTo(3);
    }

    @Test
    void theCounterResetsEachYear_theYearIsTheUtcYearOfTheIssueInstant() {
        clockAt("2026-12-31T23:59:59Z");
        long a = successPayment(ref("rn", 1, 1), "RENEWAL", 10000);
        issue(a);
        clockAt("2027-01-01T00:00:00Z");
        long b = successPayment(ref("rn", 2, 1), "RENEWAL", 10000);
        issue(b);
        long c = successPayment(ref("rn", 3, 1), "RENEWAL", 10000);
        issue(c);
        assertThat(numberOf(a, "INVOICE")).isEqualTo("SUB-2026-000001");
        assertThat(numberOf(b, "INVOICE")).isEqualTo("SUB-2027-000001");
        assertThat(numberOf(c, "INVOICE")).isEqualTo("SUB-2027-000002");
        assertThat(numberOf(b, "RECEIPT")).isEqualTo("REC-2027-000001");
        assertThat(scalar("SELECT next_value FROM master.billing_document_counters WHERE type = 'INVOICE' AND year = 2026")).isEqualTo(2);
    }

    @Test
    void aFormatChange_affectsOnlyNewDocuments_andTheNumberPreviewsAreTheRealCounters() throws Exception {
        long a = successPayment(ref("rn", 1, 1), "RENEWAL", 10000);
        issue(a);
        exec("UPDATE master.billing_settings SET invoice_number_format = 'INV/{YYYY}/{NNNNNN}', receipt_number_format = 'RCT-{NNNNNN}-{YYYY}'");
        long b = successPayment(ref("rn", 2, 1), "RENEWAL", 10000);
        issue(b);
        assertThat(numberOf(a, "INVOICE")).isEqualTo("SUB-2026-000001");
        assertThat(numberOf(b, "INVOICE")).isEqualTo("INV/2026/000002");
        assertThat(numberOf(b, "RECEIPT")).isEqualTo("RCT-000002-2026");
        assertThat(numberOf(a, "RECEIPT")).isEqualTo("REC-2026-000001");
        // the settings view previews what the NEXT document would be: the counter, not a constant 1
        var preview = body(asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(SETTINGS), null)).at("/data/numberPreviews");
        assertThat(preview.get("INVOICE").asText()).isEqualTo("INV/2026/000003");
        assertThat(preview.get("RECEIPT").asText()).isEqualTo("RCT-000003-2026");
        assertThat(preview.get("CREDIT_NOTE").asText()).isEqualTo("CN-2026-000001");
    }

    @Test
    void hostileButValidFormats_areNumberedLiterally_repeatedTokensEachSubstituted() {
        exec("UPDATE master.billing_settings SET invoice_number_format = '../../{NNNNNN}', receipt_number_format = '{NNNNNN}{NNNNNN}-{YYYY}{YYYY}'");
        long a = successPayment(ref("rn", 1, 1), "RENEWAL", 10000);
        issue(a);
        assertThat(numberOf(a, "INVOICE")).isEqualTo("../../000001");
        assertThat(numberOf(a, "RECEIPT")).isEqualTo("000001000001-20262026");
        exec("UPDATE master.billing_settings SET invoice_number_format = '%s$1{NNNNNN}\\\\1'");
    }

    @Test
    void aSevenDigitCounterGrowsBeyondSixDigits_neverTruncates() {
        exec("ALTER TABLE master.billing_document_counters DISABLE TRIGGER USER");
        exec("INSERT INTO master.billing_document_counters (type, year, next_value) VALUES ('INVOICE', 2026, 999999)");
        exec("ALTER TABLE master.billing_document_counters ENABLE TRIGGER USER");
        long a = successPayment(ref("rn", 1, 1), "RENEWAL", 10000);
        long b = successPayment(ref("rn", 2, 1), "RENEWAL", 10000);
        issue(a);
        issue(b);
        assertThat(numberOf(a, "INVOICE")).isEqualTo("SUB-2026-999999");
        assertThat(numberOf(b, "INVOICE")).isEqualTo("SUB-2026-1000000");
    }

    // ------------------------------------------------------------------------------------------ snapshots, tax, identity

    @Test
    void withEverythingEmpty_theDocumentCarriesOnlyWhatExists_noTax_noIdentityKeys() {
        long a = successPayment(ref("rn", 1, 1), "RENEWAL", 39900);
        issue(a);
        long id = documentId(a, "INVOICE");
        assertThat(string("SELECT business_snapshot::text FROM master.billing_documents WHERE id = ?", id)).isEqualTo("{}");
        assertThat(string("SELECT coalesce(tax_rate_bps::text, 'null') || '/' || tax_pesewas FROM master.billing_documents WHERE id = ?", id)).isEqualTo("null/0");
        assertThat(string("SELECT member_snapshot->>'ownerEmail' FROM master.billing_documents WHERE id = ?", id)).isEqualTo(ownerEmail());
        assertThat(string("SELECT member_snapshot->>'shopName' FROM master.billing_documents WHERE id = ?", id)).isEqualTo("billdoc");
        assertThat(string("SELECT member_snapshot->>'ownerName' FROM master.billing_documents WHERE id = ?", id)).isEqualTo("billdoc admin");
        assertThat(string("SELECT jsonb_exists(member_snapshot, 'billingAddress') FROM master.billing_documents WHERE id = ?", id)).isEqualTo("f");
    }

    @Test
    void withATaxRate_theDocumentExtractsTheTaxFromTheCharge_andSnapshotsTheTreatment() {
        exec("UPDATE master.billing_settings SET tax_rate_bps = 1500, tax_label = 'VAT', tax_inclusive = TRUE, business_name = 'Example Business Ltd', "
                + "business_address = '1 Example Street, Accra', business_tin = 'C0000000000', business_email = 'billing@business.example', "
                + "business_phone = '+233200000000', invoice_footer_text = 'Thank you for your business.'");
        long a = successPayment(ref("rn", 1, 1), "RENEWAL", 39900);
        issue(a);
        long id = documentId(a, "RECEIPT");
        assertThat(string("SELECT net_pesewas || '/' || tax_pesewas || '/' || total_pesewas || '/' || tax_rate_bps || '/' || tax_inclusive || '/' || tax_label "
                + "FROM master.billing_documents WHERE id = ?", id)).isEqualTo("34696/5204/39900/1500/true/VAT");
        assertThat(string("SELECT line_items->0->>'amountPesewas' FROM master.billing_documents WHERE id = ?", id)).as("the line is the net").isEqualTo("34696");
        assertThat(string("SELECT business_snapshot::text FROM master.billing_documents WHERE id = ?", id)).contains("Example Business Ltd").contains("C0000000000")
                .contains("Thank you for your business.").contains("+233200000000");
        // a blank-but-present setting and a zero rate are as good as empty
        exec("UPDATE master.billing_settings SET tax_rate_bps = 0, business_name = '   ', business_tin = ''");
        long b = successPayment(ref("rn", 2, 1), "RENEWAL", 39900);
        issue(b);
        assertThat(string("SELECT coalesce(tax_rate_bps::text, 'null') || '/' || tax_pesewas FROM master.billing_documents WHERE id = ?", documentId(b, "INVOICE"))).isEqualTo("null/0");
        assertThat(string("SELECT jsonb_exists(business_snapshot, 'name') FROM master.billing_documents WHERE id = ?", documentId(b, "INVOICE"))).isEqualTo("f");
        assertThat(string("SELECT jsonb_exists(business_snapshot, 'tin') FROM master.billing_documents WHERE id = ?", documentId(b, "INVOICE"))).isEqualTo("f");
        assertThat(string("SELECT business_snapshot->>'address' FROM master.billing_documents WHERE id = ?", documentId(b, "INVOICE"))).isEqualTo("1 Example Street, Accra");
    }

    @Test
    void aTaxRateWithoutALabel_isLabelledTax_andAnExclusiveSettingIsSnapshotted() {
        exec("UPDATE master.billing_settings SET tax_rate_bps = 1250, tax_label = NULL, tax_inclusive = FALSE");
        long a = successPayment(ref("rn", 1, 1), "RENEWAL", 16764);
        issue(a);
        assertThat(string("SELECT net_pesewas || '/' || tax_pesewas || '/' || tax_label || '/' || tax_inclusive FROM master.billing_documents WHERE id = ?",
                documentId(a, "INVOICE"))).isEqualTo("14901/1863/Tax/false");
    }

    @Test
    void laterSettingOrMemberEdits_neverAlterAnIssuedDocument_andTheRowIsImmutableInTheDatabase() throws Exception {
        exec("UPDATE master.billing_settings SET business_name = 'Before Ltd', tax_rate_bps = 1500, tax_label = 'VAT'");
        long a = successPayment(ref("rn", 1, 1), "RENEWAL", 39900);
        issue(a);
        long id = documentId(a, "INVOICE");
        String before = string("SELECT row_to_json(d)::text FROM master.billing_documents d WHERE id = ?", id);
        exec("UPDATE master.billing_settings SET business_name = 'After Ltd', tax_rate_bps = NULL, invoice_number_format = 'ZZZ-{NNNNNN}'");
        exec("UPDATE master.tenants SET display_name = 'Renamed Shop', owner_email = 'renamed@billing.test' WHERE id = ?", tenantId);
        exec("UPDATE " + "tenant_billdoc.users SET full_name = 'Renamed Owner' WHERE email = ?", "admin@billdoc.test");
        try {
            assertThat(string("SELECT row_to_json(d)::text FROM master.billing_documents d WHERE id = ?", id)).isEqualTo(before);
            assertThat(DocumentViews.of(store.findOfTenant(tenantId, id).orElseThrow())
                    .member().get("shopName")).isEqualTo("billdoc");
            for (String sql : List.of("UPDATE master.billing_documents SET total_pesewas = 1 WHERE id = ?", "UPDATE master.billing_documents SET number = 'X' WHERE id = ?",
                    "DELETE FROM master.billing_documents WHERE id = ?", "UPDATE master.billing_documents SET member_snapshot = '{}'::jsonb WHERE id = ?")) {
                final String s = sql;
                assertThatThrownBy(() -> exec(s, id)).as(sql).hasMessageContaining("append-only");
            }
            assertThatThrownBy(() -> exec("TRUNCATE master.billing_documents CASCADE")).hasMessageContaining("append-only");
        } finally {
            exec("UPDATE master.tenants SET display_name = 'billdoc', owner_email = 'admin@billdoc.test' WHERE id = ?", tenantId);
            exec("UPDATE tenant_billdoc.users SET full_name = 'billdoc admin' WHERE email = ?", "admin@billdoc.test");
        }
    }

    @Test
    void theCountersAreGuarded_onlyForwardByOne_neverDeletedOrTruncated_andTheRedactionTableIsInsertOnly() {
        long a = successPayment(ref("rn", 1, 1), "RENEWAL", 10000);
        issue(a);
        assertThatThrownBy(() -> exec("UPDATE master.billing_document_counters SET next_value = 1 WHERE type = 'INVOICE'")).hasMessageContaining("forward");
        assertThatThrownBy(() -> exec("UPDATE master.billing_document_counters SET next_value = 9 WHERE type = 'INVOICE'")).hasMessageContaining("forward");
        assertThatThrownBy(() -> exec("DELETE FROM master.billing_document_counters")).hasMessageContaining("never deleted");
        assertThatThrownBy(() -> exec("TRUNCATE master.billing_document_counters")).hasMessageContaining("append-only");
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_document_counters (type, year, next_value) VALUES ('INVOICE', 2030, 7)")).hasMessageContaining("first number");
        exec("UPDATE master.billing_document_counters SET next_value = next_value + 1 WHERE type = 'INVOICE'"); // +1 is the allocation itself
    }

    @Test
    void theDocumentTableRefusesInconsistentRows() {
        long p = successPayment(ref("rn", 1, 1), "RENEWAL", 10000);
        String base = "INSERT INTO master.billing_documents (type, number, tenant_id, payment_id, issued_at, net_pesewas, tax_pesewas, total_pesewas, line_items, tax_rate_bps) VALUES ";
        assertThatThrownBy(() -> exec(base + "('INVOICE', 'A1', ?, ?, now(), 100, 5, 100, '[]'::jsonb, 1500)", tenantId, p)).as("net + tax = total").isNotNull();
        assertThatThrownBy(() -> exec(base + "('INVOICE', 'A2', ?, ?, now(), 95, 5, 100, '[]'::jsonb, NULL)", tenantId, p)).as("no rate no tax").isNotNull();
        assertThatThrownBy(() -> exec(base + "('INVOICE', 'A3', ?, ?, now(), -100, 0, -100, '[]'::jsonb, NULL)", tenantId, p)).as("a sale is positive").isNotNull();
        assertThatThrownBy(() -> exec(base + "('CREDIT_NOTE', 'A4', ?, NULL, now(), 100, 0, 100, '[]'::jsonb, NULL)", tenantId)).as("a credit note is negative").isNotNull();
    }

    // ------------------------------------------------------------------------------------------ refunds and credit notes

    private long refund(long paymentId, long amount) {
        long refundId = scalar("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas, status) VALUES (?,?, 'TEST', ?, ?, 'COMPLETED') RETURNING id",
                tenantId, paymentId, "sub-rf-t-" + SEQ.incrementAndGet() + "-" + amount, amount);
        return scalar("INSERT INTO master.billing_adjustments (tenant_id, payment_id, refund_id, type, amount_pesewas, actor_type) VALUES (?,?,?, 'REFUND', ?, 'SYSTEM') RETURNING id",
                tenantId, paymentId, refundId, -amount);
    }

    private void publishRefund(long paymentId, long adjustmentId, long amount) {
        tx(() -> issuer.issueCreditNote(adjustmentId));
    }

    @Test
    void creditNotes_ofAPartialAndTheRemainingRefund_addUpToTheInvoiceExactly_caseAOfTheContract() {
        exec("UPDATE master.billing_settings SET tax_rate_bps = 1500, tax_label = 'VAT'");
        long p = successPayment(ref("rn", 1, 1), "RENEWAL", 39900);
        issue(p);
        long invoice = documentId(p, "INVOICE");
        long a1 = refund(p, 10000);
        publishRefund(p, a1, 10000);
        long a2 = refund(p, 29900);
        publishRefund(p, a2, 29900);
        publishRefund(p, a2, 29900); // a replay of the event: still one credit note per adjustment
        List<String> rows = jdbcStrings("SELECT number || '/' || net_pesewas || '/' || tax_pesewas || '/' || total_pesewas || '/' || related_document_id || '/' || coalesce(payment_id::text, 'null') "
                + "FROM master.billing_documents WHERE type = 'CREDIT_NOTE' ORDER BY id");
        assertThat(rows).containsExactly("CN-2026-000001/-8696/-1304/-10000/" + invoice + "/null", "CN-2026-000002/-26000/-3900/-29900/" + invoice + "/null");
        assertThat(string("SELECT sum(net_pesewas) + sum(tax_pesewas) FROM master.billing_documents WHERE type = 'CREDIT_NOTE'")).isEqualTo("-39900");
        assertThat(string("SELECT line_items->0->>'description' FROM master.billing_documents WHERE adjustment_id = ?", a1)).isEqualTo("Refund of part of invoice SUB-2026-000001");
        assertThat(string("SELECT line_items->0->>'description' FROM master.billing_documents WHERE adjustment_id = ?", a2)).isEqualTo("Refund of invoice SUB-2026-000001");
        assertThat(string("SELECT tax_rate_bps || '/' || tax_label FROM master.billing_documents WHERE adjustment_id = ?", a1)).isEqualTo("1500/VAT");
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE payload->>'documentType' = 'CREDIT_NOTE'")).isEqualTo(2);
    }

    @Test
    void creditNotes_caseBOfTheContract_threeThirdsOfAHundred() {
        exec("UPDATE master.billing_settings SET tax_rate_bps = 1500");
        // net 87 / tax 13 on a total of 100: charge 100 at 15% inclusive is 87 / 13
        long p = successPayment(ref("rn", 1, 1), "RENEWAL", 100);
        issue(p);
        assertThat(string("SELECT net_pesewas || '/' || tax_pesewas FROM master.billing_documents WHERE payment_id = ? AND type = 'INVOICE'", p)).isEqualTo("87/13");
        for (long amount : new long[]{33, 33, 34}) {
            publishRefund(p, refund(p, amount), amount);
        }
        assertThat(jdbcStrings("SELECT net_pesewas || '/' || tax_pesewas FROM master.billing_documents WHERE type = 'CREDIT_NOTE' ORDER BY id"))
                .containsExactly("-29/-4", "-29/-4", "-29/-5");
    }

    @Test
    void aRefundOfAPaymentWithoutAnInvoice_getsAStandaloneCreditNote_andAnUnknownOrPositiveAdjustmentGetsNone() {
        long p = payment(tenantId, slug, ownerEmail(), ref("rn", 1, 1), "RENEWAL", 5000, "SUCCESS", null, null);
        long a = refund(p, 2000);
        publishRefund(p, a, 2000);
        assertThat(string("SELECT total_pesewas || '/' || coalesce(related_document_id::text, 'null') || '/' || (line_items->0->>'description') FROM master.billing_documents WHERE adjustment_id = ?", a))
                .startsWith("-2000/null/Refund of payment sub-t-");
        assertThat(tx(() -> issuer.issueCreditNote(424242))).isEmpty();
        assertThat(documents("type = 'CREDIT_NOTE'")).isEqualTo(1);
    }

    @Test
    void aSecondCreditNoteIsUniquePerAdjustment_inTheDatabaseToo() {
        long p = successPayment(ref("rn", 1, 1), "RENEWAL", 5000);
        issue(p);
        long a = refund(p, 1000);
        publishRefund(p, a, 1000);
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_documents (type, number, tenant_id, adjustment_id, issued_at, net_pesewas, total_pesewas, line_items) "
                + "VALUES ('CREDIT_NOTE', 'CN-DUP', ?, ?, now(), -1000, -1000, '[]'::jsonb)", tenantId, a)).hasMessageContaining("uq_bdoc_adjustment");
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_documents (type, number, tenant_id, payment_id, issued_at, net_pesewas, total_pesewas, line_items) "
                + "VALUES ('INVOICE', 'SUB-DUP', ?, ?, now(), 5000, 5000, '[]'::jsonb)", tenantId, p)).hasMessageContaining("uq_bdoc_payment_type");
    }

    // ------------------------------------------------------------------------------------------ descriptions

    @Test
    void theLineDescriptionNamesThePlanAndPeriod_andAnUpgradeNamesBothPlans() {
        long a = successPayment(ref("rn", 1, 1), "RENEWAL", 39900);
        issue(a);
        String planName = string("SELECT plan_name FROM master.billing_documents WHERE id = ?", documentId(a, "INVOICE"));
        assertThat(string("SELECT line_items->0->>'description' FROM master.billing_documents WHERE id = ?", documentId(a, "INVOICE")))
                .isEqualTo(planName + " plan, monthly, 1 Jan 2027 to 1 Feb 2027");
        // an upgrade: the previous invoice's plan is the "from"
        exec("UPDATE master.tenants SET plan_id = (SELECT id FROM master.plans WHERE id <> (SELECT plan_id FROM master.tenants WHERE id = ?) ORDER BY id LIMIT 1) WHERE id = ?", tenantId, tenantId);
        long u = payment(tenantId, slug, ownerEmail(), ref("up", 1, 1), "UPGRADE", 5000, "SUCCESS", "2027-01-01T00:00:00Z", "2027-02-01T00:00:00Z");
        issue(u);
        assertThat(string("SELECT line_items->0->>'description' FROM master.billing_documents WHERE id = ?", documentId(u, "INVOICE")))
                .startsWith("Upgrade from " + planName + " to ").contains(", prorated ").endsWith(" to 1 Feb 2027");
        exec("UPDATE master.tenants SET plan_id = " + com.example.perfume_budget.support.TestPlans.SCALE_ID + " WHERE id = ?", tenantId);
    }
}
