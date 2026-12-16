package com.app.catalog.media;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * MEDIA-01 owner item 1 on the real filter chain + PostgreSQL: category names stored as entered, unique per store
 * case-insensitively (pre-check and the V54 unique index), JSON still accepted, multipart with one optional image
 * (validation, replace, alt rules, remove, storage clean-up after commit only), the image on the admin AND the public
 * category responses, tenant isolation. Categories of this class are named "Qmc..." and removed after every test.
 */
class CategoryMediaIntegrationTest extends AbstractMediaIntegrationTest {

    @AfterEach
    void dropCategories() {
        for (String s : new String[]{"tenant_acme", "tenant_bravo"}) {
            jdbc.update("UPDATE " + s + ".products SET category_id = NULL WHERE category_id IN (SELECT id FROM " + s
                    + ".categories WHERE name ILIKE 'qmc%')");
            jdbc.update("DELETE FROM " + s + ".categories WHERE name ILIKE 'qmc%'");
        }
    }

    private MockMultipartHttpServletRequestBuilder createForm(String name) {
        return (MockMultipartHttpServletRequestBuilder) multipart("/api/v1/category/add-category")
                .param("categoryName", name).param("description", "Qmc fixture");
    }

    private MockMultipartHttpServletRequestBuilder updateForm(long id, String name) {
        return (MockMultipartHttpServletRequestBuilder) multipart(HttpMethod.PUT, "/api/v1/category/update/" + id)
                .param("categoryName", name).param("description", "Qmc fixture");
    }

