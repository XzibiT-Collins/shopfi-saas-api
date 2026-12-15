# Tenant Onboarding API (PROV-03)

Status: **v1, documents the behaviour of PROV-02 / PROV-02b as merged on `feature/PROV-02-onboarding-api`.** Source of truth for the public self-service signup flow used by the admin wizard (UI-06).

**PLAN-03 (2026-11-27, contract for PLAN-01/PLAN-02):** signup no longer records a plan. The `plan` field is deprecated and ignored (section 3); every new tenant gets the default sign-up plan with a trial (owner decision O1, [plans.md](plans.md) section 15), and the public plan list for the wizard and the pricing page is `GET /api/v1/platform/onboarding/plans` (section 3a, full contract in [plans.md](plans.md) section 12). Implemented by PLAN-01: `TenantSignupRequest` has no plan, status or trial field, a client `plan` of any value or type is ignored (201), and `GET /plans` is live. Clients should stop sending `plan` (PLAN-05 AC8).

**PLAN-08h (2026-12-04, owner request, reverses O1):** the member chooses the plan and the billing interval at signup. `POST /signup` takes an optional `plan` code and `interval` (section 3), validated against the plans the sign-up offers; without them the default sign-up plan, monthly, as before.

**SIGNUP-RESUME-01 (2026-12-04, owner request):** an e-mail with an **unfinished** signup (`PENDING`, never verified or verified and still in the card step) is no longer refused for 24 h. `POST /signup` answers `200` with `phase: "RESUME_REQUIRED"` and e-mails a fresh code; the wizard continues with `POST /resume` (section 3c: the code plus the details, which replace the stored ones only when the code is correct). "Start over" calls `POST /abandon` (section 3d) with a proof (the new `signupToken`, the card token or the code) and frees the e-mail and slug at once. A never verified signup holds its slug and e-mail for 60 min only. The old `409 Slug or owner email is already registered` is replaced by `409` with `data.code` `SIGNUP_EMAIL_REGISTERED` (the e-mail has a shop) or `SIGNUP_SLUG_TAKEN`.

| Artifact | Path |
|---|---|
| This document | `backend/docs/api/onboarding.md` |
| JSON Schema (draft 2020-12) for request and response bodies | `backend/docs/api/onboarding.schema.json` |
| Generated OpenAPI (springdoc) for the onboarding controller | `backend/docs/api/openapi-onboarding.json` |
| Contract test | `backend/src/test/java/com/app/contract/OnboardingContractTest.java` |

Every example below tagged `<!-- example: <name> <kind> <Schema> [status] -->` is extracted by the contract test, validated against `onboarding.schema.json`, and exercised against the real controller on PostgreSQL: `valid` request examples must be accepted (and are used as the payload of the happy path), `invalid` request examples must be rejected with the stated HTTP status, and `response` examples must equal (description, data keys, data values where deterministic) what the server actually returns for the named scenario. Changing code, schema or doc out of step breaks the build.

## 1. Conventions

- Base path: `/api/v1/platform/onboarding`. Public (`permitAll`), no cookie, no JWT, no CSRF token (CSRF is disabled app-wide).
- **Platform scope, no tenant needed.** Everything under `/api/v1/platform/**` is bound to the platform context by `TenantResolutionFilter` regardless of `Origin`/`Referer`. The wizard runs before any tenant exists, so no `Origin` header, `X-Tenant-ID` or tenant host is required, and an `Origin` that matches no tenant does **not** produce the usual tenant-resolution `404`. (A browser `Origin` that is not in the CORS allow-list is rejected earlier by the CORS layer, section 11.)
- JSON in, JSON out, camelCase. Unknown request properties are ignored by the server (Jackson default); the schema marks them `additionalProperties: false`, so do not send them.
- Every body, success or error, is the existing envelope `CustomApiResponse`: `{ "description": string|null, "data": T|null }`. `data` is always present (possibly `null`).
- **There is no machine-readable error code field.** The platform-wide `GlobalExceptionHandler` returns only `description` (human text) and, for bean-validation failures, a field map in `data`. Clients must branch on the **HTTP status** (and, for the few cases noted, on the exact status plus endpoint), and must not parse `description` for logic. Treat `description` strings as display text that may be reworded.

## 2. Endpoints at a glance

| Endpoint | Success | Purpose |
|---|---|---|
| `POST /signup` | `201` (`200` resume) | Create a PENDING tenant and e-mail a 6-digit code to the owner; for an e-mail with an unfinished signup, e-mail a fresh code and answer `RESUME_REQUIRED` (SIGNUP-RESUME-01) |
| `POST /resume` | `202` | SIGNUP-RESUME-01: the code plus the signup details; continue the unfinished signup with the new details (section 3c) |
| `POST /abandon` | `200` | SIGNUP-RESUME-01: "Start over": delete an unfinished signup with a proof (section 3d) |
| `POST /verify` | `202` | Check the code; on success start provisioning asynchronously |
| `POST /resend` | `202` (always) | Issue a fresh code (expired, lost, or after a FAILED attempt) |
| `GET /status?slug=` | `200` | Poll the onboarding state; URLs once ACTIVE |
| `GET /slug-availability?slug=` | `200` | SLUG-01: is this store address free right now? (section 5c) |
| `POST /find-store` | `202` (always) | "Find your store": e-mail the owner the sign-in link if the store exists (API-RD-04) |
| `GET /plans` | `200` | Public active plans for the pricing page and the wizard (PLAN-03 contract, implemented by PLAN-01; [plans.md](plans.md) section 12) |
| `POST /card/initialize` | `200` | Start the hosted card authorization of the signup (BILL-00 contract, implemented by BILL-02; section 3b) |
| `GET /card/callback-verify?reference=` | `200` | Verify the authorization server side, store the card and continue provisioning (BILL-00 contract; section 3b) |

## 3. `POST /signup`

Request (`TenantSignupRequest`):

