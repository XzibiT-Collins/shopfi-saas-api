package com.app.catalog.media;

import com.app.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * MEDIA-01 owner item 9 on the real filter chain + PostgreSQL: up to 4 additional images per product (409 GALLERY_FULL
 * on the 5th, also under concurrent adds), replace, reorder, remove with renumbering, the images on the admin detail and
 * the public product page (listing rows keep only the main image), storage clean-up after commit (replace, remove,
 * product delete), validation, authorization and tenant isolation. Product rows are truncated by the base class.
 */
class ProductGalleryIntegrationTest extends AbstractMediaIntegrationTest {

    static final String DESK = "desk-gallery01@acme.test";
    static final String CUSTOMER = "cust-gallery01@acme.test";

    @AfterEach
    void dropUsers() {
        jdbc.update("DELETE FROM tenant_acme.users WHERE email IN (?, ?)", DESK, CUSTOMER);
    }

    private String base(long productId) {
        return "/api/v1/product/admin/" + productId + "/images";
    }

    private MockMultipartHttpServletRequestBuilder add(long productId, MockMultipartFile file) {
        MockMultipartHttpServletRequestBuilder b = multipart(base(productId));
        if (file != null) {
            b.file(file);
        }
        return b;
    }

    private MvcResult addAs(TestTenant t, Cookie who, long productId, String alt) throws Exception {
        MockMultipartHttpServletRequestBuilder b = add(productId, png("image"));
        if (alt != null) {
            b.param("imageAlt", alt);
        }
        return run(b, t, who);
    }

    private MockMultipartHttpServletRequestBuilder replace(long productId, long imageId) {
        return (MockMultipartHttpServletRequestBuilder) multipart(HttpMethod.PUT, base(productId) + "/" + imageId);
    }

