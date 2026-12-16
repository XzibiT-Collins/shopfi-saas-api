package com.app.dto.product.response;

import lombok.Builder;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@Builder
public record ProductDetailsPageResponse(
        long productId,
        String productName,
        String productShortDescription,
        String productDescription,
        String productImageUrl,
        String category,
        String sellingPrice,    // effective (discounted) price
        String originalPrice,   // pre-discount selling price (== sellingPrice when not on sale)
        boolean onSale,
        BigDecimal discountPercentage,
        LocalDateTime discountEndsAt,
        boolean isOutOfStock,
//        boolean isActive,
        boolean isFeatured,
        String slug,
        // SEO-01: what the storefront's structured data and meta tags need. Never a stock count, and never the SKU
        // (a hidden value since SEC-03b: the public search and sort refuse to touch it).
        String brand,
        String categorySlug,
        BigDecimal priceAmount,  // effective (discounted) price as a number, same value as sellingPrice
        String currency,
        String seoTitle,
        String seoDescription,
        String imageAlt,
        // MEDIA-01: the additional images after the main one (productImageUrl / imageAlt), position 1..4 in display
        // order; [] when none (never null)
        java.util.List<ProductImageResponse> images
) implements Serializable {
    private static final long serialVersionUID = 1L;
}
