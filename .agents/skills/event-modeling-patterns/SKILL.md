---
name: event-modeling-patterns
description: >-
  Enforce Event Modeling cheatsheet patterns (Command, View, Automation,
  Translation) and the "What is left on disk after a shutdown?" durability
  rule in Grain topologies and Clojure service implementations.
---

# Event Modeling Patterns for Grain

Apply these repo-owned invariants whenever designing service topology (`event_model.clj`), implementing Grain services (`commands.clj`, `queries.clj`, `read_models.clj`, `processors.clj`, `periodic_tasks.clj`, `views.clj`), or witnessing diffs. Keep vendored upstream skills (`grain-*`, `event-model*`, `allium`, `distill`, `elicit`, `tend`, `propagate`, `weed`, `witness`) untouched; this skill owns our repository-specific Event Modeling guardrails.

---

## 1. Command Pattern (`Screen / Processor / Translator → Command (reads Read Model) → Event`)

Commands are the sole write boundary for domain state transitions. Triggered by a **Screen**, **Processor**, or **Translator**, a `defcommand` handler validates inputs against durable internal state (`Read Model → Command` or event history) and appends only its own domain events.

### Do
- Validate command inputs and authorization at the boundary, read only the projections/events required to check domain invariants (`Read Model → Command`), and return `{:command-result/events [...]}` from `defcommand`.
- Declare accurate command topology metadata in `event_model.clj` matching runtime handlers: `:grain.event-model/reads` for read models consulted during validation, `:grain.event-model/produces` for emitted events, and `:grain/allium` rule links pointing to the governing `:rule` declarations in `app.allium`.
- Emit a domain intent/fact event and let an owning **Automation** processor handle follow-up work across services or against external APIs.
- When staging external media or files before a command (for example, uploading an object or attachment to an external blob store), either record durable intent first or pair the upload with a durable cleanup/orphan-reclamation path so failed commands never leak unreferenced blobs.

### Never
- **Never invoke another command inside `defcommand`** (no Command → Command / cross-service Command-calls-Command arrows). Cross-service reactions must flow asynchronously through emitted events and a downstream Automation processor.
- **Never bypass commands with raw `es/append`** from HTTP adapters, views, queries, webhooks, or sibling services.
- **Never perform irreversible pre-commit external mutations** (`AuthProvider` / Stytch, `EmailSender` / Resend / SES, or external object storage / job APIs) before the domain command commits without durable cleanup. If the event store append fails or races, an external deletion or third-party side effect cannot be rolled back.

---

## 2. View Pattern (`Event → Read Model → Query → UI`)

Views project historical events into version-1 read models and serve them through strictly read-only queries.

### Do
- Keep every `defquery` handler **strictly read-only**: read from version-1 read models (with bounded reads and tenant/account authorization) and return query data or pure Datastar Hiccup.
- Trigger state changes exclusively through explicit user/agent write commands (`POST` / Datastar command actions) or asynchronous Automation processors.

### Never
- **Never invoke a write command or mutate durable state during a query or `GET` render** (no Query → Command or View → Command arrows). Rendering a page or polling a query must remain idempotent and side-effect-free.

---

## 3. Automation Pattern (`Event → To-Do Read Model → To-Do Query → Processor → Command → Event`)

Automations drive both **pure internal workflows** (cross-service sagas, internal state reactions, housekeeping) and **outbound external integrations** (calling external APIs such as `AuthProvider` / Stytch, `EmailSender` / Resend / SES, or third-party job/webhook services) from durable To-Do projections.

