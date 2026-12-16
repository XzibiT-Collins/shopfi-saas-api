package com.app.checkout;

import com.app.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * MEDIA-01 owner item 6 on the real filter chain + PostgreSQL: GET /api/v1/order/{orderNumber}/receipt. Content
 * (store name, lines, totals, payment, customer, address); ADMIN any order, FRONT_DESK only with
 * ONLINE_ORDER_RECEIPT_VIEW, CUSTOMER own orders only (another customer's is 404, never 403), anonymous 401, and
 * another store's order is 404 (tenant isolation).
 */
class OrderReceiptIntegrationTest extends AbstractCheckoutIntegrationTest {

    /** Front-desk permission rows reference users (FK); remove them before the base class deletes the users. */
    @org.junit.jupiter.api.AfterEach
    void dropPermissionOverrides() {
        jdbc.update("DELETE FROM tenant_acme.front_desk_user_permission_overrides");
        jdbc.update("DELETE FROM tenant_bravo.front_desk_user_permission_overrides");
    }

    private String placeOrder(Customer c, long productId, int qty) throws Exception {
        cart(c, productId, qty);
        MvcResult r = checkout(c, null, null);
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).at("/data/orderNumber").asText();
    }

    private void markPaid(TestTenant t, String orderNumber) {
        jdbc.update("UPDATE " + t.schemaName() + ".orders SET status = 'COMPLETED' WHERE order_number = ?", orderNumber);
        jdbc.update("UPDATE " + t.schemaName() + ".payments SET status = 'COMPLETED', payment_method = 'mobile_money', "
                + "paid_at = TIMESTAMP '2026-12-16 10:15:00' WHERE order_id = (SELECT id FROM " + t.schemaName()
                + ".orders WHERE order_number = ?)", orderNumber);
    }

    private Cookie adminCookie(TestTenant t) {
        Map<String, Object> a = jdbc.queryForMap("SELECT id, email, full_name FROM " + t.schemaName() + ".users WHERE email = ?",
                t.adminEmail());
        return cookie("accessToken", tenants.runAs(t, () -> jwtUtil.generateAccessToken((String) a.get("email"), "ADMIN",
                ((Number) a.get("id")).longValue(), (String) a.get("full_name"))));
    }

    private Cookie frontDesk(TestTenant t, String email, String... permissions) {
        Long id = jdbc.queryForObject("INSERT INTO " + t.schemaName() + ".users (full_name, email, password, roles, is_active, email_verified, created_at) "
                + "VALUES ('Desk', ?, 'x', 'FRONT_DESK', true, true, now()) RETURNING id", Long.class, email);
        for (String p : permissions) {
            jdbc.update("INSERT INTO " + t.schemaName() + ".front_desk_user_permission_overrides (user_id, permission, allowed, created_at) "
                    + "VALUES (?, ?, true, now())", id, p);
        }
        return cookie("accessToken", tenants.runAs(t, () -> jwtUtil.generateAccessToken(email, "FRONT_DESK", id, "Desk")));
    }

    private MvcResult receipt(TestTenant t, String orderNumber, Cookie who) throws Exception {
        MockHttpServletRequestBuilder b = get("/api/v1/order/" + orderNumber + "/receipt").header("X-Tenant-ID", t.slug());
        if (who != null) {
            b.cookie(who);
        }
        return mvc.perform(b).andReturn();
    }

    private JsonNode ok(MvcResult r) throws Exception {
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }

    @Test
    void theAdminGetsTheFullReceiptOfAPaidOnlineOrder() throws Exception {
        long p = product(acme, "Receipt Candle", "12.50", 10);
        long q = product(acme, "Receipt Soap", "3.00", 10);
        Customer c = customer(acme, "rcpt1@acme.test");
        cart(c, q, 1);
        String n = placeOrder(c, p, 2);
        markPaid(acme, n);

        MvcResult r = receipt(acme, n, adminCookie(acme));
        System.out.println("MEDIA01-EXAMPLE order-receipt-admin " + r.getResponse().getStatus() + " " + r.getResponse().getContentAsString());
        JsonNode d = ok(r);
        assertThat(r.getResponse().getHeader("Cache-Control")).contains("no-store");
        assertThat(d.get("storeName").asText()).isNotBlank();
        assertThat(d.get("orderNumber").asText()).isEqualTo(n);
        assertThat(d.get("channel").asText()).isEqualTo("ONLINE");
        assertThat(d.get("paymentStatus").asText()).isEqualTo("COMPLETED");
        assertThat(d.get("paymentMethod").asText()).isEqualTo("mobile_money");
        assertThat(d.get("paidAt").asText()).endsWith("Z");
        assertThat(d.get("orderedAt").asText()).endsWith("Z");
        assertThat(d.get("customerName").asText()).isEqualTo("Cust");
        assertThat(d.get("customerEmail").asText()).isEqualTo("rcpt1@acme.test");
        assertThat(d.at("/deliveryAddress/city").asText()).isEqualTo("Accra");
        assertThat(d.get("items")).hasSize(2);
        JsonNode candle = d.get("items").get(0).get("productName").asText().equals("Receipt Candle") ? d.get("items").get(0) : d.get("items").get(1);
        assertThat(candle.get("quantity").asInt()).isEqualTo(2);
        assertThat(candle.get("unitPrice").asText()).isEqualTo("GHS 12.50");
        assertThat(candle.get("totalPrice").asText()).isEqualTo("GHS 25.00");
        assertThat(candle.get("sku").asText()).isNotBlank();
        assertThat(d.get("subtotal").asText()).isEqualTo("GHS 28.00");
        assertThat(d.get("originalSubtotal").asText()).isEqualTo("GHS 28.00");
        assertThat(d.get("automaticDiscountAmount").asText()).isEqualTo("GHS 0.00");
        assertThat(d.get("discountAmount").asText()).isEqualTo("GHS 0.00");
        assertThat(d.get("couponCode").isNull()).isTrue();
        assertThat(d.get("totalAmountValue").decimalValue()).isGreaterThanOrEqualTo(new java.math.BigDecimal("28.00"));
        assertThat(d.get("totalAmount").asText()).isEqualTo("GHS " + d.get("totalAmountValue").decimalValue().setScale(2).toPlainString());
        assertThat(d.get("currency").asText()).isEqualTo("GHS");
        assertThat(d.get("taxes").isArray()).isTrue();
        assertThat(d.get("refundRequired").asBoolean()).isFalse();
        assertThat(d.get("cancelledAt").isNull()).isTrue();
    }

    @Test
    void theOwnerGetsTheirOwnReceipt_anotherCustomerGets404_anonymous401() throws Exception {
        long p = product(acme, "Receipt Mug", "8.00", 10);
        Customer owner = customer(acme, "rcpt2@acme.test");
        Customer other = customer(acme, "rcpt3@acme.test");
        String n = placeOrder(owner, p, 1);

        MvcResult mine = receipt(acme, n, cookie("accessToken", owner.token()));
        System.out.println("MEDIA01-EXAMPLE order-receipt-customer-unpaid " + mine.getResponse().getStatus() + " " + mine.getResponse().getContentAsString());
        JsonNode d = ok(mine);
        assertThat(d.get("paymentStatus").asText()).isNotEqualTo("COMPLETED");
        assertThat(d.get("paidAt").isNull()).isTrue();
        assertThat(ok(receipt(acme, n.toLowerCase(), cookie("accessToken", owner.token()))).get("orderNumber").asText()).isEqualTo(n);

        MvcResult theirs = receipt(acme, n, cookie("accessToken", other.token()));
        assertThat(theirs.getResponse().getStatus()).isEqualTo(404);
        assertThat(body(theirs).at("/data/code").asText()).isEqualTo("ORDER_NOT_FOUND");
        assertThat(theirs.getResponse().getContentAsString()).doesNotContain("rcpt2@acme.test");
        assertThat(receipt(acme, "ORD-DOES-NOT-EXIST", cookie("accessToken", owner.token())).getResponse().getStatus()).isEqualTo(404);
        assertThat(receipt(acme, n, null).getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void frontDeskNeedsTheReceiptPermission() throws Exception {
        long p = product(acme, "Receipt Bowl", "5.00", 10);
        String n = placeOrder(customer(acme, "rcpt4@acme.test"), p, 1);

        MvcResult without = receipt(acme, n, frontDesk(acme, "desk-rcpt1@acme.test", "WALK_IN_ORDER_VIEW", "PRODUCT_VIEW_ADMIN_CATALOG"));
        assertThat(without.getResponse().getStatus()).isEqualTo(403);
        assertThat(without.getResponse().getContentAsString()).doesNotContain("rcpt4@acme.test");

        JsonNode d = ok(receipt(acme, n, frontDesk(acme, "desk-rcpt2@acme.test", "ONLINE_ORDER_RECEIPT_VIEW")));
        assertThat(d.get("orderNumber").asText()).isEqualTo(n);
    }

    @Test
    void anotherStoresOrderIs404_forItsAdminAndItsFrontDesk() throws Exception {
        long p = product(acme, "Receipt Plate", "5.00", 10);
        String n = placeOrder(customer(acme, "rcpt5@acme.test"), p, 1);

        MvcResult bravoAdmin = receipt(bravo, n, adminCookie(bravo));
        assertThat(bravoAdmin.getResponse().getStatus()).isEqualTo(404);
        assertThat(body(bravoAdmin).at("/data/code").asText()).isEqualTo("ORDER_NOT_FOUND");
        assertThat(receipt(bravo, n, frontDesk(bravo, "desk-rcpt3@bravo.test", "ONLINE_ORDER_RECEIPT_VIEW"))
                .getResponse().getStatus()).isEqualTo(404);
        // an acme admin token used against bravo is anonymous there (AUTH-01)
        assertThat(receipt(bravo, n, adminCookie(acme)).getResponse().getStatus()).isEqualTo(401);
    }
}
