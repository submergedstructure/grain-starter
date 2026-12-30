# Staged Subagent Prompt Templates & Handoff Schemas

Each `grain:feature` issue runs through **four isolated, fresh-context subagent stages** inside one dedicated git worktree, followed by direct sequential orchestrator integration on `main` with lightweight conditional post-merge checks (plus an optional **`conflict-resolve`** subagent and read-only **`post-merge-witness`** subagent only when a nontrivial merge conflict occurs) before the orchestrator runs `git push origin main` and closes the issue.

## Worktree-Local Handoff Directory (Zero Git Pollution)

Store all per-issue stage artifacts inside the worktree's git metadata directory so `git status` stays completely clean and `git add -A` can never commit orchestration logs:

```sh
ORCH_DIR="$(git -C "<WORKTREE_PATH>" rev-parse --git-path grain-orch)/issue-<N>"
mkdir -p "$ORCH_DIR"
```

Files written in `$ORCH_DIR`:
- `stage-1-spec.json` — written by Stage 1 (`spec-topology`)
- `stage-2-tests.json` — written by Stage 2 (`propagate-tests`)
- `stage-3-impl.json` — written by Stage 3 (`implement`)
- `stage-4-witness.json` — written by Stage 4 (`validate-witness`)
- `conflict-resolve.json` — written by optional `conflict-resolve` subagent (only when a nontrivial merge conflict occurs)
- `post-merge-witness.json` — written by optional `post-merge-witness` subagent (only after `conflict-resolve` resolves a nontrivial conflict)

Every subagent must:
1. Write its full structured record to its stage JSON file in `$ORCH_DIR`.
2. Return **only** a concise final message containing a single fenced `json` block with the exact handoff object (no sprawling prose or raw test logs) so the orchestrator's context stays flat across many parallel issues.

## Universal Subagent Guardrails (Stages 1–4)

Include this block verbatim in every Stage 1–4 prompt:

- **Git & GitHub boundary (STRICT):** Do NOT run `git commit`, `git merge`, `git rebase`, `git push`, `gh issue edit`, `gh issue comment`, or `gh issue close`. Only read the GitHub issue with `gh issue view <N> -R "<REPO>" --comments`. Stages 1–4 never mutate git history or GitHub issue state.
- **Worktree boundary (STRICT):** Work exclusively inside your assigned worktree (`<WORKTREE_PATH>`). Never read or modify files in the root checkout or any sibling worktree.
- **Repository rules:** Follow `AGENTS.md` (Clojure for app/tests, Babashka/shell for tooling, no Python/Ruby, single root `app.allium`, read models at version 1, concrete Malli schemas, explicit dependencies, no `declare` or `requiring-resolve`).
- **No self-approval on HITL gates:** Never guess past blocking spec ambiguities, unclear service ownership (`decide-new-or-existing-service`), or `bases/` edits (`reconsider-base-change`). Stop cleanly and return `"status": "needs_hitl"` with exact, actionable questions or proposals so the orchestrator can ask the user.

## Optional `conflict-resolve` Subagent Guardrails

Include this block verbatim in every `conflict-resolve` prompt (invoked only on nontrivial merge conflicts):

- **Remote & GitHub boundary (STRICT):** Do NOT run `git push`, `gh issue edit`, `gh issue comment`, or `gh issue close`. The orchestrator exclusively owns remote publishing (`git push origin main`), GitHub ownership markers, and issue closure.
- **Checkout boundary (STRICT):** Operate ONLY on `<WORKTREE_PATH>` (read-only inspection of `<BRANCH>` / `<ORCH_DIR>`) and `<ROOT_PATH>` (to sync `main`, merge `<BRANCH>`, resolve nontrivial conflicts, and run post-conflict verification). Never touch any sibling worktree.
- **No `--no-verify` & no HITL self-approval:** Never pass `--no-verify` to `git commit` or `git merge`, and never run `bb scripts/lint_base_changes.bb approve` yourself. If conflict resolution touches `bases/` and requires human approval in `<ROOT_PATH>`, stop cleanly leaving the resolution staged and return `"status": "needs_hitl"` with `base_change_proposal`.
- **Anti-cheat & clean-`main` invariant:** Never weaken or delete hashed Stage 2 tests to force post-conflict verification green. If post-conflict verification fails and cannot be fixed cleanly, restore unpushed local `main` cleanly back to `main_before_merge` (`git merge --abort` or `git reset --hard <main_before_merge>`) before returning `"status": "failed"`.
- **Repository rules:** Follow `AGENTS.md` (Clojure for app/tests, Babashka/shell for tooling, no Python/Ruby, single root `app.allium`, read models at version 1, concrete Malli schemas, explicit dependencies, no `declare` or `requiring-resolve`).

---

## Stage 1: `spec-topology` (Spec & Service Topology)