### Do
- **Follow `emv/connection-grammar` strictly:** Route every Automation through a To-Do Query — `command -> event -> read-model -> query -> todo-processor -> command` (`read-model -> query -> todo-processor`). In `emv/intent-edges`, a processor's `:reads` names its To-Do `:query` (the durable work list), while `:subscribes` / `:topics` is runtime wake-up wiring naming trigger events.
- **Enforce strictly one owning processor per To-Do Read Model / work-item state partition.** Partition pending work into disjoint To-Do Read Models (for example, separate dispatch vs. polling automations) so two processors never race to claim or mutate the same work item.
- **Read pending work from an explicit To-Do Read Model (via its To-Do Query)** in every `defprocessor` so the processor verifies each item is still actionable in durable projection state before acting.
- **Choose the matching upstream Grain `defprocessor` return shape:**
  1. **Pure event emission (`{:result/events [...]}`):** For internal state transitions that append follow-up events directly (optionally guarded by `:result/cas`), return `{:result/events [...]}` atomically with the checkpoint, or `{}` when no actionable work remains.
  2. **Checked internal command dispatch:** When a processor invokes an internal command (for example, bridging services), inspect the command outcome explicitly — propagate `::anom/busy` without advancing the checkpoint (never checkpoint `:busy` as success, per `todo-processor-v2.allium` `StorageFailureIsNotCheckpointSuccess`), and record durable failure, retry, or dead-letter events for non-transient anomalies.
  3. **Outbound external I/O via `:result/effect` + `:result/checkpoint`:** Return a zero-argument `:result/effect` paired with `:result/checkpoint`, `:result/on-success`, and `:result/on-failure`:
     - Prefer `:result/checkpoint :after` with deterministic **idempotency keys** derived from durable event/work-item IDs: Grain runs `:result/effect`, then atomically commits `:result/on-success` (or `:result/on-failure` on exception) with the checkpoint. Because a crash between the effect and checkpoint commit can replay the effect, deterministic idempotency keys make retries safe.
     - Use `:result/checkpoint :before` only when at-most-once semantics are required and the trade-off (a crash after checkpointing can leave the effect undone) is explicitly documented alongside any recovery path.
- **Keep `defperiodic` triggers disjoint, pure, and stateless by default:** Define a separate `defperiodic` trigger per independent To-Do Read Model, guard each business period with `:result/cas` to prevent multi-node duplicate firing, and write each handler as a pure **stateless** function of `[tenant-id tick]` (per `periodic-task.allium` `TriggerHandler.DeterministicPerFire`) running at **coarse cadences** (e.g., every 5–15+ minutes or cron), letting the downstream processor inspect the To-Do Query and return `{}` when idle. Reserve `docs/adr/`-backed idle-quiet guards strictly for **high-frequency** external polling schedules (preferring inbound webhooks/Translation or coarser intervals whenever possible).

### Never
- **Never bypass the To-Do Query in `event_model.clj`:** Both `read-model -> todo-processor` and `event -> todo-processor` are `:flow/illegal-connection` under `emv/connection-grammar`.
- **Never declare `:reads #{}` on a `defprocessor`** to act blindly on raw events without consulting a To-Do Read Model via its To-Do `:query`.
- **Never perform imperative external I/O inside a `defprocessor` body and return `{}`** instead of returning `:result/effect` + `:result/checkpoint` (`:result/on-success` / `:result/on-failure`).
- **Never swallow exceptions inside `:result/effect`** (for example, `(catch Exception _ nil)`): swallowing exceptions hides external outages from Grain's `TodoFailed` telemetry and prevents `:result/on-failure` and durable failure recording from running.
- **Never silently ignore or drop command anomalies** or checkpoint `::anom/busy` storage failures as completed work.
- **Never couple unrelated To-Do Read Models behind one shared `defperiodic` trigger**, omit `:result/cas` on period-scoped schedules, or introduce mutable context atoms / `bases/` wiring to force idle checks onto coarse-cadence `defperiodic` triggers.

---

## 4. Translation Pattern (`External Event/Webhook → Translator → Command → Internal Event`)

External systems speak their own schemas, delivery guarantees, and retry semantics. Translation isolates the domain by converting inbound external payloads directly into internal Commands.

### Do
- Authenticate and validate inbound external webhooks, callbacks, and external events at the adapter boundary, then **translate** them directly into internal domain Commands (`External Event/Webhook → Translator → Command → Internal Event`), which emit internal Events.
- External systems never write into internal Read Models — in Grain, **Read Models only consume internal events**.
- When heavy or decoupled processing is needed, model **two-step async ingestion** as Translation (`Webhook → Command → RawEvent`) followed by standard Automation (`RawEvent → Read Model → Query → Processor → Command → DomainEvent`).
- Make translation idempotent against duplicate or out-of-order external webhook deliveries using durable external event IDs.

