# Vancetope — Ursahooks

> **State in Vancepire:** There is exactly one server process and no count quotas for hooks. Forwarding between pods describes Vancetope.

> **Ursahooks** are project-specific, lifecycle-event-driven triggers.
> Conceptually they are the same as schedulers and events — only with
> a brain-internal occasion (process completed, inbox item
> created, insight saved, …) instead of time (scheduler) or
> HTTP (event). They lie as YAML documents under
> `_vance/hooks/<event>/<name>.yaml` in the document layer and fire a
> [`TriggerAction`](trigger-actions.md) (`recipe:` / `script:` /
> `workflow:`) through the central `ActionExecutorRegistry`.
>
> Ursahook runs land in the generic event log (see
> [scheduler §7](scheduler.md)) with `source = hook:<event>:<name>`.
>
> See also: [trigger-actions](trigger-actions.md) | [scheduler](scheduler.md) | [events](events.md) | [script-engine](script-engine.md) | [recipes](recipes.md) | [user-interaction](user-interaction.md) | [knowledge-graph](knowledge-graph.md) | [integrations-external-systems](integrations-external-systems.md)

---

## 1. Terms and delineation

| Term | What it is |
|---|---|
| **Lifecycle event** | A brain-internal point registered in `UrsaHookEventName` (e.g. `insight.saved`, `process.completed`). Statically cataloged, not user-definable. |
| **Ursahook doc** | YAML document under `_vance/hooks/<event>/<name>.yaml` in the project or `_tenant`. The file name (without `.yaml`) is the Ursahook name within the event. |
| **UrsaHookDispatcher** | Spring bean in `vance-brain` that fans a fired lifecycle event out to all active Ursahooks and calls `actionExecutorRegistry.execute(action, ctx, TriggerKind.HOOK)` per Ursahook. |
| **Ursahook action** | The `TriggerAction` from the Ursahook YAML — one of three variants (`Recipe`, `Script`, `Workflow`). The dispatcher passes it unchanged into the action executor pipeline. |

**Relation to other trigger sources:**

| Trigger | Occasion | Per occasion one YAML with one `TriggerAction` |
|---|---|---|
| **Scheduler** | Cron / one-time date | `_vance/scheduler/<name>.yaml` |
| **Event** | Inbound HTTP (`POST /brain/.../event/...`) | `_vance/events/<name>.yaml` |
| **Ursahook** | Brain-internal lifecycle event | `_vance/hooks/<event>/<name>.yaml` |

All three use the same `TriggerAction` contract and the same
`ActionExecutorRegistry`. Ursahooks are no longer a special form with
their own side-effect surface; they are a full trigger source.
In particular Ursahooks may fire **all three action variants** —
incl. `recipe:`, which spawns a ThinkProcess. The old
"Ursahooks-may-not-spawn" rule lapsed with the pipeline unification;
on the sandbox side the `TRIGGER_SCOPED` mode regulates what scripts
inside an Ursahook trigger may do (see [trigger-actions §8](trigger-actions.md)).

---

## 2. Storage layout & cascade

```
<project>/_vance/hooks/<event>/<name>.yaml      → project Ursahook
_vance/hooks/<event>/<name>.yaml                → tenant Ursahook (applies to all projects of the tenant)
```

**Lookup** for a fired event in a concrete project:

```
load(tenantId, projectId, event) → List<UrsaHookDef> :=
  documentService.listByPrefixCascade(tenantId, projectId, "_vance/hooks/" + event + "/")
    1. Project layer   → source = PROJECT
    2. _tenant layer    → source = TENANT
```

**Merge per Ursahook name:** a project Ursahook replaces a tenant Ursahook of the same name completely (no field merge). Tenant Ursahooks without a same-named project override are active in all projects of the tenant. The order of execution per event is **not specified** — Ursahooks are independent and must not rely on each other.

**There are no resource-layer defaults.** Bundled Ursahooks make no sense — no Vancetope default should write to external systems. Whoever wants standard Ursahooks for a project bootstrap delivers them via a kit (see [kits](kits.md) — Ursahook files are documents and are pulled along by the kit apply).

---

## 3. Event catalog (v1)

