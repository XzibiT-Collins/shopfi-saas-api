package com.app.service;

import com.app.dto.product.response.ProductDetailsPageResponse;
import com.app.dto.product.response.PublicProductListing;
import com.app.mapper.ProductMapper;
import com.app.model.Product;
import com.app.model.ShopWideDiscount;
import com.app.pricing.EffectivePrice;
import com.app.repository.ProductRepository;
import com.app.exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProductCatalogCacheService {
    private final ProductRepository productRepository;
    private final EffectivePriceService effectivePriceService;
    private final com.app.repository.ProductImageRepository productImageRepository; // MEDIA-01

    @Cacheable(cacheNames = CatalogCaches.PUBLIC_FEATURED)
    public List<PublicProductListing> getFeaturedProducts() {
        log.info("Cache miss for featured products, querying database...");
        ShopWideDiscount shop = effectivePriceService.activeShopDiscount().orElse(null);
        var now = effectivePriceService.now();
        return productRepository.findTop8ByIsActiveTrueAndIsEnlistedTrueAndIsFeaturedTrue()
                .stream()
                .map(product -> ProductMapper.toPublicProductListing(product, effectivePriceService.compute(product, shop, now)))
                .toList();
    }

    /** CAT-05: the same shelf, only products with stock; its own cache key inside the same (evicted together) cache. */
    @Cacheable(cacheNames = CatalogCaches.PUBLIC_FEATURED, key = "'inStock'")
    public List<PublicProductListing> getInStockFeaturedProducts() {
        log.info("Cache miss for in-stock featured products, querying database...");
        ShopWideDiscount shop = effectivePriceService.activeShopDiscount().orElse(null);
        var now = effectivePriceService.now();
        return productRepository.findTop8ByIsActiveTrueAndIsEnlistedTrueAndIsFeaturedTrueAndStockQuantityGreaterThan(0)
                .stream()
                .map(product -> ProductMapper.toPublicProductListing(product, effectivePriceService.compute(product, shop, now)))
                .toList();
    }

    @Cacheable(cacheNames = CatalogCaches.PRODUCT_DETAILS, key = "#slug")
    public ProductDetailsPageResponse getProductDetailsPage(String slug) {
        log.info("Cache miss for product details page, querying database...");
        Product product = productRepository.findBySlugAndIsActiveTrueAndIsEnlistedTrue(slug)
                .orElseThrow(() -> new ResourceNotFoundException("Product not Found."));

        EffectivePrice effectivePrice = effectivePriceService.compute(product);
        return ProductDetailsPageResponse.builder()
                .productId(product.getId())
                .productName(product.getName())
                .productShortDescription(product.getShortDescription())
                .productDescription(product.getDescription())
                .productImageUrl(product.getImageUrl())
                .category(product.getCategory() != null ? product.getCategory().getName() : "")
                .sellingPrice(effectivePrice.effectiveDisplay())
                .originalPrice(effectivePrice.originalDisplay())
                .onSale(effectivePrice.onSale())
                .discountPercentage(effectivePrice.discountPercentage())
                .discountEndsAt(effectivePrice.endsAt())
                .isOutOfStock(product.getStockQuantity() <= 0)
                .isFeatured(Boolean.TRUE.equals(product.getIsFeatured()))
                .slug(product.getSlug())
                .brand(product.getBrand())
                .categorySlug(product.getCategory() != null ? product.getCategory().getSlug() : null)
                .priceAmount(effectivePrice.effectiveAmount())
                .currency(effectivePrice.currencyCode() != null ? effectivePrice.currencyCode().name() : null)
                .seoTitle(product.getSeoTitle())
                .seoDescription(product.getSeoDescription())
                .imageAlt(product.getImageAlt())
                .images(ProductMapper.toImageResponses(productImageRepository.findByProductIdOrderByPositionAsc(product.getId())))
                .build();
    }
}