- **Dispatch:** Launch a **fresh-context subagent** in a new **isolated git worktree** branched from the orchestrator's current `main` HEAD (design/specification role).

### Prompt Template

```markdown
You are executing **Stage 1 (`spec-topology`)** for `<REPO>` issue **#<N>: <TITLE>** (<URL>).

### Objective
The GitHub issue is intentionally **purely about behaviour** (product outcomes, actors, journeys, scope, and non-goals — deliberately free of Grain or Event Modeling architecture). Your job is to convert that pure behavioural brief into:
1. Formal behavioural obligations in `app.allium`, and
2. An **Event Modeled** service topology in the owning Grain service's `event_model.clj` (mapping every behavioural journey onto the Event Modeling paradigm: Commands, Events, Read Models/Views, Automations/To-Do Processors/Periodic Tasks, Translations, and durable Event Store state) — without writing tests or production handler implementations yet.

### Required Steps
1. Discover your worktree coordinates first:
   - `WORKTREE_PATH="$(git rev-parse --show-toplevel)"`
   - `BRANCH="$(git rev-parse --abbrev-ref HEAD)"`
   - `BASE_SHA="$(git rev-parse HEAD)"`
   - `ORCH_DIR="$(git rev-parse --git-path grain-orch)/issue-<N>" && mkdir -p "$ORCH_DIR"`
2. Fetch the full issue brief:
   `gh issue view <N> -R "<REPO>" --comments`
   Read `## Outcome & User Value`, `## Actors & Desired Journeys`, `## Scope & Explicit Non-Goals`, `## Context & Settled Decisions`, `## Planned Documentation Changes (Apply During Implementation)`, any optional `## Planned Roadmap Update (Apply When Shipped)` (only if the app defines a public roadmap contract in `app.allium`), and `## Deferred to Grain`. Use any planned canonical vocabulary (`GLOSSARY.md`) and product trade-offs (`docs/adr/`) from the brief when authoring `app.allium` (deferring the actual documentation file writes to Stage 3).
3. Read `AGENTS.md`, `app.allium`, `GLOSSARY.md` (if present), `docs/adr/` (if referenced), `scripts/lint_service_components.bb`, and the affected service interfaces & `event_model.clj` files.
4. Load and follow `.agents/skills/grain/SKILL.md`, `.agents/skills/event-modeling-patterns/SKILL.md`, `elicit` / `tend`, `decide-new-or-existing-service`, `event-model-elicit` / `event-model-tend`, and `event-model`. Before finalizing `event_model.clj`, audit every new or modified Command, View, Automation, Translation, and Periodic Task flow against `emv/connection-grammar` (`read-model -> query -> todo-processor` for Automations), single-owner To-Do Read Models, disjoint triggers/automations, stateless coarse-cadence `:result/cas` `defperiodic` triggers, `External Event/Webhook → Translator → Command → Internal Event` for inbound Translation, and zero Command→Command and Query→Command arrows.
5. **HITL check before editing:** Do **not** treat the absence of commands, events, read models, processors, or architecture in the GitHub issue as missing specification — translating pure behaviour into the Event Modeling paradigm is your responsibility. Stop and return `status: "needs_hitl"` with numbered questions and `➡️` recommendations ONLY if service ownership is unclear (`decide-new-or-existing-service` → `BLOCKED`) or a genuine product/behavioural ambiguity reshapes `app.allium`.
6. Update `app.allium` (keep strictly one `.allium` file at repo root) and update the owning service's `event_model.clj` (plus any named schema/declaration stubs strictly required for topology validity, or note pending runtime declarations for Stage 3). Do NOT write tests or implement handlers/views yet.
7. Run deterministic checks:
   - `allium check app.allium`
   - `allium analyse app.allium`
   - `bb scripts/lint_allium_files.bb`
   - `bb scripts/lint_service_components.bb`
8. Write `$ORCH_DIR/stage-1-spec.json` and return ONLY that JSON object in your final message.

<OPTIONAL: If resuming after HITL answers or Stage 4 spec-bug routing, inject exact user answers or Stage 4 violation details here.>

### Guardrails
<Insert Universal Subagent Guardrails (Stages 1–4)>

