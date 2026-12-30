---
name: clojure-libraries
description: >-
  Discover, evaluate, and select well-used JVM Clojure (.clj/.cljc) and
  ClojureScript (.cljs/.cljc) libraries instead of reaching for raw Java or
  JavaScript interop. Trigger before writing ANY :import form in .clj/.cljc,
  before reaching for js/* or npm packages in .cljs, or whenever adding a
  dependency for HTTP, crypto, codecs, URIs, time, files, schemas, async, UI,
  or tests.
---

# Clojure & ClojureScript Library Discovery and Selection

Prefer well-used, actively maintained **Clojure** and **ClojureScript** libraries over raw Java interop (`.clj`) or raw JavaScript / npm packages (`.cljs`) whenever a mature Clojure/CLJS library fits cleanly.

---

## 1. Non-Negotiable Rules & Precedence

1. **Repository rules win:** `AGENTS.md`, `./scripts/lint.sh`, `clojure -M:poly check`, and existing component protocols always take precedence.
   - Declare each Polylith brick's library dependencies in its own `deps.edn`.
   - Keep Grain package versions pinned together in `bases/web-api/deps.edn`.
   - Put ClojureScript-only dependencies under the `:cljs` `:extra-deps` alias in root `deps.edn` (referenced by `shadow-cljs.edn`); put `.cljc` dependencies in both the owning brick's `deps.edn` and `:cljs` if compiled to JS.
   - Respect repository standards that intentionally target host APIs (e.g., `java.util.logging` in JVM code, vendored Starbase components for UI widgets).
   - `./scripts/lint.sh` (`scripts/lint_clojure_libraries.bb`) enforces this policy by rejecting new `:import` / qualified calls to commonly reinvented Java HTTP/codec/crypto/stub-server classes and banning `babashka/*` dependencies in JVM `deps.edn` files.
2. **Strict host separation:**
   - **JVM Clojure (`.clj`):** Choose **JVM-native Clojure libraries**. Do **not** pull Babashka scripting libraries (`babashka/fs`, `babashka/http-client`, `babashka/process`) into JVM application bricks; reserve those for `scripts/*.bb` Babashka tooling.
   - **ClojureScript (`.cljs`):** Choose **well-used ClojureScript or `.cljc` libraries** (or built-in Google Closure `goog.*` modules) before reaching for raw `js/*` interop or npm packages.
   - **Shared code (`.cljc`):** Prefer libraries that support both JVM Clojure and ClojureScript out of the box (e.g., `metosin/malli`, `lambdaisland/uri`, `tick/tick`, `funcool/promesa`).
3. **Prefer well-used libraries over obscure wrappers:** Verify adoption (Clojars download counts, GitHub stars/maintenance, or `org.clojure/*` / `metosin/*` / `ring/*` / `funcool/*` / `lambdaisland/*` pedigree) before adding a dependency.

---

## 2. Five-Step Discovery Workflow

### Step 1 — Check what is already on the classpath

Before adding a new dependency, inspect what the project already resolves so you do not introduce a duplicate library for a solved problem:

```sh
clojure -A:dev -Stree
```

Also inspect root `deps.edn` (`:cljs` alias), `shadow-cljs.edn`, `package.json`, and the target brick's `deps.edn`. If a suitable Clojure/CLJS library is already transitive (e.g., `ring/ring-codec`, `buddy/buddy-core`, `tick/tick`, `metosin/malli`, `org.clojure/data.json`), declare it explicitly in the owning brick's `deps.edn` at the matching version rather than adding a competing library.

### Step 2 — Check the curated reference catalog

Read the reference catalog matching your target host before searching the open web:

- **JVM Clojure:** [references/jvm-clojure.md](references/jvm-clojure.md)
- **ClojureScript / `.cljc`:** [references/clojurescript.md](references/clojurescript.md)

### Step 3 — Search Clojars, Maven Central, cljdoc, and GitHub

When a need is not covered in the reference catalog, or to confirm the latest stable release and adoption, run the bundled discovery script:

```sh
# Search Clojars and enrich top hits with downloads, stable release, license, and cljdoc URL
bb .agents/skills/clojure-libraries/scripts/search_clojars.bb search "http client" --limit 10

# Inspect a specific Clojars artifact (deps.edn coord, transitive deps, homepage, cljdoc)
bb .agents/skills/clojure-libraries/scripts/search_clojars.bb info hato/hato

# Query Maven Central (for org.clojure/*, com.cognitect.*, and JVM-central Clojure libs)
bb .agents/skills/clojure-libraries/scripts/search_clojars.bb maven org.clojure/data.json
```

Complement with:
- **The Clojure Toolbox** (`https://www.clojure-toolbox.com/`) for categorized community leaders.
- **cljdoc** (`https://cljdoc.org/d/<group>/<artifact>/CURRENT`) to read real API docs and namespaces before writing code against a library.
- **GitHub (`gh-axi`)** (`gh-axi repo view -R <owner>/<repo>`) to verify maintenance, recent releases, open issues, and license.

### Step 4 — Evaluate Clojure/CLJS library vs. thin host interop

Evaluate candidate libraries against six checks:

| Check | What to verify |
|---|---|
| **Adoption & stability** | High Clojars downloads or respected maintainer; prefer stable releases (not `-SNAPSHOT` / stale alphas). |
| **Host fit** | JVM-native for `.clj` (no Babashka libs in JVM app code); CLJS/advanced-compilation safe for `.cljs`. |
| **Dependency footprint** | Check `:dependencies` via `search_clojars.bb info` and `clojure -A:dev -Stree`; avoid heavy transitive trees for trivial helpers. |
| **Bundle size (CLJS)** | Keep browser modules lean (`shadow-cljs` dead-code elimination works best with pure CLJS and `goog.*`). |
| **API ergonomics** | Idiomatic Clojure data (maps, keywords, pure fns) rather than a thin 1-to-1 wrapper that still leaks mutable host objects. |
| **License & boundary** | Permissive OSI license (EPL, MIT, Apache-2.0, BSD) and clean fit inside the owning Polylith brick. |

**When thin host interop is still justified:**
- A 1–2 line standard JDK or browser Web API with no widely-used, actively maintained Clojure/CLJS library (e.g., `java.text.Normalizer`, `java.util.Locale`, `java.net.InetAddress` CIDR inspection, browser DOM / WebMCP / Web Audio APIs).
- Repository-mandated host APIs (e.g., `java.util.logging.Logger` in JVM `src/`).
- Do not replace 2 lines of clean interop with an unmaintained or bloated wrapper just to eliminate an `:import`.

### Step 5 — Wire and verify cold

After adding or updating a library dependency:

1. Declare the coordinate explicitly in the owning brick's `deps.edn` (and root `deps.edn` `:cljs` alias if used by `shadow-cljs`).
2. Check resolved versions with `clojure -A:dev -Stree` so there are no unintended version conflicts.
3. If `.cljs` code or `:cljs` deps changed, rebuild bundles with `npm run cljs:release`.
4. Verify cold:
   ```sh
   ./scripts/lint.sh
   clojure -M:poly check
   clj-kondo --lint bases components projects development
   clojure -M:poly test :all
   ```
