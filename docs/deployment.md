# Deploy Grain Starter to Production

This guide covers packaging Grain Starter as a runnable uberjar and container image, running it on Fly.io (or any container host with a persistent volume) with continuous Litestream off-box SQLite backups, configuring Stytch + Google OAuth + transactional Email OTP + Cloudflare Turnstile, and configuring CDN edge caching without breaking live Datastar SSE streams.

## 1. Build the Uberjar & Container Locally

### Build the uberjar

```sh
(cd projects/app && clojure -T:build uber)
```

This runs [projects/app/build.clj](../projects/app/build.clj) and outputs `projects/app/target/app.jar`. Run `(cd projects/app && clojure -T:build clean)` to remove build artifacts.

### Build and smoke-test the Docker image

[Dockerfile](../Dockerfile) uses a three-stage build (`clojure:temurin-21-tools-deps-bookworm-slim` → `litestream/litestream:0.3.13` → `eclipse-temurin:21-jre-noble`) and starts the app through [deploy/entrypoint.sh](../deploy/entrypoint.sh).

Test the production image locally with `ENV=dev` and `BACKUP_MODE=disabled` (no cloud credentials required):

```sh
docker build -t my-grain-app:local .
docker run --rm -p 8080:8080 \
  -e ENV=dev \
  -e BACKUP_MODE=disabled \
  -e AUTH__PUBLIC_ORIGIN=http://127.0.0.1:8080 \
  my-grain-app:local
```

Verify healthcheck and static asset headers in a second terminal:

```sh
curl -fsSI http://127.0.0.1:8080/healthcheck
curl -fsSI http://127.0.0.1:8080/assets/datastar-rocket-1.0.5.js
curl -fsSI http://127.0.0.1:8080/assets/auth-sign-in.js
```

## 2. Provision Fly.io & Persistent Storage

The repository includes a reusable [fly.toml](../fly.toml) template configured for a single always-on machine (`shared-cpu-2x`, 2 GB RAM, `auto_stop_machines = "off"`, `min_machines_running = 1`) attached to a persistent `/data` volume for SQLite.

1. Customize [fly.toml](../fly.toml) for your application:
   - Set `app = "<your-fly-app-name>"` and `primary_region = "<region>"`
   - Update `BACKUP_S3_PATH = "<your-fly-app-name>/events.sqlite"`
   - Update `EMAIL__FROM` and `EMAIL__REPLY_TO` to your domain addresses
   - Adjust `[mounts].source` (default `app_data`) if desired
2. Create the Fly app, persistent volume, IPs, and TLS certificate:

```sh
fly apps create <your-fly-app-name>
fly volumes create app_data --region <region> --size 3 --snapshot-retention 14
fly ips allocate-v4 --shared
fly ips allocate-v6
fly certs add app.example.com
fly certs show app.example.com
```

Because SQLite is single-writer, `[deploy] strategy = "immediate"` keeps a single machine mounted to the persistent volume and sends `SIGTERM` on deploy so Jetty drains requests and Litestream flushes pending WAL frames before the new release starts.

JVM memory is bounded inside the 2 GB container (`-Xms256m -Xmx1024m -XX:MaxMetaspaceSize=256m -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError`), leaving headroom for SQLite, the disposable LMDB read-model cache (`CACHE_MAP_SIZE_MB=512`, which reserves virtual address space where only written pages consume RSS/tmpfs), Litestream (~20–40 MB), and OS page cache. The Fly.io HTTP health check uses `grace_period = "150s"` to give safe headroom for cold-boot LMDB replay before `/healthcheck` opens.

## 3. Configure Off-Box S3 / Cloudflare R2 Backups (Litestream)

[deploy/litestream.yml](../deploy/litestream.yml) streams SQLite WAL frames every 10 seconds, takes full snapshots every 24 hours, retains 30 days (`720h`) of point-in-time recovery history, and validates remote replicas daily.

