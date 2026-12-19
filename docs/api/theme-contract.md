# Theme and Section Contract (THEME-03)

Status: **v1 (amended by SF-BE-01: curated theme catalog and light branding, see sections 2.5, 3.2 and 5.2).** Single source of truth for `GET/PUT /api/v1/theme`. Backend tickets THEME-01/02/04 and frontend tickets UI-02/UI-07 build against this file and the machine-readable schema.

| Artifact | Path |
|---|---|
| This document | `backend/docs/api/theme-contract.md` |
| JSON Schema (draft 2020-12), canonical | `backend/docs/api/theme.schema.json` |
| Frontend-consumable copy (byte-identical, asserted by the contract test) | `backend/docs/api/frontend/theme.schema.json` |
| Theme catalog (single source of truth for the selectable themes; the frontend vendors it byte-identical with a sha pin) | `backend/docs/api/frontend/theme-catalog.json` |
| Contract test | `backend/src/test/java/com/app/contract/ThemeContractTest.java` |

The frontend repo should vendor `docs/api/frontend/theme.schema.json` and `docs/api/frontend/theme-catalog.json` (or generate TypeScript types from it, for example with `json-schema-to-typescript`). Never hand-edit the copy; edit the canonical file and the test fails until the copy is refreshed.

All examples below tagged `<!-- example: ... -->` are extracted and validated by the contract test (valid ones must pass, ones tagged `invalid` must fail). Changing the doc and the schema out of step breaks the build.

## 1. Conventions

- Base path `/api/v1`. The tenant is resolved from the browser `Origin` header (fallback `Referer`) exactly as for every other endpoint (TenantResolutionFilter). Server-side callers (Next.js SSR) **must send `Origin: https://<tenant-host>` explicitly**; Node `fetch` does not.
- Responses use the existing envelope `CustomApiResponse`: `{ "description": string|null, "data": T|null }`. For this contract `data` is the **Theme document** (section 3), and `theme.schema.json` validates `data`, not the envelope.
- Frontend calls use `credentials: "include"` for the admin PUT (JWT cookie). The public GET needs no credentials.
- JSON property names are camelCase. Unknown properties are rejected on write (`additionalProperties: false`) and ignored on read (section 8).

## 2. Design tokens

Since SF-BE-01 a tenant does **not** edit tokens: it picks one theme from the curated catalog (section 2.5) and the server writes that theme's resolved tokens into the document. Components consume the tokens as CSS variables (`--color-primary`, `--radius`, ...) and must not hard-code tenant colours.

### 2.1 Colours (`tokens.colors`, all required, `#RRGGBB`)

| Key | Role |
|---|---|
| `primary` | Buttons, links, header accents |
| `onPrimary` | Text/icons on `primary` |
| `accent` | Highlights, sale badges, promo banner |
| `onAccent` | Text/icons on `accent` |
| `background` | Page background |
| `surface` | Cards, footer, panels |
| `text` | Body text |
| `mutedText` | Secondary text |

Format: exactly six hex digits with `#`; 3/8-digit hex, `rgb()`, named colours and `var()` are rejected. The server stores lowercase.

**Accessible-contrast constraints** (WCAG 2.1 relative-luminance contrast ratio, enforced server-side, not expressible in JSON Schema). Each pair must be **>= 4.5:1**:

1. `text` on `background`
2. `text` on `surface`
3. `mutedText` on `background`
4. `mutedText` on `surface`
5. `onPrimary` on `primary`
6. `onAccent` on `accent`

Violation: `400`, `code: "CONTRAST_TOO_LOW"`, `path` of the foreground key (for example `tokens.colors.onPrimary`) and message naming the pair and ratio. Formula: `L = 0.2126R + 0.7152G + 0.0722B` with `c <= 0.03928 ? c/12.92 : ((c+0.055)/1.055)^2.4`; ratio `(Lmax+0.05)/(Lmin+0.05)`. The admin UI should pre-check client-side with the same formula; the server is authoritative.

### 2.2 Typography (`tokens.typography`)

- `headingFont`, `bodyFont`: one of the curated allow-list (exact strings): `system`, `Inter`, `Roboto`, `Open Sans`, `Lato`, `Montserrat`, `Poppins`, `Raleway`, `Nunito`, `DM Sans`, `Source Sans 3`, `Playfair Display`, `Merriweather`, `Lora`, `Cormorant Garamond`. `system` means the platform UI font stack and loads nothing. Frontends load only these families (self-hosted via `next/font`), never an arbitrary name from the payload.
- `baseSizePx`: integer 14..20 (root font size; the rest scales in `rem`).

### 2.3 Radius and spacing

- `radius` enum to px: `none` 0, `sm` 4, `md` 8, `lg` 16, `full` 9999 (pill; cards cap at 24px).
- `spacing` enum density: `compact`, `comfortable`, `spacious`. Base scale (px, 4-pt grid): `4, 8, 12, 16, 24, 32, 48, 64`; multiplier `compact` 0.875, `comfortable` 1, `spacious` 1.25 applied to section padding and grid gaps.

### 2.4 Logo, background and favicon (`assets`)

`logo` and `background` are required and nullable; `favicon` (FAVICON-01) is optional and nullable (a document without it means `null`; GET always returns it).

- `assets.logo`: `null` or `{ url, alt }`. `alt` is 1..80 plain-text chars. `url` is a Cloudinary URL (section 7.2).
- `assets.background`: `null` or `{ url, overlayOpacity? }`. Page background image; `overlayOpacity` 0..0.8 (default 0) draws a `background`-coloured veil for legibility. `tokens.colors.background` is always the fallback colour.
- `assets.favicon` (FAVICON-01): `null` or `{ url }`. The store's own browser-tab and home-screen icon: a square PNG, JPEG or WebP (section 7.2), no alt text (browsers show it in their own UI, never in the page). The storefront links, in this order: the favicon, else the logo, else an icon it draws itself (the store name's first letter on `tokens.colors.primary`). The platform's own icons are never used for a store.

### 2.5 Theme catalog and `themeId` (SF-BE-01)

The selectable themes live in ONE file, `docs/api/frontend/theme-catalog.json` (`{ catalogVersion, defaultThemeId, legacyThemeId, themes: [{ id, name, description, tokens }] }`). The backend loads a byte-identical classpath copy (a test keeps them equal); the frontend vendors the file with a sha pin. Every theme satisfies the six contrast pairs above, and additionally has `accent` >= 4.5:1 on `background` and on `surface`; a test runs the real validator over every theme. All themes share `radius: md`, `spacing: comfortable`, `baseSizePx: 16`, `bodyFont: Inter`; only the eight colours and, for `blush` (Playfair Display) and `sand` (Lora), the heading font differ.

| id | Name | primary | onPrimary | accent | onAccent | background | surface | text | mutedText | headingFont |
|---|---|---|---|---|---|---|---|---|---|---|
| `morrow` | Morrow | `#35432f` | `#ffffff` | `#8a4b1f` | `#ffffff` | `#faf7f0` | `#e8eadc` | `#1f2a1b` | `#4a5444` | Inter |
| `classic` | Classic | `#111827` | `#ffffff` | `#b45309` | `#ffffff` | `#ffffff` | `#f3f4f6` | `#111827` | `#4b5563` | Inter |
| `ocean` | Ocean | `#0f3d5c` | `#ffffff` | `#0b6e75` | `#ffffff` | `#f7fafc` | `#e3edf4` | `#10202d` | `#425666` | Inter |
| `blush` | Blush | `#7a2e4a` | `#ffffff` | `#a24a1f` | `#ffffff` | `#fdf6f4` | `#f6e4e1` | `#2a1a1f` | `#5e4a50` | Playfair Display |
| `sand` | Sand | `#5b3a1e` | `#ffffff` | `#9a3412` | `#ffffff` | `#fbf6ec` | `#efe3cd` | `#2b2013` | `#5a4b38` | Lora |
| `slate` | Slate | `#1e293b` | `#ffffff` | `#2f5fd0` | `#ffffff` | `#f8fafc` | `#e8edf3` | `#0f172a` | `#475569` | Inter |
| `plum` | Plum | `#4a2c6d` | `#ffffff` | `#8a3a8f` | `#ffffff` | `#faf7fc` | `#ece4f3` | `#1f1530` | `#554a66` | Inter |
| `midnight` | Midnight | `#e8d9a8` | `#1a1a14` | `#f0b86a` | `#1a1a14` | `#14161a` | `#1f2329` | `#f2f2ee` | `#b6b9bf` | Inter |

