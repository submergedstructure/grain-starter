---
name: clj-nrepl
description: >-
  Workflow-first, MCP-agnostic REPL-driven development for JVM Clojure and
  shadow-cljs ClojureScript in Grain Starter — discover running nREPL servers
  via .nrepl-port or .shadow-cljs/nrepl.port, evaluate and inspect before
  editing, reload only edited namespaces, restart on Grain registration or
  routing changes, and finish with cold Polylith and cljs:release verification.
---

<!-- Adapted from jolt-nrepl and jolt-watch in jlt-commons/jolt-skills
     (EPL-2.0; see ../JOLT-SKILLS-LICENSE). -->

# Clojure & ClojureScript nREPL Workflow for Grain Starter

Use a live REPL to test hypotheses, inspect values, and shape changes before writing files. This skill is **workflow-first and MCP-agnostic**: use whichever nREPL MCP server is connected in your environment first, and fall back cleanly to Polylith and `shadow-cljs` CLI commands when no nREPL MCP tool is available.

---

## 1. Connect or Choose a Fallback

### Primary path: connected nREPL MCP
When an nREPL MCP tool is available in your session, keep one persistent connection per runtime (JVM Clojure or `shadow-cljs`). Vars, loaded namespaces, and evaluation results (`*1`, `*2`, `*3`, `*e`) persist across calls with zero JVM startup cost.

Always cap output when printing collections (`(set! *print-length* 100)` / `(set! *print-level* 20)` or bounded `take`/`count`) so lazy sequences never hang an evaluation.

### Concrete CLI fallbacks (no nREPL MCP connected)
When no nREPL MCP server is attached:
- **JVM Clojure / Polylith fallback:** Run targeted brick or project tests directly via Polylith (`clojure -M:poly test brick:<brick>` or `clojure -M:poly test project:app :project`), or evaluate a focused one-shot expression with `clojure -M:dev:test -e "(require 'app.some-service.core.logic) ..."` from the repository root.
- **ClojureScript (`shadow-cljs`) fallback:** Run `npx shadow-cljs watch <build-id>` to compile incrementally on save and attach directly via `npx shadow-cljs cljs-repl <build-id>`, or run `npx shadow-cljs compile <build-id>` for a one-shot build check.

---

## 2. JVM Clojure nREPL Discovery & Startup Modes

Always look for an already-running server before starting another one:

1. **Discover `.nrepl-port`:** Check for `.nrepl-port` in the workspace root (or nearest parent directory) and verify the port is listening on `127.0.0.1` (ignore stale port files from dead processes).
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
     Starts the full `web-api` application on `127.0.0.1:8080`, binds an nREPL server on `127.0.0.1:7888`, and installs Grain's `ai.obney.grain.code-agent-tools.interface` in `dev` mode. Connect your nREPL MCP or client directly to `127.0.0.1:7888` (note: `clojure -M:run` starts `nrepl.server/start-server` on `NREPL_PORT` without writing `.nrepl-port`, so pass the host/port explicitly or use a local `.nrepl-port` if your client requires it).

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
   - For an exception, inspect `*e`, `(ex-message *e)`, `(ex-data *e)`, and `(ex-cause *e)`.
   - To inspect intermediate values inside a function, redefine the function **in the REPL session only** with a temporary capture `(def req* req)` (without editing the file), trigger the call, inspect `req*`, and then restore the clean definition from disk. Never commit capture `def`s.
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
