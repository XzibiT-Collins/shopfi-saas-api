package com.app.seo;

import com.app.exception.ResourceNotFoundException;
import com.app.repository.CategoryRepository;
import com.app.repository.ProductRepository;
import com.app.repository.StoreSettingsRepository;
import com.app.service.CatalogCaches;
import com.app.tenancy.TenantLinkBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEO-01 review S1: product sitemap pages have a fixed size; the valid range comes from the (cached) listed-product
 * count, and a page outside it is a 404 before any row query and without a cache entry.
 */
class StorefrontSeoServiceTest {

    private final ProductRepository products = mock(ProductRepository.class);
    private final ConcurrentMapCacheManager caches = new ConcurrentMapCacheManager();
    private StorefrontSeoService service;

    @BeforeEach
    void setUp() {
        service = new StorefrontSeoService(products, mock(CategoryRepository.class), mock(StoreSettingsRepository.class),
                mock(TenantLinkBuilder.class), caches);
        when(products.findSitemapEntries(any(Pageable.class))).thenAnswer(inv -> {
            Pageable p = inv.getArgument(0);
            return new PageImpl<>(List.of(new SitemapEntry("p" + p.getPageNumber(), LocalDateTime.now())), p, 12_001);
        });
    }

    @Test
    void the12001stProductIsOnPage2_andPage3DoesNotExist() {
        when(products.countByIsActiveTrueAndIsEnlistedTrue()).thenReturn(12_001L);
        SitemapPage last = service.productPage(2);
        assertThat(last.page()).isEqualTo(2);
        assertThat(last.size()).isEqualTo(StorefrontSeoService.SITEMAP_PAGE_MAX);
        assertThat(last.totalPages()).isEqualTo(3);
        verify(products).findSitemapEntries(PageRequest.of(2, StorefrontSeoService.SITEMAP_PAGE_MAX));
        assertThatThrownBy(() -> service.productPage(3)).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void outOfRangePagesNeverQueryRowsNorCreateCacheEntries() {
        when(products.countByIsActiveTrueAndIsEnlistedTrue()).thenReturn(10L);
        for (long page : new long[]{-1, 1, 429_497, Integer.MAX_VALUE, Long.MAX_VALUE}) {
            assertThatThrownBy(() -> service.productPage(page)).as("page %d", page).isInstanceOf(ResourceNotFoundException.class);
        }
        verify(products, never()).findSitemapEntries(any(Pageable.class));
        var cache = caches.getCache(CatalogCaches.PUBLIC_LISTINGS);
        @SuppressWarnings("unchecked")
        java.util.Map<Object, Object> stored = (java.util.Map<Object, Object>) cache.getNativeCache();
        assertThat(stored.keySet()).containsExactly((Object) "sitemap:count");
        // the count itself is read once and reused for every range check
        verify(products, times(1)).countByIsActiveTrueAndIsEnlistedTrue();
    }

    @Test
    void anEmptyStoreHasPage0Only() {
        when(products.countByIsActiveTrueAndIsEnlistedTrue()).thenReturn(0L);
        assertThat(service.productPage(0).page()).isZero();
        assertThatThrownBy(() -> service.productPage(1)).isInstanceOf(ResourceNotFoundException.class);
    }
}