`themeId` (optional top-level string, `^[a-z0-9][a-z0-9-]{0,39}$`) names the selected theme:

- **PUT.** `themeId` must be an id of the table above, otherwise `400` with `data: [{ "path": "themeId", "code": "NOT_ALLOWED_VALUE", ... }]` (a non-string is `WRONG_TYPE`; JSON `null` counts as absent). The server then stores that theme's tokens, **whatever `tokens` the request contained** (tokens are ignored, even malformed ones, and may be omitted). When `themeId` is absent, the tenant keeps its current theme and tokens (so an old client that never sends it cannot change the look).
- **`custom-legacy`** is reserved: it is returned by GET for a tenant that saved its own colours before the catalog existed (the saved tokens are kept exactly) and is **never accepted on PUT** (`400 NOT_ALLOWED_VALUE`). A client editing such a tenant must omit `themeId` to keep the legacy colours, or send a catalog id to replace them (there is no way back).
- **GET** always returns `themeId` (section 5.1 describes how a stored document without one is resolved, in memory, never written). A catalog edit never re-skins stored data: the stored tokens stay until the tenant saves again.


## 3. Theme document

```
Theme {
  schemaVersion: 1                  // integer, const per schema version
  themeId:       string             // optional on PUT, always present on GET (section 2.5)
  revision:      integer >= 0       // server-managed, readOnly, ignored on PUT
  updatedAt:     date-time          // server-managed, readOnly, ignored on PUT
  tokens:        { colors, typography, radius, spacing }   // server-written from the catalog theme
  social:        { instagram?, facebook?, x?, tiktok?, youtube?, whatsapp?, linkedin?, pinterest? }   // optional, section 3.3
  assets:        { logo, background, favicon? }
  pages:         { home: Section[], product: Section[], footer: Section[] }
}
Section { id: string, type: string, props: object, visible: boolean, order: integer }
```

### 3.1 Section registry rules

- `id`: `^[a-z0-9][a-z0-9-]{0,39}$`, unique across the whole document (all slots). Stable identity for React keys and for upload part names (`image.<id>`).
- `type`: one of the v1 types in section 4. Unknown type on write: `400 UNKNOWN_SECTION_TYPE`.
- `order`: integer 0..99. Renderers sort ascending by `order`; array position carries no meaning. Duplicate `order` inside one slot: `400 DUPLICATE_ORDER`.
- `visible`: `false` keeps the section in the document (editable) but it is not rendered.
- `props`: object validated by the type's definition; unknown props rejected on write.

### 3.2 Page slots

| Slot | Rendered on | Allowed types | Max sections |
|---|---|---|---|
| `home` | Storefront home `/` | `hero`, `featured-products`, `category-grid`, `banner`, `rich-text`, `story` | 12 |
| `product` | Product detail page, below the product block | `featured-products`, `banner`, `rich-text` | 6 |
| `footer` | Every page footer | `footer` | 1 |

**Canonical stored form (SF-BE-01, amended by the owner decisions of 2026-11-24).** The storefront layout is fixed in frontend code; the document only carries light branding. On every PUT the server canonicalizes `pages`, `assets` and `social` and returns the canonical document it stored:

| Member | Canonical value | What happens to what the client sent |
|---|---|---|
| `pages.home` | in this order, each optional: `[hero, announcement, story]`. **hero**: id `hero`, `visible: true`, `order: 0`; props kept `heading`, `subheading`, `imageUrl`, `imageAlt`, `ctaLabel`; forced `ctaHref: "/products"` (only when `ctaLabel` is present) and `alignment: "left"`; `overlayOpacity` removed. **announcement** (the strip above the header, section 4.4): type `banner`, id `announcement`, props kept `message`, `linkLabel`, `linkHref`, `dismissible`; forced `tone: "primary"`; `visible` is the enabled flag (kept, default `true`). **story** ("Our story", section 4.7): type `story`, id `story`, props `heading`, `body`; `visible` is the enabled flag (kept, default `true`). `order` is the position (0, 1, 2) | the FIRST `hero`, the FIRST `banner` and the FIRST `story` found anywhere in `pages.home` are used; every other section (further banners/heroes/stories, rich-text, featured-products, category-grid) is dropped; other props are dropped; a type that was not sent is simply absent (`[]` if none) |
| `pages.product` | `[]` | dropped |
| `pages.footer` | `[]`, or one `footer` (id `footer`, `visible: true`, `order: 0`) whose props are ONLY `linkGroups` (section 4.6), present when at least one group was sent | the first `footer` section is used; `tagline`, `copyrightText` and the old `social` array are dropped; empty or missing `linkGroups` gives `[]` |
| `social` | object, section 3.3 (always present, `{}` when none) | replaced when sent (a `null` entry means none and is dropped); when the key is absent from the PUT the stored value is kept (an old client cannot wipe it) |
| `assets.background` | `null` | dropped; a `background` upload part is ignored (nothing is uploaded) |
| `assets.logo` | as sent (validated as before) | unchanged rules |
| `assets.favicon` | as sent (`null` or `{ url }`, validated like the logo URL); always present in the stored document | replaced when sent (`null` removes it); when the key is absent from the PUT the stored value is kept (an old client cannot wipe it) |
| `tokens` | the selected theme's tokens | ignored (section 2.5) |

Forbidden fields are **dropped, not rejected**, so an old client keeps getting `200`; the response shows what was kept. The `image.<id>` hero upload part may carry the id the client gave its hero; the stored id is always `hero`. Everything that is kept is validated with the usual paths, where an index is the position in the canonical array: `pages.home[0]` is the hero when one is present, then the announcement, then the story (an absent type shifts the later indices up); `pages.footer[0]` is the footer. Idempotent: PUTting the returned document back stores the same document with `revision + 1`. The rules below still describe what a *legacy* stored document may contain (GET does not rewrite it) and what the validator accepts.

### 3.3 Social links (`social`, optional top-level object)

A fixed set of platforms, each an optional https URL, at most one per platform (it is an object, so a key occurs once), shown as fixed-design icons in the footer. Keys (enum): `instagram`, `facebook`, `x`, `tiktok`, `youtube`, `whatsapp`, `linkedin`, `pinterest`. Each value must be `https://<host>[/path]` on that platform's own hosts, with no userinfo, no port, no whitespace, no `<>"'\`, at most **256** characters:

| Key | Allowed hosts |
|---|---|
| `instagram` | `instagram.com`, `www.instagram.com` |
| `facebook` | `facebook.com`, `www.facebook.com`, `m.facebook.com` |
| `x` | `x.com`, `www.x.com`, `twitter.com`, `www.twitter.com` |
| `tiktok` | `tiktok.com`, `www.tiktok.com` |
| `youtube` | `youtube.com`, `www.youtube.com`, `m.youtube.com`, `youtu.be` |
| `whatsapp` | `wa.me`, `whatsapp.com`, `www.whatsapp.com`, `api.whatsapp.com`, `chat.whatsapp.com` |
| `linkedin` | `linkedin.com`, `www.linkedin.com` |
| `pinterest` | `pinterest.com`, `www.pinterest.com` |

Errors (path `social.<key>`): a URL that is not https, is on another host (including another platform's), has userinfo or a port, or has a forbidden character is `URL_NOT_ALLOWED`; over 256 characters is `TOO_LONG`; a non-string is `WRONG_TYPE`; a key outside the enum is `UNKNOWN_PROPERTY`; `social` not an object is `WRONG_TYPE` (path `social`). The frontend renders only the icon for the key and `rel="noopener noreferrer"`; it never renders the URL as text.

A type in a slot it is not allowed in: `400 SECTION_NOT_ALLOWED_IN_SLOT`. Document-wide cap 19 sections (12+6+1; a canonical document has at most 4), duplicate ids `400 DUPLICATE_SECTION_ID`.

## 4. v1 section types

All text props are **plain text** (`^[^<>\u0000-\u001F\u007F]*$`): no angle brackets, no control chars, rendered as text. Lengths are in UTF-16 code units as counted by JSON Schema `maxLength`. "link" = same-site path (`/...`, not `//`) or `https://` URL (section 7.3). "image" = Cloudinary URL (section 7.2).

