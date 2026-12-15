package com.app.controller;

import com.app.dto.CustomApiResponse;
import com.app.seo.SitemapEntry;
import com.app.seo.SitemapPage;
import com.app.seo.StorefrontSeoResponse;
import com.app.seo.StorefrontSeoService;
import com.app.tenancy.TenantResolutionFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * SEO-01: public, anonymous, read-only SEO data of the tenant resolved from the request (contract:
 * {@code docs/api/storefront-seo.md}). The storefront server calls these to build meta tags, canonical URLs, structured
 * data, robots.txt and the sitemap. They expose nothing the storefront does not already show: product and category
 * slugs (only ACTIVE + LISTED products, only categories showing one), their last-change time, the store name and the
 * owner's SEO text. An unknown, suspended or unavailable store is answered by the tenant filter (404 / 423) before this.
 *
 * <p>Caching mirrors the theme (THEME-04c): shared-cacheable only when the tenant came from the {@code Origin} header
 * (the key a shared cache varies on); otherwise {@code private, no-store}.
 */
@RestController
@RequestMapping("/api/v1/storefront")
public class StorefrontSeoController {

    static final String CACHE_CONTROL = "public, max-age=300, s-maxage=300";
    static final String CACHE_CONTROL_UNKEYED = "private, no-store";
    static final String VARY = "Origin, Referer";

    private final StorefrontSeoService service;

    public StorefrontSeoController(StorefrontSeoService service) {
        this.service = service;
    }

    @GetMapping("/seo")
    public ResponseEntity<CustomApiResponse<StorefrontSeoResponse>> seo(HttpServletRequest request) {
        return ok(request, service.summary());
    }

    @GetMapping("/sitemap/products")
    public ResponseEntity<CustomApiResponse<SitemapPage>> products(HttpServletRequest request,
                                                                  @RequestParam(defaultValue = "0") int page,
                                                                  @RequestParam(defaultValue = "" + StorefrontSeoService.SITEMAP_PAGE_MAX) int size) {
        return ok(request, service.productPage(page, size));
    }

    @GetMapping("/sitemap/categories")
    public ResponseEntity<CustomApiResponse<List<SitemapEntry>>> categories(HttpServletRequest request) {
        return ok(request, service.categoryEntries());
    }

    private static <T> ResponseEntity<CustomApiResponse<T>> ok(HttpServletRequest request, T body) {
        boolean keyed = TenantResolutionFilter.tenantSignalIsOrigin(request);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, keyed ? CACHE_CONTROL : CACHE_CONTROL_UNKEYED)
                .header(HttpHeaders.VARY, VARY)
                .body(CustomApiResponse.success(body));
    }
}
