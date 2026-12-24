# Wayfinder GitHub Tracker

All Wayfinder maps, ideation decision tickets, emitted `grain:feature` steps, and `wayfinder:future` ideas live as GitHub Issues in the current repository (`<owner>/<repo>`). Examples below use the standard GitHub CLI (`gh`); if `gh-axi` is installed, it works as a drop-in wrapper for `gh`.

## Dynamic Repository Detection & Guard

Resolve the target repository once at the start of every session:

```sh
REPO="$(gh repo view --json nameWithOwner -q .nameWithOwner)"
```

*(Fallback if `gh repo view` cannot infer from a detached worktree: parse `git remote get-url origin`.)*

- **Always pass `-R "$REPO"`** on every listing or mutating `gh` command.
- **NEVER** create, edit, label, comment on, or close issues in an upstream template/parent repository (such as `ObneyAI/grain-starter`) or any other unrelated repository. Verify `$REPO` matches your intended project repository before the first write.

## Labels

Only these six labels are used across Wayfinder ideation and its outputs (never triage or implementation-layer labels):

### Map & Ideation Sub-Issues
- `wayfinder:map` — parent app/initiative feature ideation map issue
- `wayfinder:grilling` — HITL grilling decision ticket (sub-issue of a map)
- `wayfinder:research` — AFK primary-source product/domain research ticket (sub-issue of a map)
- `wayfinder:task` — non-code prerequisite task unblocking a decision (sub-issue of a map)

### Standalone Output Issues (Not Sub-Issues of the Map)
- `grain:feature` — ready-to-spec vertical feature step queued for `grain` to specify, implement, and close
- `wayfinder:future` — deferred future feature idea to revisit in a later Wayfinder session

## Mode 1: Scan Existing Queues

Before charting a new map, scan open ready-to-spec features and deferred future ideas so you avoid duplication and can adopt relevant `wayfinder:future` issues:

```sh
gh issue list -R "$REPO" --state open --label "grain:feature" --limit 50
gh issue list -R "$REPO" --state open --label "wayfinder:future" --limit 50
```

When a new map adopts an existing `wayfinder:future` issue, comment with a link to the map and close it as completed:

```sh
gh issue comment <future-number> -R "$REPO" \
  --body "Adopted into Wayfinder map [<Map Title>](<map-url>)."
gh issue close <future-number> -R "$REPO" --reason completed
```

## Map & Ideation Ticket Operations (Modes 1 & 2)

### Create the map

Write the map body to a file, then run:

```sh
gh issue create -R "$REPO" \
  --title "<Initiative / Release Title>" \
  --label "wayfinder:map" \
  --body-file /path/to/map-body.md
```

### Create a child ideation ticket (Pass 1)

```sh
gh issue create -R "$REPO" \
  --title "<Decision Title>" \
  --label "wayfinder:grilling" \
  --body-file /path/to/ticket-body.md
```

