# Grain Starter Clojure & ClojureScript Style Guide

<!-- Adapted from jolt-style/references/style-guide.md in
     jlt-commons/jolt-skills (EPL-2.0; see ../../JOLT-SKILLS-LICENSE), itself
     adapted from clojure-agent-starter (MIT, JoinIn AI). -->

This reference defines idiomatic Clojure and ClojureScript style (`.clj`, `.cljc`, and `.cljs`) for Grain Starter. Where any convention here overlaps with `AGENTS.md` or `./scripts/lint.sh`, **`AGENTS.md` and the automated repository lints take strict precedence**.

---

## 1. Namespaces, Imports & Declaration Order

- Use explicit `:require` clauses with clear `:as` aliases (`[clojure.string :as str]`, `[clojure.java.io :as io]`). Keep `:refer` lists short and explicit; avoid `:refer :all` and `:use`.
- **Never use `requiring-resolve`** (`scripts/lint_explicit_dependencies.bb`). Declare real namespace dependencies explicitly so Polylith (`clojure -M:poly check`) and `clj-kondo` can verify the dependency graph.
- **Never use `declare`** (`scripts/lint_no_declare.bb`). Order helper functions bottom-up before their callers. When mutual recursion or callbacks are genuinely needed, use local `letfn`, self-recursion (`recur`), or pass functions explicitly as parameters.
- Cross Polylith brick boundaries exclusively through the target brick's public `interface` namespace (`app.<brick>.interface` or `app.<brick>.interface.schemas`). Keep interfaces thin—forwarding vars and schema declarations rather than business logic.
- **Prefer well-used Clojure/CLJS libraries over raw `:import` / `js/*` interop:** Before adding `:import` forms or raw JS/npm dependencies, consult [`clojure-libraries`](../../clojure-libraries/SKILL.md). Never add Babashka scripting libraries (`babashka/*`, `org.babashka/*`) to JVM `deps.edn` files (`scripts/lint_clojure_libraries.bb`).

---

## 2. Comments, Docstrings & Scratch Code

Grain Starter enforces a strict comment policy via `scripts/lint_code_comments.bb`:

- **Docstrings:** Document public namespaces, functions, commands, queries, and protocols with clear docstrings explaining intent, invariants, and edge cases.
- **Framed section headers:** When a file benefits from visual grouping, use standalone framed section headers (`;; --- Helpers ---` or `;; === Section ===`, with a title up to 60 characters matching `[\p{L}\p{N}][\p{L}\p{N} &/_-]*`).
- **No stray comments:** Do not leave inline or explanatory `;` comments inside functions or after expressions—make names, data shapes, and docstrings self-explanatory instead.
- **No `(comment ...)` blocks:** Never place bottom `(comment ...)` rich-comment forms in application `src/` (or anywhere in tracked source files). Use the live REPL (`clj-nrepl`) for interactive exploration, and keep exploratory `#_` reader discards strictly inside `development/`.

---

## 3. Data Shapes & Strict Malli Schemas

Enforced by `AGENTS.md` and `scripts/lint_no_any_schemas.bb`:

- Always specify concrete Malli schemas for commands, queries, events, and keyed read models.
- Never use catch-alls (`:any`, `:some`, `any?`, `some?`) or bare container predicates (`associative?`, `coll?`, `empty?`, `indexed?`, `list?`, `map?`, `seq?`, `seqable?`, `sequential?`, `set?`, `vector?`), including inside `:fn`.
- Every open `:map` must declare at least one entry; represent an exact empty map as `[:map {:closed true}]`.
- Every `:map-of` must specify both key and value schemas; every `:vector`, `:set`, `:sequential`, `:seqable`, and `:every` must specify an element schema.
- Place a service's named input schemas in `interface/schemas.clj`. Let events own their payload schemas (`defevent`) and keyed projections own their state and result schemas (`defreadmodel`).

---

## 4. Logging & Debug-Print Hygiene

Enforced by `scripts/lint_no_debug_prints.bb` (wired into `./scripts/lint.sh` and `.githooks/pre-commit`):

- **No debug prints in application `src/`:** Never leave `println`, `prn`, `tap>`, `clojure.core/println`, `cljs.core/println`, or `js/console.log` in `bases/*/src`, `components/*/src`, or `projects/*/src` across `.clj`, `.cljc`, and `.cljs`.
- **Use `java.util.logging` (JUL):** For operational diagnostics, warnings, or errors in JVM Clojure services/adapters, use `java.util.logging.Logger` (`Level/INFO`, `Level/WARNING`, `Level/SEVERE`) with structured context rather than stdout printing.
- **Use the REPL for ad-hoc inspection:** Follow `clj-nrepl` to inspect values, exceptions (`*e`, `ex-data`), and intermediate results interactively without touching source files. Debug prints remain permitted in `development/`, brick/project tests (`*/test/`), and CLI build scripts like `projects/app/build.clj`.

