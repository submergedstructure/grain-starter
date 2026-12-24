# Grilling Protocol

Interview the user relentlessly until you reach a shared understanding. Map the conversation as a **design tree**: every decision branches into the downstream decisions that hang off it.

## Frontier Rounds

Work the tree in **batched rounds**:

- The **frontier** is every decision whose prerequisites are already settled — the questions you can ask *now* without guessing at answers you haven't heard yet.
- Ask the **entire frontier in one round**. Never drip one question at a time when multiple independent decisions are ready, and never include a question whose framing depends on another question still open in the same round (save it for the next round).
- After each user reply, recompute the frontier: settled decisions push the frontier outward and unlock downstream questions.

## Required Round Format

Every HITL question in a round MUST include:
1. A numbered question header (`❓ **Q1** - **<title>**`)
2. Concise framing (multi-paragraph only when needed)
3. **Numbered answer choices** (`1.`, `2.`, `3.`, ...) with the recommended choice listed cleanly
4. A `➡️` recommendation line

Word each question so replying `yes` accepts your recommended answer, while also allowing the user to pick a choice number (e.g. `Q2: 2`) or override with custom text:

```markdown
❓ **Q1** - **<question title>**: <concise question body explaining the trade-off or choice>

1. <recommended option>
2. <alternative option>
3. <another viable option>

➡️ **1** — <brief rationale for the recommended option>

---

❓ **Q2** - **<question title>**: <concise question body>

1. <recommended option>
2. <alternative option>

➡️ **1** — <brief rationale>
```

Keep questions focused on real product, domain, and scope-boundary decisions. Wait for the user's reply before advancing to the next round.

## Facts vs. Decisions

- **Facts are the agent's job, never the user's.** Never ask the user about something you can look up in the repository, tools, or primary documentation.
- **Decisions are the user's job.** Never silently answer a HITL decision yourself.
- **Subagent delegation for fact-finding:**
  - For broad local-doc fact-finding that would clutter your context, delegate to a fresh-context read-only research subagent and wait for its result before forming the next round.
  - For quick, targeted local lookups (a few files), read them directly.
  - For external documentation or primary-source lookups requiring web/network access, use web search or a fresh-context subagent with network access.

## Breadth-First vs. Depth-First

- **Default (depth-first to closure):** Used by `grill-me-with-docs` and single `wayfinder:grilling` tickets — work the entire design tree for the scoped topic until the frontier is empty.
- **Breadth-first (charting):** Used during `wayfinder` map charting — fan out across the whole problem space to surface the major decision areas, blocking relationships, and fog without diving deep into any single branch.

## Completion Rule

A grilling session is done only when the frontier is empty: every branch of the design tree visited, every factual prerequisite verified, and nothing silently assumed. Always confirm shared understanding with the user before producing the final handoff summary or recording a ticket resolution.
