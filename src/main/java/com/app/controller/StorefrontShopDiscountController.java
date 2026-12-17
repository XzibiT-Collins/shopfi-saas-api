package com.app.controller;

import com.app.dto.CustomApiResponse;
import com.app.dto.discount.response.PublicShopDiscountResponse;
import com.app.service.interfaces.ShopWideDiscountService;
import com.app.tenancy.TenantResolutionFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * MEDIA-01 (owner item 10): public, anonymous, read-only: the shop-wide discount in force right now on the store the
 * request resolved to, for the storefront banner ({@code docs/api/storefront-shop-discount.md}). {@code data} is null
 * when none is in force. Only shopper-safe fields (label, percentage, window); the admin routes under
 * {@code /api/v1/admin/shop-discount} stay ADMIN only.
 *
 * <p>Caching mirrors the other storefront reads (SEO-01, THEME-04c), with a shorter lifetime so a banner does not
 * outlive its discount by more than a minute: shared-cacheable only when the tenant came from the {@code Origin} header
 * (the key a shared cache varies on); otherwise {@code private, no-store}.
 */
@RestController
@RequestMapping("/api/v1/storefront")
public class StorefrontShopDiscountController {

    static final String CACHE_CONTROL = "public, max-age=60, s-maxage=60";
    static final String CACHE_CONTROL_UNKEYED = "private, no-store";
    static final String VARY = "Origin, Referer";

    private final ShopWideDiscountService service;

    public StorefrontShopDiscountController(ShopWideDiscountService service) {
        this.service = service;
    }

    @GetMapping("/shop-discount")
    public ResponseEntity<CustomApiResponse<PublicShopDiscountResponse>> currentShopDiscount(HttpServletRequest request) {
        boolean keyed = TenantResolutionFilter.tenantSignalIsOrigin(request);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, keyed ? CACHE_CONTROL : CACHE_CONTROL_UNKEYED)
                .header(HttpHeaders.VARY, VARY)
                .body(CustomApiResponse.success(service.getPublicCurrent().orElse(null)));
    }
}