---

## 5. Grain Service Layout & Event Modeling Durability

Enforced by `AGENTS.md`, `scripts/lint_logic_files.bb`, `scripts/lint_grain_logic.bb`, `scripts/lint_view_files.bb`, and `scripts/lint_event_modeling.bb`:

- **Single `core/logic.clj` per service:** Place pure backend calculations and domain rules in `components/<service>/src/app/<service>/core/logic.clj`, free of Grain runtime or I/O dependencies.
- **Declaration files:** Place Grain macros directly in `core/commands.clj`, `core/events.clj`, `core/read_models.clj`, `core/queries.clj`, `core/processors.clj`, `core/periodic_tasks.clj`, and `core/event_model.clj`.
- **Single `views.clj` per service:** Keep pure Datastar page and fragment rendering in `components/<service>/src/app/<service>/views.clj`, reusing vendored Starbase components whenever possible.
- **Version-1 read models:** Keep all application read models and subscriptions at version `1`; rebuild disposable LMDB caches from event history when reducers or shapes change.
- **On-disk durability (*"What is left on disk after a shutdown?"*):** The Event Store (domain events + `:grain/todo-processor-checkpoint`) is the sole durable source of truth on disk. Never introduce top-level `defonce` mutable application-state atoms or in-process `atom` workflow/cache state unless explicitly justified in `docs/adr/`.

---

## 6. Idiomatic Clojure & ClojureScript Expressions

- **Prefer pure data transformations:** Thread linear pipelines with `->`, `->>`, `some->`, `some->>`, `cond->`, and `as->` instead of deeply nested calls or repetitive `let` rebindings.
- **Use idiomatic destructuring:** Destructure map keys (`{:keys [tenant-id user-id]}`) and short positional tuples at function or `let` boundaries; avoid over-destructuring deeply nested structures when clarity suffers.
- **Keep functions cohesive and shallow:** Favor small, well-named pure helpers in `core/logic.clj` (or client helpers in `.cljs`) over sprawling multi-branch functions. When mechanism and policy become tangled, apply `clj-refactor`.
- **Use descriptive domain names:** Prefer kebab-case, `?` for boolean predicates, `!` for side-effecting operations, and canonical domain terms from `app.allium` and `GLOSSARY.md`.
- **Handle anomalies explicitly:** Return structured Cognitect anomalies (`::anom/incorrect`, `::anom/conflict`, `::anom/busy`, `::anom/fault`) or explicit result maps rather than silently swallowing exceptions or returning ambiguous `nil`s.
- **Avoid unnecessary reflection & allocation:** Add type hints on Java interop hot paths where `clj-kondo` or reflection warnings flag them; prefer `into`, `reduce`, and transducers when building collections cleanly.

---

## 7. ClojureScript (`shadow-cljs`) Specifics

- Author application-owned browser scripts in `.cljs` under `components/<brick>/src/app/<brick>/client/` rather than raw `.js`.
- Isolate browser DOM and JS interop (`js/document`, `js/window`, custom events) at thin boundary helpers so pure state/URL/validation helpers can be tested cleanly.
- Never leave `js/console.log`, `println`, `prn`, or `tap>` in `.cljs` application `src/` files.
- After any `.cljs` edit, run `npm run cljs:release` to regenerate the optimized bundles (`auth-sign-in`, `umami-analytics`, `webmcp`) and verify the committed assets are fresh before finishing.

---

## 8. Polylith Test Layout & Verification Style

- Place unit and brick-level tests under `components/<brick>/test/app/<brick>/...` (or `bases/<base>/test/...`), and cross-brick integration or Playwright browser tests under `projects/app/test/app/...`.
- Use deterministic clocks, IDs, temp directories, and recording/stub protocol implementations (e.g. recording `EmailSender`, local `AuthProvider`, stub `AnalyticsProvider`).
- Verify style and correctness cold—never relying solely on warm REPL state:
  ```sh
  ./scripts/lint.sh
  clojure -M:poly check
  clj-kondo --lint bases components projects development
  clojure -M:poly test :all
  ```
- Pair style review with [`clj-nrepl`](../../clj-nrepl/SKILL.md) (REPL verification), [`clj-refactor`](../../clj-refactor/SKILL.md) (mechanism/policy separation), [`clj-lsp`](../../clj-lsp/SKILL.md) (structural diagnostics and safe refactors), and [`clojure-libraries`](../../clojure-libraries/SKILL.md) (Clojure/CLJS library selection over raw Java/JS interop).
