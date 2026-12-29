---
name: clear-grain-issues
description: >-
  Orchestrate clearing open grain:feature GitHub issues (which specify pure
  product behaviour only) in dependency order and converting that behaviour into
  implementations built with the Event Modeling paradigm, using parallel
  isolated git worktrees and four fresh-context per-issue subagent stages
  (spec/topology, test propagation, implementation, and independent
  validation/witness), followed by direct sequential orchestrator integration on
  main with lightweight conditional post-merge checks (and optional
  conflict-resolution / post-merge-witness subagents only on nontrivial merge
  conflicts), while recording and releasing task ownership on GitHub, pushing
  verified merges and closing issues from the orchestrator, and optionally
  synchronizing a public roadmap only when app.allium defines one.
---

# Clear Grain Issues (Staged Subagent Orchestrator)

Clear open `grain:feature` issues in the current repository (`<owner>/<repo>`) in dependency order, **converting purely behavioural GitHub issues into implementations built with the Event Modeling paradigm**. Every `grain:feature` issue is intentionally written strictly in product/behavioural terms (outcomes, actors, journeys, scope, and non-goals — with zero Grain or Event Modeling architecture prescribed); this skill's core job is to translate that behaviour first into formal Allium behaviour (`app.allium`) and then into an Event Modeled Grain topology and implementation (Commands, Events, Read Models/Views, Automations, Translations, and durable Event Store state per [event-modeling-patterns](../event-modeling-patterns/SKILL.md)).

Run unblocked issues in **parallel** across isolated git worktrees, splitting each issue's worktree lifecycle into **four fresh-context subagent stages** to eliminate context rot, tracking active **task ownership directly on GitHub issues**, and having the **orchestrator** handle scheduling, FIFO single-writer sequential integration on `main` with **lightweight conditional post-merge checks** (delegating to fresh `conflict-resolve` + read-only `post-merge-witness` subagents only on nontrivial merge conflicts), HITL routing, pushing verified merges to `origin/main`, and closing issues.

## Architecture & Role Split

```
Orchestrator (root checkout on `main`, thin context)
  │
  ├── Auto-detects `<owner>/<repo>` & scans `grain:feature` frontier (native GH deps)
  ├── Claims each issue on GitHub with active `task_id` + stage (`gh_ownership.bb`)
  ├── Runs independent unblocked issues IN PARALLEL (isolated git worktree per issue)
  │     │
  │     │  Per-issue fresh-context subagent pipeline (each reports back when done):
  │     ├── Stage 1: `spec-topology`     (worktree creation, Allium + Event Model)
  │     ├── Stage 2: `propagate-tests`   (Polylith tests, red-before-green, SHA-256 hashes)
  │     ├── Stage 3: `implement`         (`grain-service`, `reconsider-base-change` if needed)
  │     └── Stage 4: `validate-witness`  (read-only `weed`, `event-model-weed`, `witness`, tests)
  │
  ├── Mediates HITL gates for paused issues while other issues keep running
  ├── Direct Sequential Integration on `main` (FIFO queue — single-writer `merging` slot):
  │     ├── Commit worktree → sync `main` → merge `<BRANCH>` into `main`
  │     ├── Path 1 — Fast-forward (`main == BASE_SHA`):
  │     │     └── Trust Stage 4 completely → push & close immediately (zero re-runs)
  │     ├── Path 2 — Clean parallel auto-merge (`main != BASE_SHA`, 0 conflicts):
  │     │     └── Fast static checks only (`allium check app.allium`, `./scripts/lint.sh`, `clojure -M:poly check`) → push & close
  │     ├── Path 3 — Merge conflicts:
  │     │     ├── Trivial/mechanical: inline resolve + static checks + targeted `clojure -M:poly test :project` → push & close
  │     │     └── Nontrivial (domain rules, Event Model, service code): fresh `conflict-resolve` subagent → read-only `post-merge-witness` subagent → push & close
  │     └── Orchestrator publish: `git push origin main` → release claim & close → integrate next queued issue & dispatch newly unblocked issues
  └── Optional Post-Clear Roadmap Sync (ONLY if `app.allium` defines a public roadmap contract)
```

## Hard Boundaries

