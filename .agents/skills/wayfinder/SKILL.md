---
name: wayfinder
description: >-
  Ideate on app features across multiple sessions as a shared map of decision
  tickets on GitHub Issues (auto-detected from the current repository), slice
  settled ideas into ordered vertical implementation steps (grain:feature
  issues) ready for Grain, park deferred ideas (wayfinder:future issues), and
  optionally coordinate public roadmap updates only when the app defines a
  public roadmap contract in app.allium.
---

# Wayfinder (App Feature Ideation & Step Slicing)

When an app vision, release, or multi-feature idea is too large or foggy for a single `grill-me-with-docs` session, Wayfinder charts the unknowns as a **shared map** of **decision tickets** on GitHub Issues in the current repository (`<owner>/<repo>`), resolves them one at a time, and finishes by slicing the settled product decisions into:

1. **Ordered vertical implementation steps** (`grain:feature` issues) ready to hand off to `grain` to formally specify and build.
2. **Future features to think about** (`wayfinder:future` issues) parked cleanly for later ideation sessions.
3. **Optional immediate roadmap refreshes** (`grain:feature` issues, **only** when `app.allium` defines a public roadmap contract — cleanly skipped otherwise).

## Hard Boundaries

- **Desired features and sequencing only — never build or design Grain internals.** Every ticket resolves a product, domain, user-journey, or scope decision — never a technical layer or implementation task.
- **Never edit repository files (specs, code, or docs).** Do not modify `app.allium`, Grain Event Models, Clojure namespaces, Malli schemas, `deps.edn`, `scripts/lint_service_components.bb`, tests, or documentation files (`GLOSSARY.md`, `docs/adr/`, `docs/*`, `README.md`), and do not build code prototypes or spikes. Settle documentation content decisions (`GLOSSARY.md` entries, `docs/adr/` drafts, other doc updates) during ideation, carrying them into the emitted `grain:feature` issues (`## Planned Documentation Changes (Apply During Implementation)`) so all spec, code, test, and doc writes happen during issue implementation. Do not design candidate commands, events, read models, projections, processors, Starbase/WebMCP bindings, foundation protocols, or service-component ownership. All formal specification and implementation belong to `grain` (`elicit`, `event-model-elicit`, `decide-new-or-existing-service`, `grain-service`).
- **Keep fact-finding strictly product/domain-scoped.** Inspect `app.allium`, `GLOSSARY.md`, `docs/adr/`, and open `grain:feature` / `wayfinder:future` issues locally. Do **not** inspect `scripts/lint_service_components.bb`, `components/*-service`, or Starbase widget catalogs during ideation.
- **Protect Allium's authority.** Follow [../grill-me-with-docs/references/domain-modeling.md](../grill-me-with-docs/references/domain-modeling.md) so `GLOSSARY.md` stays pure domain vocabulary deferring to `app.allium`, and `docs/adr/` stays restricted to high-level product/domain *why* trade-offs.
- **Target the current repository only.** Detect `<owner>/<repo>` dynamically via `gh repo view --json nameWithOwner -q .nameWithOwner` (or `git remote get-url origin`). Never file, comment on, label, or edit issues in an upstream template/parent repository (such as `ObneyAI/grain-starter`) or any unrelated repository.

## Refer by Name

Every map, ticket, feature step, and future idea has a human-readable **name** (its issue title). In everything the human reads — narration, round questions, `## Decisions so far`, `## Implementation steps`, `## Future features`, and `## Out of scope` — always refer to it by its linked name (`[Issue Title](url)`), never a bare `#42` list.

## References to Load

- [references/github-tracker.md](./references/github-tracker.md) — exact `gh` CLI commands (with optional `gh-axi` drop-in note), dynamic repo detection, labels, native sub-issues, native blocking dependencies, open-queue scans, frontier query, and Mode 3 output emission.
- [references/research.md](./references/research.md) — fresh-context background subagent protocol for `wayfinder:research` tickets.
- [../grill-me-with-docs/references/grilling.md](../grill-me-with-docs/references/grilling.md) — batched frontier-round HITL interview protocol with numbered choices and `➡️` recommendations.
- [../grill-me-with-docs/references/domain-modeling.md](../grill-me-with-docs/references/domain-modeling.md) — `GLOSSARY.md` / `docs/adr/` discipline and Allium separation.
- [../grill-me-with-docs/references/feature-ideation-lens.md](../grill-me-with-docs/references/feature-ideation-lens.md) — pure-product ideation lens and the **Product Feature Brief** template for `grain:feature` issues.
- [../grill-me-with-docs/references/roadmap-updates.md](../grill-me-with-docs/references/roadmap-updates.md) — opt-in rules for public roadmap updates (activated **only** when `app.allium` defines a public roadmap contract).

