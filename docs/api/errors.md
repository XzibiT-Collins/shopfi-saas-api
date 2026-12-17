# Error responses and error logs (SEC-01d)

Every error answer uses the standard envelope `{"description": <text>, "data": <object|null>}`. Clients branch on the
HTTP status and, where documented, on `data.code`; `description` is display text only.

**Rule:** no response body carries the text of a framework, driver, JDK or library exception (it can quote database
row values such as Postgres `Key (email)=(..) already exists`, a JDBC URL, credentials or the request itself).
Those cases answer the fixed descriptions below. Messages of our own exception types are deliberate, author-written
business messages and are kept. Status codes and `data.code`s did not change.

## Fixed descriptions

| Status | Thrown | `description` (exact) | Before SEC-01d |
|---|---|---|---|
| 500 | `TransactionSystemException` (not transient) | `Transaction failed` | the root cause's message |
| 500 | `AccountingException` (ledger could not record the operation; the transaction rolled back, nothing saved) | `The operation could not be recorded in the ledger and was not saved. Nothing was changed; try again or contact support.` with `data.code` `ACCOUNTING_ERROR` | HTTP 200 with an empty body (API-RD-13a) |
| 500 | anything unhandled | `Unexpected error occurred` | unchanged |
| 500 | `InputOutputException` | `File processing failed` | its message |
| 500 | `ServiceCommunicationException` | `Interservice communication failed` | unchanged |
| 409 | `DataIntegrityViolationException` | `A constraint violation occurred` | unchanged (now also logged, see below). Product create: a family-code / base-SKU clash is retried once and then answers `FAMILY_CODE_UNAVAILABLE` instead (ORD-02c, [catalog.md](catalog.md)). Product create / update: a clash on the barcode index answers `BARCODE_IN_USE` instead (BARCODE-01, [catalog.md](catalog.md#barcodes-barcode-01)). Category create / update: a clash on the case-insensitive name index answers `CATEGORY_NAME_TAKEN` instead (MEDIA-01, [catalog.md](catalog.md#categories-media-01)) |
| 405 | `UnsupportedOperationException` | `Operation not supported` | its message |
| 405 | `HttpRequestMethodNotSupportedException` | `Request method not supported` | Spring's message (echoed the method) |
| 404 | `NoResourceFoundException` | `Resource not found` | Spring's message (echoed the path) |
| 400 | `IllegalArgumentException` from a library / the JDK, or with a cause | `Invalid request` | its message |
| 400 | `MissingRequestCookieException` | `Missing required cookie: <name>.` | Spring's message |
| 400 | `MissingServletRequestPartException` | `Missing required part: <name>.` | Spring's message |
| 400 | `BindException`, field with a conversion failure | `data.<field>` = `Invalid value` | the conversion message (quoted the value and Java types) |
| 401 | `ExpiredJwtException` | `Token has expired` | jjwt's message (expiry and server clock) |
| 401 | security entry point (any `AuthenticationException`) | `Full authentication is required to access this resource` | the exception's message |
| 403 | `AuthorizationDeniedException` | `Access Denied` | its message (Spring's own was already `Access Denied`) |
| any | Spring Boot `/error` (filter errors, `sendError`) | Boot's default body without `message`, `errors`, `exception`, `trace` | same (now pinned, see below). The container's `/error` dispatch is permitted for every caller (SEC-01f), so the original status reaches the client: a filter exception is `500`, no tenant `400`, unknown tenant `404`, suspended tenant `423`. Before, all of them were rewritten to `401` by the anonymous `/error` dispatch. |

## Walk-in cancel / refund codes (API-RD-03 AC3)

`POST /api/v1/admin/walk-in/orders/{orderNumber}/cancel|refund` answer with `ApiCodeException` bodies
(`{"description", "data": {"code", ...}}`): `400 IDEMPOTENCY_KEY_REQUIRED` / `IDEMPOTENCY_KEY_INVALID`,
`409 IDEMPOTENCY_KEY_REUSED`, `409 WALK_IN_ORDER_NOT_CANCELLABLE` / `WALK_IN_ORDER_NOT_REFUNDABLE` (with
`data.currentStatus`), `409 INSUFFICIENT_CASH`, `409 WALK_IN_STOCK_NOT_RESTORABLE`, and the existing `500 ACCOUNTING_ERROR`.
Plain `400` (bad or extra body property), `403` (not ADMIN) and `404` (unknown order, or another tenant's) carry no code.
Full table and semantics: [walk-in.md](walk-in.md#cancel-and-refund-api-rd-03-ac3). The reason text typed by the admin
is stored in the audit table and never appears in logs or error bodies.

## Plans and subscription (PLAN-03)

The 404 / 409 / 400 plan codes below are implemented by PLAN-01 (platform plan API and tenant plan action); the two 402 codes are PLAN-02. Full rules, examples and precedence in [plans.md](plans.md#14-402-payment-required).
All are `ApiCodeException` bodies `{"description", "data": {"code", ...}}`.

| Status | `data.code` | Extra `data` keys | When |
|---|---|---|---|
| 402 | `PLAN_UPGRADE_REQUIRED` | `feature`, `reason` (`NOT_IN_PLAN` \| `SUBSCRIPTION_INACTIVE`), `requiredPlans` (plan codes) | a tenant route needs a feature its plan lacks, or a gated write / limit-checked create while the trial has ended or the subscription is `CANCELED` |
| 402 | `PLAN_LIMIT_REACHED` | `feature`, `limit`, `used`, `requiredPlans` | any write that moves a row into a counted set (product create, coupon create or activation, front-desk user create / re-activation / assign, storage location create) at the plan's limit |
| 409 | `PLAN_VERSION_CONFLICT` | `conflicts[]` = `{planId, expectedVersion, currentVersion}` | a platform plan write (PUT, matrix) carried a stale `version`; nothing was written. Plan writes never use the generic `503 TRY_AGAIN` optimistic-lock answer |
| 409 | `PLAN_CODE_TAKEN` | | plan create with an existing code |
| 404 | `PLAN_NOT_FOUND` | | unknown plan id |
| 400 | `PLAN_INACTIVE` | | assigning an inactive plan to a tenant without `allowInactive: true` |
| 400 | `TRIAL_NOT_STARTED` | | `trialEndsAt` sent for a tenant whose trial has not started (not provisioned yet, `trialEndsAt` null) |
| 400 | `SUBSCRIPTION_NOT_STARTED` | | `subscriptionStatus` sent on the plan bridge for a tenant that is not provisioned yet (PLAN-08d) |
| 400 | `SIGNUP_PLAN_UNAVAILABLE` | | PLAN-08h: `POST /platform/onboarding/signup` named a `plan` the sign-up does not offer (unknown, inactive, not public and not the default sign-up plan, malformed or blank); one answer for every case, nothing is created ([onboarding.md](onboarding.md) section 3) |
| 400 | `SIGNUP_INTERVAL_INVALID` | | PLAN-08h: the signup's `interval` is not `MONTHLY` or `ANNUAL` (case-insensitive); nothing is created |

## Onboarding: resume and start over (SIGNUP-RESUME-01)

`ApiCodeException` bodies of the public onboarding endpoints ([onboarding.md](onboarding.md) sections 3, 3c, 3d). The verify codes
`OTP_LOCKED` (429) and `ONBOARDING_BUSY` (429) also answer `POST /resume`, and `OTP_LOCKED` answers `POST /abandon` with an `otp` proof.

| Status | `data.code` | Extra `data` keys | When |
|---|---|---|---|
| 409 | `SIGNUP_EMAIL_REGISTERED` | | `POST /signup`: the e-mail belongs to a shop past the code and card steps (provisioning queued or running, active, failed, suspended). The UI offers log in / reset password. An e-mail with an UNFINISHED signup is not an error: `200` with `phase: "RESUME_REQUIRED"` |
| 409 | `SIGNUP_SLUG_TAKEN` | | `POST /signup` or `POST /resume`: the slug belongs to another tenant. On `/resume` the code is correct, nothing changes and the code stays usable |
| 409 | `SIGNUP_PROVISIONING_STARTED` | | `POST /abandon` with a valid proof for a signup whose provisioning started; nothing is deleted |

402 is new in this API. Precedence on a tenant route: tenant resolution (400 / 404 / 423 suspended) -> 401 -> 403
(including the service-level front-desk permission checks) -> 400 body parsing / bean validation (`@Valid` runs at
argument binding) -> 402 plan gate -> the service's own business checks (which may also answer 400 / 409). Every 403
precedes every 402. The plan gate, the body-dependent gates (`THEME_ADVANCED`, `LOGIN_OTP` off -> on,
`PRODUCT_FAMILIES` fields) and the limit checks all run in the service after authorization
([plans.md](plans.md#144-precedence)). Finishing work on existing orders (walk-in cancel / refund) and returns and refunds
(core for every plan) are never a 402.
The admin frontend opens one upgrade modal for any 402 and never shows it as a generic error.

## Subscription billing (BILL-00)

Contract only (docs `billing.md`); implemented by BILL-01..BILL-07. All are `ApiCodeException` bodies `{"description", "data": {"code", ...}}`. **No billing endpoint ever answers `402`** (402 stays the plan gate, [plans.md](plans.md) section 14) and no billing endpoint is blocked by read-only mode. Check order: tenant resolution (400 / 404 / **423**) -> 401 -> 403 -> 400 (body, validation, `Idempotency-Key`) -> 404 (own-tenant object) -> 409 (state, version, idempotency) -> the charge ([billing.md](billing.md) section 17.1).

| Status | `data.code` | Extra `data` keys | When |
|---|---|---|---|
| 400 | `CARD_AUTH_FAILED` | `retryAllowed`, `reason` | the card authorization was declined, abandoned, not reusable, not a card, wrong amount or e-mail |
| 400 | `PREVIEW_TOKEN_INVALID` | | the plan-change preview token is missing, tampered, expired or another tenant's |
| 400 | `IDEMPOTENCY_KEY_REQUIRED` / `IDEMPOTENCY_KEY_INVALID` | | money POST without / with a malformed `Idempotency-Key` (existing codes, now also on billing) |
| 409 | `BILLING_NOT_CONFIGURED` | | billing disabled or no verified credentials for an action that needs Paystack |
| 409 | `CARD_REQUIRED`, `PAYMENT_PENDING`, `PAYMENT_FAILED` | `paymentId?`, `reason?`, `payment?` | no card on file; a charge is already in flight (`reason PAYMENT_UNDER_REVIEW` when it is flagged: a client must not poll for it, the platform resolves it; PLAN-08f: also `PUT /platform/tenants/{slug}/plan` moving a free store onto a paid plan while the member is paying, billing.md 7.13.7); a plan-change / subscribe charge was declined (nothing changed) |
| 409 | `PAYMENT_NOT_RELEASABLE` | `reason` | the console release of a payment that is not in flight (`NOT_IN_FLIGHT`), is a card hold (`CARD_VERIFY`) or is younger than 24 hours and not flagged (`TOO_RECENT`) |
| 409 | `CHANGE_NOT_ALLOWED` | `reason` | plan change refused by the subscription state (`NOT_ACTIVE`, `PAYMENT_OVERDUE`, `ENDED`, `COMPLIMENTARY`, `MANUAL_MODE`, `PLAN_NOT_PURCHASABLE`, `UPGRADE_WITH_INTERVAL_CHANGE`, `TRIAL_ENDED`, `NOTHING_DUE`) |
| 409 | `PRICE_CHANGED`, `PENDING_CHANGE_CONFLICT` | `reason`, `newPricePesewas?`, `chargeNowPesewas?` | the preview is stale; a concurrent write won the one-pending-change slot |
| 409 | `USE_SUBSCRIBE`, `ALREADY_SUBSCRIBED` | | reactivate after the subscription ended; subscribe while a live one exists |
| 409 | `REFUND_EXCEEDS_REMAINING`, `REFUND_NOT_ALLOWED` | `remainingPesewas`; `reason` | platform refund above the remaining amount or not allowed |
| 409 | `SUBSCRIPTION_VERSION_CONFLICT`, `BILLING_SETTINGS_VERSION_CONFLICT`, `CREDENTIALS_VERSION_CONFLICT` | `expectedVersion`, `currentVersion` | stale optimistic-lock `version` (never the generic `503 TRY_AGAIN`) |
| 409 | `BILLING_MANAGED` | | the PLAN-01 status bridge on a tenant billed through Paystack |
| 409 | `CREDENTIALS_NOT_CONFIGURED`, `ACTION_NOT_ALLOWED`, `NOT_COMPLIMENTARY`, `IDEMPOTENCY_KEY_REUSED`, `RECONCILIATION_IN_PROGRESS`, `FINDING_ALREADY_RESOLVED`, `WEBHOOK_EVENT_NOT_RETRYABLE`, `DEV_BILLING_REFUSED` | `action`, `lifecycleStatus`, `accessState` (for `ACTION_NOT_ALLOWED`) | platform console conflicts |
| 503 | `PROVIDER_UNAVAILABLE` | | Paystack unreachable or the circuit is open BEFORE anything was sent (an unknown outcome of a charge already sent is `202`, never 503); also a returned checkout URL that is not on `checkout.paystack.com` |
| 503 | `CARD_SETUP_PAUSED` | | the public card step is stopped platform-wide by the velocity threshold (billing.md 5.8) |
| 503 | `REPORT_TIMEOUT` | | a SUPER_ADMIN billing report ran past its statement timeout (billing.md 14.5; JSON on every report route; the CSV answers it only while nothing of the file was sent, a timeout after that aborts the `200` download) |

Field validation (`400`, `Validation failed` with a field map, no `data.code`) includes, on the platform refund, `cancelSubscription` for a FLAGGED payment that is not `SUCCESS` (BILL-07c: its refund never moves the subscription; refused before the `Idempotency-Key` is taken and before any Paystack call, [billing.md](billing.md) 7.10, 11.6.1).

Webhook receiver (`POST /api/v1/platform/billing/webhooks/paystack/{environment}`): `401 Invalid signature` (only a counter is incremented), `404 Not found` (an environment segment other than `test` / `live`; an environment with no stored keys answers the same `401` as a wrong signature), `413 Payload too large` (> 64 KiB), `400 Invalid payload`; a business outcome is never a 5xx ([billing.md](billing.md) section 12.3). Provider text, authorization codes, secrets and webhook bodies are never part of any error body or log (the `Paystack` section above applies to the platform client as well).

## Store locked until its first payment (PLAN-07a)

A store created without a free trial is `AWAITING_PAYMENT` with access `LOCKED` until its first payment succeeds or the platform admin opens it ([billing.md](billing.md) section 7.13). Whatever the billing mode (PLAN-08c: billing on or off, our keys verified or not), every tenant request of a member of staff (ADMIN or FRONT_DESK) is answered with ONE body, except `/api/v1/admin/billing/**`, `GET /api/v1/admin/subscription`, `/api/v1/auth/**` and the anonymous storefront reads:

| Status | `data.code` | Extra `data` keys | When |
|---|---|---|---|
| 402 | `FIRST_PAYMENT_REQUIRED` | | `{"description": "Complete your first payment to open your store.", "data": {"code": "FIRST_PAYMENT_REQUIRED"}}`. Precedence: tenant resolution (400 / 404 / 423) -> 401 -> the URL role rules of `SecurityConfig` (403) -> **this 402** -> the controller (method-level `@PreAuthorize` 403, plan gate `402 SUBSCRIPTION_INACTIVE` / `PLAN_*`, validation 400). Customers and anonymous callers never get it. A client maps it to the lock screen (its variant from the billing summary's `actions.lockReason`: `PAYMENT_REQUIRED`, `ACTIVATION_REQUIRED`, `PAYMENTS_UNAVAILABLE`), never to the plan-upgrade prompt |

## Kept: business messages (our own exception types)

`ApiCodeException` (with `data.code`), `BadRequestException`, `CouponRejectedException`, `ValidationException`,
`DuplicateResourceException`, `ResourceNotFoundException`, `ForbiddenException`, `UnauthorizedException`,
`InvalidJWTTokenException`, `InactiveAccountException`, `RateLimitExceededException`, `PaymentException` (its texts are
fixed since SEC-01d, see Paystack below), `PartialSuccessException`, `InvalidFileException`, `FileUploadException`,
the platform `IllegalTenantTransitionException` / `TenantProvisioningFailedException` / `TenantMigrationFailedException`
(slug only; the platform console matches the provisioning text), and the theme handler's own fixed texts.

`BadRequestException`, `DuplicateResourceException` and `ResourceNotFoundException` may carry an optional stable code
(API-RD-11a): then the body is `{"description": <same text as before>, "data": {"code": <CODE>}}`; without a code it
stays `data: null`. Team and tax routes use it ([team-staff.md](team-staff.md), [tax.md](tax.md)); status and
`description` of every case are unchanged.

Also kept: `IllegalArgumentException` thrown by our own code (top stack frame in `com.app`, no cause;
e.g. `Invalid or expired token`, `Malformed ETag`); bean-validation messages (`ConstraintViolationException`,
`HandlerMethodValidationException`, `BindException` validation errors: annotation texts); Spring Security's
`BadCredentialsException` / `DisabledException` (our constants or Spring's fixed `Bad credentials` /
`User is disabled`); `Missing required parameter: <name>.`; the existing fixed texts (sort, date format, body
missing or malformed, upload size, optimistic lock, `TRY_AGAIN`).

## Configuration (base `application.properties`, inherited by every profile)

```
logging.level.org.hibernate.engine.jdbc.spi.SqlExceptionHelper=OFF
server.error.include-message=never
server.error.include-binding-errors=never
server.error.include-stacktrace=never
server.error.include-exception=false
```

Hibernate's `SqlExceptionHelper` logs the driver's error text (Postgres `Detail: Key (email)=(..)`) at WARN/ERROR, so it
is off. No profile or test properties file may set these keys again, and there is no logback file
(`ErrorExposurePropertiesTest`). Do not set `LOGGING_LEVEL_ORG_HIBERNATE_ENGINE_JDBC_SPI_SQLEXCEPTIONHELPER` in a deployment.

## What our logs record for a database error

Only the SQLState and the violated constraint's name (`utils/DbErrorDetails`), both checked against strict character
sets, never the message or `Detail`:

- a 409 constraint violation: `WARN ... Constraint violation answered 409: SQLState 23505, constraint uc_users_email`;
- every ERROR stack trace written through `SafeStackTrace` (500 handlers, webhook settlement, scheduled jobs, ...):
  the database exception's line reads e.g.
  `org.hibernate.exception.ConstraintViolationException [SQLState 23505, constraint uc_users_email]`.

## Paystack

`PaystackGatewayServiceImpl` never logs a Paystack response body (it can carry the customer's e-mail, authorization /
access codes and card metadata). It logs the HTTP status, our order number and Paystack's top-level `status`,
`message` (e-mail addresses and digit runs of 4+ replaced by `[redacted]`, control characters flattened, max 160
chars), `type` and `code` (plain lower-case identifiers only). The `PaymentException` texts (answered to the client
and stored as the payment's failure reason) are fixed: `Invalid payment request`, `Payment request failed`,
`Payment initialization failed`, ... `NoPersonalDataInLogsTest` rejects a raw body (`getBody()`, `.body()`,
`getResponseBodyAsString()`, a `*body` variable) passed to a log call at INFO or above.

## Cache read failures are counted (FIX-A2)

A cache entry that cannot be read (Redis down, an entry of an old serialised shape) is treated as a miss and the request
still succeeds, with a WARN line. Every such failure also increments the Micrometer counter `app.cache.errors`
(Prometheus `app_cache_errors_total`, tags `cache` and `op` = `get|put|evict|clear`). `prometheus-alerts.yml` alerts
`CacheReadErrors` when any `op="get"` failure happened in the last 5 minutes for 5 minutes, and
`CacheWriteOrEvictErrors` for put/evict/clear failures (an evict or clear failure can serve stale data until the TTL).
