# Domain Modeling (Grain + Allium Separation)

Actively sharpen the domain's ubiquitous language and decide hard-to-reverse boundary trade-offs during ideation — settling the exact documentation content with the user while recording planned documentation changes in the resulting GitHub issue(s) and deferring all repository file writes until issue implementation, without encroaching on `app.allium` or Grain implementation details.

## Strict Separation from `app.allium`

This repository maintains exactly one Allium specification at `app.allium`. Preserve a clean division of responsibilities:

| Artifact | Owns | Must NEVER Contain |
| --- | --- | --- |
| `app.allium` | Canonical behavioural specification: entities, attributes, rules, preconditions, state transitions, durations, invariants, surfaces, contracts. | *(Read-only during ideation — edited later via `elicit` / `tend`.)* |
| `GLOSSARY.md` | Pure ubiquitous domain vocabulary: 1–2 sentence plain-English definitions of *what a concept IS* + `_Avoid_` synonyms. | Entity fields/types, rules, preconditions, state lifecycles, durations, invariants, commands/events/read-models, or Clojure/Malli/SQL details. |
| `docs/adr/NNNN-<slug>.md` | *Why* a hard-to-reverse, surprising product or domain-scope trade-off was chosen (and what was rejected). | Restatements of Allium behavioural rules (*what*), service/topology boundaries, or Clojure/Malli/SQL/Datastar implementation plans (*how*). |

### Rules for Deferring to `app.allium`

1. **Read `app.allium` first.** Before introducing or refining any domain term, check whether `app.allium` already names an entity, actor, surface, or contract for that concept (e.g. `Account`, `Operator`, `User`).
2. **Defer to canonical Allium names.** Do not invent a competing synonym for a concept already established in `app.allium`.
3. **Surface conflicts explicitly.** If the user uses a term that collides with or redefines something in `app.allium` or `GLOSSARY.md`, call it out immediately in the grilling round and let the user decide whether they mean the existing concept or a distinct new one.
4. **Feed forward into `elicit` / `tend` and implementation.** Settled domain terms and product ADRs decided during ideation are recorded under `## Planned Documentation Changes (Apply During Implementation)` in the resulting `grain:feature` GitHub issue(s) so `elicit` / `tend` use the canonical vocabulary and the documentation files are written cleanly when the issue is implemented.

## Deferring Repository File Writes Until Implementation

- **Do not create or edit repository documentation files during ideation.** Never write to `GLOSSARY.md`, `docs/adr/`, `docs/*`, or `README.md` during a `grill-me-with-docs` session.
- **Make all content decisions during the session.** Every domain term definition, `_Avoid_` synonym list, ADR decision/rationale/considered options/consequences, and any other product-level documentation change is still decided and confirmed with the user during the ideation interview.
- **Record exact ready-to-apply changes in the GitHub issue.** Place each settled documentation change in the owning `grain:feature` issue's `## Planned Documentation Changes (Apply During Implementation)` section so the implementer applies it verbatim when building that issue (creating `GLOSSARY.md` or `docs/adr/` lazily at implementation time if they do not exist yet).
- **Target file layout (applied during implementation):**
  - `GLOSSARY.md` at the repository root — created lazily when the first glossary term is implemented.
  - `docs/adr/NNNN-<slug>.md` — created lazily when the first qualifying ADR is implemented. Defer assigning the exact `NNNN` numeric prefix until implementation time (scanning `docs/adr/` then and incrementing by 1) so parallel issues never collide on ADR numbers.
  - Any other product documentation path (e.g., `docs/`, `README.md`) explicitly listed in the issue.

## Active Disciplines During Ideation

### 1. Challenge Against Existing Language

When the user uses a term that conflicts with `app.allium` or `GLOSSARY.md`, stop and ask immediately:
> "Your glossary defines **Account** as X (and `app.allium` models it as `Account`), but here you seem to mean a billing organization. Are those distinct concepts?"

### 2. Sharpen Fuzzy or Overloaded Terms

When a vague or overloaded word appears ("item", "record", "user", "entry", "status"), propose a precise domain term and list rejected synonyms under `_Avoid_`.

### 3. Stress-Test With Concrete Scenarios

Probe boundaries between concepts with concrete domain scenarios ("If a member leaves an organization while an invite is pending, is that still an **Invitation** or a revoked record?") to sharpen definitions — without writing Allium rules yet.

### 4. Settle `GLOSSARY.md` Changes Inline (Record in Issue, Write at Implementation)

