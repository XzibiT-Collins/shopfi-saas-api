package com.app.projection;


public interface TopProduct {
    Long getId();
    String getProductName();
    Long getViewCount();
    Long getSoldCount();
    Long getAddToCartCount();
}
