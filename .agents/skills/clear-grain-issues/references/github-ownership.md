# GitHub Queue, Ownership & Closure Protocol

All actionable feature issues live in the current repository (`<owner>/<repo>`) under the **`grain:feature`** label, authored with the canonical **Product Feature Brief** template from [`brief-to-issues`](../../brief-to-issues/SKILL.md) / [`wayfinder`](../../wayfinder/SKILL.md). Standard GitHub CLI (`gh`) is used by default; if `gh-axi` is installed, it works as a drop-in wrapper (set `GRAIN_GH_CLI=gh-axi` for `gh_ownership.bb`).

## Dynamic Repository Guard & Queue Rules

- **Auto-detect `<owner>/<repo>` dynamically:** Resolve via `gh repo view --json nameWithOwner -q .nameWithOwner` (or `git remote get-url origin`). The helper script [`gh_ownership.bb`](../scripts/gh_ownership.bb) auto-detects the repo when `--repo` is omitted and refuses to target `ObneyAI/grain-starter` unless `--allow-upstream` is explicitly passed.
- **Actionable queue:** By default, clear **only** open issues labelled `grain:feature`.
  - Strictly ignore all `wayfinder:*` issues (`wayfinder:map`, `wayfinder:grilling`, `wayfinder:research`, `wayfinder:task`, `wayfinder:future`).
  - Only work on a non-`grain:feature` issue if the user explicitly names its issue number(s).
- **Native GitHub dependencies are the machine source of truth:** Rely solely on `issue_dependencies_summary.blocked_by == 0` (which counts **all** open blockers of any label, including `bug`, `enhancement`, or unlabelled issues). Do not parse `## Step Order & Prerequisites` or the Mermaid `## Dependency Graph` to determine readiness.
- **Race safety with `brief-to-issues`:** `brief-to-issues` creates issues blockers-first, wires native `blocked_by` edges immediately, never overwrites existing open issue bodies, and preserves `<!-- grain-orchestrator:start --> ... <!-- grain-orchestrator:end -->` blocks.

## Ownership Marker Format

Ownership is recorded directly in the GitHub issue body inside a delimited trailing block so a **single** `gh api` frontier query sees both `blocked_by` counts and active claims without per-issue comment fetches:

```markdown
<!-- grain-orchestrator:start -->
<!-- grain-orchestrator:claim {"task_id":"<taskId>","stage":"<stage>","claimed_at":"<ISO-8601>","branch":"<branch>","orchestrator_thread":"<sessionId>"} -->
> **In progress (automated):** Claimed by task `<taskId>` (`<stage>`, branch `<branch>`).
<!-- grain-orchestrator:end -->
```

Invariants:
- Keep the `<!-- grain-orchestrator:claim {...} -->` JSON strictly single-line.
- Never include `--` inside any claim string value (HTML comment safety; enforced by `gh_ownership.bb`).
- Always re-read the live issue body immediately before adding, transitioning, or removing a claim block.
- Strip the block cleanly on **both** successful completion (before/at closure) and failure/pause/abort (posting a concise audit comment explaining why ownership was released).

## CLI Commands (`gh_ownership.bb`)

All commands run from the repository root checkout via Babashka (`bb`). Pass `--repo OWNER/REPO` to override dynamic repository detection.

### 1. Scan the live frontier

```sh
bb .agents/skills/clear-grain-issues/scripts/gh_ownership.bb frontier
```

Returns JSON with:
- `unblocked_unclaimed`: open `grain:feature` issues with `blocked_by == 0` and `claim == null` — **ready to dispatch immediately**.
- `claimed`: open `grain:feature` issues currently carrying a `grain-orchestrator:claim` block (with their `task_id`, `stage`, `branch`, `claimed_at`).
- `blocked`: open `grain:feature` issues with `blocked_by > 0` and no active claim.

### 2. Claim an issue when Stage 1 launches

Call immediately after launching Stage 1 (`spec-topology`) so no concurrent orchestrator picks up the same issue:

