# Authorization matrix (SEC-03)

Verified against reflection and `SecurityConfig` (SEC-03b). `AuthorizationMatrixStructureTest` pins every controller handler (any verb, including `@RequestMapping(method = GET)`) to its intended `@PreAuthorize` expression in a hand-written table, cross-checks the `SecurityConfig` matchers against it, and checks every row of section 3 below (controller, verb, path, matcher kind and roles, `@PreAuthorize`) against the source; `CatalogAuthorizationMatrixIntegrationTest` exercises the real filter chain with six actors (anonymous, CUSTOMER, FRONT_DESK, ADMIN, foreign-tenant ADMIN, platform token).

## Model

* `SecurityConfig` is **deny by default**: `anyRequest().authenticated()`. The only `permitAll` entries are method-specific (`GET`/`POST`) and listed in section 2. A new route is authenticated until someone adds an explicit rule.
* Mutations and admin reads on category/product are `hasRole("ADMIN")` at matcher level **and** `@PreAuthorize` on the controller method (defence in depth).
* Tenant is resolved by `TenantResolutionFilter` (Origin/Referer; dev-only `X-Tenant-ID`). Per AUTH-01 a cookie or token minted for another tenant, or a platform token on a tenant route, is treated as **anonymous**.

## 1. Responses by actor (tenant routes)

| Actor | Protected route | Public route |
|---|---|---|
| anonymous | 401 JSON (entry point) | normal response |
| foreign-tenant ADMIN token / cookie | 401 (it is anonymous) | normal response, requesting tenant only |
| platform SUPER_ADMIN token on a tenant route | 401 (anonymous) | normal response |
| CUSTOMER / FRONT_DESK without the role | 403 JSON (access denied handler); FRONT_DESK is allowed only where the matrix lists it | normal response |
| ADMIN of the tenant | allowed | normal response |

**Behaviour change (SEC-03):** an anonymous (or foreign-tenant) call to a category/product route that needs ADMIN used to return **403** (method security fired after the permitAll matcher, mapped by `GlobalExceptionHandler`); it now returns **401**, like every other protected route and like `PUT /api/v1/theme`. A signed-in non-admin still gets 403. Clients should treat 401 as "sign in / refresh once", 403 as "forbidden".

## 2. Public allow-list (permitAll)

| Method + path | Why public |
|---|---|
| `GET /api/v1/category/all`, `GET /api/v1/product/{featured,listing,search}`, `GET /api/v1/product/{slug}`, `GET /api/v1/theme`, `GET /api/v1/storefront/{seo,sitemap/products,sitemap/categories,shop-discount}` | storefront reads (tenant from Origin) |
| `POST /api/v1/auth/{register,verify-otp,verify-login-otp,resend-otp,resend-login-otp,login,logout,refresh,forgot-password,reset-password}` | sign-in flow; `GET /auth/me`, `PATCH /auth/me` and `POST /auth/change-password` (API-RD-08) are authenticated; any other `/auth/**` is authenticated |
| `POST /api/v1/webhook/{token}` | Paystack; per-tenant token + HMAC signature (TENANT-05). Other methods: 401 |
| `POST /api/v1/platform/auth/{login,refresh,logout}`, `POST /api/v1/platform/onboarding/{signup,verify,resend,find-store,resume,abandon}`, `GET /api/v1/platform/onboarding/status`, `GET /api/v1/platform/onboarding/plans` (PLAN-01, exact path), `GET /api/v1/platform/onboarding/slug-availability` (SLUG-01, exact path), `POST /api/v1/platform/onboarding/card/initialize`, `GET /api/v1/platform/onboarding/card/callback-verify` (BILL-02, exact paths, setup-token header) | platform sign-in and public onboarding (`find-store` is the non-enumerating "Find your store" lookup, API-RD-04); every other `/platform/**` is `SUPER_ADMIN` (including `POST /platform/auth/change-password`, API-RD-07) |
| `/oauth2/**`, `/login/oauth2/**` | OAuth2 login redirects |
| `/ws/**` | SockJS/STOMP handshake (HTTP level only; every STOMP frame is authorised, see section 2a): Origin checked by `TenantOriginHandshakeInterceptor`, tenant bound by `TenantHandshakeInterceptor` |
| `GET /swagger-ui/**`, `/swagger-ui.html`, `/v3/api-docs/**` | dev/test only: permitted only while `springdoc.*.enabled` is true; the prod profile disables springdoc and the matchers then require authentication (anonymous 401) |
| `GET /actuator/health` | liveness probe (Render health check); status only, details are `never` |
| `GET /actuator/prometheus` | NOT public: needs `Authorization: Bearer <app.metrics.scrape-token>` (env `PROMETHEUS_SCRAPE_TOKEN`, at least 16 characters); with no token configured it is closed (401). Every other `/actuator/**` path (metrics, info, env, ...) is `denyAll` (401 anonymous) |
| `HEAD` on every public `GET` above | permitted with the same matcher (HEAD is answered from the GET handler); `HEAD` on an admin route follows the admin rule |
| `/api/v1/dev/**` | **denyAll** unless `tenant.dev-endpoints.enabled=true` (true only in the dev profile; prod sets it false; the controller bean is also conditional on it) |

## 2a. STOMP (`/ws`) authorization (SEC-03c / WS-01)

The handshake resolves the tenant with the HTTP rules (`RequestTenantResolver`: Origin, then Referer, then the non-prod `X-Tenant-ID` header) and stores it in the session attributes. Every frame is then checked by `AuthChannelInterceptor`; a refused frame never reaches the broker and the session is closed. The STOMP `ERROR` frame (header `message` = the reason below; any other processing error says only `Bad request`) is best-effort: Spring closes the session right after sending it and `ConcurrentWebSocketSessionDecorator` may drop the still-buffered frame, so a client may see only the close.

| Step | Allowed | Refused with |
|---|---|---|
| Handshake | Origin allowed by `TenantOriginPolicy` AND resolving to an ACTIVE tenant | disallowed Origin `403`; unknown tenant / not active `404`; suspended `423`; no tenant signal at all `400` |
| `CONNECT` / `STOMP` | on a session that is not yet authenticated: a token (`Authorization: Bearer` native header, else the `accessToken` cookie of the handshake) that verifies, is unexpired, has `tenant` = the handshake tenant, and names an enabled user of that tenant (looked up with that tenant bound) | `Authentication required` (no token), `Token does not belong to this tenant` (other tenant, platform or missing claim), `Invalid or expired token`; `Already connected` (a second CONNECT on an authenticated session; the principal is never swapped. Over a WebSocket Spring refuses it even earlier, so the client sees `Bad request` or just the close) |
| `SUBSCRIBE` | exactly `/user/queue/notifications` (case-sensitive, no trailing slash), for `ADMIN` / `FRONT_DESK` | `Destination not allowed` (any other destination, any wildcard, case or trailing-slash variant, any customer); `Authentication required`; `Session expired` once the CONNECT token's own `exp` has passed |
| `SEND` | nothing (there are no `@MessageMapping` handlers) | `Destination not allowed` |
| other frames (`UNSUBSCRIBE`, `ACK`, `NACK`, `DISCONNECT`, transactions) | passed through | |

Pushes use `convertAndSendToUser("<tenant>:<email>", "/queue/notifications", ...)`: the session principal's name is tenant-qualified, and `AdminSessionManager` keys connected staff by tenant, so a notification of tenant A never reaches a session of tenant B, even for the same e-mail.

## 3. Every controller endpoint

