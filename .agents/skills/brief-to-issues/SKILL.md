---
name: brief-to-issues
description: >-
  Break a settled Product Feature Brief, feature ideation conversation, or
  existing feature issue into manageable, one-context-window vertical
  grain:feature GitHub issues in the current repository with native blocking
  edges and a Mermaid dependency graph when dependencies with other open issues
  exist, without intruding on Grain's specification or implementation ownership.
---

# Brief to Issues (Vertical Slicing & GitHub Publishing for Grain)

Turn a settled feature ideation conversation (such as the end of `grill-me-with-docs`), a **Product Feature Brief**, or an existing feature issue into one or more **vertical, independently verifiable `grain:feature` GitHub issues** in the current repository (`<owner>/<repo>`), sized so `grain` can handle each issue in a **single fresh context window** — with native blocking edges and a **Dependency Graph** whenever dependencies with other open issues exist.

## Hard Boundaries

- **Pure product vertical slices only — never intrude on `grain`.** Every issue describes desired user/operator outcomes, actors, end-to-end user journeys, explicit scope & non-goals, and observable product-level acceptance expectations.
- **Never edit repository files (specs, code, or docs), and never design Grain internals.** Do not modify `app.allium`, Grain Event Models, Clojure namespaces, Malli schemas, `deps.edn`, `scripts/lint_service_components.bb`, tests, or documentation files (`GLOSSARY.md`, `docs/adr/`, `docs/*`, `README.md`). Record all planned documentation changes decided during ideation inside the owning `grain:feature` GitHub issue(s) under `## Planned Documentation Changes (Apply During Implementation)` so writing those files is deferred until issue implementation. Do **not** inspect `scripts/lint_service_components.bb`, `components/*-service`, application source code, or Starbase UI widget catalogs. Do not design or name commands, events, read models, projections, queries, todo processors, periodic tasks, Malli schema shapes, Clojure namespaces, file paths, SQL tables, Datastar signals, Starbase/WebMCP bindings, foundation protocols, service-component ownership, or code prefactoring/expand-contract tasks. All formal specification, topology, architecture, and implementation belong exclusively to `grain` (`elicit`, `event-model-elicit`, `decide-new-or-existing-service`, `grain-service`).
- **Protect Allium's authority & domain docs.** Issue titles and briefs must use canonical domain vocabulary from `app.allium`, `GLOSSARY.md`, and settled planned glossary terms, and respect product/domain trade-offs in `docs/adr/` and settled planned ADRs — without authoring Allium rule syntax or inventing competing terms.
- **Target the current repository only.** Detect `<owner>/<repo>` dynamically via `gh repo view --json nameWithOwner -q .nameWithOwner` (or `git remote get-url origin`). Never create, edit, label, comment on, or close issues in an upstream template/parent repository (such as `ObneyAI/grain-starter`) or any unrelated repository.
- **Always confirm before writing to GitHub.** Present the proposed slice breakdown, dependency edges, and dependency graph to the user and get explicit approval before creating or editing any GitHub issues.
- **Stop after publishing.** Once the approved issues are live on GitHub, hand off to `grain` — do not start specifying or implementing unless the user explicitly asks to switch to `grain`.

## References to Load

Read these references before slicing or publishing (skip any already loaded in the current session):

- [references/github-issues.md](./references/github-issues.md) — exact `gh` CLI commands (with optional `gh-axi` drop-in note), dynamic repo detection, open-issue scan, two-pass creation/linking/graph-update flow, and unblocked frontier query.
- [../grill-me-with-docs/references/feature-ideation-lens.md](../grill-me-with-docs/references/feature-ideation-lens.md) — pure-product boundary, off-limits Grain details, and the canonical **Product Feature Brief** template.
- [../grill-me-with-docs/references/roadmap-updates.md](../grill-me-with-docs/references/roadmap-updates.md) — opt-in public roadmap rules (activated **only** when `app.allium` defines a public roadmap contract).
- [../grill-me-with-docs/references/grilling.md](../grill-me-with-docs/references/grilling.md) — batched question format with numbered choices and `➡️` recommendations for the breakdown review step.

## Procedure

### 1. Gather Product Context & Scan Open Issues