## The Map

The map is a bounded GitHub issue in `<owner>/<repo>` labelled `wayfinder:map` covering an app vision, release, or multi-feature initiative. Its ideation tickets are native GitHub **sub-issues** of the map. Its emitted `grain:feature` and `wayfinder:future` issues are **standalone issues** (not sub-issues of the map), so the map closes cleanly once ideation and slicing finish while `grain:feature` issues stay open for `grain` to spec, build, and close.

The map is an **index**, not a store: each decision's full answer lives in its ticket's resolution comment; the map holds only a one-line gist + link under `## Decisions so far`. Open ideation tickets are **not** listed in the map body — they are discovered via the open sub-issues / frontier query.

```markdown
## Destination

<1–2 lines: what app-release or multi-feature ideation outcome finishes this map (ordered `grain:feature` steps ready for `grain` + `wayfinder:future` ideas for later).>

## Notes

- Target repo: `<owner>/<repo>`
- Scope: Pre-spec product feature ideation & vertical step slicing only (no `app.allium`, Grain topology, or code).
- Consult: `wayfinder`, `grill-me-with-docs` references (`grilling.md`, `domain-modeling.md`, `feature-ideation-lens.md`, `roadmap-updates.md`).
- Standing preferences: <effort-specific constraints or focus areas>

## Decisions so far

<!-- One line per resolved ideation ticket: gist + link -->

- [<Closed ticket title>](<url>): <one-line gist of the resolved decision>

## Candidate slices

<!-- Rough now-vs-later vertical cut evolved during ideation; replaced by ordered `## Implementation steps` linking emitted `grain:feature` issues in Mode 3 -->

## Not yet specified

<!-- In-scope fog too coarse to ticket yet; graduates into tickets and must be empty before Mode 3 -->

## Future features

<!-- Ideas worth revisiting in a later ideation effort; buffered as bullets during ideation and graduated into standalone `wayfinder:future` issue links in Mode 3 -->

## Out of scope

<!-- Work consciously ruled beyond the destination; closed as not_planned, never graduates -->
```

## Labels & Issue Roles

### Ideation Sub-Issues (Attached to the Map)

Every ideation ticket is a sub-issue of the map with `## Question` in its body and **exactly one** label:

- **`wayfinder:grilling`** *(HITL — default)*: A product, user-journey, domain, or scope decision resolved through live batched-round grilling with the human, using [grilling.md](../grill-me-with-docs/references/grilling.md), [domain-modeling.md](../grill-me-with-docs/references/domain-modeling.md), and [feature-ideation-lens.md](../grill-me-with-docs/references/feature-ideation-lens.md). The agent never answers HITL questions on the user's behalf.
- **`wayfinder:research`** *(AFK)*: Primary-source product/domain fact-finding (domain standards, user workflows, third-party product/API limits, compliance rules, existing `app.allium` behaviour) that a decision waits on. Resolved by a fresh-context background subagent with network access per [references/research.md](./references/research.md), posting structured findings directly on the GitHub issue.
- **`wayfinder:task`** *(HITL or AFK)*: **Non-code** prerequisite work required to unblock a product decision (e.g. verifying vendor business limits, confirming legal/compliance requirements, gathering sample domain records). Never implementation or prototyping. Drive AFK if possible; otherwise hand the human a crisp checklist.

*(There is intentionally no `prototype` ticket type — code and UI spikes are outside feature ideation.)*

### Emitted Output Issues (Standalone — NOT Sub-Issues of the Map)

Always created as standalone issues (never sub-issues of the map) so the map can close cleanly when ideation ends:

