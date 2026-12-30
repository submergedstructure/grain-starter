# Curated ClojureScript & `.cljc` Library Catalog

Proven, well-used **ClojureScript** and **`.cljc`** libraries to prefer over raw `js/*` interop or npm packages in `.cljs` code compiled with `shadow-cljs`.

Always verify the latest stable release with `bb .agents/skills/clojure-libraries/scripts/search_clojars.bb info <coord>`, declare CLJS-only deps under `:cljs {:extra-deps ...}` in root `deps.edn` (referenced by `shadow-cljs.edn`), and rebuild release bundles with `npm run cljs:release`.

---

## Built-In Google Closure Library (`goog.*`) — Zero Extra Dependencies

ClojureScript bundles the Google Closure Library and dead-code-eliminates unused functions under `:advanced` compilation (`npm run cljs:release`). Check `goog.*` before adding an npm package or hand-writing JS helpers:

| Need | Namespace | Common uses |
|---|---|---|
| **Strings & formatting** | `goog.string`, `goog.string.format` | `gstring/format`, `unescapeEntities`, `htmlEscape` |
| **URI & query params** | `goog.Uri`, `goog.Uri.QueryData` | Parse/build URLs and query strings without manual regexes |
| **DOM & events** | `goog.dom`, `goog.dom.classlist`, `goog.events`, `goog.events.KeyCodes` | Cross-browser DOM traversal, class toggling, key codes |
| **Async / debounce / throttle** | `goog.functions` (`debounce`, `throttle`), `goog.async.Debouncer` | Rate-limiting input/scroll handlers cleanly |
| **Cryptography / Base64** | `goog.crypt`, `goog.crypt.base64`, `goog.crypt.Sha256` | Pure-JS UTF-8/Base64/SHA-256 without Node polyfills |
| **Objects & arrays** | `goog.object` (`gobj/get`, `gobj/set`) | Safe property access immune to `:advanced` munging |

---

## Well-Used ClojureScript & `.cljc` Libraries by Category

### HTTP / Fetch
- **`lambdaisland/fetch`** — Idiomatic, lightweight ClojureScript wrapper over the browser `fetch` API returning Promises (`promesa`-friendly) with automatic Transit/JSON/EDN content negotiation.
- **`cljs-ajax/cljs-ajax`** — Mature, widely used XHR/Fetch HTTP client with EDN/Transit/JSON handlers.
- **`cljs-http/cljs-http`** — `core.async` channel-based HTTP client matching `clj-http` conventions.

### Async & Promises
- **`funcool/promesa`** (`.cljc`) — First-class idiomatic ClojureScript wrapper over JS `Promise` (`p/let`, `p/then`, `p/catch`, `p/all`, `p/timeout`). Strongly preferred over nested `.then`/`.catch` JS interop.
- **`org.clojure/core.async`** (`.cljc`) — CSP channels and `go` loops when coordinating complex event streams.

### URI, URL & Routing
- **`lambdaisland/uri`** (`.cljc`) — Pure ClojureScript/Clojure RFC 3986 URI parsing, query-map manipulation, and relative URL resolution.
- **`metosin/reitit-frontend`** (`.cljc`) — Data-driven client-side routing with HTML5 History / hash navigation and Malli parameter coercion.

### Schemas, Validation & Coercion
- **`metosin/malli`** (`.cljc`) — Data-driven schemas and coercion shared verbatim between JVM Clojure and ClojureScript (already used across this repository's backend).

### Time & Dates
- **`tick/tick`** (`.cljc`, built on `com.widdindustries/cljc.java-time` + `js-joda`) — Immutable date/time API matching `java.time` across JVM and CLJS. *(Note: check bundle size impact in small browser widgets before pulling in `js-joda`.)*

### Data & Serialization
- **`com.cognitect/transit-cljs`** — Preserves Clojure keywords, sets, UUIDs, and timestamps over the wire with `transit-clj`.
- **Built-in `cljs.reader/read-string`** — Safe EDN reading without extra dependencies.
- **Built-in `js->clj` / `clj->js`** — Or **`applied-science/js-interop`** (`applied-science.js-interop` as `j`) for clean, `:advanced`-safe JS object property access (`j/get`, `j/get-in`, `j/assoc!`, `j/call`, `j/let`) instead of fragile `.-prop` interop or expensive deep `js->clj` conversions.

### DOM, Templating & UI
- **This repository's rule (`AGENTS.md`):** Use vendored **Starbase** components + **Grain Datastar** server-rendered views (`views.clj`) first; avoid pulling in heavy SPA frameworks (`reagent`/`re-frame`/`react`) for small progressive-enhancement scripts.
- **`applied-science/js-interop`** — Best lightweight helper when thin browser scripts must read/write JS objects, `CustomEvent` details, or browser APIs without externs bugs.
- **`replicant`** / **`reagent`** / **`uix`** — Only when building a genuine client-side ClojureScript UI application (not for Grain Starter's Datastar + Starbase pages).

### Testing
- **`cljs.test`** (built-in) — Standard unit tests runnable via `shadow-cljs` (`:node-test` or `:browser-test` target).
- **`nubank/matcher-combinators`** (`.cljc`) — Structural assertions across JVM & CLJS tests.

---

## Bundle-Size & Compilation Checklist (`shadow-cljs`)

1. **Avoid npm packages when a small CLJS library or `goog.*` suffices:** npm packages often drag in large dependency trees or require `shadow-cljs` externs/shims.
2. **Prefer `.cljc` libraries for shared domain logic:** When both backend (`.clj`) and frontend (`.cljs`) need the same parsing, URI, or schema logic, use a single `.cljc` library so rules stay identical.
3. **Keep progressive-enhancement bundles small:** For small browser modules (like `auth-sign-in`, `umami-analytics`, `webmcp`), check the compiled output size under `resources/web-api/public/assets/` after running `npm run cljs:release`.
4. **Always verify release compilation:** Run `npm run cljs:release` and confirm there are no `:advanced` externs warnings or broken runtime property lookups.
