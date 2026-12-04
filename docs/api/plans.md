# Plans, entitlements and subscription API (PLAN-03)

Status: **contract; sections 2-12 implemented by PLAN-01, sections 13-15 by PLAN-02.** Owner-approved plan: `.keep/plan-keep/PLAN.md`, board section
"Paywall wave 2026-11-27" (owner answers O1-O5). PLAN-01 built the plan catalog (master V51), the platform plans API, the
tenant plan action, the public list, signup on the default plan and the trial clock (set once when provisioning first
completes); PLAN-02 builds enforcement (the 402 bodies), the subscription endpoint and the entitlement cache. Both implement this document exactly; a deviation is a change to this document first.
Frontend: PLAN-04 (platform Plans page) and PLAN-05 (pricing page, paywall UX) build against the examples below.
Requirements the PLAN-01 / PLAN-02 implementations must meet (Security sign-off checks them): section 18.

| Artifact | Path |
|---|---|
| This document | `backend/docs/api/plans.md` |
| JSON Schema (draft 2020-12) for every request and response body | `backend/docs/api/plans.schema.json` |
| Plan fields on the tenant summary | [platform-tenants.md](platform-tenants.md#plan-and-subscription-fields-plan-03) |
| Signup no longer chooses a plan | [onboarding.md](onboarding.md) section 3 |
| 402 / 409 codes in the error catalogue | [errors.md](errors.md#plans-and-subscription-plan-03) |
| Routes and roles | [authorization-matrix.md](authorization-matrix.md#3b-plans-and-subscription-plan-03-contract) |
| Subscription billing (card at signup, charges, grace, invoices; supersedes the price-change wording of section 15) | [billing.md](billing.md) (BILL-00) |
| Contract tests | PLAN-01 `PlansDocSchemaTest` (every example vs the schema) and `PlansDocContractTest` (every PLAN-01 example vs the live server); PLAN-02 `SubscriptionDocContractTest` (the subscription and 402 examples) |

Every example below is tagged `<!-- example: <name> <kind> <Schema> [status] -->`, with the grammar of
[onboarding.md](onboarding.md): `valid` request examples must validate against `plans.schema.json` and be accepted by
the server, `invalid` request examples must fail the schema and be rejected with the stated status, and `response`
examples must validate against the named `$defs` entry and equal what the server returns for the named scenario
(description, data keys, and data values where deterministic). The frontend copies the examples into its fixtures
(`src/lib/platform/plans/fixtures/`, `src/lib/plans/fixtures/`, `src/lib/subscription/fixtures/`) under the same names.

## 1. Conventions

- JSON in, JSON out, camelCase. Every body, success or error, is the envelope `{ "description": string|null, "data": T|null }`.
  Success bodies have `description: null`. Errors carry display text in `description`; branch on the HTTP status and,
  where stated, on `data.code`, never on `description`.
- **Money** is integer pesewas (GHS 1 = 100 pesewas), never a float, never a string. `currency` is always `"GHS"`.
  Fees are integer basis points (`150` = 1.5%). The client formats; it does no money arithmetic (section 3.2).
- **Timestamps** of this API (`updatedAt`, `trialEndsAt`, `occurredAt`) are instants in UTC ending in `Z`, with a
  variable-length fraction that may be absent (`2026-12-11T09:30:00Z`, `2026-11-27T12:00:00.5Z`). The tenant summary's
  existing `createdAt` / `updatedAt` stay `LocalDateTime` strings without offset (platform-tenants.md); do not mix them.
- **Read-only fields are ignored on write**, never rejected: `id`, `code` (on update, see 6), `currency`,
  `annualPricePesewas`, `annualMonthlyEquivalentPesewas`, `annualSavingPesewas`, `updatedAt`, `updatedBy`, `version`
  (except as the optimistic-lock input where a request names it), `tenantCounts`, `entitlements` (on plan create and
  update; entitlements change only through the matrix). Unknown properties are ignored too (Jackson default). The schema
  marks request bodies `additionalProperties: false`, so do not send them.
- Text fields are plain text, single line: the server rejects (`400`) any character of the Unicode general categories
  **Cc** (controls, incl. C1 U+0080-009F) and **Cf** (format characters: bidi overrides U+202A-202E and isolates
  U+2066-2069, zero-width characters U+200B-200F, soft hyphen, BOM, ...) and **U+2028 / U+2029** (Security L2). Text is
  trimmed of every Unicode space (Java whitespace and the general categories Zs / Zl / Zp: U+0020, NBSP U+00A0, em space
  U+2003, ideographic space U+3000, ...). "Blank" means nothing is left after that trim: a blank optional text
  (`tagline`, `description`, `badgeLabel`, `bulletsHeading`) is **stored as `null`** (not refused); a blank `name` or
  bullet is `400` (`must not be blank`). Clients render plan text as text, never as HTML or Markdown.
- Bean-validation and rule failures are the existing 400 shape `{"description": "Validation failed", "data": {"<field path>": "<message>"}}`.
  Field paths are the JSON property names; inside the matrix they are indexed: `plans[0].entitlements[1].limitValue`,
  `plans[1].plan.trialDays`. Messages are display text.

## 2. Feature catalog

The code defines which features exist (`PlanFeature` enum, owner decision); everything else is data. The API always
returns the catalog in this order (the enum declaration order, grouped), and every plan's `entitlements` list has one
entry per catalog key in the same order. There are **16 keys** (owner O3: `MAX_CUSTOM_DOMAINS` dropped; PO 2026-11-27: `RETURNS_REFUNDS` dropped, returns and refunds are core for every plan). Clients render
rows and groups from the `features` array of the response, never from a hard-coded list; `group` is display text and
groups appear in the order of their first feature.

| `key` | `kind` | `label` | `group` | What it gates (PLAN-02 AC2) |
|---|---|---|---|---|
| `CUSTOM_DOMAIN` | BOOLEAN | Custom domain | Storefront | `PUT /api/v1/admin/custom-domain` and `POST .../verify` (GET and DELETE stay open; the platform custom-domain endpoints and the re-verification job are never gated). Boolean only, there is no domain-count limit |
| `THEME_ADVANCED` | BOOLEAN | Theme customisation | Storefront | PLAN-09 (owner request 2026-12-04, replaces the PLAN-02 allowlist): the **whole** theming / customisation feature. `PUT /api/v1/theme` that changes **anything**, compared with the stored document on the canonical form (theme-contract.md 5: `themeId` and so the colours and typography, the logo and branding, social links, sections added, removed, reordered, hidden or edited, the footer), or that carries **any image part** (a logo upload included), is gated (`402 PLAN_UPGRADE_REQUIRED`, `NOT_IN_PLAN`; `SUBSCRIPTION_INACTIVE` in read-only mode, 9). Re-sending the stored document unchanged (the server stamps `revision` and `updatedAt` ignored) is never a 402. The store name is not part of the theme document (it is the tenant's display name), so this gate never touches it. Storefront `GET /api/v1/theme` is never refused: without the feature it serves the **platform default theme** (ETag `W/"default-<n>"`, theme-contract.md 5) and the saved document is **kept untouched**, so it is served again as soon as the plan includes the feature (upgrade, trial, complimentary); a downgrade applies at once. No entitlement migration: the seed already has the feature on Growth and Scale only |
| `MAX_PRODUCTS` | LIMIT | Products | Catalog | every write that moves a row into the counted set (section 15): product create, new family or variant into a family |
| `PRODUCT_FAMILIES` | BOOLEAN | Product families and pack sizes | Catalog | `ProductFamilyController`, and `familyId` / `uomCode` / `conversionFactor` on product create and update (create: any of them sent; update: a value that differs from the stored product, so re-sending the stored values is never a 402, like the other content gates) |
| `WALK_IN_POS` | BOOLEAN | Walk-in point of sale | Orders | starting new walk-in work: `POST /api/v1/admin/walk-in/order`, `POST /quote`, customer search (`POST` and `GET /customers/search`; a search is a read for both methods, so it is never blocked by read-only mode, PO 2026-11-28). **Never gated** (finishing work on existing orders, PO decision on Security L7): `GET /orders`, `GET /orders/{orderNumber}`, `PATCH .../receipt-printed`, `POST .../cancel`, `POST .../refund` |
| `SHOP_WIDE_DISCOUNTS` | BOOLEAN | Shop-wide discounts | Marketing | `PUT /api/v1/admin/shop-discount` (setting a discount). **Never gated** (PO 2026-11-28): ending a running discount (`DELETE /{id}`), also in read-only mode, and the reads |
| `MAX_ACTIVE_COUPONS` | LIMIT | Active coupons | Marketing | every write that moves a coupon into the counted set (`is_active OR limit_deactivated`, section 15.2): create of an active coupon, `PUT /{couponId}` from switched off to active |
| `INVENTORY_MANAGEMENT` | BOOLEAN | Inventory adjustments and history | Inventory | `InventoryManagementController` `POST /adjustments` and `GET /products/{productId}/history` only. Core (never gated): receipts (the only way stock enters), summary, stock-by-location, and `GET /legacy-balance-report` + `POST /legacy-balance-repair` (data repair, Security L9) |
| `STOCK_TRANSFERS` | BOOLEAN | Stock transfers between locations | Inventory | `StockTransferController` |
| `STOCK_CONVERSION` | BOOLEAN | Stock conversion | Inventory | `StockConversionController` |
| `MAX_LOCATIONS` | LIMIT | Storage locations | Inventory | storage location create (section 15) |
| `SALES_REPORTS` | BOOLEAN | Sales reports | Finance and reports | `SalesReportController` except `items-sold/{productId}` (used by the product detail page) |
| `TAX_CONFIG` | BOOLEAN | Tax configuration | Finance and reports | `TaxController` add, update, delete (reads stay open; checkout keeps applying existing active taxes) |
| `ACCOUNTING` | BOOLEAN | Accounting and bookkeeping | Finance and reports | `AccountingController`, `BookkeepingController` (ledger posting from orders keeps running) |
| `MAX_STAFF` | LIMIT | Front-desk staff accounts | Team and security | every write that makes an active FRONT_DESK user (section 15): create, re-activation, and `PATCH /users/{userId}/assign` |
| `LOGIN_OTP` | BOOLEAN | Login one-time codes | Team and security | a **request-content gate**, not a route gate: only a `PATCH /api/v1/admin/feature-flags/LOGIN_OTP` that changes an audience from off to on is checked; turning off, or unchanged values, are never 402 in any state (section 15) |

Never gated (core): platform, onboarding, auth, storefront, cart, checkout, payment, webhook, notification and metrics
endpoints, ledger posting from orders, scheduled and async jobs, orders, finishing work on existing orders (walk-in
reads / receipt / cancel / refund), ending a running shop-wide discount (`DELETE /api/v1/admin/shop-discount/{id}`), returns and refunds (`POST /{orderNumber}/return`, `return-received`,
`refund-acknowledgement`: core for every plan), products other than the
limit, categories, coupons other than the limit, the legacy balance report and repair, the subscription endpoint itself.
**Only starting new gated work is blocked**, after a downgrade or a trial expiry alike. Labels and groups are code-defined (they change with a release, not through the
API).

Catalog entry (`Feature`): `key` (string), `kind` (`BOOLEAN` | `LIMIT`), `label` (1..60), `group` (1..40). A client that
meets a `kind` it does not know must drop the row (and log), not render it.

## 3. Plan

### 3.1 Fields

`P` = also in the public shape (public list and subscription). The platform shape adds `version`, `updatedBy` and
`tenantCounts`; the public shape omits exactly those three.

| Field | Type | Rules | P | Writable |
|---|---|---|---|---|
| `id` | integer | server id | yes | no |
| `code` | string | `^[A-Z][A-Z0-9_]{1,31}$`, unique (`409 PLAN_CODE_TAKEN`), **immutable after create** | yes | on create only |
| `name` | string | 1..40, plain text | yes | yes |
| `tagline` | string \| null | <= 40 (card eyebrow, e.g. `FOR YOUR FIRST SALES`; shown as stored) | yes | yes |
| `description` | string \| null | <= 280 | yes | yes |
| `monthlyPricePesewas` | integer | 0..100,000,000 (GHS 0 to 1,000,000) | yes | yes |
| `annualDiscountPercent` | integer | 0..99 (owner O5; seed 20). 100 is refused (owner B1, 2026-12-04: a paid plan must never have an annual price of 0): `400` `annualDiscountPercent`: `must be less than or equal to 99` (`plans[i].plan.annualDiscountPercent` in a matrix write); the database refuses it too (`ck_plans_annual_discount`, V64) | yes | yes |
| `annualPricePesewas` | integer | **derived**, read-only (3.2) | yes | ignored |
| `annualMonthlyEquivalentPesewas` | integer | **derived**, read-only (3.2) | yes | ignored |
| `annualSavingPesewas` | integer | **derived**, read-only (3.2) | yes | ignored |
| `currency` | `"GHS"` | constant | yes | ignored |
| `trialDays` | integer | 0..365; 0 = no trial, valid on every plan including the default sign-up plan (PLAN-07a). A signup on a plan without a trial and a price above 0 is created locked: with the card step it opens at its first payment; without it (billing off, PLAN-08c) it waits for the platform admin to activate it, never read-only ([billing.md](billing.md) section 7.13). A FREE plan (`monthlyPricePesewas` 0) without a trial has nothing to pay (PLAN-08d): no card step, and the store opens `ACTIVE` with full access in every billing mode, never locked or read-only, never charged, no e-mail (7.13.1). A free plan WITH a trial keeps the trial rules; paid plans are unchanged | yes | yes |
| `transactionFeeBps` | integer | 0..1,000 (at most 10%, Security L6); display-only until PLAN-06 collects it. A change applies from the next billing cycle, like a price change (15) | yes | yes |
| `isPublic` | boolean | listed on the public pricing page (when also `active`) | yes | yes |
| `isDefaultForSignup` | boolean | exactly one plan is the default; a new tenant gets it when the signup names no plan (O1, narrowed by PLAN-08h: the member may choose another offered plan). Rules in section 7 | yes | yes |
| `highlighted` | boolean | card styling only | yes | yes |
| `badgeLabel` | string \| null | <= 40; badge shown only when set | yes | yes |
| `bulletsHeading` | string \| null | <= 80 | yes | yes |
| `marketingBullets` | string[] | 0..12 items, each 1..120, ordered; free text, separate from entitlements | yes | yes |
| `sortOrder` | integer | 0..1000; lists sort by `sortOrder`, then `id` | yes | yes |
| `active` | boolean | inactive plans are hidden from the public list and cannot be assigned without `allowInactive`; tenants already on them keep working | yes | yes |
| `updatedAt` | timestamp | last write to the plan or its entitlements | yes | no |
| `entitlements` | `Entitlement[]` | one per catalog key, catalog order (3.3) | yes | matrix only |
| `version` | integer | optimistic lock, starts at 0, +1 on every write that changes the plan or its entitlements | no | as lock input |
| `updatedBy` | string \| null | e-mail of the platform admin of the last write; `null` for rows written by the migration | no | no |
| `tenantCounts` | object | tenants on this plan per subscription status; always all four keys `TRIALING`, `ACTIVE`, `PAST_DUE`, `CANCELED` | no | no |

### 3.2 Derived annual prices (owner O5)

Computed by ONE server function and returned on every plan response (platform and public). **Every intermediate is a
`long` or a `BigDecimal`** with `RoundingMode.HALF_UP`, never an `int` and never floating point: at the documented bound
`monthlyPricePesewas * 12 * 100` is 120,000,000,000, which overflows a 32-bit `int` (max 2,147,483,647) and would yield a
wrong or negative price (Security M3). The results fit in `long` (and in a JSON number) with a wide margin.

```
annualPricePesewas             = round_half_up(monthlyPricePesewas * 12 * (100 - annualDiscountPercent) / 100)
annualMonthlyEquivalentPesewas = round_half_up(annualPricePesewas / 12)
annualSavingPesewas            = monthlyPricePesewas * 12 - annualPricePesewas
```

`round_half_up` rounds to whole pesewas, a fraction of exactly .5 away from zero (`RoundingMode.HALF_UP`; all values are
>= 0). The pricing page shows `annualMonthlyEquivalentPesewas` "/ month", "Billed GHS `annualPricePesewas` yearly" and
"Save GHS `annualSavingPesewas` / year"; `annualMonthlyEquivalentPesewas * 12` may differ from `annualPricePesewas` by a few
pesewas, the billed amount is `annualPricePesewas`.

Worked values (the PLAN-01 unit test pins every row):

| monthly | % | exact annual | `annualPricePesewas` | exact / 12 | `annualMonthlyEquivalentPesewas` | `annualSavingPesewas` | note |
|---|---|---|---|---|---|---|---|
| 14900 | 20 | 143040 | **143040** | 11920 | **11920** | **35760** | seed Starter (GHS 149 -> 1,430.40 / yr) |
| 39900 | 20 | 383040 | **383040** | 31920 | **31920** | **95760** | seed Growth (GHS 399 -> 3,830.40 / yr) |
| 99900 | 20 | 959040 | **959040** | 79920 | **79920** | **239760** | seed Scale (GHS 999 -> 9,590.40 / yr) |
| 44900 | 15 | 457980 | 457980 | 38165 | 38165 | 80820 | example `plan-updated` |
| 14901 | 20 | 143049.6 | 143050 | 11920.83... | 11921 | 35762 | annual rounds up |
| 14999 | 15 | 152989.8 | 152990 | 12749.16... | 12749 | 26998 | |
| 12345 | 17 | 122956.2 | 122956 | 10246.33... | 10246 | 25184 | annual rounds down |
| 14902 | 23 | 137694.48 | 137694 | **11474.5** | **11475** | 41130 | per-month lands on .5: HALF_UP gives 11475 (HALF_EVEN would give 11474) |
| 1 | 50 | 6 | 6 | **0.5** | **1** | 6 | smallest .5 case |
| 14900 | 0 | 178800 | 178800 | 14900 | 14900 | 0 | no discount |
| 14900 | 99 | 1788 | 1788 | 149 | 149 | 177012 | the highest discount a plan can have (B1) |
| 14900 | 100 | 0 | 0 | 0 | 0 | 178800 | the function only: no plan can store 100 (B1) |
| 0 | 20 | 0 | 0 | 0 | 0 | 0 | free plan |
| 100000000 | 0 | 1200000000 | 1200000000 | 100000000 | 100000000 | 0 | bound; intermediate 120,000,000,000 overflows `int` |
| 100000000 | 1 | 1188000000 | 1188000000 | 99000000 | 99000000 | 12000000 | bound; intermediate 118,800,000,000 |
| 100000000 | 20 | 960000000 | 960000000 | 80000000 | 80000000 | 240000000 | bound |
| 99999999 | 33 | 803999991.96 | 803999992 | 66999999.33... | 66999999 | 395999996 | near the bound, both roundings |

The annual price itself can never land on exactly .5 pesewa: `monthly * 12 * (100 - p) / 100 = monthly * 3 * (100 - p) / 25`,
so its fraction is a multiple of 1/25 (0.04) and never 0.5. Only the per-month equivalent can hit .5 (rows 14902/23 and 1/50).

### 3.3 Entitlements

`Entitlement` = `{ "featureKey", "enabled", "limitValue" }`.

- **BOOLEAN**: `enabled` is the switch; `limitValue` is always `null`. Writing a non-null `limitValue` for a BOOLEAN key
  is `400` (`... .limitValue`: `must be null for a BOOLEAN feature`).
- **LIMIT**: `limitValue` is the cap: an integer `>= 0`, `null` = **unlimited**, `0` = none allowed. `enabled` is derived
  (`limitValue == null || limitValue > 0`) for display; it is ignored on write. A negative value is `400`.
- A catalog key with no stored row reads as off (BOOLEAN `enabled: false`) or `0` (LIMIT). A stored key that is not in
  the catalog is ignored on read (and logged), never returned.
- A new plan (POST) starts with every BOOLEAN off and every LIMIT `0`; entitlements change only through the matrix (8).
- An unknown `featureKey` in a write is `400` (`... .featureKey`: `unknown feature`). The same key twice in one plan item
  is `400`.

## 4. Endpoints at a glance

| Endpoint | Auth | Success | Purpose |
|---|---|---|---|
| `GET /api/v1/platform/plans` | SUPER_ADMIN | 200 | every plan (incl. inactive and non-public) with entitlements, tenant counts, and the catalog |
| `POST /api/v1/platform/plans` | SUPER_ADMIN | 201 | create a plan |
| `PUT /api/v1/platform/plans/{id}` | SUPER_ADMIN | 200 | replace a plan's fields (not its entitlements) |
| `PUT /api/v1/platform/plans/matrix` | SUPER_ADMIN | 200 | entitlements (and optionally fields) of several plans in ONE transaction |
| `GET /api/v1/platform/plans/audit` | SUPER_ADMIN | 200 | plan audit log, paged, newest first |
| `PUT /api/v1/platform/tenants/{slug}/plan` | SUPER_ADMIN | 200 | set one tenant's plan, trial end or subscription status |
| `GET /api/v1/platform/onboarding/plans` | public | 200 | public active plans for the pricing page and the signup wizard |
| `GET /api/v1/admin/subscription` | tenant ADMIN, FRONT_DESK | 200 | the caller's tenant: plan, status, trial, read-only flag, entitlements, usage |

There is **no delete** (deactivate with `active: false`), no `GET /platform/plans/{id}` (use the list), and no
per-plan entitlements endpoint (use the matrix).

Platform endpoints (`/api/v1/platform/plans/**`, `/api/v1/platform/tenants/{slug}/plan`) follow platform-tenants.md:
`platformAccessToken` cookie, platform CORS allow-list (any other `Origin` is `403` from CORS), tenant cookies and
tenant JWTs of any role never authenticate (`401`), an authenticated non-SUPER_ADMIN gets `403`.

<!-- example: platform-unauthenticated response ErrorEnvelope 401 -->
```json
{ "description": "Full authentication is required to access this resource", "data": null }
```

<!-- example: platform-forbidden response ErrorEnvelope 403 -->
```json
{ "description": "Access Denied: You do not have permission to access this resource.", "data": null }
```

(PLAN-01 correction: the `403` comes from the `SecurityConfig` matcher's access-denied handler, whose text is the one above
for every route; it was documented as `Access Denied`, the text of a method-level `@PreAuthorize` refusal. Branch on
the status, never on the text.)

## 5. `GET /api/v1/platform/plans`

No query parameters. `data.plans`: every plan in `sortOrder`, then `id`, in the platform shape. `data.features`: the
catalog. Read-only transaction, no audit row.

<!-- example: platform-plans-list response PlanCatalogEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "plans": [
      {
        "id": 1,
        "code": "STARTER",
        "name": "Starter",
        "tagline": "FOR YOUR FIRST SALES",
        "description": "Everything you need to launch your first online store.",
        "monthlyPricePesewas": 14900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 143040,
        "annualMonthlyEquivalentPesewas": 11920,
        "annualSavingPesewas": 35760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 150,
        "isPublic": true,
        "isDefaultForSignup": true,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Your launch essentials",
        "marketingBullets": [
          "Free platform subdomain for your store",
          "Up to 50 products",
          "Integrated online checkout & payment processing",
          "Up to 3 active coupon codes",
          "Standard storefront templates"
        ],
        "sortOrder": 10,
        "active": true,
        "updatedAt": "2026-11-27T09:40:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": false, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 50},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": false, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": false, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": 3},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": false, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": false, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": false, "limitValue": 0},
          {"featureKey": "LOGIN_OTP", "enabled": false, "limitValue": null}
        ],
        "version": 7,
        "updatedBy": "root@platform.example",
        "tenantCounts": {"TRIALING": 9, "ACTIVE": 0, "PAST_DUE": 0, "CANCELED": 1}
      },
      {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "tagline": "FOR ESTABLISHED SELLERS",
        "description": "Full brand ownership and tools to maximize conversions.",
        "monthlyPricePesewas": 39900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 383040,
        "annualMonthlyEquivalentPesewas": 31920,
        "annualSavingPesewas": 95760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 100,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": true,
        "badgeLabel": "Most popular",
        "bulletsHeading": "Everything in Starter, plus:",
        "marketingBullets": [
          "Custom domain connection (yourbrand.com)",
          "Up to 1,000 products & inventory management",
          "Full storefront customisation (theme & layout editor)",
          "Shop-wide discounts & advanced coupon rules",
          "Tax configuration & sales reports",
          "Walk-in point of sale",
          "Lower platform transaction fees"
        ],
        "sortOrder": 20,
        "active": true,
        "updatedAt": "2026-11-27T09:45:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 1000},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": 3},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ],
        "version": 3,
        "updatedBy": "root@platform.example",
        "tenantCounts": {"TRIALING": 2, "ACTIVE": 10, "PAST_DUE": 0, "CANCELED": 0}
      },
      {
        "id": 3,
        "code": "SCALE",
        "name": "Scale",
        "tagline": "FOR HIGH-VOLUME BRANDS",
        "description": "Advanced operations, team access, and lowest fees.",
        "monthlyPricePesewas": 99900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 959040,
        "annualMonthlyEquivalentPesewas": 79920,
        "annualSavingPesewas": 239760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 50,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Everything in Growth, plus:",
        "marketingBullets": [
          "Unlimited products, staff and storage locations",
          "Stock transfers & stock conversion",
          "Accounting & bookkeeping",
          "Lowest transaction fee tier"
        ],
        "sortOrder": 30,
        "active": true,
        "updatedAt": "2026-11-27T09:00:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": null},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": null},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": null},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ],
        "version": 0,
        "updatedBy": null,
        "tenantCounts": {"TRIALING": 0, "ACTIVE": 3, "PAST_DUE": 0, "CANCELED": 0}
      }
    ],
    "features": [
      {"key": "CUSTOM_DOMAIN", "kind": "BOOLEAN", "label": "Custom domain", "group": "Storefront"},
      {
        "key": "THEME_ADVANCED",
        "kind": "BOOLEAN",
        "label": "Theme customisation",
        "group": "Storefront"
      },
      {"key": "MAX_PRODUCTS", "kind": "LIMIT", "label": "Products", "group": "Catalog"},
      {
        "key": "PRODUCT_FAMILIES",
        "kind": "BOOLEAN",
        "label": "Product families and pack sizes",
        "group": "Catalog"
      },
      {"key": "WALK_IN_POS", "kind": "BOOLEAN", "label": "Walk-in point of sale", "group": "Orders"},
      {"key": "SHOP_WIDE_DISCOUNTS", "kind": "BOOLEAN", "label": "Shop-wide discounts", "group": "Marketing"},
      {"key": "MAX_ACTIVE_COUPONS", "kind": "LIMIT", "label": "Active coupons", "group": "Marketing"},
      {
        "key": "INVENTORY_MANAGEMENT",
        "kind": "BOOLEAN",
        "label": "Inventory adjustments and history",
        "group": "Inventory"
      },
      {
        "key": "STOCK_TRANSFERS",
        "kind": "BOOLEAN",
        "label": "Stock transfers between locations",
        "group": "Inventory"
      },
      {"key": "STOCK_CONVERSION", "kind": "BOOLEAN", "label": "Stock conversion", "group": "Inventory"},
      {"key": "MAX_LOCATIONS", "kind": "LIMIT", "label": "Storage locations", "group": "Inventory"},
      {"key": "SALES_REPORTS", "kind": "BOOLEAN", "label": "Sales reports", "group": "Finance and reports"},
      {"key": "TAX_CONFIG", "kind": "BOOLEAN", "label": "Tax configuration", "group": "Finance and reports"},
      {
        "key": "ACCOUNTING",
        "kind": "BOOLEAN",
        "label": "Accounting and bookkeeping",
        "group": "Finance and reports"
      },
      {
        "key": "MAX_STAFF",
        "kind": "LIMIT",
        "label": "Front-desk staff accounts",
        "group": "Team and security"
      },
      {"key": "LOGIN_OTP", "kind": "BOOLEAN", "label": "Login one-time codes", "group": "Team and security"}
    ]
  }
}
```

## 6. `POST /api/v1/platform/plans` and `PUT /api/v1/platform/plans/{id}`

**Create.** Body `PlanCreateRequest`: `code` plus every writable field of 3.1 (`name`, `monthlyPricePesewas`,
`annualDiscountPercent`, `trialDays`, `transactionFeeBps`, `isPublic`, `isDefaultForSignup`, `highlighted`,
`marketingBullets`, `sortOrder`, `active` required; `tagline`, `description`, `badgeLabel`, `bulletsHeading` optional,
absent = `null`). Answers `201` with the new plan (platform shape, `version` 0, entitlements all off / 0, counts 0).

<!-- example: plan-create-request valid PlanCreateRequest -->
```json
{
  "code": "ENTERPRISE",
  "name": "Enterprise",
  "tagline": null,
  "description": "Custom contracts for large brands.",
  "monthlyPricePesewas": 249900,
  "annualDiscountPercent": 25,
  "trialDays": 30,
  "transactionFeeBps": 40,
  "isPublic": false,
  "isDefaultForSignup": false,
  "highlighted": false,
  "badgeLabel": null,
  "bulletsHeading": null,
  "marketingBullets": [],
  "sortOrder": 40,
  "active": true
}
```

<!-- example: plan-created response PlanEnvelope 201 -->
```json
{
  "description": null,
  "data": {
    "id": 4,
    "code": "ENTERPRISE",
    "name": "Enterprise",
    "tagline": null,
    "description": "Custom contracts for large brands.",
    "monthlyPricePesewas": 249900,
    "annualDiscountPercent": 25,
    "annualPricePesewas": 2249100,
    "annualMonthlyEquivalentPesewas": 187425,
    "annualSavingPesewas": 749700,
    "currency": "GHS",
    "trialDays": 30,
    "transactionFeeBps": 40,
    "isPublic": false,
    "isDefaultForSignup": false,
    "highlighted": false,
    "badgeLabel": null,
    "bulletsHeading": null,
    "marketingBullets": [],
    "sortOrder": 40,
    "active": true,
    "updatedAt": "2026-11-27T10:15:00.25Z",
    "entitlements": [
      {"featureKey": "CUSTOM_DOMAIN", "enabled": false, "limitValue": null},
      {"featureKey": "THEME_ADVANCED", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_PRODUCTS", "enabled": false, "limitValue": 0},
      {"featureKey": "PRODUCT_FAMILIES", "enabled": false, "limitValue": null},
      {"featureKey": "WALK_IN_POS", "enabled": false, "limitValue": null},
      {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": false, "limitValue": 0},
      {"featureKey": "INVENTORY_MANAGEMENT", "enabled": false, "limitValue": null},
      {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
      {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_LOCATIONS", "enabled": false, "limitValue": 0},
      {"featureKey": "SALES_REPORTS", "enabled": false, "limitValue": null},
      {"featureKey": "TAX_CONFIG", "enabled": false, "limitValue": null},
      {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_STAFF", "enabled": false, "limitValue": 0},
      {"featureKey": "LOGIN_OTP", "enabled": false, "limitValue": null}
    ],
    "version": 0,
    "updatedBy": "root@platform.example",
    "tenantCounts": {"TRIALING": 0, "ACTIVE": 0, "PAST_DUE": 0, "CANCELED": 0}
  }
}
```

**Update.** Body `PlanUpdateRequest`: `version` (the version the client read) plus the same writable fields; it is a
**full replace** (an absent optional text is stored as `null`, send the current value of fields you do not change).
`code` is not part of the body; a `code` that differs from the stored one is `400` (`code`: `code cannot be changed`),
an equal one is ignored. Answers `200` with the saved plan (new `version`). A body equal to the stored values writes
nothing: no version bump, no audit row, `200` with the unchanged plan. Unknown `{id}`: `404 PLAN_NOT_FOUND`. Stale
`version`: `409 PLAN_VERSION_CONFLICT` (9).

<!-- example: plan-update-request valid PlanUpdateRequest -->
```json
{
  "version": 3,
  "name": "Growth",
  "tagline": "FOR ESTABLISHED SELLERS",
  "description": "Full brand ownership and tools to maximize conversions.",
  "monthlyPricePesewas": 44900,
  "annualDiscountPercent": 15,
  "trialDays": 14,
  "transactionFeeBps": 100,
  "isPublic": true,
  "isDefaultForSignup": false,
  "highlighted": true,
  "badgeLabel": "Most popular",
  "bulletsHeading": "Everything in Starter, plus:",
  "marketingBullets": [
    "Custom domain connection (yourbrand.com)",
    "Up to 1,000 products & inventory management",
    "Full storefront customisation (theme & layout editor)",
    "Shop-wide discounts & advanced coupon rules",
    "Tax configuration & sales reports",
    "Walk-in point of sale",
    "Lower platform transaction fees"
  ],
  "sortOrder": 20,
  "active": true
}
```

<!-- example: plan-updated response PlanEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "id": 2,
    "code": "GROWTH",
    "name": "Growth",
    "tagline": "FOR ESTABLISHED SELLERS",
    "description": "Full brand ownership and tools to maximize conversions.",
    "monthlyPricePesewas": 44900,
    "annualDiscountPercent": 15,
    "annualPricePesewas": 457980,
    "annualMonthlyEquivalentPesewas": 38165,
    "annualSavingPesewas": 80820,
    "currency": "GHS",
    "trialDays": 14,
    "transactionFeeBps": 100,
    "isPublic": true,
    "isDefaultForSignup": false,
    "highlighted": true,
    "badgeLabel": "Most popular",
    "bulletsHeading": "Everything in Starter, plus:",
    "marketingBullets": [
      "Custom domain connection (yourbrand.com)",
      "Up to 1,000 products & inventory management",
      "Full storefront customisation (theme & layout editor)",
      "Shop-wide discounts & advanced coupon rules",
      "Tax configuration & sales reports",
      "Walk-in point of sale",
      "Lower platform transaction fees"
    ],
    "sortOrder": 20,
    "active": true,
    "updatedAt": "2026-11-27T11:00:00Z",
    "entitlements": [
      {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
      {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
      {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 1000},
      {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
      {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
      {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
      {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
      {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
      {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
      {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
      {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
      {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
      {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": 3},
      {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
    ],
    "version": 4,
    "updatedBy": "root@platform.example",
    "tenantCounts": {"TRIALING": 2, "ACTIVE": 10, "PAST_DUE": 0, "CANCELED": 0}
  }
}
```

Errors of both (and of the matrix):

| HTTP | When | Body |
|---|---|---|
| 400 | a field missing, of the wrong type, out of range (3.1), too long, a forbidden character (section 1), more than 12 bullets, a blank bullet or name, a fraction where an integer is required | `Validation failed` + field map |
| 400 | a plan rule of section 7 | `Validation failed` + field map naming the field |
| 400 | body not JSON / unreadable | `Request body is missing or malformed.` |
| 401 / 403 | not signed in as a platform admin / not SUPER_ADMIN | section 4 |
| 404 | `{id}` (or a matrix `id`) unknown | `{"description": "Plan not found", "data": {"code": "PLAN_NOT_FOUND"}}` |
| 409 | create with a `code` that exists (case-sensitive; codes are upper case) | `{"description": "A plan with this code already exists", "data": {"code": "PLAN_CODE_TAKEN"}}` |
| 409 | stale `version` | `PLAN_VERSION_CONFLICT`, section 9 |

<!-- example: plan-validation-error response ValidationErrorEnvelope 400 -->
```json
{ "description": "Validation failed", "data": { "annualDiscountPercent": "must be less than or equal to 99" } }
```

<!-- example: plan-rule-error response ValidationErrorEnvelope 400 -->
```json
{ "description": "Validation failed", "data": { "active": "the default sign-up plan cannot be deactivated" } }
```

<!-- example: plan-code-taken response CodedErrorEnvelope 409 -->
```json
{ "description": "A plan with this code already exists", "data": { "code": "PLAN_CODE_TAKEN" } }
```

<!-- example: plan-not-found response CodedErrorEnvelope 404 -->
```json
{ "description": "Plan not found", "data": { "code": "PLAN_NOT_FOUND" } }
```

Rejected request examples (each fails the schema and the server answers `400`):

<!-- example: plan-create-bad-code invalid PlanCreateRequest 400 -->
```json
{ "code": "growth", "name": "Growth", "monthlyPricePesewas": 39900, "annualDiscountPercent": 20, "trialDays": 14, "transactionFeeBps": 100, "isPublic": true, "isDefaultForSignup": false, "highlighted": false, "marketingBullets": [], "sortOrder": 20, "active": true }
```

<!-- example: plan-create-discount-100 invalid PlanCreateRequest 400 -->
```json
{ "code": "BIG_SALE", "name": "Big sale", "monthlyPricePesewas": 39900, "annualDiscountPercent": 100, "trialDays": 14, "transactionFeeBps": 100, "isPublic": true, "isDefaultForSignup": false, "highlighted": false, "marketingBullets": [], "sortOrder": 20, "active": true }
```

<!-- example: plan-create-fractional-price invalid PlanCreateRequest 400 -->
```json
{ "code": "DECIMAL", "name": "Decimal", "monthlyPricePesewas": 149.5, "annualDiscountPercent": 20, "trialDays": 14, "transactionFeeBps": 100, "isPublic": true, "isDefaultForSignup": false, "highlighted": false, "marketingBullets": [], "sortOrder": 20, "active": true }
```

<!-- example: plan-update-trial-too-long invalid PlanUpdateRequest 400 -->
```json
{ "version": 3, "name": "Growth", "monthlyPricePesewas": 39900, "annualDiscountPercent": 20, "trialDays": 366, "transactionFeeBps": 100, "isPublic": true, "isDefaultForSignup": false, "highlighted": true, "marketingBullets": [], "sortOrder": 20, "active": true }
```

<!-- example: plan-update-fee-too-high invalid PlanUpdateRequest 400 -->
```json
{ "version": 3, "name": "Growth", "monthlyPricePesewas": 39900, "annualDiscountPercent": 20, "trialDays": 14, "transactionFeeBps": 1001, "isPublic": true, "isDefaultForSignup": false, "highlighted": true, "marketingBullets": [], "sortOrder": 20, "active": true }
```

<!-- example: plan-create-bidi-bullet invalid PlanCreateRequest 400 -->
```json
{ "code": "TRICKY", "name": "Tricky", "monthlyPricePesewas": 39900, "annualDiscountPercent": 20, "trialDays": 14, "transactionFeeBps": 100, "isPublic": true, "isDefaultForSignup": false, "highlighted": false, "marketingBullets": ["Only GHS \u202e009 a month"], "sortOrder": 20, "active": true }
```

<!-- example: plan-create-blank-bullet invalid PlanCreateRequest 400 -->
```json
{ "code": "BLANK", "name": "Blank", "monthlyPricePesewas": 39900, "annualDiscountPercent": 20, "trialDays": 14, "transactionFeeBps": 100, "isPublic": true, "isDefaultForSignup": false, "highlighted": false, "marketingBullets": ["   "], "sortOrder": 20, "active": true }
```

<!-- example: plan-update-missing-version invalid PlanUpdateRequest 400 -->
```json
{ "name": "Growth", "monthlyPricePesewas": 39900, "annualDiscountPercent": 20, "trialDays": 14, "transactionFeeBps": 100, "isPublic": true, "isDefaultForSignup": false, "highlighted": true, "marketingBullets": [], "sortOrder": 20, "active": true }
```

## 7. Plan rules (checked on create, update and on the final state of a matrix write)

Violations are `400 Validation failed` with the field named; nothing is written.

| Rule | Field in the 400 |
|---|---|
| Exactly one plan is `isDefaultForSignup`. Setting it `true` on a plan **moves** the flag: the previous default is cleared in the same transaction (its `version` goes up and it gets its own audit row). Setting it `false` on the current default without another plan taking it is refused | `isDefaultForSignup`: `another plan must become the default first` |
| The default sign-up plan must be `active` | `active`: `the default sign-up plan cannot be deactivated` (or, when setting the flag on an inactive plan, `isDefaultForSignup`: `an inactive plan cannot be the default`) |
| At least one plan must stay both `isPublic` and `active` | `isPublic` or `active`: `at least one public active plan must remain` |
| In one matrix request, at most one item may set `isDefaultForSignup: true` | `plans[i].plan.isDefaultForSignup`: `only one plan can be the default` |

The default plan does not have to be public (an unlisted "launch" plan is allowed). Deactivating a plan or making it
non-public removes it from the public list at once; tenants on it keep working with its entitlements, and the platform
console still lists it.

## 8. `PUT /api/v1/platform/plans/matrix`

Updates several plans in **one transaction, all-or-nothing**. Body `PlanMatrixRequest`:

- `plans`: 1..50 items, each `{ "id", "version", "entitlements"?, "plan"? }` with at least one of `entitlements` / `plan`;
  the same `id` twice is `400`.
- `entitlements`: 1..16 entries (at most one per catalog key, Security L3) to change; others keep their stored value. BOOLEAN: `{ "featureKey", "enabled" }`;
  LIMIT: `{ "featureKey", "limitValue" }` (`null` = unlimited). Rules in 3.3.
- `plan`: optional full replacement of the plan's writable fields (same body as `PUT /{id}` without `version`).

Checks run in this order; the first failure answers and nothing is written:

1. **400 field validation**: bean validation of the body (bounds of 3.1, `limitValue >= 0`, 1..50 items, 1..16
   entitlements) and the request content that needs no stored data: the same `id` twice, an item with neither
   `entitlements` nor `plan`, an unknown or repeated `featureKey`, a `limitValue` on a BOOLEAN key, a LIMIT key without
   `limitValue` (3.3).
2. **404 `PLAN_NOT_FOUND`**: an item `id` that does not exist.
3. **409 `PLAN_VERSION_CONFLICT`**: if ANY item's `version` is stale, listing **every** stale item (section 9).
4. **400 plan rules** of section 7, checked on the final state of the whole catalog.

An item whose values equal the stored ones is version-checked but writes nothing (no bump, no audit row).

On success: `200` with the same body as `GET /platform/plans` (all plans, new versions, catalog), so the client replaces
its whole state. Each changed plan gets one audit row (`PLAN_MATRIX_UPDATE`). Entitlement changes are effective for every
tenant on the plan from the next request after the commit (cache evicted after commit, PLAN-02 AC1).

Example: move `WALK_IN_POS` out of Growth (Scale already has it), give Starter 100 products and a 30-day trial:

<!-- example: matrix-request valid PlanMatrixRequest -->
```json
{
  "plans": [
    {
      "id": 2,
      "version": 4,
      "entitlements": [{"featureKey": "WALK_IN_POS", "enabled": false}],
      "plan": {
        "name": "Growth",
        "tagline": "FOR ESTABLISHED SELLERS",
        "description": "Full brand ownership and tools to maximize conversions.",
        "monthlyPricePesewas": 44900,
        "annualDiscountPercent": 15,
        "trialDays": 14,
        "transactionFeeBps": 100,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": true,
        "badgeLabel": "Most popular",
        "bulletsHeading": "Everything in Starter, plus:",
        "marketingBullets": [
          "Custom domain connection (yourbrand.com)",
          "Up to 1,000 products & inventory management",
          "Full storefront customisation (theme & layout editor)",
          "Shop-wide discounts & advanced coupon rules",
          "Tax configuration & sales reports",
          "Lower platform transaction fees"
        ],
        "sortOrder": 20,
        "active": true
      }
    },
    {
      "id": 1,
      "version": 7,
      "entitlements": [{"featureKey": "MAX_PRODUCTS", "limitValue": 100}],
      "plan": {
        "name": "Starter",
        "tagline": "FOR YOUR FIRST SALES",
        "description": "Everything you need to launch your first online store.",
        "monthlyPricePesewas": 14900,
        "annualDiscountPercent": 20,
        "trialDays": 30,
        "transactionFeeBps": 150,
        "isPublic": true,
        "isDefaultForSignup": true,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Your launch essentials",
        "marketingBullets": [
          "Free platform subdomain for your store",
          "Up to 100 products",
          "Integrated online checkout & payment processing",
          "Up to 3 active coupon codes",
          "Standard storefront templates"
        ],
        "sortOrder": 10,
        "active": true
      }
    }
  ]
}
```

<!-- example: matrix-response response PlanCatalogEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "plans": [
      {
        "id": 1,
        "code": "STARTER",
        "name": "Starter",
        "tagline": "FOR YOUR FIRST SALES",
        "description": "Everything you need to launch your first online store.",
        "monthlyPricePesewas": 14900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 143040,
        "annualMonthlyEquivalentPesewas": 11920,
        "annualSavingPesewas": 35760,
        "currency": "GHS",
        "trialDays": 30,
        "transactionFeeBps": 150,
        "isPublic": true,
        "isDefaultForSignup": true,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Your launch essentials",
        "marketingBullets": [
          "Free platform subdomain for your store",
          "Up to 100 products",
          "Integrated online checkout & payment processing",
          "Up to 3 active coupon codes",
          "Standard storefront templates"
        ],
        "sortOrder": 10,
        "active": true,
        "updatedAt": "2026-11-27T12:00:00.5Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": false, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 100},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": false, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": false, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": 3},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": false, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": false, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": false, "limitValue": 0},
          {"featureKey": "LOGIN_OTP", "enabled": false, "limitValue": null}
        ],
        "version": 8,
        "updatedBy": "root@platform.example",
        "tenantCounts": {"TRIALING": 9, "ACTIVE": 0, "PAST_DUE": 0, "CANCELED": 1}
      },
      {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "tagline": "FOR ESTABLISHED SELLERS",
        "description": "Full brand ownership and tools to maximize conversions.",
        "monthlyPricePesewas": 44900,
        "annualDiscountPercent": 15,
        "annualPricePesewas": 457980,
        "annualMonthlyEquivalentPesewas": 38165,
        "annualSavingPesewas": 80820,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 100,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": true,
        "badgeLabel": "Most popular",
        "bulletsHeading": "Everything in Starter, plus:",
        "marketingBullets": [
          "Custom domain connection (yourbrand.com)",
          "Up to 1,000 products & inventory management",
          "Full storefront customisation (theme & layout editor)",
          "Shop-wide discounts & advanced coupon rules",
          "Tax configuration & sales reports",
          "Lower platform transaction fees"
        ],
        "sortOrder": 20,
        "active": true,
        "updatedAt": "2026-11-27T12:00:00.5Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 1000},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": false, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": 3},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ],
        "version": 5,
        "updatedBy": "root@platform.example",
        "tenantCounts": {"TRIALING": 2, "ACTIVE": 10, "PAST_DUE": 0, "CANCELED": 0}
      },
      {
        "id": 3,
        "code": "SCALE",
        "name": "Scale",
        "tagline": "FOR HIGH-VOLUME BRANDS",
        "description": "Advanced operations, team access, and lowest fees.",
        "monthlyPricePesewas": 99900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 959040,
        "annualMonthlyEquivalentPesewas": 79920,
        "annualSavingPesewas": 239760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 50,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Everything in Growth, plus:",
        "marketingBullets": [
          "Unlimited products, staff and storage locations",
          "Stock transfers & stock conversion",
          "Accounting & bookkeeping",
          "Lowest transaction fee tier"
        ],
        "sortOrder": 30,
        "active": true,
        "updatedAt": "2026-11-27T09:00:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": null},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": null},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": null},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ],
        "version": 0,
        "updatedBy": null,
        "tenantCounts": {"TRIALING": 0, "ACTIVE": 3, "PAST_DUE": 0, "CANCELED": 0}
      }
    ],
    "features": [
      {"key": "CUSTOM_DOMAIN", "kind": "BOOLEAN", "label": "Custom domain", "group": "Storefront"},
      {
        "key": "THEME_ADVANCED",
        "kind": "BOOLEAN",
        "label": "Theme customisation",
        "group": "Storefront"
      },
      {"key": "MAX_PRODUCTS", "kind": "LIMIT", "label": "Products", "group": "Catalog"},
      {
        "key": "PRODUCT_FAMILIES",
        "kind": "BOOLEAN",
        "label": "Product families and pack sizes",
        "group": "Catalog"
      },
      {"key": "WALK_IN_POS", "kind": "BOOLEAN", "label": "Walk-in point of sale", "group": "Orders"},
      {"key": "SHOP_WIDE_DISCOUNTS", "kind": "BOOLEAN", "label": "Shop-wide discounts", "group": "Marketing"},
      {"key": "MAX_ACTIVE_COUPONS", "kind": "LIMIT", "label": "Active coupons", "group": "Marketing"},
      {
        "key": "INVENTORY_MANAGEMENT",
        "kind": "BOOLEAN",
        "label": "Inventory adjustments and history",
        "group": "Inventory"
      },
      {
        "key": "STOCK_TRANSFERS",
        "kind": "BOOLEAN",
        "label": "Stock transfers between locations",
        "group": "Inventory"
      },
      {"key": "STOCK_CONVERSION", "kind": "BOOLEAN", "label": "Stock conversion", "group": "Inventory"},
      {"key": "MAX_LOCATIONS", "kind": "LIMIT", "label": "Storage locations", "group": "Inventory"},
      {"key": "SALES_REPORTS", "kind": "BOOLEAN", "label": "Sales reports", "group": "Finance and reports"},
      {"key": "TAX_CONFIG", "kind": "BOOLEAN", "label": "Tax configuration", "group": "Finance and reports"},
      {
        "key": "ACCOUNTING",
        "kind": "BOOLEAN",
        "label": "Accounting and bookkeeping",
        "group": "Finance and reports"
      },
      {
        "key": "MAX_STAFF",
        "kind": "LIMIT",
        "label": "Front-desk staff accounts",
        "group": "Team and security"
      },
      {"key": "LOGIN_OTP", "kind": "BOOLEAN", "label": "Login one-time codes", "group": "Team and security"}
    ]
  }
}
```

Errors specific to the matrix (plus the table of section 6):

<!-- example: matrix-wrong-kind-error response ValidationErrorEnvelope 400 -->
```json
{ "description": "Validation failed", "data": { "plans[0].entitlements[0].limitValue": "must be null for a BOOLEAN feature" } }
```

<!-- example: matrix-unknown-feature-error response ValidationErrorEnvelope 400 -->
```json
{ "description": "Validation failed", "data": { "plans[0].entitlements[0].featureKey": "unknown feature" } }
```

<!-- example: matrix-negative-limit invalid PlanMatrixRequest 400 -->
```json
{ "plans": [ { "id": 1, "version": 7, "entitlements": [ { "featureKey": "MAX_PRODUCTS", "limitValue": -1 } ] } ] }
```

<!-- example: matrix-item-without-change invalid PlanMatrixRequest 400 -->
```json
{ "plans": [ { "id": 1, "version": 7 } ] }
```

<!-- example: matrix-too-many-entitlements invalid PlanMatrixRequest 400 -->
```json
{ "plans": [ { "id": 1, "version": 7, "entitlements": [ {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true}, {"featureKey": "CUSTOM_DOMAIN", "enabled": true} ] } ] }
```

<!-- example: matrix-empty invalid PlanMatrixRequest 400 -->
```json
{ "plans": [] }
```

## 9. Optimistic locking: `409 PLAN_VERSION_CONFLICT`

Every plan write carries the `version` the client read. If the stored version differs, nothing is written and the
answer is:

<!-- example: matrix-conflict response PlanVersionConflictEnvelope 409 -->
```json
{
  "description": "Another admin changed these plans. Reload them and apply your changes again.",
  "data": {
    "code": "PLAN_VERSION_CONFLICT",
    "conflicts": [ { "planId": 2, "expectedVersion": 4, "currentVersion": 5 } ]
  }
}
```

`conflicts` lists every stale plan of the request (one entry for `PUT /{id}`), `expectedVersion` = what the client sent,
`currentVersion` = what is stored. Two writers from the same version: exactly one wins, the other gets this 409. The
server never retries or merges. This is a dedicated code: the generic JPA optimistic-lock handler (`503 TRY_AGAIN`,
errors.md) must not answer plan writes. The console keeps the user's edits, shows which plans changed, and offers
"reload latest" or "review" (PLAN-04 AC5); it never re-sends automatically with the new version.

Note that moving `isDefaultForSignup` (section 7) bumps the version of the plan that loses the flag, so a client holding
that plan gets a 409 on its next write of it.

## 10. `GET /api/v1/platform/plans/audit`

Query: `page` (0-based, default 0, `0..1000000`), `size` (default 20, capped at 100; the response reports the effective
size), `planId` (optional, only rows of that plan), `tenantSlug` (optional, only rows of that tenant). Newest first
(`id` descending); bad parameters are `400` like the tenant list. Every create, update, matrix change and tenant plan
change writes one row per affected plan or tenant, in the same transaction as the change.

Row keys (exactly these): `id`, `occurredAt` (timestamp), `actorEmail` (platform admin; SUPER_ADMIN data, do not log or
cache in shared storage), `action` (`PLAN_CREATE`, `PLAN_UPDATE`, `PLAN_MATRIX_UPDATE`, `TENANT_PLAN_UPDATE`), `planId` /
`planCode` (the plan; for `TENANT_PLAN_UPDATE` the tenant's plan after the change), `tenantSlug` (only for
`TENANT_PLAN_UPDATE`, else `null`), `changes` (only changed fields: `{ "field", "before", "after" }`). Field names:

- plan fields by their JSON name (`monthlyPricePesewas`, `marketingBullets`, ...); `before` / `after` are the JSON
  values (`null` on create for `before`);
- entitlements as `entitlements.<KEY>`: BOOLEAN `before` / `after` are booleans, LIMIT ones the limit (`null` =
  unlimited);
- tenant changes as `planCode`, `trialEndsAt`, `subscriptionStatus`.

The table also stores the immutable platform admin id of the actor next to `actorEmail` (not returned, like the tenant
audit log), and it is append-only: no update or delete path exists in code (PLAN-01 tests it). Values are stored data:
render them as text only. Derived fields are never audited (they follow from price and percent).
Tenant plan changes ALSO appear in `GET /api/v1/platform/tenants/{slug}/audit` (platform-tenants.md).

<!-- example: plan-audit-page response PlanAuditPageEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "items": [
      {
        "id": 103,
        "occurredAt": "2026-11-27T13:05:00.000001Z",
        "actorEmail": "root@platform.example",
        "action": "TENANT_PLAN_UPDATE",
        "planId": 3,
        "planCode": "SCALE",
        "tenantSlug": "acme",
        "changes": [ { "field": "planCode", "before": "GROWTH", "after": "SCALE" } ]
      },
      {
        "id": 102,
        "occurredAt": "2026-11-27T12:00:00.5Z",
        "actorEmail": "root@platform.example",
        "action": "PLAN_MATRIX_UPDATE",
        "planId": 1,
        "planCode": "STARTER",
        "tenantSlug": null,
        "changes": [
          { "field": "trialDays", "before": 14, "after": 30 },
          { "field": "entitlements.MAX_PRODUCTS", "before": 50, "after": 100 }
        ]
      },
      {
        "id": 101,
        "occurredAt": "2026-11-27T12:00:00.5Z",
        "actorEmail": "root@platform.example",
        "action": "PLAN_MATRIX_UPDATE",
        "planId": 2,
        "planCode": "GROWTH",
        "tenantSlug": null,
        "changes": [ { "field": "entitlements.WALK_IN_POS", "before": true, "after": false } ]
      },
      {
        "id": 100,
        "occurredAt": "2026-11-27T11:00:00Z",
        "actorEmail": "root@platform.example",
        "action": "PLAN_UPDATE",
        "planId": 2,
        "planCode": "GROWTH",
        "tenantSlug": null,
        "changes": [
          { "field": "monthlyPricePesewas", "before": 39900, "after": 44900 },
          { "field": "annualDiscountPercent", "before": 20, "after": 15 }
        ]
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 4,
    "totalPages": 1
  }
}
```

