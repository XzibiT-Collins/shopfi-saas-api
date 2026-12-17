package com.app.dto.product.response;

import lombok.Builder;

import java.math.BigDecimal;

@Builder
public record MostPurchaseProductResponse(
        Long productId,
        String productName,
        String imageUrl,
        String imageAlt,
        Long viewCount,
        Long addToCartCount,
        Long soldCount,
        BigDecimal conversionRate
) {}