- **`grain:feature`**: A self-contained, vertical, user-deliverable feature step formatted with the **Product Feature Brief** template from [feature-ideation-lens.md](../grill-me-with-docs/references/feature-ideation-lens.md). Feature steps are wired with native GitHub `blocked_by` dependency edges to encode step order. Owned by `grain` (`elicit` → `event-model-elicit` → `propagate` → `grain-service`) to specify, implement, and close.
- **`wayfinder:future`**: A deferred future feature idea worth thinking about in a later ideation effort — short problem/idea summary, why deferred, and link back to the map that surfaced it. Closed when adopted into a future map or consciously dropped.

## Optional Public Roadmap Updates (Modes 1, 2, and 3)

Check `app.allium` first per [roadmap-updates.md](../grill-me-with-docs/references/roadmap-updates.md):
- **If `app.allium` does NOT define a public roadmap contract:** skip all roadmap touchpoints completely in Modes 1, 2, and 3.
- **If `app.allium` DOES define a public roadmap contract:** when a session in Mode 1, Mode 2, or Mode 3 materially changes public user-facing plans, confirm exact plain-English copy with the user and emit a standalone, unblocked `grain:feature` roadmap-refresh issue (never a sub-issue of the map, never blocking or blocked by feature slices), recording its link under `## Decisions so far`. In Mode 3, also attach `## Planned Roadmap Update (Apply When Shipped)` to each completing user-facing slice as appropriate.

## Claiming, Blocking, and Frontier

- **Claim first:** Assign an ideation ticket to `@me` before doing any work so concurrent sessions skip it.
- **Native blocking:** Wire dependencies with GitHub's native `blocked_by` issue dependency API — both between ideation tickets (during Modes 1–2) and between `grain:feature` issues (during Mode 3).
- **Ideation frontier:** Open, unassigned sub-issues of the map with zero open blockers, in map order.

## Fog vs. Future Features vs. Out of Scope

- **Ticket when** you can state an in-scope product/domain question sharply now, even if it is blocked by another ticket.
- **`## Not yet specified` (fog) when** an area is in scope for this map, but too coarse to phrase as sharp tickets until earlier decisions settle. Do not pre-slice fog into speculative tickets. Fog must empty before Mode 3.
- **`## Future features` when** an idea is valuable to think about later, beyond this map's delivery horizon. Buffer it as a concise bullet in `## Future features` during Modes 1–2 (avoiding mid-map issue churn), then emit standalone `wayfinder:future` issues in Mode 3.
- **`## Out of scope` when** an idea or existing ticket is consciously rejected or ruled beyond the destination. Close any such ticket (`--reason not_planned`), add one line explaining why with a link under `## Out of scope`, and keep it out of `## Decisions so far` and `## Future features`.

## Slicing Ideas into Implementation Steps

Wayfinder thinks actively about how to turn product ideas into buildable **implementation steps** — strictly as **vertical, user-deliverable feature slices**, never technical layers:

- **Default slicing strategy:** **Walking skeleton → incremental vertical capabilities → automations & polish.**
  1. **Step 1 (Walking skeleton):** The thinnest end-to-end feature slice that delivers real user or operator value on its own.
  2. **Steps 2..N (Incremental vertical capabilities):** Independent capabilities layered in dependency order, each delivering concrete product value on top of its prerequisites.
  3. **Later steps / `wayfinder:future` (Automations & polish):** Conveniences, nice-to-have automations, secondary views, and speculative extensions deferred out of early steps.
- **Sizing check:** Each `grain:feature` step should be focused enough for one clean `grain` cycle (`elicit` → `event-model-elicit` → `propagate` → `grain-service`). If a candidate step bundles multiple independent user journeys or feels oversized, split it into sequential vertical steps.
- **Boundary check:** Never describe a step in terms of commands, events, read models, database tables, UI widget internals, or services. Every step must read as a desired product capability and its user outcome.

## Invocation Modes

Never resolve more than **one** HITL ticket — or combine Mode 1 / Mode 2 / Mode 3 — in a single session unless the user explicitly asks to continue immediately. (Parallel AFK `wayfinder:research` subagents are part of that session and do not violate this boundary.)

### Mode 1: Chart the Map

Triggered when the user invokes `wayfinder` with an app vision, release idea, or large multi-feature concept.