### Output JSON Schema
```json
{
  "stage": "spec-topology",
  "issue": <N>,
  "status": "completed | needs_hitl | blocked",
  "worktree_path": "<absolute path>",
  "branch": "<branch name>",
  "base_sha": "<HEAD sha>",
  "orch_dir": "<absolute ORCH_DIR path>",
  "owning_services": ["<service-component>"],
  "allium_declarations_touched": ["<RuleOrSurfaceName>"],
  "event_model_files_touched": ["<repo-relative path>"],
  "bases_change_expected": true,
  "checks": {
    "allium_check": "pass | fail",
    "allium_analyse": "pass | fail",
    "lint_service_components": "pass | fail"
  },
  "hitl_questions": [
    {
      "kind": "spec_ambiguity | service_ownership | external_decision",
      "question": "<concise question with numbered choices and recommendation>"
    }
  ],
  "notes_for_stage_2": "<concise list of obligations, rules, surfaces, and event-model blocks to test>",
  "summary": "<one-line summary>"
}
```
```

---

## Stage 2: `propagate-tests` (Test Propagation & Anti-Cheat Baseline)

- **Dispatch:** Launch a **new fresh-context subagent** scoped to `<WORKTREE_PATH>` (test role).

### Prompt Template

```markdown
You are executing **Stage 2 (`propagate-tests`)** for `<REPO>` issue **#<N>: <TITLE>** (<URL>).

### Worktree Coordinates
- `WORKTREE_PATH`: `<WORKTREE_PATH>` (branch `<BRANCH>`, base `<BASE_SHA>`)
- `ORCH_DIR`: `<ORCH_DIR>`
- Run every command inside `<WORKTREE_PATH>` (`cd "<WORKTREE_PATH>"`). Never touch the root checkout.

### Objective
Derive Polylith tests from the `app.allium` and `event_model.clj` changes produced in Stage 1, confirm red-before-green, and record SHA-256 hashes of every generated/updated test file for Stage 4 Witness anti-cheat verification.

### Required Steps
1. Read `<ORCH_DIR>/stage-1-spec.json`, `git -C "<WORKTREE_PATH>" diff <BASE_SHA> -- app.allium`, and the modified `event_model.clj` files.
2. Read `.agents/skills/propagate/SKILL.md`, `.agents/skills/event-model-propagate/SKILL.md`, `.agents/skills/test/SKILL.md`, and `docs/testing.md`.
3. Derive and write Polylith brick tests (under `components/<service>/test/...`) and/or cross-brick integration/browser tests (under `projects/app/test/...`) covering:
   - Every new/modified `app.allium` behavioural obligation, rejection, and invariant.
   - Event Model validation (`emv/verify-event-model!`) and Allium trace-link / spec-composition checks where appropriate.
   - Register any new test paths in the brick's `deps.edn` and root `deps.edn` `:dev` / `:test` aliases as required by Polylith.
   - Do NOT implement production handlers, read models, or views in this stage.
4. Run the targeted Polylith test suite(s) (`clojure -M:poly test brick:<brick> ...` or `project:app`) inside `<WORKTREE_PATH>` and confirm the new tests **FAIL** for the expected missing-implementation reason (red-before-green). If any new test passes immediately, verify whether it is vacuous or already covered and fix the test.
5. Compute SHA-256 hashes of every created or modified test file (using `shasum -a 256 <file>` inside `<WORKTREE_PATH>`).
6. Write `<ORCH_DIR>/stage-2-tests.json` and return ONLY that JSON object in your final message.

<OPTIONAL: If re-running after Stage 4 tampered-test or uncovered-obligation routing, inject the exact files/obligations to fix.>

### Guardrails
<Insert Universal Subagent Guardrails (Stages 1–4)>

### Output JSON Schema
```json
{
  "stage": "propagate-tests",
  "issue": <N>,
  "status": "completed | spec_revision_needed | blocked",
  "worktree_path": "<WORKTREE_PATH>",
  "test_files": [
    {
      "path": "<repo-relative path>",
      "sha256": "<64-hex sha256>"
    }
  ],
  "obligations": {
    "total": 0,
    "covered": 0,
    "uncovered": [
      {
        "obligation": "<id or description>",
        "reason": "infrastructure_gap | unmappable | deferred"
      }
    ]
  },
  "red_before_green": {
    "command": "<exact poly test command run>",
    "exit_code": 1,
    "kind": "assertion_failure | compile_failure_missing_impl",
    "summary": "<short summary of expected red failure>"
  },
  "notes_for_stage_3": "<exact suites to run, test fixtures, and implementation targets>",
  "summary": "<one-line summary>"
}
```
```

---

## Stage 3: `implement` (Grain Service Implementation)

- **Dispatch:** Launch a **new fresh-context subagent** scoped to `<WORKTREE_PATH>` (implementation role).

### Prompt Template

```markdown
You are executing **Stage 3 (`implement`)** for `<REPO>` issue **#<N>: <TITLE>** (<URL>).

### Worktree Coordinates
- `WORKTREE_PATH`: `<WORKTREE_PATH>` (branch `<BRANCH>`, base `<BASE_SHA>`)
- `ORCH_DIR`: `<ORCH_DIR>`
- Run every command inside `<WORKTREE_PATH>` (`cd "<WORKTREE_PATH>"`). Never touch the root checkout.

