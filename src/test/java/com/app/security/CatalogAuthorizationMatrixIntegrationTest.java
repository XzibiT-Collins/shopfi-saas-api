package com.app.security;

import com.app.platform.model.PlatformAdmin;
import com.app.platform.repository.PlatformAdminRepository;
import com.app.enums.AuthProvider;
import com.app.enums.UserRole;
import com.app.isolation.AbstractTenantIsolationTest;
import com.app.model.User;
import com.app.repository.UserRepository;
import com.app.support.TestTenant;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SEC-03: per-endpoint authorization matrix on the REAL filter chain + Postgres (acme, bravo).
 * Actors: anonymous, CUSTOMER of the tenant, ADMIN of the tenant, ADMIN token of a FOREIGN tenant (AUTH-01: ignored,
 * so anonymous), platform SUPER_ADMIN token presented on a tenant route (in both cookie names; also anonymous).
 * Expected denial: anonymous/foreign/platform = 401 (entry point), CUSTOMER = 403 (access denied handler).
 * Every denial must leave the data untouched.
 */
@org.junit.jupiter.api.TestInstance(org.junit.jupiter.api.TestInstance.Lifecycle.PER_CLASS)
class CatalogAuthorizationMatrixIntegrationTest extends AbstractTenantIsolationTest {

    @Autowired UserRepository userRepository;
    @Autowired PasswordEncoder encoder;
    @Autowired PlatformAdminRepository platformAdmins;

    static final String PLATFORM_PW = "Sup3r-Admin-pass!";
    static final String PLATFORM_EMAIL = "sec03-root@platform.test";

    TestTenant acme;
    TestTenant bravo;
    Cookie customer;
    Cookie frontDesk;
    Cookie admin;
    Cookie foreignAdmin;
    Cookie platformAsTenant;
    Cookie platformCookie;
    long categoryId;
    long productId;

    @BeforeEach
    void setUp() throws Exception {
        acme = tenants.acme();
        bravo = tenants.bravo();
        admin = adminCookie(acme);
        foreignAdmin = adminCookie(bravo);
        String email = "customer-sec03@acme.test";
        tenants.runAs(acme, () -> userRepository.findByEmail(email).orElseGet(() -> userRepository.save(User.builder()
                .fullName("Cust").email(email).password(encoder.encode("Custpass1!a")).roles(UserRole.CUSTOMER)
                .authProvider(AuthProvider.LOCAL).isActive(true).emailVerified(true).build())));
        Map<String, Object> row = jdbc.queryForMap("SELECT id, full_name FROM tenant_acme.users WHERE email = ?", email);
        customer = new Cookie("accessToken", tenants.runAs(acme, () -> jwtUtil.generateAccessToken(
                email, "CUSTOMER", ((Number) row.get("id")).longValue(), (String) row.get("full_name"))));

        String fdEmail = "frontdesk-sec03@acme.test";
        tenants.runAs(acme, () -> userRepository.findByEmail(fdEmail).orElseGet(() -> userRepository.save(User.builder()
                .fullName("FD").email(fdEmail).password(encoder.encode("Fdpass1!a")).roles(UserRole.FRONT_DESK)
                .authProvider(AuthProvider.LOCAL).isActive(true).emailVerified(true).build())));
        Map<String, Object> fdRow = jdbc.queryForMap("SELECT id, full_name FROM tenant_acme.users WHERE email = ?", fdEmail);
        frontDesk = new Cookie("accessToken", tenants.runAs(acme, () -> jwtUtil.generateAccessToken(
                fdEmail, "FRONT_DESK", ((Number) fdRow.get("id")).longValue(), (String) fdRow.get("full_name"))));

        platformAsTenant = new Cookie("accessToken", platformToken);
        platformCookie = new Cookie("platformAccessToken", platformToken);

        jdbc.update("DELETE FROM tenant_acme.categories WHERE name ILIKE 'sec03-%'");
        removeSec03Products();
        categoryId = createCategory("sec03-keep");
        createProductViaApi(acme, "sec03-product");
        productId = jdbc.queryForObject("SELECT id FROM tenant_acme.products WHERE name = 'sec03-product' ORDER BY id DESC LIMIT 1", Long.class);
    }

    String platformToken;

