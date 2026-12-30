---
name: clj-style
description: >-
  Grain-Starter-adapted static code review and style guide for JVM Clojure and
  shadow-cljs ClojureScript (.clj, .cljc, .cljs) across diffs, directories, or
  the whole workspace — prioritizing AGENTS.md, ./scripts/lint.sh, strict Malli
  schemas, JUL logging, Event Modeling durability, Polylith test layout, and
  cljs:release bundle freshness.
---

<!-- Adapted from jolt-style in jlt-commons/jolt-skills (EPL-2.0; see
     ../JOLT-SKILLS-LICENSE), itself adapted from clojure-agent-starter
     (MIT, JoinIn AI). -->

# Clojure & ClojureScript Static Style Review for Grain Starter

Review Clojure and ClojureScript code (`.clj`, `.cljc`, and `.cljs`) against [references/style-guide.md](references/style-guide.md) and Grain Starter's repository rules. Use this skill when auditing a git diff, a specific brick/directory, or the full workspace before committing or merging.

---

## 1. Precedence Order (Non-Negotiable)

Whenever a generic Clojure preference conflicts with repository rules, **Grain Starter's rules always win**:

1. **`AGENTS.md` and automated repository lints (`./scripts/lint.sh`, `clojure -M:poly check`, `clj-kondo --lint bases components projects development`)** are authoritative. Never recommend a change that violates a repo lint.
2. **Grain & Event Modeling architecture** (`.agents/skills/event-modeling-patterns/SKILL.md`, `app.allium`, and service `event_model.clj` files) governs where logic, declarations, state, and views live.
3. **[references/style-guide.md](references/style-guide.md)** governs idiomatic Clojure and ClojureScript readability, data flow, and maintainability within those boundaries.

---

## 2. Choose the Review Scope

Pick the narrowest scope that matches the task:

- **Diff review (default for feature or PR checks):**
  ```sh
  git diff -- '*.clj' '*.cljc' '*.cljs'
  git diff --cached -- '*.clj' '*.cljc' '*.cljs'
  ```
- **Directory or brick review:** Inspect a touched Polylith brick or directory (for example `components/<service>/src`, `components/<service>/test`, `bases/web-api`, or `projects/app`).
- **Workspace review:** Audit all `.clj`, `.cljc`, and `.cljs` files across `bases/`, `components/`, `projects/`, and `development/`.

Before reading line by line, run the automated baseline so mechanical violations are caught immediately:

```sh
./scripts/lint.sh
clojure -M:poly check
clj-kondo --lint bases components projects development
```

---

## 3. Grain-Starter-Specific Review Checklist

Check every touched `.clj`, `.cljc`, and `.cljs` file against these repository invariants (full rationale and examples live in [references/style-guide.md](references/style-guide.md)):

1. **Strict Malli schemas (`scripts/lint_no_any_schemas.bb`):**
   - Reject `:any`, `:some`, `any?`, `some?`, generic container predicates (`map?`, `vector?`, `coll?`, `set?`, `seq?`, `sequential?`, `seqable?`, `associative?`, `indexed?`, `list?`, `empty?`), and unconstrained `:map`, `:map-of`, `:vector`, `:set`, `:sequential`, `:seqable`, or `:every`.
   - Use concrete Malli types (`[:map {:closed true}]` for `{}`), keep named service input schemas in `interface/schemas.clj`, and keep payload/state/result schemas on their owning events and keyed read models.
2. **Structured JUL logging & debug-print hygiene (`scripts/lint_no_debug_prints.bb`):**
   - Use `java.util.logging` (JUL) for operational logging in JVM code.
   - Flag any stray `println`, `prn`, `tap>`, `clojure.core/println`, `cljs.core/println`, or `js/console.log` in application `src/` (`bases/*/src`, `components/*/src`, `projects/*/src`). Interactive inspection belongs in the REPL (`clj-nrepl`), not in committed `src/` files (`development/` and tests remain exempt).