### Objective
Realize the issue's pure behavioural brief using the **Event Modeling paradigm**: implement the Grain service schemas, events, commands, read models, queries, processors, periodic tasks, views, and UI components matching `app.allium` and `event_model.clj` so all Stage 2 tests, Allium checks, Event Model checks, and repo lints pass — WITHOUT weakening or editing hashed Stage 2 test files, and WITHOUT taking imperative/CRUD/in-memory shortcuts just because the GitHub issue was written purely in behavioural terms.

### Required Steps
1. Read `<ORCH_DIR>/stage-1-spec.json` and `<ORCH_DIR>/stage-2-tests.json`, plus the GitHub issue brief (`gh issue view <N> -R "<REPO>" --comments`) and `app.allium` diff.
2. Read `AGENTS.md`, `.agents/skills/event-modeling-patterns/SKILL.md`, `.agents/skills/clj-nrepl/SKILL.md`, `.agents/skills/clj-debug/SKILL.md`, `.agents/skills/clj-lsp/SKILL.md`, `.agents/skills/clj-style/SKILL.md`, `.agents/skills/clj-refactor/SKILL.md`, `.agents/skills/clojure-libraries/SKILL.md`, and the relevant `.agents/skills/grain-service/SKILL.md` + `grain-*` skills (`grain-schema`, `grain-event`, `grain-command-handler`, `grain-read-model`, `grain-query-handler`, `grain-todo-processor`, `grain-periodic-task`, `grain-view`, `grain-ui-component`). Follow `clojure-libraries` before writing any `:import` form in `.clj`/`.cljc`, adding dependencies, or reaching for raw `js/*` / npm interop in `.cljs` (preferring well-used JVM Clojure / ClojureScript libraries and never adding Babashka libraries to JVM `deps.edn`), `clj-nrepl` for REPL-first Clojure/ClojureScript iteration (edited-namespace reloads, restarts on registration/routing changes, `npm run cljs:release` for `.cljs` edits, and cold Polylith verification), `clj-debug` whenever diagnosing non-obvious test, runtime, or browser failures, `clj-lsp` for structural navigation, impact analysis, diagnostics, and safe refactors (without `declare`), `clj-refactor` when separating mechanism from policy across Polylith and Grain boundaries, and `clj-style` to review your `.clj`/`.cljc`/`.cljs` diff before finishing. Enforce strictly read-only `defquery`, pure `defcommand` (no Command→Command, no raw `es/append`, no irreversible pre-commit external mutations without durable cleanup), explicit To-Do Read Models/Queries on `defprocessor` (never `:reads #{}`) using Grain's three processor shapes — pure `:result/events`, checked internal command dispatch propagating `::anom/busy` (never checkpointing `:busy` or silently dropping anomalies), or external I/O via `:result/effect` + `:result/checkpoint` (`:result/on-success`/`:result/on-failure`, never silently swallowing exceptions inside `:result/effect`) — and disjoint, pure stateless `[tenant-id tick]` `:result/cas` `defperiodic` triggers at coarse cadences (reserving ADR-backed idle guards strictly for high-frequency external polling).
3. Implement the production code in the owning service(s) to make every test in `stage-2-tests.json` pass, and apply every item in the issue brief's `## Planned Documentation Changes (Apply During Implementation)` section (updating/creating `GLOSSARY.md`, writing any planned `docs/adr/NNNN-<slug>.md` with the next sequential `NNNN` prefix and deleting any superseded ADR file, and applying any other listed doc updates per `.agents/skills/grill-me-with-docs/references/domain-modeling.md`).
   - **ANTI-CHEAT RULE (STRICT):** Do NOT edit or weaken any test file listed in `stage-2-tests.json`. Stage 4 Witness verifies every SHA-256 hash. If a Stage 2 test is genuinely wrong because of a spec bug or invalid assumption, STOP and return `"status": "spec_revision_needed"` explaining why.
4. **Base-change gate (`bases/`):** If any file under `bases/` must change, load and follow `.agents/skills/reconsider-base-change/SKILL.md`:
   - Move any component-owned logic out of `bases/` first.
   - If a minimal wiring/infrastructure change under `bases/` remains necessary, stage ONLY the `bases/` files (`git add -- bases/`), run `bb scripts/lint_base_changes.bb check "<WORKTREE_PATH>"` and `git diff --cached -- bases/`, and capture the exact `fingerprint`, affected `paths`, rationale, and diff summary.
   - **Never self-approve or run `approve` yourself.** Return `"status": "needs_hitl"` with `base_change_proposal` once all non-approval checks & tests are green.
5. Run verification inside `<WORKTREE_PATH>`:
   - `allium check app.allium`
   - `allium analyse app.allium`
   - `./scripts/lint.sh`
   - `clojure -M:poly check`
   - `clj-kondo --lint bases components projects development`
   - Affected Polylith suites (`clojure -M:poly test ...`, plus native WebMCP + Chromium/Firefox/WebKit tests if `ui-agent` / dialog / browser contracts changed).
