---
name: clj-lsp
description: >-
  Workflow-first, MCP-agnostic structural Clojure and ClojureScript (.clj,
  .cljc, .cljs) navigation, impact analysis, diagnostics, syntax checking, and
  safe refactoring using clojure-lsp (MCP or CLI) paired with clj-kondo,
  ./scripts/lint.sh, and clojure -M:poly check while strictly honouring Grain
  Starter's ban on declare.
---

<!-- Adapted from jolt-lsp in jlt-commons/jolt-skills (EPL-2.0; see
     ../JOLT-SKILLS-LICENSE). -->

# Structural Clojure & ClojureScript Analysis with `clojure-lsp` and `clj-kondo`

Use this skill for symbol-aware navigation, impact analysis, static diagnostics, syntax checking, and safe cross-file refactors across `.clj`, `.cljc`, and `.cljs` in Grain Starter. This skill is **workflow-first and MCP-agnostic**: prefer a connected `clojure-lsp` MCP server when present, and fall back directly to `clojure-lsp` CLI subcommands plus `clj-kondo`, `./scripts/lint.sh`, and `clojure -M:poly check` otherwise.

---

## 1. Tooling Paths (MCP-First with Concrete CLI Fallbacks)

### Primary path: connected `clojure-lsp` MCP
When a `clojure-lsp` MCP server is available in your session, use its indexed semantic operations directly (definition lookup, find references, document/workspace symbols, diagnostics, rename, clean-ns, and code actions) across JVM Clojure (`.clj`), shared code (`.cljc`), and `shadow-cljs` ClojureScript (`.cljs`).

### Concrete CLI fallbacks (no `clojure-lsp` MCP connected)
When no `clojure-lsp` MCP tool is attached, run the `clojure-lsp` CLI directly from the repository root alongside Grain Starter's standard static verification stack:

```sh
clojure-lsp diagnostics --project-root .
clojure-lsp clean-ns --project-root . --dry
clj-kondo --lint bases components projects development
./scripts/lint.sh
clojure -M:poly check
```

If `clojure-lsp` is not installed locally, `clj-kondo --lint bases components projects development` (using `.clj-kondo/config.edn` Grain macro hooks), `./scripts/lint.sh`, and `clojure -M:poly check` remain the authoritative static checks, paired with live introspection via [`clj-nrepl`](../clj-nrepl/SKILL.md).

---

## 2. Core Structural Workflows (`.clj`, `.cljc`, `.cljs`)

### 1. Structural navigation
- Jump to definitions, workspace symbols, and namespace outlines instead of scanning files with brittle text regexes.
- Trace Grain features end-to-end across Polylith boundaries: `bases/web-api` route/wiring → `components/<service>/src/app/<service>/interface.clj` → `core/commands.clj` / `core/queries.clj` / `core/read_models.clj` / `core/processors.clj` / `core/logic.clj` / `views.clj` → `src/app/<component>/client/*.cljs`.

### 2. Impact & reference analysis
- Before changing a function signature, schema key, protocol method, or Polylith `interface` var, query **all references and callers** across `bases/`, `components/`, `projects/`, and `development/`.
- Remember that Grain keywords (event names, command names, query names, read-model names, and Datastar signal/DOM IDs) may also be referenced across `event_model.clj`, `app.allium` trace links, `views.clj`, and `.cljs` client scripts—check keyword references and test suites before changing names.

### 3. Diagnostics & static analysis
Run structural diagnostics before and after edits:
- **`clojure-lsp` diagnostics** (via MCP or `clojure-lsp diagnostics`) for unresolved symbols, unused requires, arity mismatches, and CLJS interop warnings across `.clj`, `.cljc`, and `.cljs`.
- **`clj-kondo --lint bases components projects development`** to validate all Polylith bricks and development namespaces with Grain's custom hooks in `.clj-kondo/config.edn`.
- **`./scripts/lint.sh`** to enforce every Grain Starter repository invariant (including `scripts/lint_no_debug_prints.bb`, `scripts/lint_no_declare.bb`, `scripts/lint_explicit_dependencies.bb`, `scripts/lint_code_comments.bb`, `scripts/lint_no_any_schemas.bb`, `scripts/lint_logic_files.bb`, `scripts/lint_view_files.bb`, `scripts/lint_event_modeling.bb`, and `scripts/lint_service_components.bb`).
- **`clojure -M:poly check`** to verify Polylith brick interfaces, component dependencies, and project wiring.

### 4. Syntax & structural checking
- Verify balanced delimiters, valid reader conditionals (`#?(:clj ... :cljs ...)`), and clean namespace forms (`clojure-lsp clean-ns`) without evaluating side effects.
- Always inspect `clean-ns` diffs carefully so Grain registration side-effect requires (namespaces required solely so `defevent`, `defcommand`, `defquery`, `defreadmodel`, `defprocessor`, or `defperiodic` register on load) are not inadvertently stripped when required for registration.

### 5. Safe structural refactors
- Prefer semantic **rename**, **extract function**, **move form**, and **clean-ns** actions over manual search-and-replace so shadowed locals, namespace aliases, and `.cljc`/`.cljs` references stay consistent.
- Never rename persisted Grain event keywords, version-1 read-model names, or processor checkpoint identifiers without an intentional migration plan.
- When moving code across Polylith bricks or Grain files, respect `core/logic.clj`, `views.clj`, thin `interface.clj`, [`decide-new-or-existing-service`](../decide-new-or-existing-service/SKILL.md), and [`reconsider-base-change`](../reconsider-base-change/SKILL.md).

---

## 3. Strict Ban on `declare` (Grain Starter Rule)

Grain Starter **strictly bans `declare`** across application, test, development, and tooling code (`AGENTS.md` and `scripts/lint_no_declare.bb`).

- **Never introduce or retain cycle-breaking `declare` forms** when extracting functions, reordering helpers, or running automated LSP code actions (such as "declare var" or cycle-breaking refactors).
- Instead of `declare`:
  - Order helper functions bottom-up so every function is defined before use.
  - Use local `letfn` for mutually recursive local helpers.
  - Use `recur` for self-recursion.
  - Pass functions explicitly as arguments when decoupling callers from callbacks.

---

## 4. Verification & Cross-Skill Loop

After any structural edit or refactor:

1. If any `.cljs` source under `src/app/<component>/client/` changed, rebuild optimized bundles:
   ```sh
   npm run cljs:release
   ```
2. Run the full static and cold workspace checks:
   ```sh
   clj-kondo --lint bases components projects development
   ./scripts/lint.sh
   clojure -M:poly check
   clojure -M:poly test :all
   ```
3. Pair `clj-lsp` with:
   - [`clj-nrepl`](../clj-nrepl/SKILL.md) for live evaluation and REPL-first verification.
   - [`clj-style`](../clj-style/SKILL.md) for static style and repository-policy review.
   - [`clj-refactor`](../clj-refactor/SKILL.md) for mechanism vs. policy separation.
   - [`clj-debug`](../clj-debug/SKILL.md) when static analysis reveals a non-obvious runtime or test failure.
