# Feature Ideation Lens & Handoff

Use a pure product and user-behaviour lens to sharpen desired features — while leaving formal specification (`app.allium`, Grain Event Models) and implementation design (commands, events, read models, processors, Starbase/WebMCP, service ownership, Clojure, Malli, Datastar, Polylith) completely to `grain` and its downstream skills.

## How to Ideate Desired Features

Probe an idea along these product dimensions (only the ones relevant to the feature):

1. **Outcome & Explicit Non-Goals**
   - What concrete outcome becomes true for users or operators once this exists?
   - What adjacent capabilities belong to a later implementation step, a deferred future feature (`wayfinder:future`), or explicitly out of scope?

2. **Actors & Desired Journeys**
   - Who initiates actions or experiences the outcome (checking existing actors in `app.allium` such as `User` or `Operator`)?
   - What are the core end-to-end user journeys?
   - At the product level, who is allowed to do what, and what rejection, permission, or failure experiences matter to users?

3. **Domain Concepts & Vocabulary**
   - What real-world concepts are involved, and how do they relate?
   - Use concrete domain scenarios to challenge fuzzy terms and settle ubiquitous language during the session (deferring to canonical names already in `app.allium`), recording the planned `GLOSSARY.md` additions/updates in the resulting GitHub issue so writing is deferred until implementation.

4. **Product Constraints, Timing & External Touchpoints**
   - What user-visible expectations matter around visibility, immediacy, deadlines, reversals/corrections, or history?
   - Does the product rely on an external capability (e.g. email delivery, payments, third-party data) from a user/business standpoint — and what product constraints or compliance rules apply? *(Describe the user-facing need only; never design protocols, adapters, or providers.)*

5. **Vertical Slicing & Sequencing**
   - Is this small enough for `grain` to specify, test, and build cleanly in **one fresh context window** (`elicit` → `event-model-elicit` → `propagate` / `event-model-propagate` → `grain-service`)?
   - If not, how should it slice vertically into ordered, independently verifiable implementation steps: **walking skeleton (tracer bullet) first** (thinnest end-to-end feature that delivers real user value), then **incremental vertical capabilities** in dependency order, deferring **automations and polish** to later steps or `wayfinder:future`?

6. **Opt-In Public Roadmap Hook (Only When Defined in `app.allium`)**
   - Check whether `app.allium` defines a public roadmap contract (see [roadmap-updates.md](./roadmap-updates.md)). If no public roadmap contract exists in `app.allium`, skip this dimension completely.
   - When a public roadmap contract exists, settle whether this user-facing work warrants an immediate standalone unblocked roadmap-refresh `grain:feature` issue and/or a post-ship promotion on the completing slice.

## Strictly Off-Limits During Ideation

Stop yourself if you drift into any of these — they belong to `grain` (`elicit`, `event-model-elicit`, `decide-new-or-existing-service`, `grain-service`):

- Writing or editing `app.allium` syntax (entities, `rule`, `surface`, `contract`, `@invariant`).
- Authoring `event_model.clj` or Grain trace links.
- Designing candidate commands, events, read models, projections, queries, todo processors, or periodic tasks.
- Choosing Malli schema shapes, Clojure namespaces, function names, Polylith brick layouts, SQL/cache storage details, Datastar signal syntax, Starbase/WebMCP component bindings, foundation protocols, or service-component ownership (`scripts/lint_service_components.bb`, `components/*-service`).
- Creating or editing repository documentation files (`GLOSSARY.md`, `docs/adr/`, `docs/*`, `README.md`) directly during ideation — settle what to write with the user during the session, record the exact planned changes under `## Planned Documentation Changes (Apply During Implementation)` in the GitHub issue, and defer writing the files until issue implementation.
- Creating throwaway code spikes or prototypes.

If a subtle behavioural minutia (exact rounding, thresholds, timeouts) or technical question comes up that does not block product clarity, note it briefly under **Deferred to Grain** rather than designing it during ideation.

## Product Feature Brief (Handoff Template)

Use this structure as the body of every `grain:feature` GitHub issue emitted by `brief-to-issues` or `wayfinder` (and as the closing summary of `grill-me-with-docs` if the user opts out of GitHub issues):

