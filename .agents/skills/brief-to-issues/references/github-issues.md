# Brief-to-Issues GitHub Operations

All `grain:feature` and `wayfinder:future` issues published by `brief-to-issues` live in the current repository (`<owner>/<repo>`). Examples below use the standard GitHub CLI (`gh`); if `gh-axi` is installed, it works as a drop-in wrapper for `gh`.

## Dynamic Repository Detection & Guard

Resolve the target repository once before listing or writing:

```sh
REPO="$(gh repo view --json nameWithOwner -q .nameWithOwner)"
```

- **Always pass `-R "$REPO"`** on every listing or mutating command.
- **NEVER** create, edit, label, comment on, or close issues in an upstream template/parent repository (such as `ObneyAI/grain-starter`) or any other unrelated repository. Confirm `$REPO` is your intended project repository before the first write.

## Labels

Use only the Grain ideation output labels:

- `grain:feature` — vertical, one-context-window feature slice formatted with the **Product Feature Brief** template, ready for `grain` to specify, implement, and close.
- `wayfinder:future` — deferred future feature idea to revisit in a later ideation session.

Do not invent new labels or apply implementation-layer labels.

## Machine-Readable Contract With Automated Runners

- **Actionable queue:** Only open `grain:feature` issues are actionable for `grain` implementation (`wayfinder:*` labels are ideation/future-parking only).
- **Native dependency edges are the source of truth:** Automated schedulers rely on GitHub's native `issue_dependencies_summary.blocked_by == 0` (which counts open blockers of any label). Wire native `blocked_by` edges immediately as slices are created in Pass 1. `## Step Order & Prerequisites` and `## Dependency Graph` are human/agent-readable mirrors of those native edges.
- **Automated ownership markers:** An open `grain:feature` issue may contain a delimited trailing ownership block (`<!-- grain-orchestrator:start --> ... <!-- grain-orchestrator:end -->`) indicating an active automated task claim. Never overwrite an existing open issue's body or strip that block (attach new dependencies via the native `blocked_by` API and comments instead, and note any active claim when presenting the Step 4 review).

## Step 1: Scan Open Issues & Existing Dependencies

Inspect all open issues in `$REPO` (including `grain:feature`, `enhancement`, `bug`, unlabelled, and `wayfinder:future`) with their current dependency counts so you catch dependencies against any open issue:

```sh
gh api "/repos/${REPO}/issues?state=open&per_page=100" \
  --paginate \
  --jq '.[] | select(.pull_request == null) | {number, title, url: .html_url, labels: [.labels[].name], blocked_by: .issue_dependencies_summary.blocked_by, blocking: .issue_dependencies_summary.blocking}'
```

When a specific open issue looks like a potential prerequisite, downstream dependent, or overlap, read its full body and dependency edges before proposing a link:

```sh
gh issue view <number> -R "$REPO" --comments
gh api "/repos/${REPO}/issues/<number>/dependencies/blocked_by" --jq '.[].number'
```

*(Ignore `wayfinder:map`, `wayfinder:grilling`, `wayfinder:research`, and `wayfinder:task` ideation sub-issues as implementation blockers unless explicitly linked as origin context.)*

## Step 5 (Pass 1): Create Issues in Dependency Order (Blockers First)

Write each issue body to a temporary file and create issues blockers-first so each downstream issue can be linked to real blocker IDs immediately.

### Create a `grain:feature` issue

```sh
gh issue create -R "$REPO" \
  --title "<Feature Slice Title>" \
  --label "grain:feature" \
  --body-file /path/to/feature-brief.md
```

Immediately wire native `blocked_by` edges for every blocker whose issue number already exists:

```sh
BLOCKER_ID="$(gh api "/repos/${REPO}/issues/<blocker-number>" --jq .id)"
gh api -X POST "/repos/${REPO}/issues/<new-issue-number>/dependencies/blocked_by" \
  -F "issue_id=${BLOCKER_ID}"
```

### Create a `wayfinder:future` issue (deferred spin-offs)

```sh
gh issue create -R "$REPO" \
  --title "<Deferred Future Feature Title>" \
  --label "wayfinder:future" \
  --body-file /path/to/future-idea.md
```

## Step 5 (Pass 2): Reconcile Native Edges, Real Links & Dependency Graphs

Skip Pass 2 only when a single standalone `grain:feature` issue was created with zero dependencies on any other open issue.

1. **Wire any remaining native blocking edges** (including wiring an approved new blocker onto an existing open issue):

   ```sh
   BLOCKER_ID="$(gh api "/repos/${REPO}/issues/<blocker-issue>" --jq .id)"
   gh api -X POST "/repos/${REPO}/issues/<blocked-issue>/dependencies/blocked_by" \
     -F "issue_id=${BLOCKER_ID}"
   ```

   If you add a native blocker onto an already-open issue (approved in Step 4), leave a concise comment linking the new prerequisite instead of overwriting that issue's body:

   ```sh
   gh issue comment <existing-open-issue> -R "$REPO" \
     --body "Depends on newly filed prerequisite [<New Slice Title>](<new-slice-url>)."
   ```

2. **Update every created `grain:feature` issue body** so `## Step Order & Prerequisites` contains real linked `[Issue Title](url)` entries and `## Dependency Graph` (included whenever dependencies with other open issues exist) contains real GitHub issue numbers and quoted labels with `(this issue)` on that issue's own node:

   ```sh
   gh issue edit <feature-number> -R "$REPO" \
     --body-file /path/to/final-feature-brief.md
   ```

3. **Adopt any approved existing `wayfinder:future` issue(s):**

   ```sh
   gh issue comment <future-number> -R "$REPO" \
     --body "Adopted into [<Feature Slice Title>](<feature-url>)."
   gh issue close <future-number> -R "$REPO" --reason completed
   ```

## Query Unblocked `grain:feature` Issues Ready for Grain

```sh
gh api "/repos/${REPO}/issues?state=open&labels=grain:feature&per_page=100" \
  --paginate \
  --jq '.[] | select(.issue_dependencies_summary.blocked_by == 0) | {number, title, url: .html_url}'
```