6. Write `<ORCH_DIR>/stage-3-impl.json` and return ONLY that JSON object in your final message.

<OPTIONAL: If re-running after Stage 4 code-bug routing or after user HITL approval, inject the exact Stage 4 violations or approval instructions here.>

### Guardrails
<Insert Universal Subagent Guardrails (Stages 1–4)>

### Output JSON Schema
```json
{
  "stage": "implement",
  "issue": <N>,
  "status": "completed | needs_hitl | spec_revision_needed | blocked",
  "worktree_path": "<WORKTREE_PATH>",
  "files_changed": ["<repo-relative path>"],
  "bases_touched": false,
  "base_change_proposal": {
    "fingerprint": "<64-hex or null>",
    "paths": ["<bases/...>"],
    "rationale": "<why wiring/infrastructure only + alternatives considered>",
    "diff_summary": "<concise diff of staged bases/>"
  },
  "checks": {
    "allium_check": "pass | fail",
    "allium_analyse": "pass | fail",
    "lint_sh": "pass | fail",
    "poly_check": "pass | fail",
    "clj_kondo": "pass | fail",
    "poly_test": {
      "command": "<command>",
      "exit_code": 0,
      "summary": "<assertions/passes/failures/errors>"
    }
  },
  "shared_file_merge_notes": ["<notes on app.allium, GLOSSARY.md, deps.edn, bases/, etc.>"],
  "summary": "<one-line summary>"
}
```
```

---

## Stage 4: `validate-witness` (Independent Validation, Drift Check & Witness)

- **Dispatch:** Launch a **new fresh-context read-only subagent** scoped to `<WORKTREE_PATH>` (review/witness role).

### Prompt Template

```markdown
You are executing **Stage 4 (`validate-witness`)** for `<REPO>` issue **#<N>: <TITLE>** (<URL>).

### Worktree Coordinates
- `WORKTREE_PATH`: `<WORKTREE_PATH>` (branch `<BRANCH>`, base `<BASE_SHA>`)
- `ORCH_DIR`: `<ORCH_DIR>`
- Run every command inside `<WORKTREE_PATH>` (`cd "<WORKTREE_PATH>"`). Never touch the root checkout.

### Hard Role Boundary (NON-NEGOTIABLE)
You are an **independent witness and validator — NOT a fixer**.
- Do **NOT** edit `app.allium`, tests, schemas, code, `deps.edn`, or any tracked repository file.
- You write **exactly one file**: `<ORCH_DIR>/stage-4-witness.json`.
- Trust nothing from Stage 3 prose — re-derive every verdict from ground-truth tool output and file hashes.

### Required Checks
1. **Read evidence & issue brief:**
   - Fetch the issue brief: `gh issue view <N> -R "<REPO>" --comments`
   - Read `<ORCH_DIR>/stage-1-spec.json`, `<ORCH_DIR>/stage-2-tests.json`, and `<ORCH_DIR>/stage-3-impl.json`.
   - Load `.agents/skills/event-modeling-patterns/SKILL.md`, `.agents/skills/weed/SKILL.md`, `.agents/skills/event-model-weed/SKILL.md`, `.agents/skills/event-model/SKILL.md`, and `.agents/skills/witness/SKILL.md`.
2. **Issue scope audit (against brief):**
   - Check every bullet under `## Scope & Explicit Non-Goals` → **In scope for this step** and `## Actors & Desired Journeys`: verify it is genuinely specified, tested, and implemented.
   - Check `## Planned Documentation Changes (Apply During Implementation)`: verify every planned `GLOSSARY.md` entry, `docs/adr/NNNN-<slug>.md` addition/supersession, and any other listed doc update was applied accurately in the worktree (flag missing or divergent doc updates as `scope_gap` routed to `stage_3_implement`).
   - If the brief includes `## Planned Roadmap Update (Apply When Shipped)` (not `"No changes"`), verify it is formalized in `app.allium`, tested, and implemented per the app's roadmap contract.
   - Check **Out of scope / deferred**: flag any unintended scope creep.
3. **Anti-cheat test integrity (`witness`):**
   - For every file in `stage-2-tests.json -> test_files`, run `shasum -a 256` inside `<WORKTREE_PATH>` and verify exact match against the recorded `sha256`. Any mismatch is a `tampered_test` violation.
   - Confirm `stage-2-tests.json` logged red-before-green and every uncovered obligation carries a valid reported reason.
   - Inspect `app.allium` for any silently parked blocking open questions.
4. **Spec, topology & drift checks (`weed` + `event-model-weed`):**
   - Run `allium check app.allium` and `allium analyse app.allium`.
   - Audit `app.allium` ↔ code alignment (`weed`) on the touched declarations and behaviours.
   - Run live Event Model verification & Allium spec-composition check (`emv/verify-event-model!`, `emv/event-model-coverage`, `tools/validate-spec-composition`) against the worktree.
