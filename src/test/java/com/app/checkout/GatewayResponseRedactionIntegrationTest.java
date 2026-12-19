package com.app.checkout;

import com.app.dto.payment.response.PaystackVerifyTransactionResponse;
import com.app.support.TestTenant;
import com.app.task.GatewayResponseRetentionJob;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * LAUNCH-01 (PAY-02 AC3) on the real app and Postgres: a provider body that reaches a payment row through the webhook or
 * the verify poll is stored as the whitelisted copy only (no customer e-mail, name, phone, IP, bin, authorization code,
 * card signature or metadata), and the retention job reduces OLD raw rows in every tenant schema and in master while it
 * leaves recent rows alone.
 */
class GatewayResponseRedactionIntegrationTest extends AbstractCheckoutIntegrationTest {

    static final String EMAIL = "pii.customer@mail.example";
    static final String IP = "198.51.100.77";
    static final String[] PII = {EMAIL, IP, "Ama Mensah", "+233200000077", "408408", "AUTH_secretcode77", "SIG_fingerprint77",
            "CUS_code77", "Ghana Commercial Bank", "pii.customer"};

    @Autowired GatewayResponseRetentionJob retention;

    /** A realistic Paystack event: customer, IP, full authorization, metadata with personal data. */
    static String piiEvent(String type, String reference, long amountMinor) {
        return "{\"event\":\"" + type + "\",\"data\":{\"id\":5550001,\"domain\":\"test\",\"reference\":\"" + reference
                + "\",\"status\":\"" + ("charge.success".equals(type) ? "success" : "failed") + "\",\"amount\":" + amountMinor
                + ",\"currency\":\"GHS\",\"channel\":\"card\",\"gateway_response\":\"Approved\",\"message\":null,"
                + "\"paid_at\":\"2026-12-18T10:00:00.000Z\",\"created_at\":\"2026-12-18T09:59:00.000Z\",\"fees\":150,"
                + "\"ip_address\":\"" + IP + "\",\"metadata\":{\"custom_fields\":[{\"display_name\":\"Name\",\"value\":\"Ama Mensah\"}],"
                + "\"phone\":\"+233200000077\"},\"fees_breakdown\":null,\"log\":{\"history\":[{\"type\":\"input\",\"message\":\"" + EMAIL + "\"}]},"
                + "\"authorization\":{\"authorization_code\":\"AUTH_secretcode77\",\"bin\":\"408408\",\"last4\":\"4081\","
                + "\"exp_month\":\"12\",\"exp_year\":\"2030\",\"channel\":\"card\",\"card_type\":\"visa \",\"bank\":\"Ghana Commercial Bank\","
                + "\"country_code\":\"GH\",\"brand\":\"visa\",\"reusable\":true,\"signature\":\"SIG_fingerprint77\",\"account_name\":\"Ama Mensah\"},"
                + "\"customer\":{\"id\":77,\"first_name\":\"Ama\",\"last_name\":\"Mensah\",\"email\":\"" + EMAIL + "\","
                + "\"customer_code\":\"CUS_code77\",\"phone\":\"+233200000077\",\"metadata\":null,\"risk_action\":\"default\"},"
                + "\"plan\":{},\"subaccount\":{},\"requested_amount\":" + amountMinor + "}}";
    }

