package com.app.dto.product.response;

import com.app.dto.category.response.CategoryResponse;
import com.app.enums.CurrencyCode;
import lombok.Builder;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@Builder
public record ProductDetails(
        long productId,
        String productName,
        String productShortDescription,
        String productDescription,
        String productImageUrl,
        CategoryResponse category,
        String sellingPrice,    // effective (discounted) price
        String originalPrice,   // pre-discount selling price (== sellingPrice when not on sale)
        boolean onSale,
        BigDecimal discountPercentage,
        LocalDateTime discountEndsAt,
        String costPrice,
        String stockKeepingUnit,
        boolean isOutOfStock,
        int soldCount,
        int stockQuantity,
        int lowStockThreshold,
        boolean isActive,
        boolean isEnlisted,
        boolean isFeatured,
        String slug,
        // API-03: the same prices as numbers (the strings above are display text, "GHS 45.00"; clients must not parse them)
        BigDecimal sellingPriceAmount,   // effective (discounted) price
        BigDecimal originalPriceAmount,  // pre-discount selling price
        BigDecimal costPriceAmount,      // null when the product has no cost price
        CurrencyCode currency,
        // SC-BE-01 (admin only, null when the product has no family): pack size info for the stock conversion screen
        Long familyId,
        Boolean isBaseUnit,
        Integer conversionFactor,
        String uomCode,
        // SEO-01: owner search-engine text and image alt text (plain text; null when not set)
        String seoTitle,
        String seoDescription,
        String imageAlt,
        // BARCODE-01 (admin only): canonical barcode, null when the product has none
        String barcode,
        // MEDIA-01: the additional images (not the main one, which is productImageUrl / imageAlt), position 1..4 in
        // display order; [] when none (never null)
        java.util.List<ProductImageResponse> images
) {}
