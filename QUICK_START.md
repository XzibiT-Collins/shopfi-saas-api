# OAuth2 with Google - Quick Start Guide

## ✅ Implementation Complete!

OAuth2 authentication with Google has been successfully implemented and tested. Your application now supports **dual authentication**: traditional username/password AND Google OAuth2.

## 🎉 What's New

- ✅ Google OAuth2 login support
- ✅ Automatic user registration via Google
- ✅ JWT token generation for OAuth2 users
- ✅ HttpOnly cookie-based authentication
- ✅ Backward compatible with existing users
- ✅ All code compiles and builds successfully
- ✅ Zero breaking changes to existing functionality

## 🚀 Quick Start (3 Steps)

### Step 1: Get Google OAuth2 Credentials (5 minutes)

1. Go to [Google Cloud Console](https://console.cloud.google.com/apis/credentials)
2. Create OAuth 2.0 Client ID
3. Add redirect URI: `http://localhost:8080/oauth2/callback/google`
4. Copy Client ID and Client Secret

### Step 2: Update .env File

> Local dev must now set `ACTIVE_PROFILE=dev` (there is no default profile any more; an unset value in production no longer silently enables dev-only behaviour such as `X-Tenant-ID` tenant resolution). Production uses `ACTIVE_PROFILE=prod`.

Replace the placeholder values in `.env`:

```env
GOOGLE_CLIENT_ID=your-actual-client-id.apps.googleusercontent.com
GOOGLE_CLIENT_SECRET=your-actual-client-secret
OAUTH2_REDIRECT_URIS=http://localhost:3000/oauth2/redirect
```

### Step 3: Run the Application

```bash
# Build and run
./mvnw spring-boot:run
```

That's it! 🎊

## 🧪 Test OAuth2 Login

### Option 1: Direct Browser Test

Open your browser and navigate to:
```
http://localhost:8080/oauth2/authorize/google
```

You'll be redirected to Google, authenticate, and come back with JWT tokens set as cookies.

### Option 2: Frontend Integration

Add a "Sign in with Google" button:

```html
<button onclick="window.location.href='http://localhost:8080/oauth2/authorize/google'">
  Sign in with Google
</button>
```

Handle the redirect on your success page:

```javascript
// On http://localhost:3000/oauth2/redirect
const params = new URLSearchParams(window.location.search);
if (params.get('success') === 'true') {
  console.log('✅ Authenticated! Cookies are set.');
  // Redirect to dashboard
}
```

## 📂 Project Structure

```
src/main/java/com/app/
├── enums/
│   └── AuthProvider.java ← NEW (LOCAL, GOOGLE)
├── security/
│   └── oauth2/ ← NEW PACKAGE
│       ├── OAuth2UserInfo.java
│       ├── GoogleOAuth2UserInfo.java
│       ├── OAuth2UserInfoFactory.java
│       ├── CustomOAuth2User.java
│       ├── CustomOAuth2UserService.java
│       ├── OAuth2AuthenticationSuccessHandler.java
│       └── OAuth2AuthenticationFailureHandler.java
└── model/
    └── User.java ← UPDATED (added OAuth2 fields)

Documentation:
├── OAUTH2_SETUP_GUIDE.md ← Detailed setup instructions
├── OAUTH2_IMPLEMENTATION_SUMMARY.md ← Technical details
└── QUICK_START.md ← This file
```

## 🔐 Authentication Endpoints

### OAuth2 Endpoints (New)
- `GET /oauth2/authorize/google` - Initiate Google login
- `GET /oauth2/callback/google` - OAuth2 callback (handled automatically)

### Traditional Endpoints (Unchanged)
- Your existing login endpoints continue to work exactly as before
- No changes needed to existing authentication flow

## 🗃️ Database Changes

New columns added to `users` table:
- `auth_provider` - 'LOCAL' or 'GOOGLE'
- `provider_id` - Google's unique user ID
- `email_verified` - Email verification status
- `image_url` - Profile picture URL

Existing users are automatically marked as `auth_provider='LOCAL'`.

## 🛡️ Security Features

- **HttpOnly Cookies** - XSS protection
- **JWT Tokens** - Stateless authentication
- **Provider Validation** - Prevents account type mixing
- **Email Verification** - Automatic for OAuth2 users
- **CORS Protection** - Configured for specific origins
- **Token Expiration** - Access: 1 hour, Refresh: 7 days

## ✅ Verification Checklist

Test that everything works:

- [ ] Existing username/password login still works
- [ ] Existing users can access protected endpoints
- [ ] OAuth2 button redirects to Google
- [ ] New OAuth2 user is created in database
- [ ] OAuth2 users receive JWT tokens
- [ ] OAuth2 users can access protected endpoints
- [ ] Application builds without errors
- [ ] No breaking changes to existing code

## 🔍 Check Database After OAuth2 Login

```sql
-- View all users and their auth providers
SELECT
    id,
    email,
    full_name,
    auth_provider,
    email_verified,
    image_url
FROM users
ORDER BY created_at DESC;

-- Count users by provider
SELECT
    auth_provider,
    COUNT(*) as user_count
FROM users
GROUP BY auth_provider;
```

## 📊 What Happens During OAuth2 Login?

1. User clicks "Sign in with Google"
2. Redirected to Google OAuth2 consent screen
3. User authorizes the application
4. Google redirects back with authorization code
5. Your app exchanges code for user info
6. App creates/updates user in database
7. App generates JWT access & refresh tokens
8. Tokens set as HttpOnly cookies
9. User redirected to frontend with success status
10. Frontend can now make authenticated API calls

## 🎯 Next Steps

### For Development
1. Get Google OAuth2 credentials
2. Update `.env` with real credentials
3. Test the OAuth2 flow
4. Build your frontend integration

### For Production
- [ ] Enable HTTPS
- [ ] Update cookie security settings (`setSecure(true)`)
- [ ] Configure production CORS origins
- [ ] Add rate limiting
- [ ] Enable security headers
- [ ] Set up monitoring and logging
- [ ] Test with real users

## 📚 Documentation

- **OAUTH2_SETUP_GUIDE.md** - Complete setup instructions with troubleshooting
- **OAUTH2_IMPLEMENTATION_SUMMARY.md** - Technical implementation details
- **QUICK_START.md** - This file (fastest way to get started)

## 🐛 Common Issues

### Issue: "redirect_uri_mismatch"
**Fix:** Ensure Google Console has exact redirect URI: `http://localhost:8080/oauth2/callback/google`

### Issue: Cookies not being set
**Fix:** Tenant storefront origins are allowed from the tenant registry (active tenant on `<slug>.TENANT_BASE_DOMAIN` or its custom domain; https, default port in prod); anything else must be in `CORS_ALLOWED_ORIGINS`. Platform console: `PLATFORM_CORS_ALLOWED_ORIGINS`. See `docs/api/cors.md`

### Issue: Can't find OAuth2 endpoints
**Fix:** Make sure application started successfully and check logs for errors

## 💡 Tips

1. **Test locally first** - Use localhost before deploying
2. **Check logs** - OAuth2 authentication is logged with detailed info
3. **Use Chrome DevTools** - Check Network tab for redirects and Application tab for cookies
4. **Start simple** - Test direct browser access before frontend integration
5. **Keep credentials safe** - Never commit `.env` file to git

## 🎊 Success Indicators

You'll know it's working when:
- ✅ Google login page appears
- ✅ After auth, you're redirected to your frontend
- ✅ Browser has `accessToken` and `refreshToken` cookies
- ✅ New user appears in database with `auth_provider='GOOGLE'`
- ✅ Console logs show "OAuth2 authentication successful"

## 📞 Need Help?

1. Check **OAUTH2_SETUP_GUIDE.md** for detailed troubleshooting
2. Review application logs for specific error messages
3. Verify all environment variables are set correctly
4. Ensure PostgreSQL and Redis are running
5. Test with curl/Postman to isolate frontend vs backend issues

---

**Built with ❤️ using Spring Boot 3.5.10, Spring Security 6.5.7, and OAuth2 Client**

---

## Multi-tenant boot and Flyway verification (Stage-1 gate checks)

Tests extending `AbstractPostgresIntegrationTest` (`src/test/java/com/app/support`) boot the
full app on a real PostgreSQL with `ddl-auto=validate`, migrate `master` + `tenant_template` first, mock Redis,
and use `TenantAwareCacheManager` over an in-memory delegate. Autowire `TestTenants` to get the `acme` and `bravo`
tenants (migrated with `TenantSchemaMigrator`, seeded with `TenantSeeder`; admins are `admin@<slug>.test`).

### One-time DB setup (throwaway database, no Docker needed)

```bash
sudo -u postgres psql -c "CREATE ROLE app_test LOGIN PASSWORD 'app_test' CREATEDB" \
                      -c "CREATE DATABASE app_test OWNER app_test"
```

Use a dedicated database: the tests drop the `master`, `tenant_template` and `tenant_*` schemas before the first
boot and again on JVM exit.

### Run

```bash
./mvnw test                                   # everything
./mvnw test -Dtest='PostgresBootTest,MigrationBeforeValidationTest'   # just the boot/Flyway checks
```

**Run the whole suite in batches, and never trust a run with skipped tests (MAIN-RED-02).** PostgreSQL has a fixed number of
connection slots and every cached Spring context owns a connection pool, so the full suite is run as four sequential
batches (`scripts/run-test-batches.sh`: checkout/contract/isolation, tenantauth/tenancy, platform/theme/security, and every
other package). The test profile caps the Hikari pool (`minimum-idle=0`, `idle-timeout=10s`) and the Spring TestContext
cache (`src/test/resources/spring.properties`, `maxSize=8`), which is what lets a single `./mvnw test` finish on a small
database too; if it ever runs out of connections, use the batch script. Set `APP_TEST_DB_REQUIRED=true` (the script does):
without it the Postgres suites SKIP when the database is unreachable and Maven still prints BUILD SUCCESS. **A green run
with skipped > 0 is INVALID**: `scripts/check-no-skipped.sh [reports-dir]` fails (exit 1) when any surefire report says
`skipped > 0` and exits 2 when there is no report at all; the batch script runs it after every batch.

| Env var | Default |
|---|---|
| `APP_TEST_DB_URL` | `jdbc:postgresql://localhost:5432/app_test` |
| `APP_TEST_DB_USER` | `app_test` |
| `APP_TEST_DB_PASSWORD` | `app_test` (local throwaway credential) |
| `APP_TEST_DB_REQUIRED` | unset: Postgres tests are skipped (with a reason) if the DB is unreachable; `true`: fail instead (use in CI) |

**Test database guard.** Everything in the harness that drops the `master` / `tenant_template` / `tenant_*` schemas
(`PostgresTestDatabase.dropAppSchemas`, the `IntegrationServer` launcher) first runs `TestDatabaseGuard`: the database
name in `APP_TEST_DB_URL` must be `app_test` / `app_integ` (optionally followed by one short suffix such as
`app_test_2`) or lower-case words ending in `_test` / `_integ`, and no underscore-separated word may be `prod`,
`production`, `live`, `staging` or `main` (a name that merely contains or starts with "test", such as `latest_orders`,
`app_testing` or `app_test_prod`, is refused) and the host must be `localhost` / `127.0.0.1` / `::1`. For a test
database on another host set `APP_TEST_DB_ALLOW_REMOTE=true` (this never relaxes the name rule). A refused URL fails
immediately with a "Refusing to drop schemas" message, before any connection is opened.

No Postgres on the host? `docker compose up -d postgres` (see `docker-compose.yml`) and point
`APP_TEST_DB_URL/USER/PASSWORD` at it (create a database such as `app_test` first). Testcontainers is not used.

Note: the main `./mvnw spring-boot:run` flow with the `dev` profile (`DB_URL`, `DB_USER`, `DB_PASSWORD`) runs the same
Flyway-then-validate boot sequence for manual gate checks; `tenant.dev-endpoints.enabled=true` exposes
`POST /api/v1/dev/tenants` to create tenants by hand.

## Production deployment (DEPLOYMENT)

Run with `ACTIVE_PROFILE=prod`. There is intentionally no default profile: an unset `ACTIVE_PROFILE` selects no
dev-only behaviour. `application-prod.properties` reads everything below from environment variables, has no
defaults for secrets or URLs (a missing one fails startup), and forces `tenant.header-resolution.enabled=false`
and `tenant.dev-endpoints.enabled=false`. Set secrets in the Render dashboard (`sync: false` in `render.yaml`); never commit values.

Required (no default):

| Group | Env vars |
|---|---|
| Profile | `ACTIVE_PROFILE=prod` |
| Product name (BRAND-01) | `APP_NAME`: the product name shown to users (e-mails, PDF producer, default mail sender name). Required in EVERY profile; missing or blank = startup fails with "APP_NAME must be set". See "Changing the product name" below. |
| Database | `DB_URL` (jdbc:postgresql://...), `DB_USER`, `DB_PASSWORD` |
| JWT | `JWT_SECRET`, `JWT_ACCESS_EXPIRATION`, `JWT_REFRESH_EXPIRATION` |
| Redis | `REDIS_URL` |
| Mail (SMTP) | `SPRING_MAIL_HOST`, `SPRING_MAIL_PORT`, `SPRING_MAIL_USERNAME`, `SPRING_MAIL_PASSWORD`, `SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH`, `SPRING_MAIL_PROPERTIES_MAIL_SMTP_SSL_ENABLE`, `SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_ENABLE`, `SPRING_MAIL_PROPERTIES_MAIL_SMTP_SSL_TRUST`, `SPRING_MAIL_PROPERTIES_MAIL_SMTP_SSL_PROTOCOLS` |
| Google OAuth2 | `GOOGLE_CLIENT_ID`, `GOOGLE_CLIENT_SECRET`, `OAUTH2_CALLBACK_BASE_URL`, `OAUTH2_REDIRECT_URIS` |
| Payments | `PLATFORM_ENCRYPTION_KEY`, `PLATFORM_API_BASE_URL` |
| Cloudinary | `CLOUDINARY_CLOUD_NAME`, `CLOUDINARY_API_KEY`, `CLOUDINARY_API_SECRET` |
| Seed admin | `ADMIN_EMAIL`, `ADMIN_PASSWORD` |
| Platform super-admin (first login) | `PLATFORM_ADMIN_EMAIL`, `PLATFORM_ADMIN_PASSWORD` (12 to 72 bytes, at least 5 different characters), optional `PLATFORM_ADMIN_FULL_NAME`. Insert-only: creates the first SUPER_ADMIN at boot if that email does not exist, never changes an existing one (rotate a password in the DB, not via env). Unset or empty = bootstrap skipped with one WARN (no DB access), same in dev and prod; after the first super-admin exists both variables can be removed from the environment, and changing them later never alters an existing admin. Login: `POST /api/v1/platform/auth/login`. |
| URLs | `FRONTEND_CHANGE_PASSWORD_URL` |
| CORS | `PLATFORM_CORS_ALLOWED_ORIGINS` (platform-admin console origin(s); empty = the platform API is unreachable from browsers), optional `CORS_ALLOWED_ORIGINS` (non-tenant origins only: tenant subdomains and custom domains are allowed automatically from the tenant registry). See `docs/api/cors.md`. |
| Tenancy | `TENANT_BASE_DOMAIN` (the production domain under which every tenant lives, e.g. `shop.example.com`: tenants are `<slug>.TENANT_BASE_DOMAIN`; it is the ONLY place the domain is configured for tenant links, CORS and tenant resolution, there is no default and no domain literal in the code), `TENANT_PLATFORM_DOMAINS` (comma-separated API/apex hosts, e.g. `api.shop.example.com`) |
| Custom domains (DOMAIN-02) | `TENANT_CUSTOM_DOMAIN_CNAME_TARGET` (the host tenants point their own domain at, e.g. `stores.example.com`; shown to tenant admins). Not strictly required (empty = no CNAME hint), but set it before tenants onboard domains. See "Custom domains: DNS and TLS" below and `docs/api/custom-domains.md`. |

Optional (safe defaults): `TENANT_CUSTOM_DOMAIN_DNS_SERVERS` (empty = system resolver), `TENANT_CUSTOM_DOMAIN_DNS_TIMEOUT_MILLIS` (2000),
`TENANT_CUSTOM_DOMAIN_DNS_RETRIES` (1), `TENANT_CUSTOM_DOMAIN_VERIFY_PER_TENANT_PER_HOUR` (10), `TENANT_CUSTOM_DOMAIN_VERIFY_GLOBAL_PER_MINUTE` (60),
`TENANT_CUSTOM_DOMAIN_CHANGES_PER_TENANT_PER_HOUR` (20), `TENANT_CUSTOM_DOMAIN_UNVERIFIED_CLAIM_TTL_HOURS` (72),
`TENANT_CUSTOM_DOMAIN_RESERVED_SUFFIXES`, `TENANT_CUSTOM_DOMAIN_TXT_LABEL` (`_domain-verification`),
`TENANT_CUSTOM_DOMAIN_TXT_VALUE_PREFIX` (`domain-verification=`), `CLOUDINARY_FOLDER` (`stores`),
`BILLING_ENCRYPTION_KDF_LABEL_PREFIX` (`app.billing.secret.v`; an existing deployment MUST keep its old value),
`CORS_TENANT_CACHE_TTL_SECONDS` (30), `CORS_TENANT_CACHE_NEGATIVE_TTL_SECONDS` (10), `PORT`/`SERVER_PORT`, `PAYSTACK_URL`, `NOTIFICATION_EMAIL_PROVIDER`,
`NOTIFICATION_EMAIL_FROM_ADDRESS`, `NOTIFICATION_EMAIL_FROM_NAME`, `RESEND_API_KEY`, `RESEND_BASE_URL`,
`MANAGEMENT_HEALTH_MAIL_ENABLED`, `REDIS_CACHE_TTL_MINUTES`, `INVENTORY_RESERVATION_EXPIRY_HOURS`,
`INVENTORY_RESERVATION_CLEANUP_INTERVAL_MS`, `DISCOUNT_CACHE_EVICT_INTERVAL_MS`.

### Changing the product name (BRAND-01)

The product name is configuration, never code: set `APP_NAME` and restart. It drives the e-mail templates (header, body,
footer), the billing PDF producer and the default mail sender name (`NOTIFICATION_EMAIL_FROM_NAME` overrides that one).
These related settings are deliberately NOT derived from `APP_NAME`, because changing them affects data that already
exists; an existing deployment keeps their old values when it renames the product:

| Env var | Default | Why it is separate |
|---|---|---|
| `TENANT_CUSTOM_DOMAIN_TXT_LABEL` / `TENANT_CUSTOM_DOMAIN_TXT_VALUE_PREFIX` | `_domain-verification` / `domain-verification=` | customers published these names in their DNS; a change breaks every verified custom domain |
| `CLOUDINARY_FOLDER` | `stores` | uploaded branding images keep their URLs; images in the old folder are no longer cleaned up after a change |
| `BILLING_ENCRYPTION_KDF_LABEL_PREFIX` | `app.billing.secret.v` | part of the key derivation of the stored Paystack credentials; a change makes them undecryptable |

`scripts/check-no-brand.sh <name>` fails if a retired name appears in any tracked file (run by `BrandGuardTest`).

### Changing the production domain

The domain is configuration, never code. To move the platform to another domain, change these together and restart
(one instance, see `render.yaml`), then fix DNS and certificates:

| Env var | What to set |
|---|---|
| `TENANT_BASE_DOMAIN` | the new tenant base domain: drives `<slug>.<base>` storefront/admin origins, e-mailed sign-in and reset links, the find-store link, onboarding `storefrontUrl`/`adminLoginUrl`, the Paystack callback URL, OAuth2 redirect checks and the CORS decision for tenant subdomains |
| `TENANT_PLATFORM_DOMAINS` | the API host(s) on the new domain (and apex if it serves the platform) |
| `PLATFORM_API_BASE_URL` | public API origin on the new domain (payment webhook URLs) |
| `OAUTH2_CALLBACK_BASE_URL`, `OAUTH2_REDIRECT_URIS` | same API origin / allowed redirect list, and the Google console callback |
| `FRONTEND_CHANGE_PASSWORD_URL` | a placeholder origin (only a dev fallback while the base domain is blank; never used with a base domain) |
| `PLATFORM_CORS_ALLOWED_ORIGINS` | the platform-admin console origin(s) on the new domain |
| `TENANT_CUSTOM_DOMAIN_CNAME_TARGET` | the new CNAME target shown to tenants (empty = no hint) |
| `CORS_ALLOWED_ORIGINS` | optional, non-tenant origins only |

Cookies carry no `Domain` attribute (host-only), so there is no cookie-domain setting. Existing VERIFIED custom domains
that now fall under the new platform names are downgraded by the re-verification job. The frontend has its own
`NEXT_PUBLIC_TENANT_BASE_DOMAIN`, which must match `TENANT_BASE_DOMAIN`. Behaviour for each value is pinned by
`DomainConfigurationTest` and `NoHardCodedDomainTest`.

### Custom domains: DNS and TLS (DOMAIN-02)

The API stays on one host (`TENANT_PLATFORM_DOMAINS`); only the storefront/admin frontends live on tenant hosts.

1. **Wildcard for subdomain tenants.** DNS: `*.TENANT_BASE_DOMAIN` (CNAME or A/AAAA) to the frontend host. TLS: one
   wildcard certificate for `*.TENANT_BASE_DOMAIN` (DNS-01 challenge; the apex needs its own name on the cert if it
   serves anything). A wildcard covers exactly one label, which matches the backend rule (`a.b.base` is refused).
2. **Custom domains.** The tenant admin claims the domain (`PUT /api/v1/admin/custom-domain`), then publishes BOTH:
   * `TXT  _domain-verification.<domain>  "domain-verification=<token>"` (ownership proof, values from the API), and
   * `CNAME <domain>  TENANT_CUSTOM_DOMAIN_CNAME_TARGET` (traffic; an apex domain needs ALIAS/ANAME or A records
     from the frontend host instead).
   After `POST /api/v1/admin/custom-domain/verify` answers `VERIFIED`, the backend honours the domain (CORS, tenant
   resolution, OAuth2 redirect URIs, emailed links). Until then nothing changes. Keep the TXT record published:
   a later verify (tenant or platform admin) without it moves the domain to `FAILED` and it stops being honoured, and
   a scheduled job (DOMAIN-03, on in prod; `TENANT_CUSTOM_DOMAIN_REVERIFY_ENABLED=false` turns it off) re-checks VERIFIED
   domains and downgrades one whose record stays gone for 3 checks over 24 h; DNS outages never downgrade.
3. **Certificates for custom domains** are issued by the FRONTEND host, never by this API: add the domain on the
   hosting provider (Vercel/Render "custom domain", or a proxy with on-demand ACME such as Caddy) only after it is
   VERIFIED here, and remove it there when the domain is removed here. The HTTP-01 challenge only works once the
   CNAME points at the frontend host. A follow-up can expose a read-only "is this host VERIFIED?" endpoint for
   on-demand TLS (`ask`) so the proxy never issues certificates for unverified names.
4. **Google OAuth2.** Tenants' `redirect_uri` hosts are checked by the backend against the registry (VERIFIED custom
   domain or `<slug>.TENANT_BASE_DOMAIN`), so no per-tenant entry in the Google console is needed:
   Google only sees the backend callback `OAUTH2_CALLBACK_BASE_URL/oauth2/callback/google`.
5. Removing or failing a domain takes effect at once on the instance that handled it and within
   `CORS_TENANT_CACHE_TTL_SECONDS` (+ stale grace under load) on other instances; resolution reads the registry per
   request.

### Reverse proxy and client IP (required for per-IP rate limits)

The public onboarding endpoints (and `SiteVisitFilter`) rate-limit per client IP. That IP must come from the
proxy, never from a header the client can write. Both profiles inherit these settings from `application.properties`
(so dev and prod cannot drift):

```
server.forward-headers-strategy=native
server.tomcat.remoteip.remote-ip-header=X-Forwarded-For
server.tomcat.remoteip.protocol-header=X-Forwarded-Proto
server.tomcat.remoteip.internal-proxies=${TRUSTED_PROXY_REGEX:<private and loopback ranges>}
```

How it works: Tomcat's RemoteIpValve reads `X-Forwarded-For` from the right, skips hops that match
`internal-proxies` (our own proxy tier) and sets `request.getRemoteAddr()` to the first untrusted hop, i.e. the
address the proxy itself saw. Everything left of it is client supplied and ignored. If the direct TCP peer is not a
trusted proxy, forwarding headers are ignored entirely. `X-Real-IP` and `Forwarded` are never used. Do NOT set
`server.forward-headers-strategy=framework`: Spring's ForwardedHeaderFilter takes the LEFTMOST `X-Forwarded-For`
entry, so any client could pick its own rate-limit bucket (a test boots the shipped config in dev and prod and fails
if this regresses). IPv6 clients are bucketed by their /64.

- Render (single router in front of the service, private network peers): the defaults are correct, no env var needed.
  Render's router appends the real client address to `X-Forwarded-For`.
- Another proxy tier in front of Render (CDN, Cloudflare, extra LB): set `TRUSTED_PROXY_REGEX` to a regex that matches
  the addresses of ALL your proxies and nothing else (full-match regex, e.g. `10\..*|203\.0\.113\.\d+`). If you
  forget one, all clients collapse into that proxy's address (shared bucket: safe but too strict); if you list too
  much (e.g. `.*`), clients can spoof again.
- Local docker-compose / Docker Desktop / a shared LAN or VPN (PROV-05 AC1): the default regex trusts every private and
  loopback address, and in those setups other containers, the Docker bridge gateway or neighbours on the LAN are in
  those ranges. Anything that can reach the port from a private address is then treated as a proxy and its
  `X-Forwarded-For` is honoured, so it can pick its own rate-limit bucket. Never expose a dev/compose instance to an
  untrusted LAN, and in production set `TRUSTED_PROXY_REGEX` to the exact proxy addresses whenever the router's peer
  range is known (the shipped default is only right for a single Render router on a private network). The resolved
  address is always validated as an IPv4/IPv6 literal (`invalid` bucket otherwise).
- Direct exposure without any proxy: the peer is the client, headers are ignored. Local `curl` from the same host is
  treated as a trusted proxy in dev, so a hand-set `X-Forwarded-For` is honoured there only.
- Rate-limit state is per JVM instance and bounded (`onboarding.max-tracked-keys`, default 10000 per limiter; beyond
  it new keys share one overflow bucket, i.e. fail closed).

### Onboarding OTP policy

`POST /api/v1/platform/onboarding/verify` consumes the OTP (single use). `POST /resend` (`{slug,email}`) always
returns the same 202 body; it only sends a new code to the signup's stored owner email for a PENDING/FAILED signup that
is not locked, not mid-provisioning, past the 60 s cooldown and under `onboarding.max-resends` (3). A resend never
clears a lockout and never resets the failed-attempt counter (so it cannot be used to buy extra guesses or to unlock
someone else's signup). Master migration `V4__tenant_signup_resend.sql` adds the resend bookkeeping columns.

### Metrics scraping (docker-compose Prometheus)

`/actuator/prometheus` is not public: it needs `Authorization: Bearer <PROMETHEUS_SCRAPE_TOKEN>`. Generate a token
(`openssl rand -hex 32`), set `PROMETHEUS_SCRAPE_TOKEN` in `.env`, and write the same value to the untracked file
`./prometheus-scrape-token` **before** `docker compose up` (a missing file makes Docker create a directory with that name,
and the mount then fails). Prometheus trims the file's trailing newline. With no token configured the endpoint is closed.


## Real-stack launcher (INTEG-01, test scope)

`com.app.integration.IntegrationServer` (src/test) boots the real backend against a dedicated
PostgreSQL database with in-memory Redis, captured mail, a stub Paystack and fake DNS, seeded tenants `acme` / `bravo`
(admin `admin@<slug>.test` / `Passw0rd!test`, customer `customer@<slug>.test` / `Passw0rd!cust`, coupon `SAVE10`).
Tenants resolve from the browser Origin (`http://acme.localhost:3910`); the `X-Tenant-ID` header is off.

```bash
./mvnw -q test-compile dependency:build-classpath -Dmdep.outputFile=target/integ.cp -Dmdep.includeScope=test
APP_TEST_DB_URL=jdbc:postgresql://localhost:5432/<dedicated db> \
  java -cp target/test-classes:target/classes:$(cat target/integ.cp) com.app.integration.IntegrationServer
```

The API binds to 127.0.0.1 only (`server.address`): it runs with the fixed test JWT secret and published fixture
credentials. The launcher refuses to start unless `APP_TEST_DB_URL` passes the shared test-database guard (see
"Test database guard" above; it drops every `master` / `tenant_*` schema there); `APP_TEST_DB_USER` / `APP_TEST_DB_PASSWORD` override the role.
Seeded extra coupons: `EXPIRED10`, `INACTIVE10`, `USEDUP10` (all refused).

API on `INTEG_API_PORT` (4910), the frontend port the Paystack stub sends shoppers back to on `INTEG_FRONTEND_PORT` (3910), test control + Paystack stub on `INTEG_CONTROL_PORT` (4911; `/__test/mail`, `/__test/otp`,
`/__test/tenants/{slug}/gateway`, `/__test/paystack/*`). Every app schema in the database is dropped at start and exit.
The control endpoints live on their own JDK HttpServer inside the launcher: no test endpoint exists in main code.
