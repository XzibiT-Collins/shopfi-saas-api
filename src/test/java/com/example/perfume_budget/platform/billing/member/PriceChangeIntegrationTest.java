package com.example.perfume_budget.platform.billing.member;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.example.perfume_budget.platform.billing.audit.BillingActor;
import com.example.perfume_budget.support.TestPlans;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * BILL-03 AC7 / billing.md 6.4, 7.8 (BR-09, D3): a plan price change never touches a running subscription silently. A notice is
 * created for every live billed subscriber of the plan (a newer save REPLACES it, the price back at the lock drops it), mailed and
 * shown as a banner; the lock changes ONLY at the first renewal on or after {@code notifiedAt + priceChangeNoticeDays}; renewals
 * inside the window keep the old price; the pending change applies first; a subscriber who joined after the edit has no notice.
 */
class PriceChangeIntegrationTest extends AbstractMemberBillingIntegrationTest {

    static final long GROWTH = TestPlans.GROWTH_ID;
    @Autowired PriceChangeService priceChanges;
    Instant periodStart;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billprc");
        periodStart = now.minus(Duration.ofDays(10));
        putActive(GROWTH, "MONTHLY", 39900, periodStart);
    }

    @AfterEach
    void restorePrices() {
        exec("UPDATE master.plans SET monthly_price_pesewas = 39900, annual_discount_percent = 20 WHERE id = ?", GROWTH);
        publicPlanCache.evict();
    }

    private void editGrowth(int monthly, int discount) throws Exception {
        MockHttpServletResponse r = asAdmin(put(PLANS + "/" + GROWTH),
                planBody(GROWTH).put("monthlyPricePesewas", monthly).put("annualDiscountPercent", discount).toString());
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
    }

    private PriceChangeService.RenewalTerms renewAt(Instant at) {
        return new TransactionTemplate(cardTxm).execute(st -> priceChanges.applyAtRenewal(tenantId, at, BillingActor.SYSTEM));
    }

    private Instant noticeField(String column) {
        return Instant.parse(string("SELECT to_char(" + column + " AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.US\"Z\"') FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId));
    }

    @Test
    void aPriceEdit_createsANotice_mailsIt_showsTheBanner_andTouchesNothingElse() throws Exception {
        editGrowth(44900, 20);
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(scalar("SELECT old_price_pesewas FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isEqualTo(39900);
        assertThat(scalar("SELECT new_price_pesewas FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isEqualTo(44900);
        assertThat(Duration.between(noticeField("notified_at"), noticeField("earliest_effective_at"))).isEqualTo(Duration.ofDays(30));
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'PRICE_CHANGE_NOTICE' AND tenant_id = ?", tenantId)).isEqualTo(1);
        // the running subscription is NOT touched
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo("39900");
        JsonNode s = summary();
        assertThat(s.get("lockedPricePesewas").asLong()).isEqualTo(39900);
        assertThat(s.at("/priceChange/oldPricePesewas").asLong()).isEqualTo(39900);
        assertThat(s.at("/priceChange/newPricePesewas").asLong()).isEqualTo(44900);
        assertThat(s.at("/priceChange/interval").asText()).isEqualTo("MONTHLY");
        JsonNode banner = null;
        for (JsonNode b : s.get("banners")) {
            if (b.get("kind").asText().equals("PRICE_CHANGE_NOTICE")) {
                banner = b;
            }
        }
        assertThat(banner).isNotNull();
        assertThat(banner.get("severity").asText()).isEqualTo("INFO");
        assertThat(banner.at("/params/oldPricePesewas").asLong()).isEqualTo(39900);
        assertThat(banner.at("/params/newPricePesewas").asLong()).isEqualTo(44900);
        // the plan save runs on the system clock (now) and the billing clock sits in 2027: the next renewal (2027-04) is AFTER the
        // earliest effective instant, so it is the first one that charges the new price
        assertThat(s.at("/nextBilling/amountPesewas").asLong()).isEqualTo(44900);
        // an unchanged edit of something else creates no notice
        exec("DELETE FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId);
        MockHttpServletResponse r = asAdmin(put(PLANS + "/" + GROWTH), planBody(GROWTH).put("tagline", "NEW TAGLINE").toString());
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isZero();
    }

    @Test
    void renewalsInsideTheWindowKeepTheOldPrice_theFirstRenewalOnOrAfterTheEarliestInstantAppliesTheNewOne() throws Exception {
        editGrowth(44900, 20);
        Instant earliest = noticeField("earliest_effective_at");
        PriceChangeService.RenewalTerms before = renewAt(earliest.minusSeconds(1));
        assertThat(before.lockedPricePesewas()).isEqualTo(39900);
        assertThat(before.priceChangeApplied()).isFalse();
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isEqualTo(1);
        // exactly at the boundary the new price applies (table case C)
        PriceChangeService.RenewalTerms at = renewAt(earliest);
        assertThat(at.lockedPricePesewas()).isEqualTo(44900);
        assertThat(at.priceChangeApplied()).isTrue();
        assertThat(subscriptionField("locked_price_pesewas")).isEqualTo("44900");
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).as("the notice is spent").isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PRICE_CHANGE_APPLIED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        // a later renewal changes nothing more
        assertThat(renewAt(earliest.plus(Duration.ofDays(31))).priceChangeApplied()).isFalse();
    }

    @Test
    void aSecondEditRestartsTheNoticeClock_replacesTheNotice_andMailsAgain() throws Exception {
        editGrowth(44900, 20);
        long firstId = scalar("SELECT id FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId);
        Instant firstEarliest = noticeField("earliest_effective_at");
        Thread.sleep(1500);
        editGrowth(47900, 20);
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(scalar("SELECT id FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isNotEqualTo(firstId);
        assertThat(scalar("SELECT new_price_pesewas FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isEqualTo(47900);
        assertThat(scalar("SELECT old_price_pesewas FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).as("old = the LOCK, not the first edit").isEqualTo(39900);
        assertThat(noticeField("earliest_effective_at")).isAfter(firstEarliest);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'PRICE_CHANGE_NOTICE' AND tenant_id = ?", tenantId)).isEqualTo(2);
        // a renewal that would have been past the FIRST notice's date but is before the second's keeps the old price
        assertThat(renewAt(firstEarliest.plusSeconds(1)).lockedPricePesewas()).isEqualTo(39900);
        assertThat(renewAt(noticeField("earliest_effective_at")).lockedPricePesewas()).isEqualTo(47900);
    }

    @Test
    void aPriceBackAtTheLockedValue_dropsTheNotice() throws Exception {
        editGrowth(44900, 20);
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isEqualTo(1);
        editGrowth(39900, 20);
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(summary().get("priceChange").isNull()).isTrue();
    }

    @Test
    void aSubscriberWhoJoinedAfterTheEdit_hasTheCurrentPriceAndNoNotice() throws Exception {
        editGrowth(44900, 20);
        // a subscription that locked the NEW price (it subscribed after the edit)
        exec("DELETE FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenant_subscriptions SET locked_price_pesewas = 44900 WHERE tenant_id = ?", tenantId);
        editGrowth(44900, 20); // the same price again: nothing differs
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isZero();
    }

    @Test
    void annualSubscribers_followTheDerivedAnnualPrice_aDiscountChangeIsAPriceChange() throws Exception {
        putActive(GROWTH, "ANNUAL", 383040, periodStart);
        editGrowth(39900, 10); // 39900 x 12 x 90 / 100 = 430920
        assertThat(scalar("SELECT new_price_pesewas FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isEqualTo(430920);
        assertThat(scalar("SELECT old_price_pesewas FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isEqualTo(383040);
        assertThat(string("SELECT plan_interval FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isEqualTo("ANNUAL");
    }

    @Test
    void noNoticeForTrialsWithoutBilling_endedOrComplimentarySubscriptions() throws Exception {
        putSubscription("ACTIVE", "NONE", "FULL", "MANUAL");
        exec("UPDATE master.tenant_subscriptions SET plan_id = ?, locked_price_pesewas = 39900 WHERE tenant_id = ?", GROWTH, tenantId);
        editGrowth(44900, 20);
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).as("MANUAL").isZero();
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET plan_id = ?, locked_price_pesewas = 44900 WHERE tenant_id = ?", GROWTH, tenantId);
        editGrowth(47900, 20);
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).as("ended").isZero();
        putActive(GROWTH, "MONTHLY", 47900, periodStart);
        exec("UPDATE master.tenant_subscriptions SET complimentary = TRUE, payment_status = 'NONE' WHERE tenant_id = ?", tenantId);
        editGrowth(49900, 20);
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).as("complimentary").isZero();
    }

    @Test
    void thePendingChangeAppliesFirstAtTheRenewal_withTheCatalogPriceOfNow_andSpendsTheNotice() throws Exception {
        // downgrade to Starter is pending for the period end; then Growth's price changes (the member is leaving it anyway)
        assertThat(applyChange(preview(TestPlans.STARTER_ID, "MONTHLY").get("previewToken").asText(), idem()).getStatus()).isEqualTo(200);
        editGrowth(44900, 20);
        Instant end = instant("period_end", "tenant_subscriptions");
        PriceChangeService.RenewalTerms t = renewAt(end.plus(Duration.ofDays(31)));
        assertThat(t.pendingChangeApplied()).isTrue();
        assertThat(t.planId()).isEqualTo(TestPlans.STARTER_ID);
        assertThat(t.lockedPricePesewas()).isEqualTo(14900);
        assertThat(subscriptionField("pending_plan_id")).isNull();
        assertThat(scalar("SELECT count(*) FROM master.billing_price_change_notices WHERE tenant_id = ?", tenantId)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'PLAN_CHANGE_APPLIED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        assertThat(scalar("SELECT count(*) FROM master.billing_outbox WHERE kind = 'DOWNGRADE_APPLIED' AND tenant_id = ?", tenantId)).isEqualTo(1);
        // a pending change that is not yet due is left alone
    }

    @Test
    void aPendingChangeNotYetDueIsNotApplied() throws Exception {
        assertThat(applyChange(preview(TestPlans.STARTER_ID, "MONTHLY").get("previewToken").asText(), idem()).getStatus()).isEqualTo(200);
        PriceChangeService.RenewalTerms t = renewAt(instant("period_end", "tenant_subscriptions").minusSeconds(1));
        assertThat(t.pendingChangeApplied()).isFalse();
        assertThat(t.planId()).isEqualTo(GROWTH);
        assertThat(subscriptionField("pending_plan_id")).isEqualTo(String.valueOf(TestPlans.STARTER_ID));
    }
}
