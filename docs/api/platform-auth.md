# Platform super-admin account API (PLAT-01 + API-RD-07)

All endpoints are under `/api/v1/platform/auth`, run in the PLATFORM scope and read/write only `master.platform_admins`.
Cookies: `platformAccessToken` (HttpOnly, path `/api/v1/platform`) and `platformRefreshToken` (path `/api/v1/platform/auth`);
tenant cookies and tokens never authenticate here and platform cookies never authenticate on tenant routes. Browsers must call
from an origin in `platform.cors.allowed-origins`. Error bodies are `{"description": "<message>", "data": null}` (or with
`data.code`, below).

| Endpoint | Auth | Purpose |
|---|---|---|
| `POST /login`, `POST /refresh`, `POST /logout` | public (throttled) | PLAT-01 sign-in, refresh, sign-out (below) |
| `GET /me` | SUPER_ADMIN | the signed-in admin |
| `POST /change-password` | SUPER_ADMIN | API-RD-07 AC1, below |

## `POST /api/v1/platform/auth/login`: throttling (PLAT-03 AC2, LAUNCH-01)

Success: `200` with `platformAccessToken`, `platformRefreshToken` and a **`platformDevice`** cookie (below). Wrong email, wrong
password and a deactivated admin are the same `401 Invalid email or password`. Throttled: `429` + `Retry-After`, the same for
known and unknown emails, and decided BEFORE the password is compared (no cookie, nothing revealed).

Only **failed** attempts count against an account; a success gives its token back. Someone who knows the admin's email but not
the password can therefore never keep the admin out of a browser the admin signed in from before:

| Budget | Counts | Default |
|---|---|---|
| per client IP (`platform.auth.login-ip`) | every attempt, any email | default 10 per 300 s |
| per email + client IP (`platform.auth.login-email`) | failures from a browser WITHOUT a device cookie for that email | default 5 per 900 s |
| per email, all addresses (`platform.auth.login-email-ceiling`) | the same failures, summed over every address | default 10 per 900 s |
| per device cookie (`platform.auth.login-device`) | failures from a browser WITH a valid device cookie for that email | default 5 per 900 s |
| per email, all device cookies (`platform.auth.login-device-ceiling`) | the same failures, summed over every device cookie of that email | default 10 per 900 s |

* **Device cookie** `platformDevice` (HttpOnly, `Secure`, path `/api/v1/platform/auth`, lifetime `platform.auth.device-ttl`,
  default 90 days, renewed by every successful login): a signed token naming the email, a random device id and a keyed digest of
  the admin's **current password hash** (HMAC under a key derived from the server signing key). It is issued only by a successful
  login (and re-issued to the browser that changes the password), is never an access or refresh token, and is **not** cleared by
  `POST /logout` (it marks the browser, not the session; logout does not untrust it). It counts only while that digest matches
  the stored hash: **a password change makes every device cookie issued before it count as none**. A cookie for another email,
  expired, forged or unbound counts as none. A browser with a valid cookie is counted in its own budget and the per-email device
  ceiling only: failures from browsers without a valid cookie never refuse it, from whatever IP it now comes.
* **Bound on guessing** (per account, however many addresses are used): someone who does not know the current password can only
  reach the password check through the ceiling for browsers without a valid device cookie, **10 per 900 s (960 a day)**: a valid
  cookie can only be obtained, or kept across a password change, with the current password. The absolute bound, counting holders
  of valid cookies however many they collected, is that plus the device ceiling: **20 per 900 s (1,920 a day)**. Every attempt
  also costs the per-IP budget, and each address has at most 5 failures per 900 s per account.
* **Trade-off**: while an attacker keeps the ceiling empty, a browser that has **never** signed in to that account (or whose
  cookie expired, was deleted or predates a password change) gets `429` for that account until the ceiling refills; the admin
  signs in from a browser used before. The device ceiling can only be spent through valid cookies, so only someone who knows the
  current password could block the admin's known browsers. The event is logged at WARN at most once a minute, without the email or address. Budgets are per application instance
  and reset on restart.

## `POST /api/v1/platform/auth/logout`: server-side sign-out (PLAT-03 AC1, LAUNCH-01)