```sh
bb .agents/skills/clear-grain-issues/scripts/gh_ownership.bb claim <N> \
  --task-id "<stage1-taskId>" \
  --stage "spec-topology" \
  --branch "pending" \
  --orchestrator "<orchestrator-session-id>"
```

If another active `task_id` already claimed `#<N>`, `claim` exits non-zero and refuses to overwrite it.

### 3. Hand off ownership between stages

Call every time an issue transitions to the next stage (`propagate-tests`, `implement`, `validate-witness`, `merge-queued`, `merging`, optional `conflict-resolve`, optional `post-merge-witness`, or repair retry):

```sh
bb .agents/skills/clear-grain-issues/scripts/gh_ownership.bb handoff <N> \
  --from-task "<previous-taskId>" \
  --to-task "<next-taskId>" \
  --stage "<next-stage>" \
  --branch "<worktree-branch>" \
  --orchestrator "<orchestrator-session-id>"
```

Valid stage names:
- `spec-topology`
- `propagate-tests`
- `implement`
- `validate-witness`
- `merge-queued` (set `--to-task "orchestrator:<orchestrator-id>"` when Stage 4 passed while another issue currently holds the sequential `main` merge slot)
- `merging` (set `--to-task "orchestrator:<orchestrator-id>"` while the orchestrator commits the worktree branch, integrates into `main`, and runs conditional post-merge checks)
- `conflict-resolve` (optional; set `--to-task "<conflict-taskId>"` when a nontrivial merge conflict is delegated to a fresh conflict-resolution subagent on `main`)
- `post-merge-witness` (optional; set `--to-task "<post-witness-taskId>"` when a read-only witness verifies `main` after `conflict-resolve` before pushing)
- `hitl-paused` (optional transitional stage while waiting on human input for that issue; keep `task_id` set to `orchestrator:<orchestrator-id>` so no other orchestrator steals a paused issue, or release with a comment if abandoning)

### 4. Release ownership on completion, pause, or failure

On successful merge & push (right after the orchestrator pushes `origin/main` and right before confirming closure; pass `orchestrator:<orchestrator-id>` for direct merges, or `<post-witness-taskId>` after a nontrivial conflict witness, as `--expected-task-id`):

```sh
bb .agents/skills/clear-grain-issues/scripts/gh_ownership.bb release <N> \
  --expected-task-id "<last-taskId>"
```

On failure, repair-cap exhaustion, or cancellation (always include a concise `--comment` explaining why ownership was released and where any partial worktree branch sits):

```sh
bb .agents/skills/clear-grain-issues/scripts/gh_ownership.bb release <N> \
  --expected-task-id "<last-taskId>" \
  --comment "Released automated ownership after <reason>. Branch: \`<branch>\` (not merged)."
```

### 5. Confirm closure after pushing `origin/main`

Always include `Closes #<N>` in the final commit or merge commit on `main`. After `git push origin main`:

1. Release the ownership block cleanly (`gh_ownership.bb release <N> --expected-task-id ...`).
2. Check whether GitHub auto-closed `#<N>`:
   ```sh
   REPO="$(gh repo view --json nameWithOwner -q .nameWithOwner)"
   gh issue view <N> -R "$REPO" --json state -q .state
   ```
3. If still open, post the commit SHA & verification summary and close as completed:
   ```sh
   gh issue comment <N> -R "$REPO" \
     --body "Merged and verified on \`main\` at \`<short-sha>\` (<integration-path>: <verification-summary>)."
   gh issue close <N> -R "$REPO" --reason completed
   ```

## Handling Stale Claims

If `frontier` reports an issue under `claimed` that does **not** belong to this orchestrator run:

1. Inspect the claim (`bb .agents/skills/clear-grain-issues/scripts/gh_ownership.bb inspect <N>`).
2. Check whether the recorded `task_id` / `orchestrator_thread` is still active in your agent harness.
3. **If active:** Leave the issue alone — another orchestrator or task owns it.
4. **If dead/orphaned:** Only take over if the user confirms or you have verified the previous orchestrator run is terminated/completed/failed; use `--force` on `claim` (or `release` with an audit comment first) so stale locks never stall the queue silently.