| Controller | Method | Path | Matcher | @PreAuthorize | Effect |
|---|---|---|---|---|---|
| AccountingController | GET | `/api/v1/admin/accounting/summary` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | leaks tenant financials; **was open to any signed-in user, fixed** |
| AccountingController | GET | `/api/v1/admin/accounting/income-statement` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | leaks tenant financials; **was open to any signed-in user, fixed** |
| AccountingController | GET | `/api/v1/admin/accounting/balance-sheet` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | leaks tenant financials; **was open to any signed-in user, fixed** |
| AccountingController | GET | `/api/v1/admin/accounting/cash-flow` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | leaks tenant financials; **was open to any signed-in user, fixed** |
| AccountingController | GET | `/api/v1/admin/accounting/journal-entries` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | leaks tenant financials; **was open to any signed-in user, fixed** |
| AccountingController | GET | `/api/v1/admin/accounting/journal-entries/reference` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | leaks tenant financials; **was open to any signed-in user, fixed** |
| AccountingController | GET | `/api/v1/admin/accounting/journal-entries/manual` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | leaks tenant financials; **was open to any signed-in user, fixed** |
| AccountingController | GET | `/api/v1/admin/accounting/metadata` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | leaks tenant financials; **was open to any signed-in user, fixed** |
| AdminFrontDeskManagementController | GET | `/api/v1/admin/front-desk/template` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminFrontDeskManagementController | PUT | `/api/v1/admin/front-desk/template` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| AdminFrontDeskManagementController | GET | `/api/v1/admin/front-desk/users` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminFrontDeskManagementController | POST | `/api/v1/admin/front-desk/users` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| AdminFrontDeskManagementController | PATCH | `/api/v1/admin/front-desk/users/{userId}/assign` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| AdminFrontDeskManagementController | PATCH | `/api/v1/admin/front-desk/users/{userId}` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| AdminFrontDeskManagementController | GET | `/api/v1/admin/front-desk/users/{userId}/permissions` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminFrontDeskManagementController | PUT | `/api/v1/admin/front-desk/users/{userId}/permissions` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| AdminMetricController | GET | `/api/v1/admin/metrics/customers` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminMetricController | GET | `/api/v1/admin/metrics/customers/{userId}` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminMetricController | GET | `/api/v1/admin/metrics/customers/{userId}/orders` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminMetricController | GET | `/api/v1/admin/metrics/coupons` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminMetricController | GET | `/api/v1/admin/metrics/top-products` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminMetricController | GET | `/api/v1/admin/metrics/site-metric` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminMetricController | GET | `/api/v1/admin/metrics/dashboard-metric` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminMetricController | GET | `/api/v1/admin/metrics/low-stock-products` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminMetricController | GET | `/api/v1/admin/metrics/top-customers` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminMetricController | GET | `/api/v1/admin/metrics/sales-analytics` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| AdminMetricController | GET | `/api/v1/admin/metrics/products/{productId}` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data (API-RD-01) |
| AuthController | POST | `/api/v1/auth/register` | permitAll (explicit POST) | - | mutates |
| AuthController | POST | `/api/v1/auth/verify-otp` | permitAll (explicit POST) | - | mutates |
| AuthController | POST | `/api/v1/auth/verify-login-otp` | permitAll (explicit POST) | - | mutates |
| AuthController | POST | `/api/v1/auth/resend-otp` | permitAll (explicit POST) | - | mutates |
| AuthController | POST | `/api/v1/auth/resend-login-otp` | permitAll (explicit POST) | - | mutates |
| AuthController | POST | `/api/v1/auth/login` | permitAll (explicit POST) | - | mutates |
| AuthController | GET | `/api/v1/auth/me` | authenticated (explicit) | - | reads own profile; the `@PreAuthorize` in the source is commented out, so any signed-in tenant user (ADMIN, CUSTOMER, FRONT_DESK) passes; a platform token on this tenant route is anonymous -> 401 |
| AuthController | PATCH | `/api/v1/auth/me` | authenticated (explicit) | `hasAnyRole('CUSTOMER','ADMIN','FRONT_DESK')` | mutates the caller's own full name (API-RD-08); any signed-in tenant role (ADMIN, CUSTOMER, FRONT_DESK); the target is always the principal; anonymous, platform and other-tenant tokens -> 401 |
| AuthController | POST | `/api/v1/auth/change-password` | authenticated (explicit) | `hasAnyRole('CUSTOMER','ADMIN','FRONT_DESK')` | mutates the caller's own password and revokes their older tokens (API-RD-08); same role and target rules as `PATCH /auth/me`; rate limited |
| AuthController | POST | `/api/v1/auth/logout` | permitAll (explicit POST) | - | mutates |
| AuthController | POST | `/api/v1/auth/refresh` | permitAll (explicit POST) | - | mutates |
| AuthController | POST | `/api/v1/auth/forgot-password` | permitAll (explicit POST) | - | mutates |
| AuthController | POST | `/api/v1/auth/reset-password` | permitAll (explicit POST) | - | mutates |
| BookkeepingController | POST | `/api/v1/admin/bookkeeping/manual-entry` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| CartController | GET | `/api/v1/cart` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | reads tenant data |
| CartController | DELETE | `/api/v1/cart/clear` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| CartController | POST | `/api/v1/cart/populate` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| CartController | POST | `/api/v1/cart/checkout` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| CartController | POST | `/api/v1/cart/preview` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| CartItemController | POST | `/api/v1/cart/items/add-item` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| CartItemController | PUT | `/api/v1/cart/items/update/{cartItemId}` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| CartItemController | DELETE | `/api/v1/cart/items/remove/{cartItemId}` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| CategoryController | POST | `/api/v1/category/add-category` | ADMIN | `hasRole('ADMIN')` | mutates (MEDIA-01: JSON, or multipart with an optional `image` part; two handlers, same rule, [catalog.md](catalog.md#categories-media-01)) |
| CategoryController | PUT | `/api/v1/category/update/{categoryId}` | ADMIN | `hasRole('ADMIN')` | mutates (MEDIA-01: JSON, or multipart with an optional `image` part; two handlers, same rule) |
| CategoryController | GET | `/api/v1/category/all` | permitAll (GET) | - | reads tenant data (public storefront data; MEDIA-01: also `imageUrl` / `imageAlt`) |
| CategoryController | GET | `/api/v1/category/{categoryId}` | ADMIN | `hasRole('ADMIN')` | reads tenant data |
| CategoryController | DELETE | `/api/v1/category/delete/{categoryId}` | ADMIN | `hasRole('ADMIN')` | mutates; **was anonymous, fixed** |
| CouponController | POST | `/api/v1/coupon/add-coupon` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| CouponController | GET | `/api/v1/coupon/{couponId}` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| CouponController | GET | `/api/v1/coupon/all` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| CouponController | PUT | `/api/v1/coupon/{couponId}` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates (API-04: full replace, code immutable) |
| CouponController | POST | `/api/v1/coupon/{couponId}/deactivate` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates (API-04: revoke, immediate) |
| CouponController | DELETE | `/api/v1/coupon/{couponId}` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates (API-04: never-redeemed coupons only) |
| DeliveryDetailController | POST | `/api/v1/delivery-detail/add-address` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| DeliveryDetailController | PUT | `/api/v1/delivery-detail/update/{addressId}` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| DeliveryDetailController | DELETE | `/api/v1/delivery-detail/delete/{addressId}` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| DeliveryDetailController | GET | `/api/v1/delivery-detail` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | reads tenant data |
| DeliveryDetailController | PUT | `/api/v1/delivery-detail/{addressId}/set-default` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| DevBillingController | GET | `/api/v1/dev/billing/clock` | denyAll unless `tenant.dev-endpoints.enabled=true` | - | reads the billing-only dev clock; bean absent under `prod` (BILL-01) |
| DevBillingController | POST | `/api/v1/dev/billing/clock/advance` | denyAll unless `tenant.dev-endpoints.enabled=true` | - | moves ONLY the billing clock (never the global `Clock`); dev only (BILL-01) |
| DevBillingController | POST | `/api/v1/dev/billing/run` | denyAll unless `tenant.dev-endpoints.enabled=true` | - | runs one billing round synchronously; dev only (BILL-01) |
| DevTenantController | POST | `/api/v1/dev/tenants` | denyAll unless `tenant.dev-endpoints.enabled=true` | - | mutates master (provisions tenant); dev only |
| FeatureFlagController | GET | `/api/v1/admin/feature-flags` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| FeatureFlagController | GET | `/api/v1/admin/feature-flags/{featureKey}` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| FeatureFlagController | PATCH | `/api/v1/admin/feature-flags/{featureKey}` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| InventoryManagementController | POST | `/api/v1/admin/inventory/receipts` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| InventoryManagementController | POST | `/api/v1/admin/inventory/adjustments` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| InventoryManagementController | GET | `/api/v1/admin/inventory/products/{productId}/summary` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads tenant data; FRONT_DESK also needs `PRODUCT_VIEW_STOCK_SUMMARY` (checked in the service, PERM-BE; ADMIN passes by role) |
| InventoryManagementController | GET | `/api/v1/admin/inventory/products/{productId}/stock-by-location` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads tenant data |
| InventoryManagementController | GET | `/api/v1/admin/inventory/legacy-balance-report` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| InventoryManagementController | POST | `/api/v1/admin/inventory/legacy-balance-repair` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| InventoryManagementController | GET | `/api/v1/admin/inventory/products/{productId}/history` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| MemberBillingController | GET | `/api/v1/admin/billing/summary` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads the caller's own subscription; ADMIN gets the full view, FRONT_DESK only the access state and the non-financial banners (no plan, price, card or payment); tenant from `TenantContext` only; never plan-gated, answered while READ_ONLY (BILL-03) |
| MemberBillingController | GET | `/api/v1/admin/billing/card` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads the default card's display data (brand, last4, expiry, bank); never the authorization (BILL-03) |
| MemberBillingController | POST | `/api/v1/admin/billing/card/initialize` | authenticated (anyRequest) | `hasRole('ADMIN')` | starts a hosted card authorization for the owner e-mail; callback URL from the tenant record, never a request value; throttled per tenant (BILL-03) |
| MemberBillingController | POST | `/api/v1/admin/billing/card/verify` | authenticated (anyRequest) | `hasRole('ADMIN')` | verifies THIS tenant's checkout reference with Paystack, replaces the default card, refunds the hold; another tenant's reference is 404; throttled per tenant (BILL-03) |
| MemberBillingController | POST | `/api/v1/admin/billing/changes/preview` | authenticated (anyRequest) | `hasRole('ADMIN')` | classifies a plan or interval change and shows the exact charge; no state change; issues a single-use preview token; throttled per tenant (BILL-03) |
| MemberBillingController | POST | `/api/v1/admin/billing/changes` | authenticated (anyRequest) | `hasRole('ADMIN')` | applies a previewed change: a prorated upgrade charges the stored card and applies only after the verified success; needs `Idempotency-Key`; throttled per tenant (BILL-03) |
| MemberBillingController | POST | `/api/v1/admin/billing/cancel` | authenticated (anyRequest) | `hasRole('ADMIN')` | schedules non-renewal (flag only, access unchanged, audited with the reason); idempotent; throttled per tenant (BILL-03) |
| MemberBillingController | POST | `/api/v1/admin/billing/reactivate` | authenticated (anyRequest) | `hasRole('ADMIN')` | clears a scheduled cancellation before the subscription ended; idempotent; throttled per tenant (BILL-03) |
| MemberBillingController | POST | `/api/v1/admin/billing/retry-payment` | authenticated (anyRequest) | `hasRole('ADMIN')` | ONE charge attempt now with the card on file while PAST_DUE (the next attempt number of the failed period, `202`); `409` PAYMENT_PENDING / CARD_REQUIRED / CHANGE_NOT_ALLOWED; throttled 3 per 10 minutes and 60 seconds apart (BILL-04) |
| MemberBillingController | POST | `/api/v1/admin/billing/subscribe` | authenticated (anyRequest) | `hasRole('ADMIN')` | starts a NEW subscription after the previous one ended, charged now with the card on file, no trial; `Idempotency-Key`; `200` APPLIED / `202` PAYMENT_PENDING / `409` PAYMENT_FAILED (starts no grace); throttled like `changes` (BILL-04) |
| MemberBillingController | POST | `/api/v1/admin/billing/first-payment` | authenticated (anyRequest) | `hasRole('ADMIN')` | PLAN-07a: pays the first period of the caller's own store while `AWAITING_PAYMENT` (locked), with the card on file; `Idempotency-Key`; `200` APPLIED / `202` PAYMENT_PENDING / `409` PAYMENT_FAILED (replayed for the same key) / CHANGE_NOT_ALLOWED `NOTHING_DUE` / PAYMENT_PENDING / CARD_REQUIRED; throttled like `changes`; exempt from the store lock like every `/api/v1/admin/billing/**` route (billing.md 7.13) |
| NotificationController | GET | `/api/v1/admin/notifications` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads tenant data |
| NotificationController | GET | `/api/v1/admin/notifications/unread-count` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads tenant data |
| NotificationController | PATCH | `/api/v1/admin/notifications/{recipientId}/read` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | mutates |
| NotificationController | PATCH | `/api/v1/admin/notifications/read-all` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | mutates |
| OrderController | GET | `/api/v1/order/my-orders` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | reads tenant data |
| OrderController | GET | `/api/v1/order/{orderNumber}` | authenticated (anyRequest) | `hasAnyRole('CUSTOMER', 'ADMIN')` | reads tenant data |
| OrderController | POST | `/api/v1/order/{orderNumber}/cancel` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | mutates |
| OrderController | GET | `/api/v1/order/all` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| OrderController | PUT | `/api/v1/order/update-order-status/{orderNumber}` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| OrderController | POST | `/api/v1/order/{orderNumber}/refund-acknowledgement` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates (ORD-01: clears refundRequired, audit row; see [orders.md](orders.md)) |
| OrderController | POST | `/api/v1/order/{orderNumber}/return-received` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates (ORD-02: restocks a paid order cancelled while out for delivery, audit row; see [orders.md](orders.md)) |
| OrderController | POST | `/api/v1/order/{orderNumber}/return` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates (ORD-07: returns a whole DELIVERED order: restock, sale reversed, refund required, coupon released, audit row; see [orders.md](orders.md)) |
| OrderController | GET | `/api/v1/order/{orderNumber}/receipt` | authenticated (anyRequest) | `hasAnyRole('CUSTOMER','ADMIN','FRONT_DESK')` | reads tenant data (MEDIA-01: the printable receipt of an online order; CUSTOMER own orders only, else 404; FRONT_DESK also needs `ONLINE_ORDER_RECEIPT_VIEW` (service check); [orders.md](orders.md#online-order-receipt-media-01)) |
| OrderController | GET | `/api/v1/order/{orderNumber}/audit-events` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data (ORD-02: the order's audit trail, paged) |
| PaymentController | GET | `/api/v1/payment/verify` | authenticated (anyRequest) | `hasRole('CUSTOMER')` | reads tenant data |
| PaymentSettingsController | GET | `/api/v1/payment-settings` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| PaymentSettingsController | PUT | `/api/v1/payment-settings` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| PaymentSettingsController | POST | `/api/v1/payment-settings/rotate-webhook-token` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates (API-04: old webhook URL dies at once) |
| TenantCustomDomainController | GET | `/api/v1/admin/custom-domain` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | reads the shop's own custom domain (DOMAIN-02) |
| TenantCustomDomainController | PUT | `/api/v1/admin/custom-domain` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | mutates master.tenants (claim, PENDING) |
| TenantCustomDomainController | POST | `/api/v1/admin/custom-domain/verify` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | mutates (DNS TXT check, rate limited) |
| TenantCustomDomainController | DELETE | `/api/v1/admin/custom-domain` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | mutates (removes the domain) |
| ProductController | POST | `/api/v1/product/add-product` | ADMIN | `hasRole('ADMIN')` | mutates |
| ProductController | PUT | `/api/v1/product/update/{productId}` | ADMIN | `hasRole('ADMIN')` | mutates |
| ProductController | GET | `/api/v1/product/featured` | permitAll (GET) | - | reads tenant data (public storefront data) |
| ProductController | GET | `/api/v1/product/listing` | permitAll (GET) | - | reads tenant data (public storefront data) |
| ProductController | GET | `/api/v1/product/admin/listing` | ADMIN, FRONT_DESK (GET) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads tenant data; FRONT_DESK also needs `PRODUCT_VIEW_ADMIN_CATALOG` (checked in the service, PERM-BE; ADMIN passes by role) |
| ProductController | GET | `/api/v1/product/search` | permitAll (GET) | - | reads tenant data (public storefront data) |
| ProductController | GET | `/api/v1/product/admin/search` | ADMIN, FRONT_DESK (GET) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads tenant data |
| ProductController | GET | `/api/v1/product/admin/lookup` | ADMIN, FRONT_DESK (GET) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads tenant data (BARCODE-01 exact barcode / SKU lookup for the walk-in scanner, same access as the admin search, [catalog.md](catalog.md#exact-code-lookup-barcode-01)) |
| ProductController | GET | `/api/v1/product/by-ids` | permitAll (GET) | - | reads tenant data (public storefront data; CAT-07, [contract](catalog-public-lookup-and-views.md)) |
| ProductController | GET | `/api/v1/product/{slug}` | permitAll (GET) | - | reads tenant data (public storefront data; read only since VIEW-01) |
| ProductController | POST | `/api/v1/product/{slug}/view` | permitAll (POST, exactly this path) | - | mutates (a view counter; VIEW-01: per client rate limit, 30 min dedupe, tenant scoped, no body, always 204, [contract](catalog-public-lookup-and-views.md)) |
| ProductController | GET | `/api/v1/product/main/{productId}` | ADMIN, FRONT_DESK (GET) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads tenant data; FRONT_DESK also needs `PRODUCT_VIEW_ADMIN_CATALOG` (checked in the service, PERM-BE; ADMIN passes by role) |
| ProductController | PUT | `/api/v1/product/admin/{productId}/discount` | ADMIN | `hasRole('ADMIN')` | mutates |
| ProductController | DELETE | `/api/v1/product/admin/{productId}/discount` | ADMIN | `hasRole('ADMIN')` | mutates |
| ProductController | DELETE | `/api/v1/product/delete/{productId}` | ADMIN | `hasRole('ADMIN')` | mutates |
| ProductController | POST | `/api/v1/product/admin/{productId}/images` | ADMIN | `hasRole('ADMIN')` | mutates (MEDIA-01: adds one additional image, at most 4, multipart; [catalog.md](catalog.md#product-gallery-media-01)) |
| ProductController | PUT | `/api/v1/product/admin/{productId}/images/{imageId}` | ADMIN | `hasRole('ADMIN')` | mutates (MEDIA-01: replaces the file and / or alt text of one additional image, multipart) |
| ProductController | PUT | `/api/v1/product/admin/{productId}/images/order` | ADMIN | `hasRole('ADMIN')` | mutates (MEDIA-01: reorders the additional images, JSON) |
| ProductController | DELETE | `/api/v1/product/admin/{productId}/images/{imageId}` | ADMIN | `hasRole('ADMIN')` | mutates (MEDIA-01: removes one additional image) |
| ProductFamilyController | GET | `/api/v1/admin/product-families` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| ProductFamilyController | GET | `/api/v1/admin/product-families/{id}/available-uoms` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| SalesReportController | GET | `/api/v1/admin/inventory/sales/items-sold` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| SalesReportController | GET | `/api/v1/admin/inventory/sales/items-sold/{productId}` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| ShopWideDiscountController | PUT | `/api/v1/admin/shop-discount` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| ShopWideDiscountController | GET | `/api/v1/admin/shop-discount` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data (API-06: discounts in force or scheduled) |
| ShopWideDiscountController | GET | `/api/v1/admin/shop-discount/current` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| ShopWideDiscountController | DELETE | `/api/v1/admin/shop-discount/{id}` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| StockConversionController | GET | `/api/v1/admin/stock-conversions/reverse/{sourceProductId}/variants` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads tenant data |
| StockConversionController | POST | `/api/v1/admin/stock-conversions/forward` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | mutates |
| StockConversionController | POST | `/api/v1/admin/stock-conversions/reverse` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | mutates |
| StockTransferController | POST | `/api/v1/admin/inventory/transfers` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | mutates |
| StockTransferController | GET | `/api/v1/admin/inventory/transfers` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads tenant data |
| StorageLocationController | POST | `/api/v1/admin/inventory/locations` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| StorageLocationController | PUT | `/api/v1/admin/inventory/locations/{id}` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| StorageLocationController | GET | `/api/v1/admin/inventory/locations` | authenticated (anyRequest) | `hasAnyRole('ADMIN', 'FRONT_DESK')` | reads tenant data |
| StorageLocationController | GET | `/api/v1/admin/inventory/locations/{id}` | authenticated (anyRequest) | `hasAnyRole('ADMIN', 'FRONT_DESK')` | reads tenant data |
| StorageLocationController | PATCH | `/api/v1/admin/inventory/locations/{id}/defaults` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| StoreThemeController | GET | `/api/v1/theme` | permitAll (GET) | - | reads tenant data (SF-BE-01: response gains themeId; no authz change) |
| StoreThemeController | PUT | `/api/v1/theme` | ADMIN (PUT) | `hasRole('ADMIN')` | mutates (SF-BE-01: no authz change; body is canonicalized, see theme-contract.md 2.5 and 3.2) |
| StoreSeoSettingsController | GET | `/api/v1/admin/store-seo` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data (SEO-01: the store's SEO title and meta description) |
| StoreSeoSettingsController | PUT | `/api/v1/admin/store-seo` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates (SEO-01; text cleaned and length-checked server-side) |
| StorefrontSeoController | GET | `/api/v1/storefront/seo` | permitAll (GET) | - | reads tenant data (SEO-01: store name, canonical origin, SEO text, listed-product count; see storefront-seo.md) |
| StorefrontSeoController | GET | `/api/v1/storefront/sitemap/products` | permitAll (GET) | - | reads tenant data (SEO-01: slug + updatedAt of active, listed products only) |
| StorefrontSeoController | GET | `/api/v1/storefront/sitemap/categories` | permitAll (GET) | - | reads tenant data (SEO-01: slug + updatedAt of categories showing a listed product) |
| StorefrontShopDiscountController | GET | `/api/v1/storefront/shop-discount` | permitAll (GET) | - | reads tenant data (MEDIA-01: the shop-wide discount in force now, label / percentage / window only, `data: null` when none; [storefront-shop-discount.md](storefront-shop-discount.md)) |
| SubscriptionController | GET | `/api/v1/admin/subscription` | authenticated (anyRequest) | `hasAnyRole('ADMIN','FRONT_DESK')` | reads the caller's own tenant plan, status and usage counts; tenant from `TenantContext` only; never plan-gated (PLAN-02) |
| TaxController | GET | `/api/v1/tax` | authenticated (anyRequest) | - | reads tax rates (any signed-in user) |
| TaxController | POST | `/api/v1/tax/add-tax` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| TaxController | PUT | `/api/v1/tax/update/{taxId}` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| TaxController | GET | `/api/v1/tax/all` | authenticated (anyRequest) | - | reads tax rates (any signed-in user) |
| TaxController | GET | `/api/v1/tax/{taxId}` | authenticated (anyRequest) | `hasRole('ADMIN')` | reads tenant data |
| TaxController | DELETE | `/api/v1/tax/delete/{taxId}` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates |
| WalkInOrderController | POST | `/api/v1/admin/walk-in/order` | authenticated (anyRequest) | `hasAnyRole('ADMIN', 'FRONT_DESK')` | mutates |
| WalkInOrderController | POST | `/api/v1/admin/walk-in/quote` | authenticated (anyRequest) | `hasAnyRole('ADMIN', 'FRONT_DESK')` | reads tenant data |
| WalkInOrderController | POST | `/api/v1/admin/walk-in/customers/search` | authenticated (anyRequest) | `hasAnyRole('ADMIN', 'FRONT_DESK')` | reads tenant data |
| WalkInOrderController | GET | `/api/v1/admin/walk-in/customers/search` | authenticated (anyRequest) | `hasAnyRole('ADMIN', 'FRONT_DESK')` | reads tenant data |
| WalkInOrderController | GET | `/api/v1/admin/walk-in/orders` | authenticated (anyRequest) | `hasAnyRole('ADMIN', 'FRONT_DESK')` | reads tenant data |
| WalkInOrderController | GET | `/api/v1/admin/walk-in/orders/{orderNumber}` | authenticated (anyRequest) | `hasAnyRole('ADMIN', 'FRONT_DESK')` | reads tenant data |
| WalkInOrderController | PATCH | `/api/v1/admin/walk-in/orders/{orderNumber}/receipt-printed` | authenticated (anyRequest) | `hasAnyRole('ADMIN', 'FRONT_DESK')` | mutates |
| WalkInOrderController | POST | `/api/v1/admin/walk-in/orders/{orderNumber}/cancel` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates stock + ledger + order status; `Idempotency-Key` required |
| WalkInOrderController | POST | `/api/v1/admin/walk-in/orders/{orderNumber}/refund` | authenticated (anyRequest) | `hasRole('ADMIN')` | mutates stock + ledger + order status; `Idempotency-Key` required |
| WebhookController | POST | `/api/v1/webhook/{token}` | permitAll (POST) | - | mutates payments; auth = per-tenant token + HMAC |
| PaystackWebhookController | POST | `/api/v1/platform/billing/webhooks/paystack/{environment}` | permitAll (POST, exact path, BEFORE the platform rule) | - | stores a Paystack billing event; auth = HMAC-SHA512 of the raw body with the secret of the path environment; no cookie, no CORS, no tenant (BILL-01b) |
| PlatformAuthController | POST | `/api/v1/platform/auth/login` | permitAll (explicit POST) | - | mutates |
| PlatformAuthController | POST | `/api/v1/platform/auth/refresh` | permitAll (explicit POST) | - | mutates |
| PlatformAuthController | POST | `/api/v1/platform/auth/logout` | permitAll (explicit POST) | - | mutates |
| PlatformAuthController | GET | `/api/v1/platform/auth/me` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` | reads tenant data |
| PlatformAuthController | POST | `/api/v1/platform/auth/change-password` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` | mutates the caller's own password and revokes their older tokens (API-RD-07); tenant tokens of any role -> 401; rate limited |
| PlatformTenantController | GET | `/api/v1/platform/tenants` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads tenant data |
| PlatformTenantController | GET | `/api/v1/platform/tenants/{slug}` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads tenant data |
| PlatformTenantController | GET | `/api/v1/platform/tenants/{slug}/audit` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads tenant data |
| PlatformTenantController | POST | `/api/v1/platform/tenants/{slug}/approve` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates |
| PlatformTenantController | POST | `/api/v1/platform/tenants/{slug}/suspend` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates |
| PlatformTenantController | POST | `/api/v1/platform/tenants/{slug}/reactivate` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates |
| PlatformTenantController | POST | `/api/v1/platform/tenants/{slug}/reprovision` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates |
| PlatformTenantController | PUT | `/api/v1/platform/tenants/{slug}/plan` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates one tenant's plan / trial / subscription status (PLAN-01, [contract](plans.md#11-put-apiv1platformtenantsslugplan)); audited in both logs; JSON only; per-admin throttle |
| MemberBillingDocumentsController | GET | `/api/v1/admin/billing/payments` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | reads the caller's own tenant's charge attempts (no card holds, no provider data); tenant from `TenantContext` only; FRONT_DESK and CUSTOMER `403`; never plan-gated (BILL-05) |
| MemberBillingDocumentsController | GET | `/api/v1/admin/billing/payments/{id}` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | one charge attempt; another tenant's id is a `404` identical to a missing one (BILL-05) |
| MemberBillingDocumentsController | GET | `/api/v1/admin/billing/documents` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | the caller's own invoices, receipts and credit notes (filter `type`, paged); redaction overlay applied (BILL-05) |
| MemberBillingDocumentsController | GET | `/api/v1/admin/billing/documents/{id}` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | one document as JSON; a foreign id is `404` (BILL-05) |
| MemberBillingDocumentsController | GET | `/api/v1/admin/billing/documents/{id}/pdf` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | the PDF rendered on demand from the immutable row (`application/pdf`, sanitised attachment name, `private, no-store`, `nosniff`); a foreign id is `404` (BILL-05) |
| MemberBillingDocumentsController | POST | `/api/v1/admin/billing/documents/{id}/resend` | authenticated (anyRequest) | `hasRole('ADMIN')` (class) | queues the `INVOICE_AVAILABLE` e-mail again (`202`, throttled 5 / hour per tenant); a foreign id is `404` (BILL-05) |
| PlatformBillingConsoleController | GET | `/api/v1/platform/billing/subscriptions` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | the subscription list: filters, sort, facets, public-safe rows (no authorization data); `no-store` (BILL-06) |
| PlatformBillingConsoleController | GET | `/api/v1/platform/billing/subscriptions/{slug}` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | one subscription with timeline, payments, documents, adjustments, audit and `allowedActions`; a malformed or unknown slug is the identical `404` (BILL-06) |
| PlatformBillingConsoleController | GET | `/api/v1/platform/billing/subscriptions/{slug}/history` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | payments, adjustments, documents, refund requests and state transitions merged, newest first, paged (BILL-06) |
| PlatformBillingConsoleController | POST | `/api/v1/platform/billing/subscriptions/{slug}/actions` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | manual actions through `SubscriptionStateService` on the loaded version, reason required, audited with the real admin; money actions need an `Idempotency-Key`; JSON only; throttled per admin (BILL-06) |
| PlatformBillingConsoleController | POST | `/api/v1/platform/billing/subscriptions/{slug}/complimentary` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | grants a complimentary plan (E16); `Idempotency-Key` required; audited; throttled per admin (BILL-06) |
| PlatformBillingConsoleController | DELETE | `/api/v1/platform/billing/subscriptions/{slug}/complimentary` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | ends a complimentary plan now (E17), JSON body `{reason, expectedVersion}`; `Idempotency-Key` required; audited (BILL-06) |
| PlatformBillingConsoleController | POST | `/api/v1/platform/billing/payments/{id}/refund` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | a platform-initiated refund bounded by what is left to refund (concurrency safe), reason required, second confirmation above the threshold, `Idempotency-Key` required, throttled 10 / 10 min per admin (BILL-06) |
| PlatformBillingConsoleController | POST | `/api/v1/platform/billing/payments/{id}/release` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | the audited release of a payment held in flight (flagged, or pending for 24 hours); no provider call; `Idempotency-Key` required (BILL-06) |
| PlatformBillingDocumentsController | GET | `/api/v1/platform/billing/documents` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | the documents of every tenant (filters `tenant`, `type`, `number`, `from`, `to`; member identity subject to the redaction overlay) (BILL-05) |
| PlatformBillingDocumentsController | GET | `/api/v1/platform/billing/documents/{id}` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | one document of any tenant as JSON (BILL-05) |
| PlatformBillingDocumentsController | GET | `/api/v1/platform/billing/documents/{id}/pdf` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | the PDF of any tenant's document (same headers as the member route) (BILL-05) |
| PlatformBillingDocumentsController | POST | `/api/v1/platform/billing/documents/{id}/resend` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | queues the e-mail again (`202`, throttled per admin 30 / 10 min) (BILL-05) |
| PlatformBillingDocumentsController | POST | `/api/v1/platform/billing/tenants/{slug}/personal-data-redaction` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | records the irreversible personal-data redaction overlay of one tenant (`Idempotency-Key`, reason, audited `PERSONAL_DATA_REDACTED`, throttled per admin, JSON only; stored rows never change) (BILL-05) |
| PlatformBillingCredentialController | GET | `/api/v1/platform/billing/credentials` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads the status of both Paystack environments: configured, last 4, status, timestamps; never a key (BILL-01) |
| PlatformBillingCredentialController | PUT | `/api/v1/platform/billing/credentials/{environment}` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | writes the platform Paystack keys of one environment (WRITE-ONLY, encrypted, audited, optimistic lock, throttled per admin, JSON only) (BILL-01) |
| PlatformBillingCredentialController | POST | `/api/v1/platform/billing/credentials/{environment}/verify` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | calls Paystack with the stored key (throttled per admin 5 / 10 min); sets VERIFIED or FAILED (BILL-01) |
| PlatformBillingOpsController | GET | `/api/v1/platform/billing/audit` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads the billing audit (actor e-mails, before / after of changed fields; never a secret) (BILL-01b) |
| PlatformBillingOpsController | GET | `/api/v1/platform/tenants/{slug}/billing-audit` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads the billing audit of one tenant (BILL-01b) |
| PlatformBillingOpsController | GET | `/api/v1/platform/billing/webhook-events` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads the webhook event health, never a payload body (BILL-01b) |
| PlatformBillingOpsController | POST | `/api/v1/platform/billing/webhook-events/{id}/retry` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | re-queues a FAILED event (audited, throttled per admin) (BILL-01b) |
| PlatformBillingOpsController | GET | `/api/v1/platform/billing/card-setup` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads the platform-wide card-step stop (paused, since, resumedAt) (BILL-02) |
| PlatformBillingOpsController | POST | `/api/v1/platform/billing/card-setup/resume` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | resumes the card step after the platform stop; reason required, audited `CARD_SETUP_RESUMED`, throttled per admin (BILL-02) |
| PlatformBillingOpsController | GET | `/api/v1/platform/billing/reconciliation/findings` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads reconciliation findings (BILL-01b) |
| PlatformBillingOpsController | POST | `/api/v1/platform/billing/reconciliation/findings/{id}/resolve` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | resolves a finding with a reason (audited, throttled per admin, JSON only) (BILL-01b) |
| PlatformBillingOpsController | GET | `/api/v1/platform/billing/reconciliation/runs` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads the reconciliation runs and the open finding count (BILL-01b) |
| PlatformBillingOpsController | POST | `/api/v1/platform/billing/reconciliation/run` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | starts a manual reconciliation run (202, throttled 2 / 10 min per admin, JSON only) (BILL-01b) |
| PlatformBillingReportsController | GET | `/api/v1/platform/billing/reports/summary` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | platform-wide billing aggregates from the ledger and the subscription history (no member PII, no slug); validated filters, `400` field map; `no-store` (BILL-07) |
| PlatformBillingReportsController | GET | `/api/v1/platform/billing/reports/timeseries` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | one metric in UTC buckets, zero-filled, bounded point count; `no-store` (BILL-07) |
| PlatformBillingReportsController | GET | `/api/v1/platform/billing/reports/export.csv` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | CSV of the payments and completed refunds of a range (tenant slug and plan code only, formula-injection-safe cells, `no-store`, `nosniff`, streamed) (BILL-07) |
| PlatformBillingSettingsController | GET | `/api/v1/platform/billing/settings` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads the platform billing settings, credential status, number previews and health (BILL-01) |
| PlatformBillingSettingsController | PUT | `/api/v1/platform/billing/settings` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates the platform billing settings for every tenant (audited, optimistic lock, throttled per admin, JSON only) (BILL-01) |
| PlatformBillingSettingsController | POST | `/api/v1/platform/billing/settings/number-preview` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | previews unsaved invoice / receipt / credit-note number formats; no state change, no counter consumed (JSON only) (BILL-01) |
| PlatformBillingSettingsController | GET | `/api/v1/platform/billing/settings/audit` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads the settings audit (admin e-mails; never a key) (BILL-01) |
| PlatformPlanController | GET | `/api/v1/platform/plans` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads master plan data and tenant counts (PLAN-01) |
| PlatformPlanController | POST | `/api/v1/platform/plans` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates master plan data (audited; JSON only) |
| PlatformPlanController | PUT | `/api/v1/platform/plans/{id}` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates master plan data (audited, optimistic lock; JSON only) |
| PlatformPlanController | PUT | `/api/v1/platform/plans/matrix` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates the entitlements of every tenant on the changed plans (audited, one transaction; JSON only) |
| PlatformPlanController | GET | `/api/v1/platform/plans/audit` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads the plan audit log (admin e-mails) |
| PlatformTenantDomainController | GET | `/api/v1/platform/tenants/{slug}/custom-domain` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | reads tenant data (DOMAIN-02) |
| PlatformTenantDomainController | POST | `/api/v1/platform/tenants/{slug}/custom-domain/verify` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates (re-verification) |
| PlatformTenantDomainController | DELETE | `/api/v1/platform/tenants/{slug}/custom-domain` | SUPER_ADMIN | `hasRole('SUPER_ADMIN')` (class) | mutates (removal) |
| TenantOnboardingController | POST | `/api/v1/platform/onboarding/signup` | permitAll (explicit) | - | mutates |
| TenantOnboardingController | POST | `/api/v1/platform/onboarding/verify` | permitAll (explicit) | - | mutates |
| TenantOnboardingController | GET | `/api/v1/platform/onboarding/status` | permitAll (explicit) | - | reads tenant data |
| TenantOnboardingController | GET | `/api/v1/platform/onboarding/plans` | permitAll (explicit GET, + HEAD) | - | public plan list (PLAN-01): public active plans in the public shape only, no tenant, no cookie, never versions, admins or tenant counts; rate limited per IP |
| TenantOnboardingController | GET | `/api/v1/platform/onboarding/slug-availability` | permitAll (explicit GET, + HEAD) | - | SLUG-01: whether a store address is free; answers only {slug, available, reason}, never a tenant id or status; per-IP rate limited, `Cache-Control: no-store` |
| TenantOnboardingController | POST | `/api/v1/platform/onboarding/resend` | permitAll (explicit) | - | mutates |
| TenantOnboardingController | POST | `/api/v1/platform/onboarding/find-store` | permitAll (explicit) | - | non-enumerating lookup (API-RD-04): identical 202 for every input, mails only the owner of an ACTIVE store; rate limited per IP and per typed name |
| TenantOnboardingController | POST | `/api/v1/platform/onboarding/resume` | permitAll (explicit) | - | mutates (SIGNUP-RESUME-01): only with the correct e-mailed code (shared 5-attempt lock with verify); verify-ip / verify-email limits |
| TenantOnboardingController | POST | `/api/v1/platform/onboarding/abandon` | permitAll (explicit) | - | mutates (SIGNUP-RESUME-01): deletes an unfinished signup only with one proof (signup token, card-setup token or the code), never by e-mail alone; verify-ip / verify-email limits |
| OnboardingCardController | POST | `/api/v1/platform/onboarding/card/initialize` | permitAll (explicit, exact path, POST only) | - | BILL-02 card step: starts the hosted checkout of the verification hold; authenticated by the single-use `X-Card-Setup-Token` header (SHA-256 at rest, constant-time compare, never in a query string), bound to the signup; rate limited per IP and per token, per-e-mail daily cap, `CARD_SETUP_PAUSED`; `Cache-Control: no-store` |
| OnboardingCardController | GET | `/api/v1/platform/onboarding/card/callback-verify` | permitAll (explicit, exact path, GET only) | - | BILL-02 card step: verifies the checkout reference with Paystack, stores the encrypted authorization, refunds the hold, queues provisioning; idempotent for 15 minutes; same token header and one 404 body for every unknown token; `Cache-Control: no-store` |

Rows with `@PreAuthorize` `-` and a non-public matcher (any signed-in tenant user, decided in SEC-03b): `AuthController` `GET /auth/me`, `TaxController` `GET /tax` (tax calculation for a subtotal and coupon) and `GET /tax/all` (rate list). **Tax policy:** the storefront frontend calls neither (checkout totals come from `POST /cart/preview`), but rates are not secret (every checkout total shows them), the calculation is the same one a customer already triggers through checkout, and an API client may rely on it, so the routes stay open to signed-in users while the rate administration (`add-tax`, `update`, `{taxId}`, `delete`) is `ADMIN`. Revisit if rates ever become confidential.

## 3b. Plans and subscription (PLAN-03 contract)

PLAN-01 implemented the platform plan routes, the tenant plan action and the public list; PLAN-02 implemented
`GET /api/v1/admin/subscription` (`SubscriptionController`). All their rows are in section 3 (pinned by
`AuthorizationMatrixStructureTest`); contract [plans.md](plans.md).

PLAN-02 plan gates change no role: every gated route keeps its matcher and `@PreAuthorize` row above. The gated handlers
carry the registry marker `@RequiresFeature` (no enforcement of its own; the check runs in the service after
authorization), pinned by `PlanGateRegistryTest`.

Same actor rules as the rest of the platform: tenant tokens of any role on `/platform/**` are `401`, anonymous `401`. The
public allow-list of section 2 has `GET /api/v1/platform/onboarding/plans` (exact path, GET and HEAD; PLAN-01). **New status 402**
(PLAN-02): on gated tenant routes, after 401 and 403 (a role or permission failure, including the service-level
front-desk permission checks, is always reported as 403, never as a 402 that reveals the plan); the gate runs in the
service after authorization, not in an interceptor before `@PreAuthorize`; see [plans.md](plans.md#144-precedence) and [errors.md](errors.md#plans-and-subscription-plan-03).

## 3c. Subscription billing (BILL-00 contract)

Contract only ([billing.md](billing.md)); the controllers are built by BILL-01..BILL-07 and each ticket ADDS its rows to the reflection-pinned table of section 3 (`AuthorizationMatrixStructureTest`) in the same PR. Until then these rows are intentionally NOT in section 3 (that table must equal the real controllers row for row). **Each BILL ticket expands the grouped rows below into EXACT rows of section 3 (one per controller method, pinned by `AuthorizationMatrixStructureTest`) in the PR that builds the controller, so no route is forgotten.** Actor rules are those of section 1; billing endpoints are never plan-gated (no 402) and answer while the tenant is read-only.

| Route | Matcher | Roles | Notes |
|---|---|---|---|
| **IMPLEMENTED by BILL-03, exact rows in section 3:** `GET /api/v1/admin/billing/summary` (ADMIN full view, FRONT_DESK banner subset), `GET .../card`, `POST .../card/initialize`, `POST .../card/verify`, `POST .../changes/preview`, `POST .../changes`, `POST .../cancel`, `POST .../reactivate`; BILL-04 added `POST .../retry-payment` and `POST .../subscribe`; PLAN-07a added `POST .../first-payment` | authenticated | summary `hasAnyRole('ADMIN','FRONT_DESK')`, the rest `hasRole('ADMIN')` | FRONT_DESK and CUSTOMER `403` (403 before every 409); ids of another tenant `404` |
| `GET .../payments`, `GET .../payments/{id}`, `GET .../documents`, `GET .../documents/{id}`, `GET .../documents/{id}/pdf`, `POST .../documents/{id}/resend` (BILL-05; built, exact rows in section 3) | authenticated | `hasRole('ADMIN')` | FRONT_DESK and CUSTOMER `403`; ids of another tenant `404` |
| **IMPLEMENTED by BILL-01b, exact rows in section 3:** `GET .../audit`, `GET /api/v1/platform/tenants/{slug}/billing-audit`, `GET .../webhook-events`, `POST .../webhook-events/{id}/retry`, `GET .../reconciliation/findings`, `POST .../findings/{id}/resolve`, `GET .../reconciliation/runs`, `POST .../reconciliation/run`, and the receiver below | `/api/v1/platform/**` `hasRole('SUPER_ADMIN')` | `hasRole('SUPER_ADMIN')` | tenant tokens `401`, non-SUPER_ADMIN `403` |
| **IMPLEMENTED by BILL-01, exact rows in section 3:** `GET` / `PUT /api/v1/platform/billing/settings`, `POST .../settings/number-preview`, `GET .../settings/audit`, `GET .../credentials`, `PUT .../credentials/{environment}`, `POST .../credentials/{environment}/verify` | `/api/v1/platform/**` `hasRole('SUPER_ADMIN')` | `hasRole('SUPER_ADMIN')` | tenant tokens `401`, non-SUPER_ADMIN `403` |
| **IMPLEMENTED by BILL-05, exact rows in section 3:** `GET /api/v1/admin/billing/payments`, `.../payments/{id}`, `.../documents`, `.../documents/{id}`, `.../documents/{id}/pdf`, `POST .../documents/{id}/resend`; `GET /api/v1/platform/billing/documents`, `.../documents/{id}`, `.../documents/{id}/pdf`, `POST .../documents/{id}/resend`, `POST /api/v1/platform/billing/tenants/{slug}/personal-data-redaction` | member: authenticated; platform: `/api/v1/platform/**` `hasRole('SUPER_ADMIN')` | member `hasRole('ADMIN')` (FRONT_DESK and CUSTOMER `403`, foreign ids `404`); platform `hasRole('SUPER_ADMIN')` | per-tenant resend throttle (5 / hour), per-admin throttles, redaction needs `Idempotency-Key` |
| **IMPLEMENTED by BILL-06, exact rows in section 3:** `GET /api/v1/platform/billing/subscriptions`, `.../subscriptions/{slug}`, `POST .../actions`, `POST` / `DELETE .../complimentary`, `.../history`, `POST /payments/{id}/refund`, `POST /payments/{id}/release`; reports: see the BILL-07 row | `/api/v1/platform/**` `hasRole('SUPER_ADMIN')` | `hasRole('SUPER_ADMIN')` | writes JSON only behind the platform Origin guard; per-admin throttles |
| `POST /api/v1/platform/billing/webhooks/paystack/{environment}` | **`permitAll`, exact path, POST only, placed BEFORE the `/api/v1/platform/**` rule** (IMPLEMENTED by BILL-01b, exact row in section 3) | none; HMAC-SHA512 signature | no tenant resolution, no cookies, no CORS; other methods fall to the SUPER_ADMIN rule (`401`) |
| **IMPLEMENTED by BILL-07, exact rows in section 3:** `GET /api/v1/platform/billing/reports/summary`, `.../reports/timeseries`, `.../reports/export.csv` | `/api/v1/platform/**` `hasRole('SUPER_ADMIN')` | `hasRole('SUPER_ADMIN')` | read-only, no throttle; tenant tokens `401`, non-SUPER_ADMIN `403` |
| **IMPLEMENTED by BILL-02, exact rows in section 3:** `POST /api/v1/platform/onboarding/card/initialize`, `GET .../card/callback-verify`; and `GET /api/v1/platform/billing/card-setup`, `POST .../card-setup/resume` (SUPER_ADMIN) | `permitAll` (exact paths) | none; header `X-Card-Setup-Token` | public like the rest of onboarding; token bound to the signup |
| `/api/v1/dev/billing/**` | `denyAll` unless `tenant.dev-endpoints.enabled` | | controller bean conditional on it; absent under `prod` (test) |

## 4. SEC-03b hardening

* Public catalog reads (`/product/{featured,listing,search}`) now return `PublicProductListing`: no `stockQuantity`, `isActive`, `isEnlisted` (availability is `isOutOfStock`). The ADMIN/FRONT_DESK listings keep the full `ProductListing`.
* Public catalog sort is allow-listed (`id`, `name`, `createdAt`, `price.amount`; anything else is `400 INVALID_SORT`) and public search matches the product name only (not the SKU). ADMIN/FRONT_DESK search and sort are unchanged.
* Cache deploy note: the public listing/featured caches were renamed to `publicCustomerProductListings` / `publicFeaturedProducts`. Entries written by older builds under `customerProductListings` / `featuredProducts` are never read and simply expire (rollback to the old build is safe; it reads its own old names). A cached value that is not a `PublicProductListing` is treated as a miss and evicted.
* Swagger/api-docs off in prod; `/actuator/prometheus` token-protected; other actuator paths denied; HEAD follows GET (see section 2).

## 5. Fixed in SEC-03

* `DELETE /api/v1/category/delete/{id}`: no `@PreAuthorize`, permitAll matcher: **anonymous deletion of tenant categories**. Now ADMIN at both levels.
* `/api/v1/category/**` and `/api/v1/product/**` were permitAll for every method; now only the storefront GETs are.
* `AccountingController` (`/api/v1/admin/accounting/**`, income statement, balance sheet, cash flow, journals): no role check at all, **any signed-in CUSTOMER could read the ledger**. Now class-level `hasRole('ADMIN')`.
* `/api/v1/auth/**`, `/api/v1/webhook/**`, `/api/v1/platform/{auth,onboarding}/**`, swagger were permitAll for every method and unknown sub-paths; now method-specific.
* `/api/v1/dev/**` was permitAll in every profile (controller bean only in dev); now `denyAll` unless the dev flag is on.
* Platform controllers carry `@PreAuthorize("hasRole('SUPER_ADMIN')")` in addition to the matcher.

## 6. Residual risks / follow-ups

* `GET /api/v1/tax` and `/tax/all` are readable by any signed-in tenant user (decision above).
* STOMP (fixed in SEC-03c, see 2a): sessions are tenant-bound, anonymous and foreign-tenant CONNECTs are refused, SUBSCRIBE/SEND are default-deny. Remaining: a tenant suspended or a user disabled AFTER a session connected keeps that session until it closes or its token expires (SUBSCRIBE is refused after expiry; already-open subscriptions keep receiving until the socket closes). A refresh token is also accepted as the CONNECT bearer (no token-type claim). Both are follow-up SEC-03e. The refusal reason in the `ERROR` frame is best-effort (see 2a). The frontend does not use STOMP yet.
* The prometheus scrape token is a shared secret in an env var; rotate it by changing the env var and the Prometheus credentials together. In `docker-compose.yml` Prometheus reads it from the untracked file `./prometheus-scrape-token`.
* `GET /product/{slug}` is read only since VIEW-01 (it used to count every non-admin GET). Views are counted by the browser beacon `POST /product/{slug}/view` ([catalog-public-lookup-and-views.md](catalog-public-lookup-and-views.md)): the one public product mutation, anonymous by design, bounded by a per-client token bucket (across tenants), a 30 minute per tenant+product+client dedupe in a bounded in-memory store, a bot/prefetch/HEAD policy, and the tenant from the request origin (a tenant can never raise another tenant's counter). Residual: a botnet with many addresses can add one view per address, product and 30 minutes; per-instance state. `HEAD` never counts and the beacon is not recorded as a site visit. A scraper misconfigured with a wrong prometheus token produces a 401 per scrape (no ERROR log from the app).

## API-RD-11 / API-RD-12 (team, tax, accounting)

No route, verb or role changed. New behaviour sits behind the same `ADMIN` rules, covered by
`TeamTaxAccountingIntegrationTest` (anonymous 401, CUSTOMER / FRONT_DESK 403, foreign tenant isolated):
`PUT /admin/front-desk/template`, `PUT /admin/front-desk/users/{id}/permissions` and `PUT /tax/update/{id}` honour
`If-Match` ([team-staff.md](team-staff.md), [tax.md](tax.md)); `POST /admin/bookkeeping/manual-entry` honours
`Idempotency-Key` with the key scoped to tenant + admin ([accounting.md](accounting.md)); the staff password policy
([team-staff.md](team-staff.md)) now applies to the staff credentials an ADMIN sets. A FRONT_DESK user still cannot read or
change permissions, taxes or the ledger.

## API-RD-02 / API-RD-06 / API-RD-09 (contract docs)

No route, verb or role changed (docs and tests only). Where each admin row of section 3 is now documented, with request /
response shapes, error codes and a contract test (`*DocContractTest`):

| Area (rows of section 3) | Contract |
|---|---|
| `AdminFrontDeskManagementController` (template, users, assign, permissions) | [team-staff.md](team-staff.md) (request bodies added) |
| `TaxController` | [tax.md](tax.md) (request body and calculation response added) |
| `AdminMetricController` (all 11 rows, incl. `/customers/{userId}`, `/customers/{userId}/orders`, `/coupons`, `/low-stock-products`, `/top-customers`) | [metrics.md](metrics.md) |
| `NotificationController` (`ADMIN`, `FRONT_DESK`, personal inbox) | [notifications.md](notifications.md) |
| `FeatureFlagController` | [feature-flags.md](feature-flags.md) |
| `AuthController` `GET /auth/me` (role + effective permissions of `ADMIN` / `FRONT_DESK`) and the permission to route table | [auth-me.md](auth-me.md) |
| product sale vs store-wide sale, coupons and manual discounts | [discount-stacking.md](discount-stacking.md) |
| `AuthController` sign-in for `ADMIN` and `FRONT_DESK` (one login; role and permissions in the answer; no role widened) | [staff-login.md](staff-login.md) |

Still without a dedicated contract doc (rows of section 3, not touched here): the inventory admin area
(`InventoryManagementController`, `StorageLocationController`, `StockTransferController`, `StockConversionController`,
`ProductFamilyController`, `SalesReportController`), `PaymentSettingsController` (partly in checkout.md), the coupon admin
CRUD (`CouponController`, in checkout.md / `DISCOUNTS_FRONTEND_INTEGRATION.md`), the authenticated customer cart / delivery
rows (checkout.md), and the platform / onboarding rows (their own docs). Since PERM-BE (product decision 2026-11-23) all eight front-desk
permissions are enforced, including `PRODUCT_VIEW_ADMIN_CATALOG` and `PRODUCT_VIEW_STOCK_SUMMARY` ([auth-me.md](auth-me.md)).
