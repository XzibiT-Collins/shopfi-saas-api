package com.app.platform.billing.webhook;

import com.app.platform.billing.AbstractLedgerIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * billing.md 12.1-12.4 and Security S3 / 21 items 3, 21: the receiver on the REAL filter chain with a header-less server POST
 * (no Origin, no cookie, no tenant host): the signature matrix, uniform 401, 404 for an unknown environment, 400 / 413, the dedupe
 * key, "200 only after the commit", ignored events, no cookie / CORS side effects, and nothing but a counter for a bad signature.
 */
class PaystackWebhookReceiverIntegrationTest extends AbstractLedgerIntegrationTest {

    @Autowired MeterRegistry meters;

    @BeforeEach
    void setUp() throws Exception {
        setUpTenantAndKeys("billwh");
    }

    private double invalidCount() {
        var c = meters.find("app.billing.webhook.invalid").counters();
        return c.stream().mapToDouble(x -> x.count()).sum();
    }

    private static final String BODY = chargeBody("charge.success", 4099260516L, "sub-t-1-tc-0-1", 39900, "success");

    @Test
    void validSignature_isAcceptedAfterTheRowIsCommitted_withTheDocumentedBody() throws Exception {
        MockHttpServletResponse r = signedHook(BODY);
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getContentAsString()).isEqualTo("{\"description\":null,\"data\":{\"result\":\"Accepted\"}}");
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events WHERE status = 'RECEIVED'")).isEqualTo(1);
        assertThat(string("SELECT dedupe_key FROM master.billing_webhook_events"))
                .isEqualTo(DedupeKey.sha256Hex("charge.success|4099260516|success".getBytes(StandardCharsets.UTF_8)));
        assertThat(string("SELECT body_hash FROM master.billing_webhook_events")).isEqualTo(DedupeKey.sha256Hex(BODY.getBytes(StandardCharsets.UTF_8)));
        // LAUNCH-01: stored already reduced and marked, so the retention job never has to read it
        assertThat(string("SELECT payload_minimal::text FROM master.billing_webhook_events")).isEqualTo("true");
    }

    @Test
    void headerlessServerPost_noOrigin_noCookie_noCorsOrCookieSideEffects() throws Exception {
        MockHttpServletResponse r = signedHook(BODY);
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getHeader("Set-Cookie")).isNull();
        assertThat(r.getHeader("Access-Control-Allow-Origin")).isNull();
        // a BROWSER request (it carries an Origin that is not the console) is refused by the platform Origin guard: the guard
        // never rejects a header-less server POST, and Paystack sends no Origin
        long rows = scalar("SELECT count(*) FROM master.billing_webhook_events");
        MockHttpServletResponse withOrigin = call(post(HOOK_TEST).contentType("application/json").header("Origin", "https://evil.example")
                .header("x-paystack-signature", sign(TEST_SK, BODY)).content(BODY));
        assertThat(withOrigin.getStatus()).isEqualTo(403);
        assertThat(withOrigin.getHeader("Access-Control-Allow-Origin")).isNull();
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events")).isEqualTo(rows);
    }

    @Test
    void wrongMissingMalformedAndOtherEnvironmentSignatures_areAll401_withOnlyACounter() throws Exception {
        double before = invalidCount();
        long rows = scalar("SELECT count(*) FROM master.billing_webhook_events");
        long audit = scalar("SELECT count(*) FROM master.billing_audit_log");
        String ok = sign(TEST_SK, BODY);
        List<String> bad = new java.util.ArrayList<>();
        bad.add(sign(TEST_SK, BODY + " "));                       // signature of other bytes
        bad.add(sign(LIVE_SK, BODY));                              // the OTHER environment's secret
        bad.add("00".repeat(64));                                  // right shape, wrong value
        bad.add(ok.substring(0, 127));                             // truncated
        bad.add(ok + "0");                                         // too long
        bad.add("zz" + ok.substring(2));                           // not hex
        bad.add("");
        bad.add(null);                                             // header missing
        for (String s : bad) {
            MockHttpServletResponse r = hook(HOOK_TEST, BODY, s);
            assertThat(r.getStatus()).as("signature " + s).isEqualTo(401);
            assertThat(r.getContentAsString()).isEqualTo("{\"description\":\"Invalid signature\",\"data\":null}");
        }
        assertThat(invalidCount() - before).isEqualTo(bad.size());
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events")).as("no event row").isEqualTo(rows);
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log")).as("no audit row").isEqualTo(audit);
    }

    @Test
    void anEnvironmentWithoutKeys_answersExactlyLikeABadSignature() throws Exception {
        // LIVE has no stored keys: even a "correct-looking" signature is the same 401, not a 404 and not another body
        MockHttpServletResponse unconfigured = hook(HOOK_LIVE, BODY, sign(LIVE_SK, BODY));
        MockHttpServletResponse bad = hook(HOOK_TEST, BODY, "00".repeat(64));
        assertThat(unconfigured.getStatus()).isEqualTo(401);
        assertThat(unconfigured.getContentAsString()).isEqualTo(bad.getContentAsString());
        assertThat(unconfigured.getHeaderNames()).containsExactlyInAnyOrderElementsOf(bad.getHeaderNames());
    }

    @Test
    void anUnknownEnvironmentSegment_is404() throws Exception {
        for (String env : List.of("staging", "TEST", "Live", "prod", "test%20")) {
            MockHttpServletResponse r = hook("/api/v1/platform/billing/webhooks/paystack/" + env, BODY, sign(TEST_SK, BODY));
            assertThat(r.getStatus()).as(env).isIn(404, 400); // "test%20" is refused by the container before routing
        }
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events")).isZero();
    }

    @Test
    void validSignatureButNotAnEvent_is400_andStoresNothing() throws Exception {
        for (String body : List.of("{\"hello\":\"world\"}", "[1,2]", "not json", "{\"event\":5,\"data\":{}}", "{\"event\":\"charge.success\"}",
                "{\"event\":\"charge.success\",\"data\":[]}", "{\"event\":\"\",\"data\":{}}")) {
            MockHttpServletResponse r = signedHook(body);
            assertThat(r.getStatus()).as(body).isEqualTo(400);
            assertThat(r.getContentAsString()).isEqualTo("{\"description\":\"Invalid payload\",\"data\":null}");
        }
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events")).isZero();
    }

    @Test
    void theSignatureIsCheckedBeforeTheBodyIsParsed_aGarbageBodyWithABadSignatureIs401Not400() throws Exception {
        assertThat(hook(HOOK_TEST, "not json at all", "00".repeat(64)).getStatus()).isEqualTo(401);
        assertThat(hook(HOOK_TEST, "{\"hello\":\"world\"}", null).getStatus()).isEqualTo(401);
    }

    @Test
    void bodyLargerThan64KiB_is413_evenWithAValidSignature_andExactly64KiBIsAccepted() throws Exception {
        String pad = "x".repeat(PaystackWebhookController.MAX_BODY_BYTES);
        String big = "{\"event\":\"charge.success\",\"data\":{\"id\":1,\"pad\":\"" + pad + "\"}}";
        MockHttpServletResponse r = signedHook(big);
        assertThat(r.getStatus()).isEqualTo(413);
        assertThat(r.getContentAsString()).isEqualTo("{\"description\":\"Payload too large\",\"data\":null}");
        String head = "{\"event\":\"x.y\",\"data\":{\"id\":2,\"pad\":\"";
        String tail = "\"}}";
        String exact = head + "p".repeat(PaystackWebhookController.MAX_BODY_BYTES - head.length() - tail.length()) + tail;
        assertThat(exact.getBytes(StandardCharsets.UTF_8)).hasSize(PaystackWebhookController.MAX_BODY_BYTES);
        assertThat(signedHook(exact).getStatus()).isEqualTo(200);
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events")).isEqualTo(1);
    }

    @Test
    void theCapIsEnforcedWhileStreaming_neverByTrustingContentLength() throws Exception {
        // a stream that would deliver gigabytes: the reader stops at the cap + 1 byte
        long[] served = {0};
        InputStream endless = new InputStream() {
            @Override
            public int read() {
                served[0]++;
                return 'a';
            }

            @Override
            public int read(byte[] b, int off, int len) {
                served[0] += len;
                java.util.Arrays.fill(b, off, off + len, (byte) 'a');
                return len;
            }
        };
        assertThat(PaystackWebhookController.readCapped(endless)).isNull();
        assertThat(served[0]).isLessThanOrEqualTo(PaystackWebhookController.MAX_BODY_BYTES + 1L + 8192);
        assertThat(PaystackWebhookController.readCapped(new ByteArrayInputStream(new byte[PaystackWebhookController.MAX_BODY_BYTES]))).hasSize(PaystackWebhookController.MAX_BODY_BYTES);
    }

    @Test
    void theSameEventFiveTimes_isOneRow_oneAccepted_fourDuplicates_neverReprocessed() throws Exception {
        List<String> results = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            results.add(body(signedHook(BODY)).get("data").get("result").asText());
        }
        assertThat(results).containsExactly("Accepted", "Duplicate", "Duplicate", "Duplicate", "Duplicate");
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events")).isEqualTo(1);
        // a different status of the same subject is a different event
        String failed = chargeBody("charge.success", 4099260516L, "sub-t-1-tc-0-1", 39900, "failed");
        assertThat(body(signedHook(failed)).get("data").get("result").asText()).isEqualTo("Accepted");
        assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events")).isEqualTo(2);
    }

    @Test
    void anEventWeStoreAndIgnore_answersIgnored_andIsNeverQueued() throws Exception {
        for (String ev : List.of("customeridentification.success", "transfer.success", "refund.pending", "refund.processing", "subscription.create")) {
            String b = "{\"event\":\"" + ev + "\",\"data\":{\"id\":" + ev.length() + ",\"status\":\"x\"}}";
            assertThat(body(signedHook(b)).get("data").get("result").asText()).as(ev).isEqualTo("Ignored");
        }
        assertThat(eventsWithStatus("IGNORED")).isEqualTo(5);
        assertThat(eventsWithStatus("RECEIVED")).isZero();
        assertThat(worker.round()).isZero();
    }

    @Test
    void otherMethodsAndTheTrailingPathFallToThePlatformRule_401() throws Exception {
        assertThat(call(get(HOOK_TEST)).getStatus()).isEqualTo(401);
        assertThat(call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(HOOK_TEST).contentType("application/json").content(BODY)).getStatus()).isEqualTo(401);
        assertThat(call(post(HOOK_TEST + "/extra").contentType("application/json").header("x-paystack-signature", sign(TEST_SK, BODY)).content(BODY)).getStatus())
                .isIn(401, 404);
        assertThat(call(post("/api/v1/platform/billing/webhooks/paystack").contentType("application/json").content(BODY)).getStatus()).isIn(401, 404, 405);
    }

    @Test
    void theDedupeKeysOfTheContractTable_areReproducedExactly() throws Exception {
        String doc = java.nio.file.Files.readString(java.nio.file.Path.of("docs/api/billing.md"));
        record V(String event, String ident, String status, String key) { }
        for (V v : List.of(new V("charge.success", "4099260516", "success", "f6d640f661abcb5bd1a7812378f52b33f2711c85e2ff148dd40bf99388955f5a"),
                new V("charge.success", "4099260999", "success", "f6c27e7b96e7abe9f86dc2e98ab8ecb81d214c3e02f865f8dcf32d57bfc991b1"),
                new V("charge.failed", "4099261000", "failed", "541b9ed6e2cf263ead677b6a25d2fd1e72bfaece4322894aaa49e12fa341c28f"),
                new V("refund.processed", "3490187341", "processed", "a499f03367c992d75f6689327fd7dd8dcbc50803b3a69a4d9222a29c1be4644e"))) {
            assertThat(doc).contains(v.key());
            assertThat(DedupeKey.sha256Hex((v.event() + "|" + v.ident() + "|" + v.status()).getBytes(StandardCharsets.UTF_8))).isEqualTo(v.key());
        }
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertThat(DedupeKey.of("charge.success", mapper.readTree("{\"id\":4099260516,\"status\":\"success\"}"), new byte[0]))
                .isEqualTo("f6d640f661abcb5bd1a7812378f52b33f2711c85e2ff148dd40bf99388955f5a");
        assertThat(DedupeKey.of("refund.processed", mapper.readTree("{\"refund_reference\":\"3490187341\",\"status\":\"processed\"}"), new byte[0]))
                .isEqualTo("a499f03367c992d75f6689327fd7dd8dcbc50803b3a69a4d9222a29c1be4644e");
        // no identifier at all: the hash of the raw body
        byte[] raw = "{\"event\":\"a.b\",\"data\":{\"x\":1}}".getBytes(StandardCharsets.UTF_8);
        assertThat(DedupeKey.of("a.b", mapper.readTree("{\"x\":1}"), raw)).isEqualTo(DedupeKey.sha256Hex(raw));
        // first present of id, reference, refund_reference
        assertThat(DedupeKey.of("e", mapper.readTree("{\"reference\":\"r1\",\"refund_reference\":\"x\",\"status\":\"s\"}"), raw))
                .isEqualTo(DedupeKey.sha256Hex("e|r1|s".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void theWorkedSignatureOfTheContract_isReproduced() {
        String body = "{\"event\":\"charge.success\",\"data\":{\"id\":4099260516,\"domain\":\"live\",\"status\":\"success\",\"reference\":\"sub-l-12-tc-0-1\","
                + "\"amount\":39900,\"currency\":\"GHS\",\"paid_at\":\"2026-12-11T09:30:06.000Z\",\"channel\":\"card\",\"customer\":{\"email\":\"owner@acme.example\"},"
                + "\"authorization\":{\"authorization_code\":\"AUTH_docsexample\",\"reusable\":true,\"channel\":\"card\",\"card_type\":\"visa\",\"last4\":\"4081\","
                + "\"exp_month\":\"12\",\"exp_year\":\"2029\",\"bank\":\"TEST BANK\",\"signature\":\"SIG_docsexample\"}}}";
        String expected = "45a0e8ee6ed1aab37614deaeeb549ef70b35d3926487a6cf2aa89f69a6003fd22e3ebb0986e48a3c076d418da14ff0b7a5a7f436a0e7a2ba6b1a71a0e2843823";
        assertThat(sign("docs-example-secret-not-a-real-key", body)).isEqualTo(expected);
        assertThat(WebhookSignature.valid("docs-example-secret-not-a-real-key", body.getBytes(StandardCharsets.UTF_8), expected)).isTrue();
        assertThat(WebhookSignature.valid("docs-example-secret-not-a-real-key", (body + "\n").getBytes(StandardCharsets.UTF_8), expected)).isFalse();
    }

    @Test
    void theOptionalIpAllowList_answers404ForAnotherAddress_beforeTheBodyIsRead_andAllowsTheListedOne() throws Exception {
        exec("UPDATE master.billing_settings SET webhook_ip_allowlist_enabled = TRUE, webhook_ip_allowlist = '[\"10.9.9.9\"]'::jsonb");
        webhookConfig.invalidate();
        try {
            assertThat(signedHook(BODY).getStatus()).as("MockMvc comes from 127.0.0.1").isEqualTo(404);
            assertThat(scalar("SELECT count(*) FROM master.billing_webhook_events")).isZero();
            exec("UPDATE master.billing_settings SET webhook_ip_allowlist = '[\"127.0.0.1\"]'::jsonb");
            webhookConfig.invalidate();
            assertThat(signedHook(BODY).getStatus()).isEqualTo(200);
            // a forged X-Forwarded-For never counts (the trusted-proxy client IP rule)
            exec("UPDATE master.billing_settings SET webhook_ip_allowlist = '[\"10.9.9.9\"]'::jsonb");
            webhookConfig.invalidate();
            assertThat(call(post(HOOK_TEST).contentType("application/json").header("X-Forwarded-For", "10.9.9.9")
                    .header("x-paystack-signature", sign(TEST_SK, BODY)).content(BODY)).getStatus()).isEqualTo(404);
        } finally {
            exec("UPDATE master.billing_settings SET webhook_ip_allowlist_enabled = FALSE, webhook_ip_allowlist = '[]'::jsonb");
            webhookConfig.invalidate();
        }
    }

    @Test
    void aDatabaseFailureWhileStoring_is503_soPaystackRedelivers_andNeverA200() throws Exception {
        exec("ALTER TABLE master.billing_webhook_events RENAME TO billing_webhook_events_off");
        try {
            MockHttpServletResponse r = signedHook(BODY);
            assertThat(r.getStatus()).isEqualTo(503);
        } finally {
            exec("ALTER TABLE master.billing_webhook_events_off RENAME TO billing_webhook_events");
        }
        assertThat(signedHook(BODY).getStatus()).as("the redelivery is accepted").isEqualTo(200);
    }

    /**
     * L6: reads of the two tables a signature check needs (settings for the allow-list, credentials for the secret). Counting
     * transactions of the whole shared database also counted every other JVM and scheduler; these counters are specific to what the
     * test is about. Statistics are flushed asynchronously, hence the pause.
     */
    private static long dbTransactions() throws InterruptedException {
        Thread.sleep(1600);
        return scalar("SELECT coalesce(sum(coalesce(seq_scan,0) + coalesce(idx_scan,0)), 0) FROM pg_stat_all_tables WHERE schemaname = 'master' "
                + "AND relname IN ('billing_settings', 'billing_paystack_credentials')");
    }

    @Test
    void aFloodOfMalformedSignatureHeaders_doesNoDatabaseReadAndNoDecrypt() throws Exception {
        signedHook(BODY); // warm everything else up
        long before = dbTransactions();
        double invalidBefore = invalidCount();
        for (int i = 0; i < 150; i++) {
            String header = switch (i % 5) {
                case 0 -> null;
                case 1 -> "";
                case 2 -> "zz".repeat(64);
                case 3 -> "ab".repeat(63);
                default -> "ab".repeat(65);
            };
            assertThat(hook(HOOK_TEST, BODY, header).getStatus()).isEqualTo(401);
        }
        long used = dbTransactions() - before;
        assertThat(invalidCount() - invalidBefore).isEqualTo(150);
        assertThat(used).as("150 bad-header requests must read neither the settings nor the credentials").isZero();
    }

    @Test
    void theSecretIsCachedPerCredentialsVersion_aCredentialsPutTakesEffectOnTheNextWebhook() throws Exception {
        assertThat(signedHook(BODY).getStatus()).isEqualTo(200);
        // rotate the key: the OLD secret stops working at once, the NEW one works, with no wait for the cache lifetime
        String rotated = TEST_SK.replace("0002", "0003"); // another documentation value, never a real key
        assertThat(putCredentials("test", TEST_PK, rotated).getStatus()).isEqualTo(200);
        String other = chargeBody("charge.success", 777, "sub-t-1-tc-0-2", 5, "success");
        assertThat(hook(HOOK_TEST, other, sign(TEST_SK, other)).getStatus()).isEqualTo(401);
        assertThat(hook(HOOK_TEST, other, sign(rotated, other)).getStatus()).isEqualTo(200);
    }
}
