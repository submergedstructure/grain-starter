---
name: grill-me-with-docs
description: >-
  Relentless pre-spec feature ideation interview that sharpens a desired feature
  in batched frontier rounds, settles ubiquitous domain language (GLOSSARY.md),
  product trade-offs (docs/adr/), other documentation updates, and optional
  public roadmap updates (only when the app defines a public roadmap contract in
  app.allium) during the session without editing repository files, emitting
  manageable one-context-window vertical grain:feature GitHub issues via
  brief-to-issues (with Mermaid dependency graphs when dependencies exist),
  without writing specs or implementation design.
---

# Grill Me With Docs (Product Feature Ideation)

Stress-test a feature idea through a structured, relentless interview until you and the user reach shared understanding — focusing strictly on desired product outcomes, actors, user journeys, and domain language while leaving all specification and implementation details to `grain`.

## Hard Boundaries

- **Desired features only.** Focus on user/operator outcomes, actors, user journeys, product-level expectations, explicit non-goals, and ubiquitous domain language.
- **Never edit repository files during ideation, and never design Grain internals.** Do not modify `app.allium`, Grain Event Models, Clojure namespaces, Malli schemas, `deps.edn`, `scripts/lint_service_components.bb`, tests, **or documentation files (`GLOSSARY.md`, `docs/adr/`, `docs/*`, `README.md`)** — and do not design candidate commands, events, read models, processors, Starbase/WebMCP bindings, foundation protocols, or service-component ownership. All **decisions about what to write** in `GLOSSARY.md`, `docs/adr/`, other product docs, and any opt-in public roadmap (when defined in `app.allium`) are still made and settled with the user during this session, then carried into the resulting `grain:feature` GitHub issue(s) so all spec, code, test, and doc writes happen during issue implementation. All formal specification and implementation belong to `grain` (`elicit`, `event-model-elicit`, `decide-new-or-existing-service`, `grain-service`).
- **Protect Allium's authority.** `app.allium` is the sole behavioural specification. `GLOSSARY.md` holds pure domain vocabulary only, and `docs/adr/` holds high-level product/domain *why* trade-offs only.
- **Do not act beyond ideation and GitHub issue slicing.** When the design tree is settled, hand off to `brief-to-issues` (the default) to slice and publish `grain:feature` issues carrying all settled `## Planned Documentation Changes (Apply During Implementation)` and (when a public roadmap contract exists in `app.allium`) any `## Planned Roadmap Update (Apply When Shipped)` or standalone unblocked roadmap-refresh issue — or output the **Product Feature Brief** in chat if the user opts out of GitHub issues. Do not edit repository files or start specifying/building unless the user explicitly asks to switch to `grain` / `elicit`.

## Procedure

### 1. Load References

Read these four reference files before asking your first question:

- [references/grilling.md](./references/grilling.md) — frontier-round interview loop, required batch format with numbered choices and recommendations, and subagent fact-finding.
- [references/domain-modeling.md](./references/domain-modeling.md) — rules for settling `GLOSSARY.md`, `docs/adr/`, and other product doc changes during ideation, keeping strict separation from `app.allium`, and deferring file writes to issue implementation.
- [references/feature-ideation-lens.md](./references/feature-ideation-lens.md) — pure-product ideation lens, off-limits Grain details, and the **Product Feature Brief** handoff template.
- [references/roadmap-updates.md](./references/roadmap-updates.md) — opt-in rules for keeping a public roadmap current **only when** `app.allium` defines a public roadmap contract (cleanly skipped otherwise).

### 2. Gather Product & Domain Facts First

Before asking the user anything, look up relevant product/domain facts yourself (directly or via a read-only research subagent):

1. Detect the target GitHub repository dynamically (`gh repo view --json nameWithOwner -q .nameWithOwner` or `git remote get-url origin`; `gh-axi` works as a drop-in wrapper for `gh` if installed).
2. Read `app.allium` for existing product behaviour, actors, entities, contracts, and check whether `app.allium` defines a public roadmap contract (if none exists, skip all roadmap touchpoints cleanly).
3. Read `GLOSSARY.md` and `docs/adr/` if they already exist.
4. Check open issues on the detected `<owner>/<repo>` via `gh` (`grain:feature`, `enhancement`, `bug`, unlabelled, and `wayfinder:future`) so you surface overlaps, potential prerequisites or downstream dependencies, and `wayfinder:future` adoption candidates early.