    private MvcResult createJson(String name) throws Exception {
        return run(post("/api/v1/category/add-category").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("categoryName", name, "description", "Qmc fixture"))), acme, admin(acme));
    }

    private Map<String, Object> row(long id) {
        return jdbc.queryForMap("SELECT name, slug, image_url, image_public_id, image_alt FROM tenant_acme.categories WHERE id = ?", id);
    }

    private JsonNode publicCategory(long id) throws Exception {
        for (JsonNode c : ok(run(get("/api/v1/category/all"), acme, null))) {
            if (c.get("categoryId").asLong() == id) {
                return c;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ names

    @Test
    void namesAreStoredAsEntered_trimmedAndCollapsed_notUpperCased() throws Exception {
        MvcResult r = createJson("  Qmc   Men's  Shoes ");
        example("category-create-json", r);
        JsonNode d = ok(r);
        assertThat(d.get("categoryName").asText()).isEqualTo("Qmc Men's Shoes");
        assertThat(d.get("slug").asText()).isEqualTo("qmc-men-s-shoes");
        assertThat(d.has("imageUrl")).isTrue();
        assertThat(d.get("imageUrl").isNull()).isTrue();
        assertThat(d.get("imageAlt").isNull()).isTrue();
        assertThat(row(d.get("categoryId").asLong())).containsEntry("name", "Qmc Men's Shoes");
        assertThat(stored).isEmpty();
    }

    @Test
    void uniquenessIsCaseInsensitive_onCreateAndOnRename_withACleanCode() throws Exception {
        long shoes = ok(createJson("Qmc Shoes")).get("categoryId").asLong();
        MvcResult dup = createJson("QMC SHOES");
        example("category-create-duplicate", dup);
        assertError(dup, 409, "CATEGORY_NAME_TAKEN");
        assertThat(body(dup).get("description").asText()).isEqualTo("A category with this name already exists.");
        assertError(run(createForm(" qmc   shoes ").file(png("image")), acme, admin(acme)), 409, "CATEGORY_NAME_TAKEN");
        assertThat(stored).as("a refused create uploads nothing").isEmpty();

        long bags = ok(createJson("Qmc Bags")).get("categoryId").asLong();
        assertError(run(put("/api/v1/category/update/" + bags).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("categoryName", "qmc SHOES", "description", "x"))), acme, admin(acme)),
                409, "CATEGORY_NAME_TAKEN");
        assertThat(row(bags)).containsEntry("name", "Qmc Bags");

        // its own name in another case is a rename, not a conflict
        JsonNode renamed = ok(run(put("/api/v1/category/update/" + shoes).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("categoryName", "QMC Shoes", "description", "x"))), acme, admin(acme)));
        assertThat(renamed.get("categoryName").asText()).isEqualTo("QMC Shoes");

        // the same name in another store is fine (tenant isolation)
        assertThat(status(run(post("/api/v1/category/add-category").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("categoryName", "Qmc Shoes", "description", "b"))), bravo, admin(bravo))))
                .isEqualTo(200);
    }

    @Test
    void theV54IndexRefusesACaseOnlyDuplicateEvenWithoutTheServiceCheck() {
        jdbc.update("INSERT INTO tenant_acme.categories (name, slug, description, created_at) VALUES ('Qmc Index', 'qmc-index-1', 'd', now())");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO tenant_acme.categories (name, slug, description, created_at) VALUES ('QMC INDEX', 'qmc-index-2', 'd', now())"))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class)
                .hasMessageContaining("uq_categories_name_lower");
    }

    @Test
    void tooLongOrBlankNamesAre400() throws Exception {
        assertError(createJson("Qmc " + "x".repeat(252)), 400, null);
        assertError(run(createForm("   "), acme, admin(acme)), 400, null);
    }

    // ------------------------------------------------------------------ image

    @Test
    void multipartCreateWithImage_showsItOnAdminAndPublicResponses() throws Exception {
        MvcResult r = run(createForm("Qmc Watches").file(png("image")).param("imageAlt", " Gold \n watch "), acme, admin(acme));
        example("category-create-multipart", r);
        JsonNode d = ok(r);
        long id = d.get("categoryId").asLong();
        assertThat(d.get("imageUrl").asText()).isEqualTo("https://img.test/" + stored.get(0).substring("images/".length()) + ".png");
        assertThat(d.get("imageAlt").asText()).isEqualTo("Gold watch");
        assertThat(row(id)).containsEntry("image_public_id", stored.get(0));

        MvcResult adminRead = run(get("/api/v1/category/" + id), acme, admin(acme));
        example("category-get-admin", adminRead);
        assertThat(ok(adminRead).get("imageUrl").asText()).isEqualTo(d.get("imageUrl").asText());
        JsonNode pub = publicCategory(id);
        assertThat(pub).isNotNull();
        assertThat(pub.get("imageUrl").asText()).isEqualTo(d.get("imageUrl").asText());
        assertThat(pub.get("imageAlt").asText()).isEqualTo("Gold watch");
        assertThat(pub.toString()).doesNotContain("images/m").doesNotContain("publicId");
        MvcResult all = run(get("/api/v1/category/all"), acme, null);
        example("category-all-public", all);
    }

    @Test
    void replaceKeepsOrSetsAlt_andDeletesTheOldFileAfterCommit() throws Exception {
        long id = ok(run(createForm("Qmc Rings").file(png("image")).param("imageAlt", "old ring"), acme, admin(acme)))
                .get("categoryId").asLong();
        String first = stored.get(0);

        // alt only (JSON): absent keeps, value replaces
        ok(run(put("/api/v1/category/update/" + id).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("categoryName", "Qmc Rings", "description", "Qmc fixture"))), acme, admin(acme)));
        assertThat(row(id)).containsEntry("image_alt", "old ring");

        // a new file without alt: replaced, alt cleared, old file deleted once the change committed
        MvcResult r = run(updateForm(id, "Qmc Rings").file(jpeg("image")), acme, admin(acme));
        example("category-update-replace-image", r);
        JsonNode d = ok(r);
        assertThat(d.get("imageAlt").isNull()).isTrue();
        assertThat(row(id)).containsEntry("image_public_id", stored.get(1));
        assertThat(deleted).containsExactly(first);

        // alt only (multipart)
        assertThat(ok(run(updateForm(id, "Qmc Rings").param("imageAlt", "new ring"), acme, admin(acme))).get("imageAlt").asText())
                .isEqualTo("new ring");
        // blank clears
        assertThat(ok(run(updateForm(id, "Qmc Rings").param("imageAlt", "  "), acme, admin(acme))).get("imageAlt").isNull()).isTrue();
        assertThat(deleted).hasSize(1);
    }

    @Test
    void removeImage_clearsIt_andDeletesTheFile_andBothTogetherIs400() throws Exception {
        long id = ok(run(createForm("Qmc Hats").file(png("image")), acme, admin(acme))).get("categoryId").asLong();
        String key = stored.get(0);

        assertError(run(updateForm(id, "Qmc Hats").file(png("image")).param("removeImage", "true"), acme, admin(acme)), 400, null);
        assertThat(stored).hasSize(1);

        MvcResult r = run(put("/api/v1/category/update/" + id).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("categoryName", "Qmc Hats", "description", "Qmc fixture", "removeImage", true))),
                acme, admin(acme));
        example("category-update-remove-image", r);
        JsonNode d = ok(r);
        assertThat(d.get("imageUrl").isNull()).isTrue();
        assertThat(row(id)).containsEntry("image_url", null).containsEntry("image_public_id", null);
        assertThat(deleted).containsExactly(key);
    }

    @Test
    void notAnImageIs400_over5MbIs413_andNothingIsStoredOrSaved() throws Exception {
        MvcResult svg = run(createForm("Qmc Bad").file(new MockMultipartFile("image", "x.png", "image/png",
                "<svg xmlns='http://www.w3.org/2000/svg'/>".getBytes())), acme, admin(acme));
        example("category-image-not-an-image", svg);
        assertError(svg, 400, null);
        assertThat(body(svg).get("description").asText()).isEqualTo("Category image must be a PNG, JPEG or WebP image");

        byte[] big = new byte[5 * 1024 * 1024 + 1];
        System.arraycopy(PNG, 0, big, 0, PNG.length);
        MvcResult tooBig = run(createForm("Qmc Big").file(new MockMultipartFile("image", "b.png", "image/png", big)), acme, admin(acme));
        assertError(tooBig, 413, null);
        assertThat(body(tooBig).get("description").asText()).isEqualTo("Category image must be at most 5 MB");
        assertThat(stored).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.categories WHERE name ILIKE 'qmc b%'", Integer.class)).isZero();
    }

    @Test
    void storageDownIs502_andNothingIsSaved() throws Exception {
        org.mockito.Mockito.when(storage.store(org.mockito.ArgumentMatchers.any())).thenThrow(new com.app.exception.ApiCodeException(
                org.springframework.http.HttpStatus.BAD_GATEWAY, "IMAGE_UPLOAD_FAILED", "Image storage is unavailable; nothing was saved"));
        assertError(run(createForm("Qmc Down").file(png("image")), acme, admin(acme)), 502, "IMAGE_UPLOAD_FAILED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.categories WHERE name = 'Qmc Down'", Integer.class)).isZero();
    }

    @Test
    void deletingACategoryDeletesItsImage_butAFailedDeleteKeepsIt() throws Exception {
        long id = ok(run(createForm("Qmc Gone").file(png("image")), acme, admin(acme))).get("categoryId").asLong();
        long held = ok(run(createForm("Qmc Held").file(png("image")), acme, admin(acme))).get("categoryId").asLong();
        long p = product(acme, "Qmc Product", "5.00", 1);
        jdbc.update("UPDATE tenant_acme.products SET category_id = ? WHERE id = ?", held, p);

        assertThat(status(run(delete("/api/v1/category/delete/" + held), acme, admin(acme)))).isEqualTo(409);
        assertThat(deleted).as("a rolled-back delete keeps the file").isEmpty();

        assertThat(status(run(delete("/api/v1/category/delete/" + id), acme, admin(acme)))).isEqualTo(204);
        assertThat(deleted).containsExactly(stored.get(0));
    }

    @Test
    void writesAreAdminOnly_andABravoAdminCannotTouchAnAcmeCategory() throws Exception {
        long id = ok(run(createForm("Qmc Locked").file(png("image")), acme, admin(acme))).get("categoryId").asLong();
        stored.clear();
        assertThat(status(run(createForm("Qmc Anon").file(png("image")), acme, null))).isEqualTo(401);
        assertThat(status(run(updateForm(id, "Qmc Desk").file(png("image")), acme, frontDesk(acme, "desk-media01@acme.test",
                "PRODUCT_VIEW_ADMIN_CATALOG")))).isEqualTo(403);
        assertThat(stored).isEmpty();
        // bravo's admin sends the acme id: it is looked up in bravo's schema only (404 unless bravo happens to have a
        // row with that id, which is then bravo's own row); the acme row never changes
        boolean bravoHasId = jdbc.queryForObject("SELECT count(*) FROM tenant_bravo.categories WHERE id = ?", Integer.class, id) > 0;
        if (!bravoHasId) {
            assertThat(status(run(updateForm(id, "Qmc Bravo").file(png("image")), bravo, admin(bravo)))).isEqualTo(404);
            assertThat(stored).isEmpty();
        }
        assertThat(row(id)).containsEntry("name", "Qmc Locked");
        assertThat(row(id).get("image_url")).isNotNull();
        jdbc.update("DELETE FROM tenant_acme.users WHERE email = 'desk-media01@acme.test'");
    }
}