- **Behaviour-only issues → Event Modeling paradigm implementation:** Treat every `grain:feature` GitHub issue as a pure behavioural specification — never expect the issue to name commands, events, read models, queries, processors, periodic tasks, or translators, and never pause for HITL to ask how to structure Event Modeling internals. The pipeline's mission is converting that behaviour into `app.allium` plus a faithful Event Modeled Grain implementation (Command, View, Automation, Translation, and Event Store durability per [event-modeling-patterns](../event-modeling-patterns/SKILL.md)), reserving HITL strictly for genuine product/behavioural ambiguity, unclear service ownership (`decide-new-or-existing-service`), or `bases/` changes (`reconsider-base-change`).
- **Keep the orchestrator thin:** Hold only the issue queue table, FIFO merge queue, active `task_id` / worktree coordinates, and compact JSON stage handoffs. The orchestrator performs direct sequential git commits/merges on `main` and lightweight conditional post-merge checks (fast static checks on clean auto-merges, and inline mechanical conflict resolution plus targeted `clojure -M:poly test :project` on trivial conflicts), but must **not** read service implementation files, implement features, or resolve nontrivial domain/code conflicts inline (delegate nontrivial conflicts to `conflict-resolve` + `post-merge-witness`).
- **One fresh subagent per stage (anti-context-rot):** Never run multiple stages in a single worker context, and never reuse an old stage subagent for a new stage, conflict resolution, or review. Every worktree stage (Stages 1–4), every repair retry, and every optional `conflict-resolve` / `post-merge-witness` subagent launches a **new** fresh-context subagent reading shared state from disk (`<ORCH_DIR>/stage-*.json`, `<ORCH_DIR>/conflict-resolve.json`, `<ORCH_DIR>/post-merge-witness.json`, and the repo/worktree files).
- **Single-writer lock on `main`:** Integrate at most **one** issue against the root checkout (`main`) at a time (whether orchestrator-driven `merging`, an optional `conflict-resolve` subagent, or an optional `post-merge-witness` subagent). Other issues reaching Stage 4 `PASS` wait in the orchestrator's FIFO merge queue (`merge-queued`) while Stages 1–4 for other issues keep running concurrently in their isolated worktrees.
- **Event-driven waiting — NO polling loops:** Launch subagents asynchronously using your agent harness's subagent mechanism and wait for completion notifications rather than polling in a loop or running shell `sleep`.
- **Git & GitHub authority split:**
  - **Stages 1–4 subagents** never run `git commit`, `git merge`, `git rebase`, `git push`, modify GitHub ownership markers, or close issues.
  - **Optional `conflict-resolve` subagent** (invoked ONLY on nontrivial merge conflicts) is the sole subagent permitted to merge `<BRANCH>` into local `main`, resolve nontrivial conflicts, and run post-conflict verification/tests (or safely abort/reset unpushed local `main` back to `<MAIN_BASE_SHA>` on failure). It must **never** run `git push`, `--no-verify`, or any GitHub mutation (`gh issue edit/comment/close`).
  - **Optional `post-merge-witness` subagent** is strictly read-only on `main` (writes only `<ORCH_DIR>/post-merge-witness.json`; never edits tracked files, commits, pushes, or mutates GitHub).
  - **Orchestrator** owns committing Stage 4-witnessed worktree branches, direct sequential integration on `main` (`merging`) with conditional post-merge checks, remote publishing (`git push origin main`), GitHub ownership markers (`gh_ownership.bb`), and issue closure.
- **Actionable queue guard:** Auto-detect `<owner>/<repo>` dynamically from the current repository (never write to an upstream template/parent repo such as `ObneyAI/grain-starter`). Clear open `grain:feature` issues only (strictly ignore `wayfinder:*` issues unless the user explicitly names specific issue numbers). Rely on native GitHub `issue_dependencies_summary.blocked_by == 0` as the dependency source of truth.
- **Never push red `main` and never self-approve HITL gates:** Every issue must pass Stage 4 (`validate-witness`) before entering the merge queue, and must satisfy the post-merge gate for its integration path before `git push origin main`:
  - Fast-forward (`main == BASE_SHA`): Stage 4 `PASS` suffices (zero redundant re-runs).
  - Clean parallel auto-merge (`main != BASE_SHA`, 0 conflicts): `allium check app.allium`, `./scripts/lint.sh`, and `clojure -M:poly check` all exit `0`.
  - Trivial/mechanical conflict: static checks + targeted affected tests (`clojure -M:poly test :project`, or `:all` if shared repository tooling changed) all exit `0`.
  - Nontrivial conflict: `conflict-resolve` checks pass AND independent read-only `post-merge-witness` returns `verdict == "PASS"`.
  - Never bypass `reconsider-base-change` (`--no-verify` or self-written receipts) or `decide-new-or-existing-service`.