Do **not** inspect `scripts/lint_service_components.bb`, `components/*-service`, or UI widget catalogs during ideation — keep the boundary clean. Never ask the user a factual question you can answer from product docs or `app.allium`.

### 3. Work the Design Tree in Frontier Rounds

Run the interview following [references/grilling.md](./references/grilling.md):

- Ask the entire current frontier of undecided questions in one **batched round**, each with **numbered answer choices** and a `➡️` recommendation worded so `yes` or a number works.
- Apply [references/feature-ideation-lens.md](./references/feature-ideation-lens.md) to probe outcomes, non-goals, actors, user journeys, product constraints, and vertical slicing — staying strictly above spec and implementation design.
- If the idea turns out to span multiple interconnected features or heavy fog, tell the user and recommend switching to `wayfinder` to chart a multi-session map.
- Apply [references/domain-modeling.md](./references/domain-modeling.md) throughout:
  - Challenge fuzzy or overloaded terms and check every term against `app.allium` and `GLOSSARY.md`.
  - Settle the exact `GLOSSARY.md` wording (canonical term, 1–2 sentence definition, `_Avoid_` synonyms) with the user inline as each domain term crystallizes, and track it in session notes **without editing `GLOSSARY.md` yet**.
  - Offer a product/domain ADR (`docs/adr/NNNN-<slug>.md`) sparingly — only when all three ADR criteria hold — and, if accepted, settle its title/slug, decision rationale, optional considered options/consequences, and any superseded ADR with the user during the session **without creating the ADR file yet**.
  - Similarly, decide any other product-level documentation changes (e.g. `docs/`, `README.md`) during the session and track them for the issue brief **without editing repository files yet**.
- Apply [references/roadmap-updates.md](./references/roadmap-updates.md) **only if** `app.allium` defines a public roadmap contract:
  - Settle whether and how to update the app's public roadmap surfaces strictly according to the guardrails in `app.allium` and **without editing repository files** (skip cleanly when no roadmap contract exists in `app.allium`).
- Recompute the frontier after each reply until every branch is settled and nothing is silently assumed.

### 4. Confirm, Slice & Publish GitHub Issues via `brief-to-issues`

When the frontier is empty:

1. Confirm with the user that you have reached a shared understanding.
2. **Default handoff — write issues to GitHub via [`brief-to-issues`](../brief-to-issues/SKILL.md):**
   - Unless the user explicitly asks to keep output in chat only, load and follow [../brief-to-issues/SKILL.md](../brief-to-issues/SKILL.md) in the same conversation context to:
     - Break the settled feature into manageable, independently verifiable vertical `grain:feature` slices sized for `grain` to handle in **one fresh context window** each (keeping a single issue when it already fits cleanly in one window).
     - Record every settled documentation change (`GLOSSARY.md` entries, `docs/adr/` drafts, and any other planned doc updates) inside the owning `grain:feature` issue under `## Planned Documentation Changes (Apply During Implementation)` so writing those files is deferred until issue implementation.
     - If (and only if) `app.allium` defines a public roadmap contract, attach any settled post-ship promotion under `## Planned Roadmap Update (Apply When Shipped)` on the completing user-facing slice, and include an immediate standalone unblocked roadmap-refresh `grain:feature` issue when confirmed.
     - Check dependencies across sibling slices and other open issues on `<owner>/<repo>`, including a Mermaid **Dependency Graph** inside any issue that has dependencies with other open issues.
     - Review and confirm the proposed slice breakdown, planned documentation changes, blocking edges, dependency graph, and any deferred `wayfinder:future` spin-offs with the user before publishing.
     - Publish the approved issues to `<owner>/<repo>` via `gh` with native dependency edges, linked `## Step Order & Prerequisites`, `## Dependency Graph` (where applicable), and `## Planned Documentation Changes (Apply During Implementation)`.
3. **Chat-only opt-out:** Only if the user explicitly opts out of GitHub issues for this session, output the structured **Product Feature Brief** defined in [references/feature-ideation-lens.md](./references/feature-ideation-lens.md) directly in chat instead — still without editing repository files unless the user explicitly asks.
4. Point the user to `grain` (`elicit` + `event-model-elicit`, plus `decide-new-or-existing-service` if service ownership is unclear), highlighting the unblocked starting issue(s).
