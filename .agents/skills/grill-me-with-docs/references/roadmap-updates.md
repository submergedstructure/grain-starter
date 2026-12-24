# Opt-In Public Roadmap Updates

This workflow supports an **opt-in** public roadmap hook for downstream applications that expose a user-facing roadmap page (for example `/roadmap`) or landing-page upcoming summary specified in `app.allium`.

## Activation Check (Opt-In Only)

Before considering any roadmap update in `grill-me-with-docs`, `wayfinder`, `brief-to-issues`, or `clear-grain-issues`:

1. Read `app.allium` (read-only) and check whether the application defines a public roadmap contract (such as `contract PublicRoadmap` or any contract/surface specifying a public roadmap page or upcoming-plans summary).
2. **If no public roadmap contract exists in `app.allium`:**
   - **Skip all roadmap touchpoints cleanly.**
   - Do not ask roadmap questions during ideation, do not add a `## Planned Roadmap Update (Apply When Shipped)` section to `grain:feature` briefs, do not file standalone roadmap-refresh issues, and skip the post-clear roadmap sync step in `clear-grain-issues`.
3. **If a public roadmap contract exists in `app.allium`:**
   - Follow the exact editorial rules, section structure, and surface invariants declared in that contract in `app.allium`, using the two touchpoints below.

## Why Ideation Never Edits Roadmap Files Directly

When a downstream application specifies its public roadmap in `app.allium`, roadmap content is live product behaviour verified by tests. Ideation skills therefore **never edit `app.allium`, source files, or tests directly**:

1. **Read current roadmap state from `app.allium` only** (never inspect `components/*-service`).
2. **Settle plain-English roadmap copy with the user during ideation** (just like `GLOSSARY.md` and `docs/adr/`).
3. **Deliver changes through `grain:feature` GitHub issues** so `grain` / `clear-grain-issues` updates `app.allium`, tests, and implementation cleanly.

## General Editorial Guardrails (Supplementing the App's `app.allium` Contract)

Unless the application's roadmap contract in `app.allium` specifies otherwise:

- **Plain user language only.** Write for end users, not engineers. Avoid internal engineering jargon (framework, database, hosting, architecture terms) and exclude internal maintenance, refactoring, or housekeeping tasks.
- **Curated and date-free.** Avoid calendar release dates, quarters, or sprint timelines unless the app's own contract explicitly requires them.
- **No GitHub links or issue numbers.** Keep user-facing copy free of repository URLs or `#<n>` issue numbers.
- **Respect the contract's exact section structure** (for example, `Recently Shipped`, `Coming Soon`, `On the Horizon`, plus any landing-page upcoming summary defined in `app.allium`). Roll multi-slice initiatives into cohesive user-facing themes rather than exposing thin vertical slice boundaries 1-to-1.
- **Skip non-user-facing work.** Internal maintenance, invisible refactors, bug fixes, or narrow polish tweaks do not belong on a public roadmap.

## Touchpoint 1: Immediate Upcoming Roadmap Refresh (Standalone Unblocked `grain:feature` Issue)

When a public roadmap contract exists in `app.allium` and user-facing plans change meaningfully (during `wayfinder` Mode 1, 2, or 3, or at `grill-me-with-docs` / `brief-to-issues` handoff):

1. **Inspect current state (read-only):**
   - Read the public roadmap contract(s) in `app.allium`.
   - Scan open `grain:feature` issues in the target repository for any already-open roadmap-refresh issue so you do not file conflicting duplicates (never overwrite an open issue carrying an active `<!-- grain-orchestrator:start -->` ownership marker).
   - Compare queued roadmap items against live capabilities already specified in `app.allium` to catch any already-shipped items ready for promotion.
2. **Settle exact plain-English copy with the user** (numbered choices + `➡️` recommendation).
3. **Emit as a standalone, unblocked `grain:feature` issue** using the **Product Feature Brief** template:
   - State the exact settled plain-English roadmap changes under `## Scope & Explicit Non-Goals` (with `## Planned Roadmap Update (Apply When Shipped)` set to `"No changes — this issue is the roadmap update itself"`).
   - Keep it completely unblocked relative to newly ideated feature slices (no native blocking edges in either direction).
   - In `grill-me-with-docs` chat-only opt-out, include the settled copy directly in the chat summary instead of filing an issue.

## Touchpoint 2: Post-Ship Roadmap Promotion (Inside Completing `grain:feature` Briefs)

When a public roadmap contract exists in `app.allium`:

1. **Assign to the completing slice only:**
   - For a single-issue user-facing feature represented on the roadmap, include its post-ship promotion under `## Planned Roadmap Update (Apply When Shipped)`.
   - For a multi-slice initiative, attach the promotion to the **final vertical slice** that makes the user-facing capability live. Set intermediate and internal slices to `"No changes"`.
2. **Full Grain lifecycle execution:**
   - When implementing a brief with a non-empty `## Planned Roadmap Update (Apply When Shipped)`, `grain` / `clear-grain-issues` carries it through **Stage 1 (`app.allium`) → Stage 2 (roadmap tests) → Stage 3 (implementation) → Stage 4 (witness)**.
