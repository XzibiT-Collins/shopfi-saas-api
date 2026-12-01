package com.example.perfume_budget.platform.billing.console;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * BILL-06 AC7 (billing.md 11, authorization-matrix.md): EVERY console route: anonymous 401, every tenant role token 401, a platform user
 * that is not SUPER_ADMIN 403, SUPER_ADMIN reaches the handler. Writes are JSON only behind the platform Origin guard. Nothing is written
 * and Paystack is never called without a SUPER_ADMIN. No response carries an authorization code, a secret or a raw webhook body.
 */
class ConsoleAuthorizationIntegrationTest extends AbstractConsoleIntegrationTest {

    @BeforeEach
    void setUp() throws Exception {
        setUpMember("billaz");
        putActive(GROWTH, "MONTHLY", 39900, now.minusSeconds(86400 * 10L));
    }

    List<MockHttpServletRequestBuilder> routes() {
        String json = "application/json";
        String act = "{\"action\":\"RESTRICT\",\"reason\":\"Authorization probe\",\"expectedVersion\":" + subVersion() + "}";
        String grant = "{\"planId\":3,\"until\":null,\"reason\":\"Authorization probe\",\"expectedVersion\":" + subVersion() + "}";
        String end = "{\"reason\":\"Authorization probe\",\"expectedVersion\":" + subVersion() + "}";
        List<MockHttpServletRequestBuilder> out = new ArrayList<>();
        out.add(get(C + "/subscriptions"));
        out.add(get(C + "/subscriptions/" + slug));
        out.add(get(C + "/subscriptions/" + slug + "/history"));
        out.add(post(C + "/subscriptions/" + slug + "/actions").contentType(json).content(act).header("Idempotency-Key", "authz-probe-0001"));
        out.add(post(C + "/subscriptions/" + slug + "/complimentary").contentType(json).content(grant).header("Idempotency-Key", "authz-probe-0002"));
        out.add(delete(C + "/subscriptions/" + slug + "/complimentary").contentType(json).content(end).header("Idempotency-Key", "authz-probe-0003"));
        out.add(post(C + "/payments/1/refund").contentType(json).content("{\"amountPesewas\":100,\"reason\":\"Authorization probe\"}").header("Idempotency-Key", "authz-probe-0004"));
        out.add(post(C + "/payments/1/release").contentType(json).content("{\"reason\":\"Authorization probe\"}").header("Idempotency-Key", "authz-probe-0005"));
        return out;
    }

