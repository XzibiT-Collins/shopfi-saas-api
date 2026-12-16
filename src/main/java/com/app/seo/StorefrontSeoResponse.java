package com.app.seo;

/**
 * SEO-01: {@code GET /api/v1/storefront/seo}, the store-level facts the storefront needs for its meta tags, canonical
 * URLs, structured data, robots.txt and sitemap. Everything here is already public on the storefront or derived from
 * public facts:
 * <ul>
 *   <li>{@code storeName}: the registered shop name ({@code master.tenants.display_name});</li>
 *   <li>{@code canonicalOrigin}: {@code https://<verified custom domain>}, else {@code https://<slug>.<base domain>}, built
 *       from tenant data only (never a request header); null when neither can be derived (dev with no base domain);</li>
 *   <li>{@code seoTitle} / {@code seoDescription}: the owner's text, null when not set;</li>
 *   <li>{@code currency}: the store currency (ISO 4217);</li>
 *   <li>{@code listedProductCount}: active AND listed products (the public listing's totalElements);</li>
 *   <li>{@code indexable}: false while the store has no listed product (an empty trial store stays out of search).</li>
 * </ul>
 */
public record StorefrontSeoResponse(String storeName, String canonicalOrigin, String seoTitle, String seoDescription,
                                    String currency, long listedProductCount, boolean indexable) {
}
