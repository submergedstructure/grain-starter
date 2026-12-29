---
name: clj-nrepl
description: >-
  Workflow-first, Babashka-first and MCP-agnostic REPL-driven development for
  JVM Clojure and shadow-cljs ClojureScript in Grain Starter — discover
  worktree-local nREPL servers via bb scripts/nrepl.bb (.nrepl-port /
  projects/app/.nrepl-port) or .shadow-cljs/nrepl.port, run safe stateless
  evaluations, reload only edited namespaces, restart on Grain registration or
  routing changes, and finish with cold Polylith and cljs:release verification.
---

<!-- Adapted from jolt-nrepl and jolt-watch in jlt-commons/jolt-skills
     (EPL-2.0; see ../JOLT-SKILLS-LICENSE). -->

# Clojure & ClojureScript nREPL Workflow for Grain Starter

Use a live REPL to test hypotheses, inspect values, and shape changes before writing files. This skill is **workflow-first, Babashka-first, and MCP-agnostic**: use `bb scripts/nrepl.bb` as the primary agent and CLI path to discover and evaluate against a worktree-local JVM nREPL (or plain `bb repl --connect` for quick human one-liners), treat an already-connected nREPL MCP server as an optional accelerator, and fall back cleanly to cold Polylith and `shadow-cljs` CLI commands when no live REPL is running.

---

## 1. Connect or Choose a Fallback

