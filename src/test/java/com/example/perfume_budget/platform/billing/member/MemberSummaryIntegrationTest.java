package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.example.perfume_budget.support.TestPlans;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * BILL-03 (BILL-02 AC8) / billing.md 9.1-9.3: the member summary for every combination of the three independent states, the
 * banner codes in priority order, the capability flags, the FRONT_DESK banner subset, billing not enabled, never 402 and answered
 * while READ_ONLY; and the authorization matrix of every member billing route (anonymous 401, CUSTOMER 403, FRONT_DESK 403 except
 * the summary, a platform token 401, suspended tenant 423, foreign ids invisible).
 */
class MemberSummaryIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final long GROWTH = TestPlans.GROWTH_ID;
    Instant periodStart;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billsum");
        periodStart = now.minus(Duration.ofDays(10));
        putActive(GROWTH, "MONTHLY", 39900, periodStart);
    }

    private JsonNode banner(JsonNode s, String kind) {
        for (JsonNode b : s.get("banners")) {
            if (b.get("kind").asText().equals(kind)) {
                return b;
            }
        }
        return null;
    }

    @Test
    void active_carriesPlanPeriodNextBillingCardAndTheCapabilityFlags() throws Exception {
        JsonNode s = summary();
        assertThat(s.get("view").asText()).isEqualTo("FULL");
        assertThat(s.get("billingEnabled").asBoolean()).isTrue();
        assertThat(s.get("billingMode").asText()).isEqualTo("PAYSTACK");
        assertThat(s.at("/plan/code").asText()).isEqualTo("GROWTH");
        assertThat(s.at("/plan/monthlyPricePesewas").asLong()).isEqualTo(39900);
        assertThat(s.at("/plan/annualPricePesewas").asLong()).isEqualTo(383040);
        assertThat(s.at("/state/lifecycleStatus").asText()).isEqualTo("ACTIVE");
        assertThat(s.at("/state/paymentStatus").asText()).isEqualTo("CURRENT");
        assertThat(s.at("/state/accessState").asText()).isEqualTo("FULL");
        assertThat(Instant.parse(s.at("/currentPeriod/start").asText())).isEqualTo(periodStart);
        assertThat(s.get("nextBilling").get("amountPesewas").asLong()).isEqualTo(39900);
        assertThat(s.at("/nextBilling/reason").asText()).isEqualTo("RENEWAL");
        assertThat(s.get("lockedPricePesewas").asLong()).isEqualTo(39900);
        assertThat(s.at("/card/last4").asText()).isEqualTo("4081");
        assertThat(s.at("/card/brand").asText()).isEqualTo("visa");
        assertThat(s.at("/card/expiringSoon").asBoolean()).isFalse();
        assertThat(s.at("/actions/canChangePlan").asBoolean()).isTrue();
        assertThat(s.at("/actions/canCancel").asBoolean()).isTrue();
        assertThat(s.at("/actions/canReactivate").asBoolean()).isFalse();
        assertThat(s.at("/actions/canUpdateCard").asBoolean()).isTrue();
        assertThat(s.at("/actions/canRetryPayment").asBoolean()).isFalse();
        assertThat(s.at("/actions/canSubscribe").asBoolean()).isFalse();
        assertThat(s.get("grace").isNull()).isTrue();
        assertThat(s.get("pendingChange").isNull()).isTrue();
        assertThat(s.get("version").asInt()).isEqualTo(subVersion());
        assertThat(s.get("serverTime").asText()).endsWith("Z");
        // never the authorization, a signature or a fingerprint
        String all = s.toString();
        assertThat(all).doesNotContain("authorization").doesNotContain("signature").doesNotContain("AUTH_");
    }

    @Test
    void trialing_andTrialEnding_banner() throws Exception {
        putTrialing(GROWTH, 39900, 20);
        JsonNode s = summary();
        assertThat(s.get("nextBilling").get("reason").asText()).isEqualTo("TRIAL_CONVERSION");
        assertThat(s.get("banners")).isEmpty();
        putTrialing(GROWTH, 39900, 3);
        s = summary();
        JsonNode b = banner(s, "TRIAL_ENDING");
        assertThat(b).isNotNull();
        assertThat(b.get("severity").asText()).isEqualTo("INFO");
        assertThat(b.get("dismissible").asBoolean()).isTrue();
        assertThat(b.at("/params/daysLeft").asInt()).isBetween(2, 3);
        assertThat(b.at("/params/cardOnFile").asBoolean()).isTrue();
        assertThat(b.at("/params/amountPesewas").asLong()).isEqualTo(39900);
    }

    @Test
    void cancelScheduled_butStillActiveAndFull_banner_flagsAndNoNextBilling() throws Exception {
        assertThat(adminPost("/cancel", "{\"reason\":\"closing the shop\"}").getStatus()).isEqualTo(200);
        JsonNode s = summary();
        assertThat(s.at("/state/cancelAtPeriodEnd").asBoolean()).isTrue();
        assertThat(s.at("/state/lifecycleStatus").asText()).isEqualTo("ACTIVE");
        assertThat(s.at("/state/accessState").asText()).isEqualTo("FULL");
        assertThat(s.get("nextBilling").isNull()).isTrue();
        assertThat(Instant.parse(s.get("cancelEffectiveAt").asText())).isEqualTo(instant("period_end", "tenant_subscriptions"));
        assertThat(banner(s, "CANCELLATION_SCHEDULED").at("/params/effectiveAt").asText()).isEqualTo(s.get("cancelEffectiveAt").asText());
        assertThat(s.at("/actions/canCancel").asBoolean()).isFalse();
        assertThat(s.at("/actions/canReactivate").asBoolean()).isTrue();
    }

    @Test
    void graceAndReadOnly_bannersAndFlags_andBothStillAnswerWithNever402() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET lifecycle_status = 'PAST_DUE', payment_status = 'RETRYING', access_state = 'GRACE', "
                + "past_due_reason = 'CHARGE_FAILED', grace_ends_at = ?::timestamptz WHERE tenant_id = ?", now.plus(Duration.ofDays(5)).toString(), tenantId);
        exec("UPDATE master.tenants SET subscription_status = 'PAST_DUE', access_state = 'GRACE' WHERE id = ?", tenantId);
        JsonNode s = summary();
        assertThat(s.at("/state/accessState").asText()).isEqualTo("GRACE");
        JsonNode g = banner(s, "PAYMENT_FAILED_GRACE");
        assertThat(g).isNotNull();
        assertThat(g.get("dismissible").asBoolean()).isFalse();
        assertThat(g.get("severity").asText()).isEqualTo("WARNING");
        assertThat(g.at("/params/amountPesewas").asLong()).isEqualTo(39900);
        assertThat(s.at("/grace/endsAt").asText()).isEqualTo(now.plus(Duration.ofDays(5)).toString());
        assertThat(s.at("/grace/reason").asText()).isEqualTo("PAYMENT_FAILED");
        assertThat(s.at("/actions/canChangePlan").asBoolean()).isFalse();
        assertThat(s.at("/actions/canRetryPayment").asBoolean()).isTrue();
        // grace over: READ_ONLY, and the summary still answers 200 (never plan-gated, never 402)
        exec("UPDATE master.tenant_subscriptions SET access_state = 'READ_ONLY', payment_status = 'FAILED' WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET access_state = 'READ_ONLY' WHERE id = ?", tenantId);
        MockHttpServletResponse r = adminGet("/summary");
        assertThat(r.getStatus()).isEqualTo(200);
        JsonNode ro = body(r).get("data");
        assertThat(banner(ro, "ACCESS_RESTRICTED").get("severity").asText()).isEqualTo("CRITICAL");
        assertThat(banner(ro, "PAYMENT_FAILED_GRACE")).isNull();
        // the member can still reach every other billing endpoint while restricted (to pay, change card, cancel)
        assertThat(adminGet("/card").getStatus()).isEqualTo(200);
        assertThat(adminPost("/cancel", "{}").getStatus()).isEqualTo(200);
    }

    @Test
    void manualTrial_noCard_showsTheNoCardBanner_andBillingOffShowsEveryFlagFalse() throws Exception {
        putSubscription("TRIALING", "NONE", "FULL", "MANUAL");
        exec("UPDATE master.tenant_subscriptions SET trial_ends_at = ?::timestamptz WHERE tenant_id = ?", now.plus(Duration.ofDays(10)).toString(), tenantId);
        exec("UPDATE master.billing_authorizations SET status = 'REPLACED', is_default = FALSE WHERE tenant_id = ?", tenantId);
        JsonNode s = summary();
        assertThat(s.get("billingMode").asText()).isEqualTo("MANUAL");
        assertThat(s.get("card").isNull()).isTrue();
        JsonNode b = banner(s, "TRIAL_NO_CARD");
        assertThat(b).isNotNull();
        assertThat(b.at("/params/cardOnFile").asBoolean()).isFalse();
        assertThat(b.get("dismissible").asBoolean()).isFalse();
        assertThat(s.at("/actions/canChangePlan").asBoolean()).isFalse();
        assertThat(s.at("/actions/canCancel").asBoolean()).isFalse();
        assertThat(s.at("/actions/canUpdateCard").asBoolean()).isTrue();
        setting("billingEnabled", false);
        JsonNode off = summary();
        assertThat(off.get("billingEnabled").asBoolean()).isFalse();
        for (String f : new String[]{"canChangePlan", "canCancel", "canReactivate", "canUpdateCard", "canRetryPayment", "canSubscribe", "canMakeFirstPayment"}) {
            assertThat(off.at("/actions/" + f).asBoolean()).as(f).isFalse();
        }
        // every other billing endpoint says BILLING_NOT_CONFIGURED
        MockHttpServletResponse r = adminPost("/cancel", "{}");
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(body(r).at("/data/code").asText()).isEqualTo("BILLING_NOT_CONFIGURED");
    }

    @Test
    void aLegacyTenantWithoutASubscriptionRow_readsAsItsManualProjection_andAReadCreatesNoRow() throws Exception {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET subscription_status = 'TRIALING', trial_ends_at = ?::timestamptz, plan_id = ? WHERE id = ?",
                now.plus(Duration.ofDays(9)).toString(), GROWTH, tenantId);
        JsonNode s = summary();
        assertThat(s.get("billingMode").asText()).isEqualTo("MANUAL");
        assertThat(s.at("/state/lifecycleStatus").asText()).isEqualTo("TRIALING");
        assertThat(s.at("/plan/code").asText()).isEqualTo("GROWTH");
        assertThat(s.get("version").asInt()).isZero();
        assertThat(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).isZero();
    }

    @Test
    void ended_offersSubscribe_andShowsTheRestrictionBanner() throws Exception {
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET plan_id = ?, locked_price_pesewas = 39900 WHERE tenant_id = ?", GROWTH, tenantId);
        JsonNode s = summary();
        assertThat(s.at("/actions/canSubscribe").asBoolean()).isTrue();
        assertThat(s.at("/actions/canChangePlan").asBoolean()).isFalse();
        assertThat(banner(s, "ACCESS_RESTRICTED")).isNotNull();
        assertThat(s.get("nextBilling").isNull()).isTrue();
    }

    @Test
    void frontDesk_getsOnlyTheBannerSubset_noPlanPriceCardOrPayment() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET lifecycle_status = 'PAST_DUE', payment_status = 'RETRYING', access_state = 'GRACE', "
                + "grace_ends_at = ?::timestamptz WHERE tenant_id = ?", now.plus(Duration.ofDays(2)).toString(), tenantId);
        MockHttpServletResponse r = as(frontDeskCookie(), get(B + "/summary"), null, null);
        assertThat(r.getStatus()).isEqualTo(200);
        JsonNode d = body(r).get("data");
        assertThat(d.get("view").asText()).isEqualTo("BANNER");
        assertThat(d.get("accessState").asText()).isEqualTo("GRACE");
        assertThat(d.has("plan")).isFalse();
        assertThat(d.has("card")).isFalse();
        assertThat(d.has("nextBilling")).isFalse();
        JsonNode b = d.get("banners").get(0);
        assertThat(b.get("kind").asText()).isEqualTo("PAYMENT_FAILED_GRACE");
        assertThat(b.get("params").has("amountPesewas")).as("no money in the FRONT_DESK view").isFalse();
        assertThat(b.at("/params/graceEndsAt").asText()).isEqualTo(now.plus(Duration.ofDays(2)).toString());
        // a CARD_EXPIRING banner is financial: never shown to FRONT_DESK
        exec("UPDATE master.billing_authorizations SET exp_month = '03', exp_year = '2027' WHERE tenant_id = ? AND is_default", tenantId);
        JsonNode admin = summary();
        assertThat(banner(admin, "CARD_EXPIRING")).isNotNull();
        JsonNode fd = body(as(frontDeskCookie(), get(B + "/summary"), null, null)).get("data");
        for (JsonNode x : fd.get("banners")) {
            assertThat(x.get("kind").asText()).isNotEqualTo("CARD_EXPIRING");
        }
    }

    @Test
    void cardExpiring_thisOrNextMonth_orAlreadyPast() throws Exception {
        for (String[] c : new String[][]{{"03", "2027", "true"}, {"04", "2027", "true"}, {"05", "2027", "false"}, {"12", "2026", "true"}}) {
            exec("UPDATE master.billing_authorizations SET exp_month = ?, exp_year = ? WHERE tenant_id = ? AND is_default", c[0], c[1], tenantId);
            assertThat(summary().at("/card/expiringSoon").asBoolean()).as(c[0] + "/" + c[1]).isEqualTo(Boolean.parseBoolean(c[2]));
        }
    }

    // ------------------------------------------------------------------------------------------ authorization matrix

    @Test
    void authorizationMatrix_everyRoute() throws Exception {
        String[][] routes = {{"GET", "/card"}, {"POST", "/card/initialize"}, {"POST", "/card/verify"}, {"POST", "/changes/preview"},
                {"POST", "/changes"}, {"POST", "/cancel"}, {"POST", "/reactivate"}};
        Cookie fd = frontDeskCookie();
        Cookie cu = customerCookie();
        for (String[] r : routes) {
            String body = r[0].equals("POST") ? "{}" : null;
            // anonymous: 401
            assertThat(send(null, r, body).getStatus()).as("anonymous " + r[1]).isEqualTo(401);
            // CUSTOMER and FRONT_DESK: 403 BEFORE any 409 (an unauthorized caller never learns the billing state)
            assertThat(send(cu, r, body).getStatus()).as("customer " + r[1]).isEqualTo(403);
            assertThat(send(fd, r, body).getStatus()).as("front desk " + r[1]).isEqualTo(403);
        }
        // the summary: CUSTOMER 403, anonymous 401, FRONT_DESK 200
        assertThat(as(null, get(B + "/summary"), null, null).getStatus()).isEqualTo(401);
        assertThat(as(cu, get(B + "/summary"), null, null).getStatus()).isEqualTo(403);
        assertThat(as(fd, get(B + "/summary"), null, null).getStatus()).isEqualTo(200);
    }

    @Test
    void aPlatformTokenIsRejected_andASuspendedTenantIs423() throws Exception {
        MockHttpServletResponse r = call(get(B + "/summary").header("X-Tenant-ID", tenant.slug()).cookie(adminCookie).header("Origin", CONSOLE));
        assertThat(r.getStatus()).isIn(401, 403);
        exec("UPDATE master.tenants SET status = 'SUSPENDED' WHERE id = ?", tenantId);
        try {
            assertThat(adminGet("/summary").getStatus()).isEqualTo(423);
            assertThat(adminPost("/cancel", "{}").getStatus()).isEqualTo(423);
        } finally {
            exec("UPDATE master.tenants SET status = 'ACTIVE' WHERE id = ?", tenantId);
        }
    }

    @Test
    void theSummaryNeverShowsAnotherTenantsData() throws Exception {
        // a second tenant with its own subscription on another plan: the caller sees only its own
        tenants.ensureTenant("billsum2");
        long other = scalar("SELECT id FROM master.tenants WHERE slug = 'billsum2'");
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", other);
        exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, lifecycle_status, payment_status, access_state, billing_mode, environment, "
                + "locked_price_pesewas) VALUES (?, ?, 'ACTIVE', 'CURRENT', 'FULL', 'PAYSTACK', 'TEST', 14900)", other, TestPlans.STARTER_ID);
        try {
            assertThat(summary().at("/plan/code").asText()).isEqualTo("GROWTH");
        } finally {
            exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", other);
        }
    }

    private MockHttpServletResponse send(Cookie who, String[] route, String body) throws Exception {
        var b = route[0].equals("GET") ? get(B + route[1]) : post(B + route[1]);
        return as(who, b, body, route[1].equals("/changes") ? idem() : null);
    }
}
