package com.app.platform;

import com.app.notification.EmailService;
import com.app.platform.enums.TenantStatus;
import com.app.platform.model.Tenant;
import com.app.platform.repository.TenantRepository;
import com.app.support.AbstractPostgresIntegrationTest;
import com.app.support.PostgresTestDatabase;
import com.app.tenancy.TenantProvisioningService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * SLUG-01 {@code GET /api/v1/platform/onboarding/slug-availability} end to end on PostgreSQL: each reason, normalisation,
 * the schema-name collision, in-progress signups (fresh, stale, verified), that the answer agrees with what {@code /signup}
 * then does, no tenant detail leaks, the per-IP limit (the 11th call in a minute is 429 with Retry-After, another IP is not
 * affected), and that the route is public while its neighbours stay closed.
 */
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS) // frees the pool (shared DB connection-slot limit)
@TestPropertySource(properties = {
        "tenant.base-domain=example.test",
        "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.minimum-idle=0",
        "platform.cors.allowed-origins=https://wizard.example.test",
        "onboarding.signup-ip.capacity=1000",
        "onboarding.signup-email.capacity=1000"
        // slug-availability-ip stays at its default (10 per 60 s): the limit test relies on it
})
class SlugAvailabilityIntegrationTest extends AbstractPostgresIntegrationTest {

    static final String PATH = "/api/v1/platform/onboarding/slug-availability";
    static final AtomicInteger SEQ = new AtomicInteger();
    static final ObjectMapper MAPPER = new ObjectMapper();

    @MockitoBean EmailService emailService;
    @MockitoBean TenantProvisioningService provisioning; // signups here are never verified; nothing is provisioned
    @Autowired MockMvc mvc;
    @Autowired TenantRepository tenantRepository;

    String prefix;

    @BeforeEach
    void prefix() {
        prefix = "sa" + SEQ.incrementAndGet() + (System.nanoTime() % 10000);
    }

    @AfterEach
    void removeSeededTenants() {
        tenantRepository.findAll().stream().filter(t -> t.getSlug().startsWith(prefix)).forEach(tenantRepository::delete);
    }

    // ------------------------------------------------------------------------------------------ helpers

    /** Every call from a new IP, so the per-IP limit never interferes outside the limit test. */
    private static String nextIp() {
        int n = SEQ.incrementAndGet();
        return "10.77." + (n / 250) + "." + (n % 250 + 1);
    }

    private static RequestPostProcessor ip(String addr) {
        return r -> {
            r.setRemoteAddr(addr);
            return r;
        };
    }

    private MockHttpServletResponse check(String raw, String ip) throws Exception {
        MockHttpServletRequestBuilder b = get(PATH).with(ip(ip));
        if (raw != null) {
            b.param("slug", raw);
        }
        return mvc.perform(b).andReturn().getResponse();
    }

    private MockHttpServletResponse check(String raw) throws Exception {
        return check(raw, nextIp());
    }

    private static JsonNode data(MockHttpServletResponse r) throws Exception {
        assertThat(r.getStatus()).as(r.getContentAsString()).isEqualTo(200);
        JsonNode body = MAPPER.readTree(r.getContentAsString());
        assertThat(body.has("description")).isTrue();
        assertThat(body.get("description").isNull()).as("success envelope").isTrue();
        JsonNode data = body.get("data");
        // exactly these three keys: no tenant id, no status, no schema name, nothing else
        assertThat(fieldNames(data)).containsExactly("available", "reason", "slug");
        return data;
    }

    private static TreeSet<String> fieldNames(JsonNode n) {
        TreeSet<String> s = new TreeSet<>();
        n.fieldNames().forEachRemaining(s::add);
        return s;
    }

