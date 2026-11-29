package com.example.perfume_budget.platform.billing.ledger;

import com.example.perfume_budget.platform.billing.AbstractLedgerIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * AC1, AC2, AC12 / S6 / contract 21 item 23: immutability and uniqueness are enforced IN THE DATABASE. Every forbidden update or
 * delete is attempted through JDBC and must fail; the backfill of the migration is run against populated data.
 */
class BillingLedgerSchemaIntegrationTest extends AbstractLedgerIntegrationTest {

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billledger");
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
    }

    private void refused(String sql, Object... args) {
        assertThatThrownBy(() -> exec(sql, args)).as(sql).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void auditLog_isAppendOnly_updateDeleteAndTruncateAreRefused() {
        exec("INSERT INTO master.billing_audit_log (actor_type, action) VALUES ('SYSTEM', 'TEST_ROW')");
        refused("UPDATE master.billing_audit_log SET action = 'CHANGED'");
        refused("UPDATE master.billing_audit_log SET reason = 'x'");
        refused("DELETE FROM master.billing_audit_log");
        refused("TRUNCATE master.billing_audit_log");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'TEST_ROW'")).isEqualTo(1);
    }

    @Test
    void adjustments_areInsertOnly() {
        long p = insertPayment(ref("tc", 0, 1), "TRIAL_CONVERSION", 39900, "SUCCESS", 1);
        exec("INSERT INTO master.billing_adjustments (tenant_id, payment_id, type, amount_pesewas, actor_type) VALUES (?,?, 'REFUND', -100, 'SYSTEM')", tenantId, p);
        refused("UPDATE master.billing_adjustments SET amount_pesewas = -1");
        refused("DELETE FROM master.billing_adjustments");
        refused("TRUNCATE master.billing_adjustments");
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_adjustments")).isEqualTo(-100);
    }

    @Test
    void documents_areImmutable_numberUnique_oneInvoiceAndOneReceiptPerPayment() {
        long p = insertPayment(ref("tc", 0, 1), "TRIAL_CONVERSION", 39900, "SUCCESS", 1);
        String ins = "INSERT INTO master.billing_documents (type, number, tenant_id, payment_id, issued_at, net_pesewas, tax_pesewas, total_pesewas) "
                + "VALUES (?,?,?,?, now(), 34696, 5204, 39900)";
        exec(ins, "INVOICE", "SUB-2026-000001", tenantId, p);
        exec(ins, "RECEIPT", "REC-2026-000001", tenantId, p);
        refused(ins, "INVOICE", "SUB-2026-000002", tenantId, p);     // a second invoice of the same payment
        refused(ins, "RECEIPT", "SUB-2026-000001", tenantId, p);     // a duplicate number
        refused("UPDATE master.billing_documents SET net_pesewas = 1");
        refused("DELETE FROM master.billing_documents");
        refused("TRUNCATE master.billing_documents");
        refused("INSERT INTO master.billing_documents (type, number, tenant_id, issued_at, net_pesewas, total_pesewas) VALUES ('INVOICE','X-1',?, now(), 1, 1)", tenantId);
    }

    @Test
    void payments_neverChangeAmountCurrencyReferenceTenantPurposeEnvironment_andAreNeverDeleted() {
        insertPayment(ref("tc", 0, 1), "TRIAL_CONVERSION", 39900, "PENDING", 1);
        refused("UPDATE master.billing_payments SET amount_pesewas = 1");
        refused("UPDATE master.billing_payments SET currency = 'USD'");
        refused("UPDATE master.billing_payments SET reference = 'sub-t-1-tc-0-9'");
        refused("UPDATE master.billing_payments SET tenant_id = tenant_id + 1");
        refused("UPDATE master.billing_payments SET purpose = 'RENEWAL'");
        refused("UPDATE master.billing_payments SET environment = 'LIVE'");
        refused("UPDATE master.billing_payments SET customer_email = 'x@y.z'");
        refused("DELETE FROM master.billing_payments");
        assertThat(scalar("SELECT amount_pesewas FROM master.billing_payments")).isEqualTo(39900);
    }

    @Test
    void paymentStatus_movesOnlyForward_successIsTerminal_failedToSuccessIsAllowed() {
        String r = ref("tc", 0, 1);
        long id = insertPayment(r, "TRIAL_CONVERSION", 39900, "INITIATED", 1);
        exec("UPDATE master.billing_payments SET status = 'PENDING' WHERE id = ?", id);
        refused("UPDATE master.billing_payments SET status = 'INITIATED' WHERE id = ?", id);   // backwards
        exec("UPDATE master.billing_payments SET status = 'FAILED' WHERE id = ?", id);
        refused("UPDATE master.billing_payments SET status = 'PENDING' WHERE id = ?", id);
        exec("UPDATE master.billing_payments SET status = 'SUCCESS' WHERE id = ?", id);        // FAILED -> SUCCESS (verified provider data)
        refused("UPDATE master.billing_payments SET status = 'FAILED' WHERE id = ?", id);      // SUCCESS is terminal
        refused("UPDATE master.billing_payments SET status = 'PENDING' WHERE id = ?", id);
        refused("UPDATE master.billing_payments SET status = 'ABANDONED' WHERE id = ?", id);
        assertThat(paymentStatus(r)).isEqualTo("SUCCESS");
    }

    @Test
    void referenceIsUniquePerEnvironment_theSameReferenceInTheOtherEnvironmentIsAllowed() {
        String r = ref("tc", 0, 1);
        insertPayment(r, "TRIAL_CONVERSION", 100, "SUCCESS", 1);
        refused("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, customer_email) "
                + "VALUES (?,?,?, 'TEST', ?, 'TRIAL_CONVERSION', 100, 'a@b.c')", tenantId, slug, "a@b.c", r);
        exec("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, customer_email) "
                + "VALUES (?,?,?, 'LIVE', ?, 'TRIAL_CONVERSION', 100, 'a@b.c')", tenantId, slug, "a@b.c", r);
    }

    @Test
    void onlyOnePaymentOfASubscriptionIsInFlight_aPartialUniqueIndex_notOnlyCode() {
        insertPayment(ref("rn", 1, 1), "RENEWAL", 100, "PENDING", 1);
        assertThatThrownBy(() -> insertPayment(ref("rn", 1, 2), "RETRY", 100, "INITIATED", 2)).isInstanceOf(IllegalStateException.class);
        // a finished one does not count, and a card verification hold is not a subscription charge
        insertPayment(ref("rn", 0, 1), "RENEWAL", 100, "FAILED", 1);
        exec("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, customer_email, status) "
                + "VALUES (?,?,?, 'TEST', 'sub-card-t-abcdefghijklmnopqrstuvwx', 'CARD_VERIFY', 100, 'a@b.c', 'PENDING')", tenantId, slug, "a@b.c");
        exec("UPDATE master.billing_payments SET status = 'SUCCESS' WHERE reference = ?", ref("rn", 1, 1));
        insertPayment(ref("rn", 1, 2), "RETRY", 100, "INITIATED", 2);
    }

    @Test
    void checkConstraints_currencyGhs_positiveAmount_prefix_environment_status() {
        for (String bad : new String[]{"currency = 'USD'", "amount_pesewas = 0", "amount_pesewas = -5"}) {
            String sql = "INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, customer_email, currency) "
                    + "VALUES (?,?,?, 'TEST', 'sub-t-1-tc-0-7', 'TRIAL_CONVERSION', "
                    + (bad.startsWith("amount") ? bad.substring(bad.indexOf('=') + 1).trim() : "100") + ", 'a@b.c', "
                    + (bad.startsWith("currency") ? "'USD'" : "'GHS'") + ")";
            refused(sql, tenantId, slug, "a@b.c");
        }
        refused("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, customer_email) "
                + "VALUES (?,?,?, 'TEST', 'order-1', 'TRIAL_CONVERSION', 100, 'a@b.c')", tenantId, slug, "a@b.c");
    }

    @Test
    void webhookEvents_areUniquePerEnvironmentAndDedupeKey_outboxPerKindAndDedupeKey() {
        String ins = "INSERT INTO master.billing_webhook_events (environment, dedupe_key, event_type, body_hash, payload) VALUES (?,?,?,?,?)";
        exec(ins, "TEST", "k1", "charge.success", "h", "{}");
        refused(ins, "TEST", "k1", "charge.success", "h2", "{}");
        exec(ins, "LIVE", "k1", "charge.success", "h", "{}");
        String out = "INSERT INTO master.billing_outbox (kind, dedupe_key, tenant_id) VALUES (?,?,?)";
        exec(out, "PAYMENT_SUCCEEDED", "payment-succeeded:1", tenantId);
        refused(out, "PAYMENT_SUCCEEDED", "payment-succeeded:1", tenantId);
        exec(out, "PAYMENT_FAILED", "payment-succeeded:1", tenantId);
    }

    @Test
    void subscriptionTable_enforcesTheInvariantsOfSection31_asCheckConstraints() {
        for (String bad : new String[]{
                "lifecycle_status='ACTIVE', payment_status='CURRENT', access_state='GRACE'",                      // 1
                "lifecycle_status='CANCELED', payment_status='NONE', access_state='FULL'",                         // 1
                "lifecycle_status='CANCELED', payment_status='CURRENT', access_state='READ_ONLY'",                 // 1
                "lifecycle_status='ACTIVE', payment_status='CURRENT', access_state='FULL', complimentary=true",   // 2
                "lifecycle_status='PAST_DUE', payment_status='CURRENT', access_state='READ_ONLY'",                // 3
                "lifecycle_status='TRIALING', payment_status='RETRYING', access_state='FULL'",                    // 3
                "lifecycle_status='EXPIRED', payment_status='NONE', access_state='READ_ONLY', cancel_at_period_end=true"}) { // 4
            refused("UPDATE master.tenant_subscriptions SET " + bad + " WHERE tenant_id = ?", tenantId);
        }
    }

    @Test
    void theBackfill_turnsExistingTenantsIntoManualSubscriptions_andKeepsTheProjectionDefaults() throws Exception {
        String migration = Files.readString(Path.of("src/main/resources/db/migrations/master/V53__billing_ledger.sql"));
        String backfill = migration.substring(migration.indexOf("\n", migration.indexOf("backfill (O4, O22)"))).lines()
                .filter(l -> !l.trim().startsWith("--")).collect(java.util.stream.Collectors.joining("\n"));
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET subscription_status = 'CANCELED', access_state = 'FULL', billing_managed = FALSE WHERE id = ?", tenantId);
        // only this tenant is re-backfilled: the statements are restricted to it by an extra predicate
        for (String stmt : backfill.split(";")) {
            String s = stmt.trim();
            if (!s.startsWith("INSERT") && !s.startsWith("UPDATE")) {
                continue;
            }
            s = s.replace("WHERE t.subscription_status IN", "WHERE t.id = " + tenantId + " AND t.subscription_status IN")
                    .replace("WHERE t.subscription_status = 'PAST_DUE'", "WHERE t.id = " + tenantId + " AND t.subscription_status = 'PAST_DUE'")
                    .replace("WHERE s.tenant_id = t.id AND", "WHERE s.tenant_id = t.id AND t.id = " + tenantId + " AND");
            s = s.replace("INTO tenant_subscriptions", "INTO master.tenant_subscriptions").replace("FROM tenants t", "FROM master.tenants t")
                    .replace("UPDATE tenants t", "UPDATE master.tenants t").replace("FROM tenant_subscriptions s", "FROM master.tenant_subscriptions s");
            exec(s);
        }
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        assertThat(subscriptionField("payment_status")).isEqualTo("NONE");
        assertThat(string("SELECT billing_managed::text FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("false");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("READ_ONLY");
    }

    @Test
    void refunds_keyAmountPaymentEnvironmentTenantNeverChange_statusMovesOnlyFromPending_noDeleteOrTruncate() {
        long p = insertPayment(ref("tc", 0, 1), "TRIAL_CONVERSION", 39900, "SUCCESS", 1);
        long other = insertPayment(ref("rn", 1, 1), "RENEWAL", 39900, "SUCCESS", 1);
        long r = scalar("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas) VALUES (?,?,'TEST','sub-rf-t-50',100) RETURNING id", tenantId, p);
        refused("UPDATE master.billing_refunds SET refund_key = 'sub-rf-t-51' WHERE id = ?", r);
        refused("UPDATE master.billing_refunds SET amount_pesewas = 101 WHERE id = ?", r);
        refused("UPDATE master.billing_refunds SET payment_id = ? WHERE id = ?", other, r);
        refused("UPDATE master.billing_refunds SET environment = 'LIVE' WHERE id = ?", r);
        refused("UPDATE master.billing_refunds SET tenant_id = tenant_id + 1 WHERE id = ?", r);
        refused("DELETE FROM master.billing_refunds WHERE id = ?", r);
        refused("TRUNCATE master.billing_refunds CASCADE");
        exec("UPDATE master.billing_refunds SET flagged = TRUE WHERE id = ?", r);              // flagging is allowed
        exec("UPDATE master.billing_refunds SET status = 'COMPLETED' WHERE id = ?", r);        // PENDING -> COMPLETED
        for (String to : new String[]{"PENDING", "FAILED"}) {
            refused("UPDATE master.billing_refunds SET status = '" + to + "' WHERE id = ?", r);  // a terminal state never moves
        }
        long f = scalar("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas) VALUES (?,?,'TEST','sub-rf-t-52',100) RETURNING id", tenantId, p);
        exec("UPDATE master.billing_refunds SET status = 'FAILED' WHERE id = ?", f);
        refused("UPDATE master.billing_refunds SET status = 'COMPLETED' WHERE id = ?", f);
    }

    @Test
    void authorizations_storeOnlyAKeyedHashOfTheCardSignature_andADeactivatedRowHoldsNoSecret() {
        String ins = "INSERT INTO master.billing_authorizations (tenant_id, environment, reusable, channel, signature_hmac, status, authorization_code_encrypted) VALUES (?, 'TEST', TRUE, 'card', ?, ?, ?)";
        exec(ins, tenantId, "a".repeat(64), "ACTIVE", "ciphertext");
        refused(ins, tenantId, "ABC", "ACTIVE", "ciphertext");                 // not a 64 hex digest
        refused(ins, tenantId, "A".repeat(64), "ACTIVE", "ciphertext");        // upper case: not the canonical form
        refused(ins, tenantId, "a".repeat(64), "DEACTIVATED", "ciphertext");   // deactivation must clear the code
        refused(ins, tenantId, "a".repeat(64), "DEACTIVATED", null);           // ... and the hash
        exec(ins, tenantId, null, "DEACTIVATED", null);
        assertThat(scalar("SELECT count(*) FROM information_schema.columns WHERE table_schema = 'master' AND table_name = 'billing_authorizations' "
                + "AND column_name IN ('signature', 'fingerprint', 'card_signature')")).as("no plaintext fingerprint column").isZero();
    }

    @Test
    void noMigrationEverCreatesAPlaintextCardFingerprintColumn() throws Exception {
        try (var files = Files.walk(Path.of("src/main/resources/db/migrations"))) {
            for (Path f : (Iterable<Path>) files.filter(x -> x.toString().endsWith(".sql"))::iterator) {
                for (String line : Files.readAllLines(f)) {
                    String l = line.trim().toLowerCase(java.util.Locale.ROOT);
                    if (l.startsWith("--")) {
                        continue;
                    }
                    assertThat(l).as(f + ": " + line).doesNotMatch("^(signature|fingerprint|card_signature|card_fingerprint)\\s+(varchar|text|char).*");
                }
            }
        }
    }

    @Test
    void afterTheFact_paymentPeriodAttemptAndFlagsAreImmutable_aFlagIsSetOnceFromNull() {
        String r = ref("rn", 1, 1);
        long id = insertPayment(r, "RENEWAL", 100, "PENDING", 1, "2027-01-01T00:00:00Z", "2027-02-01T00:00:00Z");
        refused("UPDATE master.billing_payments SET period_start = '2027-01-02T00:00:00Z' WHERE id = ?", id);
        refused("UPDATE master.billing_payments SET period_end = '2027-02-02T00:00:00Z' WHERE id = ?", id);
        refused("UPDATE master.billing_payments SET attempt_no = 2 WHERE id = ?", id);
        exec("UPDATE master.billing_payments SET flagged = TRUE, flag_reason = 'AMOUNT_MISMATCH' WHERE id = ?", id);   // set once
        refused("UPDATE master.billing_payments SET flagged = FALSE WHERE id = ?", id);
        refused("UPDATE master.billing_payments SET flag_reason = 'PERIOD_MISMATCH' WHERE id = ?", id);
        exec("UPDATE master.billing_payments SET status = 'SUCCESS' WHERE id = ?", id);
        refused("UPDATE master.billing_payments SET period_end = NULL WHERE id = ?", id);
        // a period that was NULL (a kind that carries none) may be set once, both bounds together, while in flight
        long n = insertPayment(ref("mn", 2, 1), "MANUAL", 100, "PENDING", 1);
        refused("UPDATE master.billing_payments SET period_start = '2027-02-01T00:00:00Z' WHERE id = ?", n);   // one bound alone
        exec("UPDATE master.billing_payments SET period_start = '2027-02-01T00:00:00Z', period_end = '2027-03-01T00:00:00Z' WHERE id = ?", n);
        refused("UPDATE master.billing_payments SET period_start = '2027-02-02T00:00:00Z' WHERE id = ?", n);
    }

    @Test
    void aSettledRefundKeepsItsPaystackId_andADeactivatedAuthorizationNeverComesBack() {
        long p = insertPayment(ref("tc", 0, 1), "TRIAL_CONVERSION", 39900, "SUCCESS", 1);
        long r = scalar("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas) VALUES (?,?,'TEST','sub-rf-t-60',100) RETURNING id", tenantId, p);
        exec("UPDATE master.billing_refunds SET status = 'COMPLETED', paystack_refund_id = 77 WHERE id = ?", r);
        refused("UPDATE master.billing_refunds SET paystack_refund_id = 78 WHERE id = ?", r);
        long a = scalar("INSERT INTO master.billing_authorizations (tenant_id, environment, reusable, channel, status) VALUES (?, 'TEST', TRUE, 'card', 'ACTIVE') RETURNING id", tenantId);
        exec("UPDATE master.billing_authorizations SET status = 'DEACTIVATED' WHERE id = ?", a);
        refused("UPDATE master.billing_authorizations SET status = 'ACTIVE' WHERE id = ?", a);
        refused("UPDATE master.billing_authorizations SET status = 'REPLACED' WHERE id = ?", a);
    }

    @Test
    void theBackfill_ofALegacyPastDueTenant_leavesTheProjectionConsistentWithItsActiveSubscription() throws Exception {
        String migration = Files.readString(Path.of("src/main/resources/db/migrations/master/V53__billing_ledger.sql"));
        String backfill = migration.substring(migration.indexOf("\n", migration.indexOf("backfill (O4, O22)"))).lines()
                .filter(l -> !l.trim().startsWith("--")).collect(java.util.stream.Collectors.joining("\n"));
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET subscription_status = 'PAST_DUE', access_state = 'FULL' WHERE id = ?", tenantId);
        for (String stmt : backfill.split(";")) {
            String s = stmt.trim();
            if (!s.startsWith("INSERT") && !s.startsWith("UPDATE")) {
                continue;
            }
            s = s.replace("WHERE t.subscription_status IN", "WHERE t.id = " + tenantId + " AND t.subscription_status IN")
                    .replace("WHERE t.subscription_status = 'PAST_DUE'", "WHERE t.id = " + tenantId + " AND t.subscription_status = 'PAST_DUE'")
                    .replace("WHERE s.tenant_id = t.id AND", "WHERE s.tenant_id = t.id AND t.id = " + tenantId + " AND")
                    .replace("INTO tenant_subscriptions", "INTO master.tenant_subscriptions").replace("FROM tenants t", "FROM master.tenants t")
                    .replace("UPDATE tenants t", "UPDATE master.tenants t").replace("FROM tenant_subscriptions s", "FROM master.tenant_subscriptions s");
            exec(s);
        }
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(string("SELECT subscription_status FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("ACTIVE");
    }

    @Test
    void aChargeKindAlwaysCarriesItsPeriod_boundsComeTogetherAndInOrder_flagReasonIffFlagged() {
        String ins = "INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, customer_email, period_start, period_end) "
                + "VALUES (?,?,?, 'TEST', ?, ?, 100, 'a@b.c', ?::timestamptz, ?::timestamptz)";
        for (String purpose : new String[]{"TRIAL_CONVERSION", "RENEWAL", "RETRY"}) {
            refused(ins, tenantId, slug, "a@b.c", ref("rn", 7, 1), purpose, null, null);                      // no period at all
        }
        refused(ins, tenantId, slug, "a@b.c", ref("rn", 7, 2), "RENEWAL", "2027-01-01T00:00:00Z", null);       // one bound
        refused(ins, tenantId, slug, "a@b.c", ref("rn", 7, 3), "MANUAL", null, "2027-01-01T00:00:00Z");
        refused(ins, tenantId, slug, "a@b.c", ref("rn", 7, 4), "RENEWAL", "2027-02-01T00:00:00Z", "2027-01-01T00:00:00Z"); // end before start
        exec(ins, tenantId, slug, "a@b.c", ref("rn", 7, 5), "UPGRADE", null, null);                           // a kind without a period is fine
        long id = insertPayment(ref("rn", 8, 1), "RENEWAL", 100, "PENDING", 1);
        refused("UPDATE master.billing_payments SET flag_reason = 'AMOUNT_MISMATCH' WHERE id = ?", id);          // a reason without the flag
        refused("UPDATE master.billing_payments SET flagged = TRUE WHERE id = ?", id);                         // a flag without a reason
        exec("UPDATE master.billing_payments SET flagged = TRUE, flag_reason = 'AMOUNT_MISMATCH' WHERE id = ?", id);
    }

    @Test
    void afterSuccess_aNullPeriodCanNeverBeSet() {
        long id = insertPayment(ref("mn", 9, 1), "MANUAL", 100, "PENDING", 1);
        exec("UPDATE master.billing_payments SET status = 'SUCCESS' WHERE id = ?", id);
        refused("UPDATE master.billing_payments SET period_start = '2027-02-01T00:00:00Z', period_end = '2027-03-01T00:00:00Z' WHERE id = ?", id);
        long f = insertPayment(ref("mn", 9, 2), "MANUAL", 100, "FAILED", 1);
        refused("UPDATE master.billing_payments SET period_start = '2027-02-01T00:00:00Z', period_end = '2027-03-01T00:00:00Z' WHERE id = ?", f);
    }
}