## References & Tooling to Load

Read these references before dispatching the first task:

- [references/github-ownership.md](./references/github-ownership.md) — dynamic `<owner>/<repo>` guard, `<!-- grain-orchestrator:claim {...} -->` ownership format, `gh_ownership.bb` CLI commands, closure flow, and stale-claim handling.
- [references/stage-prompts.md](./references/stage-prompts.md) — exact prompt templates, `$ORCH_DIR` worktree-local handoff storage (`git rev-parse --git-path grain-orch`), JSON handoff schemas for Stages 1–4, plus optional `conflict-resolve`, optional `post-merge-witness`, and optional Post-Clear Roadmap Sync variant.
- [../grill-me-with-docs/references/roadmap-updates.md](../grill-me-with-docs/references/roadmap-updates.md) — opt-in public roadmap rules (activated **only** when `app.allium` defines a public roadmap contract).
- [scripts/gh_ownership.bb](./scripts/gh_ownership.bb) — Babashka CLI for `frontier`, `inspect`, `claim`, `handoff`, `release`, and `self-test` using standard `gh` CLI (with optional `gh-axi` drop-in support).

## Subagent Dispatch Mechanics (Harness-Neutral)

Use your agent runtime's native subagent and isolated-worktree primitives to map each stage cleanly:

1. **Stage 1 (`spec-topology`) — creates the issue's isolated git worktree:**
   - Launch a **fresh-context subagent** in an **isolated git worktree** branched cleanly from the orchestrator's current `main` HEAD (role: spec/design).
   - Capture the subagent's unique task/session ID (`task_id`) and immediately claim issue `#<N>` on GitHub via `gh_ownership.bb claim`.
2. **Stages 2, 3, 4 (and repair retries) — fresh context in the SAME issue worktree:**
   - Launch a **new fresh-context subagent** pointed explicitly at Stage 1's `<WORKTREE_PATH>`, `<BRANCH>`, `<BASE_SHA>`, and `<ORCH_DIR>` (role: test for Stage 2, implementation for Stage 3, read-only review/witness for Stage 4).
   - Immediately transition GitHub ownership from the previous `task_id` to the new `task_id` and stage via `gh_ownership.bb handoff`.
3. **Optional `conflict-resolve` & `post-merge-witness` — fresh context on `main` (ONLY on nontrivial merge conflicts, ONE active at a time):**
   - For fast-forward merges, clean parallel auto-merges, and trivial mechanical conflicts, **do not launch any subagent** — integrate directly in Step 3 under `--stage "merging"`.
   - Only when a merge hits a **nontrivial conflict** (conflicting domain rules in `app.allium`, Event Model flows, or production service code): abort the conflicted merge on `main`, launch a fresh **`conflict-resolve`** subagent operating on `<ROOT_PATH>` (`main`) and `<WORKTREE_PATH>` using [references/stage-prompts.md](./references/stage-prompts.md), and transition GitHub ownership to `<conflict-taskId>` with `--stage "conflict-resolve"`.
   - When `conflict-resolve` returns `status == "completed"`, launch a fresh read-only **`post-merge-witness`** subagent on `<ROOT_PATH>` and hand off ownership to `--stage "post-merge-witness"` before pushing.
4. **Cancellation & cleanup:**
   - If a running stage subagent must be aborted, cancel it via your harness's task-cancellation primitive and release GitHub ownership with an audit comment.
5. **Wait reactively:** After dispatching all parallel subagents ready in the current turn, report concise status to the user and wait for subagent completion notifications.

### HITL Concurrency Rule & Optional Signaling

Whenever an issue pauses on a HITL gate (`hitl-paused` from Stage 1, Stage 3, Stage 4, `merging` / `conflict-resolve`, or an optional Step 4 roadmap-sync choice):