1. Create a private S3 or Cloudflare R2 bucket (for example `<your-app>-backups`).
2. Create a bucket-scoped API key with object read/write permissions.
3. Note the bucket name, endpoint URL (for R2: `https://<account-id>.r2.cloudflarestorage.com`), region (`auto` for R2, or your AWS region), Access Key ID, and Secret Access Key.

In production (`ENV=production`), [deploy/entrypoint.sh](../deploy/entrypoint.sh) refuses to boot without off-box backup settings unless `BACKUP_MODE=disabled` is set explicitly.

## 4. Configure Identity, Email OTP & Cloudflare Turnstile

### Stytch Consumer Auth + Google OAuth (PKCE)

1. In **Google Cloud Console**, configure an OAuth consent screen for your domain and create a Web application OAuth client whose Authorized Redirect URI matches your Stytch Live Google OAuth callback URL.
2. In the **Stytch Dashboard (Live)**, create a Consumer Authentication project, enable **Google OAuth** with your Google Client ID/Secret, and allowlist your application callback URL for both Login and Signup:
   - `https://app.example.com/auth/oauth/google/callback`
3. Record `STYTCH__PROJECT_ID`, `STYTCH__SECRET`, and `STYTCH__PUBLIC_TOKEN`.

### Transactional Email OTP (`Resend`, `AWS SES`, or Stytch built-in)

Choose one of three production OTP delivery modes:
- **Resend (`EMAIL__PROVIDER=resend` or auto-selected when `RESEND__API_KEY` is set):** Verify your sending domain in Resend (DKIM + dedicated bounce subdomain SPF/MX), generate a domain-scoped sending API key, and set `RESEND__API_KEY`, `EMAIL__FROM`, and `EMAIL__REPLY_TO`.
- **Amazon SES (`EMAIL__PROVIDER=ses`):** Verify your `EMAIL__FROM` identity in SES, set `EMAIL__PROVIDER=ses`, `EMAIL__FROM`, and `EMAIL__REGION`, and supply AWS credentials via the default AWS credential chain.
- **Stytch built-in OTP (`EMAIL__PROVIDER=none`, unset `RESEND__API_KEY`):** Omit custom email settings to use Stytch's built-in 6-digit OTP email delivery.

### Cloudflare Turnstile (Managed)

Protect `POST /auth/otp/send` (and resends) while keeping Google OAuth single-click and Turnstile-free:
1. In the **Cloudflare Dashboard → Turnstile → Add widget**, create a **Managed** widget for your hostname (`app.example.com`).
2. Copy the **Site Key** and **Secret Key** into `TURNSTILE__SITE_KEY` and `TURNSTILE__SECRET_KEY`.
3. Grain Starter automatically enables server-side verification against `https://challenges.cloudflare.com/turnstile/v0/siteverify` and includes `https://challenges.cloudflare.com` in its `Content-Security-Policy` (`script-src` and `frame-src`).

### Store production secrets & deploy

Generate a random signing secret (at least 32 characters) and set all secrets outside Git:

```sh
SIGNING_SECRET="$(openssl rand -base64 48)"

fly secrets set \
  AUTH__PUBLIC_ORIGIN="https://app.example.com" \
  AUTH__SIGNING_SECRET="${SIGNING_SECRET}" \
  STYTCH__PROJECT_ID="project-live-..." \
  STYTCH__SECRET="secret-live-..." \
  STYTCH__PUBLIC_TOKEN="public-token-live-..." \
  RESEND__API_KEY="re_..." \
  TURNSTILE__SITE_KEY="0x4AAAAAAA..." \
  TURNSTILE__SECRET_KEY="0x4AAAAAAA..." \
  BACKUP_S3_BUCKET="<your-app>-backups" \
  BACKUP_S3_ENDPOINT="https://<s3-or-r2-endpoint>" \
  LITESTREAM_ACCESS_KEY_ID="<access-key-id>" \
  LITESTREAM_SECRET_ACCESS_KEY="<secret-access-key>"

fly deploy
fly status
```

