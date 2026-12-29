# Configure Grain Starter

Grain Starter reads its packaged defaults through `yogthos/config`. To override a setting, point `CONFIG` at an EDN file or set the corresponding environment variable (nested/namespaced keys use double underscores, e.g. `WEBSERVER__HTTP_PORT=8090`). See [bases/web-api/resources/config.edn](../bases/web-api/resources/config.edn) for all defaults.

## Core runtime & storage

| Config key | Environment variable | Default | Description |
| --- | --- | --- | --- |
| `:env` | `ENV` | `"dev"` | `"dev"` or `"production"`. Production forbids `local` auth and `mailpit` email and requires HTTPS origins. |
| `:webserver/http-host` | `WEBSERVER__HTTP_HOST` | `"127.0.0.1"` | Bind address (`0.0.0.0` in containers). |
| `:webserver/http-port` | `WEBSERVER__HTTP_PORT` | `8080` | HTTP listen port. |
| `:nrepl-port` | `NREPL_PORT` | `nil` | Optional loopback-only nREPL port for development. |
| `:cache-map-size-mb` | `CACHE_MAP_SIZE_MB` | `512` | Disposable LMDB read-model cache map size in MiB (virtual address space; only written pages consume RSS/tmpfs). |
| `:ui/asset-root` | `UI__ASSET_ROOT` | `"/assets"` | Public URL prefix for static UI assets and edge-cache matching. |
| `:tenant-id` | `TENANT_ID` | `00000000-0000-0000-0000-000000000000` | Application tenant UUID (cannot be the Grain control-plane tenant ID). |
| `:event-store-conn/type` | `EVENT_STORE_CONN__TYPE` | `:sqlite` | `:sqlite` or `:postgres`. |
| `:event-store-conn/database-file` | `EVENT_STORE_CONN__DATABASE_FILE` | `"storage/events.sqlite"` | SQLite event-store path (for `:sqlite`). |
| `:event-store-conn/server-name`, `port-number`, `database-name`, `username`, `password` | `EVENT_STORE_CONN__*` | `nil` | PostgreSQL connection settings (when `:event-store-conn/type` is `:postgres`). |

## Authentication (`AuthProvider`)

| Config key | Environment variable | Default | Description |
| --- | --- | --- | --- |
| `:auth/public-origin` | `AUTH__PUBLIC_ORIGIN` | `"http://127.0.0.1:8080"` | Canonical public origin (`https://...` required in production). Used for OAuth callbacks, POST `Origin` CSRF validation, canonical host redirects, and `Secure` cookie flags. |
| `:auth/signing-secret` | `AUTH__SIGNING_SECRET` | Auto-generated in `dev` | Stable random HMAC secret (at least 32 characters, required in production) for session, OTP challenge, and OAuth PKCE cookies. |
| `:auth/provider` | `AUTH__PROVIDER` | `:local` in `dev`, `:stytch` in `production` | `:local` (dev-only simulator + visible dev OTP code) or `:stytch` (Stytch Consumer Auth). |
| `:stytch/project-id` | `STYTCH__PROJECT_ID` | `nil` | Stytch Consumer Auth project ID (required when `:auth/provider` is `:stytch`). |
| `:stytch/secret` | `STYTCH__SECRET` | `nil` | Stytch API secret. |
| `:stytch/public-token` | `STYTCH__PUBLIC_TOKEN` | `nil` | Stytch public token used to build Google OAuth start URLs. |
| `:stytch/base-url` | `STYTCH__BASE_URL` | `"https://api.stytch.com"` | Stytch API base origin (HTTPS required in production). |

## Transactional email (`EmailSender`)

When an `EmailSender` is configured alongside `stytch`, 6-digit Email OTPs are generated and verified in-app (cryptographically random 6-digit codes stored only as salted SHA-256 hashes with bounded verification attempts and resend throttling) and delivered via the selected sender, while Google OAuth and user deletion stay on Stytch. When unset (`:none`), `stytch` uses Stytch's built-in OTP emails and `local` displays the dev OTP code in the UI without requiring Docker.