| Field | Type | Rules |
|---|---|---|
| `slug` | string, required | Section 8. Trimmed and lowercased by the server. 400 if invalid or reserved |
| `displayName` | string, required | 1..255, no control characters, not blank after trim |
| `ownerEmail` | string, required | Valid e-mail, <= 255. Lowercased and trimmed; matching is case-insensitive |
| `ownerFullName` | string, required | 1..255, no control characters, not blank after trim |
| `password` | string, required | Section 9 |
| `plan` | string, optional | PLAN-08h (owner 2026-12-04, reverses O1): the code of the plan the member chose (`^[A-Za-z][A-Za-z0-9_]{1,31}$`, matched case-insensitively against the plan `code`, so `growth` selects `GROWTH`). It must be a plan the sign-up offers: `active` **and** `isPublic` (the plans of `GET /plans`, section 3a), or the `isDefaultForSignup` plan (which may be unlisted, plans.md section 7). Anything else (unknown, inactive, not public, malformed, blank) is `400 SIGNUP_PLAN_UNAVAILABLE` (one answer for every case, so the endpoint never says whether a hidden plan exists); the server never falls back to another plan. **Absent or `null`: the default sign-up plan** (old clients keep working). Price, trial days, the annual price and every amount later charged come from the server catalog only, never from the request |
| `interval` | string, optional | PLAN-08h: `MONTHLY` or `ANNUAL` (case-insensitive). Absent or `null`: `MONTHLY`. Anything else: `400 SIGNUP_INTERVAL_INVALID`. The card step, the trial's first charge, the first payment of a store without a trial and the locked price all use the chosen interval; the annual price is the plan's `annualPricePesewas` (monthly x 12 less the plan's `annualDiscountPercent`, plans.md section 3.2) |

<!-- example: signup-request valid TenantSignupRequest -->
```json
{
  "slug": "acme-store",
  "displayName": "Acme Store",
  "ownerEmail": "owner@acme-store.example",
  "ownerFullName": "Ada Owner",
  "password": "Correct-Horse-9"
}
```

<!-- example: signup-request-plan valid TenantSignupRequest -->
```json
{
  "slug": "charlie-crafts",
  "displayName": "Charlie Crafts",
  "ownerEmail": "owner@charlie-crafts.example",
  "ownerFullName": "Cara Owner",
  "password": "Correct-Horse-9",
  "plan": "GROWTH",
  "interval": "ANNUAL"
}
```

<!-- example: signup-request-minimal valid TenantSignupRequest -->
```json
{
  "slug": "bravo-goods",
  "displayName": "Bravo Goods",
  "ownerEmail": "hello@bravo-goods.example",
  "ownerFullName": "Ben Owner",
  "password": "Another-Pass-1"
}
```

Success, `201 Created`. The tenant exists with status `PENDING`; the code is e-mailed after the transaction commits. The response never contains the e-mail, password, code, schema name or ids. SIGNUP-RESUME-01: it carries a `signupToken` (`sst_` + 32 base64url characters, single use, stored only as a SHA-256), the proof with which this client can abandon the signup (`POST /abandon`, section 3d) until the code is verified; it dies at the verify. Keep it in memory with the wizard state (never in a URL, log or analytics).

<!-- example: signup-created response StatusEnvelope 201 -->
```json
{
  "description": "Verification code sent",
  "data": { "slug": "acme-store", "status": "PENDING", "signupToken": "sst_EXAMPLEONLYexampleonlyEXAMPLE001" }
}
```

**The e-mail has an unfinished signup (SIGNUP-RESUME-01 AC1): `200 OK`, `phase: "RESUME_REQUIRED"`.** Unfinished means the tenant is `PENDING` and its code was never verified, or it was verified and the signup is still waiting for its card (card step, section 3b). Nothing is created and no stored detail changes: the only effect is a fresh code e-mailed to the stored address, under the `/resend` rules (section 5: not while locked, at most `max-resends` per signup, the cooldown); when those rules send nothing the answer is the same and the latest code stays valid. The card token of a signup in the card step is not touched. `data.slug` is the slug of the request (never the stored one), no token is returned. Continue with `POST /resume` (section 3c). The slug of the request is checked first: taken by another tenant, `409 SIGNUP_SLUG_TAKEN` (and no code).

<!-- example: signup-resume-required response StatusEnvelope 200 -->
```json
{
  "description": "You've already started setting up a shop with this email. Enter the code we sent to continue.",
  "data": { "slug": "acme-store", "status": "PENDING", "phase": "RESUME_REQUIRED" }
}
```

Failures:

| HTTP | When | `description` (data) |
|---|---|---|
| 400 | A field is missing, blank, too long, malformed e-mail, control characters | `Validation failed`, `data` = `{ "<field>": "<message>" }` |
| 400 | Body is not JSON, empty, or a field of the wrong type (for example `plan` or `interval` sent as an object or an array) | `Request body is missing or malformed.` |
| 400 | `plan` is not a plan the sign-up offers (unknown, inactive, not public and not the default, malformed, blank) | `This plan is not available for sign-up. Choose one of the plans on the pricing page.`, `data` = `{ "code": "SIGNUP_PLAN_UNAVAILABLE" }` |
| 400 | `interval` is not `MONTHLY` or `ANNUAL` | `Choose monthly or annual billing.`, `data` = `{ "code": "SIGNUP_INTERVAL_INVALID" }` |
| 400 | Slug shorter than 3 or longer than 40 characters (bean validation, API-01 AC3: the OpenAPI schema says 3-40) | `Validation failed`, `data` = `{ "slug": "<message>" }` |
| 400 | Slug characters or reserved name | `slug may contain only lowercase letters, digits and single hyphens between them`, `slug is reserved` |
| 400 | Password under 8 or over 72 characters (bean validation, API-01 AC3) | `Validation failed`, `data` = `{ "password": "<message>" }` |
| 400 | Password over 72 UTF-8 bytes (multi-byte characters) or under 8 after trimming | `Password must be at least 8 characters and at most 72 bytes` |
| 409 | SIGNUP-RESUME-01 AC5: the e-mail belongs to a shop that is past the code and card steps (provisioning queued or running, `ACTIVE`, `FAILED`, `SUSPENDED`). The UI offers "Log in" / "Reset password". No code is sent | `This email already has a shop. Log in or reset your password.`, `data` = `{ "code": "SIGNUP_EMAIL_REGISTERED" }` |
| 409 | The slug belongs to another tenant (any state, an unfinished signup of another e-mail included until it expires) | `This shop address is already taken. Choose another.`, `data` = `{ "code": "SIGNUP_SLUG_TAKEN" }` |
| 409 | Rare: a concurrent signup took the slug or e-mail between the checks and the insert | `Slug or owner email is already registered`, `data` = `null` (no code: show a generic "try again") |
| 429 | Rate limit (section 7) | `Too many requests. Please try again later.` + `Retry-After` |

Notes: a stale PENDING signup is purged when the same slug or e-mail signs up again: a **never verified** one (no code accepted, no card step) older than 60 min (`onboarding.unverified-pending-ttl-minutes`, SIGNUP-RESUME-01 AC4: nobody proved the e-mail, so a squatter holds a slug or someone else's e-mail for 60 min at most), any other `PENDING` one (verified, in the card step) older than 24 h, `onboarding.pending-ttl-hours`. A live signup cannot be overwritten; its owner resumes it (section 3c) or abandons it (section 3d). Enumeration: the two codes say which of slug and e-mail collided. This reveals nothing new: slugs are public (store hosts, `/status`) and an e-mail was already revealed by the old 409 sent with an unused slug; the `signup-email` and `signup-ip` limits (section 7) bound probing. Bean-validation 400s are produced before the rate limiter runs and do not consume tokens; slug and password 400s run after it and do.

<!-- example: signup-conflict response ErrorEnvelope 409 -->
```json
{
  "description": "This shop address is already taken. Choose another.",
  "data": { "code": "SIGNUP_SLUG_TAKEN" }
}
```

<!-- example: signup-email-registered response ErrorEnvelope 409 -->
```json
{
  "description": "This email already has a shop. Log in or reset your password.",
  "data": { "code": "SIGNUP_EMAIL_REGISTERED" }
}
```

<!-- example: signup-validation-error response ErrorEnvelope 400 -->
```json
{
  "description": "Validation failed",
  "data": { "ownerEmail": "must be a well-formed email address" }
}
```

<!-- example: signup-slug-reserved-error response ErrorEnvelope 400 -->
```json
{
  "description": "slug is reserved",
  "data": null
}
```

<!-- example: signup-plan-unavailable-error response ErrorEnvelope 400 -->
```json
{
  "description": "This plan is not available for sign-up. Choose one of the plans on the pricing page.",
  "data": { "code": "SIGNUP_PLAN_UNAVAILABLE" }
}
```

<!-- example: signup-interval-invalid-error response ErrorEnvelope 400 -->
```json
{
  "description": "Choose monthly or annual billing.",
  "data": { "code": "SIGNUP_INTERVAL_INVALID" }
}
```

<!-- example: signup-malformed-body-error response ErrorEnvelope 400 -->
```json
{
  "description": "Request body is missing or malformed.",
  "data": null
}
```

Rejected request examples (the contract test posts each and expects the stated status):

<!-- example: signup-slug-too-short invalid TenantSignupRequest 400 -->
```json
{ "slug": "ab", "displayName": "Tiny", "ownerEmail": "o@tiny.example", "ownerFullName": "Tina", "password": "Correct-Horse-9" }
```

<!-- example: signup-slug-reserved invalid TenantSignupRequest 400 -->
```json
{ "slug": "admin", "displayName": "Admin", "ownerEmail": "o@admin.example", "ownerFullName": "Al", "password": "Correct-Horse-9" }
```

<!-- example: signup-slug-bad-characters invalid TenantSignupRequest 400 -->
```json
{ "slug": "acme_store", "displayName": "Acme", "ownerEmail": "o@acme.example", "ownerFullName": "Al", "password": "Correct-Horse-9" }
```

<!-- example: signup-slug-double-hyphen invalid TenantSignupRequest 400 -->
```json
{ "slug": "acme--store", "displayName": "Acme", "ownerEmail": "o@acme.example", "ownerFullName": "Al", "password": "Correct-Horse-9" }
```

<!-- example: signup-password-short invalid TenantSignupRequest 400 -->
```json
{ "slug": "short-pass", "displayName": "Short", "ownerEmail": "o@short.example", "ownerFullName": "Sho", "password": "short" }
```

<!-- example: signup-email-malformed invalid TenantSignupRequest 400 -->
```json
{ "slug": "bad-mail", "displayName": "Bad Mail", "ownerEmail": "not-an-email", "ownerFullName": "Bad", "password": "Correct-Horse-9" }
```

<!-- example: signup-missing-field invalid TenantSignupRequest 400 -->
```json
{ "slug": "no-password", "displayName": "No Password", "ownerEmail": "o@nopass.example", "ownerFullName": "Nop" }
```

PLAN-08h: a plan the sign-up does not offer, or a bad interval, is refused (this replaces the PLAN-01 `signup-plan-ignored` example, under which any `plan` was ignored). `OnboardingContractTest` posts each body and asserts the status, the code and that no tenant was created. The first body has a well-formed plan code, so it passes the schema (which cannot know the catalog): the server refuses it with `400 SIGNUP_PLAN_UNAVAILABLE` (`signup-plan-unavailable-error` above). The other two violate the schema as well:

<!-- example: signup-plan-unknown valid TenantSignupRequest -->
```json
{ "slug": "gold-plan", "displayName": "Gold", "ownerEmail": "o@gold.example", "ownerFullName": "Gil", "password": "Correct-Horse-9", "plan": "PLATINUM" }
```

<!-- example: signup-plan-malformed invalid TenantSignupRequest 400 -->
```json
{ "slug": "odd-plan", "displayName": "Odd", "ownerEmail": "o@odd.example", "ownerFullName": "Oda", "password": "Correct-Horse-9", "plan": "GROWTH-PLUS" }
```

<!-- example: signup-interval-weekly invalid TenantSignupRequest 400 -->
```json
{ "slug": "weekly-plan", "displayName": "Weekly", "ownerEmail": "o@weekly.example", "ownerFullName": "Wes", "password": "Correct-Horse-9", "plan": "GROWTH", "interval": "WEEKLY" }
```

**What the chosen plan and interval decide (PLAN-08h AC3/AC4).** The tenant is created on the chosen plan (`planId`), `TRIALING` with no trial end until provisioning, and the chosen interval is stored with the signup. Everything that used to read "the default sign-up plan" now reads the signup's plan and interval: whether the card step applies (billing.md 5.1: a free plan without a trial never has one), the card step's `cardSetup` (plan, `interval`, trial days, `firstChargePesewas` = the chosen interval's price), the `oneTrialPerCard` rule (5.7), the subscription created at provisioning (a trial: E1 at the interval's price, first charge at the trial end for one interval; no trial: E21 `AWAITING_PAYMENT` at the interval's price, 7.13; a free plan without a trial: open at once, PLAN-08d) and the console's Approve of a signup whose card step was not finished. A platform admin who changes the plan of a signup before it is provisioned (plans.md section 11) keeps the chosen interval. The response of `POST /signup` is unchanged (`201`, `{slug, status}`); nothing about the plan or price is echoed.

## 3a. `GET /plans` (PLAN-03 contract, implemented by PLAN-01)

Public, like the rest of this base path: no cookie, no tenant, onboarding CORS zone (section 11). Rate limited per IP (`plans-ip`, section 7); served from a short in-process cache (at most 60 s stale). Returns the plans that are public and active, in display order, with their entitlements, prices (integer pesewas, with the derived annual fields) and card texts, plus the feature catalog; `Cache-Control: public, max-age=60`. PLAN-08h: the sign-up page shows these plans as its plan picker (default plan pre-selected, or the plan of `/signup?plan=<code>&interval=<monthly|annual>` when it is in the list) and sends the chosen `code` and `interval` in `POST /signup` (section 3); when the call fails the wizard may still sign up without a `plan` (the default plan). Prices and trial days shown here are display only: the server applies its own catalog at signup and at every charge. Shape, rules and the example `public-plans`: [plans.md](plans.md) section 12. (Its examples live in plans.md, not here: every response example in this file is exercised by `OnboardingContractTest`.)

## 3b. Card step before the trial (BILL-00 contract, implemented by BILL-02)

**Status: contract only; nothing in this section is live until BILL-02 merges.** Owner decision D1 (2026-11-28): a card is REQUIRED before a trial starts. It is authorized with Paystack's hosted checkout after the OTP is accepted and before provisioning, so no store exists for an unverified or card-less signup and no raw card data ever reaches the platform. The full contract (token, endpoints, acceptance rules, the verification hold that is refunded at once, provisioning and trial start, failures, rate limits) is [billing.md](billing.md) section 5; the schema is `OnboardingCardStatus` in [billing.schema.json](billing.schema.json); every example of it lives in billing.md (the examples of THIS file are exercised by `OnboardingContractTest` against the code as it is today).

What changes for the existing endpoints is **additive only**; the `status` values (`PENDING | PROVISIONING | ACTIVE | FAILED`) never change, and when the card step does not apply (billing not enabled, card not required, credentials not verified) every response of this document is byte-identical to today:

| Endpoint | Addition when the card step applies |
|---|---|
| `POST /verify` (`202`) | `phase: "AWAITING_CARD"`, `cardRequired: true`, a single-use `cardSetupToken` (hashed at rest, bound to the signup, expires in at most 30 minutes), `cardSetupExpiresAt` and `cardSetup` (plan, trial eligibility and days, first charge, verification amount: everything the card step shows). `status` is `PROVISIONING`; provisioning is queued only after the card is on file. The description is `Card required to start the trial` |
| `GET /status?slug=` (`200`) | `phase` (`AWAITING_CARD`, `PROVISIONING`, `READY`) and `cardRequired`. **Never the token** (this endpoint is unauthenticated and polled by slug) |
| `POST /resend`, `POST /verify` on a signup that is `AWAITING_CARD` | allowed: a fresh OTP issues a fresh token and kills the old one (how a user whose token expired or was lost restarts). Limits and lockouts unchanged |
| `POST /card/initialize` | new, public, header `X-Card-Setup-Token`, body `{slug}`; returns the hosted checkout URL and a reference |
| `GET /card/callback-verify?reference=` | new, public, header `X-Card-Setup-Token`; verifies with Paystack, stores the authorization, refunds the hold, continues provisioning; idempotent for the same reference |

Parsers: a new key is optional, an absent `phase` or `cardRequired` means "no card step" (do not default to `false` and fail on `null`), and an unknown `phase` or `status` falls back to the existing error screen. The two new endpoints have their own rate limits (billing.md section 18), not rows of the table in section 7. The marketing copy "No credit card required" is replaced by the frontend (BILL-FE-02a); the exact wording is the owner's (O30).

## 3c. `POST /resume` (SIGNUP-RESUME-01): continue an unfinished signup

Request (`TenantResumeRequest`): the signup body (section 3, same fields and rules) plus `otp`, the latest code from the e-mail. The
wizard sends the details it holds (the ones of the signup that answered `RESUME_REQUIRED`); they **replace** the stored ones only when
the code is correct. The signup is found by `ownerEmail`; `slug` is the slug wanted now (it may differ from the stored one).

<!-- example: resume-request valid TenantResumeRequest -->
```json
{
  "slug": "acme-store",
  "displayName": "Acme Store",
  "ownerEmail": "owner@acme-store.example",
  "ownerFullName": "Ada Owner",
  "password": "Correct-Horse-9",
  "plan": "GROWTH",
  "interval": "ANNUAL",
  "otp": "123456"
}
```

**Where the new details live (design).** Nowhere, until the code is checked: they travel with `/resume`, together with the code.
Storing them at `/signup` time (for example in `pending_*` columns) would let anybody who knows a victim's e-mail plant their own
password on the victim's unfinished signup, and the victim's next correct code, typed on the ordinary `/verify` screen, would apply
it. With `/resume` the details applied are those sent with the correct code, i.e. by the person who reads the e-mail. The cost: the
wizard keeps the password in memory until `/resume` returns (then clears it, section 12).

Success, `202 Accepted`, exactly like `/verify` (section 4 and 3b): in ONE transaction, under the row locks of the tenant, the
signup and its card session, the code is burned, the tenant row is **updated in place** (slug and schema name, shop name, plan,
interval; never a second tenant), the signup row gets the new full name and the BCrypt hash of the new password, and then:

* never verified, no card step: provisioning is queued (`status: "PROVISIONING"`, as `verify-accepted`);
* the card step applies (a never verified signup on a plan with a card step, or a verified signup that was waiting for its card): a
  **new** card session with a new `cardSetupToken` (the old token dies), `phase: "AWAITING_CARD"` and the `cardSetup` of the plan
  just chosen; the description is `Card required to start the trial` (or `... the subscription`);
* a signup that had a card session but needs none any more (free plan without a trial, billing switched off): provisioning, with
  `phase: "PROVISIONING"`, `cardRequired: false`.

<!-- example: resume-accepted response StatusEnvelope 202 -->
```json
{
  "description": "Provisioning started",
  "data": { "slug": "acme-store", "status": "PROVISIONING" }
}
```

Failures:

| HTTP | When | `description` (data) |
|---|---|---|
| 400 | Wrong, expired or already used code; no unfinished signup for this e-mail (none, or provisioning started) | `Invalid or expired verification code` (identical for all) |
| 400 | Validation, slug and password rules, `SIGNUP_PLAN_UNAVAILABLE`, `SIGNUP_INTERVAL_INVALID` (as section 3). Checked before the code: no attempt is counted, the code is not used | as section 3 |
| 409 | The code is correct but the new slug belongs to another tenant. **Nothing changes and the code is not used up**: choose another slug and POST again with the same code | `This shop address is already taken. Choose another.`, `data` = `{ "code": "SIGNUP_SLUG_TAKEN" }` |
| 429 | `OTP_LOCKED` + `Retry-After`: the SAME counter and lock as `/verify` and `/abandon` (5 wrong codes on any of them lock all three for 15 min); `ONBOARDING_BUSY` (the code is handed back); rate limits `verify-ip` and `verify-email` (shared with `/verify`, section 7) | as section 4 |

<!-- example: resume-slug-taken response ErrorEnvelope 409 -->
```json
{
  "description": "This shop address is already taken. Choose another.",
  "data": { "code": "SIGNUP_SLUG_TAKEN" }
}
```

<!-- example: resume-request-missing-otp invalid TenantResumeRequest 400 -->
```json
{ "slug": "acme-store", "displayName": "Acme Store", "ownerEmail": "owner@acme-store.example", "ownerFullName": "Ada Owner", "password": "Correct-Horse-9" }
```

Brute force: a code is 6 digits; every wrong code on `/verify`, `/resume` or `/abandon` counts toward one per-signup counter (5, then
a 15 min lock that no resend or resume lifts), a resume trigger is a resend (at most `max-resends` codes per signup, the cooldown), and
the per-IP and per-e-mail verify buckets apply. `/verify` keeps working on a resumed signup (it then keeps the stored details).

Races (all serialised by row locks, in the order tenant, signup, card session, the same order as the purge and the provisioning
claim): two resumes with the same code: one wins, the other gets `400` (the code is burned); resume against `/abandon`: whichever locks
first wins, the other gets `400`; resume against the provisioning worker or the card callback: a resume that finds the card on file or
the tenant claimed answers `400`.

## 3d. `POST /abandon` (SIGNUP-RESUME-01): "Start over"

Request (`TenantAbandonRequest`): `email` (required) and **exactly one** proof: `signupToken` (from the 201 of `/signup`, valid until the
code is verified), `cardSetupToken` (from `/verify` or `/resume`, while it is valid, at most 30 min) or `otp` (the latest code from the
e-mail). Never by e-mail alone.

<!-- example: abandon-request valid TenantAbandonRequest -->
```json
{ "email": "owner@acme-store.example", "signupToken": "sst_EXAMPLEONLYexampleonlyEXAMPLE001" }
```

<!-- example: abandon-request-code valid TenantAbandonRequest -->
```json
{ "email": "owner@acme-store.example", "otp": "123456" }
```

Success, `200 OK`: the signup was unfinished (`PENDING`, never verified or still waiting for its card) and is deleted at once (the
tenant row, the signup row with the password hash, and the card session); its e-mail and slug are free for a new signup immediately.

<!-- example: abandon-accepted response AbandonEnvelope 200 -->
```json
{
  "description": "Signup cancelled. You can start again.",
  "data": null
}
```

Failures:

| HTTP | When | `description` (data) |
|---|---|---|
| 400 | Not exactly one proof (bean validation for the e-mail as usual) | `Send exactly one of otp, signupToken or cardSetupToken` |
| 400 | The proof is wrong, expired or already dead, or no signup has this e-mail (identical for all). A wrong `otp` counts toward the shared lockout | `Invalid or expired code or token` |
| 409 | The proof is valid but provisioning started (card on file, provisioning queued or running, `FAILED`, `ACTIVE`): nothing is deleted | `This shop is already being set up and can no longer be cancelled.`, `data` = `{ "code": "SIGNUP_PROVISIONING_STARTED" }` |
| 429 | `OTP_LOCKED` (an `otp` proof while the signup is locked), rate limits `verify-ip` / `verify-email` (shared with `/verify`) | as section 4 |

<!-- example: abandon-invalid response ErrorEnvelope 400 -->
```json
{
  "description": "Invalid or expired code or token",
  "data": null
}
```

<!-- example: abandon-provisioning-started response ErrorEnvelope 409 -->
```json
{
  "description": "This shop is already being set up and can no longer be cancelled.",
  "data": { "code": "SIGNUP_PROVISIONING_STARTED" }
}
```

<!-- example: abandon-no-proof invalid TenantAbandonRequest 400 -->
```json
{ "email": "owner@acme-store.example" }
```

<!-- example: abandon-two-proofs invalid TenantAbandonRequest 400 -->
```json
{ "email": "owner@acme-store.example", "otp": "123456", "signupToken": "sst_EXAMPLEONLYexampleonlyEXAMPLE001" }
```

The decision is taken under the row locks (tenant, signup, card session) and the delete is conditional on `PENDING`, so a provisioning
claim, a verify, a resume or the card callback that wins the race makes the abandon answer `400` or `409`, never a half-deleted signup.
Known edge: a member who paid the card-step hold at Paystack and abandons before the callback returns leaves that hold for the
reconciliation (the same as a signup purged by the TTL).

## 4. `POST /verify`

Request (`TenantVerifyRequest`): `slug` (required, <= 64), `email` (the owner e-mail used at signup, required), `otp` (required, <= 16, the 6-digit code; surrounding whitespace is stripped).

<!-- example: verify-request valid TenantVerifyRequest -->
```json
{ "slug": "acme-store", "email": "owner@acme-store.example", "otp": "123456" }
```

Success, `202 Accepted`: the code was correct, it is **burned** (single use) and provisioning has been queued on a dedicated executor. Provisioning has not finished: poll `/status`. The body reports `PROVISIONING` (see the state machine in section 6 for why a verified `PENDING` tenant reads as `PROVISIONING`).

<!-- example: verify-accepted response StatusEnvelope 202 -->
```json
{
  "description": "Provisioning started",
  "data": { "slug": "acme-store", "status": "PROVISIONING" }
}
```

Failures:

| HTTP | When | `description` |
|---|---|---|
| 400 | Wrong code, expired code (10 min), already-used code, unknown slug, malformed slug, e-mail does not match the signup, tenant already ACTIVE/PROVISIONING/SUSPENDED | `Invalid or expired verification code` (identical for all, so it does not reveal which) |
| 400 | Missing or blank field, malformed e-mail | `Validation failed` + field map, or `Request body is missing or malformed.` |
| 429 | **Lockout**: 5 wrong codes lock the signup for 15 min. While locked, even the **correct** code returns 429 | `Too many incorrect codes. Try again later.`, `data.code` = `OTP_LOCKED` + `Retry-After` (seconds until the lock ends) |
| 429 | IP or e-mail rate limit | `Too many requests. Please try again later.` + `Retry-After` |
| 429 | Provisioning executor is full (rare). The code is handed back so the same code can be retried | `Onboarding is busy, retry shortly`, `data.code` = `ONBOARDING_BUSY` + `Retry-After: 30` (API-01 AC0: the wizard tells the 30 s busy from the 15 min lock by `data.code`, not by the text; `Retry-After` is exposed through CORS) |

Each failed attempt increments a counter; the counter resets only on a successful verify or when a lock expires on its own. A resend never resets it and never unlocks (section 5). Note the one existence signal: a `429 Too many incorrect codes` is only returned for a real slug+e-mail pair that has been locked, whereas unknown pairs always get 400.

<!-- example: verify-invalid-code response ErrorEnvelope 400 -->
```json
{
  "description": "Invalid or expired verification code",
  "data": null
}
```

<!-- example: verify-locked response ErrorEnvelope 429 -->
```json
{
  "description": "Too many incorrect codes. Try again later.",
  "data": { "code": "OTP_LOCKED" }
}
```

<!-- example: verify-request-missing-otp invalid TenantVerifyRequest 400 -->
```json
{ "slug": "acme-store", "email": "owner@acme-store.example" }
```

## 5. `POST /resend`

Request (`TenantResendRequest`): `slug`, `email`.

<!-- example: resend-request valid TenantResendRequest -->
```json
{ "slug": "acme-store", "email": "owner@acme-store.example" }
```

**Enumeration-safe: always `202` with the identical body**, whatever the outcome.

<!-- example: resend-accepted response ResendEnvelope 202 -->
```json
{
  "description": "If a pending signup matches, a new verification code has been sent",
  "data": null
}
```

A new code is actually issued (the old one stops working, valid 10 min) only when **all** hold: the slug and e-mail match a signup whose tenant is `PENDING` (not yet verified) or `FAILED`; it is not locked; the cooldown since the last code has elapsed (`onboarding.resend-cooldown-seconds`, 60); fewer than `onboarding.max-resends` (3) resends have been used for this signup (the first code does not count). Otherwise it silently does nothing, and the client cannot tell. The code is mailed only to the e-mail stored at signup. Resend never clears a lockout and never resets the failed-attempt counter.

Failures (the only non-202 outcomes): `400` validation / malformed body as above, and `429` rate limit (`Retry-After`).

Frontend consequence: because success and no-op look the same, the UI must say "if the details match, a code is on its way", enforce its own 60 s countdown, and not promise delivery.

## 5b. `POST /find-store` ("Find your store", API-RD-04)

Request (`StoreLookupRequest`): `slug` (the store name the visitor typed; required, at most 64 characters).

<!-- example: find-store-request valid StoreLookupRequest -->
```json
{ "slug": "acme-store" }
```

**Not an existence check, on purpose.** The endpoint is public, so any answer that differed between a store that exists and one
that does not would let anybody list the platform's customers. It therefore **always answers `202` with the identical body**,
for an existing store, an unknown one, a malformed or reserved name, and a store that is not `ACTIVE` (pending, provisioning,
failed, suspended):

<!-- example: find-store-accepted response StoreLookupEnvelope 202 -->
```json
{
  "description": "If a store with that name exists, we've emailed its owner a link to sign in.",
  "data": null
}
```

What happens when the store exists and is `ACTIVE`: its **owner** (the owner e-mail stored at signup, never an address from the
request; extra body properties are ignored) is e-mailed the sign-in link of the store (`<scheme>://<custom-domain or slug.base-domain>`
plus `onboarding.admin-login-path`, built from the registry). The link is a plain page address; it signs nobody in. Nothing in
the response, status, headers or response time depends on whether the store exists:

* **Same work for every input.** One registry lookup (a malformed name looks up a value that can never exist instead of skipping the
  lookup) and one hand-off to the mail executor (a no-op task when nothing is to be sent). Link building and SMTP run on that
  executor after the response.
* **Throttled on the input, before any lookup.** `find-store-ip` (per client IP) and `find-store-slug` (per typed name, so one
  owner is mailed at most 3 times an hour from any number of addresses; case and surrounding blanks share the bucket). `429` +
  `Retry-After` and the standard body, identical for known and unknown names. A stranger can spend a store's name budget, in which case
  the owner can still sign in directly; the same trade-off as `resend-email` above.
* Failures: `400` for a missing, blank or over-long `slug` (decided by the input alone) and `429`.

<!-- example: find-store-blank-slug invalid StoreLookupRequest 400 -->
```json
{ "slug": "   " }
```

Frontend consequence: the page must not say "store found" or "store not found". Show the response text, offer "Try another name" and
"Resend", and keep the owner's inbox as the only channel that confirms existence. The old blind redirect to `<slug>.<base-domain>/admin/login`
can stay as a secondary link only if product accepts that it reveals nothing (it opens a host that answers 404 for unknown names).

Known gap: `GET /status?slug=` (section 6) still answers `404` for an unknown name and `200` for a known one, so it remains an
existence oracle for anybody who calls it directly (per-IP throttled only). It exists for the wizard's polling; the frontend must not use it for "Find your store".

## 5c. `GET /slug-availability?slug=<raw>` (SLUG-01): is the store address free?

For the wizard's store-address field, before the owner registers. Public (`permitAll`, `GET` and `HEAD` on this exact path only), no cookie, no tenant, platform scope like every onboarding endpoint. Rate limited per client IP (`slug-availability-ip`, 10 per 60 s by default, section 7); every call spends a token whatever the answer, so a `429` says nothing about the slug. Responses carry `Cache-Control: no-store`.

`slug` is read raw and normalised exactly as `POST /signup` does (trim, lower case, then the allow-list of section 8). The answer is always `200` with `data`:

| Field | Type | Meaning |
|---|---|---|
| `slug` | string or `null` | The normalised slug; `null` when the input fails the slug rule (the raw value is never echoed) |
| `available` | boolean | `true` exactly when `POST /signup` would accept this slug right now |
| `reason` | `null` \| `TAKEN` \| `RESERVED` \| `INVALID` | `null` when available |

- `INVALID`: fails the slug rule of section 8 (length 3-40, allowed characters, hyphens; also a missing or empty parameter, or a raw value longer than 40 characters, which the signup body refuses too).
- `RESERVED`: a reserved word of section 8 (signup answers `400 slug is reserved`).
- `TAKEN`: a tenant in **any** state holds the slug, or holds the schema name the slug maps to (`tenant_<slug with - as _>`, for example a tenant created under another slug), or an unfinished signup holds it. An unfinished signup stops holding its slug exactly when signup would purge it: never verified and older than `onboarding.unverified-pending-ttl-minutes`, or any `PENDING` signup older than `onboarding.pending-ttl-hours` (section 3). The check reads only; it never purges.

The answer is the same for an active, suspended, pending, provisioning or failed holder: no tenant id, status or other detail is returned. `available: true` is a snapshot, not a hold: another signup can take the slug a moment later, so `POST /signup` can still answer `409 SIGNUP_SLUG_TAKEN`. An owner resuming their own unfinished signup sees their slug as `TAKEN` here (the check has no e-mail); `POST /signup` with their e-mail still accepts it (`RESUME_REQUIRED`).

<!-- example: slug-availability-available response SlugAvailabilityEnvelope 200 -->
```json
{ "description": null, "data": { "slug": "fresh-shop", "available": true, "reason": null } }
```

<!-- example: slug-availability-taken response SlugAvailabilityEnvelope 200 -->
```json
{ "description": null, "data": { "slug": "acme-store", "available": false, "reason": "TAKEN" } }
```

<!-- example: slug-availability-reserved response SlugAvailabilityEnvelope 200 -->
```json
{ "description": null, "data": { "slug": "admin", "available": false, "reason": "RESERVED" } }
```

<!-- example: slug-availability-invalid response SlugAvailabilityEnvelope 200 -->
```json
{ "description": null, "data": { "slug": null, "available": false, "reason": "INVALID" } }
```

Over the limit: `429` with `Retry-After` and the rate-limited body of section 7.

## 6. `GET /status?slug=<slug>` and the state machine

`slug` is a required query parameter (missing: `400 Missing required parameter: slug.`). Case and surrounding whitespace are normalised. A slug that is malformed, unknown or whose tenant is `SUSPENDED` returns `404 Unknown tenant` (suspended is deliberately indistinguishable from nonexistent). `429` when over the per-IP limit.

`data`: `slug`, `status` in `PENDING | PROVISIONING | ACTIVE | FAILED`, and **only when `ACTIVE`** (and `tenant.base-domain` is configured) `storefrontUrl` and `adminLoginUrl`. Absent keys are omitted, not `null`. The e-mail, ids and schema name are never returned.

<!-- example: status-pending response StatusEnvelope 200 -->
```json
{ "description": null, "data": { "slug": "acme-store", "status": "PENDING" } }
```

<!-- example: status-provisioning response StatusEnvelope 200 -->
```json
{ "description": null, "data": { "slug": "acme-store", "status": "PROVISIONING" } }
```

<!-- example: status-active response StatusEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "slug": "acme-store",
    "status": "ACTIVE",
    "storefrontUrl": "https://acme-store.example.test",
    "adminLoginUrl": "https://acme-store.example.test/admin/login"
  }
}
```

<!-- example: status-failed response StatusEnvelope 200 -->
```json
{ "description": null, "data": { "slug": "acme-store", "status": "FAILED" } }
```

<!-- example: status-unknown response ErrorEnvelope 404 -->
```json
{ "description": "Unknown tenant", "data": null }
```

### State machine

```
                 signup (201)
   (no tenant) ─────────────────▶ PENDING
                                    │  (row: verified_at = null)
                  verify OK (202)   │
                  code burned,      ▼
                  verified_at set  PENDING + verified_at   ── reported as PROVISIONING
                  job queued       (DB state)
                                    │  worker claims PENDING/FAILED
                                    ▼  -> PROVISIONING (atomic CAS)
                               PROVISIONING
                               │            │
                  saga succeeds│            │saga fails
                               ▼            ▼
                             ACTIVE       FAILED
                          (terminal;     (retryable: POST /resend issues a new code and
                          URLs appear;   clears verified_at, the tenant status is NOT changed;
                          signup row,    /status keeps answering FAILED until the next
                          password hash  successful POST /verify queues a new attempt)
                          deleted)
   SUSPENDED (platform action, outside onboarding): /status answers 404.
```

Rules worth coding against:

- The API reports a verified-but-not-yet-claimed `PENDING` tenant as `PROVISIONING`; that is why `verify` answers `PROVISIONING` at once. `PENDING` in a poll therefore always means "waiting for the owner's code".
- `PENDING` before the code is entered never moves on its own. A verified signup still in the card step is purged after 24 h but only when someone signs up with the same slug or e-mail (there is no scheduled purge yet); a never verified one on the same trigger after 60 min (SIGNUP-RESUME-01). Its owner can also resume it (section 3c) or abandon it at once (section 3d).
- `FAILED` is recoverable: the old code is dead (single use), so call `/resend`, then `/verify` with the new code. `/resend` never changes the tenant status: `/status` keeps returning `FAILED` after a resend and only moves on after the next `/verify` is accepted (then `PROVISIONING`). After `max-resends` (3) failures and resends the signup is stuck until the purge, and a user-facing "contact support" path is needed. A FAILED tenant cannot be re-signed-up (`409`).
- **Crash window.** If the JVM dies after `/verify` was accepted but before the provisioning worker claims the tenant, it stays `PENDING` with `verified_at` set and `/status` reports `PROVISIONING` indefinitely: `/resend` is a no-op for it, `/verify` answers `400` (the code is burned), and no sweeper exists, so nothing recovers it until the 24 h purge triggered by a signup that reuses its slug or e-mail. The UI's 3 minute polling timeout and "contact support" path cover it (see PROV-04/PROV-05).
- `ACTIVE` is final for onboarding. Provisioning typically takes a few seconds (schema creation and migrations) but has no documented upper bound.

## 7. Rate limiting and client IP

Token buckets, in memory **per JVM instance** (N instances multiply the effective limit; a restart resets them). Burst equals capacity; tokens refill continuously at `capacity / period`. Defaults (override with `onboarding.<name>.capacity` / `.period-seconds`):

| Limiter | Key | Capacity | Period |
|---|---|---|---|
| `signup-ip` | client IP | 5 | 3600 s |
| `signup-email` | owner e-mail (lowercased) | 3 | 3600 s |
| `verify-ip` | client IP | 20 | 600 s |
| `verify-email` | e-mail | 10 | 600 s |
| `status-ip` | client IP | 60 | 60 s |
| `resend-ip` | client IP | 10 | 3600 s |
| `resend-email` | e-mail | 3 | 3600 s |
| `find-store-ip` | client IP | 10 | 600 s |
| `find-store-slug` | typed store name (trimmed, lower case) | 3 | 3600 s |
| `plans-ip` | client IP (`GET /plans`, PLAN-01) | 60 | 60 s |
| `slug-availability-ip` | client IP (`GET /slug-availability`, SLUG-01) | 10 | 60 s |

`POST /resume` and `POST /abandon` (SIGNUP-RESUME-01) have no rows of their own: they spend the `verify-ip` and `verify-email` tokens (keyed on `ownerEmail` / `email`), so the code-guessing budget of a signup is one budget across the three endpoints. A signup that answers `RESUME_REQUIRED` spends `signup-ip` and `signup-email` tokens like any signup.

A throttled request gets `429`, `Retry-After: <whole seconds, >= 1>`, and `Too many requests. Please try again later.` Where an endpoint has both an IP and an e-mail limiter, both must pass.

<!-- example: rate-limited response ErrorEnvelope 429 -->
```json
{
  "description": "Too many requests. Please try again later.",
  "data": null
}
```
 IPv6 clients are bucketed by /64. At most `onboarding.max-tracked-keys` (10,000) keys are tracked per limiter; past that, new keys share one overflow bucket (fail closed), so a flood from many addresses degrades to a global limit and legitimate users may see 429 early.

Per-e-mail buckets are keyed on the e-mail in the body, so anyone can spend another person's e-mail budget (for example three signups or ten verifies in the window). The OTP lockout (5 wrong codes, 15 min) can be triggered the same way by someone who knows the slug and e-mail. Both are bounded and documented; the UI should show the countdown and the resend path rather than blame the user.

### Client-IP and proxy trust requirement (operations)

The per-IP limits key on `request.getRemoteAddr()`. Behind a reverse proxy this is correct only if the deployment is configured as shipped: `server.forward-headers-strategy=native` with Tomcat's `RemoteIpValve`, which walks `X-Forwarded-For` from the right, skips hops matching `server.tomcat.remoteip.internal-proxies`, and takes the first untrusted hop. If the direct peer is not a trusted proxy the forwarding headers are ignored. `X-Real-IP` and `Forwarded` are never used.

- The default `internal-proxies` regex trusts private and loopback ranges (what Render's router uses). If a CDN or another proxy tier sits in front, set `TRUSTED_PROXY_REGEX` to cover **all and only** your proxies.
- **The app must not be reachable directly from a private or NAT'd peer.** If it is, a client sending `X-Forwarded-For: <anything>` chooses its own rate-limit bucket. Never set the strategy to `framework` (leftmost, client-controlled entry).
- Frontend implication: a Next.js server that calls this API on behalf of browsers (SSR, route handler, BFF) becomes the single client IP for all users unless it is a trusted proxy that appends the real address to `X-Forwarded-For`; otherwise every visitor shares one signup bucket (5 per hour). Prefer calling from the browser, or forward the client IP and add the hop to `TRUSTED_PROXY_REGEX`.

## 8. Slug rules

Normalised (trim, lowercase) then checked against an allow-list (the slug becomes the PostgreSQL schema `tenant_<slug with - as _>` and the hostname label):

- 3 to 40 characters.
- Lowercase letters `a-z`, digits, and hyphens; a hyphen only **between** alphanumerics (no leading, trailing or doubled hyphen). Regex `^[a-z0-9]+(-[a-z0-9]+)*$`. No underscores, dots or Unicode.
- Reserved (400 `slug is reserved`): `public`, `master`, `tenant-template`, `template`, `tenant`, `tenants`, `www`, `api`, `admin`, `platform`, `postgres`, `information-schema`, `root`, `system`, `internal`, `console`, `app`, `dashboard`, `static`, `assets`, `cdn`, `mail`, `www2`, plus anything starting with `pg-` or `tenant-` (their underscore spellings are reserved too).
- Uniqueness is checked at signup (`409`); the wizard can pre-check a slug with `GET /slug-availability` (SLUG-01, section 5c), which applies these same rules and the same uniqueness check.

The wizard should mirror the rules client-side, but the server is authoritative. Note: `/status` and `/verify` accept any 1..64 character slug string; only invalid ones simply never match.

## 9. Password rules

- Surrounding whitespace is **trimmed** before checking and hashing (the stored credential is the trimmed value; the admin logs in with the trimmed password).
- At least **8** characters after trimming; at most **72 UTF-8 bytes** (BCrypt limit; multi-byte characters count more than once). Bean validation also caps the raw field at 200 characters.
- No other policy (no complexity or common-password check). The UI may be stricter.
- The password is BCrypt-hashed during signup, stored only as a hash until provisioning completes, then deleted from the signup row and moved into the new tenant's admin user. It is never returned or logged.

## 10. Storefront and admin URLs

Returned only when `status` is `ACTIVE`:

```
storefrontUrl = <onboarding.public-scheme>://<slug>.<tenant.base-domain>            (public-scheme default: https)
adminLoginUrl = storefrontUrl + <onboarding.admin-login-path>                        (default: /admin/login)
```

`tenant.base-domain` comes from `TENANT_BASE_DOMAIN` in prod. If it is blank (the dev default), `ACTIVE` is returned **without** URLs, so the client must handle absent URLs (show success and the slug, not a broken link). The URLs use the slug returned by the server, not the one typed. Custom domains are not reflected here.

## 11. CORS

Onboarding is its own CORS zone (DOMAIN-01; see `docs/api/cors.md`, `security/cors/DynamicTenantCorsConfigurationSource`):

- Allowed origins for `/api/v1/platform/onboarding/**`: the exact list in `platform.cors.allowed-origins` (`PLATFORM_CORS_ALLOWED_ORIGINS`) plus the hosts in `tenant.platform-domains` (apex). Default is EMPTY in the base and prod properties, so the origin that serves the signup wizard (the platform or marketing site, not a tenant host) must be configured or the browser blocks the call. Tenant origins and `cors.allowed-origins` are not accepted here. Exact-match only (no wildcards).
- Methods GET, POST, OPTIONS; headers `Content-Type`, `Accept`; credentials are NOT allowed (use `credentials: "omit"`).
- `Retry-After` and `ETag` are exposed (`Access-Control-Expose-Headers: ETag, Retry-After`), so a cross-origin browser `fetch` can read `Retry-After` on 429 responses.
- An `Origin` header that is **not** allowed is rejected by the CORS layer with `403` and the plain-text body `Invalid CORS request` (not the JSON envelope), for simple requests as well as preflights. Clients without an `Origin` (curl, server-to-server) are unaffected, and a tenant-less `Origin` is not a tenant failure on platform paths.
- No cookies are involved, so `credentials: "include"` is unnecessary for these endpoints.

## 12. Guidance for frontend implementers

Flow: `signup` -> OTP screen -> `verify` -> progress screen polling `status` -> success with links.

- **Plan.** There is no plan step and the signup body carries no plan (PLAN-03). Optionally show the default sign-up plan's name and trial length from `GET /plans`; the pricing page's "Start free trial" links to plain `/signup`.

- **Polling cadence.** After `verify` returns 202, poll `GET /status` every 2 s for the first 20 s, then every 5 s, with jitter, until `ACTIVE` or `FAILED`. Stop after about 3 minutes and show "taking longer than usual, we will keep trying / contact support" while still allowing a manual refresh. The `status-ip` budget is 60 per minute per IP, so never poll faster than 1 per second. Treat a transient network error or 5xx as "keep polling"; treat `404` as an error (the tenant vanished or was suspended). Pause polling while the tab is hidden.
- **ACTIVE.** Link to `storefrontUrl` and `adminLoginUrl` when present; otherwise show the slug and say where to sign in. The owner signs in with the e-mail and the trimmed password from signup.
- **FAILED.** Show a clear error and offer "Send me a new code" (calls `/resend`, then asks for the code again), with a contact path if resends are exhausted. Do not auto-retry.
- **Wrong code (400).** Show one generic message ("That code is invalid or has expired") and a remaining-attempts hint is not available (the server does not return it). Allow at most 5 tries in the UI.
- **Lockout (429 on verify).** Disable the input, show "Too many incorrect codes. Try again in N minutes" using `Retry-After` when readable (else 15 minutes). Resend does **not** unlock; do not suggest it as a way out while locked.
- **Resend.** Enforce a 60 s countdown before enabling the button, show at most 3 resends, and use neutral wording ("If the details match, we sent a new code") because the response is identical in every case. A new code invalidates the previous one: say so.
- **409 on signup (SIGNUP-RESUME-01).** Branch on `data.code`: `SIGNUP_EMAIL_REGISTERED` -> "This email already has a shop" with "Log in" and "Reset password" links; `SIGNUP_SLUG_TAKEN` -> offer another shop address; no code (rare race) -> a generic "try again".
- **200 `RESUME_REQUIRED` on signup.** Show "You've already started setting up a shop with this email. Enter the code we sent to continue." with the code input, then `POST /resume` with the code and the details still in the form (keep the password in memory only until `/resume` returns, then clear it). Continue at the returned step: the card step with the new `cardSetupToken`, or the progress screen. On `409 SIGNUP_SLUG_TAKEN` let the member change the shop address and resubmit with the same code. Wrong code, lockout and resend as for `/verify`.
- **"Start over".** Call `POST /abandon` with the proof you hold, then reset the form: the `signupToken` on the code screen of a fresh signup, the `cardSetupToken` in the card step, otherwise the code from the e-mail. Without any proof only reset the form: the next signup with the e-mail answers `RESUME_REQUIRED` (a never verified signup frees itself after 60 min). Never store the tokens beyond the wizard's memory.
- **429 anywhere.** Back off using `Retry-After` if present, else the documented window; never retry in a tight loop.
- **Never log or persist the password** (client logs, analytics, error trackers, Redux or URL state, `localStorage`). Do not echo it back or put it in query strings. Clear it from memory after signup returns. Keep the OTP out of logs and analytics too. Redact request bodies in Sentry or similar for these routes.
- Treat `description` as display-only; branch on HTTP status. For `400` with an object in `data`, map `data[field]` to the form field (`slug`, `displayName`, `ownerEmail`, `ownerFullName`, `password`); the other `400`s (slug and password rules) carry only `description`, so show them next to the slug or password field based on which rules you pre-checked.

## 13. Known gaps (for the board, not fixed here)

1. No machine-readable error codes in the shared envelope; clients must key on HTTP status. A stable `code` field would need a change in `GlobalExceptionHandler` and every client.
2. (Resolved by DOMAIN-01: `Retry-After` is now exposed via CORS, section 11.)
3. (Resolved by SLUG-01: `GET /slug-availability`, section 5c.)
4. FAILED owners get at most 3 resends; after that the signup is stuck until the 24 h purge, which only runs on slug or e-mail reuse. The same cap covers resume triggers (SIGNUP-RESUME-01): a member who used up the codes of a verified signup in the card step can abandon it with a valid card token, else waits for the purge.
5. Rate limits are per JVM; there is no shared (Redis) limiter.
6. Swagger UI and `/v3/api-docs` are `permitAll` and not disabled in prod; tracked as SEC-01 (see `openapi-onboarding.json`).
