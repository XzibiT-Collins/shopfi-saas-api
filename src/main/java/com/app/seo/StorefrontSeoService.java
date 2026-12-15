package com.app.seo;

import com.app.enums.CurrencyCode;
import com.app.exception.ResourceNotFoundException;
import com.app.repository.CategoryRepository;
import com.app.repository.ProductRepository;
import com.app.repository.StoreSettingsRepository;
import com.app.service.CatalogCaches;
import com.app.tenancy.TenantContext;
import com.app.tenancy.TenantLinkBuilder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.function.Supplier;

/**
 * SEO-01: the public, read-only SEO facts of the CURRENT tenant (bound by the tenant filter; an unknown, suspended or
 * otherwise unavailable store never reaches this service). Sitemap rows and the listed-product count are cached in the
 * tenant-prefixed {@link CatalogCaches#PUBLIC_LISTINGS} cache under {@code sitemap:*} keys, so every catalog write that
 * already evicts the public catalog (product, category, stock, discount writes) evicts them too. The owner's SEO text
 * and the canonical origin are read per call (one singleton row, one master row), so a save or a domain verification
 * shows at once.
 */
@Slf4j
@Service
public class StorefrontSeoService {

    /** Most rows in one sitemap page; the storefront splits its sitemap index into files of this size (< 50,000). */
    public static final int SITEMAP_PAGE_MAX = 5000;
    static final String STORE_CURRENCY = CurrencyCode.GHS.name();
    public static final String PAGE_NOT_FOUND = "Sitemap page not found.";

    private final ProductRepository products;
    private final CategoryRepository categories;
    private final StoreSettingsRepository settings;
    private final TenantLinkBuilder links;
    private final CacheManager cacheManager; // null in plain unit tests: no caching

    public StorefrontSeoService(ProductRepository products, CategoryRepository categories, StoreSettingsRepository settings,
                                TenantLinkBuilder links,
                                @org.springframework.beans.factory.annotation.Autowired(required = false) CacheManager cacheManager) {
        this.products = products;
        this.categories = categories;
        this.settings = settings;
        this.links = links;
        this.cacheManager = cacheManager;
    }

    @Transactional(readOnly = true)
    public StorefrontSeoResponse summary() {
        long count = listedCount();
        StoreSeoRow seo = settings.findSeo().orElse(null);
        String slug = TenantContext.getSlug();
        String name = TenantContext.getDisplayName();
        if (name == null || name.isBlank()) {
            name = slug;
        }
        String origin = links.origin(slug).orElse(null);
        return new StorefrontSeoResponse(name, origin, seo != null ? seo.getSeoTitle() : null,
                seo != null ? seo.getSeoDescription() : null, STORE_CURRENCY, count, count > 0);
    }

    /**
     * One page of {@link #SITEMAP_PAGE_MAX} rows. The page size is fixed (any requested size is ignored), so the cache
     * key space is bounded by the number of real pages. A page outside {@code [0, lastPage]} (lastPage from the cached
     * listed-product count; page 0 always exists, empty for an empty store) is a 404 WITHOUT a query or a cache entry:
     * no int overflow of the offset, no O(N) OFFSET scan, no cache filling with made-up page numbers.
     */
    @Transactional(readOnly = true)
    public SitemapPage productPage(long page) {
        long count = listedCount();
        long pages = Math.max(1, (count + SITEMAP_PAGE_MAX - 1) / SITEMAP_PAGE_MAX);
        if (page < 0 || page >= pages || page > Integer.MAX_VALUE) {
            throw new ResourceNotFoundException(PAGE_NOT_FOUND);
        }
        int p = (int) page; // an existing page: its offset is at most the listed-product count
        return cached("sitemap:products:" + p, SitemapPage.class, () -> {
            Page<SitemapEntry> rows = products.findSitemapEntries(PageRequest.of(p, SITEMAP_PAGE_MAX));
            return new SitemapPage(List.copyOf(rows.getContent()), p, SITEMAP_PAGE_MAX, rows.getTotalElements(),
                    rows.getTotalPages());
        });
    }

    private long listedCount() {
        return cached("sitemap:count", Long.class, products::countByIsActiveTrueAndIsEnlistedTrue);
    }

    @SuppressWarnings("unchecked")
    @Transactional(readOnly = true)
    public List<SitemapEntry> categoryEntries() {
        return cached("sitemap:categories", List.class, () -> List.copyOf(categories.findSitemapEntries()));
    }

    /** Read-through on the tenant-prefixed public listings cache; a value of another type is a miss (and replaced). */
    private <T> T cached(String key, Class<T> type, Supplier<T> load) {
        Cache cache = cacheManager == null ? null : cacheManager.getCache(CatalogCaches.PUBLIC_LISTINGS);
        if (cache != null) {
            Cache.ValueWrapper hit = cache.get(key);
            if (hit != null && type.isInstance(hit.get())) {
                return type.cast(hit.get());
            }
        }
        T fresh = load.get();
        if (cache != null) {
            cache.put(key, fresh);
        }
        return fresh;
    }
}