### 4.1 `hero`

| Prop | Type | Required | Limits / default |
|---|---|---|---|
| `heading` | text | yes | 1..80 |
| `subheading` | text | no | 0..200 |
| `imageUrl` | image or null | no | upload part `image.<sectionId>` sets it |
| `imageAlt` | text | no | 0..120 (empty = decorative) |
| `alignment` | `left`/`center`/`right` | no | `center` |
| `overlayOpacity` | number | no | 0..0.8, `0.4` |
| `ctaLabel`, `ctaHref` | text 1..30, link | no | both or neither |

### 4.2 `featured-products`

Renders product cards from existing `ProductListing` data (`productId`, `productName`, `price`, `originalPrice`, `onSale`, `productImageUrl`, `slug`, ...). The frontend resolves data itself from the product API; the section only stores selection rules.

| Prop | Type | Required | Limits / default |
|---|---|---|---|
| `title` | text | no | 0..80 |
| `source` | `featured` / `category` / `manual` | yes | |
| `categoryId` | integer >= 1 | iff `source=category` | `CategoryResponse.categoryId` |
| `productIds` | integer[] | iff `source=manual` | 1..12, unique, `ProductListing.productId` |
| `limit` | integer | no | 1..12, `8` (`featured` = `GET /product/featured`, `category` = `GET /product/search?categoryId=`) |
| `columns` | integer | no | 2..4, `4` |

Forbidden props for the wrong source (for example `productIds` with `source=featured`) fail validation. On the **product** slot the section is a "related products" strip and the frontend excludes the current product. Reference existence: on PUT the server checks every `categoryId`/`productId` exists in the tenant (`400 UNKNOWN_REFERENCE`). At render time ids that no longer exist or are inactive/not enlisted are silently skipped; an empty result hides the section.

### 4.3 `category-grid`

| Prop | Type | Required | Limits / default |
|---|---|---|---|
| `title` | text | no | 0..80 |
| `categoryIds` | integer[] | no | 0..12 unique; empty = all categories (first 12, API order) |
| `columns` | integer | no | 2..4, `3` |
| `showDescription` | boolean | no | `false` |

Uses `CategoryResponse` (`categoryId`, `categoryName`, `description`, `slug`). There is no category image in v1. Same `UNKNOWN_REFERENCE` rule as above.

### 4.4 `banner`

SF-BE-01: the single announcement strip (id `announcement`). `message` 1..160 plain text (`TOO_LONG`), optional link (`linkLabel` 1..30 plus `linkHref` a link, both or neither; `javascript:`, `//host` and other shapes are `URL_NOT_ALLOWED`), `dismissible` kept as stored (a bool, default `false`), `tone` forced to `primary`, `visible` is the enabled flag.

| Prop | Type | Required | Limits / default |
|---|---|---|---|
| `message` | text | yes | 1..160 |
| `tone` | `primary`/`accent`/`neutral` | no | `primary`; maps to token pairs (`primary`/`onPrimary`, `accent`/`onAccent`, `surface`/`text`) so contrast holds by construction |
| `linkLabel`, `linkHref` | text 1..30, link | no | both or neither |
| `dismissible` | boolean | no | `false` (dismissal is client-local only) |

### 4.5 `rich-text`

| Prop | Type | Required | Limits / default |
|---|---|---|---|
| `title` | text | no | 0..80 |
| `body` | restricted Markdown | yes | 1..5000 chars |
| `align` | `left`/`center` | no | `left` |

Allowed Markdown subset: paragraphs, `**bold**`, `*italic*`, headings `##` and `###` only, `-`/`1.` lists (nested up to 3 levels, section 7.1 rule 4a), links `[text](dest)`, hard line breaks. Everything else (raw HTML, images `![]()`, tables, code blocks, `#` h1, blockquotes, HTML entities that decode to `<`) is stripped or rejected per section 7.1.

The storefront's own list of supported and unsupported syntax is `docs/rich-text-supported-syntax.md` in the frontend repository (source of truth for what its renderer draws: for example reference links, autolinks, bare URLs, code spans, blockquotes, tables and setext headings render as literal text). **Entities (THEME-05):** the storefront keeps HTML entities literal (`&amp;` is shown as `&amp;`, `&#60;` as `&#60;`), while the backend validator DECODES them when it checks a link destination (the safe direction: a destination that decodes to a forbidden scheme is rejected even though the storefront would never decode it). Consequently `[x](https://e.com/?a=1&amp;b=2)` is accepted and the stored, rendered `href` keeps the literal `&amp;`: write `&`, not `&amp;`, in a destination.

### 4.6 `footer`

SF-BE-01: only `linkGroups` is kept on write (caps: at most 3 groups, group title 1..30, 1..6 links per group, label 1..30, `href` a link; over-long lists are `TOO_LONG` at `pages.footer[0].props.linkGroups` or `...links`, labels `TOO_LONG` at the label path). The other props below remain valid for legacy documents. Social links moved to the top-level `social` object (section 3.3).

| Prop | Type | Required | Limits / default |
|---|---|---|---|
| `tagline` | text | no | 0..160 |
| `linkGroups` | `{title: text 1..30, links: {label: text 1..30, href: link}[1..6]}[]` | no | 0..3 groups |
| `social` | `{network, url}[]` | no | 0..6; `network` in `facebook, instagram, x, tiktok, youtube, linkedin, whatsapp, pinterest`; `url` must be https on that network's host allow-list (section 7.3) |
| `copyrightText` | text | no | 0..120; empty means render `(c) <year> <store name>` |

### 4.7 `story` ("Our story" block, SF-BE-01)

Plain text only, never Markdown or HTML. Allowed in `pages.home` only.

| Prop | Type | Required | Limits |
|---|---|---|---|
| `heading` | text | yes | 1..80 (`TOO_LONG`, `TOO_SHORT`) |
| `body` | multi-line plain text | yes | 1..**600** characters (`TOO_LONG` above, path `pages.home[i].props.body`); line breaks (`\n`, `\r`, `\t`) allowed and separate paragraphs; angle brackets and other control characters are `UNSAFE_CONTENT` |

`visible: false` hides the block without deleting it (the enabled flag).

## 5. Endpoints

### 5.1 `GET /api/v1/theme`

Public (no auth), tenant from Origin/Referer, cacheable.

Request headers: `Origin` (or `Referer`) required; optional `If-None-Match`.

| Status | When | Body |
|---|---|---|
| 200 | Theme returned (stored, or generated defaults for a fresh tenant, section 9), always with `themeId` | `{ "description": null, "data": Theme }` |
| 304 | `If-None-Match` matches current ETag | empty |
| 400 | No tenant signal (no Origin/Referer) | `{ "description": "...", "data": null }` |
| 404 | Unknown tenant | same |
| 423 | Tenant suspended | same |

Response headers (200 and 304): `Cache-Control: public, max-age=60, s-maxage=300, stale-while-revalidate=600`, `Vary: Origin, Referer`, `ETag: W/"<n>"`, a weak validator that carries the stored entity VERSION, which is `revision + 1` (a tenant that never saved has `revision` 0 and `ETag: W/"1"`; every successful PUT raises both by one). `If-Match` / `If-None-Match` accept `W/"<n>"` and `"<n>"` and nothing else: a made-up shape such as `"7-3f9a..."` is `400 INVALID_FORMAT`. Pinned against the running backend by the frontend real-stack suite (INTEG-01). Error responses carry `Cache-Control: no-store`.