When a domain term crystallizes during the interview, confirm its exact canonical name, 1–2 sentence plain-English definition, and `_Avoid_` synonyms with the user right away — and record it in your session ledger of planned documentation changes **without editing `GLOSSARY.md` yet**. At handoff, carry the exact ready-to-apply entries into `## Planned Documentation Changes (Apply During Implementation)` on the owning `grain:feature` GitHub issue so `GLOSSARY.md` is updated when that issue is implemented.

#### Target `GLOSSARY.md` Format (Ready to Apply at Implementation)

```markdown
# Domain Glossary

Plain-English ubiquitous language for this application. Behavioural rules,
attributes, and invariants live exclusively in `app.allium`.

## Language

**Workspace**:
A tenant-scoped collaborative environment owned by an organization where members
manage shared work.
_Avoid_: Project, team, account

**Invitation**:
An explicit offer granting a named email address permission to join a
**Workspace**.
_Avoid_: Request, link, token
```

**Glossary rules:**
- **Be opinionated.** Pick one canonical term and put rejected synonyms under `_Avoid_`.
- **Keep definitions tight.** 1–2 sentences max. Define *what it IS*, never fields, lifecycles, durations, or rules.
- **Bold cross-referenced terms** (`**Workspace**`) inside other definitions so relationships read naturally.
- **Domain concepts only.** Exclude general programming or Grain framework terms (`command`, `event`, `projection`, `read model`, `Malli`, `Datastar`, `tenant context`).
- **Group under subheadings** under `## Language` only when natural domain clusters emerge.

### 5. Offer ADRs Sparingly

Only offer to create an ADR when **all three** criteria are true:

1. **Hard to reverse:** Changing course later carries meaningful product, data-model, or boundary migration cost.
2. **Surprising without context:** A future contributor will ask "why on earth did they choose this?"
3. **Result of a real trade-off:** Genuine alternatives were evaluated and rejected for specific reasons.

If any criterion is missing, skip the ADR. Ask the user during the interview whether to record an ADR (or include it as a question in the round). When accepted, settle the exact slug, title, decision paragraph, optional `Considered Options` / `Consequences`, and any ADR it supersedes **during the session**, and record that ready-to-apply ADR spec under `## Planned Documentation Changes (Apply During Implementation)` in the owning `grain:feature` GitHub issue **without creating the file yet**.

#### What Qualifies During Feature Ideation

- **Product & domain scope boundaries:** Explicit non-goals or tenancy/ownership rules at the product level that constrain future features ("Invitations are per-workspace only, never cross-organization").
- **Rejected non-obvious product alternatives:** Product or workflow decisions a future reader might otherwise try to re-litigate.
- **External product/compliance commitments:** Binding business, legal, or user-visible external dependencies with lasting product consequences.

#### What Does NOT Qualify During Ideation

- Behavioural rules, validation limits, or expiry windows (belong in `app.allium` via `elicit`).
- Service-component ownership, bounded-context splits, foundation protocols, Event Model topology, or Clojure/Malli/SQL/Datastar/Starbase/Polylith implementation choices (owned by `grain` and `decide-new-or-existing-service`).

#### Target ADR Format (`docs/adr/NNNN-<slug>.md`, Applied at Implementation)

Record the proposed `<slug>`, title, body, and any superseded ADR in the GitHub issue. When implementing the issue, scan `docs/adr/` for the highest numeric prefix and increment by 1 (`0001-...`, `0002-...`).

```markdown
# {Short title of the decision}

{1–3 sentences: the context, what we decided, and why.}

## Considered Options

<!-- Optional: include only when rejected alternatives are worth remembering -->

- **{Option A}**: {Why it was rejected.}
- **{Option B}**: {Why it was rejected.}

## Consequences

<!-- Optional: include only when non-obvious downstream effects matter -->

- {Downstream effect on future features, specs, or service boundaries.}
```

Keep ADRs short — a single crisp paragraph is ideal when optional sections aren't needed. When a later decision supersedes an existing ADR, settle the new ADR (listing the old decision under `Considered Options`) and note the superseded ADR file to delete under `## Planned Documentation Changes (Apply During Implementation)` so the deletion happens together with creating the new ADR at implementation time (Git preserves history).

### 6. Other Planned Documentation Changes

If the feature also requires updates to other product-level documentation (for example, human how-to guides in `docs/` or discovery links in `README.md`), agree on what needs to change during the ideation session and record the target file path and planned update under `## Planned Documentation Changes (Apply During Implementation)` in the owning GitHub issue — deferring the file edit until issue implementation.
