package com.app.service.interfaces;

import com.app.dto.PageResponse;
import com.app.dto.product.request.ProductDiscountRequest;
import com.app.dto.product.request.ProductRequest;
import com.app.dto.product.response.ProductDetails;
import com.app.dto.product.response.ProductDetailsPageResponse;
import com.app.dto.product.response.ProductListing;
import com.app.dto.product.response.PublicProductListing;
import org.springframework.data.domain.Pageable;

import java.io.IOException;
import java.util.List;

public interface ProductService {
    ProductDetails createProduct(ProductRequest request);
    PageResponse<PublicProductListing> getProductListings(Pageable pageable);
    PageResponse<PublicProductListing> searchProducts(Long categoryId, String searchTerm, Pageable pageable);
    PageResponse<ProductListing> getAdminProductListings(Pageable pageable);

    List<PublicProductListing> getFeaturedProducts();

    /** CAT-05: {@code inStockOnly} keeps only products with stock, still at most 8. */
    List<PublicProductListing> getFeaturedProducts(boolean inStockOnly);

    PageResponse<ProductListing> searchAdminProducts(Long categoryId, String searchTerm, Pageable pageable);
    /**
     * BARCODE-01: the one product whose barcode (normalised, ignoring case) or else SKU (ignoring case) equals {@code code},
     * as an admin search row. 400 BARCODE_INVALID for a blank / over-long / unprintable code, 404 PRODUCT_CODE_NOT_FOUND.
     */
    ProductListing lookupAdminProductByCode(String code);
    ProductDetails getProductDetails(Long productId);
    /** The public product page. Read only: it never counts a view (VIEW-01, see {@link #recordView}). */
    ProductDetailsPageResponse getProductDetailsPage(String slug);

    /** CAT-07: the active, listed products among {@code ids} (tenant scoped), in the order of {@code ids}. */
    List<PublicProductListing> getPublicProductsByIds(List<Long> ids);

    /**
     * VIEW-01: the view beacon. Rate limited per {@code clientKey}; a bot/prefetch request, an unknown or unlisted
     * product, an ADMIN session and a repeat inside the dedupe window are not counted.
     *
     * @return true when a view was counted
     * @throws com.app.exception.RateLimitExceededException when the client key is over the limit
     */
    boolean recordView(String slug, String clientKey, boolean automated);
    ProductDetails updateProduct(Long productId, ProductRequest request);
    ProductDetails setProductDiscount(Long productId, ProductDiscountRequest request);
    ProductDetails clearProductDiscount(Long productId);
    void deleteProduct(Long productId);
}