The catalog is centralized as the enum `UrsaHookEventName` in `vance-api`; the path key is the wire form (e.g. `process.completed`). New events come only by spec extension. Per event the payload schema of the `event` object is fixed.

| Event | Status | When it fires | Payload highlights |
|---|---|---|---|
| `process.completed` | **active** | `ThinkProcessStatusChangedEvent` with `closeReason = DONE` | `event.process.{id, name, title, sessionId, engine, recipe, closeReason, status, parentProcessId}` |
| `process.failed` | **active** | Status change with `closeReason ∈ {STALE, STOPPED, AUTO_CLOSE, ARCHIVED, USER_DELETE, ABANDONED}` | as above |
| `inbox.item.created` | **active** | `MaximegalonCreatedEvent` (every `MaximegalonService.create(...)`) | `event.item.{id, type, title, body, criticality, tags, requiresAction, recipientUserId, originatorUserId, processId?, sessionId?}` |
| `session.suspended` | **reserved** — documents are accepted, the Ursahook does not fire. No Spring event in `SessionService.suspend(...)` (v2). | — | `event.session.{id, name, projectId, reason}` (planned) |
| `session.resumed` | **reserved** — as above for `SessionService.resume(...)`. | — | `event.session.{id, name, projectId}` (planned) |
| `insight.saved` | **reserved** — the knowledge graph service layer does not exist yet. | — | `event.insight.{name, title, body, scope, tags, sourceProcessId}` (planned) |
| `relation.created` | **reserved** — as above for relations. | — | `event.relation.{from, to, type, label, weight}` (planned) |

**Reserved events** are entered in the enum and carried by all cascade/validation paths — an Ursahook document under `_vance/hooks/session.suspended/...` loads cleanly. As soon as the respective domain service publishes an `UrsaHookFireableEvent`, the Ursahook fires without a code change in the Ursahook layer.

**What is no event (v1):** tool calls (`tool.before`/`tool.after`), LLM calls, engine lifecycle steps, user login, document save. Rationale: outbound for these points is not clearly demanded today, and `tool.before` would be an **inbound Ursahook** (decides whether a call happens) — that is explicitly a v2 topic (see §11).

> **No `document.*` change hook — a deliberate, permanent decision (2026-06-29).**
> A hook that fires on document writes (`document.created` / `document.updated`)
> will **not** be introduced. It would enable **flip-flop cascades**:
> a write triggers a hook → its action (script/recipe) writes another
> document → that triggers a hook again → … (possibly with an LLM in between,
> so that the output never converges byte-identically and even a
> content-hash short circuit does not apply). A suitable counter-mechanism
> (a "stack trace" / cascade guard carried through the chain that recognizes depth
> and flip-flops and aborts) **cannot be implemented practically**:
> the context would have to travel fail-closed through **every** carrier — recipe spawn,
> script (JS in-JVM **and** Python subprocess), workflow run, inbox item and the
> document event itself (incl. cross-pod). Every uncovered carrier is a
> hole through which an unbraked cascade escapes; a net with holes is
> none. Analysis and rejected options: [`planning/rejected/ursa-cascade-guard.md`](../planning/rejected/ursa-cascade-guard.md).
> Whoever needs dynamic, derived document updates builds them **explicitly
> terminating** into an engine/a script (a deterministic DAG that itself
> decides when it is over) — not via a self-triggering hook chain.
> The concrete pattern for that is the application refresh model: triggered,
> finite transformation per click (`app_rebuild`) or a one-time save trigger —
> see `doc-kind-application` §1 "Refresh is
> triggered, not cascading".

**Sync vs. async:** All v1 events fire **asynchronously** via `ApplicationEventPublisher` → `@EventListener @Async` listener of the dispatcher. There is no synchronous event path in v1; domain operations never block on the end of an Ursahook.

---

## 4. Ursahook definition

One YAML file per Ursahook. The action schema is identical to scheduler
and event — see [`specification/trigger-actions.md`](trigger-actions.md)
for the complete variant description. Exactly one of the three
action variants is set at top level: `recipe:`, `script:` or
`workflow:`.

