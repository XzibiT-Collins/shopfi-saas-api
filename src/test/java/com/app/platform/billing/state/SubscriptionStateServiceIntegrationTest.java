package com.app.platform.billing.state;

import com.app.platform.billing.AbstractLedgerIntegrationTest;
import com.app.platform.billing.audit.BillingActor;
import com.app.platform.plan.events.TenantSubscriptionChangedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/** AC3, AC10: the single writer, atomic with audit and projection, MANUAL rows from the legacy projection, the PLAN-01 bridge. */
class SubscriptionStateServiceIntegrationTest extends AbstractLedgerIntegrationTest {

    @Autowired SubscriptionStateService state;
    @Autowired PlatformTransactionManager txm;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billstate");
    }

    private BillingEvent e(BillingEventType t) {
        return BillingEvent.of(t, Instant.parse("2027-01-10T00:00:00Z"));
    }

    @Test
    void aTenantWithoutARow_getsItsManualRowFromTheLegacyProjection_onFirstEvent() {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET subscription_status = 'ACTIVE' WHERE id = ?", tenantId);
        var applied = state.submit(tenantId, e(BillingEventType.CANCEL_REQUESTED), BillingActor.SYSTEM, null, "member");
        assertThat(applied.before().mode()).isEqualTo(BillingMode.MANUAL);
        assertThat(applied.before().lifecycle()).isEqualTo(LifecycleStatus.ACTIVE);
        assertThat(subscriptionField("cancel_at_period_end")).isEqualTo("true");
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
    }

    @Test
    void anAcceptedEvent_writesRowProjectionAuditAndPublishesTheEventAfterCommit() {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        state.submit(tenantId, e(BillingEventType.ACCESS_RESTRICTED_MANUAL), BillingActor.admin(new com.app.platform.auth.PlatformPrincipal(admin.getId(), admin.getEmail(), "Root")),
                null, "late payment promise");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(subscriptionField("manual_restriction")).isEqualTo("true");
        assertThat(subscriptionField("version")).isEqualTo("1");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("READ_ONLY");
        assertThat(string("SELECT actor_type || '/' || actor_email || '/' || action || '/' || reason FROM master.billing_audit_log WHERE tenant_id = ?", tenantId))
                .isEqualTo("PLATFORM_ADMIN/" + admin.getEmail() + "/ADMIN_RESTRICTED/late payment promise");
        assertThat(EventCapture.COMMITTED).anyMatch(x -> x instanceof TenantSubscriptionChangedEvent t && t.tenantId() == tenantId);
    }

    @Test
    void theAuditHoldsOnlyTheChangedFields_neverASecret() throws Exception {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        state.submit(tenantId, e(BillingEventType.ACCESS_RESTRICTED_MANUAL), BillingActor.SYSTEM, null, null);
        JsonNode before = JSON.readTree(string("SELECT before_state::text FROM master.billing_audit_log WHERE tenant_id = ?", tenantId));
        JsonNode after = JSON.readTree(string("SELECT after_state::text FROM master.billing_audit_log WHERE tenant_id = ?", tenantId));
        assertThat(after.fieldNames()).toIterable().containsExactlyInAnyOrder("accessState", "manualRestriction");
        assertThat(before.get("accessState").asText()).isEqualTo("FULL");
        assertThat(after.get("accessState").asText()).isEqualTo("READ_ONLY");
        assertThat(before.toString() + after.toString()).doesNotContain("authorization").doesNotContain("secret").doesNotContain("signature");
    }

    @Test
    void anIllegalTransition_writesNothing() {
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        long audit = scalar("SELECT count(*) FROM master.billing_audit_log");
        assertThatThrownBy(() -> state.submit(tenantId, e(BillingEventType.RENEWAL_SUCCEEDED), BillingActor.SYSTEM, null, null))
                .isInstanceOf(IllegalBillingTransitionException.class);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        assertThat(subscriptionField("version")).isEqualTo("0");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log")).isEqualTo(audit);
        assertThat(state.submitIfLegal(tenantId, e(BillingEventType.RENEWAL_SUCCEEDED), BillingActor.SYSTEM, null, null)).isEmpty();
    }

    @Test
    void aFailureAfterTheTransition_rollsBackTheRowTheProjectionTheAuditAndTheEventTogether() {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        long audit = scalar("SELECT count(*) FROM master.billing_audit_log");
        EventCapture.COMMITTED.clear();
        assertThatThrownBy(() -> new TransactionTemplate(txm).executeWithoutResult(s -> {
            state.submit(tenantId, e(BillingEventType.CANCEL_EFFECTIVE), BillingActor.SYSTEM, null, "boom");
            throw new IllegalStateException("after the transition");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(string("SELECT subscription_status FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("ACTIVE");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log")).isEqualTo(audit);
        assertThat(EventCapture.COMMITTED).as("no cache eviction for a rolled-back change").isEmpty();
    }

    @Test
    void aNoOpEvent_writesNoAuditRowAndNoVersionBump() {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        state.submit(tenantId, e(BillingEventType.CANCEL_REQUESTED), BillingActor.SYSTEM, null, null);
        long audit = scalar("SELECT count(*) FROM master.billing_audit_log");
        state.submit(tenantId, e(BillingEventType.CANCEL_REQUESTED), BillingActor.SYSTEM, null, null); // already set
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log")).isEqualTo(audit);
        assertThat(subscriptionField("version")).isEqualTo("1");
    }

    /** BILL-11: a store an admin restricted cannot lift the restriction itself by letting the subscription end and resubscribing. */
    @Test
    void resubscribing_keepsAnAdminRestriction_untilAnAdminRestoresIt() {
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        state.submit(tenantId, e(BillingEventType.ACCESS_RESTRICTED_MANUAL), BillingActor.SYSTEM, null, "admin");
        state.submit(tenantId, e(BillingEventType.CANCEL_EFFECTIVE), BillingActor.SYSTEM, null, null);
        assertThat(subscriptionField("manual_restriction")).as("an ended store keeps the restriction").isEqualTo("true");

        Instant start = Instant.parse("2027-01-10T00:00:00Z");
        Instant end = Instant.parse("2027-02-10T00:00:00Z");
        state.submit(tenantId, e(BillingEventType.RESUBSCRIBED).withPeriod(start, end).withNextBillingAt(end), BillingActor.SYSTEM, null, null);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("manual_restriction")).as("resubscribing never lifts it").isEqualTo("true");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("READ_ONLY");

        state.submit(tenantId, e(BillingEventType.ACCESS_RESTORED_MANUAL), BillingActor.SYSTEM, null, "admin");
        assertThat(subscriptionField("manual_restriction")).isEqualTo("false");
        assertThat(subscriptionField("access_state")).as("only an admin lifts it").isEqualTo("FULL");
    }

    // ------------------------------------------------------------------------------------------ the PLAN-01 bridge

    private String planUrl() {
        return "/api/v1/platform/tenants/" + slug + "/plan";
    }

    private int bridge(String json) throws Exception {
        return asAdmin(put(planUrl()), json).getStatus();
    }

    @Test
    void theBridge_forAManualTenant_isRoutedThroughTheStateServiceAndAudited() throws Exception {
        putSubscription("TRIALING", "NONE", "FULL", "MANUAL");
        var r = asAdmin(put(planUrl()), "{\"subscriptionStatus\":\"ACTIVE\"}");
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(string("SELECT subscription_status FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("ACTIVE");
        assertThat(string("SELECT action || '/' || actor_type FROM master.billing_audit_log WHERE tenant_id = ?", tenantId)).isEqualTo("MANUAL_STATUS_BRIDGE/PLATFORM_ADMIN");
        assertThat(body(r).get("data").has("billingStatus") || body(r).get("data").has("subscriptionStatus")).isTrue();
        assertThat(bridge("{\"subscriptionStatus\":\"CANCELED\"}")).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
    }

    @Test
    void theBridge_onABillingManagedTenantWithALiveSubscription_is409BillingManaged_nothingChanges() throws Exception {
        for (String lifecycle : new String[]{"TRIALING", "ACTIVE"}) {
            putSubscription(lifecycle, lifecycle.equals("TRIALING") ? "CURRENT" : "CURRENT", "FULL", "PAYSTACK");
            long audit = scalar("SELECT count(*) FROM master.billing_audit_log");
            var r = asAdmin(put(planUrl()), "{\"subscriptionStatus\":\"CANCELED\"}");
            assertThat(r.getStatus()).as(lifecycle).isEqualTo(409);
            assertThat(body(r).get("data").get("code").asText()).isEqualTo("BILLING_MANAGED");
            assertThat(subscriptionField("lifecycle_status")).isEqualTo(lifecycle);
            assertThat(scalar("SELECT count(*) FROM master.billing_audit_log")).isEqualTo(audit);
        }
        putSubscription("PAST_DUE", "RETRYING", "GRACE", "PAYSTACK");
        assertThat(bridge("{\"subscriptionStatus\":\"ACTIVE\"}")).isEqualTo(409);
    }

    @Test
    void theBridge_onAnEndedBillingManagedTenant_isAllowed_andReturnsItToManual() throws Exception {
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        assertThat(bridge("{\"subscriptionStatus\":\"ACTIVE\"}")).isEqualTo(200);
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
        assertThat(string("SELECT billing_managed::text FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("false");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    @Test
    void theBridge_cannotActOnAComplimentaryTenant_409ActionNotAllowed() throws Exception {
        putSubscription("ACTIVE", "NONE", "FULL", "MANUAL");
        exec("UPDATE master.tenant_subscriptions SET complimentary = TRUE WHERE tenant_id = ?", tenantId);
        var r = asAdmin(put(planUrl()), "{\"subscriptionStatus\":\"CANCELED\"}");
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).get("data").get("code").asText()).isEqualTo("ACTION_NOT_ALLOWED");
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
    }

    @Test
    void theTrialStartedAtProvisioning_createsTheRowOnce_andNeverResetsIt() {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET trial_ends_at = NULL WHERE id = ?", tenantId);
        state.startTrialIfUnset(tenantId);
        String first = string("SELECT trial_ends_at::text FROM master.tenants WHERE id = ?", tenantId);
        assertThat(first).isNotNull();
        assertThat(subscriptionField("trial_ends_at")).isNotNull();
        assertThat(string("SELECT action FROM master.billing_audit_log WHERE tenant_id = ?", tenantId)).isEqualTo("TRIAL_STARTED");
        state.startTrialIfUnset(tenantId);
        assertThat(string("SELECT trial_ends_at::text FROM master.tenants WHERE id = ?", tenantId)).isEqualTo(first);
    }
}
