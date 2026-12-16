package com.app.catalog;

import com.app.checkout.AbstractCheckoutIntegrationTest;
import com.app.enums.AuthProvider;
import com.app.enums.UserRole;
import com.app.model.User;
import com.app.repository.UserRepository;
import com.app.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

/**
 * BARCODE-01 on the real filter chain + PostgreSQL (tenants acme and bravo): the optional product barcode on create /
 * update (canonical form, clear, keep, 400, 409 and the unique-index race), its exposure on the admin rows only, the exact
 * code lookup (barcode before SKU, 404, authorization) and tenant isolation. Product rows are truncated after every test
 * by the base class; names use the prefix "Qbc".
 */
class ProductBarcodeIntegrationTest extends AbstractCheckoutIntegrationTest {

    static final String FD_EMAIL = "frontdesk-barcode01@acme.test";
    static final String CUSTOMER_EMAIL = "customer-barcode01@acme.test";

    @Autowired UserRepository userRepository;
    @Autowired PasswordEncoder encoder;

    @AfterEach
    void dropUsers() {
        jdbc.update("DELETE FROM tenant_acme.users WHERE email IN (?, ?)", FD_EMAIL, CUSTOMER_EMAIL);
    }

    // ---------------------------------------------------------------- helpers

    private Cookie admin(TestTenant t) {
        Map<String, Object> a = jdbc.queryForMap("SELECT id, email, full_name FROM " + t.schemaName() + ".users WHERE email = ?",
                t.adminEmail());
        return new Cookie("accessToken", tenants.runAs(t, () -> jwtUtil.generateAccessToken((String) a.get("email"), "ADMIN",
                ((Number) a.get("id")).longValue(), (String) a.get("full_name"))));
    }

    private Cookie acmeUser(String email, UserRole role) {
        tenants.runAs(acme, () -> userRepository.findByEmail(email).orElseGet(() -> userRepository.save(User.builder()
                .fullName("Barcode " + role.name()).email(email).password(encoder.encode("Pass1!word")).roles(role)
                .authProvider(AuthProvider.LOCAL).isActive(true).emailVerified(true).build())));
        Map<String, Object> row = jdbc.queryForMap("SELECT id, full_name FROM tenant_acme.users WHERE email = ?", email);
        return new Cookie("accessToken", tenants.runAs(acme, () -> jwtUtil.generateAccessToken(email, role.name(),
                ((Number) row.get("id")).longValue(), (String) row.get("full_name"))));
    }

    private MockMultipartHttpServletRequestBuilder create(TestTenant t, String name) {
        return (MockMultipartHttpServletRequestBuilder) multipart("/api/v1/product/add-product")
                .param("productName", name).param("brand", "Qbc").param("currency", "GHS")
                .param("sellingPrice", "7.5").param("costPrice", "5")
                .param("isNewProduct", "true").param("isActive", "false").param("isEnlisted", "false")
                .header("X-Tenant-ID", t.slug()).cookie(admin(t));
    }

    private MockMultipartHttpServletRequestBuilder update(long id, String name) {
        return (MockMultipartHttpServletRequestBuilder) multipart(HttpMethod.PUT, "/api/v1/product/update/" + id)
                .param("productName", name).param("currency", "GHS").param("sellingPrice", "7.5").param("costPrice", "5")
                .param("isActive", "false").param("isEnlisted", "false")
                .header("X-Tenant-ID", "acme").cookie(admin(acme));
    }

    private MvcResult run(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn();
    }

