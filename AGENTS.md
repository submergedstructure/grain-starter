# Working in Grain Starter

Use Clojure for the application and its Polylith tests, and ClojureScript (compiled with `shadow-cljs`) for application-owned client-side browser code rather than raw JavaScript. Use Babashka or shell for tooling. Python and Ruby are prohibited throughout the project, including one-off development commands, generators, test harnesses, hooks and CI.

Write the README for people discovering Grain Starter. Introduce the project and link to task-oriented guides in `docs/`. Put human how-to instructions in those guides and contributor rules in this file or the relevant project skill.

## Behaviour and service ownership

Keep exactly one Allium file in the entire workspace, `app.allium` at the repository root. Start each change by checking its relevant section. Add new behaviour to that file and use its repository-relative path for every Grain Allium trace link. Use Allium for behavioural obligations and the Grain Event Model for service topology. Validate changes with `allium check app.allium`, reconcile the delivered behaviour and run the relevant Polylith suites before finishing. For a change with no observable effect, identify the spec inspected and explain why it still holds.

Prefer the service that owns the behaviour. Review new service boundaries with the decide-new-or-existing-service skill and update the service list in `scripts/lint_service_components.bb` when a new boundary is approved. Cross brick boundaries through public interfaces. Bases assemble adapters, transport and lifecycle. Staged base changes follow the reconsider-base-change skill and require review of the exact proposal.

## Foundation components

When a foundation capability can target multiple providers or backends, define its Clojure protocol in a provider-neutral Polylith component. Consumers call that component’s public interface. Each target implements the protocol, and the base supplies the selected implementation. Exercise substitution through the same consumer in the owning Polylith suite. For example, magic-link delivery accepts an `Email` implementation, with Mailpit for local development, SES available for deployments and a recording sender in the HTTP test.

## Runtime and configuration

The `web-api` base owns Grain package coordinates, application lifecycle and HTTP wiring. Pin all Grain packages to the same Git revision in `bases/web-api/deps.edn`. When upgrading Grain, update the matching clj-kondo hooks and project skills with it. Declare each brick’s library dependencies in its own `deps.edn` and include the brick in the development workspace and each project that uses it.

Use `yogthos/config` for application configuration. Put defaults in `bases/web-api/resources/config.edn`. Read `config.core/env` at the application boundary and pass the relevant settings into each resource. In tests, use `config.core/load-env` with explicit overrides. Keep secrets in deployment configuration.

## Grain conventions

