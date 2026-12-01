package com.example.perfume_budget.platform.billing.console;

import com.example.perfume_budget.platform.billing.card.CardVerifyRefunds;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BILL-07b AC8 L4b (PR #86 delta review): the billing round's retry of a card verification hold refund that is still PENDING. Before it asks
 * Paystack again it looks for OUR key in the refund listing, and that listing is now read page after page from before the request until it
 * is PROVEN complete ({@code meta.total}). A refund Paystack holds behind 100 newer ones is found and applied, never requested twice; a
 * listing that is not proven complete (no {@code meta.total}, a short page before the total) never leads to a second request.
 */
class CardVerifyRefundRetryIntegrationTest extends AbstractConsoleIntegrationTest {

    @Autowired CardVerifyRefunds cardRefunds;

    String holdRef;
    long refundId;
    String key;

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billcvr");
        holdRef = "sub-card-t-" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        long payment = scalar("INSERT INTO master.billing_payments (tenant_id, tenant_slug, tenant_owner_email, environment, reference, purpose, amount_pesewas, "
                + "status, attempt_no, customer_email, paid_at, verified_at, created_at) VALUES (?,?,?, 'TEST', ?, 'CARD_VERIFY', 100, 'SUCCESS', 1, ?, "
                + "?::timestamptz, ?::timestamptz, ?::timestamptz) RETURNING id", tenantId, slug, ownerEmail(), holdRef, ownerEmail(), now.toString(),
                now.toString(), now.toString());
        fake.seedTransaction(holdRef, 100, ownerEmail(), "success");
        // the row as CardVerifyRefunds.insertOwed writes it, five minutes old (the round retries rows older than 60 seconds)
        refundId = scalar("SELECT nextval(pg_get_serial_sequence('master.billing_refunds', 'id'))");
        key = "sub-rf-t-" + refundId;
        exec("INSERT INTO master.billing_refunds (id, tenant_id, payment_id, environment, refund_key, amount_pesewas, reason, created_at) "
                + "VALUES (?,?,?, 'TEST', ?, 100, 'CARD_VERIFY', now() - interval '5 minutes')", refundId, tenantId, payment, key);
    }

    String refundStatus() {
        return string("SELECT status FROM master.billing_refunds WHERE id = ?", refundId);
    }

    long postsForTheHold() {
        return fake.requests("POST", "/refund").size(); // the fake is reset per test: every POST /refund here is for the hold
    }

    /** 100 refunds of another transaction, all NEWER than ours and inside the old 3-day window: they fill page 1 of the listing. */
    void hundredNewerRefunds(Instant after) {
        String other = "sub-t-" + tenantId + "-rn-9-1";
        fake.seedTransaction(other, 10_000_000, ownerEmail(), "success");
        for (int i = 0; i < 100; i++) {
            fake.createRefundAtPaystack(other, 100, null, "processed", after.plusSeconds(1 + i));
        }
    }

    @Test
    void aHoldRefundPaystackHoldsOnPageTwo_isAppliedFromTheListing_neverRequestedTwice() {
        Instant at = billingClock.now().minus(Duration.ofSeconds(200));
        fake.createRefundAtPaystack(holdRef, 100, key, "processed", at);
        hundredNewerRefunds(at);
        cardRefunds.retryOwed(50);
        assertThat(fake.requests("GET", "/refund").stream().anyMatch(q -> String.valueOf(q.query()).contains("page=2"))).as("page 2 was read").isTrue();
        assertThat(postsForTheHold()).as("Paystack already has it: never requested again").isZero();
        assertThat(refundStatus()).as("applied from the listing").isEqualTo("COMPLETED");
    }

    @Test
    void aListingWithoutMetaTotal_provesNothing_theRefundIsNotRequestedAgain() {
        fake.refundListMeta(-1);
        cardRefunds.retryOwed(50);
        assertThat(fake.requests("GET", "/refund")).as("the listing was asked").isNotEmpty();
        assertThat(postsForTheHold()).as("an unproven absence never re-requests").isZero();
        assertThat(refundStatus()).isEqualTo("PENDING");
    }

    @Test
    void aShortPageBeforeMetaTotal_provesNothing_theRefundIsNotRequestedAgain() {
        fake.refundListMeta(5); // Paystack says it holds 5 more refunds than it lists
        cardRefunds.retryOwed(50);
        assertThat(postsForTheHold()).as("an unproven absence never re-requests").isZero();
        assertThat(refundStatus()).isEqualTo("PENDING");
    }

    /** BILL-07c AC3 (PR #87 L3, kills Q3; adopted from the reviewer's probe): an unproven listing that is NOT empty never re-requests either. */
    @Test
    void aNonEmptyUnprovenListing_neverReRequests() {
        hundredNewerRefunds(billingClock.now().minus(Duration.ofSeconds(200)));
        fake.refundListMeta(5);
        cardRefunds.retryOwed(50);
        assertThat(postsForTheHold()).as("an unproven, non-empty listing never re-requests").isZero();
        assertThat(refundStatus()).isEqualTo("PENDING");
        fake.refundListMeta(-1);
        cardRefunds.retryOwed(50);
        assertThat(postsForTheHold()).as("no meta at all, non-empty").isZero();
        assertThat(refundStatus()).isEqualTo("PENDING");
    }

    /** BILL-07c AC3 (adopted probe): our key behind 200 newer refunds (page 3 is short, total reached) is applied; two rounds send nothing. */
    @Test
    void ourKeyOnAShortLastPage_isApplied_andTwoRoundsSendNothing() {
        Instant at = billingClock.now().minus(Duration.ofSeconds(250));
        fake.createRefundAtPaystack(holdRef, 100, key, "processed", at);
        hundredNewerRefunds(at);
        hundredNewerRefunds(at.plusSeconds(200));
        cardRefunds.retryOwed(50);
        cardRefunds.retryOwed(50);
        assertThat(postsForTheHold()).isZero();
        assertThat(refundStatus()).isEqualTo("COMPLETED");
    }

    @Test
    void aListingProvenCompleteWithoutOurKey_requestsTheRefundOnce_withTheKeyAndTheExplicitAmount_fromBeforeTheRequest() {
        fake.refundsAre("processed");
        cardRefunds.retryOwed(50);
        assertThat(postsForTheHold()).as("proven absent: asked once").isEqualTo(1);
        assertThat(fake.requests("POST", "/refund").get(0).amount()).as("the explicit amount of the hold").isEqualTo(100L);
        assertThat(refundStatus()).as("completed by OUR key (the apply matches merchant_note)").isEqualTo("COMPLETED");
        Instant created = Instant.parse(string("SELECT to_char(created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS\"Z\"') FROM master.billing_refunds WHERE id = ?", refundId));
        assertThat(fake.requests("GET", "/refund").stream().map(ConsoleRefundRecoveryIntegrationTest::query).filter(q -> q.contains("from="))
                .map(q -> Instant.parse(q.replaceAll(".*from=([^&]+).*", "$1"))).allMatch(f -> !f.isAfter(created.minus(Duration.ofMinutes(10)))))
                .as("the listing starts 10 minutes before the request row").isTrue();
        // a second round: the refund is no longer owed, nothing more is sent
        cardRefunds.retryOwed(50);
        assertThat(postsForTheHold()).isEqualTo(1);
    }
}
