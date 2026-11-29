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
}
