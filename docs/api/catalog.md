# Catalog: product API, family codes and delete (ORD-02c, API-03, CAT-05)

The first part documents the product endpoints (API-03: money as numbers, validation, delete, search, featured). The second
part, from "Family codes and SKUs", documents product create and family codes (ORD-02c). Responses use the envelope of
[errors.md](errors.md); see `documentation/complex-sku-stock-conversion.md` for the family / variant model.

## Product endpoints (`/api/v1/product`)

| Route | Auth | Notes |
|---|---|---|
| `POST /add-product` | ADMIN | `multipart/form-data` only |
| `PUT /update/{productId}` | ADMIN | `multipart/form-data` only; last write wins (no version check) |
| `DELETE /delete/{productId}` | ADMIN | see "Deleting a product" |
| `GET /main/{productId}` | ADMIN | `ProductDetails` |
| `PUT` / `DELETE /admin/{productId}/discount` | ADMIN | product discount |
| `GET /admin/listing`, `GET /admin/search` | ADMIN / ADMIN + FRONT_DESK | admin rows |
| `GET /admin/lookup?code=` | ADMIN + FRONT_DESK (exactly as `/admin/search`) | one admin row by exact barcode, then SKU (BARCODE-01) |
| `POST /admin/{productId}/images`, `PUT` / `DELETE /admin/{productId}/images/{imageId}`, `PUT /admin/{productId}/images/order` | ADMIN | additional images (MEDIA-01), see "Product gallery" |
| `GET /featured`, `/listing`, `/search`, `/by-ids`, `/{slug}` | none | storefront, public rows |

### Request: `ProductRequest` (create and update, multipart form fields)

| Field | Rule |
|---|---|
| `productName` | required, not blank |
| `currency` | required, a supported currency code |
| `sellingPrice`, `costPrice` | required decimals, **`>= 0`** (a negative value is `400`) |
| `lowStockThreshold` | optional integer, **`>= 0`** |
| `conversionFactor` | optional integer, **`>= 1`** |
| `categoryId`, `familyId`, `uomCode`, `brand`, `size`, descriptions, `isNewProduct`, `isActive`, `isEnlisted`, `isFeatured` | optional, as before |
| `productImage` | optional file, see below |
| `barcode` | optional text, see "Barcodes (BARCODE-01)": on update **absent keeps** the stored barcode, an **empty / blank value clears** it |

A violated rule answers `400` with `description: "Validation failed"` and `data` = `{ "<field>": "<message>" }` for every
violated field. Prices are stored with 2 decimals (half-even rounding), as before.

**Content type.** `add-product` and `update` take `multipart/form-data` only. A JSON (or any other) body is **`415`**
`{"description": "Unsupported content type"}` (it used to be a `500`).

**Product image** (create and update). The type is decided from the file's magic bytes, never from its name or declared
content type: only **PNG, JPEG and WebP** are accepted, anything else (SVG, HTML, PDF, GIF, a renamed file) is
**`400`** `"Product image must be a PNG, JPEG or WebP image"`. The size cap is **5 MB**: larger is **`413`**
`"Product image must be at most 5 MB"` (the request as a whole is capped at 12 MB). Both are decided before anything is
uploaded or saved. If the image storage fails (network error, no URL returned) the answer is **`502`**
`data.code = IMAGE_UPLOAD_FAILED` `"Image storage is unavailable; nothing was saved"` and **nothing is written**; it used to
save the product with an empty image URL and answer `200`.

**What the magic-byte check does not prove (polyglots).** The check looks at the first bytes only (PNG signature, JPEG
`FF D8 FF`, WebP `RIFF....WEBP`) and does not decode the image. A file that starts with a valid JPEG header and carries
something else after it (HTML, script, an archive: a *polyglot*) is therefore accepted. This is a known, accepted limit,
not a bug: the file is never served from the API's own origin or as a document. It is handed to the image storage
(Cloudinary), which decodes and RE-PROCESSES every upload (re-encodes it as an image and serves it from its own domain
with an image content type), so trailing payload bytes do not survive. That storage re-processing is the mitigation; do
not add any code path that stores or serves the uploaded bytes unchanged. Branding uploads (`theme-contract.md` 7.2)
additionally read the pixel dimensions from the header and have the same limit and the same mitigation.