| Field | Type | Required | Meaning |
|---|---|---|---|
| `recipe` / `script` / `workflow` | — | **exactly one** | The `TriggerAction` variant (disjunction enforced) |
| `params` | `Map<String,Object>` | no | Passed through to the executor. The dispatcher additionally merges the event payload under `params.event` |
| `initialMessage` | `String` | `recipe:` only | First USER message for the spawned ThinkProcess |
| `runAs` | `String` | no | User identity. Default: `createdByUserId` of the Ursahook document |
| `enabled` | `boolean` | default `true` | Pause without deleting |
| `description` | `String` | recommended | One line — UI, `hook_list` |
| `timeout` | `Duration` | default `5s` | Per-Ursahook wall-clock ceiling (max. 30s). Per action the action-specific timeout additionally applies (e.g. `script.timeoutSeconds`) |
| `rateLimit` | `{ perMinute: N }` | default `vance.hooks.rate-limit-per-minute` (`60`) | Token bucket per Ursahook, same form as for [events](events.md); `0` = off. Overflow → run skipped (§7.1) |
| `maxConcurrent` | `int` | default `vance.hooks.max-concurrent` (`4`) | Runs of this Ursahook in progress at the same time (running or queued); `0` = off. Overflow → run skipped (§7.1) |
| `tags` | `List<String>` | no | Free for discovery |

### 4.1 Example — recipe Ursahook

Spawns a process via recipe when a process completes:

```yaml
# _vance/hooks/process.completed/triage-notes.yaml

enabled: true
description: Triage notes for completed analyze runs
recipe: notes-triage
params:
  parentProcessId: "${event.process.id}"
initialMessage: "Please triage the notes of the parent process."
```

### 4.2 Example — script Ursahook

Executes a document script when an inbox item is created. The
script runs in `TRIGGER_SCOPED` sandbox mode (read tools allowed,
spawn tools blocked) — details in
[trigger-actions §8](trigger-actions.md):

```yaml
# _vance/hooks/inbox.item.created/classify-sales-relevance.yaml

description: Classifies inbox items via LightLlm and tags them
script:
  source: document
  path: scripts/triage-inbox.js
  timeoutSeconds: 15
```

```javascript
// scripts/triage-inbox.js
const e = vance.params.event;       // lifecycle event payload
const verdict = vance.lightllm.call({
  recipe: "inbox-triage",
  vars: { title: e.item.title, body: e.item.body }
});
if (verdict.relevance === "high") {
  vance.tools.invoke("inbox_tag", { itemId: e.item.id, tag: "sales-hot" });
}
```

### 4.3 Example — workflow Ursahook

Starts a Magrathea workflow when a process completes:

```yaml
# _vance/hooks/process.completed/post-process.yaml

description: Trigger of the post-processing pipeline
workflow: post-process-pipeline
params:
  sourceProcessId: "${event.process.id}"
```

### 4.4 Event payload binding

The `UrsaHookDispatcher` merges the lifecycle event payload under the key
`event` into `params`. This is how the three action variants see it:

| Action | Where the payload appears |
|---|---|
| `recipe:` | Recipe `params.event` — available in the rendered prompt, in engine param Pebble templates |
| `script:` | `vance.params.event` in the script |
| `workflow:` | Magrathea workflow initial state (`state.event`) |

More on the action sandbox and the `VanceScriptApi` surface in
[script-engine](script-engine.md) and
[trigger-actions §8](trigger-actions.md).

---

## 5. Trigger path

```
1. A domain service / lifecycle listener publishes UrsaHookFireableEvent
   (Spring ApplicationEvent — see UrsaHookProcessLifecycleListener,
   UrsaHookInboxLifecycleListener).

2. UrsaHookDispatcher.onHookFireable(event) — @EventListener @Async.
   Per event tick a correlation ID of its own per Ursahook.

3. dispatch(event):
   a. defs = hookRegistry.hooksFor(tenantId, projectId, event)
   b. for every enabled doc in parallel (bounded pool, default 4):
        - Event log: TRIGGERED with source="hook:<event>:<name>",
          payload={actionType: recipe|script|workflow, description}
        - action = def.action() with inserted params.event = event.payload()
        - ctx = TriggerContext(tenant, project, runAs/createdBy,
                               correlationId, sourceTag="hook:<event>:<name>")
        - result = actionExecutorRegistry.execute(action, ctx, TriggerKind.HOOK)
        - Event log: COMPLETED (for SCHEDULED|SUCCESS) | FAILED + durationMs
          + spawnedId? + output?
```