    /** Platform admin + login once per class (login is rate limited per email); removed again afterwards. */
    @org.junit.jupiter.api.BeforeAll
    void platformSetup() throws Exception {
        platformAdmins.findAll().stream().filter(a -> PLATFORM_EMAIL.equals(a.getEmail())).forEach(platformAdmins::delete);
        platformAdmins.save(PlatformAdmin.builder().email(PLATFORM_EMAIL).password(encoder.encode(PLATFORM_PW))
                .fullName("Root").isActive(true).build());
        MockHttpServletResponse login = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/platform/auth/login")
                        .with(r -> { r.setRemoteAddr("10.77.3.9"); return r; })
                        .contentType("application/json")
                        .content("{\"email\":\"" + PLATFORM_EMAIL + "\",\"password\":\"" + PLATFORM_PW + "\"}"))
                .andReturn().getResponse();
        assertThat(login.getStatus()).as("platform login (fixture): " + login.getContentAsString()).isEqualTo(200);
        platformToken = login.getCookie("platformAccessToken").getValue();
    }

    @AfterAll
    void cleanUp() {
        platformAdmins.findAll().stream().filter(a -> PLATFORM_EMAIL.equals(a.getEmail())).forEach(platformAdmins::delete);
        jdbc.update("DELETE FROM tenant_acme.users WHERE email IN ('customer-sec03@acme.test', 'frontdesk-sec03@acme.test')");
        removeSec03Products();
        jdbc.update("DELETE FROM tenant_acme.categories WHERE name ILIKE 'sec03-%'");
    }

    @org.junit.jupiter.api.AfterEach
    void removeFixtures() {
        removeSec03Products();
        jdbc.update("DELETE FROM tenant_acme.categories WHERE name ILIKE 'sec03-%'");
    }

    /** Products made through the API own rows in child tables (inventory ledger...): delete those first. */
    private void removeSec03Products() {
        List<Long> ids = jdbc.queryForList("SELECT id FROM tenant_acme.products WHERE name ILIKE 'sec03-%'", Long.class);
        if (ids.isEmpty()) {
            return;
        }
        String in = ids.toString().replace('[', '(').replace(']', ')');
        List<Map<String, Object>> fks = jdbc.queryForList(
                "SELECT c.conrelid::regclass::text AS tbl, a.attname AS col FROM pg_constraint c "
                        + "JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey) "
                        + "WHERE c.contype = 'f' AND a.attname = 'product_id' AND c.confrelid = 'tenant_acme.products'::regclass");
        for (Map<String, Object> fk : fks) {
            jdbc.update("DELETE FROM " + fk.get("tbl") + " WHERE " + fk.get("col") + " IN " + in);
        }
        jdbc.update("UPDATE tenant_acme.products SET family_id = NULL WHERE id IN " + in);
        jdbc.update("DELETE FROM tenant_acme.product_families WHERE base_unit_id IN " + in
                + " AND NOT EXISTS (SELECT 1 FROM tenant_acme.products p WHERE p.family_id = product_families.id)");
        jdbc.update("UPDATE tenant_acme.product_families SET base_unit_id = NULL WHERE base_unit_id IN " + in);
        jdbc.update("DELETE FROM tenant_acme.products WHERE id IN " + in);
    }

    // ---------------------------------------------------------------- helpers

    private long createCategory(String name) throws Exception {
        MockHttpServletResponse r = mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/category/add-category")
                .header("X-Tenant-ID", "acme").cookie(admin).contentType("application/json")
                .content("{\"categoryName\":\"" + name + "\",\"description\":\"d\"}")).andReturn().getResponse();
        assertThat(r.getStatus()).as("fixture category").isEqualTo(200);
        return jdbc.queryForObject("SELECT id FROM tenant_acme.categories WHERE upper(name) = upper(?) ORDER BY id DESC LIMIT 1", Long.class, name);
    }

    /** Hash of every row of the tables an endpoint under test could mutate, plus tenant registry size. */
    private String snapshot() {
        StringBuilder sb = new StringBuilder();
        for (String t : new String[]{"tenant_acme.categories", "tenant_acme.products", "tenant_acme.taxes", "tenant_bravo.categories",
                "tenant_bravo.products", "master.tenants"}) {
            sb.append(t).append('=').append(jdbc.queryForObject(
                    "SELECT count(*) || ':' || coalesce(md5(string_agg(x::text, ',' ORDER BY x::text)), '') FROM " + t + " x", String.class)).append(';');
        }
        return sb.toString();
    }

    private MockHttpServletRequestBuilder req(HttpMethod m, String path, String slug) {
        MockHttpServletRequestBuilder b = MockMvcRequestBuilders.request(m, path);
        if (slug != null) {
            b.header("X-Tenant-ID", slug);
        }
        return b;
    }

    private int status(MockHttpServletRequestBuilder b) throws Exception {
        return mockMvc.perform(b).andReturn().getResponse().getStatus();
    }

    /** One mutating (or admin-read) request; built fresh per actor. */
    record Endpoint(String name, HttpMethod method, String path, String contentType, String body, boolean multipart) {
        static Endpoint json(String n, HttpMethod m, String p, String body) {
            return new Endpoint(n, m, p, "application/json", body, false);
        }
        static Endpoint plain(String n, HttpMethod m, String p) {
            return new Endpoint(n, m, p, null, null, false);
        }
        static Endpoint multipart(String n, HttpMethod m, String p) {
            return new Endpoint(n, m, p, null, null, true);
        }
    }

    private MockHttpServletRequestBuilder build(Endpoint e, Cookie... cookies) {
        MockHttpServletRequestBuilder b;
        if (e.multipart()) {
            b = MockMvcRequestBuilders.multipart(e.method(), e.path())
                    .param("productName", "sec03-hacked").param("currency", "GHS").param("sellingPrice", "1.00")
                    .param("costPrice", "1.00").param("isNewProduct", "true").param("isActive", "false")
                    .param("isEnlisted", "false");
        } else {
            b = MockMvcRequestBuilders.request(e.method(), e.path());
            if (e.contentType() != null) {
                b.contentType(e.contentType()).content(e.body());
            }
        }
        b.header("X-Tenant-ID", "acme");
        if (cookies.length > 0) {
            b.cookie(cookies);
        }
        return b;
    }

    private List<Endpoint> catalogMutations() {
        String disc = "{\"discountType\":\"PERCENTAGE\",\"discountValue\":10,\"startAt\":\"2030-01-01T00:00:00\",\"endAt\":\"2030-02-01T00:00:00\"}";
        return List.of(
                Endpoint.json("category add", HttpMethod.POST, "/api/v1/category/add-category", "{\"categoryName\":\"sec03-evil\",\"description\":\"x\"}"),
                Endpoint.json("category update", HttpMethod.PUT, "/api/v1/category/update/" + categoryId, "{\"categoryName\":\"sec03-renamed\",\"description\":\"x\"}"),
                Endpoint.plain("category delete", HttpMethod.DELETE, "/api/v1/category/delete/" + categoryId),
                Endpoint.multipart("product add", HttpMethod.POST, "/api/v1/product/add-product"),
                Endpoint.multipart("product update", HttpMethod.PUT, "/api/v1/product/update/" + productId),
                Endpoint.json("product discount set", HttpMethod.PUT, "/api/v1/product/admin/" + productId + "/discount", disc),
                Endpoint.plain("product discount clear", HttpMethod.DELETE, "/api/v1/product/admin/" + productId + "/discount"),
                Endpoint.plain("product delete", HttpMethod.DELETE, "/api/v1/product/delete/" + productId));
    }

    // ---------------------------------------------------------------- mutations: denial matrix

    @Test
    void catalogMutations_deniedForEveryNonAdminActor_andNothingChanges() throws Exception {
        String before = snapshot();
        for (Endpoint e : catalogMutations()) {
            assertThat(status(build(e))).as("%s anonymous", e.name()).isEqualTo(401);
            assertThat(status(build(e, customer))).as("%s CUSTOMER", e.name()).isEqualTo(403);
            assertThat(status(build(e, foreignAdmin))).as("%s foreign-tenant ADMIN token", e.name()).isEqualTo(401);
            assertThat(status(build(e, platformAsTenant))).as("%s platform token as tenant cookie", e.name()).isEqualTo(401);
            assertThat(status(build(e, platformCookie))).as("%s platform cookie", e.name()).isEqualTo(401);
            assertThat(status(build(e, frontDesk))).as("%s FRONT_DESK", e.name()).isEqualTo(403);
            assertThat(snapshot()).as("%s must not change data on denial", e.name()).isEqualTo(before);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.categories WHERE id = ?", Integer.class, categoryId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.products WHERE id = ?", Integer.class, productId)).isEqualTo(1);
    }

    @Test
    void anonymousDeleteWithOriginHeaderInsteadOfDevHeader_isAlsoDenied() throws Exception {
        // the original SEC-03 report: anonymous DELETE of a tenant category
        assertThat(status(req(HttpMethod.DELETE, "/api/v1/category/delete/" + categoryId, "acme"))).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.categories WHERE id = ?", Integer.class, categoryId)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- mutations: allowed for the tenant ADMIN

    @Test
    void tenantAdmin_canMutateCatalog_andOnlyInOwnTenant() throws Exception {
        long extra = createCategory("sec03-extra");
        assertThat(status(build(Endpoint.json("u", HttpMethod.PUT, "/api/v1/category/update/" + extra,
                "{\"categoryName\":\"sec03-renamed\",\"description\":\"x\"}"), admin))).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT name FROM tenant_acme.categories WHERE id = ?", String.class, extra))
                .isEqualToIgnoringCase("sec03-renamed");
        assertThat(status(build(Endpoint.plain("d", HttpMethod.DELETE, "/api/v1/category/delete/" + extra), admin))).isEqualTo(204);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.categories WHERE id = ?", Integer.class, extra)).isZero();

        String disc = "{\"discountType\":\"PERCENTAGE\",\"discountValue\":10,\"startAt\":\"2030-01-01T00:00:00\",\"endAt\":\"2030-02-01T00:00:00\"}";
        assertThat(status(build(Endpoint.json("ds", HttpMethod.PUT, "/api/v1/product/admin/" + productId + "/discount", disc), admin))).isEqualTo(200);
        assertThat(status(build(Endpoint.plain("dc", HttpMethod.DELETE, "/api/v1/product/admin/" + productId + "/discount"), admin))).isEqualTo(200);
        // a product created through the API owns inventory rows, so the delete may legitimately be a 409 conflict;
        // what matters here is that the ADMIN is not stopped by authorization
        assertThat(status(build(Endpoint.plain("pd", HttpMethod.DELETE, "/api/v1/product/delete/" + productId), admin)))
                .isNotIn(401, 403);
    }

    // ---------------------------------------------------------------- reads

    @Test
    void publicStorefrontReads_stayOpenToAnonymous() throws Exception {
        for (String p : List.of("/api/v1/category/all", "/api/v1/product/featured", "/api/v1/product/listing",
                "/api/v1/product/search", "/api/v1/theme")) {
            assertThat(status(req(HttpMethod.GET, p, "acme"))).as(p).isEqualTo(200);
        }
        int slug = status(req(HttpMethod.GET, "/api/v1/product/no-such-slug-sec03", "acme"));
        assertThat(slug).as("public product detail by slug is not an auth failure").isNotIn(401, 403);
        // a foreign-tenant cookie is anonymous, i.e. still public data
        assertThat(status(req(HttpMethod.GET, "/api/v1/category/all", "acme").cookie(foreignAdmin))).isEqualTo(200);
    }

    @Test
    void adminReads_denyNonAdminActors_andFrontDeskRuleIsPreserved() throws Exception {
        List<String> adminOnly = List.of("/api/v1/category/" + categoryId, "/api/v1/product/admin/listing", "/api/v1/product/main/" + productId);
        for (String p : adminOnly) {
            assertThat(status(req(HttpMethod.GET, p, "acme"))).as("%s anonymous", p).isEqualTo(401);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(customer))).as("%s customer", p).isEqualTo(403);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(frontDesk))).as("%s FRONT_DESK without PRODUCT_VIEW_ADMIN_CATALOG (empty template)", p).isEqualTo(403);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(foreignAdmin))).as("%s foreign", p).isEqualTo(401);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(platformAsTenant))).as("%s platform", p).isEqualTo(401);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(admin))).as("%s admin", p).isEqualTo(200);
        }
        // ledger reports are ADMIN only (was open to any signed-in user)
        String acc = "/api/v1/admin/accounting/metadata";
        assertThat(status(req(HttpMethod.GET, acc, "acme"))).isEqualTo(401);
        assertThat(status(req(HttpMethod.GET, acc, "acme").cookie(customer))).isEqualTo(403);
        assertThat(status(req(HttpMethod.GET, acc, "acme").cookie(admin))).isEqualTo(200);
        String s = "/api/v1/product/admin/search";
        assertThat(status(req(HttpMethod.GET, s, "acme"))).isEqualTo(401);
        assertThat(status(req(HttpMethod.GET, s, "acme").cookie(customer))).isEqualTo(403);
        assertThat(status(req(HttpMethod.GET, s, "acme").cookie(admin))).isEqualTo(200);
        assertThat(status(req(HttpMethod.GET, s, "acme").cookie(frontDesk))).as("FRONT_DESK may search products").isEqualTo(200);
    }

    // ---------------------------------------------------------------- FRONT_DESK (SEC-03b F4)

    @Test
    void frontDesk_hasOnlyProductAdminSearch_andTheOperationalRoutes() throws Exception {
        // allowed: 200 on the admin product search (matcher AND annotation allow ADMIN, FRONT_DESK)
        assertThat(status(req(HttpMethod.GET, "/api/v1/product/admin/search", "acme").cookie(frontDesk))).isEqualTo(200);
        // admin listing / detail need the permission PRODUCT_VIEW_ADMIN_CATALOG (PERM-BE; the template is empty here, so 403);
        // the category read and every mutation stay ADMIN only (403, signed in but wrong role)
        for (String p : List.of("/api/v1/product/admin/listing", "/api/v1/product/main/" + productId, "/api/v1/category/" + categoryId)) {
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(frontDesk))).as("GET " + p).isEqualTo(403);
        }
        for (Endpoint e : catalogMutations()) {
            assertThat(status(build(e, frontDesk))).as("%s FRONT_DESK", e.name()).isEqualTo(403);
        }
        // admin-only routes outside the catalog (derived from the annotations: hasRole('ADMIN') only)
        for (String p : List.of("/api/v1/admin/accounting/metadata", "/api/v1/admin/front-desk/users", "/api/v1/coupon/all",
                "/api/v1/payment-settings", "/api/v1/admin/feature-flags", "/api/v1/admin/product-families",
                "/api/v1/admin/shop-discount/current", "/api/v1/admin/shop-discount", "/api/v1/order/all")) {
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(frontDesk))).as("FRONT_DESK GET " + p).isEqualTo(403);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(admin))).as("ADMIN GET " + p).isNotIn(401, 403);
        }
        // customer-only routes
        for (String p : List.of("/api/v1/cart", "/api/v1/order/my-orders", "/api/v1/delivery-detail")) {
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(frontDesk))).as("FRONT_DESK GET " + p).isEqualTo(403);
        }
        // FRONT_DESK operational routes (annotation hasAnyRole('ADMIN','FRONT_DESK')): not a role failure. (Routes such as
        // GET /admin/inventory/transfers additionally need a per-user front-desk PERMISSION and answer 403 from the service.)
        for (String p : List.of("/api/v1/admin/inventory/locations", "/api/v1/admin/notifications",
                "/api/v1/admin/notifications/unread-count")) {
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(frontDesk))).as("FRONT_DESK GET " + p).isNotIn(401, 403);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(customer))).as("CUSTOMER GET " + p).isEqualTo(403);
        }
        // a FRONT_DESK of another tenant is anonymous here
        assertThat(status(req(HttpMethod.GET, "/api/v1/product/admin/search", "bravo").cookie(frontDesk))).isEqualTo(401);
    }

    // ---------------------------------------------------------------- HEAD (SEC-03b F7)

    @Test
    void head_followsGet_publicWherePublic_andGuardedWhereGuarded() throws Exception {
        for (String p : List.of("/api/v1/category/all", "/api/v1/product/featured", "/api/v1/product/listing",
                "/api/v1/product/search", "/api/v1/theme", "/api/v1/product/no-such-slug-sec03")) {
            assertThat(status(req(HttpMethod.HEAD, p, "acme"))).as("anonymous HEAD " + p).isNotIn(401, 403);
        }
        List<String> guarded = List.of("/api/v1/category/" + categoryId, "/api/v1/product/admin/listing",
                "/api/v1/product/main/" + productId, "/api/v1/admin/accounting/metadata", "/api/v1/cart", "/api/v1/platform/tenants");
        for (String p : guarded) {
            String slug = p.startsWith("/api/v1/platform") ? null : "acme";
            assertThat(status(req(HttpMethod.HEAD, p, slug))).as("anonymous HEAD " + p).isEqualTo(401);
            assertThat(status(req(HttpMethod.HEAD, p, slug).cookie(foreignAdmin))).as("foreign HEAD " + p).isEqualTo(401);
        }
        assertThat(status(req(HttpMethod.HEAD, "/api/v1/product/admin/listing", "acme").cookie(customer))).isEqualTo(403);
        assertThat(status(req(HttpMethod.HEAD, "/api/v1/product/admin/listing", "acme").cookie(frontDesk))).isEqualTo(403);
        assertThat(status(req(HttpMethod.HEAD, "/api/v1/product/admin/search", "acme"))).isEqualTo(401);
        assertThat(status(req(HttpMethod.HEAD, "/api/v1/product/admin/search", "acme").cookie(frontDesk))).isEqualTo(200);
        assertThat(status(req(HttpMethod.HEAD, "/api/v1/product/admin/listing", "acme").cookie(admin))).isEqualTo(200);
        // HEAD never reaches a mutation handler
        assertThat(status(req(HttpMethod.HEAD, "/api/v1/category/delete/" + categoryId, "acme"))).isEqualTo(401);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.categories WHERE id = ?", Integer.class, categoryId)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- /tax policy (SEC-03b F8)

    @Test
    void taxReads_areOpenToSignedInUsersOnly_byDecision() throws Exception {
        for (String p : List.of("/api/v1/tax/all", "/api/v1/tax?subtotal=10.00")) {
            assertThat(status(req(HttpMethod.GET, p, "acme"))).as("anonymous " + p).isEqualTo(401);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(foreignAdmin))).as("foreign " + p).isEqualTo(401);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(customer))).as("CUSTOMER " + p).isEqualTo(200);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(frontDesk))).as("FRONT_DESK " + p).isEqualTo(200);
            assertThat(status(req(HttpMethod.GET, p, "acme").cookie(admin))).as("ADMIN " + p).isEqualTo(200);
        }
        // the rate administration stays ADMIN only
        assertThat(status(req(HttpMethod.GET, "/api/v1/tax/1", "acme").cookie(customer))).isEqualTo(403);
        assertThat(status(req(HttpMethod.DELETE, "/api/v1/tax/delete/1", "acme").cookie(customer))).isEqualTo(403);
        assertThat(status(req(HttpMethod.GET, "/api/v1/auth/me", "acme").cookie(frontDesk))).isEqualTo(200);
        assertThat(status(req(HttpMethod.GET, "/api/v1/auth/me", "acme").cookie(platformAsTenant))).isEqualTo(401);
    }

    // ---------------------------------------------------------------- other previously-open routes

    @Test
    void devTenantTrigger_isNotReachableWhenDevEndpointsAreDisabled() throws Exception {
        String before = snapshot();
        String body = "{\"slug\":\"sec03dev\",\"displayName\":\"x\",\"ownerEmail\":\"o@x.test\",\"ownerPassword\":\"Passw0rd!x\",\"ownerFullName\":\"o\"}";
        for (Cookie[] c : new Cookie[][]{{}, {admin}, {customer}}) {
            int st = status(build(Endpoint.json("dev", HttpMethod.POST, "/api/v1/dev/tenants", body), c));
            assertThat(st).as("dev route with %d cookies", c.length).isIn(401, 403);
        }
        assertThat(snapshot()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master.tenants WHERE slug = 'sec03dev'", Integer.class)).isZero();
    }

    @Test
    void unlistedAndWrongMethodRoutesUnderFormerlyOpenPrefixes_requireAuthentication() throws Exception {
        assertThat(status(req(HttpMethod.GET, "/api/v1/auth/not-a-route", "acme"))).isEqualTo(401);
        assertThat(status(req(HttpMethod.GET, "/api/v1/auth/login", "acme"))).isEqualTo(401);
        assertThat(status(req(HttpMethod.POST, "/api/v1/product/featured", "acme"))).isEqualTo(401);
        assertThat(status(req(HttpMethod.PUT, "/api/v1/category/all", "acme"))).isEqualTo(401);
        assertThat(status(req(HttpMethod.DELETE, "/api/v1/webhook/some-token", "acme"))).isEqualTo(401);
        assertThat(status(req(HttpMethod.GET, "/api/v1/webhook/some-token", "acme"))).isEqualTo(401);
        assertThat(status(req(HttpMethod.DELETE, "/api/v1/theme", "acme"))).isEqualTo(401);
        assertThat(status(req(HttpMethod.GET, "/api/v1/platform/auth/login", null))).isEqualTo(401);
        assertThat(status(req(HttpMethod.DELETE, "/api/v1/platform/onboarding/signup", null))).isEqualTo(401);
        assertThat(status(req(HttpMethod.POST, "/api/v1/platform/onboarding/status", null))).isEqualTo(401);
        // SLUG-01: GET/HEAD only, exact path
        assertThat(status(req(HttpMethod.POST, "/api/v1/platform/onboarding/slug-availability", null))).isEqualTo(401);
        assertThat(status(req(HttpMethod.DELETE, "/api/v1/platform/onboarding/slug-availability", null))).isEqualTo(401);
        assertThat(status(req(HttpMethod.GET, "/api/v1/platform/onboarding/slug-availability/x", null))).isEqualTo(401);
        // intentionally public stays public: unknown webhook token is a plain 404 from the controller
        assertThat(status(req(HttpMethod.POST, "/api/v1/webhook/some-token", "acme").header("X-Paystack-Signature", "x").content("{}"))).isEqualTo(404);
    }

    @Test
    void platformRoutes_requirePlatformSuperAdmin() throws Exception {
        assertThat(status(req(HttpMethod.GET, "/api/v1/platform/tenants", null))).isEqualTo(401);
        assertThat(status(req(HttpMethod.POST, "/api/v1/platform/tenants/acme/suspend", null))).isEqualTo(401);
        assertThat(status(req(HttpMethod.POST, "/api/v1/platform/tenants/acme/suspend", null).cookie(admin))).isEqualTo(401);
        assertThat(status(req(HttpMethod.GET, "/api/v1/platform/tenants", null).cookie(platformCookie))).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT status FROM master.tenants WHERE slug = 'acme'", String.class)).isEqualTo("ACTIVE");
    }

    // ---------------------------------------------------------------- generic sweep over every controller endpoint

    /** Anonymous requests to EVERY controller endpoint that is not on the explicit public allow-list must be 401. */
    @Test
    void sweep_everyNonPublicControllerEndpointRejectsAnonymousWith401_andChangesNothing() throws Exception {
        Set<String> publicIds = new java.util.HashSet<>(AuthorizationMatrixStructureTest.PUBLIC_MUTATIONS);
        publicIds.addAll(AuthorizationMatrixStructureTest.PUBLIC_READS);
        String before = snapshot();
        List<String> failures = new ArrayList<>();
        int checked = 0;
        for (Class<?> c : AuthorizationMatrixStructureTest.controllers()) {
            String[] base = {""};
            RequestMapping cm = AnnotatedElementUtils.findMergedAnnotation(c, RequestMapping.class);
            if (cm != null && cm.path().length > 0) {
                base[0] = cm.path()[0];
            }
            for (Method m : c.getDeclaredMethods()) {
                RequestMapping mm = AnnotatedElementUtils.findMergedAnnotation(m, RequestMapping.class);
                if (mm == null || publicIds.contains(c.getSimpleName() + "#" + m.getName())
                        || AuthorizationMatrixStructureTest.isDevController(c)) {
                    continue;
                }
                String sub = mm.path().length > 0 ? mm.path()[0] : "";
                String path = (base[0] + sub).replaceAll("\\{[^}]+}", "1");
                for (var rm : mm.method().length > 0 ? mm.method() : new org.springframework.web.bind.annotation.RequestMethod[]{org.springframework.web.bind.annotation.RequestMethod.GET}) {
                    boolean platform = path.startsWith("/api/v1/platform/");
                    MockHttpServletRequestBuilder b = req(HttpMethod.valueOf(rm.name()), path, platform ? null : "acme");
                    int st = status(b);
                    checked++;
                    if (st != 401) {
                        failures.add(rm + " " + path + " (" + c.getSimpleName() + "#" + m.getName() + ") -> " + st);
                    }
                }
            }
        }
        assertThat(checked).as("sweep must actually cover the controllers").isGreaterThan(80);
        assertThat(failures).as("non-public endpoints reachable anonymously").isEmpty();
        assertThat(snapshot()).isEqualTo(before);
    }
}
