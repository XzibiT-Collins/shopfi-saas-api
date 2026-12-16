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
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

/**
 * SEO-01: per-product SEO title, meta description and image alt text (tenant V52), written through the admin
 * add-product / update multipart routes, validated and cleaned server-side, and served on the public product page
 * together with the other fields the storefront's structured data needs (brand, category slug, numeric price,
 * currency). Never a stock count, never the SKU. Rows use the name prefix "Qso" (family prefix QSO).
 */
class ProductSeoFieldsIntegrationTest extends AbstractCheckoutIntegrationTest {

    @Autowired CacheManager cacheManager;

    @BeforeEach
    @AfterEach
    void dropRows() {
        // rows of this class: name prefix "Qso" (the SKU and family code follow the backend's own generators)
        String mine = "SELECT id FROM tenant_acme.products WHERE sku LIKE 'QSO-%' OR name LIKE 'Qso %'";
        List<Long> families = jdbc.queryForList("SELECT DISTINCT family_id FROM tenant_acme.products WHERE family_id IS NOT NULL "
                + "AND id IN (" + mine + ")", Long.class);
        jdbc.update("UPDATE tenant_acme.product_families SET base_unit_id = NULL WHERE family_code LIKE 'QSO-%' "
                + "OR base_unit_id IN (" + mine + ")");
        jdbc.update("DELETE FROM tenant_acme.products WHERE id IN (" + mine + ")");
        for (Long f : families) jdbc.update("DELETE FROM tenant_acme.product_families WHERE id = ? "
                + "AND NOT EXISTS (SELECT 1 FROM tenant_acme.products p WHERE p.family_id = ?)", f, f);
        jdbc.update("DELETE FROM tenant_acme.product_families WHERE family_code LIKE 'QSO-%'");
        jdbc.update("UPDATE tenant_acme.products SET category_id = NULL WHERE category_id IN "
                + "(SELECT id FROM tenant_acme.categories WHERE slug = 'qso-category')");
        jdbc.update("DELETE FROM tenant_acme.categories WHERE slug = 'qso-category'");
        tenants.runAs(acme, () -> CatalogCaches.PUBLIC_CATALOG.forEach(n -> cacheManager.getCache(n).clear()));
    }

    private Cookie admin() {
        Map<String, Object> a = jdbc.queryForMap("SELECT id, email, full_name FROM tenant_acme.users WHERE email = ?", acme.adminEmail());
        return new Cookie("accessToken", tenants.runAs(acme, () -> jwtUtil.generateAccessToken((String) a.get("email"), "ADMIN",
                ((Number) a.get("id")).longValue(), (String) a.get("full_name"))));
    }

    private MockMultipartHttpServletRequestBuilder create() {
        return (MockMultipartHttpServletRequestBuilder) multipart("/api/v1/product/add-product")
                .param("productName", "Qso Loaf").param("brand", "Mama's").param("currency", "GHS")
                .param("sellingPrice", "45.5").param("costPrice", "30")
                .param("isNewProduct", "true").param("isActive", "false").param("isEnlisted", "false")
                .header("X-Tenant-ID", "acme").cookie(admin());
    }

    private MockMultipartHttpServletRequestBuilder update(long id) {
        return (MockMultipartHttpServletRequestBuilder) multipart(HttpMethod.PUT, "/api/v1/product/update/" + id)
                .param("productName", "Qso Loaf").param("currency", "GHS").param("sellingPrice", "45.5").param("costPrice", "30")
                .param("isActive", "false").param("isEnlisted", "false")
                .header("X-Tenant-ID", "acme").cookie(admin());
    }

