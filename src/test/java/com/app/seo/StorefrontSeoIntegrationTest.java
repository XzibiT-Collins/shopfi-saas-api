package com.app.seo;

import com.app.checkout.AbstractCheckoutIntegrationTest;
import com.app.service.CatalogCaches;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * SEO-01: the public storefront SEO endpoints against the full app and Postgres (tenants acme and bravo).
 * <ul>
 *   <li>{@code GET /api/v1/storefront/seo}: store name, canonical origin (verified custom domain, else none while the
 *       base domain is blank as in this profile), owner SEO text, currency, listed-product count, indexable;</li>
 *   <li>{@code GET /api/v1/storefront/sitemap/products}: slugs + updatedAt of ACTIVE and LISTED products only, paged;</li>
 *   <li>{@code GET /api/v1/storefront/sitemap/categories}: slugs + updatedAt of categories with a listed product.</li>
 * </ul>
 * Tenant isolation: acme's answers never carry bravo's rows and the other way round. Unavailable stores keep the
 * tenant filter's 423 / 404.
 */
class StorefrontSeoIntegrationTest extends AbstractCheckoutIntegrationTest {

    @Autowired CacheManager cacheManager;

    String tag;

    @BeforeEach
    void clean() {
        tag = UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        clearCaches();
        resetSeo();
    }

    @AfterEach
    void restore() {
        jdbc.update("UPDATE master.tenants SET status = 'ACTIVE' WHERE slug IN ('acme','bravo')");
        for (String s : new String[]{"tenant_acme", "tenant_bravo"}) {
            jdbc.update("UPDATE " + s + ".products SET category_id = NULL WHERE category_id IN "
                    + "(SELECT id FROM " + s + ".categories WHERE description = 'seo01')");
            jdbc.update("DELETE FROM " + s + ".categories WHERE description = 'seo01'");
        }
        resetSeo();
        clearCaches();
    }

    private void resetSeo() {
        jdbc.update("UPDATE tenant_acme.store_settings SET seo_title = NULL, seo_description = NULL");
        jdbc.update("UPDATE tenant_bravo.store_settings SET seo_title = NULL, seo_description = NULL");
    }

    private void clearCaches() {
        for (var t : List.of(acme, bravo)) {
            tenants.runAs(t, () -> CatalogCaches.PUBLIC_CATALOG.forEach(n -> cacheManager.getCache(n).clear()));
        }
    }

    // ---- seeding ----

    private long listed(String schema, String name) {
        return row(schema, name, true, true);
    }

    private long row(String schema, String name, boolean active, boolean enlisted) {
        String slug = name.toLowerCase() + "-" + tag;
        return jdbc.queryForObject("INSERT INTO " + schema + ".products (version, name, slug, sku, stock_quantity, sold_count, "
                + "is_active, is_enlisted, price_amount, price_currency, created_at, updated_at) "
                + "VALUES (0, ?, ?, ?, 3, 0, ?, ?, 10, 'GHS', now(), TIMESTAMP '2026-12-01 10:00:00') RETURNING id",
                Long.class, name, slug, slug, active, enlisted);
    }

    private long category(String schema, String name) {
        return jdbc.queryForObject("INSERT INTO " + schema + ".categories (name, slug, description, created_at, updated_at) "
                + "VALUES (?, ?, 'seo01', now(), TIMESTAMP '2026-11-20 08:00:00') RETURNING id",
                Long.class, name, name.toLowerCase() + "-" + tag);
    }

    private void inCategory(String schema, long product, long category) {
        jdbc.update("UPDATE " + schema + ".products SET category_id = ? WHERE id = ?", category, product);
    }

    // ---- http ----

    private MvcResult anon(String path, String tenant) throws Exception {
        return mvc.perform(get(path).header("X-Tenant-ID", tenant)).andReturn();
    }