1. **Detect `<owner>/<repo>` and read source material:**
   - Resolve `REPO="$(gh repo view --json nameWithOwner -q .nameWithOwner)"`.
   - When invoked at the end of `grill-me-with-docs` (or directly in an active conversation), work from the settled product decisions already in context — do not re-grill settled decisions.
   - If the user passes an existing GitHub issue number or URL, fetch its full body and comments (`gh issue view <num> -R "$REPO" --comments`).
2. **Load product/domain docs (if not already read in this session):**
   - `app.allium` (read-only: existing actors, canonical names, product behaviour, and check whether a public roadmap contract is declared)
   - `GLOSSARY.md` and `docs/adr/` (if present)
   - Do **not** inspect `scripts/lint_service_components.bb`, `components/*-service`, application code, or Starbase catalogs.
3. **Scan open issues in `$REPO`** using the scan commands in [references/github-issues.md](./references/github-issues.md):
   - Inspect all open issues (`grain:feature`, `enhancement`, `bug`, unlabelled, and `wayfinder:future`), excluding `wayfinder:map` / `wayfinder:grilling` / `wayfinder:research` / `wayfinder:task` ideation sub-issues unless directly relevant as origin context.
   - Note existing open issues that a new slice depends on or unlocks, and any open `wayfinder:future` issues that this work adopts.

### 2. Slice Vertically for One Grain Context Window

Break the settled feature into **tracer-bullet vertical slices**, never horizontal technical layers:

- **Vertical, not horizontal:** Each issue must cut a narrow, complete, demoable/verifiable user or operator capability on its own. Never create layer issues (such as "data model", "backend commands/events", "read model", "UI shell", or "add tests").
- **Default sequencing strategy:** **Walking skeleton (tracer bullet) first** → **incremental vertical capabilities** in dependency order → **automations & polish** (or parked as `wayfinder:future`).
  1. **Walking skeleton:** The thinnest end-to-end feature slice that delivers real, verifiable user or operator value on its own.
  2. **Incremental capabilities:** Independent user-facing capabilities layered cleanly on top of their prerequisites.
  3. **Deferred spin-offs (`wayfinder:future`):** Nice-to-have automations, secondary views, or speculative extensions that do not belong in the current delivery wave.
- **One-context-window sizing for `grain`:** Size every `grain:feature` issue so a single fresh agent session running the full `grain` cycle (`elicit` → `event-model-elicit` → `propagate` / `event-model-propagate` → `grain-service` + Polylith verification) can complete it cleanly without context pressure or tangled scope.
  - **Split when** a candidate issue bundles multiple independent user journeys, mixes a core flow with secondary editing/search/exports/moderation, or covers enough distinct surfaces/rules to crowd a single `grain` pass.
  - **Keep as a single issue when** the settled feature is already one narrow, cohesive user journey that fits comfortably inside a single `grain` cycle.
- **Fail-before / pass-after user outcomes:** Make sure every slice's `## Actors & Desired Journeys` and `## Scope & Explicit Non-Goals` state observable user/operator outcomes that are false before the slice ships and verifiable on their own once it ships, without relying on unbuilt downstream slices.
- **Assign planned documentation changes (`GLOSSARY.md`, `docs/adr/`, other docs) cleanly:** Place each settled documentation update from ideation under `## Planned Documentation Changes (Apply During Implementation)` on the earliest `grain:feature` slice that introduces the concept or decision (typically the walking skeleton), and reference those planned terms/ADRs in downstream slices instead of duplicating the same file write across multiple issues.
- **Opt-in public roadmap hook:** Only when `app.allium` defines a public roadmap contract (per [roadmap-updates.md](../grill-me-with-docs/references/roadmap-updates.md)), include any confirmed standalone unblocked roadmap-refresh issue and attach `## Planned Roadmap Update (Apply When Shipped)` to the completing user-facing slice. Omit completely when `app.allium` has no public roadmap contract.
- **Boundary audit:** Remove any accidental Grain implementation leakage (no commands, events, projections, Malli shapes, namespaces, file paths, service names, Starbase widgets, or code refactoring instructions). Place any noticed behavioural minutiae or open technical questions briefly under `## Deferred to Grain`.

### 3. Map Dependencies & Design the Dependency Graph

