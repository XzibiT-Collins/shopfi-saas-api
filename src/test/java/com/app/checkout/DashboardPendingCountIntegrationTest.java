package com.app.checkout;

import com.app.support.TestTenant;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MvcResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * MEDIA-01 addition on the real filter chain + PostgreSQL: the dashboard's pending figure counts only paid orders
 * (payment COMPLETED) in PENDING delivery status, never unpaid or failed checkouts (orders are created PENDING before
 * payment) and never another store's orders; the admin order list filters on orderStatus AND paymentStatus together
 * (the sidebar badge calls orderStatus=PENDING&paymentStatus=COMPLETED).
 */
class DashboardPendingCountIntegrationTest extends AbstractCheckoutIntegrationTest {

    private String placeOrder(Customer c, long productId) throws Exception {
        cart(c, productId, 1);
        MvcResult r = checkout(c, null, null);
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).at("/data/orderNumber").asText();
    }

    private void paymentStatus(TestTenant t, String orderNumber, String status) {
        jdbc.update("UPDATE " + t.schemaName() + ".orders SET status = ? WHERE order_number = ?", status, orderNumber);
    }

    private Cookie adminCookie(TestTenant t) {
        Map<String, Object> a = jdbc.queryForMap("SELECT id, email, full_name FROM " + t.schemaName() + ".users WHERE email = ?",
                t.adminEmail());
        return cookie("accessToken", tenants.runAs(t, () -> jwtUtil.generateAccessToken((String) a.get("email"), "ADMIN",
                ((Number) a.get("id")).longValue(), (String) a.get("full_name"))));
    }

    private JsonNode adminGet(TestTenant t, String url) throws Exception {
        MvcResult r = mvc.perform(get(url).header("X-Tenant-ID", t.slug()).cookie(adminCookie(t))).andReturn();
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(200);
        return body(r).get("data");
    }

    @Test
    void thePendingFigureCountsOnlyPaidOrdersAwaitingDeliveryInThisStore() throws Exception {
        long p = product(acme, "Pending Candle", "10.00", 20);
        String paid = placeOrder(customer(acme, "pend1@acme.test"), p);
        String unpaid = placeOrder(customer(acme, "pend2@acme.test"), p);
        String failed = placeOrder(customer(acme, "pend3@acme.test"), p);
        paymentStatus(acme, paid, "COMPLETED");
        paymentStatus(acme, failed, "FAILED");
        long q = product(bravo, "Bravo Candle", "10.00", 20);
        paymentStatus(bravo, placeOrder(customer(bravo, "pend4@bravo.test"), q), "COMPLETED");

        JsonNode counts = adminGet(acme, "/api/v1/admin/metrics/dashboard-metric").get("orderCountMetric");
        assertThat(counts.get("totalOrders").asLong()).isEqualTo(3);
        assertThat(counts.get("totalPendingOrders").asLong()).isEqualTo(1);

        JsonNode list = adminGet(acme, "/api/v1/order/all?orderStatus=PENDING&paymentStatus=COMPLETED&size=50");
        List<String> numbers = new ArrayList<>();
        list.get("content").forEach(o -> numbers.add(o.get("orderNumber").asText()));
        assertThat(numbers).containsExactly(paid);
        assertThat(numbers).doesNotContain(unpaid, failed);
    }
}
