package com.app.projection;


public interface TopProduct {
    Long getId();
    String getProductName();
    /** UI-DASH-02: the product's main image; null when it has none. */
    String getImageUrl();
    /** UI-DASH-02: alt text of {@link #getImageUrl()}; null = use the product name. */
    String getImageAlt();
    Long getViewCount();
    Long getSoldCount();
    Long getAddToCartCount();
}