    private JsonNode ok(MvcResult r) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }

    private long totalMinor(String orderNumber) {
        return jdbc.queryForObject("SELECT total_amount * 100 FROM tenant_acme.orders WHERE order_number = ?",
                BigDecimal.class, orderNumber).longValue();
    }

    private String stored(TestTenant t, String reference) {
        return jdbc.queryForObject("SELECT gateway_response::text FROM " + t.schemaName()
                + ".payments WHERE provider_payment_reference = ?", String.class, reference);
    }

    private static void assertNoPii(String stored) {
        assertThat(stored).isNotNull();
        for (String p : PII) {
            assertThat(stored).as("stored copy must not contain %s", p).doesNotContain(p);
        }
        assertThat(stored).doesNotContain("customer").doesNotContain("ip_address").doesNotContain("metadata")
                .doesNotContain("authorization").doesNotContain("bin");
    }

    private record Order(Customer customer, String number, String reference) {}

    private Order openOrder(String email) throws Exception {
        long p = product(acme, "Redact " + UUID.randomUUID().toString().substring(0, 5), "40.00", 10);
        Customer c = customer(acme, email);
        cart(c, p, 1);
        JsonNode first = ok(checkout(c, "redact-" + UUID.randomUUID(), null));
        return new Order(c, first.get("orderNumber").asText(), first.at("/data/reference").asText());
    }

    // ---- write path ------------------------------------------------------------------------------------------------

    @Test
    void successWebhook_storesTheWhitelistedCopyOnly() throws Exception {
        Gateway g = configureGateway(acme);
        Order o = openOrder("r-success-" + UUID.randomUUID() + "@acme.test");

        assertThat(webhook(g, piiEvent("charge.success", o.reference(), totalMinor(o.number())))).isEqualTo(200);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(orderStatus(acme, o.number())).isEqualTo("COMPLETED"));

        String stored = stored(acme, o.reference());
        assertNoPii(stored);
        JsonNode n = json.readTree(stored);
        assertThat(n.get("_redacted").asInt()).isEqualTo(1);
        assertThat(n.get("event").asText()).isEqualTo("charge.success");
        assertThat(n.get("reference").asText()).isEqualTo(o.reference());
        assertThat(n.get("status").asText()).isEqualTo("success");
        assertThat(n.get("amount").asLong()).isEqualTo(totalMinor(o.number()));
        assertThat(n.get("currency").asText()).isEqualTo("GHS");
        assertThat(n.get("channel").asText()).isEqualTo("card");
        assertThat(n.get("gateway_response").asText()).isEqualTo("Approved");
        assertThat(n.get("fees").asInt()).isEqualTo(150);
        assertThat(n.at("/card/brand").asText()).isEqualTo("visa");
        assertThat(n.at("/card/last4").asText()).isEqualTo("4081");
        // the business columns settlement relies on are unaffected
        assertThat(jdbc.queryForObject("SELECT status FROM tenant_acme.payments WHERE provider_payment_reference = ?",
                String.class, o.reference())).isEqualTo("COMPLETED");
    }

    @Test
    void failureWebhook_storesTheWhitelistedCopyOnly_andKeepsTheFailureReasonColumn() throws Exception {
        Gateway g = configureGateway(acme);
        Order o = openOrder("r-failed-" + UUID.randomUUID() + "@acme.test");

        assertThat(webhook(g, piiEvent("charge.failed", o.reference(), totalMinor(o.number())))).isEqualTo(200);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(orderStatus(acme, o.number())).isEqualTo("FAILED"));

        String stored = stored(acme, o.reference());
        assertNoPii(stored);
        assertThat(json.readTree(stored).get("status").asText()).isEqualTo("failed");
        assertThat(jdbc.queryForObject("SELECT payment_method FROM tenant_acme.payments WHERE provider_payment_reference = ?",
                String.class, o.reference())).isEqualTo("card");
    }

    @Test
    void verifyPoll_storesTheWhitelistedCopy() throws Exception {
        Order o = openOrder("r-verify-" + UUID.randomUUID() + "@acme.test");
        verifyAnswer = new PaystackVerifyTransactionResponse(true, "ok", new PaystackVerifyTransactionResponse.Data(
                "success", o.reference(), BigDecimal.valueOf(totalMinor(o.number())), "GHS", "mobile_money", "Approved"));

        assertThat(verify(o.customer(), o.reference()).getResponse().getStatus()).isEqualTo(200);
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(orderStatus(acme, o.number())).isEqualTo("COMPLETED"));
        JsonNode n = json.readTree(stored(acme, o.reference()));
        assertThat(n.get("_redacted").asInt()).isEqualTo(1);
        assertThat(n.get("channel").asText()).isEqualTo("mobile_money");
        assertThat(n.get("reference").asText()).isEqualTo(o.reference());
    }

    // ---- retention ---------------------------------------------------------------------------------------------------

    private String seedRawPayment(TestTenant t, int ageDays) {
        String s = t.schemaName();
        String ref = "ret-" + UUID.randomUUID();
        Long orderId = jdbc.queryForObject("INSERT INTO " + s + ".orders (order_number, status, delivery_status, created_at) "
                + "VALUES (?, 'FAILED', 'PENDING', now()) RETURNING id", Long.class, "RET-" + UUID.randomUUID().toString().substring(0, 8));
        jdbc.update("INSERT INTO " + s + ".payments (system_reference, provider_payment_reference, order_id, provider, amount, currency, "
                        + "status, customer_email, gateway_response, created_at) VALUES (?, ?, ?, 'PAYSTACK', 10.00, 'GHS', 'FAILED', "
                        + "'c@example.com', CAST(? AS jsonb), now() - make_interval(days => ?))",
                "sys-" + UUID.randomUUID(), ref, orderId, piiEvent("charge.failed", ref, 1000), ageDays);
        return ref;
    }

    private long seedRawWebhookEvent(int ageDays) {
        String ref = "sub-ret-" + UUID.randomUUID();
        return jdbc.queryForObject("INSERT INTO master.billing_webhook_events (environment, dedupe_key, event_type, reference, "
                        + "body_hash, payload, status, received_at) VALUES ('TEST', ?, 'charge.success', ?, ?, ?, 'PROCESSED', "
                        + "now() - make_interval(days => ?)) RETURNING id", Long.class,
                UUID.randomUUID().toString().replace("-", ""), ref, "0".repeat(64), piiEvent("charge.success", ref, 1000), ageDays);
    }

    private String webhookPayload(long id) {
        return jdbc.queryForObject("SELECT payload FROM master.billing_webhook_events WHERE id = ?", String.class, id);
    }

    @Test
    void retention_reducesOldRawRowsInEveryTenantSchemaAndMaster_leavesRecentRows_andIsIdempotent() throws Exception {
        String oldAcme = seedRawPayment(acme, 40);
        String oldBravo = seedRawPayment(bravo, 31);
        String recentAcme = seedRawPayment(acme, 2);
        long oldEvent = seedRawWebhookEvent(45);
        long recentEvent = seedRawWebhookEvent(1);
        String recentRaw = stored(acme, recentAcme);
        String recentEventRaw = webhookPayload(recentEvent);
        assertThat(stored(acme, oldAcme)).contains(EMAIL);

        GatewayResponseRetentionJob.Result first = retention.run();
        assertThat(first.paymentRows()).isGreaterThanOrEqualTo(2);
        assertThat(first.webhookRows()).isGreaterThanOrEqualTo(1);
        assertThat(first.failedSchemas()).isZero();

        // old rows: reduced, in BOTH tenant schemas
        for (String[] row : new String[][]{{"acme", oldAcme}, {"bravo", oldBravo}}) {
            String s = stored("acme".equals(row[0]) ? acme : bravo, row[1]);
            assertNoPii(s);
            JsonNode n = json.readTree(s);
            assertThat(n.get("_redacted").asInt()).isEqualTo(1);
            assertThat(n.get("reference").asText()).isEqualTo(row[1]);
            assertThat(n.at("/card/last4").asText()).isEqualTo("4081");
        }
        // master: reduced to the receiver's minimal record and marked
        String ev = webhookPayload(oldEvent);
        assertNoPii(ev);
        assertThat(json.readTree(ev).at("/data/reference").asText()).startsWith("sub-ret-");
        assertThat(jdbc.queryForObject("SELECT payload_minimal FROM master.billing_webhook_events WHERE id = ?", Boolean.class, oldEvent)).isTrue();

        // recent rows: untouched
        assertThat(stored(acme, recentAcme)).isEqualTo(recentRaw);
        assertThat(webhookPayload(recentEvent)).isEqualTo(recentEventRaw);
        assertThat(jdbc.queryForObject("SELECT payload_minimal FROM master.billing_webhook_events WHERE id = ?", Boolean.class, recentEvent)).isFalse();

        // a second run (another day, another instance) changes none of them again
        String oldAcmeAfter = stored(acme, oldAcme);
        retention.run();
        assertThat(stored(acme, oldAcme)).isEqualTo(oldAcmeAfter);
        assertThat(webhookPayload(oldEvent)).isEqualTo(ev);
        assertThat(stored(acme, recentAcme)).isEqualTo(recentRaw);
    }

    @Test
    void retention_walksSmallBatches_andStopsAtTheRowBudget_theRestFollowsNextRun() throws Exception {
        java.util.List<String> refs = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            refs.add(seedRawPayment(acme, 60));
        }
        java.time.Clock clock = java.time.Clock.systemDefaultZone();
        // batch size 1, at most 2 rows a run: one run reduces exactly 2 rows (possibly older leftovers first), a later one the rest
        GatewayResponseRetentionJob small = new GatewayResponseRetentionJob(jdbc, clock, true, 30, 1, 2);
        GatewayResponseRetentionJob.Result r = small.run();
        assertThat(r.paymentRows() + r.webhookRows()).isEqualTo(2);
        for (int i = 0; i < 5; i++) {
            small.run();
        }
        for (String ref : refs) {
            assertNoPii(stored(acme, ref));
        }
        // a disabled job does nothing when scheduled
        String raw = seedRawPayment(acme, 60);
        new GatewayResponseRetentionJob(jdbc, clock, false, 30, 500, 1000).scheduled();
        assertThat(stored(acme, raw)).contains(EMAIL);
        retention.run();
        assertNoPii(stored(acme, raw));
    }
}
