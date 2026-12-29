---
name: clj-debug
description: >-
  Disciplined diagnosis loop for non-obvious bugs, flaky tests, and performance
  regressions in Grain Starter (JVM Clojure, Polylith, Playwright browser tests,
  and shadow-cljs ClojureScript): establish a fast red-capable feedback loop
  first, minimise the repro, rank falsifiable hypotheses, probe one variable at
  a time, and capture the fix in a regression test.
---

<!-- Adapted from jolt-debug in jlt-commons/jolt-skills (EPL-2.0; see
     ../JOLT-SKILLS-LICENSE), itself adapted from diagnosing-bugs in
     clojure-agent-starter (MIT, JoinIn AI) and Matt Pocock's skills (MIT). -->

# Diagnosing Bugs in Grain Starter

Use this discipline whenever something is broken, throwing, flaky, or unexpectedly slow and the root cause is not obvious from one read. Skip a phase only when you can state why. For nREPL discovery, reload boundaries, and `shadow-cljs` REPL mechanics, use [`clj-nrepl`](../clj-nrepl/SKILL.md); this skill defines the order of investigation.

---

## Phase 1: Build a Red-Capable Feedback Loop

Before reading deeply to build a theory or editing production code, build a tight pass/fail signal that goes **red** on *this exact bug*. Spend most of your upfront effort here.

Pick the fastest loop that exercises the real failing path (roughly in order):

1. **Live JVM REPL eval (`clj-nrepl`):** Discover a worktree-local nREPL with `bb scripts/nrepl.bb discover` (starting `clojure -M:dev:test:nrepl` or `(cd projects/app && NREPL_PORT=7888 clojure -M:run)` if needed) and run safe stateless probes with `bb scripts/nrepl.bb eval` (passing `--target brick` or `--target app` when both REPLs are live), requiring the namespace and calling the failing logic function, command, query, or read-model reducer directly with real inputs. Verdict in milliseconds.
2. **Targeted Polylith test seam:** Run the narrowest brick or project test (`clojure -M:poly test brick:<brick>` or `clojure -M:poly test project:app :project`, or run a single `deftest` var inside the REPL).
3. **`shadow-cljs` live check (client-side CLJS bugs):** Run `npx shadow-cljs watch <build-id>` (`auth-sign-in`, `umami-analytics`, or `webmcp`) and inspect the live browser runtime via `.shadow-cljs/nrepl.port` (`shadow.cljs.devtools.api/nrepl-select`) or `npx shadow-cljs cljs-repl <build-id>`.
4. **Playwright browser reproduction & HTTP checks:** For Datastar SSE patches, Starbase dialog/WebMCP interactions, CSRF/Origin headers, CSP rules, or browser-specific regressions, run the focused Playwright test under `projects/app` (or `curl` against `http://127.0.0.1:8080`).
5. **Isolated replay / harness:** Replay a captured event stream into a fresh SQLite/LMDB test fixture, run a property check for intermittent failures, use `git bisect run` when a regression appeared between known commits, or diff old vs. new output on the same input.
6. **Human-in-the-loop (last resort):** When only a human's browser, external OAuth/email provider, or local device can reproduce the failure, copy [`scripts/hitl-loop.template.sh`](scripts/hitl-loop.template.sh), customize the prompts, and run it with `sh` (zero Python/Ruby) to capture structured `KEY=VALUE` answers.

Tighten the loop once it goes red: narrow setup, assert the exact symptom (not merely "didn't throw"), pin clocks/UUIDs/temp directories, and for flaky bugs loop the trigger until reproduction is reliable.

If you cannot establish a red-capable loop, stop and report what you tried, asking for the missing fixture, log, or environment access rather than guessing.

**Phase 1 is done when** you have run one concrete eval or command that is:
- **Red-capable:** drives the real code path and fails on the exact reported symptom.
- **Deterministic** (or reproduces reliably at a high rate).
- **Fast** (seconds, not full cold rebuilds on every probe).
- **Unattended** (unless explicitly using the HITL template).

---

## Phase 2: Reproduce and Minimise

1. Run your Phase 1 loop and watch it go red. Record the exact failure output (exception class, `ex-data`, HTTP status, DOM state, or timing).
2. Create a **minimal repro** by cutting inputs, event history, headers, routes, or steps one at a time, re-running after each cut.
3. Stop when every remaining piece is load-bearing. The minimal repro both narrows your hypothesis space and becomes your regression test in Phase 5.

---

## Phase 3: Rank Falsifiable Hypotheses

Write **3 to 5 ranked hypotheses** before testing any of them. Each hypothesis must include a falsifiable prediction:

> *"If hypothesis #1 (X) is the cause, then probing/changing Y will produce observation Z."*

A theory without a concrete falsifiable prediction is a guess — sharpen it or drop it. When working interactively with a contributor, share the ranked list before probing (they can often re-rank it immediately), without blocking unnecessarily.

---

## Phase 4: Probe One Variable at a Time

Test the top-ranked hypothesis with a **one-variable probe** — never combine multiple speculative edits in one step:

1. **REPL inspection first:** Prefer live inspection over file edits — run stateless probes via `bb scripts/nrepl.bb eval` to get immediate structured exception output (class, message, `ex-data`, root cause, and trimmed stack trace) without polluting JVM globals, or inspect `*e` and `(ex-data *e)` when using a persistent editor/MCP session. Inspect event-store records, projected read-model state, or a temporary live-JVM capture `(def x* x)` inside a redefined function, then reload from disk.
2. **Targeted boundary instrumentation only when unreachable from the REPL:** When debugging async processors, browser DOM/SSE timing, or cold-boot paths where the REPL cannot reach directly, place minimal targeted logs at the single boundary separating hypotheses and tag every temporary line with a unique prefix such as `[DEBUG-a4f2]` so cleanup is a single grep.
3. **Never log everything and grep.**
4. **Performance regressions:** Do not guess from logs — measure a reproducible baseline first (e.g., `time`, `criterium`/micro-timing in the REPL, or SQLite/LMDB replay timing), then bisect one variable at a time.

Update your hypothesis ranking after each probe based on observed evidence.

---

## Phase 5: Fix and Capture a Regression Test

1. **Write a failing regression test first** at the Polylith seam that genuinely exercises the failing chain (brick test under `components/<brick>/test/...` or integration/Playwright test under `projects/app/test/...`). Watch it fail for the exact bug. If no appropriate test seam exists, report that explicitly rather than writing a shallow tautological test.
2. **Verify the fix interactively** in the REPL (or `shadow-cljs watch`), apply the clean change to the source file, and reload the edited namespace (restarting the app if Grain registration or routing changed).
3. **Watch the regression test pass**, then re-run the original **un-minimised** Phase 1 repro to confirm the end-to-end symptom is gone.

---

## Phase 6: Clean Up and Cold-Verify

Before finishing:
- Confirm the original repro no longer reproduces and the new regression test passes.
- Grep to confirm zero `[DEBUG-` logs and zero temporary capture `def`s remain anywhere in the tree.
- If any `.cljs` source changed, run `npm run cljs:release`.
- Run **cold** verification in a fresh process so warm REPL state cannot mask cold-load or registration errors:
  ```sh
  clojure -M:poly test brick:<brick>
  clojure -M:poly test project:app :project
  ./scripts/lint.sh
  clojure -M:poly check
  clj-kondo --lint bases components projects development
  ```
- State the confirmed root-cause hypothesis concisely in your final summary or commit message.
