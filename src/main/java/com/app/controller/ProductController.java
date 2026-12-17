package com.app.controller;

import com.app.platform.plan.PlanFeature;
import com.app.entitlement.RequiresFeature;
import com.app.dto.CustomApiResponse;
import com.app.dto.PageResponse;
import com.app.dto.product.request.ProductDiscountRequest;
import com.app.dto.product.request.ProductRequest;
import com.app.dto.product.response.ProductDetails;
import com.app.dto.product.response.ProductDetailsPageResponse;
import com.app.dto.product.response.ProductListing;
import com.app.dto.product.response.PublicProductListing;
import com.app.security.ClientIps;
import com.app.service.ProductIdList;
import com.app.service.ProductViewRequests;
import com.app.service.interfaces.ProductService;
import jakarta.validation.Valid;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/product")
@RequiredArgsConstructor
public class ProductController {
    private final ProductService productService;
    private final com.app.catalog.media.ProductGallery productGallery;

    @RequiresFeature(value = PlanFeature.MAX_PRODUCTS, mode = RequiresFeature.Mode.LIMIT)
    @RequiresFeature(value = PlanFeature.PRODUCT_FAMILIES, mode = RequiresFeature.Mode.CONTENT)
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping(value = "/add-product", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<CustomApiResponse<ProductDetails>> createProduct(@Valid @ModelAttribute ProductRequest request){
        return ResponseEntity.ok().body(
                CustomApiResponse.success(productService.createProduct(request))
        );
    }

    @RequiresFeature(value = PlanFeature.PRODUCT_FAMILIES, mode = RequiresFeature.Mode.CONTENT)
    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(value = "/update/{productId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<CustomApiResponse<ProductDetails>> updateProduct(
            @PathVariable Long productId,
            @Valid @ModelAttribute ProductRequest request){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.updateProduct(productId, request)));
    }

    @GetMapping("/featured")
    public ResponseEntity<CustomApiResponse<List<PublicProductListing>>> getFeaturedProducts(
            @RequestParam(defaultValue = "false") boolean inStock){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.getFeaturedProducts(inStock)));
    }

    @GetMapping("/listing")
    public ResponseEntity<CustomApiResponse<PageResponse<PublicProductListing>>> getProductListings(Pageable pageable){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.getProductListings(pageable)));
    }

    @PreAuthorize("hasAnyRole('ADMIN','FRONT_DESK')")
    @GetMapping("/admin/listing")
    public ResponseEntity<CustomApiResponse<PageResponse<ProductListing>>> getAdminProductListings(Pageable pageable){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.getAdminProductListings(pageable)));
    }

    @GetMapping("/search")
    public ResponseEntity<CustomApiResponse<PageResponse<PublicProductListing>>> searchProducts(
            @RequestParam(required = false) Long categoryId,
            @RequestParam(required = false) String searchTerm,
            Pageable pageable){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.searchProducts(categoryId, searchTerm, pageable)));
    }

    @PreAuthorize("hasAnyRole('ADMIN','FRONT_DESK')")
    @GetMapping("/admin/search")
    public ResponseEntity<CustomApiResponse<PageResponse<ProductListing>>> searchAdminProducts(
            @RequestParam(required = false) Long categoryId,
            @RequestParam(required = false) String searchTerm,
            Pageable pageable){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.searchAdminProducts(categoryId, searchTerm, pageable)));
    }

    /**
     * BARCODE-01: exact code lookup for the walk-in register's scanner (docs/api/catalog.md, "Exact code lookup"): the
     * barcode first, then the SKU ignoring case. Same access as {@link #searchAdminProducts}.
     */
    @PreAuthorize("hasAnyRole('ADMIN','FRONT_DESK')")
    @GetMapping("/admin/lookup")
    public ResponseEntity<CustomApiResponse<ProductListing>> lookupAdminProductByCode(@RequestParam String code){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.lookupAdminProductByCode(code)));
    }

    /** CAT-07: public lookup by ids (docs/api/catalog-public-lookup-and-views.md). No view is counted. */
    // INTEG-01: the ids are read from the raw request (repeated or comma separated), so springdoc cannot see them:
    // declared here so the OpenAPI document (and the frontend's contract drift check) lists the parameter.
    @io.swagger.v3.oas.annotations.Parameter(name = "ids", in = io.swagger.v3.oas.annotations.enums.ParameterIn.QUERY,
            description = "Product ids, repeated (ids=1&ids=2) or comma separated (ids=1,2); at most 12",
            schema = @io.swagger.v3.oas.annotations.media.Schema(type = "string", example = "1,2,3"))
    @GetMapping("/by-ids")
    public ResponseEntity<CustomApiResponse<List<PublicProductListing>>> getProductsByIds(
            jakarta.servlet.http.HttpServletRequest request){
        List<Long> ids = ProductIdList.parse(request.getParameterValues("ids"));
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.getPublicProductsByIds(ids)));
    }

    /** Read only since VIEW-01: views are counted by {@link #recordView}, sent by the browser. */
    @GetMapping("/{slug}")
    public ResponseEntity<CustomApiResponse<ProductDetailsPageResponse>> getProductDetailsPage(@PathVariable String slug){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.getProductDetailsPage(slug)));
    }

    /** VIEW-01: the browser-side view beacon (docs/api/catalog-public-lookup-and-views.md). Always 204 unless limited. */
    @PostMapping("/{slug}/view")
    public ResponseEntity<Void> recordView(@PathVariable String slug, jakarta.servlet.http.HttpServletRequest request){
        boolean automated = ProductViewRequests.isAutomated(request.getHeader("User-Agent"), request.getHeader("Purpose"),
                request.getHeader("Sec-Purpose"), request.getHeader("X-Moz"));
        productService.recordView(slug, ClientIps.rateLimitKey(request), automated);
        return ResponseEntity.noContent().cacheControl(org.springframework.http.CacheControl.noStore()).build();
    }

    @PreAuthorize("hasAnyRole('ADMIN','FRONT_DESK')")
    @GetMapping("/main/{productId}")
    public ResponseEntity<CustomApiResponse<ProductDetails>> getProductDetails(@PathVariable Long productId){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.getProductDetails(productId)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping("/admin/{productId}/discount")
    public ResponseEntity<CustomApiResponse<ProductDetails>> setProductDiscount(
            @PathVariable Long productId,
            @Valid @RequestBody ProductDiscountRequest request){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.setProductDiscount(productId, request)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/admin/{productId}/discount")
    public ResponseEntity<CustomApiResponse<ProductDetails>> clearProductDiscount(@PathVariable Long productId){
        return ResponseEntity.ok().body(CustomApiResponse.success(productService.clearProductDiscount(productId)));
    }

    /**
     * MEDIA-01: the additional images (at most 4, after the main image), one file per request: the multipart cap is
     * 12 MB and an image may be 5 MB, so a whole gallery would not fit in one create / update request. Each route
     * answers the product's additional images in position order (docs/api/catalog.md#product-gallery-media-01).
     */
    @PreAuthorize("hasRole('ADMIN')")
    @PostMapping(value = "/admin/{productId}/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<CustomApiResponse<List<com.app.dto.product.response.ProductImageResponse>>> addProductImage(
            @PathVariable Long productId,
            @RequestParam(value = "image", required = false) org.springframework.web.multipart.MultipartFile image,
            @RequestParam(value = "imageAlt", required = false) String imageAlt){
        return ResponseEntity.ok().body(CustomApiResponse.success(productGallery.add(productId, image, imageAlt)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(value = "/admin/{productId}/images/{imageId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<CustomApiResponse<List<com.app.dto.product.response.ProductImageResponse>>> updateProductImage(
            @PathVariable Long productId,
            @PathVariable Long imageId,
            @RequestParam(value = "image", required = false) org.springframework.web.multipart.MultipartFile image,
            @RequestParam(value = "imageAlt", required = false) String imageAlt){
        return ResponseEntity.ok().body(CustomApiResponse.success(productGallery.update(productId, imageId, image, imageAlt)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @PutMapping(value = "/admin/{productId}/images/order", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<CustomApiResponse<List<com.app.dto.product.response.ProductImageResponse>>> reorderProductImages(
            @PathVariable Long productId,
            @Valid @RequestBody com.app.dto.product.request.ProductImageOrderRequest request){
        return ResponseEntity.ok().body(CustomApiResponse.success(productGallery.reorder(productId, request.imageIds())));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/admin/{productId}/images/{imageId}")
    public ResponseEntity<CustomApiResponse<List<com.app.dto.product.response.ProductImageResponse>>> deleteProductImage(
            @PathVariable Long productId,
            @PathVariable Long imageId){
        return ResponseEntity.ok().body(CustomApiResponse.success(productGallery.remove(productId, imageId)));
    }

    @PreAuthorize("hasRole('ADMIN')")
    @DeleteMapping("/delete/{productId}")
    public ResponseEntity<Void> deleteProduct(@PathVariable Long productId){
        productService.deleteProduct(productId);
        return ResponseEntity.noContent().build();
    }
}