| Config key | Environment variable | Default | Description |
| --- | --- | --- | --- |
| `:email/provider` | `EMAIL__PROVIDER` | `nil` (auto-selects `:resend` if `RESEND__API_KEY` is set, else `:none`) | `:none`, `:mailpit` (dev-only), `:resend`, or `:ses`. |
| `:email/from` | `EMAIL__FROM` | `"Grain Starter <auth@example.com>"` | Sender `From` header for OTP emails (required for `:ses`). |
| `:email/reply-to` | `EMAIL__REPLY_TO` | `"support@example.com"` | `Reply-To` header and support contact address shown on auth pages. |
| `:email/mailpit-url` | `EMAIL__MAILPIT_URL` | `"http://127.0.0.1:8025"` | Loopback Mailpit HTTP API origin when `EMAIL__PROVIDER=mailpit` in `dev`. |
| `:email/region` | `EMAIL__REGION` | `nil` | Optional AWS region override when `EMAIL__PROVIDER=ses` (uses the AWS default credential chain). |
| `:resend/api-key` | `RESEND__API_KEY` | `nil` | Resend API key (`re_...`). Setting this auto-selects `:resend` unless `EMAIL__PROVIDER` is explicitly set. |
| `:resend/base-url` | `RESEND__BASE_URL` | `"https://api.resend.com"` | Resend API base origin (HTTPS required in production). |

## Cloudflare Turnstile & signup hardening

| Config key | Environment variable | Default | Description |
| --- | --- | --- | --- |
| `:turnstile/provider` | `TURNSTILE__PROVIDER` | `nil` (auto-selects `:cloudflare` when both keys are set, else `:none`) | `:none` or `:cloudflare`. Partial key configuration fails fast at startup. |
| `:turnstile/site-key` | `TURNSTILE__SITE_KEY` | `nil` | Public Cloudflare Turnstile (Managed) widget site key rendered on OTP send and resend forms (never on Google OAuth). |
| `:turnstile/secret-key` | `TURNSTILE__SECRET_KEY` | `nil` | Private Cloudflare Turnstile siteverify secret key. |
| `:turnstile/verify-url` | `TURNSTILE__VERIFY_URL` | `"https://challenges.cloudflare.com/turnstile/v0/siteverify"` | Siteverify endpoint URL (HTTPS required in production). |

Built-in signup hardening defaults (see [app.allium](../app.allium)):
- **Disposable-domain rejection:** New Email OTP sign-ups from known throwaway email domains are rejected with HTTP 400 before dispatching an email. Existing active accounts and Google OAuth are exempt.
- **Per-network new-account pacing:** Ephemeral rolling 24-hour ceiling of **10** new Email OTP accounts and **15** total new accounts via Google OAuth per client network (IPv4 `/32` or IPv6 `/64`, resolved from `CF-Connecting-IP` → `Fly-Client-IP` → `X-Forwarded-For` → socket IP). Returning active accounts are never restricted or counted.
- **Structured abuse signals:** Secret-free JUL `WARNING` logs (`signup-abuse-signal`) record masked `/24` or `/48` prefixes, correlation fingerprints, and ASN metadata without logging raw IPs, email addresses, OTP codes, or secrets.

## Optional cookieless web analytics (`AnalyticsProvider` / Umami)

Grain Starter exposes a replaceable `AnalyticsProvider` foundation protocol (`components/analytics`) with a cookieless **Umami** implementation (`components/analytics-umami`) supporting both **Umami Cloud** and **self-hosted Umami** instances.

When `ANALYTICS__UMAMI_WEBSITE_ID` and `ANALYTICS__UMAMI_DOMAINS` are left unset (the default for local development and automated test suites), analytics stays completely disabled via a no-op provider: rendered pages omit analytics script tags, `Content-Security-Policy` adds zero analytics origins, and zero external analytics network requests occur. Setting `ANALYTICS__PROVIDER=none` disables analytics explicitly even if other analytics keys remain configured. Partial or malformed configuration (for example setting only a website ID without allowed domains, an unknown provider, malformed hostnames, or a non-HTTPS script/host URL outside local `dev`) fails fast at startup.

| Config key | Environment variable | Default | Description |
| --- | --- | --- | --- |
| `:analytics/provider` | `ANALYTICS__PROVIDER` | `nil` (auto-selects `:umami` when both website ID and domains are set, else `:none`) | `:none` or `:umami` (or an `AnalyticsProvider` instance in tests). |
| `:analytics/umami-website-id` | `ANALYTICS__UMAMI_WEBSITE_ID` | `nil` | Umami website ID (UUID) emitted in `data-website-id`. |
| `:analytics/umami-script-url` | `ANALYTICS__UMAMI_SCRIPT_URL` | `"https://cloud.umami.is/script.js"` | Umami tracker script URL (Umami Cloud default or self-hosted HTTPS URL; HTTP loopback is permitted strictly in `dev` for tests). |
| `:analytics/umami-domains` | `ANALYTICS__UMAMI_DOMAINS` | `nil` | Comma-separated bare lowercase hostnames permitted to report pageviews (for example `app.example.com`). |
| `:analytics/umami-host-url` | `ANALYTICS__UMAMI_HOST_URL` | `nil` | Optional custom/self-hosted Umami collection host origin emitted in `data-host-url` and added to CSP `connect-src` (HTTPS required outside `dev`). |

