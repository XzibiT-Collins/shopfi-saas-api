package com.example.perfume_budget.platform.billing.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * PLAN-07a AC6 (billing.md 7.13.5, 11.1, 14.2): the console shows a store awaiting its first payment with its own status filter
 * and facet; it is never counted as a failed payment or as at risk; CANCEL_NOW, ACTIVATE and GRANT_COMPLIMENTARY are its only actions.
 */
class AwaitingPaymentConsoleIntegrationTest extends AbstractConsoleIntegrationTest {

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billawaitc");
    }

    @AfterEach
    void reset() {
        exec("UPDATE master.tenants SET access_state = 'FULL', subscription_status = 'TRIALING' WHERE id = ?", tenantId);
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
    }

    void putAwaiting(String payment) {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, billing_interval, lifecycle_status, payment_status, access_state, "
                + "billing_mode, environment, locked_price_pesewas) VALUES (?, ?, 'MONTHLY', 'AWAITING_PAYMENT', ?, 'LOCKED', 'PAYSTACK', 'TEST', 39900)",
                tenantId, GROWTH, payment);
        exec("UPDATE master.tenants SET plan_id = ?, subscription_status = 'PAST_DUE', access_state = 'LOCKED', billing_managed = TRUE WHERE id = ?",
                GROWTH, tenantId);
    }

    JsonNode list(String query) throws Exception {
        MockHttpServletResponse r = cGet("/subscriptions?" + query);
        assertThat(r.getStatus()).as(query + " -> " + r.getContentAsString()).isEqualTo(200);
        conforms("SubscriptionPageEnvelope", r);
        return body(r).get("data");
    }

    List<String> slugs(JsonNode page) {
        List<String> out = new ArrayList<>();
        page.get("items").forEach(i -> out.add(i.at("/tenant/slug").asText()));
        return out;
    }

    @Test
    void theStatusFilter_theFacet_andTheFailedPaymentsExclusion() throws Exception {
        putAwaiting("FAILED"); // a declined first payment
        String q = "search=billawaitc&size=100&";
        assertThat(slugs(list(q + "status=AWAITING_PAYMENT"))).containsExactly(slug);
        assertThat(slugs(list(q + "accessState=LOCKED"))).containsExactly(slug);
        assertThat(slugs(list(q + "status=PAST_DUE"))).as("its own status, never PAST_DUE").isEmpty();
        assertThat(slugs(list(q + "failedPayments=true"))).as("owes nothing yet: not a failed payment").isEmpty();
        assertThat(slugs(list(q + "failedPayments=false"))).containsExactly(slug);
        JsonNode f = list("size=1").get("facets");
        assertThat(f.get("AWAITING_PAYMENT").asLong()).isEqualTo(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE lifecycle_status = 'AWAITING_PAYMENT'"));
        assertThat(f.get("AWAITING_PAYMENT").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(f.get("FAILED_PAYMENTS").asLong()).isEqualTo(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE payment_status IN ('RETRYING','FAILED') "
                + "AND lifecycle_status <> 'AWAITING_PAYMENT'"));
        assertThat(f.get("PAST_DUE").asLong()).isEqualTo(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE lifecycle_status = 'PAST_DUE'"));
        JsonNode row = list(q + "status=AWAITING_PAYMENT").get("items").get(0);
        assertThat(row.at("/state/lifecycleStatus").asText()).isEqualTo("AWAITING_PAYMENT");
        assertThat(row.at("/state/accessState").asText()).isEqualTo("LOCKED");
        // the platform tenant summary shows the new values too (platform-tenants.md billing fields)
        MockHttpServletResponse t = asAdmin(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/platform/tenants/" + slug), null);
        assertThat(t.getStatus()).as(t.getContentAsString()).isEqualTo(200);
        assertThat(body(t).at("/data/billingStatus").asText()).isEqualTo("AWAITING_PAYMENT");
        assertThat(body(t).at("/data/accessState").asText()).isEqualTo("LOCKED");
    }

    @Test
    void theLegalActions_areCancelNowActivateAndComplimentary_andCancelNowEndsIt() throws Exception {
        putAwaiting("NONE");
        assertThat(allowed()).containsExactly("ACTIVATE", "CANCEL_NOW", "GRANT_COMPLIMENTARY");
        MockHttpServletResponse retry = act("RETRY_PAYMENT_NOW", null);
        assertThat(retry.getStatus()).isEqualTo(409);
        assertThat(body(retry).at("/data/code").asText()).isEqualTo("ACTION_NOT_ALLOWED");
        assertThat(body(retry).at("/data/lifecycleStatus").asText()).isEqualTo("AWAITING_PAYMENT");
        assertThat(body(retry).at("/data/accessState").asText()).isEqualTo("LOCKED");
        MockHttpServletResponse r = act("CANCEL_NOW", null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("CANCELED");
        assertThat(subscriptionField("access_state")).isEqualTo("READ_ONLY");
        assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("READ_ONLY");
    }

    /** Invariant 7 is also a database rule (V60): AWAITING_PAYMENT if and only if LOCKED, no billing date, no grace. */
    @Test
    void theDatabaseEnforcesInvariant7() {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        String insert = "INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, lifecycle_status, payment_status, access_state, billing_mode, "
                + "environment, next_billing_at) VALUES (?, ?, ?, ?, ?, 'PAYSTACK', 'TEST', ?::timestamptz)";
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec(insert, tenantId, GROWTH, "AWAITING_PAYMENT", "NONE", "FULL", null))
                .hasMessageContaining("ck_tsub_inv7_awaiting_locked");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec(insert, tenantId, GROWTH, "ACTIVE", "CURRENT", "LOCKED", null))
                .hasMessageContaining("ck_tsub_inv7_awaiting_locked");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec(insert, tenantId, GROWTH, "AWAITING_PAYMENT", "NONE", "LOCKED", now.toString()))
                .hasMessageContaining("ck_tsub_inv7_awaiting");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec(insert, tenantId, GROWTH, "AWAITING_PAYMENT", "CURRENT", "LOCKED", null))
                .hasMessageContaining("ck_tsub_inv7_awaiting");
        exec(insert, tenantId, GROWTH, "AWAITING_PAYMENT", "FAILED", "LOCKED", null);
        assertThat(subscriptionField("access_state")).isEqualTo("LOCKED");
    }

    /** PLAN-08c AC1: a MANUAL store awaiting activation (billing off at signup) is opened by ACTIVATE or by GRANT_COMPLIMENTARY. */
    @Test
    void aManualStoreAwaitingActivation_isOpenedByActivate_orByComplimentary() throws Exception {
        for (String action : List.of("ACTIVATE", "GRANT_COMPLIMENTARY")) {
            exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
            exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, billing_interval, lifecycle_status, payment_status, access_state, "
                    + "billing_mode, locked_price_pesewas) VALUES (?, ?, 'MONTHLY', 'AWAITING_PAYMENT', 'NONE', 'LOCKED', 'MANUAL', 39900)", tenantId, GROWTH);
            exec("UPDATE master.tenants SET plan_id = ?, subscription_status = 'PAST_DUE', access_state = 'LOCKED', billing_managed = FALSE WHERE id = ?",
                    GROWTH, tenantId);
            assertThat(slugs(list("search=billawaitc&size=100&status=AWAITING_PAYMENT"))).containsExactly(slug);
            assertThat(allowed()).containsExactly("ACTIVATE", "CANCEL_NOW", "GRANT_COMPLIMENTARY");
            MockHttpServletResponse r = action.equals("ACTIVATE") ? act(action, null)
                    : cPost("/subscriptions/" + slug + "/complimentary", "{\"planId\":" + GROWTH + ",\"until\":null,\"reason\":\"Opened by ops\","
                            + "\"expectedVersion\":" + subVersion() + "}", idem());
            assertThat(r.getStatus()).as(action + " " + r.getContentAsString()).isEqualTo(200);
            assertThat(subscriptionField("access_state")).as(action).isEqualTo("FULL");
            assertThat(string("SELECT access_state FROM master.tenants WHERE id = ?", tenantId)).isEqualTo("FULL");
            assertThat(subscriptionField("lifecycle_status")).isNotEqualTo("AWAITING_PAYMENT");
        }
        // the DB: a MANUAL row awaiting activation has payment NONE (no charge can ever have run, V61)
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, lifecycle_status, "
                + "payment_status, access_state, billing_mode) VALUES (?, ?, 'AWAITING_PAYMENT', 'FAILED', 'LOCKED', 'MANUAL')", tenantId, GROWTH))
                .hasMessageContaining("ck_tsub_inv7_awaiting");
    }

    @Test
    void activate_opensALockedStoreWithoutPayment() throws Exception {
        putAwaiting("NONE");
        MockHttpServletResponse r = act("ACTIVATE", null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        assertThat(subscriptionField("lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
        assertThat(subscriptionField("billing_mode")).isEqualTo("MANUAL");
    }
}