## 11. `PUT /api/v1/platform/tenants/{slug}/plan`

Sets one tenant's plan, trial end and/or subscription status (the manual bridge; with BILL-00 it stays for `MANUAL` tenants
and answers `409` `data.code` `BILLING_MANAGED` for a tenant that is billing-managed with a live subscription, which is changed
through the billing actions instead, [billing.md](billing.md) sections 3.3 and 7.11). `{slug}` follows
platform-tenants.md (unknown or malformed: `404 {"description": "Tenant not found", "data": null}`). It counts against the
per-admin action throttle of platform-tenants.md (`429`). Body `TenantPlanUpdateRequest`, at least one of:

| Field | Rules |
|---|---|
| `planId` | an existing plan id (else `400`, `planId`: `unknown plan`). An inactive plan is refused with `400 PLAN_INACTIVE` unless `allowInactive: true` is also sent. Changing the plan keeps `subscriptionStatus` and `trialEndsAt`, except (PLAN-08f, owner decision 2026-12-03) a provisioned FREE store (subscription `ACTIVE`, `MANUAL`, not complimentary, paying 0: its subscription's locked price is 0) moved onto a PAID plan (price above 0): it is locked until its first payment, `subscriptionStatus` `PAST_DUE` / `billingStatus` `AWAITING_PAYMENT` / `accessState` `LOCKED` at the new plan's price locked at the move, `lockReason` by billing mode, the member pays with `first-payment` ([billing.md](billing.md) 7.13.7); a `subscriptionStatus` `ACTIVE` sent with it does not keep the store open, `CANCELED` cancels as before (no lock). The plan audit row's `changes` then also hold `subscriptionStatus` and `accessState`. While the member has a charge in flight the move is `409 {"data": {"code": "PAYMENT_PENDING", "paymentId": ...}}` and nothing is written. An admin restriction is kept (the store opens `READ_ONLY` after its first payment). Every plan move that leaves a `MANUAL` subscription `ACTIVE` writes the target plan's current catalog price as its locked price (what the store pays; migration V62 backfilled older `ACTIVE` rows), so a paid store moved to a free plan pays 0 and is locked by a later move onto a paid plan; a `MANUAL` trial moved keeps no locked price and follows the catalog until it pays. A legacy tenant without a subscription row is decided the same way (its row is created first). **Before provisioning** (PLAN-08d, review D-L1: the tenant's registry status is `PENDING`, `PROVISIONING` or `FAILED` and it has no subscription yet) only the plan is recorded on the tenant: no subscription is created, so provisioning applies the normal rule for the new plan in every billing mode (a paid plan without a trial is created locked, [billing.md](billing.md) 7.13.1; a free plan without a trial opens `ACTIVE`; a plan with a trial starts its trial) |
| `trialEndsAt` | timestamp, **extend only**: strictly later than the current `trialEndsAt` (or than now, when it is past) and at most 365 days after now. Refused with `400 TRIAL_NOT_STARTED` while the trial has not started (`trialEndsAt` is `null`: the tenant has not finished provisioning; the trial clock starts when provisioning first completes, section 15; PO decision on PLAN-01 QA L3). Allowed only while the tenant's status is `TRIALING` or `CANCELED`; it sets `subscriptionStatus` to `TRIALING` (a canceled or expired trial is revived). Not combinable with `subscriptionStatus` in one request |
| `subscriptionStatus` | `ACTIVE` or `CANCELED` only (`TRIALING` comes from sign-up or `trialEndsAt`, `PAST_DUE` from PLAN-06); anything else `400`. `trialEndsAt` is kept as history. Refused with `400 SUBSCRIPTION_NOT_STARTED` before provisioning (PLAN-08d, same condition as for `planId`): the subscription starts when the store is provisioned |
| `allowInactive` | boolean, default `false`; allowed only together with `planId` (without it: `400`) |

Answers `200` with the tenant summary (platform-tenants.md shape with the plan fields). A request that changes nothing
answers `200` and writes nothing. A change writes one `TENANT_PLAN_UPDATE` row (section 10) and one row in the tenant
audit log (`action` `CHANGE_PLAN`, `phase` `OUTCOME`, `previousStatus` = `newStatus` = the tenant's registry status), and
evicts the tenant's cached plan/status (PLAN-02 AC1): the change is effective on the tenant's next request.

<!-- example: tenant-plan-change-request valid TenantPlanUpdateRequest -->
```json
{ "planId": 3 }
```

<!-- example: tenant-plan-inactive-request valid TenantPlanUpdateRequest -->
```json
{ "planId": 4, "allowInactive": true }
```

<!-- example: tenant-trial-extend-request valid TenantPlanUpdateRequest -->
```json
{ "trialEndsAt": "2026-12-31T23:59:59Z" }
```

<!-- example: tenant-status-request valid TenantPlanUpdateRequest -->
```json
{ "subscriptionStatus": "ACTIVE" }
```

<!-- example: tenant-plan-response response TenantSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "id": 12,
    "slug": "acme",
    "displayName": "Acme Perfumes",
    "status": "ACTIVE",
    "plan": "SCALE",
    "planName": "Scale",
    "subscriptionStatus": "TRIALING",
    "billingStatus": "TRIALING",
    "accessState": "FULL",
    "paymentStatus": "NONE",
    "cardOnFile": false,
    "billingMode": "MANUAL",
    "trialEndsAt": "2026-12-11T09:30:00Z",
    "ownerEmail": "owner@acme.example",
    "customDomain": null,
    "customDomainStatus": null,
    "createdAt": "2026-11-01T09:30:00.123456",
    "updatedAt": "2026-11-27T13:05:00.000001"
  }
}
```

<!-- example: tenant-plan-inactive-error response CodedErrorEnvelope 400 -->
```json
{ "description": "The plan is inactive; send allowInactive to assign it anyway", "data": { "code": "PLAN_INACTIVE" } }
```

<!-- example: tenant-trial-not-started-error response CodedErrorEnvelope 400 -->
```json
{ "description": "The trial starts when the store has been provisioned; it cannot be set before that", "data": { "code": "TRIAL_NOT_STARTED" } }
```

<!-- example: tenant-subscription-not-started-error response CodedErrorEnvelope 400 -->
```json
{ "description": "The subscription starts when the store has been provisioned; its status cannot be set before that", "data": { "code": "SUBSCRIPTION_NOT_STARTED" } }
```

<!-- example: tenant-trial-error response ValidationErrorEnvelope 400 -->
```json
{ "description": "Validation failed", "data": { "trialEndsAt": "must be later than the current trial end and at most 365 days ahead" } }
```

<!-- example: tenant-plan-empty invalid TenantPlanUpdateRequest 400 -->
```json
{}
```

<!-- example: tenant-trial-and-status invalid TenantPlanUpdateRequest 400 -->
```json
{ "trialEndsAt": "2026-12-31T23:59:59Z", "subscriptionStatus": "ACTIVE" }
```

<!-- example: tenant-allow-inactive-without-plan invalid TenantPlanUpdateRequest 400 -->
```json
{ "subscriptionStatus": "ACTIVE", "allowInactive": true }
```

<!-- example: tenant-status-trialing invalid TenantPlanUpdateRequest 400 -->
```json
{ "subscriptionStatus": "TRIALING" }
```

## 12. `GET /api/v1/platform/onboarding/plans` (public)

The pricing page (PLAN-05, platform host, server-side fetch) and the signup wizard read this. It lives under
`/platform/onboarding/*` because tenant-less public endpoints must (a bare `/api/v1/plans` would hit tenant resolution
on the platform host). `permitAll` (a new explicit `GET` matcher next to `/onboarding/status`), no cookie, no tenant,
onboarding CORS zone (onboarding.md section 11: GET allowed, credentials not allowed).

`data.plans`: plans that are `isPublic` **and** `active`, in `sortOrder` then `id`, in the public shape (no `version`,
`updatedBy`, `tenantCounts`), with entitlements. `data.features`: the catalog. Zero public plans is a valid `200` with an
empty list ("Plans coming soon", PLAN-05 AC7). Response headers `Cache-Control: public, max-age=60` and `Vary: Origin`
(the CORS headers depend on the `Origin`); the response never sets a cookie. Server side it is served from a short cache
(the master plan cache of 15.1, or an in-process cache of at most 60 s), never a master-DB read per hit, and it has a
per-IP rate limiter like the other onboarding endpoints (`plans-ip`, 60 per 60 s, `429` + `Retry-After` with the standard
body). A change made in the console may take up to 60 s to show here (the in-process cache refreshes single-flight: when the
entry has expired one request reloads it and the others serve the expired list meanwhile; a reload that started before a
committed plan write never stores its old list back). Plan texts must contain a visible character: blank-rendering characters
(Hangul fillers, braille blank, zero-width and other format characters, lone combining marks) do not count. If PLAN-05 ever puts plan text into JSON-LD or a
`<meta>` tag, it must be serialised with `<` escaped.

The default sign-up plan is the one with `isDefaultForSignup: true`; if it is not public it is absent from this list and
the wizard simply hides the "you start on ..." line (PLAN-05 AC8). PLAN-08h: the sign-up page shows this list as its plan picker (name, monthly / annual price, trial days, key features), the default plan pre-selected when it is listed, and sends the chosen `code` and `interval` with `POST /signup`; a pricing card's "Get Started" links `/signup?plan=<code>&interval=<monthly|annual>`. The trial line uses `trialDays` (hidden when 0). The
"Annual · Save X%" toggle label is computed by the client from the `annualDiscountPercent` values of the shown plans
(same for all: "Save X%"; different: "Save up to X%" with the highest; all 0: no "Save"), a display rule, not money maths.

CORS stays the onboarding zone: tenant origins are **not** allowed here, so the tenant admin shell never calls this
endpoint from the browser; it gets the same list as `publicPlans` of `GET /admin/subscription` (13).

**`data.cardRequired` (BILL-02, optional).** `true` only while the signup would go through the card step ([billing.md](billing.md) section 5.1: billing enabled, `cardRequiredAtSignup`, active credentials verified, and the default sign-up plan is not a free plan without a trial, PLAN-08d); the key is ABSENT otherwise, so with billing off the body is byte-identical to before and every example below stays valid. The pricing page states the card requirement exactly when the key is `true`. PLAN-08h: the flag describes the default sign-up plan only; for a plan chosen at signup the same rule applies to that plan (a free plan without a trial never has a card step), and the verify response says whether the step applies ([billing.md](billing.md) section 5.2). It is composed per request and never cached with the plan list (the 60 s cache holds the plans only).

`public-plans` is exactly the seed state (the same three plans as `platform-plans-list`, and the state every 402 and
subscription example assumes):

<!-- example: public-plans response PublicPlansEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "plans": [
      {
        "id": 1,
        "code": "STARTER",
        "name": "Starter",
        "tagline": "FOR YOUR FIRST SALES",
        "description": "Everything you need to launch your first online store.",
        "monthlyPricePesewas": 14900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 143040,
        "annualMonthlyEquivalentPesewas": 11920,
        "annualSavingPesewas": 35760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 150,
        "isPublic": true,
        "isDefaultForSignup": true,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Your launch essentials",
        "marketingBullets": [
          "Free platform subdomain for your store",
          "Up to 50 products",
          "Integrated online checkout & payment processing",
          "Up to 3 active coupon codes",
          "Standard storefront templates"
        ],
        "sortOrder": 10,
        "active": true,
        "updatedAt": "2026-11-27T09:40:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": false, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 50},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": false, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": false, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": 3},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": false, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": false, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": false, "limitValue": 0},
          {"featureKey": "LOGIN_OTP", "enabled": false, "limitValue": null}
        ]
      },
      {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "tagline": "FOR ESTABLISHED SELLERS",
        "description": "Full brand ownership and tools to maximize conversions.",
        "monthlyPricePesewas": 39900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 383040,
        "annualMonthlyEquivalentPesewas": 31920,
        "annualSavingPesewas": 95760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 100,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": true,
        "badgeLabel": "Most popular",
        "bulletsHeading": "Everything in Starter, plus:",
        "marketingBullets": [
          "Custom domain connection (yourbrand.com)",
          "Up to 1,000 products & inventory management",
          "Full storefront customisation (theme & layout editor)",
          "Shop-wide discounts & advanced coupon rules",
          "Tax configuration & sales reports",
          "Walk-in point of sale",
          "Lower platform transaction fees"
        ],
        "sortOrder": 20,
        "active": true,
        "updatedAt": "2026-11-27T09:45:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 1000},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": 3},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ]
      },
      {
        "id": 3,
        "code": "SCALE",
        "name": "Scale",
        "tagline": "FOR HIGH-VOLUME BRANDS",
        "description": "Advanced operations, team access, and lowest fees.",
        "monthlyPricePesewas": 99900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 959040,
        "annualMonthlyEquivalentPesewas": 79920,
        "annualSavingPesewas": 239760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 50,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Everything in Growth, plus:",
        "marketingBullets": [
          "Unlimited products, staff and storage locations",
          "Stock transfers & stock conversion",
          "Accounting & bookkeeping",
          "Lowest transaction fee tier"
        ],
        "sortOrder": 30,
        "active": true,
        "updatedAt": "2026-11-27T09:00:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": null},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": null},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": null},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ]
      }
    ],
    "features": [
      {"key": "CUSTOM_DOMAIN", "kind": "BOOLEAN", "label": "Custom domain", "group": "Storefront"},
      {
        "key": "THEME_ADVANCED",
        "kind": "BOOLEAN",
        "label": "Theme customisation",
        "group": "Storefront"
      },
      {"key": "MAX_PRODUCTS", "kind": "LIMIT", "label": "Products", "group": "Catalog"},
      {
        "key": "PRODUCT_FAMILIES",
        "kind": "BOOLEAN",
        "label": "Product families and pack sizes",
        "group": "Catalog"
      },
      {"key": "WALK_IN_POS", "kind": "BOOLEAN", "label": "Walk-in point of sale", "group": "Orders"},
      {"key": "SHOP_WIDE_DISCOUNTS", "kind": "BOOLEAN", "label": "Shop-wide discounts", "group": "Marketing"},
      {"key": "MAX_ACTIVE_COUPONS", "kind": "LIMIT", "label": "Active coupons", "group": "Marketing"},
      {
        "key": "INVENTORY_MANAGEMENT",
        "kind": "BOOLEAN",
        "label": "Inventory adjustments and history",
        "group": "Inventory"
      },
      {
        "key": "STOCK_TRANSFERS",
        "kind": "BOOLEAN",
        "label": "Stock transfers between locations",
        "group": "Inventory"
      },
      {"key": "STOCK_CONVERSION", "kind": "BOOLEAN", "label": "Stock conversion", "group": "Inventory"},
      {"key": "MAX_LOCATIONS", "kind": "LIMIT", "label": "Storage locations", "group": "Inventory"},
      {"key": "SALES_REPORTS", "kind": "BOOLEAN", "label": "Sales reports", "group": "Finance and reports"},
      {"key": "TAX_CONFIG", "kind": "BOOLEAN", "label": "Tax configuration", "group": "Finance and reports"},
      {
        "key": "ACCOUNTING",
        "kind": "BOOLEAN",
        "label": "Accounting and bookkeeping",
        "group": "Finance and reports"
      },
      {
        "key": "MAX_STAFF",
        "kind": "LIMIT",
        "label": "Front-desk staff accounts",
        "group": "Team and security"
      },
      {"key": "LOGIN_OTP", "kind": "BOOLEAN", "label": "Login one-time codes", "group": "Team and security"}
    ]
  }
}
```

`public-plans-mixed` covers the other display branches: Starter at 0% (no saving lines), Growth at 15% and Scale at 25%
(toggle label "Annual · Save up to 25%"), and Scale with `trialDays: 0` (trial line hidden). Entitlements and bullets are
the seed ones, so they still agree with each other:

<!-- example: public-plans-mixed response PublicPlansEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "plans": [
      {
        "id": 1,
        "code": "STARTER",
        "name": "Starter",
        "tagline": "FOR YOUR FIRST SALES",
        "description": "Everything you need to launch your first online store.",
        "monthlyPricePesewas": 14900,
        "annualDiscountPercent": 0,
        "annualPricePesewas": 178800,
        "annualMonthlyEquivalentPesewas": 14900,
        "annualSavingPesewas": 0,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 150,
        "isPublic": true,
        "isDefaultForSignup": true,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Your launch essentials",
        "marketingBullets": [
          "Free platform subdomain for your store",
          "Up to 50 products",
          "Integrated online checkout & payment processing",
          "Up to 3 active coupon codes",
          "Standard storefront templates"
        ],
        "sortOrder": 10,
        "active": true,
        "updatedAt": "2026-11-27T09:40:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": false, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 50},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": false, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": false, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": 3},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": false, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": false, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": false, "limitValue": 0},
          {"featureKey": "LOGIN_OTP", "enabled": false, "limitValue": null}
        ]
      },
      {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "tagline": "FOR ESTABLISHED SELLERS",
        "description": "Full brand ownership and tools to maximize conversions.",
        "monthlyPricePesewas": 39900,
        "annualDiscountPercent": 15,
        "annualPricePesewas": 406980,
        "annualMonthlyEquivalentPesewas": 33915,
        "annualSavingPesewas": 71820,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 100,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": true,
        "badgeLabel": "Most popular",
        "bulletsHeading": "Everything in Starter, plus:",
        "marketingBullets": [
          "Custom domain connection (yourbrand.com)",
          "Up to 1,000 products & inventory management",
          "Full storefront customisation (theme & layout editor)",
          "Shop-wide discounts & advanced coupon rules",
          "Tax configuration & sales reports",
          "Walk-in point of sale",
          "Lower platform transaction fees"
        ],
        "sortOrder": 20,
        "active": true,
        "updatedAt": "2026-11-27T09:45:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 1000},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": 3},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ]
      },
      {
        "id": 3,
        "code": "SCALE",
        "name": "Scale",
        "tagline": "FOR HIGH-VOLUME BRANDS",
        "description": "Advanced operations, team access, and lowest fees.",
        "monthlyPricePesewas": 99900,
        "annualDiscountPercent": 25,
        "annualPricePesewas": 899100,
        "annualMonthlyEquivalentPesewas": 74925,
        "annualSavingPesewas": 299700,
        "currency": "GHS",
        "trialDays": 0,
        "transactionFeeBps": 50,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Everything in Growth, plus:",
        "marketingBullets": [
          "Unlimited products, staff and storage locations",
          "Stock transfers & stock conversion",
          "Accounting & bookkeeping",
          "Lowest transaction fee tier"
        ],
        "sortOrder": 30,
        "active": true,
        "updatedAt": "2026-11-27T09:00:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": null},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": null},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": null},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ]
      }
    ],
    "features": [
      {"key": "CUSTOM_DOMAIN", "kind": "BOOLEAN", "label": "Custom domain", "group": "Storefront"},
      {
        "key": "THEME_ADVANCED",
        "kind": "BOOLEAN",
        "label": "Theme customisation",
        "group": "Storefront"
      },
      {"key": "MAX_PRODUCTS", "kind": "LIMIT", "label": "Products", "group": "Catalog"},
      {
        "key": "PRODUCT_FAMILIES",
        "kind": "BOOLEAN",
        "label": "Product families and pack sizes",
        "group": "Catalog"
      },
      {"key": "WALK_IN_POS", "kind": "BOOLEAN", "label": "Walk-in point of sale", "group": "Orders"},
      {"key": "SHOP_WIDE_DISCOUNTS", "kind": "BOOLEAN", "label": "Shop-wide discounts", "group": "Marketing"},
      {"key": "MAX_ACTIVE_COUPONS", "kind": "LIMIT", "label": "Active coupons", "group": "Marketing"},
      {
        "key": "INVENTORY_MANAGEMENT",
        "kind": "BOOLEAN",
        "label": "Inventory adjustments and history",
        "group": "Inventory"
      },
      {
        "key": "STOCK_TRANSFERS",
        "kind": "BOOLEAN",
        "label": "Stock transfers between locations",
        "group": "Inventory"
      },
      {"key": "STOCK_CONVERSION", "kind": "BOOLEAN", "label": "Stock conversion", "group": "Inventory"},
      {"key": "MAX_LOCATIONS", "kind": "LIMIT", "label": "Storage locations", "group": "Inventory"},
      {"key": "SALES_REPORTS", "kind": "BOOLEAN", "label": "Sales reports", "group": "Finance and reports"},
      {"key": "TAX_CONFIG", "kind": "BOOLEAN", "label": "Tax configuration", "group": "Finance and reports"},
      {
        "key": "ACCOUNTING",
        "kind": "BOOLEAN",
        "label": "Accounting and bookkeeping",
        "group": "Finance and reports"
      },
      {
        "key": "MAX_STAFF",
        "kind": "LIMIT",
        "label": "Front-desk staff accounts",
        "group": "Team and security"
      },
      {"key": "LOGIN_OTP", "kind": "BOOLEAN", "label": "Login one-time codes", "group": "Team and security"}
    ]
  }
}
```

## 13. `GET /api/v1/admin/subscription` (tenant)

Tenant admin route: `hasAnyRole('ADMIN','FRONT_DESK')`, the tenant is the request's resolved tenant (`TenantContext`),
never a parameter, so only the caller's own tenant is ever returned. Anonymous, foreign-tenant and platform tokens: `401`;
`CUSTOMER`: `403`; suspended tenant: `423` (tenant resolution). Never gated by a plan, also answers when `readOnly`.

`data`:

| Key | Meaning |
|---|---|
| `plan` | the tenant's plan in the public shape (also when the plan is inactive or not public) |
| `status` | `TRIALING`, `ACTIVE`, `PAST_DUE`, `CANCELED` (stored subscription status) |
| `trialEndsAt` | timestamp or `null` (the trial clock starts when provisioning completes, PLAN-02 AC9) |
| `readOnly` | `true` when `status` is `CANCELED`, or `TRIALING` with `trialEndsAt` not null and `now >= trialEndsAt` (at the instant itself the trial has ended). `ACTIVE` and `PAST_DUE` are never read-only for a tenant that is NOT billing-managed. **BILL-00:** for a billing-managed tenant (`billingMode PAYSTACK`) `readOnly` is `accessState == READ_ONLY` (grace is full access, a trial that just ended is charged, not restricted); the exact rule, the three independent fields and the `tenants.subscription_status` projection are in [billing.md](billing.md) section 3.4. Evaluated per request against the server clock |
| `entitlements` | the plan's entitlements (same list as `plan.entitlements`; kept at top level for the clients' convenience) |
| `usage` | one entry per LIMIT feature, catalog order: `{ "featureKey", "used", "limit" }`, `limit` `null` = unlimited, `used` counted over the counted set of 15.2 (for `MAX_ACTIVE_COUPONS`: active plus exhausted coupons) |
| `features` | the catalog, for labels and groups |
| `publicPlans` | the plans that are `isPublic` and `active`, public shape, `sortOrder` then `id`: exactly `data.plans` of `GET /platform/onboarding/plans` (12). The admin shell maps `requiredPlans` codes of a 402 to names with it and links to the pricing page; it never calls the public endpoint from the browser (that endpoint does not allow tenant origins) |

The frontend computes "N days left" from `trialEndsAt` (display only) and shows the read-only banner from `readOnly`.

**PLAN-07a:** a store created without a free trial and not paid yet (billing `AWAITING_PAYMENT`, access `LOCKED`, [billing.md](billing.md) section 7.13) reads `status` `PAST_DUE` and `readOnly` `false` here; this route stays callable while the store is locked (every other admin route of its staff answers `402 FIRST_PAYMENT_REQUIRED`). The admin shell takes the lock from the billing summary banner `FIRST_PAYMENT_REQUIRED` (or a `402` with that code), never from `readOnly`; the summary's `actions.lockReason` (PLAN-08c) says which lock screen to show. This holds in every billing mode: an unpaid store is never read-only and never fully open. **PLAN-08d:** a store on a FREE plan without a trial is not unpaid: it reads `status` `ACTIVE`, `trialEndsAt` `null` and `readOnly` `false`, in every billing mode.

<!-- example: subscription-trialing response SubscriptionEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "tagline": "FOR ESTABLISHED SELLERS",
      "description": "Full brand ownership and tools to maximize conversions.",
      "monthlyPricePesewas": 39900,
      "annualDiscountPercent": 20,
      "annualPricePesewas": 383040,
      "annualMonthlyEquivalentPesewas": 31920,
      "annualSavingPesewas": 95760,
      "currency": "GHS",
      "trialDays": 14,
      "transactionFeeBps": 100,
      "isPublic": true,
      "isDefaultForSignup": false,
      "highlighted": true,
      "badgeLabel": "Most popular",
      "bulletsHeading": "Everything in Starter, plus:",
      "marketingBullets": [
        "Custom domain connection (yourbrand.com)",
        "Up to 1,000 products & inventory management",
        "Full storefront customisation (theme & layout editor)",
        "Shop-wide discounts & advanced coupon rules",
        "Tax configuration & sales reports",
        "Walk-in point of sale",
        "Lower platform transaction fees"
      ],
      "sortOrder": 20,
      "active": true,
      "updatedAt": "2026-11-27T09:45:00Z",
      "entitlements": [
        {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
        {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
        {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 1000},
        {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
        {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
        {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
        {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
        {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
        {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
        {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
        {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
        {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
        {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
        {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
        {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": 3},
        {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
      ]
    },
    "status": "TRIALING",
    "trialEndsAt": "2026-12-11T09:30:00Z",
    "readOnly": false,
    "entitlements": [
      {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
      {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
      {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 1000},
      {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
      {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
      {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
      {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
      {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
      {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
      {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
      {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
      {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
      {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": 3},
      {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
    ],
    "usage": [
      {"featureKey": "MAX_PRODUCTS", "used": 32, "limit": 1000},
      {"featureKey": "MAX_ACTIVE_COUPONS", "used": 4, "limit": null},
      {"featureKey": "MAX_LOCATIONS", "used": 1, "limit": 1},
      {"featureKey": "MAX_STAFF", "used": 2, "limit": 3}
    ],
    "features": [
      {"key": "CUSTOM_DOMAIN", "kind": "BOOLEAN", "label": "Custom domain", "group": "Storefront"},
      {
        "key": "THEME_ADVANCED",
        "kind": "BOOLEAN",
        "label": "Theme customisation",
        "group": "Storefront"
      },
      {"key": "MAX_PRODUCTS", "kind": "LIMIT", "label": "Products", "group": "Catalog"},
      {
        "key": "PRODUCT_FAMILIES",
        "kind": "BOOLEAN",
        "label": "Product families and pack sizes",
        "group": "Catalog"
      },
      {"key": "WALK_IN_POS", "kind": "BOOLEAN", "label": "Walk-in point of sale", "group": "Orders"},
      {"key": "SHOP_WIDE_DISCOUNTS", "kind": "BOOLEAN", "label": "Shop-wide discounts", "group": "Marketing"},
      {"key": "MAX_ACTIVE_COUPONS", "kind": "LIMIT", "label": "Active coupons", "group": "Marketing"},
      {
        "key": "INVENTORY_MANAGEMENT",
        "kind": "BOOLEAN",
        "label": "Inventory adjustments and history",
        "group": "Inventory"
      },
      {
        "key": "STOCK_TRANSFERS",
        "kind": "BOOLEAN",
        "label": "Stock transfers between locations",
        "group": "Inventory"
      },
      {"key": "STOCK_CONVERSION", "kind": "BOOLEAN", "label": "Stock conversion", "group": "Inventory"},
      {"key": "MAX_LOCATIONS", "kind": "LIMIT", "label": "Storage locations", "group": "Inventory"},
      {"key": "SALES_REPORTS", "kind": "BOOLEAN", "label": "Sales reports", "group": "Finance and reports"},
      {"key": "TAX_CONFIG", "kind": "BOOLEAN", "label": "Tax configuration", "group": "Finance and reports"},
      {
        "key": "ACCOUNTING",
        "kind": "BOOLEAN",
        "label": "Accounting and bookkeeping",
        "group": "Finance and reports"
      },
      {
        "key": "MAX_STAFF",
        "kind": "LIMIT",
        "label": "Front-desk staff accounts",
        "group": "Team and security"
      },
      {"key": "LOGIN_OTP", "kind": "BOOLEAN", "label": "Login one-time codes", "group": "Team and security"}
    ],
    "publicPlans": [
      {
        "id": 1,
        "code": "STARTER",
        "name": "Starter",
        "tagline": "FOR YOUR FIRST SALES",
        "description": "Everything you need to launch your first online store.",
        "monthlyPricePesewas": 14900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 143040,
        "annualMonthlyEquivalentPesewas": 11920,
        "annualSavingPesewas": 35760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 150,
        "isPublic": true,
        "isDefaultForSignup": true,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Your launch essentials",
        "marketingBullets": [
          "Free platform subdomain for your store",
          "Up to 50 products",
          "Integrated online checkout & payment processing",
          "Up to 3 active coupon codes",
          "Standard storefront templates"
        ],
        "sortOrder": 10,
        "active": true,
        "updatedAt": "2026-11-27T09:40:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": false, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 50},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": false, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": false, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": 3},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": false, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": false, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": false, "limitValue": 0},
          {"featureKey": "LOGIN_OTP", "enabled": false, "limitValue": null}
        ]
      },
      {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "tagline": "FOR ESTABLISHED SELLERS",
        "description": "Full brand ownership and tools to maximize conversions.",
        "monthlyPricePesewas": 39900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 383040,
        "annualMonthlyEquivalentPesewas": 31920,
        "annualSavingPesewas": 95760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 100,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": true,
        "badgeLabel": "Most popular",
        "bulletsHeading": "Everything in Starter, plus:",
        "marketingBullets": [
          "Custom domain connection (yourbrand.com)",
          "Up to 1,000 products & inventory management",
          "Full storefront customisation (theme & layout editor)",
          "Shop-wide discounts & advanced coupon rules",
          "Tax configuration & sales reports",
          "Walk-in point of sale",
          "Lower platform transaction fees"
        ],
        "sortOrder": 20,
        "active": true,
        "updatedAt": "2026-11-27T09:45:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 1000},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": 3},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ]
      },
      {
        "id": 3,
        "code": "SCALE",
        "name": "Scale",
        "tagline": "FOR HIGH-VOLUME BRANDS",
        "description": "Advanced operations, team access, and lowest fees.",
        "monthlyPricePesewas": 99900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 959040,
        "annualMonthlyEquivalentPesewas": 79920,
        "annualSavingPesewas": 239760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 50,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Everything in Growth, plus:",
        "marketingBullets": [
          "Unlimited products, staff and storage locations",
          "Stock transfers & stock conversion",
          "Accounting & bookkeeping",
          "Lowest transaction fee tier"
        ],
        "sortOrder": 30,
        "active": true,
        "updatedAt": "2026-11-27T09:00:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": null},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": null},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": null},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ]
      }
    ]
  }
}
```

A Starter tenant whose trial ended (product count is at the limit; reads keep working, gated writes answer 402):

<!-- example: subscription-read-only response SubscriptionEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "plan": {
      "id": 1,
      "code": "STARTER",
      "name": "Starter",
      "tagline": "FOR YOUR FIRST SALES",
      "description": "Everything you need to launch your first online store.",
      "monthlyPricePesewas": 14900,
      "annualDiscountPercent": 20,
      "annualPricePesewas": 143040,
      "annualMonthlyEquivalentPesewas": 11920,
      "annualSavingPesewas": 35760,
      "currency": "GHS",
      "trialDays": 14,
      "transactionFeeBps": 150,
      "isPublic": true,
      "isDefaultForSignup": true,
      "highlighted": false,
      "badgeLabel": null,
      "bulletsHeading": "Your launch essentials",
      "marketingBullets": [
        "Free platform subdomain for your store",
        "Up to 50 products",
        "Integrated online checkout & payment processing",
        "Up to 3 active coupon codes",
        "Standard storefront templates"
      ],
      "sortOrder": 10,
      "active": true,
      "updatedAt": "2026-11-27T09:40:00Z",
      "entitlements": [
        {"featureKey": "CUSTOM_DOMAIN", "enabled": false, "limitValue": null},
        {"featureKey": "THEME_ADVANCED", "enabled": false, "limitValue": null},
        {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 50},
        {"featureKey": "PRODUCT_FAMILIES", "enabled": false, "limitValue": null},
        {"featureKey": "WALK_IN_POS", "enabled": false, "limitValue": null},
        {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": false, "limitValue": null},
        {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": 3},
        {"featureKey": "INVENTORY_MANAGEMENT", "enabled": false, "limitValue": null},
        {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
        {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
        {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
        {"featureKey": "SALES_REPORTS", "enabled": false, "limitValue": null},
        {"featureKey": "TAX_CONFIG", "enabled": false, "limitValue": null},
        {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
        {"featureKey": "MAX_STAFF", "enabled": false, "limitValue": 0},
        {"featureKey": "LOGIN_OTP", "enabled": false, "limitValue": null}
      ]
    },
    "status": "TRIALING",
    "trialEndsAt": "2026-11-20T08:00:00Z",
    "readOnly": true,
    "entitlements": [
      {"featureKey": "CUSTOM_DOMAIN", "enabled": false, "limitValue": null},
      {"featureKey": "THEME_ADVANCED", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 50},
      {"featureKey": "PRODUCT_FAMILIES", "enabled": false, "limitValue": null},
      {"featureKey": "WALK_IN_POS", "enabled": false, "limitValue": null},
      {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": 3},
      {"featureKey": "INVENTORY_MANAGEMENT", "enabled": false, "limitValue": null},
      {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
      {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
      {"featureKey": "SALES_REPORTS", "enabled": false, "limitValue": null},
      {"featureKey": "TAX_CONFIG", "enabled": false, "limitValue": null},
      {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
      {"featureKey": "MAX_STAFF", "enabled": false, "limitValue": 0},
      {"featureKey": "LOGIN_OTP", "enabled": false, "limitValue": null}
    ],
    "usage": [
      {"featureKey": "MAX_PRODUCTS", "used": 50, "limit": 50},
      {"featureKey": "MAX_ACTIVE_COUPONS", "used": 1, "limit": 3},
      {"featureKey": "MAX_LOCATIONS", "used": 1, "limit": 1},
      {"featureKey": "MAX_STAFF", "used": 0, "limit": 0}
    ],
    "features": [
      {"key": "CUSTOM_DOMAIN", "kind": "BOOLEAN", "label": "Custom domain", "group": "Storefront"},
      {
        "key": "THEME_ADVANCED",
        "kind": "BOOLEAN",
        "label": "Theme customisation",
        "group": "Storefront"
      },
      {"key": "MAX_PRODUCTS", "kind": "LIMIT", "label": "Products", "group": "Catalog"},
      {
        "key": "PRODUCT_FAMILIES",
        "kind": "BOOLEAN",
        "label": "Product families and pack sizes",
        "group": "Catalog"
      },
      {"key": "WALK_IN_POS", "kind": "BOOLEAN", "label": "Walk-in point of sale", "group": "Orders"},
      {"key": "SHOP_WIDE_DISCOUNTS", "kind": "BOOLEAN", "label": "Shop-wide discounts", "group": "Marketing"},
      {"key": "MAX_ACTIVE_COUPONS", "kind": "LIMIT", "label": "Active coupons", "group": "Marketing"},
      {
        "key": "INVENTORY_MANAGEMENT",
        "kind": "BOOLEAN",
        "label": "Inventory adjustments and history",
        "group": "Inventory"
      },
      {
        "key": "STOCK_TRANSFERS",
        "kind": "BOOLEAN",
        "label": "Stock transfers between locations",
        "group": "Inventory"
      },
      {"key": "STOCK_CONVERSION", "kind": "BOOLEAN", "label": "Stock conversion", "group": "Inventory"},
      {"key": "MAX_LOCATIONS", "kind": "LIMIT", "label": "Storage locations", "group": "Inventory"},
      {"key": "SALES_REPORTS", "kind": "BOOLEAN", "label": "Sales reports", "group": "Finance and reports"},
      {"key": "TAX_CONFIG", "kind": "BOOLEAN", "label": "Tax configuration", "group": "Finance and reports"},
      {
        "key": "ACCOUNTING",
        "kind": "BOOLEAN",
        "label": "Accounting and bookkeeping",
        "group": "Finance and reports"
      },
      {
        "key": "MAX_STAFF",
        "kind": "LIMIT",
        "label": "Front-desk staff accounts",
        "group": "Team and security"
      },
      {"key": "LOGIN_OTP", "kind": "BOOLEAN", "label": "Login one-time codes", "group": "Team and security"}
    ],
    "publicPlans": [
      {
        "id": 1,
        "code": "STARTER",
        "name": "Starter",
        "tagline": "FOR YOUR FIRST SALES",
        "description": "Everything you need to launch your first online store.",
        "monthlyPricePesewas": 14900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 143040,
        "annualMonthlyEquivalentPesewas": 11920,
        "annualSavingPesewas": 35760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 150,
        "isPublic": true,
        "isDefaultForSignup": true,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Your launch essentials",
        "marketingBullets": [
          "Free platform subdomain for your store",
          "Up to 50 products",
          "Integrated online checkout & payment processing",
          "Up to 3 active coupon codes",
          "Standard storefront templates"
        ],
        "sortOrder": 10,
        "active": true,
        "updatedAt": "2026-11-27T09:40:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": false, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 50},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": false, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": false, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": 3},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": false, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": false, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": false, "limitValue": 0},
          {"featureKey": "LOGIN_OTP", "enabled": false, "limitValue": null}
        ]
      },
      {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "tagline": "FOR ESTABLISHED SELLERS",
        "description": "Full brand ownership and tools to maximize conversions.",
        "monthlyPricePesewas": 39900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 383040,
        "annualMonthlyEquivalentPesewas": 31920,
        "annualSavingPesewas": 95760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 100,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": true,
        "badgeLabel": "Most popular",
        "bulletsHeading": "Everything in Starter, plus:",
        "marketingBullets": [
          "Custom domain connection (yourbrand.com)",
          "Up to 1,000 products & inventory management",
          "Full storefront customisation (theme & layout editor)",
          "Shop-wide discounts & advanced coupon rules",
          "Tax configuration & sales reports",
          "Walk-in point of sale",
          "Lower platform transaction fees"
        ],
        "sortOrder": 20,
        "active": true,
        "updatedAt": "2026-11-27T09:45:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": 1000},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": false, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": 1},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": false, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": 3},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ]
      },
      {
        "id": 3,
        "code": "SCALE",
        "name": "Scale",
        "tagline": "FOR HIGH-VOLUME BRANDS",
        "description": "Advanced operations, team access, and lowest fees.",
        "monthlyPricePesewas": 99900,
        "annualDiscountPercent": 20,
        "annualPricePesewas": 959040,
        "annualMonthlyEquivalentPesewas": 79920,
        "annualSavingPesewas": 239760,
        "currency": "GHS",
        "trialDays": 14,
        "transactionFeeBps": 50,
        "isPublic": true,
        "isDefaultForSignup": false,
        "highlighted": false,
        "badgeLabel": null,
        "bulletsHeading": "Everything in Growth, plus:",
        "marketingBullets": [
          "Unlimited products, staff and storage locations",
          "Stock transfers & stock conversion",
          "Accounting & bookkeeping",
          "Lowest transaction fee tier"
        ],
        "sortOrder": 30,
        "active": true,
        "updatedAt": "2026-11-27T09:00:00Z",
        "entitlements": [
          {"featureKey": "CUSTOM_DOMAIN", "enabled": true, "limitValue": null},
          {"featureKey": "THEME_ADVANCED", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_PRODUCTS", "enabled": true, "limitValue": null},
          {"featureKey": "PRODUCT_FAMILIES", "enabled": true, "limitValue": null},
          {"featureKey": "WALK_IN_POS", "enabled": true, "limitValue": null},
          {"featureKey": "SHOP_WIDE_DISCOUNTS", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_ACTIVE_COUPONS", "enabled": true, "limitValue": null},
          {"featureKey": "INVENTORY_MANAGEMENT", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_TRANSFERS", "enabled": true, "limitValue": null},
          {"featureKey": "STOCK_CONVERSION", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_LOCATIONS", "enabled": true, "limitValue": null},
          {"featureKey": "SALES_REPORTS", "enabled": true, "limitValue": null},
          {"featureKey": "TAX_CONFIG", "enabled": true, "limitValue": null},
          {"featureKey": "ACCOUNTING", "enabled": true, "limitValue": null},
          {"featureKey": "MAX_STAFF", "enabled": true, "limitValue": null},
          {"featureKey": "LOGIN_OTP", "enabled": true, "limitValue": null}
        ]
      }
    ]
  }
}
```

## 14. 402 Payment Required

A tenant route that needs a feature the tenant's plan lacks, or a write while the subscription is inactive, answers
`402` with an `ApiCodeException` body. The frontend opens ONE upgrade modal for any 402 from any admin call, keyed on
`data.code` and `data.reason` (PLAN-05 AC9); it never shows a generic error for it.

### 14.1 `PLAN_UPGRADE_REQUIRED`

`data = { "code": "PLAN_UPGRADE_REQUIRED", "feature": <key>, "reason": "NOT_IN_PLAN" | "SUBSCRIPTION_INACTIVE", "requiredPlans": [<codes>] }`

| `reason` | When | `description` (exact) |
|---|---|---|
| `NOT_IN_PLAN` | the route's BOOLEAN feature is off in the tenant's plan (any method, reads included) | `Your plan does not include this feature.` |
| `SUBSCRIPTION_INACTIVE` | `readOnly` is true (13), the plan has the feature, and the request is a gated write (a method other than GET/HEAD on a gated route of section 2, except the walk-in customer search `POST`, which is a read, or a request-content gate that fires: `THEME_ADVANCED` change, `LOGIN_OTP` off -> on, `PRODUCT_FAMILIES` fields) or a write that moves a row into a counted set (15); `feature` is the route's feature, or the LIMIT key. Never for the never-gated routes of section 2 (finishing existing orders included) | `Your subscription is not active. Existing data stays readable; upgrade to make changes.` |

<!-- example: upgrade-required-not-in-plan response PlanUpgradeRequiredEnvelope 402 -->
```json
{
  "description": "Your plan does not include this feature.",
  "data": { "code": "PLAN_UPGRADE_REQUIRED", "feature": "WALK_IN_POS", "reason": "NOT_IN_PLAN", "requiredPlans": ["GROWTH", "SCALE"] }
}
```

<!-- example: upgrade-required-inactive response PlanUpgradeRequiredEnvelope 402 -->
```json
{
  "description": "Your subscription is not active. Existing data stays readable; upgrade to make changes.",
  "data": { "code": "PLAN_UPGRADE_REQUIRED", "feature": "MAX_PRODUCTS", "reason": "SUBSCRIPTION_INACTIVE", "requiredPlans": ["GROWTH", "SCALE"] }
}
```

### 14.2 `PLAN_LIMIT_REACHED`

`data = { "code": "PLAN_LIMIT_REACHED", "feature": <LIMIT key>, "limit": <int>, "used": <int>, "requiredPlans": [<codes>] }`,
`description` exactly `You have reached your plan's limit for this feature.` Answered by a limit-checked create when
`used >= limit` (section 15). `limit - 1` used: the create succeeds. `limit` `null` (unlimited) never answers this; `0`
answers it on the first create. The UI shows "You have used `used` of `limit`".

<!-- example: limit-reached response PlanLimitReachedEnvelope 402 -->
```json
{
  "description": "You have reached your plan's limit for this feature.",
  "data": { "code": "PLAN_LIMIT_REACHED", "feature": "MAX_PRODUCTS", "limit": 50, "used": 50, "requiredPlans": ["GROWTH", "SCALE"] }
}
```

### 14.3 `requiredPlans`

Codes of the plans that are `isPublic` and `active` and would allow the action, in `sortOrder` then `id`:

- BOOLEAN feature: plans where it is enabled (the tenant's own plan is listed too when it has the feature, e.g. for
  `SUBSCRIPTION_INACTIVE`);
- LIMIT feature: plans whose limit is `null` or greater than the tenant's current `used` (for `SUBSCRIPTION_INACTIVE` on a
  create: the same rule).

It may be **empty** (no public plan offers it): the modal then shows "contact us" instead of plan names. Codes, not
names: the admin shell maps them to names with `publicPlans` of `GET /admin/subscription` (13), which is the same list as
the public endpoint (12). A code missing from `publicPlans` (the list changed since it was read) is dropped from the
message, never shown raw. Non-public or inactive plans are never named.

### 14.4 Precedence

Checks run in this order; the first failure answers:

1. **Tenant resolution** (`TenantResolutionFilter`, before authentication): no tenant `400`, unknown tenant `404`,
   **suspended tenant `423`**, for every caller, signed in or not (existing behaviour, errors.md).
2. **Authentication**: `401`.
3. **Authorization**: `403`, from the `SecurityConfig` role matchers, `@PreAuthorize`, and the service-level front-desk
   permission checks of `FrontDeskAccessService` (`requireAccess` / `hasPermission`: walk-in, stock transfer, stock
   conversion, inventory and product services today, and any later caller).
4. **Body parsing and bean validation**: `400` (`Request body is missing or malformed.`, `Validation failed` + field
   map). Spring binds and validates `@Valid` arguments while resolving the controller arguments, so this runs **before**
   the plan gate on every route that has a request body (e.g. `POST /admin/walk-in/order`, `POST /api/v1/admin/inventory/transfers`),
   whether or not the decision needs the body.
5. **Plan gate**: `402 PLAN_UPGRADE_REQUIRED` (`NOT_IN_PLAN` before `SUBSCRIPTION_INACTIVE`), then, for writes into a
   counted set, `402 PLAN_LIMIT_REACHED` (15.2).
6. **Service business checks**: the service's own rules (`400`, `404`, `409`, ...) after the gate.

**Every 403 precedes every 402**: an unauthorized FRONT_DESK user never sees a 402 that reveals the plan.
(BILL-00: the billing endpoints have no plan gate, so step 5 does not exist for them and they never answer 402; their order
is in [billing.md](billing.md) section 17.1.) (Exact
interleaving inside steps 3-4, unchanged by this contract: the role matchers run in the filter chain before binding,
while `@PreAuthorize` and the service-level permission checks run after argument binding, so an invalid body from a
caller who fails `@PreAuthorize` or a service permission gets `400`, as today. None of this involves a 402.)

The gate is evaluated **in the service layer, after authorization**: directly after the `FrontDeskAccessService` check
where the service has one, otherwise at the start of the service method, and before the service's business validation.
It is not a `HandlerInterceptor` or an annotation advice that runs before `@PreAuthorize`: Spring calls
`HandlerInterceptor.preHandle` before method security, so such a gate would answer 402 where step 3 must answer 403.
PLAN-02 tests, for every gated route, that a FRONT_DESK user without the role or permission gets 403 and that a valid
body from a tenant without the feature gets 402.

Body-dependent gates follow the same order; the body is needed for the decision, not only validated before it:
`THEME_ADVANCED` (`PUT /api/v1/theme`, new document compared with the stored one), `LOGIN_OTP`
(`PATCH /api/v1/admin/feature-flags/LOGIN_OTP`, only an off -> on change; a malformed or incomplete body is `400`, see
feature-flags.md) and `PRODUCT_FAMILIES` (`familyId` / `uomCode` / `conversionFactor` on the multipart product create
and update). Limit checks (15.2) run in the same place.

## 15. Semantics (what a change does)

- **Entitlement edits** apply on the next request (after commit) for every tenant on the plan; no restart, no re-login.
- **Lowering a limit** below a tenant's usage keeps all existing data readable, editable, deletable and deactivatable;
  only new creates answer `402 PLAN_LIMIT_REACHED` until usage is below the limit again. Turning a BOOLEAN off keeps the
  data; the gated routes answer 402 (reads included) until the feature is back.
- **Trial length** (`trialDays`) affects only trials that start after the change; existing `trialEndsAt` values are not
  touched.
- **Price, annual-discount or transaction-fee changes.** The derived annual fields and the shown fee change at once in
  every plan response. **Superseded by BILL-00 (owner decision D3, 2026-11-28; replaces the PLAN-03 AC6 wording "affects
  only the next billing cycle, no billing yet"):** a change of `monthlyPricePesewas` or `annualDiscountPercent` reaches an
  existing subscriber only at their FIRST RENEWAL ON OR AFTER `notifiedAt + price_change_notice_days` (default 30, 0
  allowed, a billing setting), after the member was notified; renewals before that keep the locked price. Amounts are
  charged from the subscription's server-side price lock, never from the live catalog and never from a client value; a
  new subscriber pays the current price. `transactionFeeBps` stays display-only and changes at once. Rules, the notice and
  worked examples: [billing.md](billing.md) sections 6.1, 6.4 and 7.8; `PlansChangedEvent` is extended with the before and
  after of the price fields so the notice can be created.
- **Trial expired or `CANCELED`** (`readOnly`): reads allowed (GET/HEAD on gated routes of features in the plan), every
  gated write and every limit-checked create answers `402` reason `SUBSCRIPTION_INACTIVE`; core features (orders,
  checkout, storefront, products other than create, ...) are unaffected. The super-admin keeps a tenant going by
  extending the trial or setting it `ACTIVE` (11).
- **Sign-up** (PLAN-08h, owner 2026-12-04; replaces O1 "always the default plan"): the member chooses the plan and the billing interval at signup ([onboarding.md](onboarding.md) section 3: `plan` code and `interval` `MONTHLY` | `ANNUAL`). The code must name a plan the sign-up offers, `active` and `isPublic` (the list of section 12) or the `isDefaultForSignup` plan; anything else is `400 SIGNUP_PLAN_UNAVAILABLE` and a bad interval `400 SIGNUP_INTERVAL_INVALID`, never a silent fall-back to another plan. Without `plan` the tenant gets the `isDefaultForSignup` plan, without `interval` `MONTHLY` (old clients). The new tenant is on the chosen plan, `subscriptionStatus` `TRIALING`, and
  `trialEndsAt` = the moment provisioning first completes (tenant becomes `ACTIVE`) + the chosen plan's `trialDays` at that
  moment (BILL-00: under `oneTrialPerCard` a repeat card or owner e-mail gets no trial, [billing.md](billing.md) section 5.7; PLAN-07a: a plan with `trialDays` 0, or a withheld trial, creates the store locked until its first payment, billing.md 7.13; PLAN-08d: a free plan without a trial opens at once). It is set **only when it is `null`**: reactivate (`SUSPENDED -> ACTIVE`), reprovision and a re-approve never
  reset it (Security L5). Until provisioning completes `trialEndsAt` is `null`. Prices, trial days, the annual price
  (`annualPricePesewas`, section 3.2) and every amount charged later (the card step's first charge, the first payment, the
  locked price) come from this catalog for the chosen plan and interval, never from the client. A platform admin may still
  move a signup to another plan before it is provisioned (section 11); the chosen interval is kept.
- **Plan writes never block sign-ups.** Every plan write takes a catalog advisory lock (namespace `PLAN_CATALOG`) and then
  the row locks `SELECT ... FOR NO KEY UPDATE` on the plans (BILL-01c), never `FOR UPDATE` or a table lock. Writers serialise
  with each other; a sign-up inserting a tenant, a tenant plan change (foreign-key check, `FOR KEY SHARE`), the default-plan
  lookup, the public list and a billing price read never wait behind a console save.
- **Background callers of gated services (BILL-01c decision).** Scheduled jobs, `@Async` handlers and event listeners are
  never plan-gated: outside an HTTP request a plan check would apply as a write and fail closed, so every background entry point
  carries `@NotPlanGated(reason)` (or, for new user-visible gated work, `@PlanGatedBackground(reason)`; none today) and must not
  reach a service method that calls `requireRoute` / `requireWrite` / `requireLimitSlot`. `BackgroundCallerScanTest` fails on
  an unclassified entry point or on a `@NotPlanGated` one that reaches a plan check. Billing code never calls a gated service,
  and a plan check inside a request to a never-gated billing path fails loudly (`IllegalStateException`), it is never a 402.
- **Feature flags vs entitlements**: an entitlement decides whether the tenant MAY use a feature; the existing feature
  flags (feature-flags.md) decide whether it has turned it on.
- **`LOGIN_OTP` is a request-content gate.** Only a `PATCH /api/v1/admin/feature-flags/LOGIN_OTP` that changes at least
  one audience from off to on is checked: plan without the feature -> `402` `NOT_IN_PLAN`; plan with it but `readOnly` ->
  `402` `SUBSCRIPTION_INACTIVE` (an off -> on change is a gated write in read-only mode too). Turning an audience off, or
  sending values equal to the stored ones, is **never** 402, in any plan or status. The login path keeps reading the
  flag only (`featureFlagService.isEnabled(LOGIN_OTP, roles)` in `AuthServiceImpl`) and must never become
  `flag && entitlement`: a downgrade or an expired trial never removes OTP from an account that has it on; the tenant
  can only turn it off itself.

### 15.1 Caching (requirements for PLAN-02)

"Effective on the next request" only holds if the entitlement cache meets all of these (Security M1). The default
`CacheManager` is `TenantAwareCacheManager`, which prefixes every cache name with the request's tenant: an entry written
on a tenant request and an eviction fired from a platform request would hit different keys, and the default TTL is
60 minutes, so a removed feature, a `CANCELED` status or a lowered limit would stay granted for an hour.

1. A **dedicated** cache (its own `CacheManager` or `RedisTemplate`), **not** `TenantAwareCacheManager`.
2. Fixed master keys, keyed by immutable ids: e.g. `plans:v2:entitlements:{planId}` and `plans:v2:tenant:{tenantId}`
   (tenant -> plan id, status, `trialEndsAt`). Never keyed by slug (slugs can be reused after a purge).
3. Values serialised as **JSON** (no JDK serialization, no default typing).
4. **TTL at most 60 s** as a backstop.
5. **Eviction after commit** (transaction-aware) on every plan create / update, matrix write, default-flag move and
   tenant plan / status / trial change.
6. On any cache (Redis) error, read the database; **never grant by default**.
7. `readOnly` is **never cached** as a boolean: it is computed per request from the cached `status` / `trialEndsAt`
   against the `Clock`.

8. **Generation guard (BILL-01c; closes the former "60 s write-back window").** Every cache key has a generation counter
   (`plans:v2:gen:tenant:{tenantId}`, `plans:v2:gen:entitlements:{planId}`). A loader reads the generation BEFORE it reads the
   database and stores its value only while the generation is unchanged (an atomic compare-and-set in the store, a Lua script
   on Redis); every eviction increments the generation and deletes the key in one atomic step. A request that read the
   database before a committed change therefore can never write the old value back after the eviction (it still answers
   with what it read; nothing is stored). If the generation cannot be read, nothing is written.
9. **Eviction is reliable.** Every change that grants or revokes access evicts after commit. A failed eviction is retried
   (4 attempts in all, backoff 25 ms, 100 ms, 400 ms); when every attempt failed the counter
   `shopfi.entitlement.cache.eviction.failed` is incremented, an ERROR is logged, and each key is overwritten with a
   short-lived marker (2 s) that reads as a miss, so a stale entry cannot outlive a couple of seconds; the marker is written
   by a script that also increments the generation, so a late reader cannot write the old state back either. The retries stay
   inside a total wall-time budget (1.5 s) and the store has its own Redis client with a 300 ms connect / command timeout that
   rejects commands at once while disconnected, so a Redis outage never holds a request thread for the client's default
   60 s per command. A Redis outage still reads the database (one failed command per lookup) and never grants by default.
   **Deployment assumptions of the guard:** a standalone Redis (the Lua scripts touch a key and its generation key together;
   under Redis Cluster they would need a common hash tag such as `plans:v2:{tenant:7}` and `plans:v2:gen:{tenant:7}`), and a
   `maxmemory-policy` of `noeviction` (a policy that may drop keys could drop a generation counter early and reopen the
   write-back window).
10. **Cached value.** `plans:v2:tenant:{tenantId}` also holds `accessState` (`FULL`, `GRACE`, `READ_ONLY`) and
    `billingManaged` from the billing projection ([billing.md](billing.md) section 17.4). `readOnly` is still computed per
    request: `accessState == READ_ONLY`, or (not `billingManaged` and the rule of section 13: `CANCELED`, or `TRIALING` at or
    after `trialEndsAt`). Until billing manages a tenant the values are `FULL` / `false` and section 13 is unchanged.

Tests: an eviction fired from a platform request is seen by the next tenant request; tenant A's entry is never served to
tenant B; a reader held at the database read cannot write back after an eviction (deterministic interleaving, and 200 rounds
of two readers against one writer); a store that fails the first N evictions is retried and, if it never recovers, alerts
and leaves the marker.

### 15.2 Limits: counted set and every write that enters it

A limit applies to **every write that moves a row into the counted set**, not only to the obvious "create" endpoint
(Security H1). The check runs inside the service that performs the write (so every controller and any later caller of
that service is covered), counts in the tenant's own schema, and answers `402 PLAN_LIMIT_REACHED` when `used >= limit`
before the write (`SUBSCRIPTION_INACTIVE` first when `readOnly`). A write that does not move a row into the set (editing a
counted row, deactivating, deleting) is never limit-checked. The same count is `usage[].used` and the 402 `used`.

| Key | Counted set | Writes that move a row into it (all limit-checked) |
|---|---|---|
| `MAX_PRODUCTS` | every row in `products` (products are hard-deleted; family variants are product rows; inactive / unlisted products count) | `POST /api/v1/product/add-product` in both `ProductServiceImpl` scenarios: a new product (new family) and a variant created into an existing family. There is no product restore path today; one added later must call the same check |
| `MAX_ACTIVE_COUPONS` | coupons with `is_active = true` **OR** `limit_deactivated = true` (QA round 2 N2, PO decision): a coupon the system switched off because its usage limit was reached ("exhausted") still counts, and so does an expired coupon that was never deactivated. Only a coupon the admin switched off (`is_active = false` and `limit_deactivated = false`) is outside the set | `POST /api/v1/coupon/add-coupon` creating an active coupon; `PUT /api/v1/coupon/{couponId}` with `isActive: true` on a coupon that is outside the set. `PUT` with `isActive: true` on an exhausted coupon is not an entry (it is already counted) and is never 402. The automatic redemption moves (`reserveRedemption`, `releaseRedemption` and the re-take for a revived order in `CouponRepository`) only move a coupon between `is_active` and `limit_deactivated`, i.e. inside the set, so a cancelled order or failed payment that re-activates an exhausted coupon can never push the tenant above the limit, and these core paths never answer 402 |
| `MAX_STAFF` | users with the `FRONT_DESK` role and `is_active = true` (ADMINs and customers never count) | `POST /api/v1/admin/front-desk/users`; `PATCH /api/v1/admin/front-desk/users/{userId}` with `isActive: true` on an inactive FRONT_DESK user; **`PATCH /api/v1/admin/front-desk/users/{userId}/assign`** on an active user (e.g. a customer who self-registered through `POST /auth/register`), and an assigned-but-inactive user counts when it is later re-activated (the `PATCH` above) |
| `MAX_LOCATIONS` | every storage location, active or not (AC6). A new store starts with exactly **one** location, `Shop Floor` (type `SHOP_FLOOR`, holding the default receiving, walk-in sale source and e-commerce fulfilment roles), so a fresh Starter or Growth tenant shows `used 1 / limit 1` (PLAN-07, tenant migration V51 removes the `Store Room 1` that V5 still seeds; an existing tenant keeps it only while stock, transfers or allocations reference it) | `POST /api/v1/admin/inventory/locations`. Activating an existing location (`PUT /{id}` with `active: true`) does not change the count (inactive locations already count), so it is never 402; if the PO changes the counted set to active locations only, that `PUT` becomes a limit-checked write |

Leaving the coupon set (frees a slot), as the code works today (`CouponServiceImpl`): `POST /api/v1/coupon/{couponId}/deactivate`
sets `is_active = false` and `limit_deactivated = false`; `PUT /{couponId}` with `isActive: false` does the same (every
`PUT` resets `limit_deactivated` to false, the admin's `isActive` decides); `DELETE /{couponId}` removes the row but is
allowed only for a coupon with no live redemption (otherwise `409 COUPON_REDEEMED`), so an exhausted coupon is normally
freed by deactivating it, not by deleting it. After an admin deactivate a released redemption never re-activates the
coupon (it is no longer `limit_deactivated`).

Custom domains have no limit: `CUSTOM_DOMAIN` is a boolean and a tenant has at most one domain (O3). Count and insert are
serialized per tenant and feature (a transaction-scoped advisory lock in the two-key form `pg_advisory_xact_lock(namespace,
hashtext(...))`, namespace `PLAN_LIMIT`; every advisory lock of the application has its own namespace constant in `AdvisoryLocks`,
so plan-limit, theme, template, billing and leader-election locks cannot collide), so
two concurrent writes at `limit - 1` let exactly one through (PLAN-02 AC4); a re-check after insert under READ COMMITTED
without a lock is not enough. PLAN-02's 402 tests have one row per write in the table above, including `assign`.

## 16. Guidance for frontend implementers

- **Parsers**: validate every response against this document (PLAN-04 AC9, PLAN-05 AC12). Reject (do not render) a plan
  whose derived fields are missing, a feature with an unknown `kind`, an entitlement whose key is not in `features`, a
  LIMIT entitlement with a negative limit. Unknown extra keys may be ignored.
- **Money**: integer pesewas end to end; format only at display ("GHS 149", "GHS 1,430.40"). The annual numbers come from
  the API; while a price or percent is being edited in the console, show "recalculated on save" instead of computing.
- **Console writes**: always send the `version` you read; on `409 PLAN_VERSION_CONFLICT` keep the edits and let the user
  reload or review (9). On `400` map `data[<field path>]` to the field. Matrix saves replace the whole client state with
  the response.
- **402**: one modal for any admin call; `PLAN_LIMIT_REACHED` -> "You have used X of Y"; `SUBSCRIPTION_INACTIVE` -> the
  read-only explanation; `requiredPlans` empty -> "contact us". A side panel that calls a gated endpoint (product detail
  sales panel) shows a locked panel, not an error page.
- **Locks before the click**: the shared subscription hook (`GET /admin/subscription`) drives "Upgrade" badges and
  provides `publicPlans` for the upgrade modal's plan names (PLAN-05 AC9); the 402 stays the authority (the plan can
  change between the read and the click). The admin shell (tenant host) never calls `GET /platform/onboarding/plans`;
  the pricing page (platform host) reads it server-side.
- **Fixtures**: `public-plans` is the seed state and agrees with every 402 and subscription example; use
  `public-plans-mixed` for the "Save up to X%", 0% and no-trial branches. Do not mix states from `matrix-response` into
  the pricing fixtures.
- **Bullets drift (PLAN-04)**: marketing bullets are free text and are not updated when entitlements change. When a save
  changes entitlements of a plan that has bullets, the confirm dialog shows a non-blocking hint "Marketing bullets are
  not updated automatically; check the card text of <plan>".

## 17. Decisions and remaining defaults

Decided by the PO / orchestrator on the QA and Security review of PR #72 (2026-11-27):

- The public plans endpoint stays in the onboarding CORS zone (no tenant origins); the admin shell gets the list as
  `publicPlans` of `GET /admin/subscription` (13).
- Check order 423 -> 401 -> 403 (incl. service-level permission checks) -> 400 body parsing / bean validation -> 402
  -> service business checks; every 403 precedes every 402; the gate runs in the service after authorization (14.4).
- `LOGIN_OTP` is a request-content gate: only off -> on, also in read-only mode; login reads the flag only (15).
- Limits apply to every write into the counted set (15.2). Caching rules (15.1).
- Finishing work on existing orders is never gated; only starting new gated work is (2).
- PO 2026-11-28 (PLAN-02 review): ending a running shop-wide discount (`DELETE /admin/shop-discount/{id}`) is core;
  the walk-in customer search is a read for `POST` and `GET` (gated by `WALK_IN_POS`, never by read-only mode); the
  `CUSTOM_DOMAIN` gate applies to a tenant admin's claim / verify only, never to platform admins or the re-verification
  job (2).
- Returns and refunds are core for every plan; `RETURNS_REFUNDS` is dropped, the catalog has 16 keys (2).
- `THEME_ADVANCED` covers the whole theming feature (PLAN-09: any change or upload; the storefront serves the platform default without it); the legacy balance report / repair is core (2).
- `transactionFeeBps` <= 1000; fee changes apply from the next cycle; `trialEndsAt` is set once (3.1, 15).
- The default sign-up plan needs `trialDays >= 1` (7).
- BILL-00 (2026-11-28, owner decisions D1-D5): subscription billing is specified in [billing.md](billing.md). It supersedes
  PLAN-03 AC6 (price changes reach existing subscribers only at the next renewal after notice, section 15) and refines the
  `readOnly` rule for billing-managed tenants (section 13); PLAN-06's transaction-fee split stays out of scope.

Defaults this document still picked where the AC are silent (change them here before PLAN-01/02 start if needed):

1. `trialEndsAt` "extend only": later than the current trial end; it revives `CANCELED` to `TRIALING` and is refused for
   `ACTIVE` / `PAST_DUE` tenants (11).
2. `isDefaultForSignup: true` on another plan moves the flag (bumping the other plan's version) (7).
3. `MAX_ACTIVE_COUPONS` counts coupons that are `is_active OR limit_deactivated` (PO decision on QA round 2 N2: exhausted
   coupons count, so the system re-activation on a released redemption never exceeds the limit; deactivating an
   exhausted coupon frees its slot). Expired-but-active coupons count as well; inactive storage locations count towards
   `MAX_LOCATIONS` (AC6), so activating a location is not limit-checked (15.2).
4. Field limits the AC did not state: `name` <= 40, `bulletsHeading` <= 80, `monthlyPricePesewas` <= 100,000,000,
   `sortOrder` 0..1000, matrix <= 50 items (3.1, 8); public list limiter 60 per 60 s per IP (12).
5. Tenant audit rows for a plan change use the new action `CHANGE_PLAN` with `previousStatus` = `newStatus` (the V6
   CHECK and the console's audit parser must accept it) (11).
6. "Finishing existing orders" (PO decision on Security L7, confirmed 2026-11-27): walk-in reads, receipt-printed,
   cancel and refund are never gated; only placing / quoting a NEW walk-in sale (and walk-in customer search) is gated.
   Returns and refunds are **core for every plan** (PO 2026-11-27): `RETURNS_REFUNDS` was dropped from the catalog,
   which now has 16 keys. A return-related key can be added later (enum entry + gate) for NEW return features that
   start new work; returns and refunds of existing orders stay core (2).

## 18. Requirements for PLAN-01 / PLAN-02 implementations

Security sign-off of PLAN-01 and PLAN-02 checks every item (Security review of PR #72).

1. **Platform authz.** Every `/api/v1/platform/plans/**` handler and `PUT /platform/tenants/{slug}/plan`: class
   `@PreAuthorize("hasRole('SUPER_ADMIN')")` plus the existing matcher. Authz matrix test: anonymous 401, every tenant
   role token 401, non-SUPER_ADMIN platform 403. Writes accept `application/json` only and stay behind the platform
   CORS / Origin guard (the CSRF guard). The public GET/HEAD matcher is the exact path, not `/onboarding/**`.
2. **Separate public DTO.** The public list and the subscription response (`plan`, `publicPlans`) are built from a
   separate public DTO, not a serializer filter on the platform DTO. A test asserts the exact key set: no `version`,
   `updatedBy`, `tenantCounts`, audit data, and no non-public or inactive plans in the public list or `publicPlans`.
   Public responses set no cookies.
3. **Signup.** `TenantSignupRequest` / `ProvisioningRequest` have no status, trial, price or plan-id field the client can set;
   PLAN-08h: the optional `plan` CODE and `interval` select only among the plans the sign-up offers (active and public, or
   the `isDefaultForSignup` plan), validated in the transaction that creates the tenant (400 otherwise, never another plan);
   without them the `isDefaultForSignup` plan, monthly; `trialEndsAt` is set once (only when `null`).
4. **Input bounds.** Every bound of 3.1 enforced server-side (bean validation), including the plain-text rule of section 1
   (Cc / Cf / U+2028 / U+2029 rejected), `maxItems` on bullets (12) and matrix entitlements (16), and fractional numbers
   rejected for integer fields. Derived prices use `long` / `BigDecimal` with HALF_UP; unit tests at the bound (3.2).
5. **Entitlement cache** exactly as 15.1: dedicated non-`TenantAwareCacheManager` cache, fixed master keys by immutable
   plan / tenant id, JSON values, TTL <= 60 s, after-commit eviction on every plan write, matrix write, default-flag move
   and tenant plan / status / trial change, database fallback on a cache error (never grant by default), `readOnly`
   never cached. Tests: a platform-side eviction is seen by the next tenant request; tenant A's entry never served to B.
6. **Tenant from `TenantContext` only** in `EntitlementService`, the subscription endpoint and all usage counts (counts
   run in the tenant schema; nothing in the request selects a tenant).
7. **Limits** inside the services on every write into the counted set (15.2, including `assign`), serialized per tenant
   and feature (`pg_advisory_xact_lock` or `SELECT ... FOR UPDATE` on a per-tenant row) so count and insert are atomic.
   Concurrency test at `limit - 1` lets exactly one through.
8. **Gate order** 14.4: tenant resolution -> 401 -> 403 (incl. service-level `FrontDeskAccessService` checks) -> 400
   body parsing / bean validation -> 402 -> service business checks; every 403 precedes every 402. One test per gated
   route proves a FRONT_DESK user without the permission gets 403, and one that a valid body without the feature gets
   402. Request-content gates (`PRODUCT_FAMILIES` fields on the multipart product create / update, `THEME_ADVANCED`,
   `LOGIN_OTP` off -> on) run in the service and count as gated writes for `SUBSCRIPTION_INACTIVE`.
9. **`LOGIN_OTP`.** The login path reads the flag only; a downgrade never disables OTP; turning off or unchanged values
   are never 402. Test: downgrade with the flag on -> login still asks for the OTP.
10. **Never gated**, enforced by the allow-list scan test: auth, onboarding, platform, storefront, cart, checkout,
    payment, webhook, notifications, metrics, ledger posting from orders, scheduled and async jobs, finishing work on
    existing orders, returns and refunds, the legacy balance report / repair. No gate check inside webhook or scheduled code paths
    (every background entry point is classified `@NotPlanGated`, enforced by `BackgroundCallerScanTest`, section 15).
    **BILL-00 additions to the allow-list:** `/api/v1/admin/billing/**`, `/api/v1/platform/billing/**` (incl. the billing webhook),
    `/api/v1/platform/onboarding/card/**`, `/api/v1/dev/billing/**`; a billing endpoint answers 200 while the tenant is read-only
    ([billing.md](billing.md) section 17.2).
11. **Audit** rows in the same transaction for every plan create / update / matrix item / default-flag move / tenant plan
    change, with the immutable admin id + e-mail and field-level before / after; no update or delete path for audit
    rows; values rendered as text (PLAN-04).
12. **Tenant plan action** `PUT /platform/tenants/{slug}/plan` uses the existing slug validation and per-admin throttle,
    evicts the tenant's cache entry after commit, and refuses a `trialEndsAt` in the past or beyond now + 365 days.
