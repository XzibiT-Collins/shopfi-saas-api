package com.app.dto.order.receipt;

/** MEDIA-01: one receipt line; the same fields as a walk-in receipt line (WalkInOrderItemResponse). */
public record OrderReceiptItemResponse(
        String productName,
        String sku,
        Integer quantity,
        String unitPrice,   // effective (discounted) unit price charged, display text "GHS 9.00"
        String totalPrice   // unitPrice x quantity, display text
) {
}