**No retries** at the Ursahook level. Whoever needs retries builds them into the
script (with their own budget inside the `timeout`) or configures
them in the workflow action (Magrathea `catch:`).

**No cross-Ursahook order.** Ursahooks must not depend on each other.
Per event all matching Ursahooks run in parallel.

**Spawn actions are allowed.** Unlike the pre-unification spec,
a `recipe:` Ursahook may spawn a ThinkProcess. Sandbox constraints
for `script:` Ursahooks (which tools may be called) lie
uniformly in the `TRIGGER_SCOPED` mode from
[trigger-actions §8](trigger-actions.md).
- **No WebSocket dispatch.** Ursahooks are not part of the client protocol.
- **No Pebble templating in the JS Ursahook.** Only LLM Ursahooks render templates (for the prompt) — JS has the full language, that suffices.

---

## 7. Sandbox & resource limits

Ursahooks share the action sandbox from
[trigger-actions §8](trigger-actions.md). For `script:` Ursahooks the
`TRIGGER_SCOPED` scope applies: full `VanceScriptApi` with read tools and
safe write tools, **all `@SpawnTool`-marked tools are blocked by the
`ScriptToolsApi` filter** (`process_spawn`,
`scheduler_*`, `event_*`, `hook_*`). Spawning in Ursahooks therefore happens only
explicitly via a `recipe:` or `workflow:` action, not from within a
script action.

- GraalJS, `HostAccess` with allow list (`@HostAccess.Export` on
  `VanceScriptApi`).
- `IOAccess.NONE`, `allowNativeAccess=false`, `allowCreateThread=false`,
  `allowHostClassLoading=false`.
- `ResourceLimits.statementLimit` from setting `vance.hooks.statementLimit`
  (default 200,000 — smaller than the regular script limit, because
  Ursahooks should stay tight).
- Wall-clock timeout from the Ursahook doc (`timeout`) plus optionally
  `script.timeoutSeconds`. Hard via `ctx.close(true)`.
- Fresh context per run, no cross-run leak.

LLM calls within an Ursahook script run via
`vance.lightllm.call(...)` (see [light-llm-service](light-llm-service.md))
or are done by the spawned process / workflow. There is no
hook-own LLM runner any more.

### 7.1 Rate and parallelism per Ursahook

An Ursahook fires from within the brain: no caller clocks it, a frequent lifecycle event makes it run frequently. Every Ursahook therefore carries two limits next to the timeout (§4):

- **Rate** — a token bucket per Ursahook (`rateLimit.perMinute`): up to `perMinute` runs at once, after that it refills at this rate. The same class (`UrsaRateLimiter`) as for the event endpoint.
- **Parallelism** — at most `maxConcurrent` runs of the same Ursahook in progress at the same time, **queued ones counted** (the runner pool has an unbounded queue; without this limit it would grow endlessly with a slow Ursahook).

Both apply per `(tenant, project, Ursahook)`, lie in memory and are per pod — a project fires on the pod that holds it, there it is exact. After a restart or handover the buckets start full (a burst, nothing else). The check happens **before** everything else — no session, no param merge —, so a rejected run costs hardly anything.

**Overflow = skip, never queue.** A queue would only shift the load and would grow endlessly behind an Ursahook that feeds itself. The skipped run is **lost** (no retry, no dead-letter queue, §12). It stays visible nevertheless: per Ursahook and hour **one** line appears in the [activity feed](megadodo-system.md) (`outcome=skipped`, severity WARN) with the reason and the number of runs it stands for — the first skip reports immediately, further ones are counted and carried by the next entry.

Both are one half of the load calculation: **maximum load = number of active Ursahooks × limit per Ursahook.** The number of Ursahooks per project is bounded by `ursa.quota.hook.maxActive` in `_tenant` (setting form `ursa-quota`; empty or `0` = unlimited): an Ursahook above the limit keeps `enabled: true`, **but does not run** — the oldest stay active, the document is never changed, the skip appears as a throttled feed line. Only project Ursahooks are counted, none from `_tenant`; the limit applies across all events together. Details: [trigger-actions §10](trigger-actions.md). What a run costs (a `recipe:` spawns a process) is regulated by the LLM cost budgets, not these limits.