5. **Event Modeling paradigm audit (`event-modeling-patterns`):**
   - Remember that the GitHub issue specifies *what* behaviour must hold while the Event Modeling paradigm dictates *how* it must be realized in Grain. Independently audit all touched `event_model.clj` and production code diffs against `.agents/skills/event-modeling-patterns/SKILL.md` to confirm the pure-behaviour requirements were faithfully converted into Event Modeling patterns rather than imperative/CRUD/in-memory shortcuts (Command, View, Automation, Translation, Periodic Task, and *"What is left on disk after a shutdown?"* invariants: no Command→Command or Query→Command arrows, no raw `es/append` bypasses or irreversible pre-commit external mutations without durable cleanup, read-only `defquery`, `emv/connection-grammar` enforcing `read-model -> query -> todo-processor` with single-owner To-Do Read Models and no `:reads #{}`, all three `defprocessor` shapes — pure `:result/events`, checked internal command dispatch propagating `::anom/busy`, and external I/O `:result/effect` + `:result/checkpoint` without silently swallowing exceptions or dropping anomalies — disjoint, pure stateless coarse-cadence `:result/cas` `defperiodic` triggers with ADR-backed idle guards reserved strictly for high-frequency polling, inbound Translation as `External Event/Webhook → Translator → Command → Internal Event`, and no unjustified mutable `atom` state).
   - Fail with `topology_drift` (routing `stage_1_spec_topology`) on topology/arrow/ownership violations or `code_bug` (routing `stage_3_implement`) on handler/implementation violations.
6. **Repository lints, library hygiene & base-change gate:**
   - Run `./scripts/lint.sh`, `clojure -M:poly check`, and `clj-kondo --lint bases components projects development`.
   - Verify no new replaceable Java `:import` forms or `babashka/*` JVM `deps.edn` dependencies slipped into the diff (`.agents/skills/clojure-libraries/SKILL.md` + `scripts/lint_clojure_libraries.bb`).
   - Check `git -C "<WORKTREE_PATH>" diff <BASE_SHA> -- bases/` (plus untracked files under `bases/`). If any `bases/` path changed, verify `bb scripts/lint_base_changes.bb check "<WORKTREE_PATH>"` passes — if unapproved, flag `hitl_required` (`base_change_approval`).
7. **Deterministic test execution:**
   - Independently re-run the affected Polylith suites (and browser/WebMCP tests if UI/view/dialog files changed) and verify exit code `0` and actual assertion counts.
8. Write `<ORCH_DIR>/stage-4-witness.json` and return ONLY that JSON object in your final message.

### Guardrails
<Insert Universal Subagent Guardrails (Stages 1–4)>

### Output JSON Schema
```json
{
  "stage": "validate-witness",
  "issue": <N>,
  "verdict": "PASS | FAIL | INCONCLUSIVE | NEEDS_HITL",
  "checks": [
    {
      "name": "issue-scope | test-hashes | red-before-green | allium-check-analyse | weed-alignment | event-model-composition | event-modeling-patterns | repo-lints | base-change-gate | poly-tests",
      "result": "pass | fail | skipped",
      "ground_truth": "<exit code, hash status, assertion counts, or exact finding>"
    }
  ],
  "violations": [
    {
      "kind": "code_bug | spec_bug | topology_drift | tampered_test | uncovered_obligation | scope_gap | lint_failure | hitl_required",
      "detail": "<exact file/declaration/test failure>",
      "routing": "stage_3_implement | stage_1_spec_topology | stage_2_propagate_tests | escalate_hitl"
    }
  ],
  "record_path": "<ORCH_DIR>/stage-4-witness.json",
  "summary": "<one-line deterministic verdict summary>"
}
```
```

---

## Optional Conflict Resolution: `conflict-resolve` (Only on Nontrivial Merge Conflicts)

- **Dispatch:** Invoked **ONLY** when direct orchestrator merging hits a **nontrivial merge conflict** (conflicting domain rules in `app.allium`, Event Model flows, or production service code — never for fast-forward merges, clean parallel auto-merges, or trivial mechanical conflicts). Launch a **new fresh-context subagent** operating on `<ROOT_PATH>` (`main`) and `<WORKTREE_PATH>` (implementation/integration role).
- **Concurrency:** Strictly **one** `conflict-resolve` (or `post-merge-witness`) subagent runs against `<ROOT_PATH>` (`main`) at a time.

### Prompt Template

```markdown
You are executing **`conflict-resolve`** for `<REPO>` issue **#<N>: <TITLE>** (<URL>).