### Never
- **Never let external systems or webhook handlers write into or mutate internal Read Models directly.**
- **Never bypass internal Commands with raw `es/append`** when ingesting inbound external notifications.

---

## 5. "What is left on disk after a shutdown?"

Every durable workflow must survive an abrupt JVM crash or deployment restart without losing work, duplicating irreversible side effects, or stranding state in memory.

### Do
- Treat the **Event Store** (domain events plus `:grain/todo-processor-checkpoint` events) as the **sole durable source of truth** on disk. Persist every domain fact, pending work item input, idempotency marker, and retry state in the Event Store.
- Treat **LMDB** version-1 read-model projections as **disposable/wipeable derived caches** that can be deleted and **rebuilt from event history** cleanly on restart.
- Before approving any in-memory state, ask **"What is left on disk after a shutdown?"** and verify that a clean restart from the Event Store on disk reconstructs all required application behaviour.

### Never
- **Never hold mutable in-process `atom` state affecting application behaviour** (pending jobs, queues, runtime context registries, coordination locks, rate/quota balances, or workflow flags) unless explicitly justified in a `docs/adr/` Architecture Decision Record as ephemeral single-node streaming, caching, or anti-abuse state whose loss on restart is safe by design.

---

## 6. Anti-Pattern Checklist

Audit every `event_model.clj` proposal, implementation diff, and Stage 4 Witness review against these concrete failure modes:

- [ ] **Overlapping automation ownership & illegal connections:** Do two processors read or transition the same To-Do Read Model / work-item state partition (for example, an immediate dispatch processor and a polling processor racing on the same pending work queue), or does `event_model.clj` bypass the To-Do Query (`read-model -> todo-processor` or `event -> todo-processor`)? Fix by splitting into disjoint To-Do Read Models with strictly one owning processor each and routing every Automation through `read-model -> query -> todo-processor`.
- [ ] **Command → Command coupling:** Does a `defcommand` invoke another command directly (for example, one service's command synchronously invoking another service's write helper)? Fix by emitting an event and bridging via an Automation processor.
- [ ] **Irreversible pre-commit external deletion:** Does a `defcommand` delete external state (for example, calling `AuthProvider` / Stytch user deletion or deleting external storage objects) before committing the domain event (such as `:user/deleted`)? Fix by committing the domain event first and executing external deletion in a post-commit Automation processor.
- [ ] **Pre-commit external upload leaking orphans:** Does an upload flow write blobs to external object storage before command commit with no durable cleanup when the command fails? Fix by ensuring durable tracking or cleanup of uncommitted/failed uploads.
- [ ] **Imperative processor I/O, `:reads #{}`, swallowed exceptions & anomaly drops:** Does any `defprocessor` run imperative external I/O and return `{}` instead of `:result/effect` + `:result/checkpoint` (`:result/on-success` / `:result/on-failure`), swallow exceptions with `(catch Exception _ nil)` inside `:result/effect`, use `:reads #{}`, checkpoint `::anom/busy`, or silently drop command anomalies (for example, during account erasure or outbound email delivery)? Fix by adding explicit To-Do Read Models/Queries, propagating `::anom/busy`, handling anomalies durably, and using `:result/effect` + `:result/checkpoint` cleanly for external I/O.
- [ ] **Coupled periodic triggers, stateful periodic hacks & write side effects in `GET` queries:** Does a single `defperiodic` trigger drive multiple unrelated processors, omit `:result/cas`, or introduce mutable atoms / `bases/` wiring instead of staying a pure stateless `[tenant-id tick]` trigger at a coarse cadence (reserving ADR-backed idle guards strictly for high-frequency polling)? Does any `defquery` execute a write command or mutate state during a `GET` render? Fix by splitting disjoint, stateless `:result/cas` periodic triggers (letting processors return `{}` when idle) and keeping `defquery` strictly read-only.
- [ ] **Hidden mutable `atom` state:** Does the change introduce a mutable `atom` affecting application behaviour without an explicit `docs/adr/` justification? Fix by persisting durable state in the Event Store and projecting disposable LMDB read models from event history.
