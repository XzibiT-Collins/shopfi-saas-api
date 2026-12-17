package com.app.enums;

public enum FrontDeskPermission {
    WALK_IN_ORDER_CREATE,
    WALK_IN_ORDER_VIEW,
    WALK_IN_ORDER_MARK_RECEIPT_PRINTED,
    CUSTOMER_SEARCH,
    PRODUCT_VIEW_ADMIN_CATALOG,
    PRODUCT_VIEW_STOCK_SUMMARY,
    STOCK_TRANSFER,
    STOCK_CONVERSION,
    /** MEDIA-01: GET /order/{orderNumber}/receipt (print the receipt of any online order of the store). */
    ONLINE_ORDER_RECEIPT_VIEW
}
