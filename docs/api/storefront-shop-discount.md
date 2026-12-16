# Storefront shop-wide discount banner (MEDIA-01)

The shop-wide discount admin API (`/api/v1/admin/shop-discount`, ADMIN only, including `GET /current`) is unchanged and
stays admin-only. For the storefront banner there is one public, anonymous, read-only endpoint:

## GET /api/v1/storefront/shop-discount

- **Auth:** none (`permitAll` for `GET` and `HEAD`). The tenant is resolved like every storefront read (Origin, fallback
  Referer; `X-Tenant-ID` outside prod only); unknown / suspended stores answer as in [storefront-seo.md](storefront-seo.md).
- **Not plan-gated:** the discount applies to prices whatever the plan, so the banner can always explain them.
- **Source:** the same "active now" query the price calculation uses (switched on, `startAt <= now < endAt`), so the
  banner and the discounted prices always agree.
- **Caching:** `Cache-Control: public, max-age=60, s-maxage=60` and `Vary: Origin, Referer` when the tenant came from
  `Origin`, `private, no-store` otherwise. A discount that starts or ends may therefore show up to 60 s late.

Response when a discount is active (public-safe fields only: no id, no created-by, no audit data):

```json
{
  "description": null,
  "data": {
    "label": "Christmas sale",
    "discountPercentage": 15.0,
    "startAt": "2026-12-15T23:04:18.350715Z",
    "endAt": "2026-12-22T23:04:18.350715Z"
  }
}
```

| Field | Meaning |
|---|---|
| `label` | the owner's label, may be `null` (show a generic "Shop-wide sale" text then) |
| `discountPercentage` | percent off every product (number) |
| `startAt`, `endAt` | ISO-8601 UTC instants; `endAt` is the countdown target |

Shop-wide discounts are percentage only, with no minimum order amount, so the response has neither.

When no discount is active: **`200`** `{"description": null, "data": null}` (hide the banner).