1. **Parallel-subagent HITL concurrency rule (harness-neutral):**
   - **While one or more sibling worktree subagents are still in flight:** Do **NOT** block the orchestrator turn with a synchronous/blocking question prompt (such as an interactive `ask_question` tool) — doing so stalls completion wakeups for healthy parallel issues. Instead, surface the numbered HITL questions (with `➡️` recommendations) prominently in your reply and end your turn so parallel subagents keep waking you up.
   - **When ZERO other subagents are in flight** (either immediately on HITL pause, or once the last running parallel subagent completes while one or more issues remain `hitl-paused`): If your harness provides a native interactive question prompt and the pending decision fits concise multiple-choice options (including Approve / Decline / Request changes for `reconsider-base-change`), you may invoke that blocking question prompt; otherwise present the HITL prompt directly in chat and end your turn.
2. **Optional macOS HITL audio chime (safe no-op elsewhere):**
   - On every new entry into `hitl-paused` (whether or not sibling subagents are still running), play a short local chime when macOS `afplay` and the sound file are present (override via `GRAIN_HITL_SOUND`):
     ```sh
     if command -v afplay >/dev/null 2>&1; then
       HITL_SOUND="${GRAIN_HITL_SOUND:-/System/Library/Sounds/Glass.aiff}"
       [ -f "$HITL_SOUND" ] && afplay "$HITL_SOUND" >/dev/null 2>&1 || true
     fi
     ```
     *(Synchronous playback avoids truncation on shell exit and is a safe no-op when `afplay` or the sound file is absent.)*
3. **Optional T3 Code sidebar signaling (skip outside T3 Code):**
   - When running inside **T3 Code** with T3 MCP tools available, signal `hitl-paused` proactively in the sidebar:
     - Remember the orchestrator thread's clean baseline title (e.g., `Clear Grain Issues`) before the first HITL rename so it can be restored later.
     - **On entering `hitl-paused` (or when the paused set changes):**
       - `t3_thread_update({ action: "rename", title: "⚠️ HITL (#<N1>, #<N2>) — <clean-title>" })` *(or `"⚠️ HITL (Roadmap Sync) — <clean-title>"` for Step 4)*
       - `t3_thread_organize({ action: "pin" })`
       - `t3_thread_organize({ action: "mark_unread" })`
       - `link_issue({ url: "https://github.com/<owner>/<repo>/issues/<N>" })` *(using the dynamically detected `<owner>/<repo>`)*
     - **On resolving or cancelling a HITL gate:**
       - If other issues remain `hitl-paused`, keep pinned and update the title to list the remaining `#`s.
       - When zero issues remain `hitl-paused`, restore the baseline title and unpin: `t3_thread_update({ action: "rename", title: "<clean-title>" })` and `t3_thread_organize({ action: "unpin" })`.
   - Outside T3 Code, skip these T3 MCP calls cleanly and apply rules 1 and 2 directly.

---

## Orchestrator Procedure

### Step 0: Preflight on `main`

Before scanning or launching work:
1. Verify you are in the project root checkout on a clean `main` branch synced with origin:
   ```sh
   git status --short
   git fetch origin && git checkout main && git pull --ff-only origin main
   ```
   If the root checkout has unexpected uncommitted edits, stop and ask the user before proceeding.
2. Confirm `bb` and `gh` (or `gh-axi` if configured via `GRAIN_GH_CLI=gh-axi`) are available and confirm the auto-detected repository:
   ```sh
   REPO="$(gh repo view --json nameWithOwner -q .nameWithOwner)"
   echo "Target repo: $REPO"
   ```
3. Determine scope:
   - Default: all open `grain:feature` issues in `$REPO`.
   - If the user passed specific issue numbers or a concurrency cap (default: up to **4** issues in parallel), honour those bounds.

### Step 1: Scan Frontier & Launch Parallel Unblocked Issues

1. Query the live queue:
   ```sh
   bb .agents/skills/clear-grain-issues/scripts/gh_ownership.bb frontier
   ```
2. Inspect the result:
   - **`claimed` issues not owned by this run:** Check if stale per [references/github-ownership.md](./references/github-ownership.md); skip active claims from other runs.
   - **`unblocked_unclaimed` issues:** Up to the active concurrency cap, launch **Stage 1 (`spec-topology`)** in parallel (each in its own isolated git worktree) for every unblocked, unclaimed issue.
   - Immediately write each issue's `task_id` to GitHub:
     ```sh
     bb .agents/skills/clear-grain-issues/scripts/gh_ownership.bb claim <N> \
       --task-id "<stage1-taskId>" \
       --stage "spec-topology" \
       --branch "pending" \
       --orchestrator "<this-session-id>"
     ```
