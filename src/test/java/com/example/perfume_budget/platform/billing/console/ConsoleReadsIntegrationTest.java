package com.example.perfume_budget.platform.billing.console;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-06 AC1, AC5, AC7 (billing.md 11.1, 11.2, 11.5): the subscription list (every filter, sort, paging, search, facets, validation),
 * the detail (every block, the legal action set per state, the tenant without a row) and the merged history, on PostgreSQL with the fake
 * Paystack. No response carries an authorization, a secret or a webhook body.
 */
class ConsoleReadsIntegrationTest extends AbstractConsoleIntegrationTest {

    long otherId;
    String otherSlug;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billrd");
        otherSlug = "billrd-b";
        tenants.ensureTenant(otherSlug);
        otherId = scalar("SELECT id FROM master.tenants WHERE slug = ?", otherSlug);
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", otherId);
        putActive(GROWTH, "MONTHLY", 39900, now.minus(Duration.ofDays(10)));
    }

    /** A second subscription row for the other tenant in the state given (period / trial dates relative to the billing clock). */
    void other(String lifecycle, String payment, String access, String mode, boolean comp, boolean cancel, String interval, String env, Instant next) {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", otherId);
        exec("INSERT INTO master.tenant_subscriptions (tenant_id, plan_id, billing_interval, lifecycle_status, payment_status, access_state, billing_mode, "
                + "environment, complimentary, cancel_at_period_end, next_billing_at, trial_ends_at) VALUES (?,?,?,?,?,?,?,?,?,?,?::timestamptz,?::timestamptz)",
                otherId, SCALE, interval, lifecycle, payment, access, mode, env, comp, cancel, next == null ? null : next.toString(),
                lifecycle.equals("TRIALING") && next != null ? next.toString() : null);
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
    void rowsCarryThePublicSafeFields_andSearchFindsBySlugNameAndOwnerEmail() throws Exception {
        JsonNode page = list("search=billrd&size=100");
        assertThat(slugs(page)).containsExactlyInAnyOrder(slug);
        JsonNode row = page.get("items").get(0);
        assertThat(row.fieldNames()).toIterable().containsExactly("tenant", "plan", "interval", "state", "billingMode", "environment", "trialEndsAt",
                "currentPeriodEnd", "nextBillingAt", "nextBillingAmountPesewas", "cardOnFile", "lastPayment", "version");
        assertThat(row.at("/tenant/id").asLong()).isEqualTo(tenantId);
        assertThat(row.at("/plan/code").asText()).isEqualTo("GROWTH");
        assertThat(row.at("/cardOnFile").asBoolean()).isTrue();
        assertThat(row.at("/nextBillingAmountPesewas").asLong()).isEqualTo(39900);
        assertThat(row.at("/lastPayment").isNull()).isTrue();
        assertThat(row.toString()).doesNotContain("authorization").doesNotContain("AUTH_").doesNotContain("signature");
        assertThat(slugs(list("search=" + tenant.adminEmail().substring(0, 6).toUpperCase() + "&size=100"))).as("owner e-mail, any case").contains(slug);
        other("ACTIVE", "CURRENT", "FULL", "PAYSTACK", false, false, "MONTHLY", "TEST", now.plus(Duration.ofDays(1)));
        assertThat(slugs(list("search=BILLRD-"))).as("slug, any case").contains(otherSlug).doesNotContain(slug);
        assertThat(list("search=%25&size=100").get("totalElements").asLong()).as("a % is a literal, not a wildcard").isZero();
        assertThat(list("search=_____&size=100").get("totalElements").asLong()).as("a _ is a literal").isZero();
    }

    @Test
    void lastPaymentIsTheNewestNonCardAttempt() throws Exception {
        insertPayment(rn(1, 1), "RENEWAL", 39900, "FAILED", 1);
        exec("UPDATE master.billing_payments SET created_at = ?::timestamptz WHERE reference = ?", now.minusSeconds(3600).toString(), rn(1, 1));
        JsonNode row = list("search=billrd&size=100").get("items").get(0);
        assertThat(row.at("/lastPayment/status").asText()).isEqualTo("FAILED");
        assertThat(row.at("/lastPayment/amountPesewas").asLong()).isEqualTo(39900);
        assertThat(row.at("/lastPayment/at").asText()).isEqualTo(now.minusSeconds(3600).toString());
    }

    String rn(int n, int attempt) {
        return "sub-t-" + tenantId + "-rn-" + n + "-" + attempt;
    }

    @Test
    void everyFilterNarrowsTheSet() throws Exception {
        other("PAST_DUE", "RETRYING", "GRACE", "PAYSTACK", false, true, "ANNUAL", "TEST", now.plus(Duration.ofDays(2)));
        String both = "search=billrd&size=100&";
        assertThat(slugs(list(both + "status=PAST_DUE"))).containsExactly(otherSlug);
        assertThat(slugs(list(both + "status=PAST_DUE,ACTIVE"))).containsExactlyInAnyOrder(slug, otherSlug);
        assertThat(slugs(list(both + "paymentStatus=RETRYING"))).containsExactly(otherSlug);
        assertThat(slugs(list(both + "accessState=GRACE"))).containsExactly(otherSlug);
        assertThat(slugs(list(both + "planId=" + SCALE))).containsExactly(otherSlug);
        assertThat(slugs(list(both + "interval=ANNUAL"))).containsExactly(otherSlug);
        assertThat(slugs(list(both + "cancelAtPeriodEnd=true"))).containsExactly(otherSlug);
        assertThat(slugs(list(both + "cancelAtPeriodEnd=false"))).containsExactly(slug);
        assertThat(slugs(list(both + "failedPayments=true"))).containsExactly(otherSlug);
        assertThat(slugs(list(both + "failedPayments=false"))).containsExactly(slug);
        assertThat(slugs(list(both + "billingMode=PAYSTACK"))).containsExactlyInAnyOrder(slug, otherSlug);
        assertThat(slugs(list(both + "environment=TEST"))).containsExactlyInAnyOrder(slug, otherSlug);
        assertThat(slugs(list(both + "environment=LIVE"))).isEmpty();
        assertThat(slugs(list(both + "renewalsDueWithinDays=3"))).containsExactlyInAnyOrder(otherSlug);
        assertThat(slugs(list(both + "renewalsDueWithinDays=30"))).containsExactlyInAnyOrder(slug, otherSlug);
        assertThat(slugs(list(both + "complimentary=true"))).isEmpty();
        assertThat(slugs(list(both + "ended=true"))).isEmpty();
        assertThat(slugs(list(both + "trialing=true"))).isEmpty();
        other("TRIALING", "CURRENT", "FULL", "PAYSTACK", false, false, "MONTHLY", "TEST", now.plus(Duration.ofDays(4)));
        assertThat(slugs(list(both + "trialing=true"))).containsExactly(otherSlug);
        assertThat(slugs(list(both + "trialEndsWithinDays=3"))).isEmpty();
        assertThat(slugs(list(both + "trialEndsWithinDays=5"))).containsExactly(otherSlug);
        other("CANCELED", "NONE", "READ_ONLY", "PAYSTACK", false, false, "MONTHLY", "TEST", null);
        assertThat(slugs(list(both + "ended=true"))).containsExactly(otherSlug);
        assertThat(slugs(list(both + "ended=false"))).containsExactly(slug);
        other("ACTIVE", "NONE", "FULL", "PAYSTACK", true, false, "MONTHLY", "TEST", null);
        assertThat(slugs(list(both + "complimentary=true"))).containsExactly(otherSlug);
        JsonNode comp = list(both + "complimentary=true").get("items").get(0);
        assertThat(comp.at("/nextBillingAmountPesewas").isNull()).as("nothing is billed while complimentary").isTrue();
        other("ACTIVE", "CURRENT", "FULL", "MANUAL", false, false, "MONTHLY", null, null);
        assertThat(slugs(list(both + "billingMode=MANUAL"))).containsExactly(otherSlug);
        assertThat(list(both + "billingMode=MANUAL").get("items").get(0).at("/nextBillingAmountPesewas").isNull()).as("a MANUAL tenant is never charged").isTrue();
    }

    @Test
    void sortingNullsLast_pagingAndTheFacets() throws Exception {
        other("ACTIVE", "CURRENT", "FULL", "PAYSTACK", false, false, "MONTHLY", "TEST", now.plus(Duration.ofDays(1)));
        String q = "search=billrd&";
        assertThat(slugs(list(q + "sort=nextBillingAt&direction=asc"))).containsExactly(otherSlug, slug);
        assertThat(slugs(list(q + "sort=nextBillingAt&direction=desc"))).containsExactly(slug, otherSlug);
        assertThat(slugs(list(q + "sort=slug&direction=asc"))).containsExactly(slug, otherSlug);
        assertThat(slugs(list(q + "sort=slug&direction=desc"))).containsExactly(otherSlug, slug);
        exec("UPDATE master.tenant_subscriptions SET next_billing_at = NULL WHERE tenant_id = ?", otherId);
        assertThat(slugs(list(q + "sort=nextBillingAt&direction=asc"))).as("nulls last").containsExactly(slug, otherSlug);
        assertThat(slugs(list(q + "sort=nextBillingAt&direction=desc"))).as("nulls last also descending").containsExactly(slug, otherSlug);
        JsonNode p0 = list(q + "size=1&page=0");
        JsonNode p1 = list(q + "size=1&page=1");
        assertThat(p0.get("totalElements").asLong()).isEqualTo(2);
        assertThat(p0.get("totalPages").asInt()).isEqualTo(2);
        assertThat(slugs(p0)).hasSize(1);
        assertThat(slugs(p1)).hasSize(1).doesNotContainAnyElementsOf(slugs(p0));
        assertThat(slugs(list(q + "size=1&page=5"))).isEmpty();
        // facets count the WHOLE environment-filtered set, not the page
        JsonNode f = list("size=1").get("facets");
        assertThat(f.get("ACTIVE").asLong()).isEqualTo(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE lifecycle_status = 'ACTIVE'"));
        assertThat(f.get("COMPLIMENTARY").asLong()).isEqualTo(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE complimentary"));
        assertThat(f.get("FAILED_PAYMENTS").asLong()).isEqualTo(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE payment_status IN ('RETRYING','FAILED')"));
        long due = scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE next_billing_at <= ?::timestamptz AND lifecycle_status IN ('TRIALING','ACTIVE','PAST_DUE') AND NOT complimentary",
                now.plus(Duration.ofDays(7)).toString());
        assertThat(f.get("RENEWALS_DUE_7D").asLong()).isEqualTo(due);
        JsonNode live = list("size=1&environment=LIVE").get("facets");
        assertThat(live.get("ACTIVE").asLong()).isEqualTo(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE lifecycle_status = 'ACTIVE' AND environment = 'LIVE'"));
    }

    @Test
    void anInvalidParameterIs400WithTheFieldMap_unknownParametersAreIgnored() throws Exception {
        for (String bad : new String[]{"status=BOGUS", "status=ACTIVE,NOPE", "paymentStatus=x", "accessState=x", "planId=abc", "planId=0", "interval=WEEKLY",
                "billingMode=x", "environment=x", "cancelAtPeriodEnd=yes", "complimentary=1", "trialing=maybe", "trialEndsWithinDays=0",
                "trialEndsWithinDays=366", "renewalsDueWithinDays=x", "failedPayments=x", "ended=x", "sort=password", "direction=up", "page=-1", "size=0",
                "size=101", "search=" + "x".repeat(65)}) {
            MockHttpServletResponse r = cGet("/subscriptions?" + bad);
            assertThat(r.getStatus()).as(bad).isEqualTo(400);
            String field = bad.substring(0, bad.indexOf('='));
            assertThat(body(r).at("/description").asText()).isEqualTo("Validation failed");
            assertThat(body(r).at("/data/" + field).asText()).as(bad).isNotBlank();
        }
        MockHttpServletResponse many = cGet("/subscriptions?status=NOPE&size=0&interval=x");
        assertThat(body(many).get("data").size()).as("every violation in one map").isEqualTo(3);
        assertThat(cGet("/subscriptions?unknown=1&search=billrd").getStatus()).isEqualTo(200);
    }

    // ------------------------------------------------------------------------------------------------------------ detail

    @Test
    void detail_hasEveryBlock_theLegalActions_andNoSecret() throws Exception {
        successPayment(rn(1, 1), 39900, now.minusSeconds(60));
        JsonNode d = detail();
        assertThat(d.fieldNames()).toIterable().containsExactly("tenant", "plan", "interval", "state", "billingMode", "environment", "manualRestriction",
                "allowedActions", "releasablePaymentId", "trialEndsAt", "currentPeriod", "anchorAt", "nextBillingAt", "lockedPricesPesewas", "grace", "pendingChange", "priceChange",
                "complimentary", "card", "version", "timeline", "payments", "documents", "adjustments", "recentAudit");
        assertThat(d.at("/tenant/slug").asText()).isEqualTo(slug);
        assertThat(d.get("releasablePaymentId").isNull()).as("nothing in flight to release").isTrue();
        assertThat(d.at("/plan/code").asText()).isEqualTo("GROWTH");
        assertThat(d.at("/lockedPricesPesewas/MONTHLY").asLong()).isEqualTo(39900);
        assertThat(d.at("/card/last4").asText()).matches("[0-9]{4}");
        assertThat(d.at("/payments/0/refundableRemainingPesewas").asLong()).isEqualTo(39900);
        assertThat(d.at("/payments/0/refundableUntil").asText()).isEqualTo(now.minusSeconds(60).plus(Duration.ofDays(90)).toString());
        assertThat(d.at("/version").asInt()).isEqualTo(subVersion());
        assertThat(allowed()).containsExactly("ACTIVATE", "RESTRICT", "CHANGE_PLAN", "CANCEL_NOW", "CANCEL_AT_PERIOD_END", "GRANT_COMPLIMENTARY");
        String json = d.toString();
        assertThat(json).doesNotContain("AUTH_").doesNotContain("authorization_code").doesNotContain("signature").doesNotContain("sk_test").doesNotContain("customer_code");
    }

    @Test
    void allowedActions_followTheStateFunction_forEveryStateOfTheLifecycle() throws Exception {
        exec("UPDATE master.tenant_subscriptions SET manual_restriction = TRUE, access_state = 'READ_ONLY' WHERE tenant_id = ?", tenantId);
        assertThat(allowed()).containsExactly("ACTIVATE", "RESTORE", "CHANGE_PLAN", "CANCEL_NOW", "CANCEL_AT_PERIOD_END", "GRANT_COMPLIMENTARY");
        exec("UPDATE master.tenant_subscriptions SET manual_restriction = FALSE, access_state = 'FULL', cancel_at_period_end = TRUE WHERE tenant_id = ?", tenantId);
        assertThat(allowed()).containsExactly("ACTIVATE", "RESTRICT", "CHANGE_PLAN", "CANCEL_NOW", "REACTIVATE", "GRANT_COMPLIMENTARY");
        putTrialing(GROWTH, 39900, 5);
        assertThat(allowed()).containsExactly("ACTIVATE", "RESTRICT", "EXTEND_TRIAL", "CHANGE_PLAN", "CANCEL_NOW", "CANCEL_AT_PERIOD_END", "GRANT_COMPLIMENTARY");
        putSubscription("PAST_DUE", "RETRYING", "GRACE", "PAYSTACK");
        assertThat(allowed()).containsExactly("ACTIVATE", "RESTRICT", "CHANGE_PLAN", "CANCEL_NOW", "CANCEL_AT_PERIOD_END", "RETRY_PAYMENT_NOW", "GRANT_COMPLIMENTARY");
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        assertThat(allowed()).containsExactly("ACTIVATE", "GRANT_COMPLIMENTARY");
        putSubscription("ACTIVE", "NONE", "FULL", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET complimentary = TRUE WHERE tenant_id = ?", tenantId);
        assertThat(allowed()).containsExactly("GRANT_COMPLIMENTARY", "END_COMPLIMENTARY");
        exec("UPDATE master.tenant_subscriptions SET complimentary = FALSE, pending_plan_id = ?, pending_interval = 'MONTHLY', pending_effective_at = ?::timestamptz WHERE tenant_id = ?",
                STARTER, now.plusSeconds(3600).toString(), tenantId);
        assertThat(allowed()).contains("CLEAR_PENDING_CHANGE");
    }

    @Test
    void aTenantWithoutARow_readsAsManualFromTheLegacyProjection_withEmptyLists() throws Exception {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET subscription_status = 'ACTIVE', access_state = 'FULL', billing_managed = FALSE WHERE id = ?", tenantId);
        JsonNode d = detail();
        assertThat(d.at("/billingMode").asText()).isEqualTo("MANUAL");
        assertThat(d.at("/state/lifecycleStatus").asText()).isEqualTo("ACTIVE");
        assertThat(d.at("/version").asInt()).isZero();
        assertThat(d.get("timeline")).isEmpty();
        assertThat(d.get("payments")).isEmpty();
        assertThat(d.get("adjustments")).isEmpty();
        assertThat(d.at("/allowedActions").toString()).contains("ACTIVATE");
        assertThat(scalar("SELECT count(*) FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId)).as("a read creates nothing").isZero();
    }

    @Test
    void aMalformedAndAnUnknownSlug_areTheIdenticalNotFound() throws Exception {
        MockHttpServletResponse unknown = cGet("/subscriptions/no-such-shop");
        MockHttpServletResponse malformed = cGet("/subscriptions/NO_SUCH_SHOP");
        MockHttpServletResponse tooShort = cGet("/subscriptions/ab");
        MockHttpServletResponse injection = cGet("/subscriptions/x'OR'1'='1");
        for (MockHttpServletResponse r : new MockHttpServletResponse[]{unknown, malformed, tooShort, injection}) {
            assertThat(r.getStatus()).isEqualTo(404);
            assertThat(r.getContentAsString()).isEqualTo(unknown.getContentAsString());
        }
        assertThat(cGet("/subscriptions/no-such-shop/history").getStatus()).isEqualTo(404);
    }

    // ------------------------------------------------------------------------------------------------------------ history

    @Test
    void history_mergesPaymentsAdjustmentsDocumentsTransitionsAndRefundRequests_newestFirst_andPages() throws Exception {
        long pay = successPayment(rn(1, 1), 39900, now.minusSeconds(500));
        exec("INSERT INTO master.billing_refunds (tenant_id, payment_id, environment, refund_key, amount_pesewas, status, created_at) VALUES (?,?, 'TEST', 'sub-rf-t-9001', 100, 'PENDING', ?::timestamptz)",
                tenantId, pay, now.minusSeconds(100).toString());
        MockHttpServletResponse restrict = act("RESTRICT", null);
        assertThat(restrict.getStatus()).as(restrict.getContentAsString()).isEqualTo(200);
        MockHttpServletResponse r = cGet("/subscriptions/" + slug + "/history?size=50");
        assertThat(r.getStatus()).isEqualTo(200);
        conforms("HistoryEnvelope", r);
        JsonNode items = body(r).at("/data/items");
        List<String> kinds = new ArrayList<>();
        items.forEach(i -> kinds.add(i.get("kind").asText() + ":" + i.get("summary").asText()));
        assertThat(kinds).containsExactly("TRANSITION:ACCESS_RESTRICTED_MANUAL", "REFUND:REFUND_PENDING", "PAYMENT:PAYMENT_SUCCESS");
        assertThat(items.get(2).get("amountPesewas").asLong()).isEqualTo(39900);
        assertThat(items.get(2).get("reference").asText()).isEqualTo(rn(1, 1));
        assertThat(items.get(0).get("id").isNull()).isTrue();
        MockHttpServletResponse page = cGet("/subscriptions/" + slug + "/history?size=1&page=1");
        assertThat(body(page).at("/data/items")).hasSize(1);
        assertThat(body(page).at("/data/totalElements").asInt()).isEqualTo(3);
        assertThat(cGet("/subscriptions/" + slug + "/history?size=0").getStatus()).isEqualTo(400);
        assertThat(cGet("/subscriptions/" + slug + "/history?page=-1").getStatus()).isEqualTo(400);
    }
}