- Load the service interface before inspecting or validating its registry declarations. Define a service's named input schemas in `interface/schemas.clj`. Use concrete Malli types. Events own their payload schemas and keyed projections own their state and result schemas.
- Place declarations directly in their service's `core/` directory. Use `commands.clj`, `events.clj`, `read_models.clj`, `queries.clj`, `processors.clj`, `periodic_tasks.clj` and `event_model.clj` as needed.
- Put backend calculations in `core/logic.clj`, Grain runtime access in the matching declaration file, and pure page or fragment rendering in the service's single `views.clj`. Keep interfaces thin.
- **Keep all application read models and their subscriptions at version 1.** Rebuild affected projection caches from event history when reducers, indexes or stored shapes change. Preserve dependency-owned versions.
- Validate command inputs before invoking commands. Inspect emitted events and the resulting projection. Apply authorization to account-scoped reads and writes at the adapter boundary. Carry tenant identity in Grain's context. Live Datastar pages declare the read models they subscribe to.
- Follow [.agents/skills/clj-nrepl/SKILL.md](.agents/skills/clj-nrepl/SKILL.md) (`clj-nrepl`) for REPL-first Clojure and ClojureScript development: discover a worktree-local JVM nREPL via `bb scripts/nrepl.bb discover` (or start brick-level `clojure -M:dev:test:nrepl` / full-app loopback `(cd projects/app && NREPL_PORT=7888 clojure -M:run)`) and run safe stateless Babashka evaluations via `bb scripts/nrepl.bb eval` over `.nrepl-port` (with an optional connected nREPL MCP server as an accelerator and cold Polylith/`shadow-cljs` CLI fallbacks), reload only the edited application namespaces, and rebuild routes or restart the application when registration or wiring changes. For client-side ClojureScript, use `shadow-cljs watch` and the CLJS REPL per the [shadow-cljs User's Guide](https://shadow-cljs.github.io/docs/UsersGuide.html) (`.shadow-cljs/nrepl.port` or `npx shadow-cljs cljs-repl`), then finish with `npm run cljs:release` (when `.cljs` changed) and a cold `clojure -M:poly test` run so warm session state never hides cold-load defects.
- For non-obvious bugs, flaky tests, or performance regressions, follow [.agents/skills/clj-debug/SKILL.md](.agents/skills/clj-debug/SKILL.md) (`clj-debug`): establish a red-capable feedback loop before editing, minimise the repro, test ranked falsifiable hypotheses one variable at a time, and capture the fix in a regression test.
- For static Clojure/CLJS code review, mechanism/policy refactoring, and structural analysis across `.clj`, `.cljc`, and `.cljs`, use [.agents/skills/clj-style/SKILL.md](.agents/skills/clj-style/SKILL.md) (`clj-style`), [.agents/skills/clj-refactor/SKILL.md](.agents/skills/clj-refactor/SKILL.md) (`clj-refactor`), and [.agents/skills/clj-lsp/SKILL.md](.agents/skills/clj-lsp/SKILL.md) (`clj-lsp`) — always deferring to `AGENTS.md`, `./scripts/lint.sh`, Polylith brick interfaces, Grain's `core/logic.clj` vs. declaration/`views.clj` split, and the strict ban on `declare`.
- Before writing any `:import` form in `.clj`/`.cljc`, adding a dependency, or reaching for raw `js/*` / npm interop in `.cljs`, follow [.agents/skills/clojure-libraries/SKILL.md](.agents/skills/clojure-libraries/SKILL.md) (`clojure-libraries`) to prefer well-used, host-appropriate Clojure and ClojureScript libraries (keeping Babashka scripting libraries out of JVM `deps.edn` files; enforced by `scripts/lint_clojure_libraries.bb`).

## Event Modeling invariants

Follow [.agents/skills/event-modeling-patterns/SKILL.md](.agents/skills/event-modeling-patterns/SKILL.md) for every topology design, service implementation, and Witness review:

- **Command (`defcommand`):** Validate against internal state (declaring `:grain.event-model/reads`, `:grain.event-model/produces`, and `:grain/allium` rule links) and append only the command's own events. Never invoke another command inside `defcommand` (no Command→Command), never bypass commands with raw `es/append`, and never perform irreversible pre-commit external mutations (`AuthProvider`, `EmailSender` / Resend / SES, or external APIs) before the command commits without durable cleanup.
- **View (`defquery`):** Queries are strictly read-only — never invoke a write command or mutate durable state during a `defquery` or `GET` render.
- **Automation (`defprocessor`, `defperiodic`):** Keep strictly one owning processor per To-Do Read Model / work-item state partition, routed through an explicit To-Do Query (`read-model -> query -> todo-processor`, never `:reads #{}`). Match Grain's three processor shapes: pure `{:result/events [...]}` emission, checked internal command dispatch propagating `::anom/busy` (never checkpointing `:busy` or silently ignoring anomalies), or external I/O via `:result/effect` + `:result/checkpoint` (`:after` with idempotency keys, or explicit `:before` trade-off) with `:result/on-success`/`:result/on-failure` and never silently swallowing exceptions inside `:result/effect` (instead of imperative external I/O returning `{}`). Default `defperiodic` triggers to separate, disjoint, pure stateless `[tenant-id tick]` handlers guarded by `:result/cas` at coarse cadences (letting processors return `{}` when idle), reserving `docs/adr/`-backed idle guards strictly for high-frequency external polling.
- **Translation:** Follow `External Event/Webhook → Translator → Command → Internal Event` (external systems never write into internal Read Models; use two-step async ingestion via `Webhook → Command → RawEvent` + Automation when needed) rather than mutating read models directly or bypassing the event store.
- **On-disk durability (*"What is left on disk after a shutdown?"*):** Treat the Event Store (domain events + `:grain/todo-processor-checkpoint`) as the sole durable source of truth on disk and LMDB read models as disposable derived caches rebuilt from event history. Ban mutable in-process `atom` state affecting application behaviour unless explicitly justified in `docs/adr/` as ephemeral single-node streaming, caching, or anti-abuse state.

## Malli schema policy

Declare the contents of each application schema. The banned forms below come from the application’s [Malli 0.17.0 registry](https://github.com/metosin/malli/blob/0.17.0/src/malli/core.cljc#L2604).

- Catch-alls: `:any`, `:some`, `any?`, `some?`.
- Container predicates: `associative?`, `coll?`, `empty?`, `indexed?`, `list?`, `map?`, `seq?`, `seqable?`, `sequential?`, `set?`, `vector?`. The ban includes predicates used as schemas or directly in `:fn`.
- An open `:map` needs a declared entry. Use `[:map {:closed true}]` for exactly `{}`. A `:map-of` needs both key and value schemas. `:vector`, `:set`, `:sequential`, `:seqable` and `:every` each need an element schema. These checks also apply to nested shapes.

Tuples and sequence expressions describe their positions. For example, `[:tuple]` accepts exactly an empty vector. Field names, enum members and equality literals are data and may contain any keyword.

## UI components

Use an existing Starbase component whenever it covers the required interaction. Check both the vendored modules and the [Starbase catalog](https://starbase.zweiundeins.gmbh/). If a suitable component is missing locally, pin and vendor it. Compose components in the owning service’s `views.clj` using their documented attributes, slots and events and Grain’s Datastar bindings.

When updating Starbase or Rocket, preserve the Starbase module’s relative import of the sibling Rocket bundle. Grain emits the runtime module before the custom page head. The UI SDK [build script](components/ui-agent-sdk/build-vendor.sh) reproduces the vendored bundle with Bun 1.3.14.

Build a bespoke component only when the existing components, individually or in combination, cannot deliver a specific requirement. In that change, identify the closest library component and the behaviour it cannot provide.

A Grain view can opt a Starbase dialog into browser-agent actions with `app.ui-agent.interface/dialog`. Give the control a stable page-unique ID and explicitly declare each permitted action and its confirmation policy. Route agent actions through the existing UI handlers. Keep SDK imports and generated component references inside the browser adapter. Run the native WebMCP project test and the ordinary Chromium, Firefox and WebKit tests when changing this contract.

Write application-owned browser scripts in ClojureScript under the owning component's `src/app/<component>/client/` directory rather than hand-authoring raw `.js` files. `shadow-cljs` is configured as a project dependency via `package.json`, the `:cljs` alias in root `deps.edn`, and `shadow-cljs.edn`. After editing `.cljs` sources, rebuild the release bundles with `npm run cljs:release` (or `npx shadow-cljs release auth-sign-in umami-analytics webmcp`) and verify with `clojure -M:poly test :all`.

## Verification

Run every test suite through Polylith. The complete command is `clojure -M:poly test :all`. The [test skill](.agents/skills/test/SKILL.md) covers test placement and suite selection. Run `./scripts/lint.sh` for source checks and `clojure -M:poly check` for workspace structure. Use `clj-kondo --lint bases components projects development` for static Clojure analysis. Prove behavioural changes via the public operation and its acceptance checks.

Use explicit namespace dependencies, define functions before use and preserve event history. The lints reject `requiring-resolve`, `declare`, SQL deletion statements, unconstrained named Malli schemas, executable debug prints (`println`, `prn`, `tap>`, `js/console.log`) in application `src/` via `scripts/lint_no_debug_prints.bb` (while permitting `development/` and tests), and new replaceable Java HTTP/codec/crypto/stub-server imports or `babashka/*` JVM `deps.edn` dependencies via `scripts/lint_clojure_libraries.bb`. Use docstrings or standalone framed section headings for Clojure documentation. Reader discards belong in development code. Install the staged-content checks once per clone with `./scripts/install-hooks.sh`.