    private JsonNode data(MvcResult r) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }

    private List<String> slugs(JsonNode page) {
        List<String> out = new ArrayList<>();
        JsonNode items = page.has("content") ? page.get("content") : page;
        items.forEach(n -> out.add(n.get("slug").asText()));
        return out;
    }

    private Cookie adminOf(com.app.support.TestTenant t) {
        Map<String, Object> a = jdbc.queryForMap("SELECT id, email, full_name FROM " + t.schemaName() + ".users WHERE email = ?",
                t.adminEmail());
        return new Cookie("accessToken", tenants.runAs(t, () -> jwtUtil.generateAccessToken((String) a.get("email"), "ADMIN",
                ((Number) a.get("id")).longValue(), (String) a.get("full_name"))));
    }

    // ================================================================ sitemap: products

    @Test
    void productSitemapListsOnlyActiveListedProductsOfTheCurrentTenant() throws Exception {
        listed("tenant_acme", "Bread");
        listed("tenant_acme", "Honey");
        row("tenant_acme", "Hidden", true, false);   // unlisted
        row("tenant_acme", "Retired", false, true);  // inactive
        row("tenant_acme", "Draft", false, false);
        listed("tenant_bravo", "Bravoonly");

        JsonNode acmePage = data(anon("/api/v1/storefront/sitemap/products", "acme"));
        assertThat(slugs(acmePage)).containsExactlyInAnyOrder("bread-" + tag, "honey-" + tag);
        assertThat(acmePage.get("totalElements").asLong()).isEqualTo(2);
        JsonNode first = acmePage.get("content").get(0);
        // exactly the two public fields: nothing else (no id, stock, price, flags)
        List<String> keys = new ArrayList<>();
        first.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactlyInAnyOrder("slug", "updatedAt");
        assertThat(first.get("updatedAt").asText()).startsWith("2026-12-01T10:00");

        JsonNode bravoPage = data(anon("/api/v1/storefront/sitemap/products", "bravo"));
        assertThat(slugs(bravoPage)).containsExactly("bravoonly-" + tag);
        assertThat(bravoPage.toString()).doesNotContain("bread-" + tag).doesNotContain("honey-" + tag);
    }

    @Test
    void productSitemapPagesAreFixedSize_andOutOfRangePagesAre404WithoutACacheEntry() throws Exception {
        for (int i = 0; i < 5; i++) listed("tenant_acme", "P" + i);
        // the page size is fixed: a requested size is ignored (bounded cache key space)
        JsonNode p0 = data(anon("/api/v1/storefront/sitemap/products?page=0&size=2", "acme"));
        assertThat(slugs(p0)).hasSize(5);
        assertThat(p0.get("size").asInt()).isEqualTo(StorefrontSeoService.SITEMAP_PAGE_MAX);
        assertThat(p0.get("totalElements").asLong()).isEqualTo(5);
        assertThat(p0.get("totalPages").asInt()).isEqualTo(1);
        assertThat(data(anon("/api/v1/storefront/sitemap/products?size=999999", "acme")).get("size").asInt())
                .isEqualTo(StorefrontSeoService.SITEMAP_PAGE_MAX);

        // beyond the last page, negative, and offsets that overflow an int (review S1: these were 500s): a clean 404
        for (String page : List.of("1", "-4", "429497", "2147483647", "9223372036854775807")) {
            MvcResult r = anon("/api/v1/storefront/sitemap/products?page=" + page + "&size=5000", "acme");
            assertThat(r.getResponse().getStatus()).as("page " + page).isEqualTo(404);
            assertThat(r.getResponse().getContentAsString()).as("page " + page).doesNotContain("p0-" + tag);
        }
        assertThat(anon("/api/v1/storefront/sitemap/products?page=abc", "acme").getResponse().getStatus()).isEqualTo(400);

        // only the real page is cached: no key for any out-of-range page number
        tenants.runAs(acme, () -> {
            org.springframework.cache.Cache c = cacheManager.getCache(CatalogCaches.PUBLIC_LISTINGS);
            assertThat(c.get("sitemap:products:0")).as("page 0 cached").isNotNull();
            for (String k : List.of("1", "-4", "429497", "2147483647", "9223372036854775807")) {
                assertThat(c.get("sitemap:products:" + k)).as("page " + k + " not cached").isNull();
            }
            return null;
        });
    }

    @Test
    void anEmptyStoreHasAnEmptyPageZero_andNoPageOne() throws Exception {
        JsonNode p0 = data(anon("/api/v1/storefront/sitemap/products", "acme"));
        assertThat(slugs(p0)).isEmpty();
        assertThat(anon("/api/v1/storefront/sitemap/products?page=1", "acme").getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    void aCatalogWriteEvictsTheCachedSitemapPage() throws Exception {
        listed("tenant_acme", "First");
        assertThat(slugs(data(anon("/api/v1/storefront/sitemap/products", "acme")))).hasSize(1);
        listed("tenant_acme", "Second"); // a raw insert bypasses the services: the cached page is still served
        assertThat(slugs(data(anon("/api/v1/storefront/sitemap/products", "acme")))).hasSize(1);
        // adding an (empty) category changes no public page, so it keeps the cache ...
        MvcResult r = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/api/v1/category/add-category").contentType(MediaType.APPLICATION_JSON)
                .content("{\"categoryName\":\"Evict " + tag + "\",\"description\":\"seo01\"}")
                .header("X-Tenant-ID", "acme").cookie(adminOf(acme))).andReturn();
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isIn(200, 201);
        assertThat(slugs(data(anon("/api/v1/storefront/sitemap/products", "acme")))).hasSize(1);
        // ... a catalog write that changes public pages (here: a category rename, CAT-02) evicts the public catalog
        // caches, sitemap pages included
        long catId = data(r).get("categoryId").asLong();
        MvcResult u = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .put("/api/v1/category/update/" + catId).contentType(MediaType.APPLICATION_JSON)
                .content("{\"categoryName\":\"Evicted " + tag + "\",\"description\":\"seo01\"}")
                .header("X-Tenant-ID", "acme").cookie(adminOf(acme))).andReturn();
        assertThat(u.getResponse().getStatus()).as(u.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(slugs(data(anon("/api/v1/storefront/sitemap/products", "acme"))))
                .containsExactlyInAnyOrder("first-" + tag, "second-" + tag);
        // bravo's cache is its own (tenant-prefixed): an acme write never shows acme rows on bravo
        assertThat(slugs(data(anon("/api/v1/storefront/sitemap/products", "bravo")))).isEmpty();
    }

    // ================================================================ sitemap: categories

    @Test
    void categorySitemapListsOnlyCategoriesWithAListedProductOfTheCurrentTenant() throws Exception {
        long shown = category("tenant_acme", "Bakery");
        long empty = category("tenant_acme", "Empty");
        long onlyHidden = category("tenant_acme", "Secret");
        inCategory("tenant_acme", listed("tenant_acme", "Loaf"), shown);
        inCategory("tenant_acme", row("tenant_acme", "Ghost", true, false), onlyHidden);
        long bravoCat = category("tenant_bravo", "Bravocat");
        inCategory("tenant_bravo", listed("tenant_bravo", "Bravoitem"), bravoCat);
        assertThat(empty).isPositive();

        JsonNode acmeCats = data(anon("/api/v1/storefront/sitemap/categories", "acme"));
        assertThat(slugs(acmeCats)).containsExactly("bakery-" + tag);
        assertThat(acmeCats.get(0).get("updatedAt").asText()).startsWith("2026-11-20T08:00");
        List<String> keys = new ArrayList<>();
        acmeCats.get(0).fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactlyInAnyOrder("slug", "updatedAt");

        assertThat(slugs(data(anon("/api/v1/storefront/sitemap/categories", "bravo")))).containsExactly("bravocat-" + tag);
    }

    // ================================================================ store summary

    @Test
    void storeSummaryCarriesNameCanonicalOriginCurrencyAndCount() throws Exception {
        listed("tenant_acme", "One");
        listed("tenant_acme", "Two");
        row("tenant_acme", "Off", false, true);
        jdbc.update("UPDATE tenant_acme.store_settings SET seo_title = 'Acme bakery in Accra', seo_description = 'Fresh bread.'");

        JsonNode d = data(anon("/api/v1/storefront/seo", "acme"));
        String displayName = jdbc.queryForObject("SELECT display_name FROM master.tenants WHERE slug = 'acme'", String.class);
        assertThat(d.get("storeName").asText()).isEqualTo(displayName);
        // the fixture's VERIFIED custom domain is the canonical origin (https, from tenant data; never a request header)
        assertThat(d.get("canonicalOrigin").asText()).isEqualTo("https://" + ACME_DOMAIN);
        assertThat(d.get("seoTitle").asText()).isEqualTo("Acme bakery in Accra");
        assertThat(d.get("seoDescription").asText()).isEqualTo("Fresh bread.");
        assertThat(d.get("currency").asText()).isEqualTo("GHS");
        assertThat(d.get("listedProductCount").asLong()).isEqualTo(2);
        assertThat(d.get("indexable").asBoolean()).isTrue();
        List<String> keys = new ArrayList<>();
        d.fieldNames().forEachRemaining(keys::add);
        assertThat(keys).containsExactlyInAnyOrder("storeName", "canonicalOrigin", "seoTitle", "seoDescription", "currency",
                "listedProductCount", "indexable");

        // bravo: its own domain, its own (empty) SEO text, and none of acme's products
        JsonNode b = data(anon("/api/v1/storefront/seo", "bravo"));
        assertThat(b.get("canonicalOrigin").asText()).isEqualTo("https://" + BRAVO_DOMAIN);
        assertThat(b.get("seoTitle").isNull()).isTrue();
        assertThat(b.get("listedProductCount").asLong()).isZero();
        assertThat(b.get("indexable").asBoolean()).isFalse();
    }

    @Test
    void anUnverifiedCustomDomainIsNeverTheCanonicalOrigin() throws Exception {
        jdbc.update("UPDATE master.tenants SET custom_domain_status = 'PENDING' WHERE slug = 'acme'");
        JsonNode d = data(anon("/api/v1/storefront/seo", "acme"));
        // pgtest has no tenant.base-domain, so there is no subdomain origin either: none rather than a guess
        assertThat(d.get("canonicalOrigin").isNull()).isTrue();
    }

    @Test
    void theCanonicalOriginIgnoresTheRequestHostAndOrigin() throws Exception {
        MvcResult r = mvc.perform(get("/api/v1/storefront/seo").header("Origin", "https://" + ACME_DOMAIN)
                .header("Host", "evil.example").header("X-Forwarded-Host", "evil.example")).andReturn();
        JsonNode d = data(r);
        assertThat(d.get("canonicalOrigin").asText()).isEqualTo("https://" + ACME_DOMAIN);
        assertThat(r.getResponse().getContentAsString()).doesNotContain("evil.example");
    }

    @Test
    void anEmptyStoreIsNotIndexable() throws Exception {
        row("tenant_acme", "Unlisted", true, false);
        JsonNode d = data(anon("/api/v1/storefront/seo", "acme"));
        assertThat(d.get("listedProductCount").asLong()).isZero();
        assertThat(d.get("indexable").asBoolean()).isFalse();
        assertThat(slugs(data(anon("/api/v1/storefront/sitemap/products", "acme")))).isEmpty();
    }

    // ================================================================ unavailable stores

    @Test
    void aSuspendedStoreAnswers423_andAnUnavailableOne404_onEveryEndpoint() throws Exception {
        listed("tenant_acme", "Kept");
        String[] paths = {"/api/v1/storefront/seo", "/api/v1/storefront/sitemap/products", "/api/v1/storefront/sitemap/categories"};
        jdbc.update("UPDATE master.tenants SET status = 'SUSPENDED' WHERE slug = 'acme'");
        for (String p : paths) {
            MvcResult r = anon(p, "acme");
            assertThat(r.getResponse().getStatus()).as(p).isEqualTo(423);
            assertThat(r.getResponse().getContentAsString()).as(p).doesNotContain("kept-" + tag);
        }
        jdbc.update("UPDATE master.tenants SET status = 'PROVISIONING' WHERE slug = 'acme'");
        for (String p : paths) {
            assertThat(anon(p, "acme").getResponse().getStatus()).as(p).isEqualTo(404);
        }
        jdbc.update("UPDATE master.tenants SET status = 'ACTIVE' WHERE slug = 'acme'");
        for (String p : paths) {
            // an unknown Origin is refused before any data (CORS 403, or the tenant filter's 404)
            MvcResult unknown = mvc.perform(get(p).header("Origin", "https://unknown-shop.test")).andReturn();
            assertThat(unknown.getResponse().getStatus()).as(p).isIn(403, 404);
            assertThat(unknown.getResponse().getContentAsString()).as(p).doesNotContain("kept-" + tag);
            assertThat(mvc.perform(get(p)).andReturn().getResponse().getStatus()).as(p + " with no tenant").isEqualTo(400);
        }
    }

    // ================================================================ caching headers

    @Test
    void responsesAreSharedCacheableOnlyWhenKeyedByOrigin() throws Exception {
        for (String p : new String[]{"/api/v1/storefront/seo", "/api/v1/storefront/sitemap/products",
                "/api/v1/storefront/sitemap/categories"}) {
            MvcResult byOrigin = mvc.perform(get(p).header("Origin", "https://" + ACME_DOMAIN)).andReturn();
            assertThat(byOrigin.getResponse().getHeader("Cache-Control")).as(p).startsWith("public");
            assertThat(byOrigin.getResponse().getHeader("Vary")).as(p).contains("Origin");
            MvcResult byHeader = anon(p, "acme");
            assertThat(byHeader.getResponse().getHeader("Cache-Control")).as(p).contains("no-store");
        }
    }

    // ================================================================ owner SEO fields (admin)

    @Test
    void theOwnerSetsStoreSeoText_storedCleanAndShownOnlyForTheirStore() throws Exception {
        MvcResult saved = mvc.perform(put("/api/v1/admin/store-seo").header("X-Tenant-ID", "acme").cookie(adminOf(acme))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"seoTitle\":\"  Acme\\u0000 Bakery\\n</script> \",\"seoDescription\":\"Bread & more\\u2028daily\"}"))
                .andReturn();
        JsonNode s = data(saved);
        assertThat(s.get("seoTitle").asText()).isEqualTo("Acme Bakery </script>");
        assertThat(s.get("seoDescription").asText()).isEqualTo("Bread & more daily");
        assertThat(jdbc.queryForObject("SELECT seo_title FROM tenant_acme.store_settings", String.class))
                .isEqualTo("Acme Bakery </script>");

        JsonNode read = data(mvc.perform(get("/api/v1/admin/store-seo").header("X-Tenant-ID", "acme").cookie(adminOf(acme)))
                .andReturn());
        assertThat(read.get("seoTitle").asText()).isEqualTo("Acme Bakery </script>");
        assertThat(data(anon("/api/v1/storefront/seo", "acme")).get("seoTitle").asText()).isEqualTo("Acme Bakery </script>");
        assertThat(data(anon("/api/v1/storefront/seo", "bravo")).get("seoTitle").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT seo_title FROM tenant_bravo.store_settings", String.class)).isNull();

        // blank clears
        JsonNode cleared = data(mvc.perform(put("/api/v1/admin/store-seo").header("X-Tenant-ID", "acme").cookie(adminOf(acme))
                .contentType(MediaType.APPLICATION_JSON).content("{\"seoTitle\":\"  \",\"seoDescription\":null}")).andReturn());
        assertThat(cleared.get("seoTitle").isNull()).isTrue();
        assertThat(cleared.get("seoDescription").isNull()).isTrue();
    }

    @Test
    void storeSeoTextOverTheLimitsIs400WithTheFieldNamed_andNothingIsSaved() throws Exception {
        String title = "t".repeat(SeoText.TITLE_MAX + 1);
        String desc = "d".repeat(SeoText.DESCRIPTION_MAX + 1);
        MvcResult r = mvc.perform(put("/api/v1/admin/store-seo").header("X-Tenant-ID", "acme").cookie(adminOf(acme))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("seoTitle", title, "seoDescription", desc)))).andReturn();
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(r).at("/data/seoTitle").isMissingNode()).isFalse();
        assertThat(body(r).at("/data/seoDescription").isMissingNode()).isFalse();
        assertThat(jdbc.queryForObject("SELECT seo_title FROM tenant_acme.store_settings", String.class)).isNull();

        // exactly at the limits is fine (a soft warning above 60 is the admin UI's job)
        MvcResult ok = mvc.perform(put("/api/v1/admin/store-seo").header("X-Tenant-ID", "acme").cookie(adminOf(acme))
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("seoTitle", "t".repeat(SeoText.TITLE_MAX),
                        "seoDescription", "d".repeat(SeoText.DESCRIPTION_MAX))))).andReturn();
        assertThat(ok.getResponse().getStatus()).as(ok.getResponse().getContentAsString()).isEqualTo(200);
    }

    @Test
    void storeSeoSettingsAreAdminOnly() throws Exception {
        MockHttpServletRequestBuilder anonPut = put("/api/v1/admin/store-seo").header("X-Tenant-ID", "acme")
                .contentType(MediaType.APPLICATION_JSON).content("{\"seoTitle\":\"x\"}");
        assertThat(mvc.perform(anonPut).andReturn().getResponse().getStatus()).isIn(401, 403);
        assertThat(mvc.perform(get("/api/v1/admin/store-seo").header("X-Tenant-ID", "acme")).andReturn().getResponse()
                .getStatus()).isIn(401, 403);
        Customer c = customer(acme, "seo-" + tag + "@example.test");
        assertThat(mvc.perform(as(put("/api/v1/admin/store-seo").contentType(MediaType.APPLICATION_JSON)
                .content("{\"seoTitle\":\"x\"}"), c)).andReturn().getResponse().getStatus()).isEqualTo(403);
        // acme's admin token on bravo's host is refused (tenant claim)
        assertThat(mvc.perform(put("/api/v1/admin/store-seo").header("X-Tenant-ID", "bravo").cookie(adminOf(acme))
                .contentType(MediaType.APPLICATION_JSON).content("{\"seoTitle\":\"x\"}")).andReturn().getResponse().getStatus())
                .isIn(401, 403);
        assertThat(jdbc.queryForObject("SELECT seo_title FROM tenant_bravo.store_settings", String.class)).isNull();
    }
}