---

## 8. Event log integration

Ursahook runs use the generic event log from [scheduler §7](scheduler.md):

```
EventLogDocument {
  source        = "hook:<event>:<hookName>"   // e.g. "hook:process.completed:notify-slack"
  type          ∈ { TRIGGERED, COMPLETED, FAILED }
  correlationId = unique per Ursahook run ("hook_<uuid>")
  payload       = type-specific:
                    TRIGGERED → { actionType: "recipe"|"script"|"workflow",
                                  description?: <hook-description> }
                    COMPLETED → { durationMs, spawnedId?, output? }
                    FAILED    → { durationMs, outcome, error? }
}
```

`spawnedId` is set if the action kicked off a process or
workflow run (recipe / workflow variant). `output`
carries the structured answer of a `script:` Ursahook or the
soft result of a recipe action (e.g. `already_exists`). Detail schema
see [trigger-actions §5](trigger-actions.md).

`correlationId` links `TRIGGERED` and the terminal `COMPLETED`/`FAILED` of a run — the UI run detail can combine both lines. An explicit `triggerCorrelationId` field on the triggering process/inbox event is not in the payload in v1 (a cross reference can be made from the Mongo index `(tenantId, source, timestamp)`).

**Retention/TTL** — the setting key `hooks.eventLog.retentionDays` is reserved as a convention (default proposal 30 days), but no dedicated cleanup job for Ursahook rows runs in v1. If the volume grows, a planned TTL implementation comes (analogous to the scheduler cleanup, as soon as one exists there).

---

## 9. Bootstrap & refresh

### Project bootstrap

When activating a project on a brain pod:

1. `UrsaHookProjectLifecycleListener` listens to `ProjectEnginesStartRequested` and calls `UrsaHookService.bootstrapProject(tenantId, projectId)`.
2. The loader iterates over the `UrsaHookEventName` values and calls per event `documentService.listByPrefixCascade(tenantId, projectId, "_vance/hooks/<event>")` — `listByPrefixCascade` returns exactly one level below the prefix, hence the loop.
3. Per doc: parse YAML via `UrsaHookYamlParser` → delegates the action validation to `TriggerActionParser` (recipe/script/workflow disjunction + sub-field validation), checks the Ursahook meta fields (`enabled`, `description`, `timeout` ≤ 30 s, `tags`) and throws `UrsaHookParseException` with a clear migration hint if the old `type: js|llm` form is still present.
4. Successful defs land in the `UrsaHookRegistry` (in memory, reset atomically per project via `replace(...)`).
5. Parse errors are **logged** and the bootstrap continues. `UrsaHookService.reportParseErrors(...)` as a helper for inbox item dispatch exists, but is not wired up automatically today — bootstrap errors appear only in the brain log, not in the user inbox. The wiring follows together with the web UI (§10).

### Refresh

Three paths:

- **Tool `hook_refresh`** — callable by the agent (analogous to `scheduler_refresh`).
- **Web UI button** in the Ursahook editor.
- **Automatically after `hook_set`/`hook_delete`** — delta refresh only for the affected `<event>/<name>`.

Hot reload is delta-based, not a full re-bootstrap.

---

## 9a. Event for a non-resident project

The hook registry lies in the memory of the pod that holds the project (§9). An event that arises on **another** pod — an admin stop, a sweeper, an inbox entry via REST — used to be silently discarded, although the project and its hooks were running elsewhere. Since then the `UrsaHookRouter` decides where an event runs:

1. **Hooks in the registry of this pod** → fire here (as before).
2. **Project active here, but without a hook for the event** → nothing to do. The `_tenant` is never routed.
3. **Otherwise** (project not on this pod): on a pool of its own, bounded (2–8 threads, queue 500, on overflow discarded and logged) the router checks based on the hook documents — without registry — whether an *enabled* hook exists for the event. If not, it ends there without placement. If yes, `ProjectLocator.locate(…, autoStart=true)` resolves the owner and brings the project up if nobody holds it. If the owner is this pod, the event fires here; otherwise it goes to `POST /internal/hooks/fire` of the owner.

