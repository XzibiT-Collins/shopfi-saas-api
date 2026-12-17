package com.app.checkout;

import com.app.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * ORDNUM-01 on the real filter chain + PostgreSQL: online and walk-in orders get {@code YYMMDD-XXXX} numbers (Accra
 * date), both claimed in the one {@code order_number_claims} table of the store, and person-typed lookups (customer
 * detail, receipt, admin search, walk-in find) accept any case and a new number typed without its dash. Old numbers
 * still resolve.
 */
class ShortOrderNumberIntegrationTest extends AbstractCheckoutIntegrationTest {

    private static final String FORMAT = "\\d{6}-[23456789ABCDEFGHJKMNPQRSTVWXYZ]{4}";

    @AfterEach
    void cleanWalkIn() {
        for (String schema : new String[]{"tenant_acme", "tenant_bravo"}) {
            jdbc.execute("TRUNCATE " + schema + ".walk_in_orders, " + schema + ".walk_in_customers CASCADE");
        }
    }

    private static String accraDate() {
        return LocalDate.now(ZoneId.of("Africa/Accra")).format(DateTimeFormatter.ofPattern("yyMMdd"));
    }

    private Cookie adminCookie(TestTenant t) {
        Map<String, Object> a = jdbc.queryForMap("SELECT id, email, full_name FROM " + t.schemaName() + ".users WHERE email = ?",
                t.adminEmail());
        return cookie("accessToken", tenants.runAs(t, () -> jwtUtil.generateAccessToken((String) a.get("email"), "ADMIN",
                ((Number) a.get("id")).longValue(), (String) a.get("full_name"))));
    }

    private MvcResult asAdmin(MockHttpServletRequestBuilder b) throws Exception {
        return mvc.perform(b.header("X-Tenant-ID", acme.slug()).cookie(adminCookie(acme))).andReturn();
    }

    private String placeOnline(Customer c) throws Exception {
        cart(c, product(acme, "Short " + c.email(), "10.00", 10), 1);
        MvcResult r = checkout(c, null, null);
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).at("/data/orderNumber").asText();
    }

    private String sellWalkIn() throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("items", List.of(Map.of("productId", product(acme, "Short walk-in", "5.00", 10), "quantity", 1)));
        m.put("paymentMethod", "CASH");
        m.put("amountPaid", "1000.00");
        MvcResult r = asAdmin(post("/api/v1/admin/walk-in/order").contentType("application/json").content(json.writeValueAsString(m)));
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).at("/data/orderNumber").asText();
    }

    private int claims(String number) {
        return jdbc.queryForObject("SELECT count(*) FROM tenant_acme.order_number_claims WHERE order_number = ?", Integer.class, number);
    }

    private static String typedLoosely(String number) {
        return number.replace("-", "").toLowerCase();
    }

    private static int status(MvcResult r) {
        return r.getResponse().getStatus();
    }

    @Test
    void onlineAndWalkInOrdersGetShortAccraDatedNumbersFromTheSharedClaims() throws Exception {
        String before = accraDate();
        String online = placeOnline(customer(acme, "short1@acme.test"));
        String walkIn = sellWalkIn();
        String after = accraDate();

        for (String n : List.of(online, walkIn)) {
            assertThat(n).matches(FORMAT);
            assertThat(n.substring(0, 6)).isIn(before, after);
            assertThat(claims(n)).as("claimed in the shared table: " + n).isEqualTo(1);
        }
        assertThat(online).isNotEqualTo(walkIn);
        // the walk-in sale's stock movement still joins back to it by number
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tenant_acme.inventory_movements WHERE reference_type = 'WALK_IN_ORDER' "
                + "AND reference_id = ?", Integer.class, walkIn)).isPositive();
    }

    @Test
    void customerDetailAndReceiptAcceptAnyCaseAndNoDash() throws Exception {
        Customer c = customer(acme, "short2@acme.test");
        String n = placeOnline(c);

        MvcResult detail = mvc.perform(as(get("/api/v1/order/" + typedLoosely(n)), c)).andReturn();
        assertThat(status(detail)).as(detail.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(detail).at("/data/orderNumber").asText()).isEqualTo(n);

        MvcResult receipt = mvc.perform(as(get("/api/v1/order/" + typedLoosely(n) + "/receipt"), c)).andReturn();
        assertThat(status(receipt)).as(receipt.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(receipt).at("/data/orderNumber").asText()).isEqualTo(n);

        MvcResult adminReceipt = asAdmin(get("/api/v1/order/" + n.toLowerCase() + "/receipt"));
        assertThat(status(adminReceipt)).isEqualTo(200);
        // another customer still gets the same 404 with the loose form
        Customer other = customer(acme, "short3@acme.test");
        assertThat(status(mvc.perform(as(get("/api/v1/order/" + typedLoosely(n)), other)).andReturn())).isEqualTo(404);
    }

    @Test
    void adminSearchFindsANumberTypedWithoutItsDashAndStillFindsPhoneNumbers() throws Exception {
        String n = placeOnline(customer(acme, "short4@acme.test"));

        for (String q : List.of(typedLoosely(n), n.toLowerCase(), n)) {
            JsonNode content = body(asAdmin(get("/api/v1/order/all").param("q", q))).at("/data/content");
            assertThat(content).as("q=" + q).hasSize(1);
            assertThat(content.get(0).get("orderNumber").asText()).isEqualTo(n);
        }
        // a 10-digit phone number also "looks like" a dashless number: the raw term is still searched
        assertThat(body(asAdmin(get("/api/v1/order/all").param("q", "0200000000"))).at("/data/content")).hasSize(1);
    }

    @Test
    void walkInFindAcceptsAnyCaseAndNoDash_oldNumbersStillResolve() throws Exception {
        String n = sellWalkIn();
        MvcResult found = asAdmin(get("/api/v1/admin/walk-in/orders/" + typedLoosely(n)));
        assertThat(status(found)).as(found.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(found).at("/data/orderNumber").asText()).isEqualTo(n);

        jdbc.update("UPDATE tenant_acme.walk_in_orders SET order_number = 'WLK-20261216103522-3F9A1B2C' WHERE order_number = ?", n);
        MvcResult old = asAdmin(get("/api/v1/admin/walk-in/orders/wlk-20261216103522-3f9a1b2c"));
        assertThat(status(old)).as(old.getResponse().getContentAsString()).isEqualTo(200);
        assertThat(body(old).at("/data/orderNumber").asText()).isEqualTo("WLK-20261216103522-3F9A1B2C");
    }

    @Test
    void oldOnlineNumbersStillResolveOnEveryLookup() throws Exception {
        Customer c = customer(acme, "short5@acme.test");
        String n = placeOnline(c);
        jdbc.update("UPDATE tenant_acme.orders SET order_number = 'PB-20261216-K7M2QX9P4R' WHERE order_number = ?", n);

        assertThat(status(mvc.perform(as(get("/api/v1/order/pb-20261216-k7m2qx9p4r"), c)).andReturn())).isEqualTo(200);
        assertThat(status(mvc.perform(as(get("/api/v1/order/pb-20261216-k7m2qx9p4r/receipt"), c)).andReturn())).isEqualTo(200);
        assertThat(body(asAdmin(get("/api/v1/order/all").param("q", "pb-20261216-k7m2"))).at("/data/content")).hasSize(1);
    }
}