Link newly created ideation tickets to the map as native GitHub sub-issues (look up the child issue's numeric REST `id` first):

```sh
CHILD_ID="$(gh api "/repos/${REPO}/issues/<child-number>" --jq .id)"
gh api -X POST "/repos/${REPO}/issues/<map-number>/sub_issues" \
  -F "sub_issue_id=${CHILD_ID}"
```

### Wire blocking edges (Pass 2)

Add native GitHub `blocked_by` dependency edges after all issue numbers exist (look up the blocker's numeric REST `id` first):

```sh
BLOCKER_ID="$(gh api "/repos/${REPO}/issues/<blocker-number>" --jq .id)"
gh api -X POST "/repos/${REPO}/issues/<blocked-issue>/dependencies/blocked_by" \
  -F "issue_id=${BLOCKER_ID}"
```

Update any cross-references in issue bodies with real issue links during this pass (never use placeholder numbers).

### Read a map or ticket

- Low-res map body (without fetching every child):
  ```sh
  gh issue view <map-number> -R "$REPO"
  ```
- Zoom a ticket including its resolution comments:
  ```sh
  gh issue view <ticket-number> -R "$REPO" --comments
  ```
- List all sub-issues of a map:
  ```sh
  gh api "/repos/${REPO}/issues/<map-number>/sub_issues" --paginate \
    --jq '.[] | {number, title, state, url: .html_url}'
  ```

### Ideation frontier query (open, unassigned, unblocked sub-issues in map order)

Because emitted `grain:feature` and `wayfinder:future` issues are standalone (not sub-issues), the map's sub-issues contain ideation tickets only. Use `gh api` so `issue_dependencies_summary.blocked_by` counts **open** blockers only (`0` means startable):

```sh
gh api "/repos/${REPO}/issues/<map-number>/sub_issues" \
  --paginate \
  --jq '.[] | select(.state == "open" and (.assignees | length) == 0 and .issue_dependencies_summary.blocked_by == 0) | {number, title, url: .html_url, labels: [.labels[].name]}'
```

To check whether any open sub-issues remain on a map (empty output + empty `## Not yet specified` = ready for Mode 3):

```sh
gh api "/repos/${REPO}/issues/<map-number>/sub_issues" \
  --paginate \
  --jq '.[] | select(.state == "open") | {number, title, url: .html_url}'
```

To inspect open blockers on a single issue:

```sh
gh api "/repos/${REPO}/issues/<issue-number>" \
  --jq '.issue_dependencies_summary.blocked_by'
```

### Claim an ideation ticket (first write before work)

```sh
gh issue edit <ticket-number> -R "$REPO" --add-assignee @me
```

### Resolve an ideation ticket

1. Post the resolution comment first:
   ```sh
   gh issue comment <ticket-number> -R "$REPO" \
     --body-file /path/to/resolution.md
   ```
2. Close the ticket as completed:
   ```sh
   gh issue close <ticket-number> -R "$REPO" --reason completed
   ```
3. Re-read the current map body right before editing so concurrent sessions' updates are preserved:
   ```sh
   gh issue view <map-number> -R "$REPO" --json body -q .body
   ```
4. Append `- [<Ticket Title>](<ticket-url>): <one-line gist>` under `## Decisions so far` (and apply any candidate-slice, fog, buffered future-feature, or out-of-scope updates), then save:
   ```sh
   gh issue edit <map-number> -R "$REPO" \
     --body-file /path/to/updated-map-body.md
   ```

### Rule a ticket out of scope

1. Post a brief comment explaining why it sits beyond the map's destination:
   ```sh
   gh issue comment <ticket-number> -R "$REPO" \
     --body "Ruled out of scope: <reason>."
   ```
2. Close as `not_planned`:
   ```sh
   gh issue close <ticket-number> -R "$REPO" --reason not_planned
   ```
3. Re-read the map body and add `- [<Ticket Title>](<ticket-url>): <gist and why it is out of scope>` under `## Out of scope` (NOT under `## Decisions so far` or `## Future features`).

## Optional Roadmap-Refresh Issues (Only When `app.allium` Defines a Public Roadmap Contract)

When `app.allium` defines a public roadmap contract and a roadmap refresh is confirmed (per [roadmap-updates.md](../../grill-me-with-docs/references/roadmap-updates.md)), create a **standalone, unblocked `grain:feature` issue** (do not attach it as a sub-issue or wire blocking edges):

```sh
gh issue create -R "$REPO" \
  --title "<Update Public Roadmap ...>" \
  --label "grain:feature" \
  --body-file /path/to/roadmap-refresh-brief.md
```

Never overwrite an already-open roadmap-refresh issue carrying an active `<!-- grain-orchestrator:start -->` ownership marker.

## Mode 3: Emit `grain:feature` & `wayfinder:future` Issues

Create both output types as **standalone issues** — do **not** attach them as sub-issues of the map.

### Pass 1: Create standalone output issues

For each vertical implementation step (body formatted with the **Product Feature Brief** template):

```sh
gh issue create -R "$REPO" \
  --title "<Feature Step Title>" \
  --label "grain:feature" \
  --body-file /path/to/feature-brief.md
```

For each deferred future feature to revisit later:

```sh
gh issue create -R "$REPO" \
  --title "<Future Feature Title>" \
  --label "wayfinder:future" \
  --body-file /path/to/future-idea.md
```

### Pass 2: Wire step order (`blocked_by`) and real links

1. Add native `blocked_by` edges between `grain:feature` issues (and any cross-map open `grain:feature` prerequisites):
   ```sh
   BLOCKER_ID="$(gh api "/repos/${REPO}/issues/<step-1-number>" --jq .id)"
   gh api -X POST "/repos/${REPO}/issues/<step-2-number>/dependencies/blocked_by" \
     -F "issue_id=${BLOCKER_ID}"
   ```
2. Update each `grain:feature` issue body so `## Step Order & Prerequisites` contains real linked issue titles and URLs:
   ```sh
   gh issue edit <feature-number> -R "$REPO" \
     --body-file /path/to/final-feature-brief.md
   ```
3. Re-read and update the map body with ordered `## Implementation steps` (linked `grain:feature` issues) and `## Future features` (linked `wayfinder:future` issues), then close the map:
   ```sh
   gh issue edit <map-number> -R "$REPO" \
     --body-file /path/to/closed-map-body.md
   gh issue close <map-number> -R "$REPO" --reason completed
   ```

### Query unblocked `grain:feature` issues ready for Grain

```sh
gh api "/repos/${REPO}/issues?state=open&labels=grain:feature&per_page=100" \
  --paginate \
  --jq '.[] | select(.issue_dependencies_summary.blocked_by == 0) | {number, title, url: .html_url}'
```