    private MvcResult reorder(long productId, List<Long> ids) throws Exception {
        return run(put(base(productId) + "/order").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("imageIds", ids))), acme, admin(acme));
    }

    private List<Long> ids(JsonNode list) {
        List<Long> out = new ArrayList<>();
        list.forEach(n -> out.add(n.get("imageId").asLong()));
        return out;
    }

    private List<String> rows(TestTenant t, long productId) {
        return jdbc.queryForList("SELECT position || ':' || id || ':' || coalesce(alt, '-') FROM " + t.schemaName()
                + ".product_images WHERE product_id = ? ORDER BY position", String.class, productId);
    }

    private String slug(long productId) {
        return jdbc.queryForObject("SELECT slug FROM tenant_acme.products WHERE id = ?", String.class, productId);
    }

    // ------------------------------------------------------------------ add / limit

    @Test
    void addUpToFour_inOrder_theFifthIs409_andUploadsNothing() throws Exception {
        long p = product(acme, "Qgl Lamp", "20.00", 3);
        MvcResult first = addAs(acme, admin(acme), p, "  Lamp from the side ");
        example("gallery-add-first", first);
        JsonNode one = ok(first);
        assertThat(one).hasSize(1);
        assertThat(one.get(0).get("position").asInt()).isEqualTo(1);
        assertThat(one.get(0).get("alt").asText()).isEqualTo("Lamp from the side");
        assertThat(one.get(0).get("url").asText()).startsWith("https://img.test/");
        assertThat(one.get(0).toString()).doesNotContain("images/m"); // the storage key never leaves the server

        ok(addAs(acme, admin(acme), p, null));
        ok(addAs(acme, admin(acme), p, null));
        MvcResult fourth = addAs(acme, admin(acme), p, "Back");
        example("gallery-add-fourth", fourth);
        JsonNode four = ok(fourth);
        assertThat(four).hasSize(4);
        assertThat(four.findValuesAsText("position")).containsExactly("1", "2", "3", "4");
        assertThat(four.get(1).get("alt").isNull()).isTrue();

        MvcResult fifth = addAs(acme, admin(acme), p, null);
        example("gallery-add-fifth", fifth);
        assertError(fifth, 409, "GALLERY_FULL");
        assertThat(body(fifth).at("/data/max").asInt()).isEqualTo(4);
        assertThat(stored).hasSize(4);
        assertThat(rows(acme, p)).hasSize(4);
    }

    @Test
    void concurrentAddsNeverGoPastFour() throws Exception {
        long p = product(acme, "Qgl Race", "20.00", 3);
        ok(addAs(acme, admin(acme), p, null));
        ok(addAs(acme, admin(acme), p, null));
        Cookie a = admin(acme);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                calls.add(() -> status(addAs(acme, a, p, null)));
            }
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : pool.invokeAll(calls, 60, TimeUnit.SECONDS)) {
                statuses.add(f.get());
            }
            assertThat(statuses).containsOnly(200, 409);
            assertThat(statuses.stream().filter(s -> s == 200).count()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
        assertThat(rows(acme, p)).hasSize(4);
        // every upload of a refused add was deleted again (or never made: the pre-check refuses before uploading)
        assertThat(stored.size() - deleted.size()).isEqualTo(4);
    }

    @Test
    void validation_noFile400_notAnImage400_tooBig413_altTooLong400_unknownProduct404() throws Exception {
        long p = product(acme, "Qgl Check", "20.00", 3);
        assertError(run(add(p, null), acme, admin(acme)), 400, null);
        MvcResult svg = run(add(p, new MockMultipartFile("image", "x.jpg", "image/jpeg", "<svg/>".getBytes())), acme, admin(acme));
        assertError(svg, 400, null);
        assertThat(body(svg).get("description").asText()).isEqualTo("Product image must be a PNG, JPEG or WebP image");
        byte[] big = new byte[5 * 1024 * 1024 + 1];
        System.arraycopy(PNG, 0, big, 0, PNG.length);
        assertError(run(add(p, new MockMultipartFile("image", "b.png", "image/png", big)), acme, admin(acme)), 413, null);
        assertError(addAs(acme, admin(acme), p, "a".repeat(151)), 400, null);
        assertError(addAs(acme, admin(acme), 987654321L, null), 404, null);
        assertThat(stored).isEmpty();
        assertThat(rows(acme, p)).isEmpty();
    }

    // ------------------------------------------------------------------ read side

    @Test
    void adminAndPublicDetailsCarryTheOrderedImages_listingsDoNot() throws Exception {
        long p = product(acme, "Qgl Vase", "20.00", 3);
        jdbc.update("UPDATE tenant_acme.products SET image_url = 'https://img.test/main.png', image_alt = 'Main vase' WHERE id = ?", p);
        MvcResult empty = run(get("/api/v1/product/" + slug(p)), acme, null);
        assertThat(ok(empty).get("images")).isEmpty(); // [] before any image, never null
        ok(addAs(acme, admin(acme), p, "Vase top"));
        List<Long> order = ids(ok(addAs(acme, admin(acme), p, null)));

        MvcResult pub = run(get("/api/v1/product/" + slug(p)), acme, null);
        example("product-detail-public", pub);
        JsonNode page = ok(pub);
        assertThat(page.get("productImageUrl").asText()).isEqualTo("https://img.test/main.png");
        assertThat(page.get("imageAlt").asText()).isEqualTo("Main vase");
        assertThat(ids(page.get("images"))).containsExactlyElementsOf(order);
        assertThat(page.get("images").get(0).get("alt").asText()).isEqualTo("Vase top");

        MvcResult adm = run(get("/api/v1/product/main/" + p), acme, admin(acme));
        example("product-detail-admin", adm);
        assertThat(ids(ok(adm).get("images"))).containsExactlyElementsOf(order);

        for (String path : List.of("/api/v1/product/listing", "/api/v1/product/search?searchTerm=Qgl", "/api/v1/product/featured",
                "/api/v1/product/by-ids?ids=" + p)) {
            MvcResult r = run(get(path), acme, null);
            assertThat(status(r)).as(path).isEqualTo(200);
            assertThat(r.getResponse().getContentAsString()).as(path).doesNotContain("\"images\"");
        }
        MvcResult adminList = run(get("/api/v1/product/admin/listing"), acme, admin(acme));
        assertThat(adminList.getResponse().getContentAsString()).doesNotContain("\"images\"");
    }

    @Test
    void aGalleryChangeIsVisibleOnTheCachedPublicPageAtOnce() throws Exception {
        long p = product(acme, "Qgl Cache", "20.00", 3);
        assertThat(ok(run(get("/api/v1/product/" + slug(p)), acme, null)).get("images")).isEmpty(); // now cached
        ok(addAs(acme, admin(acme), p, null));
        assertThat(ok(run(get("/api/v1/product/" + slug(p)), acme, null)).get("images")).hasSize(1);
    }

    // ------------------------------------------------------------------ replace / reorder / remove

    @Test
    void replaceFileAndAlt_keepsThePosition_andDeletesTheOldFileAfterCommit() throws Exception {
        long p = product(acme, "Qgl Chair", "20.00", 3);
        ok(addAs(acme, admin(acme), p, null));
        long second = ids(ok(addAs(acme, admin(acme), p, "old alt"))).get(1);
        String oldKey = stored.get(1);

        // alt only: no upload, no deletion
        JsonNode altOnly = ok(run(replace(p, second).param("imageAlt", "Chair legs"), acme, admin(acme)));
        assertThat(altOnly.get(1).get("alt").asText()).isEqualTo("Chair legs");
        assertThat(stored).hasSize(2);

        // new file without alt: replaced in place, alt cleared, old file deleted
        MvcResult r = run(replace(p, second).file(jpeg("image")), acme, admin(acme));
        example("gallery-replace", r);
        JsonNode after = ok(r);
        assertThat(after.get(1).get("imageId").asLong()).isEqualTo(second);
        assertThat(after.get(1).get("position").asInt()).isEqualTo(2);
        assertThat(after.get(1).get("alt").isNull()).isTrue();
        assertThat(after.get(1).get("url").asText()).endsWith(stored.get(2).substring("images/".length()) + ".png");
        assertThat(deleted).containsExactly(oldKey);

        assertError(run(replace(p, second), acme, admin(acme)), 400, null); // neither file nor alt
        assertError(run(replace(p, 987654321L).param("imageAlt", "x"), acme, admin(acme)), 404, "PRODUCT_IMAGE_NOT_FOUND");
    }

    @Test
    void reorderTakesAFullPermutation_elseINVALID_IMAGE_ORDER() throws Exception {
        long p = product(acme, "Qgl Table", "20.00", 3);
        ok(addAs(acme, admin(acme), p, "a"));
        ok(addAs(acme, admin(acme), p, "b"));
        List<Long> ids = ids(ok(addAs(acme, admin(acme), p, "c")));

        MvcResult r = reorder(p, List.of(ids.get(2), ids.get(0), ids.get(1)));
        example("gallery-reorder", r);
        assertThat(ids(ok(r))).containsExactly(ids.get(2), ids.get(0), ids.get(1));
        assertThat(rows(acme, p)).containsExactly("1:" + ids.get(2) + ":c", "2:" + ids.get(0) + ":a", "3:" + ids.get(1) + ":b");

        for (List<Long> bad : List.of(List.of(ids.get(0), ids.get(1)), List.of(ids.get(0), ids.get(0), ids.get(1)),
                List.of(ids.get(0), ids.get(1), 987654321L), List.<Long>of())) {
            MvcResult b = reorder(p, bad);
            assertError(b, 400, "INVALID_IMAGE_ORDER");
        }
        assertThat(rows(acme, p)).containsExactly("1:" + ids.get(2) + ":c", "2:" + ids.get(0) + ":a", "3:" + ids.get(1) + ":b");
    }

    @Test
    void removeRenumbers_deletesTheFile_andMakesRoomForAnotherImage() throws Exception {
        long p = product(acme, "Qgl Shelf", "20.00", 3);
        for (int i = 0; i < 4; i++) {
            ok(addAs(acme, admin(acme), p, "n" + i));
        }
        List<Long> ids = ids(ok(run(get("/api/v1/product/main/" + p), acme, admin(acme))).get("images"));
        MvcResult r = run(delete(base(p) + "/" + ids.get(1)), acme, admin(acme));
        example("gallery-delete", r);
        JsonNode left = ok(r);
        assertThat(ids(left)).containsExactly(ids.get(0), ids.get(2), ids.get(3));
        assertThat(left.findValuesAsText("position")).containsExactly("1", "2", "3");
        assertThat(deleted).containsExactly(stored.get(1));
        assertThat(ok(addAs(acme, admin(acme), p, null))).hasSize(4);
        assertError(run(delete(base(p) + "/" + ids.get(1)), acme, admin(acme)), 404, "PRODUCT_IMAGE_NOT_FOUND");
    }

    @Test
    void deletingTheProductDeletesItsRowsAndFiles() throws Exception {
        long p = product(acme, "Qgl Gone", "20.00", 3);
        ok(addAs(acme, admin(acme), p, null));
        ok(addAs(acme, admin(acme), p, null));
        assertThat(status(run(delete("/api/v1/product/delete/" + p), acme, admin(acme)))).isEqualTo(204);
        assertThat(rows(acme, p)).isEmpty();
        assertThat(deleted).containsExactlyInAnyOrderElementsOf(stored);
    }

    // ------------------------------------------------------------------ authorization / isolation

    @Test
    void onlyTheStoresAdminMayChangeTheGallery() throws Exception {
        long p = product(acme, "Qgl Guard", "20.00", 3);
        long img = ids(ok(addAs(acme, admin(acme), p, null))).get(0);
        stored.clear();
        Cookie desk = frontDesk(acme, DESK, "PRODUCT_VIEW_ADMIN_CATALOG");
        Customer c = customer(acme, CUSTOMER);
        Cookie cust = new Cookie("accessToken", c.token());
        for (Cookie who : new Cookie[]{null, desk, cust}) {
            int expected = who == null ? 401 : 403;
            assertThat(status(addAs(acme, who, p, null))).isEqualTo(expected);
            assertThat(status(run(replace(p, img).param("imageAlt", "x"), acme, who))).isEqualTo(expected);
            assertThat(status(run(delete(base(p) + "/" + img), acme, who))).isEqualTo(expected);
            assertThat(status(run(put(base(p) + "/order").contentType(MediaType.APPLICATION_JSON)
                    .content("{\"imageIds\":[" + img + "]}"), acme, who))).isEqualTo(expected);
        }
        assertThat(stored).isEmpty();
        assertThat(rows(acme, p)).hasSize(1);
        // a front-desk account with the catalog permission still READS the images on the admin detail
        assertThat(ok(run(get("/api/v1/product/main/" + p), acme, desk)).get("images")).hasSize(1);
    }

    @Test
    void anImageIdOfAnotherProductOrStoreIs404() throws Exception {
        long p = product(acme, "Qgl Mine", "20.00", 3);
        long other = product(acme, "Qgl Other", "20.00", 3);
        long img = ids(ok(addAs(acme, admin(acme), p, "mine"))).get(0);
        // the image id with another product of the same store
        assertError(run(replace(other, img).param("imageAlt", "stolen"), acme, admin(acme)), 404, "PRODUCT_IMAGE_NOT_FOUND");
        assertError(run(delete(base(other) + "/" + img), acme, admin(acme)), 404, "PRODUCT_IMAGE_NOT_FOUND");

        // bravo's admin, with a bravo product, sends acme's image id: looked up in bravo's schema only
        long bp = product(bravo, "Qgl Bravo", "20.00", 3);
        assertError(run(replace(bp, img).param("imageAlt", "stolen"), bravo, admin(bravo)), 404, "PRODUCT_IMAGE_NOT_FOUND");
        assertError(run(delete(base(bp) + "/" + img), bravo, admin(bravo)), 404, "PRODUCT_IMAGE_NOT_FOUND");
        // and an add on bravo's product lands in bravo's schema only
        ok(addAs(bravo, admin(bravo), bp, null));
        assertThat(rows(bravo, bp)).hasSize(1);
        assertThat(rows(acme, p)).containsExactly("1:" + img + ":mine");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.product_images", Integer.class)).isEqualTo(1);
    }
}
