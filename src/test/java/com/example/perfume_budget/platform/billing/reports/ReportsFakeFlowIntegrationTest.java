package com.example.perfume_budget.platform.billing.reports;

import com.example.perfume_budget.platform.billing.AbstractCardIntegrationTest;
import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.fake.FakeOutcome;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * BILL-07 AC3 on history the application itself writes: real signups through the card step on the fake Paystack (hold, provisioning,
 * E1 trial start), the billing round charging trial ends (E2 success, E5 decline), and the report read back. Nothing is seeded by
 * hand: the ledger rows and the subscription history come from the production code paths, including a store awaiting its first
 * payment (the same card on a second tenant, billing.md 5.7 and 7.13, PLAN-07a: never charged by the round, never revenue, never a
 * trial, never at risk) and the CARD_VERIFY holds and their refunds that must never count.
 */
class ReportsFakeFlowIntegrationTest extends AbstractCardIntegrationTest {

    @BeforeEach
    void setUp() throws Exception {
        AbstractReportsIntegrationTest.clearHistory();
        enableBilling();
    }

    @AfterEach
    void tearDown() {
        AbstractReportsIntegrationTest.clearHistory();
    }

    private long signup(FakeCard card) throws Exception {
        Signup s = newSignup();
        String token = signupAndVerify(s).get("cardSetupToken").asText();
        assertThat(callback(checkout(s, token, card), token).getStatus()).isEqualTo(200);
        awaitActive(s.slug());
        return tenantIdOf(s.slug());
    }

    private JsonNode summary(Instant from, Instant to) throws Exception {
        var r = asAdmin(get("/api/v1/platform/billing/reports/summary").param("from", from.toString()).param("to", to.toString())
                .param("environment", "TEST"), null);
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }

    @Test
    void signupsAndTrialEndCharges_onTheFake_giveTheHandComputedSummary() throws Exception {
        Instant start = billingClock.now().truncatedTo(ChronoUnit.SECONDS);
        long price = scalar("SELECT monthly_price_pesewas FROM master.plans WHERE is_default_for_signup");
        long a = signup(FakeCard.SUCCESS);   // trial granted
        long b = signup(FakeCard.SUCCESS);   // same card: no free trial, the store awaits its first payment (PLAN-07a)
        long c = signup(FakeCard.TIMEOUT);   // another card and e-mail: trial granted, its first charge will be declined
        assertThat(sub(b, "trial_ends_at")).isNull();
        assertThat(sub(b, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        fake.script("sub-t-" + c + "-tc", FakeOutcome.DECLINED);

        round.runOnce(billingClock.now().plusSeconds(1)); // the holds refund; B is never charged by the round
        assertThat(sub(b, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(sub(a, "lifecycle_status")).isEqualTo("TRIALING");

        billingClock.advanceSeconds(15L * 86400);
        round.runOnce(billingClock.now());
        assertThat(sub(a, "lifecycle_status")).isEqualTo("ACTIVE");
        assertThat(sub(c, "lifecycle_status")).isEqualTo("PAST_DUE");
        assertThat(sub(c, "payment_status")).isIn("RETRYING", "FAILED");
        assertThat(sub(b, "lifecycle_status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE tenant_id = ? AND purpose <> 'CARD_VERIFY'", b)).isZero();
        assertThat(scalar("SELECT count(*) FROM master.billing_payments WHERE purpose = 'CARD_VERIFY' AND status = 'SUCCESS'")).isEqualTo(3);
        assertThat(scalar("SELECT count(*) FROM master.billing_subscription_history WHERE tenant_id IN (?, ?, ?)", a, b, c)).as("E1 then E2 or E5 for A and C, E21 for B").isGreaterThanOrEqualTo(5);

        Instant to = billingClock.now().plus(1, ChronoUnit.DAYS);
        JsonNode s = summary(start.minus(1, ChronoUnit.DAYS), to);
        // gross: A only, never the three 100-pesewa holds; their refunds are not netted
        assertThat(s.at("/revenue/grossCollectedPesewas").asLong()).isEqualTo(price);
        assertThat(s.at("/revenue/refundedPesewas").asLong()).isZero();
        assertThat(s.at("/revenue/netRevenuePesewas").asLong()).isEqualTo(price);
        // MRR as at `to`: A and the PAST_DUE C; the unpaid B is not in MRR
        assertThat(s.get("mrrPesewas").asLong()).isEqualTo(2 * price);
        assertThat(s.get("activeSubscriptions").asLong()).isEqualTo(2);
        assertThat(s.get("arpuPesewas").asLong()).isEqualTo(price);
        assertThat(s.get("newSubscriptions").asLong()).isEqualTo(1);
        assertThat(s.at("/failedPayments/count").asLong()).isEqualTo(1);
        assertThat(s.at("/failedPayments/amountPesewas").asLong()).isEqualTo(price);
        assertThat(s.at("/outstanding/subscriptions").asLong()).isEqualTo(1);
        assertThat(s.at("/outstanding/amountAtRiskPesewas").asLong()).isEqualTo(price);
        // trials ended: A (converted) and C (declined); B never had a trial and is not at risk (it owes nothing yet)
        assertThat(s.at("/trialConversion/trialsEnded").asLong()).isEqualTo(2);
        assertThat(s.at("/trialConversion/converted").asLong()).isEqualTo(1);
        assertThat(s.at("/trialConversion/rateBps").asInt()).isEqualTo(5000);
        assertThat(s.at("/cancellations/scheduled").asLong()).isZero();
        assertThat(s.at("/cancellations/effective").asLong()).isZero();
        // as at a moment before the trial ends, nobody was paying: the history answers for the past
        JsonNode early = summary(start.minus(1, ChronoUnit.DAYS), start.plus(7, ChronoUnit.DAYS));
        assertThat(early.get("mrrPesewas").asLong()).isZero();
        assertThat(early.get("activeSubscriptions").asLong()).isZero();
        // nothing of it is LIVE
        JsonNode live = asAdminLive(start.minus(1, ChronoUnit.DAYS), to);
        assertThat(live.get("mrrPesewas").asLong()).isZero();
        assertThat(live.at("/revenue/grossCollectedPesewas").asLong()).isZero();
    }

    private JsonNode asAdminLive(Instant from, Instant to) throws Exception {
        var r = asAdmin(get("/api/v1/platform/billing/reports/summary").param("from", from.toString()).param("to", to.toString())
                .param("environment", "LIVE"), null);
        assertThat(r.getStatus()).isEqualTo(200);
        return body(r).get("data");
    }
}