    private JsonNode ok(MvcResult r) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }

    private long created(TestTenant t, String name, String barcode) throws Exception {
        MockMultipartHttpServletRequestBuilder b = create(t, name);
        if (barcode != null) {
            b.param("barcode", barcode);
        }
        return ok(run(b)).get("productId").asLong();
    }

    private String stored(TestTenant t, long id) {
        return jdbc.queryForObject("SELECT barcode FROM " + t.schemaName() + ".products WHERE id = ?", String.class, id);
    }

    private String sku(TestTenant t, long id) {
        return jdbc.queryForObject("SELECT sku FROM " + t.schemaName() + ".products WHERE id = ?", String.class, id);
    }

    private MockHttpServletRequestBuilder lookup(TestTenant t, String code, Cookie who) {
        MockHttpServletRequestBuilder b = get("/api/v1/product/admin/lookup").header("X-Tenant-ID", t.slug());
        if (code != null) {
            b.param("code", code);
        }
        return who != null ? b.cookie(who) : b;
    }

    private void assertCoded(MvcResult r, int status, String code) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(status);
        assertThat(body(r).at("/data/code").asText()).isEqualTo(code);
    }

    private int products(TestTenant t) {
        return jdbc.queryForObject("SELECT count(*) FROM " + t.schemaName() + ".products", Integer.class);
    }

    // ---------------------------------------------------------------- create / update

    @Test
    void createStoresTheCanonicalBarcode_andTheAdminRowsShowIt() throws Exception {
        JsonNode d = ok(run(create(acme, "Qbc Cola").param("barcode", " 012345678905 ")));
        long id = d.get("productId").asLong();
        assertThat(d.get("barcode").asText()).isEqualTo("0012345678905");
        assertThat(stored(acme, id)).isEqualTo("0012345678905");

        assertThat(ok(run(get("/api/v1/product/main/" + id).header("X-Tenant-ID", "acme").cookie(admin(acme))))
                .get("barcode").asText()).isEqualTo("0012345678905");
        JsonNode search = ok(run(get("/api/v1/product/admin/search").param("searchTerm", "Qbc Cola")
                .header("X-Tenant-ID", "acme").cookie(admin(acme)))).get("content");
        assertThat(search).hasSize(1);
        assertThat(search.get(0).get("barcode").asText()).isEqualTo("0012345678905");
        JsonNode listing = ok(run(get("/api/v1/product/admin/listing").param("size", "100")
                .header("X-Tenant-ID", "acme").cookie(admin(acme)))).get("content");
        JsonNode row = null;
        for (JsonNode n : listing) {
            if (n.get("productId").asLong() == id) {
                row = n;
            }
        }
        assertThat(row).as("the product is on the admin listing").isNotNull();
        assertThat(row.get("barcode").asText()).isEqualTo("0012345678905");

        long plain = created(acme, "Qbc Water", null);
        assertThat(stored(acme, plain)).isNull();
        JsonNode plainRow = ok(run(get("/api/v1/product/main/" + plain).header("X-Tenant-ID", "acme").cookie(admin(acme))));
        assertThat(plainRow.has("barcode")).as("the key is always present").isTrue();
        assertThat(plainRow.get("barcode").isNull()).isTrue();
    }

    @Test
    void publicResponsesNeverCarryTheBarcode() throws Exception {
        long id = created(acme, "Qbc Public", "4006381333931");
        jdbc.update("UPDATE tenant_acme.products SET is_active = true, is_enlisted = true, stock_quantity = 3, "
                + "image_url = 'https://res.cloudinary.com/demo/image/upload/x.jpg' WHERE id = ?", id);
        String slug = jdbc.queryForObject("SELECT slug FROM tenant_acme.products WHERE id = ?", String.class, id);
        for (String path : List.of("/api/v1/product/" + slug, "/api/v1/product/listing", "/api/v1/product/search?searchTerm=Qbc",
                "/api/v1/product/by-ids?ids=" + id, "/api/v1/product/featured")) {
            MvcResult r = run(get(path).header("X-Tenant-ID", "acme"));
            assertThat(r.getResponse().getStatus()).as(path).isEqualTo(200);
            String raw = r.getResponse().getContentAsString();
            assertThat(raw).as(path).doesNotContain("\"barcode\"").doesNotContain("4006381333931");
        }
        // the public search does not match on it either
        JsonNode bySearch = ok(run(get("/api/v1/product/search").param("searchTerm", "4006381333931").header("X-Tenant-ID", "acme")));
        assertThat(bySearch.get("content")).isEmpty();
    }

    @Test
    void updateAbsentKeeps_otherSpellingIsNoConflict_newValueReplaces_blankClears() throws Exception {
        long id = created(acme, "Qbc Juice", "036000291452");
        assertThat(stored(acme, id)).isEqualTo("0036000291452");

        ok(run(update(id, "Qbc Juice")));
        assertThat(stored(acme, id)).as("absent keeps").isEqualTo("0036000291452");

        ok(run(update(id, "Qbc Juice").param("barcode", "0036000291452")));
        assertThat(stored(acme, id)).as("its own code in the EAN-13 spelling").isEqualTo("0036000291452");

        JsonNode d = ok(run(update(id, "Qbc Juice").param("barcode", "Qbc-Label 7")));
        assertThat(d.get("barcode").asText()).isEqualTo("Qbc-Label 7");
        assertThat(stored(acme, id)).isEqualTo("Qbc-Label 7");

        ok(run(update(id, "Qbc Juice").param("barcode", "QBC-LABEL 7")));
        assertThat(stored(acme, id)).as("own code in another case: stored as typed").isEqualTo("QBC-LABEL 7");

        d = ok(run(update(id, "Qbc Juice").param("barcode", "")));
        assertThat(d.get("barcode").isNull()).isTrue();
        assertThat(stored(acme, id)).as("blank clears").isNull();
    }

    @Test
    void aDuplicateIs409NamingTheProduct_onCreateAndUpdate_caseInsensitively_andNothingIsSaved() throws Exception {
        long holder = created(acme, "Qbc Cola", "Qbc-AB-12");
        String holderSku = sku(acme, holder);
        int before = products(acme);

        MvcResult r = run(create(acme, "Qbc Other").param("barcode", " qbc-ab-12 "));
        assertCoded(r, 409, "BARCODE_IN_USE");
        assertThat(body(r).get("description").asText()).isEqualTo("Barcode already used by \"Qbc Cola\" (SKU " + holderSku + ")");
        assertThat(body(r).get("data").size()).as("data carries the code only").isEqualTo(1);
        assertThat(products(acme)).isEqualTo(before);

        long other = created(acme, "Qbc Other", "96385074");
        r = run(update(other, "Qbc Other renamed").param("barcode", "QBC-ab-12"));
        assertCoded(r, 409, "BARCODE_IN_USE");
        assertThat(body(r).get("description").asText()).contains("\"Qbc Cola\"").contains(holderSku);
        assertThat(stored(acme, other)).isEqualTo("96385074");
        assertThat(jdbc.queryForObject("SELECT name FROM tenant_acme.products WHERE id = ?", String.class, other))
                .as("the whole update rolled back").isEqualTo("Qbc Other");

        // UPC-A and EAN-13 spellings of one code are duplicates too
        created(acme, "Qbc Upc", "012345678905");
        assertCoded(run(create(acme, "Qbc Ean").param("barcode", "0012345678905")), 409, "BARCODE_IN_USE");
    }

    @Test
    void anInvalidBarcodeIs400_andNothingIsSaved() throws Exception {
        int before = products(acme);
        for (String bad : List.of("4006381333932", "012345678906", "A".repeat(65), "café")) {
            MvcResult r = run(create(acme, "Qbc Bad").param("barcode", bad));
            assertCoded(r, 400, "BARCODE_INVALID");
        }
        MvcResult r = run(create(acme, "Qbc Bad").param("barcode", "4006381333932"));
        assertThat(body(r).get("description").asText()).isEqualTo("Check digit is wrong - re-scan or retype the barcode");
        assertThat(products(acme)).isEqualTo(before);

        long id = created(acme, "Qbc Good", "4006381333931");
        assertCoded(run(update(id, "Qbc Good").param("barcode", "4006381333932")), 400, "BARCODE_INVALID");
        assertThat(stored(acme, id)).isEqualTo("4006381333931");
    }

    @Test
    void theDatabaseIndexRefusesACaseVariantDuplicate_andAllowsManyNulls() throws Exception {
        long a = created(acme, "Qbc Idx A", null);
        long b = created(acme, "Qbc Idx B", null);
        jdbc.update("UPDATE tenant_acme.products SET barcode = 'Qbc-IDX' WHERE id = ?", a);
        assertThatThrownBy(() -> jdbc.update("UPDATE tenant_acme.products SET barcode = 'qbc-idx' WHERE id = ?", b))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("uq_products_barcode_lower");
        assertThat(stored(acme, b)).isNull();
    }

    @Test
    void concurrentCreatesWithOneBarcode_exactlyOneWins_everyLoserGetsTheDocumented409() throws Exception {
        int n = 4;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MvcResult>> results = new ArrayList<>();
        try {
            for (int i = 0; i < n; i++) {
                MockHttpServletRequestBuilder b = create(acme, "Qbc Race " + i).param("barcode", "5901234123457");
                results.add(pool.submit(() -> {
                    start.await();
                    return run(b);
                }));
            }
            start.countDown();
            int won = 0;
            for (Future<MvcResult> f : results) {
                MvcResult r = f.get(60, TimeUnit.SECONDS);
                if (r.getResponse().getStatus() == 200) {
                    won++;
                } else {
                    // the pre-check or the unique index: either way the same answer, never the generic constraint text
                    assertCoded(r, 409, "BARCODE_IN_USE");
                    assertThat(body(r).get("description").asText()).startsWith("Barcode already used by");
                }
            }
            assertThat(won).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.products WHERE barcode = '5901234123457'",
                Integer.class)).isEqualTo(1);
    }

    // ---------------------------------------------------------------- lookup

    @Test
    void lookupFindsByBarcode_upcAMatchesTheStoredEan13_textIgnoresCase() throws Exception {
        long id = created(acme, "Qbc Cola", "012345678905");
        long text = created(acme, "Qbc Label", "Qbc-Code-9");

        MvcResult r = run(lookup(acme, "012345678905", admin(acme)));
        JsonNode d = ok(r);
        assertThat(d.get("productId").asLong()).isEqualTo(id);
        assertThat(d.get("barcode").asText()).isEqualTo("0012345678905");
        assertThat(ok(run(lookup(acme, " 0012345678905 ", admin(acme)))).get("productId").asLong()).isEqualTo(id);
        assertThat(ok(run(lookup(acme, "qbc-code-9", admin(acme)))).get("productId").asLong()).isEqualTo(text);
        // exactly the shape of one admin search item
        JsonNode item = ok(run(get("/api/v1/product/admin/search").param("searchTerm", "Qbc Cola").header("X-Tenant-ID", "acme")
                .cookie(admin(acme)))).get("content").get(0);
        assertThat(d).isEqualTo(item);
        System.out.println("BARCODE-01 lookup 200 example: " + r.getResponse().getContentAsString());
    }

    @Test
    void lookupFallsBackToTheSkuIgnoringCase_andTheBarcodeWinsOverAnotherProductsSku() throws Exception {
        long bySku = created(acme, "Qbc Sku", null);
        String sku = sku(acme, bySku);
        assertThat(ok(run(lookup(acme, sku.toLowerCase(), admin(acme)))).get("productId").asLong()).isEqualTo(bySku);

        // another product whose BARCODE equals the first one's SKU: barcode match comes first
        long byBarcode = created(acme, "Qbc Barcode", sku.toLowerCase());
        assertThat(ok(run(lookup(acme, sku, admin(acme)))).get("productId").asLong()).isEqualTo(byBarcode);
    }

    @Test
    void lookupFindsInactiveAndOutOfStockProductsLikeTheAdminSearch() throws Exception {
        long id = created(acme, "Qbc Hidden", "96385074"); // created inactive, unlisted, stock 0
        JsonNode d = ok(run(lookup(acme, "96385074", admin(acme))));
        assertThat(d.get("productId").asLong()).isEqualTo(id);
        assertThat(d.get("isActive").asBoolean()).isFalse();
        assertThat(d.get("isOutOfStock").asBoolean()).isTrue();
    }

    @Test
    void lookupUnknownIs404_wrongCheckDigitIs404Not400_badCodeIs400() throws Exception {
        created(acme, "Qbc Known", "4006381333931");
        MvcResult r = run(lookup(acme, "QBC-NOTHING", admin(acme)));
        assertCoded(r, 404, "PRODUCT_CODE_NOT_FOUND");
        assertThat(r.getResponse().getContentAsString())
                .isEqualTo("{\"description\":\"No product has this barcode or SKU\",\"data\":{\"code\":\"PRODUCT_CODE_NOT_FOUND\"}}");
        System.out.println("BARCODE-01 lookup 404 example: " + r.getResponse().getContentAsString());

        assertCoded(run(lookup(acme, "4006381333932", admin(acme))), 404, "PRODUCT_CODE_NOT_FOUND");

        for (String bad : List.of("", "   ", "A".repeat(65), "café")) {
            assertCoded(run(lookup(acme, bad, admin(acme))), 400, "BARCODE_INVALID");
        }
        assertThat(run(lookup(acme, "A".repeat(64), admin(acme))).getResponse().getStatus()).isEqualTo(404);
        assertThat(run(lookup(acme, null, admin(acme))).getResponse().getStatus()).as("no code parameter").isEqualTo(400);
    }

    @Test
    void lookupHasExactlyTheAccessOfTheAdminSearch() throws Exception {
        created(acme, "Qbc Auth", "4006381333931");
        Cookie frontDesk = acmeUser(FD_EMAIL, UserRole.FRONT_DESK);
        Cookie customer = acmeUser(CUSTOMER_EMAIL, UserRole.CUSTOMER);
        for (String path : List.of("/api/v1/product/admin/lookup?code=4006381333931", "/api/v1/product/admin/search?searchTerm=Qbc")) {
            assertThat(run(get(path).header("X-Tenant-ID", "acme")).getResponse().getStatus()).as(path + " anonymous").isEqualTo(401);
            assertThat(run(get(path).header("X-Tenant-ID", "acme").cookie(customer)).getResponse().getStatus())
                    .as(path + " customer").isEqualTo(403);
            assertThat(run(get(path).header("X-Tenant-ID", "acme").cookie(frontDesk)).getResponse().getStatus())
                    .as(path + " front desk").isEqualTo(200);
            assertThat(run(get(path).header("X-Tenant-ID", "acme").cookie(admin(acme))).getResponse().getStatus())
                    .as(path + " admin").isEqualTo(200);
            assertThat(run(get(path).header("X-Tenant-ID", "acme").cookie(admin(bravo))).getResponse().getStatus())
                    .as(path + " another store's admin").isEqualTo(401);
            assertThat(run(head(path).header("X-Tenant-ID", "acme").cookie(frontDesk)).getResponse().getStatus())
                    .as(path + " HEAD front desk").isEqualTo(200);
            assertThat(run(head(path).header("X-Tenant-ID", "acme")).getResponse().getStatus()).as(path + " HEAD anonymous")
                    .isEqualTo(401);
        }
        // the barcode can still only be written by ADMIN
        long id = jdbc.queryForObject("SELECT id FROM tenant_acme.products WHERE name = 'Qbc Auth'", Long.class);
        MockMultipartHttpServletRequestBuilder fdUpdate = (MockMultipartHttpServletRequestBuilder) multipart(HttpMethod.PUT,
                "/api/v1/product/update/" + id).param("productName", "Qbc Auth").param("currency", "GHS")
                .param("sellingPrice", "7.5").param("costPrice", "5").param("barcode", "96385074")
                .header("X-Tenant-ID", "acme").cookie(frontDesk);
        assertThat(run(fdUpdate).getResponse().getStatus()).isEqualTo(403);
        assertThat(stored(acme, id)).isEqualTo("4006381333931");
    }

    // ---------------------------------------------------------------- tenant isolation

    @Test
    void storesAreIsolated_sameBarcodeInTwoStores_andAStoreNeverFindsAnotherStoresCode() throws Exception {
        long acmeId = created(acme, "Qbc Shared", "5901234123457");
        long bravoId = created(bravo, "Qbc Shared", "5901234123457");
        assertThat(stored(acme, acmeId)).isEqualTo("5901234123457");
        assertThat(stored(bravo, bravoId)).as("the same barcode in another store is not a duplicate").isEqualTo("5901234123457");

        long bravoOnly = created(bravo, "Qbc Bravo Only", "Qbc-Bravo-1");
        String bravoSku = sku(bravo, bravoOnly);
        assertCoded(run(lookup(acme, "Qbc-Bravo-1", admin(acme))), 404, "PRODUCT_CODE_NOT_FOUND");
        if (jdbc.queryForObject("SELECT count(*) FROM tenant_acme.products WHERE lower(sku) = lower(?)", Integer.class, bravoSku) == 0) {
            assertCoded(run(lookup(acme, bravoSku, admin(acme))), 404, "PRODUCT_CODE_NOT_FOUND");
        }
        assertThat(ok(run(lookup(bravo, "Qbc-Bravo-1", admin(bravo)))).get("productId").asLong()).isEqualTo(bravoOnly);

        // each store finds its own row for the shared code
        assertThat(ok(run(lookup(acme, "5901234123457", admin(acme)))).get("productId").asLong()).isEqualTo(acmeId);
        assertThat(ok(run(lookup(bravo, "5901234123457", admin(bravo)))).get("productId").asLong()).isEqualTo(bravoId);

        // an acme admin token used against bravo is anonymous there
        assertThat(run(lookup(bravo, "Qbc-Bravo-1", admin(acme))).getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void migrationV53AddsTheNullableColumnAndThePartialLowerIndexToEveryTenantSchema() {
        for (String schema : List.of("tenant_acme", "tenant_bravo")) {
            Map<String, Object> col = jdbc.queryForMap("SELECT is_nullable, data_type, character_maximum_length "
                    + "FROM information_schema.columns WHERE table_schema = ? AND table_name = 'products' AND column_name = 'barcode'",
                    schema);
            assertThat(col.get("is_nullable")).isEqualTo("YES");
            assertThat(col.get("data_type")).isEqualTo("character varying");
            assertThat(((Number) col.get("character_maximum_length")).intValue()).isEqualTo(ProductBarcode.MAX_LENGTH);
            String index = jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE schemaname = ? AND indexname = "
                    + "'uq_products_barcode_lower'", String.class, schema);
            assertThat(index).contains("UNIQUE").contains("lower((barcode)::text)").contains("WHERE (barcode IS NOT NULL)");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".flyway_schema_history WHERE version = '53' "
                    + "AND success", Integer.class)).as(schema).isEqualTo(1);
        }
    }
}
