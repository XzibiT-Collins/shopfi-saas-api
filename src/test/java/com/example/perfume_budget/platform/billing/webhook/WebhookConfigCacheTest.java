package com.example.perfume_budget.platform.billing.webhook;

import com.example.perfume_budget.platform.billing.BillingEnvironment;
import com.example.perfume_budget.platform.billing.paystack.CredentialAccess;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsData;
import com.example.perfume_budget.platform.billing.settings.BillingSettingsService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Security low: no settings / credentials read for a bad header, the secret and allow-list are cached and invalidated by a write. */
class WebhookConfigCacheTest {

    private final AtomicInteger secretReads = new AtomicInteger();
    private final BillingSettingsService settings = mock(BillingSettingsService.class);
    private final BillingSettingsData data = mock(BillingSettingsData.class);
    private String secret = "fake-secret-one";

    private WebhookConfigCache cache(long seconds) {
        when(settings.current()).thenReturn(data);
        when(data.webhookIpAllowlistEnabled()).thenReturn(false);
        when(data.webhookIpAllowlist()).thenReturn(List.of());
        CredentialAccess creds = new CredentialAccess() {
            @Override
            public Optional<String> secretKey(BillingEnvironment e) {
                secretReads.incrementAndGet();
                return e == BillingEnvironment.TEST ? Optional.of(secret) : Optional.empty();
            }

            @Override
            public void keyRejected(BillingEnvironment e) {
            }
        };
        return new WebhookConfigCache(creds, settings, seconds);
    }

    @Test
    void theSecretIsReadOnce_thenServedFromTheCache_andAWriteInvalidatesIt() {
        WebhookConfigCache c = cache(30);
        for (int i = 0; i < 50; i++) {
            assertThat(c.secret(BillingEnvironment.TEST)).contains("fake-secret-one");
            c.ipAllowed("10.0.0.1");
        }
        assertThat(secretReads.get()).as("one load: both environments once").isEqualTo(2);
        assertThat(String.valueOf(org.springframework.test.util.ReflectionTestUtils.getField(c, "snapshot"))).doesNotContain("fake-secret-one");
        secret = "fake-secret-two";
        c.invalidateNowAndAfterCommit();
        assertThat(c.secret(BillingEnvironment.TEST)).contains("fake-secret-two");
        assertThat(secretReads.get()).isEqualTo(4);
    }

    @Test
    void theCacheHasABoundedLifetime() throws Exception {
        WebhookConfigCache c = cache(1);
        c.secret(BillingEnvironment.TEST);
        Thread.sleep(1100);
        c.secret(BillingEnvironment.TEST);
        assertThat(secretReads.get()).isEqualTo(4);
    }

    @Test
    void aMissingOrMalformedHeader_neverTouchesTheCacheNorTheReceiverStorage() throws Exception {
        WebhookConfigCache c = org.mockito.Mockito.mock(WebhookConfigCache.class);
        BillingWebhookReceiver receiver = new BillingWebhookReceiver(c, mock(org.springframework.jdbc.core.JdbcTemplate.class), new SimpleMeterRegistry());
        PaystackWebhookController controller = new PaystackWebhookController(receiver, c, new SimpleMeterRegistry());
        for (String header : new String[]{null, "", "xyz", "ab".repeat(63), "ab".repeat(65), "zz".repeat(64)}) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/x");
            req.setContent("{}".getBytes());
            if (header != null) {
                req.addHeader("x-paystack-signature", header);
            }
            var r = controller.receive("test", req);
            assertThat(r.getStatusCode().value()).isEqualTo(401);
        }
        org.mockito.Mockito.verifyNoInteractions(c);
        assertThat(WebhookSignature.wellFormed("ab".repeat(64))).isTrue();
        assertThat(MockHttpServletResponse.class).isNotNull();
    }

    @Test
    void anAllowListThatCannotBeChecked_failsClosed_withAMetric() throws Exception {
        WebhookConfigCache c = org.mockito.Mockito.mock(WebhookConfigCache.class);
        when(c.ipAllowed(org.mockito.ArgumentMatchers.anyString())).thenThrow(new IllegalStateException("settings unreadable"));
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        PaystackWebhookController controller = new PaystackWebhookController(
                new BillingWebhookReceiver(c, mock(org.springframework.jdbc.core.JdbcTemplate.class), meters), c, meters);
        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/x");
        req.setContent("{}".getBytes());
        req.addHeader("x-paystack-signature", "ab".repeat(64));
        assertThat(controller.receive("test", req).getStatusCode().value()).isEqualTo(404);
        assertThat(meters.counter("shopfi.billing.webhook.allowlist.error").count()).isEqualTo(1);
    }

    @Test
    void noRecordHoldingADecryptedSecretUsesADefaultToString() throws Exception {
        java.util.regex.Pattern secretish = java.util.regex.Pattern.compile("(?i)^(secrets?|secretKey|apiKey|authorizationCode|code)$");
        java.util.List<String> offenders = new java.util.ArrayList<>();
        try (var files = java.nio.file.Files.walk(java.nio.file.Path.of("src/main/java/com/example/perfume_budget/platform/billing"))) {
            for (java.nio.file.Path f : (Iterable<java.nio.file.Path>) files.filter(x -> x.toString().endsWith(".java"))::iterator) {
                String rel = java.nio.file.Path.of("src/main/java").relativize(f).toString().replace('/', '.').replaceAll("\\.java$", "");
                scan(Class.forName(rel), secretish, offenders);
            }
        }
        assertThat(offenders).as("records with secret-like components must override toString").isEmpty();
        // the scan itself recognises a violation
        record Leaky(String secretKey) { }
        java.util.List<String> planted = new java.util.ArrayList<>();
        scan(Leaky.class, secretish, planted);
        assertThat(planted).hasSize(1);
    }

    private static void scan(Class<?> c, java.util.regex.Pattern secretish, java.util.List<String> offenders) throws Exception {
        if (c.isRecord()) {
            boolean secret = java.util.Arrays.stream(c.getRecordComponents()).anyMatch(rc -> secretish.matcher(rc.getName()).matches());
            boolean hasToString = java.util.Arrays.stream(c.getDeclaredMethods()).anyMatch(m -> m.getName().equals("toString") && m.getParameterCount() == 0);
            if (secret && !hasToString) {
                offenders.add(c.getName());
            }
        }
        for (Class<?> inner : c.getDeclaredClasses()) {
            scan(inner, secretish, offenders);
        }
    }
}
