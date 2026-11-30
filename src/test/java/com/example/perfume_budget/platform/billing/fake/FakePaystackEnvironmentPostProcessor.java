package com.example.perfume_budget.platform.billing.fake;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.Profiles;

import java.util.Map;

/**
 * Test-only (registered in src/test/resources/META-INF/spring.factories): points every Spring context of the test JVM at the
 * one shared fake Paystack, EXCEPT contexts where the {@code prod} profile is active. Those must boot exactly like production
 * as far as billing goes (official Paystack URLs, a platform key that passes the startup guard), because
 * {@code BillingStartupGuard} is strict whenever prod is active, also when test is layered on top of it (QA L1).
 */
public final class FakePaystackEnvironmentPostProcessor implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (environment.acceptsProfiles(Profiles.of("prod"))) {
            java.util.Map<String, Object> m = new java.util.HashMap<>();
            m.put("platform.encryption.key", "prod-like-test-platform-key-0123456789abcdef");
            // the guard demands the frontend origin: the platform domain the test configures, else a fixed one that is also made a platform domain
            String host = domain(environment, "tenant.base-domain");
            if (host == null) {
                String first = domain(environment, "tenant.platform-domains");
                host = first == null ? null : first.split(",")[0].trim();
            }
            if (host == null || host.isBlank()) {
                host = "shopfi.test";
                m.put("tenant.platform-domains", host);
            }
            m.put("billing.callback-base-url", "https://" + host);
            environment.getPropertySources().addFirst(new MapPropertySource("billing-prod-like-test-keys", m));
            return;
        }
        FakePaystackServer fake = FakePaystackServer.shared();
        environment.getPropertySources().addFirst(new MapPropertySource("billing-fake-paystack", Map.of(
                "billing.paystack.test-base-url", fake.baseUrl(),
                "billing.paystack.live-base-url", fake.baseUrl(),
                "billing.paystack.checkout-url-prefix", fake.checkoutPrefix(),
                // a dedicated billing key (LIVE activation requires one); the missing-key tests blank it for one call
                "billing.encryption.key", "a-dedicated-billing-key-for-tests-0123456789",
                "billing.webhook-base-url", "https://api.shopfi.test",
                "billing.callback-base-url", "https://shopfi.test")));
    }

    private static String domain(ConfigurableEnvironment environment, String key) {
        try {
            String d = environment.getProperty(key);
            return d == null || d.isBlank() ? null : d;
        } catch (RuntimeException e) { // an unresolvable ${PLACEHOLDER} of application-prod.properties
            return null;
        }
    }
}