The internal endpoint (`UrsaHookInternalController`, protected by the `InternalAccessFilter` with the pod secret) **dispatches only locally** and never routes on — the second and last hop, so a wandering lease cannot send an event back and forth between pods. If the pod no longer holds the project, it answers `409`; the sender logs and discards. The event travels as a wire name (`process.completed`), a pod of another version fails with a readable message.

`IDLE` and `SUSPENDED` are not woken by a machine trigger (`ProjectLocator`): the event is discarded with a log line. There is no repetition and no delivery guarantee — the same as for every other hook event (§11).

That is the precondition for a project with hooks no longer having to stand permanently on one pod (`cluster-project-management.md` §2.2).

## 10. Agent tools & REST

Five tools in the `hook` toolset, implemented in v1:

| Tool | Labels | Effect |
|---|---|---|
| `hook_list` | `read-only, hook` | All Ursahooks of the project (event, name, `actionType`, enabled, source, last run from event log). |
| `hook_get(event, name)` | `read-only, hook` | Complete YAML of an Ursahook plus the shaped metadata (`UrsaHookDto` with the action variant). |
| `hook_set(event, name, yaml)` | `write, hook` | Upsert: validates YAML via `UrsaHookYamlParser` (action disjunction + event existence + timeout ceiling), creates the Ursahook or replaces the body completely (the previous state is auto-archived by the document layer), triggers a delta refresh. The response carries `created: true|false`. |
| `hook_delete(event, name)` | `write, hook` | Trashes the document, removes the entry from `UrsaHookRegistry`. |
| `hook_refresh` | `admin, hook` | Complete reload of all Ursahooks of the project; not contained in the standard toolset. |

REST endpoints (all in `vance-brain`, tenant authority via `RequestAuthority.enforce`):

```
GET    /brain/{tenant}/project/{project}/hooks                              # all Ursahooks, sorted
GET    /brain/{tenant}/project/{project}/hooks/{event}                      # Ursahooks of an event
GET    /brain/{tenant}/project/{project}/hooks/{event}/{name}               # detail (UrsaHookDto)
PUT    /brain/{tenant}/project/{project}/hooks/{event}/{name}               # create/update (idempotent)
DELETE /brain/{tenant}/project/{project}/hooks/{event}/{name}
POST   /brain/{tenant}/project/{project}/hooks/refresh
GET    /brain/{tenant}/project/{project}/hooks/{event}/{name}/events        # event log, paginated via `limit`
```

**Web UI editor — planned, not built in v1.** Tooling plan (`packages/vance-face/hooks.html`, MPA pattern):
- List per event with enabled/disabled toggle
- CodeMirror 6 for the YAML body
- Action type dropdown (recipe / script / workflow), analogous to the scheduler editor
- Run history per Ursahook (right panel) from the event log
- No live update (analogous to scheduler — REST snapshots suffice)

The REST surface is ready; a UI consumer can build on it as soon as the web roadmap addresses that.

---

## 11. What v1 does NOT do