3. Present a crisp status table to the user showing active issues, blocked issues, and any externally claimed issues skipped, then wait for subagent completions.

### Step 2: React to Subagent Completions

Whenever one or more subagents complete, read each subagent's final JSON result and advance each issue independently:

#### On Stage 1 (`spec-topology`) completion
- **`status == "completed"`:**
  - Record `worktree_path`, `branch`, `base_sha`, `orch_dir`.
  - Launch **Stage 2 (`propagate-tests`)** in a fresh-context subagent pointing at `worktree_path`.
  - Call `gh_ownership.bb handoff <N> --from-task <stage1-taskId> --to-task <stage2-taskId> --stage propagate-tests --branch <branch>`.
- **`status == "needs_hitl"`:**
  - Update GitHub ownership to `--to-task "orchestrator:<this-id>" --stage "hitl-paused" --branch <branch>`.
  - Follow the **HITL Concurrency Rule & Optional Signaling** above (never block on a synchronous question prompt while sibling subagents are in flight), and surface the exact numbered questions (with `➡️` recommendations) to the user for issue `#<N>` while all other parallel issues keep progressing.
  - When the user replies with answers, update or clear any optional HITL sidebar signal and launch a fresh Stage 1 subagent scoped to `<worktree_path>` injecting the user's answers and handing off ownership to the new `task_id`.

#### On Stage 2 (`propagate-tests`) completion
- **`status == "completed"`:**
  - Confirm `test_files` hashes and `red_before_green` evidence are populated.
  - Launch **Stage 3 (`implement`)** in a fresh-context subagent pointing at `worktree_path`.
  - Call `gh_ownership.bb handoff <N> --from-task <stage2-taskId> --to-task <stage3-taskId> --stage implement --branch <branch>`.
