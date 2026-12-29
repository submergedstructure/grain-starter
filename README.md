# Grain Starter

Grain Starter is a template for building event-sourced Clojure web applications with [Grain](https://github.com/ObneyAI/grain) and [Polylith](https://polylith.gitbook.io/polylith). This repository is a public fork of [ObneyAI/grain-starter](https://github.com/ObneyAI/grain-starter) that layers reusable authentication, email, anti-abuse, production deployment, and agentic workflow foundations onto the upstream starter.

Grain Starter includes an extensible WebMCP adapter that supports opening and closing opted-in Starbase dialogs out of the box, and developers can register tools for other controls and actions.

## What this fork adds

- **WebMCP, Starbase & JWT polish:** Adds a `document.modelContext.getTools` fallback in `webmcp.js` when `waitForToolsUntil` is absent, vendors the Starbase `sb-details` and `sb-toggle` modules alongside `sb-modal`, and adds a deterministic `now-sec` arity to `app.jwt.interface/claims`.
- **Self-serve authentication, multi-provider email, signup hardening & post-commit cleanup:** Replaces operator-provisioned magic links with self-serve **Google OAuth (PKCE)** and **6-digit Email OTP**, `/account` management and permanent self-serve account deletion (committing `:user/deleted` locally first and removing linked external `AuthProvider` identities asynchronously via a version-1 To-Do Read Model, single-owner `todo-processor-v2` with `:result/effect` + `:result/checkpoint :after`, and a stateless `:result/cas`-guarded 5-minute periodic retry trigger), rolling 30-day sessions, POST `Origin` CSRF checks, `X-Robots-Tag: noindex, nofollow` on `/auth/*` and `/account`, replaceable `AuthProvider` (`local` / `stytch`), `EmailSender` (`mailpit` / `resend` / `ses` / `recording`), and `TurnstileVerifier` (`noop` / `cloudflare`) components, disposable-domain rejection, and per-network new-account pacing. Works zero-Docker out of the box in development.
- **Opt-in cookieless web analytics (`AnalyticsProvider` + Umami):** Adds a provider-neutral `components/analytics` protocol (`noop` / `stub`) and cookieless Umami implementation (`components/analytics-umami`) supporting both Umami Cloud and self-hosted Umami. Disabled by default (emitting zero tags, zero CSP origins, and zero external requests), with startup fail-fast validation, dynamic CSP `script-src`/`connect-src` scoping, Datastar + HTML head injection, cache-busted first-party zero-PII hygiene (`umami-analytics.js` with UTM-only query retention, same-origin referrer sanitization, same-pathname Datastar/history deduplication, and `localStorage` `umami.disabled` operator exclusion), and zero cookies.
- **Production deployment, Fly/LMDB boot guardrails, edge caching & SQLite backups:** Adds an uberjar builder (`projects/app/build.clj`), multi-stage `Dockerfile` with Litestream (`deploy/litestream.yml`, `deploy/entrypoint.sh`), a reusable `fly.toml` template hardened with `CACHE_MAP_SIZE_MB=512` and a `150s` health-check grace period for cold-boot LMDB replay, a WAL-safe `scripts/sqlite_backup.bb` snapshot/verify/restore CLI, edge-cache and unbuffered Datastar SSE response headers, and content-hashed JS asset revisions (`?v=<12-hex-sha256>`).
- **Event Modeling guardrails, static lint & HITL agentic workflow skills:** Codifies Event Modeling invariants (Command, View, Automation, Translation, and on-disk shutdown durability) in `AGENTS.md` and `.agents/skills/event-modeling-patterns/SKILL.md`, enforces them automatically via `scripts/lint_event_modeling.bb` (with `bb scripts/tests/lint_event_modeling_test.bb`) and Witness checks, and ships portable `.agents/skills/` workflows (`grill-me-with-docs`, `wayfinder`, `brief-to-issues`, and `clear-grain-issues` with human-in-the-loop base/service review concurrency guardrails) using standard `gh` CLI and dynamic repository detection.
- **Clojure/CLJS REPL-first & debugging workflow skills (`clj-nrepl`, `clj-debug`):** Adds Grain-adapted, MCP-agnostic JVM nREPL and `shadow-cljs` ClojureScript REPL iteration (`clj-nrepl`) and disciplined red-capable bug-diagnosis (`clj-debug`) skills adapted from `jlt-commons/jolt-skills` (with upstream EPL-2.0 and MIT notices in `.agents/skills/JOLT-SKILLS-LICENSE`), wired directly into `AGENTS.md`, `grain-service`, `clear-grain-issues`, and `docs/local-development.md`.

## Guides

- [Run locally with zero-Docker auth or Mailpit](docs/local-development.md)
- [Configure auth, email, Turnstile, analytics, caching, and backups](docs/configuration.md)
- [Build and deploy to production with Docker, Litestream, and Fly.io](docs/deployment.md)
- [Set up and run the tests](docs/testing.md)

## License

Grain Starter is available under the [MIT License](LICENSE), originally created by ObneyAI and extended in this fork. Bundled third-party components carry their own license notices.