When enabled:
- **Zero-PII hygiene (`umami-analytics.js`):** A deferred, cache-busted first-party hygiene wrapper (`/assets/umami-analytics.js?v=<12-hex-sha256>`, compiled from `components/analytics-umami/src/app/analytics_umami/client/umami_analytics.cljs`) runs before the Umami tracker via `data-before-send="grainUmamiBeforeSend"`, preserving only non-blank UTM campaign parameters (`utm_source`, `utm_medium`, `utm_campaign`, `utm_term`, `utm_content`), stripping all other query parameters and `#fragments`, applying the same stripping to same-origin referrers, deduplicating consecutive same-pathname pageviews (safe for Datastar updates), enforcing `data-domains`, and honoring `localStorage.getItem("umami.disabled")`. Adopters can extend `sanitize-pathname` in `umami_analytics.cljs` and run `npm run cljs:release` if their app has private parameterized routes to redact.
- **Dynamic CSP & cookieless posture:** `Content-Security-Policy` adds the script origin to `script-src` and `'self'` plus collection origins to `connect-src` (including `https://api-gateway.umami.dev` and `https://gateway.umami.is` only when using Umami Cloud `https://cloud.umami.is/script.js`, plus any custom `ANALYTICS__UMAMI_HOST_URL`). Public HTML pages and static assets emit zero `Set-Cookie` headers, zero inline `<script>` blocks, and zero cookie consent banners.
- **Operator self-exclusion:** Exclude your own browsers in DevTools Console with `localStorage.setItem("umami.disabled", "1")` (and re-enable with `localStorage.removeItem("umami.disabled")`).

## Edge caching & live SSE headers

The `web-api` base attaches response headers automatically without extra configuration:
- **Versioned `.js` assets** (`*-<12-hex>.js` or `*-<semver>.js` under `UI__ASSET_ROOT`): `Cache-Control: public, max-age=31536000, immutable` (no `Set-Cookie`).
- **Unversioned static assets** (under `UI__ASSET_ROOT` or `/favicon.ico`): `Cache-Control: public, max-age=300, s-maxage=86400, stale-while-revalidate=86400` (no `Set-Cookie`). App-owned scripts such as `auth-sign-in.js` and `umami-analytics.js` are linked with a content-hashed `?v=<12-hex-sha256>` query revision.
- **Datastar SSE streams** (`text/event-stream`): `Cache-Control: no-cache, no-store, no-transform` and `X-Accel-Buffering: no`.
- **Dynamic HTML, API routes & `/healthcheck`:** Default `Cache-Control: no-store`. All `/auth/*` and `/account` responses also emit `X-Robots-Tag: noindex, nofollow`.

## Container, JVM & Litestream backups

Used by [deploy/entrypoint.sh](../deploy/entrypoint.sh) and [deploy/litestream.yml](../deploy/litestream.yml):

| Environment variable | Default | Description |
| --- | --- | --- |
| `JVM_OPTS` | `-Xms256m -Xmx1024m -XX:MaxMetaspaceSize=256m -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError` | JVM heap and GC flags inside the container. |
| `BACKUP_MODE` | `litestream` | Set to `disabled` only for local/non-backed-up container runs. In `production`, missing S3/R2 credentials fail startup unless `BACKUP_MODE=disabled`. |
| `BACKUP_S3_BUCKET` | *(required in prod)* | S3 or Cloudflare R2 bucket for Litestream replication. |
| `BACKUP_S3_ENDPOINT` | *(required in prod)* | S3-compatible endpoint URL (e.g. `https://<account-id>.r2.cloudflarestorage.com`). |
| `BACKUP_S3_PATH` | `grain-starter/events.sqlite` | Object key prefix inside `BACKUP_S3_BUCKET`. |
| `BACKUP_S3_REGION` | `auto` | Bucket region (`auto` for Cloudflare R2, or AWS region). |
| `LITESTREAM_ACCESS_KEY_ID` / `LITESTREAM_SECRET_ACCESS_KEY` | *(required in prod)* | Scoped bucket read/write credentials for Litestream. |
| `BACKUP_AUTO_RESTORE` | `false` | Set to `true` temporarily during disaster recovery to restore `/data/events.sqlite` automatically if absent on an empty volume. |