### Primary path: Babashka `.nrepl-port` helper (`bb scripts/nrepl.bb`)
Use `bb scripts/nrepl.bb` (backed by Babashka's built-in `nrepl.core` with zero external dependencies) as the primary agent and CLI path for JVM Clojure nREPL discovery and evaluation:

```sh
# 1. Discover worktree-local live/stale/missing targets (strictly read-only)
bb scripts/nrepl.bb discover

# 2. Evaluate inline or multi-line stdin/heredoc forms in a fresh stateless session
bb scripts/nrepl.bb eval -e "(+ 1 2)"
bb scripts/nrepl.bb eval --stdin <<'EOF'
(require 'app.user-service.core.logic)
(app.user-service.core.logic/normalize-email " Alice@Example.com ")
EOF
```

- **Safe stateless sessions:** Each `bb scripts/nrepl.bb eval` call opens a fresh stateless nREPL session with thread-local `*print-length*` (`100`) and `*print-level*` (`20`) bindings (never mutating JVM globals), a default output cap (`--max-output-chars 16000`), and a default timeout (`--timeout-ms 10000`, all overridable via opt-in flags).
- **Immediate structured errors:** Runtime exceptions, syntax errors, and timeouts exit non-zero and print structured diagnostics (exception class, message, `ex-data`, root cause, and trimmed stack trace) directly to stderr without interning error globals.
- **Quick human one-liners (`bb repl --connect`):** Contributors on Babashka `>= 1.13.232` can also use `bb repl --connect <port> -e '(+ 1 2)'` (or `bb repl --connect -e '...'` in the repo root) for quick ad-hoc one-line evaluations. `bb scripts/nrepl.bb` uses built-in `nrepl.core` so it works across recent Babashka releases and adds worktree boundary safety, multi-target disambiguation, bounded printing, timeouts, and structured error formatting.

### Optional accelerator: connected nREPL MCP or editor client
When an editor client (CIDER, Calva, Conjure) or an optional connected nREPL MCP server is already attached to a running JVM, you may use its persistent session directly. **Keep REPL lifecycle outside MCP** — never rely on an MCP server to auto-start, supervise, or restart JVMs. Keeping lifecycle outside any MCP server keeps worktree boundaries explicit, avoids hidden background processes, and ensures editor, Babashka, and agent clients share the exact same intentionally started JVM.

In persistent sessions (editor or optional nREPL MCP), `*1`, `*2`, `*3`, and `*e` persist across calls; cap collection printing (`(set! *print-length* 100)` / `(set! *print-level* 20)` or bounded `take`/`count`) so lazy sequences never hang an evaluation.

### Concrete CLI fallbacks (no live REPL running)
When no JVM nREPL is listening (and you do not need to start one):
- **JVM Clojure / Polylith fallback:** Run targeted brick or project tests directly via Polylith (`clojure -M:poly test brick:<brick>` or `clojure -M:poly test project:app :project`), or evaluate a focused one-shot expression with `clojure -M:dev:test -e "(require 'app.some-service.core.logic) ..."` from the repository root.
- **ClojureScript (`shadow-cljs`) fallback:** Run `npx shadow-cljs watch <build-id>` to compile incrementally on save and attach directly via `npx shadow-cljs cljs-repl <build-id>`, or run `npx shadow-cljs compile <build-id>` for a one-shot build check.

---

## 2. JVM Clojure nREPL Discovery & Startup Modes

Always look for an already-running server inside the current worktree before starting another one:

1. **Worktree-bounded `.nrepl-port` discovery (`bb scripts/nrepl.bb discover`):**
   - Discovery is strictly bounded to the current repository/worktree root and checks only `<repo-root>/.nrepl-port` (`brick`) and `<repo-root>/projects/app/.nrepl-port` (`app`) via read-only `127.0.0.1` TCP probing. It never walks parent directories above the worktree root, never auto-starts a JVM, and never deletes or mutates stale `.nrepl-port` files.
   - When exactly one worktree target is live, `bb scripts/nrepl.bb eval` connects automatically. When **both** `brick` and `app` are live simultaneously, `eval` fails fast listing both targets and ports so you must choose explicitly with `--target brick`, `--target app`, or `--port <n>`.
2. **Choose the right JVM startup mode if none is running:**
   - **Lightweight brick-level nREPL (default for pure logic, schemas, reducers, and brick tests):**
     ```sh
     clojure -M:dev:test:nrepl
     ```
     Uses the root `deps.edn` `:nrepl` alias (`nrepl.cmdline --bind 127.0.0.1`) with all `:dev` and `:test` brick paths on the classpath and automatically writes `.nrepl-port` in the repository root.
   - **Full-app loopback nREPL (for live Grain system, Event Store, read models, HTTP routes, and `tools/catalog`):**
     ```sh
     (cd projects/app && NREPL_PORT=7888 clojure -M:run)
     ```
     Starts the full `web-api` application on `127.0.0.1:8080`, binds an nREPL server on `127.0.0.1:7888`, installs Grain's `ai.obney.grain.code-agent-tools.interface` in `dev` mode, automatically writes `projects/app/.nrepl-port` on start (recording the actual bound port, including for ephemeral `NREPL_PORT=0`), and removes `projects/app/.nrepl-port` on clean stop or failed startup. Because `<repo-root>/.nrepl-port` (`brick`) and `projects/app/.nrepl-port` (`app`) remain disjoint, both REPLs can run concurrently; `bb scripts/nrepl.bb eval` connects automatically when only one is live, and requires explicit `--target brick` or `--target app` disambiguation when both are live:
     ```sh
     bb scripts/nrepl.bb eval -e "(do (require 'ai.obney.grain.code-agent-tools.interface) (ai.obney.grain.code-agent-tools.interface/invoke-query {:query/name :status/ping}))"
     # When both brick and app REPLs are live simultaneously:
     bb scripts/nrepl.bb eval --target app -e "(do (require 'ai.obney.grain.code-agent-tools.interface) (ai.obney.grain.code-agent-tools.interface/invoke-query {:query/name :status/ping}))"
     ```

---

## 3. Develop REPL-First, Inspect Without `println`

Even when a change looks obvious from reading code, confirm it in the live session before editing files:

1. **Discover before writing:** Ask the running image rather than guessing signatures or registry names:
   ```clojure
   (require '[clojure.repl :as repl])
   (repl/doc clojure.string/split)
   (repl/source app.status-service.interface/status)
   (repl/dir app.user-service.interface)
   (repl/apropos "normalize")
   (meta #'app.jwt.interface/claims)
   (macroexpand-1 '(...))
   ```
   When connected to the full dev app, load the service's public interface namespace before inspecting Grain declarations with `ai.obney.grain.code-agent-tools.interface/catalog`.
2. **Reproduce with real inputs:** Require the target namespace and call the function, command, query, or read-model reducer directly. Look at the actual return value rather than assuming it.
3. **Inspect instead of scattering `println`:**
   - Do not edit source files just to add `println`, `prn`, or `tap>` statements.
   - **Stateless `bb` vs. persistent sessions:** Each `bb scripts/nrepl.bb eval` call runs in a fresh stateless session, so `*1` and `*e` do **not** persist across separate `bb` calls (they persist only in persistent editor or optional nREPL MCP sessions). Instead, `bb scripts/nrepl.bb eval` immediately prints structured exception class, message, `ex-data`, root cause, and a trimmed stack trace to stderr on failure.
   - In a persistent session, you can also inspect `*e`, `(ex-message *e)`, `(ex-data *e)`, and `(ex-cause *e)` directly.
   - To inspect intermediate values inside a function (in either stateless `bb` or persistent sessions), redefine the function **in the live JVM only** with a temporary capture `(def req* req)` (without editing the file), trigger the call, inspect `req*`, and then reload the clean definition from disk. Never commit capture `def`s.
4. **Iterate in the REPL, then write to disk:** Test candidate implementations interactively until edge cases pass, then write the clean edit to the file and reload that namespace.

---

## 4. Reload Discipline & Restart Boundaries

### Reload only edited namespaces
After editing a file on disk, reload **only** the edited application namespace (and any direct test namespace you changed):

```clojure
(require 'app.user-service.core.logic :reload)
(require 'app.user-service.interface-test :reload)
(clojure.test/run-tests 'app.user-service.interface-test)
```

Avoid `:reload-all` across the entire dependency tree — reloading third-party or Grain runtime namespaces can clobber active registries, protocols, or connections.

### What survives a reload (and when you MUST restart)
Reloading a namespace updates vars in place, but:
- **Deleted `def`/`defn` vars linger** in the running JVM until restart.
- **Redefining `defrecord`/`deftype`/`defprotocol`** creates new classes; existing instances no longer satisfy the newly compiled protocol.
- **Closures captured at startup** (expanded Pedestal routes, interceptors, running processors, or periodic triggers) keep holding the old function values.

**Restart or rebuild routes whenever:**
- Any Grain declaration or registration changes (`defevent`, `defcommand`, `defquery`, `defreadmodel`, `defprocessor`, `defperiodic`, or `event_model.clj` — macros register on namespace load).
- HTTP routing, Pedestal interceptors, Datastar route tables, CSP headers, or `bases/web-api` wiring changes.
- A namespace fails to reload cleanly, a `defrecord`/`defprotocol` changed, or you removed a var and want to prove nothing still references it.

For the full-app nREPL, restart the `clojure -M:run` process cleanly (or stop/start via `app.web-api.core/stop` and `app.web-api.core/start`) so SQLite event history replays into a fresh disposable LMDB cache and routes rebuild from scratch.

---

## 5. ClojureScript (`shadow-cljs`) Watch & CLJS REPL Workflow

Follow the official [shadow-cljs User's Guide](https://shadow-cljs.github.io/docs/UsersGuide.html) strictly for all client-side ClojureScript work under `src/app/<component>/client/`.

Grain Starter defines three builds in `shadow-cljs.edn` (backed by the `:cljs` alias in `deps.edn`):
- `auth-sign-in` (`components/user-service/src/app/user_service/client/auth_sign_in.cljs`)
- `umami-analytics` (`components/analytics-umami/src/app/analytics_umami/client/umami_analytics.cljs`)
- `webmcp` (`components/ui-agent-sdk/src/app/ui_agent_sdk/client/webmcp.cljs`)

### Interactive watch & CLJS REPL loop
1. **Start `shadow-cljs watch`** for the target build (ensuring `npm install` has been run once per clone):
   ```sh
   npx shadow-cljs watch auth-sign-in
   # or: npx shadow-cljs watch umami-analytics
   # or: npx shadow-cljs watch webmcp
   ```
   Open the page in a browser (with the Grain app running) so the watched build connects a JS runtime.
2. **Option A — Attach via nREPL (`.shadow-cljs/nrepl.port`):**
   - Discover the shadow-cljs nREPL port in `.shadow-cljs/nrepl.port` (written automatically while `shadow-cljs watch` or `shadow-cljs server` is running).
   - Connect your nREPL MCP or client to that port, then switch the session into the target CLJS build:
     ```clojure
     (shadow.cljs.devtools.api/nrepl-select :auth-sign-in)
     ;; or :umami-analytics or :webmcp
     ```
   - Evaluate ClojureScript forms directly against the live browser tab (e.g. DOM queries, signal/event helpers, namespace functions).
   - Return the nREPL session back to JVM Clojure with:
     ```clojure
     :cljs/quit
     ```
3. **Option B — Direct CLI fallback (`shadow-cljs cljs-repl`):**
   ```sh
   npx shadow-cljs cljs-repl auth-sign-in
   # or: npx shadow-cljs cljs-repl umami-analytics
   # or: npx shadow-cljs cljs-repl webmcp
   ```
   Exit the CLJS REPL prompt with `:cljs/quit`.

### Mandatory release compilation before final checks
Development watch output is unoptimized and must never be left behind as the committed asset. After finishing `.cljs` edits, always rebuild optimized release bundles:

```sh
npm run cljs:release
```

This compiles `auth-sign-in`, `umami-analytics`, and `webmcp` into each component's `resources/web-api/public/assets/` directory.

---

## 6. Grain Event Modeling Durability & State Hygiene

REPL ergonomics must never violate `.agents/skills/event-modeling-patterns/SKILL.md` (*"What is left on disk after a shutdown?"*):

- **Event Store is the sole durable source of truth on disk:** Persist all domain facts and `:grain/todo-processor-checkpoint` records in the Event Store (SQLite/Postgres). Treat version-1 LMDB read-model projections as disposable derived caches rebuilt from event history on restart.
- **No Integrant reload lifecycle in services:** Unlike `jolt-watch`, Grain Starter services and components do not use Integrant lifecycle hooks (`after-ns-reload`, `suspend-key!`, `resume-key`) to manage hot-reloaded state. All application assembly lives strictly in `bases/web-api`.
- **No `defonce` mutable application state:** Never add `defonce` mutable atoms in application components to carry queues, workflow state, caches, or system handles across reloads (an ephemeral in-process `atom` is prohibited unless explicitly justified in `docs/adr/`).

---

## 7. Mandatory Cold Verification Before Finishing

A warm REPL session can hide missing `:require`s, deleted vars that stayed interned, stale definitions, or uncompiled CLJS assets. Never declare work done solely on REPL evaluations:

1. **Inspect your diff:** Verify no temporary capture `def`s, debug prints, or stray files remain on disk.
2. **Compile CLJS release bundles (if any `.cljs` changed):**
   ```sh
   npm run cljs:release
   ```
3. **Run cold Polylith tests and workspace checks in a fresh process:**
   ```sh
   clojure -M:poly test brick:<brick>       # fast cold check for touched brick(s)
   clojure -M:poly test project:app :project
   clojure -M:poly test :all                # full cold verification gate
   ./scripts/lint.sh
   clojure -M:poly check
   clj-kondo --lint bases components projects development
   ```

For non-obvious bugs, flaky tests, or regressions discovered during REPL iteration, switch to the [`clj-debug`](../clj-debug/SKILL.md) skill.