## 5. Edge Caching & Unbuffered Datastar SSE Behind Cloudflare

When placing Cloudflare (or another reverse proxy/CDN) in front of your app:

1. **SSL/TLS:** Set encryption mode to **Full (strict)** and enable **Always Use HTTPS**.
2. **Disable Rocket Loader:** Under **Speed → Optimization → Content Optimization**, turn **Rocket Loader OFF** (Rocket Loader interferes with ES module scripts and Datastar initialization).
3. **Cache static assets (`/assets/*`):** Add a Cache Rule matching `starts_with(http.request.uri.path, "/assets/")` with **Edge TTL: Respect origin** and **Browser TTL: Respect origin**.
   - Versioned `.js` bundles (`datastar-rocket-1.0.5.js`, `starbase-*-<hash>.js`, `ui-sdk-*.js`) emit `Cache-Control: public, max-age=31536000, immutable` with no `Set-Cookie`.
   - Unversioned static assets (`auth-sign-in.js`, icons, stylesheets) emit `Cache-Control: public, max-age=300, s-maxage=86400, stale-while-revalidate=86400` with no `Set-Cookie`; app-owned scripts referenced with `?v=<12-hex-sha256>` bust caches automatically on deploy.
4. **Keep Datastar SSE streams unbuffered:** Grain Starter emits `Cache-Control: no-cache, no-store, no-transform` and `X-Accel-Buffering: no` on all `text/event-stream` responses, and `Cache-Control: no-store` on dynamic HTML and `/healthcheck`. Avoid global Bot Fight Mode rules that inject HTML interstitials onto live SSE streams.

## 6. Backup Verification & Disaster Recovery Drills

### Inspect live Litestream replicas

```sh
fly ssh console -C "litestream generations -config /app/litestream.yml /data/events.sqlite"
fly ssh console -C "litestream snapshots -config /app/litestream.yml /data/events.sqlite"
```

### Offline snapshot, SHA-256 verification & restore CLI

[scripts/sqlite_backup.bb](../scripts/sqlite_backup.bb) captures WAL-safe online snapshots (`VACUUM INTO`), verifies SHA-256 checksums and Grain event-store integrity (`tenants`, `events`, `event_tags`), and restores archives cleanly:

```sh
bb scripts/sqlite_backup.bb snapshot /data/events.sqlite /tmp/backups
bb scripts/sqlite_backup.bb verify /tmp/backups/events-*.sqlite.gz
bb scripts/sqlite_backup.bb restore /tmp/backups/events-*.sqlite.gz /tmp/restored/events.sqlite
```

### Periodic Litestream restore drill

```sh
mkdir -p /tmp/restore-drill
LITESTREAM_ACCESS_KEY_ID="<key>" \
LITESTREAM_SECRET_ACCESS_KEY="<secret>" \
BACKUP_S3_BUCKET="<your-app>-backups" \
BACKUP_S3_PATH="<your-app>/events.sqlite" \
BACKUP_S3_ENDPOINT="https://<s3-or-r2-endpoint>" \
  litestream restore -config deploy/litestream.yml -o /tmp/restore-drill/events.sqlite /data/events.sqlite

bb scripts/sqlite_backup.bb verify /tmp/restore-drill/events.sqlite
```

### Disaster recovery after volume loss

1. Provision a replacement persistent volume:
   ```sh
   fly volumes create app_data --region <region> --size 3 --snapshot-retention 14
   ```
2. Temporarily enable one-shot automatic restore on an empty volume and deploy:
   ```sh
   fly secrets set BACKUP_AUTO_RESTORE=true
   fly deploy
   ```
   When `/data/events.sqlite` is missing, [deploy/entrypoint.sh](../deploy/entrypoint.sh) restores the latest off-box replica via Litestream before starting the JVM, and Grain rebuilds disposable LMDB read models automatically before opening `/healthcheck`.
3. Verify the restored data, then disable auto-restore:
   ```sh
   fly secrets unset BACKUP_AUTO_RESTORE
   ```
