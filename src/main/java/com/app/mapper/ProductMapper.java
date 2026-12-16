package com.app.mapper;

import com.app.dto.category.response.CategoryResponse;
import com.app.dto.product.response.ProductDetails;
import com.app.dto.product.response.ProductListing;
import com.app.dto.product.response.PublicProductListing;
import com.app.dto.product.response.ProductVariantSummaryResponse;
import com.app.model.Category;
import com.app.model.Product;
import com.app.pricing.EffectivePrice;

public class ProductMapper {
    private ProductMapper(){
        throw new IllegalStateException("Utility class");
    }

    public static ProductListing toProductListing(Product product, EffectivePrice effectivePrice){
        int stockQuantity = product.getStockQuantity() != null ? product.getStockQuantity() : 0;
        return ProductListing.builder()
                .productId(product.getId())
                .productName(product.getName())
                .productShortDescription(product.getShortDescription())
                .productImageUrl(product.getImageUrl())
                .categoryName(product.getCategory() != null ? product.getCategory().getName() : "")
                .price(effectivePrice.effectiveDisplay())
                .originalPrice(effectivePrice.originalDisplay())
                .onSale(effectivePrice.onSale())
                .discountPercentage(effectivePrice.discountPercentage())
                .discountEndsAt(effectivePrice.endsAt())
                .isOutOfStock(stockQuantity <= 0)
                .isActive(Boolean.TRUE.equals(product.getIsActive()))
                .isEnlisted(Boolean.TRUE.equals(product.getIsEnlisted()))
                .stockQuantity(stockQuantity)
                .slug(product.getSlug())
                .familyId(familyId(product))
                .isBaseUnit(isBaseUnit(product))
                .conversionFactor(conversionFactor(product))
                .uomCode(uomCode(product))
                .barcode(product.getBarcode())
                .build();
    }

    /** Anonymous storefront shape: availability flag only (no exact stock, no active/enlisted flags). */
    public static PublicProductListing toPublicProductListing(Product product, EffectivePrice effectivePrice){
        int stockQuantity = product.getStockQuantity() != null ? product.getStockQuantity() : 0;
        return PublicProductListing.builder()
                .productId(product.getId())
                .productName(product.getName())
                .productShortDescription(product.getShortDescription())
                .productImageUrl(product.getImageUrl())
                .categoryName(product.getCategory() != null ? product.getCategory().getName() : "")
                .price(effectivePrice.effectiveDisplay())
                .originalPrice(effectivePrice.originalDisplay())
                .onSale(effectivePrice.onSale())
                .discountPercentage(effectivePrice.discountPercentage())
                .discountEndsAt(effectivePrice.endsAt())
                .isOutOfStock(stockQuantity <= 0)
                .slug(product.getSlug())
                .build();
    }

    public static ProductVariantSummaryResponse toProductVariantSummary(Product product) {
        return new ProductVariantSummaryResponse(
                product.getId(),
                product.getSku(),
                product.getName(),
                product.getConversionFactor(),
                product.getStockQuantity() != null ? product.getStockQuantity() : 0,
                product.getUnitOfMeasure() != null ? product.getUnitOfMeasure().getCode() : null
        );
    }

    // SC-BE-01: pack size info is only meaningful inside a family; a product without one reports all four as null.
    private static Long familyId(Product product) {
        return product.getFamily() != null ? product.getFamily().getId() : null;
    }

    private static Boolean isBaseUnit(Product product) {
        return product.getFamily() != null ? product.getIsBaseUnit() : null;
    }

    private static Integer conversionFactor(Product product) {
        return product.getFamily() != null ? product.getConversionFactor() : null;
    }

    private static String uomCode(Product product) {
        return product.getFamily() != null && product.getUnitOfMeasure() != null ? product.getUnitOfMeasure().getCode() : null;
    }

    public static ProductDetails toProductDetails(Product product, EffectivePrice effectivePrice){
        return toProductDetails(product, effectivePrice, java.util.List.of());
    }

    /** MEDIA-01: {@code images} are the product's additional images, already in position order. */
    public static ProductDetails toProductDetails(Product product, EffectivePrice effectivePrice,
                                                  java.util.List<com.app.dto.product.response.ProductImageResponse> images){
        Category category = product.getCategory();
        int stockQuantity = product.getStockQuantity() != null ? product.getStockQuantity() : 0;
        return ProductDetails.builder()
                .productId(product.getId() != null ? product.getId() : 0L)
                .productName(product.getName())
                .productShortDescription(product.getShortDescription())
                .productDescription(product.getDescription())
                .productImageUrl(product.getImageUrl())
                .category(category != null ? CategoryMapper.toResponse(category) : null)
                .sellingPrice(effectivePrice.effectiveDisplay())
                .originalPrice(effectivePrice.originalDisplay())
                .onSale(effectivePrice.onSale())
                .discountPercentage(effectivePrice.discountPercentage())
                .discountEndsAt(effectivePrice.endsAt())
                .costPrice(product.getCostPrice() != null ? product.getCostPrice().toString() : "0.00")
                .stockKeepingUnit(product.getSku())
                .isOutOfStock(stockQuantity <= 0)
                .stockQuantity(stockQuantity)
                .soldCount(product.getSoldCount() != null ? product.getSoldCount() : 0)
                .lowStockThreshold(product.getLowStockThreshold() != null ? product.getLowStockThreshold() : 0)
                .isActive(Boolean.TRUE.equals(product.getIsActive()))
                .isEnlisted(Boolean.TRUE.equals(product.getIsEnlisted()))
                .isFeatured(Boolean.TRUE.equals(product.getIsFeatured()))
                .slug(product.getSlug())
                .sellingPriceAmount(effectivePrice.effectiveAmount())
                .originalPriceAmount(effectivePrice.originalAmount())
                .costPriceAmount(product.getCostPrice() != null ? product.getCostPrice().getAmount() : null)
                .currency(effectivePrice.currencyCode())
                .familyId(familyId(product))
                .isBaseUnit(isBaseUnit(product))
                .conversionFactor(conversionFactor(product))
                .uomCode(uomCode(product))
                .seoTitle(product.getSeoTitle())
                .seoDescription(product.getSeoDescription())
                .imageAlt(product.getImageAlt())
                .barcode(product.getBarcode())
                .images(images == null ? java.util.List.of() : java.util.List.copyOf(images))
                .build();
    }

    /** MEDIA-01: the response rows of a product's additional images (already ordered by position). */
    public static java.util.List<com.app.dto.product.response.ProductImageResponse> toImageResponses(
            java.util.List<com.app.model.ProductImage> images) {
        return images.stream()
                .map(i -> new com.app.dto.product.response.ProductImageResponse(i.getId(), i.getUrl(), i.getAlt(), i.getPosition()))
                .toList();
    }
}