```markdown
## Outcome & User Value

<1–3 sentences: why this feature step exists and what concrete outcome becomes true for users or operators once it ships.>

## Actors & Desired Journeys

- **<Actor>**: <Core journey or capability in plain product language — what they want to accomplish, key happy-path expectation, and meaningful product-level rejection or edge expectations.>

## Scope & Explicit Non-Goals

- **In scope for this step:**
  - <Concrete, observable user/operator capability included in this vertical slice — false before this slice ships and verifiable on its own once it ships, without relying on unbuilt downstream slices>
- **Out of scope / deferred:**
  - <Capability left to a later step, parked in `wayfinder:future`, or explicitly excluded>

## Step Order & Prerequisites

- **Builds on:** <Linked prerequisite open issue(s) mirroring native GitHub `blocked_by` edges, or "None (walking skeleton / standalone)">
- **Unlocks:** <Linked downstream open issue(s), or "None">

## Dependency Graph

<!-- Include whenever this issue has dependencies with other open issues (sibling slices or already-open issues in this repo). Omit when completely standalone. Use real issue numbers (Pass 2), quote every node label, and mark this issue as "(this issue)". -->

```mermaid
flowchart LR
  n38["#38: Prerequisite Title (existing open)"] --> n42["#42: This Slice Title (this issue)"]
  n42 --> n43["#43: Follow-On Slice Title"]
```

*Arrows point from prerequisite → dependent.*

## Context & Settled Decisions

- **Map:** <Link to parent `wayfinder:map` issue, or "Single-session `grill-me-with-docs`">
- **Decisions:** <Links to relevant closed Wayfinder decision tickets, or "None">
- **Existing domain vocabulary (`GLOSSARY.md`):** <Existing canonical terms referenced, or "None">
- **Existing product trade-offs (`docs/adr/`):** <Links to existing ADRs referenced, or "None">

## Planned Documentation Changes (Apply During Implementation)

<!-- Decisions settled during ideation; do NOT write these repository files during ideation — apply them when implementing this issue. -->

- **`GLOSSARY.md`:** <Exact ready-to-apply term definitions (`**Term**: ... _Avoid_: ...`) or revisions to add/update, or "No changes">
- **`docs/adr/`:** <Proposed `<slug>`, title, concise context/decision/why, optional `Considered Options` / `Consequences`, and any superseded ADR to delete — assign the next sequential `NNNN` prefix at implementation time — or "No changes">
- **Other docs (`docs/`, `README.md`):** <Target doc path and exact product-level update to apply during implementation, or "No changes">

## Planned Roadmap Update (Apply When Shipped)

<!-- Optional: include ONLY when app.allium defines a public roadmap contract (see roadmap-updates.md). Omit completely when no public roadmap contract exists in app.allium. Set to "No changes" for intermediate/internal slices or a standalone roadmap-refresh issue itself. -->

- **Public roadmap surfaces:** <Exact plain-English promotion/addition/revision matching the contract in `app.allium`, or "No changes">

## Deferred to Grain

<!-- Optional: include only when specific behavioural edge cases or technical questions were consciously noticed and left to Grain -->

- <Detail intentionally left for `elicit`, `event-model-elicit`, or `decide-new-or-existing-service`>

## Next Step in Grain

Pass this feature brief to `grain`:
1. Run `elicit` to formalize behaviour in `app.allium` (using the canonical vocabulary in `GLOSSARY.md` and `## Planned Documentation Changes`, plus any `## Planned Roadmap Update (Apply When Shipped)` if present) and `event-model-elicit` to design the Grain service topology (and `decide-new-or-existing-service` if service ownership is unclear).
2. Derive tests with `propagate` / `event-model-propagate`, implement with `grain-service`, and apply all `## Planned Documentation Changes (Apply During Implementation)` (`GLOSSARY.md`, `docs/adr/`, and any other listed docs).
3. Verify alignment with `weed` / `event-model-weed`, `witness`, and Polylith checks, then close this `grain:feature` issue once verified and merged.
```