### Response: `ProductDetails`

Display strings are unchanged (`sellingPrice` "GHS 45.00" is the effective, discounted price; `originalPrice` the
pre-discount one; `costPrice` the cost). **Clients must not parse them**: the same values are now also given as numbers.

| Field | Type | Meaning |
|---|---|---|
| `sellingPriceAmount` | number | effective (discounted) selling price, 2 decimals |
| `originalPriceAmount` | number | pre-discount selling price (equal to `sellingPriceAmount` when not on sale) |
| `costPriceAmount` | number or `null` | cost price; `null` when the product has none (`costPrice` then reads `"0.00"`) |
| `currency` | string or `null` | currency code of the prices |
| `category` | object or `null` | `{categoryId, categoryName, description, slug}`; `slug` was always `null` here before API-03 |

All other fields (`productId`, `productName`, `stockQuantity`, `isActive`, `slug`, ...) are as before.

### Pack size fields (SC-BE-01, read only, admin only)

For the Stock conversion screen. Added to the admin rows only: `ProductListing` (`GET /product/admin/listing`,
`GET /product/admin/search`) and `ProductDetails` (`GET /product/main/{productId}`, which also is what `add-product`,
`update/{id}` and the discount routes answer). **No migration and no behaviour change**: the values are the existing
`products.family_id`, `is_base_unit`, `conversion_factor` and the code of `unit_of_measure_id`.

| Field | Type | Meaning |
|---|---|---|
| `familyId` | number or `null` | id of the product family (the same value as `familyId` in `ProductRequest`) |
| `isBaseUnit` | boolean or `null` | `true` for the family's base unit (UoM `EA`, factor 1), `false` for a bulk unit such as a BOX |
| `conversionFactor` | integer or `null` | base units in one of this product (BOX of 6 = `6`; base unit = `1`), always `>= 1` when set |
| `uomCode` | string or `null` | code of the product's unit of measure (`EA`, `BOX`, `DOZEN`, `PAIR`, ...); also `null` if a family member has no UoM row |

All four keys are always present. **A product with no family reports all four as `null`** (even though the database
holds the defaults `is_base_unit = true`, `conversion_factor = 1`): without a family there is no pack to convert.

`GET /admin/stock-conversions/reverse/{sourceProductId}/variants` (ADMIN, FRONT_DESK with `STOCK_CONVERSION`) keeps
`variantId`, `variantSku`, `variantName` and **adds** `conversionFactor` (integer, the target pack's factor, the number
the reverse conversion's quantity must be a multiple of), `stockQuantity` (integer, never null) and `uomCode` (string or
`null`). Unchanged errors: 400 for a source that is not a base unit or has no family, 404 for an unknown source.

**Public responses are unchanged**: `GET /product/listing`, `/search`, `/featured`, `/by-ids` (`PublicProductListing`)
and `GET /product/{slug}` (`ProductDetailsPageResponse`) do not carry these fields (pinned by exact key sets in
`ProductPackSizeIntegrationTest`). Access rules are unchanged (see `authorization-matrix.md`; no row changes).

Example, base unit and a BOX of 6 of the same family (listing / detail rows, other fields omitted):

```json
{ "productId": 12, "stockQuantity": 40, "familyId": 4, "isBaseUnit": true,  "conversionFactor": 1, "uomCode": "EA" }
{ "productId": 13, "stockQuantity": 7,  "familyId": 4, "isBaseUnit": false, "conversionFactor": 6, "uomCode": "BOX" }
{ "productId": 20, "stockQuantity": 3,  "familyId": null, "isBaseUnit": null, "conversionFactor": null, "uomCode": null }
```

Variants of base unit 12: `[{ "variantId": 13, "variantSku": "ORD-123-BOX", "variantName": "Oil Box", "conversionFactor": 6, "stockQuantity": 7, "uomCode": "BOX" }]`

### Barcodes (BARCODE-01)

