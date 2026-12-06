package com.app.service.interfaces;

import com.app.dto.PageResponse;
import com.app.dto.order.OrderListResponse;
import com.app.dto.order.OrderResponse;
import com.app.dto.order.OrderStatusUpdateRequest;
import com.app.dto.checkout.CheckoutResponse;
import com.app.enums.OrderProcessingStatus;
import com.app.enums.PaymentStatus;
import com.app.model.Order;
import com.app.model.OrderItem;
import org.springframework.data.domain.Pageable;

import java.util.List;

public interface OrderService {
    // CUSTOMER
    /**
     * @param deliveryDetailId optional explicit delivery detail of the caller (default address when null)
     * @param idempotencyKey   optional client key; a retry with the same key and request returns the same order
     */
    CheckoutResponse checkout(String couponCode, Long deliveryDetailId, String idempotencyKey);

    /** Owner cancel of an unpaid order (404 when not the caller's). Idempotent. */
    OrderResponse cancelMyOrder(String orderNumber);
    PageResponse<OrderListResponse> getMyOrders(Pageable pageable);

    OrderResponse getOrderByOrderNumber(String orderNumber);

    // ADMIN
    /**
     * @param from   inclusive lower bound of the order time (ISO-8601 date or offset date-time), null = none
     * @param to     upper bound: a date is inclusive of that whole (UTC) day, a date-time is exclusive; null = none
     * @param search text search over order number, recipient name, phone and account e-mail (contains, case-insensitive)
     */
    PageResponse<OrderListResponse> getAllOrders(PaymentStatus paymentStatus, OrderProcessingStatus deliveryStatus,
                                                 String from, String to, String search, Pageable pageable);
    /** @param ifMatchVersion version from the If-Match header, merged with the body's {@code version} (they must agree) */
    OrderResponse updateOrderStatus(String orderNumber, OrderStatusUpdateRequest request, Long ifMatchVersion);
    /** The shop refunded a refund-required order by hand: clears the flag and records who/when. */
    OrderResponse acknowledgeRefund(String orderNumber);

    /** ORD-02: restock the goods of a paid order cancelled while OUT_FOR_DELIVERY once they are back (ADMIN). */
    OrderResponse receiveReturn(String orderNumber);

    /** ORD-07: records the return of a whole DELIVERED order (restock, reverse the sale, refund required). */
    OrderResponse returnDeliveredOrder(String orderNumber);

    /** ORD-02: the order's audit trail, oldest first, paged (ADMIN). */
    PageResponse<com.app.dto.order.OrderAuditEventResponse> getAuditEvents(String orderNumber,
                                                                                            org.springframework.data.domain.Pageable pageable);

    void reserveStock(String orderNumber, List<OrderItem> orderItems);

    void releaseStock(String orderNumber);

    void finalizeReservedStock(Order order);
}