- **No inbound Ursahooks.** In particular no `tool.before`/`llm.before` (policy gate). Rationale: a gate that blocks the tool loop synchronously is a latency and correctness risk (an Ursahook crash blocks the process). If policy gates come, they need a spec of their own incl. default-allow behavior on Ursahook crash, audit trail and a separate timeout class.
- **No Ursahook chains.** Ursahook A does not trigger Ursahook B — firing `event` in an Ursahook is not in the surface. With `recipe:`/`workflow:` actions that can internally trigger other lifecycle events (e.g. `process.completed` through the spawned worker), a chain de facto arises — the Ursahook mechanism itself however knows no cross-Ursahook order or dependency.
- **No field-level merges** between tenant and project Ursahooks of the same name (override is all-or-nothing).
- **No override of the count quota per Ursahook.** The number of active Ursahooks per project is a tenant setting, not an Ursahook doc field. (`rateLimit` and `maxConcurrent` on the other hand are deliberately doc fields, §4.)
- **No Ursahook versioning.** The document layer carries audit/history; an Ursahook has no `version` semantics of its own.
- **No sub-selection on the event payload.** Whoever wants "only if `process.recipe == 'analyze'`" builds that into the script body or uses a pre-step in the workflow — no declarative `when:` field in v1, because that would be a second language.
- **No resource-layer default.** Bundled Ursahooks do not exist.
- **No streaming output** from the Ursahook. The return value of an Ursahook is irrelevant for the triggering domain operation — the triggering service does not wait for the Ursahook.
- **No auto-disable after an error quorum.** FAILED runs land in the event log, the Ursahook stays active. Operators can set a noisy Ursahook to `enabled: false` via `hook_set` (or the document directly). A soft disable with a threshold (e.g. 5 FAILEDs/10 min) is a v2 topic (see §12).
- **No per-event/per-project total budget.** Bounded is per Ursahook (§7.1: rate + parallelism) and via the number of active Ursahooks, not via a sum per event or project — the calculation number × limit works out without a sum counter.
- ~~No TTL cleanup for Ursahook event log rows.~~ **Done (2026-08):** the `event_log` collection is gone; the run history lies in the [activity feed](megadodo-system.md), whose retention runs via `expiresAt` + Mongo TTL (`megadodo.retentionDays`, default 90 days).
- **No inbox item on bootstrap parse errors.** A helper method exists (`UrsaHookService.reportParseErrors(...)`), but is not called by the bootstrap path today — errors stand only in the brain log.
- **No web UI editor.** The REST surface is there, the editor entry (`hooks.html`) follows with the web roadmap (§10).
- **No session/knowledge triggers.** `session.suspended/resumed` and `insight.saved/relation.created` are reserved as event names in the catalog, but do not fire in v1 — the respective domain services publish no `UrsaHookFireableEvent` today (§3).

---

## 12. Open points

1. **Sync Ursahooks.** Do we ever need an event type that runs **synchronously** to the triggering operation (e.g. the Ursahook MUST have run before the `insight.saved` commit)? Current spec state: no. If yes, that would be a new event suffix `*.before` with its own timeout/default-allow semantics.
2. **Ursahook subscription filter.** Instead of `<event>` as a path component, perhaps in the long term `events: [a, b]` in the doc plus a `when:` expression. v1 stays with one Ursahook per event path, easier to reason about.
3. **Dead-letter queue.** Today a FAILED Ursahook goes into the event log, no retry. If use cases arise ("Slack was away for 2 min, send me again"), a separate DLQ spec.
4. **Per-Ursahook identity.** Currently every Ursahook runs under the `createdBy` of its document (or `system:hook` if the field is empty). Should an Ursahook run under an explicit user identity (analogous to scheduler `runAs`)? Relevant as soon as `inbox.create` recipient validation applies.
5. **HTTP tool security for Ursahook scripts.** Ursahooks use the standard `web_fetch` tool. The old Ursahook-specific settings (`vance.hooks.http.allowPrivateNetworks`, `vance.brain.publicHosts` block) are not evaluated in the standard tool. Backlog: add allowlist + private network block in `web_fetch`, as soon as an Ursahook needs the self-hosted VPN scenario.
6. **Auto-disable after an error quorum.** Noisy Ursahooks should after e.g. 5 FAILEDs in 10 min automatically go to `enabled: false` and send an inbox item to `createdBy` (see §11). Counter storage and reset strategy still open.
7. **Bundled convention Ursahooks.** The spec today says "no bundled Ursahooks". If we do want to ship a small standard library (e.g. "Slack webhook from setting X"), the resource layer would have to be opened for that.
8. **Project owner resolution.** `inbox.create({recipient: "owner"})` is today an alias for `createdBy`. As soon as `ProjectDocument` has an owner field, `"owner"` should switch to it — decidable with the multi-user spec update.

---

*See also: [scheduler](scheduler.md) | [script-engine](script-engine.md) | [recipes](recipes.md) | [user-interaction](user-interaction.md) | [knowledge-graph](knowledge-graph.md) | [llm-resource-management](llm-resource-management.md) | [settings-system](settings-system.md) | [kits](kits.md) | [integrations-external-systems](integrations-external-systems.md)*