- **`status == "spec_revision_needed"`:**
  - Route back to a fresh **Stage 1 (`spec-topology`)** subagent (scoped to `<worktree_path>`) with the exact gap/ambiguity (counts toward the issue's 2-cycle repair cap).

#### On Stage 3 (`implement`) completion
- **`status == "completed"`:**
  - Launch **Stage 4 (`validate-witness`)** in a fresh-context read-only subagent pointing at `worktree_path`.
  - Call `gh_ownership.bb handoff <N> --from-task <stage3-taskId> --to-task <stage4-taskId> --stage validate-witness --branch <branch>`.
- **`status == "needs_hitl"` (e.g., `reconsider-base-change`):**
  - Update GitHub ownership to `--to-task "orchestrator:<this-id>" --stage "hitl-paused" --branch <branch>`.
  - Follow the **HITL Concurrency Rule & Optional Signaling** above, and present the exact `reconsider-base-change` proposal to the user: affected `bases/` paths, review `fingerprint`, rationale, and concrete `git diff --cached -- bases/` — explicitly noting the pre-commit lint requires human approval.
  - Once the user explicitly approves, update or clear any optional HITL sidebar signal and record the receipt in the worktree:
    ```sh
    bb scripts/lint_base_changes.bb approve <FINGERPRINT> "<Human reviewer>" "<Approved rationale>" "<WORKTREE_PATH>"
    bb scripts/lint_base_changes.bb check "<WORKTREE_PATH>"
    ```
    Then immediately launch **Stage 4 (`validate-witness`)** and hand off ownership to `<stage4-taskId>`. (If the user declines, clear/update any optional HITL sidebar signal and release ownership with an audit comment.)
- **`status == "spec_revision_needed"`:**
  - Route back to Stage 1 (`spec-topology`, scoped to `<worktree_path>`) → Stage 2 → Stage 3 → Stage 4 (counts toward repair cap).

#### On Stage 4 (`validate-witness`) completion
- **`verdict == "PASS"`:**
  - Enqueue issue `#<N>` onto the orchestrator's FIFO **merge queue** for **Step 3: Direct Sequential Orchestrator Integration on `main` + Publish & Close**.
  - **If the `main` merge slot is free:** Immediately begin **Step 3** for `#<N>` (handing off GitHub ownership to `orchestrator:<this-id>` with `--stage "merging"`).
  - **If another issue currently holds the `main` merge slot:** Keep `#<N>` in the FIFO merge queue and hand off ownership to `orchestrator:<this-id>` with `--stage "merge-queued"`, while continuing Stages 1–4 for all other parallel issues.
- **`verdict == "NEEDS_HITL"`:**
  - Pause issue `#<N>` (`hitl-paused`), follow the **HITL Concurrency Rule & Optional Signaling** above, surface the exact missing approval/question to the user, and keep other parallel issues moving. Clear or update any optional HITL sidebar signal once resolved.
- **`verdict == "FAIL"` or `"INCONCLUSIVE"`:**
  - Increment issue `#<N>`'s `repair_cycles` counter.
  - **If `repair_cycles > 2` (safety cap reached):** Release GitHub ownership with an audit comment summarizing the unresolved Stage 4 violations and the worktree branch, report the stalled issue clearly to the user, and continue clearing all other independent issues.
  - **Otherwise (`repair_cycles <= 2`), route deterministically by Stage 4's `violations[].routing`:**
    - Any `spec_bug` / `topology_drift` (`stage_1_spec_topology`): launch fresh Stage 1 (scoped to `<worktree_path>`) → Stage 2 → Stage 3 → Stage 4.
    - Any `tampered_test` / `uncovered_obligation` (`stage_2_propagate_tests`): revert tampered test files to `<BASE_SHA>` (or delete newly created tampered files), then launch fresh Stage 2 → Stage 3 → Stage 4.
    - Only `code_bug` / `scope_gap` / `lint_failure` (`stage_3_implement`): launch fresh Stage 3 (scoped to `<worktree_path>`) with the exact Stage 4 violations → fresh Stage 4 (`validate-witness`).
  - Always call `gh_ownership.bb handoff` with the new repair subagent's `task_id`.

### Step 3: Direct Sequential Orchestrator Integration on `main` (Conditional Post-Merge Checks) + Publish & Close

Hold a strict single-writer lock on the root checkout (`main`), draining the FIFO merge queue one issue `#<N>` at a time while Stages 1–4 continue in parallel in other worktrees:

1. **Acquire `main` merge slot & commit the witnessed worktree:**
   - Hand off GitHub ownership to `orchestrator:<this-id>` with `--stage "merging"` (from `<stage4-taskId>` or from `orchestrator:<this-id>` if dequeued from `merge-queued`).
   - *(Skip the worktree commit step if `<WORKTREE_PATH>` is already clean and `<BRANCH>` already holds the committed issue changes on a retry/resume.)*
   - Inspect `git -C "<WORKTREE_PATH>" status --short` and confirm zero stray temp files or build artifacts exist (`<ORCH_DIR>` lives under `.git/` and stays untracked).
   - If any file under `bases/` changed in `<WORKTREE_PATH>`, verify `bb scripts/lint_base_changes.bb check "<WORKTREE_PATH>"` passes before committing. If unapproved, stage only `bases/`, pause in `hitl-paused`, follow the **HITL Concurrency Rule & Optional Signaling**, and never pass `--no-verify`.
   - Stage and commit on `<BRANCH>`:
     ```sh
     git -C "<WORKTREE_PATH>" add -A
     git -C "<WORKTREE_PATH>" commit -m "<concise feature summary> (Closes #<N>)"
     WORKTREE_COMMIT_SHA="$(git -C "<WORKTREE_PATH>" rev-parse HEAD)"
     ```
2. **Sync `main` and apply the conditional integration path:**
   - Verify root `<ROOT_PATH>` is clean, sync `main`, and record `MAIN_BEFORE_MERGE`:
     ```sh
     ROOT_PATH="$(git rev-parse --show-toplevel)"
     git -C "$ROOT_PATH" fetch origin
     git -C "$ROOT_PATH" checkout main
     git -C "$ROOT_PATH" pull --ff-only origin main
     MAIN_BEFORE_MERGE="$(git -C "$ROOT_PATH" rev-parse HEAD)"
     ```
   - **Path 1 — Fast-forward (`MAIN_BEFORE_MERGE == BASE_SHA`):**
     - `main` has not moved since the worktree branched. Fast-forward merge directly:
       ```sh
       git -C "$ROOT_PATH" merge --ff-only "<BRANCH>"
       ```
     - Trust Stage 4 (`validate-witness`) completely — **zero redundant subagent launches and zero duplicate test runs**. Proceed immediately to sub-step 4 (**Publish & Close**).
   - **Path 2 — Clean parallel auto-merge (`MAIN_BEFORE_MERGE != BASE_SHA`, zero textual conflicts):**
     - Run `git -C "$ROOT_PATH" merge --no-edit "<BRANCH>"` (preserving `Closes #<N>`).
     - When `git merge` succeeds with **zero textual conflicts**, run **only the fast static integration checks** on `main` (to catch semantic collisions such as duplicate Allium declarations, Polylith wiring breaks, or lint violations without re-running `clojure -M:poly test :all`):
       ```sh
       allium check app.allium && ./scripts/lint.sh && clojure -M:poly check
       ```
     - If all three checks exit `0`, proceed immediately to sub-step 4 (**Publish & Close**).
     - If any static check fails (semantic collision between parallel branches):
       - If the fix is purely mechanical (e.g., duplicate additive entry in `deps.edn` or non-overlapping `app.allium` cleanup without weakening Stage 2 tests or touching unapproved `bases/`), fix inline, amend/commit cleanly preserving `Closes #<N>`, and run static checks + targeted affected tests (`clojure -M:poly test :project`, or `clojure -M:poly test :all` only when shared repository tooling changed).
       - Otherwise, cleanly restore local `main` (`git -C "$ROOT_PATH" reset --hard "$MAIN_BEFORE_MERGE"`) and handle as a **Nontrivial conflict** below (or unlock the merge slot, increment `repair_cycles`, and route back to repair).
   - **Path 3 — Merge conflicts (`git merge` exits non-zero with conflicts):**
     - Inspect the conflicted paths (`git -C "$ROOT_PATH" diff --name-only --diff-filter=U`):
     - **Trivial / mechanical conflicts** (e.g., additive `deps.edn`, `GLOSSARY.md`, `scripts/lint_service_components.bb`, or clearly non-overlapping `app.allium` sections):
       - Resolve inline without dropping earlier merged features or weakening hashed Stage 2 tests.
       - If conflict resolution touches `bases/`, stage the resolved files and run `bb scripts/lint_base_changes.bb check "$ROOT_PATH"`. If a fresh fingerprint requires human approval, leave the resolution staged, hand off ownership to `--stage "hitl-paused"`, follow the **HITL Concurrency Rule & Optional Signaling**, and never pass `--no-verify`.
       - Commit the merge preserving `Closes #<N>`.
       - Run fast static checks + targeted affected tests on `main`:
         ```sh
         allium check app.allium && ./scripts/lint.sh && clojure -M:poly check && clojure -M:poly test :project
         ```
         *(Run `clojure -M:poly test :all` instead of `:project` only when shared repository tooling/scripts or workspace-wide wiring changed.)*
       - If all checks exit `0`, proceed to sub-step 4 (**Publish & Close**). If checks fail, cleanly restore local `main` (`git -C "$ROOT_PATH" reset --hard "$MAIN_BEFORE_MERGE"`) and either escalate to **Nontrivial conflicts** below or unlock the merge slot and route/release.
     - **Nontrivial conflicts** (conflicting domain rules in `app.allium`, Event Model flows, or production service code):
       - Abort the in-progress merge (`git -C "$ROOT_PATH" merge --abort`) so local `main` stays cleanly at `MAIN_BEFORE_MERGE`.
       - Launch a fresh **`conflict-resolve`** subagent asynchronously using the template in [references/stage-prompts.md](./references/stage-prompts.md), passing `<ROOT_PATH>`, `<MAIN_BEFORE_MERGE>`, `<WORKTREE_PATH>`, `<BRANCH>`, `<BASE_SHA>`, `<WORKTREE_COMMIT_SHA>`, `<ORCH_DIR>`, and the conflicted file list.
       - Hand off GitHub ownership to `<conflict-taskId>` with `--stage "conflict-resolve"` and wait reactively while sibling worktrees keep progressing.
3. **React to optional `conflict-resolve` and `post-merge-witness` completions (ONLY when Path 3 took the nontrivial conflict branch):**
   - **On `conflict-resolve` completion:**
     - **`status == "completed"`:**
       - Confirm `<ORCH_DIR>/conflict-resolve.json` reports all static + targeted test checks green and `git -C "$ROOT_PATH" rev-parse HEAD` matches `merge_sha`.
       - Keep the `main` merge slot locked (do **NOT** push yet). Launch a fresh read-only **`post-merge-witness`** subagent on `<ROOT_PATH>` (per [references/stage-prompts.md](./references/stage-prompts.md)) and hand off ownership to `--to-task "<post-witness-taskId>" --stage "post-merge-witness"`.
     - **`status == "needs_hitl"` (e.g., `reconsider-base-change` required):**
       - Hand off ownership to `orchestrator:<this-id>` with `--stage "hitl-paused"`.
       - Follow the **HITL Concurrency Rule & Optional Signaling**, and present the exact `base_change_proposal` (`paths`, `fingerprint`, `rationale`, `diff_summary`, and target checkout) to the user — never bypass with `--no-verify`.
       - Once approved, update or clear any optional HITL sidebar signal, record the receipt with `bb scripts/lint_base_changes.bb approve ...`, and launch a fresh `conflict-resolve` subagent to finish.
     - **`status == "failed"`:**
       - Verify root `main` is clean at `MAIN_BEFORE_MERGE`, unlock the `main` merge slot, increment `repair_cycles`, and either release with an audit comment (`repair_cycles > 2`) or route deterministically by `failure.recommended_routing`.
   - **On `post-merge-witness` completion:**
     - **`verdict == "PASS"`:** Proceed immediately to sub-step 4 (**Publish & Close**).
     - **`verdict == "FAIL"` or `"INCONCLUSIVE"`:** Reset unpushed local `main` cleanly (`git -C "$ROOT_PATH" reset --hard "$MAIN_BEFORE_MERGE"`), unlock the `main` merge slot, increment `repair_cycles`, and either release with an audit comment (`repair_cycles > 2`) or route deterministically by `violations[].routing`.
4. **Publish, release, close & dispatch next work (Orchestrator Only):**
   - Push verified `main` to origin:
     ```sh
     git push origin main
     ```
   - Strip the ownership marker cleanly (passing `orchestrator:<this-id>` for fast-forward / clean auto-merge / trivial conflict, or `<post-witness-taskId>` after a nontrivial conflict witness):
     ```sh
     bb .agents/skills/clear-grain-issues/scripts/gh_ownership.bb release <N> \
       --expected-task-id "<last-taskId>"
     ```
   - Verify issue `#<N>` closed automatically; if still open, comment with the pushed commit SHA + integration path & verification summary and close:
     ```sh
     gh issue close <N> -R "$REPO" --reason completed
     ```
   - **Unlock the `main` merge slot & advance immediately:**
     - Dequeue and integrate the next `merge-queued` issue via Step 3 if one is waiting.
     - Re-run `gh_ownership.bb frontier` and launch Stage 1 in parallel for any newly `unblocked_unclaimed` `grain:feature` issues up to the concurrency cap.

### Step 4: Optional Post-Clear Public Roadmap Sync

Check `app.allium` on the freshly pushed `main` per [roadmap-updates.md](../grill-me-with-docs/references/roadmap-updates.md):

- **If `app.allium` does NOT define a public roadmap contract:** skip Step 4 cleanly and proceed directly to Step 5.
- **If `app.allium` DOES define a public roadmap contract** and at least one issue merged during this run: compare the roadmap contract in `app.allium` against the issues shipped during this run and remaining open `grain:feature` / `wayfinder:future` issues. If the public roadmap is already accurate, skip to Step 5; otherwise run the 4-stage **Post-Clear Roadmap Sync Variant** in [references/stage-prompts.md](./references/stage-prompts.md), then integrate directly onto `main` via Step 3 (no `Closes #<N>`) and push `origin/main`.

### Step 5: Clean Completion

Stop once zero `unblocked_unclaimed` issues remain, zero active subagent tasks remain, and optional Step 4 is complete or skipped:
- If any issues remain `hitl-paused` now that zero subagents are in flight, follow the **HITL Concurrency Rule & Optional Signaling** (blocking prompt now permitted if supported); otherwise verify any optional T3 Code HITL sidebar signal is cleared and unpinned.
- Verify no stale claims from this orchestrator remain on any open issue.
- Present a concise final summary table listing merged & closed issues (linked title, `origin/main` commit SHA, integration path and verification result), any paused issues (branch name and exact next action), and any remaining `grain:feature` issues blocked on non-`grain:feature` open issues.
