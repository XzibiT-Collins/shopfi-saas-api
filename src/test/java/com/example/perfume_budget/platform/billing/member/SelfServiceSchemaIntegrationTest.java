package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.perfume_budget.platform.billing.AbstractLedgerIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * BILL-03 V56 (billing.md 9.7, 7.7, 21 items 6 and 34): the payment-level plan snapshot is all-or-none and IMMUTABLE once written
 * (the plan, interval and price a payment was made for never change), a payment without a snapshot is still legal (a card hold), the
 * pending change columns move together (one pending change per subscription, database enforced), and the new tables keep their rules.
 */
class SelfServiceSchemaIntegrationTest extends AbstractLedgerIntegrationTest {

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billschema");
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
    }

    private long payment(String reference, String purpose, boolean snapshot) {
        return scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, "
                + "customer_email, period_start, period_end, plan_id, plan_code, plan_name, plan_interval, plan_price_pesewas) VALUES (?,?,?, 'TEST', ?,?, 500, ?, "
                + "?::timestamptz, ?::timestamptz, ?, ?, ?, ?, ?) RETURNING id", tenantId, slug, ownerEmail(), reference, purpose, ownerEmail(),
                "2027-01-01T00:00:00Z", "2027-02-01T00:00:00Z", snapshot ? 2L : null, snapshot ? "GROWTH" : null, snapshot ? "Growth" : null,
                snapshot ? "MONTHLY" : null, snapshot ? 39900L : null);
    }

    @Test
    void theSnapshotIsStoredWithThePayment_andNeverChanges() {
        long id = payment(ref("up", 1, 1), "UPGRADE", true);
        assertThat(string("SELECT plan_code FROM master.billing_payments WHERE id = ?", id)).isEqualTo("GROWTH");
        for (String change : new String[]{"plan_id = 3", "plan_code = 'SCALE'", "plan_name = 'Scale'", "plan_interval = 'ANNUAL'", "plan_price_pesewas = 1",
                "plan_id = NULL, plan_code = NULL, plan_name = NULL, plan_interval = NULL, plan_price_pesewas = NULL"}) {
            assertThatThrownBy(() -> exec("UPDATE master.billing_payments SET " + change + " WHERE id = ?", id)).as(change)
                    .hasMessageContaining("plan snapshot never changes");
        }
        // other forward-only updates still work (the status moves, the snapshot stays)
        exec("UPDATE master.billing_payments SET status = 'PENDING' WHERE id = ?", id);
        exec("UPDATE master.billing_payments SET status = 'SUCCESS', paid_at = now(), verified_at = now() WHERE id = ?", id);
        assertThat(string("SELECT plan_code FROM master.billing_payments WHERE id = ?", id)).isEqualTo("GROWTH");
    }

    @Test
    void aSnapshotThatIsWrittenLaterIsRefusedToo_noPatchingOfHistory() {
        long id = payment(ref("up", 2, 1), "CARD_VERIFY", false);
        assertThat(string("SELECT plan_code FROM master.billing_payments WHERE id = ?", id)).isNull();
        assertThatThrownBy(() -> exec("UPDATE master.billing_payments SET plan_id = 2, plan_code = 'GROWTH', plan_name = 'Growth', plan_interval = 'MONTHLY', "
                + "plan_price_pesewas = 39900 WHERE id = ?", id)).hasMessageContaining("plan snapshot never changes");
    }

    @Test
    void theSnapshotIsAllOrNone_withAValidIntervalAndAPrice() {
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, "
                + "amount_pesewas, customer_email, plan_id) VALUES (?,?,?, 'TEST', ?, 'MANUAL', 5, ?, 2)", tenantId, slug, ownerEmail(), ref("mn", 1, 1), ownerEmail()))
                .hasMessageContaining("ck_bpay_plan_all_or_none");
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, "
                + "amount_pesewas, customer_email, plan_id, plan_code, plan_name, plan_interval, plan_price_pesewas) VALUES (?,?,?, 'TEST', ?, 'MANUAL', 5, ?, "
                + "2, 'G', 'G', 'WEEKLY', 1)", tenantId, slug, ownerEmail(), ref("mn", 2, 1), ownerEmail())).hasMessageContaining("ck_bpay_plan_interval");
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, "
                + "amount_pesewas, customer_email, plan_id, plan_code, plan_name, plan_interval, plan_price_pesewas) VALUES (?,?,?, 'TEST', ?, 'MANUAL', 5, ?, "
                + "2, 'G', 'G', 'MONTHLY', -1)", tenantId, slug, ownerEmail(), ref("mn", 3, 1), ownerEmail())).hasMessageContaining("ck_bpay_plan_price");
    }

    @Test
    void thePendingChangeColumnsMoveTogether_oneSlotPerSubscription() {
        assertThatThrownBy(() -> exec("UPDATE master.tenant_subscriptions SET pending_plan_id = 1 WHERE tenant_id = ?", tenantId))
                .hasMessageContaining("ck_tsub_pending_all_or_none");
        assertThatThrownBy(() -> exec("UPDATE master.tenant_subscriptions SET pending_plan_id = 1, pending_interval = 'MONTHLY' WHERE tenant_id = ?", tenantId))
                .hasMessageContaining("ck_tsub_pending_all_or_none");
        assertThatThrownBy(() -> exec("UPDATE master.tenant_subscriptions SET pending_plan_id = 1, pending_interval = 'WEEKLY', "
                + "pending_effective_at = now() WHERE tenant_id = ?", tenantId)).hasMessageContaining("ck_tsub_pending");
        exec("UPDATE master.tenant_subscriptions SET pending_plan_id = 1, pending_interval = 'MONTHLY', pending_effective_at = now() WHERE tenant_id = ?", tenantId);
        // the table has one row per tenant (primary key): a second pending change cannot exist beside the first
        assertThatThrownBy(() -> exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, lifecycle_status, payment_status, access_state, billing_mode) "
                + "VALUES (?, 1, 'ACTIVE', 'CURRENT', 'FULL', 'PAYSTACK')", tenantId)).hasMessageContaining("pk_tenant_subscriptions");
        assertThatThrownBy(() -> exec("UPDATE master.tenant_subscriptions SET change_sequence = -1 WHERE tenant_id = ?", tenantId))
                .hasMessageContaining("ck_tsub_change_sequence");
    }

    @Test
    void idempotencyRowsAreKeyedPerTenantEndpointKey_andADoneRowHasItsAnswer() {
        exec("INSERT INTO master.billing_idempotency_keys (tenant_id, endpoint, idem_key, request_hash) VALUES (?, 'changes', 'key-0001-abcd', ?)", tenantId, "a".repeat(64));
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_idempotency_keys (tenant_id, endpoint, idem_key, request_hash) VALUES (?, 'changes', 'key-0001-abcd', ?)",
                tenantId, "b".repeat(64))).hasMessageContaining("pk_billing_idempotency_keys");
        exec("INSERT INTO master.billing_idempotency_keys (tenant_id, endpoint, idem_key, request_hash) VALUES (?, 'other', 'key-0001-abcd', ?)", tenantId, "a".repeat(64));
        assertThatThrownBy(() -> exec("UPDATE master.billing_idempotency_keys SET state = 'DONE' WHERE tenant_id = ? AND endpoint = 'changes'", tenantId))
                .hasMessageContaining("ck_bidem_done");
        exec("DELETE FROM master.billing_idempotency_keys WHERE tenant_id = ?", tenantId);
    }

    @Test
    void priceChangeNoticesAreOnePerSubscription_withDifferentPricesAndAnOrderedWindow() {
        exec("INSERT INTO master.billing_price_change_notices (tenant_id, plan_id, plan_interval, old_price_pesewas, new_price_pesewas, notified_at, earliest_effective_at) "
                + "VALUES (?, 2, 'MONTHLY', 100, 200, now(), now() + interval '1 day')", tenantId);
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_price_change_notices (tenant_id, plan_id, plan_interval, old_price_pesewas, new_price_pesewas, "
                + "notified_at, earliest_effective_at) VALUES (?, 2, 'MONTHLY', 100, 300, now(), now())", tenantId)).hasMessageContaining("uq_bpcn_tenant");
        exec("DELETE FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId);
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_price_change_notices (tenant_id, plan_id, plan_interval, old_price_pesewas, new_price_pesewas, "
                + "notified_at, earliest_effective_at) VALUES (?, 2, 'MONTHLY', 100, 100, now(), now())", tenantId)).hasMessageContaining("ck_bpcn_prices");
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_price_change_notices (tenant_id, plan_id, plan_interval, old_price_pesewas, new_price_pesewas, "
                + "notified_at, earliest_effective_at) VALUES (?, 2, 'MONTHLY', 100, 200, now(), now() - interval '1 day')", tenantId)).hasMessageContaining("ck_bpcn_order");
    }

    @Test
    void cardCheckoutReferencesHaveTheBillingFormat() {
        assertThatThrownBy(() -> exec("INSERT INTO master.billing_card_checkouts (reference, tenant_id, environment, expires_at) VALUES ('not-a-reference', ?, 'TEST', now())",
                tenantId)).hasMessageContaining("ck_bcc_reference");
    }

    /** L1: V56 re-declares billing_payments_guard() in full; the deployed function must keep EVERY rule of the V53 definition. */
    @Test
    void theDeployedPaymentGuardKeepsEveryRuleOfTheOriginalDefinition() throws Exception {
        String v53 = java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/db/migrations/master/V53__billing_ledger.sql"));
        String guard = v53.substring(v53.indexOf("CREATE FUNCTION billing_payments_guard()"));
        guard = guard.substring(0, guard.indexOf("$$ LANGUAGE plpgsql;"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("RAISE EXCEPTION '([^']+)'").matcher(guard);
        String deployed = string("SELECT pg_get_functiondef('master.billing_payments_guard'::regproc)");
        int rules = 0;
        while (m.find()) {
            rules++;
            assertThat(deployed).as("rule lost by V56: " + m.group(1)).contains(m.group(1));
        }
        assertThat(rules).isGreaterThanOrEqualTo(6);
        assertThat(deployed).contains("the plan snapshot never changes");
        assertThat(deployed).contains("NEW.updated_at = now()");
    }
}