1. **Load references, detect `<owner>/<repo>`, read local product facts, and scan open GitHub queues.**
   - Read [references/github-tracker.md](./references/github-tracker.md), [grilling.md](../grill-me-with-docs/references/grilling.md), [domain-modeling.md](../grill-me-with-docs/references/domain-modeling.md), [feature-ideation-lens.md](../grill-me-with-docs/references/feature-ideation-lens.md), and [roadmap-updates.md](../grill-me-with-docs/references/roadmap-updates.md).
   - Inspect `app.allium`, `GLOSSARY.md`, and `docs/adr/` (if present). Do **not** inspect `scripts/lint_service_components.bb` or `components/*-service`.
   - Scan open `grain:feature` and `wayfinder:future` issues in `<owner>/<repo>` so you avoid duplicating planned work and can surface relevant `wayfinder:future` ideas for adoption.
2. **Name the destination.** Grill in batched rounds (numbered choices + `➡️` recommendations) to pin down the initiative destination, scope boundary, and whether any existing `wayfinder:future` issues are being adopted into this map. Settle any emerging `GLOSSARY.md` terms or qualifying product ADRs inline during the conversation and record them on the map/tickets (without editing repo files yet) so they carry into `## Planned Documentation Changes (Apply During Implementation)` on emitted `grain:feature` issues.
3. **Map the frontier (breadth-first).** Grill breadth-first across product dimensions (outcomes/non-goals, actors & desired journeys, domain concepts, product constraints) to surface the decision areas, dependencies, fog, a rough initial cut of `## Candidate slices`, and obvious `## Future features` to park early so ideation stays focused on what ships now.
   - **Check size:** If this surfaces no real fog and reduces to a single feature that fits cleanly in one session, **do not create a map** — tell the user and offer to finish directly with `grill-me-with-docs`.
4. **Create the map issue** (`wayfinder:map`) in `<owner>/<repo>` with `## Destination`, `## Notes`, empty `## Decisions so far`, sketched `## Candidate slices`, sketched `## Not yet specified`, any initial buffered `## Future features`, and any initial `## Out of scope`.
   - If this map adopts any existing `wayfinder:future` issue(s), comment on each linking the new map and close them (`--reason completed`).
5. **Opt-in roadmap check:** Only if `app.allium` defines a public roadmap contract and charting warrants an immediate refresh, confirm copy with the user, create the standalone unblocked roadmap-refresh `grain:feature` issue, and record its link under `## Decisions so far`.
6. **Create ideation tickets in two passes:**
   - **Pass 1:** Create each sharp ticket with its single `wayfinder:<type>` label and link all of them as native sub-issues of the map.
   - **Pass 2:** Wire native `blocked_by` dependency edges and update any cross-references using real issue numbers (never placeholder `#<n>` references).
7. **Launch parallel `wayfinder:research` subagents.** For each unblocked `wayfinder:research` ticket just created, launch a fresh-context background subagent following [references/research.md](./references/research.md). As subagents finish, record their one-line gists under `## Decisions so far` in the map body sequentially so concurrent writes never clobber each other.
8. **Stop.** Charting is one session's work; do not hand-resolve HITL tickets in the charting session. Present the linked map and frontier summary.

### Mode 2: Work Through the Map

Triggered when the user invokes `wayfinder` with an open map (URL, issue number, or title) that still has open sub-issues or `## Not yet specified` fog. A specific ticket is optional.

1. **Load references and the map** (low-res map body only — do not eagerly read every child ticket body).
2. **Select and claim the ticket.** Use the user-named ticket if given; otherwise run the frontier query in [references/github-tracker.md](./references/github-tracker.md) and pick the first open, unblocked, unassigned sub-issue. **Claim it immediately** (`--add-assignee @me`) before doing any work.
3. **Resolve according to its `wayfinder:<type>` label:**
   - Read the label (the ticket body never repeats the type).
   - Zoom related or closed tickets on demand only.
   - For `wayfinder:grilling`: run batched frontier rounds with numbered choices + `➡️` recommendations, staying strictly at product/desired-feature level, settling `GLOSSARY.md` terms and offering product/domain ADRs sparingly per [domain-modeling.md](../grill-me-with-docs/references/domain-modeling.md) and recording those planned doc changes in the ticket resolution (without editing repository files yet).
   - For `wayfinder:research`: run [references/research.md](./references/research.md).
   - For `wayfinder:task`: execute AFK non-code prerequisite or give the human a precise checklist and wait for completion.