3. **Event Modeling durability & state hygiene (`scripts/lint_event_modeling.bb`):**
   - Treat the Event Store as the sole durable source of truth on disk and version-1 LMDB read models as disposable derived caches.
   - Reject top-level `defonce` mutable application-state atoms (and any mutable in-process `atom` affecting application behaviour) unless explicitly justified in `docs/adr/` as ephemeral single-node streaming, caching, or anti-abuse state.
   - Keep `defquery` strictly read-only and `defcommand` pure (no Command→Command, no raw `es/append`, no irreversible pre-commit external mutations without durable cleanup).
4. **Repository comment & scratch-form policy (`scripts/lint_code_comments.bb`):**
   - Use docstrings and standalone framed section headers (`;; --- Section ---` or `;; === Section ===`, max 60-character title) for Clojure documentation.
   - Never add stray inline comments, never leave bottom `(comment ...)` rich-comment blocks in application `src/` (all `(comment ...)` forms are rejected), and keep reader discards (`#_`) strictly inside `development/`.
5. **Namespace & dependency discipline (`scripts/lint_no_declare.bb`, `scripts/lint_explicit_dependencies.bb`):**
   - Use explicit `:require` dependencies; never use `requiring-resolve` or `declare`. Define helpers before callers, or use `letfn`, self-recursion, or explicit function arguments.
6. **Grain service & Polylith layout (`scripts/lint_logic_files.bb`, `scripts/lint_view_files.bb`):**
   - Keep backend calculations in `core/logic.clj`, Grain runtime access in `core/{commands,events,read_models,queries,processors,periodic_tasks,event_model}.clj`, presentation in the service's single `views.clj`, and cross brick boundaries only through `interface`.
   - Place brick tests under `components/<brick>/test/...` and cross-brick/browser tests under `projects/app/test/...`.
7. **ClojureScript (`shadow-cljs`) & release bundle freshness:**
   - Keep application-owned browser scripts in `.cljs` under `src/app/<component>/client/` rather than raw `.js`.
   - Whenever any `.cljs` file is modified, verify that `npm run cljs:release` has been run so the compiled assets under `resources/web-api/public/assets/` match the edited `.cljs` sources.
8. **Prefer well-used Clojure/CLJS libraries over raw Java/JS interop (`scripts/lint_clojure_libraries.bb`):**
   - Flag new `:import` forms (or qualified Java calls) for commonly reinvented domains (HTTP clients, URL codecs, hashing/HMAC/Base64/CSPRNG, stub HTTP servers) and raw `js/*` / npm dependencies when a mature JVM Clojure or ClojureScript library fits cleanly per [`clojure-libraries`](../clojure-libraries/SKILL.md).
   - Reject `babashka/*` dependencies in JVM `deps.edn` files (Babashka libraries belong in `scripts/*.bb` tooling only).

---

## 4. Reporting Findings & Follow-Up Workflow

Organize review feedback by priority with exact `path:line` citations:

- **Must Fix:** Violations of `AGENTS.md`, `./scripts/lint.sh`, Event Modeling invariants, Malli schema policy, or stale `.cljs` release bundles.
- **Should Fix:** Idiomatic Clojure/CLJS improvements from [references/style-guide.md](references/style-guide.md) (clarity, data flow, error handling, testability, naming).
- **Consider:** Low-risk polish suggestions that do not block merge.

### Cross-skill handoffs
- Use [`clj-nrepl`](../clj-nrepl/SKILL.md) to try proposed fixes interactively in the JVM or `shadow-cljs` REPL before editing files, then finish with cold Polylith tests.
- Use [`clj-refactor`](../clj-refactor/SKILL.md) when review reveals mixed mechanism and policy or misplaced logic across Polylith or Grain boundaries.
- Use [`clj-lsp`](../clj-lsp/SKILL.md) to inspect callers/references, check diagnostics, clean namespaces, and execute safe cross-file renames without introducing `declare`.
- Use [`clojure-libraries`](../clojure-libraries/SKILL.md) whenever a diff introduces new `:import` forms, dependencies, or raw JS/npm interop that a well-used Clojure or ClojureScript library should handle instead.