**Legacy resolution (SF-BE-01, in memory, GET never writes).** A stored document without `themeId` is returned with one: (1) the untouched default document (equal to the section 9 default, ignoring `revision`/`updatedAt`) is returned as `themeId: "morrow"` with morrow's tokens; (2) otherwise, if its eight colours and two fonts equal a catalog theme, that theme's id (stored tokens unchanged); (3) otherwise `custom-legacy` with the stored tokens unchanged. Pages and assets of a legacy document are returned as stored (inert: the new storefront ignores them); they are canonicalized on that tenant's next save. The ETag is still the stored entity version, so a legacy tenant's body gains `themeId` without its ETag changing: caches (CDN, browser) holding a pre-SF-BE-01 response for an unchanged version must be purged once at deploy.

**Plan without theming (PLAN-09, owner request 2026-12-04, plans.md 2 `THEME_ADVANCED`).** When the tenant's plan does not include `THEME_ADVANCED` (Starter, a lapsed or downgraded store, or any plan without the feature), `GET` serves the **platform default theme** (the section 9 default document, resolved as above: `themeId: "morrow"` with morrow's tokens, the default hero, no banner, story or footer link groups, no logo) in place of the saved document, from the very next request after the plan changes. The served default carries the saved document's `revision` and `updatedAt`, and its own ETag `W/"default-<n>"` (`<n>` = the stored entity version, as above), so a cache or client holding the saved theme's ETag never gets a `304` for the default and the reverse (`If-None-Match: W/"default-<n>"` matches only the default while it is served). The saved document is **never changed or deleted**: as soon as the plan includes the feature again (upgrade, trial, complimentary) `GET` serves it again with its own ETag. `W/"default-<n>"` is a read validator only: it is not accepted as `If-Match` on `PUT` (`400 INVALID_FORMAT`). `PUT` without the feature: section 5.2.

**Caching rules (security).** The tenant is resolved from the `Origin` header, falling back to `Referer`. The public `Cache-Control` above is sent ONLY when the tenant came from `Origin`. A GET with no (usable) `Origin` (Referer-only or no signal) gets `Cache-Control: private, no-store`, because a shared cache would file it under "Origin: absent" and could serve one tenant's theme to another tenant's Origin-less request. The SSR contract: always send `Origin: https://<tenant-host>`. A CDN/shared cache in front of this API MUST include the `Origin` request header in its cache key (and honour `Vary`); never strip or normalize it.

**Multiple `Origin` headers (THEME-04d, amended by MAIN-RED-01).** A `GET /theme` that carries more than one `Origin` header line is answered by the CORS layer (DOMAIN-01), which runs before the theme controller: `403` "Invalid CORS request", no `Access-Control-Allow-*` header, no theme data, `Vary: Origin` and `Cache-Control: no-cache, no-store, max-age=0, must-revalidate` (never cacheable). The controller's own check (`400` `{ "description": "Theme validation failed", "data": [{ "path": "Origin", "code": "INVALID_FORMAT", ... }] }` with `Cache-Control: no-store`, also for a single `Origin` value containing a comma) stays as defence in depth should the CORS layer ever let such a request through; over real HTTP the 403 is what clients see, for EVERY malformed shape: a comma-folded `Origin: a, b`, an empty `Origin:` line, two lines whose first is allowed and two lines whose first is not (the CORS layer refuses all of them with `403 Invalid CORS request`; the response also carries `Pragma: no-cache` and `Expires: 0`). The `400 INVALID_FORMAT` shape above is therefore reachable only if the CORS layer is bypassed (a unit-level check of the controller). Browsers never send more than one; CDNs key a multi-valued `Origin` differently (first, last, joined, ignored), so a response could otherwise be stored under another tenant's key. A CDN should not forward or cache requests that carry more than one `Origin`.

**Cookies of another tenant (AUTH-01).** `GET /theme` is public, so an `accessToken` cookie issued for another tenant (or expired/invalid) is ignored as anonymous: the response is `200` with only the requesting tenant's public theme, identical to the cookie-less response (same body and ETag), and no identity is established (a `PUT` with that cookie is `401`). It is not a `401` on this endpoint.

**Multipart upload spool directory (THEME-04d).** Tomcat spools every multipart part to disk (`file-size-threshold=0`) under `spring.servlet.multipart.location` (`MULTIPART_TMP_DIR`, default `${java.io.tmpdir}/app-multipart`). Each JVM instance uses its OWN subdirectory `<location>/instance-<pid>-<uuid>`, so a second JVM sharing the base (blue/green, rolling deploy) never empties another instance's in-flight parts; at startup only subdirectories of processes that no longer exist are removed and the own subdirectory is removed on shutdown. Startup FAILS (it never empties anything) when the base is a symlink, is not owned by the service user, or is not recognised as ours: its last path segment must be `app-multipart` or it must contain the marker file `.app-multipart` (an empty directory is adopted); `/`, the home directory and the system temp directory itself are always refused. The base and instance directories are forced to mode `0700`. A deployment should give each service user its own base. **Deployment requirement (THEME-07 AC3):** outside local development set `MULTIPART_TMP_DIR` to a directory owned by the service user (the Dockerfile sets `/app/app-multipart`, created `0700` for the service user). The default `${java.io.tmpdir}/app-multipart` sits in the shared, predictable `/tmp`: any other local user can `mkdir /tmp/app-multipart` first and then startup fails closed (the directory is refused, never adopted), which is safe but an availability risk. **PID 1 (THEME-07 AC1):** a container's JVM is PID 1 before and after a kill, so a leftover `instance-1-*` directory looks alive by pid alone. Each instance therefore holds an exclusive OS file lock on `<instance>/.lock` for its whole life; at startup a sibling with the OWN pid is removed when that lock can be taken (or the lock file is missing: no live instance can lack it), and kept when the lock is held.

**Multipart `boundary` (THEME-04d).** A `PUT /theme` multipart request whose `Content-Type` has a `boundary` parameter that is empty, quoted-empty, blank, longer than 70 characters, contains characters outside the RFC 2046 set (`0-9A-Za-z'()+_,-./:=?`, plus an inner space when the value is quoted; an unquoted comma is also refused), ends in a space, or is given more than once (parameter names are case-insensitive) is answered `400` `INVALID_FORMAT` (path `$`). A missing boundary is `400 INVALID_FORMAT` as well.

### 5.2 `PUT /api/v1/theme`

ADMIN of the resolved tenant (`@PreAuthorize("hasRole('ADMIN')")`). **Full replacement** of the branding (`themeId`, `assets.logo`, `assets.favicon` when sent, the hero): the client sends the whole document it wants stored. The server canonicalizes it (sections 2.5 and 3.2) and the 200 response is the document as stored. Two accepted forms:

1. **JSON only** (tokens/sections, no new files): `Content-Type: application/json`, body = Theme (without server-managed fields; if sent they are ignored).
2. **Multipart** (any file upload): `Content-Type: multipart/form-data` with parts:

| Part | Content-Type | Required | Notes |
|---|---|---|---|
| `theme` | `application/json` | yes | Theme document |
| `logo` | `image/png`, `image/jpeg`, `image/webp` | no | replaces `assets.logo.url`; `assets.logo.alt` must be in `theme` |
| `background` | same | no | **retired (SF-BE-01): accepted and ignored**, nothing is uploaded |
| `favicon` | same | no | FAVICON-01: replaces `assets.favicon.url` (the `theme` part may send `assets.favicon` as `null`, `{}` or the old value). Square: width and height within 10% of each other, at least 48x48 px |
| `image.<sectionId>` | same | no | replaces `props.imageUrl` of that `hero` section (`<sectionId>` must exist in `theme`) |

