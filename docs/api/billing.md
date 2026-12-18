# Subscription billing API (BILL-00)

Status: **contract, docs only. Implemented by BILL-01, BILL-01b, BILL-01c, BILL-02, BILL-03, BILL-04, BILL-05, BILL-06, BILL-07 and consumed by BILL-FE-01, BILL-FE-01b, BILL-FE-02a, BILL-FE-02b, BILL-FE-03 and BILL-RS.**
Owner PRD: `.keep/billing-keep/PRD.md` (FR-01..26, BR-01..10; cited as FR-nn / BR-nn below). Board: "Billing wave 2026-11-28". Owner decisions D1-D5 (2026-11-28) and the
PO decisions of the BILL-00 brief are authoritative; owner questions O1-O30 are assumed at their stated defaults, and O2 (card only), O18 (PDF library approved) and O1 (GHS 1.00 hold) were answered by the owner on 2026-11-28 and are FINAL (section 20); only O9 (tax treatment) is still pending and is written so that either answer is a settings change (section 20.4).
A deviation from this document is a change to this document first (same rule as [plans.md](plans.md)).

| Artifact | Path |
|---|---|
| This document | `backend/docs/api/billing.md` |
| JSON Schema (draft 2020-12) for every request and response body | `backend/docs/api/billing.schema.json` |
| Docs checker (schema validation of every example + money recomputation) | `.keep/bill00-keep/check_examples.py` (see section 21) |
| Frontend fixtures (the examples, by name) | `.keep/bill00-keep/billing-docs-examples.json`; the frontend copies them to `src/lib/billing/fixtures/` and `src/lib/platform/billing/fixtures/` |
| Plans, entitlements, `readOnly`, 402, caching | [plans.md](plans.md) (sections 13-15, 18); the price-change wording of PLAN-03 AC6 is superseded here (section 7.8, [plans.md](plans.md) section 15) |
| Signup (the card step is additive) | [onboarding.md](onboarding.md) section 3b |
| Tenant summary billing keys | [platform-tenants.md](platform-tenants.md#billing-fields-bill-00) |
| Error codes | [errors.md](errors.md#subscription-billing-bill-00) |
| Routes and roles | [authorization-matrix.md](authorization-matrix.md#3c-subscription-billing-bill-00-contract) |
| Notification catalogue | [notifications.md](notifications.md#subscription-billing-notifications-bill-00) and section 16 below |

Every example is tagged `<!-- example: <name> <kind> <Schema> [status] -->`, the grammar of [plans.md](plans.md) and [onboarding.md](onboarding.md): `valid` request examples
must validate against `billing.schema.json` and be accepted by the server, `invalid` request examples must fail the schema (or, where the rule is not
expressible in JSON Schema, are listed with the server rule) and be rejected with the stated status, and `response` examples must validate against the
named `$defs` entry and equal what the server returns for the named scenario (description, data keys, and data values where deterministic).
A `<!-- fragment: <name> <Schema> -->` block is a part of a body (the keys added to an existing object) and is validated against its schema only.
The implementing tickets write `BillingDocExamples` / `BillingDocSchemaTest` / `BillingDocContractTest` with this grammar; until then
`.keep/bill00-keep/check_examples.py` is the gate (it also recomputes every money figure of the tables and examples).
All examples tell ONE story (store `acme`, tenant id 12, owner `owner@acme.example`, environment LIVE) so the numbers agree across examples; the dates and amounts are
illustrative, the formulas are normative.

## 1. Conventions

- Base paths: member `/api/v1/admin/billing/**` (tenant host, cookie or bearer of the tenant), platform console `/api/v1/platform/billing/**` (platform host, `platformAccessToken`),
  public signup additions under `/api/v1/platform/onboarding/**`, the Paystack receiver `/api/v1/platform/billing/webhooks/paystack/{environment}`, and the dev-only
  `/api/v1/dev/billing/**`. Platform endpoints follow [platform-tenants.md](platform-tenants.md) (cookie auth, platform CORS allow-list as the CSRF guard, tenant tokens of any role are `401`).
- JSON in, JSON out, camelCase, every body the envelope `{ "description": string|null, "data": T|null }` ([plans.md](plans.md) section 1). Success: `description: null`.
  Errors: branch on the HTTP status and `data.code`, never on `description`. Request bodies are `additionalProperties: false` in the schema; the server ignores unknown properties on
  write like the rest of the API, so do not send them. Plain-text fields follow [plans.md](plans.md) section 1 (Cc, Cf, U+2028/2029 rejected, trimmed; blank optional text is stored as `null`).
- **Money** is integer pesewas (`long`, never `int`, never a float, never a string), `currency` is always `"GHS"`; intermediates are `long` or `BigDecimal` with `RoundingMode.HALF_UP`.
  **Every derived value is computed on the server only** (proration, charge amounts, tax split, refundable remaining, MRR, ...). A client formats; it never does money arithmetic and never sends a
  price or an amount a charge is made from (a charge is computed from server state; the only client money input is a refund amount, bounded by the server).
- **Timestamps** are UTC instants ending in `Z` (`Timestamp` in the schema, same as [plans.md](plans.md)). Period boundaries and every schedule are computed in UTC (section 6.2). The server clock is the injectable `Clock` bean;
  billing computes in UTC explicitly and stores `timestamptz`.
- **Environments.** `TEST` and `LIVE`. In a URL path the environment is lower case (`test`, `live`); in a body it is the enum `TEST` / `LIVE`. Exactly one environment is active (`activeEnvironment`). A subscription,
  authorization, payment and webhook event carries its environment; test records are never charged, reported or mixed into LIVE (O17).
- **References.** Every Paystack charge uses a deterministic, unique reference built from our own state (S4): `sub-<t|l>-<tenantId>-<kind>-<n>-<attempt>` where `kind` is `tc` trial conversion, `rn` renewal or
  retry of a renewal, `up` upgrade, `sb` first charge of a new subscription after the previous one ended, `mn` manual; `n` is the billing period index (`tc` is `0`, the first renewal `1`, ...; `up`: the per-subscription change sequence; `sb`: the subscription generation) and `attempt` starts at 1.
  Card verification holds use `sub-card-<t|l>-<24 lower-case alphanumerics>`. Hyphens only: Paystack accepts only letters, digits, `-`, `.` and `=` in a reference (the board proposed `sub_card_<random>`; underscores are replaced). A reference never contains a slug or an e-mail.
  Purpose of a payment row: `TRIAL_CONVERSION` (`tc`), `RENEWAL` (`rn` attempt 1, and `sb`), `RETRY` (`rn` attempt >= 2), `UPGRADE` (`up`), `CARD_VERIFY` (`sub-card-`), `MANUAL` (`mn`).
- **Idempotency-Key** (header) on every money-moving member and admin POST (`changes`, `subscribe`, refund): 8-64 characters of `A-Za-z0-9._:-` (same format as [walk-in.md](walk-in.md)); missing `400 IDEMPOTENCY_KEY_REQUIRED`,
  malformed `400 IDEMPOTENCY_KEY_INVALID`; the same key with the same body replays the stored first answer (same status and body, no second charge, no second audit row); the same key with a different body `409 IDEMPOTENCY_KEY_REUSED`. Keys are scoped to (tenant or admin, endpoint) and kept 24 h.
- **Paging** (`page` zero-based, `size` 1..100, default 20): list bodies carry `items`, `page`, `size`, `totalElements`, `totalPages` (the plans / tenants shape). Lists are newest first unless stated.
- **Optimistic locking.** `version` integers (`SubscriptionDetail.version`, `BillingSummary.version`, settings `version`) are the lock input; a stale value is `409` with `data.code` `SUBSCRIPTION_VERSION_CONFLICT`, `BILLING_SETTINGS_VERSION_CONFLICT` or `CREDENTIALS_VERSION_CONFLICT` and `data.currentVersion`, nothing written (never the generic `503 TRY_AGAIN` answer).
- **Rate limits**: a throttled request is `429`, `Retry-After: <whole seconds, >= 1>`, `{"description": "Too many requests. Please try again later.", "data": null}`; the keys and defaults are in section 18.
- **Never 402.** No billing endpoint ever answers `402`; `402` stays the plan-gate answer of [plans.md](plans.md) section 14 on feature routes. Billing endpoints are never plan-gated and work while the tenant is `READ_ONLY` (section 17.2).

## 2. Endpoints at a glance

Roles: "ADMIN" = tenant `hasRole('ADMIN')`; "FRONT_DESK" = `hasAnyRole('ADMIN','FRONT_DESK')`; "SUPER_ADMIN" = `hasRole('SUPER_ADMIN')` on the platform host (class-level `@PreAuthorize` plus the `SecurityConfig` matcher, like [plans.md](plans.md) section 18 item 1).

**Public (signup, section 5)**

| Endpoint | Auth | Success | Purpose |
|---|---|---|---|
| `POST /api/v1/platform/onboarding/card/initialize` | public, header `X-Card-Setup-Token` | 200 | start the hosted card authorization for a signup |
| `GET /api/v1/platform/onboarding/card/callback-verify?reference=` | public, header `X-Card-Setup-Token` | 200 | verify the authorization server side, store the card, continue provisioning |
| `GET /api/v1/platform/billing/card-setup`, `POST .../card-setup/resume` | SUPER_ADMIN | 200 | the platform-wide card-step stop: state, and the audited resume (5.8) |

**Member (tenant host, section 9)**

| Endpoint | Auth | Success | Purpose |
|---|---|---|---|
| `GET /api/v1/admin/billing/summary` | FRONT_DESK (ADMIN: full, FRONT_DESK: banner subset) | 200 | subscription, the three states, next charge, card, pending change, banners, capability flags |
| `GET /api/v1/admin/billing/card` | ADMIN | 200 | display data of the default card |
| `POST /api/v1/admin/billing/card/initialize` | ADMIN | 200 | start a hosted card authorization (add or replace the card) |
| `POST /api/v1/admin/billing/card/verify` | ADMIN | 200 | verify it, replace the default card, retry a due payment once |
| `POST /api/v1/admin/billing/retry-payment` | ADMIN | 202 | one charge attempt now with the card on file |
| `POST /api/v1/admin/billing/first-payment` | ADMIN, `Idempotency-Key` | 200 / 202 | PLAN-07a: pay the first period of a store `AWAITING_PAYMENT` (locked) with the card on file; opens the store (7.13) |
| `POST /api/v1/admin/billing/subscribe` | ADMIN, `Idempotency-Key` | 200 / 202 | start a new subscription after the previous one ended (charged now, no trial) |
| `POST /api/v1/admin/billing/changes/preview` | ADMIN | 200 | classify a plan or interval change and show the exact charge (no state change) |
| `POST /api/v1/admin/billing/changes` | ADMIN, `Idempotency-Key` | 200 / 202 | apply a previewed change |
| `POST /api/v1/admin/billing/cancel` | ADMIN | 200 | schedule non-renewal |
| `POST /api/v1/admin/billing/reactivate` | ADMIN | 200 | undo a scheduled cancellation before the period ends |
| `GET /api/v1/admin/billing/payments` | ADMIN | 200 | billing history, paged |
| `GET /api/v1/admin/billing/payments/{id}` | ADMIN | 200 | one attempt (polling a pending charge) |
| `GET /api/v1/admin/billing/documents` | ADMIN | 200 | invoices, receipts, credit notes, paged (`?type=`) |
| `GET /api/v1/admin/billing/documents/{id}` | ADMIN | 200 | one document (JSON) |
| `GET /api/v1/admin/billing/documents/{id}/pdf` | ADMIN | 200 | the PDF |
| `POST /api/v1/admin/billing/documents/{id}/resend` | ADMIN | 202 | e-mail the document link again |

**Platform console (SUPER_ADMIN, sections 4 and 11-14)**

| Endpoint | Success | Purpose |
|---|---|---|
| `GET` / `PUT /api/v1/platform/billing/settings` | 200 | billing settings (one versioned row) |
| `POST /api/v1/platform/billing/settings/number-preview` | 200 | preview unsaved invoice, receipt and credit-note number formats (no counter consumed) |
| `GET /api/v1/platform/billing/settings/audit` | 200 | settings audit, paged |
| `GET /api/v1/platform/billing/credentials` | 200 | status of both environments (never the keys) |
| `PUT /api/v1/platform/billing/credentials/{environment}` | 200 | write the keys of one environment (write-only) |
| `POST /api/v1/platform/billing/credentials/{environment}/verify` | 200 | test the keys with Paystack |
| `GET /api/v1/platform/billing/subscriptions` | 200 | all subscriptions, filters, paged |
| `GET /api/v1/platform/billing/subscriptions/{slug}` | 200 | detail incl. timeline, payments, documents, adjustments, audit |
| `POST /api/v1/platform/billing/subscriptions/{slug}/actions` | 200 / 202 | manual actions (activate, restrict, restore, extend trial, change plan, cancel now / at period end, reactivate, retry, clear pending change) |
| `POST` / `DELETE /api/v1/platform/billing/subscriptions/{slug}/complimentary` | 200 | grant / end a complimentary plan |
| `GET /api/v1/platform/billing/subscriptions/{slug}/history` | 200 | merged billing history |
| `POST /api/v1/platform/billing/payments/{id}/refund` | 200 / 202 | refund (money only), `Idempotency-Key` |
| `POST /api/v1/platform/billing/payments/{id}/release` | 200 | release a payment held in flight (flagged, or kept pending for 24 hours), audited, `Idempotency-Key` (11.10) |
| `POST /api/v1/platform/billing/tenants/{slug}/personal-data-redaction` | 200 | erase a member's personal data at render time, stored rows unchanged (10.6) |
| `GET /api/v1/platform/billing/audit`, `GET /api/v1/platform/tenants/{slug}/billing-audit` | 200 | billing audit, paged |
| `GET /api/v1/platform/billing/documents`, `GET .../documents/{id}`, `GET .../documents/{id}/pdf`, `POST .../documents/{id}/resend` | 200 / 202 | documents of every tenant |
| `GET /api/v1/platform/billing/reconciliation/findings`, `POST .../findings/{id}/resolve`, `POST .../reconciliation/run`, `GET .../reconciliation/runs` | 200 / 202 | reconciliation |
| `GET /api/v1/platform/billing/webhook-events`, `POST .../webhook-events/{id}/retry` | 200 / 202 | webhook event health |
| `GET /api/v1/platform/billing/reports/summary`, `.../timeseries`, `.../export.csv` | 200 | reports |

**Receiver and dev**

| Endpoint | Auth | Success | Purpose |
|---|---|---|---|
| `POST /api/v1/platform/billing/webhooks/paystack/{environment}` | none (HMAC-SHA512 signature) | 200 | Paystack events (section 12) |
| `GET /api/v1/dev/billing/clock`, `POST .../clock/advance`, `POST .../run` | dev profile only | 200 | controllable billing clock and a billing round for real-stack e2e (section 19) |

There is no delete of a subscription, payment, document or adjustment anywhere (append-only, BR-08).

## 3. State model (FR-05, 4.4, BR-01)

A subscription is described by **three independent fields** (plus two flags and a mode). They are stored together in the master table `tenant_subscriptions`, written by exactly one
service (`SubscriptionStateService`) and never derived from each other in a client.

| Field | Values | Meaning |
|---|---|---|
| `lifecycleStatus` | `TRIALING`, `ACTIVE`, `PAST_DUE`, `CANCELED`, `EXPIRED`, `AWAITING_PAYMENT` | where the subscription is in its life. `AWAITING_PAYMENT` (PLAN-07a, 7.13): the store was created without a trial (the plan has 0 trial days, or the trial was withheld by `oneTrialPerCard`, 5.7) and its first period is not paid yet; nothing is ever charged automatically, the member pays. `TRIALING`: inside the trial (card on file, nothing charged yet). `ACTIVE`: paid (or complimentary / manually activated) and running. `PAST_DUE`: a charge failed and is not settled. `CANCELED`: ended because a cancellation reached its end (period or trial end, grace end, or an immediate admin cancel). `EXPIRED`: ended because a fixed term ran out with nothing renewing it (today only an admin `ACTIVATE` with `until`, section 11.3). Both ended states are terminal until a new subscription is started (section 7.5) |
| `cancelAtPeriodEnd` | boolean | non-renewal is scheduled (BR-05). It changes nothing about access or payment now |
| `complimentary` | boolean | the plan is granted free (section 7.9). Billing is paused |
| `paymentStatus` | `NONE`, `CURRENT`, `PENDING`, `RETRYING`, `FAILED` | the money side. `NONE`: nothing is owed or expected (complimentary, ended, manual). `CURRENT`: nothing overdue. `PENDING`: a charge is in flight and its outcome is not known yet (resolved by `verify`, never by charging again). `RETRYING`: the last charge failed and further attempts are scheduled. `FAILED`: it failed and no attempt is scheduled (retries used up, no card, or grace over) |
| `accessState` | `FULL`, `GRACE`, `READ_ONLY`, `LOCKED` | what the tenant may do. `LOCKED` (PLAN-07a, only with `AWAITING_PAYMENT`): the staff may only pay, read the billing summary, sign in and out and read their own account; every other tenant admin API answers `402 FIRST_PAYMENT_REQUIRED` (7.13.2); the storefront behaves like a read-only store. `FULL`: everything the plan allows. `GRACE`: still everything (reminders are shown). `READ_ONLY`: paid features are read-only exactly as [plans.md](plans.md) section 13 / 14 (`readOnly` is true, gated writes answer `402 SUBSCRIPTION_INACTIVE`); the storefront, checkout, orders and payments of the shop keep working |
| `billingMode` | `PAYSTACK`, `MANUAL` | `PAYSTACK`: charged by the billing engine. `MANUAL`: not charged (existing tenants before they add a card, admin-activated tenants); the PLAN-01 `PUT /platform/tenants/{slug}/plan` bridge applies (O4, O22) |

### 3.1 Invariants (a pure function enforces them; a unit test per line)

1. `accessState = GRACE` implies `lifecycleStatus = PAST_DUE`. `lifecycleStatus` `CANCELED` or `EXPIRED` implies `accessState = READ_ONLY` and `paymentStatus = NONE`.
2. `complimentary = true` implies `lifecycleStatus = ACTIVE`, `paymentStatus = NONE`, `accessState = FULL`, `cancelAtPeriodEnd = false`.
3. `lifecycleStatus = PAST_DUE` implies `paymentStatus` is `RETRYING`, `FAILED` or `PENDING`. `TRIALING` implies `CURRENT`, `NONE` (manual mode) or `PENDING`.
4. `cancelAtPeriodEnd = true` implies the lifecycle is `TRIALING`, `ACTIVE` or `PAST_DUE`.
5. At most ONE payment of a subscription is in flight (`INITIATED` or `PENDING`) at any time (S4); `paymentStatus = PENDING` is exactly that.
6. A subscription row exists for a tenant only while it is billing-managed or was converted; `MANUAL` tenants without a subscription row read as `lifecycleStatus` from the legacy projection (section 3.4).
7. (PLAN-07a) `lifecycleStatus = AWAITING_PAYMENT` if and only if `accessState = LOCKED`. `AWAITING_PAYMENT` implies `paymentStatus` is `NONE` (nothing tried yet), `PENDING` (the member's first charge is in flight) or `FAILED` (the last one was declined), `complimentary = false`, `cancelAtPeriodEnd = false`, no `nextBillingAt` (no job ever selects it) and no grace; `billingMode` is `PAYSTACK`, or `MANUAL` with `paymentStatus = NONE` (a store created without the card step awaiting activation, PLAN-08c, 7.13.1).

### 3.2 Events and the legal transition table

The state is changed only by these events, each through `SubscriptionStateService`, in ONE transaction with the audit row, the `tenants` projection and the `TenantSubscriptionChangedEvent` (cache eviction after commit, section 17.4).
An event whose source state is not listed is an `IllegalBillingTransitionException`: nothing is written (`409 ACTION_NOT_ALLOWED` on an admin action, an alert and no change in a job). The exhaustive unit test runs every (state, event) pair.

| # | Event | Raised by | From (`lifecycleStatus`) | To `lifecycleStatus` | `paymentStatus` | `accessState` |
|---|---|---|---|---|---|---|
| E1 | `TRIAL_STARTED` | provisioning complete with a card (BILL-02) | none | `TRIALING` | `CURRENT` | `FULL` |
| E2 | `TRIAL_CHARGE_SUCCEEDED` | billing job / webhook (verified) | `TRIALING` | `ACTIVE` | `CURRENT` | `FULL` |
| E3 | `CHARGE_STARTED` | any charge about to be sent | `TRIALING`, `ACTIVE`, `PAST_DUE`, never `complimentary` | unchanged | `PENDING` | unchanged |
| E4 | `RENEWAL_SUCCEEDED` | billing job / webhook (verified) | `ACTIVE` | `ACTIVE` | `CURRENT` | `FULL` (unless E15 applies) |
| E5 | `CHARGE_FAILED` (first charge or renewal, attempt 1) | billing job / webhook (verified) | `TRIALING`, `ACTIVE` | `PAST_DUE` | `RETRYING` if a retry is scheduled, else `FAILED` | `GRACE` when `graceDays > 0`, else `READ_ONLY` |
| E6 | `RETRY_FAILED` | retry job / webhook | `PAST_DUE` (access `GRACE`) | `PAST_DUE` | `RETRYING` if another attempt is scheduled, else `FAILED` | `GRACE` |
| E7 | `GRACE_EXPIRED` | grace expiry job | `PAST_DUE` (access `GRACE`) | `PAST_DUE` (flag unchanged), or `CANCELED` with `cancelAtPeriodEnd = false` when the flag was set (O25) | `FAILED`, or `NONE` when ended | `READ_ONLY` |
| E8 | `PAYMENT_SETTLED` | any verified success while `PAST_DUE`: scheduled retry, member retry, webhook, reconciliation, admin | `PAST_DUE` | `ACTIVE` | `CURRENT` | `FULL` (unless E15 applies) |
| E9 | `CANCEL_REQUESTED` | member `cancel`, admin `CANCEL_AT_PERIOD_END` | `TRIALING`, `ACTIVE`, `PAST_DUE`, never `complimentary` | unchanged, `cancelAtPeriodEnd = true` | unchanged | unchanged |
| E10 | `CANCEL_REVERSED` | member `reactivate`, admin | as E9 with the flag set | unchanged, flag `false` | unchanged | unchanged |
| E11 | `CANCEL_EFFECTIVE` | job at period end / trial end (flag set), E7 with the flag, admin `CANCEL_NOW` | `TRIALING`, `ACTIVE`, `PAST_DUE` (flag set or not), `AWAITING_PAYMENT` (admin `CANCEL_NOW` only, PLAN-07a), never `complimentary` (end it first) | `CANCELED`, `cancelAtPeriodEnd = false`, `complimentary = false`, any pending change and grace cleared | `NONE` | `READ_ONLY` |
| E12 | `TERM_ENDED` | job, admin `ACTIVATE` with `until` elapsed | `ACTIVE` (manual term, flag set or not) | `EXPIRED`, `cancelAtPeriodEnd = false` | `NONE` | `READ_ONLY` |
| E13 | `RESUBSCRIBED` | verified success of an `sb` charge | `CANCELED`, `EXPIRED`, or `ACTIVE` in `MANUAL` mode | `ACTIVE`; starts clean: `cancelAtPeriodEnd = false`, `complimentary = false`, no pending change, no grace, `manualRestriction = false`, `billingMode = PAYSTACK` (also when it comes from `MANUAL`), new anchor and period | `CURRENT` | `FULL` |
| E14 | `PLAN_CHANGED` | verified upgrade, scheduled change applied at renewal, admin `CHANGE_PLAN` | `TRIALING`, `ACTIVE` (admin: also `PAST_DUE`) | unchanged | unchanged | unchanged |
| E15 | `ACCESS_RESTRICTED_MANUAL` / `ACCESS_RESTORED_MANUAL` | admin `RESTRICT` / `RESTORE` | `TRIALING`, `ACTIVE`, `PAST_DUE`, never `complimentary` (a complimentary plan is always `FULL`, invariant 2) | unchanged | unchanged | `RESTRICT`: `READ_ONLY` and `manualRestriction = true`; `RESTORE`: clears the flag and recomputes the access from the lifecycle and grace rules (a billing restriction after grace stays) |
| E16 | `COMPLIMENTARY_GRANTED` | admin | any live or ended state (flag set or not), and `AWAITING_PAYMENT` (PLAN-07a) | `ACTIVE`, `complimentary = true`, `cancelAtPeriodEnd = false`, pending change, grace and `manualRestriction` cleared | `NONE` | `FULL` |
| E17 | `COMPLIMENTARY_ENDED` | admin or job at `until` | `ACTIVE` with `complimentary` | with a card: `ACTIVE`, due at once (a renewal charge at the end instant, anchor = end instant); without a card: `PAST_DUE` with reason `NO_CARD` | `CURRENT` then per the charge; `FAILED` for `NO_CARD` | `FULL`; `GRACE` for `NO_CARD` |
| E18 | `TRIAL_EXTENDED` | admin `EXTEND_TRIAL` | `TRIALING` | `TRIALING` | unchanged | unchanged |
| E19 | `CARD_ATTACHED` | member card verify while `billingMode = MANUAL`; PLAN-08g: also the member's `first-payment` of a `MANUAL` store awaiting its first payment (7.13.3), just before E22 | `TRIALING`, `ACTIVE`; PLAN-08g: `AWAITING_PAYMENT` (`MANUAL`, payment `NONE`) | unchanged, `billingMode = PAYSTACK` (PLAN-08g: in the active environment, plan, interval and locked price kept) | `NONE` -> `CURRENT` (PLAN-08g: `AWAITING_PAYMENT` stays `NONE`) | unchanged (`LOCKED` stays `LOCKED`) |
| E20 | `TRIAL_NO_CARD_REACHED` | job at `trialEndsAt` for a `MANUAL` tenant without a card (O4) | `TRIALING` (`MANUAL`) | `PAST_DUE`, reason `NO_CARD` | `FAILED` | `GRACE` |
| E21 | `AWAITING_PAYMENT_STARTED` | PLAN-07a: provisioning complete with a card, no trial (plan `trialDays` 0 or trial withheld, 5.7); PLAN-08c: also provisioning WITHOUT the card step when the plan has `trialDays` 0 and a price above 0 (7.13.1) | none | `AWAITING_PAYMENT` (plan, interval chosen at signup (PLAN-08h; `MONTHLY` by default), locked price, `billingMode = PAYSTACK` with the card step, `MANUAL` without it, no period, no `nextBillingAt`) | `NONE` | `LOCKED` |
| E22 | `FIRST_PAYMENT_STARTED` | PLAN-07a: member `first-payment` about to send the charge | `AWAITING_PAYMENT` (`paymentStatus` not `PENDING`, `billingMode = PAYSTACK`) | `AWAITING_PAYMENT` | `PENDING` | `LOCKED` |
| E23 | `FIRST_PAYMENT_FAILED` | verified decline of the first charge (member call, webhook, reconciliation) | `AWAITING_PAYMENT` (`PENDING`) | `AWAITING_PAYMENT` (no grace, no retry schedule) | `FAILED` | `LOCKED` |
| E24 | `FIRST_PAYMENT_SUCCEEDED` | verified success of the first (`sb`) charge; also at once at provisioning for a plan priced 0 | `AWAITING_PAYMENT` | `ACTIVE`; period `[paidAt, paidAt + interval)`, new anchor, `nextBillingAt` = period end | `CURRENT` | `FULL` (unless E15 applies: an admin restriction kept by `PAID_PLAN_ASSIGNED`, PLAN-08f) |

Diagram (lifecycle only; the other two fields move as in the table):

```
          E1                 E2 (charge ok at trial end)
 (none) ------> TRIALING ------------------------------> ACTIVE <------+
                  |  \                                     |  ^  \      | E8 settled (retry / member / webhook)
        E11 flag  |   \ E5 (first charge failed)           |  |   \ E4  |
        at trial  |    +--------------------------------+  |  |    renewal ok
        end       v                                     v  |  |
              CANCELED <---- E11 (flag set at period/grace end, CANCEL_NOW) ---- PAST_DUE  (E6 retries, E7 grace expiry: access READ_ONLY)
                 ^  \                                      ^
     E13 resub   |   +-- E13 --> ACTIVE                    +-- E5 from ACTIVE (renewal failed)
                 |
              EXPIRED <---- E12 (manual term over)          COMPLIMENTARY: E16 any -> ACTIVE(comp), E17 -> ACTIVE (card) or PAST_DUE/NO_CARD
```

**`PAID_PLAN_ASSIGNED` (PLAN-08f, owner decision 2026-12-03; not a row of the E1..E24 table, like the console's `ADMIN_ACTIVATED`).** Raised only by the PLAN-01 bridge (`PUT /platform/tenants/{slug}/plan`) when a FREE store moves onto a PAID plan (7.13.7). From `ACTIVE`, `billingMode MANUAL`, not `complimentary` (a store that pays 0, 7.13.7), to `AWAITING_PAYMENT` / payment `NONE` / access `LOCKED` on the new plan, interval `MONTHLY`, the price locked at the move, no trial, period, grace or `nextBillingAt`, no pending change, flags cleared except an admin restriction (`manualRestriction` is kept, and E24 then opens the store `READ_ONLY`, review S-M1); `billingMode PAYSTACK` in the active environment while billing is on, `MANUAL` without an environment while it is off. Every other source state is an `IllegalBillingTransitionException`. From there the E22 / E23 / E24 rows apply exactly as after E21. The console `timeline` shows the event code `PAID_PLAN_ASSIGNED`.

Examples of combined states (every example in this document that carries a `state` also satisfies section 3.1; `check_examples.py` verifies it):

- **Scheduled cancellation but still ACTIVE / FULL**: `lifecycleStatus ACTIVE`, `cancelAtPeriodEnd true`, `paymentStatus CURRENT`, `accessState FULL` (example `summary-cancel-scheduled`, section 9.1).
- **PAST_DUE + RETRYING + GRACE**: the first renewal charge failed, retries are scheduled, access is still full with reminders (example `summary-grace`).
- **PAST_DUE + FAILED + READ_ONLY**: grace over, unpaid (example `summary-read-only`).
- **PAST_DUE + PENDING + GRACE**: a retry or "update card and retry" charge is in flight (example `card-verify-result-retry-started`).
- **ACTIVE + CURRENT + READ_ONLY** with `manualRestriction`: an admin restriction (example `action-result-restrict`).

**Complimentary subscriptions** accept no event except E16 (re-grant), E17 and E13-free exits: an admin action that would apply E3, E9, E11 or E15 to a complimentary subscription (`CHANGE_PLAN` with `charge: true`, `RETRY_PAYMENT_NOW`, `CANCEL_AT_PERIOD_END`, `CANCEL_NOW`, `RESTRICT`) is refused with `409 ACTION_NOT_ALLOWED` ("end the complimentary plan first", 7.9). The set of actions legal for the current state is returned by the server as `allowedActions` on the subscription detail (11.2), computed by the same state function, so the console never derives it.

### 3.3 Who writes what

| Writer | Writes |
|---|---|
| `SubscriptionStateService` | the ONLY writer of `tenant_subscriptions` and of the `tenants` projection columns `subscription_status`, `trial_ends_at`, `access_state`, `billing_managed` (an architecture test enforces it). Callers (jobs, webhook worker, member API, admin API, the PLAN-01 bridge) submit events; the service validates the transition, writes, audits and publishes |
| billing job (trial conversion, renewals, retries, grace expiry, reminders) | E2-E8, E11, E12, E17, E20 |
| webhook worker and reconciliation | E2, E4, E5, E6, E8, E23, E24 and payment row transitions, always after `verify` (section 12) |
| member API | E3, E9, E10, E13, E14, E19, E22 (PLAN-07a) |
| provisioning (card step) | E1, or E21 when no trial applies (then E24 at once for a plan priced 0) |
| provisioning (no card step, PLAN-08c) | E21 (`MANUAL`) when the plan has `trialDays` 0 and a price above 0; PLAN-08d: a `MANUAL` `ACTIVE` row (bridge activation by `SYSTEM`, no dates) when the plan has `trialDays` 0 and price 0; otherwise the pre-billing trial rule |
| platform admin API | E9-E19 via `actions`, `complimentary`, refunds (the refund itself changes no state, section 7.10) |
| the PLAN-01 bridge `PUT /platform/tenants/{slug}/plan` | only for `MANUAL` tenants, routed through the service and audited as MANUAL; `409 BILLING_MANAGED` for a tenant with `billingMode = PAYSTACK` and a live subscription (O22), also while `AWAITING_PAYMENT` (PLAN-07a); PLAN-08f: `PAID_PLAN_ASSIGNED` when a free store moves onto a paid plan (7.13.7); every plan move on an `ACTIVE` `MANUAL` row writes the target plan's current catalog price as the locked price (review Q-1); a plan move on any other `MANUAL` row (a trial, a NO_CARD grace, an ended row) clears it, so the row follows the catalog (review Q-2) |

### 3.4 Mapping to the existing projection and to `readOnly` ([plans.md](plans.md) section 13)

| `lifecycleStatus` | `tenants.subscription_status` (unchanged enum, so PLAN-02 and the PLAN-04 console keep working) |
|---|---|
| `TRIALING` | `TRIALING` |
| `ACTIVE` | `ACTIVE` |
| `PAST_DUE`, `AWAITING_PAYMENT` (PLAN-07a: the enum is unchanged; "owes money, not running") | `PAST_DUE` |
| `CANCELED`, `EXPIRED` | `CANCELED` |

`tenants.access_state` and `tenants.billing_managed` (`billingMode = PAYSTACK`) are new projection columns. `readOnly` of `GET /api/v1/admin/subscription` stays computed per request, never cached, and becomes:

```
readOnly = (accessState == READ_ONLY)
        OR (NOT billingManaged AND ( status == CANCELED OR (status == TRIALING AND trialEndsAt != null AND now >= trialEndsAt) ))
```

so a billing-managed tenant whose trial just ended is NOT read-only (the instant a trial ends the system charges, it does not restrict: M1); a `GRACE` tenant is not read-only; `MANUAL` tenants and tenants without a subscription row keep the pre-billing rule unchanged. (Monitoring: the trial-conversion lag metric alerts when a billing-managed trial is overdue for more than a few rounds.) A store `AWAITING_PAYMENT` (access `LOCKED`, billing-managed) is not `readOnly` either: the lock is a separate, stronger rule enforced before any controller (7.13.2) and lifted, without any write, while billing is off or our own Paystack keys are not verified.
Every plans.md section 13 example still holds. Platform tenant summaries gain the keys of [platform-tenants.md](platform-tenants.md#billing-fields-bill-00).

The keys added to every platform tenant summary object (list rows, detail, the `tenant` of an action response, the answer of `PUT .../plan`; [platform-tenants.md](platform-tenants.md#billing-fields-bill-00)), shown as a fragment of the object (a tenant with a running subscription, and one in grace):

<!-- fragment: tenant-billing-fields TenantBillingFields -->
```json
{
  "billingStatus": "ACTIVE",
  "accessState": "FULL",
  "paymentStatus": "CURRENT",
  "cardOnFile": true,
  "billingMode": "PAYSTACK"
}
```

<!-- fragment: tenant-billing-fields-grace TenantBillingFields -->
```json
{
  "billingStatus": "PAST_DUE",
  "accessState": "GRACE",
  "paymentStatus": "RETRYING",
  "cardOnFile": true,
  "billingMode": "PAYSTACK"
}
```

## 4. Platform billing settings and Paystack credentials (FR-08, FR-09, FR-13, FR-14, FR-21, 4.6)

Master tables: `billing_settings` (ONE row, enforced by a constraint, `version` optimistic lock, `updated_at`, `updated_by`) and `billing_paystack_credentials` (one row per environment). All SUPER_ADMIN only
(class `@PreAuthorize("hasRole('SUPER_ADMIN')")` plus the matcher; anonymous and tenant tokens `401`, non-SUPER_ADMIN platform admin `403`). Nothing below is hard-coded in code: every number is data (4.6, D2).
Credentials are **separate from the per-shop gateway configuration** (`PaymentGatewayConfig*`, `TenantPaymentGatewayProvider`): no billing code path reads or writes a shop's gateway config (D5).

### 4.1 Settings

`GET /api/v1/platform/billing/settings` returns `{ settings, version, updatedAt, updatedBy, credentials[2] }`. `PUT` takes every setting plus the `version` read (full replace; `BillingSettingsRequest`) and returns the same shape.
The seed (migration) is the **Default** column; identity fields are `null` until the owner supplies them (D4). Validation failures are the `400` field map (`{"description": "Validation failed", "data": {"<field>": "<message>"}}`, field = JSON property, list items indexed `retryOffsetsDays[1]`).

| Field | Type | Default | Bounds and rules | Message on violation |
|---|---|---|---|---|
| `billingEnabled` | boolean | `false` | master switch. `true` only when the active environment's credentials are `VERIFIED`. `false`: the platform behaves as before BILL (no card step, no charges, no reminders, billing endpoints answer `409 BILLING_NOT_CONFIGURED` except `summary`) | `billing cannot be enabled until the active environment's credentials are verified` |
| `activeEnvironment` | `TEST` \| `LIVE` | `TEST` | only an environment whose credentials are `VERIFIED` | `the environment's credentials are not verified` |
| `cardRequiredAtSignup` | boolean | `true` | effective only when `billingEnabled` and the active credentials are `VERIFIED` (D1) | |
| `graceDays` | integer | `7` | 0..60; 0 = no grace, access is restricted at the first failure (and `retryOffsetsDays` must be empty) | `must be between 0 and 60` |
| `retryOffsetsDays` | integer[] | `[1,3,5]` | 0..6 entries, strictly ascending, each >= 1 and <= `graceDays`; days after the FIRST failure | `must be strictly ascending, at most 6 values, each between 1 and graceDays` |
| `retryTimeOfDayUtc` | `HH:mm` \| null | `null` | `null` = the time of day of the original attempt | `must be HH:mm (00:00 to 23:59)` |
| `trialReminderDaysBefore` | integer[] | `[3,1]` | 0..5 distinct values 1..60 (days before the trial ends). "Trial ends today" is separate and always on (switch it off with `emailEnabled`) | `must be at most 5 distinct values between 1 and 60` |
| `renewalReminderDaysBefore` | integer[] | `[3]` | 0..5 distinct values 1..60 | same |
| `priceChangeNoticeDays` | integer | `30` | 0..365; 0 = a price change applies at the next renewal without notice (O8) | `must be between 0 and 365` |
| `graceReminderOffsetsDays` | integer[] | `[1,3,5]` | 0..6 distinct values 1..60, days after the first failure (default: the retry days) | `must be at most 6 distinct values between 1 and 60` |
| `graceEndingReminderDaysBefore` | integer[] | `[1]` | 0..3 distinct values 1..60, days before grace ends (the board's "plus 1 day before grace ends"; split out so it survives a `graceDays` change) | `must be at most 3 distinct values between 1 and 60` |
| `emailEnabled` | object | every key `true` | exactly one boolean per `NotificationKind` (section 16); in-app banners are not affected | `must contain exactly the notification kinds` |
| `invoiceNumberFormat` | string | `SUB-{YYYY}-{NNNNNN}` | 8..40 chars of `A-Za-z0-9 / _ . - { }` (no spaces), must contain `{YYYY}` AND `{NNNNNN}` (the counter resets each year, so a format without the year would issue the same number again every January); tokens `{YYYY}` (year of issue, UTC) and `{NNNNNN}` (counter, zero-padded to 6, grows beyond 6 digits when needed); no other braces | `must contain {YYYY} and {NNNNNN} and only letters, digits and - / _ . { }` |
| `receiptNumberFormat` | string | `REC-{YYYY}-{NNNNNN}` | same | same |
| `creditNoteNumberFormat` | string | `CN-{YYYY}-{NNNNNN}` | same; the three formats must differ in their literal part (so numbers never collide); a format that CHANGES must not match any number already issued as another document type | `formats must differ`, `would reuse numbers already issued as another document type` |
| `businessName` | string \| null | `null` | plain text 1..120 (blank is stored as `null`) | `must be 1 to 120 characters of plain text` |
| `businessAddress` | string \| null | `null` | plain text 1..300 | same style |
| `businessTin` | string \| null | `null` | plain text 1..40 | same style |
| `businessEmail` | string \| null | `null` | plain text, e-mail syntax, <= 254 | `must be an e-mail address` |
| `businessPhone` | string \| null | `null` | plain text 1..40 | |
| `taxLabel` | string \| null | `null` | plain text 1..40 (for example a name of a tax; none is assumed) | |
| `taxRateBps` | integer \| null | `null` | 0..10000; `null` = no tax line on any document (D4, O9) | `must be between 0 and 10000` |
| `taxInclusive` | boolean | `true` | `true`: prices are final and the tax is extracted; `false`: tax is added to the price (section 6.6) | |
| `invoiceFooterText` | string \| null | `null` | plain text 1..500 | |
| `attachPdfToEmail` | boolean | `false` | attach the PDF to document e-mails (O18) | |
| `cardVerificationAmountPesewas` | integer | `100` | 100..100,000 (GHS 1 to 1,000); charged and refunded at once to authorize a card (O1) | `must be between 100 and 100000` |
| `allowedChannels` | string[] | `["card"]` | 1..6 distinct of `card`, `mobile_money`, `bank`, `ussd`, `qr`, `bank_transfer`: the channels offered on the hosted checkout | `must be 1 to 6 distinct channels` |
| `recurringChannels` | string[] | `["card"]` | non-empty subset of `allowedChannels`: the channels whose authorizations may be charged off-session (O2 final: card only, section 20.1) | `must be a non-empty subset of allowedChannels` |
| `reconcileIntervalMinutes` | integer | `15` | 5..1440 | `must be between 5 and 1440` |
| `reconcileLookbackHours` | integer | `48` | 1..720 | `must be between 1 and 720` |
| `reconcileFullScanDays` | integer | `30` | 1..365 (nightly full scan window) | `must be between 1 and 365` |
| `billingRunIntervalSeconds` | integer | `60` | 10..3600 | `must be between 10 and 3600` |
| `webhookIpAllowlistEnabled` | boolean | `false` | HMAC is the control (O29); when `true`, `webhookIpAllowlist` must be non-empty | `provide at least one address` |
| `webhookIpAllowlist` | string[] | `[]` | <= 20 IPv4/IPv6 addresses or CIDR blocks | `must be IP addresses or CIDR blocks` |
| `refundMaxDays` | integer | `90` | 1..365: a refund is allowed this many days after `paidAt` (O11) | `must be between 1 and 365` |
| `refundConfirmThresholdPesewas` | integer | `100000` (GHS 1,000) | 0..100,000,000: a refund ABOVE this amount needs the second confirmation `confirmAmountPesewas` (the amount typed again, 7.10); 0 = every refund | `must be between 0 and 100000000` |
| `cardTokenRetentionDaysAfterEnd` | integer | `7` | 0..365: days after a subscription ENDS before its card authorization is deactivated at Paystack and its encrypted code erased (9.5.1) | `must be between 0 and 365` |
| `oneTrialPerCard` | boolean | `true` | a card (hash of the Paystack fingerprint) or owner e-mail that already had a trial in the same environment gets NO free trial (5.7) | |
| `cardAttemptsPerEmailPerDay` | integer | `5` | 1..50: checkout initializations per owner e-mail per UTC day on the public card step (5.8) | `must be between 1 and 50` |
| `cardDeclineAlertThresholdPerHour` | integer | `20` | 1..10,000: platform-wide `CARD_AUTH_FAILED` per hour that raises the admin alert (5.8) | `must be between 1 and 10000` |
| `cardSetupStopThresholdPerHour` | integer | `100` | 1..100,000: platform-wide card DECLINES per hour (not initializations) above which NEW card setup tokens are no longer issued until a SUPER_ADMIN resumes (5.8); must be >= the alert threshold | `must be between 1 and 100000 and at least the alert threshold` |

**Field bounds come from the contract, not from a runtime call.** The bounds, defaults and messages above exist only in this table and in `billing.schema.json`; the console (BILL-FE-01) takes them from the schema or types generated from it and never fetches them from the API. The server stays the authority and repeats every check.

**Number previews.** `BillingSettingsView.numberPreviews` is read-only and server-computed: the number each SAVED format would issue next, from the current counters of the year of now (UTC), for example `SUB-2026-000001`. For UNSAVED edits the console calls `POST /api/v1/platform/billing/settings/number-preview` (SUPER_ADMIN, no state change, no counter is consumed) with any subset of the three formats and shows the returned strings; it never renders `{YYYY}` or `{NNNNNN}` itself. A format that violates 4.1 is the `400` field map. Formats not sent use the saved ones.

### 4.2 Cross-field rules (server only; each has a 400 example or a table row)

1. `retryOffsetsDays` strictly ascending and every value `<= graceDays` (`graceDays = 0` therefore allows only `[]`).
2. `activeEnvironment` must name an environment with status `VERIFIED`; `billingEnabled = true` requires the active environment `VERIFIED`. Turning `billingEnabled` off or switching the environment while subscriptions exist is allowed; subscriptions keep their own environment (a LIVE subscription is never charged with TEST keys and vice versa; switching to LIVE means every member authorizes a card again, O17).
3. `recurringChannels` is a subset of `allowedChannels`.
4. The three number formats are valid and distinct in their literal part. Changing a format affects only documents issued afterwards.
5. `taxRateBps` set with `taxLabel` `null`: the tax line is rendered with the neutral label `Tax`; a blank label is never rendered (the PDF renderer and the JSON agree).
6. `cardSetupStopThresholdPerHour >= cardDeclineAlertThresholdPerHour`.
7. **LIVE needs its own encryption key (Security Low 1).** Switching `activeEnvironment` to `LIVE`, or setting `billingEnabled = true` while `LIVE` is active, is refused (`400`, field `activeEnvironment` or `billingEnabled`) unless a separate `billing.encryption.key` is configured on the server; the fallback to `platform.encryption.key` is allowed for `TEST` only. The message is `LIVE needs its own billing.encryption.key (set it on the server; the platform key fallback is not allowed for LIVE)`.

<!-- example: settings-defaults response BillingSettingsEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "settings": {
      "billingEnabled": false,
      "activeEnvironment": "TEST",
      "cardRequiredAtSignup": true,
      "graceDays": 7,
      "retryOffsetsDays": [
        1,
        3,
        5
      ],
      "retryTimeOfDayUtc": null,
      "trialReminderDaysBefore": [
        3,
        1
      ],
      "renewalReminderDaysBefore": [
        3
      ],
      "priceChangeNoticeDays": 30,
      "graceReminderOffsetsDays": [
        1,
        3,
        5
      ],
      "graceEndingReminderDaysBefore": [
        1
      ],
      "emailEnabled": {
        "TRIAL_REMINDER": true,
        "TRIAL_ENDS_TODAY": true,
        "TRIAL_ENDED": true,
        "PAYMENT_SUCCEEDED": true,
        "PAYMENT_FAILED": true,
        "RETRY_SCHEDULED": true,
        "GRACE_STARTED": true,
        "GRACE_REMINDER": true,
        "GRACE_ENDING": true,
        "ACCESS_RESTRICTED": true,
        "ACCESS_RESTORED": true,
        "RENEWAL_REMINDER": true,
        "UPGRADE_APPLIED": true,
        "DOWNGRADE_SCHEDULED": true,
        "DOWNGRADE_APPLIED": true,
        "CANCELLATION_SCHEDULED": true,
        "CANCELLATION_REVERSED": true,
        "SUBSCRIPTION_ENDED": true,
        "INVOICE_AVAILABLE": true,
        "REFUND_ISSUED": true,
        "PRICE_CHANGE_NOTICE": true,
        "COMPLIMENTARY_STARTED": true,
        "COMPLIMENTARY_ENDING": true,
        "COMPLIMENTARY_ENDED": true,
        "CARD_EXPIRING": true,
        "CARD_UPDATED": true,
        "FIRST_PAYMENT_REQUIRED": true
      },
      "invoiceNumberFormat": "SUB-{YYYY}-{NNNNNN}",
      "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
      "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
      "businessName": null,
      "businessAddress": null,
      "businessTin": null,
      "businessEmail": null,
      "businessPhone": null,
      "taxLabel": null,
      "taxRateBps": null,
      "taxInclusive": true,
      "invoiceFooterText": null,
      "attachPdfToEmail": false,
      "cardVerificationAmountPesewas": 100,
      "allowedChannels": [
        "card"
      ],
      "recurringChannels": [
        "card"
      ],
      "reconcileIntervalMinutes": 15,
      "reconcileLookbackHours": 48,
      "reconcileFullScanDays": 30,
      "billingRunIntervalSeconds": 60,
      "webhookIpAllowlistEnabled": false,
      "webhookIpAllowlist": [],
      "refundMaxDays": 90,
      "cardTokenRetentionDaysAfterEnd": 7,
      "oneTrialPerCard": true,
      "cardAttemptsPerEmailPerDay": 5,
      "cardDeclineAlertThresholdPerHour": 20,
      "cardSetupStopThresholdPerHour": 100,
      "refundConfirmThresholdPesewas": 100000
    },
    "version": 0,
    "updatedAt": null,
    "updatedBy": null,
    "credentials": [
      {
        "environment": "TEST",
        "configured": false,
        "status": "UNSET",
        "publicKeyLast4": null,
        "secretKeyLast4": null,
        "verifiedAt": null,
        "failureCode": null,
        "lastWebhookAt": null,
        "lastWebhookOkAt": null,
        "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/test",
        "version": 0,
        "updatedAt": null,
        "updatedBy": null
      },
      {
        "environment": "LIVE",
        "configured": false,
        "status": "UNSET",
        "publicKeyLast4": null,
        "secretKeyLast4": null,
        "verifiedAt": null,
        "failureCode": null,
        "lastWebhookAt": null,
        "lastWebhookOkAt": null,
        "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/live",
        "version": 0,
        "updatedAt": null,
        "updatedBy": null
      }
    ],
    "numberPreviews": {
      "INVOICE": "SUB-2026-000001",
      "RECEIPT": "REC-2026-000001",
      "CREDIT_NOTE": "CN-2026-000001"
    },
    "health": {
      "paused": false,
      "reason": null,
      "since": null,
      "affectedSubscriptions": 0
    }
  }
}
```

<!-- example: settings-configured response BillingSettingsEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "settings": {
      "billingEnabled": true,
      "activeEnvironment": "TEST",
      "cardRequiredAtSignup": true,
      "graceDays": 10,
      "retryOffsetsDays": [
        1,
        3,
        5,
        8
      ],
      "retryTimeOfDayUtc": null,
      "trialReminderDaysBefore": [
        3,
        1
      ],
      "renewalReminderDaysBefore": [
        3
      ],
      "priceChangeNoticeDays": 30,
      "graceReminderOffsetsDays": [
        1,
        3,
        5
      ],
      "graceEndingReminderDaysBefore": [
        1
      ],
      "emailEnabled": {
        "TRIAL_REMINDER": true,
        "TRIAL_ENDS_TODAY": true,
        "TRIAL_ENDED": true,
        "PAYMENT_SUCCEEDED": true,
        "PAYMENT_FAILED": true,
        "RETRY_SCHEDULED": true,
        "GRACE_STARTED": true,
        "GRACE_REMINDER": true,
        "GRACE_ENDING": true,
        "ACCESS_RESTRICTED": true,
        "ACCESS_RESTORED": true,
        "RENEWAL_REMINDER": true,
        "UPGRADE_APPLIED": true,
        "DOWNGRADE_SCHEDULED": true,
        "DOWNGRADE_APPLIED": true,
        "CANCELLATION_SCHEDULED": true,
        "CANCELLATION_REVERSED": true,
        "SUBSCRIPTION_ENDED": true,
        "INVOICE_AVAILABLE": true,
        "REFUND_ISSUED": true,
        "PRICE_CHANGE_NOTICE": true,
        "COMPLIMENTARY_STARTED": true,
        "COMPLIMENTARY_ENDING": true,
        "COMPLIMENTARY_ENDED": true,
        "CARD_EXPIRING": true,
        "CARD_UPDATED": true,
        "FIRST_PAYMENT_REQUIRED": true
      },
      "invoiceNumberFormat": "SUB-{YYYY}-{NNNNNN}",
      "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
      "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
      "businessName": null,
      "businessAddress": null,
      "businessTin": null,
      "businessEmail": null,
      "businessPhone": null,
      "taxLabel": null,
      "taxRateBps": null,
      "taxInclusive": true,
      "invoiceFooterText": null,
      "attachPdfToEmail": false,
      "cardVerificationAmountPesewas": 100,
      "allowedChannels": [
        "card"
      ],
      "recurringChannels": [
        "card"
      ],
      "reconcileIntervalMinutes": 15,
      "reconcileLookbackHours": 48,
      "reconcileFullScanDays": 30,
      "billingRunIntervalSeconds": 60,
      "webhookIpAllowlistEnabled": false,
      "webhookIpAllowlist": [],
      "refundMaxDays": 90,
      "cardTokenRetentionDaysAfterEnd": 7,
      "oneTrialPerCard": true,
      "cardAttemptsPerEmailPerDay": 5,
      "cardDeclineAlertThresholdPerHour": 20,
      "cardSetupStopThresholdPerHour": 100,
      "refundConfirmThresholdPesewas": 100000
    },
    "version": 4,
    "updatedAt": "2026-11-29T09:10:00Z",
    "updatedBy": "admin@example.test",
    "credentials": [
      {
        "environment": "TEST",
        "configured": true,
        "status": "VERIFIED",
        "publicKeyLast4": "Qx7Z",
        "secretKeyLast4": "k3Pd",
        "verifiedAt": "2026-11-29T08:00:00Z",
        "failureCode": null,
        "lastWebhookAt": "2026-11-29T08:05:12Z",
        "lastWebhookOkAt": "2026-11-29T08:05:12Z",
        "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/test",
        "version": 2,
        "updatedAt": "2026-11-29T07:58:30Z",
        "updatedBy": "admin@example.test"
      },
      {
        "environment": "LIVE",
        "configured": false,
        "status": "UNSET",
        "publicKeyLast4": null,
        "secretKeyLast4": null,
        "verifiedAt": null,
        "failureCode": null,
        "lastWebhookAt": null,
        "lastWebhookOkAt": null,
        "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/live",
        "version": 0,
        "updatedAt": null,
        "updatedBy": null
      }
    ],
    "numberPreviews": {
      "INVOICE": "SUB-2026-000001",
      "RECEIPT": "REC-2026-000001",
      "CREDIT_NOTE": "CN-2026-000001"
    },
    "health": {
      "paused": false,
      "reason": null,
      "since": null,
      "affectedSubscriptions": 0
    }
  }
}
```

While billing is paused by a platform fault the settings view carries the loud indicator:

<!-- example: settings-health-paused response BillingSettingsEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "settings": {
      "billingEnabled": false,
      "activeEnvironment": "TEST",
      "cardRequiredAtSignup": true,
      "graceDays": 10,
      "retryOffsetsDays": [
        1,
        3,
        5,
        8
      ],
      "retryTimeOfDayUtc": null,
      "trialReminderDaysBefore": [
        3,
        1
      ],
      "renewalReminderDaysBefore": [
        3
      ],
      "priceChangeNoticeDays": 30,
      "graceReminderOffsetsDays": [
        1,
        3,
        5
      ],
      "graceEndingReminderDaysBefore": [
        1
      ],
      "emailEnabled": {
        "TRIAL_REMINDER": true,
        "TRIAL_ENDS_TODAY": true,
        "TRIAL_ENDED": true,
        "PAYMENT_SUCCEEDED": true,
        "PAYMENT_FAILED": true,
        "RETRY_SCHEDULED": true,
        "GRACE_STARTED": true,
        "GRACE_REMINDER": true,
        "GRACE_ENDING": true,
        "ACCESS_RESTRICTED": true,
        "ACCESS_RESTORED": true,
        "RENEWAL_REMINDER": true,
        "UPGRADE_APPLIED": true,
        "DOWNGRADE_SCHEDULED": true,
        "DOWNGRADE_APPLIED": true,
        "CANCELLATION_SCHEDULED": true,
        "CANCELLATION_REVERSED": true,
        "SUBSCRIPTION_ENDED": true,
        "INVOICE_AVAILABLE": true,
        "REFUND_ISSUED": true,
        "PRICE_CHANGE_NOTICE": true,
        "COMPLIMENTARY_STARTED": true,
        "COMPLIMENTARY_ENDING": true,
        "COMPLIMENTARY_ENDED": true,
        "CARD_EXPIRING": true,
        "CARD_UPDATED": true,
        "FIRST_PAYMENT_REQUIRED": true
      },
      "invoiceNumberFormat": "SUB-{YYYY}-{NNNNNN}",
      "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
      "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
      "businessName": null,
      "businessAddress": null,
      "businessTin": null,
      "businessEmail": null,
      "businessPhone": null,
      "taxLabel": null,
      "taxRateBps": null,
      "taxInclusive": true,
      "invoiceFooterText": null,
      "attachPdfToEmail": false,
      "cardVerificationAmountPesewas": 100,
      "allowedChannels": [
        "card"
      ],
      "recurringChannels": [
        "card"
      ],
      "reconcileIntervalMinutes": 15,
      "reconcileLookbackHours": 48,
      "reconcileFullScanDays": 30,
      "billingRunIntervalSeconds": 60,
      "webhookIpAllowlistEnabled": false,
      "webhookIpAllowlist": [],
      "refundMaxDays": 90,
      "cardTokenRetentionDaysAfterEnd": 7,
      "oneTrialPerCard": true,
      "cardAttemptsPerEmailPerDay": 5,
      "cardDeclineAlertThresholdPerHour": 20,
      "cardSetupStopThresholdPerHour": 100,
      "refundConfirmThresholdPesewas": 100000
    },
    "version": 6,
    "updatedAt": "2027-01-12T08:00:00Z",
    "updatedBy": "admin@example.test",
    "credentials": [
      {
        "environment": "TEST",
        "configured": true,
        "status": "VERIFIED",
        "publicKeyLast4": "Qx7Z",
        "secretKeyLast4": "k3Pd",
        "verifiedAt": "2026-11-29T08:00:00Z",
        "failureCode": null,
        "lastWebhookAt": "2026-11-29T08:05:12Z",
        "lastWebhookOkAt": "2026-11-29T08:05:12Z",
        "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/test",
        "version": 2,
        "updatedAt": "2026-11-29T07:58:30Z",
        "updatedBy": "admin@example.test"
      },
      {
        "environment": "LIVE",
        "configured": false,
        "status": "UNSET",
        "publicKeyLast4": null,
        "secretKeyLast4": null,
        "verifiedAt": null,
        "failureCode": null,
        "lastWebhookAt": null,
        "lastWebhookOkAt": null,
        "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/live",
        "version": 0,
        "updatedAt": null,
        "updatedBy": null
      }
    ],
    "numberPreviews": {
      "INVOICE": "SUB-2027-000001",
      "RECEIPT": "REC-2027-000001",
      "CREDIT_NOTE": "CN-2027-000001"
    },
    "health": {
      "paused": true,
      "reason": "BILLING_DISABLED",
      "since": "2027-01-12T08:00:00Z",
      "affectedSubscriptions": 12
    }
  }
}
```

`PUT` (the request below saves grace 7 days, the identity name, a tax label and an illustrative 15% rate; real values come from the owner):

<!-- example: settings-update-request valid BillingSettingsRequest -->
```json
{
  "billingEnabled": true,
  "activeEnvironment": "TEST",
  "cardRequiredAtSignup": true,
  "graceDays": 7,
  "retryOffsetsDays": [
    1,
    3,
    5
  ],
  "retryTimeOfDayUtc": null,
  "trialReminderDaysBefore": [
    3,
    1
  ],
  "renewalReminderDaysBefore": [
    3
  ],
  "priceChangeNoticeDays": 30,
  "graceReminderOffsetsDays": [
    1,
    3,
    5
  ],
  "graceEndingReminderDaysBefore": [
    1
  ],
  "emailEnabled": {
    "TRIAL_REMINDER": true,
    "TRIAL_ENDS_TODAY": true,
    "TRIAL_ENDED": true,
    "PAYMENT_SUCCEEDED": true,
    "PAYMENT_FAILED": true,
    "RETRY_SCHEDULED": true,
    "GRACE_STARTED": true,
    "GRACE_REMINDER": true,
    "GRACE_ENDING": true,
    "ACCESS_RESTRICTED": true,
    "ACCESS_RESTORED": true,
    "RENEWAL_REMINDER": true,
    "UPGRADE_APPLIED": true,
    "DOWNGRADE_SCHEDULED": true,
    "DOWNGRADE_APPLIED": true,
    "CANCELLATION_SCHEDULED": true,
    "CANCELLATION_REVERSED": true,
    "SUBSCRIPTION_ENDED": true,
    "INVOICE_AVAILABLE": true,
    "REFUND_ISSUED": true,
    "PRICE_CHANGE_NOTICE": true,
    "COMPLIMENTARY_STARTED": true,
    "COMPLIMENTARY_ENDING": true,
    "COMPLIMENTARY_ENDED": true,
    "CARD_EXPIRING": true,
    "CARD_UPDATED": true,
    "FIRST_PAYMENT_REQUIRED": true
  },
  "invoiceNumberFormat": "SUB-{YYYY}-{NNNNNN}",
  "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
  "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
  "businessName": "Example Business Ltd",
  "businessAddress": null,
  "businessTin": null,
  "businessEmail": null,
  "businessPhone": null,
  "taxLabel": "VAT",
  "taxRateBps": 1500,
  "taxInclusive": true,
  "invoiceFooterText": null,
  "attachPdfToEmail": false,
  "cardVerificationAmountPesewas": 100,
  "allowedChannels": [
    "card"
  ],
  "recurringChannels": [
    "card"
  ],
  "reconcileIntervalMinutes": 15,
  "reconcileLookbackHours": 48,
  "reconcileFullScanDays": 30,
  "billingRunIntervalSeconds": 60,
  "webhookIpAllowlistEnabled": false,
  "webhookIpAllowlist": [],
  "refundMaxDays": 90,
  "cardTokenRetentionDaysAfterEnd": 7,
  "oneTrialPerCard": true,
  "cardAttemptsPerEmailPerDay": 5,
  "cardDeclineAlertThresholdPerHour": 20,
  "cardSetupStopThresholdPerHour": 100,
  "refundConfirmThresholdPesewas": 100000,
  "version": 4
}
```

<!-- example: settings-update-response response BillingSettingsEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "settings": {
      "billingEnabled": true,
      "activeEnvironment": "TEST",
      "cardRequiredAtSignup": true,
      "graceDays": 7,
      "retryOffsetsDays": [
        1,
        3,
        5
      ],
      "retryTimeOfDayUtc": null,
      "trialReminderDaysBefore": [
        3,
        1
      ],
      "renewalReminderDaysBefore": [
        3
      ],
      "priceChangeNoticeDays": 30,
      "graceReminderOffsetsDays": [
        1,
        3,
        5
      ],
      "graceEndingReminderDaysBefore": [
        1
      ],
      "emailEnabled": {
        "TRIAL_REMINDER": true,
        "TRIAL_ENDS_TODAY": true,
        "TRIAL_ENDED": true,
        "PAYMENT_SUCCEEDED": true,
        "PAYMENT_FAILED": true,
        "RETRY_SCHEDULED": true,
        "GRACE_STARTED": true,
        "GRACE_REMINDER": true,
        "GRACE_ENDING": true,
        "ACCESS_RESTRICTED": true,
        "ACCESS_RESTORED": true,
        "RENEWAL_REMINDER": true,
        "UPGRADE_APPLIED": true,
        "DOWNGRADE_SCHEDULED": true,
        "DOWNGRADE_APPLIED": true,
        "CANCELLATION_SCHEDULED": true,
        "CANCELLATION_REVERSED": true,
        "SUBSCRIPTION_ENDED": true,
        "INVOICE_AVAILABLE": true,
        "REFUND_ISSUED": true,
        "PRICE_CHANGE_NOTICE": true,
        "COMPLIMENTARY_STARTED": true,
        "COMPLIMENTARY_ENDING": true,
        "COMPLIMENTARY_ENDED": true,
        "CARD_EXPIRING": true,
        "CARD_UPDATED": true,
        "FIRST_PAYMENT_REQUIRED": true
      },
      "invoiceNumberFormat": "SUB-{YYYY}-{NNNNNN}",
      "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
      "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
      "businessName": "Example Business Ltd",
      "businessAddress": null,
      "businessTin": null,
      "businessEmail": null,
      "businessPhone": null,
      "taxLabel": "VAT",
      "taxRateBps": 1500,
      "taxInclusive": true,
      "invoiceFooterText": null,
      "attachPdfToEmail": false,
      "cardVerificationAmountPesewas": 100,
      "allowedChannels": [
        "card"
      ],
      "recurringChannels": [
        "card"
      ],
      "reconcileIntervalMinutes": 15,
      "reconcileLookbackHours": 48,
      "reconcileFullScanDays": 30,
      "billingRunIntervalSeconds": 60,
      "webhookIpAllowlistEnabled": false,
      "webhookIpAllowlist": [],
      "refundMaxDays": 90,
      "cardTokenRetentionDaysAfterEnd": 7,
      "oneTrialPerCard": true,
      "cardAttemptsPerEmailPerDay": 5,
      "cardDeclineAlertThresholdPerHour": 20,
      "cardSetupStopThresholdPerHour": 100,
      "refundConfirmThresholdPesewas": 100000
    },
    "version": 5,
    "updatedAt": "2026-11-29T09:20:00Z",
    "updatedBy": "admin@example.test",
    "credentials": [
      {
        "environment": "TEST",
        "configured": true,
        "status": "VERIFIED",
        "publicKeyLast4": "Qx7Z",
        "secretKeyLast4": "k3Pd",
        "verifiedAt": "2026-11-29T08:00:00Z",
        "failureCode": null,
        "lastWebhookAt": "2026-11-29T08:05:12Z",
        "lastWebhookOkAt": "2026-11-29T08:05:12Z",
        "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/test",
        "version": 2,
        "updatedAt": "2026-11-29T07:58:30Z",
        "updatedBy": "admin@example.test"
      },
      {
        "environment": "LIVE",
        "configured": false,
        "status": "UNSET",
        "publicKeyLast4": null,
        "secretKeyLast4": null,
        "verifiedAt": null,
        "failureCode": null,
        "lastWebhookAt": null,
        "lastWebhookOkAt": null,
        "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/live",
        "version": 0,
        "updatedAt": null,
        "updatedBy": null
      }
    ],
    "numberPreviews": {
      "INVOICE": "SUB-2026-000001",
      "RECEIPT": "REC-2026-000001",
      "CREDIT_NOTE": "CN-2026-000001"
    },
    "health": {
      "paused": false,
      "reason": null,
      "since": null,
      "affectedSubscriptions": 0
    }
  }
}
```

Invalid requests (each is rejected by the schema and by the server with `400`, nothing written):

<!-- example: settings-invalid-grace-days invalid BillingSettingsRequest 400 -->
```json
{
  "billingEnabled": false,
  "activeEnvironment": "TEST",
  "cardRequiredAtSignup": true,
  "graceDays": 61,
  "retryOffsetsDays": [
    1,
    3,
    5
  ],
  "retryTimeOfDayUtc": null,
  "trialReminderDaysBefore": [
    3,
    1
  ],
  "renewalReminderDaysBefore": [
    3
  ],
  "priceChangeNoticeDays": 30,
  "graceReminderOffsetsDays": [
    1,
    3,
    5
  ],
  "graceEndingReminderDaysBefore": [
    1
  ],
  "emailEnabled": {
    "TRIAL_REMINDER": true,
    "TRIAL_ENDS_TODAY": true,
    "TRIAL_ENDED": true,
    "PAYMENT_SUCCEEDED": true,
    "PAYMENT_FAILED": true,
    "RETRY_SCHEDULED": true,
    "GRACE_STARTED": true,
    "GRACE_REMINDER": true,
    "GRACE_ENDING": true,
    "ACCESS_RESTRICTED": true,
    "ACCESS_RESTORED": true,
    "RENEWAL_REMINDER": true,
    "UPGRADE_APPLIED": true,
    "DOWNGRADE_SCHEDULED": true,
    "DOWNGRADE_APPLIED": true,
    "CANCELLATION_SCHEDULED": true,
    "CANCELLATION_REVERSED": true,
    "SUBSCRIPTION_ENDED": true,
    "INVOICE_AVAILABLE": true,
    "REFUND_ISSUED": true,
    "PRICE_CHANGE_NOTICE": true,
    "COMPLIMENTARY_STARTED": true,
    "COMPLIMENTARY_ENDING": true,
    "COMPLIMENTARY_ENDED": true,
    "CARD_EXPIRING": true,
    "CARD_UPDATED": true,
    "FIRST_PAYMENT_REQUIRED": true
  },
  "invoiceNumberFormat": "SUB-{YYYY}-{NNNNNN}",
  "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
  "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
  "businessName": null,
  "businessAddress": null,
  "businessTin": null,
  "businessEmail": null,
  "businessPhone": null,
  "taxLabel": null,
  "taxRateBps": null,
  "taxInclusive": true,
  "invoiceFooterText": null,
  "attachPdfToEmail": false,
  "cardVerificationAmountPesewas": 100,
  "allowedChannels": [
    "card"
  ],
  "recurringChannels": [
    "card"
  ],
  "reconcileIntervalMinutes": 15,
  "reconcileLookbackHours": 48,
  "reconcileFullScanDays": 30,
  "billingRunIntervalSeconds": 60,
  "webhookIpAllowlistEnabled": false,
  "webhookIpAllowlist": [],
  "refundMaxDays": 90,
  "cardTokenRetentionDaysAfterEnd": 7,
  "oneTrialPerCard": true,
  "cardAttemptsPerEmailPerDay": 5,
  "cardDeclineAlertThresholdPerHour": 20,
  "cardSetupStopThresholdPerHour": 100,
  "refundConfirmThresholdPesewas": 100000,
  "version": 0
}
```

<!-- example: settings-invalid-duplicate-retry-days invalid BillingSettingsRequest 400 -->
```json
{
  "billingEnabled": false,
  "activeEnvironment": "TEST",
  "cardRequiredAtSignup": true,
  "graceDays": 7,
  "retryOffsetsDays": [
    1,
    3,
    3
  ],
  "retryTimeOfDayUtc": null,
  "trialReminderDaysBefore": [
    3,
    1
  ],
  "renewalReminderDaysBefore": [
    3
  ],
  "priceChangeNoticeDays": 30,
  "graceReminderOffsetsDays": [
    1,
    3,
    5
  ],
  "graceEndingReminderDaysBefore": [
    1
  ],
  "emailEnabled": {
    "TRIAL_REMINDER": true,
    "TRIAL_ENDS_TODAY": true,
    "TRIAL_ENDED": true,
    "PAYMENT_SUCCEEDED": true,
    "PAYMENT_FAILED": true,
    "RETRY_SCHEDULED": true,
    "GRACE_STARTED": true,
    "GRACE_REMINDER": true,
    "GRACE_ENDING": true,
    "ACCESS_RESTRICTED": true,
    "ACCESS_RESTORED": true,
    "RENEWAL_REMINDER": true,
    "UPGRADE_APPLIED": true,
    "DOWNGRADE_SCHEDULED": true,
    "DOWNGRADE_APPLIED": true,
    "CANCELLATION_SCHEDULED": true,
    "CANCELLATION_REVERSED": true,
    "SUBSCRIPTION_ENDED": true,
    "INVOICE_AVAILABLE": true,
    "REFUND_ISSUED": true,
    "PRICE_CHANGE_NOTICE": true,
    "COMPLIMENTARY_STARTED": true,
    "COMPLIMENTARY_ENDING": true,
    "COMPLIMENTARY_ENDED": true,
    "CARD_EXPIRING": true,
    "CARD_UPDATED": true,
    "FIRST_PAYMENT_REQUIRED": true
  },
  "invoiceNumberFormat": "SUB-{YYYY}-{NNNNNN}",
  "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
  "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
  "businessName": null,
  "businessAddress": null,
  "businessTin": null,
  "businessEmail": null,
  "businessPhone": null,
  "taxLabel": null,
  "taxRateBps": null,
  "taxInclusive": true,
  "invoiceFooterText": null,
  "attachPdfToEmail": false,
  "cardVerificationAmountPesewas": 100,
  "allowedChannels": [
    "card"
  ],
  "recurringChannels": [
    "card"
  ],
  "reconcileIntervalMinutes": 15,
  "reconcileLookbackHours": 48,
  "reconcileFullScanDays": 30,
  "billingRunIntervalSeconds": 60,
  "webhookIpAllowlistEnabled": false,
  "webhookIpAllowlist": [],
  "refundMaxDays": 90,
  "cardTokenRetentionDaysAfterEnd": 7,
  "oneTrialPerCard": true,
  "cardAttemptsPerEmailPerDay": 5,
  "cardDeclineAlertThresholdPerHour": 20,
  "cardSetupStopThresholdPerHour": 100,
  "refundConfirmThresholdPesewas": 100000,
  "version": 0
}
```

<!-- example: settings-invalid-number-format invalid BillingSettingsRequest 400 -->
```json
{
  "billingEnabled": false,
  "activeEnvironment": "TEST",
  "cardRequiredAtSignup": true,
  "graceDays": 7,
  "retryOffsetsDays": [
    1,
    3,
    5
  ],
  "retryTimeOfDayUtc": null,
  "trialReminderDaysBefore": [
    3,
    1
  ],
  "renewalReminderDaysBefore": [
    3
  ],
  "priceChangeNoticeDays": 30,
  "graceReminderOffsetsDays": [
    1,
    3,
    5
  ],
  "graceEndingReminderDaysBefore": [
    1
  ],
  "emailEnabled": {
    "TRIAL_REMINDER": true,
    "TRIAL_ENDS_TODAY": true,
    "TRIAL_ENDED": true,
    "PAYMENT_SUCCEEDED": true,
    "PAYMENT_FAILED": true,
    "RETRY_SCHEDULED": true,
    "GRACE_STARTED": true,
    "GRACE_REMINDER": true,
    "GRACE_ENDING": true,
    "ACCESS_RESTRICTED": true,
    "ACCESS_RESTORED": true,
    "RENEWAL_REMINDER": true,
    "UPGRADE_APPLIED": true,
    "DOWNGRADE_SCHEDULED": true,
    "DOWNGRADE_APPLIED": true,
    "CANCELLATION_SCHEDULED": true,
    "CANCELLATION_REVERSED": true,
    "SUBSCRIPTION_ENDED": true,
    "INVOICE_AVAILABLE": true,
    "REFUND_ISSUED": true,
    "PRICE_CHANGE_NOTICE": true,
    "COMPLIMENTARY_STARTED": true,
    "COMPLIMENTARY_ENDING": true,
    "COMPLIMENTARY_ENDED": true,
    "CARD_EXPIRING": true,
    "CARD_UPDATED": true,
    "FIRST_PAYMENT_REQUIRED": true
  },
  "invoiceNumberFormat": "INV-{YYYY}",
  "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
  "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
  "businessName": null,
  "businessAddress": null,
  "businessTin": null,
  "businessEmail": null,
  "businessPhone": null,
  "taxLabel": null,
  "taxRateBps": null,
  "taxInclusive": true,
  "invoiceFooterText": null,
  "attachPdfToEmail": false,
  "cardVerificationAmountPesewas": 100,
  "allowedChannels": [
    "card"
  ],
  "recurringChannels": [
    "card"
  ],
  "reconcileIntervalMinutes": 15,
  "reconcileLookbackHours": 48,
  "reconcileFullScanDays": 30,
  "billingRunIntervalSeconds": 60,
  "webhookIpAllowlistEnabled": false,
  "webhookIpAllowlist": [],
  "refundMaxDays": 90,
  "cardTokenRetentionDaysAfterEnd": 7,
  "oneTrialPerCard": true,
  "cardAttemptsPerEmailPerDay": 5,
  "cardDeclineAlertThresholdPerHour": 20,
  "cardSetupStopThresholdPerHour": 100,
  "refundConfirmThresholdPesewas": 100000,
  "version": 0
}
```

<!-- example: settings-invalid-number-format-no-year invalid BillingSettingsRequest 400 -->
```json
{
  "invoiceNumberFormat": "INV-{NNNNNN}",
  "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
  "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
  "version": 0
}
```

<!-- example: settings-invalid-tax-rate invalid BillingSettingsRequest 400 -->
```json
{
  "billingEnabled": false,
  "activeEnvironment": "TEST",
  "cardRequiredAtSignup": true,
  "graceDays": 7,
  "retryOffsetsDays": [
    1,
    3,
    5
  ],
  "retryTimeOfDayUtc": null,
  "trialReminderDaysBefore": [
    3,
    1
  ],
  "renewalReminderDaysBefore": [
    3
  ],
  "priceChangeNoticeDays": 30,
  "graceReminderOffsetsDays": [
    1,
    3,
    5
  ],
  "graceEndingReminderDaysBefore": [
    1
  ],
  "emailEnabled": {
    "TRIAL_REMINDER": true,
    "TRIAL_ENDS_TODAY": true,
    "TRIAL_ENDED": true,
    "PAYMENT_SUCCEEDED": true,
    "PAYMENT_FAILED": true,
    "RETRY_SCHEDULED": true,
    "GRACE_STARTED": true,
    "GRACE_REMINDER": true,
    "GRACE_ENDING": true,
    "ACCESS_RESTRICTED": true,
    "ACCESS_RESTORED": true,
    "RENEWAL_REMINDER": true,
    "UPGRADE_APPLIED": true,
    "DOWNGRADE_SCHEDULED": true,
    "DOWNGRADE_APPLIED": true,
    "CANCELLATION_SCHEDULED": true,
    "CANCELLATION_REVERSED": true,
    "SUBSCRIPTION_ENDED": true,
    "INVOICE_AVAILABLE": true,
    "REFUND_ISSUED": true,
    "PRICE_CHANGE_NOTICE": true,
    "COMPLIMENTARY_STARTED": true,
    "COMPLIMENTARY_ENDING": true,
    "COMPLIMENTARY_ENDED": true,
    "CARD_EXPIRING": true,
    "CARD_UPDATED": true,
    "FIRST_PAYMENT_REQUIRED": true
  },
  "invoiceNumberFormat": "SUB-{YYYY}-{NNNNNN}",
  "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
  "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
  "businessName": null,
  "businessAddress": null,
  "businessTin": null,
  "businessEmail": null,
  "businessPhone": null,
  "taxLabel": null,
  "taxRateBps": 10001,
  "taxInclusive": true,
  "invoiceFooterText": null,
  "attachPdfToEmail": false,
  "cardVerificationAmountPesewas": 100,
  "allowedChannels": [
    "card"
  ],
  "recurringChannels": [
    "card"
  ],
  "reconcileIntervalMinutes": 15,
  "reconcileLookbackHours": 48,
  "reconcileFullScanDays": 30,
  "billingRunIntervalSeconds": 60,
  "webhookIpAllowlistEnabled": false,
  "webhookIpAllowlist": [],
  "refundMaxDays": 90,
  "cardTokenRetentionDaysAfterEnd": 7,
  "oneTrialPerCard": true,
  "cardAttemptsPerEmailPerDay": 5,
  "cardDeclineAlertThresholdPerHour": 20,
  "cardSetupStopThresholdPerHour": 100,
  "refundConfirmThresholdPesewas": 100000,
  "version": 0
}
```

<!-- example: settings-invalid-verification-amount invalid BillingSettingsRequest 400 -->
```json
{
  "billingEnabled": false,
  "activeEnvironment": "TEST",
  "cardRequiredAtSignup": true,
  "graceDays": 7,
  "retryOffsetsDays": [
    1,
    3,
    5
  ],
  "retryTimeOfDayUtc": null,
  "trialReminderDaysBefore": [
    3,
    1
  ],
  "renewalReminderDaysBefore": [
    3
  ],
  "priceChangeNoticeDays": 30,
  "graceReminderOffsetsDays": [
    1,
    3,
    5
  ],
  "graceEndingReminderDaysBefore": [
    1
  ],
  "emailEnabled": {
    "TRIAL_REMINDER": true,
    "TRIAL_ENDS_TODAY": true,
    "TRIAL_ENDED": true,
    "PAYMENT_SUCCEEDED": true,
    "PAYMENT_FAILED": true,
    "RETRY_SCHEDULED": true,
    "GRACE_STARTED": true,
    "GRACE_REMINDER": true,
    "GRACE_ENDING": true,
    "ACCESS_RESTRICTED": true,
    "ACCESS_RESTORED": true,
    "RENEWAL_REMINDER": true,
    "UPGRADE_APPLIED": true,
    "DOWNGRADE_SCHEDULED": true,
    "DOWNGRADE_APPLIED": true,
    "CANCELLATION_SCHEDULED": true,
    "CANCELLATION_REVERSED": true,
    "SUBSCRIPTION_ENDED": true,
    "INVOICE_AVAILABLE": true,
    "REFUND_ISSUED": true,
    "PRICE_CHANGE_NOTICE": true,
    "COMPLIMENTARY_STARTED": true,
    "COMPLIMENTARY_ENDING": true,
    "COMPLIMENTARY_ENDED": true,
    "CARD_EXPIRING": true,
    "CARD_UPDATED": true,
    "FIRST_PAYMENT_REQUIRED": true
  },
  "invoiceNumberFormat": "SUB-{YYYY}-{NNNNNN}",
  "receiptNumberFormat": "REC-{YYYY}-{NNNNNN}",
  "creditNoteNumberFormat": "CN-{YYYY}-{NNNNNN}",
  "businessName": null,
  "businessAddress": null,
  "businessTin": null,
  "businessEmail": null,
  "businessPhone": null,
  "taxLabel": null,
  "taxRateBps": null,
  "taxInclusive": true,
  "invoiceFooterText": null,
  "attachPdfToEmail": false,
  "cardVerificationAmountPesewas": 50,
  "allowedChannels": [
    "card"
  ],
  "recurringChannels": [
    "card"
  ],
  "reconcileIntervalMinutes": 15,
  "reconcileLookbackHours": 48,
  "reconcileFullScanDays": 30,
  "billingRunIntervalSeconds": 60,
  "webhookIpAllowlistEnabled": false,
  "webhookIpAllowlist": [],
  "refundMaxDays": 90,
  "cardTokenRetentionDaysAfterEnd": 7,
  "oneTrialPerCard": true,
  "cardAttemptsPerEmailPerDay": 5,
  "cardDeclineAlertThresholdPerHour": 20,
  "cardSetupStopThresholdPerHour": 100,
  "refundConfirmThresholdPesewas": 100000,
  "version": 0
}
```

A cross-field failure (not expressible in JSON Schema; field map as above):

<!-- example: settings-validation-error response ValidationErrorEnvelope 400 -->
```json
{
  "description": "Validation failed",
  "data": {
    "retryOffsetsDays": "every retry day must be <= graceDays and the list must be strictly ascending",
    "activeEnvironment": "the environment's credentials are not verified"
  }
}
```

<!-- example: number-preview-request valid NumberPreviewRequest -->
```json
{
  "invoiceNumberFormat": "INV/{YYYY}/{NNNNNN}"
}
```

<!-- example: number-preview-request-no-counter invalid NumberPreviewRequest 400 -->
```json
{
  "invoiceNumberFormat": "INV-{YYYY}"
}
```

<!-- example: number-preview-response response NumberPreviewEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "INVOICE": "INV/2026/000001",
    "RECEIPT": "REC-2026-000001",
    "CREDIT_NOTE": "CN-2026-000001"
  }
}
```

Stale `version`: `409`, nothing written, the client keeps its edits and offers Reload / Review ([plans.md](plans.md) section 9):

<!-- example: settings-version-conflict response VersionConflictEnvelope 409 -->
```json
{
  "description": "Billing settings were changed by someone else. Reload and review.",
  "data": {
    "code": "BILLING_SETTINGS_VERSION_CONFLICT",
    "expectedVersion": 4,
    "currentVersion": 5
  }
}
```

### 4.3 When a setting takes effect

- **Failure policy** (`graceDays`, `retryOffsetsDays`, `retryTimeOfDayUtc`) is read at the moment of the FIRST failure of a subscription and stored as a schedule snapshot on the subscription (`grace_started_at`, `grace_ends_at`, `retry_schedule`); a later edit changes only future failures (D2, BILL-04 AC1).
- **Reminders** (`*ReminderDaysBefore`, `graceReminderOffsetsDays`, `graceEndingReminderDaysBefore`): a reminder that was already sent is never sent again (dedupe key, section 16); a changed list affects only reminders not yet sent; removing a value cancels its unsent reminder.
- **`priceChangeNoticeDays`** applies to price changes made after the edit (the notice already created keeps its dates).
- **Number formats and identity** apply to documents issued after the save; an issued document is immutable (section 10).
- **Operations** values are read at the start of each scheduler round.
- Every save writes one audit row with field-level before / after in the same transaction (`GET .../settings/audit`, section 4.6); secrets never appear (S2).

### 4.4 Credentials (write-only, S2)

One row per environment: `public_key`, `secret_key` (AES-GCM with a **versioned key prefix and AAD = row and field**; a separate `billing.encryption.key` is recommended, O17), `secret_last4`, `status`, `verified_at`, `last_webhook_at`, `last_webhook_ok_at`, `version`.
**No API ever returns a key.** Responses carry `configured`, the last 4 characters of each key and metadata only; the audit shows `changed`; logs, error messages and OpenAPI examples never contain a key; a test greps every response, log line and audit JSON of the suite for the secret and fails if found. A key cannot be read back, only replaced.

| `status` | Meaning |
|---|---|
| `UNSET` | no keys stored |
| `UNVERIFIED` | keys stored, not yet tested (set by every `PUT`) |
| `VERIFIED` | the last `verify` call succeeded (`verifiedAt`) |
| `FAILED` | the last `verify` call was rejected by Paystack (`failureCode: KEY_REJECTED`); a network failure or an open circuit does NOT change the status (`503 PROVIDER_UNAVAILABLE`) |

`PUT /api/v1/platform/billing/credentials/{environment}` (`environment` = `test` | `live`): body `{publicKey, secretKey, expectedVersion?}` (a stale `expectedVersion` is `409 CREDENTIALS_VERSION_CONFLICT`); the prefixes must match the path (`pk_test_` / `sk_test_` for `test`, `pk_live_` / `sk_live_` for `live`, else `400` with the field message), 16..128 letters and digits after the prefix. It stores the secret encrypted, sets `UNVERIFIED`, resets `verified_at` and returns `CredentialStatus`. The new pair is used immediately (key rotation after a leak must not wait); the operator is expected to press Verify right away.
**A Paystack `401` on any billing call, or a `403` whose `message` says the key is invalid (contains "invalid key", case-insensitive), means our key is wrong, revoked or rotated: a platform fault, never a member fault.** Any OTHER `403` (a refused single call, a permission on one resource, a body without that message) is an ordinary rejected call (`Rejected`, the caller handles it like a 4xx) and NEVER changes the environment status or pauses billing (Security Low 3). For the platform fault the environment status becomes `FAILED`, the billing jobs skip that environment until a `verify` succeeds (no charge is marked failed, no grace starts, no subscription changes state), and a metric and alert fire.
**OWNER DECISION 2026-11-28, Option A (section 20.3 item 9, decision 20.6; a `platformFaultMaxDays` ceiling stays a possible later settings change):** while OUR keys are rejected, or `billingEnabled` is off while billing-managed subscriptions exist, those tenants keep FULL access (the fault is ours) and there is NO ceiling after which access is restricted. The risk is made visible instead: `BillingSettingsView.health` reports `paused`, `reason` (`KEY_REJECTED`, `BILLING_DISABLED`), `since` and the number of affected subscriptions; the console shows a persistent SUPER_ADMIN banner while `paused` is true, an alert fires on entry, and entering and leaving the state is audited (`BILLING_PAUSED`, `BILLING_RESUMED`).
`CredentialStatus.webhookUrl` is the URL to paste in that Paystack dashboard (test and live dashboards each have ONE webhook URL, so the environment is carried in the PATH, never guessed from the body, M6); it is built from server configuration (`billing.webhook-base-url`), never from input.

<!-- example: credentials-request-test valid CredentialsRequest -->
```json
{
  "publicKey": "pk_test_DOCSEXAMPLEONLYNOTAKEY0001",
  "secretKey": "sk_test_DOCSEXAMPLEONLYNOTAKEY0002"
}
```

<!-- example: credentials-request-bad-key invalid CredentialsRequest 400 -->
```json
{
  "publicKey": "not-a-key",
  "secretKey": "sk_test_DOCSEXAMPLEONLYNOTAKEY0002"
}
```

<!-- example: credentials-saved response CredentialStatusEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "environment": "TEST",
    "configured": true,
    "status": "UNVERIFIED",
    "publicKeyLast4": "0001",
    "secretKeyLast4": "0002",
    "verifiedAt": null,
    "failureCode": null,
    "lastWebhookAt": null,
    "lastWebhookOkAt": null,
    "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/test",
    "version": 1,
    "updatedAt": "2026-11-29T07:58:30Z",
    "updatedBy": "admin@example.test"
  }
}
```

<!-- example: credentials-prefix-mismatch response ValidationErrorEnvelope 400 -->
```json
{
  "description": "Validation failed",
  "data": {
    "secretKey": "must carry the key prefix of the test environment"
  }
}
```

<!-- example: credentials-version-conflict response VersionConflictEnvelope 409 -->
```json
{
  "description": "The credentials were changed by someone else. Reload and review.",
  "data": {
    "code": "CREDENTIALS_VERSION_CONFLICT",
    "expectedVersion": 1,
    "currentVersion": 2
  }
}
```

`POST .../credentials/{environment}/verify` (throttled per admin, section 18) calls Paystack with that environment's key (a cheap authenticated call, for example a transaction list with `perPage=1`). Paystack accepts: `VERIFIED`, `verifiedAt` set; Paystack answers 401: `FAILED` with `failureCode KEY_REJECTED`. Both are `200` with the new `CredentialStatus`
(a failed verification is a result, not a server error). No keys stored: `409 CREDENTIALS_NOT_CONFIGURED`. Paystack unreachable, circuit open or timeout: `503 PROVIDER_UNAVAILABLE` with `Retry-After`, status unchanged.

<!-- example: credentials-verified response CredentialStatusEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "environment": "TEST",
    "configured": true,
    "status": "VERIFIED",
    "publicKeyLast4": "Qx7Z",
    "secretKeyLast4": "k3Pd",
    "verifiedAt": "2026-11-29T08:00:00Z",
    "failureCode": null,
    "lastWebhookAt": "2026-11-29T08:05:12Z",
    "lastWebhookOkAt": "2026-11-29T08:05:12Z",
    "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/test",
    "version": 2,
    "updatedAt": "2026-11-29T07:58:30Z",
    "updatedBy": "admin@example.test"
  }
}
```

<!-- example: credentials-verify-failed response CredentialStatusEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "environment": "LIVE",
    "configured": true,
    "status": "FAILED",
    "publicKeyLast4": "0001",
    "secretKeyLast4": "0002",
    "verifiedAt": null,
    "failureCode": "KEY_REJECTED",
    "lastWebhookAt": null,
    "lastWebhookOkAt": null,
    "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/live",
    "version": 1,
    "updatedAt": "2026-11-29T09:30:00Z",
    "updatedBy": "admin@example.test"
  }
}
```

<!-- example: credentials-not-configured response CodeErrorEnvelope 409 -->
```json
{
  "description": "No keys are stored for this environment.",
  "data": {
    "code": "CREDENTIALS_NOT_CONFIGURED"
  }
}
```

<!-- example: credentials-provider-unavailable response ProviderUnavailableEnvelope 503 -->
```json
{
  "description": "The payment provider is not reachable right now. Try again shortly.",
  "data": {
    "code": "PROVIDER_UNAVAILABLE"
  }
}
```

`GET /api/v1/platform/billing/credentials` returns both environments (`TEST` first):

<!-- example: credentials-list response CredentialListEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "credentials": [
      {
        "environment": "TEST",
        "configured": true,
        "status": "VERIFIED",
        "publicKeyLast4": "Qx7Z",
        "secretKeyLast4": "k3Pd",
        "verifiedAt": "2026-11-29T08:00:00Z",
        "failureCode": null,
        "lastWebhookAt": "2026-11-29T08:05:12Z",
        "lastWebhookOkAt": "2026-11-29T08:05:12Z",
        "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/test",
        "version": 2,
        "updatedAt": "2026-11-29T07:58:30Z",
        "updatedBy": "admin@example.test"
      },
      {
        "environment": "LIVE",
        "configured": false,
        "status": "UNSET",
        "publicKeyLast4": null,
        "secretKeyLast4": null,
        "verifiedAt": null,
        "failureCode": null,
        "lastWebhookAt": null,
        "lastWebhookOkAt": null,
        "webhookUrl": "https://api.example.test/api/v1/platform/billing/webhooks/paystack/live",
        "version": 0,
        "updatedAt": null,
        "updatedBy": null
      }
    ]
  }
}
```

`last_webhook_at` is set when a request with ANY signature reaches the receiver of that environment and passes the signature check (a bad signature never touches it); `last_webhook_ok_at` when an event was stored. The console shows both so a mis-pasted URL or secret is visible at once (M6).

### 4.5 Test connection and the webhook URL

There is no separate webhook secret: Paystack signs with the SECRET KEY itself (`HMAC-SHA512` of the raw body), so "webhook configuration and verification" (FR-08) is exactly: per environment the keys, the URL above, the two timestamps and the `verify` call.

### 4.6 Settings audit

`GET /api/v1/platform/billing/settings/audit?page&size` (SUPER_ADMIN, newest first). One row per save, `changes[]` field level, credential fields as `changed` or last 4 only.

<!-- example: settings-audit-page response SettingsAuditPageEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "items": [
      {
        "id": 41,
        "occurredAt": "2026-11-29T09:20:00Z",
        "actorId": 1,
        "actorEmail": "admin@example.test",
        "settingsVersion": 5,
        "changes": [
          {
            "field": "graceDays",
            "before": 10,
            "after": 7
          },
          {
            "field": "retryOffsetsDays",
            "before": [
              1,
              3,
              5,
              8
            ],
            "after": [
              1,
              3,
              5
            ]
          },
          {
            "field": "businessName",
            "before": null,
            "after": "Example Business Ltd"
          },
          {
            "field": "taxRateBps",
            "before": null,
            "after": 1500
          }
        ]
      },
      {
        "id": 40,
        "occurredAt": "2026-11-29T07:58:30Z",
        "actorId": 1,
        "actorEmail": "admin@example.test",
        "settingsVersion": 4,
        "changes": [
          {
            "field": "credentials.TEST.secretKey",
            "before": "unset",
            "after": "changed"
          },
          {
            "field": "credentials.TEST.secretKeyLast4",
            "before": null,
            "after": "k3Pd"
          }
        ]
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 2,
    "totalPages": 1
  }
}
```

## 5. Signup: the card step (D1, FR-06, FR-09, M10)

**Card REQUIRED before the trial** (D1). The card is authorized by Paystack's hosted checkout after the e-mail is verified and before provisioning (O3 default): no store exists for an unverified or card-less signup, `trial_ends_at` is
still set ONCE when provisioning completes ([plans.md](plans.md) section 15, PLAN-02 AC9), and **no raw card data ever reaches the platform** (S1): the browser is redirected to `https://checkout.paystack.com/...` (or the fake checkout in tests) and returns to our callback with a `reference`.
Everything in this section is **additive** to [onboarding.md](onboarding.md): the existing status values (`PENDING | PROVISIONING | ACTIVE | FAILED`) never change (the wizard parses them), a client that ignores the new keys behaves as today, and with billing off the responses are byte-identical to before.

### 5.1 When the card step applies

The decision is taken at `POST /verify` (the moment the OTP is accepted) and stored on the signup row, so a settings change mid-signup never changes a signup in flight:

`card step = billingEnabled AND cardRequiredAtSignup AND active environment credentials VERIFIED AND NOT (the signup's plan has trialDays 0 AND monthlyPricePesewas 0)`

PLAN-08d (owner decision 2026-12-02): a FREE plan without a trial has nothing to pay, so it never has a card step (no card, no verification hold, no payment wording); the store opens `ACTIVE` at provisioning (7.13.1). The public plans flag `cardRequired` (plans.md 12) follows the same rule for the default sign-up plan. A free plan WITH a trial keeps the card step. PLAN-08h (owner 2026-12-04): "the signup's plan" is the plan the member chose at signup (`plan`, [onboarding.md](onboarding.md) section 3), the default sign-up plan only when none was sent; everything in this section (the card step, `cardSetup`, 5.5, 5.7) applies to that plan and to the chosen `interval` exactly as it did to the default plan.

- **Applies**: the verify response is `202` with `status: PROVISIONING`, `phase: AWAITING_CARD`, `cardRequired: true`, a single-use `cardSetupToken` and a `cardSetup` object. Provisioning is NOT queued yet.
- **Does not apply** (billing off, card not required, credentials not verified): signup behaves exactly as today, except that a plan with `trialDays` 0 and a price above 0 creates the store locked, awaiting activation (PLAN-08c, 7.13.1), and a free plan with `trialDays` 0 opens `ACTIVE` with full access (PLAN-08d, 7.13.1). The new keys (`phase`, `cardRequired`, `cardSetupToken`, `cardSetupExpiresAt`, `cardSetup`) are **absent** (not `null`, not `false`); parsers treat absent as "no card step" (`cardRequired` absent is equivalent to `false`). The board text said `cardRequired = false`; omitting is chosen so that every existing onboarding example stays valid (section 20.3).

### 5.2 Additive fields (`OnboardingCardStatus` in `billing.schema.json`; added to `OnboardingStatus` in `onboarding.schema.json`)

| Key | Type | Where | Meaning |
|---|---|---|---|
| `phase` | `AWAITING_CARD` \| `PROVISIONING` \| `READY` | verify and status, only when the card step applies | the wizard's step. Mapping: `status PENDING` (code not entered yet): no `phase`. `status PROVISIONING` and card due: `AWAITING_CARD`. `status PROVISIONING` and card done: `PROVISIONING`. `status ACTIVE`: `READY`. `status FAILED`: `PROVISIONING` (retry with `/resend` then `/verify`; a stored card is kept, so the retry skips the card step) |
| `cardRequired` | boolean | same | `true` only in `AWAITING_CARD` (a card still has to be added); `false` afterwards |
| `cardSetupToken` | string | **verify response only**, only while `phase = AWAITING_CARD` | random (>= 32 characters of `A-Za-z0-9_-`), shown once, stored hashed, single use for a successful authorization, expires in <= 30 minutes, bound to the signup's tenant id. **Never returned by `/status`** (that endpoint is unauthenticated and polled by slug; returning the token there would hand it to anyone who knows a slug) |
| `cardSetupExpiresAt` | timestamp | with the token | expiry of the token |
| `cardSetup` | object | with the token | everything the card step displays, from the server only: `plan {code,name}` (the signup's plan: the one chosen at signup, else the default sign-up plan, PLAN-08h), `interval` (PLAN-08h: `MONTHLY` or `ANNUAL`, the interval chosen at signup, `MONTHLY` when none was sent), `trialEligible` (false when the owner e-mail already had a trial in this environment, 5.7), `trialDays` (0 when not eligible), `trialEndsAtEstimate` (now + `trialDays`; the real value is set when provisioning completes, a few seconds later, so the UI says "on or about"), `firstChargePesewas` (the plan's price for the chosen `interval`: the monthly price, or for `ANNUAL` the plan's `annualPricePesewas` derived as in [plans.md](plans.md) section 3.2; the first charge, automatic at trial end; with no trial it is the amount the member pays to open the store, 7.13), `verificationAmountPesewas` (the hold, refunded at once, O1), `currency`, `firstPaymentRequired` (PLAN-07a: `true` when `trialDays` is 0 and the plan is not free (price 0 opens at once, 5.5 item 3), because the plan has no trial or the trial is withheld: the store is created locked and opens once the member pays, 7.13; the card step copy says so) |

<!-- example: verify-accepted-card-required response OnboardingCardEnvelope 202 -->
```json
{
  "description": "Card required to start the trial",
  "data": {
    "slug": "acme-store",
    "status": "PROVISIONING",
    "phase": "AWAITING_CARD",
    "cardRequired": true,
    "cardSetupToken": "cst_Ab3dE5fG7hJ9kL2mN4pQ6rS8tU0vW1xY",
    "cardSetupExpiresAt": "2026-11-27T09:55:00Z",
    "cardSetup": {
      "plan": {
        "code": "STARTER",
        "name": "Starter"
      },
      "interval": "MONTHLY",
      "trialEligible": true,
      "trialDays": 14,
      "trialEndsAtEstimate": "2026-12-11T09:30:00Z",
      "firstChargePesewas": 14900,
      "verificationAmountPesewas": 100,
      "currency": "GHS",
      "firstPaymentRequired": false
    }
  }
}
```

A repeat owner (`oneTrialPerCard`, 5.7), or a default plan with `trialDays` 0 (then `trialEligible` stays `true` and `trialDays` is 0): no free trial, so `firstPaymentRequired` is `true`; the store is created locked (`AWAITING_PAYMENT`) and opens once the member pays the first period from the "Complete your payment" screen (7.13). Nothing is charged automatically. The card step says so:

<!-- example: verify-accepted-card-required-no-trial response OnboardingCardEnvelope 202 -->
```json
{
  "description": "Card required to start the subscription",
  "data": {
    "slug": "again-store",
    "status": "PROVISIONING",
    "phase": "AWAITING_CARD",
    "cardRequired": true,
    "cardSetupToken": "cst_Zy9xW8vU7tS6rQ5pN4mL3kJ2hG1fE0dC",
    "cardSetupExpiresAt": "2026-11-27T09:56:00Z",
    "cardSetup": {
      "plan": {
        "code": "STARTER",
        "name": "Starter"
      },
      "interval": "MONTHLY",
      "trialEligible": false,
      "trialDays": 0,
      "trialEndsAtEstimate": "2026-11-27T09:26:00Z",
      "firstChargePesewas": 14900,
      "verificationAmountPesewas": 100,
      "currency": "GHS",
      "firstPaymentRequired": true
    }
  }
}
```

`GET /status?slug=` while the card is due and after it:

<!-- example: status-awaiting-card response OnboardingCardEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "slug": "acme-store",
    "status": "PROVISIONING",
    "phase": "AWAITING_CARD",
    "cardRequired": true
  }
}
```

<!-- example: status-provisioning-after-card response OnboardingCardEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "slug": "acme-store",
    "status": "PROVISIONING",
    "phase": "PROVISIONING",
    "cardRequired": false
  }
}
```

<!-- example: status-ready-with-card-step response OnboardingCardEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "slug": "acme-store",
    "status": "ACTIVE",
    "phase": "READY",
    "cardRequired": false,
    "storefrontUrl": "https://acme-store.example.test",
    "adminLoginUrl": "https://acme-store.example.test/admin/login"
  }
}
```

### 5.3 `POST /api/v1/platform/onboarding/card/initialize`

Public (`permitAll`, exact path, POST only, placed before the SUPER_ADMIN rule of `/api/v1/platform/**`), no cookie, no CORS beyond the onboarding zone ([onboarding.md](onboarding.md) section 11). Header `X-Card-Setup-Token: <cardSetupToken>` (required; never a query parameter, never logged). Body `{ "slug": "<signup slug>" }` (`CardSetupInitRequest`).
The server loads the signup by the token hash, checks that it belongs to `slug` and is in `AWAITING_CARD`, creates the Paystack transaction with: the active environment's keys, `channels = allowedChannels`, `amount = cardVerificationAmountPesewas`, `currency GHS`, the signup OWNER e-mail from our row (never from the request), a fresh reference `sub-card-<t|l>-<24 chars>`, metadata `{kind: card_setup, tenantId}`, and a callback URL built from configuration (never from input);
it records the setup (reference, amount, environment, token) and returns ONLY the hosted checkout URL and the reference (`200`). **The server checks that the `authorization_url` Paystack returned starts with `https://checkout.paystack.com/` before handing it out** (any other host is refused: `503 PROVIDER_UNAVAILABLE`, nothing returned, an alert fires), so a wrong provider URL can never turn the card step into a redirect to another site. The callback URL sent to Paystack is built from configuration for the platform origin. Initializing again for the same signup abandons the previous reference (it can no longer be verified).

<!-- example: card-initialize-request valid CardSetupInitRequest -->
```json
{
  "slug": "acme-store"
}
```

<!-- example: card-initialize-request-bad-slug invalid CardSetupInitRequest 400 -->
```json
{
  "slug": "A"
}
```

<!-- example: card-initialize-response response CardCheckoutInitEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "checkoutUrl": "https://checkout.paystack.com/0peioxfhpn",
    "reference": "sub-card-l-q8d2k5m1x7v3c9b4n6z0a2s8",
    "verificationAmountPesewas": 100,
    "currency": "GHS",
    "expiresAt": "2026-11-27T09:55:00Z"
  }
}
```

### 5.4 `GET /api/v1/platform/onboarding/card/callback-verify?reference=`

Header `X-Card-Setup-Token` required. The server calls Paystack `verify` for the reference (never trusts the redirect or any client value, S3) and accepts ONLY when all hold:
the reference is the one initialized for this token's signup, the transaction is `success`, amount equals `cardVerificationAmountPesewas`, currency `GHS`, `authorization.reusable == true`, `authorization.channel` is in `recurringChannels`, and the customer e-mail equals the signup owner e-mail (case-insensitive).
Then, in one unit of work: the one-trial-per-card check runs (5.7), the authorization is stored (`authorization_code` encrypted, S1; display data brand, last4, expiry, bank), the verification payment is recorded `SUCCESS` with purpose `CARD_VERIFY` and **refunded immediately** (an adjustment row of type `REFUND`, reason `CARD_VERIFY`; **no invoice, no receipt, no credit note**: a verification hold is not a sale, BR-04), and provisioning is queued. A refund call that fails does not block the signup: it is retried by the billing job and shows as an open item in the console until done.
`200` returns the new phase, the card display data, `trialGranted` (true only when a trial will start: false when 5.7 withheld it or the plan has 0 trial days) and `firstPaymentRequired` (PLAN-07a: its negation, except `false` for a free plan, which opens at once; the store will be created locked and the member pays to open it, 7.13). The call is **idempotent**: repeating it with the same reference and token within 15 minutes of success returns the same `200` without side effects (a browser refresh on the callback page).
(`GET` with a server-side effect is the board's contract; the custom header makes it non-forgeable cross-site and the result is idempotent.)

<!-- example: card-callback-verified response CardSetupVerifyEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "slug": "acme-store",
    "status": "PROVISIONING",
    "phase": "PROVISIONING",
    "cardRequired": false,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "trialGranted": true,
    "firstPaymentRequired": false
  }
}
```

<!-- example: card-callback-verified-no-trial response CardSetupVerifyEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "slug": "again-store",
    "status": "PROVISIONING",
    "phase": "PROVISIONING",
    "cardRequired": false,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "trialGranted": false,
    "firstPaymentRequired": true
  }
}
```

Failures (the token survives failed attempts, not a success; at most 5 failed attempts per token, then `retryAllowed: false` and the token is dead):

| HTTP | `data.code` | When |
|---|---|---|
| 400 | `CARD_AUTH_FAILED`, `retryAllowed`, `reason` (`DECLINED`, `ABANDONED`, `NOT_REUSABLE`, `NOT_CARD`, `AMOUNT_MISMATCH`, `EMAIL_MISMATCH`, `UNKNOWN`) | declined, abandoned, non-reusable authorization, a non-recurring channel (for example mobile money while `recurringChannels` is `["card"]`), wrong amount (tampering), customer e-mail differs. The `description` is a fixed message (`We could not verify this card. Try another card.`); the `reason` is for the UI and logs, never raw provider text |
| 404 | none | token unknown, expired, already consumed by a success (and the replay window over), belonging to another signup, or the signup has no card step: ONE body for all of them, so nothing can be probed (`Card setup not found or expired`) |
| 409 | `BILLING_NOT_CONFIGURED` | billing was switched off or the credentials failed after the verify step |
| 429 | none | rate limit (section 18), including the per-e-mail daily cap (5.8) |
| 503 | `CARD_SETUP_PAUSED` | platform-wide card-step stop threshold reached (5.8): no new card setup is started; the wizard says to try again later |
| 503 | `PROVIDER_UNAVAILABLE` | Paystack unreachable; the wizard keeps the reference and offers "try again" (the verify is repeatable) |

<!-- example: card-auth-failed-declined response CardAuthFailedEnvelope 400 -->
```json
{
  "description": "We could not verify this card. Try another card.",
  "data": {
    "code": "CARD_AUTH_FAILED",
    "retryAllowed": true,
    "reason": "DECLINED"
  }
}
```

<!-- example: card-auth-failed-not-reusable response CardAuthFailedEnvelope 400 -->
```json
{
  "description": "We could not verify this card. Try another card.",
  "data": {
    "code": "CARD_AUTH_FAILED",
    "retryAllowed": true,
    "reason": "NOT_REUSABLE"
  }
}
```

<!-- example: card-setup-not-found response ErrorEnvelope 404 -->
```json
{
  "description": "Card setup not found or expired",
  "data": null
}
```

<!-- example: card-billing-not-configured response CodeErrorEnvelope 409 -->
```json
{
  "description": "Card payments are not available right now.",
  "data": {
    "code": "BILLING_NOT_CONFIGURED"
  }
}
```

<!-- example: card-setup-paused response CardSetupPausedEnvelope 503 -->
```json
{
  "description": "Card setup is temporarily unavailable. Try again later.",
  "data": {
    "code": "CARD_SETUP_PAUSED"
  }
}
```

### 5.5 After the card is on file

1. Provisioning runs as today (PENDING -> PROVISIONING -> ACTIVE). Provisioning failure leaves no subscription row and keeps the card (BILL-02 AC4).
2. In the SAME transaction as the tenant becoming `ACTIVE`, the subscription row is created: with a trial, event E1 (`TRIALING`, payment `CURRENT`, access `FULL`, `billingMode PAYSTACK`, `environment` = the active one, `next_billing_at = trial_ends_at`, locked price = the signup's plan's price for the chosen interval at that moment, interval = the chosen one (`MONTHLY` when none was sent, PLAN-08h), anchor = `trial_ends_at`; the first charge at the trial end is that price and buys one interval).
3. `trialDays` of the signup's plan (>= 0, [plans.md](plans.md) section 7) sets `trial_ends_at` once. **No trial (PLAN-07a):** when the plan has `trialDays = 0` or the trial is withheld (5.7), no trial starts and no trial mark is written: the row is created by E21 in `AWAITING_PAYMENT` / payment `NONE` / access `LOCKED` (plan, the chosen interval, locked price = the plan's price for that interval, `billingMode PAYSTACK`, `environment` = the active one, no `trial_ends_at`, no period, no `next_billing_at`), and the `FIRST_PAYMENT_REQUIRED` e-mail is queued (16.2). Nothing is charged automatically; the member pays from the locked admin (7.13). A plan priced 0 has nothing to pay: E21 is followed at once by E24 (`ACTIVE`, period `[now, now + 1 interval)`), no e-mail; since PLAN-08d this happens only when a free plan's trial is withheld (5.7: the free plan with a trial keeps today's behaviour), because a free plan without a trial has no card step (5.1) and opens as in 7.13.1. There is no zero-length `TRIALING` any more (rows created before PLAN-07a: 7.13.6).
4. With a trial, the first charge happens automatically at `trial_ends_at` (section 7.2).
5. A signup abandoned at the card step is a PENDING tenant that follows the existing stale-signup purge ([onboarding.md](onboarding.md) section 6); the stored token and card setup rows die with it. No money was moved except a possible verification hold that was refunded or is listed for refund.
6. `POST /resend` and `POST /verify` on a signup that is `AWAITING_CARD`: allowed (a fresh OTP gives a fresh token and invalidates the old one; this is how a user who lost the token or whose token expired restarts). The OTP rules, lockouts and resend limits of onboarding.md are unchanged.

### 5.6 Frontend guidance (BILL-FE-02a)

Keep `cardSetupToken` AND the `cardSetup` object (the status endpoint returns neither, so a resumed card step has nothing else to display) in memory or `sessionStorage` for the wizard session and send the token in the header; never in a URL, never logged. Allow-list the checkout URL host (`checkout.paystack.com`, plus the fake in the e2e config) before redirecting.
Validate `reference` (charset `A-Za-z0-9-`, length 8..64) on the callback route, call `callback-verify`, then `history.replaceState` the reference out of the URL and continue with status polling. Map `404` to "Start again", `CARD_AUTH_FAILED` to the fixed message with "Try another card" (re-initialize), and an unknown `phase` or `status` to the existing error screen. Card step copy (trial days, price, date, hold) comes only from `cardSetup`.

### 5.7 One trial per card and owner (`oneTrialPerCard`, default true; Security M4)

Without a rule a member could cancel during the trial (no charge, 7.3) and sign up again with a new e-mail and the same card, for ever. With `oneTrialPerCard`:

- The billing service keeps, per ENVIRONMENT, a keyed hash (HMAC-SHA-256 with a server secret, never a plain hash) of the owner e-mail (lower-cased) and a keyed hash of Paystack's card fingerprint (`authorization.signature`). Neither value is ever returned by an API (S1), logged or put in an audit row; only the hashes are stored, in `billing_trial_marks` (insert-only; a row is written when a trial STARTS).
- **At `verify` (OTP accepted):** if the owner e-mail hash is already marked in this environment, `cardSetup.trialEligible` is `false` and `trialDays` is `0` and `firstPaymentRequired` is `true` (the card step says "no free trial, pay to open your store", copy from the frontend, driven by `firstPaymentRequired`).
- **At `callback-verify`:** if the card fingerprint hash is already marked in this environment (any other tenant), the trial is withheld too (`trialGranted: false`). The card is still accepted; the member is told on the callback result (`firstPaymentRequired: true`) and by the `FIRST_PAYMENT_REQUIRED` e-mail.
- **Provisioning with no trial (PLAN-07a, owner decision 2026-12-02; replaces the zero-length `TRIALING` trial, the `TRIAL_NOT_GRANTED` e-mail and the automatic charge):** exactly the pay-first flow of a plan with 0 trial days (5.5 item 3, 7.13): `AWAITING_PAYMENT` / `LOCKED`, the `FIRST_PAYMENT_REQUIRED` e-mail with `reason` `TRIAL_ALREADY_USED`, the member pays to open the store.
- When a trial is granted both hashes are marked. A TEST-environment mark never affects LIVE. Turning the setting off stops the checks and keeps the marks.
- A platform admin can still grant a trial deliberately (`EXTEND_TRIAL`, 7.11); the rule limits only the automatic signup trial.

### 5.8 Card-step abuse limits (Security L3)

The public card step is a GHS 1.00 card authorization oracle behind only an e-mail OTP, so it has velocity controls beyond the per-IP and per-token buckets of section 18: (a) a **per-owner-e-mail daily cap** (`cardAttemptsPerEmailPerDay`, default 5 checkout initializations per UTC day, across tokens and resends: `429` with `Retry-After`), (b) a **platform-wide decline-velocity alert** when more than `cardDeclineAlertThresholdPerHour` card **declines** happen in an hour (metric `app.billing.card.declines` per decline, `app.billing.card.decline.alert` above the threshold), and (c) a **platform-wide stop**: above `cardSetupStopThresholdPerHour` card **declines** in an hour no new card setup token or checkout is issued (`503 CARD_SETUP_PAUSED`, also at `POST /verify` before the OTP is consumed); the stop is a metric, an alert and an audit row (`CARD_SETUP_PAUSED`).
**What counts (Security BILL-00 low, BILL-02):** (b) and (c) count ONLY a Paystack decline or an authorization that cannot be used for recurring charges (reasons `DECLINED`, `NOT_REUSABLE`, `NOT_CARD`). Initializations, abandoned checkouts, tampering, e-mail mismatches and provider outages do NOT count, so a flood of throw-away e-mail addresses that never pay cannot stop the signup of everyone else; the per-e-mail cap and the IP / token buckets are what limit initializations.
**Resume:** the stop is latched until a SUPER_ADMIN lifts it (it does not lift itself when the rate falls, so a human looks at the declines): `GET /api/v1/platform/billing/card-setup` returns `{paused, since, resumedAt}` and `POST /api/v1/platform/billing/card-setup/resume` with `{ "reason": "5..500 characters" }` resumes it (audit `CARD_SETUP_RESUMED` with actor and reason, throttled per admin like every platform action). Declines recorded before the resume are not counted again. Counters are database-backed (not in-JVM) so several instances share them; the e-mail is stored only as a keyed hash.

## 6. Money rules (BR-03, BR-07, BR-08, BR-09, FR-10, FR-16)

All amounts are integer GHS pesewas, `long` / `BigDecimal`, `RoundingMode.HALF_UP`, never `int`, never floating point (S9); currency is always `GHS` (`ck_plans_currency`, `ck_billing_payments_currency`). `round_half_up(x)` rounds to whole pesewas, a fraction of exactly `.5` away from zero (the values here are non-negative; a credit note is the negation of a non-negative computation).

### 6.1 Prices and the price lock

The plan prices are those of [plans.md](plans.md) section 3: `monthlyPricePesewas` and the derived `annualPricePesewas = round_half_up(monthly x 12 x (100 - annualDiscountPercent) / 100)` (one server function). A subscription does not read the live catalog to charge: it carries a **price lock**, a snapshot of the FINAL charge amount per interval of its plan:

```
lockedPricesPesewas = { MONTHLY: plan.monthlyPricePesewas, ANNUAL: plan.annualPricePesewas }   at the moment of the snapshot
```

The snapshot is taken at subscribe (E1 / E13), when a plan change is applied (E14) and at a renewal where a price change takes effect (6.4); an `ACTIVE` `MANUAL` row's lock is written at its creation and at every PLAN-01 bridge plan move (7.13.7, review Q-1); a `MANUAL` trial, the NO_CARD grace after it and an ended `MANUAL` row have none (every transition that leaves a `MANUAL` row `TRIALING` or ended clears it, review Q-4) and the first charge uses the catalog price of that moment (8.7, E19; review Q-2); the console `ACTIVATE` and the bridge activation of a `MANUAL` row without a lock write its plan's catalog price (review Q-5). Every charge amount comes from the lock (`lockedPricesPesewas[interval]`) or from a server computation of this section, never from a client value and never from the live catalog (BR-09, [plans.md](plans.md) section 15). The lock is part of the subscription detail and the ledger keeps the amount of every charge.

### 6.2 Billing periods

Periods are computed in UTC from the subscription's **anchor instant** (`anchorAt`: the trial end for a subscription that started with a trial, the payment instant of an `sb` charge, the end instant of a complimentary term). Period `n` ends at `anchor + n months` (MONTHLY) or `anchor + n years` (ANNUAL) using `java.time` UTC `plusMonths` / `plusYears`, **which clamp the day of month to the end of the target month** and never drift (the anchor, not the previous end, is the base, so an anchor on the 31st gives the 28th, then the 31st again). Period 0 is the trial. The first paid period is `[anchor, anchor + 1 interval)`.
A late payment does not move the anchor: the period continues from the original due date, the member does not gain days from paying late (O28). Reactivation after the subscription ended is a NEW subscription with a new anchor (section 7.5).

| anchor | interval | n | periodEnd(n) |
|---|---|---|---|
| `2026-12-11T09:30:00Z` | MONTHLY | 1 | `2027-01-11T09:30:00Z` |
| `2026-01-31T08:00:00Z` | MONTHLY | 1 | `2026-02-28T08:00:00Z` |
| `2026-01-31T08:00:00Z` | MONTHLY | 2 | `2026-03-31T08:00:00Z` |
| `2026-01-31T08:00:00Z` | MONTHLY | 3 | `2026-04-30T08:00:00Z` |
| `2026-01-31T08:00:00Z` | MONTHLY | 13 | `2027-02-28T08:00:00Z` |
| `2028-02-29T00:00:00Z` | ANNUAL | 1 | `2029-02-28T00:00:00Z` |
| `2028-02-29T00:00:00Z` | ANNUAL | 4 | `2032-02-29T00:00:00Z` |
| `2026-12-11T09:30:00Z` | ANNUAL | 1 | `2027-12-11T09:30:00Z` |

### 6.3 Classification and proration (FR-10, BR-07; O27)

**Classification** of a requested (plan, interval) against the subscription's current (plan, interval):

| Case | Classification | Timing |
|---|---|---|
| same plan and same interval | `SAME` | none (if a change is pending, choosing the current plan CLEARS it, `clearsPendingChange`) |
| same plan, other interval | `INTERVAL_CHANGE` | at the end of the current period, no charge now |
| other plan whose catalog `monthlyPricePesewas` is higher than the current plan's | `UPGRADE` | immediately, prorated charge now. Only with the CURRENT interval: asking for an upgrade and another interval at once is `409 CHANGE_NOT_ALLOWED` reason `UPGRADE_WITH_INTERVAL_CHANGE` (upgrade now, then schedule the interval change) |
| other plan whose catalog `monthlyPricePesewas` is lower or EQUAL | `DOWNGRADE` | at the end of the current period (with the requested interval), no charge now. Equal price counts as a downgrade: a deferred change never charges |
| any change while `TRIALING` | the same classification is reported, `inTrial: true` | immediately, **no charge**; the first charge at trial end uses the new plan, interval and price |

**Proration** is computed on the period actually being billed (monthly or annual) in whole seconds:

```
periodSeconds    = periodEnd - periodStart                     (UTC instants, in seconds; 28, 29, 30, 31, 365 or 366 days)
remainingSeconds = periodEnd - changeAt                        (0 <= remainingSeconds <= periodSeconds)
oldPrice         = lockedPricesPesewas[interval]               (the price the member is paying)
newPrice         = target plan's catalog price for the SAME interval (annual = the derived annual price)
delta            = round_half_up( (newPrice - oldPrice) x remainingSeconds / periodSeconds )     BigDecimal, then long
```

`chargeNowPesewas = delta` (plus tax in exclusive mode, 6.6) when `delta > 0`. If `delta` is `0` or negative (a change at the last second, or a target whose price is not above the locked price) the upgrade applies at once with `chargeNowPesewas = 0` (no payment row, no invoice). `changeAt` is the preview instant; **the amount shown by the preview is the amount charged** (the signed `previewToken` binds tenant, target plan and interval, `chargeNowPesewas`, `changeAt` and the subscription `version`, expires in 10 minutes; a different amount at submit is `409 PRICE_CHANGED`). Annual subscriptions use the real seconds of the period, leap years included.

Worked values (the BILL-03 parameterized test pins every row; `check_examples.py` recomputes them; a half-pesewa row shows `HALF_UP` against `HALF_EVEN`):

| id | old | new | periodStart | periodEnd | changeAt | periodSeconds | remainingSeconds | exact | **delta** |
|---|---|---|---|---|---|---|---|---|---|
| day1-31d | 39900 | 99900 | `2026-12-11T09:30:00Z` | `2027-01-11T09:30:00Z` | `2026-12-11T10:30:00Z` | 2678400 | 2674800 | 59919.3548 | **59919** |
| start-instant-31d | 39900 | 99900 | `2026-12-11T09:30:00Z` | `2027-01-11T09:30:00Z` | `2026-12-11T09:30:00Z` | 2678400 | 2678400 | 60000.0000 | **60000** |
| mid-31d | 39900 | 99900 | `2026-12-11T09:30:00Z` | `2027-01-11T09:30:00Z` | `2026-12-21T09:30:00Z` | 2678400 | 1814400 | 40645.1613 | **40645** |
| last-day-31d | 39900 | 99900 | `2026-12-11T09:30:00Z` | `2027-01-11T09:30:00Z` | `2027-01-10T09:30:00Z` | 2678400 | 86400 | 1935.4839 | **1935** |
| 31d-march | 39900 | 99900 | `2027-03-11T09:30:00Z` | `2027-04-11T09:30:00Z` | `2027-03-12T09:30:00Z` | 2678400 | 2592000 | 58064.5161 | **58065** |
| 28d-february-half | 14900 | 39900 | `2027-02-11T09:30:00Z` | `2027-03-11T09:30:00Z` | `2027-02-25T09:30:00Z` | 2419200 | 1209600 | 12500.0000 | **12500** |
| 28d-half-pesewa | 14899 | 39900 | `2027-02-11T09:30:00Z` | `2027-03-11T09:30:00Z` | `2027-02-25T09:30:00Z` | 2419200 | 1209600 | 12500.5000 | **12501** |
| 30d-april | 14900 | 39900 | `2027-04-11T09:30:00Z` | `2027-05-11T09:30:00Z` | `2027-04-21T09:30:00Z` | 2592000 | 1728000 | 16666.6667 | **16667** |
| anchor-31-clamped | 39900 | 99900 | `2027-01-31T08:00:00Z` | `2027-02-28T08:00:00Z` | `2027-02-14T08:00:00Z` | 2419200 | 1209600 | 30000.0000 | **30000** |
| free-to-paid | 0 | 14900 | `2026-12-11T09:30:00Z` | `2027-01-11T09:30:00Z` | `2026-12-21T09:30:00Z` | 2678400 | 1814400 | 10093.5484 | **10094** |
| annual-365d | 383040 | 959040 | `2026-12-11T09:30:00Z` | `2027-12-11T09:30:00Z` | `2027-06-11T09:30:00Z` | 31536000 | 15811200 | 288789.0411 | **288789** |
| annual-leap-366d | 383040 | 959040 | `2027-12-11T09:30:00Z` | `2028-12-11T09:30:00Z` | `2028-03-11T09:30:00Z` | 31622400 | 23760000 | 432786.8852 | **432787** |
| annual-last-day | 383040 | 959040 | `2027-12-11T09:30:00Z` | `2028-12-11T09:30:00Z` | `2028-12-10T09:30:00Z` | 31622400 | 86400 | 1573.7705 | **1574** |

Changes that charge nothing now: every `DOWNGRADE` and `INTERVAL_CHANGE` (annual to monthly included), every change inside the trial, `SAME`. A downgrade never refunds or credits an earlier prorated upgrade charge (O7: "no refund of the earlier prorated charge"; the unused part of the paid period is simply kept, BR-06).

### 6.4 Price changes of an existing plan (BR-09, D3; supersedes [plans.md](plans.md) section 15 / PLAN-03 AC6)

A change of a plan's `monthlyPricePesewas` or `annualDiscountPercent` never touches a running subscription silently. When the plan is saved, `PlansChangedEvent` (extended with the before and after of the price fields) creates a **price change notice** for every subscription on that plan whose locked price for its interval differs from the new final price:

```
notifiedAt           = the instant of the plan save
earliestEffectiveAt  = notifiedAt + priceChangeNoticeDays days            (0 allowed)
appliesAt            = the FIRST renewal instant R of the subscription with R >= earliestEffectiveAt
```

At `appliesAt` the lock is re-snapshotted from the catalog and the renewal charges the new price; renewals before it keep the old price (including renewals inside the notice window). The notice is e-mailed and shown as a banner when created (and a reminder is not repeated, section 16); the member can downgrade or cancel before it applies. A second save of the same plan creates a new notice that REPLACES the first (the notice clock restarts from the latest save); if the price returns to the locked value the notice is dropped. A subscriber who joined after the edit has the current price and no notice. `transactionFeeBps` is display-only and unaffected.
An upgrade to a plan uses that plan's CURRENT catalog price at once (a target plan has no lock); a downgrade takes effect at a renewal and locks the target's catalog price at that renewal.

| case | notifiedAt | noticeDays | renewals | earliestEffectiveAt | appliesAt |
|---|---|---|---|---|---|
| A | `2026-12-28T12:00:00Z` | 30 | 2027-01-11T09:30:00Z, 2027-02-11T09:30:00Z, 2027-03-11T09:30:00Z | `2027-01-27T12:00:00Z` | `2027-02-11T09:30:00Z` |
| B-no-notice | `2026-12-28T12:00:00Z` | 0 | 2027-01-11T09:30:00Z, 2027-02-11T09:30:00Z | `2026-12-28T12:00:00Z` | `2027-01-11T09:30:00Z` |
| C-exact-boundary | `2027-01-12T09:30:00Z` | 30 | 2027-01-11T09:30:00Z, 2027-02-11T09:30:00Z, 2027-03-11T09:30:00Z | `2027-02-11T09:30:00Z` | `2027-02-11T09:30:00Z` |
| D-edited-again-2027-01-20 | `2027-01-20T09:30:00Z` | 30 | 2027-01-11T09:30:00Z, 2027-02-11T09:30:00Z, 2027-03-11T09:30:00Z | `2027-02-19T09:30:00Z` | `2027-03-11T09:30:00Z` |
| E-notified-at-renewal-instant | `2027-01-11T09:30:00Z` | 0 | 2027-01-11T09:30:00Z, 2027-02-11T09:30:00Z | `2027-01-11T09:30:00Z` | `2027-01-11T09:30:00Z` |

### 6.5 Safety rules

- Every charge is `amount > 0` and `<= 100,000,000` pesewas (the plan price bound); a computed zero is "no charge", never a zero-amount Paystack call.
- A client-supplied amount is never used for a charge. The refund amount is the single client money input and is bounded by the server (6.7).
- The ledger stores amounts and currency per row; `amount`, `currency`, `reference`, `tenant` and `purpose` of a payment never change after insert; adjustments and documents are insert-only (S6, section 10).

### 6.6 Tax (D4, O9: no tax is assumed; the fields exist and are empty)

`taxRateBps` (integer basis points, 150 = 1.5%) and `taxInclusive` are settings. While `taxRateBps` is `null` there is no tax line on any document and every `taxPesewas` is `0`. When it is set (illustrative formulas, the rate and treatment come from the owner's tax advice, O9):

```
INCLUSIVE (default; the price is final, the tax is extracted):   charge = price
    net = round_half_up(charge x 10000 / (10000 + taxRateBps))          tax = charge - net
EXCLUSIVE (the tax is added to the price):                          net = price        tax = round_half_up(net x taxRateBps / 10000)        charge = net + tax
```

In exclusive mode the proration delta of 6.3 is the NET and the tax is added to it (`chargeTaxPesewas`); every amount a client is shown (`nextBilling.amountPesewas`, `chargeNowPesewas`) is the amount the card is charged. A rate of 0 behaves as no tax. A setting change applies to charges made after the save; issued documents keep their snapshot (section 10).

| mode | input | bps | net | tax | total |
|---|---|---|---|---|---|
| INCLUSIVE | 39900 | 1500 | 34696 | 5204 | 39900 |
| INCLUSIVE | 14900 | 1500 | 12957 | 1943 | 14900 |
| INCLUSIVE | 39900 | 250 | 38927 | 973 | 39900 |
| INCLUSIVE | 1 | 1500 | 1 | 0 | 1 |
| INCLUSIVE | 39900 | 0 | 39900 | 0 | 39900 |
| EXCLUSIVE | 39900 | 1500 | 39900 | 5985 | 45885 |
| EXCLUSIVE | 14901 | 1250 | 14901 | 1863 | 16764 |
| EXCLUSIVE | 1 | 5000 | 1 | 1 | 2 |
| EXCLUSIVE | 10 | 5000 | 10 | 5 | 15 |

### 6.7 Refunds and credit notes (BR-08, O11)

Refunds are **money only** and recorded by new rows, never by editing: a refund request row (mutable until terminal), an insert-only adjustment row of type `REFUND` (negative amount) written when the refund is completed, and a `CREDIT_NOTE` document. Access and the subscription are unchanged unless the same request says `cancelSubscription: true` (section 7.10).

```
refundableRemaining = payment.amount - sum(refunds COMPLETED) - sum(refunds PENDING)        (0 unless the payment is SUCCESS and purpose != CARD_VERIFY)
allowed when 1 <= amount <= refundableRemaining AND now <= paidAt + refundMaxDays days AND the payment's environment is the one being refunded
```

BILL-06b: a FLAGGED payment that is not `SUCCESS` locally is refundable from the console after a fresh Paystack verify; its `refundableRemaining` is then computed from the VERIFIED remote amount and its window from the payment's `createdAt` (11.6.1).

A credit note for a refund of `a` on an invoice with `net`, `tax`, `total` snapshots (all of the invoice, not of the payment): the NET is allocated proportionally and the LAST refund that brings the cumulative refunded amount to `total` takes the remainder, so the credit notes of an invoice always add up exactly to the invoice:

```
creditNet = round_half_up(a x net / total)        creditTax = a - creditNet              (credit note amounts are negative on the document)
last refund (cumulative = total):  creditNet = net - sum(previous creditNet)       creditTax = a - creditNet
```

| case | invoiceTotal | invoiceNet | invoiceTax | refund# | refundAmount | cumulative | creditNet | creditTax |
|---|---|---|---|---|---|---|---|---|
| A | 39900 | 34696 | 5204 | 1 | 10000 | 10000 | 8696 | 1304 |
| A | 39900 | 34696 | 5204 | 2 | 29900 | 39900 | 26000 | 3900 |
| B | 100 | 87 | 13 | 1 | 33 | 33 | 29 | 4 |
| B | 100 | 87 | 13 | 2 | 33 | 66 | 29 | 4 |
| B | 100 | 87 | 13 | 3 | 34 | 100 | 29 | 5 |

## 7. Lifecycle semantics (FR-06, FR-07, FR-09..12, FR-19, FR-20, BR-01..07)

Every flow below runs through `SubscriptionStateService` (section 3.3) and writes its audit row in the same transaction. "Charge" always means: payment row created first (deterministic reference), Paystack called, outcome resolved by `verify`, state changed only from the VERIFIED outcome (BR-03, S3, S4).

### 7.1 Trial with a card (D1, FR-09, BR-02)

A trial starts when provisioning completes (section 5.5): `TRIALING`, `trialEndsAt = now + plan.trialDays` (set once), full access with the plan's features and limits. The summary carries `trialEndsAt` and `serverTime` (the client derives "N days left" for display). A plan change inside the trial applies immediately with no charge (6.3). `trialDays` edits affect only trials that start later.

### 7.2 First charge at trial end

A dedicated scheduler (PLATFORM scope, every `billingRunIntervalSeconds`, bounded batch, `FOR UPDATE SKIP LOCKED`, leader lock) selects `TRIALING` subscriptions of mode `PAYSTACK` with `trialEndsAt <= now` (a trial ending exactly now is due) and `cancelAtPeriodEnd = false`. For each: payment row `sub-<env>-<tenantId>-tc-0-1` (`TRIAL_CONVERSION`, amount `lockedPricesPesewas[interval]` plus tax in exclusive mode) is inserted BEFORE the Paystack call, event E3, `charge_authorization` with that reference, then `verify`.
Success: E2: `ACTIVE`, `anchorAt = trialEndsAt` (not the charge time), period `[trialEndsAt, trialEndsAt + 1 interval)`, `next_billing_at` = period end, invoice and receipt, `PaymentSucceeded` event. Failure: E5 and the failure policy of section 8 (the same policy for the first charge and for renewals, D2). A timeout leaves the row `PENDING`; the verify / reconcile path resolves it; a second call with the same reference is never made as a new charge (a duplicate-reference answer from Paystack is treated as "exists, verify it").
A trial is never charged without a card on file: a `PAYSTACK` subscription always has one; a `MANUAL` one never enters this job (7.12).

### 7.3 Cancel during the trial (D5)

`cancelAtPeriodEnd = true` keeps full access until `trialEndsAt`, the job does NOT charge, and at `trialEndsAt` the subscription becomes `CANCELED` (E11, access `READ_ONLY`, payment `NONE`). Reactivate before `trialEndsAt` clears the flag; after it the subscription has ended (7.5).

<!-- example: trial-cancel-result response CancelResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "cancelEffectiveAt": "2026-12-11T09:30:00Z",
    "summary": {
      "view": "FULL",
      "serverTime": "2026-12-03T10:00:00Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "monthlyPricePesewas": 39900,
        "annualPricePesewas": 383040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "TRIALING",
        "cancelAtPeriodEnd": true,
        "complimentary": false,
        "paymentStatus": "CURRENT",
        "accessState": "FULL"
      },
      "trialEndsAt": "2026-12-11T09:30:00Z",
      "currentPeriod": null,
      "cancelEffectiveAt": "2026-12-11T09:30:00Z",
      "complimentaryUntil": null,
      "nextBilling": null,
      "lockedPricePesewas": 39900,
      "grace": null,
      "pendingChange": null,
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": true,
        "canCancel": false,
        "canReactivate": true,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [
        {
          "kind": "CANCELLATION_SCHEDULED",
          "severity": "INFO",
          "dismissible": true,
          "params": {
            "effectiveAt": "2026-12-11T09:30:00Z"
          }
        }
      ],
      "version": 4
    }
  }
}
```

### 7.4 Cancel and reactivate (FR-19, FR-20, BR-05)

- **Cancel** (`POST /api/v1/admin/billing/cancel`, body `{reason?}` plain text <= 500; ADMIN): sets `cancelAtPeriodEnd`, refunds nothing, access stays `FULL` until the end of the paid period (`cancelEffectiveAt` = `currentPeriod.end`; the trial end while `TRIALING`; `grace.endsAt` while `PAST_DUE`, O25: access follows the grace schedule and the subscription ends at grace end; if the amount is settled in grace the paid period then runs to its end and the flag takes effect there). It clears a pending plan change. The response states the effective date. Cancel is idempotent: repeating it changes nothing and writes no second audit row. Both are audited with the reason and the ADMIN user id.
- **Reactivate** (`POST /api/v1/admin/billing/reactivate`): before the subscription ended, clears the flag and keeps the same authorization (FR-20; subject to the authorization still being valid: an expired card is shown by the card-expiring banner and the next charge fails into the failure policy). During grace it clears the flag but does NOT skip payment. After the end: `409 USE_SUBSCRIBE`.

<!-- example: cancel-request valid CancelRequest -->
```json
{
  "reason": "Closing the shop for now"
}
```

<!-- example: cancel-request-empty valid CancelRequest -->
```json
{}
```

<!-- example: cancel-request-bad-reason invalid CancelRequest 400 -->
```json
{
  "reason": "line break"
}
```

<!-- example: cancel-result response CancelResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "cancelEffectiveAt": "2027-01-11T09:30:00Z",
    "summary": {
      "view": "FULL",
      "serverTime": "2027-01-02T10:00:00Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "monthlyPricePesewas": 39900,
        "annualPricePesewas": 383040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "ACTIVE",
        "cancelAtPeriodEnd": true,
        "complimentary": false,
        "paymentStatus": "CURRENT",
        "accessState": "FULL"
      },
      "trialEndsAt": null,
      "currentPeriod": {
        "start": "2026-12-11T09:30:00Z",
        "end": "2027-01-11T09:30:00Z"
      },
      "cancelEffectiveAt": "2027-01-11T09:30:00Z",
      "complimentaryUntil": null,
      "nextBilling": null,
      "lockedPricePesewas": 39900,
      "grace": null,
      "pendingChange": null,
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": true,
        "canCancel": false,
        "canReactivate": true,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [
        {
          "kind": "CANCELLATION_SCHEDULED",
          "severity": "INFO",
          "dismissible": true,
          "params": {
            "effectiveAt": "2027-01-11T09:30:00Z"
          }
        }
      ],
      "version": 6
    }
  }
}
```

<!-- example: reactivate-result response SummaryEnvelopeFull 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2027-01-03T10:00:00Z",
    "billingEnabled": true,
    "billingMode": "PAYSTACK",
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "ACTIVE",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "CURRENT",
      "accessState": "FULL"
    },
    "trialEndsAt": null,
    "currentPeriod": {
      "start": "2026-12-11T09:30:00Z",
      "end": "2027-01-11T09:30:00Z"
    },
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": {
      "at": "2027-01-11T09:30:00Z",
      "amountPesewas": 39900,
      "planCode": "GROWTH",
      "interval": "MONTHLY",
      "reason": "RENEWAL"
    },
    "lockedPricePesewas": 39900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "actions": {
      "canChangePlan": true,
      "canCancel": true,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [],
    "version": 7
  }
}
```

<!-- example: reactivate-too-late response CodeErrorEnvelope 409 -->
```json
{
  "description": "This subscription has ended. Subscribe again.",
  "data": {
    "code": "USE_SUBSCRIBE"
  }
}
```

### 7.5 A new subscription after the previous one ended (O26)

`POST /api/v1/admin/billing/subscribe` `{planId, interval}` + `Idempotency-Key` (ADMIN). Allowed when the subscription is `CANCELED` or `EXPIRED`, or when the tenant is in `MANUAL` mode with a card on file and no paid term (7.12). It needs a card on file (`409 CARD_REQUIRED`; the member adds one first, 9.5) and a plan that is active and public (else `409 CHANGE_NOT_ALLOWED` reason `PLAN_NOT_PURCHASABLE`). The member is **charged now** the plan price for the chosen interval (reference `sub-<env>-<tenantId>-sb-<generation>-1`, purpose `RENEWAL`, tax per 6.6), the anchor is the payment instant, the period is `[now, now + 1 interval)`, **no second trial**. Success E13 (`200`, `APPLIED`); unknown outcome `202 PAYMENT_PENDING`, the subscription stays ended until the verified success; a decline is `409 PAYMENT_FAILED` and starts no grace (BR-04). A live subscription: `409 ALREADY_SUBSCRIBED`.

<!-- example: subscribe-request valid SubscribeRequest -->
```json
{
  "planId": 2,
  "interval": "MONTHLY"
}
```

<!-- example: subscribe-request-bad-interval invalid SubscribeRequest 400 -->
```json
{
  "planId": 2,
  "interval": "WEEKLY"
}
```

<!-- example: subscribe-result response SubscribeResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "outcome": "APPLIED",
    "payment": {
      "id": 9010,
      "reference": "sub-l-12-sb-1-1",
      "purpose": "RENEWAL",
      "status": "SUCCESS",
      "amountPesewas": 39900,
      "currency": "GHS",
      "attemptNo": 1,
      "planCode": "GROWTH",
      "planName": "Growth",
      "interval": "MONTHLY",
      "periodStart": "2027-01-20T10:00:00Z",
      "periodEnd": "2027-02-20T10:00:00Z",
      "createdAt": "2027-01-20T10:00:00Z",
      "paidAt": "2027-01-20T10:00:06Z",
      "failureCode": null,
      "refundedPesewas": 0,
      "documents": []
    },
    "summary": {
      "view": "FULL",
      "serverTime": "2027-01-20T10:00:10Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "monthlyPricePesewas": 39900,
        "annualPricePesewas": 383040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "ACTIVE",
        "cancelAtPeriodEnd": false,
        "complimentary": false,
        "paymentStatus": "CURRENT",
        "accessState": "FULL"
      },
      "trialEndsAt": null,
      "currentPeriod": {
        "start": "2027-01-20T10:00:00Z",
        "end": "2027-02-20T10:00:00Z"
      },
      "cancelEffectiveAt": null,
      "complimentaryUntil": null,
      "nextBilling": {
        "at": "2027-02-20T10:00:00Z",
        "amountPesewas": 39900,
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "reason": "RENEWAL"
      },
      "lockedPricePesewas": 39900,
      "grace": null,
      "pendingChange": null,
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": true,
        "canCancel": true,
        "canReactivate": false,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [],
      "version": 13
    }
  }
}
```

<!-- example: already-subscribed-error response CodeErrorEnvelope 409 -->
```json
{
  "description": "You already have a subscription.",
  "data": {
    "code": "ALREADY_SUBSCRIBED"
  }
}
```

<!-- example: use-subscribe-error response CodeErrorEnvelope 409 -->
```json
{
  "description": "This subscription has ended. Subscribe again.",
  "data": {
    "code": "USE_SUBSCRIBE"
  }
}
```

### 7.6 Upgrade now (FR-10, BR-07, O24)

Two calls: `POST /changes/preview` then `POST /changes` with the `previewToken` and an `Idempotency-Key` (section 9.6). For an `UPGRADE` the server inserts the payment row (reference `sub-<env>-<tenantId>-up-<changeSequence>-1`, purpose `UPGRADE`, the target plan and interval stored on the row), charges the stored authorization for `chargeNowPesewas`, verifies, and ONLY THEN applies the new plan, lock and entitlements (E14), writes invoice and receipt, and evicts the cache after commit so the next request has the new entitlements. The period, anchor and period end do not change; the next renewal charges the new plan's price.
A failed charge changes nothing (`409 PAYMENT_FAILED`: plan unchanged, no grace, no state change; the member is asked to update the card). An unknown outcome is `202 PAYMENT_PENDING`: plan unchanged until verified; the later verified success (webhook or reconciliation) applies the upgrade; a later FAILED applies nothing. While an upgrade charge is in flight every other change or retry is `409 PAYMENT_PENDING`. An upgrade is refused while `PAST_DUE` (`409 CHANGE_NOT_ALLOWED` reason `PAYMENT_OVERDUE`: pay the overdue amount first). Inside the trial an upgrade costs nothing (6.3).

### 7.7 Downgrade, interval change, several changes in one cycle (FR-11, FR-12, BR-06)

A `DOWNGRADE` or `INTERVAL_CHANGE` records ONE pending change effective at `currentPeriod.end` (during the trial: applied at once). Access and the paid period are untouched until then (BR-06); the summary shows "Switches to <plan> on <date>". At the renewal instant the change is applied first (E14, lock re-snapshotted from the catalog), then the renewal charge uses the new lock. If the usage exceeds the new plan's limits the data is kept and new creates are blocked ([plans.md](plans.md) section 15; the preview lists `overLimitFeatures`).
**Exactly one subscription row per tenant and at most one pending change** (partial unique index). Rules for sequences (BILL-03 AC6 tests every row on the fake):

| Sequence in one cycle | Result |
|---|---|
| upgrade, upgrade | two prorated charges; the second uses the lock written by the first as `oldPrice`; total charged = sum of the two documented prorations |
| upgrade, then downgrade | the downgrade is pending for the renewal; **no refund** of the earlier charge (O7) |
| downgrade, then upgrade | the upgrade applies now (classified against the CURRENT plan) and CLEARS the pending downgrade |
| downgrade, then another downgrade or interval change | the new one REPLACES the pending change |
| choosing the current plan and interval | clears the pending change (`SAME`, `clearsPendingChange`) |
| downgrade, then cancel | the cancellation clears the pending change |
| cancel, then upgrade | allowed; the flag stays; the member keeps the upgraded plan until the paid period ends |
| change, then card failure | plan unchanged, no grace |
| double submit (same `Idempotency-Key`) | one charge, the stored answer is replayed |
| two tabs (different keys, same preview) | the first applies; the second finds a newer subscription `version`: `409 SUBSCRIPTION_VERSION_CONFLICT` (a DB-level race on the pending change: `409 PENDING_CHANGE_CONFLICT`); never two charges |

### 7.8 Price change at the next renewal after notice (D3, BR-09)

See 6.4. **This supersedes PLAN-03 AC6** ("a price change affects only the next billing cycle, no billing yet"): the rule is now "applies from the first renewal on or after `notifiedAt + priceChangeNoticeDays`", with a notice to the member; [plans.md](plans.md) section 15 carries the superseding note in the same PR as this contract.

### 7.9 Complimentary plans (O13, FR-22)

`POST /api/v1/platform/billing/subscriptions/{slug}/complimentary` `{planId, until, reason, allowInactive?, expectedVersion}`: grants the plan with `complimentary = true`, lifecycle `ACTIVE`, access `FULL`, payment `NONE` (E16; any pending change and cancellation flag are cleared; a running trial or paid period is replaced). Billing is paused: no charges, no renewal or trial reminders (only the complimentary-ending notices, section 16), `next_billing_at` empty, no card required. `until`: a future instant at most 5 years ahead, or `null` for open-ended; an inactive plan needs `allowInactive: true`. Fully audited with the reason. `DELETE` (body `{reason, expectedVersion}`) ends it now. Both need an `Idempotency-Key`.
**At the end** (E17, by the admin `DELETE` or by the billing round when `until` has passed; the round runs it with billing off too, it is an admin decision and not a charge): with a card on file (PAYSTACK mode, a usable authorization in the subscription's environment) the paid subscription resumes: ACTIVE, `CURRENT`, the granted plan stays, the billed point is the end instant (`currentPeriod` start = end = the end instant, `nextBillingAt` = anchor = the end instant) and the renewal job charges ONE renewal of the granted plan at the price lock taken at the grant, in its next round, under the normal failure policy (the end itself charges nothing). Without a card the failure policy `NO_CARD` applies (grace from the settings, reminders, ZERO charge attempts; with `graceDays = 0` the access is restricted by the next round): the billed point is the end instant too, so a card verified during the grace is charged ONE renewal for the term that starts there (8.7), a verified success restores `ACTIVE` / `FULL` and converts the tenant to `PAYSTACK` (E8). A grant is refused with `409 PAYMENT_PENDING` while a charge is in flight (it would settle into a complimentary subscription: resolve or release it first, 11.10). Complimentary subscriptions are excluded from revenue, MRR and active counts (section 14). `409 NOT_COMPLIMENTARY` for the end call on a paid subscription.

### 7.10 Refunds (FR-22, BR-08, O11)

`POST /api/v1/platform/billing/payments/{id}/refund` `{amountPesewas, reason, cancelSubscription?, confirmAmountPesewas?}` + `Idempotency-Key` (SUPER_ADMIN, throttled). **Second confirmation:** a refund ABOVE `refundConfirmThresholdPesewas` (default GHS 1,000; 0 = every refund) must carry `confirmAmountPesewas` equal to `amountPesewas` (the amount typed again); missing or different is `400` with that field. (One SUPER_ADMIN with a reason, no second approver, O11.) Only a `SUCCESS` payment (or, BILL-06b, a FLAGGED payment that a fresh Paystack verify shows as a GHS success: 11.6.1) of a purpose other than `CARD_VERIFY`, within `refundMaxDays` of `paidAt`, in the same environment (`REFUND_NOT_ALLOWED` reasons `PAYMENT_NOT_SUCCESSFUL`, `CARD_VERIFY`, `WINDOW_EXPIRED`, `WRONG_ENVIRONMENT`, `NOTHING_REFUNDABLE`); `amountPesewas` 1..`refundableRemainingPesewas` (`409 REFUND_EXCEEDS_REMAINING` with `remainingPesewas`). Partial and repeated refunds are allowed up to the remaining amount.
The refund goes to Paystack with our deterministic refund key `sub-rf-<t|l>-<refundId>` as its `merchant_note`; the refund request row is `PENDING` until Paystack confirms: `200` `COMPLETED` (the adjustment row and the credit note exist) or `202` `PENDING` (finished by the `refund.processed` webhook or reconciliation; `refund.failed` makes it `FAILED` and frees the amount). The original payment, invoice and receipt are never edited (BR-08). The refund changes NO access and NO state, unless the same request carries `cancelSubscription: true`, which schedules non-renewal (E9, the same as `CANCEL_AT_PERIOD_END`; an immediate end is the separate `CANCEL_NOW` action). **Exception, a FLAGGED payment that is not `SUCCESS` (BILL-07c, PO decision 2026-12-01):** its refund never moves the subscription (11.6.1), so `cancelSubscription: true` is refused as body validation, `400` with the field `cancelSubscription`, before the `Idempotency-Key` is taken and before any Paystack call, row or audit (the same key then works for the request without it; `cancelSubscription: false` or no field is accepted). A cancellation there is the separate `CANCEL_AT_PERIOD_END` action. A refund of any other payment (a flagged `SUCCESS` one included) keeps the rule above. Refunding an upgrade charge does not revert the plan. A double click is one refund. A refund in TEST never touches a LIVE record.

<!-- example: refund-request valid RefundRequest -->
```json
{
  "amountPesewas": 10000,
  "reason": "Customer overcharged during onboarding"
}
```

<!-- example: refund-request-cancel valid RefundRequest -->
```json
{
  "amountPesewas": 5000,
  "reason": "Goodwill refund and closing the account",
  "cancelSubscription": true
}
```

<!-- example: refund-request-large valid RefundRequest -->
```json
{
  "amountPesewas": 150000,
  "reason": "Duplicate annual charge, full refund",
  "confirmAmountPesewas": 150000
}
```

<!-- example: refund-confirmation-required response ValidationErrorEnvelope 400 -->
```json
{
  "description": "Validation failed",
  "data": {
    "confirmAmountPesewas": "must repeat the amount for refunds above the confirmation threshold"
  }
}
```

<!-- example: refund-flagged-cancel-refused response ValidationErrorEnvelope 400 -->
```json
{
  "description": "Validation failed",
  "data": {
    "cancelSubscription": "must not be true for a flagged payment: its refund never moves the subscription (cancel it with its own action)"
  }
}
```

<!-- example: refund-request-zero invalid RefundRequest 400 -->
```json
{
  "amountPesewas": 0,
  "reason": "Customer overcharged during onboarding"
}
```

<!-- example: refund-request-no-reason invalid RefundRequest 400 -->
```json
{
  "amountPesewas": 10000
}
```

<!-- example: refund-result-completed response RefundResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "refund": {
      "id": 3001,
      "paymentId": 9001,
      "amountPesewas": 10000,
      "status": "COMPLETED",
      "reason": "Customer overcharged during onboarding",
      "requestedBy": "admin@example.test",
      "requestedAt": "2026-12-30T10:00:00Z",
      "completedAt": "2026-12-30T10:00:05Z",
      "adjustmentId": 7001,
      "creditNoteId": 507,
      "cancelledSubscription": false
    },
    "payment": {
      "id": 9001,
      "reference": "sub-l-12-tc-0-1",
      "purpose": "TRIAL_CONVERSION",
      "status": "SUCCESS",
      "amountPesewas": 39900,
      "currency": "GHS",
      "attemptNo": 1,
      "environment": "LIVE",
      "planCode": "GROWTH",
      "interval": "MONTHLY",
      "periodStart": "2026-12-11T09:30:00Z",
      "periodEnd": "2027-01-11T09:30:00Z",
      "createdAt": "2026-12-11T09:30:00Z",
      "paidAt": "2026-12-11T09:30:07Z",
      "verifiedAt": "2026-12-11T09:30:07Z",
      "feesPesewas": null,
      "failureCode": null,
      "flagged": false,
      "flagReason": null,
      "refundedPesewas": 10000,
      "pendingRefundPesewas": 0,
      "refundableRemainingPesewas": 29900,
      "refundableUntil": "2027-03-11T09:30:07Z",
      "documents": [
        {
          "id": 501,
          "type": "INVOICE",
          "number": "SUB-2026-000001"
        },
        {
          "id": 502,
          "type": "RECEIPT",
          "number": "REC-2026-000001"
        }
      ]
    }
  }
}
```

<!-- example: refund-result-pending response RefundResultEnvelope 202 -->
```json
{
  "description": null,
  "data": {
    "refund": {
      "id": 3002,
      "paymentId": 9004,
      "amountPesewas": 5000,
      "status": "PENDING",
      "reason": "Goodwill refund after the failed renewal",
      "requestedBy": "admin@example.test",
      "requestedAt": "2027-01-13T08:00:00Z",
      "completedAt": null,
      "adjustmentId": null,
      "creditNoteId": null,
      "cancelledSubscription": false
    },
    "payment": {
      "id": 9004,
      "reference": "sub-l-12-rn-1-2",
      "purpose": "RETRY",
      "status": "SUCCESS",
      "amountPesewas": 39900,
      "currency": "GHS",
      "attemptNo": 2,
      "environment": "LIVE",
      "planCode": "GROWTH",
      "interval": "MONTHLY",
      "periodStart": "2027-01-11T09:30:00Z",
      "periodEnd": "2027-02-11T09:30:00Z",
      "createdAt": "2027-01-12T09:30:00Z",
      "paidAt": "2027-01-12T09:30:06Z",
      "verifiedAt": "2027-01-12T09:30:06Z",
      "feesPesewas": null,
      "failureCode": null,
      "flagged": false,
      "flagReason": null,
      "refundedPesewas": 0,
      "pendingRefundPesewas": 5000,
      "refundableRemainingPesewas": 34900,
      "refundableUntil": "2027-04-12T09:30:06Z",
      "documents": [
        {
          "id": 505,
          "type": "INVOICE",
          "number": "SUB-2027-000001"
        },
        {
          "id": 506,
          "type": "RECEIPT",
          "number": "REC-2027-000001"
        }
      ]
    }
  }
}
```

<!-- example: refund-exceeds-remaining response RefundExceedsEnvelope 409 -->
```json
{
  "description": "The refund is more than what is left to refund on this payment.",
  "data": {
    "code": "REFUND_EXCEEDS_REMAINING",
    "remainingPesewas": 29900
  }
}
```

<!-- example: refund-not-allowed-window response RefundNotAllowedEnvelope 409 -->
```json
{
  "description": "This payment is outside the refund window.",
  "data": {
    "code": "REFUND_NOT_ALLOWED",
    "reason": "WINDOW_EXPIRED"
  }
}
```

<!-- example: refund-not-allowed-verify response RefundNotAllowedEnvelope 409 -->
```json
{
  "description": "A card verification hold cannot be refunded here.",
  "data": {
    "code": "REFUND_NOT_ALLOWED",
    "reason": "CARD_VERIFY"
  }
}
```

### 7.11 Manual admin actions (FR-22, BR-10)

`POST /api/v1/platform/billing/subscriptions/{slug}/actions` `{action, reason, expectedVersion, ...}`; `reason` required (plain text 5..500), `expectedVersion` required (stale: `409 SUBSCRIPTION_VERSION_CONFLICT`), SUPER_ADMIN only, throttled per admin. **Every action that moves money (`CHANGE_PLAN` with `charge: true`, `RETRY_PAYMENT_NOW`) and the complimentary grant / end (7.9) require an `Idempotency-Key`** (a network retry replays the stored answer instead of a confusing `409`); the other actions rely on `expectedVersion`. Each action runs through `SubscriptionStateService`, is audited (actor admin id and e-mail, reason, before / after), evicts the cache after commit, and answers with the new `SubscriptionDetail`. A state in which the action is illegal: `409 ACTION_NOT_ALLOWED` with the `action`, `lifecycleStatus` and `accessState`; this includes every money or access action on a `complimentary` subscription (`CHANGE_PLAN` with `charge: true`, `RETRY_PAYMENT_NOW`, `CANCEL_AT_PERIOD_END`, `CANCEL_NOW`, `RESTRICT`, `EXTEND_TRIAL`, `ACTIVATE`: end the complimentary plan first, 7.9). The legal set for the current state is `allowedActions` of the subscription detail (11.2). An action with a payment or subscription decision of its own (`GRANT_COMPLIMENTARY`, `END_COMPLIMENTARY`, `RELEASE_PAYMENT`) is listed there but has its own route and is not accepted by `actions` (`400` on the `action` field).

| `action` | Extra fields | Legal from | Effect |
|---|---|---|---|
| `ACTIVATE` | `until?` (future, <= 5 years) | any live or ended state, and `AWAITING_PAYMENT` (PLAN-07a: opens a locked store without payment) | `ACTIVE`, access `FULL`, payment `NONE`, `MANUAL` mode (the paid period of the old life is gone, a pending change and a cancellation flag are cleared); without `until` open-ended; with `until` a fixed term whose end is `nextBillingAt`: the billing round ends it (E12, `EXPIRED`, `READ_ONLY`, `SUBSCRIPTION_ENDED` mail). The price lock is kept; a row without one (a `MANUAL` trial, an ended `MANUAL` row) gets its plan's current catalog price for its interval (PLAN-08f review Q-5, 7.13.7: 0 for a free plan). Not for a `complimentary` subscription (use the complimentary endpoints); `409 PAYMENT_PENDING` while a charge is in flight (it would settle into a manual subscription: resolve or release it first) |
| `RESTRICT` | | `TRIALING`, `ACTIVE`, `PAST_DUE`, not complimentary, not already restricted | access `READ_ONLY` now, `manualRestriction = true` (survives payments until `RESTORE`) |
| `RESTORE` | | with `manualRestriction` | clears it and recomputes the access from the lifecycle and grace rules |
| `EXTEND_TRIAL` | `trialEndsAt` (later than the current, in the future, <= now + 365 days) | `TRIALING` | E18: moves the first charge and the reminders (unsent trial reminders are rescheduled) |
| `CHANGE_PLAN` | `planId`, `interval?`, `charge?`, `allowInactive?` | `TRIALING`, `ACTIVE`, `PAST_DUE`, not complimentary | immediate, no charge, the price lock becomes the catalog price of the new plan and interval (a `MANUAL` trial keeps no lock and follows the catalog, PLAN-08f review Q-4, 7.13.7; a pending change is cleared; an inactive or private target needs `allowInactive: true`, else `409 CHANGE_NOT_ALLOWED PLAN_NOT_PURCHASABLE`); with `charge: true` through the normal prorated path of the member API with the console as caller (classification and amount from server state, the stored card is charged, a downgrade or interval change is scheduled for the period end as for a member; the member rules `CHANGE_NOT_ALLOWED` apply, `409 PAYMENT_FAILED` on a decline, `202` when the outcome is not known yet; **`Idempotency-Key` required**); the SUPER_ADMIN's reason is audited as `ADMIN_PLAN_CHANGED` (`ADMIN_PLAN_CHANGE_PENDING` for a `202`) |
| `CANCEL_NOW` | | `TRIALING`, `ACTIVE`, `PAST_DUE`, `AWAITING_PAYMENT` (PLAN-07a), not complimentary | E11 now: `CANCELED`, `READ_ONLY` (no refund) |
| `CANCEL_AT_PERIOD_END` | | same, flag not set | E9 |
| `REACTIVATE` | | same, flag set | E10: the admin's reversal of a scheduled cancellation on the tenant's behalf (an ended subscription is not offered it) |
| `RETRY_PAYMENT_NOW` | | `PAST_DUE` in `PAYSTACK` mode, or in a `NO_CARD` grace | ONE attempt through the section 8 path with the card on file (`409 CARD_REQUIRED` without one, `409 BILLING_NOT_CONFIGURED` with billing off; `409 PAYMENT_PENDING` while one is in flight, with `reason PAYMENT_UNDER_REVIEW` when it is flagged: a flagged payment is never retried, re-sent or re-verified, release it first, 11.10; **`Idempotency-Key` required**). `200` with the detail, `202` when the attempt's outcome is not known yet (it stays `PENDING`) |
| `CLEAR_PENDING_CHANGE` | | with a pending change | clears it |

<!-- example: action-activate-request valid SubscriptionActionRequest -->
```json
{
  "action": "ACTIVATE",
  "reason": "Paid by bank transfer, manual activation",
  "expectedVersion": 9,
  "until": "2027-03-11T09:30:00Z"
}
```

<!-- example: action-restrict-request valid SubscriptionActionRequest -->
```json
{
  "action": "RESTRICT",
  "reason": "Chargeback suspected, restricting paid features",
  "expectedVersion": 9
}
```

<!-- example: action-restore-request valid SubscriptionActionRequest -->
```json
{
  "action": "RESTORE",
  "reason": "Verified payment received manually",
  "expectedVersion": 10
}
```

<!-- example: action-extend-trial-request valid SubscriptionActionRequest -->
```json
{
  "action": "EXTEND_TRIAL",
  "reason": "Onboarding delayed by the support team",
  "expectedVersion": 2,
  "trialEndsAt": "2027-01-27T10:00:00Z"
}
```

<!-- example: action-change-plan-request valid SubscriptionActionRequest -->
```json
{
  "action": "CHANGE_PLAN",
  "reason": "Customer agreed an upgrade by phone",
  "expectedVersion": 9,
  "planId": 3,
  "interval": "MONTHLY",
  "charge": true
}
```

<!-- example: action-cancel-now-request valid SubscriptionActionRequest -->
```json
{
  "action": "CANCEL_NOW",
  "reason": "Account closed at the owner's request",
  "expectedVersion": 9
}
```

<!-- example: action-cancel-at-period-end-request valid SubscriptionActionRequest -->
```json
{
  "action": "CANCEL_AT_PERIOD_END",
  "reason": "Owner asked to stop renewals",
  "expectedVersion": 9
}
```

<!-- example: action-reactivate-request valid SubscriptionActionRequest -->
```json
{
  "action": "REACTIVATE",
  "reason": "Owner asked to keep the subscription",
  "expectedVersion": 10
}
```

<!-- example: action-retry-payment-request valid SubscriptionActionRequest -->
```json
{
  "action": "RETRY_PAYMENT_NOW",
  "reason": "Owner updated the card by phone",
  "expectedVersion": 9
}
```

<!-- example: action-clear-pending-change-request valid SubscriptionActionRequest -->
```json
{
  "action": "CLEAR_PENDING_CHANGE",
  "reason": "Owner changed their mind",
  "expectedVersion": 7
}
```

<!-- example: action-missing-reason invalid SubscriptionActionRequest 400 -->
```json
{
  "action": "RESTRICT",
  "expectedVersion": 9
}
```

<!-- example: action-short-reason invalid SubscriptionActionRequest 400 -->
```json
{
  "action": "RESTRICT",
  "reason": "no",
  "expectedVersion": 9
}
```

<!-- example: action-unknown invalid SubscriptionActionRequest 400 -->
```json
{
  "action": "DELETE_EVERYTHING",
  "reason": "this should never work",
  "expectedVersion": 9
}
```

<!-- example: action-result-restrict response SubscriptionDetailEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "tenant": {
      "id": 12,
      "slug": "acme",
      "displayName": "Acme Widgets",
      "ownerEmail": "owner@acme.example"
    },
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "ACTIVE",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "CURRENT",
      "accessState": "READ_ONLY"
    },
    "billingMode": "PAYSTACK",
    "environment": "LIVE",
    "manualRestriction": true,
    "trialEndsAt": "2026-12-11T09:30:00Z",
    "currentPeriod": {
      "start": "2027-01-11T09:30:00Z",
      "end": "2027-02-11T09:30:00Z"
    },
    "anchorAt": "2026-12-11T09:30:00Z",
    "nextBillingAt": "2027-02-11T09:30:00Z",
    "lockedPricesPesewas": {
      "MONTHLY": 39900,
      "ANNUAL": 383040
    },
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "complimentary": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "version": 10,
    "timeline": [
      {
        "at": "2027-01-11T09:30:04Z",
        "event": "CHARGE_FAILED",
        "from": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "PAST_DUE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "RETRYING",
          "accessState": "GRACE"
        },
        "actorType": "SYSTEM",
        "reference": "sub-l-12-rn-1-1"
      },
      {
        "at": "2026-12-21T09:30:05Z",
        "event": "UPGRADE_APPLIED",
        "from": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "MEMBER",
        "reference": "sub-l-12-up-1-1"
      },
      {
        "at": "2026-12-11T09:30:07Z",
        "event": "TRIAL_CHARGE_SUCCEEDED",
        "from": {
          "lifecycleStatus": "TRIALING",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "SYSTEM",
        "reference": "sub-l-12-tc-0-1"
      },
      {
        "at": "2026-11-27T09:30:00Z",
        "event": "TRIAL_STARTED",
        "from": null,
        "to": {
          "lifecycleStatus": "TRIALING",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "SYSTEM",
        "reference": null
      }
    ],
    "payments": [
      {
        "id": 9003,
        "reference": "sub-l-12-rn-1-1",
        "purpose": "RENEWAL",
        "status": "FAILED",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "periodStart": "2027-01-11T09:30:00Z",
        "periodEnd": "2027-02-11T09:30:00Z",
        "createdAt": "2027-01-11T09:30:00Z",
        "paidAt": null,
        "verifiedAt": null,
        "feesPesewas": null,
        "failureCode": "INSUFFICIENT_FUNDS",
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 0,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 0,
        "refundableUntil": null,
        "documents": []
      },
      {
        "id": 9002,
        "reference": "sub-l-12-up-1-1",
        "purpose": "UPGRADE",
        "status": "SUCCESS",
        "amountPesewas": 40645,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "SCALE",
        "interval": "MONTHLY",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "createdAt": "2026-12-21T09:30:00Z",
        "paidAt": "2026-12-21T09:30:05Z",
        "verifiedAt": "2026-12-21T09:30:05Z",
        "feesPesewas": null,
        "failureCode": null,
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 0,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 40645,
        "refundableUntil": "2027-03-21T09:30:05Z",
        "documents": [
          {
            "id": 503,
            "type": "INVOICE",
            "number": "SUB-2026-000002"
          },
          {
            "id": 504,
            "type": "RECEIPT",
            "number": "REC-2026-000002"
          }
        ]
      },
      {
        "id": 9001,
        "reference": "sub-l-12-tc-0-1",
        "purpose": "TRIAL_CONVERSION",
        "status": "SUCCESS",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "createdAt": "2026-12-11T09:30:00Z",
        "paidAt": "2026-12-11T09:30:07Z",
        "verifiedAt": "2026-12-11T09:30:07Z",
        "feesPesewas": null,
        "failureCode": null,
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 10000,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 29900,
        "refundableUntil": "2027-03-11T09:30:07Z",
        "documents": [
          {
            "id": 501,
            "type": "INVOICE",
            "number": "SUB-2026-000001"
          },
          {
            "id": 502,
            "type": "RECEIPT",
            "number": "REC-2026-000001"
          }
        ]
      }
    ],
    "documents": [
      {
        "id": 504,
        "type": "RECEIPT",
        "number": "REC-2026-000002"
      },
      {
        "id": 503,
        "type": "INVOICE",
        "number": "SUB-2026-000002"
      },
      {
        "id": 502,
        "type": "RECEIPT",
        "number": "REC-2026-000001"
      },
      {
        "id": 501,
        "type": "INVOICE",
        "number": "SUB-2026-000001"
      },
      {
        "id": 507,
        "type": "CREDIT_NOTE",
        "number": "CN-2026-000001"
      }
    ],
    "adjustments": [
      {
        "id": 7001,
        "type": "REFUND",
        "amountPesewas": -10000,
        "paymentId": 9001,
        "reason": "Customer overcharged during onboarding",
        "actorEmail": "admin@example.test",
        "createdAt": "2026-12-30T10:00:05Z"
      }
    ],
    "recentAudit": [
      {
        "id": 9112,
        "occurredAt": "2027-01-11T09:30:04Z",
        "actorType": "SYSTEM",
        "actorId": null,
        "actorEmail": null,
        "tenantId": 12,
        "tenantSlug": "acme",
        "action": "PAYMENT_FAILED",
        "reference": "sub-l-12-rn-1-1",
        "reason": null,
        "before": {
          "lifecycleStatus": "ACTIVE",
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "after": {
          "lifecycleStatus": "PAST_DUE",
          "paymentStatus": "RETRYING",
          "accessState": "GRACE"
        }
      },
      {
        "id": 9087,
        "occurredAt": "2026-12-30T10:00:05Z",
        "actorType": "PLATFORM_ADMIN",
        "actorId": 1,
        "actorEmail": "admin@example.test",
        "tenantId": 12,
        "tenantSlug": "acme",
        "action": "REFUND_COMPLETED",
        "reference": "sub-l-12-tc-0-1",
        "reason": "Customer overcharged during onboarding",
        "before": {
          "refundedPesewas": 0
        },
        "after": {
          "refundedPesewas": 10000
        }
      }
    ],
    "allowedActions": [
      "ACTIVATE",
      "RESTORE",
      "CHANGE_PLAN",
      "CANCEL_NOW",
      "CANCEL_AT_PERIOD_END",
      "GRANT_COMPLIMENTARY"
    ],
    "releasablePaymentId": null
  }
}
```

<!-- example: action-result-extend-trial response SubscriptionDetailEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "tenant": {
      "id": 12,
      "slug": "acme",
      "displayName": "Acme Widgets",
      "ownerEmail": "owner@acme.example"
    },
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "TRIALING",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "CURRENT",
      "accessState": "FULL"
    },
    "billingMode": "PAYSTACK",
    "environment": "LIVE",
    "manualRestriction": false,
    "trialEndsAt": "2027-01-27T10:00:00Z",
    "currentPeriod": null,
    "anchorAt": "2026-12-11T09:30:00Z",
    "nextBillingAt": "2027-01-27T10:00:00Z",
    "lockedPricesPesewas": {
      "MONTHLY": 39900,
      "ANNUAL": 383040
    },
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "complimentary": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "version": 3,
    "timeline": [],
    "payments": [],
    "documents": [],
    "adjustments": [],
    "recentAudit": [],
    "allowedActions": [
      "ACTIVATE",
      "RESTRICT",
      "EXTEND_TRIAL",
      "CHANGE_PLAN",
      "CANCEL_NOW",
      "CANCEL_AT_PERIOD_END",
      "GRANT_COMPLIMENTARY"
    ],
    "releasablePaymentId": null
  }
}
```

<!-- example: action-not-allowed response ActionNotAllowedEnvelope 409 -->
```json
{
  "description": "This action is not allowed for the subscription's current state.",
  "data": {
    "code": "ACTION_NOT_ALLOWED",
    "action": "EXTEND_TRIAL",
    "lifecycleStatus": "ACTIVE",
    "accessState": "FULL"
  }
}
```

<!-- example: action-billing-managed response BillingManagedEnvelope 409 -->
```json
{
  "description": "This tenant is billed through Paystack; change it with the billing actions.",
  "data": {
    "code": "BILLING_MANAGED"
  }
}
```

### 7.12 Existing tenants (O4, O22, M11)

Tenants that exist before billing (backfilled `TRIALING` with `trial_ends_at = now + 14 days`, or set `ACTIVE` / `CANCELED` by hand) get `billingMode = MANUAL`, `billingManaged = false`: they keep working under the pre-billing rule, have no card, are never charged and never enter the retry machinery. Their summary shows `billingMode MANUAL`, `card null` and (while trialing) the `TRIAL_NO_CARD` banner asking for a card (example `summary-manual-trial`, 9.1).
When a `MANUAL` member verifies a card (9.5) the tenant converts to `PAYSTACK` (E19) with its current `trialEndsAt` kept (a `TRIALING` one will be charged at that date); a `MANUAL` `ACTIVE` tenant subscribes with `POST /subscribe` (7.5, charged now). A `MANUAL` trial that reaches its end WITHOUT a card enters the failure policy with reason `NO_CARD` (E20: grace and reminders, zero charge attempts; a card added during grace triggers one immediate charge, 8.7). The PLAN-01 bridge keeps working for `MANUAL` tenants and is refused with `409 BILLING_MANAGED` for `PAYSTACK` ones (O22).

### 7.13 No free trial: the store is created locked until its first payment (PLAN-07a, owner decision 2026-12-02)

A plan is not forced to include a free trial: `trialDays` 0 is valid on every plan, including the default sign-up plan ([plans.md](plans.md) section 7). The base plan is not free, so a member who gets no trial pays before using the admin.

#### 7.13.1 When and what

- **Causes** (both follow the same flow, owner choice 2): the signup's plan (PLAN-08h: the chosen one) has `trialDays` 0 (`reason` `NO_TRIAL_ON_PLAN`), or `oneTrialPerCard` withheld the trial (5.7, `reason` `TRIAL_ALREADY_USED`).
- **Signup is unchanged up to provisioning** (owner choice 1, "store created, locked"): the card step still runs (the card is verified and the hold refunded, 5.4), the store is provisioned, and in the same transaction as the tenant becoming `ACTIVE` the subscription is created by E21: `AWAITING_PAYMENT`, payment `NONE`, access `LOCKED`, the plan, the interval chosen at signup (`MONTHLY` when none was sent, PLAN-08h), the locked price (the plan's price for that interval), `billingMode PAYSTACK`, the active environment, no trial, no period, no `nextBillingAt`. No trial mark is written (no trial started). The `FIRST_PAYMENT_REQUIRED` e-mail is queued (16.2).
- **Nothing is ever charged automatically.** No job selects the row (the trial-end, renewal, retry, grace, reminder and term jobs select other lifecycles and a billing date it does not have). The member clicks Pay (7.13.3).
- **A FREE plan (price 0) without a trial (PLAN-08d, owner decision 2026-12-02)** has nothing to pay and opens with FULL access at signup in every billing mode: there is no card step (5.1), and in the same transaction as the tenant becoming `ACTIVE` the subscription is created `ACTIVE` / payment `NONE` / access `FULL`, `billingMode MANUAL`, not complimentary, locked price 0 (PLAN-08f review Q-1), with no trial (`trialEndsAt` null), no period and no `nextBillingAt` (the console timeline shows the bridge activation `BRIDGE_ACTIVATED` by `SYSTEM`, audit action `SUBSCRIPTION_CREATED`). It is never locked or read-only, never charged, no e-mail is queued (no `FIRST_PAYMENT_REQUIRED`), and neither the trial-end job (`TRIALING` only) nor the renewal job (`PAYSTACK` with a period end) ever selects it. A reprovision leaves it as it is (no trial clock). The member moves to a paid plan with `POST /subscribe` (7.5), as any `MANUAL` `ACTIVE` store; a platform admin who moves it onto a paid plan locks it until its first payment (PLAN-08f, 7.13.7). The same free store is created when the card step was completed on a paid plan and the platform admin then moved the signup onto a free plan without a trial before provisioning (PLAN-08e L1): the card stays on file, but the row is `MANUAL` with no period and no billing date, never a `PAYSTACK` row a renewal would select. A free plan WITH a trial keeps today's behaviour (E1 with the card step, the pre-billing trial without it; withheld trial: E21 then E24 at once, 5.5 item 3); paid plans are unchanged.
- **Without the card step (PLAN-08c, owner decision 2026-12-02: an unpaid store is ALWAYS locked).** When billing is off, or the card step does not apply (5.1: `cardRequiredAtSignup` off, keys not `VERIFIED`, a store created by the platform admin), and the plan has `trialDays` 0 and a price above 0, the store is NOT the read-only manual store of the pre-billing rule (plans.md 13): in the same transaction as the tenant becoming `ACTIVE`, E21 creates it `AWAITING_PAYMENT` / `NONE` / `LOCKED` with `billingMode` `MANUAL`, no environment, the locked price, no trial and no billing date. Nothing is ever charged automatically. While billing is off its `lockReason` is `ACTIVATION_REQUIRED` and only the platform admin opens it (`ACTIVATE` or `GRANT_COMPLIMENTARY`, 7.13.5). PLAN-08g (owner request 2026-12-03): once billing is on and the active environment's keys are `VERIFIED`, the same store is payable by its owner (`lockReason` `PAYMENT_REQUIRED`: add a card, then `POST /first-payment` at the row's locked price, 7.13.3); the platform admin can still open it. The `FIRST_PAYMENT_REQUIRED` e-mail is queued when such a row is created while it is payable now (for example the console's Approve of a signup whose card step was not finished, 7.13.5); nothing is sent while billing is off or the keys are not verified. A plan with a trial keeps the pre-billing trial rule; a free plan without a trial opens `ACTIVE` (previous item, PLAN-08d). Invariant 7 allows such a `MANUAL` row only with payment `NONE` (V61). PLAN-08h: every row created at provisioning without the card step (this E21, the free `MANUAL` row of PLAN-08d, the `MANUAL` trial of a plan with a trial) carries the interval chosen at signup (`MONTHLY` when none was sent); E21's locked price is the plan's price for it, and a `MANUAL` trial (no locked price, 7.13.7) is charged the plan's price for that interval when a card converts it (E19) or at the NO_CARD-grace charge (8.7).
- **An unpaid store is never deleted automatically**, and nothing expires it. The platform admin may end it with `CANCEL_NOW` (E11, 7.13.5).

#### 7.13.2 The lock (`402 FIRST_PAYMENT_REQUIRED`)

While the store's `accessState` is `LOCKED`, whatever the billing mode (PLAN-08c: billing on or off, `PAYSTACK` or `MANUAL`, our keys verified or not), every request of a member of staff (`ADMIN` or `FRONT_DESK`) on the store's host is answered:

<!-- example: first-payment-required-error response CodeErrorEnvelope 402 -->
```json
{
  "description": "Complete your first payment to open your store.",
  "data": {
    "code": "FIRST_PAYMENT_REQUIRED"
  }
}
```

except these routes (exactly; compared without the query string):

| Route | Why |
|---|---|
| `/api/v1/admin/billing/**` (any method) | pay (`POST /first-payment`), the summary, replace the card (`card/initialize`, `card/verify`), billing history and documents; the usual role rules of section 9 still apply (FRONT_DESK: `GET /summary` only) |
| `GET /api/v1/admin/subscription` | the plan panel (`readOnly` is `false`: the lock is not read-only mode, 3.4) |
| `/api/v1/auth/**` (any method) | sign in and out, OTP, refresh, `GET /auth/me` (own profile), password reset and change |
| the anonymous storefront reads: `GET /api/v1/theme`, `GET /api/v1/category/all`, `GET /api/v1/product/{featured,listing,search,by-ids}`, `GET /api/v1/product/{slug}`, `POST /api/v1/product/{slug}/view` | a staff cookie sent while browsing the shop never turns a public read into a `402` |

- **Order of checks:** tenant resolution (`400`/`404`/`423`), authentication (`401`) and the URL role rules of `SecurityConfig` (`403`) come first; the lock is checked next, BEFORE the controller and its method-level `@PreAuthorize`, the plan gate and validation. So a locked FRONT_DESK calling an ADMIN-only admin route gets `402`, not `403` (nothing is learned: both say "not now"). The lock is ONE error code for every refused route.
- **Who is never locked:** customers (`CUSTOMER` role) and anonymous callers. The storefront of a locked store behaves like a read-only / expired store (no new storefront behaviour in PLAN-07a); the platform host and the platform console are unaffected.
- **Source of truth:** the access state is read through the generation-guarded entitlement cache (tenant from `TenantContext` only), evicted after the commit of every state change (17.4), so the lock is applied and lifted at once and one tenant's state never locks or unlocks another.
- **An unpaid store is always locked (PLAN-08c, owner decision 2026-12-02).** Billing off, a store created without the card step, and a platform fault (the active environment's credentials not `VERIFIED`, our own keys rejected) never fall back to read-only or full access: the same `402` and the same exemptions apply. Only the summary's `actions.lockReason` differs, so the lock screen can say what to do:

  | `lockReason` | When | `canMakeFirstPayment` | Lock screen |
  |---|---|---|---|
  | `PAYMENT_REQUIRED` | billing enabled and the active environment's credentials `VERIFIED`, whatever the billing mode (PLAN-08g, owner request 2026-12-03: also a `MANUAL` store created without the card step, e.g. a signup whose card step expired and was then approved in the console) | `true` with a card on file (the subscription's environment, the active one for a `MANUAL` store) and nothing in flight | "Complete your payment" + Pay; without a card: "Add card and pay" (`card/initialize` + `card/verify`, then `first-payment`, 7.13.3) |
  | `ACTIVATION_REQUIRED` | billing switched off (any billing mode) | `false` | waiting for activation by the platform (`ACTIVATE` / `GRANT_COMPLIMENTARY`) |
  | `PAYMENTS_UNAVAILABLE` | billing enabled but the active environment's credentials not `VERIFIED` (a platform fault, 20.6) | `false` | payments temporarily unavailable; back to `PAYMENT_REQUIRED` as soon as billing works (nothing is written) |

  `lockReason` is `null` for every store that is not `AWAITING_PAYMENT`. The three values are a closed set for this contract: a new value is a contract change agreed with the frontend first (a strict client may refuse an unknown value). It is in the ADMIN (`FULL`) summary only, at `actions.lockReason` next to `actions.canMakeFirstPayment`; the FRONT_DESK (`BANNER`) view has no `actions` and no reason (FRONT_DESK always sees one "store unavailable" screen).

  The `FIRST_PAYMENT_REQUIRED` banner is present whenever the store is `LOCKED`, for all three reasons and for both roles: ADMIN (`FULL` view, params `amountPesewas` and `cardOnFile`) and FRONT_DESK (`BANNER` view, `accessState` `LOCKED`, the banner without params). `POST /first-payment` answers `409 BILLING_NOT_CONFIGURED` for both reasons that cannot pay (7.13.3); before PLAN-08g a `MANUAL` store was always `ACTIVATION_REQUIRED`, now only while billing is off (with billing on and keys not verified it is `PAYMENTS_UNAVAILABLE`, like a `PAYSTACK` store); it never answers `503`: once the row is written an unreachable Paystack is `202 PAYMENT_PENDING`, settled by `verify` and reconciliation. A store that has ALREADY paid is never `LOCKED`: during a platform fault it keeps full access (20.6 Option A, unchanged).
- The lock is not plan-gating and not read-only mode: `402 SUBSCRIPTION_INACTIVE` and `readOnly` are unchanged.

#### 7.13.3 `POST /api/v1/admin/billing/first-payment`

ADMIN, header `Idempotency-Key` (8..64 characters of `A-Za-z0-9_-`, 9.6 rules), no body. ONE charge of the subscription's locked price (plus tax in exclusive mode, 6.6) for its interval, with the default card on file (Paystack `charge_authorization`). The payment row is inserted (purpose `RENEWAL`, reference `sub-<env>-<tenantId>-sb-<generation>-<attempt>`, the new-subscription kind of 7.5) and E22 recorded (payment `PENDING`) BEFORE Paystack is called; the outcome comes from `verify` only (BR-03).

| Outcome | Answer | State |
|---|---|---|
| success (verified) | `200` `SubscribeResult` with `outcome` `APPLIED`, the payment, and the new summary | E24: `ACTIVE` / `CURRENT` / `FULL`; the paid period starts at the payment (`[payment instant, + 1 interval)`, anchor = that instant, `nextBillingAt` = period end); full access at once (the cache is evicted on commit). Invoice and receipt by the existing path (10.1), the `PAYMENT_SUCCEEDED` e-mail (16.2). In reports it is a new subscription, never a trial conversion (14.2) |
| unknown (timeout, `pending`) | `202` `SubscribeResult` with `outcome` `PAYMENT_PENDING` | still `AWAITING_PAYMENT` / `PENDING` / `LOCKED`; resolved by `verify`, the webhook or reconciliation (12, 13), never by charging again; poll `GET /payments/{id}` or the summary |
| declined | `409 PAYMENT_FAILED` with the payment | E23: `AWAITING_PAYMENT` / `FAILED` / `LOCKED`, no grace, no retry schedule, no e-mail; the member may replace the card and pay again |
| verified but flagged (amount, currency, customer mismatch: 11.6.1) | `202` `PAYMENT_PENDING` | the payment stays in flight (flagged, a `STATUS_MISMATCH` finding for ops) and the state records E23 (`AWAITING_PAYMENT` / `FAILED` / `LOCKED`, no retry); the summary shows `PAYMENT_UNDER_REVIEW` and `canMakeFirstPayment` is `false`; further calls answer `409 PAYMENT_PENDING` reason `PAYMENT_UNDER_REVIEW`; only ops release it (11.10: released = `FAILED`, then E23; the member may pay again) |

Retry safety: the same `Idempotency-Key` replays the stored answer (including the `409 PAYMENT_FAILED`) and never charges again; a different key while a charge is in flight is `409 PAYMENT_PENDING` (S4: at most one payment in flight, so never two `SUCCESS` payments for one period); after success every call is `409 CHANGE_NOT_ALLOWED` reason `NOTHING_DUE`. A success that arrives late (webhook or reconciliation of a pending charge) applies E24 exactly once (the ledger rules of 12.6).

Refusals: **the store cannot be paid now** (`lockReason` `ACTIVATION_REQUIRED` or `PAYMENTS_UNAVAILABLE`: billing off, or the active environment's credentials not `VERIFIED`; since PLAN-08g a `MANUAL` store is no longer refused for its mode alone): `409 BILLING_NOT_CONFIGURED` (example `billing-not-configured`), nothing written, nothing charged (PLAN-08c: one code for both reasons; the lock screen follows `lockReason`, not this answer); not awaiting (already open, never locked, ended, plan priced 0): `409 CHANGE_NOT_ALLOWED` reason `NOTHING_DUE`; the charge (price plus tax) above `MAX_CHARGE_PESEWAS` (the cap of `subscribe`, 7.5): `409 CHANGE_NOT_ALLOWED` reason `PLAN_NOT_PURCHASABLE`, nothing charged; no card on file in the subscription's environment: `409 CARD_REQUIRED`; a charge in flight: `409 PAYMENT_PENDING` (or reason `PAYMENT_UNDER_REVIEW`); no key: `400 IDEMPOTENCY_KEY_REQUIRED`; rate limit: `429` (the plan-change bucket, 18).

**A `MANUAL` store awaiting its first payment (PLAN-08g, owner request 2026-12-03).** A store created without the card step and locked `AWAITING_PAYMENT` as a `MANUAL` row (7.13.1: billing off at provisioning, `cardRequiredAtSignup` off, or a signup whose card step expired and was then approved in the console; live case "anc", Starter, no trial) is paid by its owner with the same machinery as a `PAYSTACK` store, as soon as billing is on and the keys are verified (`lockReason` `PAYMENT_REQUIRED`):

1. No card yet (`actions.canMakeFirstPayment` `false`, banner param `cardOnFile` `false`): the ADMIN adds one with `POST /card/initialize` and `POST /card/verify` (9.5: the hosted checkout of the verification hold, refunded at once; the card is stored in the ACTIVE environment; nothing else changes, the row stays `MANUAL` / `AWAITING_PAYMENT` / `LOCKED`). The summary then shows the card and `canMakeFirstPayment` `true`.
2. `POST /first-payment` (this section, same header, same answers). Inside the one transaction that holds the subscription row lock, before the payment row is inserted, the row is converted: E19 `CARD_ATTACHED` makes it `PAYSTACK` in the active environment, still `AWAITING_PAYMENT` / payment `NONE` / `LOCKED`, keeping its plan, interval and **locked price** (`lockedPricePesewas`, written when the store was locked; a catalog price changed since is NOT charged); then E22 and the charge as above. Success: E24, `ACTIVE` / `CURRENT` / `FULL`, the paid period `[payment instant, + 1 interval)`, renewals charge that card (a normal `PAYSTACK` subscription). Decline: E23, the row stays `PAYSTACK` / `AWAITING_PAYMENT` / `FAILED` / `LOCKED` (no grace); the owner may replace the card and pay again. Unknown or flagged: `202 PAYMENT_PENDING` / under review exactly as above (a flagged charge is released by ops only).
3. Safety is that of every first payment: one charge per `Idempotency-Key` (the same key replays the stored answer), `409 PAYMENT_PENDING` while a charge is in flight (never a second charge), `409 CARD_REQUIRED` without a card in the active environment (nothing converted, nothing written), `409 CHANGE_NOT_ALLOWED NOTHING_DUE` once open. Paying never grants a trial and never writes a one-trial mark (5.7 untouched). Tenant from the authenticated session only (a reference or payment of another tenant is a 404); FRONT_DESK is refused (`403`, as for every first payment) and keeps the one "Store unavailable. Contact your store admin." screen.
4. **The platform admin's `ACTIVATE` still works** on the same store (`MANUAL`, no card needed, 7.13.5). Both write under the subscription row lock, so whichever commits first wins and the other is refused cleanly: an `ACTIVATE` that came first leaves the store `ACTIVE` and `first-payment` answers `409 CHANGE_NOT_ALLOWED NOTHING_DUE` (nothing charged); a first payment that came first makes `ACTIVATE` answer `409 PAYMENT_PENDING` while its charge is in flight, and `409 SUBSCRIPTION_VERSION_CONFLICT` for a console that read the row before the payment (the console reloads and sees the paid store).
5. Billing off again before paying: `lockReason` `ACTIVATION_REQUIRED`, `first-payment` `409 BILLING_NOT_CONFIGURED`, nothing written (a row already converted by a declined attempt is a `PAYSTACK` row awaiting payment: the same answers).

**Replace the card first:** `POST /card/initialize` then `POST /card/verify` (9.5) work while locked; while `AWAITING_PAYMENT` the verify only replaces the default card (nothing is charged automatically, unlike the `PAST_DUE` retry of 8.6); the frontend then calls `POST /first-payment`.

<!-- example: first-payment-result response SubscribeResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "outcome": "APPLIED",
    "payment": {
      "id": 9031,
      "reference": "sub-l-31-sb-1-1",
      "purpose": "RENEWAL",
      "status": "SUCCESS",
      "amountPesewas": 14900,
      "currency": "GHS",
      "attemptNo": 1,
      "planCode": "STARTER",
      "planName": "Starter",
      "interval": "MONTHLY",
      "periodStart": "2026-12-02T10:00:00Z",
      "periodEnd": "2027-01-02T10:00:00Z",
      "createdAt": "2026-12-02T10:00:00Z",
      "paidAt": "2026-12-02T10:00:05Z",
      "failureCode": null,
      "refundedPesewas": 0,
      "documents": []
    },
    "summary": {
      "view": "FULL",
      "serverTime": "2026-12-02T10:00:06Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 1,
        "code": "STARTER",
        "name": "Starter",
        "monthlyPricePesewas": 14900,
        "annualPricePesewas": 143040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "ACTIVE",
        "cancelAtPeriodEnd": false,
        "complimentary": false,
        "paymentStatus": "CURRENT",
        "accessState": "FULL"
      },
      "trialEndsAt": null,
      "currentPeriod": {
        "start": "2026-12-02T10:00:00Z",
        "end": "2027-01-02T10:00:00Z"
      },
      "cancelEffectiveAt": null,
      "complimentaryUntil": null,
      "nextBilling": {
        "at": "2027-01-02T10:00:00Z",
        "amountPesewas": 14900,
        "planCode": "STARTER",
        "interval": "MONTHLY",
        "reason": "RENEWAL"
      },
      "lockedPricePesewas": 14900,
      "grace": null,
      "pendingChange": null,
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": true,
        "canCancel": true,
        "canReactivate": false,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [],
      "version": 3
    }
  }
}
```

<!-- example: first-payment-declined response PaymentFailedEnvelope 409 -->
```json
{
  "description": "The payment was declined. Your store stays locked until a payment succeeds. Update your card and try again.",
  "data": {
    "code": "PAYMENT_FAILED",
    "payment": {
      "id": 9030,
      "reference": "sub-l-31-sb-1-1",
      "purpose": "RENEWAL",
      "status": "FAILED",
      "amountPesewas": 14900,
      "currency": "GHS",
      "attemptNo": 1,
      "planCode": "STARTER",
      "planName": "Starter",
      "interval": "MONTHLY",
      "periodStart": "2026-12-02T09:40:00Z",
      "periodEnd": "2027-01-02T09:40:00Z",
      "createdAt": "2026-12-02T09:40:00Z",
      "paidAt": null,
      "failureCode": "DECLINED",
      "refundedPesewas": 0,
      "documents": []
    }
  }
}
```

<!-- example: first-payment-nothing-due response ChangeNotAllowedEnvelope 409 -->
```json
{
  "description": "There is nothing to pay right now.",
  "data": {
    "code": "CHANGE_NOT_ALLOWED",
    "reason": "NOTHING_DUE"
  }
}
```

(The pending answer is a `SubscribeResult` with `outcome` `PAYMENT_PENDING` and `status` `PENDING`, as for `subscribe`; a call while a charge is in flight answers like `payment-pending-error` / `payment-under-review-error`.) The summary of a locked store is example `summary-awaiting-payment` (9.1).

#### 7.13.4 Member actions while awaiting

`cancel` and `reactivate`: `409 CHANGE_NOT_ALLOWED` reason `NOT_ACTIVE` (nothing runs, nothing to cancel). Plan or interval change (`changes/preview`, `changes`): `NOT_ACTIVE`. `retry-payment`: `409 CHANGE_NOT_ALLOWED` reason `NOTHING_DUE` (use `first-payment`). `subscribe`: `409 ALREADY_SUBSCRIBED`. `actions` of the summary: only `canUpdateCard` and `canMakeFirstPayment` (`lockReason` `PAYMENT_REQUIRED`, card on file, nothing in flight; PLAN-08g: for a `PAYSTACK` and a `MANUAL` row alike) can be `true`; `lockReason` says why the store is locked (7.13.2).

#### 7.13.5 Platform admin

The console lists the state with its own filter value and facet (11.1). Legal actions (`allowedActions`, 11.2): `CANCEL_NOW` (E11: `CANCELED` / `READ_ONLY`; the member can later `subscribe`, 7.5), `ACTIVATE` (open the store without payment, `MANUAL`), `GRANT_COMPLIMENTARY` (E16); these two are the only way to open a `MANUAL` store awaiting activation while billing is off (7.13.1); with billing on and keys verified its owner can also pay it (PLAN-08g, 7.13.3: whichever comes first wins, the other is refused cleanly). **Approve sends the payment e-mail (PLAN-08g, orchestrator default 2026-12-04, owner may override):** the console's Approve (`POST /platform/tenants/{slug}/approve`) of a signup whose card step was not finished provisions it as a `MANUAL` store awaiting its first payment (7.13.1); when that store is payable now (`lockReason` `PAYMENT_REQUIRED`: billing on, keys verified) the `FIRST_PAYMENT_REQUIRED` e-mail (16.2, `reason` `NO_TRIAL_ON_PLAN`) is queued in the provisioning transaction, once per store, the same "only while payable now" rule as 7.13.7. Nothing is sent while billing is off or the keys are not verified, and nothing is sent retroactively to stores locked before this release. `RETRY_PAYMENT_NOW`, `EXTEND_TRIAL`, `CHANGE_PLAN`, `RESTRICT` / `RESTORE` and `CANCEL_AT_PERIOD_END` are `409 ACTION_NOT_ALLOWED`. The PLAN-01 bridge answers `409 BILLING_MANAGED` for every store awaiting its first payment, `PAYSTACK` or `MANUAL`. A flagged first charge is released by ops only (11.10, path unchanged). Moving a free store onto a paid plan with the bridge puts it in this state (PLAN-08f, 7.13.7); the console lists it under "Awaiting first payment" like a signup.

#### 7.13.7 A free store moved onto a paid plan (PLAN-08f, owner decision 2026-12-03: "lock it until the owner pays")

- **When.** A platform admin moves a provisioned FREE store onto a PAID plan with the PLAN-01 bridge (`PUT /api/v1/platform/tenants/{slug}/plan` with `planId`, [plans.md](plans.md) section 11). A free store is a subscription row `ACTIVE`, `billingMode MANUAL`, not `complimentary`, whose locked price (`lockedPricePesewas`) is 0. The target plan has a monthly catalog price above 0. A legacy tenant without a subscription row (a `MANUAL` tenant never converted, 11.2) is decided the same way (review Q-3 / S-3): the bridge first creates its row, under the same lock, from the tenant (`subscription_status` `ACTIVE` or `PAST_DUE` gives an `ACTIVE` row at its plan's current monthly catalog price), so a row-less store `ACTIVE` on a free plan is locked exactly like one whose row an earlier change created.
- **The locked price of an `ACTIVE` `MANUAL` row is what the store pays (review Q-1, coordinator decision 2026-12-03).** It is authoritative and always written: the free store of 7.13.1 (also the PLAN-08e L1 path) is created with locked price 0; E21 writes the plan's monthly price (unchanged); a legacy row created `ACTIVE` (from the bridge, or from the free-to-paid decision above) gets its plan's current monthly catalog price; every PLAN-01 bridge plan move that leaves the row `ACTIVE` writes the target plan's current catalog price for the row's interval (annual derived as in [plans.md](plans.md), `PlanPricing`; paid to free writes 0, free to free 0, paid to paid the new price); an activation of a `MANUAL` row without a price, by the bridge (`BRIDGE_ACTIVATED`) or by the billing console's `ACTIVATE` (`ADMIN_ACTIVATED`, review Q-5), writes its plan's current catalog price for the row's interval (a free trial activated either way then pays 0); an activation of a row that has a price (a store awaiting activation, E21 or this lock) keeps it. Migration **V62** (`V62__manual_locked_price.sql`) backfills the `ACTIVE`, `MANUAL`, non-complimentary rows created before this rule with no locked price to their current plan's catalog price for their interval; `PAYSTACK` rows, complimentary grants, rows with a price and every `MANUAL` row that is not `ACTIVE` are untouched, and no transition or audit row is written. Nothing is charged or shown differently by the backfill: an `ACTIVE` `MANUAL` row is never charged by a job, and every reader of its missing locked price used this same catalog price. So for an `ACTIVE` row the row decides, never the catalog: a free store whose plan was priced later is still free, and a store that pays a price on a plan now priced 0 is not. An `ACTIVE` `MANUAL` row without a locked price should no longer exist; if one does, its current plan's monthly catalog price decides.
- **`MANUAL` trials follow the catalog (review Q-2; owner rule: a price change takes effect only from the next renewal after a notice).** A `MANUAL` trial (`TRIALING`, the no-card-step trial), a `MANUAL` NO_CARD grace (`PAST_DUE` after E20) and an ended `MANUAL` row get no price-change notice (6.4 notifies `PAYSTACK` rows only), so they have NO frozen price: none is written at provisioning, V62 skips them, and every transition that leaves a `MANUAL` row `TRIALING` or ended clears it (review Q-4): a bridge cancel (`BRIDGE_CANCELED`), a bridge trial revival of a cancelled store (`trialEndsAt`, `BRIDGE_TRIAL_SET`), a bridge plan move, a console `CHANGE_PLAN` of a trial, `CANCEL_NOW` and the end of a fixed term (`lockedPricePesewas` null; the console detail shows the plan's catalog price, 11.2). A store that was `ACTIVE` at a price, cancelled and revived as a trial therefore pays the catalog price of the moment it is charged, never its old price. The NO_CARD grace after a complimentary term keeps the grant's lock (7.9, 8.7). Until their first paid period they pay the catalog price of the moment they are charged: a card added during the trial (E19) locks the catalog price then, and a card added during the NO_CARD grace is charged the catalog price then (8.7), so both paths charge the same amount after a catalog edit, as before PLAN-08f. The NO_CARD grace reminders of such a row (`GRACE_REMINDER`) carry `amount` 0, as before PLAN-08f (the reminder reads the locked price only; a known gap, not changed here).
- **Refused while a charge is in flight.** When the member has a charge in flight (for example a `POST /subscribe` whose outcome is still unknown, 7.5), the move is refused with `409 PAYMENT_PENDING` (`paymentId`; `reason PAYMENT_UNDER_REVIEW` when that payment is flagged, 17.3): nothing is written and no e-mail is sent, so the settling charge can never silently replace the plan the admin chose. Retry once the payment has settled. The decision is race-free (review S-1): the bridge locks the subscription row (`SELECT ... FOR UPDATE`) BEFORE it reads the in-flight payments and the price, and every member charge (`subscribe`, `first-payment`) locks the same row before it checks the state and inserts its payment. A member charge that got the row first is committed before the bridge reads, so the bridge answers `409 PAYMENT_PENDING`; a bridge that got the row first has locked the store when the member's `subscribe` reads it, so `subscribe` answers `409 ALREADY_SUBSCRIBED` with no payment row: the store can only be paid with `first-payment`, at the price locked at the move, on the admin's plan.
- **What.** In the same transaction as the plan change, `PAID_PLAN_ASSIGNED` (3.2) moves the store to `AWAITING_PAYMENT` / payment `NONE` / access `LOCKED`: no FULL access remains after the move. The projection follows (3.4): `subscriptionStatus PAST_DUE`, `accessState LOCKED`, `billingManaged` true when billing is on. The new plan's monthly price is locked at the move (`lockedPricePesewas`); a later catalog price change does not change what the member pays.
- **`lockReason` follows the billing mode, exactly as for a signup (7.13.2).** Billing on: a `PAYSTACK` row in the active environment, `lockReason` `PAYMENT_REQUIRED` (or `PAYMENTS_UNAVAILABLE` while our own Paystack keys are not verified: a platform fault; the store stays locked, only the reason differs, and it becomes `PAYMENT_REQUIRED` once the keys are verified). Billing off: a `MANUAL` row without an environment, `lockReason` `ACTIVATION_REQUIRED`; only the platform admin opens it (`ACTIVATE` or `GRANT_COMPLIMENTARY`, 7.13.5).
- **E-mail.** `FIRST_PAYMENT_REQUIRED` (16.2) with `reason` `PLAN_CHANGED_TO_PAID` is queued only when the store can be paid now (`lockReason` `PAYMENT_REQUIRED`), once per move. Nothing is sent for `ACTIVATION_REQUIRED` or `PAYMENTS_UNAVAILABLE`.
- **Paying.** The member pays with `POST /api/v1/admin/billing/first-payment` (7.13.3) at the locked price, with the card on file (a free store without a card adds one first with the card endpoints, which the lock never blocks). E24 then opens the store `ACTIVE` / `FULL` with its first period.
- **An admin restriction is kept (review S-M1).** A store restricted by a platform admin (`RESTRICT`, `manualRestriction`) keeps the flag through the move and the first payment: E24 opens it `ACTIVE` / `READ_ONLY` with `manualRestriction` still set, until an admin lifts it with `RESTORE` (7.11). Every other flag is cleared by the move.
- **Audit.** One transition row `PAID_PLAN_ASSIGNED` (actor the platform admin, `before` / `after` state), one billing audit row with action `PLAN_CHANGED_TO_PAID`, the plan audit row `TENANT_PLAN_UPDATE` whose `changes` hold `planCode`, `subscriptionStatus` (to `PAST_DUE`) and `accessState` (to `LOCKED`), and the tenant audit row `CHANGE_PLAN`.
- **The billing console's `CHANGE_PLAN` is not locked (review S-4, owner decision 2026-12-03).** Only the PLAN-01 bridge locks a free store moved onto a paid plan. The billing console's `CHANGE_PLAN` without `charge` (7.11) that moves a FREE store onto a PAID plan keeps FULL access and charges nothing, on purpose: it is a deliberate, audited super-admin override (for example a free upgrade the platform gives a store), recorded as `ADMIN_PLAN_CHANGED` with the admin's reason like every console action; no `PAID_PLAN_ASSIGNED`, no lock and no e-mail. The console warns the admin before confirming such a change (frontend PR #87); the backend needs no field for it (the same free/paid comparison as above).
- **Unchanged.** Free to free, paid to paid and paid to free stay the bridge of PLAN-01 (a plan-only move is recorded as `PLAN_CHANGED`; `BRIDGE_ACTIVATED` / `BRIDGE_CANCELED` only when the status changes); a free store in a `MANUAL` trial (`TRIALING`, a free plan with a trial) moved onto a paid plan stays in its trial on the new plan (no lock, review L2); like every `MANUAL` trial it has no locked price after the move and pays the new plan's catalog price of the moment a card converts it (E19) or of the NO_CARD-grace charge after the trial ends (8.7, review Q-2); a store already awaiting its first payment, or a `PAYSTACK` store, is `409 BILLING_MANAGED` as before; a complimentary store is never locked (the bridge refuses its plan change with `409 ACTION_NOT_ALLOWED` as before: end the grant first, 7.9); a move together with `subscriptionStatus CANCELED` cancels as before (no lock); a store not provisioned yet records the plan only (plans.md 11, PLAN-08d); a member's own `POST /subscribe` from a free store keeps the normal charge rules (7.5). Another tenant is never affected. An explicit `subscriptionStatus ACTIVE` with the paid plan does not keep the store open: the lock wins. Retries (review L3): the same request without a status is idempotent (the second answers `200` and writes nothing), but repeated WITH `subscriptionStatus ACTIVE` the second answers `409 BILLING_MANAGED` (the store is now awaiting its first payment), still writing nothing.
- **Console.** No new field: before the move the console knows the store is free from its tenant summary (`billingStatus ACTIVE`, `billingMode MANUAL`) and its subscription detail (11.2: `lockedPricesPesewas[interval]` is 0 for the row's own `interval`, not `complimentary`; since review Q-1 an `ACTIVE` `MANUAL` row always has its own locked price; a legacy tenant without a row answers with its plan's catalog price, which is exactly the price its row is created with, review Q-3), and that the target plan's `monthlyPricePesewas` is above 0, and confirms "The store will be locked until the owner pays". A `409 PAYMENT_PENDING` answer means the member is paying right now: show it and let the admin retry later. A complimentary store is never locked: its plan change is refused (`409 ACTION_NOT_ALLOWED`, as before), so the console need not warn when the subscription detail (11.2) shows `complimentary`. The answer of `PUT .../plan` already carries the new state (`subscriptionStatus PAST_DUE`, `billingStatus AWAITING_PAYMENT`, `accessState LOCKED`), so the store appears under "Awaiting first payment" (11.1).

#### 7.13.6 Rows from before PLAN-07a

A withheld trial used to start a zero-length `TRIALING` trial (`trial_ends_at` = provisioning instant) that the trial-end job charged in the next round. Such rows are NOT migrated: they are ordinary `TRIALING` rows with `trialEndsAt <= now`, the trial-end job (7.2) charges them exactly as before (first charge, grace and retries of section 8 on a decline), and the reports keep excluding them from trial conversion (`trialGranted` no, 14.2). Only new signups get the pay-first flow. Old `TRIAL_NOT_GRANTED` e-mails still queued are sent with their original subject; the settings flag is renamed `FIRST_PAYMENT_REQUIRED` (value kept) by the migration.

## 8. Failed payments: retries, grace, restriction, restore (D2, FR-13, FR-14)

### 8.1 One policy

The first charge after the trial, a renewal and a member "retry now" share ONE policy driven by the settings of section 4 (`graceDays`, `retryOffsetsDays`, `retryTimeOfDayUtc`). Defaults: 7 days of grace, retries on days 1, 3 and 5 after the first failure, full access with reminders during grace, then `READ_ONLY` for paid features until settled, access returns automatically on payment.

### 8.2 Schedule (snapshot at the first failure)

At the first failure `F` (attempt 1 failed): E5, `graceStartedAt = F`, `graceEndsAt = F + graceDays days`, and the retry schedule is computed and stored: for each offset `o` the attempt instant is `F + o days` with the time of day of `F` (or `retryTimeOfDayUtc` when set), **clamped to `graceEndsAt`** (an attempt is never later than the grace end; the job processes retries BEFORE the grace expiry check of the same round). Attempts are numbered 2, 3, ...; every attempt inserts its own payment row `sub-<env>-<tenantId>-rn-<periodIndex>-<attempt>` before calling Paystack. Later settings edits change only future failures.

**Storage (BILL-04).** The snapshot lives on the subscription row: `graceStartedAt` (`F`), `graceEndsAt` and the ordered attempt instants (column `retry_schedule`, ISO-8601 UTC, attempts 2..n), set by the event that enters `PAST_DUE` (E5, E17 without a card, E20) and cleared by every event that leaves it; E7 clears the schedule (no attempt after the grace) and keeps `graceStartedAt` for the reminders. `next_billing_at` holds the next attempt instant while `paymentStatus` is `RETRYING` (the job's due query). The period anchor (6.2) is the column `anchor_at`, set by E2 (the trial end), E13 (the payment instant), E17 (the end instant) and by an interval change applied at a renewal; renewals never move it.

| failedAt | graceDays | offsets | timeOfDay | attempts 2..n | graceEndsAt |
|---|---|---|---|---|---|
| `2027-01-11T09:30:00Z` | 7 | `1,3,5` | - | 2027-01-12T09:30:00Z, 2027-01-14T09:30:00Z, 2027-01-16T09:30:00Z | `2027-01-18T09:30:00Z` |
| `2027-01-11T09:30:00Z` | 7 | `1,3,5` | 06:00 | 2027-01-12T06:00:00Z, 2027-01-14T06:00:00Z, 2027-01-16T06:00:00Z | `2027-01-18T09:30:00Z` |
| `2027-01-11T09:30:00Z` | 10 | `1,3,5,8` | 23:00 | 2027-01-12T23:00:00Z, 2027-01-14T23:00:00Z, 2027-01-16T23:00:00Z, 2027-01-19T23:00:00Z | `2027-01-21T09:30:00Z` |
| `2027-01-11T09:30:00Z` | 7 | `7` | 23:00 | 2027-01-18T09:30:00Z | `2027-01-18T09:30:00Z` |
| `2027-01-31T18:45:10Z` | 7 | `1,3,5` | - | 2027-02-01T18:45:10Z, 2027-02-03T18:45:10Z, 2027-02-05T18:45:10Z | `2027-02-07T18:45:10Z` |

### 8.3 What "full access with reminders" and "read-only until settled" mean

- `GRACE`: `readOnly` is `false`, every feature of the plan works, no 402 appears; the member sees the `PAYMENT_FAILED_GRACE` banner (ADMIN and FRONT_DESK) and gets the dunning e-mails of section 16 (each once per attempt).
- `READ_ONLY` (after `graceEndsAt`, job E7): `readOnly` is `true` exactly as [plans.md](plans.md) sections 13 and 14: reads of gated routes keep working, gated writes and limit-checked creates answer `402 PLAN_UPGRADE_REQUIRED` reason `SUBSCRIPTION_INACTIVE`; the storefront, checkout, orders and payments of the shop, auth, platform and billing endpoints keep working (never gated, section 17.2). The cache is evicted at once so the very next request is read-only.

### 8.4 Retries, no double charge

The retry job charges the stored authorization at each scheduled attempt: success E8 (`ACTIVE`, `CURRENT`, `FULL`, `grace` cleared, invoice and receipt, `AccessRestored` if it was `READ_ONLY`); failure E6 and the next attempt. Attempt numbers of a period are one more than the highest recorded for it, so a member "retry now" or the card-update attempt (8.6) USES the next scheduled slot instead of repeating a number; the reference of a retry is `rn-<n>-<attempt>` where `n` is the period index of the failed charge (`0` for a failed first charge: `rn-0-2`, `rn-0-3`, ...) and a renewal's `n` is one more than the highest `tc` / `rn` index the tenant ever used (never reused, also after a re-subscription). A FLAGGED (mismatched) charge is never retried, re-sent or re-verified: it enters the grace with no schedule and ops resolves it through its finding. An attempt still in flight when the grace ends (accepted by Paystack, answer pending) defers the restriction for at most 24 hours after `graceEndsAt` (a `grace-expiry-deferred` finding is raised while it defers); after that E7 applies anyway with the attempt still in flight (a `grace-expiry-forced` finding), and a later verified success restores access (E8). Never two attempts for the same (subscription, period, attempt number); never an attempt while a payment is unresolved (`PENDING` is resolved by `verify` first); a non-retryable decline (`AUTHORIZATION_REVOKED`, `CARD_EXPIRED`) skips the remaining card retries (payment `FAILED`, access `GRACE` continues to the end, the banner and mail ask for a new card).
Under every interleaving of scheduled retry, member retry, webhook, reconciliation and admin action: at most one `SUCCESS` per (subscription, period), total charged <= the period price (property test, 200 randomized interleavings, BILL-04 AC6).

### 8.5 Automatic restore

Any VERIFIED success while `GRACE` or `READ_ONLY` (scheduled retry, member retry, webhook, reconciliation, admin-recorded) returns access to `FULL` in the same transaction (E8), clears the grace fields, evicts the cache and queues `ACCESS_RESTORED`. A late `charge.success` webhook after the grace expiry restores too. A payment for an old, superseded period is recorded but does not extend access beyond its own period. A `manualRestriction` is not lifted by a payment.

### 8.6 Member: update the card and retry now (FR-13)

`POST /api/v1/admin/billing/card/initialize` then `POST .../card/verify` replace the default authorization (the old one is marked `REPLACED`, never deleted). If the subscription is `PAST_DUE` the verify also starts ONE immediate charge attempt (the next attempt number, throttled; `409 PAYMENT_PENDING` while one is in flight) and returns it as `retryPayment`. `POST /api/v1/admin/billing/retry-payment` does the same with the card already on file (409 `CHANGE_NOT_ALLOWED` reason `NOTHING_DUE` when the subscription is not `PAST_DUE`; at most 3 per 10 minutes, minimum 60 seconds apart). Success restores access (8.5).

### 8.7 No card (`NO_CARD`, O4, O13)

A subscription without a usable card at the moment a charge is due (a `MANUAL` trial that ended, a complimentary term that ended without a card) enters `PAST_DUE` with `grace.reason = NO_CARD`: payment `FAILED` from the start, access `GRACE`, the reminders ask to add a card, ZERO charge attempts are made; at `graceEndsAt` access becomes `READ_ONLY` as above. A card verified during the grace triggers one immediate charge (8.6).

### 8.8 A plan-change charge that fails never starts grace

A failed or unknown upgrade or new-subscription charge (7.5, 7.6) never starts grace and never changes the plan or the state (BR-07, BR-04, O24); only a failed renewal or trial conversion does. A declined first payment of a locked store (7.13) starts no grace either: it only records `paymentStatus FAILED` (E23) and the store stays locked.

## 9. Member billing API (`/api/v1/admin/billing/**`, FR-04, FR-07, FR-10..13, FR-17..21)

Tenant admin routes. The tenant is ALWAYS the request's resolved tenant (`TenantContext`), never a parameter, so only the caller's own subscription, card, payments and documents exist for the caller (S5). Anonymous, foreign-tenant and platform tokens: `401`; `CUSTOMER`: `403`;
`FRONT_DESK`: `403` everywhere except `GET /summary` (banner subset); suspended tenant: `423` (tenant resolution: the whole-store lock, M14; a suspended tenant cannot pay until the platform reactivates it). All money actions are ADMIN only (S5). Never plan-gated, never `402`, available in `GRACE` and `READ_ONLY` (section 17.2).
An id (payment, document) that belongs to another tenant answers `404` with the SAME body as a missing one.

<!-- example: billing-record-not-found response ErrorEnvelope 404 -->
```json
{
  "description": "Billing record not found",
  "data": null
}
```

### 9.1 `GET /api/v1/admin/billing/summary`

One call for the Billing area and the admin-shell banners. `data` is `BillingSummary` for an ADMIN (`view: "FULL"`) and `BillingBannerView` for a FRONT_DESK (`view: "BANNER"`, accessState and the non-financial banners only). All values are server-computed; the client formats dates and money and does no maths beyond display.

| Key | Meaning |
|---|---|
| `serverTime` | the server clock, so the client computes "N days left" without clock skew |
| `billingEnabled` | the platform master switch. `false`: the platform behaves as before BILL; the area shows the plan panel only |
| `billingMode`, `state` | `PAYSTACK` / `MANUAL`; the three independent fields of section 3 (`lifecycleStatus`, `cancelAtPeriodEnd`, `complimentary`, `paymentStatus`, `accessState`) |
| `plan`, `interval` | the current plan (`id`, `code`, `name`, both prices; catalog values) and billing interval |
| `trialEndsAt`, `currentPeriod`, `cancelEffectiveAt`, `complimentaryUntil` | the dates; `currentPeriod` is `null` while trialing and when ended |
| `nextBilling` | what will be charged next: `{at, amountPesewas, planCode, interval, reason}` (`TRIAL_CONVERSION`, `RENEWAL`, `RETRY`, `FIRST_PAYMENT`: PLAN-07a, the amount that opens a locked store, `at` = now, charged only when the member pays, 7.13); `null` when nothing will be charged (cancellation scheduled, complimentary, ended, `MANUAL`) |
| `lockedPricePesewas` | the price lock of the current interval (6.1) |
| `grace` | `{startedAt, endsAt, nextRetryAt, retriesRemaining, reason}` while `PAST_DUE`; `nextRetryAt` `null` when no attempt is scheduled |
| `pendingChange` | `{kind, planId, planCode, planName, interval, effectiveAt, pricePesewas}` or `null` |
| `priceChange` | the price change notice (6.4) or `null` |
| `card` | display data only (`brand`, `last4`, `expMonth`, `expYear`, `bank`, `expiringSoon`) or `null`; never the authorization code (S1) |
| `actions` | capability flags: `canChangePlan` (PAYSTACK, `TRIALING` or `ACTIVE`, not complimentary, nothing in flight, not `PAST_DUE`), `canCancel` (live, not already scheduled, not complimentary), `canReactivate` (scheduled and live), `canUpdateCard` (billing enabled), `canRetryPayment` (`PAST_DUE`, card on file, nothing in flight), `canSubscribe` (ended, or `MANUAL` with a card and not `AWAITING_PAYMENT`), `canMakeFirstPayment` (PLAN-07a: `lockReason` `PAYMENT_REQUIRED`, card on file, nothing in flight; `POST /first-payment`, 7.13), `lockReason` (PLAN-08c: why a store `AWAITING_PAYMENT` is locked: `PAYMENT_REQUIRED`, `ACTIVATION_REQUIRED` or `PAYMENTS_UNAVAILABLE`, 7.13.2; `null` for every other store; present also when billing is off). The endpoint stays the authority |
| `banners` | prioritized banner codes (9.3) |
| `version` | the subscription version (informational for members) |

<!-- example: summary-trialing response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2026-12-01T09:30:00Z",
    "billingEnabled": true,
    "billingMode": "PAYSTACK",
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "TRIALING",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "CURRENT",
      "accessState": "FULL"
    },
    "trialEndsAt": "2026-12-11T09:30:00Z",
    "currentPeriod": null,
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": {
      "at": "2026-12-11T09:30:00Z",
      "amountPesewas": 39900,
      "planCode": "GROWTH",
      "interval": "MONTHLY",
      "reason": "TRIAL_CONVERSION"
    },
    "lockedPricePesewas": 39900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "actions": {
      "canChangePlan": true,
      "canCancel": true,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [],
    "version": 3
  }
}
```

<!-- example: summary-trial-ending response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2026-12-08T09:30:00Z",
    "billingEnabled": true,
    "billingMode": "PAYSTACK",
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "TRIALING",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "CURRENT",
      "accessState": "FULL"
    },
    "trialEndsAt": "2026-12-11T09:30:00Z",
    "currentPeriod": null,
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": {
      "at": "2026-12-11T09:30:00Z",
      "amountPesewas": 39900,
      "planCode": "GROWTH",
      "interval": "MONTHLY",
      "reason": "TRIAL_CONVERSION"
    },
    "lockedPricePesewas": 39900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "actions": {
      "canChangePlan": true,
      "canCancel": true,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [
      {
        "kind": "TRIAL_ENDING",
        "severity": "INFO",
        "dismissible": true,
        "params": {
          "trialEndsAt": "2026-12-11T09:30:00Z",
          "daysLeft": 3,
          "cardOnFile": true,
          "amountPesewas": 39900
        }
      }
    ],
    "version": 3
  }
}
```

<!-- example: summary-active-pending-downgrade response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2026-12-21T09:31:00Z",
    "billingEnabled": true,
    "billingMode": "PAYSTACK",
    "plan": {
      "id": 3,
      "code": "SCALE",
      "name": "Scale",
      "monthlyPricePesewas": 99900,
      "annualPricePesewas": 959040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "ACTIVE",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "CURRENT",
      "accessState": "FULL"
    },
    "trialEndsAt": null,
    "currentPeriod": {
      "start": "2026-12-11T09:30:00Z",
      "end": "2027-01-11T09:30:00Z"
    },
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": {
      "at": "2027-01-11T09:30:00Z",
      "amountPesewas": 39900,
      "planCode": "GROWTH",
      "interval": "MONTHLY",
      "reason": "RENEWAL"
    },
    "lockedPricePesewas": 99900,
    "grace": null,
    "pendingChange": {
      "kind": "DOWNGRADE",
      "planId": 2,
      "planCode": "GROWTH",
      "planName": "Growth",
      "interval": "MONTHLY",
      "effectiveAt": "2027-01-11T09:30:00Z",
      "pricePesewas": 39900
    },
    "priceChange": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "actions": {
      "canChangePlan": true,
      "canCancel": true,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [
      {
        "kind": "INVOICE_AVAILABLE",
        "severity": "INFO",
        "dismissible": true,
        "params": {
          "documentId": 503,
          "documentType": "INVOICE"
        }
      }
    ],
    "version": 7
  }
}
```

<!-- example: summary-cancel-scheduled response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2027-01-02T10:00:00Z",
    "billingEnabled": true,
    "billingMode": "PAYSTACK",
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "ACTIVE",
      "cancelAtPeriodEnd": true,
      "complimentary": false,
      "paymentStatus": "CURRENT",
      "accessState": "FULL"
    },
    "trialEndsAt": null,
    "currentPeriod": {
      "start": "2026-12-11T09:30:00Z",
      "end": "2027-01-11T09:30:00Z"
    },
    "cancelEffectiveAt": "2027-01-11T09:30:00Z",
    "complimentaryUntil": null,
    "nextBilling": null,
    "lockedPricePesewas": 39900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "actions": {
      "canChangePlan": true,
      "canCancel": false,
      "canReactivate": true,
      "canUpdateCard": true,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [
      {
        "kind": "CANCELLATION_SCHEDULED",
        "severity": "INFO",
        "dismissible": true,
        "params": {
          "effectiveAt": "2027-01-11T09:30:00Z"
        }
      }
    ],
    "version": 6
  }
}
```

<!-- example: summary-grace response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2027-01-11T09:31:00Z",
    "billingEnabled": true,
    "billingMode": "PAYSTACK",
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "PAST_DUE",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "RETRYING",
      "accessState": "GRACE"
    },
    "trialEndsAt": null,
    "currentPeriod": {
      "start": "2026-12-11T09:30:00Z",
      "end": "2027-01-11T09:30:00Z"
    },
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": {
      "at": "2027-01-12T09:30:00Z",
      "amountPesewas": 39900,
      "planCode": "GROWTH",
      "interval": "MONTHLY",
      "reason": "RETRY"
    },
    "lockedPricePesewas": 39900,
    "grace": {
      "startedAt": "2027-01-11T09:30:00Z",
      "endsAt": "2027-01-18T09:30:00Z",
      "nextRetryAt": "2027-01-12T09:30:00Z",
      "retriesRemaining": 3,
      "reason": "PAYMENT_FAILED"
    },
    "pendingChange": null,
    "priceChange": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "actions": {
      "canChangePlan": false,
      "canCancel": true,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": true,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [
      {
        "kind": "PAYMENT_FAILED_GRACE",
        "severity": "WARNING",
        "dismissible": false,
        "params": {
          "graceEndsAt": "2027-01-18T09:30:00Z",
          "nextRetryAt": "2027-01-12T09:30:00Z",
          "amountPesewas": 39900
        }
      }
    ],
    "version": 9
  }
}
```

<!-- example: summary-read-only response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2027-01-18T09:31:00Z",
    "billingEnabled": true,
    "billingMode": "PAYSTACK",
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "PAST_DUE",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "FAILED",
      "accessState": "READ_ONLY"
    },
    "trialEndsAt": null,
    "currentPeriod": {
      "start": "2026-12-11T09:30:00Z",
      "end": "2027-01-11T09:30:00Z"
    },
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": null,
    "lockedPricePesewas": 39900,
    "grace": {
      "startedAt": "2027-01-11T09:30:00Z",
      "endsAt": "2027-01-18T09:30:00Z",
      "nextRetryAt": null,
      "retriesRemaining": 0,
      "reason": "PAYMENT_FAILED"
    },
    "pendingChange": null,
    "priceChange": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "actions": {
      "canChangePlan": false,
      "canCancel": true,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": true,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [
      {
        "kind": "ACCESS_RESTRICTED",
        "severity": "CRITICAL",
        "dismissible": false,
        "params": {
          "graceEndsAt": "2027-01-18T09:30:00Z",
          "amountPesewas": 39900
        }
      }
    ],
    "version": 12
  }
}
```

<!-- example: summary-manual-trial response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2026-12-01T09:30:00Z",
    "billingEnabled": true,
    "billingMode": "MANUAL",
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "TRIALING",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "NONE",
      "accessState": "FULL"
    },
    "trialEndsAt": "2026-12-11T09:30:00Z",
    "currentPeriod": null,
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": null,
    "lockedPricePesewas": 39900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": null,
    "actions": {
      "canChangePlan": false,
      "canCancel": false,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [
      {
        "kind": "TRIAL_NO_CARD",
        "severity": "WARNING",
        "dismissible": false,
        "params": {
          "trialEndsAt": "2026-12-11T09:30:00Z",
          "daysLeft": 10,
          "cardOnFile": false
        }
      }
    ],
    "version": 1
  }
}
```

<!-- example: summary-ended response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2027-01-15T10:00:00Z",
    "billingEnabled": true,
    "billingMode": "PAYSTACK",
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "CANCELED",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "NONE",
      "accessState": "READ_ONLY"
    },
    "trialEndsAt": null,
    "currentPeriod": {
      "start": "2026-12-11T09:30:00Z",
      "end": "2027-01-11T09:30:00Z"
    },
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": null,
    "lockedPricePesewas": 39900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "actions": {
      "canChangePlan": false,
      "canCancel": false,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": false,
      "canSubscribe": true,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [
      {
        "kind": "ACCESS_RESTRICTED",
        "severity": "CRITICAL",
        "dismissible": false,
        "params": {}
      }
    ],
    "version": 8
  }
}
```

<!-- example: summary-complimentary response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2027-01-15T10:00:00Z",
    "billingEnabled": true,
    "billingMode": "PAYSTACK",
    "plan": {
      "id": 3,
      "code": "SCALE",
      "name": "Scale",
      "monthlyPricePesewas": 99900,
      "annualPricePesewas": 959040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "ACTIVE",
      "cancelAtPeriodEnd": false,
      "complimentary": true,
      "paymentStatus": "NONE",
      "accessState": "FULL"
    },
    "trialEndsAt": null,
    "currentPeriod": null,
    "cancelEffectiveAt": null,
    "complimentaryUntil": "2027-06-30T23:59:59Z",
    "nextBilling": null,
    "lockedPricePesewas": 99900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": null,
    "actions": {
      "canChangePlan": false,
      "canCancel": false,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [],
    "version": 5
  }
}
```

<!-- example: summary-billing-not-enabled response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2026-11-20T09:30:00Z",
    "billingEnabled": false,
    "billingMode": "MANUAL",
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "TRIALING",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "NONE",
      "accessState": "FULL"
    },
    "trialEndsAt": "2026-12-11T09:30:00Z",
    "currentPeriod": null,
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": null,
    "lockedPricePesewas": 39900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": null,
    "actions": {
      "canChangePlan": false,
      "canCancel": false,
      "canReactivate": false,
      "canUpdateCard": false,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": null
    },
    "banners": [],
    "version": 0
  }
}
```

The FRONT_DESK view (same endpoint; only non-financial banner kinds, params limited to dates and `daysLeft`; no plan, price, card or payment data):

A store created without a free trial and not paid yet (7.13; `AWAITING_PAYMENT` / `NONE` / `LOCKED`): the frontend shows only the "Complete your payment" screen while the `FIRST_PAYMENT_REQUIRED` banner is present:

<!-- example: summary-awaiting-payment response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2026-12-02T09:35:00Z",
    "billingEnabled": true,
    "billingMode": "PAYSTACK",
    "plan": {
      "id": 1,
      "code": "STARTER",
      "name": "Starter",
      "monthlyPricePesewas": 14900,
      "annualPricePesewas": 143040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "AWAITING_PAYMENT",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "NONE",
      "accessState": "LOCKED"
    },
    "trialEndsAt": null,
    "currentPeriod": null,
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": {
      "at": "2026-12-02T09:35:00Z",
      "amountPesewas": 14900,
      "planCode": "STARTER",
      "interval": "MONTHLY",
      "reason": "FIRST_PAYMENT"
    },
    "lockedPricePesewas": 14900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "actions": {
      "canChangePlan": false,
      "canCancel": false,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": true,
      "lockReason": "PAYMENT_REQUIRED"
    },
    "banners": [
      {
        "kind": "FIRST_PAYMENT_REQUIRED",
        "severity": "CRITICAL",
        "dismissible": false,
        "params": {
          "amountPesewas": 14900,
          "cardOnFile": true
        }
      }
    ],
    "version": 1
  }
}
```

The same lock when the store cannot pay now (PLAN-08c): `lockReason` `ACTIVATION_REQUIRED` (billing off, as here: a `MANUAL` store created without the card step; with billing off every action flag is `false`) or `PAYMENTS_UNAVAILABLE` (our keys not verified); `canMakeFirstPayment` is `false` and the lock screen offers no Pay button:

<!-- example: summary-awaiting-activation response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2026-12-02T09:35:00Z",
    "billingEnabled": false,
    "billingMode": "MANUAL",
    "plan": {
      "id": 1,
      "code": "STARTER",
      "name": "Starter",
      "monthlyPricePesewas": 14900,
      "annualPricePesewas": 143040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "AWAITING_PAYMENT",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "NONE",
      "accessState": "LOCKED"
    },
    "trialEndsAt": null,
    "currentPeriod": null,
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": {
      "at": "2026-12-02T09:35:00Z",
      "amountPesewas": 14900,
      "planCode": "STARTER",
      "interval": "MONTHLY",
      "reason": "FIRST_PAYMENT"
    },
    "lockedPricePesewas": 14900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": null,
    "actions": {
      "canChangePlan": false,
      "canCancel": false,
      "canReactivate": false,
      "canUpdateCard": false,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": "ACTIVATION_REQUIRED"
    },
    "banners": [
      {
        "kind": "FIRST_PAYMENT_REQUIRED",
        "severity": "CRITICAL",
        "dismissible": false,
        "params": {
          "amountPesewas": 14900,
          "cardOnFile": false
        }
      }
    ],
    "version": 1
  }
}
```


PLAN-08g: the same `MANUAL` store once billing is on and the keys are verified: `lockReason` `PAYMENT_REQUIRED`; without a card on file `canMakeFirstPayment` is `false` and `cardOnFile` is `false`, so the lock screen offers "Add card and pay" (`canUpdateCard`: `card/initialize`, `card/verify`, then `first-payment` at the locked price, 7.13.3). With a card `canMakeFirstPayment` is `true`:

<!-- example: summary-manual-awaiting-payment-no-card response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "FULL",
    "serverTime": "2026-12-02T09:35:00Z",
    "billingEnabled": true,
    "billingMode": "MANUAL",
    "plan": {
      "id": 1,
      "code": "STARTER",
      "name": "Starter",
      "monthlyPricePesewas": 14900,
      "annualPricePesewas": 143040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "AWAITING_PAYMENT",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "NONE",
      "accessState": "LOCKED"
    },
    "trialEndsAt": null,
    "currentPeriod": null,
    "cancelEffectiveAt": null,
    "complimentaryUntil": null,
    "nextBilling": {
      "at": "2026-12-02T09:35:00Z",
      "amountPesewas": 14900,
      "planCode": "STARTER",
      "interval": "MONTHLY",
      "reason": "FIRST_PAYMENT"
    },
    "lockedPricePesewas": 14900,
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "card": null,
    "actions": {
      "canChangePlan": false,
      "canCancel": false,
      "canReactivate": false,
      "canUpdateCard": true,
      "canRetryPayment": false,
      "canSubscribe": false,
      "canMakeFirstPayment": false,
      "lockReason": "PAYMENT_REQUIRED"
    },
    "banners": [
      {
        "kind": "FIRST_PAYMENT_REQUIRED",
        "severity": "CRITICAL",
        "dismissible": false,
        "params": {
          "amountPesewas": 14900,
          "cardOnFile": false
        }
      }
    ],
    "version": 1
  }
}
```

The same store for a FRONT_DESK (no amount: the owner pays; identical for every `lockReason`, PLAN-08c: FRONT_DESK gets no reason):

<!-- example: summary-front-desk-awaiting-payment response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "BANNER",
    "serverTime": "2026-12-02T09:35:00Z",
    "accessState": "LOCKED",
    "banners": [
      {
        "kind": "FIRST_PAYMENT_REQUIRED",
        "severity": "CRITICAL",
        "dismissible": false,
        "params": {}
      }
    ]
  }
}
```

<!-- example: summary-front-desk response BillingSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "view": "BANNER",
    "serverTime": "2027-01-11T09:31:00Z",
    "accessState": "GRACE",
    "banners": [
      {
        "kind": "PAYMENT_FAILED_GRACE",
        "severity": "WARNING",
        "dismissible": false,
        "params": {
          "graceEndsAt": "2027-01-18T09:30:00Z"
        }
      }
    ]
  }
}
```

### 9.2 Reading the summary

The states, dates, `nextBilling`, `grace`, `pendingChange`, `priceChange`, `card` and `actions` are one consistent server-side snapshot taken in one read; the client maps the THREE independent state fields to copy separately (for example "Active - Cancels on <date>", "Payment failed - retrying - full access until <date>", "Read-only until payment") and never infers one from another. Unknown enum values must be rejected by the parser, not rendered.

### 9.3 Banners

The banners are codes and values, never display text; the frontend owns the copy (BILL-FE-02b AC6). Priority order (highest first, at most 10): `FIRST_PAYMENT_REQUIRED` (PLAN-07a), `ACCESS_RESTRICTED`, `PAYMENT_FAILED_GRACE`, `PAYMENT_PENDING`, `PAYMENT_UNDER_REVIEW`, `TRIAL_NO_CARD`, `TRIAL_ENDING`, `CARD_EXPIRING`, `PRICE_CHANGE_NOTICE`, `CANCELLATION_SCHEDULED`, `COMPLIMENTARY_ENDING`, `INVOICE_AVAILABLE`.

| `kind` | Present when | `severity` | `dismissible` | `params` (only these) | FRONT_DESK |
|---|---|---|---|---|---|
| `FIRST_PAYMENT_REQUIRED` | `accessState = LOCKED` (`AWAITING_PAYMENT`, 7.13), in every billing mode (PLAN-08c): the admin shows only the lock screen, whose variant follows `actions.lockReason` (7.13.2) | `CRITICAL` | no | `amountPesewas` (what `POST /first-payment` charges), `cardOnFile` | yes: no params (the screen says the owner must pay) |
| `ACCESS_RESTRICTED` | `accessState = READ_ONLY` from billing (grace over, ended, manual restriction) | `CRITICAL` | no | `graceEndsAt?`, `amountPesewas?` (owed) | yes: `graceEndsAt` only |
| `PAYMENT_FAILED_GRACE` | `accessState = GRACE` | `WARNING` | no | `graceEndsAt`, `nextRetryAt`, `amountPesewas` | yes: `graceEndsAt` only |
| `PAYMENT_PENDING` | `paymentStatus = PENDING` | `INFO` | no | `amountPesewas` | no |
| `PAYMENT_UNDER_REVIEW` | the payment in flight is FLAGGED (a verified mismatch, 11.10): nothing for the member to do | `INFO` | no | `amountPesewas` | no |
| `TRIAL_NO_CARD` | `TRIALING` in `MANUAL` mode without a card | `WARNING` | no | `trialEndsAt`, `daysLeft`, `cardOnFile` (false) | no |
| `TRIAL_ENDING` | `TRIALING` and within the largest `trialReminderDaysBefore` window | `INFO` | session | `trialEndsAt`, `daysLeft`, `cardOnFile`, `amountPesewas` (the first charge) | yes: `trialEndsAt`, `daysLeft` |
| `CARD_EXPIRING` | the default card expires this or next month | `WARNING` | session | `expMonth`, `expYear`, `last4` | no |
| `PRICE_CHANGE_NOTICE` | a `priceChange` exists | `INFO` | session | `oldPricePesewas`, `newPricePesewas`, `effectiveAt` (the expected `appliesAt`) | no |
| `CANCELLATION_SCHEDULED` | `cancelAtPeriodEnd` | `INFO` | session | `effectiveAt` | no |
| `COMPLIMENTARY_ENDING` | complimentary with an `until` within the largest `renewalReminderDaysBefore` window | `INFO` | session | `endsAt` | no |
| `INVOICE_AVAILABLE` | a document was issued in the last 7 days | `INFO` | session | `documentId`, `documentType` | no |

`daysLeft` = whole days remaining, rounded down (`floor(remainingSeconds / 86400)`), never negative. "Session" dismissible = the client may hide it for the browser session only; `dismissible: false` banners (restriction, grace, no card, pending payment) are never dismissible.

### 9.4 When billing is not enabled

With `billingEnabled: false` (the default until credentials are verified) `GET /summary` still answers (example `summary-billing-not-enabled`: `MANUAL` mode, no card, every billing action flag `false` except what the pre-billing plan panel needs) and every other billing endpoint answers `409 BILLING_NOT_CONFIGURED`; signup and the plan panel behave as before the wave. Merging the wave therefore changes nothing for users until a human enters Paystack keys, verifies them and switches billing on (O19).

### 9.5 Card management (FR-07, FR-13)

The card is authorized by Paystack's hosted checkout; the browser never sends card data to us (S1). `GET /api/v1/admin/billing/card` returns the default card's display data and the mode.

<!-- example: card-view response CardViewEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "billingMode": "PAYSTACK"
  }
}
```

<!-- example: card-view-none response CardViewEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "card": null,
    "billingMode": "MANUAL"
  }
}
```

`POST /api/v1/admin/billing/card/initialize` (ADMIN, throttled per tenant; no body): creates the verification transaction for the tenant OWNER e-mail of the master record, `channels = allowedChannels`, `amount = cardVerificationAmountPesewas`, a fresh `sub-card-...` reference stored against the tenant, a callback URL `<tenant admin origin>/admin/settings/billing/card-callback` whose origin is read from the master TENANT RECORD (its platform subdomain or verified custom domain), **never from `Host`, `X-Forwarded-Host` or any request header or parameter**, so it cannot become an open redirect; the `authorization_url` returned by Paystack is checked to start with `https://checkout.paystack.com/` before it is returned (5.3); returns `{checkoutUrl, reference, verificationAmountPesewas, currency, expiresAt}`.

<!-- example: member-card-initialize-response response CardCheckoutInitEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "checkoutUrl": "https://checkout.paystack.com/9xk2m4q7rt",
    "reference": "sub-card-l-b7n3v1c5x9z2a4s6d8f0g2h4",
    "verificationAmountPesewas": 100,
    "currency": "GHS",
    "expiresAt": "2027-01-12T09:45:00Z"
  }
}
```

`POST /api/v1/admin/billing/card/verify` `{reference}`: server-side `verify` and the same acceptance rules as 5.4 (the reference is one this tenant initialized, success, amount, GHS, reusable, channel in `recurringChannels`, customer e-mail = the owner e-mail). It stores the new authorization (encrypted), marks the old one `REPLACED` (the row and its display data are never deleted, the token is: 9.5.1), refunds the hold at once (`verificationRefunded`), converts a `MANUAL` tenant to `PAYSTACK` (E19), and, when the subscription is `PAST_DUE`, starts ONE immediate charge attempt (`retryPayment`, 8.6). The `card_expiring` notice fires at most once per card.
Failures: `400 CARD_AUTH_FAILED` (`retryAllowed`, `reason`), `404` for a reference that is not this tenant's, `409 BILLING_NOT_CONFIGURED`, `409 PAYMENT_PENDING` (a retry is already in flight), `503 PROVIDER_UNAVAILABLE`.

<!-- example: card-verify-request valid CardVerifyRequest -->
```json
{
  "reference": "sub-card-l-b7n3v1c5x9z2a4s6d8f0g2h4"
}
```

<!-- example: card-verify-request-bad-reference invalid CardVerifyRequest 400 -->
```json
{
  "reference": "some reference"
}
```

<!-- example: card-verify-result response CardVerifyResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "verificationRefunded": true,
    "retryPayment": null,
    "summary": {
      "view": "FULL",
      "serverTime": "2027-01-02T10:00:00Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "monthlyPricePesewas": 39900,
        "annualPricePesewas": 383040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "ACTIVE",
        "cancelAtPeriodEnd": true,
        "complimentary": false,
        "paymentStatus": "CURRENT",
        "accessState": "FULL"
      },
      "trialEndsAt": null,
      "currentPeriod": {
        "start": "2026-12-11T09:30:00Z",
        "end": "2027-01-11T09:30:00Z"
      },
      "cancelEffectiveAt": "2027-01-11T09:30:00Z",
      "complimentaryUntil": null,
      "nextBilling": null,
      "lockedPricePesewas": 39900,
      "grace": null,
      "pendingChange": null,
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": true,
        "canCancel": false,
        "canReactivate": true,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [
        {
          "kind": "CANCELLATION_SCHEDULED",
          "severity": "INFO",
          "dismissible": true,
          "params": {
            "effectiveAt": "2027-01-11T09:30:00Z"
          }
        }
      ],
      "version": 7
    }
  }
}
```

<!-- example: card-verify-result-retry-started response CardVerifyResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "verificationRefunded": true,
    "retryPayment": {
      "id": 9005,
      "reference": "sub-l-12-rn-1-2",
      "purpose": "RETRY",
      "status": "PENDING",
      "amountPesewas": 39900,
      "currency": "GHS",
      "attemptNo": 2,
      "planCode": "GROWTH",
      "planName": "Growth",
      "interval": "MONTHLY",
      "periodStart": "2027-01-11T09:30:00Z",
      "periodEnd": "2027-02-11T09:30:00Z",
      "createdAt": "2027-01-12T09:15:00Z",
      "paidAt": null,
      "failureCode": null,
      "refundedPesewas": 0,
      "documents": []
    },
    "summary": {
      "view": "FULL",
      "serverTime": "2027-01-12T09:15:30Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "monthlyPricePesewas": 39900,
        "annualPricePesewas": 383040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "PAST_DUE",
        "cancelAtPeriodEnd": false,
        "complimentary": false,
        "paymentStatus": "PENDING",
        "accessState": "GRACE"
      },
      "trialEndsAt": null,
      "currentPeriod": {
        "start": "2026-12-11T09:30:00Z",
        "end": "2027-01-11T09:30:00Z"
      },
      "cancelEffectiveAt": null,
      "complimentaryUntil": null,
      "nextBilling": {
        "at": "2027-01-12T09:30:00Z",
        "amountPesewas": 39900,
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "reason": "RETRY"
      },
      "lockedPricePesewas": 39900,
      "grace": {
        "startedAt": "2027-01-11T09:30:00Z",
        "endsAt": "2027-01-18T09:30:00Z",
        "nextRetryAt": "2027-01-12T09:30:00Z",
        "retriesRemaining": 3,
        "reason": "PAYMENT_FAILED"
      },
      "pendingChange": null,
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": false,
        "canCancel": true,
        "canReactivate": false,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [],
      "version": 11
    }
  }
}
```

<!-- example: card-verify-failed response CardAuthFailedEnvelope 400 -->
```json
{
  "description": "We could not verify this card. Try another card.",
  "data": {
    "code": "CARD_AUTH_FAILED",
    "retryAllowed": true,
    "reason": "ABANDONED"
  }
}
```

`POST /api/v1/admin/billing/retry-payment` (no body, ADMIN, throttled): `202` with the pending attempt; `409 PAYMENT_PENDING` while one is in flight; `409 CARD_REQUIRED` without a usable card; `409 CHANGE_NOT_ALLOWED` reason `NOTHING_DUE`.

<!-- example: retry-payment-result response RetryPaymentResultEnvelope 202 -->
```json
{
  "description": null,
  "data": {
    "payment": {
      "id": 9005,
      "reference": "sub-l-12-rn-1-2",
      "purpose": "RETRY",
      "status": "PENDING",
      "amountPesewas": 39900,
      "currency": "GHS",
      "attemptNo": 2,
      "planCode": "GROWTH",
      "planName": "Growth",
      "interval": "MONTHLY",
      "periodStart": "2027-01-11T09:30:00Z",
      "periodEnd": "2027-02-11T09:30:00Z",
      "createdAt": "2027-01-12T09:15:00Z",
      "paidAt": null,
      "failureCode": null,
      "refundedPesewas": 0,
      "documents": []
    },
    "summary": {
      "view": "FULL",
      "serverTime": "2027-01-12T09:15:30Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "monthlyPricePesewas": 39900,
        "annualPricePesewas": 383040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "PAST_DUE",
        "cancelAtPeriodEnd": false,
        "complimentary": false,
        "paymentStatus": "PENDING",
        "accessState": "GRACE"
      },
      "trialEndsAt": null,
      "currentPeriod": {
        "start": "2026-12-11T09:30:00Z",
        "end": "2027-01-11T09:30:00Z"
      },
      "cancelEffectiveAt": null,
      "complimentaryUntil": null,
      "nextBilling": {
        "at": "2027-01-12T09:30:00Z",
        "amountPesewas": 39900,
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "reason": "RETRY"
      },
      "lockedPricePesewas": 39900,
      "grace": {
        "startedAt": "2027-01-11T09:30:00Z",
        "endsAt": "2027-01-18T09:30:00Z",
        "nextRetryAt": "2027-01-12T09:30:00Z",
        "retriesRemaining": 3,
        "reason": "PAYMENT_FAILED"
      },
      "pendingChange": null,
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": false,
        "canCancel": true,
        "canReactivate": false,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [],
      "version": 11
    }
  }
}
```

<!-- example: payment-pending-error response PaymentPendingEnvelope 409 -->
```json
{
  "description": "A payment is already being processed. Try again in a moment.",
  "data": {
    "code": "PAYMENT_PENDING",
    "paymentId": 9005
  }
}
```

<!-- example: card-required-error response CodeErrorEnvelope 409 -->
```json
{
  "description": "Add a card first.",
  "data": {
    "code": "CARD_REQUIRED"
  }
}
```

<!-- example: billing-not-configured response CodeErrorEnvelope 409 -->
```json
{
  "description": "Billing is not enabled for this platform.",
  "data": {
    "code": "BILLING_NOT_CONFIGURED"
  }
}
```

### 9.5.1 Authorization lifecycle (Security M1)

An `authorization_code` is a live, reusable token that can charge the member's card, so it is kept only while it is needed. The authorization ROW (display metadata: brand, last4, expiry, bank; the reference; status) is never deleted; the encrypted code is erased:

| Trigger | When |
|---|---|
| the authorization becomes `REPLACED` | when the member verifies a new card (9.5) |
| the subscription has ENDED (`CANCELED` / `EXPIRED`) | `cardTokenRetentionDaysAfterEnd` days after the end (default 7, setting; 0 = immediately). A member who subscribes again inside the window reuses the card; the window then stops. A `MANUAL` conversion or a new subscription restarts nothing |
| the tenant is purged | at once (also for an abandoned signup whose tenant is purged) |

Procedure: call Paystack `customer/deactivate_authorization` for the code (an "already inactive" answer counts as success), then null the ciphertext (crypto-erase) and set the status `DEACTIVATED` in ONE step after the provider answered; a failed deactivation leaves the row as it is and **the billing round retries it with backoff**, raising a metric and alert after repeated failures (`app.billing.authorization.cleanup.failed`). Audit: `CARD_DEACTIVATED`, `CARD_DEACTIVATION_FAILED`. Required tests (BILL-02, BILL-03, BILL-05 implementers, section 21): after each trigger no ciphertext of that authorization exists in the database, the display data and reference survive, the history and documents still render, and a charge with a deactivated authorization is impossible (`CARD_REQUIRED`).

### 9.6 Plan changes: preview, then apply (FR-10, FR-11, FR-12)

`POST /api/v1/admin/billing/changes/preview` `{planId, interval}` (ADMIN, throttled) changes no state and returns the classification (6.3), the exact charge now, the effective date, the proration breakdown, what changes (entitlements gained and lost, limits against current usage with the "data kept, new creates blocked" warning as `overLimit`), the pending change it would clear or replace, the next billing line, and a signed short-lived `previewToken`. Each response below is one scenario.
Preview errors: `409 CHANGE_NOT_ALLOWED` (`reason`: `NOT_ACTIVE`, `PAYMENT_OVERDUE`, `ENDED`, `COMPLIMENTARY`, `MANUAL_MODE`, `PLAN_NOT_PURCHASABLE` (inactive or not public), `UPGRADE_WITH_INTERVAL_CHANGE`, `TRIAL_ENDED`), `409 PAYMENT_PENDING`, `404` unknown `planId`.

<!-- example: change-preview-request valid ChangePreviewRequest -->
```json
{
  "planId": 3,
  "interval": "MONTHLY"
}
```

<!-- example: change-preview-request-bad-plan invalid ChangePreviewRequest 400 -->
```json
{
  "planId": "scale",
  "interval": "MONTHLY"
}
```

<!-- example: change-preview-upgrade response ChangePreviewEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "classification": "UPGRADE",
    "timing": "IMMEDIATE",
    "effectiveAt": "2026-12-21T09:30:00Z",
    "inTrial": false,
    "from": {
      "planId": 2,
      "planCode": "GROWTH",
      "planName": "Growth",
      "interval": "MONTHLY",
      "pricePesewas": 39900
    },
    "to": {
      "planId": 3,
      "planCode": "SCALE",
      "planName": "Scale",
      "interval": "MONTHLY",
      "pricePesewas": 99900
    },
    "chargeNowPesewas": 40645,
    "proration": {
      "periodStart": "2026-12-11T09:30:00Z",
      "periodEnd": "2027-01-11T09:30:00Z",
      "changeAt": "2026-12-21T09:30:00Z",
      "periodSeconds": 2678400,
      "remainingSeconds": 1814400,
      "priceDifferencePesewas": 60000,
      "chargeNetPesewas": 40645,
      "chargeTaxPesewas": 0,
      "chargeNowPesewas": 40645
    },
    "nextBilling": {
      "at": "2027-01-11T09:30:00Z",
      "amountPesewas": 99900,
      "planCode": "SCALE",
      "interval": "MONTHLY",
      "reason": "RENEWAL"
    },
    "entitlementChanges": {
      "gained": [
        "STOCK_TRANSFERS",
        "STOCK_CONVERSION",
        "ACCOUNTING"
      ],
      "lost": [],
      "limitChanges": [
        {
          "featureKey": "MAX_PRODUCTS",
          "from": 1000,
          "to": null,
          "used": 340,
          "overLimit": false
        },
        {
          "featureKey": "MAX_LOCATIONS",
          "from": 1,
          "to": null,
          "used": 1,
          "overLimit": false
        },
        {
          "featureKey": "MAX_STAFF",
          "from": 3,
          "to": null,
          "used": 2,
          "overLimit": false
        }
      ]
    },
    "overLimitFeatures": [],
    "clearsPendingChange": false,
    "replacesPendingChange": null,
    "previewToken": "pv_A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6",
    "expiresAt": "2026-12-21T09:40:00Z",
    "subscriptionVersion": 6
  }
}
```

<!-- example: change-preview-downgrade response ChangePreviewEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "classification": "DOWNGRADE",
    "timing": "AT_PERIOD_END",
    "effectiveAt": "2027-01-11T09:30:00Z",
    "inTrial": false,
    "from": {
      "planId": 3,
      "planCode": "SCALE",
      "planName": "Scale",
      "interval": "MONTHLY",
      "pricePesewas": 99900
    },
    "to": {
      "planId": 2,
      "planCode": "GROWTH",
      "planName": "Growth",
      "interval": "MONTHLY",
      "pricePesewas": 39900
    },
    "chargeNowPesewas": 0,
    "proration": null,
    "nextBilling": {
      "at": "2027-01-11T09:30:00Z",
      "amountPesewas": 39900,
      "planCode": "GROWTH",
      "interval": "MONTHLY",
      "reason": "RENEWAL"
    },
    "entitlementChanges": {
      "gained": [],
      "lost": [
        "STOCK_TRANSFERS",
        "STOCK_CONVERSION",
        "ACCOUNTING"
      ],
      "limitChanges": [
        {
          "featureKey": "MAX_PRODUCTS",
          "from": null,
          "to": 1000,
          "used": 340,
          "overLimit": false
        },
        {
          "featureKey": "MAX_LOCATIONS",
          "from": null,
          "to": 1,
          "used": 2,
          "overLimit": true
        },
        {
          "featureKey": "MAX_STAFF",
          "from": null,
          "to": 3,
          "used": 2,
          "overLimit": false
        }
      ]
    },
    "overLimitFeatures": [
      "MAX_LOCATIONS"
    ],
    "clearsPendingChange": false,
    "replacesPendingChange": null,
    "previewToken": "pv_A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6",
    "expiresAt": "2026-12-21T09:40:00Z",
    "subscriptionVersion": 7
  }
}
```

<!-- example: change-preview-interval-change response ChangePreviewEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "classification": "INTERVAL_CHANGE",
    "timing": "AT_PERIOD_END",
    "effectiveAt": "2027-12-11T09:30:00Z",
    "inTrial": false,
    "from": {
      "planId": 2,
      "planCode": "GROWTH",
      "planName": "Growth",
      "interval": "ANNUAL",
      "pricePesewas": 383040
    },
    "to": {
      "planId": 2,
      "planCode": "GROWTH",
      "planName": "Growth",
      "interval": "MONTHLY",
      "pricePesewas": 39900
    },
    "chargeNowPesewas": 0,
    "proration": null,
    "nextBilling": {
      "at": "2027-12-11T09:30:00Z",
      "amountPesewas": 39900,
      "planCode": "GROWTH",
      "interval": "MONTHLY",
      "reason": "RENEWAL"
    },
    "entitlementChanges": {
      "gained": [],
      "lost": [],
      "limitChanges": []
    },
    "overLimitFeatures": [],
    "clearsPendingChange": false,
    "replacesPendingChange": null,
    "previewToken": "pv_A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6",
    "expiresAt": "2026-12-21T09:40:00Z",
    "subscriptionVersion": 4
  }
}
```

<!-- example: change-preview-same-clears-pending response ChangePreviewEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "classification": "SAME",
    "timing": "NONE",
    "effectiveAt": "2026-12-21T09:31:30Z",
    "inTrial": false,
    "from": {
      "planId": 3,
      "planCode": "SCALE",
      "planName": "Scale",
      "interval": "MONTHLY",
      "pricePesewas": 99900
    },
    "to": {
      "planId": 3,
      "planCode": "SCALE",
      "planName": "Scale",
      "interval": "MONTHLY",
      "pricePesewas": 99900
    },
    "chargeNowPesewas": 0,
    "proration": null,
    "nextBilling": {
      "at": "2027-01-11T09:30:00Z",
      "amountPesewas": 99900,
      "planCode": "SCALE",
      "interval": "MONTHLY",
      "reason": "RENEWAL"
    },
    "entitlementChanges": {
      "gained": [],
      "lost": [],
      "limitChanges": []
    },
    "overLimitFeatures": [],
    "clearsPendingChange": true,
    "replacesPendingChange": {
      "kind": "DOWNGRADE",
      "planId": 2,
      "planCode": "GROWTH",
      "planName": "Growth",
      "interval": "MONTHLY",
      "effectiveAt": "2027-01-11T09:30:00Z",
      "pricePesewas": 39900
    },
    "previewToken": "pv_A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6",
    "expiresAt": "2026-12-21T09:40:00Z",
    "subscriptionVersion": 7
  }
}
```

<!-- example: change-preview-in-trial response ChangePreviewEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "classification": "UPGRADE",
    "timing": "IMMEDIATE",
    "effectiveAt": "2026-12-05T09:30:00Z",
    "inTrial": true,
    "from": {
      "planId": 2,
      "planCode": "GROWTH",
      "planName": "Growth",
      "interval": "MONTHLY",
      "pricePesewas": 39900
    },
    "to": {
      "planId": 3,
      "planCode": "SCALE",
      "planName": "Scale",
      "interval": "MONTHLY",
      "pricePesewas": 99900
    },
    "chargeNowPesewas": 0,
    "proration": null,
    "nextBilling": {
      "at": "2026-12-11T09:30:00Z",
      "amountPesewas": 99900,
      "planCode": "SCALE",
      "interval": "MONTHLY",
      "reason": "TRIAL_CONVERSION"
    },
    "entitlementChanges": {
      "gained": [
        "STOCK_TRANSFERS",
        "STOCK_CONVERSION",
        "ACCOUNTING"
      ],
      "lost": [],
      "limitChanges": [
        {
          "featureKey": "MAX_PRODUCTS",
          "from": 1000,
          "to": null,
          "used": 340,
          "overLimit": false
        },
        {
          "featureKey": "MAX_LOCATIONS",
          "from": 1,
          "to": null,
          "used": 1,
          "overLimit": false
        },
        {
          "featureKey": "MAX_STAFF",
          "from": 3,
          "to": null,
          "used": 2,
          "overLimit": false
        }
      ]
    },
    "overLimitFeatures": [],
    "clearsPendingChange": false,
    "replacesPendingChange": null,
    "previewToken": "pv_A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6",
    "expiresAt": "2026-12-05T09:40:00Z",
    "subscriptionVersion": 3
  }
}
```

`POST /api/v1/admin/billing/changes` `{previewToken}` + `Idempotency-Key` (required; ADMIN; throttled per tenant). The token (HMAC-signed by the server, opaque to the client) binds tenant, target plan, interval, `chargeNowPesewas`, `changeAt` and the subscription `version`, and expires after 10 minutes.
Outcomes (`ChangeResult.outcome`): `APPLIED` (`200`: an upgrade charged and applied, or an in-trial change), `SCHEDULED` (`200`: downgrade / interval change recorded as the one pending change), `PENDING_CLEARED` (`200`: `SAME` with a pending change), `PAYMENT_PENDING` (`202`: the charge outcome is not known yet; the plan is unchanged; poll `GET /payments/{id}` or `GET /summary` until the payment is terminal). Every result carries a fresh `summary`.

<!-- example: change-request valid ChangeRequest -->
```json
{
  "previewToken": "pv_A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6"
}
```

<!-- example: change-request-missing-token invalid ChangeRequest 400 -->
```json
{}
```

<!-- example: change-result-upgrade-applied response ChangeResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "outcome": "APPLIED",
    "classification": "UPGRADE",
    "payment": {
      "id": 9002,
      "reference": "sub-l-12-up-1-1",
      "purpose": "UPGRADE",
      "status": "SUCCESS",
      "amountPesewas": 40645,
      "currency": "GHS",
      "attemptNo": 1,
      "planCode": "SCALE",
      "planName": "Scale",
      "interval": "MONTHLY",
      "periodStart": "2026-12-11T09:30:00Z",
      "periodEnd": "2027-01-11T09:30:00Z",
      "createdAt": "2026-12-21T09:30:00Z",
      "paidAt": "2026-12-21T09:30:05Z",
      "failureCode": null,
      "refundedPesewas": 0,
      "documents": [
        {
          "id": 503,
          "type": "INVOICE",
          "number": "SUB-2026-000002"
        },
        {
          "id": 504,
          "type": "RECEIPT",
          "number": "REC-2026-000002"
        }
      ]
    },
    "summary": {
      "view": "FULL",
      "serverTime": "2026-12-21T09:30:08Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 3,
        "code": "SCALE",
        "name": "Scale",
        "monthlyPricePesewas": 99900,
        "annualPricePesewas": 959040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "ACTIVE",
        "cancelAtPeriodEnd": false,
        "complimentary": false,
        "paymentStatus": "CURRENT",
        "accessState": "FULL"
      },
      "trialEndsAt": null,
      "currentPeriod": {
        "start": "2026-12-11T09:30:00Z",
        "end": "2027-01-11T09:30:00Z"
      },
      "cancelEffectiveAt": null,
      "complimentaryUntil": null,
      "nextBilling": {
        "at": "2027-01-11T09:30:00Z",
        "amountPesewas": 99900,
        "planCode": "SCALE",
        "interval": "MONTHLY",
        "reason": "RENEWAL"
      },
      "lockedPricePesewas": 99900,
      "grace": null,
      "pendingChange": null,
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": true,
        "canCancel": true,
        "canReactivate": false,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [
        {
          "kind": "INVOICE_AVAILABLE",
          "severity": "INFO",
          "dismissible": true,
          "params": {
            "documentId": 503,
            "documentType": "INVOICE"
          }
        }
      ],
      "version": 7
    }
  }
}
```

<!-- example: change-result-downgrade-scheduled response ChangeResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "outcome": "SCHEDULED",
    "classification": "DOWNGRADE",
    "payment": null,
    "summary": {
      "view": "FULL",
      "serverTime": "2026-12-21T09:31:00Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 3,
        "code": "SCALE",
        "name": "Scale",
        "monthlyPricePesewas": 99900,
        "annualPricePesewas": 959040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "ACTIVE",
        "cancelAtPeriodEnd": false,
        "complimentary": false,
        "paymentStatus": "CURRENT",
        "accessState": "FULL"
      },
      "trialEndsAt": null,
      "currentPeriod": {
        "start": "2026-12-11T09:30:00Z",
        "end": "2027-01-11T09:30:00Z"
      },
      "cancelEffectiveAt": null,
      "complimentaryUntil": null,
      "nextBilling": {
        "at": "2027-01-11T09:30:00Z",
        "amountPesewas": 39900,
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "reason": "RENEWAL"
      },
      "lockedPricePesewas": 99900,
      "grace": null,
      "pendingChange": {
        "kind": "DOWNGRADE",
        "planId": 2,
        "planCode": "GROWTH",
        "planName": "Growth",
        "interval": "MONTHLY",
        "effectiveAt": "2027-01-11T09:30:00Z",
        "pricePesewas": 39900
      },
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": true,
        "canCancel": true,
        "canReactivate": false,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [],
      "version": 8
    }
  }
}
```

<!-- example: change-result-payment-pending response ChangeResultEnvelope 202 -->
```json
{
  "description": null,
  "data": {
    "outcome": "PAYMENT_PENDING",
    "classification": "UPGRADE",
    "payment": {
      "id": 9002,
      "reference": "sub-l-12-up-1-1",
      "purpose": "UPGRADE",
      "status": "PENDING",
      "amountPesewas": 40645,
      "currency": "GHS",
      "attemptNo": 1,
      "planCode": "SCALE",
      "planName": "Scale",
      "interval": "MONTHLY",
      "periodStart": "2026-12-11T09:30:00Z",
      "periodEnd": "2027-01-11T09:30:00Z",
      "createdAt": "2026-12-21T09:30:00Z",
      "paidAt": null,
      "failureCode": null,
      "refundedPesewas": 0,
      "documents": []
    },
    "summary": {
      "view": "FULL",
      "serverTime": "2026-12-21T09:30:02Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 2,
        "code": "GROWTH",
        "name": "Growth",
        "monthlyPricePesewas": 39900,
        "annualPricePesewas": 383040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "ACTIVE",
        "cancelAtPeriodEnd": false,
        "complimentary": false,
        "paymentStatus": "PENDING",
        "accessState": "FULL"
      },
      "trialEndsAt": null,
      "currentPeriod": {
        "start": "2026-12-11T09:30:00Z",
        "end": "2027-01-11T09:30:00Z"
      },
      "cancelEffectiveAt": null,
      "complimentaryUntil": null,
      "nextBilling": {
        "at": "2027-01-11T09:30:00Z",
        "amountPesewas": 39900,
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "reason": "RENEWAL"
      },
      "lockedPricePesewas": 39900,
      "grace": null,
      "pendingChange": null,
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": true,
        "canCancel": true,
        "canReactivate": false,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [],
      "version": 6
    }
  }
}
```

<!-- example: change-result-pending-cleared response ChangeResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "outcome": "PENDING_CLEARED",
    "classification": "SAME",
    "payment": null,
    "summary": {
      "view": "FULL",
      "serverTime": "2026-12-21T09:32:00Z",
      "billingEnabled": true,
      "billingMode": "PAYSTACK",
      "plan": {
        "id": 3,
        "code": "SCALE",
        "name": "Scale",
        "monthlyPricePesewas": 99900,
        "annualPricePesewas": 959040
      },
      "interval": "MONTHLY",
      "state": {
        "lifecycleStatus": "ACTIVE",
        "cancelAtPeriodEnd": false,
        "complimentary": false,
        "paymentStatus": "CURRENT",
        "accessState": "FULL"
      },
      "trialEndsAt": null,
      "currentPeriod": {
        "start": "2026-12-11T09:30:00Z",
        "end": "2027-01-11T09:30:00Z"
      },
      "cancelEffectiveAt": null,
      "complimentaryUntil": null,
      "nextBilling": {
        "at": "2027-01-11T09:30:00Z",
        "amountPesewas": 99900,
        "planCode": "SCALE",
        "interval": "MONTHLY",
        "reason": "RENEWAL"
      },
      "lockedPricePesewas": 99900,
      "grace": null,
      "pendingChange": null,
      "priceChange": null,
      "card": {
        "brand": "visa",
        "last4": "4081",
        "expMonth": 12,
        "expYear": 2029,
        "bank": "Test Bank",
        "expiringSoon": false
      },
      "actions": {
        "canChangePlan": true,
        "canCancel": true,
        "canReactivate": false,
        "canUpdateCard": true,
        "canRetryPayment": false,
        "canSubscribe": false,
        "canMakeFirstPayment": false,
        "lockReason": null
      },
      "banners": [],
      "version": 9
    }
  }
}
```

Errors of `POST /changes` (precedence: 401, 403, 400 body and `Idempotency-Key`, 404, 409 token / version / state, then the charge):

| HTTP | `data.code` | When |
|---|---|---|
| 400 | `PREVIEW_TOKEN_INVALID` | missing, malformed, tampered, expired or another tenant's token |
| 400 | `IDEMPOTENCY_KEY_REQUIRED` / `IDEMPOTENCY_KEY_INVALID` | header missing / malformed |
| 409 | `PRICE_CHANGED` (`reason` `PRICE` / `PLAN`, `newPricePesewas`, `chargeNowPesewas`) | the target plan's price, its `active` / public state changed since the preview: re-preview with the new numbers |
| 409 | `SUBSCRIPTION_VERSION_CONFLICT` | the subscription changed since the preview (another tab, a webhook, an admin action) |
| 409 | `PENDING_CHANGE_CONFLICT` | a concurrent write won the one-pending-change slot |
| 409 | `CHANGE_NOT_ALLOWED`, `PAYMENT_PENDING` | state rules of 7.6 / 7.7 |
| 409 | `PAYMENT_FAILED` (`data.payment`) | the charge was declined: plan unchanged, no grace |
| 409 | `IDEMPOTENCY_KEY_REUSED` | same key, different request |
| 503 | `PROVIDER_UNAVAILABLE` | Paystack unreachable BEFORE any charge was sent (nothing was charged, retry freely). A charge already sent and not answered is `202 PAYMENT_PENDING`, never 503 |

<!-- example: change-price-changed-error response PriceChangedEnvelope 409 -->
```json
{
  "description": "The price changed since you previewed it. Review the new amount.",
  "data": {
    "code": "PRICE_CHANGED",
    "reason": "PRICE",
    "newPricePesewas": 104900,
    "chargeNowPesewas": 44032
  }
}
```

<!-- example: change-token-invalid-error response CodeErrorEnvelope 400 -->
```json
{
  "description": "This preview is invalid or has expired. Preview the change again.",
  "data": {
    "code": "PREVIEW_TOKEN_INVALID"
  }
}
```

<!-- example: change-not-allowed-overdue response ChangeNotAllowedEnvelope 409 -->
```json
{
  "description": "Pay the overdue amount before changing plan.",
  "data": {
    "code": "CHANGE_NOT_ALLOWED",
    "reason": "PAYMENT_OVERDUE"
  }
}
```

<!-- example: change-not-allowed-manual response ChangeNotAllowedEnvelope 409 -->
```json
{
  "description": "Add a card before changing plan.",
  "data": {
    "code": "CHANGE_NOT_ALLOWED",
    "reason": "MANUAL_MODE"
  }
}
```

<!-- example: change-payment-failed response PaymentFailedEnvelope 409 -->
```json
{
  "description": "The payment was declined. The plan was not changed. Update your card and try again.",
  "data": {
    "code": "PAYMENT_FAILED",
    "payment": {
      "id": 9002,
      "reference": "sub-l-12-up-1-1",
      "purpose": "UPGRADE",
      "status": "FAILED",
      "amountPesewas": 40645,
      "currency": "GHS",
      "attemptNo": 1,
      "planCode": "SCALE",
      "planName": "Scale",
      "interval": "MONTHLY",
      "periodStart": "2026-12-11T09:30:00Z",
      "periodEnd": "2027-01-11T09:30:00Z",
      "createdAt": "2026-12-21T09:30:00Z",
      "paidAt": null,
      "failureCode": "DECLINED",
      "refundedPesewas": 0,
      "documents": []
    }
  }
}
```

<!-- example: change-pending-conflict response CodeErrorEnvelope 409 -->
```json
{
  "description": "Another change was made at the same time. Review the subscription and try again.",
  "data": {
    "code": "PENDING_CHANGE_CONFLICT"
  }
}
```

<!-- example: subscription-version-conflict response VersionConflictEnvelope 409 -->
```json
{
  "description": "The subscription changed since you loaded it. Reload and review.",
  "data": {
    "code": "SUBSCRIPTION_VERSION_CONFLICT",
    "expectedVersion": 6,
    "currentVersion": 7
  }
}
```

<!-- example: idempotency-key-required response CodeErrorEnvelope 400 -->
```json
{
  "description": "Idempotency-Key header is required.",
  "data": {
    "code": "IDEMPOTENCY_KEY_REQUIRED"
  }
}
```

<!-- example: idempotency-key-invalid response CodeErrorEnvelope 400 -->
```json
{
  "description": "Idempotency-Key must be 8 to 64 characters of letters, digits and . _ : -",
  "data": {
    "code": "IDEMPOTENCY_KEY_INVALID"
  }
}
```

<!-- example: idempotency-key-reused response CodeErrorEnvelope 409 -->
```json
{
  "description": "This Idempotency-Key was already used with a different request.",
  "data": {
    "code": "IDEMPOTENCY_KEY_REUSED"
  }
}
```

### 9.7 Billing history (FR-17)

`GET /api/v1/admin/billing/payments?page&size` (ADMIN): every charge attempt of the tenant, newest first: date, amount, plan, reference, status, billing period, failure code, refunded amount and the document ids. Failed and pending attempts appear (status shown) but NEVER with a document (BR-04). Verification holds (`CARD_VERIFY`) are not listed to members (by id they are a `404`). `GET /payments/{id}` returns one attempt (404 for another tenant's id). `planCode`, `planName` and `interval` are the plan snapshot of the payment's invoice; a payment without an invoice (failed, pending) shows the tenant's CURRENT plan until the charging code snapshots the plan on the payment row (open item for BILL-02/03). `size` is 1..100 (default 20, larger values are cut to 100), `page` >= 0; anything else is a `400` field error. `documents` lists the invoice and the receipt (a credit note is listed with the documents).

<!-- example: payments-page response PaymentPageEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "items": [
      {
        "id": 9004,
        "reference": "sub-l-12-rn-1-2",
        "purpose": "RETRY",
        "status": "SUCCESS",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 2,
        "planCode": "GROWTH",
        "planName": "Growth",
        "interval": "MONTHLY",
        "periodStart": "2027-01-11T09:30:00Z",
        "periodEnd": "2027-02-11T09:30:00Z",
        "createdAt": "2027-01-12T09:30:00Z",
        "paidAt": "2027-01-12T09:30:06Z",
        "failureCode": null,
        "refundedPesewas": 0,
        "documents": [
          {
            "id": 505,
            "type": "INVOICE",
            "number": "SUB-2027-000001"
          },
          {
            "id": 506,
            "type": "RECEIPT",
            "number": "REC-2027-000001"
          }
        ]
      },
      {
        "id": 9003,
        "reference": "sub-l-12-rn-1-1",
        "purpose": "RENEWAL",
        "status": "FAILED",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 1,
        "planCode": "GROWTH",
        "planName": "Growth",
        "interval": "MONTHLY",
        "periodStart": "2027-01-11T09:30:00Z",
        "periodEnd": "2027-02-11T09:30:00Z",
        "createdAt": "2027-01-11T09:30:00Z",
        "paidAt": null,
        "failureCode": "INSUFFICIENT_FUNDS",
        "refundedPesewas": 0,
        "documents": []
      },
      {
        "id": 9002,
        "reference": "sub-l-12-up-1-1",
        "purpose": "UPGRADE",
        "status": "SUCCESS",
        "amountPesewas": 40645,
        "currency": "GHS",
        "attemptNo": 1,
        "planCode": "SCALE",
        "planName": "Scale",
        "interval": "MONTHLY",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "createdAt": "2026-12-21T09:30:00Z",
        "paidAt": "2026-12-21T09:30:05Z",
        "failureCode": null,
        "refundedPesewas": 0,
        "documents": [
          {
            "id": 503,
            "type": "INVOICE",
            "number": "SUB-2026-000002"
          },
          {
            "id": 504,
            "type": "RECEIPT",
            "number": "REC-2026-000002"
          }
        ]
      },
      {
        "id": 9001,
        "reference": "sub-l-12-tc-0-1",
        "purpose": "TRIAL_CONVERSION",
        "status": "SUCCESS",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 1,
        "planCode": "GROWTH",
        "planName": "Growth",
        "interval": "MONTHLY",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "createdAt": "2026-12-11T09:30:00Z",
        "paidAt": "2026-12-11T09:30:07Z",
        "failureCode": null,
        "refundedPesewas": 10000,
        "documents": [
          {
            "id": 501,
            "type": "INVOICE",
            "number": "SUB-2026-000001"
          },
          {
            "id": 502,
            "type": "RECEIPT",
            "number": "REC-2026-000001"
          }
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

<!-- example: payment-detail response PaymentEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "id": 9002,
    "reference": "sub-l-12-up-1-1",
    "purpose": "UPGRADE",
    "status": "SUCCESS",
    "amountPesewas": 40645,
    "currency": "GHS",
    "attemptNo": 1,
    "planCode": "SCALE",
    "planName": "Scale",
    "interval": "MONTHLY",
    "periodStart": "2026-12-11T09:30:00Z",
    "periodEnd": "2027-01-11T09:30:00Z",
    "createdAt": "2026-12-21T09:30:00Z",
    "paidAt": "2026-12-21T09:30:05Z",
    "failureCode": null,
    "refundedPesewas": 0,
    "documents": [
      {
        "id": 503,
        "type": "INVOICE",
        "number": "SUB-2026-000002"
      },
      {
        "id": 504,
        "type": "RECEIPT",
        "number": "REC-2026-000002"
      }
    ]
  }
}
```

### 9.8 Documents (FR-16, FR-18; contract in section 10)

`GET /api/v1/admin/billing/documents?type=&page&size` (`type` = `INVOICE`, `RECEIPT`, `CREDIT_NOTE`, optional), `GET .../documents/{id}` (JSON, `BillingDocument`), `GET .../documents/{id}/pdf` (the PDF, section 10.4), `POST .../documents/{id}/resend` (re-queues the `INVOICE_AVAILABLE` e-mail with the link to the member area; throttled; `202 {queued: true}`). Another tenant's id: `404`.

<!-- example: documents-page response DocumentPageEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "items": [
      {
        "id": 504,
        "type": "RECEIPT",
        "number": "REC-2026-000002",
        "issuedAt": "2026-12-21T09:30:05Z",
        "currency": "GHS",
        "reference": "sub-l-12-up-1-1",
        "paymentId": 9002,
        "adjustmentId": null,
        "relatedDocumentId": null,
        "status": "PAID",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "plan": {
          "code": "SCALE",
          "name": "Scale",
          "interval": "MONTHLY"
        },
        "lineItems": [
          {
            "description": "Upgrade from Growth to Scale, prorated 21 Dec 2026 to 11 Jan 2027",
            "quantity": 1,
            "unitAmountPesewas": 40645,
            "amountPesewas": 40645
          }
        ],
        "amounts": {
          "netPesewas": 40645,
          "taxPesewas": 0,
          "totalPesewas": 40645,
          "taxRateBps": null,
          "taxInclusive": null,
          "taxLabel": null
        },
        "business": {},
        "member": {
          "shopName": "Acme Widgets",
          "ownerEmail": "owner@acme.example"
        }
      },
      {
        "id": 503,
        "type": "INVOICE",
        "number": "SUB-2026-000002",
        "issuedAt": "2026-12-21T09:30:05Z",
        "currency": "GHS",
        "reference": "sub-l-12-up-1-1",
        "paymentId": 9002,
        "adjustmentId": null,
        "relatedDocumentId": null,
        "status": "PAID",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "plan": {
          "code": "SCALE",
          "name": "Scale",
          "interval": "MONTHLY"
        },
        "lineItems": [
          {
            "description": "Upgrade from Growth to Scale, prorated 21 Dec 2026 to 11 Jan 2027",
            "quantity": 1,
            "unitAmountPesewas": 40645,
            "amountPesewas": 40645
          }
        ],
        "amounts": {
          "netPesewas": 40645,
          "taxPesewas": 0,
          "totalPesewas": 40645,
          "taxRateBps": null,
          "taxInclusive": null,
          "taxLabel": null
        },
        "business": {},
        "member": {
          "shopName": "Acme Widgets",
          "ownerEmail": "owner@acme.example"
        }
      },
      {
        "id": 502,
        "type": "RECEIPT",
        "number": "REC-2026-000001",
        "issuedAt": "2026-12-11T09:30:07Z",
        "currency": "GHS",
        "reference": "sub-l-12-tc-0-1",
        "paymentId": 9001,
        "adjustmentId": null,
        "relatedDocumentId": null,
        "status": "PAID",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "plan": {
          "code": "GROWTH",
          "name": "Growth",
          "interval": "MONTHLY"
        },
        "lineItems": [
          {
            "description": "Growth plan, monthly, 11 Dec 2026 to 11 Jan 2027",
            "quantity": 1,
            "unitAmountPesewas": 39900,
            "amountPesewas": 39900
          }
        ],
        "amounts": {
          "netPesewas": 39900,
          "taxPesewas": 0,
          "totalPesewas": 39900,
          "taxRateBps": null,
          "taxInclusive": null,
          "taxLabel": null
        },
        "business": {},
        "member": {
          "shopName": "Acme Widgets",
          "ownerEmail": "owner@acme.example"
        }
      },
      {
        "id": 501,
        "type": "INVOICE",
        "number": "SUB-2026-000001",
        "issuedAt": "2026-12-11T09:30:07Z",
        "currency": "GHS",
        "reference": "sub-l-12-tc-0-1",
        "paymentId": 9001,
        "adjustmentId": null,
        "relatedDocumentId": null,
        "status": "PAID",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "plan": {
          "code": "GROWTH",
          "name": "Growth",
          "interval": "MONTHLY"
        },
        "lineItems": [
          {
            "description": "Growth plan, monthly, 11 Dec 2026 to 11 Jan 2027",
            "quantity": 1,
            "unitAmountPesewas": 39900,
            "amountPesewas": 39900
          }
        ],
        "amounts": {
          "netPesewas": 39900,
          "taxPesewas": 0,
          "totalPesewas": 39900,
          "taxRateBps": null,
          "taxInclusive": null,
          "taxLabel": null
        },
        "business": {},
        "member": {
          "shopName": "Acme Widgets",
          "ownerEmail": "owner@acme.example"
        }
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 4,
    "totalPages": 1
  }
}
```

<!-- example: document-resend-result response ResendResultEnvelope 202 -->
```json
{
  "description": null,
  "data": {
    "queued": true
  }
}
```

## 10. Invoices, receipts and credit notes (FR-16..18, BR-04, BR-08, 4.5; BILL-05)

### 10.1 What is issued (O10)

| Document | Issued when | Amounts |
|---|---|---|
| `INVOICE` | a payment of purpose `TRIAL_CONVERSION`, `RENEWAL`, `UPGRADE`, `RETRY` or `MANUAL` becomes `SUCCESS` (charges are automatic, so the invoice is the bill of a charge that has been paid: `status PAID`) | positive |
| `RECEIPT` | the same moment (a separate document with its own number; the title says "Receipt" and the status "PAID") | positive, equal to the invoice |
| `CREDIT_NOTE` | a refund becomes `COMPLETED` | negative; references the original invoice (`relatedDocumentId`) and the adjustment (`adjustmentId`) |

**Never** issued: for a failed, pending or abandoned payment, for `CARD_VERIFY` (the hold is refunded and is not a sale), for a zero amount, or for an "unpaid invoice" (reminder e-mails state the amount due instead). Exactly one `INVOICE` and one `RECEIPT` per successful payment and one `CREDIT_NOTE` per completed refund (unique per type and source). They are issued in the SAME transaction as the ledger change that caused them.

### 10.2 Numbering

Counters live in `billing_document_counters` per (document type, year); the year is that of the issue instant in UTC and the counter **resets each year**. The number is rendered with the format settings of section 4.1 (`{YYYY}` the year, `{NNNNNN}` the counter zero-padded to 6 digits, more digits when needed). The counter row is locked (`FOR UPDATE`) while the number is allocated inside the issuing transaction, so numbers are **unique and gapless within committed transactions** (a rolled-back transaction gives its number back); a concurrency test issues 50 documents in parallel and expects 50 distinct consecutive numbers. Changing a format later affects only new documents; `number` is unique across all documents.
In the story: `SUB-2026-000001` / `REC-2026-000001` for the first charge, `SUB-2026-000002` / `REC-2026-000002` for the upgrade, `CN-2026-000001` for the refund, and `SUB-2027-000001` for the first invoice of 2027 (the counter reset).

### 10.3 Immutable snapshot, identity, tax

A document is immutable (a trigger refuses `UPDATE` and `DELETE`, S6; a tenant purge never deletes documents) and carries snapshots taken AT ISSUE: the plan (code, name, interval), the period, the line items, the amounts (`netPesewas`, `taxPesewas`, `totalPesewas`, `taxRateBps`, `taxInclusive`, `taxLabel`), the **business identity** (settings `businessName`, `businessAddress`, `businessTin`, `businessEmail`, `businessPhone`, `invoiceFooterText`) and the **member identity** (shop name, owner name, owner e-mail, billing address if any).
The member `billingAddress` is part of the snapshot only when the platform holds one for the tenant; today no stored address exists, so it is absent (the key is reserved by the contract and rendered when present). A document number collision (impossible with the validated formats unless the database was edited by hand) never blocks a payment: the document insert runs under a savepoint, the colliding number stays consumed, the next number is taken, and a `DOCUMENT_NUMBER_COLLISION` audit row and the metric `app.billing.document.number.collision` record it. `ownerName` is never stored today (no master data source; the tenant schema is not read inside the money transaction).
A **line description** is `<plan> plan, <monthly|annual>, <d MMM yyyy> to <d MMM yyyy>` for a charge, `Upgrade from <old plan> to <plan>, prorated <paid date> to <period end>` for an upgrade (`Upgrade to <plan>` when there is no earlier invoice or the plan is unchanged), `Refund of invoice <number>` / `Refund of part of invoice <number>` for a credit note, at most 200 characters; dates are UTC. The plan snapshot is the subscription's plan at the moment the payment settles. A credit note takes plan, period, `taxRateBps`, `taxInclusive` and `taxLabel` from the invoice it credits (a refund of a payment that has no invoice gets a stand-alone credit note without tax) and its business and member snapshots from the moment it is issued.
Later setting or member edits never alter an issued document. **Empty identity fields are ABSENT** from `business` (not `null`, not an empty string) and are rendered as absent in the PDF: no blank labels, no `TIN:` line when there is no TIN. The tax line (and `taxRateBps`, `taxInclusive`, `taxLabel` non-null) exists only when `taxRateBps` was set at issue; amounts follow 6.6 (`net + tax = total`).

<!-- example: document-invoice response BillingDocumentEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "id": 501,
    "type": "INVOICE",
    "number": "SUB-2026-000001",
    "issuedAt": "2026-12-11T09:30:07Z",
    "currency": "GHS",
    "reference": "sub-l-12-tc-0-1",
    "paymentId": 9001,
    "adjustmentId": null,
    "relatedDocumentId": null,
    "status": "PAID",
    "periodStart": "2026-12-11T09:30:00Z",
    "periodEnd": "2027-01-11T09:30:00Z",
    "plan": {
      "code": "GROWTH",
      "name": "Growth",
      "interval": "MONTHLY"
    },
    "lineItems": [
      {
        "description": "Growth plan, monthly, 11 Dec 2026 to 11 Jan 2027",
        "quantity": 1,
        "unitAmountPesewas": 39900,
        "amountPesewas": 39900
      }
    ],
    "amounts": {
      "netPesewas": 39900,
      "taxPesewas": 0,
      "totalPesewas": 39900,
      "taxRateBps": null,
      "taxInclusive": null,
      "taxLabel": null
    },
    "business": {},
    "member": {
      "shopName": "Acme Widgets",
      "ownerEmail": "owner@acme.example"
    }
  }
}
```

<!-- example: document-receipt response BillingDocumentEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "id": 502,
    "type": "RECEIPT",
    "number": "REC-2026-000001",
    "issuedAt": "2026-12-11T09:30:07Z",
    "currency": "GHS",
    "reference": "sub-l-12-tc-0-1",
    "paymentId": 9001,
    "adjustmentId": null,
    "relatedDocumentId": null,
    "status": "PAID",
    "periodStart": "2026-12-11T09:30:00Z",
    "periodEnd": "2027-01-11T09:30:00Z",
    "plan": {
      "code": "GROWTH",
      "name": "Growth",
      "interval": "MONTHLY"
    },
    "lineItems": [
      {
        "description": "Growth plan, monthly, 11 Dec 2026 to 11 Jan 2027",
        "quantity": 1,
        "unitAmountPesewas": 39900,
        "amountPesewas": 39900
      }
    ],
    "amounts": {
      "netPesewas": 39900,
      "taxPesewas": 0,
      "totalPesewas": 39900,
      "taxRateBps": null,
      "taxInclusive": null,
      "taxLabel": null
    },
    "business": {},
    "member": {
      "shopName": "Acme Widgets",
      "ownerEmail": "owner@acme.example"
    }
  }
}
```

A document issued with identity and an illustrative tax rate (15% inclusive; `34696 + 5204 = 39900`, the first row of the tax table in 6.6):

<!-- example: document-invoice-with-tax response BillingDocumentEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "id": 610,
    "type": "INVOICE",
    "number": "SUB-2027-000014",
    "issuedAt": "2027-02-03T08:00:04Z",
    "currency": "GHS",
    "reference": "sub-l-27-rn-2-1",
    "paymentId": 9120,
    "adjustmentId": null,
    "relatedDocumentId": null,
    "status": "PAID",
    "periodStart": "2027-02-03T08:00:00Z",
    "periodEnd": "2027-03-03T08:00:00Z",
    "plan": {
      "code": "GROWTH",
      "name": "Growth",
      "interval": "MONTHLY"
    },
    "lineItems": [
      {
        "description": "Growth plan, monthly, 3 Feb 2027 to 3 Mar 2027",
        "quantity": 1,
        "unitAmountPesewas": 34696,
        "amountPesewas": 34696
      }
    ],
    "amounts": {
      "netPesewas": 34696,
      "taxPesewas": 5204,
      "totalPesewas": 39900,
      "taxRateBps": 1500,
      "taxInclusive": true,
      "taxLabel": "VAT"
    },
    "business": {
      "name": "Example Business Ltd",
      "address": "1 Example Street, Accra",
      "tin": "C0000000000",
      "email": "billing@business.example",
      "phone": "+233200000000",
      "footer": "Thank you for your business."
    },
    "member": {
      "shopName": "Kente Cosmetics",
      "ownerName": "Ama Mensah",
      "ownerEmail": "ama@kente.example",
      "billingAddress": "12 Example Road, Kumasi"
    }
  }
}
```

A credit note for the partial refund of section 7.10 (negative amounts, references the invoice and the adjustment):

<!-- example: document-credit-note response BillingDocumentEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "id": 507,
    "type": "CREDIT_NOTE",
    "number": "CN-2026-000001",
    "issuedAt": "2026-12-30T10:00:05Z",
    "currency": "GHS",
    "reference": "sub-l-12-tc-0-1",
    "paymentId": 9001,
    "adjustmentId": 7001,
    "relatedDocumentId": 501,
    "status": "CREDITED",
    "periodStart": "2026-12-11T09:30:00Z",
    "periodEnd": "2027-01-11T09:30:00Z",
    "plan": {
      "code": "GROWTH",
      "name": "Growth",
      "interval": "MONTHLY"
    },
    "lineItems": [
      {
        "description": "Refund of part of invoice SUB-2026-000001",
        "quantity": 1,
        "unitAmountPesewas": -10000,
        "amountPesewas": -10000
      }
    ],
    "amounts": {
      "netPesewas": -10000,
      "taxPesewas": 0,
      "totalPesewas": -10000,
      "taxRateBps": null,
      "taxInclusive": null,
      "taxLabel": null
    },
    "business": {},
    "member": {
      "shopName": "Acme Widgets",
      "ownerEmail": "owner@acme.example"
    }
  }
}
```

### 10.4 PDF download

`GET /api/v1/admin/billing/documents/{id}/pdf` (ADMIN, own tenant) and `GET /api/v1/platform/billing/documents/{id}/pdf` (SUPER_ADMIN) render the PDF **on demand from the immutable row**; nothing is stored. Response `200`:

| Header | Value |
|---|---|
| `Content-Type` | `application/pdf` |
| `Content-Disposition` | `attachment; filename="<number>.pdf"` (the number reduced to `A-Za-z0-9._-`) |
| `Cache-Control` | `private, no-store` |
| `X-Content-Type-Options` | `nosniff` |

Rendering rules (S9): programmatic layout from the row only (no HTML-to-PDF renderer, no external fetch, no URL loaded: SSRF), every text escaped, fonts embedded, **deterministic bytes** for the same document (no render timestamp; the PDF creation date is `issuedAt`), `INVOICE`, `RECEIPT` and `CREDIT NOTE` have visibly different titles, the receipt shows "PAID". A test extracts the text library-agnostically and asserts number, total, period and reference.
**The renderer library is decided (O18, owner YES, section 20.2): Apache PDFBox 3** (BILL-05, justification in section 20.2). The fonts are embedded subsets of Liberation Sans (SIL OFL 1.1); a character the font cannot draw is printed as `?`, a control character as a space. The trailer ID is a hash of the document's identity and both PDF dates are `issuedAt`, so two renders of one row are byte-identical. The endpoint, headers, determinism and content rules above are final.

Layout (BILL-05, informative): the issuer identity top left (only the lines that exist), the title (`INVOICE`, `RECEIPT`, `CREDIT NOTE`), number, date and status top right, a `BILLED TO` block (the member snapshot, or `Personal data redacted` after a redaction) beside a `DETAILS` block (payment reference, period, plan), one table of line items, the totals (`Subtotal (excluding tax)` and the tax line only when `taxRateBps` is set; `Total`, `Total paid` on a receipt, `Total credited` on a credit note; credit amounts print as `-GHS 100.00`), a closing sentence (the receipt says `PAID`) and the footer text. A document with more than one page worth of text is cut, never paginated (identity fields and line items are length-bounded).

### 10.5 Delivery

The trigger is the in-process event of the ledger transaction (`PaymentSucceeded`, `PaymentRefunded`): the issuing listener is synchronous and joins that transaction, so a failure to issue rolls the ledger change back and the verified event is retried by the worker (a payment without its documents cannot be committed). Issuing locks the payment row, looks for the documents that already exist and only then takes numbers, so a replay, a second worker or a requeued event issues nothing and burns no number. The counter table refuses (trigger) any update but `+1`, any delete and truncate.

`INVOICE_AVAILABLE` is e-mailed once per document (dedupe key `invoice-available:<documentId>`, section 16) to the tenant owner e-mail with a link to `/admin/settings/billing` on the tenant host; no PDF is attached unless `attachPdfToEmail` is on (O18); the in-app banner `INVOICE_AVAILABLE` shows for 7 days. The member can re-send a document (`POST /documents/{id}/resend`, `admin-document-resend`: 5 per hour per tenant, `429` with `Retry-After`) and the console can too (`POST /api/v1/platform/billing/documents/{id}/resend`, `platform-action`); a resend is a NEW mail with its own dedupe key (`invoice-available:<documentId>:resend:<n>`), `202 {queued: true}`, and renders the same PDF rule. The attachment is rendered at send time from the immutable row (redaction overlay included) and only when the document belongs to the tenant of the outbox row. The subject is `Invoice <number> available - <shop>` (`Receipt`, `Credit note`), with control characters stripped; the number is a rendered number format, so it is also reduced to the file-name charset in the attachment name.

### 10.6 Erasure: personal-data redaction at render time (Security L7; answers O20's default)

Documents and ledger rows are kept (BR-08, 4.5), but a member can ask for their personal data to be erased. The stored rows are NEVER changed (immutability, S6); instead a **redaction overlay** is applied when a document is READ or RENDERED:
`POST /api/v1/platform/billing/tenants/{slug}/personal-data-redaction` `{reason}` (SUPER_ADMIN, `Idempotency-Key`, throttled, audited as `PERSONAL_DATA_REDACTED` with the reason; irreversible) records a redaction for the tenant (one row, insert-only; the key is stored with it). **Idempotent**: the same key and reason answers the stored result; another key on a tenant that is already redacted answers the stored result too (nothing more to do, no second audit row); a key already used for another tenant or another reason is `409 IDEMPOTENCY_KEY_REUSED`; a missing or malformed key is `400 IDEMPOTENCY_KEY_REQUIRED` / `IDEMPOTENCY_KEY_INVALID`; the body is `{reason}` only (unknown fields are a `400` field error). `documentsRedacted` and `adjustmentsRedacted` are the counts of the tenant's rows at that moment. From then on `member` of every document of that tenant (JSON and PDF, member and platform views) renders as `{ "redacted": true }` (no shop name, owner name, owner e-mail or billing address), the tenant name and owner e-mail snapshots of the ledger and audit rows are shown as `redacted` in the console, and the owner e-mail is removed from the billing outbox rows. Business identity, amounts, numbers, dates and references are unaffected (they are the issuer's records). A tenant purge triggers nothing by itself; the retention period of the records remains the owner's call (O20), this is the mechanism for a specific erasure request.

<!-- example: redaction-request valid RedactionRequest -->
```json
{
  "reason": "Erasure request received from the owner on 2027-02-02"
}
```

<!-- example: redaction-request-short invalid RedactionRequest 400 -->
```json
{
  "reason": "x"
}
```

<!-- example: redaction-result response RedactionResultEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "tenantSlug": "acme",
    "documentsRedacted": 5,
    "adjustmentsRedacted": 1,
    "redactedAt": "2027-02-02T10:00:00Z"
  }
}
```

<!-- example: document-invoice-redacted response BillingDocumentEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "id": 501,
    "type": "INVOICE",
    "number": "SUB-2026-000001",
    "issuedAt": "2026-12-11T09:30:07Z",
    "currency": "GHS",
    "reference": "sub-l-12-tc-0-1",
    "paymentId": 9001,
    "adjustmentId": null,
    "relatedDocumentId": null,
    "status": "PAID",
    "periodStart": "2026-12-11T09:30:00Z",
    "periodEnd": "2027-01-11T09:30:00Z",
    "plan": {
      "code": "GROWTH",
      "name": "Growth",
      "interval": "MONTHLY"
    },
    "lineItems": [
      {
        "description": "Growth plan, monthly, 11 Dec 2026 to 11 Jan 2027",
        "quantity": 1,
        "unitAmountPesewas": 39900,
        "amountPesewas": 39900
      }
    ],
    "amounts": {
      "netPesewas": 39900,
      "taxPesewas": 0,
      "totalPesewas": 39900,
      "taxRateBps": null,
      "taxInclusive": null,
      "taxLabel": null
    },
    "business": {},
    "member": {
      "redacted": true
    }
  }
}
```

## 11. Platform console API (`/api/v1/platform/billing/**`, FR-22, FR-26, BR-10; BILL-06)

SUPER_ADMIN only on every route (class `@PreAuthorize("hasRole('SUPER_ADMIN')")` plus the matcher, authz matrix test per endpoint: anonymous `401`, every tenant role token `401`, non-SUPER_ADMIN platform admin `403`). Writes accept `application/json` only and stay behind the platform Origin guard ([platform-tenants.md](platform-tenants.md)); money and access actions are throttled per admin (section 18).
Tenants are addressed by `slug` with the same validation as the tenant endpoints (a malformed or unknown slug is the identical `404`); rows carry the immutable tenant `id`. No response contains an authorization code, a secret, a raw webhook body, or a member e-mail other than the owner e-mail the console already shows. Billing audit of every write: section 17.5.

### 11.1 `GET /api/v1/platform/billing/subscriptions`

Paged (`page`, `size` 1..100, default 20), sorted, searchable, filterable. Every filter is an optional query parameter; an unknown enum value, a malformed number or an out-of-range value is `400` with the field map (`{"description": "Validation failed", "data": {"<param>": "<message>"}}`); unknown parameters are ignored.

| Parameter | Values | Meaning |
|---|---|---|
| `search` | text <= 64 | case-insensitive substring of slug, display name or owner e-mail |
| `status` | comma list of `TRIALING,ACTIVE,PAST_DUE,CANCELED,EXPIRED,AWAITING_PAYMENT` | lifecycle (`AWAITING_PAYMENT`: PLAN-07a, a store locked until its first payment, 7.13) |
| `paymentStatus` | comma list of `NONE,CURRENT,PENDING,RETRYING,FAILED` | |
| `accessState` | comma list of `FULL,GRACE,READ_ONLY,LOCKED` | |
| `planId`, `interval` | integer, `MONTHLY` / `ANNUAL` | |
| `cancelAtPeriodEnd`, `complimentary` | boolean | |
| `trialing` | boolean | lifecycle `TRIALING` |
| `trialEndsWithinDays` | 1..365 | `TRIALING` and `trialEndsAt <= now + N days` |
| `renewalsDueWithinDays` | 1..365 | `next_billing_at` within N days, lifecycle `TRIALING`, `ACTIVE` or `PAST_DUE`, not complimentary |
| `failedPayments` | boolean | `paymentStatus` is `RETRYING` or `FAILED`, lifecycle not `AWAITING_PAYMENT` (a declined first payment owes nothing yet: it has its own filter and facet) |
| `ended` | boolean | lifecycle `CANCELED` or `EXPIRED` |
| `billingMode`, `environment` | `PAYSTACK` / `MANUAL`, `TEST` / `LIVE` | |
| `sort`, `direction` | `nextBillingAt` (default), `trialEndsAt`, `currentPeriodEnd`, `slug`, `updatedAt`; `asc` (default) / `desc` | nulls last |

Quick filters of the console map onto these: All (none), Trialing (`trialing=true`), Active (`status=ACTIVE`), Cancelled/Expired (`ended=true`), Upcoming renewals (`renewalsDueWithinDays=7`), Failed payments (`failedPayments=true`), Complimentary (`complimentary=true`), Awaiting first payment (`status=AWAITING_PAYMENT`, PLAN-07a). `facets` returns the counts of these quick filters over the whole environment-filtered set, not only the page. Rows carry the public-safe fields only (no authorization data).

<!-- example: subscriptions-page response SubscriptionPageEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "items": [
      {
        "tenant": {
          "id": 12,
          "slug": "acme",
          "displayName": "Acme Widgets",
          "ownerEmail": "owner@acme.example"
        },
        "plan": {
          "code": "GROWTH",
          "name": "Growth"
        },
        "interval": "MONTHLY",
        "state": {
          "lifecycleStatus": "PAST_DUE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "RETRYING",
          "accessState": "GRACE"
        },
        "billingMode": "PAYSTACK",
        "environment": "LIVE",
        "trialEndsAt": null,
        "currentPeriodEnd": "2027-01-11T09:30:00Z",
        "nextBillingAt": "2027-01-12T09:30:00Z",
        "nextBillingAmountPesewas": 39900,
        "cardOnFile": true,
        "lastPayment": {
          "status": "FAILED",
          "at": "2027-01-11T09:30:00Z",
          "amountPesewas": 39900
        },
        "version": 9
      },
      {
        "tenant": {
          "id": 27,
          "slug": "kente",
          "displayName": "Kente Cosmetics",
          "ownerEmail": "ama@kente.example"
        },
        "plan": {
          "code": "GROWTH",
          "name": "Growth"
        },
        "interval": "ANNUAL",
        "state": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "billingMode": "PAYSTACK",
        "environment": "LIVE",
        "trialEndsAt": null,
        "currentPeriodEnd": "2027-12-03T08:00:00Z",
        "nextBillingAt": "2027-12-03T08:00:00Z",
        "nextBillingAmountPesewas": 383040,
        "cardOnFile": true,
        "lastPayment": {
          "status": "SUCCESS",
          "at": "2026-12-03T08:00:05Z",
          "amountPesewas": 383040
        },
        "version": 14
      },
      {
        "tenant": {
          "id": 31,
          "slug": "zuri",
          "displayName": "Zuri Threads",
          "ownerEmail": "zuri@zuri.example"
        },
        "plan": {
          "code": "STARTER",
          "name": "Starter"
        },
        "interval": "MONTHLY",
        "state": {
          "lifecycleStatus": "TRIALING",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "billingMode": "PAYSTACK",
        "environment": "LIVE",
        "trialEndsAt": "2027-01-20T10:00:00Z",
        "currentPeriodEnd": null,
        "nextBillingAt": "2027-01-20T10:00:00Z",
        "nextBillingAmountPesewas": 14900,
        "cardOnFile": true,
        "lastPayment": null,
        "version": 2
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 3,
    "totalPages": 1,
    "sort": "nextBillingAt",
    "direction": "asc",
    "facets": {
      "TRIALING": 1,
      "ACTIVE": 1,
      "PAST_DUE": 1,
      "CANCELED": 0,
      "EXPIRED": 0,
      "COMPLIMENTARY": 0,
      "RENEWALS_DUE_7D": 1,
      "FAILED_PAYMENTS": 1,
      "AWAITING_PAYMENT": 0
    }
  }
}
```

### 11.2 `GET /api/v1/platform/billing/subscriptions/{slug}`

The detail: the three state fields, `manualRestriction`, the schedule (`currentPeriod`, `anchorAt`, `nextBillingAt`, `grace.retrySchedule`), the pending change, the price lock (`lockedPricesPesewas`), the price change notice, the complimentary info, card display data, the `timeline` of transitions (newest first, each with `from` / `to` state, event code, actor type and reference), `payments` (admin view with environment, fees, verification, flags and the refund arithmetic; the newest 50, card verification holds included, a hold's refund is refused with `REFUND_NOT_ALLOWED CARD_VERIFY`), `documents`, `adjustments` and the `recentAudit` rows. `allowedActions` lists the manual actions legal for the CURRENT state (`ACTIVATE`, `RESTRICT`, `RESTORE`, `EXTEND_TRIAL`, `CHANGE_PLAN`, `CANCEL_NOW`, `CANCEL_AT_PERIOD_END`, `REACTIVATE`, `RETRY_PAYMENT_NOW`, `CLEAR_PENDING_CHANGE`, then `GRANT_COMPLIMENTARY` (legal from every state, a re-grant of a complimentary plan included), `END_COMPLIMENTARY` (a complimentary subscription only) and `RELEASE_PAYMENT` (a payment is held in flight that the console may release, 11.10; its id is `releasablePaymentId`, BILL-07c)), always in that order, computed by the state function that validates them, so the console's action menu (BILL-FE-01b) never derives it; an action outside it answers `409 ACTION_NOT_ALLOWED`. A complimentary subscription lists `GRANT_COMPLIMENTARY` and `END_COMPLIMENTARY` only (end the complimentary plan first; `RELEASE_PAYMENT` too while a payment is held). `releasablePaymentId` (BILL-07c) is the id of the payment `POST /payments/{id}/release` may release, by the same rule as `RELEASE_PAYMENT`: the tenant's in-flight payment (`INITIATED` or `PENDING`, never a `CARD_VERIFY` hold) when it is flagged or at least 24 hours old; `null` otherwise (and exactly when `RELEASE_PAYMENT` is not listed). The `timeline` is the insert-only log of accepted transitions (a migration of BILL-06 starts it: transitions before it have no entry); `complimentary.since`, `reason` and `grantedBy` come from the audit row of the grant. `lockedPricesPesewas` holds the price lock for the subscription's interval and the catalog price of its plan for the other. For an `ACTIVE` `MANUAL` row the lock is the price the store pays, written at its creation (0 for a free store) and at every PLAN-01 bridge plan move (the target plan's catalog price), backfilled by V62 for older rows (PLAN-08f review Q-1, 7.13.7): it no longer follows later catalog edits of the plan. A `MANUAL` trial, the NO_CARD grace after it and an ended `MANUAL` row have no lock and show their plan's catalog price (review Q-2 / Q-4); the console `ACTIVATE` of a row without a lock writes its plan's catalog price (review Q-5). `version` is the lock input of every write below. A tenant without a subscription row (a `MANUAL` tenant never converted) answers with `billingMode MANUAL` and the legacy projection (`lifecycleStatus` from `subscription_status`, `version 0`, empty lists); the first admin action creates its row. The list (11.1) holds the tenants that HAVE a subscription row.

<!-- example: subscription-detail response SubscriptionDetailEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "tenant": {
      "id": 12,
      "slug": "acme",
      "displayName": "Acme Widgets",
      "ownerEmail": "owner@acme.example"
    },
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "PAST_DUE",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "RETRYING",
      "accessState": "GRACE"
    },
    "billingMode": "PAYSTACK",
    "environment": "LIVE",
    "manualRestriction": false,
    "trialEndsAt": "2026-12-11T09:30:00Z",
    "currentPeriod": {
      "start": "2026-12-11T09:30:00Z",
      "end": "2027-01-11T09:30:00Z"
    },
    "anchorAt": "2026-12-11T09:30:00Z",
    "nextBillingAt": "2027-01-12T09:30:00Z",
    "lockedPricesPesewas": {
      "MONTHLY": 39900,
      "ANNUAL": 383040
    },
    "grace": {
      "startedAt": "2027-01-11T09:30:00Z",
      "endsAt": "2027-01-18T09:30:00Z",
      "reason": "PAYMENT_FAILED",
      "retrySchedule": [
        {
          "attemptNo": 2,
          "scheduledFor": "2027-01-12T09:30:00Z",
          "status": "SCHEDULED"
        },
        {
          "attemptNo": 3,
          "scheduledFor": "2027-01-14T09:30:00Z",
          "status": "SCHEDULED"
        },
        {
          "attemptNo": 4,
          "scheduledFor": "2027-01-16T09:30:00Z",
          "status": "SCHEDULED"
        }
      ]
    },
    "pendingChange": null,
    "priceChange": null,
    "complimentary": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "version": 9,
    "timeline": [
      {
        "at": "2027-01-11T09:30:04Z",
        "event": "CHARGE_FAILED",
        "from": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "PAST_DUE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "RETRYING",
          "accessState": "GRACE"
        },
        "actorType": "SYSTEM",
        "reference": "sub-l-12-rn-1-1"
      },
      {
        "at": "2026-12-21T09:30:05Z",
        "event": "UPGRADE_APPLIED",
        "from": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "MEMBER",
        "reference": "sub-l-12-up-1-1"
      },
      {
        "at": "2026-12-11T09:30:07Z",
        "event": "TRIAL_CHARGE_SUCCEEDED",
        "from": {
          "lifecycleStatus": "TRIALING",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "SYSTEM",
        "reference": "sub-l-12-tc-0-1"
      },
      {
        "at": "2026-11-27T09:30:00Z",
        "event": "TRIAL_STARTED",
        "from": null,
        "to": {
          "lifecycleStatus": "TRIALING",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "SYSTEM",
        "reference": null
      }
    ],
    "payments": [
      {
        "id": 9003,
        "reference": "sub-l-12-rn-1-1",
        "purpose": "RENEWAL",
        "status": "FAILED",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "periodStart": "2027-01-11T09:30:00Z",
        "periodEnd": "2027-02-11T09:30:00Z",
        "createdAt": "2027-01-11T09:30:00Z",
        "paidAt": null,
        "verifiedAt": null,
        "feesPesewas": null,
        "failureCode": "INSUFFICIENT_FUNDS",
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 0,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 0,
        "refundableUntil": null,
        "documents": []
      },
      {
        "id": 9002,
        "reference": "sub-l-12-up-1-1",
        "purpose": "UPGRADE",
        "status": "SUCCESS",
        "amountPesewas": 40645,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "SCALE",
        "interval": "MONTHLY",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "createdAt": "2026-12-21T09:30:00Z",
        "paidAt": "2026-12-21T09:30:05Z",
        "verifiedAt": "2026-12-21T09:30:05Z",
        "feesPesewas": null,
        "failureCode": null,
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 0,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 40645,
        "refundableUntil": "2027-03-21T09:30:05Z",
        "documents": [
          {
            "id": 503,
            "type": "INVOICE",
            "number": "SUB-2026-000002"
          },
          {
            "id": 504,
            "type": "RECEIPT",
            "number": "REC-2026-000002"
          }
        ]
      },
      {
        "id": 9001,
        "reference": "sub-l-12-tc-0-1",
        "purpose": "TRIAL_CONVERSION",
        "status": "SUCCESS",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "createdAt": "2026-12-11T09:30:00Z",
        "paidAt": "2026-12-11T09:30:07Z",
        "verifiedAt": "2026-12-11T09:30:07Z",
        "feesPesewas": null,
        "failureCode": null,
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 10000,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 29900,
        "refundableUntil": "2027-03-11T09:30:07Z",
        "documents": [
          {
            "id": 501,
            "type": "INVOICE",
            "number": "SUB-2026-000001"
          },
          {
            "id": 502,
            "type": "RECEIPT",
            "number": "REC-2026-000001"
          }
        ]
      }
    ],
    "documents": [
      {
        "id": 504,
        "type": "RECEIPT",
        "number": "REC-2026-000002"
      },
      {
        "id": 503,
        "type": "INVOICE",
        "number": "SUB-2026-000002"
      },
      {
        "id": 502,
        "type": "RECEIPT",
        "number": "REC-2026-000001"
      },
      {
        "id": 501,
        "type": "INVOICE",
        "number": "SUB-2026-000001"
      },
      {
        "id": 507,
        "type": "CREDIT_NOTE",
        "number": "CN-2026-000001"
      }
    ],
    "adjustments": [
      {
        "id": 7001,
        "type": "REFUND",
        "amountPesewas": -10000,
        "paymentId": 9001,
        "reason": "Customer overcharged during onboarding",
        "actorEmail": "admin@example.test",
        "createdAt": "2026-12-30T10:00:05Z"
      }
    ],
    "recentAudit": [
      {
        "id": 9112,
        "occurredAt": "2027-01-11T09:30:04Z",
        "actorType": "SYSTEM",
        "actorId": null,
        "actorEmail": null,
        "tenantId": 12,
        "tenantSlug": "acme",
        "action": "PAYMENT_FAILED",
        "reference": "sub-l-12-rn-1-1",
        "reason": null,
        "before": {
          "lifecycleStatus": "ACTIVE",
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "after": {
          "lifecycleStatus": "PAST_DUE",
          "paymentStatus": "RETRYING",
          "accessState": "GRACE"
        }
      },
      {
        "id": 9087,
        "occurredAt": "2026-12-30T10:00:05Z",
        "actorType": "PLATFORM_ADMIN",
        "actorId": 1,
        "actorEmail": "admin@example.test",
        "tenantId": 12,
        "tenantSlug": "acme",
        "action": "REFUND_COMPLETED",
        "reference": "sub-l-12-tc-0-1",
        "reason": "Customer overcharged during onboarding",
        "before": {
          "refundedPesewas": 0
        },
        "after": {
          "refundedPesewas": 10000
        }
      }
    ],
    "allowedActions": [
      "ACTIVATE",
      "RESTRICT",
      "CHANGE_PLAN",
      "CANCEL_NOW",
      "CANCEL_AT_PERIOD_END",
      "RETRY_PAYMENT_NOW",
      "GRANT_COMPLIMENTARY"
    ],
    "releasablePaymentId": null
  }
}
```

### 11.3 Manual actions

`POST .../subscriptions/{slug}/actions`: the body shapes and rules are in 7.11 (`SubscriptionActionRequest`, one shape per action). Results: `200` `SubscriptionDetail`, or `202` `SubscriptionDetail` when a charge the action started has an outcome that is not known yet (the payment is `PENDING` in `payments`; it is never charged again, `verify`, the webhook or reconciliation finish it); errors `400` (field map: missing or short reason, unknown action, unknown field, bad value; `IDEMPOTENCY_KEY_REQUIRED` / `IDEMPOTENCY_KEY_INVALID` for the money actions), `404`, `409 SUBSCRIPTION_VERSION_CONFLICT`, `409 ACTION_NOT_ALLOWED`, `409 PAYMENT_PENDING` (`ACTIVATE`, `RETRY_PAYMENT_NOW`, a grant: a charge is in flight; `reason PAYMENT_UNDER_REVIEW` when it is flagged), `409 CARD_REQUIRED`, `409 CHANGE_NOT_ALLOWED` and `409 PAYMENT_FAILED` (a charged `CHANGE_PLAN`, the member rules of 9.6), `409 BILLING_NOT_CONFIGURED` for actions that need Paystack when billing is off, `429`, `503 PROVIDER_UNAVAILABLE` when nothing was sent. The check order is 17.1: authorization, throttle (`platform-action`, 30 per 10 minutes per admin; refunds `platform-refund`, 10 per 10 minutes), body, tenant (`404`), then state, version and idempotency. The replay store of the console is the member store of section 1 with the scope `(platform admin, endpoint)` and is dropped after 24 hours by the billing round.

### 11.4 Complimentary plans

`POST .../subscriptions/{slug}/complimentary` and `DELETE .../subscriptions/{slug}/complimentary` (the DELETE carries a JSON body `{reason, expectedVersion}`, an exception to the usual bodiless DELETE because a reason is mandatory and must not travel in a URL): semantics in 7.9. Both return `SubscriptionDetail`.

<!-- example: complimentary-request valid ComplimentaryGrantRequest -->
```json
{
  "planId": 3,
  "until": "2027-06-30T23:59:59Z",
  "reason": "Launch partner, six months free",
  "expectedVersion": 9
}
```

<!-- example: complimentary-request-open-ended valid ComplimentaryGrantRequest -->
```json
{
  "planId": 3,
  "until": null,
  "reason": "Strategic partner, no end date",
  "expectedVersion": 9
}
```

<!-- example: complimentary-request-missing-until invalid ComplimentaryGrantRequest 400 -->
```json
{
  "planId": 3,
  "reason": "Launch partner, six months free",
  "expectedVersion": 9
}
```

<!-- example: complimentary-result response SubscriptionDetailEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "tenant": {
      "id": 12,
      "slug": "acme",
      "displayName": "Acme Widgets",
      "ownerEmail": "owner@acme.example"
    },
    "plan": {
      "id": 3,
      "code": "SCALE",
      "name": "Scale",
      "monthlyPricePesewas": 99900,
      "annualPricePesewas": 959040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "ACTIVE",
      "cancelAtPeriodEnd": false,
      "complimentary": true,
      "paymentStatus": "NONE",
      "accessState": "FULL"
    },
    "billingMode": "PAYSTACK",
    "environment": "LIVE",
    "manualRestriction": false,
    "trialEndsAt": "2026-12-11T09:30:00Z",
    "currentPeriod": null,
    "anchorAt": "2026-12-11T09:30:00Z",
    "nextBillingAt": null,
    "lockedPricesPesewas": {
      "MONTHLY": 99900,
      "ANNUAL": 959040
    },
    "grace": null,
    "pendingChange": null,
    "priceChange": null,
    "complimentary": {
      "planCode": "SCALE",
      "since": "2027-01-11T10:00:00Z",
      "until": "2027-06-30T23:59:59Z",
      "reason": "Launch partner, six months free",
      "grantedBy": "admin@example.test"
    },
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "version": 10,
    "timeline": [
      {
        "at": "2027-01-11T09:30:04Z",
        "event": "CHARGE_FAILED",
        "from": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "PAST_DUE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "RETRYING",
          "accessState": "GRACE"
        },
        "actorType": "SYSTEM",
        "reference": "sub-l-12-rn-1-1"
      },
      {
        "at": "2026-12-21T09:30:05Z",
        "event": "UPGRADE_APPLIED",
        "from": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "MEMBER",
        "reference": "sub-l-12-up-1-1"
      },
      {
        "at": "2026-12-11T09:30:07Z",
        "event": "TRIAL_CHARGE_SUCCEEDED",
        "from": {
          "lifecycleStatus": "TRIALING",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "SYSTEM",
        "reference": "sub-l-12-tc-0-1"
      },
      {
        "at": "2026-11-27T09:30:00Z",
        "event": "TRIAL_STARTED",
        "from": null,
        "to": {
          "lifecycleStatus": "TRIALING",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "SYSTEM",
        "reference": null
      }
    ],
    "payments": [
      {
        "id": 9003,
        "reference": "sub-l-12-rn-1-1",
        "purpose": "RENEWAL",
        "status": "FAILED",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "periodStart": "2027-01-11T09:30:00Z",
        "periodEnd": "2027-02-11T09:30:00Z",
        "createdAt": "2027-01-11T09:30:00Z",
        "paidAt": null,
        "verifiedAt": null,
        "feesPesewas": null,
        "failureCode": "INSUFFICIENT_FUNDS",
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 0,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 0,
        "refundableUntil": null,
        "documents": []
      },
      {
        "id": 9002,
        "reference": "sub-l-12-up-1-1",
        "purpose": "UPGRADE",
        "status": "SUCCESS",
        "amountPesewas": 40645,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "SCALE",
        "interval": "MONTHLY",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "createdAt": "2026-12-21T09:30:00Z",
        "paidAt": "2026-12-21T09:30:05Z",
        "verifiedAt": "2026-12-21T09:30:05Z",
        "feesPesewas": null,
        "failureCode": null,
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 0,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 40645,
        "refundableUntil": "2027-03-21T09:30:05Z",
        "documents": [
          {
            "id": 503,
            "type": "INVOICE",
            "number": "SUB-2026-000002"
          },
          {
            "id": 504,
            "type": "RECEIPT",
            "number": "REC-2026-000002"
          }
        ]
      },
      {
        "id": 9001,
        "reference": "sub-l-12-tc-0-1",
        "purpose": "TRIAL_CONVERSION",
        "status": "SUCCESS",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "createdAt": "2026-12-11T09:30:00Z",
        "paidAt": "2026-12-11T09:30:07Z",
        "verifiedAt": "2026-12-11T09:30:07Z",
        "feesPesewas": null,
        "failureCode": null,
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 10000,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 29900,
        "refundableUntil": "2027-03-11T09:30:07Z",
        "documents": [
          {
            "id": 501,
            "type": "INVOICE",
            "number": "SUB-2026-000001"
          },
          {
            "id": 502,
            "type": "RECEIPT",
            "number": "REC-2026-000001"
          }
        ]
      }
    ],
    "documents": [
      {
        "id": 504,
        "type": "RECEIPT",
        "number": "REC-2026-000002"
      },
      {
        "id": 503,
        "type": "INVOICE",
        "number": "SUB-2026-000002"
      },
      {
        "id": 502,
        "type": "RECEIPT",
        "number": "REC-2026-000001"
      },
      {
        "id": 501,
        "type": "INVOICE",
        "number": "SUB-2026-000001"
      },
      {
        "id": 507,
        "type": "CREDIT_NOTE",
        "number": "CN-2026-000001"
      }
    ],
    "adjustments": [
      {
        "id": 7001,
        "type": "REFUND",
        "amountPesewas": -10000,
        "paymentId": 9001,
        "reason": "Customer overcharged during onboarding",
        "actorEmail": "admin@example.test",
        "createdAt": "2026-12-30T10:00:05Z"
      }
    ],
    "recentAudit": [
      {
        "id": 9112,
        "occurredAt": "2027-01-11T09:30:04Z",
        "actorType": "SYSTEM",
        "actorId": null,
        "actorEmail": null,
        "tenantId": 12,
        "tenantSlug": "acme",
        "action": "PAYMENT_FAILED",
        "reference": "sub-l-12-rn-1-1",
        "reason": null,
        "before": {
          "lifecycleStatus": "ACTIVE",
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "after": {
          "lifecycleStatus": "PAST_DUE",
          "paymentStatus": "RETRYING",
          "accessState": "GRACE"
        }
      },
      {
        "id": 9087,
        "occurredAt": "2026-12-30T10:00:05Z",
        "actorType": "PLATFORM_ADMIN",
        "actorId": 1,
        "actorEmail": "admin@example.test",
        "tenantId": 12,
        "tenantSlug": "acme",
        "action": "REFUND_COMPLETED",
        "reference": "sub-l-12-tc-0-1",
        "reason": "Customer overcharged during onboarding",
        "before": {
          "refundedPesewas": 0
        },
        "after": {
          "refundedPesewas": 10000
        }
      }
    ],
    "allowedActions": [
      "GRANT_COMPLIMENTARY",
      "END_COMPLIMENTARY"
    ],
    "releasablePaymentId": null
  }
}
```

<!-- example: complimentary-end-request valid ComplimentaryEndRequest -->
```json
{
  "reason": "Partnership ended early",
  "expectedVersion": 10
}
```

<!-- example: complimentary-end-result response SubscriptionDetailEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "tenant": {
      "id": 12,
      "slug": "acme",
      "displayName": "Acme Widgets",
      "ownerEmail": "owner@acme.example"
    },
    "plan": {
      "id": 2,
      "code": "GROWTH",
      "name": "Growth",
      "monthlyPricePesewas": 39900,
      "annualPricePesewas": 383040
    },
    "interval": "MONTHLY",
    "state": {
      "lifecycleStatus": "PAST_DUE",
      "cancelAtPeriodEnd": false,
      "complimentary": false,
      "paymentStatus": "RETRYING",
      "accessState": "GRACE"
    },
    "billingMode": "PAYSTACK",
    "environment": "LIVE",
    "manualRestriction": false,
    "trialEndsAt": "2026-12-11T09:30:00Z",
    "currentPeriod": {
      "start": "2026-12-11T09:30:00Z",
      "end": "2027-01-11T09:30:00Z"
    },
    "anchorAt": "2026-12-11T09:30:00Z",
    "nextBillingAt": "2027-01-12T09:30:00Z",
    "lockedPricesPesewas": {
      "MONTHLY": 39900,
      "ANNUAL": 383040
    },
    "grace": {
      "startedAt": "2027-01-11T09:30:00Z",
      "endsAt": "2027-01-18T09:30:00Z",
      "reason": "PAYMENT_FAILED",
      "retrySchedule": [
        {
          "attemptNo": 2,
          "scheduledFor": "2027-01-12T09:30:00Z",
          "status": "SCHEDULED"
        },
        {
          "attemptNo": 3,
          "scheduledFor": "2027-01-14T09:30:00Z",
          "status": "SCHEDULED"
        },
        {
          "attemptNo": 4,
          "scheduledFor": "2027-01-16T09:30:00Z",
          "status": "SCHEDULED"
        }
      ]
    },
    "pendingChange": null,
    "priceChange": null,
    "complimentary": null,
    "card": {
      "brand": "visa",
      "last4": "4081",
      "expMonth": 12,
      "expYear": 2029,
      "bank": "Test Bank",
      "expiringSoon": false
    },
    "version": 11,
    "timeline": [
      {
        "at": "2027-01-11T09:30:04Z",
        "event": "CHARGE_FAILED",
        "from": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "PAST_DUE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "RETRYING",
          "accessState": "GRACE"
        },
        "actorType": "SYSTEM",
        "reference": "sub-l-12-rn-1-1"
      },
      {
        "at": "2026-12-21T09:30:05Z",
        "event": "UPGRADE_APPLIED",
        "from": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "MEMBER",
        "reference": "sub-l-12-up-1-1"
      },
      {
        "at": "2026-12-11T09:30:07Z",
        "event": "TRIAL_CHARGE_SUCCEEDED",
        "from": {
          "lifecycleStatus": "TRIALING",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "to": {
          "lifecycleStatus": "ACTIVE",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "SYSTEM",
        "reference": "sub-l-12-tc-0-1"
      },
      {
        "at": "2026-11-27T09:30:00Z",
        "event": "TRIAL_STARTED",
        "from": null,
        "to": {
          "lifecycleStatus": "TRIALING",
          "cancelAtPeriodEnd": false,
          "complimentary": false,
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "actorType": "SYSTEM",
        "reference": null
      }
    ],
    "payments": [
      {
        "id": 9003,
        "reference": "sub-l-12-rn-1-1",
        "purpose": "RENEWAL",
        "status": "FAILED",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "periodStart": "2027-01-11T09:30:00Z",
        "periodEnd": "2027-02-11T09:30:00Z",
        "createdAt": "2027-01-11T09:30:00Z",
        "paidAt": null,
        "verifiedAt": null,
        "feesPesewas": null,
        "failureCode": "INSUFFICIENT_FUNDS",
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 0,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 0,
        "refundableUntil": null,
        "documents": []
      },
      {
        "id": 9002,
        "reference": "sub-l-12-up-1-1",
        "purpose": "UPGRADE",
        "status": "SUCCESS",
        "amountPesewas": 40645,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "SCALE",
        "interval": "MONTHLY",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "createdAt": "2026-12-21T09:30:00Z",
        "paidAt": "2026-12-21T09:30:05Z",
        "verifiedAt": "2026-12-21T09:30:05Z",
        "feesPesewas": null,
        "failureCode": null,
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 0,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 40645,
        "refundableUntil": "2027-03-21T09:30:05Z",
        "documents": [
          {
            "id": 503,
            "type": "INVOICE",
            "number": "SUB-2026-000002"
          },
          {
            "id": 504,
            "type": "RECEIPT",
            "number": "REC-2026-000002"
          }
        ]
      },
      {
        "id": 9001,
        "reference": "sub-l-12-tc-0-1",
        "purpose": "TRIAL_CONVERSION",
        "status": "SUCCESS",
        "amountPesewas": 39900,
        "currency": "GHS",
        "attemptNo": 1,
        "environment": "LIVE",
        "planCode": "GROWTH",
        "interval": "MONTHLY",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "createdAt": "2026-12-11T09:30:00Z",
        "paidAt": "2026-12-11T09:30:07Z",
        "verifiedAt": "2026-12-11T09:30:07Z",
        "feesPesewas": null,
        "failureCode": null,
        "flagged": false,
        "flagReason": null,
        "refundedPesewas": 10000,
        "pendingRefundPesewas": 0,
        "refundableRemainingPesewas": 29900,
        "refundableUntil": "2027-03-11T09:30:07Z",
        "documents": [
          {
            "id": 501,
            "type": "INVOICE",
            "number": "SUB-2026-000001"
          },
          {
            "id": 502,
            "type": "RECEIPT",
            "number": "REC-2026-000001"
          }
        ]
      }
    ],
    "documents": [
      {
        "id": 504,
        "type": "RECEIPT",
        "number": "REC-2026-000002"
      },
      {
        "id": 503,
        "type": "INVOICE",
        "number": "SUB-2026-000002"
      },
      {
        "id": 502,
        "type": "RECEIPT",
        "number": "REC-2026-000001"
      },
      {
        "id": 501,
        "type": "INVOICE",
        "number": "SUB-2026-000001"
      },
      {
        "id": 507,
        "type": "CREDIT_NOTE",
        "number": "CN-2026-000001"
      }
    ],
    "adjustments": [
      {
        "id": 7001,
        "type": "REFUND",
        "amountPesewas": -10000,
        "paymentId": 9001,
        "reason": "Customer overcharged during onboarding",
        "actorEmail": "admin@example.test",
        "createdAt": "2026-12-30T10:00:05Z"
      }
    ],
    "recentAudit": [
      {
        "id": 9112,
        "occurredAt": "2027-01-11T09:30:04Z",
        "actorType": "SYSTEM",
        "actorId": null,
        "actorEmail": null,
        "tenantId": 12,
        "tenantSlug": "acme",
        "action": "PAYMENT_FAILED",
        "reference": "sub-l-12-rn-1-1",
        "reason": null,
        "before": {
          "lifecycleStatus": "ACTIVE",
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "after": {
          "lifecycleStatus": "PAST_DUE",
          "paymentStatus": "RETRYING",
          "accessState": "GRACE"
        }
      },
      {
        "id": 9087,
        "occurredAt": "2026-12-30T10:00:05Z",
        "actorType": "PLATFORM_ADMIN",
        "actorId": 1,
        "actorEmail": "admin@example.test",
        "tenantId": 12,
        "tenantSlug": "acme",
        "action": "REFUND_COMPLETED",
        "reference": "sub-l-12-tc-0-1",
        "reason": "Customer overcharged during onboarding",
        "before": {
          "refundedPesewas": 0
        },
        "after": {
          "refundedPesewas": 10000
        }
      }
    ],
    "allowedActions": [
      "ACTIVATE",
      "RESTRICT",
      "CHANGE_PLAN",
      "CANCEL_NOW",
      "CANCEL_AT_PERIOD_END",
      "RETRY_PAYMENT_NOW",
      "GRANT_COMPLIMENTARY"
    ],
    "releasablePaymentId": null
  }
}
```

<!-- example: not-complimentary-error response CodeErrorEnvelope 409 -->
```json
{
  "description": "This subscription is not complimentary.",
  "data": {
    "code": "NOT_COMPLIMENTARY"
  }
}
```

### 11.5 Billing history and audit (FR-22, FR-26)

`GET .../subscriptions/{slug}/history?page&size`: payments, adjustments, documents and state transitions merged, newest first; `summary` is a fixed code, never free text.

<!-- example: subscription-history response HistoryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "items": [
      {
        "at": "2027-01-11T09:30:04Z",
        "kind": "TRANSITION",
        "summary": "CHARGE_FAILED",
        "reference": "sub-l-12-rn-1-1",
        "amountPesewas": null,
        "id": null
      },
      {
        "at": "2027-01-11T09:30:00Z",
        "kind": "PAYMENT",
        "summary": "PAYMENT_FAILED",
        "reference": "sub-l-12-rn-1-1",
        "amountPesewas": 39900,
        "id": 9003
      },
      {
        "at": "2026-12-30T10:00:05Z",
        "kind": "DOCUMENT",
        "summary": "CREDIT_NOTE_ISSUED",
        "reference": "sub-l-12-tc-0-1",
        "amountPesewas": -10000,
        "id": 507
      },
      {
        "at": "2026-12-30T10:00:05Z",
        "kind": "ADJUSTMENT",
        "summary": "REFUND_COMPLETED",
        "reference": "sub-l-12-tc-0-1",
        "amountPesewas": -10000,
        "id": 7001
      },
      {
        "at": "2026-12-21T09:30:05Z",
        "kind": "PAYMENT",
        "summary": "PAYMENT_SUCCESS",
        "reference": "sub-l-12-up-1-1",
        "amountPesewas": 40645,
        "id": 9002
      },
      {
        "at": "2026-12-11T09:30:07Z",
        "kind": "PAYMENT",
        "summary": "PAYMENT_SUCCESS",
        "reference": "sub-l-12-tc-0-1",
        "amountPesewas": 39900,
        "id": 9001
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 6,
    "totalPages": 1
  }
}
```

`GET /api/v1/platform/billing/audit?tenant=<slug>&action=<CODE>&from=&to=&page&size` (all filters optional; `from` / `to` instants) and `GET /api/v1/platform/tenants/{slug}/billing-audit` (the same shape for one tenant), newest first, shapes in 17.5:

<!-- example: billing-audit-page response BillingAuditPageEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "items": [
      {
        "id": 9112,
        "occurredAt": "2027-01-11T09:30:04Z",
        "actorType": "SYSTEM",
        "actorId": null,
        "actorEmail": null,
        "tenantId": 12,
        "tenantSlug": "acme",
        "action": "PAYMENT_FAILED",
        "reference": "sub-l-12-rn-1-1",
        "reason": null,
        "before": {
          "lifecycleStatus": "ACTIVE",
          "paymentStatus": "CURRENT",
          "accessState": "FULL"
        },
        "after": {
          "lifecycleStatus": "PAST_DUE",
          "paymentStatus": "RETRYING",
          "accessState": "GRACE"
        }
      },
      {
        "id": 9087,
        "occurredAt": "2026-12-30T10:00:05Z",
        "actorType": "PLATFORM_ADMIN",
        "actorId": 1,
        "actorEmail": "admin@example.test",
        "tenantId": 12,
        "tenantSlug": "acme",
        "action": "REFUND_COMPLETED",
        "reference": "sub-l-12-tc-0-1",
        "reason": "Customer overcharged during onboarding",
        "before": {
          "refundedPesewas": 0
        },
        "after": {
          "refundedPesewas": 10000
        }
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 2,
    "totalPages": 1
  }
}
```

### 11.6 Refunds

`POST /api/v1/platform/billing/payments/{id}/refund`: semantics, bounds and errors in 7.10 and 6.7. `200` (completed) or `202` (pending) `RefundResult` (`refund` + the payment's admin view with the new arithmetic). The request row is inserted before Paystack is called, in one transaction that locks the subscription and the payment and recomputes `refundableRemaining` from the ledger (completed and pending refunds both count; two simultaneous refunds serialize and can never exceed `amount - refunded`); the amount sent to Paystack is always the explicit bounded amount. A request that provably never reached Paystack (circuit open, no connection) is `FAILED` and answers `503 PROVIDER_UNAVAILABLE`; keys that Paystack rejects answer `409 BILLING_NOT_CONFIGURED` (the request is `FAILED`); a `4xx` refusal by Paystack or a `failed` refund answers `200` with `refund.status FAILED` (the amount is free again); an unknown outcome (timeout, `5xx`, rate limit) stays `PENDING` (`202`) and is never sent again by this code (the webhook or reconciliation finishes it). `cancelSubscription: true` schedules the non-renewal with the request (a subscription that cannot take it, ended or complimentary, simply does not: `refund.cancelledSubscription false`); for a FLAGGED payment that is not `SUCCESS` it is a `400` on that field instead (7.10, 11.6.1, BILL-07c). The completed refund writes the adjustment with the SUPER_ADMIN's reason and e-mail, issues the credit note and queues `REFUND_ISSUED`. Refunds only move forward: `PENDING` to `COMPLETED` or `FAILED`.

#### 11.6.1 Flagged payments, results that cannot be applied, refunds Paystack never received (BILL-06b)

**Refund of a flagged payment (owner decision 2026-12-01).** A FLAGGED payment (a verified mismatch, 21 item 43/44) that is not `SUCCESS` locally, whether still in flight or already released (`FAILED`, 11.10), can be refunded with the same endpoint, by a SUPER_ADMIN, with an `Idempotency-Key`, throttled and audited like any refund:
- The refusals that need no provider data come first and never reach Paystack: `CARD_VERIFY`, `WRONG_ENVIRONMENT`, and `WINDOW_EXPIRED` (the window runs from the payment's `createdAt`, written by the billing clock; Paystack's `paid_at` is recorded only).
- Then the request makes ONE fresh `verify` of the reference, before any row is written. It must answer a `success` of the same reference in `GHS` with an amount above 0, otherwise `409 REFUND_NOT_ALLOWED` `PAYMENT_NOT_SUCCESSFUL` (also for a reference Paystack does not know). An unknown answer (timeout, `5xx`, `429`, circuit open) is `503 PROVIDER_UNAVAILABLE`; keys Paystack rejects are `409 BILLING_NOT_CONFIGURED`. In these cases nothing is written and the key is free.
- The bound is `verifiedRemoteAmount - refunded(COMPLETED) - pending(PENDING)`, recomputed under the row locks (`409 REFUND_EXCEEDS_REMAINING` with `remainingPesewas`).
- The `REFUND_REQUESTED` audit row carries `after.verifiedAtPaystack`: `amountPesewas` (remote), `localAmountPesewas`, `currency`, `customerCode`, `customerMatches` (the remote customer e-mail equals the payment's), `paidAt` (Paystack's), `verifiedAt` and `paymentStatus`.
- The refund then follows 11.6 exactly (explicit amount, our key, `RefundApplyService`); a completed one writes the adjustment and a credit note (standalone when the payment has no invoice) and queues `REFUND_ISSUED`.
- Nothing else changes: the payment keeps its status and its flag, the subscription does not move, and a release (11.10) stays a separate decision. So `cancelSubscription: true` is refused (BILL-07c, PO decision 2026-12-01): `400` with the field `cancelSubscription`, checked right after the payment is found and BEFORE the `Idempotency-Key` is taken, the verify, any row or any audit; nothing is sent and the key stays free. The console's flagged-refund dialog never sends the field. A second charge for the same period never makes the first one non-refundable; both can be refunded.
- There is still NO automatic refund and NO member-triggered refund or release. `AdminPaymentView.refundableRemainingPesewas` stays `0` for such a payment (the remote amount is only known after the verify); the console offers the refund for `flagged: true` payments and shows the server's answer.

**Paystack accepted, applying failed (L3).** When Paystack answered the refund call but applying its answer fails here (for example a database error while issuing the credit note), the request stays `PENDING` and the answer is `202` with `refund.status PENDING`. That answer is stored with the `Idempotency-Key`, so a retry with the same key replays it and never sends a second refund. The counter `app.billing.refund.unresolved` is incremented (as for an unknown outcome), and the webhook or reconciliation applies the refund later.

**Paystack accepted, reading the answer failed (BILL-07b QA-L1).** When the refund was sent and the reads that build the answer (the refund and the payment's admin view) fail afterwards, the answer is still `202` with `refund.status PENDING`, built from the request itself (id, payment id, amount, reason, requester, `requestedAt`); `payment` is the admin view when it can be read, otherwise `null` (the console reloads the payment). The answer is stored with the `Idempotency-Key` like any other, so a retry never creates a second request. The `PENDING` of this answer can be stale (BILL-07c, PR #87 L6): Paystack may already have answered `processed` and the refund be `COMPLETED` (or `failed` and `FAILED`) in the ledger; the console reloads the payment and its refunds after a `202` and shows the ledger. When Paystack REFUSED the refund (a `4xx`, no refund exists), a failed read is an error answer instead (`500`), not stored, so the key is free; the request row is already `FAILED`.

<!-- example: refund-result-degraded response RefundResultEnvelope 202 -->
```json
{
  "description": null,
  "data": {
    "refund": {
      "id": 3002,
      "paymentId": 9001,
      "amountPesewas": 3000,
      "status": "PENDING",
      "reason": "Customer overcharged during onboarding",
      "requestedBy": "admin@example.test",
      "requestedAt": "2026-12-30T10:00:00Z",
      "completedAt": null,
      "adjustmentId": null,
      "creditNoteId": null,
      "cancelledSubscription": false
    },
    "payment": null
  }
}
```

**A late `refund.processed` for a refund we hold as `FAILED` (BILL-07b QA-L2).** The webhook raises the same `STATUS_MISMATCH` finding as reconciliation (`finding_key refund-processed-after-failed:<refundKey>`, reference = the transaction, local `FAILED`); nothing moves back and the event ends `PROCESSED`.

**The customer of a flagged payment (S-L1, accepted).** `customerMatches` is recorded in the `REFUND_REQUESTED` audit and NOT enforced: Paystack always refunds to the original instrument of the referenced transaction, so a refund cannot be redirected. Ops read `customerMatches: false` in the audit before approving a large refund (it may be surfaced in the console later).

**Refunds that stay PENDING (L2), resolved by reconciliation (13).** Every reconciliation run, incremental or full (BILL-07b QA-L4), looks up each local `PENDING` refund request older than `reconcileIntervalMinutes` in ONE complete Paystack refund listing that starts 10 minutes before the oldest of them (every page read):
- **Listed** `processed` / `failed`: applied through the shared path (12.5 match rule). Listed `pending`: left alone.
- **Not listed:** the absence is audited (`REFUND_UNCONFIRMED`, actor SYSTEM, `after {refundId, at}`). The request becomes `FAILED` (audit `REFUND_FAILED` reason `NOT_RECEIVED`, counter `app.billing.refund.released`), which frees its amount, only when it is older than 1 hour and at least 2 complete listings did not contain it, at least one of them after the hour. The listing counts only when it is PROVEN complete: every page is read (newest first, 100 per page) until the refunds read reach Paystack's `meta.total`; a page that is unavailable, an answer without `meta.total`, a short page before the total, or more than 50 pages proves nothing and counts nothing.
- **Still `PENDING` after 24 hours**, for any reason: a `STATUS_MISMATCH` finding with `finding_key refund-unresolved:<refundKey>` (local status `PENDING`, remote `unconfirmed`; the key tells it is a refund), resolved by ops in the console.
- **A refund Paystack processes after we hold it as `FAILED`** (for example released as `NOT_RECEIVED`): nothing moves back; a `STATUS_MISMATCH` finding with `finding_key refund-processed-after-failed:<refundKey>` (reference = the transaction, local status `FAILED`).
- **Gauge** `app.billing.refund.pending.stale{env}`: the number of `PENDING` refund requests older than 1 hour, read from the database when it is scraped (BILL-07b QA-L3: every instance reports the same value, so a former reconciliation leader never keeps a stale one; an unreadable database reports `NaN`). Alerts: `BillingRefundPendingStale` (gauge above 0 for 1 hour, critical) and `BillingRefundUnresolved` (any increase of `app.billing.refund.unresolved`, warning).

### 11.7 Documents of every tenant (BILL-05 AC7)

`GET /api/v1/platform/billing/documents?tenant=<slug>&type=&number=&from=&to=&page&size`, `GET .../documents/{id}`, `GET .../documents/{id}/pdf` (10.4), `POST .../documents/{id}/resend`. `number` matches the exact number or a prefix.

<!-- example: platform-documents-page response DocumentPageEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "items": [
      {
        "id": 610,
        "type": "INVOICE",
        "number": "SUB-2027-000014",
        "issuedAt": "2027-02-03T08:00:04Z",
        "currency": "GHS",
        "reference": "sub-l-27-rn-2-1",
        "paymentId": 9120,
        "adjustmentId": null,
        "relatedDocumentId": null,
        "status": "PAID",
        "periodStart": "2027-02-03T08:00:00Z",
        "periodEnd": "2027-03-03T08:00:00Z",
        "plan": {
          "code": "GROWTH",
          "name": "Growth",
          "interval": "MONTHLY"
        },
        "lineItems": [
          {
            "description": "Growth plan, monthly, 3 Feb 2027 to 3 Mar 2027",
            "quantity": 1,
            "unitAmountPesewas": 34696,
            "amountPesewas": 34696
          }
        ],
        "amounts": {
          "netPesewas": 34696,
          "taxPesewas": 5204,
          "totalPesewas": 39900,
          "taxRateBps": 1500,
          "taxInclusive": true,
          "taxLabel": "VAT"
        },
        "business": {
          "name": "Example Business Ltd",
          "address": "1 Example Street, Accra",
          "tin": "C0000000000",
          "email": "billing@business.example",
          "phone": "+233200000000",
          "footer": "Thank you for your business."
        },
        "member": {
          "shopName": "Kente Cosmetics",
          "ownerName": "Ama Mensah",
          "ownerEmail": "ama@kente.example",
          "billingAddress": "12 Example Road, Kumasi"
        }
      },
      {
        "id": 507,
        "type": "CREDIT_NOTE",
        "number": "CN-2026-000001",
        "issuedAt": "2026-12-30T10:00:05Z",
        "currency": "GHS",
        "reference": "sub-l-12-tc-0-1",
        "paymentId": 9001,
        "adjustmentId": 7001,
        "relatedDocumentId": 501,
        "status": "CREDITED",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "plan": {
          "code": "GROWTH",
          "name": "Growth",
          "interval": "MONTHLY"
        },
        "lineItems": [
          {
            "description": "Refund of part of invoice SUB-2026-000001",
            "quantity": 1,
            "unitAmountPesewas": -10000,
            "amountPesewas": -10000
          }
        ],
        "amounts": {
          "netPesewas": -10000,
          "taxPesewas": 0,
          "totalPesewas": -10000,
          "taxRateBps": null,
          "taxInclusive": null,
          "taxLabel": null
        },
        "business": {},
        "member": {
          "shopName": "Acme Widgets",
          "ownerEmail": "owner@acme.example"
        }
      },
      {
        "id": 501,
        "type": "INVOICE",
        "number": "SUB-2026-000001",
        "issuedAt": "2026-12-11T09:30:07Z",
        "currency": "GHS",
        "reference": "sub-l-12-tc-0-1",
        "paymentId": 9001,
        "adjustmentId": null,
        "relatedDocumentId": null,
        "status": "PAID",
        "periodStart": "2026-12-11T09:30:00Z",
        "periodEnd": "2027-01-11T09:30:00Z",
        "plan": {
          "code": "GROWTH",
          "name": "Growth",
          "interval": "MONTHLY"
        },
        "lineItems": [
          {
            "description": "Growth plan, monthly, 11 Dec 2026 to 11 Jan 2027",
            "quantity": 1,
            "unitAmountPesewas": 39900,
            "amountPesewas": 39900
          }
        ],
        "amounts": {
          "netPesewas": 39900,
          "taxPesewas": 0,
          "totalPesewas": 39900,
          "taxRateBps": null,
          "taxInclusive": null,
          "taxLabel": null
        },
        "business": {},
        "member": {
          "shopName": "Acme Widgets",
          "ownerEmail": "owner@acme.example"
        }
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 3,
    "totalPages": 1
  }
}
```

### 11.8 Personal-data redaction

`POST /api/v1/platform/billing/tenants/{slug}/personal-data-redaction`: 10.6.

### 11.9 Reconciliation and webhook event health

Sections 12.7 (`GET /webhook-events`, `POST /webhook-events/{id}/retry`) and 13 (`/reconciliation/**`).

### 11.10 Releasing a payment held in flight (BILL-06; 8.4, 21 item 44)

A subscription has ONE in-flight payment slot (invariant 5). Two things can hold it for ever: a payment FLAGGED by a verified mismatch (a wrong amount, currency or customer on a first charge or renewal; nothing retries, re-sends or re-verifies it, the member's retry and card update answer `409 PAYMENT_PENDING` with `reason PAYMENT_UNDER_REVIEW`), and a charge Paystack keeps `pending` for ever (the billing round restricts access anyway after the 24-hour cap and raises the `grace-expiry-forced` finding and the metric `app.billing.grace.expiry-forced`, which has an alert rule). `POST /api/v1/platform/billing/payments/{id}/release` `{reason}` + `Idempotency-Key` (SUPER_ADMIN, throttled with the actions) is the audited decision of the platform, taken after it looked at the payment at Paystack, that the payment will not settle. It makes NO provider call. In one transaction (the subscription row, then the payment row, locked): the payment becomes `FAILED` (`failureCode VERIFICATION_MISMATCH` for a flagged payment, `UNKNOWN` otherwise; the flag stays for ever), what a failed charge of its kind does is applied by the failure handler (a first charge or renewal enters the failure policy, a retry takes the next attempt, an upgrade puts its marker back; a FLAGGED payment schedules no automatic retry, so the member retries or updates the card), the open reconciliation findings of its reference are resolved with the reason, and `PAYMENT_RELEASED` is audited with the real SUPER_ADMIN. A flagged payment that left flight no longer blocks a member retry; a flagged payment that is still in flight, or that SUCCEEDED, still does. A late verified success of the released reference still settles through the normal apply path (a flagged one stays flagged and changes no state, a finding asks for refund review). A flagged payment that moved money at Paystack stays refundable from the console before and after its release, also after a second charge for the same period (BILL-06b, 11.6.1). The answer is the payment's admin view (`AdminPaymentView`). Not releasable: `409 PAYMENT_NOT_RELEASABLE` with `reason` `NOT_IN_FLIGHT` (the payment is not `INITIATED` or `PENDING`), `CARD_VERIFY` (a verification hold belongs to the signup) or `TOO_RECENT` (not flagged and in flight for less than 24 hours: the jobs resolve it). Unknown payment: the identical `404`.

<!-- example: release-request valid ReleasePaymentRequest -->
```json
{
  "reason": "Checked at Paystack: the charge never completed, customer to retry"
}
```

<!-- example: release-request-short invalid ReleasePaymentRequest 400 -->
```json
{
  "reason": "ok"
}
```

<!-- example: release-result response AdminPaymentEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "id": 9005,
    "reference": "sub-l-12-tc-0-1",
    "purpose": "TRIAL_CONVERSION",
    "status": "FAILED",
    "amountPesewas": 39900,
    "currency": "GHS",
    "attemptNo": 1,
    "environment": "LIVE",
    "planCode": "GROWTH",
    "interval": "MONTHLY",
    "periodStart": "2026-12-11T09:30:00Z",
    "periodEnd": "2027-01-11T09:30:00Z",
    "createdAt": "2026-12-11T09:30:00Z",
    "paidAt": null,
    "verifiedAt": "2027-01-02T10:00:00Z",
    "feesPesewas": null,
    "failureCode": "VERIFICATION_MISMATCH",
    "flagged": true,
    "flagReason": "AMOUNT_MISMATCH",
    "refundedPesewas": 0,
    "pendingRefundPesewas": 0,
    "refundableRemainingPesewas": 0,
    "refundableUntil": null,
    "documents": []
  }
}
```

<!-- example: release-not-releasable response PaymentNotReleasableEnvelope 409 -->
```json
{
  "description": "This payment is still being resolved automatically. Release it only after it has been in flight for 24 hours.",
  "data": {
    "code": "PAYMENT_NOT_RELEASABLE",
    "reason": "TOO_RECENT"
  }
}
```

<!-- example: payment-under-review-error response PaymentPendingEnvelope 409 -->
```json
{
  "description": "Your payment is under review. No further action is needed; contact support if you have questions.",
  "data": {
    "code": "PAYMENT_PENDING",
    "paymentId": 9005,
    "reason": "PAYMENT_UNDER_REVIEW"
  }
}
```

## 12. The Paystack webhook receiver (FR-15, 4.3, M5, M6; BILL-01b)

The per-shop webhook (`POST /api/v1/webhook/{token}`, the shop's own secret, order-row idempotency) is unrelated and untouched. Subscription billing has its own receiver, its own secret (the platform credentials of the environment) and its own durable event table (`billing_webhook_events`).

### 12.1 Endpoint and exposure

`POST /api/v1/platform/billing/webhooks/paystack/{environment}`, `environment` = `test` | `live` (anything else: `404`). Paste the matching URL in the matching Paystack dashboard (section 4.4).

- **Security configuration**: an exact-path `permitAll` matcher for POST, placed BEFORE the `/api/v1/platform/**` SUPER_ADMIN rule (other methods fall to that rule: `401`). It must be verified that the tenant-resolution filter does not require a tenant for it (platform scope, no `Origin` needed) and that the platform Origin guard does not reject a header-less server-to-server POST. No cookie is read or set, no CORS headers, no tenant resolution, no authentication filter side effects.
- **Raw body**: the bytes are read ONCE as received (the signature covers the exact bytes; never re-serialize), capped at **64 KiB** (`413` beyond; the cap is enforced while STREAMING the body, never trusting `Content-Length`). **The HMAC is verified on the raw bytes BEFORE any JSON parsing.**
- **Never log a body** (it carries the customer e-mail and authorization data), never log the signature or the secret, never put either in an error.
- **What is stored** (BILL-01b): only the event name and the identifiers of its subject (`id`, `reference`, `transaction_reference`, `refund_reference`, `status`, `transaction.reference`) plus the SHA-256 of the raw body; the body itself (customer e-mail, authorization data) is never persisted, because every state change is re-verified with Paystack and the payload is never trusted (12.5). Such rows are inserted with `payload_minimal = true` (master V66); the daily payment-body retention job ([checkout.md](checkout.md), PAY-02 AC3) re-reduces any older row without that mark to the same record and marks it. The platform Origin guard still applies to browsers: a request that carries a foreign `Origin` is `403`, a header-less server POST is not affected.

### 12.2 Signature

Header `x-paystack-signature` = lower-case hex of `HMAC-SHA512(rawBody, secretKey)` where `secretKey` is the secret of the environment in the PATH (Paystack has no separate webhook secret, M6). The comparison is constant-time (`MessageDigest.isEqual` on the decoded bytes). A missing, malformed or wrong signature, or a signature made with the secret of the OTHER environment, is `401` with ONLY a counter incremented (`app.billing.webhook.invalid`): no event row, no DB write beyond the counter, no body logged. An environment with NO stored keys answers the SAME `401 Invalid signature` as a wrong signature (nothing to compare against, and an unauthenticated caller must not learn which environments are configured); only an environment segment other than `test` / `live` is `404`.
Worked example (documentation values; the fake Paystack signs with the secret configured for the fake): the raw body is exactly the single line below, the signature is the HMAC-SHA512 hex of those bytes with the secret shown.

```text
{"event":"charge.success","data":{"id":4099260516,"domain":"live","status":"success","reference":"sub-l-12-tc-0-1","amount":39900,"currency":"GHS","paid_at":"2026-12-11T09:30:06.000Z","channel":"card","customer":{"email":"owner@acme.example"},"authorization":{"authorization_code":"AUTH_docsexample","reusable":true,"channel":"card","card_type":"visa","last4":"4081","exp_month":"12","exp_year":"2029","bank":"TEST BANK","signature":"SIG_docsexample"}}}
```

secret (documentation value, not a key): `docs-example-secret-not-a-real-key`  
`x-paystack-signature: 45a0e8ee6ed1aab37614deaeeb549ef70b35d3926487a6cf2aa89f69a6003fd22e3ebb0986e48a3c076d418da14ff0b7a5a7f436a0e7a2ba6b1a71a0e2843823`

<!-- example: webhook-charge-success valid PaystackEvent -->
```json
{
  "event": "charge.success",
  "data": {
    "id": 4099260516,
    "domain": "live",
    "status": "success",
    "reference": "sub-l-12-tc-0-1",
    "amount": 39900,
    "currency": "GHS",
    "paid_at": "2026-12-11T09:30:06.000Z",
    "channel": "card",
    "customer": {
      "email": "owner@acme.example"
    },
    "authorization": {
      "authorization_code": "AUTH_docsexample",
      "reusable": true,
      "channel": "card",
      "card_type": "visa",
      "last4": "4081",
      "exp_month": "12",
      "exp_year": "2029",
      "bank": "TEST BANK",
      "signature": "SIG_docsexample"
    }
  }
}
```

### 12.3 Responses

| HTTP | When | Body |
|---|---|---|
| 200 | the signature is valid and the event is durably stored (committed) and queued, or it is a duplicate, or it is an event type we store and ignore | `{"description": null, "data": {"result": "Accepted" \| "Duplicate" \| "Ignored"}}` |
| 400 | valid signature but the body is not a JSON object with a string `event` and an object `data` (malformed) | `Invalid payload` |
| 401 | missing, malformed or wrong signature, or no keys stored for that environment | `Invalid signature` |
| 404 | the environment segment is not `test` or `live` (an unconfigured environment is the `401` above) | `Not found` |
| 413 | body larger than 64 KiB | `Payload too large` |
| 503 | the database is unavailable (so that Paystack retries); **never 5xx for a business outcome** | |

<!-- example: webhook-ack-accepted response WebhookAckEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "result": "Accepted"
  }
}
```

<!-- example: webhook-ack-duplicate response WebhookAckEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "result": "Duplicate"
  }
}
```

<!-- example: webhook-ack-ignored response WebhookAckEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "result": "Ignored"
  }
}
```

<!-- example: webhook-invalid-signature response ErrorEnvelope 401 -->
```json
{
  "description": "Invalid signature",
  "data": null
}
```

<!-- example: webhook-unknown-environment response ErrorEnvelope 404 -->
```json
{
  "description": "Not found",
  "data": null
}
```

<!-- example: webhook-too-large response ErrorEnvelope 413 -->
```json
{
  "description": "Payload too large",
  "data": null
}
```

<!-- example: webhook-malformed response ErrorEnvelope 400 -->
```json
{
  "description": "Invalid payload",
  "data": null
}
```

<!-- example: webhook-not-an-event invalid PaystackEvent 400 -->
```json
{
  "hello": "world"
}
```

The `200` is sent only AFTER the event row is committed (`insert ... on conflict do nothing`), never after processing: processing is asynchronous (12.6). Paystack retries a non-2xx answer, so a database failure during the insert answers `503` and the event is delivered again.

### 12.4 Dedupe key

Paystack sends no event id on charge events (M17). The key is a hash of what identifies the event's subject and state:

```
ident     = first present of data.id, data.reference, data.refund_reference           (as text)
dedupeKey = lower-case hex SHA-256 of  event + "|" + ident + "|" + data.status        (data.status "" when absent)
fallback  = lower-case hex SHA-256 of the raw body   (when none of the three identifiers is present)
```

`(environment, dedupeKey)` is unique. The same event delivered 5 times is one row, answers `Duplicate` four times and is never reprocessed; a different status of the same subject (for example `success` after `failed`) is a different event.

| event | data.id or reference | data.status | dedupeKey |
|---|---|---|---|
| `charge.success` | 4099260516 | success | `f6d640f661abcb5bd1a7812378f52b33f2711c85e2ff148dd40bf99388955f5a` |
| `charge.success` | 4099260999 | success | `f6c27e7b96e7abe9f86dc2e98ab8ecb81d214c3e02f865f8dcf32d57bfc991b1` |
| `charge.failed` | 4099261000 | failed | `541b9ed6e2cf263ead677b6a25d2fd1e72bfaece4322894aaa49e12fa341c28f` |
| `refund.processed` | 3490187341 | processed | `a499f03367c992d75f6689327fd7dd8dcbc50803b3a69a4d9222a29c1be4644e` |

### 12.5 Which events do what

Every state change from an event re-verifies the subject with Paystack first (**BR-03, S3: the payload is never trusted**).

| `event` | Handling |
|---|---|
| `charge.success` | call Paystack `verify` for `data.reference`, then apply the VERIFIED result: payment `SUCCESS` (idempotent), subscription advanced by `SubscriptionStateService` (E2, E4, E8, E13 or the upgrade E14), `PaymentSucceeded` published (documents, mail) |
| `charge.failed` | `verify`, then apply the verified failure: payment `FAILED` (never over a `SUCCESS`), E5 / E6 per the policy, `PaymentFailed` published. (Paystack's documented event list should be re-checked at the first real smoke test, O19: a synchronous `charge_authorization` answer and reconciliation already cover failures if this event is never sent) |
| `refund.processed` | **fetch the refund from Paystack first** (`GET /refund/{id}`, never trust the payload) and match it (below); only then the refund request becomes `COMPLETED`, the adjustment row (negative) is inserted ONCE, the credit note is issued (idempotent by the refund key) |
| `refund.failed` | the same fetch and match; only then the refund request becomes `FAILED` and the amount is refundable again |
| `refund.pending`, `refund.processing` | stored and ignored (the request stays `PENDING`) |
| `charge.dispute.create` | **alert only** (metric, admin alert, audit row); no state, access or money change (O12) |
| every other event | stored as `IGNORED`, answer `Ignored`; never an error |

Two more inbound examples (the refund and the dispute events; Paystack's payload shapes are re-checked against its documentation when the fake's fixtures are written, BILL-01):

<!-- example: webhook-refund-processed valid PaystackEvent -->
```json
{
  "event": "refund.processed",
  "data": {
    "status": "processed",
    "transaction_reference": "sub-l-12-tc-0-1",
    "refund_reference": "3490187341",
    "amount": 10000,
    "currency": "GHS",
    "customer_note": "Refund",
    "merchant_note": "Refund"
  }
}
```

<!-- example: webhook-dispute-create valid PaystackEvent -->
```json
{
  "event": "charge.dispute.create",
  "data": {
    "id": 4411,
    "refund_amount": 39900,
    "currency": "GHS",
    "transaction": {
      "reference": "sub-l-12-tc-0-1",
      "amount": 39900
    },
    "status": "awaiting-merchant-response"
  }
}
```

**Refund match rule (Security M3), for `refund.processed`, `refund.failed` and reconciliation:** the local refund request is found by OUR deterministic refund key (`sub-rf-<t|l>-<refundId>`, sent to Paystack as the refund's `merchant_note` and read back from the fetched refund), and ALL of these must hold against the FETCHED refund: the transaction reference equals the local payment's reference, the amount equals the request's `amountPesewas`, the currency is `GHS`, the environment equals the path environment, and the request is still `PENDING`. **Any mismatch: change nothing**, flag the refund request, raise an audit row and an admin alert, and end the event `FAILED` with `failureClass VERIFY_MISMATCH` (a refund created from the Paystack dashboard, or an event for another refund of the same transaction, can therefore never complete the wrong request or the wrong amount, and a `refund.failed` can never free an amount wrongly). A refund at Paystack that matches no local request is NOT applied: it is the `ORPHAN_REFUND` reconciliation finding (13).

The field checks of a verified charge (any mismatch: the payment is **flagged** (`flagged`, `flagReason`), an audit row and an admin alert are written, NO entitlement or state changes, the event ends `FAILED` with `failureClass VERIFY_MISMATCH`):

1. the reference has the billing prefix `sub-`, its environment letter equals the path environment, and a local payment row with that reference exists (an unknown billing reference is `UNKNOWN_REFERENCE`: the event is kept and a reconciliation `MISSING_LOCAL` finding is raised; a reference without the prefix belongs to something else on the same Paystack account and is `IGNORED`);
2. `amount` equals the stored expected amount of the row and `currency` is `GHS` (`AMOUNT_MISMATCH`, `CURRENCY_MISMATCH`);
3. the customer e-mail equals the e-mail stored on the payment row at creation (`CUSTOMER_MISMATCH`);
4. the transaction belongs to the same environment (live data on a test URL is rejected).

### 12.6 Ordering, duplicates, concurrency

- A payment's `SUCCESS` is **terminal and beats a late `FAILED`**. No event ever moves a payment backwards; `FAILED` -> `SUCCESS` happens only through verified provider data (a retry of a webhook after a timeout, a reconciliation heal).
- A refund event that arrives before its payment is `SUCCESS` locally stays `RECEIVED` and is retried by the worker until the payment is settled (then applied) or it ends `FAILED` after the attempts.
- Duplicate, out-of-order and concurrent deliveries (success after failed, failed after success, the same event 5 times, concurrent duplicates, a webhook racing a retry job and a member action) end in the same final state with ONE charge per reference and ONE invoice: every apply starts with `SELECT ... FOR UPDATE` on the subscription row.
- The worker is its own thread (`SmartLifecycle`, bounded batch, backoff, retry); an event that keeps failing ends `FAILED` after 5 attempts (`failureClass POISON`) and is listed in the console; it never blocks other events. A failing round survives.
- An optional IP allow-list (`webhookIpAllowlistEnabled`, `webhookIpAllowlist`, O29) is checked before the body is read; a request from another address is `404`. HMAC remains the primary control.

### 12.7 Webhook event health (console)

`GET /api/v1/platform/billing/webhook-events?environment=&status=&eventType=&page&size` (newest first) lists rows without any payload body: `status` `RECEIVED | PROCESSING | PROCESSED | IGNORED | FAILED`, `attempts`, `failureClass` (`VERIFY_MISMATCH`, `UNKNOWN_REFERENCE`, `PROVIDER_UNAVAILABLE`, `INTERNAL`, `POISON`), `reference`, `dedupeKey`, timestamps.
`POST .../webhook-events/{id}/retry` (audited, SUPER_ADMIN) re-queues a `FAILED` event (`202`, status back to `RECEIVED`); any other status is `409 WEBHOOK_EVENT_NOT_RETRYABLE`.

<!-- example: webhook-events-page response WebhookEventPageEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "items": [
      {
        "id": 5002,
        "environment": "LIVE",
        "eventType": "charge.success",
        "status": "FAILED",
        "attempts": 5,
        "failureClass": "VERIFY_MISMATCH",
        "reference": "sub-l-31-rn-1-1",
        "dedupeKey": "f6c27e7b96e7abe9f86dc2e98ab8ecb81d214c3e02f865f8dcf32d57bfc991b1",
        "receivedAt": "2027-01-20T10:00:03Z",
        "processedAt": null
      },
      {
        "id": 5001,
        "environment": "LIVE",
        "eventType": "charge.success",
        "status": "PROCESSED",
        "attempts": 1,
        "failureClass": null,
        "reference": "sub-l-12-tc-0-1",
        "dedupeKey": "f6d640f661abcb5bd1a7812378f52b33f2711c85e2ff148dd40bf99388955f5a",
        "receivedAt": "2026-12-11T09:30:08Z",
        "processedAt": "2026-12-11T09:30:09Z"
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 2,
    "totalPages": 1
  }
}
```

<!-- example: webhook-event-retried response WebhookEventEnvelope 202 -->
```json
{
  "description": null,
  "data": {
    "id": 5002,
    "environment": "LIVE",
    "eventType": "charge.success",
    "status": "RECEIVED",
    "attempts": 0,
    "failureClass": null,
    "reference": "sub-l-31-rn-1-1",
    "dedupeKey": "1111111111111111111111111111111111111111111111111111111111111111",
    "receivedAt": "2027-01-20T10:00:03Z",
    "processedAt": null
  }
}
```

<!-- example: webhook-event-not-retryable response CodeErrorEnvelope 409 -->
```json
{
  "description": "Only failed events can be retried.",
  "data": {
    "code": "WEBHOOK_EVENT_NOT_RETRYABLE"
  }
}
```

### 12.8 Metrics and alerts (BILL-01b AC11)

`app.billing.webhook.received|invalid|duplicate|failed`, `app.billing.job.lag|failures`, `app.billing.reconcile.findings`, outbox depth; alert rules in `prometheus-alerts.yml`: invalid-signature bursts, failed events, job lag (a billing-managed trial overdue), stuck reconciliation, open findings, and (BILL-06) `app.billing.grace.expiry-forced` (access was restricted while a payment stayed pending: release or resolve it in the console, 11.10) with `app.billing.payment.released`, and (BILL-06b, 11.6.1) `app.billing.refund.unresolved` and the gauge `app.billing.refund.pending.stale` (plus the counters `app.billing.refund.released` and `app.billing.refund.flagged-verify{outcome}`).

## 13. Reconciliation (FR-15, 4.3; BILL-01b)

A dedicated scheduler (`SmartLifecycle`, survives a failing round, two-key advisory leader lock) compares our records with Paystack so that a dropped webhook or a lost response never leaves money or access wrong. Every run is recorded (`billing_reconciliation_runs`: kind, environment, trigger, counts).

1. **Incremental**, every `reconcileIntervalMinutes`: (a) every local payment AND every local `PENDING` refund request stuck `INITIATED` / `PENDING` longer than a threshold is `verify`-ed and healed through the SAME apply path as the webhook; (b) the Paystack transaction list of the last `reconcileLookbackHours` is read (only references with the billing prefix and the environment's letter) and compared.
2. **Full scan**, nightly, over `reconcileFullScanDays`.
3. **Manual**: `POST /api/v1/platform/billing/reconciliation/run` `{environment?, full?}` (SUPER_ADMIN, throttled): `202` with the run (`RUNNING`); `409 RECONCILIATION_IN_PROGRESS` while one runs for that environment.

| Finding `type` | Meaning | Auto-healed? |
|---|---|---|
| `MISSING_LOCAL` | Paystack has a transaction with our prefix that no local row explains | **never**: it is reported only; the system never creates a money row from an unknown remote transaction |
| `AMOUNT_MISMATCH` | amounts differ between the local row and Paystack | reported; the row is flagged; no entitlement change |
| `STATUS_MISMATCH` | statuses differ. Remote `success` with a local `INITIATED` / `PENDING` row and matching amount is healed by the apply path (and counted `healed`); a local `SUCCESS` that Paystack reports as failed, reversed or absent is reported only (money is never moved backwards automatically) | partially, as stated |
| `ORPHAN_REFUND` | a refund exists at Paystack that matches no local refund request by the match rule of 12.5 (key, transaction reference, amount, environment) | reported only; a refund that matches nothing is never applied |

Refund requests that stay `PENDING` (a refund Paystack never received, one it never settles, one it processed after we released it) are resolved by the rules of 11.6.1 (BILL-06b). A local `SUCCESS` is reported `remote:absent` only when the transaction listing was read to its last page and that page brought the count to `meta.total` (BILL-06b); a listing cut at 50 pages, or an answer without `meta.total` (BILL-07b), reports nothing as absent.

**Refund listings (BILL-07b).** Every reader of `GET /refund` walks the whole listing: page after page (newest first, 100 per page, at most 50 pages) until the refunds read reach `meta.total`, a short page, or the page limit. The listing is PROVEN complete only when the refunds read reach `meta.total`; an answer without `meta.total`, a short page before the total, the page limit, or a page that cannot be read after the first leaves it unproven. The `ORPHAN_REFUND` scan reports what it read on every page (a refund that matches no local request is an orphan whatever the completeness; an unreadable first page fails the run as before). The stuck-refund rules of 11.6.1 and the card verification hold refund of the billing round (5.4, 21 item 32) count an absence only from a PROVEN complete listing. **Assumption (BILL-07c, PR #87 L5):** completeness counts the slots read, not unique ids. That proves every refund was seen only while Paystack's refund listing is STABLE and NEWEST FIRST by creation (a refund created during the walk pushes older ones down, so one may be read twice, never skipped) and no refund ever drops out of a `from` listing. If Paystack reordered or removed rows, a complete-looking listing could miss one. For a card verification hold, Paystack's own refusal of an over-refund (the hold is refunded in full) stays the backstop; for console refunds, a release needs 2 such listings and the hour (11.6.1).

**`runId` (BILL-10):** set only for a finding raised by a reconciliation run, as the id of that run. `null` when the finding was not raised by a reconciliation run but by live processing: a webhook (for example a `charge.success` for a billing reference that no local row explains raises `MISSING_LOCAL` at once, 12.5), a charge whose verified answer disagrees with our row, a renewal (an in-flight payment blocks it, grace expiry deferred or forced), a card hold, or a plan change. Clients must accept `null` (finding 17 below was raised by a webhook; finding 16 by run 85).

**`local` / `remote` (PLAN-08e).** Each side is `null` when that side has no record, otherwise `{status, amountPesewas}`. `status` is never `null`: a side with an amount but no status (for example a provider answer without one) says `"unknown"`. `amountPesewas` may be `null`.

A finding is `OPEN` or `RESOLVED`; resolving needs a reason (5..500 characters) and is audited; a resolved finding is not raised again for the same reference and state. Tests on the fake: a dropped webhook is healed by reconciliation; a wrong-amount remote success becomes a finding, never an entitlement.

`GET /api/v1/platform/billing/reconciliation/findings?status=&type=&environment=&page&size`, `POST .../findings/{id}/resolve` `{reason}`, `GET .../reconciliation/runs`:

<!-- example: findings-page response ReconciliationFindingPageEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "items": [
      {
        "id": 17,
        "type": "MISSING_LOCAL",
        "status": "OPEN",
        "environment": "LIVE",
        "reference": "sub-l-31-rn-1-1",
        "tenantSlug": "zuri",
        "local": null,
        "remote": {
          "status": "success",
          "amountPesewas": 14900
        },
        "detectedAt": "2027-01-20T10:15:00Z",
        "runId": null,
        "resolvedAt": null,
        "resolvedBy": null,
        "resolution": null
      },
      {
        "id": 16,
        "type": "AMOUNT_MISMATCH",
        "status": "RESOLVED",
        "environment": "LIVE",
        "reference": "sub-l-27-rn-2-1",
        "tenantSlug": "kente",
        "local": {
          "status": "PENDING",
          "amountPesewas": 39900
        },
        "remote": {
          "status": "success",
          "amountPesewas": 3990
        },
        "detectedAt": "2027-01-18T10:15:00Z",
        "runId": 85,
        "resolvedAt": "2027-01-18T12:00:00Z",
        "resolvedBy": "admin@example.test",
        "resolution": "Paystack confirmed the remote amount was a test charge"
      }
    ],
    "page": 0,
    "size": 20,
    "totalElements": 2,
    "totalPages": 1
  }
}
```

<!-- example: finding-resolve-request valid ResolveFindingRequest -->
```json
{
  "reason": "Checked in the Paystack dashboard, charge belongs to another product"
}
```

<!-- example: finding-resolve-request-short invalid ResolveFindingRequest 400 -->
```json
{
  "reason": "ok"
}
```

<!-- example: finding-resolve-result response ReconciliationFindingEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "id": 17,
    "type": "MISSING_LOCAL",
    "status": "RESOLVED",
    "environment": "LIVE",
    "reference": "sub-l-31-rn-1-1",
    "tenantSlug": "zuri",
    "local": null,
    "remote": {
      "status": "success",
      "amountPesewas": 14900
    },
    "detectedAt": "2027-01-20T10:15:00Z",
    "runId": null,
    "resolvedAt": "2027-01-20T11:00:00Z",
    "resolvedBy": "admin@example.test",
    "resolution": "Checked in the Paystack dashboard, charge belongs to another product"
  }
}
```

<!-- example: finding-already-resolved response CodeErrorEnvelope 409 -->
```json
{
  "description": "This finding is already resolved.",
  "data": {
    "code": "FINDING_ALREADY_RESOLVED"
  }
}
```

<!-- example: reconcile-run-request valid ReconciliationRunRequest -->
```json
{
  "environment": "LIVE",
  "full": false
}
```

<!-- example: reconcile-run-request-bad-env invalid ReconciliationRunRequest 400 -->
```json
{
  "environment": "STAGING"
}
```

<!-- example: reconcile-run-result response ReconciliationRunEnvelope 202 -->
```json
{
  "description": null,
  "data": {
    "id": 88,
    "kind": "INCREMENTAL",
    "environment": "LIVE",
    "trigger": "MANUAL",
    "startedAt": "2027-01-20T10:15:00Z",
    "finishedAt": null,
    "status": "RUNNING",
    "checked": 0,
    "healed": 0,
    "findings": 0
  }
}
```

<!-- example: reconcile-in-progress response CodeErrorEnvelope 409 -->
```json
{
  "description": "A reconciliation run is already in progress.",
  "data": {
    "code": "RECONCILIATION_IN_PROGRESS"
  }
}
```

<!-- example: reconcile-runs response ReconciliationRunsEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "runs": [
      {
        "id": 88,
        "kind": "INCREMENTAL",
        "environment": "LIVE",
        "trigger": "MANUAL",
        "startedAt": "2027-01-20T10:15:00Z",
        "finishedAt": "2027-01-20T10:15:09Z",
        "status": "OK",
        "checked": 212,
        "healed": 1,
        "findings": 1
      },
      {
        "id": 87,
        "kind": "INCREMENTAL",
        "environment": "LIVE",
        "trigger": "SCHEDULE",
        "startedAt": "2027-01-20T10:00:00Z",
        "finishedAt": "2027-01-20T10:00:04Z",
        "status": "OK",
        "checked": 198,
        "healed": 0,
        "findings": 0
      }
    ],
    "openFindings": 1
  }
}
```

## 14. Reports and analytics (FR-25; BILL-07)

SUPER_ADMIN only. All figures are computed from the immutable ledger and the subscription history (state transitions with their price snapshots), **not from current projections alone**, so a past range gives the same answer later (BILL-07 AC3). Money is integer pesewas. TEST-environment rows are excluded from a LIVE report and vice versa; `environment` defaults to the active environment.

### 14.1 Endpoints

| Endpoint | Query | Response |
|---|---|---|
| `GET /api/v1/platform/billing/reports/summary` | `from`, `to` (required instants, `from < to`, range <= 24 months), `environment`, `planId`, `interval` | `ReportsSummary` |
| `GET /api/v1/platform/billing/reports/timeseries` | `metric` (`MRR`, `REVENUE`, `NEW`, `CANCELLED`, `FAILED`, `CONVERSION`), `granularity` (`day`, `week`, `month`), `from`, `to`, `environment`, `planId`, `interval` | `Timeseries` |
| `GET /api/v1/platform/billing/reports/export.csv` | `from`, `to`, `environment`, `planId`, `interval` | CSV (14.4) |

The range is `[from, to)` in UTC. An invalid date, enum or range is `400` with the field map; there is no member PII in any aggregate (slugs and plan codes only appear in the export). Time-series buckets are UTC (`day` = 00:00Z, `week` = Monday 00:00Z, `month` = the 1st 00:00Z), the first bucket is the one containing `from`, the last the one containing `to - 1 s`, values only count rows inside `[from, to)`, gaps are zero-filled (`CONVERSION` with no trial ended in a bucket is `null`); point counts are bounded (`day` <= 92 days, `week` <= 104 weeks, `month` <= 24 months).

### 14.2 Definitions (exact; the API returns them in `definitions` for the console's info popover)

| Metric | Definition |
|---|---|
| gross collected | sum of `SUCCESS` payments with `paidAt` in the range, purposes other than `CARD_VERIFY`, in the environment (and plan / interval filter by the payment's plan and interval) |
| refunded | sum of refunds `COMPLETED` with `completedAt` in the range of payments that are `SUCCESS` and not `CARD_VERIFY` (same filters, by the refunded payment; BILL-07b, 14.5) |
| net revenue | gross collected - refunded (may be negative in a bucket) |
| fees | sum of Paystack fees recorded on those payments when Paystack returned them, otherwise `null`; shown separately, never subtracted from revenue or MRR (O21) |
| MRR (as at `to`) | sum over subscriptions with `lifecycleStatus` `ACTIVE` or `PAST_DUE`, `billingMode PAYSTACK`, `complimentary false`, of the locked price per month: `MONTHLY` the locked amount, `ANNUAL` `round_half_up(locked / 12)`. Trialing, ended, complimentary, `MANUAL` and `AWAITING_PAYMENT` (PLAN-07a: not paid yet) subscriptions are excluded |
| active subscriptions (as at `to`) | the count of the subscriptions counted in MRR |
| new subscriptions | subscriptions whose FIRST successful non-verification payment is in the range (PLAN-07a: the first payment of a store created without a trial, 7.13, counts here, never as a trial conversion) |
| cancellations | `scheduled`: cancellation requests recorded in the range; `effective`: subscriptions that became `CANCELED` or `EXPIRED` in the range |
| failed payments | payment attempts with status `FAILED` created in the range (count and amount) |
| trial conversion | of the trials whose `trialEndsAt` is in the range (`trialsEnded`; **a zero-length trial of a signup that got no free trial under `oneTrialPerCard`, 5.7, is not a trial and is excluded from both counts**), those with a successful `TRIAL_CONVERSION` payment (`converted`); `rateBps = round_half_up(converted x 10000 / trialsEnded)`, `null` when none ended |
| outstanding (as at `to`) | subscriptions with payment status `RETRYING` or `FAILED`, and the amount of their open charge (`amountAtRisk`); a store `AWAITING_PAYMENT` whose first payment was declined owes nothing yet and is excluded (PLAN-07a) |
| revenue by plan | gross, refunded and net grouped by the plan of the payment |
| ARPU | `round_half_up(MRR / active subscriptions)`, `null` when there are none |

Time-series metrics: `MRR` the MRR as at the end of each bucket, `REVENUE` net revenue in the bucket (unit `PESEWAS`), `NEW`, `CANCELLED` (effective), `FAILED` (count) in `COUNT`, `CONVERSION` the trial conversion rate of trials ended in the bucket in `BPS`.

### 14.3 Golden dataset (hand-computed; BILL-07 AC3 uses it, `check_examples.py` recomputes the examples from it)

Range `[2026-11-30T00:00:00Z, 2027-01-04T00:00:00Z)`, environment `LIVE`, no plan or interval filter. Subscriptions as at `to` (`lockedPesewas` is the lock of the interval shown; `trialEndsAt`, `trialGranted`, `cancelRequestedAt`, `endedAt` are the history facts used by the metrics; `trialGranted` `no` marks a zero-length trial, excluded from trial conversion):

| slug | plan | interval | lockedPesewas | lifecycle | payment | mode | complimentary | trialEndsAt | trialGranted | cancelRequestedAt | endedAt |
|---|---|---|---|---|---|---|---|---|---|---|---|
| acme | SCALE | MONTHLY | 99900 | ACTIVE | CURRENT | PAYSTACK | no | `2026-12-11T09:30:00Z` | yes | - | - |
| dora | STARTER | MONTHLY | 14900 | ACTIVE | CURRENT | PAYSTACK | no | `2026-12-15T10:00:00Z` | no | - | - |
| lumen | STARTER | MONTHLY | 14900 | ACTIVE | CURRENT | PAYSTACK | no | `2026-12-05T10:00:00Z` | yes | `2026-12-27T10:00:00Z` | - |
| kente | GROWTH | ANNUAL | 383040 | ACTIVE | CURRENT | PAYSTACK | no | `2026-09-19T08:00:00Z` | yes | - | - |
| zuri | GROWTH | MONTHLY | 39900 | PAST_DUE | RETRYING | PAYSTACK | no | `2026-12-28T10:00:00Z` | yes | - | - |
| quin | STARTER | MONTHLY | 14900 | CANCELED | NONE | PAYSTACK | no | `2026-12-20T10:00:00Z` | yes | `2026-12-15T10:00:00Z` | `2026-12-20T10:00:00Z` |
| nana | SCALE | MONTHLY | 99900 | ACTIVE | NONE | PAYSTACK | yes | - | - | - | - |
| olu | GROWTH | MONTHLY | 39900 | ACTIVE | NONE | MANUAL | no | - | - | - | - |
| tori | STARTER | MONTHLY | 14900 | TRIALING | CURRENT | PAYSTACK | no | `2027-01-10T10:00:00Z` | yes | - | - |

Payments (all `LIVE` unless the `env` column says otherwise; `CARD_VERIFY` and the `TEST` row are excluded by the definitions; ids 9001 and 9002 are the payments of the story):

| id | slug | purpose | plan | status | amount | at | env |
|---|---|---|---|---|---|---|---|
| 9200 | kente | TRIAL_CONVERSION | GROWTH | SUCCESS | 39900 | `2026-10-03T08:00:05Z` | LIVE |
| 9201 | kente | RENEWAL | GROWTH | SUCCESS | 383040 | `2026-12-03T08:00:05Z` | LIVE |
| 9207 | dora | TRIAL_CONVERSION | STARTER | SUCCESS | 14900 | `2026-12-15T10:00:04Z` | LIVE |
| 9202 | lumen | TRIAL_CONVERSION | STARTER | SUCCESS | 14900 | `2026-12-05T10:00:06Z` | LIVE |
| 9001 | acme | TRIAL_CONVERSION | GROWTH | SUCCESS | 39900 | `2026-12-11T09:30:07Z` | LIVE |
| 9206 | tori | CARD_VERIFY | STARTER | SUCCESS | 100 | `2026-12-20T10:00:04Z` | LIVE |
| 9002 | acme | UPGRADE | SCALE | SUCCESS | 40645 | `2026-12-21T09:30:05Z` | LIVE |
| 9203 | zuri | TRIAL_CONVERSION | GROWTH | FAILED | 39900 | `2026-12-28T10:00:03Z` | LIVE |
| 9205 | olu | RENEWAL | GROWTH | SUCCESS | 12345 | `2026-12-09T11:00:00Z` | TEST |

Refunds:

| id | paymentId | amount | status | completedAt |
|---|---|---|---|---|
| 3001 | 9001 | 10000 | COMPLETED | `2026-12-30T10:00:05Z` |

Hand computation: gross = 39900 (acme conversion) + 40645 (acme upgrade) + 383040 (kente renewal) + 14900 (lumen conversion) + 14900 (dora, no free trial) = **493385**; refunded **10000**; net **483385**. MRR = 99900 + 14900 + round_half_up(383040 / 12) = 31920 + 39900 (zuri, `PAST_DUE` still counts) + 14900 (dora) = **201520** over **5** active subscriptions, ARPU = round_half_up(201520 / 5) = **40304**. New subscriptions **3** (acme, lumen, dora; kente paid first in October). Trials ended in the range: acme, lumen, zuri, quin = 4 (dora's zero-length trial is excluded), converted 2, `rateBps` **5000**. Cancellations: requested 2 (lumen, quin), effective 1 (quin). Failed payments: 1 attempt of 39900 (zuri). Outstanding: 1 subscription, 39900. Revenue by plan: STARTER 29800, GROWTH 422940 gross (10000 refunded, 412940 net), SCALE 40645; they add up to the totals. The weekly revenue buckets (Mondays) are 397940 (kente 383040 + lumen 14900), 39900, 14900 (dora), 40645, -10000 and add up to the net.

<!-- example: reports-summary response ReportsSummaryEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "range": {
      "from": "2026-11-30T00:00:00Z",
      "to": "2027-01-04T00:00:00Z"
    },
    "filters": {
      "environment": "LIVE",
      "planId": null,
      "interval": null
    },
    "revenue": {
      "grossCollectedPesewas": 493385,
      "refundedPesewas": 10000,
      "netRevenuePesewas": 483385,
      "feesPesewas": null
    },
    "mrrPesewas": 201520,
    "activeSubscriptions": 5,
    "newSubscriptions": 3,
    "cancellations": {
      "scheduled": 2,
      "effective": 1
    },
    "failedPayments": {
      "count": 1,
      "amountPesewas": 39900
    },
    "trialConversion": {
      "trialsEnded": 4,
      "converted": 2,
      "rateBps": 5000
    },
    "outstanding": {
      "subscriptions": 1,
      "amountAtRiskPesewas": 39900
    },
    "revenueByPlan": [
      {
        "planCode": "STARTER",
        "planName": "Starter",
        "grossPesewas": 29800,
        "refundedPesewas": 0,
        "netPesewas": 29800
      },
      {
        "planCode": "GROWTH",
        "planName": "Growth",
        "grossPesewas": 422940,
        "refundedPesewas": 10000,
        "netPesewas": 412940
      },
      {
        "planCode": "SCALE",
        "planName": "Scale",
        "grossPesewas": 40645,
        "refundedPesewas": 0,
        "netPesewas": 40645
      }
    ],
    "arpuPesewas": 40304,
    "definitions": {
      "revenue": "Gross: sum of SUCCESS payments with paidAt in [from, to), purposes other than CARD_VERIFY, in the filtered environment; refunded: sum of COMPLETED refunds of SUCCESS payments (CARD_VERIFY excluded) with completedAt in the range; net = gross - refunded.",
      "mrr": "As at `to`: sum over subscriptions that are ACTIVE or PAST_DUE, billingMode PAYSTACK, not complimentary, of the locked price per month (ANNUAL: round_half_up(locked / 12)). Trialing, ended and MANUAL subscriptions are excluded.",
      "activeSubscriptions": "As at `to`: the count of the subscriptions counted in MRR.",
      "newSubscriptions": "Subscriptions whose first successful non-verification payment is in the range.",
      "cancellations": "scheduled: cancellation requests recorded in the range; effective: subscriptions that became CANCELED or EXPIRED in the range.",
      "failedPayments": "Payment attempts with status FAILED created in the range (count and amount).",
      "trialConversion": "Of the trials whose trialEndsAt is in the range (zero-length trials of signups without a free trial excluded): converted = those with a successful TRIAL_CONVERSION payment; rateBps = round_half_up(converted x 10000 / trialsEnded), null when no trial ended.",
      "outstanding": "As at `to`: subscriptions with payment status RETRYING or FAILED and the amount of their open charge.",
      "arpu": "round_half_up(mrr / activeSubscriptions), null when there are none."
    }
  }
}
```

<!-- example: reports-timeseries response TimeseriesEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "metric": "REVENUE",
    "granularity": "week",
    "unit": "PESEWAS",
    "range": {
      "from": "2026-11-30T00:00:00Z",
      "to": "2027-01-04T00:00:00Z"
    },
    "points": [
      {
        "bucketStart": "2026-11-30T00:00:00Z",
        "value": 397940
      },
      {
        "bucketStart": "2026-12-07T00:00:00Z",
        "value": 39900
      },
      {
        "bucketStart": "2026-12-14T00:00:00Z",
        "value": 14900
      },
      {
        "bucketStart": "2026-12-21T00:00:00Z",
        "value": 40645
      },
      {
        "bucketStart": "2026-12-28T00:00:00Z",
        "value": -10000
      }
    ]
  }
}
```

<!-- example: reports-validation-error response ValidationErrorEnvelope 400 -->
```json
{
  "description": "Validation failed",
  "data": {
    "to": "range must not exceed 24 months",
    "granularity": "must be one of day, week, month"
  }
}
```

### 14.4 CSV export

`text/csv; charset=utf-8`, `Content-Disposition: attachment; filename="billing-<from>-<to>.csv"`, `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`. One header row, then one row per successful payment and per completed refund of the range: `kind,id,reference,tenantSlug,planCode,purpose,amountPesewas,currency,occurredAt`. **Formula-injection safe**: every TEXT cell that starts with `=`, `+`, `-`, `@`, a tab or a carriage return is prefixed with a single quote (`'`); amount cells are integers produced by the server (a refund amount is a plain negative integer and is the only cell allowed to start with `-`), fields containing a comma, quote or line break are quoted per RFC 4180.

```csv
kind,id,reference,tenantSlug,planCode,purpose,amountPesewas,currency,occurredAt
PAYMENT,9001,sub-l-12-tc-0-1,acme,GROWTH,TRIAL_CONVERSION,39900,GHS,2026-12-11T09:30:07Z
REFUND,3001,sub-l-12-tc-0-1,acme,GROWTH,TRIAL_CONVERSION,-10000,GHS,2026-12-30T10:00:05Z
```

Performance (BILL-07 AC4): indexed queries or a daily rollup refreshed by the billing scheduler, proved <= 300 ms on a generated 50k-subscription / 500k-payment dataset with an `EXPLAIN`-backed test, no N+1.

### 14.5 Implementation notes (BILL-07; clarifications, no change to any figure above)

- **Source of the "as at" figures.** `master.billing_subscription_history` (V59) is an append-only row per accepted state transition, written by `SubscriptionStateService` in the same transaction, with the MRR and at-risk contribution of the state before and after. MRR, active, outstanding, trials and cancellations are sums over it, never over the current projection. Existing subscriptions get one `BASELINE` row at the migration.
- **Parameters.** `from` and `to` are ISO-8601 instants with an offset (normalised to UTC); `metric` and `granularity` are required on the time series; `environment` is exactly `TEST` or `LIVE`, `interval` exactly `MONTHLY` or `ANNUAL`, `planId` a positive integer (an unknown plan is an empty result, not an error). All errors of one request are returned together in one field map. No throttle applies to the reports.
- **Filters.** Payment figures filter by the plan, interval and environment snapshot of the payment; subscription figures by the plan, interval and environment of the subscription at the time of the row; a refund by the payment it refunds. A refund of a `CARD_VERIFY` hold is never netted (the hold is not revenue).
- **New subscriptions** read `master.billing_report_first_payments` (V59): the earliest (`paidAt`, `id`) successful non-verification payment of each tenant and environment, kept by a trigger on the payment ledger (exact whatever order payments become `SUCCESS` in; `SUCCESS` is final). The plan and interval filters apply to that first payment.
- **Fees** are the sum of the Paystack fees recorded on the gross payments of the range, `null` when none of them has a fee.
- **Outstanding.** `amountAtRiskPesewas` is the locked price of each subscription (ANNUAL: the annual lock) whose payment status is `RETRYING` or `FAILED` as at `to`.
- **Trials.** A trial ends when the subscription leaves `TRIALING`; its `trialEndsAt` is the one it held at that moment (an extended trial counts with the extended date). It is converted when the first billed period of that trial was paid: a `SUCCESS` payment of the same tenant and environment with purpose `TRIAL_CONVERSION` or `RETRY` (the retry of a declined first charge) whose period starts at that `trialEndsAt` (every first charge bills the period starting at the trial end). The match is on the period, not on the clock, and has no time bound: a retry that succeeds after the range still converts the trial.
- **Failed payments** count every `FAILED` attempt of the range, `CARD_VERIFY` holds included.
- **Cancellations** count `PAYSTACK` subscriptions only (a `MANUAL` tenant canceled through the PLAN-01 bridge is not a billing cancellation, as it is not in MRR either). `scheduled` is one per accepted `CANCEL_REQUESTED` transition (a repeated request that changes nothing is not a transition), `effective` one per transition INTO `CANCELED` or `EXPIRED`.
- **Zero-length trials.** A trial whose `trialEndsAt` equals its start instant (the no-free-trial signup of 5.7 before PLAN-07a) is not a trial and is excluded from both counts. Since PLAN-07a no new zero-length trial is created: a signup without a trial is `AWAITING_PAYMENT` (7.13), never `TRIALING`, so it never enters the trial counts; its first payment is a new subscription (history: E21 then E24, `AWAITING_PAYMENT` -> `ACTIVE`, MRR from that row on). A trial that leaves `TRIALING` early (a complimentary grant, an admin action) counts by the `trialEndsAt` it held at that moment.
- **History time.** A history row is dated at its event instant; a tenant's rows are kept in time order (an event dated before the tenant's latest row is recorded at that row's instant), which the "as at" sums rely on.
- **Series.** `MRR` of a bucket is the value as at the earlier of the bucket end and `to`. `CANCELLED` counts the effective cancellations. A bucket's flows use only rows inside `[from, to)`.
- **Revenue by plan** has one row per plan CODE of the payment snapshot (a plan renamed inside the range is still one row), named by the current plan with that code, else by the latest snapshot name of the row's payments. Rows are ordered by the plan's `sortOrder`, then code, and list only the codes with gross or refunded money in the range. Payments without a plan snapshot form a last row with `planCode: null` and `planName: "Unknown plan"` (a placeholder code could collide with a real one), so the rows always add up to the totals.
- **CSV.** Rows are ordered by `occurredAt`, then `kind`, then `id`; lines end with CRLF; the file name uses compact UTC instants (`billing-20261130T000000Z-20270104T000000Z.csv`); the body is streamed from a cursor.
- **Refunds of a payment that is not `SUCCESS` (BILL-07b AC1, owner decision 2026-12-01).** A flagged payment that is not `SUCCESS` (still in flight, or released as `FAILED`, 11.10) can be refunded after a Paystack verify (11.6.1). Its money is never in `gross`, so its refund is in no figure either: not in `refunded`, net revenue, revenue by plan, the `REVENUE` series or the CSV. Only refunds of `SUCCESS` payments other than `CARD_VERIFY` count. Such a refund is still a ledger row (adjustment, credit note, audit) and is visible in the console. If the payment later becomes `SUCCESS` (a late verified success), the payment and its refund both count from then on, each in the range of its own instant.
- **Valid instants (BILL-07b AC2).** `from` and `to` must lie between `1970-01-01T00:00:00Z` and `9999-12-31T23:59:59Z`; outside (a negative or five-digit year) is `400` with the field (`must be between 1970-01-01T00:00:00Z and 9999-12-31T23:59:59Z`), on the summary, the time series and the CSV alike.
- **Statement timeout (BILL-07b AC4).** Each report runs in one read-only transaction under `SET LOCAL statement_timeout` (`app.billing.reports.statement-timeout-ms`, env `APP_BILLING_REPORTS_STATEMENT_TIMEOUT_MS`, default 15000). A report past it is `503 REPORT_TIMEOUT` (a JSON error on every route; the CSV sends no partial file as long as nothing of it has been sent). **Precision (BILL-07c, PR #87 L4):** PostgreSQL applies the timeout to each cursor fetch of the CSV. If it fires after the first buffer of rows went out, the response is already committed with status `200`: the download is aborted (an incomplete chunked transfer, not a clean file and not a `503`), and the client must treat a CSV without its complete transfer as failed. This is unlikely, because the `ORDER BY` sort runs before the first row is sent. Later option, not built: a daily rollup refreshed by the billing scheduler once the subscription history passes about 1M rows (`asAt` and the MRR series read every history row before `to`).
- **Past ranges that can still move (BILL-07b AC3).** The figures of a past range are stable except in three documented cases, each of which settles once processing catches up: (1) failed payments count the CURRENT status of attempts created in the range, and the ledger allows `FAILED -> SUCCESS` (a late verified success), so such an attempt leaves `failed` of its range and its money enters `gross` of the range of its `paidAt`; (2) a trial's exit row, and so its place in `trialsEnded` / `converted`, is written when the subscription leaves `TRIALING`, which can be after `to` (the billing round has not run yet); (3) a history row is dated at its event instant, and some events are applied after that instant (a price change applied at the renewal instant, `renewalAt`), so the row can land in a range that was already reported.

## 15. Scheduled jobs (S8, M9)

All billing jobs are MASTER-level (`TenantScope.PLATFORM`): they never iterate tenant schemas, never inherit or leave a `TenantContext` (cleared in `finally`), never call `EntitlementService` or any plan-gated service (a call outside HTTP is treated as a write and would be refused), run on their own `SmartLifecycle` thread so a failing round never stops the scheduler (precedent `OutboxDrainScheduler`, `CustomDomainReverifyScheduler`), use bounded batches, one transaction per subscription with `SELECT ... FOR UPDATE SKIP LOCKED` on the subscription row, and take a two-key advisory leader lock (`pg_advisory_xact_lock(int4, int4)`, namespaces defined in one place, BILL-01c) so a second instance is safe. Every round is metered (`app.billing.job.lag|failures`).

| Job | Interval | Does |
|---|---|---|
| billing round | `billingRunIntervalSeconds` | trial conversion charges (7.2), renewals (the scheduled change is applied first, 7.7), price change application (6.4), retries (8.4), grace expiry (E7), cancellation effect at period end (E11), term end (E12), complimentary end (E17), `NO_CARD` entry (E20), card-verification refunds still owed |
| reminder scheduling | same round | creates the outbox rows of the reminder kinds at their instants (section 16); unsent reminders of an edited setting or trial end are rescheduled or cancelled |
| webhook event worker | continuous | processes `billing_webhook_events` (12.6) |
| reconciliation | `reconcileIntervalMinutes`, nightly full | section 13 |
| outbox drain | seconds | sends `billing_outbox` mail through `MailTransport` (16.1) |
| authorization cleanup | same round | deactivates at Paystack and erases the encrypted code of `REPLACED` authorizations, of ended subscriptions after `cardTokenRetentionDaysAfterEnd` days and of purged tenants; retries failed deactivations with backoff (9.5.1) |
| document issuing | in the transaction of the payment | not a job: section 10 |

Order inside one round: retries before grace expiry (an attempt clamped to `graceEndsAt` runs first); a pending payment is resolved by `verify` before any new attempt for the same subscription; the scheduled plan change is applied before the renewal charge.

## 16. Notifications (FR-21, 2.8; BILL-02, BILL-03, BILL-04, BILL-05)

### 16.1 Mechanism and rules

Billing data is MASTER data, so billing notifications do not use the tenant outbox, the tenant `Notification` rows or the `EmailService` payment methods (M4). They use a master `billing_outbox` (rows unique by `(kind, dedupe_key)`, retry with backoff, DONE purged after 14 days, FAILED kept), a `BillingMailService` on `MailTransport` (Thymeleaf templates, plain text and HTML), and its own drain scheduler. The **recipient is the tenant owner e-mail** (`tenants.owner_email`); the in-app side is the banner data of `GET /admin/billing/summary` (section 9.3), not a tenant-schema row.

- Sent after the commit of the change that caused them (the outbox row is written in the SAME transaction); restart-safe and delivered once (a kill between commit and send still delivers once).
- `emailEnabled[kind] = false` suppresses only the e-mail; banners are driven by state and are never switched off.
- An e-mail never contains card data, an authorization, a secret or a long-lived secret link; links go to `/admin/settings/billing` on the tenant host (host from the tenant record, never a request header). The address is never logged.
- **Templates escape everything** (Thymeleaf `th:text` only, never `th:utext`, in plain-text and HTML templates): `shopName`, owner name and every other variable are member-controlled. Subjects are built from the template with CR and LF (and every other control character) stripped from variables, so a variable can never inject a header.
- A reminder for an instant that is already past when it would be scheduled is skipped (never sent early or late); a charge reminder (`TRIAL_REMINDER`, `TRIAL_ENDS_TODAY`, `RENEWAL_REMINDER`) is not sent while `cancelAtPeriodEnd` is set or the subscription is complimentary. Changing a reminder setting affects only reminders not yet sent; an edited trial end reschedules and cancels the pending reminders.
- Template variables are an allow-list: `shopName`, `planName`, `interval`, `amount` (from pesewas, formatted by the template), `dueDate`, `trialEndsAt`, `daysLeft`, `graceEndsAt`, `nextRetryAt`, `cardBrand`, `cardLast4`, `cardExpiry`, `invoiceNumber`, `documentType`, `effectiveAt`, `oldAmount`, `newAmount`, `billingUrl`.

### 16.2 Catalogue

`E` = e-mail (switchable by `emailEnabled`), `B` = in-app banner kind (9.3). Timing is the setting that controls it; "event" = immediately after the commit.

| `kind` | Sent when | Channels | Timing | Variables | Dedupe key |
|---|---|---|---|---|---|
| `TRIAL_REMINDER` | N days before `trialEndsAt` (asks to add a card when none, `MANUAL`) | E, B `TRIAL_ENDING` / `TRIAL_NO_CARD` | `trialReminderDaysBefore` | shopName, planName, trialEndsAt, daysLeft, amount, cardLast4 | `trial-reminder:{tenantId}:{trialEndsAtEpoch}:{N}` |
| `TRIAL_ENDS_TODAY` | the UTC day the trial ends | E, B | at 00:00 UTC of that day | shopName, trialEndsAt, amount | `trial-ends-today:{tenantId}:{trialEndsAtEpoch}` |
| `TRIAL_ENDED` | the trial ended WITHOUT a charge (cancelled, or no card) | E, B `ACCESS_RESTRICTED` | event (E11, E20) | shopName, trialEndsAt | `trial-ended:{tenantId}:{trialEndsAtEpoch}` |
| `PAYMENT_SUCCEEDED` | a charge became `SUCCESS` | E | event | shopName, planName, amount, invoiceNumber | `payment-succeeded:{paymentId}` |
| `PAYMENT_FAILED` (variant `underReview`) | a payment was FLAGGED, immediately, once (`payment-under-review:{paymentId}`): "your payment is under review, no action needed, contact support"; variables shopName, amount, billingUrl, underReview; no reason, no provider data | E, B `PAYMENT_UNDER_REVIEW` | event | shopName, amount, billingUrl, underReview | `payment-under-review:{paymentId}` |
| `PAYMENT_FAILED` | the first attempt of a charge failed (states the grace end and the next retry date) | E, B `PAYMENT_FAILED_GRACE` | event (E5) | shopName, amount, graceEndsAt, nextRetryAt, cardLast4 | `payment-failed:{paymentId}` |
| `RETRY_SCHEDULED` | a later attempt failed and another is scheduled | E | event (E6) | amount, nextRetryAt, graceEndsAt | `retry-scheduled:{paymentId}` |
| `GRACE_STARTED` | grace began without a failed charge (`NO_CARD`) | E, B | event (E17 / E20) | shopName, graceEndsAt | `grace-started:{tenantId}:{graceStartedAtEpoch}` |
| `GRACE_REMINDER` | N days after the first failure, while unpaid | E, B | `graceReminderOffsetsDays` | amount, graceEndsAt, nextRetryAt | `grace-reminder:{tenantId}:{graceStartedAtEpoch}:{N}` |
| `GRACE_ENDING` | N days before grace ends | E, B | `graceEndingReminderDaysBefore` | amount, graceEndsAt | `grace-ending:{tenantId}:{graceStartedAtEpoch}:{N}` |
| `ACCESS_RESTRICTED` | access became `READ_ONLY` (grace over, manual restriction) | E, B `ACCESS_RESTRICTED` | event (E7, E15) | shopName, amount, billingUrl | `access-restricted:{tenantId}:{graceStartedAtEpoch\|auditId}` |
| `ACCESS_RESTORED` | access returned to `FULL` after being `GRACE` / `READ_ONLY` | E | event (E8) | shopName, planName | `access-restored:{tenantId}:{paymentId}` |
| `RENEWAL_REMINDER` | N days before the next charge | E | `renewalReminderDaysBefore` | planName, amount, dueDate, cardLast4 | `renewal-reminder:{tenantId}:{periodEndEpoch}:{N}` |
| `UPGRADE_APPLIED` | an upgrade was charged and applied | E | event (E14) | planName, amount, invoiceNumber | `upgrade-applied:{paymentId}` |
| `DOWNGRADE_SCHEDULED` | a downgrade or interval change was recorded | E | event | planName, interval, effectiveAt | `downgrade-scheduled:{tenantId}:{changeSequence}` |
| `DOWNGRADE_APPLIED` | the pending change took effect at renewal | E | event (E14 at renewal) | planName, interval, amount | `downgrade-applied:{tenantId}:{changeSequence}` |
| `CANCELLATION_SCHEDULED` | non-renewal was scheduled | E, B | event (E9) | effectiveAt | `cancellation-scheduled:{tenantId}:{eventId}` |
| `CANCELLATION_REVERSED` | reactivated | E | event (E10) | planName | `cancellation-reversed:{tenantId}:{eventId}` |
| `SUBSCRIPTION_ENDED` | the subscription ended (E11 after a period, E12) | E, B | event | effectiveAt | `subscription-ended:{tenantId}:{endedAtEpoch}` |
| `INVOICE_AVAILABLE` | a document was issued (invoice, receipt or credit note, one mail each) | E, B | event | invoiceNumber, documentType, billingUrl, shopName | `invoice-available:{documentId}` |
| `REFUND_ISSUED` | a refund completed | E | event | amount, invoiceNumber | `refund-issued:{refundId}` |
| `PRICE_CHANGE_NOTICE` | a price change notice was created | E, B | at the plan save; applies `priceChangeNoticeDays` later | planName, oldAmount, newAmount, effectiveAt | `price-change:{tenantId}:{noticeId}` |
| `COMPLIMENTARY_STARTED` | a complimentary plan was granted | E | event (E16) | planName, effectiveAt (the end, if any) | `complimentary-started:{tenantId}:{eventId}` |
| `COMPLIMENTARY_ENDING` | N days before `until` | E, B | `renewalReminderDaysBefore` | planName, effectiveAt, cardLast4 | `complimentary-ending:{tenantId}:{untilEpoch}:{N}` |
| `COMPLIMENTARY_ENDED` | the complimentary term ended | E | event (E17) | planName | `complimentary-ended:{tenantId}:{untilEpoch}` |
| `CARD_EXPIRING` | the default card expires this or next month | E, B | at the first round of the month before expiry | cardBrand, cardLast4, cardExpiry | `card-expiring:{authorizationId}` |
| `CARD_UPDATED` | the default card was replaced | E | event | cardBrand, cardLast4 | `card-updated:{authorizationId}` |
| `FIRST_PAYMENT_REQUIRED` | PLAN-07a (replaces `TRIAL_NOT_GRANTED`): provisioning completed without a free trial (the plan has 0 trial days, or `oneTrialPerCard` withheld it, 5.7): "payment required to open your store"; nothing is charged until the member pays (7.13). Subject "Complete your payment to open your store". The body says why there is no trial (`reason`: the plan has no free trial, or a free trial was already used with this e-mail address or card). The receipt and `PAYMENT_SUCCEEDED` of the first payment use the existing path. A plan priced 0 sends nothing (PLAN-08d: a free plan without a trial is never locked, 7.13.1), and a store created without the card step sends nothing while it cannot be paid (PLAN-08c, awaiting activation: billing off or keys not verified); PLAN-08g: when it is created payable now (billing on, keys verified; e.g. the console's Approve of a signup whose card step expired) it is sent once with `reason` `NO_TRIAL_ON_PLAN`, key `first-payment-required:{tenantId}` (7.13.5). PLAN-08f: also when a platform admin moves a free store onto a paid plan and it can be paid now (7.13.7), `reason` `PLAN_CHANGED_TO_PAID`, subject "Your store moved to a paid plan: complete your payment to reopen it", the body says the store moved from a free plan to a paid plan, is locked until its first payment and its data is safe | E, B `FIRST_PAYMENT_REQUIRED` | event (E21; PLAN-08f: `PAID_PLAN_ASSIGNED`) | shopName, planName, amount, cardLast4, reason (`NO_TRIAL_ON_PLAN` \| `TRIAL_ALREADY_USED` \| `PLAN_CHANGED_TO_PAID`), billingUrl | `first-payment-required:{tenantId}`; PLAN-08f: `first-payment-required:{tenantId}:v{version}` (one per move) |

Admin-facing conditions (flagged payment, failed webhook event, open reconciliation finding, dispute, stuck round) are NOT e-mails: they are metrics, alerts and console rows (sections 12.8, 13).

## 17. Check order, never-gated list, errors, caching, audit

### 17.1 Check order on a billing endpoint

Checks run in this order; the first failure answers. It extends [plans.md](plans.md) section 14.4 **without step 5**: billing endpoints have no plan gate.

1. **Tenant resolution** (tenant routes only; the platform, onboarding and webhook routes have none): no tenant `400`, unknown `404`, **suspended `423`**.
2. **Authentication**: `401`.
3. **Authorization**: `403` (role matchers, `@PreAuthorize`; FRONT_DESK on a money route, non-SUPER_ADMIN on the platform).
4. **Body parsing and validation**: `400` (`Request body is missing or malformed.`, `Validation failed` + field map, `Idempotency-Key` presence and format, query parameter validation).
4a. **Second confirmation** of a large refund (`confirmAmountPesewas`, 7.10) is part of step 4 (`400` field error).
5. **Object-level lookup**: `404` for an id or slug that does not exist OR belongs to another tenant (identical body, S5).
6. **State, version and idempotency checks**: `409` (`SUBSCRIPTION_VERSION_CONFLICT`, `CHANGE_NOT_ALLOWED`, `ACTION_NOT_ALLOWED`, `PAYMENT_PENDING`, `IDEMPOTENCY_KEY_REUSED`, `BILLING_NOT_CONFIGURED`, ...). Throttling (`429`) is applied after authorization and before the body is processed.
7. **Provider and business outcome**: the charge, with `PAYMENT_FAILED` `409`, `202 PAYMENT_PENDING` for an unknown outcome, `503 PROVIDER_UNAVAILABLE` only when nothing was sent.

**Every 403 precedes every 409**: an unauthorized caller never learns the billing state. `402` is never produced by a billing endpoint.

### 17.2 Never gated, never blocked by read-only mode (M15)

The PLAN-02 allow-list scan test ([plans.md](plans.md) section 18 item 10) gets these additions: every controller under `/api/v1/admin/billing/**`, `/api/v1/platform/billing/**` and `/api/v1/dev/billing/**`, the card-setup endpoints `/api/v1/platform/onboarding/card/**`, and the billing webhook. They never call `EntitlementService.requireRoute` / `requireWrite` / `requireLimitSlot`; a billing endpoint answers `200` while the tenant is `READ_ONLY` (a test per endpoint family: the member has to be able to pay and cancel while restricted). The PLAN-07a lock (7.13.2) exempts all of `/api/v1/admin/billing/**` for the same reason: a locked store can always pay. Background billing code (section 15) never calls a gated service; BILL-01c classifies every existing background caller (`@NotPlanGated(reason)` / `@PlanGatedBackground`) and a test fails on an unclassified caller.
Authorization: [authorization-matrix.md](authorization-matrix.md#3c-subscription-billing-bill-00-contract).

### 17.3 Error catalogue

All bodies are the envelope; `ApiCodeException` shape `{"description", "data": {"code", ...}}`. Existing codes (`IDEMPOTENCY_KEY_*`, the `423`, `401`, `403`, `404`, `429`, `400` shapes) keep their documented behaviour ([errors.md](errors.md), [walk-in.md](walk-in.md)). Full list also in [errors.md](errors.md#subscription-billing-bill-00).

| HTTP | `data.code` | Extra `data` keys | When |
|---|---|---|---|
| 400 | none (field map) | `<field>: <message>` | validation of a body or query; settings rules; reports ranges |
| 400 | `CARD_AUTH_FAILED` | `retryAllowed`, `reason` | card authorization rejected (5.4, 9.5) |
| 400 | `PREVIEW_TOKEN_INVALID` | | change token missing, tampered, expired, foreign |
| 400 | `IDEMPOTENCY_KEY_REQUIRED` / `IDEMPOTENCY_KEY_INVALID` | | header missing / malformed on a money POST |
| 401 | none | | webhook: invalid signature; every route: not authenticated |
| 402 | `FIRST_PAYMENT_REQUIRED` | | PLAN-07a (7.13.2): a member of staff of a store `AWAITING_PAYMENT` (access `LOCKED`) called a tenant route other than billing, `GET /admin/subscription`, `/auth/**` and the public storefront reads, in every billing mode (PLAN-08c). Checked after `401` and the URL role rules, before the controller (so before method-level `403`, plan gating and validation). Description "Complete your first payment to open your store." |
| 404 | none | | not found, another tenant's id, expired card setup token, unknown environment |
| 409 | `BILLING_NOT_CONFIGURED` | | billing disabled or no verified credentials for an action that needs Paystack |
| 409 | `CARD_REQUIRED` | | an action needs a card on file |
| 409 | `PAYMENT_PENDING` | `paymentId?`, `reason?` | a charge is already in flight for the subscription; `reason PAYMENT_UNDER_REVIEW` when that payment is FLAGGED (a verified mismatch): it is never retried, re-sent or re-verified, the platform resolves it in the console (11.10), so a client must not poll for it and the member has nothing to do: the wording is "your payment is under review, no further action needed, contact support". PLAN-08f: also the answer of `PUT /api/v1/platform/tenants/{slug}/plan` when a free store would be moved onto a paid plan while the member has a charge in flight (7.13.7; nothing written) |
| 409 | `PAYMENT_NOT_RELEASABLE` | `reason` | release of a payment that is not releasable (11.10): `NOT_IN_FLIGHT`, `CARD_VERIFY`, `TOO_RECENT` |
| 409 | `PAYMENT_FAILED` | `payment` | a plan-change or subscribe charge was declined (no state change), or a first payment of a locked store (7.13: `paymentStatus FAILED`, still locked) |
| 409 | `CHANGE_NOT_ALLOWED` | `reason` | `NOT_ACTIVE`, `PAYMENT_OVERDUE`, `ENDED`, `COMPLIMENTARY`, `MANUAL_MODE`, `PLAN_NOT_PURCHASABLE`, `UPGRADE_WITH_INTERVAL_CHANGE`, `TRIAL_ENDED`, `NOTHING_DUE` |
| 409 | `PENDING_CHANGE_CONFLICT` | | concurrent write on the one-pending-change slot |
| 409 | `PRICE_CHANGED` | `reason`, `newPricePesewas?`, `chargeNowPesewas?` | the preview is stale (price or plan) |
| 409 | `USE_SUBSCRIBE` | | reactivate after the subscription ended |
| 409 | `ALREADY_SUBSCRIBED` | | subscribe while a live subscription exists |
| 409 | `REFUND_EXCEEDS_REMAINING` | `remainingPesewas` | refund above the refundable remaining |
| 409 | `REFUND_NOT_ALLOWED` | `reason` | `PAYMENT_NOT_SUCCESSFUL`, `CARD_VERIFY`, `WINDOW_EXPIRED`, `WRONG_ENVIRONMENT`, `NOTHING_REFUNDABLE` |
| 409 | `SUBSCRIPTION_VERSION_CONFLICT` | `expectedVersion`, `currentVersion` | stale subscription `version` / preview token version |
| 409 | `BILLING_SETTINGS_VERSION_CONFLICT` | `expectedVersion`, `currentVersion` | stale settings `version` |
| 409 | `CREDENTIALS_VERSION_CONFLICT` | `expectedVersion`, `currentVersion` | stale credential `version` where a client sends one |
| 409 | `BILLING_MANAGED` | | PLAN-01 status bridge on a `PAYSTACK` tenant ([plans.md](plans.md) section 11) |
| 409 | `CREDENTIALS_NOT_CONFIGURED` | | `verify` for an environment without keys |
| 409 | `ACTION_NOT_ALLOWED` | `action`, `lifecycleStatus`, `accessState` | admin action illegal for the state |
| 409 | `NOT_COMPLIMENTARY` | | end of a complimentary plan that is not one |
| 409 | `IDEMPOTENCY_KEY_REUSED` | | same key, different request |
| 409 | `RECONCILIATION_IN_PROGRESS` | | manual reconciliation run while one is running |
| 409 | `FINDING_ALREADY_RESOLVED` | | resolve a resolved finding |
| 409 | `WEBHOOK_EVENT_NOT_RETRYABLE` | | retry of an event that is not `FAILED` |
| 409 | `DEV_BILLING_REFUSED` | | the dev-only billing clock move or billing run (19.2) while LIVE Paystack credentials are stored |
| 413 | none | | webhook body > 64 KiB |
| 423 | none | | suspended tenant (tenant resolution, all tenant routes) |
| 429 | none | | throttle (`Retry-After`) |
| 503 | `PROVIDER_UNAVAILABLE` | | Paystack unreachable / circuit open BEFORE anything was sent; a returned checkout URL not on `checkout.paystack.com` |
| 503 | `CARD_SETUP_PAUSED` | | public card step stopped platform-wide (5.8) |
| 503 | `REPORT_TIMEOUT` | | a billing report ran past its statement timeout (14.5, BILL-07b) |

Provider text is never returned: `failureCode` values are the fixed enum `DECLINED`, `INSUFFICIENT_FUNDS`, `CARD_EXPIRED`, `AUTHORIZATION_REVOKED`, `PROVIDER_ERROR`, `VERIFICATION_MISMATCH`, `UNKNOWN` (Paystack responses are summarised, never logged or forwarded, `PaystackErrorSummary` pattern).

### 17.4 Caching (S7; extends [plans.md](plans.md) section 15.1)

The entitlement cache value gains `accessState` and `billingManaged` (BILL-01c). Every event of 3.2 that changes the subscription status, the access state, the plan or the lock evicts through the generation-guarded cache AFTER COMMIT (`TenantSubscriptionChangedEvent`), so the next tenant request sees it; a failed eviction of a change that REVOKES access (restriction, cancellation, downgrade, refund-driven cancel) is retried with backoff and, if still failing, a metric and an ERROR fire and the tenant key is written with a very short TTL marker. A reader that loaded the old state cannot write it back after the eviction (per-key generation compare-and-set). A Redis failure reads the database and never grants by default; `readOnly` is never cached. The PLAN-07a lock (7.13.2) reads `accessState` through this cache: E21 is written in the provisioning transaction (no staff session exists before it), and E24 evicts after commit, so the store opens on the next request.

### 17.5 Audit (FR-26, BR-10, S6)

`billing_audit_log` is append-only (a trigger refuses `UPDATE` and `DELETE`, a test proves it through JDBC) and every row is written in the SAME transaction as the change. Shape `BillingAuditRow`: `occurredAt`, `actorType` (`SYSTEM`, `WEBHOOK`, `MEMBER`, `PLATFORM_ADMIN`), `actorId` and `actorEmail` (the ADMIN user or the platform admin; null for `SYSTEM` / `WEBHOOK`), `tenantId` (immutable id) and `tenantSlug`, `action`, `reference` (the Paystack reference when there is one), `reason` (the free text of an admin action), `before` / `after` (JSON objects of the changed fields only).
**`before` / `after` never contain a secret, an authorization code, a card number, a webhook body or a provider message.** `action` is a fixed upper-case code, at least: `SUBSCRIPTION_CREATED`, `PLAN_CHANGED_TO_PAID` (PLAN-08f, 7.13.7), `TRIAL_CHARGE_SUCCEEDED`, `PAYMENT_ATTEMPTED`, `PAYMENT_SUCCEEDED`, `PAYMENT_FAILED`, `PAYMENT_FLAGGED`, `RETRY_SCHEDULED`, `GRACE_STARTED`, `ACCESS_RESTRICTED`, `ACCESS_RESTORED`, `PLAN_UPGRADED`, `DOWNGRADE_SCHEDULED`, `PLAN_CHANGE_APPLIED`, `PENDING_CHANGE_CLEARED`, `CANCELLATION_REQUESTED`, `CANCELLATION_REVERSED`, `SUBSCRIPTION_ENDED`, `RESUBSCRIBED`, `CARD_AUTHORIZED`, `CARD_REPLACED`, `REFUND_REQUESTED`, `REFUND_COMPLETED`, `REFUND_FAILED`, `COMPLIMENTARY_GRANTED`, `COMPLIMENTARY_ENDED`, `TRIAL_EXTENDED`, `ADMIN_ACTIVATED`, `ADMIN_RESTRICTED`, `ADMIN_RESTORED`, `ADMIN_PLAN_CHANGED`, `PRICE_CHANGE_NOTICED`, `PRICE_CHANGE_APPLIED`, `RECONCILIATION_FINDING_RAISED`, `RECONCILIATION_FINDING_RESOLVED`, `WEBHOOK_EVENT_RETRIED`, `SETTINGS_CHANGED` (a reference to the settings audit row), `CREDENTIALS_CHANGED`, `CREDENTIALS_VERIFIED`, `CARD_DEACTIVATED`, `CARD_DEACTIVATION_FAILED`, `TRIAL_WITHHELD`, `BILLING_PAUSED`, `BILLING_RESUMED`, `CARD_SETUP_PAUSED`, `PERSONAL_DATA_REDACTED`, `REFUND_MISMATCH`, and from BILL-06 `PAYMENT_RELEASED`, `ADMIN_PAYMENT_RETRY`, `ADMIN_PLAN_CHANGE_PENDING`, and from BILL-06b `REFUND_UNCONFIRMED`. The V6 tenant audit `action` CHECK is extended only if the tenant audit is also written. Ledger rows (`billing_payments`, `billing_adjustments`, documents) keep a snapshot of the tenant name and owner e-mail and are never deleted by a tenant purge.

## 18. Rate limits (S10)

Token buckets in the style of [onboarding.md](onboarding.md) section 7 (per JVM instance; burst = capacity); a throttled request is `429` with `Retry-After`. Defaults (properties `billing.rate.<name>.capacity` / `.period-seconds`):

| Limiter | Key | Capacity | Period |
|---|---|---|---|
| `card-init-ip` (public) | client IP | 10 | 600 s |
| `card-init-token` (public) | the setup token | 5 | 600 s |
| `card-verify-ip` (public) | client IP | 20 | 600 s |
| `card-email-day` (public, section 5.8) | owner e-mail | `cardAttemptsPerEmailPerDay` | 86400 s |
| `admin-card-init` | tenant | 5 | 600 s |
| `admin-card-verify` | tenant | 10 | 600 s |
| `admin-change-preview` | tenant | 30 | 600 s |
| `admin-change` (and `subscribe`) | tenant | 6 | 600 s |
| `admin-retry` | tenant | 3 | 600 s (and at least 60 s between attempts) |
| `admin-cancel` | tenant | 10 | 600 s |
| `admin-document-resend` | tenant | 5 | 3600 s |
| `platform-refund` | platform admin | 10 | 600 s |
| `platform-action` (manual actions, complimentary) | platform admin | 30 | 600 s |
| `platform-verify-credentials` | platform admin | 5 | 600 s |
| `platform-reconcile-run` | platform admin | 2 | 600 s |

The webhook is not rate limited (the provider retries by design); its protection is the signature, the size cap and the invalid-signature counter.

## 19. Test support: the fake Paystack and the dev billing clock (S4, S8; BILL-01, BILL-RS)

No real Paystack keys exist yet (O19): everything is built and tested against a **FAKE Paystack** and a human smoke test with real test keys is the release gate.

### 19.1 The fake (BILL-01; JVM-embedded for JUnit and a standalone process for the frontend real-stack e2e)

It is reached by pointing the per-environment base URL (`paystack.url`) at it. **It must never be able to run in production (Security M2):** the fake's classes live in test sources or a separate artifact and are NOT in the production jar (a build check lists the jar contents and fails when a fake class is present); outside the `dev` and `test` profiles the application REFUSES TO START unless every environment's Paystack base URL is exactly `https://api.paystack.co`; the server also checks that every `authorization_url` returned by `initialize` is on `https://checkout.paystack.com/` before it hands the URL out (5.3, 9.5). It implements: `transaction/initialize`, `transaction/verify/{reference}`, `transaction/charge_authorization`, `refund`, `transaction` (list, for reconciliation), `customer`; a **hosted fake checkout** page that completes or declines and redirects to the callback URL; scripted outcomes; a webhook emitter; and a request recorder. Response shapes are copied from the Paystack documentation fixtures and the fake's own tests prove it behaves like them.

| Scripted outcome | How it is selected | What the fake does |
|---|---|---|
| success | default card | charges, `verify` says success with the right amount and currency |
| insufficient funds | authorization minted by the "insufficient funds" fake card | `charge_authorization` answers a failed transaction |
| declined | "declined" card | failed transaction |
| timeout | "timeout" card | processes the charge, then does not answer in time (exercises `UNKNOWN_OUTCOME`, no double charge) |
| 5xx | "server error" card | HTTP 500 / 502, exercises the circuit breaker |
| verify mismatch | "wrong amount" / "wrong currency" card | `verify` reports another amount or currency than charged |
| non-reusable | "non-reusable" card | the hosted checkout yields `reusable: false` |
| delayed confirmation | "delayed" card | `pending` for N seconds, then a webhook |

Magic values are the cards chosen on the fake checkout page (the fake mints authorization codes that remember their scenario) plus a control endpoint to script the next outcomes of a reference prefix. **Webhook emitter**: fires events with a REAL HMAC-SHA512 of the exact body using the fake secret configured for the environment, with controls for duplicates, delay, reordering, drops and wrong signatures. **Recorder**: records every request (method, path, reference, amount) so tests assert idempotency: the same reference twice is ONE charge. Test credentials of the fake are documentation values, never real keys.

### 19.2 Time: the injectable `Clock` and `DevBillingController`

Tests inject a controllable `Clock`. For the real-stack e2e a dev-profile-only `DevBillingController` (precedent `DevTenantController`, enabled by `tenant.dev-endpoints.enabled`, `/api/v1/dev/**` is `denyAll` otherwise) exposes (it moves ONLY a billing-specific `Clock` wrapper used by the billing code; the global `Clock` bean that JWT expiry, OTP and rate limits use is never touched, even in dev): `GET /api/v1/dev/billing/clock` (`now`, the offset, `frozen`), `POST /api/v1/dev/billing/clock/advance` (`{seconds}` or `{to}` or `{reset: true}`) and `POST /api/v1/dev/billing/run` (one billing round, synchronously, with the counts of what it did). The controller bean exists ONLY when the `dev` or `test` profile is active, `prod` is not (prod wins when it is active together with dev or test) and `tenant.dev-endpoints.enabled=true`; an UNSET profile, `staging` or `prod` never has it, even with the flag on (Security Low 2). The clock moves and the run are refused with `409 DEV_BILLING_REFUSED` while LIVE credentials are stored, and the application refuses to start in a dev or test profile while LIVE credentials are stored. A test asserts the bean's absence for every one of those profile combinations and that the routes are `denyAll` without the property.

<!-- example: dev-clock response DevClockEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "now": "2026-12-11T09:29:00Z",
    "offsetSeconds": 1209540,
    "frozen": false
  }
}
```

<!-- example: dev-clock-advance-seconds valid DevClockAdvanceRequest -->
```json
{
  "seconds": 86400
}
```

<!-- example: dev-clock-advance-to valid DevClockAdvanceRequest -->
```json
{
  "to": "2026-12-11T09:30:00Z"
}
```

<!-- example: dev-clock-reset valid DevClockAdvanceRequest -->
```json
{
  "reset": true
}
```

<!-- example: dev-clock-advance-zero invalid DevClockAdvanceRequest 400 -->
```json
{
  "seconds": 0
}
```

<!-- example: dev-billing-run-result response DevBillingRunEnvelope 200 -->
```json
{
  "description": null,
  "data": {
    "now": "2026-12-11T09:30:00Z",
    "trialCharges": 1,
    "renewals": 0,
    "retries": 0,
    "graceExpiries": 0,
    "reminders": 2,
    "reconciled": 0
  }
}
```

### 19.3 Layers every backend ticket uses (wave testing strategy)

Unit (state machine, proration and rounding, schedule maths), repository and migration tests on a real Postgres (Testcontainers as the suite does), integration with the fake, cross-tenant tests (tenant A can never see or change tenant B's billing, authorization codes or invoices), an authorization matrix per endpoint (anonymous `401`, tenant roles per the matrix, FRONT_DESK `403`, non-SUPER_ADMIN platform `403`), concurrency tests (two webhooks, a retry and a user action on one subscription: exactly one charge and one invoice), contract tests that parse every example of this document, mutants per behaviour, and the FULL 4-batch suite through `run.sh` at the final head.

## 20. Pending owner decisions and decisions made by this contract

### 20.1 O2: recurring charges are CARD ONLY (FINAL, owner answer 2026-11-28)

Recurring plan fees are charged automatically to a reusable CARD authorization only; there is no automatic mobile-money or bank charging (Paystack `charge_authorization` works for reusable card authorizations, M17). `allowedChannels` and `recurringChannels` default to `["card"]` and the card step accepts only a reusable `card` authorization (`CARD_AUTH_FAILED` reason `NOT_CARD` otherwise). A **pay-each-period payment-link flow for card-less shops is explicitly a LATER addition and OUT OF SCOPE**. The state model already accommodates it without change to sections 3 and 8: a payment row with a reference in `PENDING` models "awaiting the member", and grace, reminders, read-only and restore would stay as they are; the later addition would add a new `billingMode` value and a pay-link URL on the pending payment and in `nextBilling` (an additive contract revision). If Paystack later offers reusable mobile-money authorizations, adding `mobile_money` to both channel settings is a settings change.

### 20.2 O18: PDF library (FINAL: YES, owner answer 2026-11-28)

A PDF library is added: **Apache PDFBox 3.0.x** (picked by BILL-05; Apache-2.0, an Apache Software Foundation project with regular releases, no network access in the creation path, no JavaScript or form engine involved when only creating documents, programmatic layout, no HTML-to-PDF renderer that fetches URLs; OpenPDF is LGPL/MPL, a fork of iText 4 with a smaller community). Memory: an in-memory stream cache (no temp files), at most 4 renders at once, a document is a few KB plus the font subsets (about 25 KB). The PDF endpoints, headers and behaviour of 10.4 are final: rendered on demand from the immutable invoice row, nothing stored, deterministic. `attachPdfToEmail` stays a setting, default `false`.

### 20.3 Decisions made by this contract (the board or the PO brief was silent or ambiguous; change here first)

1. `cardRequired`, `phase` and the token keys are ABSENT (not `false`) when the card step does not apply, so every existing onboarding example stays valid (5.1). The token is returned only by `verify`, never by `status`.
2. Status stays `PROVISIONING` while the card is due (with `phase AWAITING_CARD`), so an old wizard that ignores `phase` keeps polling instead of showing the OTP step again (5.2).
3. References use hyphens only (Paystack's reference alphabet); `sub-card-<t|l>-...` replaces the board's `sub_card_<random>` (section 1).
4. Classification: price rank by the catalog `monthlyPricePesewas`; equal price is a downgrade (deferred, never charged); an upgrade combined with an interval change is refused (two steps) (6.3).
5. The amount shown by the preview is the amount charged (the token fixes `changeAt` and the amount); a change at the last second that rounds to 0 applies at once without a charge (6.3).
6. A price change of a plan creates a notice for every affected subscription, including price DECREASES (uniform rule, D3); a second edit replaces the notice and restarts the clock (6.4).
7. `EXPIRED` is produced only by a fixed-term admin `ACTIVATE` with `until`; every ended-by-cancellation subscription is `CANCELED`. Both map to `tenants.subscription_status = CANCELED` (3, 3.4).
8. A refund with `cancelSubscription: true` schedules non-renewal; it does not end access (7.10). `RESTRICT` sets a `manualRestriction` that payments do not lift (7.11).
9. **OWNER DECISION 2026-11-28 (Option A; Security L1; decision 20.6).** A Paystack `401` / `403` with our own key is a platform fault: the environment becomes `FAILED`, billing jobs skip it, no member is charged a failure or put in grace; the same applies while `billingEnabled` is off but billing-managed subscriptions exist. Under this default those tenants keep FULL access with **no ceiling**; the alternative is a configurable ceiling (20.6). The mitigation is required either way: `BillingSettingsView.health` (`paused`, `reason`, `since`, `affectedSubscriptions`), a persistent SUPER_ADMIN console banner, an alert on entry and an audit row on entering and leaving (`BILLING_PAUSED`, `BILLING_RESUMED`) (4.4, 21 item 20).
10. Settings added to the board list so that D2, O2, O18 and O29 are real settings: `graceEndingReminderDaysBefore`, `recurringChannels`, `webhookIpAllowlist`, `attachPdfToEmail`, `emailEnabled` (one flag per notification kind).
11. Retries clamp to `graceEndsAt`; with `graceDays = 0` access is restricted at the first failure and no retries run (4.1, 8.2).
12. `callback-verify` is a `GET` with a server-side effect (the board's contract); it is made safe by the custom token header and by idempotent replay of the same reference for 15 minutes (5.4).
13. `DELETE .../complimentary` carries a JSON body (reason and `expectedVersion`) (11.4).
14. `MANUAL` mode tenants subscribe through `POST /subscribe` after adding a card (7.5, 7.12).
15. Verification holds (`CARD_VERIFY`) are not listed in the member billing history and cannot be refunded by an admin (the system refunds them) (9.7, 7.10).
16. Card tokens are erased: on replace, `cardTokenRetentionDaysAfterEnd` (default 7) after the subscription ends and on tenant purge (9.5.1; PO decision on Security M1).
17. `oneTrialPerCard` (default true): a repeat card or owner e-mail gets no free trial, charged at provisioning (5.7; PO decision on Security M4).
18. Webhook: an unconfigured environment answers the same `401` as a bad signature (Security L2); refund events and reconciliation fetch and match the refund (12.5, Security M3).
19. Card-step velocity limits, a platform-wide stop threshold, `Idempotency-Key` on every money admin action and a second confirmation for large refunds are settings-driven (5.8, 7.10, 7.11; Security L3, L4).
20. Erasure of personal data is a render-time redaction overlay, the stored rows never change (10.6); this is the default answer to O20.
21. **BILL-04 (failure handling).** A failed attempt a member starts AFTER the grace ended leaves the access `READ_ONLY` and the payment `FAILED` (E6 applies to every `PAST_DUE` state; only a `GRACE` subscription gets `RETRYING`); a released charge (21 item 23) enters the failure policy of its kind (a trial conversion or renewal: E5, a retry: E6, an upgrade: the marker only, a new-subscription charge: nothing), see `UnreceivedChargeRelease`.
22. **BILL-04 (non-retryable declines).** The verified transaction does not carry Paystack's gateway response, so a decline such as an expired or revoked card is not distinguished from any other decline: the remaining retries run (each fails fast) and the dunning mail asks for a new card. Detecting `AUTHORIZATION_REVOKED` / `CARD_EXPIRED` is a follow-up that needs the gateway response summarised by the client.
23. **BILL-04 (no card at a renewal).** A billed subscription found without a usable authorization at its renewal enters the failure policy with no attempt (E5, no schedule, `PAYMENT_FAILED` mail) instead of being skipped silently; a card added during the grace is charged once (8.6).
25. **BILL-06 (`PAYMENT_UNDER_REVIEW`).** The 409 for a flagged first charge is the existing code `PAYMENT_PENDING` with the extra key `reason: PAYMENT_UNDER_REVIEW` (an old client that only knows `PAYMENT_PENDING` keeps working; a new one stops polling). OWNER DECISION 2026-11-30 (Option A): there is no automatic refund-then-retry and no member-triggered release; the member side is humane, not actionable: the member gets an immediate in-app banner `PAYMENT_UNDER_REVIEW` and one e-mail (the `PAYMENT_FAILED` variant `underReview`, once per flagged payment) saying the payment is under review, no action is needed, contact support; the console release stays the ops tool and a refund that is slow or unknown stays blocked with that path. 26. **BILL-06 (release).** The audited console `release` of a payment held in flight is `POST /payments/{id}/release` (11.10), with `RELEASE_PAYMENT` in `allowedActions`; it makes no provider call, a flagged payment stays flagged and no longer blocks the member once released. 27. **BILL-06 (REACTIVATE).** E10 names the admin as a raiser, so the admin action `REACTIVATE` (the reverse of `CANCEL_AT_PERIOD_END`) is added to 7.11. 28. **BILL-06 (complimentary).** `allowedActions` of a complimentary subscription is `GRANT_COMPLIMENTARY`, `END_COMPLIMENTARY`; the granted plan and its price lock stay at the end; the end with a card is a renewal due at the end instant, the end without a card makes the end instant the billed point of the `NO_CARD` grace (7.9, 8.7). 29. **BILL-06 (manual term).** A fixed `ACTIVATE` term is stored as `next_billing_at` of a `MANUAL` subscription and ended by the billing round (E12). 30. **BILL-06 (timeline).** The console timeline reads the insert-only table `billing_subscription_transitions` (both full states and the event code, written with every transition). 31. **BILL-06 (refund answers).** A refund Paystack refuses or fails answers `200` with `refund.status FAILED`; `cancelSubscription` is applied with the request (7.10, 11.6), except on a FLAGGED payment that is not `SUCCESS`, where it is a `400` on the field (BILL-07c, PO decision 2026-12-01). 32. **BILL-06 (idempotency scope).** The replay store of the console is the member store with the scope `(platform admin, endpoint)`; an answer that is an error is not stored (the key is freed).
24. **BILL-04 (alerts).** An in-flight payment that blocks a renewal raises a `STATUS_MISMATCH` finding with the key `in-flight-blocks-renewal` (once per blocking payment) and the metric `app.billing.renewal.blocked`.
26. **PLAN-07a (optional trial, pay first; owner decision 2026-12-02).** (a) A new lifecycle `AWAITING_PAYMENT` and access `LOCKED` instead of reusing `PAST_DUE` / `READ_ONLY`: no grace, dunning, retry, report or job rule applies to a store that never paid, and the lock is stronger than read-only (owner: "no admin access except a Complete your payment screen"). The legacy projection maps it to `PAST_DUE` (3.4). (b) The lock is enforced by one server-side check before every tenant controller, not by `readOnly`. PLAN-08c (owner decision 2026-12-02, "go with the locked approach"): the lock is enforced in every billing mode (billing off, no card step, a platform fault); `actions.lockReason` tells the lock screen whether the member can pay (`PAYMENT_REQUIRED`), must wait for activation (`ACTIVATION_REQUIRED`) or must retry later (`PAYMENTS_UNAVAILABLE`); a store that already paid keeps full access during a platform fault (20.6). (c) `402` (payment required) with ONE code `FIRST_PAYMENT_REQUIRED`; the lock is checked before method-level `@PreAuthorize`, so a locked FRONT_DESK gets `402` where an unlocked one would get `403`. (d) The first payment reuses the new-subscription charge (`sb` reference, purpose `RENEWAL`, 7.5), so the ledger, verify, webhook, reconciliation, release and receipt paths are unchanged; its period starts at the payment instant (a charge resolved late by the webhook keeps the instant of the attempt, as `subscribe` does). (e) The same name `FIRST_PAYMENT_REQUIRED` is the error code, the banner and the e-mail kind. (f) A plan priced 0 without a trial opens at once (nothing to pay). (g) PLAN-08c: without the card step (billing off, keys not verified, card not required, a store created by the platform admin), a plan with 0 trial days and a price above 0 creates the store `AWAITING_PAYMENT` / `LOCKED` as a `MANUAL` row (E21 without an environment, `lockReason` `ACTIVATION_REQUIRED`), never the read-only manual store of the pre-billing rule; the platform admin opens it with `ACTIVATE` or `GRANT_COMPLIMENTARY`. (h) PLAN-08d (owner decision 2026-12-02): a free plan (price 0) without a trial has no card step and opens `ACTIVE` at provisioning in every billing mode: a `MANUAL` `ACTIVE` / `FULL` row with no trial, period or billing date, so no job selects it, nothing is charged and no e-mail is sent (7.13.1). A `MANUAL` row was chosen over the former `PAYSTACK` E21 + E24 so that the renewal job never picks it up and no card is asked for; a free plan with a trial is unchanged. (i) PLAN-08d (review D-L1): before provisioning the plan bridge records the plan only (no subscription row), so provisioning applies these rules to the new plan in both billing modes; `subscriptionStatus` is refused then (`400 SUBSCRIPTION_NOT_STARTED`, plans.md 11). (j) PLAN-08f (owner decision 2026-12-03): a free store moved onto a paid plan by the platform admin is locked until its first payment (7.13.7) with its own event `PAID_PLAN_ASSIGNED` outside the E-table (so the table and its digest are unchanged), the price locked at the move, `lockReason` by billing mode as for a signup, and the e-mail `reason` `PLAN_CHANGED_TO_PAID`; the console needs no new field (it compares the price the store pays and the target plan price). Review of PR #91: "free" is the row's locked price, which is authoritative on `ACTIVE` `MANUAL` rows (written at creation and at every bridge plan move, V62 backfills older rows; the catalog only for a row without one; a row-less legacy tenant gets its row under the lock before the decision, review Q-3), `MANUAL` trials and NO_CARD graces keep no frozen price and follow the catalog until their first paid period (review Q-2), the decision and the in-flight check run under the subscription row lock (race-free against a member charge), the move is refused with `409 PAYMENT_PENDING` while a member charge is in flight, and an admin restriction survives the lock and the first payment (E24 opens it `READ_ONLY`).

### 20.4 O9: tax treatment (STILL PENDING; kept: prices are tax-inclusive with an optional configurable tax line, empty until supplied)

No tax is assumed (D4). **Either answer is a settings change:** (a) tax already included in the displayed prices: set `taxRateBps`, keep `taxInclusive = true`: charges do not change, documents show the extracted net and tax; (b) tax is added on top: set `taxRateBps` and `taxInclusive = false`: every charge becomes net + tax (6.6), and the pricing page copy must say "plus tax" (a frontend copy decision, not an API change). The business name, TIN, address and footer are the owner's input (empty until supplied); sequential numbering and TIN requirements of the tax authority are the owner's tax advice. The illustrative 15% in examples is NOT a statement about any tax.

### 20.5 Other owner questions: the assumed defaults and where they live

| Q | Assumed default | Section / setting |
|---|---|---|
| O1 | FINAL: GHS 1.00 verification charge, refunded immediately, no invoice, amount configurable | `cardVerificationAmountPesewas`, 5.4 |
| O3 | card step after OTP, before provisioning | 5 |
| O4 | existing tenants stay `MANUAL` until a card or a complimentary plan; `NO_CARD` policy at trial end | 7.12 |
| O5 | own scheduler + `charge_authorization` (not Paystack Subscriptions) | 7, 15 |
| O6 | monthly or annual in self-service; signup starts monthly; interval switch at the next billing date | 6.3 |
| O7 | no refund of an earlier prorated charge on a later downgrade | 6.3, 7.7 |
| O8 | price change notice 30 days (0 allowed) | `priceChangeNoticeDays`, 6.4 |
| O10 | invoice AND receipt per successful charge, credit note per refund, no unpaid invoice | 10.1 |
| O11 | refund money only; partial within 90 days; one SUPER_ADMIN with a reason | 7.10, `refundMaxDays` |
| O12 | disputes: alert and audit only | 12.5 |
| O13 | complimentary: billing paused, no card needed, excluded from revenue; resumes or `NO_CARD` | 7.9 |
| O14 | trial reminders 3 and 1 day + on the day, renewal 3 days, grace at each retry + 1 day before the end | section 4.1, 16 |
| O15 | billing restriction = `READ_ONLY` on paid features, never the tenant `SUSPENDED` lock | 3, 8.3 |
| O16 | owner e-mail + banners for ADMIN and FRONT_DESK (read); money actions ADMIN only | 9, 16 |
| O17 | one active environment, test and live records never mix; LIVE needs a new card authorization; separate encryption key recommended | 1, 4.4 |
| O19 | no real keys: fake Paystack and a human smoke test; `billingEnabled` stays false until then | 19 |
| O20 | billing records are kept with a snapshot; erasure of a member's personal data is a render-time redaction overlay (10.6); the retention period itself stays the owner's call | 17.5, 10.3, 10.6 |
| O21 | revenue is gross charged, net of refunds; fees shown separately | 14.2 |
| O22 | PLAN-01 bridge kept for `MANUAL`, `409 BILLING_MANAGED` for `PAYSTACK` | 3.3, 7.12 |
| O23 | PLAN-06 transaction-fee split stays out of scope | 6.4 |
| O24 | a plan-change charge failure leaves the plan unchanged, no grace | 7.6, 8.8 |
| O25 | cancel during grace: non-renewal, ends at grace end | 7.4 |
| O26 | reactivation after the end is a new subscription, charged now, no second trial | 7.5 |
| O27 | annual proration uses the real seconds of the period (leap years included) | 6.3 |
| O28 | the period continues from the original due date after a late payment | 6.2 |
| O29 | webhook IP allow-list off by default | 12.6 |
| O30 | copy "Card required, charged after the trial" is the frontend's constant, confirmed by the owner in the FE PR | [onboarding.md](onboarding.md) section 3b |

### 20.6 Platform-fault access ceiling (OWNER DECISION 2026-11-28, Option A)

OWNER DECISION 2026-11-28 (Option A, confirmed by the owner): while our own Paystack keys are rejected, or billing is switched off while billing-managed subscriptions exist, those tenants keep FULL access with no ceiling; the loud `health` indicator, SUPER_ADMIN banner, alert and audit (4.4) are required in every case. **Alternative if the owner wants a limit:** a new integer setting `platformFaultMaxDays` (0 = no ceiling, the default behaviour); after that many days of `health.paused` the affected subscriptions fall back to the normal failure policy (grace, then `READ_ONLY`, section 8) with the paused period not counted against the member. It is a settings field plus one scheduled rule, no change to any shape of sections 3 and 8.

## 21. Requirements for BILL-01..07 implementations

Security signs off each billing ticket against this list (the board's S1-S10), the same way section 18 of [plans.md](plans.md) works for PLAN-01 / PLAN-02. A ticket that touches payments, webhooks, credentials, auth, tenancy, caching or scheduled jobs is `Security review: yes`.

1. **S1 Card data.** Only Paystack authorization tokens; never a PAN or CVV; the card never touches our servers (hosted checkout only). `authorization_code` is encrypted at rest and NEVER returned by an API, logged, audited, or placed in an event payload that leaves the process; only brand, last4, expiry month and year, and bank are shown. A test scans every response example and every serialised DTO for `authorization_code`, `authorization`, `signature`.
2. **S2 Credentials.** Write-only, AES-GCM with a versioned key prefix and AAD (row, field), startup refusal in a non-dev profile when the key is the dev default or shorter than 32 characters, never in logs, responses, audit JSON, error messages or OpenAPI examples; `PlatformGate` / SUPER_ADMIN only; tenant tokens never accepted; the shop's own gateway config is never read or written by billing (a static test on package dependencies: `platform.billing..` does not depend on `TenantPaymentGatewayProvider` / `PaymentGatewayConfig*`).
3. **S3 Webhook.** Section 12: exact raw-body HMAC-SHA512 with the secret of the PATH environment, constant-time compare, 64 KiB cap, invalid signature = non-2xx with only a counter, never log bodies, no cookies, no CORS, no tenant resolution; every state change re-verifies with Paystack and checks amount, currency, reference prefix, environment and customer against the local row (BR-03).
4. **S4 Idempotency, no double charge.** A deterministic unique reference per (subscription, period or change sequence, attempt), a unique constraint behind it, the payment row inserted BEFORE the Paystack call, an unknown outcome resolved by `verify` and never by charging again; at most one payment in flight per subscription.
5. **S5 Tenancy.** Billing rows are master data keyed by the immutable tenant id (never the slug); tenant endpoints take the tenant only from `TenantContext`; ADMIN only for money actions (FRONT_DESK reads the banner subset only); every payment, document and refund id is checked against the caller (foreign = missing = identical `404`); the card setup token is bound to the signup tenant id.
6. **S6 Authz and audit.** Every money or access-changing action is audited (actor, role, reason, before / after, reference) in the SAME transaction; the audit log, ledger adjustments and documents are append-only through database triggers and a test proves `UPDATE` / `DELETE` is refused; `billing_payments` only moves forward and never changes amount, currency, reference, tenant or purpose.
7. **S7 Caching.** Section 17.4: generation-guarded, after-commit eviction for every change that grants or revokes access, retried when revoking, Redis down reads the DB and never grants.
8. **S8 Scheduled jobs.** Section 15: PLATFORM scope, bounded batches, per-row transactions with row locks, survive a failing round, no tenant context leakage, no gated service calls, leader lock, metrics and alerts for stuck rounds.
9. **S9 Input and output.** Money in integer pesewas (`long` / `BigDecimal`, HALF_UP, no floats), currency fixed `GHS`, free text (reasons, notes, business identity) plain text per [plans.md](plans.md) section 1 with bounded lengths, CSV cells formula-neutralised, PDF text escaped, no external resource loaded.
10. **S10 Rate limits.** Section 18; the public card-setup token is single-use for a success, short-lived (<= 30 minutes), bound to the signup tenant id.
11. **Never gated.** Section 17.2: the allow-list scan test is extended in BILL-01c, a billing endpoint answers `200` while `READ_ONLY`, no billing code path calls a gated service.
12. **Check order and codes.** Section 17.1 / 17.3; billing never answers `402`.
13. **Doc tests.** `BillingDocExamples` (the tag grammar of [onboarding.md](onboarding.md)), `BillingDocSchemaTest` (every example vs `billing.schema.json`; invalid ones fail it; `billing.schema.json` is a valid draft 2020-12 schema), `BillingDocContractTest` (every response example equals what the live server returns for the named scenario, money recomputed by the server function, every error code of 17.3 has an example) are added with the first implementing ticket and extended by each later one. They do not read `plans.md` tables (`PlanFeatureTest`, `PlanPricingTest` own those) and must not add rows that match their patterns.
14. **Existing docs tests stay green.** The `platform-tenants.md` and `onboarding.md` examples keep parsing into the CURRENT DTOs until the implementing ticket changes the DTOs and the examples in the same PR (the new tenant keys: BILL-01b; the onboarding keys: BILL-02). `authorization-matrix.md` section 3 is the reflection-checked table of REAL controllers; the billing routes are documented in section 3c and are added to the pinned table by the ticket that builds each controller (`AuthorizationMatrixStructureTest`).
15. **Stability.** Frontend and QA mark this document "stable" in a PR comment before the BILL-FE-* tickets start; after that a change to a shape is a new contract PR first.

16. **Authorization lifecycle (9.5.1).** On `REPLACED`, on subscription end + `cardTokenRetentionDaysAfterEnd` days and on tenant purge: `customer/deactivate_authorization` at Paystack, then the ciphertext is nulled, display data and reference kept; the billing round retries failed deactivations. BILL-02, BILL-03 and BILL-05 each add a test line: no ciphertext survives the trigger, history and documents still render, a deactivated authorization can never be charged.
17. **Provider URLs (5.3, 19.1).** The fake Paystack is excluded from the production jar (a build check on the jar contents fails the build when a fake class is present); outside `dev` / `test` the application refuses to start unless each environment's Paystack base URL is exactly `https://api.paystack.co`; the server verifies that every returned `authorization_url` starts with `https://checkout.paystack.com/`. A startup test and a unit test per rule.
18. **Refund events and reconciliation (12.5).** Fetch the refund from Paystack and match refund key, transaction reference, amount and environment; mismatch: flag, change nothing; unmatched: `ORPHAN_REFUND`. Tests with a foreign refund of the same transaction, a wrong amount and a wrong environment.
19. **One trial per card and owner (5.7).** Keyed hashes (never plain) of the card fingerprint and owner e-mail per environment, never returned or logged; tests: repeat e-mail, repeat card on another tenant, TEST vs LIVE isolation, setting off.
20. **Platform-fault visibility (OWNER DECISION 2026-11-28, Option A; 20.3 item 9 and 20.6).** `health` on the settings view, persistent console banner, alert and audit on entering and leaving; tests: keys rejected keeps FULL access and raises the banner, a later successful `verify` clears it.
21. **Webhook.** HMAC on the raw bytes before any JSON parsing; the size cap enforced while streaming, never trusting `Content-Length`; the IP allow-list uses the trusted-proxy client IP rule of `ClientIps`, never a raw `X-Forwarded-For`.
22. **Card setup token.** Stored as SHA-256, looked up by hash, compared in constant time, accepted only in the header and rejected if it appears in a query string.
23. **Unique constraints in the database:** payment `reference` unique per environment, refund key unique, webhook `(environment, dedupeKey)` unique, and ONE in-flight payment per subscription as a partial unique index, not only in code.
24. **Idempotency replay store** is keyed by (actor scope, endpoint, key), checks the stored request hash and never stores or replays a secret or authorization field.
25. **Member reads** filter `tenant_id = TenantContext id` in SQL, not after loading; cross-tenant tests cover payments, documents, PDF, resend and card verify with another tenant's reference.
26. **Paystack client:** TLS verification on, timeouts and circuit breaker, responses summarised (`PaystackErrorSummary`) and never logged raw, the secret sent only as the Bearer header and never present in exception messages.
27. **Abuse and output controls:** the card-step limits of 5.8 (per-e-mail daily cap, decline alert, platform stop) with tests; `Idempotency-Key` on every money admin action and the large-refund confirmation; callback URLs from the tenant record; escaped e-mail templates with control characters stripped from subject variables; the redaction overlay never altering stored rows (a test compares row hashes before and after); `DevBillingController` moving only the billing clock (a test proves the global `Clock` is unchanged).

28. **Request bodies are never logged (QA M1).** Billing writes bind `RedactedBody` (a JSON tree whose `toString` is fixed text), never a bare `JsonNode` or a DTO that prints values: Spring logs the converted body at DEBUG and every handler argument at TRACE. A test runs the whole JVM at TRACE and greps for keys and the business identity.
29. **BILL-05: file names (QA L2).** The invoice number appears in the PDF `Content-Disposition` filename and in e-mails. Formats such as `../../{NNNNNN}` and repeated tokens (`{NNNNNN}{NNNNNN}`, `{YYYY}{YYYY}`) are VALID by 4.1, so BILL-05 must sanitise the filename (keep `A-Za-z0-9._-`, replace everything else, never a path separator or `..`) and escape the number in e-mail subjects.
30. **BILL-02 (Security Low 4): verify before failing.** A `Rejected` answer to `charge_authorization` (for example 400 "Duplicate Transaction Reference") does not prove the charge failed: the caller must `verify` the reference before it marks a payment FAILED.
31. **BILL-03 (Security Low 5): always send a refund amount.** `RefundCommand.amountPesewas == null` is a FULL refund at Paystack; refund callers always pass the bounded amount computed by the server.

32. **Refund rows before the provider call (Security, BILL-03 / BILL-06).** A refund inserts its `billing_refunds` row with the deterministic key `sub-rf-<t|l>-<refundId>` BEFORE Paystack is called, sends the key as `merchant_note` and ALWAYS sends an explicit bounded amount (never a full refund by omission, item 31). The row is immutable except `PENDING` to `COMPLETED` or `FAILED` (database trigger). A card verification hold refund still `PENDING` (older than 60 seconds) is retried by the billing round only after its key is looked up in the refund listing from 10 minutes before the request row (the earlier of its `created_at` and the billing clock): found, it is applied from Paystack's answer; requested again ONLY when that listing is PROVEN complete (13, "Refund listings", BILL-07b) and does not hold the key; a listing that is unavailable or not proven complete sends nothing (the counter `app.billing.card.refund.pending` is incremented and reconciliation's 11.6.1 rules still apply).
33. **Sole writer (Security).** `SubscriptionStateService` stays the only writer of `tenant_subscriptions` and of the projection columns; `SoleWriterScanTest` must stay green and any new writer needs a contract change first.
34. **Database-level immutability for every money table (Security).** A new table that records money (payments, refunds, adjustments, documents, counters of issued numbers) gets its triggers in the migration that creates it, and a test attempts every forbidden update, delete and truncate through JDBC.
35. **Card fingerprint (Security).** The card `signature` / fingerprint is stored only as a keyed hash (`billing_authorizations.signature_hmac`, HMAC-SHA256 hex, its own key `billing.card-fingerprint.key`, startup refusal of the dev default) and is set to `NULL` when the authorization is deactivated; no plaintext fingerprint column may exist (a migration scan test enforces it).
36. **Webhook pre-signature cost (Security).** A missing or malformed signature header (not exactly 128 hex characters) is rejected before any settings or credentials read or decrypt; the decrypted secret and the IP allow-list are cached for a bounded lifetime and invalidated by every settings or credentials write. A payment settles a subscription only when its environment and billing period match the subscription's current ones; otherwise it is recorded, flagged and changes no state.

37. **Periods are part of every settle (QA, BILL-02/03/04).** E2, E4 and E8 adopt the PAID period as the current one and set `next_billing_at` to its end (E8: the unpaid period, O28); a charge's target period is fixed when its payment row is inserted, before the Paystack call, and is immutable from then on (database trigger); a retry reuses the failed charge's period; a payment settles only the period being billed (first period starts at the trial end, a renewal or retry starts where the current period ends) and otherwise is recorded, flagged `PERIOD_MISMATCH` and changes nothing. Every job test uses real, non-null periods and asserts `period_*` and `next_billing_at` after E2, E4, E8 and E13; the due query selects rows by `next_billing_at`.
38. **Backfilled trials (QA, BILL-02).** Existing tenants are backfilled as `MANUAL` with their legacy status: a trial that had already expired stays `TRIALING` / `FULL` under the pre-billing rule. The `MANUAL` trial-end job (E20) must pick these rows up on its first run.
39. **Provider 404 is a finding, not an outage (BILL-03/04/05).** A refund or transaction that Paystack says does not exist ends the event `FAILED / UNKNOWN_REFERENCE` with a finding; only unavailable, timeout and rate-limit answers are retried.
40. **Authorizations (BILL-03).** `signature_hmac` is written only through the keyed HMAC; deactivation clears the code and the hash in the same UPDATE; `DEACTIVATED` is terminal (trigger). A credit note references the adjustment row, never the refund response.
41. **Never print secret-holding objects.** No logging of cache snapshots, entities or Paystack response objects; any record holding a decrypted secret declares a redacting `toString` (a scan test enforces it). The allow-list check fails CLOSED with the metric `app.billing.webhook.allowlist.error`.
42. **Ops notes.** (a) After a key rotation another instance may use the old secret for up to `billing.webhook.config-cache-seconds` (default 30): rotate, then wait at least that long before revoking the old key at Paystack (single instance today; publish the invalidation through Redis when going multi-instance). (b) Never run `org.hibernate`, `org.postgresql` or `org.springframework.jdbc` at DEBUG or TRACE in production: Hibernate's entity printer logs the credential ciphertext and drivers log bound values.

43. **Every success settles or is flagged (QA).** A verified success of a `TRIAL_CONVERSION`, `RENEWAL` or `RETRY` payment either advances the subscription through a legal transition or is recorded, flagged with exactly one reason (`ENVIRONMENT_MISMATCH`, `PERIOD_MISMATCH`, `DUPLICATE_PERIOD` for a period that was already paid, `STALE_PERIOD` for an older one, `STATE_MISMATCH`), audited with that reason (never a reason the row does not carry) and given a `STATUS_MISMATCH` reconciliation finding for refund review; a sweep test enumerates every payment kind against every legal subscription state. A charge kind always stores both period bounds (CHECK), a flag reason exists iff the payment is flagged (CHECK), and a null period can never be set once the payment left flight (trigger). BILL-04: a flagged duplicate-period payment must be refundable from the console.

44. **BILL-04 (retry references, QA L1).** A retry of a failed FIRST charge (period index 0) uses `rn-0-<attempt>` (`rn-0-2`, `rn-0-3`, ...), purpose `RETRY`; a renewal's period index is one more than the highest `tc` / `rn` index the tenant ever used, so a reference is never reused. A flagged (mismatched) charge is never retried, re-sent or re-verified by the system (the one exception, BILL-06b: a SUPER_ADMIN's console refund makes one fresh verify of it, 11.6.1, which changes nothing but the refund); it keeps the in-flight slot until the platform releases it in the console (11.10, audited, no provider call), so the member's retry answers `409 PAYMENT_PENDING` with `reason PAYMENT_UNDER_REVIEW` meanwhile.

### 21.1 The docs checker

`.keep/bill00-keep/check_examples.py <backend docs/api> <fixtures out>` (run with `python3 -I`; needs the `jsonschema` package): validates `billing.schema.json` as draft 2020-12; parses every `<!-- example -->` and `<!-- fragment -->` tag (tag count = parsed count, names unique, status present exactly for `invalid` / `response`, success descriptions `null`); validates valid / response examples against their `$defs` entry and requires invalid ones to fail (or to be listed with their server-side rule); recomputes every money figure (the proration, period, tax, credit note, retry schedule, price change and dedupe tables of sections 6, 8 and 12; every `previewToken`-bound `chargeNowPesewas`; document and payment arithmetic; refund remaining; the golden dataset and the report example; the HMAC of the worked webhook signature); checks the state invariants of 3.1 on every example that carries a `state`, `serverTime`-relative values (`daysLeft`), reference formats against the environment, that no secret-looking or authorization key appears in a response, that every error code of 17.3 has an example, and that every endpoint of section 2 is mentioned. It writes `billing-docs-examples.json` (the frontend fixtures, by name).

## 22. Traceability to the PRD

| PRD | Where |
|---|---|
| FR-01, FR-03 | 7.6, 9.6 (upgrade while signed in; plan gates and the upgrade modal are [plans.md](plans.md) section 14, never shown by billing endpoints) |
| FR-02, 4.1 | [plans.md](plans.md) sections 13-15; 3.4 |
| FR-04, FR-07 | 9 |
| FR-05, 4.4 | 3 |
| FR-06 | 5, 7.1, 7.2 |
| FR-08 | 4.4, 4.5, 12.2 |
| FR-09 | 5.5, 7.1, 7.2, 16 |
| FR-10, BR-07 | 6.3, 7.6 |
| FR-11, BR-06 | 7.7 |
| FR-12 | 7.7 |
| FR-13, FR-14 | 8 |
| FR-15, BR-03, 4.3 | 12, 13 |
| FR-16, BR-04, 4.5 | 10 |
| FR-17, FR-18 | 9.7, 9.8 |
| FR-19, FR-20, BR-05 | 7.3, 7.4 |
| FR-21 | 16 |
| FR-22, BR-10 | 11, 7.9-7.11 |
| FR-23, FR-24 | [plans.md](plans.md) (plan configuration: fixed prices, intervals, trial, limits, availability); price changes 6.4. **Percentage-based or hybrid pricing (transaction-fee collection) is DEFERRED** (O23, PLAN-06 stays out of scope; `transactionFeeBps` is display-only), so FR-23 is covered for fixed pricing only |
| FR-25 | 14 |
| FR-26 | 17.5 |
| BR-01, BR-02 | 3, 3.4 |
| BR-08 | 6.7, 10, 17.5 |
| BR-09 | 6.4, 7.8 |
| 4.2 | 21 (S1-S3), 12 |
| 4.6 | 4 |