    @Test
    void everyRoute_anonymous401_tenantTokens401_nonSuperAdmin403_andNothingChanged() throws Exception {
        long audits = scalar("SELECT count(*) FROM master.billing_audit_log");
        int version = subVersion();
        int requests = fake.requests().size();
        for (MockHttpServletRequestBuilder b : routes()) {
            assertThat(call(b).getStatus()).as("anonymous " + b).isEqualTo(401);
        }
        for (String role : List.of("ADMIN", "CUSTOMER", "FRONT_DESK")) {
            String token = tenants.runAs(tenant, () -> jwtUtil.generateAccessToken(tenant.adminEmail(), role, 1L, "Someone"));
            for (MockHttpServletRequestBuilder b : routes()) {
                assertThat(call(b.cookie(new Cookie("platformAccessToken", token)).header("Authorization", "Bearer " + token).header("Origin", CONSOLE)).getStatus())
                        .as(role + " " + b).isEqualTo(401);
            }
        }
        for (String role : List.of("ADMIN", "CUSTOMER", "SUPPORT")) {
            for (MockHttpServletRequestBuilder b : routes()) {
                assertThat(call(b.with(user("someone").roles(role)).header("Origin", CONSOLE)).getStatus()).as("non-SUPER_ADMIN " + role + " " + b).isEqualTo(403);
            }
        }
        assertThat(scalar("SELECT count(*) FROM master.billing_audit_log")).isEqualTo(audits);
        assertThat(subVersion()).isEqualTo(version);
        assertThat(fake.requests().size()).as("no Paystack call without a SUPER_ADMIN").isEqualTo(requests);
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    @Test
    void theSuperAdminReachesEveryHandler() throws Exception {
        for (MockHttpServletRequestBuilder b : routes()) {
            MockHttpServletResponse r = asAdmin(b, null);
            assertThat(r.getStatus()).as(b + " " + r.getContentAsString()).isNotIn(401, 403, 500);
            throttle.reset();
        }
    }

    @Test
    void aWriteWithoutTheConsoleOriginOrWithoutJson_isRefused_andNothingChanges() throws Exception {
        int version = subVersion();
        String act = "{\"action\":\"RESTRICT\",\"reason\":\"Origin probe\",\"expectedVersion\":" + version + "}";
        MockHttpServletResponse foreign = call(post(C + "/subscriptions/" + slug + "/actions").cookie(adminCookie).header("Origin", "https://evil.example")
                .contentType("application/json").content(act).header("Idempotency-Key", "origin-probe-0002"));
        assertThat(foreign.getStatus()).isIn(401, 403);
        MockHttpServletResponse form = call(post(C + "/subscriptions/" + slug + "/actions").cookie(adminCookie).header("Origin", CONSOLE)
                .contentType("application/x-www-form-urlencoded").content("action=RESTRICT").header("Idempotency-Key", "origin-probe-0003"));
        assertThat(form.getStatus()).isEqualTo(415);
        MockHttpServletResponse text = call(post(C + "/payments/1/refund").cookie(adminCookie).header("Origin", CONSOLE).contentType("text/plain").content("x")
                .header("Idempotency-Key", "origin-probe-0004"));
        assertThat(text.getStatus()).isEqualTo(415);
        assertThat(subVersion()).isEqualTo(version);
        assertThat(subscriptionField("access_state")).isEqualTo("FULL");
    }

    @Test
    void noResponseCarriesAnAuthorizationACodeASecretOrARawWebhookBody() throws Exception {
        long p = successPayment("sub-t-" + tenantId + "-rn-1-1", 39900, now.minusSeconds(3600));
        exec("INSERT INTO master.billing_webhook_events (environment, event_type, dedupe_key, reference, body_hash, payload, status) VALUES ('TEST','charge.success','k1',?, 'h', "
                + "'{\"secret\":\"SHOULD-NEVER-LEAK\"}', 'PROCESSED')", "sub-t-" + tenantId + "-rn-1-1");
        assertThat(act("RESTRICT", null).getStatus()).isEqualTo(200);
        List<String> bodies = new ArrayList<>();
        bodies.add(cGet("/subscriptions?size=100").getContentAsString());
        bodies.add(cGet("/subscriptions/" + slug).getContentAsString());
        bodies.add(cGet("/subscriptions/" + slug + "/history?size=100").getContentAsString());
        bodies.add(cPost("/payments/" + p + "/release", "{\"reason\":\"Authorization probe\"}", idem()).getContentAsString());
        bodies.add(cPost("/payments/" + p + "/refund", "{\"amountPesewas\":100,\"reason\":\"Authorization probe\"}", idem()).getContentAsString());
        for (String b : bodies) {
            assertThat(b).doesNotContain("SHOULD-NEVER-LEAK").doesNotContain("AUTH_").doesNotContain("authorization_code").doesNotContain("authorizationCode")
                    .doesNotContain("signature").doesNotContain("customer_code").doesNotContain(TEST_SK).doesNotContain(TEST_PK).doesNotContain("password");
        }
        // the only e-mails are the owner's (the tenants console shows it already) and the acting admin's
        for (String b : bodies) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}").matcher(b);
            while (m.find()) {
                assertThat(m.group()).isIn(tenant.adminEmail(), adminEmail());
            }
        }
    }
}
