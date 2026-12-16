-- SEO-01: owner-editable search-engine text.
--   * store_settings (the singleton row of V8): the store's SEO title and meta description, shown in the storefront
--     home page's <title> / <meta name="description">; NULL = fall back to the store name and tagline.
--   * products: an optional SEO title and meta description per product page, and the alt text of the product image
--     (NULL = the storefront falls back to the product name).
-- Plain text only: the API strips control characters and enforces the same limits (SeoText) before saving; the
-- storefront escapes on render. The lengths here are the hard limits (title 70, description 160, alt text 150).
-- Additive and re-runnable (IF NOT EXISTS), like V50: replay tests delete history rows and run later migrations again.
-- Numbered V52: the next tenant version above every applied one (V51; Flyway runs with outOfOrder=false).
ALTER TABLE store_settings
    ADD COLUMN IF NOT EXISTS seo_title       VARCHAR(70),
    ADD COLUMN IF NOT EXISTS seo_description VARCHAR(160);

ALTER TABLE products
    ADD COLUMN IF NOT EXISTS seo_title       VARCHAR(70),
    ADD COLUMN IF NOT EXISTS seo_description VARCHAR(160),
    ADD COLUMN IF NOT EXISTS image_alt       VARCHAR(150);
