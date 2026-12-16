package com.app.seo;

import java.io.Serializable;
import java.util.List;

/** SEO-01: a page of {@link SitemapEntry} rows; {@code page} is 0-based like the request parameter. */
public record SitemapPage(List<SitemapEntry> content, int page, int size, long totalElements, int totalPages)
        implements Serializable {
    private static final long serialVersionUID = 1L;
}
