---
name: grain-service
description: Implement or wire a feature across a Grain service’s schemas, handlers, projections and UI.
---

# Grain services

Find the service that owns the behaviour in the Event Model. Trace a nearby feature
from its declarations to the application base. Preserve registered names when moving
code. Event names are persisted, and processor names identify checkpoints.

- For writes, define each event with [`defevent`](../grain-event/SKILL.md) and implement the [command](../grain-command-handler/SKILL.md) that emits it.
- For reads, fold those events into a [keyed model](../grain-read-model/SKILL.md) and expose it through a [query](../grain-query-handler/SKILL.md). A Datastar query can render a [view](../grain-view/SKILL.md).
- For background work, use a [processor](../grain-todo-processor/SKILL.md). Use a [periodic task](../grain-periodic-task/SKILL.md) when a schedule initiates the work.

Load the service’s declaration namespaces from the application before building routes,
starting workers or verifying the [Event Model](../event-model/SKILL.md). The macros
register on load. Inspect them with [`tools/catalog`](https://github.com/jamiepratt/grain/blob/f16307eec09f4216b3affbc309db91186df323ba/docs/code-agent-tools.md#catalog).

- For REPL-first iteration across JVM Clojure and `shadow-cljs` ClojureScript (edited-namespace reloads, restarts after registration or route changes, and cold Polylith verification), follow [`clj-nrepl`](../clj-nrepl/SKILL.md).
- For non-obvious bugs, flaky tests, or regressions, follow [`clj-debug`](../clj-debug/SKILL.md) to establish a red-capable feedback loop before editing.
- For structural navigation, impact analysis, static diagnostics, and safe refactors across `.clj`, `.cljc`, and `.cljs` (without introducing `declare`), use [`clj-lsp`](../clj-lsp/SKILL.md); review diffs against [`clj-style`](../clj-style/SKILL.md) and separate mechanism from policy within Polylith and Grain boundaries using [`clj-refactor`](../clj-refactor/SKILL.md).
- Before writing `:import` forms in `.clj`/`.cljc`, adding dependencies, or reaching for raw `js/*` / npm interop in `.cljs`, consult [`clojure-libraries`](../clojure-libraries/SKILL.md) to prefer well-used JVM Clojure / ClojureScript libraries over raw Java or JS counterparts (and never add Babashka libraries to JVM `deps.edn`).
