# Grain Starter

Grain Starter is a template for building event-sourced Clojure web applications with [Grain](https://github.com/ObneyAI/grain) and [Polylith](https://polylith.gitbook.io/polylith). This repository is a public fork of [ObneyAI/grain-starter](https://github.com/ObneyAI/grain-starter) that layers reusable authentication, email, anti-abuse, production deployment, and agentic workflow foundations onto the upstream starter.

Grain Starter includes an extensible WebMCP adapter that supports opening and closing opted-in Starbase dialogs out of the box, and developers can register tools for other controls and actions.

## What this fork adds

- **WebMCP, Starbase & JWT polish:** Adds a `document.modelContext.getTools` fallback in `webmcp.js` when `waitForToolsUntil` is absent, vendors the Starbase `sb-details` and `sb-toggle` modules alongside `sb-modal`, and adds a deterministic `now-sec` arity to `app.jwt.interface/claims`.
- **Self-serve authentication, multi-provider email & signup hardening:** Replaces operator-provisioned magic links with self-serve **Google OAuth (PKCE)** and **6-digit Email OTP**, `/account` management and permanent self-serve account deletion, rolling 30-day sessions, POST `Origin` CSRF checks, `X-Robots-Tag: noindex, nofollow` on `/auth/*` and `/account`, replaceable `AuthProvider` (`local` / `stytch`), `EmailSender` (`mailpit` / `resend` / `ses` / `recording`), and `TurnstileVerifier` (`noop` / `cloudflare`) components, disposable-domain rejection, and per-network new-account pacing. Works zero-Docker out of the box in development.
- **Production deployment, edge caching & SQLite backups:** Adds an uberjar builder (`projects/app/build.clj`), multi-stage `Dockerfile` with Litestream (`deploy/litestream.yml`, `deploy/entrypoint.sh`), a reusable `fly.toml` template, a WAL-safe `scripts/sqlite_backup.bb` snapshot/verify/restore CLI, edge-cache and unbuffered Datastar SSE response headers, and content-hashed JS asset revisions (`?v=<12-hex-sha256>`).
- **Portable agentic workflow skills:** Adds `.agents/skills/` workflows (`grill-me-with-docs`, `wayfinder`, `brief-to-issues`, and `clear-grain-issues`) for structured pre-spec feature ideation, one-context-window vertical GitHub issue slicing, and staged multi-worktree execution using standard `gh` CLI and dynamic repository detection.

## Guides

- [Run locally with zero-Docker auth or Mailpit](docs/local-development.md)
- [Configure auth, email, Turnstile, caching, and backups](docs/configuration.md)
- [Build and deploy to production with Docker, Litestream, and Fly.io](docs/deployment.md)
- [Set up and run the tests](docs/testing.md)

## License

Grain Starter is available under the [MIT License](LICENSE), originally created by ObneyAI and extended in this fork. Bundled third-party components carry their own license notices.
