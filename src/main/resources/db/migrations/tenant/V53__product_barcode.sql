-- BARCODE-01: an optional barcode per product row (each unit SKU has its own), for the walk-in register's scanner and
-- the exact-code lookup (GET /api/v1/product/admin/lookup). The API stores the canonical form only (ProductBarcode):
-- trimmed, GS1 check digit verified for 8/12/13/14 digits, a 12-digit UPC-A stored as the 13-digit EAN-13 with a
-- leading 0, any other code 1..64 printable ASCII characters kept as typed. NULL = no barcode.
-- Unique per store (this is a tenant schema) among the non-null values, compared case-insensitively (a Code 39 /
-- Code 128 label "ab-12" and "AB-12" are the same code; digits are unaffected by lower()). The API checks first and
-- answers 409 BARCODE_IN_USE; this index decides a race between two saves (the loser gets the same 409).
-- Additive and re-runnable (IF NOT EXISTS), like V50/V52: replay tests delete history rows and run later migrations again.
-- Numbered V53: the next tenant version above every applied one (V52; Flyway runs with outOfOrder=false).
ALTER TABLE products ADD COLUMN IF NOT EXISTS barcode VARCHAR(64);

CREATE UNIQUE INDEX IF NOT EXISTS uq_products_barcode_lower ON products (lower(barcode)) WHERE barcode IS NOT NULL;