4. **Record the resolution:**
   - Post the settled answer as a comment on the ticket and close it (`--reason completed`).
   - Re-read the latest map body (another session may have edited it) and append `- [<Ticket Title>](<url>): <one-line gist>` under `## Decisions so far`.
5. **Advance the map:**
   - Create any newly-surfaced ideation tickets and wire sub-issue + blocking edges in two passes.
   - Graduate any newly-specifiable fog out of `## Not yet specified` into tickets (removing the graduated item from fog).
   - Refine `## Candidate slices` if the new decision clarifies step boundaries.
   - Buffer any newly surfaced later ideas under `## Future features` (do not create `wayfinder:future` issues yet).
   - Close any ticket exposed as beyond the destination (`--reason not_planned`) and record it under `## Out of scope`.
   - Update or close any tickets invalidated by the new decision.
   - If `app.allium` defines a public roadmap contract and this resolution materially changes public plans, run the opt-in roadmap refresh check per [roadmap-updates.md](../grill-me-with-docs/references/roadmap-updates.md).
   - Launch fresh-context background subagents for any newly unblocked `wayfinder:research` tickets.
6. **Check for Mode 3 Readiness:**
   - If the open sub-issues list **and** `## Not yet specified` are both empty, tell the user that ideation on the map is settled and ready for **Mode 3: Slice & Sequence** — then **stop** (unless the user explicitly asks to run Mode 3 right away).

### Mode 3: Slice & Sequence (Map Closure & Handoff)

Triggered when the user invokes `wayfinder` on an open map whose sub-issues and `## Not yet specified` are both empty (or immediately after Mode 2 if the user explicitly asks to continue).

1. **Load full context.** Read references, the latest map body, `app.allium`, `GLOSSARY.md`, `docs/adr/`, open `grain:feature` issues (to link cross-map prerequisites), and zoom closed decision tickets as needed so no settled decision is lost.
2. **Grill the Slice & Sequence frontier.** Run batched frontier rounds (numbered choices + `➡️` recommendations) with the user using the **Walking skeleton → incremental vertical capabilities → automations & polish** strategy to finalize:
   - The ordered list of vertical `grain:feature` steps (verifying each delivers user value, respects the pure-product boundary, and is sized for one focused `grain` cycle).
   - Prerequisite edges between steps (including any prerequisite on an already-open `grain:feature` issue).
   - Which buffered items under `## Future features` should be emitted as `wayfinder:future` issues (merging duplicates, promoting anything now essential, or moving rejected items to `## Out of scope`).
   - Only if `app.allium` defines a public roadmap contract: whether an immediate standalone roadmap-refresh issue or post-ship roadmap promotions on completing slices are needed per [roadmap-updates.md](../grill-me-with-docs/references/roadmap-updates.md).
3. **Confirm before emitting.** Present the final ordered step list and future-feature list, and get the user's explicit confirmation.
4. **Emit standalone output issues in two passes** (see [references/github-tracker.md](./references/github-tracker.md); do **not** attach them as sub-issues of the map):
   - **Pass 1:** Create each `grain:feature` issue using the **Product Feature Brief** template in [feature-ideation-lens.md](../grill-me-with-docs/references/feature-ideation-lens.md), and create each `wayfinder:future` issue (short idea summary, why deferred, link to the map).
   - **Pass 2:** Wire native `blocked_by` edges between `grain:feature` feature steps to encode step order, and edit each `grain:feature` body so `## Step Order & Prerequisites` contains real linked issue titles and URLs (never placeholder numbers).
5. **Finalize and close the map:**
   - Re-read the map body, replace `## Candidate slices` with an ordered `## Implementation steps` section listing every emitted `[<Feature Title>](<url>)` in step order (noting prerequisites), and replace buffered `## Future features` bullets with linked `[<Future Idea Title>](<url>)` entries.
   - Close the map issue (`--reason completed`).
6. **Hand off to Grain.** Present the linked ordered `grain:feature` steps (highlighting the unblocked Step 1 feature(s) ready to pass into `grain` → `elicit` + `event-model-elicit`) and the linked `wayfinder:future` ideas for future ideation.