1. **Identify genuine blocking edges only:**
   - **Intra-batch edges:** Slice B depends on Slice A only when Slice A's shipped user capability genuinely gates Slice B.
   - **Cross-issue edges (existing open issues):**
     - **Upstream open blocker:** An existing open issue in `$REPO` must ship before a new slice.
     - **Downstream open issue:** A new slice genuinely gates an existing open issue (only mutate an existing open issue's dependency edge if the user approves in Step 4).
2. **Dependency Graph inclusion rule:**
   - **Include `## Dependency Graph`** in every created `grain:feature` issue that has **any dependency relationship with other open issues** — whether sibling open slices created in the same batch OR already-open issues in `$REPO`.
   - **Omit `## Dependency Graph`** only when a single created issue is completely standalone with zero dependencies on any other open issue (neither upstream nor downstream).
3. **Mermaid Dependency Graph format:**
   - Use a GitHub-rendered fenced `mermaid` `flowchart LR` block (or `flowchart TD` when there are more than ~5 nodes or wide fan-out).
   - Include the connected open dependency subgraph: upstream open prerequisites, sibling slices in this batch, and any directly unlocked open issues.
   - Always quote every node label (`n42["#42: Short Title"]`) so colons, parentheses, or punctuation never break Mermaid syntax.
   - Use real GitHub issue numbers and concise titles (filled in during Pass 2 — **never** leave `#TBD` or placeholder numbers in published issues).
   - Mark the current issue node with `(this issue)` and pre-existing open issues with `(existing open)`.
   - Point arrows from prerequisite → dependent (`n38 --> n42 --> n43`) and include the one-line legend `*Arrows point from prerequisite → dependent.*` below the diagram.

### 4. Quiz & Confirm the Breakdown With the User

Before creating or editing any GitHub issue, present the proposed breakdown clearly:

1. **Proposed `grain:feature` issues** as a numbered list in dependency order (blockers first), showing Title, Blocked by, Unlocks, What it delivers, Planned documentation changes, and One-window `grain` fit (plus roadmap updates only if `app.allium` defines a public roadmap contract).
2. **Proposed `wayfinder:future` issues** (if any deferred spin-offs were surfaced) and any existing `wayfinder:future` issues to adopt & close.
3. **Dependency Graph preview** (Mermaid flowchart) whenever dependencies with other open issues exist.
4. **Confirmation round** using the numbered-choice + `➡️` recommendation format from [grilling.md](../grill-me-with-docs/references/grilling.md), checking granularity, blocking edges (explicitly asking permission before adding a blocker onto an existing open issue), and readiness to publish to `$REPO`.

Iterate until the user explicitly approves.

### 5. Publish to GitHub (`$REPO`) & Hand Off to Grain

Follow [references/github-issues.md](./references/github-issues.md) using a clean two-pass write so every native edge, link, and Mermaid node uses real GitHub issue numbers:

1. **Pass 1 (dependency order — blockers first):**
   - Create each approved `grain:feature` issue in `$REPO` using the **Product Feature Brief** template in [feature-ideation-lens.md](../grill-me-with-docs/references/feature-ideation-lens.md), and immediately wire native `blocked_by` edges for every blocker whose issue number already exists.
   - Create any approved `wayfinder:future` issues (short idea summary, why deferred, link to originating `grain:feature` slice(s) or context).
2. **Pass 2 (reconcile edges, real links, and Dependency Graph):**
   - Skip Pass 2 if a single standalone `grain:feature` issue was created with zero dependencies on any other open issue.
   - Wire any remaining native `blocked_by` edges (including onto an existing open issue only if approved in Step 4, posting a brief comment rather than overwriting its body).
   - Edit each created `grain:feature` issue body so `## Step Order & Prerequisites` lists real linked `[Issue Title](url)` entries and `## Dependency Graph` has real issue numbers and titles with `(this issue)` on that issue's own node — zero placeholders.
   - If adopting any approved `wayfinder:future` issue(s), comment linking the created `grain:feature` issue(s) and close them (`--reason completed`).
   - Do **not** close or overwrite an existing non-`wayfinder:future` source issue unless explicitly asked.
3. **Present the published issues & hand off to Grain:**
   - List every created `grain:feature` issue by its linked name (`[Issue Title](url)`) in dependency order, clearly highlighting the **unblocked starting issue(s)** ready to pick up first.
   - List any created `wayfinder:future` issues by linked name.
   - Point the user to `grain` (`elicit` + `event-model-elicit`, plus `decide-new-or-existing-service` if service ownership is unclear) to implement each unblocked issue in its own fresh context window.
