package com.example.perfume_budget.platform.billing;

import com.example.perfume_budget.platform.billing.fake.FakeCard;
import com.example.perfume_budget.platform.billing.paystack.PaystackModels.ChargeCommand;
import com.example.perfume_budget.platform.billing.paystack.PaystackResult;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * BILL-02 / billing.md 9.5.1, 21 item 16: a stored card token is deactivated at Paystack and its ciphertext erased on replace,
 * on subscription end + {@code cardTokenRetentionDaysAfterEnd} days, and on tenant purge; failures retry with backoff and alert;
 * the display data and the reference survive; a deactivated authorization can never be charged.
 */
class AuthorizationLifecycleIntegrationTest extends AbstractCardIntegrationTest {

    @Autowired MeterRegistry meters;
    long authId;
    String code;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billauthlc");
        enableBilling();
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        authId = storeCard(tenantId, FakeCard.SUCCESS);
        code = authorizations.chargeToken(tenantId, BillingEnvironment.TEST).orElseThrow().chargeCode();
    }

    private String authStatus(long id) {
        return string("SELECT status FROM master.billing_authorizations WHERE id = ?", id);
    }

    private void assertErased(long id) {
        assertThat(authStatus(id)).isEqualTo("DEACTIVATED");
        assertThat(string("SELECT authorization_code_encrypted FROM master.billing_authorizations WHERE id = ?", id)).as("no ciphertext survives").isNull();
        assertThat(string("SELECT signature_hmac FROM master.billing_authorizations WHERE id = ?", id)).isNull();
        assertThat(string("SELECT reference FROM master.billing_authorizations WHERE id = ?", id)).as("the reference survives").startsWith("sub-card-t-");
        var card = authorizations.byId(id).orElseThrow();
        assertThat(card.last4()).as("display data survives: history and documents still render").isEqualTo("4081");
        assertThat(card.brand()).isEqualTo("visa");
        assertThat(authorizations.chargeToken(tenantId, BillingEnvironment.TEST)).as("a deactivated authorization can never be charged").isEmpty();
    }

    private boolean chargeable(String c) {
        return paystackClient.chargeAuthorization(BillingEnvironment.TEST, new ChargeCommand(ownerEmail(), 100, c, "sub-t-" + tenantId + "-mn-" + System.nanoTime() % 1000000 + "-1"))
                instanceof PaystackResult.Ok<?>;
    }

    @Test
    void replaced_isDeactivatedAtPaystack_thenTheCiphertextIsErased_theNewCardKeepsWorking() throws Exception {
        long newId = storeCard(tenantId, FakeCard.INSUFFICIENT_FUNDS);
        assertThat(authStatus(authId)).isEqualTo("REPLACED");
        assertThat(authStatus(newId)).isEqualTo("ACTIVE");
        assertThat(string("SELECT authorization_code_encrypted FROM master.billing_authorizations WHERE id = ?", authId)).as("until Paystack answered").isNotNull();
        round.runOnce(billingClock.now());
        assertErasedExceptDefault(authId);
        assertThat(chargeable(code)).as("Paystack no longer accepts the old code").isFalse();
        assertThat(authStatus(newId)).isEqualTo("ACTIVE");
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'CARD_DEACTIVATED' AND tenant_id = ?", tenantId)).isEqualTo(1);
    }

    private void assertErasedExceptDefault(long id) {
        assertThat(authStatus(id)).isEqualTo("DEACTIVATED");
        assertThat(string("SELECT authorization_code_encrypted FROM master.billing_authorizations WHERE id = ?", id)).isNull();
        assertThat(string("SELECT signature_hmac FROM master.billing_authorizations WHERE id = ?", id)).isNull();
        assertThat(authorizations.byId(id).orElseThrow().last4()).isEqualTo("4081");
    }

    @Test
    void afterTheSubscriptionEnds_theCardIsKeptForTheRetentionWindow_thenDeactivated() throws Exception {
        putSubscription("CANCELED", "NONE", "READ_ONLY", "PAYSTACK");
        exec("UPDATE master.tenant_subscriptions SET updated_at = ?::timestamptz WHERE tenant_id = ?", billingClock.now().minus(6, ChronoUnit.DAYS).toString(), tenantId);
        round.runOnce(billingClock.now());
        assertThat(authStatus(authId)).as("6 days after the end: inside the 7 day window").isEqualTo("ACTIVE");
        exec("UPDATE master.tenant_subscriptions SET updated_at = ?::timestamptz WHERE tenant_id = ?", billingClock.now().minus(8, ChronoUnit.DAYS).toString(), tenantId);
        round.runOnce(billingClock.now());
        assertErased(authId);
    }

    @Test
    void retentionZero_deactivatesAtOnce_andAResubscribedTenantKeepsItsCard() throws Exception {
        setting("cardTokenRetentionDaysAfterEnd", 0);
        // a member who subscribes again inside the window (lifecycle live again) keeps the card
        putSubscription("ACTIVE", "CURRENT", "FULL", "PAYSTACK");
        round.runOnce(billingClock.now());
        assertThat(authStatus(authId)).isEqualTo("ACTIVE");
        putSubscription("EXPIRED", "NONE", "READ_ONLY", "PAYSTACK");
        round.runOnce(billingClock.now());
        assertErased(authId);
    }

    @Test
    void aPurgedTenant_losesItsAuthorization_atTheNextRound_whateverTheSubscriptionSays() throws Exception {
        exec("DELETE FROM master.tenant_subscriptions WHERE tenant_id = ?", tenantId);
        exec("UPDATE master.tenants SET status = 'ACTIVE' WHERE id = ?", tenantId); // untouched: the tenant still exists
        round.runOnce(billingClock.now());
        assertThat(authStatus(authId)).isEqualTo("ACTIVE");
        long ghost = storeCardForGhostTenant();
        round.runOnce(billingClock.now());
        assertThat(authStatus(ghost)).isEqualTo("DEACTIVATED");
        assertThat(string("SELECT authorization_code_encrypted FROM master.billing_authorizations WHERE id = ?", ghost)).isNull();
    }

    private long storeCardForGhostTenant() {
        long ghostTenant = 9_000_000_000L + System.nanoTime() % 1000;
        String c = fake.mintAuthorization(FakeCard.SUCCESS, "ghost@card.test");
        var a = new com.example.perfume_budget.platform.billing.paystack.PaystackModels.Authorization(c, "SIG_G", "visa", "4081", "12", "2030", "B", "card", true);
        return new org.springframework.transaction.support.TransactionTemplate(cardTxm).execute(st ->
                authorizations.storeDefault(ghostTenant, BillingEnvironment.TEST, "sub-card-t-ghostghostghostghostgho", a));
    }

    @Test
    void aFailedDeactivation_leavesTheRowAsItIs_retriesWithBackoff_alertsAfterRepeatedFailures_thenSucceeds() throws Exception {
        storeCard(tenantId, FakeCard.INSUFFICIENT_FUNDS); // authId is REPLACED
        double failedBefore = meters.counter("shopfi.billing.authorization.cleanup.failed").count();
        fake.outage(503);
        Instant t0 = billingClock.now();
        round.runOnce(t0);
        assertThat(authStatus(authId)).isEqualTo("REPLACED");
        assertThat(string("SELECT authorization_code_encrypted FROM master.billing_authorizations WHERE id = ?", authId)).as("untouched").isNotNull();
        assertThat(scalar("SELECT deactivation_attempts FROM master.billing_authorizations WHERE id = ?", authId)).isEqualTo(1);
        round.runOnce(t0.plusSeconds(1));
        assertThat(scalar("SELECT deactivation_attempts FROM master.billing_authorizations WHERE id = ?", authId)).as("backoff: not retried within it").isEqualTo(1);
        round.runOnce(t0.plus(10, ChronoUnit.MINUTES));
        round.runOnce(t0.plus(2, ChronoUnit.HOURS));
        assertThat(scalar("SELECT deactivation_attempts FROM master.billing_authorizations WHERE id = ?", authId)).isEqualTo(3);
        assertThat(meters.counter("shopfi.billing.authorization.cleanup.failed").count()).isGreaterThan(failedBefore);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log WHERE action = 'CARD_DEACTIVATION_FAILED'")).isEqualTo(1);
        fake.reset();
        fake.acceptSecret(TEST_SK);
        round.runOnce(t0.plus(2, ChronoUnit.DAYS));
        assertThat(authStatus(authId)).isEqualTo("DEACTIVATED");
    }

    @Test
    void aCodePaystackNoLongerKnows_countsAsDeactivated() throws Exception {
        storeCard(tenantId, FakeCard.INSUFFICIENT_FUNDS);
        fake.reset(); // the fake forgets every authorization: deactivation answers 404
        fake.acceptSecret(TEST_SK);
        round.runOnce(billingClock.now());
        assertThat(authStatus(authId)).isEqualTo("DEACTIVATED");
    }

    @Test
    void deactivatedIsTerminal_andNoCiphertextOrFingerprintCanBeStoredOnIt() {
        exec("UPDATE master.billing_authorizations SET status = 'REPLACED' WHERE id = ?", authId);
        round.runOnce(billingClock.now());
        assertThat(authStatus(authId)).isEqualTo("DEACTIVATED");
        assertThatThrownBy(() -> exec("UPDATE master.billing_authorizations SET status = 'ACTIVE' WHERE id = ?", authId)).hasMessageContaining("terminal");
        assertThatThrownBy(() -> exec("UPDATE master.billing_authorizations SET authorization_code_encrypted = 'v1:x' WHERE id = ?", authId)).isNotNull();
    }
}