Optional request header `If-Match: "<etag>"` (value from the last GET): a stale value returns `412` so concurrent admins do not silently overwrite each other. Omitted means last write wins, with one guard (THEME-06 AC2): if a concurrent write removed an image the submitted document still references (the document was validated while that image was stored, and the other writer's cleanup may already have deleted the asset), the save is refused with the same `412`-shape conflict instead of storing a dangling URL; unrelated concurrent edits remain last-write-wins.

Asset URL rules in the submitted JSON when **no** file part replaces them: `null` removes the asset; a URL is accepted only if it equals the currently stored value or lives under the tenant's own branding folder (section 7.2); anything else is `400 ASSET_URL_NOT_OWNED`. Removed or replaced Cloudinary assets are deleted best-effort.

| Status | When |
|---|---|
| 200 | Stored. Body `{ "description": "Theme updated", "data": Theme }` with new `revision`, `updatedAt`; header `ETag` of the new document; `Cache-Control: no-store` |
| 400 | Validation failed (shape below), malformed JSON/multipart, unsupported content type of a part |
| 401 | Not authenticated |
| 403 | Authenticated but not ADMIN of this tenant (CUSTOMER, or an admin token for another tenant) |
| 404 / 423 | Unknown / suspended tenant (resolution filter) |
| 412 | `If-Match` does not match current ETag |
| 413 | Request body > 64 KB (JSON form), a file over its limit, or multipart request over 12 MB |
| 415 | Content type is neither JSON nor multipart |
| 502 | Cloudinary upload failed (nothing is persisted; theme unchanged) |

**Plan gate (PLAN-09, plans.md 2 `THEME_ADVANCED`).** Without `THEME_ADVANCED` a `PUT` that would change anything in the stored document (compared on the canonical form: `themeId` and so the tokens, the logo and branding, social links, any section added, removed, reordered, hidden or edited, the footer) or that carries any file part (a `logo` upload included, even of the same image) is refused with `402 PLAN_UPGRADE_REQUIRED` (`NOT_IN_PLAN`, errors.md) before anything is uploaded or stored. Re-sending the stored document unchanged (server stamps ignored) is `200` as before. The plan gate runs after authentication, the body size and the tenant (`401`/`403`/`413` first) and before `If-Match` (`412`) and the field validation (`400`): a change without the feature is `402` even when it is also stale or invalid, and nothing is uploaded.

Success and failure are atomic: files are uploaded first; if validation or persistence then fails the uploads are cleaned up and the stored theme is unchanged.

### 5.3 Error shape (400)

Uses the existing envelope with `data` as a list of field errors (this is a deliberate improvement on the current `List<String>` validation shape; THEME-02/04 introduce the structured form for this endpoint only):

```json
{
  "description": "Theme validation failed",
  "data": [
    { "path": "pages.home[1].props.heading", "code": "TOO_LONG", "message": "must be at most 80 characters" },
    { "path": "tokens.colors.onPrimary", "code": "CONTRAST_TOO_LOW", "message": "onPrimary on primary has contrast 2.1:1, need 4.5:1" }
  ]
}
```

`path` is a dotted path into the submitted theme with `[index]` for array elements, for example `pages.home[2].props.ctaHref` or `tokens.colors.onPrimary`; it is NOT a JSON Pointer (no leading `/`, no `~0`/`~1` escapes). The root document is the empty path `""`. Upload problems use the part names instead of a theme path: `logo`, `background`, `favicon` and `image.<sectionId>` (a file that is empty, the wrong type, too large or too big in pixels; for `favicon` also too small or not square, `OUT_OF_RANGE`), and a section id in an `image.<sectionId>` part that is not a valid id answers the CONSTANT path `image` (the client-supplied part name is never echoed); `image.<sectionId>` with an id that is valid but has no `hero` section in the theme is `UNKNOWN_REFERENCE`. A logo uploaded without `assets.logo.alt` reports `assets.logo.alt` `REQUIRED`. `code` is a stable machine string; `message` is English, for display only. Codes: `REQUIRED`, `WRONG_TYPE`, `INVALID_FORMAT`, `OUT_OF_RANGE`, `TOO_LONG`, `TOO_SHORT`, `NOT_ALLOWED_VALUE` (enum/font), `UNKNOWN_PROPERTY`, `UNKNOWN_SECTION_TYPE`, `SECTION_NOT_ALLOWED_IN_SLOT`, `TOO_MANY_SECTIONS`, `DUPLICATE_SECTION_ID`, `DUPLICATE_ORDER`, `CONTRAST_TOO_LOW`, `UNSAFE_CONTENT` (HTML/script/forbidden Markdown), `RICH_TEXT_TOO_DEEP`, `RICH_TEXT_TOO_MANY_LINES`, `RICH_TEXT_BUDGET_EXCEEDED`, `URL_NOT_ALLOWED`, `ASSET_URL_NOT_OWNED`, `UNKNOWN_REFERENCE`, `UNSUPPORTED_SCHEMA_VERSION`, `FILE_TYPE_NOT_ALLOWED`. SF-BE-01: an unknown or reserved `themeId` is `NOT_ALLOWED_VALUE` at path `themeId` (stable; the only error returned in that case). The first 400 returns all errors found (cap 50), not just the first.

413, 401, 403, 412, 415 and 502 use the existing envelope with a plain-string `description` and `data: null`.

## 6. Versioning and forward compatibility

- `schemaVersion` is a positive integer; this document and `theme.schema.json` define **1**. The schema pins `"const": 1`; a future v2 ships as a new `$id` (`urn:app:theme:v2`) and file, v1 is kept.
- **Non-breaking (no bump):** new optional props on a section, new optional tokens, new section types, new enum values for non-token props, new allowed slots. Schema is updated in place; this document's changelog records it.
- **Breaking (bump):** removing/renaming a prop or type, new required prop, changed meaning or tightened limits of a stored value, new required token.
- **Server (write path):** `PUT` accepts the current version and the previous one (N-1) migrated up through registered pure functions `migrate(vN -> vN+1)`; anything else is `400 UNSUPPORTED_SCHEMA_VERSION` (path `schemaVersion`). The stored document always carries its version; **GET migrates stored older documents in memory to the current version** (and lazily persists on next write), so the frontend never sees an old version from a current server.
- **Server (read path, e.g. a rollback):** the server never emits a version it does not know.
- **SF-BE-01:** `themeId` is a new optional top-level member and the canonical stored shape is narrower, but every canonical document is still a valid v1 document: no bump. A client that does not know `themeId` keeps working because the server writes the resolved tokens into the document.
- **Client rules:** (1) a renderer must ignore unknown section `type`s and unknown `props`, log a warning and skip rendering that section; never throw. (2) If `schemaVersion` is greater than the client knows, render tokens and any sections whose type it knows, and log; if `tokens` cannot be read, use the built-in default theme (section 9). (3) Missing optional props take the defaults in section 4. (4) The client must not send a `schemaVersion` it does not know; the admin editor loads the document, edits it and sends it back with the same version, otherwise the editor is read-only and prompts to upgrade.

## 7. Safety

### 7.1 No raw HTML, CSS or JS from tenants

- Tenants submit only data (tokens, enums, plain text, Markdown subset, ids, Cloudinary/https URLs). There is **no** field that carries HTML, CSS, SVG markup, a script, a style attribute, a CSS class name or a font URL. Colours are validated hex, fonts are enum-allow-listed, so nothing is interpolated into CSS unvalidated.
- Plain-text props reject `<` and `>` and control characters. Rendered as text nodes only.
- **Rich-text sanitization (server and client both):**
  1. Reject (do not silently strip) any `<` or `>` in `body` (`UNSAFE_CONTENT`). No raw HTML, no autolinks `<...>`.
  2. Reject Markdown images `![..](..)`.
  3. Parse with a CommonMark parser with HTML disabled (for example commonmark-java without the HTML extension; reject on any `HtmlInline`/`HtmlBlock`/`Image`/code-block/table/blockquote node). Link destinations are checked **after** parsing and entity decoding, against the link allow-list (7.3). `javascript:`, `data:`, `vbscript:`, `file:`, `blob:` and any scheme other than `https` are rejected; `mailto:` and `tel:` are allowed in v1.
  4. Control characters other than `\n`, `\r`, `\t` are rejected; max **5000 characters per body, counted in Unicode code points** (an emoji is 1, not 2; the same count the schema's `maxLength` uses). The server runs the safety checker on every body that is still inside the document budget (4c), regardless of its own length: a body over the cap is rejected with `TOO_LONG`, never skipped or partially checked. THEME-06 AC1: the budget is counted BEFORE the checker runs, and once the running total is over it the document is rejected (`RICH_TEXT_BUDGET_EXCEEDED`, it can never be stored) and the remaining bodies are not scanned, so validation CPU is bounded by the 8000-code-point budget and not by 18 sections of 5000 characters. **Line terminators (THEME-06 AC0):** the JSON-schema patterns end in `$`, which the Java regex engine also matches before a trailing line terminator, so the server additionally rejects every string of the document (except a rich-text `body`, whose Markdown may hold LF, CR and tab) that contains a control character (U+0000-U+001F, U+007F) or ends in LF, CR, NEL (U+0085), LINE SEPARATOR (U+2028) or PARAGRAPH SEPARATOR (U+2029): `UNSAFE_CONTENT` (`URL_NOT_ALLOWED` for a `url`/`href` field, `INVALID_FORMAT` for a trailing NEL/LS/PS). `theme.schema.json` itself is not changed (it is the byte-identical cross-repo contract and stays portable to ECMAScript engines, where `$` has no such quirk); the CommonMark check and this validator, not the schema alone, are authoritative.
  4a. **Nesting cap (renderer DoS guard):** on any line, indentation (2 columns = 1 level, tab = 4) plus consecutive list/quote markers (`- `, `* `, `+ `, `1. `, `1) `, `> `) may total at most **3** levels. Deeper input (for example `- - - - x`, or `'- '.repeat(1200)`) is rejected with `RICH_TEXT_TOO_DEEP` at the section's `props.body` path. The server checks this with a linear scan before parsing; renderers may rely on it.
  4b. **Block-line cap:** at most **60** lines per body may start with a list or quote marker (including an empty `-`). More is rejected with `RICH_TEXT_TOO_MANY_LINES` at `props.body`. Line endings are LF, CR and CRLF; the nesting scan (4a) and this cap treat all three as line ends.
  4c. **Document budget:** the total length of all `rich-text` bodies in one theme document (home + product slots), in code points, is at most **8000**. The section whose body pushes the running total over the budget (slots are visited footer, home, product, in array order) gets `RICH_TEXT_BUDGET_EXCEEDED` at its `props.body` path. Renderers may rely on 4a-4c to bound total Markdown render cost.
  5. Stored value is the original Markdown, not rendered HTML. The schema's `body` patterns are a first line of defence only (angle brackets, images, `javascript:`/`data:`/`vbscript:` link destinations); step 3 is authoritative.
  6. The frontend renders with a Markdown renderer with HTML disabled (the storefront uses a hand-written, linear-time renderer, `src/components/sections/rich-text-markdown.tsx`, which never produces HTML from the source text; a general-purpose library is acceptable only with raw HTML switched off), renders links with `rel="noopener noreferrer nofollow"` and `target="_blank"` for external hosts, and **never uses `dangerouslySetInnerHTML`** for any theme field.
- Server-side XSS tests (THEME-02 AC4) must cover: `<script>`, `<img onerror>`, `[x](javascript:alert(1))`, mixed-case/whitespace/entity-encoded schemes (`JaVa\nScRiPt:`, `&#106;avascript:`), `data:text/html`, in every text field and in `rich-text.body`.

### 7.2 Uploads and Cloudinary

- Allowed types: **PNG, JPEG, WebP** (declared Content-Type AND magic-byte sniffing must agree; filename extension is ignored). **SVG is rejected in v1** (script vector); GIF/AVIF/PDF/others are rejected (`400 FILE_TYPE_NOT_ALLOWED`).
- Size limits: `logo` <= 2 MB; `favicon` <= 1 MB (and at least 48x48 px, square within 10%); `background` <= 5 MB; `image.<id>` <= 5 MB; whole multipart request <= 12 MB. Exceeding: `413`. Max pixel dimensions 4096x4096 (`400`). The current global `spring.servlet.multipart.max-file-size=20MB` is looser than this contract; THEME-02 enforces the stricter limits in the service and sets request-size handling for this endpoint.
- Storage: Cloudinary folder `<folder>/<tenantSlug>/branding/` (`<folder>` = `storage.cloudinary.folder`, env `CLOUDINARY_FOLDER`, default `stores`; lower-case letters, digits and `-`), `resource_type=image`, public ids `logo-<16 hex>`, `favicon-<16 hex>`, `background-<16 hex>`, `section-<sectionId>-<16 hex>`: **every upload gets a brand-new random id and nothing is ever overwritten**, so a stale (`412`), conflicting or failed update cannot alter an asset the live theme references; assets this request created are deleted if it fails, and assets no longer referenced are deleted after a successful commit. The `If-Match` version is compared with the stored version before any upload is attempted. The folder is derived from the resolved tenant, never from client input. `CloudinaryFileUploadUtil` currently hard-codes folder `images`; THEME-02 adds a branding-folder method.
- Stored/returned URL = Cloudinary `secure_url`. Pattern (stored and accepted URLs): `https://res.cloudinary.com/<cloud>/image/upload/[v<digits>/]<folder>/<tenant>/branding/<file>` where `<file>` matches `(logo|background|favicon)(-<16 hex>)?\.(png|jpe?g|webp)` or `section-[a-z0-9-]+\.(png|jpe?g|webp)`. **No other path segment is accepted**: transformation segments (`l_fetch`, `l_text`, `fl_attachment`, `w_`, `h_`, `e_`, `f_auto` ...), `.svg`, sub-folders, `%`, `?`, `#` and `..` are rejected (`ASSET_URL_NOT_OWNED` / schema `INVALID_FORMAT`). The server also requires `<cloud>` to equal the configured cloud name and `<tenant>` to be the caller's slug (for any URL not equal to the currently stored one). Frontends must only render URLs matching this pattern; they may add their own delivery transformations when RENDERING (`f_auto,q_auto,w_...` after `/upload/`) but must never accept one from the document, and must allow-list `res.cloudinary.com` in `next/image`.

### 7.3 URL allow-lists

| Context | Allowed |
|---|---|
| Images (logo, background, favicon, hero) | `https://res.cloudinary.com/<cloud>/image/upload/[v<digits>/]<folder>/<tenant>/branding/<file>` only (see 7.2; no transformation segments, no SVG) |
| `link` props (cta, banner, footer links) | same-site path starting with a single `/`, or `https://` URL (any host). No `http:`, `//host`, `javascript:`, `data:`, relative `../`. Max 512 chars, no whitespace, `<`, `>`, quotes or backslash |
| Rich-text link destinations | same as `link` plus `mailto:` and `tel:` |
| Footer `social[].url` | `https://` and host in `facebook.com, instagram.com, x.com, twitter.com, tiktok.com, youtube.com, linkedin.com, wa.me, whatsapp.com, pinterest.com` (optional `www.`) |

External links render with `rel="noopener noreferrer nofollow"`.

### 7.4 Size and abuse limits

- JSON theme document <= **64 KB** serialized (JSON form and the `theme` part). Larger: `413`.
- Max sections: 12 home, 6 product, 1 footer. Max nesting is fixed by the schema (no recursive structures).
- `PUT` is ADMIN-only; tenant comes from the resolved context, never from the body. A tenant can never read or write another tenant's theme or assets. Rate limiting of `PUT` (suggested 30/min/admin) is a THEME-04 decision, not part of the contract.

## 8. Reading rules for the frontend

1. Fetch `GET /theme` server-side in the root layout with the explicit `Origin` header; inject tokens as CSS variables before first paint (no flash).
2. Validate nothing at runtime beyond a cheap `schemaVersion` check; the server already validated. Treat unknown values defensively (section 6 client rules).
3. SF-BE-01: the layout is fixed code. Render the designed composition for any document; read from the document only the theme (`themeId` / tokens), `assets.logo`, `assets.favicon`, the hero's `heading`, `subheading`, `ctaLabel`, `imageUrl`, `imageAlt`, the announcement (`type: banner`), the story (`type: story`), the footer `linkGroups` and `social`. Each of announcement, story and link columns renders only when present and `visible`; the layout and the order of blocks are fixed. Any other section of a legacy document is ignored. Category tiles show no product counts. A missing `themeId` (older server) falls back to the stored tokens.
4. Use the ETag with `fetch` revalidation; Next `revalidate: 60` matches `max-age`.

## 9. Defaults for a brand-new tenant

Provisioning (THEME-01) seeds the default row (the singleton unique index `uq_store_settings_singleton`, migration V9, is created without `IF NOT EXISTS` on purpose: Flyway applies a migration once per tenant schema, and a repeat would be an error worth seeing, THEME-06 AC3); `GET` for a tenant with no stored theme returns the same document (`revision: 0`). The stored default row (migration V8, which is not edited) is the classic-coloured document below; since SF-BE-01 a stored document equal to it is **resolved on read to `themeId: "morrow"`** (section 5.1), so every new tenant, and every existing tenant that never customised, shows the `morrow` look. The stored default's tokens are: `primary #111827`, `onPrimary #ffffff`, `accent #b45309`, `onAccent #ffffff`, `background #ffffff`, `surface #f9fafb`, `text #111827`, `mutedText #4b5563`, fonts `Inter`/`Inter`, `baseSizePx 16`, radius `md`, spacing `comfortable`, no logo, no background. Home: `hero` (heading is the store display name when known, else "Welcome to our store", truncated to 80), `featured-products` (source `featured`), `category-grid` (all categories). Product slot empty. Footer: one empty `footer` section. All default colour pairs meet the contrast rules (asserted by the contract test).

<!-- example: default-new-tenant valid -->
```json
{
  "schemaVersion": 1,
  "revision": 0,
  "updatedAt": "2026-11-13T10:00:00Z",
  "tokens": {
    "colors": {
      "primary": "#111827",
      "onPrimary": "#ffffff",
      "accent": "#b45309",
      "onAccent": "#ffffff",
      "background": "#ffffff",
      "surface": "#f9fafb",
      "text": "#111827",
      "mutedText": "#4b5563"
    },
    "typography": {
      "headingFont": "Inter",
      "bodyFont": "Inter",
      "baseSizePx": 16
    },
    "radius": "md",
    "spacing": "comfortable"
  },
  "assets": {
    "logo": null,
    "background": null
  },
  "pages": {
    "home": [
      {
        "id": "hero",
        "type": "hero",
        "props": {
          "heading": "Welcome to our store",
          "alignment": "center",
          "overlayOpacity": 0.4
        },
        "visible": true,
        "order": 0
      },
      {
        "id": "featured",
        "type": "featured-products",
        "props": {
          "title": "Featured",
          "source": "featured",
          "limit": 8,
          "columns": 4
        },
        "visible": true,
        "order": 1
      },
      {
        "id": "categories",
        "type": "category-grid",
        "props": {
          "title": "Shop by category",
          "categoryIds": [],
          "columns": 3,
          "showDescription": false
        },
        "visible": true,
        "order": 2
      }
    ],
    "product": [],
    "footer": [
      {
        "id": "footer",
        "type": "footer",
        "props": {
          "tagline": "",
          "linkGroups": [],
          "social": [],
          "copyrightText": ""
        },
        "visible": true,
        "order": 0
      }
    ]
  }
}
```

## 10. Example payloads

Two full, deliberately different themes used by UI-02 tests (`acme`: serif, warm, spacious, light; `bravo`: dark, compact, pill radius, minimal). `acme` also contains a hidden section and uses all six types.

<!-- example: acme-full valid -->
```json
{
  "schemaVersion": 1,
  "revision": 7,
  "updatedAt": "2026-11-13T12:30:00Z",
  "tokens": {
    "colors": {
      "primary": "#0b3d2e",
      "onPrimary": "#ffffff",
      "accent": "#c2410c",
      "onAccent": "#ffffff",
      "background": "#fffdf8",
      "surface": "#f3efe6",
      "text": "#1c1917",
      "mutedText": "#57534e"
    },
    "typography": {
      "headingFont": "Playfair Display",
      "bodyFont": "Lato",
      "baseSizePx": 17
    },
    "radius": "sm",
    "spacing": "spacious"
  },
  "assets": {
    "logo": {
      "url": "https://res.cloudinary.com/demo-cloud/image/upload/v1731500000/stores/acme/branding/logo.png",
      "alt": "Acme Widgets"
    },
    "background": {
      "url": "https://res.cloudinary.com/demo-cloud/image/upload/v1731500001/stores/acme/branding/background.jpg",
      "overlayOpacity": 0.2
    }
  },
  "pages": {
    "home": [
      {
        "id": "promo",
        "type": "banner",
        "props": {
          "message": "Free delivery over GHS 500",
          "tone": "accent",
          "linkLabel": "Shop now",
          "linkHref": "/products",
          "dismissible": true
        },
        "visible": true,
        "order": 0
      },
      {
        "id": "hero",
        "type": "hero",
        "props": {
          "heading": "Scents that tell your story",
          "subheading": "Hand-picked fragrances, delivered across Ghana.",
          "imageUrl": "https://res.cloudinary.com/demo-cloud/image/upload/v1731500002/stores/acme/branding/section-hero.jpg",
          "imageAlt": "Widget bottles on a marble shelf",
          "alignment": "left",
          "overlayOpacity": 0.5,
          "ctaLabel": "Browse the collection",
          "ctaHref": "/products"
        },
        "visible": true,
        "order": 1
      },
      {
        "id": "best-sellers",
        "type": "featured-products",
        "props": {
          "title": "Best sellers",
          "source": "featured",
          "limit": 8,
          "columns": 4
        },
        "visible": true,
        "order": 2
      },
      {
        "id": "pick",
        "type": "featured-products",
        "props": {
          "title": "Staff picks",
          "source": "manual",
          "productIds": [
            12,
            15,
            31
          ],
          "columns": 3
        },
        "visible": true,
        "order": 3
      },
      {
        "id": "cats",
        "type": "category-grid",
        "props": {
          "title": "Shop by category",
          "categoryIds": [
            1,
            2,
            4
          ],
          "columns": 3,
          "showDescription": true
        },
        "visible": true,
        "order": 4
      },
      {
        "id": "story",
        "type": "rich-text",
        "props": {
          "title": "Our story",
          "body": "## Made with care\n\nAcme started in **Accra** in 2019.\n\n- Authentic brands only\n- Same-day dispatch\n\nRead our [delivery policy](/delivery) or visit [our guide](https://example.com/guide).",
          "align": "left"
        },
        "visible": true,
        "order": 5
      },
      {
        "id": "old-sale",
        "type": "banner",
        "props": {
          "message": "Black Friday is over",
          "tone": "neutral"
        },
        "visible": false,
        "order": 6
      }
    ],
    "product": [
      {
        "id": "shipping-note",
        "type": "rich-text",
        "props": {
          "body": "Orders placed before **2pm** ship the same day."
        },
        "visible": true,
        "order": 0
      },
      {
        "id": "related",
        "type": "featured-products",
        "props": {
          "title": "You may also like",
          "source": "category",
          "categoryId": 2,
          "limit": 4,
          "columns": 4
        },
        "visible": true,
        "order": 1
      }
    ],
    "footer": [
      {
        "id": "footer",
        "type": "footer",
        "props": {
          "tagline": "Fragrance, simply.",
          "linkGroups": [
            {
              "title": "Help",
              "links": [
                {
                  "label": "Delivery",
                  "href": "/delivery"
                },
                {
                  "label": "Contact",
                  "href": "/contact"
                }
              ]
            }
          ],
          "social": [
            {
              "network": "instagram",
              "url": "https://www.instagram.com/acmewidgets"
            },
            {
              "network": "whatsapp",
              "url": "https://wa.me/233200000000"
            }
          ],
          "copyrightText": "(c) 2026 Acme Widgets Ltd"
        },
        "visible": true,
        "order": 0
      }
    ]
  }
}
```

<!-- example: bravo-minimal valid -->
```json
{
  "schemaVersion": 1,
  "revision": 2,
  "updatedAt": "2026-11-13T12:45:00Z",
  "tokens": {
    "colors": {
      "primary": "#1d4ed8",
      "onPrimary": "#ffffff",
      "accent": "#fde047",
      "onAccent": "#1c1917",
      "background": "#0f172a",
      "surface": "#1e293b",
      "text": "#f8fafc",
      "mutedText": "#cbd5e1"
    },
    "typography": {
      "headingFont": "Montserrat",
      "bodyFont": "Open Sans",
      "baseSizePx": 16
    },
    "radius": "full",
    "spacing": "compact"
  },
  "assets": {
    "logo": null,
    "background": null
  },
  "pages": {
    "home": [
      {
        "id": "hero",
        "type": "hero",
        "props": {
          "heading": "Bravo Gadgets",
          "subheading": "Phones, audio and accessories.",
          "alignment": "center",
          "ctaLabel": "See deals",
          "ctaHref": "/products"
        },
        "visible": true,
        "order": 0
      },
      {
        "id": "new",
        "type": "featured-products",
        "props": {
          "source": "featured",
          "limit": 4,
          "columns": 4
        },
        "visible": true,
        "order": 1
      }
    ],
    "product": [],
    "footer": [
      {
        "id": "footer",
        "type": "footer",
        "props": {
          "social": [
            {
              "network": "x",
              "url": "https://x.com/bravogadgets"
            }
          ]
        },
        "visible": true,
        "order": 0
      }
    ]
  }
}
```

The canonical stored form of a document (a `morrow` tenant with a hero; what GET returns after any PUT):

<!-- example: morrow-canonical valid -->
```json
{
  "schemaVersion": 1,
  "revision": 3,
  "updatedAt": "2026-11-24T09:00:00Z",
  "themeId": "morrow",
  "tokens": {
    "colors": {
      "primary": "#35432f",
      "onPrimary": "#ffffff",
      "accent": "#8a4b1f",
      "onAccent": "#ffffff",
      "background": "#faf7f0",
      "surface": "#e8eadc",
      "text": "#1f2a1b",
      "mutedText": "#4a5444"
    },
    "typography": {
      "headingFont": "Inter",
      "bodyFont": "Inter",
      "baseSizePx": 16
    },
    "radius": "md",
    "spacing": "comfortable"
  },
  "assets": { "logo": null, "background": null, "favicon": null },
  "social": {
    "instagram": "https://www.instagram.com/ourstore",
    "whatsapp": "https://wa.me/233200000000"
  },
  "pages": {
    "home": [
      {
        "id": "hero",
        "type": "hero",
        "props": {
          "heading": "Welcome to our store",
          "subheading": "Fragrances for every day",
          "ctaLabel": "Shop now",
          "ctaHref": "/products",
          "alignment": "left"
        },
        "visible": true,
        "order": 0
      },
      {
        "id": "announcement",
        "type": "banner",
        "props": {
          "message": "Free delivery over GHS 500",
          "tone": "primary",
          "linkLabel": "Shop now",
          "linkHref": "/products",
          "dismissible": true
        },
        "visible": true,
        "order": 1
      },
      {
        "id": "story",
        "type": "story",
        "props": {
          "heading": "Our story",
          "body": "We started in a small kitchen.\n\nToday we ship across Ghana."
        },
        "visible": true,
        "order": 2
      }
    ],
    "product": [],
    "footer": [
      {
        "id": "footer",
        "type": "footer",
        "props": {
          "linkGroups": [
            { "title": "Help", "links": [ { "label": "Delivery", "href": "/delivery" }, { "label": "Contact", "href": "/contact" } ] }
          ]
        },
        "visible": true,
        "order": 0
      }
    ]
  }
}
```

### 10.1 Multipart request shape (logo upload)

```
PUT /api/v1/theme
Origin: https://acme.<TENANT_BASE_DOMAIN>
Content-Type: multipart/form-data; boundary=X
If-Match: W/"7"

--X  name="theme"  Content-Type: application/json   (Theme JSON; assets.logo = {"url": null-or-old, "alt": "Acme Widgets"})
--X  name="logo"   Content-Type: image/png          (binary)
--X  name="image.hero" Content-Type: image/jpeg     (binary)
```

When a `logo` part is present, `assets.logo.url` in the JSON is ignored and may be any valid Cloudinary URL.

### 10.2 Example error responses

`400` (two errors):

```json
{
  "description": "Theme validation failed",
  "data": [
    { "path": "pages.home[0].type", "code": "UNKNOWN_SECTION_TYPE", "message": "unknown section type 'carousel'" },
    { "path": "pages.home[2].props.body", "code": "UNSAFE_CONTENT", "message": "raw HTML is not allowed" }
  ]
}
```

`413`: `{ "description": "Logo must be 2 MB or smaller", "data": null }`

### 10.3 Invalid examples (must fail the schema)

<!-- example: invalid-unknown-section-type invalid -->
```json
{ "schemaVersion": 1, "tokens": { "colors": { "primary": "#111827", "onPrimary": "#ffffff", "accent": "#b45309", "onAccent": "#ffffff", "background": "#ffffff", "surface": "#f9fafb", "text": "#111827", "mutedText": "#4b5563" }, "typography": { "headingFont": "Inter", "bodyFont": "Inter", "baseSizePx": 16 }, "radius": "md", "spacing": "comfortable" }, "assets": { "logo": null, "background": null }, "pages": { "home": [ { "id": "c1", "type": "carousel", "props": {}, "visible": true, "order": 0 } ], "product": [], "footer": [] } }
```

<!-- example: invalid-favicon-with-alt invalid -->
```json
{ "schemaVersion": 1, "tokens": { "colors": { "primary": "#111827", "onPrimary": "#ffffff", "accent": "#b45309", "onAccent": "#ffffff", "background": "#ffffff", "surface": "#f9fafb", "text": "#111827", "mutedText": "#4b5563" }, "typography": { "headingFont": "Inter", "bodyFont": "Inter", "baseSizePx": 16 }, "radius": "md", "spacing": "comfortable" }, "assets": { "logo": null, "background": null, "favicon": { "url": "https://res.cloudinary.com/demo-cloud/image/upload/stores/acme/branding/favicon-0123456789abcdef.png", "alt": "Acme" } }, "pages": { "home": [], "product": [], "footer": [] } }
```

<!-- example: invalid-favicon-svg invalid -->
```json
{ "schemaVersion": 1, "tokens": { "colors": { "primary": "#111827", "onPrimary": "#ffffff", "accent": "#b45309", "onAccent": "#ffffff", "background": "#ffffff", "surface": "#f9fafb", "text": "#111827", "mutedText": "#4b5563" }, "typography": { "headingFont": "Inter", "bodyFont": "Inter", "baseSizePx": 16 }, "radius": "md", "spacing": "comfortable" }, "assets": { "logo": null, "background": null, "favicon": { "url": "https://res.cloudinary.com/demo-cloud/image/upload/stores/acme/branding/favicon.svg" } }, "pages": { "home": [], "product": [], "footer": [] } }
```

## 11. Changelog

- v1 (THEME-03): initial contract.
- SF-BE-01 (no schemaVersion bump): optional top-level `themeId`; theme catalog `docs/api/frontend/theme-catalog.json` (section 2.5); PUT ignores client tokens and canonicalizes `pages`/`assets`/`social` to the branding-only form: hero, announcement, story, footer link columns, social links (sections 3.2, 3.3, 4.7); new section type `story`; GET resolves legacy documents in memory (section 5.1); `background` upload part retired; unknown/reserved `themeId` is `400 NOT_ALLOWED_VALUE`; new example `morrow-canonical`.
- FAVICON-01 (no schemaVersion bump): optional `assets.favicon` (`null` or `{ url }`, section 2.4), uploaded as the multipart part `favicon` (PNG/JPEG/WebP, <= 1 MB, square within 10%, >= 48x48 px; section 7.2) to public id `favicon-<16 hex>`; kept as stored when a PUT omits the key; GET always returns it (`null` for documents stored before); new invalid examples `invalid-favicon-with-alt`, `invalid-favicon-svg`.
