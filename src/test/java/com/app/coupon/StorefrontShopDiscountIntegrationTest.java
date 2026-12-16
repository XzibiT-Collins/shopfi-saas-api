package com.app.coupon;

import com.app.checkout.AbstractCheckoutIntegrationTest;
import com.app.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;

/**
 * MEDIA-01 owner item 10 on the real filter chain + PostgreSQL: GET /api/v1/storefront/shop-discount is public and
 * answers only the discount in force right now (the one prices use) with shopper-safe fields, null when none; the admin
 * routes stay ADMIN only; each store sees only its own discount; cache headers follow the storefront rule.
 */
class StorefrontShopDiscountIntegrationTest extends AbstractCheckoutIntegrationTest {

    static final String URL = "/api/v1/storefront/shop-discount";

    @AfterEach
    void dropDiscounts() {
        jdbc.update("DELETE FROM tenant_acme.shop_wide_discounts");
        jdbc.update("DELETE FROM tenant_bravo.shop_wide_discounts");
    }

    private void discount(TestTenant t, String label, String pct, String start, String end, boolean active) {
        jdbc.update("INSERT INTO " + t.schemaName() + ".shop_wide_discounts (label, discount_percentage, start_at, end_at, is_active, created_at) "
                + "VALUES (?, ?::numeric, now() + ?::interval, now() + ?::interval, ?, now())", label, pct, start, end, active);
    }

    private MvcResult anon(TestTenant t) throws Exception {
        return mvc.perform(get(URL).header("X-Tenant-ID", t.slug())).andReturn();
    }

    private JsonNode data(MvcResult r) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }

    @Test
    void noDiscountIsDataNull() throws Exception {
        MvcResult r = anon(acme);
        System.out.println("MEDIA01-EXAMPLE storefront-shop-discount-none " + r.getResponse().getStatus() + " " + r.getResponse().getContentAsString());
        JsonNode d = data(r);
        assertThat(d.isNull()).isTrue();
        assertThat(body(r).has("data")).isTrue();
    }

    @Test
    void anonymousGetsTheDiscountInForce_withOnlyShopperSafeFields() throws Exception {
        discount(acme, "Christmas sale", "15.00", "-1 day", "+6 days", true);
        MvcResult r = anon(acme);
        System.out.println("MEDIA01-EXAMPLE storefront-shop-discount-active " + r.getResponse().getStatus() + " " + r.getResponse().getContentAsString());
        JsonNode d = data(r);
        assertThat(d.get("label").asText()).isEqualTo("Christmas sale");
        assertThat(d.get("discountPercentage").decimalValue()).isEqualByComparingTo("15.00");
        assertThat(d.get("startAt").asText()).endsWith("Z");
        assertThat(d.get("endAt").asText()).endsWith("Z");
        List<String> keys = new java.util.ArrayList<>();
        for (Iterator<String> it = d.fieldNames(); it.hasNext(); ) {
            keys.add(it.next());
        }
        assertThat(keys).containsExactlyInAnyOrder("label", "discountPercentage", "startAt", "endAt");
        assertThat(mvc.perform(head(URL).header("X-Tenant-ID", "acme")).andReturn().getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void scheduledExpiredAndSwitchedOffDiscountsAreNotShown() throws Exception {
        discount(acme, "Later", "10", "+1 day", "+3 days", true);
        discount(acme, "Over", "10", "-5 days", "-1 day", true);
        discount(acme, "Ended", "10", "-1 day", "+3 days", false);
        assertThat(data(anon(acme)).isNull()).isTrue();
    }

    @Test
    void eachStoreSeesOnlyItsOwnDiscount() throws Exception {
        discount(acme, "Acme only", "20", "-1 hour", "+1 day", true);
        assertThat(data(anon(acme)).get("label").asText()).isEqualTo("Acme only");
        assertThat(data(anon(bravo)).isNull()).isTrue();
    }

    @Test
    void cacheHeadersFollowTheStorefrontRule() throws Exception {
        MvcResult unkeyed = anon(acme);
        assertThat(unkeyed.getResponse().getHeader("Cache-Control")).isEqualTo("private, no-store");
        MvcResult keyed = mvc.perform(get(URL).header("Origin", "https://" + ACME_DOMAIN)).andReturn();
        assertThat(keyed.getResponse().getStatus()).as(keyed.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(keyed.getResponse().getHeader("Cache-Control")).isEqualTo("public, max-age=60, s-maxage=60");
        assertThat(keyed.getResponse().getHeaders("Vary").toString()).contains("Origin");
    }

    @Test
    void theAdminRoutesStayAdminOnly() throws Exception {
        discount(acme, "Secret admin data", "20", "-1 hour", "+1 day", true);
        for (String path : List.of("/api/v1/admin/shop-discount/current", "/api/v1/admin/shop-discount")) {
            assertThat(mvc.perform(get(path).header("X-Tenant-ID", "acme")).andReturn().getResponse().getStatus()).as(path).isEqualTo(401);
            Customer c = customer(acme, "swd-" + path.length() + "@acme.test");
            assertThat(mvc.perform(as(get(path), c)).andReturn().getResponse().getStatus()).as(path).isEqualTo(403);
        }
        Map<String, Object> a = jdbc.queryForMap("SELECT id, email, full_name FROM tenant_acme.users WHERE email = ?", acme.adminEmail());
        Cookie admin = cookie("accessToken", tenants.runAs(acme, () -> jwtUtil.generateAccessToken((String) a.get("email"), "ADMIN",
                ((Number) a.get("id")).longValue(), (String) a.get("full_name"))));
        JsonNode current = data(mvc.perform(get("/api/v1/admin/shop-discount/current").header("X-Tenant-ID", "acme").cookie(admin)).andReturn());
        assertThat(current.has("id")).isTrue();
        assertThat(current.has("status")).isTrue();
    }
}