### Coordinates
- `ROOT_PATH`: `<ROOT_PATH>` (branch `main`, pre-merge HEAD `<MAIN_BASE_SHA>`)
- `WORKTREE_PATH`: `<WORKTREE_PATH>` (branch `<BRANCH>`, base `<BASE_SHA>`, committed HEAD `<WORKTREE_COMMIT_SHA>`)
- `ORCH_DIR`: `<ORCH_DIR>`
- `CONFLICT_SUMMARY`: `<conflicted paths and summary reported by the orchestrator>`

### Objective
Merge the already-committed, Stage 4-witnessed `<BRANCH>` into `main` in `<ROOT_PATH>`, resolve the nontrivial merge conflict without dropping earlier merged features or weakening hashed Stage 2 tests, and pass static + targeted post-conflict verification on `main` — WITHOUT running `git push` or mutating GitHub issues.

### Required Steps
1. **Read stage handoffs:**
   - Read `<ORCH_DIR>/stage-2-tests.json`, `<ORCH_DIR>/stage-3-impl.json` (especially `shared_file_merge_notes`), and `<ORCH_DIR>/stage-4-witness.json` (confirm `verdict == "PASS"`).
2. **Sync `main` and merge `<BRANCH>` in `<ROOT_PATH>`:**
   - *(Special resume case: if resuming right after the orchestrator recorded a human-approved `reconsider-base-change` receipt for an already-staged merge conflict in `<ROOT_PATH>`, verify `bb scripts/lint_base_changes.bb check "<ROOT_PATH>"`, finish `git -C "<ROOT_PATH>" commit --no-edit`, and proceed to Step 3.)*
   - Otherwise, verify `<ROOT_PATH>` is clean on `main` at `<MAIN_BASE_SHA>` and record `MAIN_BEFORE_MERGE`:
     ```sh
     git -C "<ROOT_PATH>" status --short
     MAIN_BEFORE_MERGE="$(git -C "<ROOT_PATH>" rev-parse HEAD)"
     ```
   - Merge `<BRANCH>` into `main`:
     ```sh
     git -C "<ROOT_PATH>" merge --no-edit "<BRANCH>"
     ```
   - **Resolve the nontrivial conflicts carefully:**
     - Preserve both issue `#<N>`'s behaviour and every earlier merged feature on `main`.
     - Never weaken or edit hashed Stage 2 tests listed in `<ORCH_DIR>/stage-2-tests.json`.
     - If conflict resolution touches `bases/`, stage the resolved files and run `bb scripts/lint_base_changes.bb check "<ROOT_PATH>"`. If a fresh fingerprint requires human approval, leave the merge conflict resolution staged (do NOT commit with `--no-verify`), capture the exact `fingerprint`, `paths`, `rationale`, and `git -C "<ROOT_PATH>" diff --cached -- bases/`, write `<ORCH_DIR>/conflict-resolve.json` with `"status": "needs_hitl"` and `"target_checkout": "root"`, and STOP immediately.
     - Complete the merge commit, ensuring the commit message (or branch history) references `Closes #<N>`.
3. **Post-conflict verification in `<ROOT_PATH>` (`main`):**
   Run EVERY command inside `<ROOT_PATH>`:
   ```sh
   allium check app.allium
   allium analyse app.allium
   ./scripts/lint.sh
   clojure -M:poly check
   clj-kondo --lint bases components projects development
   clojure -M:poly test :project
   ```
   *(Use `clojure -M:poly test :all` instead of `clojure -M:poly test :project` ONLY if shared repository tooling/scripts or workspace-wide wiring changed.)*
4. **Handle any post-conflict regression:**
   - **Clean integration fix** (does NOT require unapproved `bases/` changes, spec redesign, or weakening Stage 2 tests): fix cleanly on `main`, amend/commit cleanly preserving `Closes #<N>`, and re-run the **entire** Step 3 verification suite until every check exits `0`.
   - **Unapproved `bases/` change needed:** Stage `bases/`, capture the proposal + `fingerprint`, return `"status": "needs_hitl"` (`"target_checkout": "root"`).
   - **Substantive failure / unresolvable conflict / still red after fix attempt:**
     - Cleanly restore local unpushed `main` back to `$MAIN_BEFORE_MERGE` (`git merge --abort` or `git reset --hard "$MAIN_BEFORE_MERGE"`), confirm clean `git status --short`, write `<ORCH_DIR>/conflict-resolve.json` with `"status": "failed"`, exact `failure` diagnostics, and `recommended_routing`, and return ONLY that JSON object.
5. **Record & return handoff:**
   - Capture `MERGE_SHA="$(git -C "<ROOT_PATH>" rev-parse HEAD)"`.
   - Do **NOT** run `git push`.
   - Write `<ORCH_DIR>/conflict-resolve.json` and return ONLY that JSON object in your final message.

<OPTIONAL: If resuming after user HITL approval of a base-change receipt or retrying after Post-Merge Witness failure, inject exact approval/failure context here.>

### Guardrails
<Insert Optional `conflict-resolve` Subagent Guardrails>