Each product row (each unit SKU: the EA and the BOX of a family are separate rows) may have **one optional barcode**,
unique within the store (tenant migration `V53__product_barcode`: nullable `products.barcode VARCHAR(64)` and the partial
unique index `uq_products_barcode_lower` on `lower(barcode)` where it is not null). Two stores may use the same barcode.

**Canonical form.** The server normalises on write and on lookup (`ProductBarcode`), so the client sends what the scanner
typed and never needs to normalise:

* surrounding whitespace is removed; nothing left means "no barcode" (`null`);
* all ASCII digits with **8, 12, 13 or 14** of them (EAN-8, UPC-A, EAN-13, GTIN-14): the GS1 mod-10 check digit must be
  right, else `400 BARCODE_INVALID`. A 12-digit **UPC-A is stored as the 13-digit EAN-13 with a leading 0**, so
  `012345678905` and `0012345678905` are the same code (both store and find `0012345678905`);
* anything else (Code 128 / Code 39 style, or digits of another length): **1..64 printable ASCII characters** (space to
  `~`; inner spaces allowed), stored as typed (case kept) and compared **case-insensitively** (`ab-12` = `AB-12`).

**Create / update** (`POST /add-product`, `PUT /update/{productId}`, multipart field `barcode`): create stores the canonical
value (absent or blank = none). Update: the field **absent keeps** the stored barcode, **present and blank clears** it,
anything else replaces it (re-sending the product's own barcode, in any spelling, is not a conflict). Checked before the
image upload and before anything is written:

| Status | `data.code` | `description` (examples) | When |
|---|---|---|---|
| 400 | `BARCODE_INVALID` | `Check digit is wrong - re-scan or retype the barcode`; `Barcode must be at most 64 characters`; `Barcode may only contain letters, digits, spaces and standard symbols (printable ASCII)` | the value breaks a rule above |
| 409 | `BARCODE_IN_USE` | `Barcode already used by "Cola 50cl" (SKU COL-123-EA)` | another product of this store has the barcode (case-insensitive). Two saves racing for the same barcode: the unique index refuses the second one and it gets the same 409 (if the holder vanished meanwhile: `Barcode already used by another product`). Nothing is saved |

Both bodies are the `ApiCodeException` envelope: `{"description": "<message>", "data": {"code": "<CODE>"}}` (no other `data`
keys). The 409 names the product (name and SKU) because only staff who can edit products reach these routes.

**Where it is shown.** `barcode` (string or `null`, always present) is in the admin rows only: `ProductListing`
(`GET /admin/listing`, `GET /admin/search`, `GET /admin/lookup`) and `ProductDetails` (`GET /main/{productId}` and the
answers of `add-product`, `update/{id}` and the discount routes). The public responses (`PublicProductListing`,
`ProductDetailsPageResponse`: `/listing`, `/search`, `/featured`, `/by-ids`, `/{slug}`) never carry it.

### Exact code lookup (BARCODE-01)

`GET /api/v1/product/admin/lookup?code=<string>` for the walk-in register's scanner and for "Enter" in its search box.
Access is exactly that of `GET /admin/search`: `ADMIN` or `FRONT_DESK` by role (no front-desk permission needed); anonymous
`401`, `CUSTOMER` `403`, a token of another store is anonymous (`401`). Tenant scoped like every product query: a store
never finds another store's barcode or SKU. Not exempt from the first-payment lock (like `/admin/search`).

* `code` is trimmed and must then be 1..64 printable ASCII characters, else `400 BARCODE_INVALID`
  (`Enter a barcode or SKU of at most 64 characters`, or the printable-ASCII message above). Without the `code`
  parameter at all: the standard `400 "Missing required parameter: code."` (no `data.code`).
* Match order, first match wins: **(1)** a product whose barcode equals the normalised code (UPC-A finds the stored EAN-13,
  text codes ignore case); **(2)** a product whose SKU equals the code ignoring case. A code of 8/12/13/14 digits with a
  wrong check digit is **not** a 400 here: it cannot be a stored barcode, so only step (2) can match it.
* Inactive, unlisted and out-of-stock products are returned exactly as the admin search returns them; the register applies
  its own rules (`isActive`, `isOutOfStock`, `stockQuantity`).
* `200`: `data` is ONE product with exactly the shape of one `content` item of `GET /admin/search` (`ProductListing`,
  `barcode` included). Real response from `ProductBarcodeIntegrationTest` (line breaks added):

```json
{"description":null,"data":{"productId":8,"productName":"Qbc Cola","productShortDescription":null,"productImageUrl":null,
 "categoryName":"","price":"GHS 7.50","originalPrice":"GHS 7.50","onSale":false,"discountPercentage":0.00,
 "discountEndsAt":null,"isOutOfStock":true,"isActive":false,"isEnlisted":false,"slug":"qbc-colafd799071",
 "stockQuantity":0,"familyId":8,"isBaseUnit":true,"conversionFactor":1,"uomCode":"EA","barcode":"0012345678905"}}
```

* `404`: `{"description": "No product has this barcode or SKU", "data": {"code": "PRODUCT_CODE_NOT_FOUND"}}`. Nothing else
  is revealed. The code is never logged by this route.

### Deleting a product

`DELETE /api/v1/product/delete/{productId}` answers `204`.

* A product created with `isNewProduct=true` is the **base unit of its own family**. It used to always answer `409` (the
  family points at its base unit and had no cascade). Now the family is deleted **with** its base unit when that product
  is the family's only member (one transaction).
* A base unit whose family still has other units (variants such as BOX): **`409`**, `data.code = FAMILY_HAS_VARIANTS`.
  Nothing is changed; delete the variants first, then the base unit.
* A variant (non-base unit) deletes on its own.
* A product that is referenced elsewhere (in a cart, an order, an inventory layer / movement, a stock transfer or a stock
  conversion) still answers the generic `409 "A constraint violation occurred"` and **nothing is deleted** (the family
  included). Deactivate such a product (`isActive=false`) instead.
* An unknown id is a no-op `204` (the delete is idempotent). The public catalog caches are cleared.
* Lock order (CAT-06 note): the hard delete locks the product row first, then hits the `cart_items` foreign key, while a
  checkout settlement deletes the cart lines first and then locks products. The two can wait on each other; the database
  resolves it by aborting one transaction and the settlement is retried, the delete answers its `409`/`503`. Harmless, so the
  order is documented rather than changed.

### Storefront search (CAT-05)

`GET /product/search?searchTerm=...` (and the admin `GET /product/admin/search`): the term is **literal text**. It is trimmed
(leading and trailing whitespace, a blank term means "no filter") and `%`, `_` and `\` in it are escaped, so `50%` finds
names containing the characters "50%" and a lone `%` or `_` matches only names that contain that character; they are no
longer wildcards. The match is a case-insensitive "contains" on the product name (the admin search also on the SKU).

### Featured shelf (CAT-05)

`GET /product/featured` returns up to 8 featured, active, listed products. `GET /product/featured?inStock=true` returns up
to **8 featured products that are in stock** (stock quantity above zero), so a shelf with sold-out products still fills up.
`inStock=false` (the default) is the unchanged list. Any other value of `inStock` is `400`. Both lists are cached
separately and evicted together with the rest of the public catalog.


<a id="categories-media-01"></a>
### Categories: names and image (MEDIA-01)

Routes (`/api/v1/category`): `POST /add-category` and `PUT /update/{categoryId}` (ADMIN) accept **either** a JSON body
(as before) **or** `multipart/form-data`; `GET /all` (public), `GET /{categoryId}` and `DELETE /delete/{categoryId}` (ADMIN)
are unchanged in shape.

**Names.** Stored as entered: trimmed, inner whitespace collapsed to one space, at most 255 characters (the old forced
UPPER CASE is gone). Uniqueness is **case-insensitive** (`Kids & Baby` and `KIDS & BABY` clash): `409`
`data.code = CATEGORY_NAME_TAKEN`, `"A category with this name already exists."`; also enforced by the unique index
`uq_categories_name_lower` on `lower(name)`, so a race answers the same `409`. Tenant migration
`V54__category_names_and_image` rewrote existing ALL-CAPS names to `initcap` form (`MEN'S SHOES` -> `Men's Shoes`;
names with lower-case letters or no letters untouched). If two names became equal ignoring case, the older category keeps
the name and each later one gets ` (<id>)` appended (`Kids & Baby (3)`). Acronyms become title case (`TV` -> `Tv`): rename
them in the dashboard if needed.

**Multipart fields** (create and update): `categoryName` (required), `description` (required), `imageAlt` (optional, at
most 150 characters, cleaned like product SEO text), `removeImage` (optional `true`, update only), `image` (optional file).
The image follows the product image rules above: PNG/JPEG/WebP by magic bytes else `400`
`"Category image must be a PNG, JPEG or WebP image"`, more than 5 MB `413` `"Category image must be at most 5 MB"`,
storage down `502 IMAGE_UPLOAD_FAILED` with nothing saved. On update: a new `image` replaces the old one (the old file is
deleted from storage after the commit) and takes `imageAlt` (none sent = no alt); `removeImage=true` clears image and alt;
`image` together with `removeImage=true` is `400` `"Send either an image or removeImage, not both."`; `imageAlt` alone
changes the alt (blank clears it); nothing sent keeps both. The JSON body takes `categoryName`, `description`, `imageAlt`,
`removeImage` (no file). Deleting a category deletes its image file after the commit.

**Response** (`CategoryResponse`, admin and public `GET /all`): `categoryId`, `categoryName`, `description`, `slug`,
**`imageUrl`** (string or `null`), **`imageAlt`** (string or `null`).

```json
{ "categoryId": 17, "categoryName": "Qmc Watches", "description": "Qmc fixture", "slug": "qmc-watches",
  "imageUrl": "https://img.test/m1.png", "imageAlt": "Gold watch" }
```

<a id="product-gallery-media-01"></a>
### Product gallery (MEDIA-01)

A product has its **main image** (as before: `productImage` part on create/update, `productImageUrl` + `imageAlt` in
responses) plus **up to 4 additional images**, ordered by `position` 1..4, each with optional alt text (tenant migration
`V55__product_images`: table `product_images`, `ON DELETE CASCADE` with the product, `UNIQUE (product_id, position)`).

Additional images have their own routes, one file per request: the whole request is capped at 12 MB and one image may be
5 MB, so a main image plus four extras cannot travel in one create/update request. Every route is ADMIN only and answers
the product's full list of additional images in position order (`[{imageId, url, alt, position}]`).

| Route | Body | Effect |
|---|---|---|
| `POST /api/v1/product/admin/{productId}/images` | multipart: `image` (required file), `imageAlt` (optional) | appends at position n + 1. A fifth image is `409` `data.code = GALLERY_FULL`, `data.max = 4`, `"A product can have at most 4 additional images; remove one first."` (checked before uploading) |
| `PUT /api/v1/product/admin/{productId}/images/{imageId}` | multipart: `image` (optional), `imageAlt` (optional) | replaces the file and/or the alt; position kept. A new file without `imageAlt` has no alt; `imageAlt` alone changes it (blank clears). Neither: `400` `"Send a new image, alt text, or both."` |
| `PUT /api/v1/product/admin/{productId}/images/order` | JSON `{"imageIds": [11, 9, 10]}` | new order; the list must name every image of the product exactly once, else `400` `data.code = INVALID_IMAGE_ORDER` |
| `DELETE /api/v1/product/admin/{productId}/images/{imageId}` | none | removes it; later images move up (positions stay 1..n) |

Image validation is the product image rule (`400` wrong type, `413` over 5 MB, `502 IMAGE_UPLOAD_FAILED`), with the subject
"Product image". Unknown product (or another store's): `404`; an image that is not this product's: `404`
`data.code = PRODUCT_IMAGE_NOT_FOUND`. `imageAlt` over 150 characters: `400`. A replaced or removed file is deleted from
storage after the commit, as are all gallery files when the product is deleted.

**Where it shows.** `images` (additional images only, position order, `[]` when none; the main image is **not** repeated
in it) is on the admin `GET /main/{productId}` (`ProductDetails`) and the public `GET /{slug}` product page. Listing, search,
featured and by-ids rows keep the main image only. The storefront should show the main image first, then `images`.

```json
"productImageUrl": "https://img.test/main.png",
"imageAlt": "Main vase",
"images": [
  { "imageId": 20, "url": "https://img.test/m1.png", "alt": "Vase top", "position": 1 },
  { "imageId": 21, "url": "https://img.test/m2.png", "alt": null, "position": 2 }
]
```

## Family codes and SKUs

A new product (`isNewProduct=true`) creates a product family with a generated **family code** and its base unit
(`EA`) with SKU `<familyCode>-EA`. Variants added later get `<familyCode>-<uomCode>`.

Family code format: `<PREFIX>-<DIGITS>[-<SIZE>]`

| Part | Rule |
|---|---|
| `PREFIX` | **1 to 3 upper-cased characters** from the brand (or the name when there is no brand): the first character of word 1 + up to two characters of word 2, or up to the first three characters of a single word. Digits and punctuation are kept as they are (`7 Up` gives `7UP`, `A-B` gives `A-B`), and a short word gives a short prefix (`X` gives `X`), so do not assume three letters |
| `DIGITS` | random, zero-padded: **3 digits** (`000`-`999`), or **4 digits** (`0000`-`9999`) when the 3-digit space of that prefix is crowded (ORD-02c) |
| `SIZE` | the `size` field, upper-cased, whitespace removed; omitted when no size |

Examples: `VSP-042-50ML`, `VSP-0420-50ML`, `OUD-007`, `OUD-0007`. Treat the family code and the SKU as **opaque
strings**: do not parse the digits, and do not assume a fixed length. Codes issued before ORD-02c keep their 3 digits;
existing codes and SKUs are never changed.

Allocation (PO decision 2026-11-18):

1. Up to 10 random 3-digit codes are tried, then up to 10 random 4-digit codes. A code is used only when no family has
   it **and** no product already holds its base SKU `<code>-EA` (e.g. a legacy or customised SKU on another family).
2. If all 20 draws are taken: **409 `FAMILY_CODE_UNAVAILABLE`**, nothing is written.
3. Another create can take the same code between the check and the insert. That unique violation (on the family code
   or on the base SKU) is retried **once** in a fresh transaction with fresh draws; if it clashes again:
   **409 `FAMILY_CODE_UNAVAILABLE`**, nothing is written (no family without its product, no product without its family).

```json example:error-409
{
  "description": "Could not allocate a product code for this name/brand; try again or change the name",
  "data": { "code": "FAMILY_CODE_UNAVAILABLE" }
}
```

The `description` is fixed. The client may retry the same request (new random draws) or change the name / brand
(a different prefix). It becomes likely only for a crowded prefix and size: once the 3-digit space (1,000 codes) of one
prefix and size is full, a create is refused with probability `(n / 10,000)^10`, where `n` is the number of families
already sharing that prefix and size (about 0.01% at 4,000, 0.1% at 5,000, 2.8% at 7,000, 35% at 9,000; before the 3-digit
space is full it is practically zero), plus a near-simultaneous clash twice in a row.

Not changed: other constraint violations on create keep the generic `409 "A constraint violation occurred"` (no
`data.code`) and are not retried; adding a variant whose SKU `<familyCode>-<uomCode>` already exists keeps its
`400 "Variant with UOM <code> already exists for this family."`, which two identical concurrent adds also get (the loser's
insert hits the unique SKU; ORD-02d: it used to be the generic 409). A successful create still answers **200** (not 201)
with the product details (`stockKeepingUnit` = `<familyCode>-EA`).

Known limits (ORD-02d, not changed): (1) the image is uploaded before the rows are written, so a create that then fails
(`FAMILY_CODE_UNAVAILABLE`, a constraint violation) leaves that uploaded image in the image storage without a product
pointing at it (there is no clean-up of storage assets yet); (2) a legacy product whose SKU already is `<familyCode>-BOX`
but belongs to no family makes adding a BOX variant to the family with that code fail with the `400 "Variant with UOM BOX
already exists for this family."` although the family has no BOX unit: rename the legacy SKU.
