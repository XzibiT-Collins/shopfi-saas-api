package com.app.dto.order.receipt;

import com.app.dto.delivery_detail.response.DeliveryDetailResponse;
import com.app.dto.tax.OrderTaxResponse;
import com.app.enums.OrderProcessingStatus;
import com.app.enums.PaymentStatus;
import lombok.Builder;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * MEDIA-01 (owner item 6): everything a printed receipt of an ONLINE order shows, in the walk-in receipt's vocabulary
 * (subtotal / originalSubtotal / automaticDiscountAmount / discountAmount / totalTaxAmount / totalAmount display
 * strings, items with sku). Money strings are display text ("GHS 45.00"); {@code totalAmountValue} is the total as a
 * number. Instants are UTC with an explicit offset. Online orders have no delivery fee, so there is no fee field.
 */
@Builder
public record OrderReceiptResponse(
        String storeName,               // the shop's registered name (same value as /auth/me shopName)
        String orderNumber,
        String channel,                 // always "ONLINE" (a walk-in receipt comes from /admin/walk-in/orders/{n})
        OffsetDateTime orderedAt,
        OffsetDateTime paidAt,          // when the payment succeeded; null while not paid
        PaymentStatus paymentStatus,    // COMPLETED = paid; anything else: the frontend labels it (e.g. "Not paid")
        String paymentMethod,           // as the payment provider reported it ("card", "mobile_money", ...); null if unknown
        String paymentReference,        // the provider's reference; null before payment was started
        OrderProcessingStatus deliveryStatus,
        String customerName,
        String customerEmail,
        DeliveryDetailResponse deliveryAddress, // recipient, phone and address the order ships to; null if none
        List<OrderReceiptItemResponse> items,
        String originalSubtotal,        // before automatic (product / shop-wide) discounts
        String automaticDiscountAmount, // product / shop-wide discount, already taken off subtotal
        String subtotal,                // after automatic discounts
        String couponCode,              // null when no coupon was used
        String discountAmount,          // coupon discount ("GHS 0.00" when none)
        List<OrderTaxResponse> taxes,
        String totalTaxAmount,
        String totalAmount,
        BigDecimal totalAmountValue,
        String currency,                // ISO-4217, e.g. "GHS"
        boolean refundRequired,
        OffsetDateTime cancelledAt,
        OffsetDateTime returnedAt
) {
}
