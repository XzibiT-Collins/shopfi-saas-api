package com.app.platform;

import com.app.exception.handlers.GlobalExceptionHandler;
import com.app.platform.billing.card.SignupBilling;
import com.app.platform.controller.TenantOnboardingController;
import com.app.platform.dto.SlugAvailabilityResponse;
import com.app.platform.plan.service.PublicPlanCache;
import com.app.platform.service.OnboardingProperties;
import com.app.platform.service.OnboardingRateLimiter;
import com.app.platform.service.StoreLookupService;
import com.app.platform.service.TenantOnboardingService;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.embedded.EmbeddedWebServerFactoryCustomizerAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;

/**
 * SLUG-01: the slug-availability limit keys on the client IP exactly like the other onboarding limiters, against a REAL
 * embedded Tomcat with the SHIPPED application.properties (native forwarding, RemoteIpValve, TRUSTED_PROXY_REGEX).
 * X-Forwarded-For is honoured only when the direct peer is a trusted proxy, and then only its right-most untrusted hop;
 * client-supplied hops to the left never choose the bucket. No database: the service is a stub, the controller, limiter
 * and exception handler are the real ones.
 */
class SlugAvailabilityProxyTrustTest {

    @Configuration
    @EnableConfigurationProperties(OnboardingProperties.class)
    @Import({ServletWebServerFactoryAutoConfiguration.class, EmbeddedWebServerFactoryCustomizerAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class, HttpMessageConvertersAutoConfiguration.class,
            JacksonAutoConfiguration.class, TenantOnboardingController.class, OnboardingRateLimiter.class, GlobalExceptionHandler.class})
    static class App {
        @Bean
        TenantOnboardingService tenantOnboardingService() {
            TenantOnboardingService s = Mockito.mock(TenantOnboardingService.class);
            Mockito.when(s.slugAvailability(any())).thenReturn(SlugAvailabilityResponse.free("acme"));
            return s;
        }

        @Bean
        StoreLookupService storeLookupService() {
            return Mockito.mock(StoreLookupService.class);
        }

        @Bean
        PublicPlanCache publicPlanCache() {
            return Mockito.mock(PublicPlanCache.class);
        }

        @Bean
        SignupBilling signupBilling() {
            return Mockito.mock(SignupBilling.class);
        }
    }

    private static ConfigurableApplicationContext boot(String... extraArgs) {
        String[] args = new String[extraArgs.length + 1];
        args[0] = "--server.port=0";
        System.arraycopy(extraArgs, 0, args, 1, extraArgs.length);
        return new SpringApplicationBuilder(App.class).profiles("prod")
                .properties("spring.main.banner-mode=off", "ACTIVE_PROFILE=prod").run(args);
    }

    /** GET from 127.0.0.1 (the "reverse proxy" when loopback is trusted) with optional header pairs; returns the status. */
    private static HttpResponse<String> call(ConfigurableApplicationContext ctx, String... headers) throws Exception {
        String port = ctx.getEnvironment().getProperty("local.server.port");
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                + "/api/v1/platform/onboarding/slug-availability?slug=acme"));
        for (int i = 0; i < headers.length; i += 2) {
            b.header(headers[i], headers[i + 1]);
        }
        return HttpClient.newHttpClient().send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void behindATrustedProxy_theForwardedClientIsTheBucket_andSpoofedLeftHopsDoNotMatter() throws Exception {
        try (ConfigurableApplicationContext ctx = boot()) {
            for (int i = 0; i < 10; i++) {
                // the client varies the spoofed left part each time; our proxy appended the real 7.7.7.7
                HttpResponse<String> r = call(ctx, "X-Forwarded-For", "6.6.6." + i + ", 7.7.7.7");
                assertThat(r.statusCode()).as("call " + (i + 1)).isEqualTo(200);
                assertThat(r.headers().firstValue("Cache-Control")).hasValue("no-store");
                assertThat(r.body()).contains("\"available\":true").contains("\"reason\":null");
            }
            HttpResponse<String> limited = call(ctx, "X-Forwarded-For", "9.9.9.9, 7.7.7.7");
            assertThat(limited.statusCode()).isEqualTo(429);
            assertThat(Long.parseLong(limited.headers().firstValue("Retry-After").orElseThrow())).isBetween(1L, 60L);
            // another real client behind the same proxy has its own bucket; X-Real-IP / Forwarded are never read
            assertThat(call(ctx, "X-Forwarded-For", "7.7.7.8").statusCode()).isEqualTo(200);
            assertThat(call(ctx, "X-Forwarded-For", "7.7.7.7", "X-Real-IP", "5.5.5.5", "Forwarded", "for=5.5.5.5").statusCode())
                    .isEqualTo(429);
        }
    }

    @Test
    void fromAnUntrustedPeer_XForwardedForIsIgnored_soRotatingItDoesNotEscapeTheLimit() throws Exception {
        // loopback is no longer a trusted proxy: every call is bucketed on the peer 127.0.0.1
        try (ConfigurableApplicationContext ctx = boot("--TRUSTED_PROXY_REGEX=192\\.0\\.2\\.\\d+")) {
            for (int i = 0; i < 10; i++) {
                assertThat(call(ctx, "X-Forwarded-For", "203.0.113." + i).statusCode()).as("call " + (i + 1)).isEqualTo(200);
            }
            HttpResponse<String> limited = call(ctx, "X-Forwarded-For", "203.0.113.200");
            assertThat(limited.statusCode()).isEqualTo(429);
            assertThat(limited.headers().firstValue("Retry-After")).isPresent();
            assertThat(call(ctx).statusCode()).isEqualTo(429);
        }
    }
}
