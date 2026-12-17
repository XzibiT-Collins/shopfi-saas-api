# Storefront SEO API (SEO-01)

Public, anonymous, read-only endpoints the storefront server uses for meta tags, canonical URLs, structured data
(JSON-LD), `robots.txt` and the sitemap, plus the admin endpoint for the store owner's SEO text. The tenant is resolved
like every storefront read (Origin, fallback Referer; `X-Tenant-ID` outside prod only).

They expose nothing the storefront does not already show: product and category slugs (only ACTIVE + LISTED products,
only categories that show one), when each last changed, the store name and the owner's SEO text.

## Unavailable stores

Answered by the tenant filter before any controller, as for every storefront read: unknown host **404**, SUSPENDED
**423**, any other non-ACTIVE status (provisioning, failed) **404**, no tenant signal **400**. The storefront maps all of
them to its branded 404 (with `noindex`), an empty `robots.txt` disallow-all, and a 404 sitemap.

## Caching

`Cache-Control: public, max-age=300, s-maxage=300` and `Vary: Origin, Referer` when the tenant came from `Origin`;
`private, no-store` otherwise (as the theme, THEME-04c). Server-side, sitemap rows and the listed-product count live in
the tenant-prefixed public catalog cache (`publicCustomerProductListings`, keys `sitemap:*`), which every catalog write
already evicts. The public product page cache is `productDetailsPageV3` (renamed in SEO-01, and again in MEDIA-01, so entries of the previous
response shape are never read after a deploy). The owner's SEO text and the canonical origin are read per request.

## `GET /api/v1/storefront/seo`

```json
{ "description": null, "data": {
  "storeName": "Acme Bakery",
  "canonicalOrigin": "https://shop.acme.com",
  "seoTitle": "Fresh bread in Accra",
  "seoDescription": "Sourdough, buns and pastries baked every morning.",
  "currency": "GHS",
  "listedProductCount": 42,
  "indexable": true
} }
```

- `storeName`: `master.tenants.display_name` (the slug when blank).
- `canonicalOrigin`: `https://<custom domain>` while that domain is VERIFIED, else `https://<slug>.<TENANT_BASE_DOMAIN>`
  (scheme `onboarding.public-scheme`). Built from tenant data only, never from a request header. `null` when neither can
  be derived (development with no base domain): the storefront then omits canonical URLs and the sitemap.
- `seoTitle` / `seoDescription`: plain text or `null`.
- `currency`: the store currency, ISO 4217 (GHS today).
- `listedProductCount`: active AND listed products (the public listing's `totalElements`).
- `indexable`: `listedProductCount > 0`. An empty store (e.g. a fresh trial) is `noindex` with an empty sitemap.

## `GET /api/v1/storefront/sitemap/products?page=0`

Active and listed products only, ordered by id (pages never overlap). Every page holds 5000 rows (`size` is fixed; a
`size` parameter is ignored). `page` is 0-based; the pages are `0 .. totalPages-1`, from the cached listed-product
count, and page 0 always exists (empty for an empty store). Any other page (negative, beyond the last, or large enough
to overflow an offset) is **404** `Sitemap page not found.`, answered before any row query and never cached, so made-up
page numbers cannot fill the cache. A non-numeric `page` is 400.

```json
{ "data": { "content": [ { "slug": "sourdough-loaf-1a2b3c4d", "updatedAt": "2026-12-01T10:00:00" } ],
            "page": 0, "size": 5000, "totalElements": 1, "totalPages": 1 } }
```

`updatedAt` is the row's last change (its creation time when never updated), a local date-time without zone.

## `GET /api/v1/storefront/sitemap/categories`

Categories that show at least one active, listed product, ordered by id: `[{ "slug": "...", "updatedAt": "..." }]`.

## Public product page additions (`GET /api/v1/product/{slug}`)

`ProductDetailsPageResponse` gains `brand`, `categorySlug`, `priceAmount` (number, the effective price),
`currency`, `seoTitle`, `seoDescription`, `imageAlt` (all nullable). No stock count, and no SKU: the SKU has been a
hidden value since SEC-03b, so the storefront's Product structured data carries no `sku` (owner decision pending).

## Owner SEO text (admin)

`GET /api/v1/admin/store-seo` and `PUT /api/v1/admin/store-seo` (ADMIN of the store; not plan-gated), body and answer
`{ "seoTitle": string|null, "seoDescription": string|null }`.

Product fields on `POST /api/v1/product/add-product` and `PUT /api/v1/product/update/{id}` (multipart): `seoTitle`,
`seoDescription`, `imageAlt`. On update an ABSENT field keeps the stored value and a blank one clears it; a new
`productImage` sent WITHOUT `imageAlt` clears the stored alt text (it described the old photo; the storefront then uses
the product name). The admin `ProductDetails` answer echoes all three.

## Text rules (`SeoText`)

One line of plain text: C0/C1 control characters and invisible format characters (zero-width, bidi overrides, BOM) are
removed, whitespace runs (line breaks and U+2028/U+2029 included) become one space, the result is trimmed, blank means
none. Markup is kept as typed and escaped by the renderer. Hard limits (checked on the submitted text, 400 with the
field named): SEO title 70 (the admin UI warns above 60), meta description 160, image alt text 150. Stored in tenant
migration V52 (`store_settings.seo_title/seo_description`, `products.seo_title/seo_description/image_alt`, all nullable).