Always `200 {"description": "Logged out", "data": null}` and both session cookies cleared (`Max-Age=0`). When the request
carries a **current** platform refresh token (or, without one, a current access token), the admin's `token_version` is bumped
first, so **every** access and refresh token of that admin stops working at once, on every browser: the old refresh token
can no longer mint access tokens (`POST /refresh` is `401`) and an old access token is `401` on every platform route. This is
"sign out everywhere": the token model has no per-session id. A request without a valid current token (none, garbage, a tenant
token, a token already revoked) only clears the cookies and revokes nothing; other admins are never affected. The device
cookie is kept.

## `POST /api/v1/platform/auth/change-password` (API-RD-07 AC1)

```json example:platform-change-password-request
{ "currentPassword": "Sup3r-Admin-pass!", "newPassword": "Br4nd-New-Pass!" }
```

Success: `200` `{"description": "Password changed", "data": {"email": "...", "fullName": "...", "role": "SUPER_ADMIN"}}` and fresh
`platformAccessToken` / `platformRefreshToken` cookies for the calling browser.

* The target is always the signed-in admin (the principal); `email` / `id` in the body are ignored. Anonymous, a tenant token of any role
  (ADMIN, CUSTOMER, FRONT_DESK), a refresh token used as access token, and a deactivated admin: `401`.
* `currentPassword` is verified first (one BCrypt compare). Wrong: `400`
  `{"description": "Current password is incorrect", "data": {"code": "CURRENT_PASSWORD_INCORRECT"}}`; nothing changes, and a weak
  `newPassword` is not reported in that case. (`400`, not `401`, so the console does not treat it as an expired session.)
* `newPassword` follows the sign-up / reset policy of the tenant API (8+ characters, at most 72 bytes, one `A-Z`, one `0-9`,
  one special; evaluated stripped). Weak: `400` with the policy message. Equal to the current password: `400`
  `New password cannot be same as current password`. Both fields are capped at 72 characters / bytes (`400`).
* **Token revocation (the PLAT-03 AC1 model).** `platform_admins.token_version` (master migration V50) is minted into every
  access and refresh token as the `tv` claim (no claim = version 0). A successful change bumps it in the same transaction as the
  new hash, with the row locked, so **every access and refresh token minted before the change stops working on every browser**:
  `401` on every platform route and on `POST /refresh`. Other admins' sessions are unaffected. Concurrent changes serialise:
  exactly one wins.
* **Rate limit** (guesses the current password): every attempt consumes a per-IP bucket
  (`platform.auth.change-password-ip`, default 10 per 900 s). Only a **wrong current password** is charged to the per-admin+IP bucket
  (`platform.auth.change-password-admin`, default 5 per 900 s) and to a per-admin ceiling over all addresses
  (`platform.auth.change-password-admin-ceiling`, default 30 per 900 s); successes and policy refusals are free, and failures from
  one address do not spend the admin's budget at another. Over the limit: `429` + `Retry-After` (also for the right password).
  Trade-off: an attacker with six or more addresses can exhaust the ceiling and block change-password until it refills; platform
  admins have no self-service reset (the first admin is bootstrapped from configuration), so recovery is operational.
* The new password is stored exactly as typed (platform login does not strip), so a value with edge spaces can be typed back.
* CSRF: the call needs the current password, which a cross-site request cannot know, in addition to the origin allow-list.

| Status | When |
|---|---|
| 200 | changed, session re-issued |
| 400 | validation, wrong current password, policy, reuse |
| 401 | no / invalid / revoked / foreign credentials, deactivated admin |
| 429 | rate limited |

## Active sessions view: decision, not built (API-RD-07 AC1)

There is **no endpoint that lists a platform admin's sessions**, by decision. The token model is stateless: access and refresh
JWTs carry no session id (`jti`) and the server keeps no session table, so there is nothing true to list ("which browsers hold a
valid refresh token" is not recorded, and a list derived from login events would show sessions that were already revoked or
expired). Building it needs a session store (a `platform_sessions` table or a jti allow-list with refresh rotation). PLAT-03 AC1 was
met without one: `POST /logout` bumps `token_version` (above), so it is also the "sign out all devices" action; a password
change does the same.

Limitation that remains: there is no deactivate endpoint.