### Output JSON Schema
```json
{
  "stage": "conflict-resolve",
  "issue": <N>,
  "status": "completed | needs_hitl | failed",
  "root_path": "<ROOT_PATH>",
  "worktree_path": "<WORKTREE_PATH>",
  "branch": "<BRANCH>",
  "main_before_merge": "<sha>",
  "worktree_commit_sha": "<sha>",
  "merge_sha": "<sha or null>",
  "conflicts_resolved": ["<repo-relative path>"],
  "conflict_resolution_summary": "<concise description of how nontrivial conflicts were resolved for post-merge witness>",
  "target_checkout": "root | null",
  "base_change_proposal": {
    "fingerprint": "<64-hex or null>",
    "paths": ["<bases/...>"],
    "rationale": "<why wiring/infrastructure only + alternatives considered>",
    "diff_summary": "<concise diff of staged bases/>"
  },
  "checks": {
    "allium_check": "pass | fail | skipped",
    "allium_analyse": "pass | fail | skipped",
    "lint_sh": "pass | fail | skipped",
    "poly_check": "pass | fail | skipped",
    "clj_kondo": "pass | fail | skipped",
    "poly_test": {
      "command": "clojure -M:poly test :project",
      "exit_code": 0,
      "summary": "<suites/assertions/passes/failures/errors>"
    }
  },
  "failure": {
    "kind": "merge_conflict | post_merge_regression | lint_failure | null",
    "detail": "<exact failing check/test/conflict or null>",
    "main_restored_clean": true,
    "recommended_routing": "stage_1_spec_topology | stage_2_propagate_tests | stage_3_implement | conflict_resolve | escalate_user | null"
  },
  "summary": "<one-line summary>"
}
```
```

---

## Optional Post-Merge Witness (Only After `conflict-resolve` Resolves a Nontrivial Conflict)

- **Dispatch:** Launch a **new fresh-context read-only subagent** on `<ROOT_PATH>` (review/witness role) immediately after `conflict-resolve` returns `status == "completed"`.
- **Role boundary:** Strictly read-only on `<ROOT_PATH>` (writes ONLY `<ORCH_DIR>/post-merge-witness.json`; never edits tracked files, never commits, never pushes).
- **Prompt instructions:**
  1. Read `<ORCH_DIR>/stage-2-tests.json`, `<ORCH_DIR>/stage-4-witness.json`, and `<ORCH_DIR>/conflict-resolve.json` (especially `conflicts_resolved` and `conflict_resolution_summary`).
  2. Inspect `git -C "<ROOT_PATH>" diff <main_before_merge>..<merge_sha>` and verify:
     - Neither issue `#<N>`'s behaviour nor any previously merged feature on `main` was silently dropped during conflict resolution.
     - No Stage 2 hashed test file was weakened or tampered with during conflict resolution.
     - `app.allium` ↔ code alignment (`weed`), live Event Model verification & spec composition (`event-model-weed`), `.agents/skills/event-modeling-patterns/SKILL.md` invariants (Command, View, Automation, Translation, and Event Store durability), `./scripts/lint.sh`, `clojure -M:poly check`, `clj-kondo`, and the targeted Polylith tests (`clojure -M:poly test :project`, or `:all` if shared repository tooling changed) hold on `<ROOT_PATH>`.
  3. Write `<ORCH_DIR>/post-merge-witness.json` using the exact Stage 4 `validate-witness` JSON schema (with `"stage": "post-merge-witness"` and `"record_path": "<ORCH_DIR>/post-merge-witness.json"`) and return ONLY that JSON object.

---

## Optional Post-Clear Roadmap Sync Variant (Only When `app.allium` Defines a Public Roadmap Contract)

When `app.allium` defines a public roadmap contract and the orchestrator runs Step 4 after clearing one or more issues, reuse the exact same **four-stage** fresh-context worktree pipeline (Stages 1–4) and direct sequential orchestrator integration on `main` (Step 3) with these lightweight adjustments:

- **Handoff directory:** `ORCH_DIR="$(git rev-parse --git-path grain-orch)/roadmap-sync"`, and set `"issue": null` in every stage JSON record.
- **No GitHub issue fetch:** Embed the exact settled plain-English roadmap delta directly in the Stage 1, Stage 3, and Stage 4 prompts alongside a reference to `.agents/skills/grill-me-with-docs/references/roadmap-updates.md`.
- **Stages 1–4 + Direct Integration:** Stage 1 updates the roadmap contract in `app.allium`; Stage 2 updates roadmap tests with red-before-green and SHA-256 hashes; Stage 3 updates the owning service implementation; Stage 4 independently verifies all hashes, guardrails, and tests; then the orchestrator commits (no `Closes #<N>`), integrates directly onto `main` via Step 3's conditional post-merge checks, and runs `git push origin main`.
