package com.example.perfume_budget.platform.billing;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * Contract 4.4 / 20.3 item 9 / 20.6 (OWNER DECISION Option A) / 21 item 20: while OUR keys are rejected, or billing is off while
 * billing-managed subscriptions exist, shops keep FULL access with no ceiling; the health block, the alert and the audit rows
 * (BILLING_PAUSED / BILLING_RESUMED) make it loud; a later successful verify clears it.
 */
class BillingHealthIntegrationTest extends AbstractLedgerIntegrationTest {

    private long pausedBase;
    private long resumedBase;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billhealth");
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        assertThat(verifyCredentials("test").getStatus()).isEqualTo(200);
        var on = settingsBody();
        on.put("billingEnabled", true);
        assertThat(putSettings(on).getStatus()).isEqualTo(200);   // billing is ON: the default state of a live platform
        pausedBase = auditRows("BILLING_PAUSED");
        resumedBase = auditRows("BILLING_RESUMED");
    }

    private JsonNode health() throws Exception {
        return body(asAdmin(get(SETTINGS), null)).get("data").get("health");
    }

    private long auditRows(String action) {
        return scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = ?", action);
    }

    @Test
    void rejectedKeys_pauseBilling_shopsKeepFullAccess_bannerAlertAuditAndAResumeAfterAGoodVerify() throws Exception {
        assertThat(health().get("paused").asBoolean()).isFalse();
        fake.reset();
        fake.acceptSecret("fake-other-account-secret"); // the fake no longer knows OUR secret: Paystack answers 401
        assertThat(verifyCredentials("test").getStatus()).isEqualTo(200);
        JsonNode h = health();
        assertThat(h.get("paused").asBoolean()).isTrue();
        assertThat(h.get("reason").asText()).isEqualTo("KEY_REJECTED");
        assertThat(h.get("affectedSubscriptions").asInt()).isEqualTo(1);
        assertThat(h.get("since").isNull()).isFalse();
        assertThat(auditRows("BILLING_PAUSED") - pausedBase).isEqualTo(1);
        // Option A: nobody is restricted, nothing changed for the shop
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("FULL");
        // a second rejected verify does not write a second audit row
        verifyCredentials("test");
        assertThat(auditRows("BILLING_PAUSED") - pausedBase).isEqualTo(1);
        // a later successful verify clears it
        fake.acceptSecret(TEST_SK);
        assertThat(verifyCredentials("test").getStatus()).isEqualTo(200);
        assertThat(health().get("paused").asBoolean()).isFalse();
        assertThat(auditRows("BILLING_RESUMED") - resumedBase).isEqualTo(1);
        assertThat(string("SELECT actor_email FROM master.billing_audit_log WHERE action = 'BILLING_RESUMED'")).isEqualTo(admin.getEmail());
    }

    @Test
    void billingSwitchedOffWhileBillingManagedSubscriptionsExist_isPausedWithTheCount() throws Exception {
        assertThat(health().get("paused").asBoolean()).isFalse();
        var off = settingsBody();
        off.put("billingEnabled", false);
        assertThat(putSettings(off).getStatus()).isEqualTo(200);
        JsonNode h = health();
        assertThat(h.get("paused").asBoolean()).isTrue();
        assertThat(h.get("reason").asText()).isEqualTo("BILLING_DISABLED");
        assertThat(h.get("affectedSubscriptions").asInt()).isEqualTo(1);
        assertThat(auditRows("BILLING_PAUSED") - pausedBase).isEqualTo(1);
        var on = settingsBody();
        on.put("billingEnabled", true);
        assertThat(putSettings(on).getStatus()).isEqualTo(200);
        assertThat(health().get("paused").asBoolean()).isFalse();
        assertThat(auditRows("BILLING_RESUMED") - resumedBase).isEqualTo(1);
    }

    @Test
    void billingOffWithNoBillingManagedSubscription_isNotAFault() throws Exception {
        exec("DELETE FROM master.tenant_subscriptions");
        var off = settingsBody();
        off.put("billingEnabled", false);
        assertThat(putSettings(off).getStatus()).isEqualTo(200);
        JsonNode h = health();
        assertThat(h.get("paused").asBoolean()).isFalse();
        assertThat(h.get("affectedSubscriptions").asInt()).isZero();
        assertThat(auditRows("BILLING_PAUSED") - pausedBase).isZero();
    }
}
