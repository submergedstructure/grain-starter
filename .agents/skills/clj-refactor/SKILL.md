---
name: clj-refactor
description: >-
  Audit and refactor JVM Clojure and ClojureScript modules in Grain Starter to
  separate mechanism from policy while respecting Polylith brick interfaces,
  Grain's core/logic.clj vs. declaration/views.clj split, service ownership
  (decide-new-or-existing-service), and base-change gates
  (reconsider-base-change).
---

<!-- Adapted from clj-refactor in jlt-commons/jolt-skills (EPL-2.0; see
     ../JOLT-SKILLS-LICENSE), originally from humorless/clj-native-agent
     (MIT). -->

# Clojure & ClojureScript Refactoring: Separate Mechanism from Policy

Use this skill when a JVM Clojure or ClojureScript (`.clj`, `.cljc`, `.cljs`) module has become hard to reason about, hard to test without spinning up infrastructure, or tangled across domain rules and technical plumbing.

---

## 1. Core Principle: Mechanism vs. Policy

Separate **how** work is executed (**mechanism**) from **what** rules or decisions govern it (**policy**):

- **Mechanism (reusable, parameterized, rule-agnostic):**
  - Transport, serialization, protocol adapters (`AuthProvider`, `EmailSender`, `TurnstileVerifier`, `AnalyticsProvider`), HTTP/Datastar dispatch, DOM event wiring in `.cljs`, retry plumbing, pagination, and pure data-pipeline utilities.
  - Mechanism takes explicit inputs, callbacks, or policy data; it should not hardcode business thresholds, tenant rules, authorization rules, or product-specific branching.
- **Policy (explicit, domain-owned, data-driven):**
  - Validation rules, eligibility checks, state transitions, authorization decisions, retry/backoff schedules, URL/query sanitization rules, and UI visibility/confirmation policies.
  - Express policy as pure functions or declarative data tables validated with concrete Malli schemas so rules can be tested directly in milliseconds without HTTP servers, browsers, or external providers.

### Common smells to audit in Clojure & ClojureScript
- **Business rules buried inside handlers or adapters:** Validation, normalization, or state-transition rules written inline inside `core/commands.clj`, `core/queries.clj`, `core/processors.clj`, HTTP handlers, or provider implementations instead of pure helpers in `core/logic.clj`.
- **View templates making domain decisions:** `views.clj` computing eligibility, permissions, or derived state instead of receiving prepared view data from a query or pure `core/logic.clj` helper.
- **Hardcoded policy inside CLJS DOM plumbing:** Client-side `.cljs` code under `src/app/<component>/client/` interleaving DOM queries/event listeners with pure state, query-parameter filtering, or confirmation policy logic that could be extracted into pure functions.
- **Leaky provider abstractions:** A consumer brick branching on a concrete backend (`:stytch`, `:resend`, `:umami`) instead of coding against the provider-neutral protocol interface supplied by `bases/web-api`.
- **Boolean flag proliferation:** Functions accumulating opaque boolean flags (`allow-foo?`, `skip-bar?`, `legacy?`) instead of taking an explicit options map or policy data structure.

---

## 2. Grain Starter Architectural Boundaries (Mandatory)

Refactoring suggestions **must never violate** Grain Starter's Polylith and Grain architecture:

1. **Respect Polylith brick interfaces:**
   - Cross brick boundaries strictly through each brick's public `interface` namespace (`app.<brick>.interface` / `interface/schemas.clj`).
   - Keep `interface.clj` thin (forwarding calls and public schemas only; `scripts/lint_logic_files.bb` enforces this). Never require another brick's `core.*` namespaces directly.
   - Verify workspace boundaries after every move with `clojure -M:poly check`.
2. **Respect Grain's internal service split:**
   - **`core/logic.clj`:** Put all pure backend calculations, domain policy, and data transformations in the service's single `core/logic.clj` (zero Grain runtime dependencies; enforced by `scripts/lint_logic_files.bb` and `scripts/lint_grain_logic.bb`).
   - **Declaration files (`core/commands.clj`, `core/events.clj`, `core/read_models.clj`, `core/queries.clj`, `core/processors.clj`, `core/periodic_tasks.clj`, `core/event_model.clj`):** Keep these focused on Grain runtime declarations, schema wiring, optimistic concurrency, and delegating calculations to `core/logic.clj`.
   - **`views.clj`:** Keep all pure Datastar HTML/Hiccup rendering and Starbase component composition in the service's single `views.clj` (`scripts/lint_view_files.bb`).
   - **Client-side ClojureScript (`src/app/<component>/client/*.cljs`):** Keep browser-side mechanism/policy helpers inside the owning component's `.cljs` namespace(s) and rebuild release assets with `npm run cljs:release`.
3. **Service-boundary gate (`decide-new-or-existing-service`):**
   - Never split an existing service into a new `*-service` component (or move domain behaviour across services) during a refactor without running [`decide-new-or-existing-service`](../decide-new-or-existing-service/SKILL.md) first and updating `scripts/lint_service_components.bb` only when the new boundary is approved.
4. **Base-change gate (`reconsider-base-change`):**
   - Never push component-owned policy or reusable helpers into `bases/web-api`. Bases assemble adapters, transport, and lifecycle only.
   - If a refactor requires touching any file under `bases/`, follow [`reconsider-base-change`](../reconsider-base-change/SKILL.md): extract component-owned work out of `bases/` first, and obtain explicit human review/approval for any remaining minimal base wiring change.
5. **Preserve persisted names & Event Modeling invariants:**
   - Never rename persisted Grain event keywords, version-1 read model names, or processor checkpoint identifiers as part of a pure refactor.
   - Never introduce `declare`, `requiring-resolve`, stray comments, `(comment ...)` forms, debug prints, or mutable `defonce` application-state atoms during refactoring.

---

## 3. Safe Refactoring Workflow

1. **Map impact first (`clj-lsp`):** Use [`clj-lsp`](../clj-lsp/SKILL.md) to inspect all references, callers, and namespace dependencies across `.clj`, `.cljc`, and `.cljs` before moving or splitting functions.
2. **Ensure a green behavioural safety net:** Run the owning Polylith brick or project tests (`clojure -M:poly test brick:<brick>` or `clojure -M:poly test project:app :project`) before editing. Add targeted tests for extracted pure policy functions under `components/<brick>/test/...`.
3. **Extract pure policy from mechanism in small steps:**
   - Pull pure domain decisions into `core/logic.clj` (JVM) or pure helper functions (CLJS).
   - Keep Grain declaration files (`core/commands.clj`, `core/queries.clj`, `core/processors.clj`, `core/read_models.clj`) and DOM/HTTP adapters thin and explicit.
   - Order functions bottom-up so `declare` is never needed.
4. **Iterate in the REPL (`clj-nrepl`) & review style (`clj-style`):**
   - Reload only edited namespaces in the REPL (`clj-nrepl`) to confirm behaviour on real inputs.
   - Check the resulting diff against [`clj-style`](../clj-style/SKILL.md) and `AGENTS.md`.
5. **Compile CLJS (if touched) & run cold verification:**
   ```sh
   npm run cljs:release   # whenever any .cljs file changed
   ./scripts/lint.sh
   clojure -M:poly check
   clj-kondo --lint bases components projects development
   clojure -M:poly test :all
   ```
