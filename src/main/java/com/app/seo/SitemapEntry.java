package com.app.seo;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * SEO-01: one sitemap row, exactly the two public fields (the slug the storefront already links to, and when it last
 * changed). Cached in the tenant-prefixed public catalog cache, hence Serializable.
 */
public record SitemapEntry(String slug, LocalDateTime updatedAt) implements Serializable {
    private static final long serialVersionUID = 1L;
}