    private static void assertAnswer(MockHttpServletResponse r, String slug, boolean available, String reason) throws Exception {
        JsonNode d = data(r);
        if (slug == null) {
            assertThat(d.get("slug").isNull()).as("slug is null").isTrue();
        } else {
            assertThat(d.get("slug").asText()).isEqualTo(slug);
        }
        assertThat(d.get("available").isBoolean()).isTrue();
        assertThat(d.get("available").asBoolean()).isEqualTo(available);
        if (reason == null) {
            assertThat(d.get("reason").isNull()).as("reason is present and null").isTrue();
        } else {
            assertThat(d.get("reason").asText()).isEqualTo(reason);
        }
        assertThat(r.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(r.getContentType()).startsWith("application/json");
    }

    private Tenant tenantRow(String slug, String schemaName, TenantStatus status) {
        return tenantRepository.saveAndFlush(Tenant.builder().slug(slug).displayName("Shop " + slug).schemaName(schemaName)
                .status(status).planId(1L).ownerEmail("owner-" + slug + "@owner.test").build());
    }

    private Tenant tenantRow(String slug, TenantStatus status) {
        return tenantRow(slug, "tenant_" + slug.replace('-', '_'), status);
    }

    private MockHttpServletResponse signup(String slug, String email) throws Exception {
        return mvc.perform(post("/api/v1/platform/onboarding/signup").with(ip(nextIp())).contentType("application/json")
                .content("{\"slug\":\"" + slug + "\",\"displayName\":\"Shop\",\"ownerEmail\":\"" + email
                        + "\",\"ownerFullName\":\"Owner\",\"password\":\"Sl0g-avail-pass\"}")).andReturn().getResponse();
    }

    private static void sql(String sql) {
        try (Connection c = PostgresTestDatabase.connect(); var st = c.createStatement()) {
            st.executeUpdate(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------------------------------ reasons

    @Test
    void freeSlug_isAvailable_withNullReason_noStore_andSignupThenAcceptsIt() throws Exception {
        String slug = prefix + "-free";
        assertAnswer(check(slug), slug, true, null);
        assertThat(signup(slug, "owner@" + slug + ".test").getStatus()).isEqualTo(201);
        assertAnswer(check(slug), slug, false, "TAKEN");
    }

    @Test
    void caseAndWhitespaceAreNormalised_likeSignup() throws Exception {
        String slug = prefix + "-norm";
        assertAnswer(check("  " + slug.toUpperCase() + " \t"), slug, true, null);
        tenantRow(slug, TenantStatus.ACTIVE);
        assertAnswer(check(" " + slug.toUpperCase()), slug, false, "TAKEN");
        assertAnswer(check(slug), slug, false, "TAKEN");
    }

    @Test
    void reservedWords_areReserved_withTheNormalisedSlug() throws Exception {
        assertAnswer(check("Admin"), "admin", false, "RESERVED");
        assertAnswer(check(" www "), "www", false, "RESERVED");
        assertAnswer(check("tenant-shop"), "tenant-shop", false, "RESERVED");
        assertAnswer(check("pg-catalog"), "pg-catalog", false, "RESERVED");
        assertThat(signup("admin", "owner@" + prefix + "-res.test").getStatus()).as("signup refuses it too").isEqualTo(400);
    }

    @Test
    void invalidInput_isInvalid_withNullSlug_andNeverEchoesTheRawValue() throws Exception {
        String[] bad = {"", "   ", "ab", "-shop", "shop-", "a--b", "a_b", "a.b", "has space", "<script>alert(1)</script>",
                "x'; drop table master.tenants; --", "Kelvin", "café", "a".repeat(41), "a".repeat(5000)};
        for (String raw : bad) {
            MockHttpServletResponse r = check(raw);
            assertAnswer(r, null, false, "INVALID");
            if (raw.strip().length() >= 3) {
                assertThat(r.getContentAsString()).as(raw).doesNotContain(raw.strip());
            }
        }
        assertAnswer(check(null), null, false, "INVALID"); // the parameter missing altogether
        assertThat(signup("a_b", "owner@" + prefix + "-inv.test").getStatus()).as("signup refuses it too").isEqualTo(400);
    }

    @Test
    void takenSlug_ofEveryTenantStatus_givesTheIdenticalAnswer_withNoTenantDetail() throws Exception {
        List<String> bodies = new ArrayList<>();
        List<String> headers = new ArrayList<>();
        for (TenantStatus st : TenantStatus.values()) {
            String slug = prefix + "-" + st.name().toLowerCase().substring(0, 3);
            Tenant t = tenantRow(slug, st);
            MockHttpServletResponse r = check(slug);
            assertAnswer(r, slug, false, "TAKEN");
            String body = r.getContentAsString();
            for (String leak : new String[]{st.name(), "status", "tenantId", "\"id\"", String.valueOf(t.getId()) + ",", "schema",
                    "tenant_", "owner", "@", "PENDING", "ACTIVE", "SUSPENDED"}) {
                assertThat(body).as(st + " leaks " + leak).doesNotContain(leak);
            }
            bodies.add(body.replace(slug, "SLUG"));
            TreeSet<String> h = new TreeSet<>();
            for (String name : r.getHeaderNames()) {
                h.add(name + "=" + r.getHeaders(name));
            }
            headers.add(h.toString());
        }
        assertThat(new TreeSet<>(bodies)).as("one body for every status").hasSize(1);
        assertThat(new TreeSet<>(headers)).as("one header set for every status").hasSize(1);
    }

    // ------------------------------------------------------------------------------------------ schema-name collision

    @Test
    void slugWhoseSchemaNameBelongsToAnotherTenant_isTaken_andSignupRefusesIt() throws Exception {
        String wanted = prefix + "-legacy";
        // a tenant under ANOTHER slug owns the schema name the wanted slug maps to (tenant_<prefix>_legacy)
        tenantRow(prefix + "-other", "tenant_" + wanted.replace('-', '_'), TenantStatus.ACTIVE);
        assertAnswer(check(wanted), wanted, false, "TAKEN");
        MockHttpServletResponse r = signup(wanted, "owner@" + wanted + ".test");
        assertThat(r.getStatus()).isEqualTo(409);
        assertThat(r.getContentAsString()).contains("SIGNUP_SLUG_TAKEN");
    }

    @Test
    void staleRowWithTheSchemaNameButAnotherSlug_stillHoldsIt_becauseSignupOnlyPurgesBySlug() throws Exception {
        String wanted = prefix + "-stsch";
        Tenant t = tenantRow(prefix + "-holder", "tenant_" + wanted.replace('-', '_'), TenantStatus.PENDING);
        sql("UPDATE master.tenants SET created_at = now() - interval '3 days' WHERE id = " + t.getId());
        assertAnswer(check(wanted), wanted, false, "TAKEN");
        assertThat(signup(wanted, "owner@" + wanted + ".test").getStatus()).isEqualTo(409);
    }

    // ------------------------------------------------------------------------------------------ in-progress signups

    @Test
    void inProgressSignup_holdsItsSlug_untilItGoesStale_exactlyAsSignupDecides() throws Exception {
        String slug = prefix + "-wip";
        assertThat(signup(slug, "first@" + slug + ".test").getStatus()).isEqualTo(201);
        // fresh, never verified: held
        assertAnswer(check(slug), slug, false, "TAKEN");
        assertThat(signup(slug, "second@" + slug + ".test").getStatus()).isEqualTo(409);

        // never verified and older than unverified-pending-ttl-minutes (60): signup would purge it, so it is free
        sql("UPDATE master.tenants SET created_at = now() - interval '2 hours' WHERE slug = '" + slug + "'");
        assertAnswer(check(slug), slug, true, null);
        assertThat(signup(slug, "second@" + slug + ".test").getStatus()).as("signup agrees").isEqualTo(201);
        assertAnswer(check(slug), slug, false, "TAKEN");
    }

    @Test
    void verifiedPendingSignup_holdsItsSlug_untilThe24hPurge() throws Exception {
        String slug = prefix + "-ver";
        assertThat(signup(slug, "first@" + slug + ".test").getStatus()).isEqualTo(201);
        sql("UPDATE master.tenant_signups SET verified_at = now() WHERE tenant_id = (SELECT id FROM master.tenants WHERE slug = '"
                + slug + "')");
        sql("UPDATE master.tenants SET created_at = now() - interval '2 hours' WHERE slug = '" + slug + "'");
        assertAnswer(check(slug), slug, false, "TAKEN");
        assertThat(signup(slug, "second@" + slug + ".test").getStatus()).as("signup agrees").isEqualTo(409);

        sql("UPDATE master.tenants SET created_at = now() - interval '25 hours' WHERE slug = '" + slug + "'");
        assertAnswer(check(slug), slug, true, null);
        assertThat(signup(slug, "second@" + slug + ".test").getStatus()).as("signup agrees").isEqualTo(201);
    }

    @Test
    void oldTenantsThatAreNotPending_neverGoStale() throws Exception {
        for (TenantStatus st : new TenantStatus[]{TenantStatus.ACTIVE, TenantStatus.SUSPENDED, TenantStatus.FAILED, TenantStatus.PROVISIONING}) {
            String slug = prefix + "-old" + st.name().toLowerCase().substring(0, 2);
            Tenant t = tenantRow(slug, st);
            sql("UPDATE master.tenants SET created_at = now() - interval '30 days' WHERE id = " + t.getId());
            assertAnswer(check(slug), slug, false, "TAKEN");
        }
    }

    @Test
    void theCheckWritesNothing() throws Exception {
        String slug = prefix + "-ro";
        assertThat(signup(slug, "first@" + slug + ".test").getStatus()).isEqualTo(201);
        sql("UPDATE master.tenants SET created_at = now() - interval '2 hours' WHERE slug = '" + slug + "'");
        assertAnswer(check(slug), slug, true, null);
        assertThat(tenantRepository.existsBySlug(slug)).as("the stale row is reported free but not purged by a GET").isTrue();
    }

    // ------------------------------------------------------------------------------------------ rate limit

    @Test
    void eleventhCallInAMinuteFromOneIp_is429WithRetryAfter_anotherIpIsUnaffected() throws Exception {
        String one = "198.51.100." + (SEQ.incrementAndGet() % 200 + 1);
        String other = "192.0.2." + (SEQ.incrementAndGet() % 200 + 1);
        for (int i = 0; i < 10; i++) {
            assertThat(check(prefix + "-rl", one).getStatus()).as("call " + (i + 1)).isEqualTo(200);
        }
        MockHttpServletResponse limited = check(prefix + "-rl", one);
        assertThat(limited.getStatus()).isEqualTo(429);
        long retry = Long.parseLong(limited.getHeader("Retry-After"));
        assertThat(retry).isBetween(1L, 60L);
        JsonNode body = MAPPER.readTree(limited.getContentAsString());
        assertThat(body.get("description").asText()).isEqualTo("Too many requests. Please try again later.");
        assertThat(body.get("data").isNull()).isTrue();
        // every outcome spends the budget (invalid input included), so the 429 says nothing about the slug
        assertThat(check("a_b", one).getStatus()).isEqualTo(429);
        assertThat(check(null, one).getStatus()).isEqualTo(429);

        assertAnswer(check(prefix + "-rl", other), prefix + "-rl", true, null);
    }

    @Test
    void theWizardOriginCanReadRetryAfterOnThe429_overCors() throws Exception {
        String one = "192.0.2." + (SEQ.incrementAndGet() % 50 + 200);
        MockHttpServletResponse r = null;
        for (int i = 0; i < 11; i++) {
            r = mvc.perform(get(PATH).param("slug", prefix + "-cors").with(ip(one)).header("Origin", "https://wizard.example.test"))
                    .andReturn().getResponse();
        }
        assertThat(r.getStatus()).isEqualTo(429);
        assertThat(r.getHeader("Retry-After")).isNotBlank();
        assertThat(r.getHeader("Access-Control-Allow-Origin")).isEqualTo("https://wizard.example.test");
        assertThat(r.getHeader("Access-Control-Expose-Headers")).isNotNull();
        assertThat(java.util.Arrays.stream(r.getHeader("Access-Control-Expose-Headers").split(",")).map(String::strip))
                .contains("Retry-After").doesNotContain("*");
    }

    // ------------------------------------------------------------------------------------------ security

    @Test
    void publicWithoutAuth_evenWithAJunkPlatformCookie_andHeadFollowsGet() throws Exception {
        String slug = prefix + "-pub";
        MockHttpServletResponse r = mvc.perform(get(PATH).param("slug", slug).with(ip(nextIp()))
                .cookie(new Cookie("platformAccessToken", "junk"), new Cookie("accessToken", "junk"))).andReturn().getResponse();
        assertAnswer(r, slug, true, null);
        assertThat(mvc.perform(request(HttpMethod.HEAD, PATH).param("slug", slug).with(ip(nextIp()))).andReturn().getResponse()
                .getStatus()).isEqualTo(200);
    }

    @Test
    void onlyGetAndHeadOnTheExactPathAreOpened() throws Exception {
        for (HttpMethod m : new HttpMethod[]{HttpMethod.POST, HttpMethod.PUT, HttpMethod.PATCH, HttpMethod.DELETE}) {
            assertThat(mvc.perform(request(m, PATH).param("slug", "abc").with(ip(nextIp()))).andReturn().getResponse().getStatus())
                    .as(m.name()).isEqualTo(401);
        }
        for (String p : new String[]{PATH + "/x", PATH + "x", "/api/v1/platform/onboarding/slug-availability/../../tenants",
                "/api/v1/platform/onboarding/slugs", "/api/v1/platform/tenants"}) {
            assertThat(mvc.perform(get(p).param("slug", "abc").with(ip(nextIp()))).andReturn().getResponse().getStatus())
                    .as(p).isIn(400, 401);
        }
    }

    @Test
    void theSlugParameterIsOnlyReadAsASlug_otherParametersChangeNothing() throws Exception {
        String slug = prefix + "-par";
        Tenant t = tenantRow(slug, TenantStatus.SUSPENDED);
        MockHttpServletResponse r = mvc.perform(get(PATH).param("slug", slug).param("id", String.valueOf(t.getId()))
                .param("verbose", "true").with(ip(nextIp()))).andReturn().getResponse();
        assertAnswer(r, slug, false, "TAKEN");
        assertThat(r.getContentAsString()).doesNotContain(String.valueOf(t.getId()) + "}").doesNotContain("verbose");
    }
}