    private MvcResult run(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b).andReturn();
    }

    private JsonNode ok(MvcResult r) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }

    private Map<String, Object> stored(long id) {
        return jdbc.queryForMap("SELECT seo_title, seo_description, image_alt FROM tenant_acme.products WHERE id = ?", id);
    }

    @Test
    void createStoresCleanSeoFields_andTheAdminDetailEchoesThem() throws Exception {
        JsonNode d = ok(run(create().param("seoTitle", " Sourdough\u0000 loaf\n</script> ")
                .param("seoDescription", "Baked daily & fresh").param("imageAlt", "A golden\tloaf")));
        long id = d.get("productId").asLong();
        assertThat(d.get("seoTitle").asText()).isEqualTo("Sourdough loaf </script>");
        assertThat(d.get("seoDescription").asText()).isEqualTo("Baked daily & fresh");
        assertThat(d.get("imageAlt").asText()).isEqualTo("A golden loaf");
        assertThat(stored(id)).containsEntry("seo_title", "Sourdough loaf </script>")
                .containsEntry("image_alt", "A golden loaf");
    }

    @Test
    void omittedSeoFieldsAreNull_andAnUpdateWithoutThemKeepsThem_whileBlankClears() throws Exception {
        long plain = ok(run(create())).get("productId").asLong();
        assertThat(stored(plain)).containsEntry("seo_title", null).containsEntry("seo_description", null)
                .containsEntry("image_alt", null);

        long id = ok(run(create().param("productName", "Qso Bun").param("seoTitle", "Bun").param("seoDescription", "Soft")
                .param("imageAlt", "A bun"))).get("productId").asLong();
        ok(run(update(id).param("productName", "Qso Bun")));
        assertThat(stored(id)).containsEntry("seo_title", "Bun").containsEntry("seo_description", "Soft")
                .containsEntry("image_alt", "A bun");

        ok(run(update(id).param("productName", "Qso Bun").param("seoTitle", "New bun").param("seoDescription", " ")
                .param("imageAlt", "")));
        assertThat(stored(id)).containsEntry("seo_title", "New bun").containsEntry("seo_description", null)
                .containsEntry("image_alt", null);
    }

    @Test
    void overLongSeoFieldsAre400WithTheFieldNamed_andNothingIsSaved() throws Exception {
        String[][] bad = {{"seoTitle", "t".repeat(SeoText.TITLE_MAX + 1)},
                {"seoDescription", "d".repeat(SeoText.DESCRIPTION_MAX + 1)}, {"imageAlt", "a".repeat(SeoText.ALT_MAX + 1)}};
        for (String[] f : bad) {
            MvcResult r = run(create().param(f[0], f[1]));
            assertThat(r.getResponse().getStatus()).as(f[0]).isEqualTo(400);
            assertThat(body(r).at("/data/" + f[0]).isMissingNode()).as(f[0] + " named").isFalse();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.products WHERE name LIKE 'Qso %'", Integer.class)).isZero();

        long id = ok(run(create())).get("productId").asLong();
        MvcResult r = run(update(id).param("seoTitle", "t".repeat(SeoText.TITLE_MAX + 1)));
        assertThat(r.getResponse().getStatus()).isEqualTo(400);
        assertThat(stored(id)).containsEntry("seo_title", null);
    }

    @Test
    void thePublicProductPageCarriesTheStructuredDataFields_butNoStockCount() throws Exception {
        long category = jdbc.queryForObject("INSERT INTO tenant_acme.categories (name, slug, description, created_at) "
                + "VALUES ('Qso Category', 'qso-category', 'd', now()) RETURNING id", Long.class);
        long id = ok(run(create().param("categoryId", String.valueOf(category)).param("seoTitle", "Best loaf")
                .param("seoDescription", "Fresh").param("imageAlt", "Loaf on a board"))).get("productId").asLong();
        // listed without the image upload path (image rules are covered elsewhere): a stored URL and the two flags
        jdbc.update("UPDATE tenant_acme.products SET is_active = true, is_enlisted = true, stock_quantity = 7, "
                + "image_url = 'https://res.cloudinary.com/demo/image/upload/x.jpg' WHERE id = ?", id);
        String slug = jdbc.queryForObject("SELECT slug FROM tenant_acme.products WHERE id = ?", String.class, id);
        String sku = jdbc.queryForObject("SELECT sku FROM tenant_acme.products WHERE id = ?", String.class, id);

        MvcResult r = run(get("/api/v1/product/" + slug).header("X-Tenant-ID", "acme"));
        JsonNode d = ok(r);
        assertThat(d.get("seoTitle").asText()).isEqualTo("Best loaf");
        assertThat(d.get("seoDescription").asText()).isEqualTo("Fresh");
        assertThat(d.get("imageAlt").asText()).isEqualTo("Loaf on a board");
        assertThat(d.get("brand").asText()).isEqualTo("Mama's");
        assertThat(d.has("sku")).as("the SKU stays hidden (SEC-03b)").isFalse();
        assertThat(r.getResponse().getContentAsString()).doesNotContain(sku);
        assertThat(d.get("categorySlug").asText()).isEqualTo("qso-category");
        assertThat(d.get("priceAmount").decimalValue()).isEqualByComparingTo("45.50");
        assertThat(d.get("currency").asText()).isEqualTo("GHS");
        assertThat(d.get("isOutOfStock").asBoolean()).isFalse();
        String raw = r.getResponse().getContentAsString();
        for (String hidden : List.of("stockQuantity", "costPrice", "soldCount", "lowStockThreshold", "isActive", "isEnlisted")) {
            assertThat(raw).as(hidden).doesNotContain("\"" + hidden + "\"");
        }
    }

    @Test
    void migrationV52AddsNullableColumnsToEveryTenantSchema() {
        for (String schema : List.of("tenant_acme", "tenant_bravo")) {
            List<Map<String, Object>> cols = jdbc.queryForList("SELECT table_name, column_name, is_nullable, data_type, "
                    + "character_maximum_length FROM information_schema.columns WHERE table_schema = ? AND "
                    + "((table_name = 'products' AND column_name IN ('seo_title','seo_description','image_alt')) OR "
                    + "(table_name = 'store_settings' AND column_name IN ('seo_title','seo_description'))) "
                    + "ORDER BY table_name, column_name", schema);
            assertThat(cols).as(schema).hasSize(5);
            for (Map<String, Object> c : cols) {
                assertThat(c.get("is_nullable")).as(schema + "." + c.get("column_name")).isEqualTo("YES");
                assertThat(c.get("data_type")).isEqualTo("character varying");
                int max = ((Number) c.get("character_maximum_length")).intValue();
                switch ((String) c.get("column_name")) {
                    case "seo_title" -> assertThat(max).isEqualTo(SeoText.TITLE_MAX);
                    case "seo_description" -> assertThat(max).isEqualTo(SeoText.DESCRIPTION_MAX);
                    default -> assertThat(max).isEqualTo(SeoText.ALT_MAX);
                }
            }
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".flyway_schema_history WHERE version = '52' "
                    + "AND success", Integer.class)).as(schema).isEqualTo(1);
            // the singleton settings row survives with no SEO text (existing stores fall back to name + tagline)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + schema + ".store_settings", Integer.class)).isEqualTo(1);
        }
    }
}
