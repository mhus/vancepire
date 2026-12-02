# Vancetope — Scheduler

> A **scheduler** is a time-controlled trigger definition that spawns a think process via recipe. Schedulers lie as YAML documents under `_vance/scheduler/<name>.yaml` in the document layer, are loaded at project bootstrap and re-read via a `scheduler_refresh` trigger. Every run runs in a dedicated system session of the scheduler, with a configured `runAs` identity.
>
> The only trigger path is `processCreate(recipe, params, initialMessage)`. Determinism vs. LLM control is decided by the recipe — the scheduler does not know this difference.
>
> Lifecycle events land in the **activity feed** ([Megadodo](megadodo-system.md)) and as a readable log per run under `_vance/logs/scheduler/`. There is no separate `SchedulerStateDocument`.
>
> See also: [recipes](recipes.md) | [execution-modes-trigger](execution-modes-trigger.md) | [session-lifecycle](session-lifecycle.md) | [user-interaction](user-interaction.md) | [architecture-scopes-clients](architecture-scopes-clients.md)

---

## 1. Terms

| Term | What it is |
|---|---|
| **Scheduler doc** | YAML document under `_vance/scheduler/<name>.yaml` in the project. The file name (without `.yaml`) is the scheduler name. |
| **Scheduler run** | A single firing: creates (or reuses) the system session and spawns a process via recipe. |
| **System session** | One dedicated session per scheduler, flag `system=true`. Collects the run history and is owner of all processes created by this scheduler. |
| **Activity feed** | [Megadodo](megadodo-system.md) — one `START` and one `END` row per run, bracketed via `traceId`. Source for "when did it last run" and for the run history in the UI. |
| **Run log** | The readable log of a single run under `_vance/logs/scheduler/<name>/…` (§9). The feed links to it. |
| **Source** | Trigger identifier `ursascheduler:<name>`, as it stands on `ThinkProcessDocument.triggerOrigin.source`. |

**Engine ↔ recipe ↔ scheduler:** engines are code. Recipes are named process configurations. The scheduler is only a timed trigger for a recipe. A scheduler delivers no logic of its own — it only passes on parameters.

---

## 2. Scheduler YAML schema

```yaml
# _vance/scheduler/morning-briefing.yaml

description: "Spawns a briefing process with the analyze recipe every morning."

# --- Schedule ---
# Exactly one of the two must be set:
cron: "0 0 8 * * MON-FRI"          # recurring, Quartz cron (with seconds field)
# at: "2026-05-14T08:00:00"        # OR: one-time run at a concrete time (§13)
timezone: "Europe/Berlin"          # IANA TZ id, optional. If missing, scheduler_set fills in the user's display timezone on creation (§10c)
enabled: true                      # default true — false stops the scheduler without deleting it

# --- Trigger target (exactly one of the two) ---
recipe: "analyze"                  # recipe name (cascade lookup as everywhere) — spawns a ThinkProcess
# workflow: "daily-audit"          # OR: workflow name — spawns a Magrathea workflow run (see [workflows](workflows.md))
params:                            # optional — for recipe trigger: merged with recipe defaults.
  model: "default:fast"            # For workflow trigger: passed directly to workflow.parameters.
  validation: false
initialMessage: |                  # optional — first user message to the process.
  Create the daily briefing with the status as of 07:55.
                                   # Relevant only for recipe trigger; ignored for workflow trigger.

# --- Identity ---
runAs: "wile"                      # user name. Default: `createdBy` of the scheduler doc.
                                   # Inbox items and notifications go to this user.

# --- Overlap policy ---
overlap: skip                      # skip | queue | cancelPrevious — default skip
                                   # - skip:           new run is discarded if the previous one is still running
                                   # - queue:          new run is appended, runs after completion
                                   # - cancelPrevious: previous process is stopped, new one starts

# --- Free for discovery ---
tags: [daily, briefing]
```

| Field | Type | Required | Meaning |
|---|---|---|---|
| `description` | `String` | yes | One line — rendered in the web editor and in `scheduler_list` |
| `cron` | `String` | see below | Quartz cron expression (Spring `CronExpression` format, **with** seconds field). Mutually exclusive with `at` |
| `at` | `String` (ISO-8601 datetime) | see below | One-time run at a concrete time (§13). Mutually exclusive with `cron` |
| `timezone` | `String` | no | IANA TZ. If missing in the YAML, `scheduler_set` writes the user's display timezone (`display.timezone`, cascade user → tenant → `UTC`) into it on creation (§10c). Only if no zone is set anywhere does the `UTC` fallback of the execution remain. |
| `enabled` | `boolean` | default `true` | Pause without deleting |
| `recipe` | `String` | yes | Recipe name, resolved via the normal cascade (project → `_tenant` → resource) |
| `params` | `Map<String,Object>` | no | Override for recipe defaults — the same semantics as `process_spawn` |
| `initialMessage` | `String` | no | First user message. Without it the process runs according to the recipe default (engine-dependent) |
| `runAs` | `String` | no | User name. Default: `createdBy` of the scheduler doc |
| `overlap` | `enum` | default `skip` | `skip` \| `queue` \| `cancelPrevious` |
| `lockMode` | `enum` | default `full` | `full` \| `protected` \| `hidden` — how far the LLM may access this scheduler, see §10b |
| `tags` | `List<String>` | no | Free for discovery |

**Mandatory fields:** `description`, `recipe` and exactly one of `cron` / `at`. If both are set or both are missing, the load fails.

**There is no Mongo collection of its own for schedulers.** Persistence, audit, soft delete come from the document layer.

## 2a. Document kind `vance-scheduler`

A scheduler doc carries the document kind **`vance-scheduler`** — the second member of the `vance-*` kind family after `vance-workflow` ([workflows](workflows.md) §2.5), which types Vance's own configuration documents. It is set as with every YAML document via the reserved `$meta` block at the start of the file; the scheduler parser ignores `$meta`:

```yaml
$meta:
  kind: vance-scheduler
description: "…"
cron: "…"
recipe: "…"
```

**The kind is set by the system, not by the author.** Both write paths stamp it before persisting: `UrsaSchedulerToolSupport.upsert` (tool `scheduler_set`) and the REST controller (`PUT …/scheduler/{name}`) call `UrsaSchedulerLoader.ensureKindMeta(yaml)` — a typed SnakeYAML roundtrip that preserves an existing `$meta` and only adds `kind`. Legacy docs without a kind are brought up to date on the next overwrite; existing docs without a kind continue to work unchanged, just untyped.
The third write path is `doc_write` without `kind`: it stamps nothing, but falls back to location detection — `UrsaSchedulerKindHandler.detectsPath` claims exactly the paths that the loader reads (`<prefix><name>.yaml`), so that an untyped write lands as `vance-scheduler` and validation runs, instead of staying untyped as `text`.

**Kind ≠ location.** A document with `kind: vance-scheduler` is a scheduler definition anywhere in the project — as a draft, template, archived copy — and is validated the same everywhere. It is **active** (registered and firing) only under `_vance/scheduler/<name>.yaml`. Thereby the same separation applies as with workflows: the type is not the path.
Not the other way round: an *untyped* write is indeed typed from the location (previous paragraph) — independence means that the type follows the document, not that the location were irrelevant.

**Validation:** `UrsaSchedulerKindHandler` (vance-shared) delegates to the canonical parser (`UrsaSchedulerLoader.parseValidated`, static — checkable even without scheduler operation). A finding there means exactly what bootstrap or `scheduler_set` would reject: missing/ambiguous trigger, invalid cron, missing trigger target.

**Web UI:** the kind is the dispatch point for the scheduler form view (`SchedulerFormView`, registered in `builtInKinds.ts`): hourly/daily/weekly/monthly/one-time as a form, cron expressions that cannot be expressed as free text input. The view saves via the normal document path (reserved prefix → project ADMIN). See also the document template entry `scheduler` (document-templates), which creates new scheduler docs with `$meta`, cadence form and recipe prompt.

---

## 3. Cascade — how schedulers are resolved

Unlike recipes, schedulers do **not** live in the classic `project → _tenant → resource` override model. Resource default schedulers make no sense — schedulers are by definition project-specific (or tenant-wide administrative).

The lookup for a concrete project delivers the union of:

```
load(tenantId, projectId) → List<ScheduledTrigger> :=
  documentService.listByPrefixCascade(tenantId, projectId, "_vance/scheduler/")
    1. Project:  <project>/_vance/scheduler/*.yaml   → source = PROJECT
    2. _tenant:   _vance/scheduler/*.yaml             → source = TENANT (applies to all projects of the tenant)
```

**Merge by name:** a project override replaces a tenant scheduler of the same name completely (no field merge). Tenant schedulers without a same-named project override are active in all projects of the tenant.

> **A `_tenant` scheduler does not wake sleeping projects.** It fires in every project that is **currently running** — and in no other. The reason is in cluster-project-management.md §2.1: whether a project is held on a pod is derived from its **own** documents, without following the cascade. If it did, a single document in `_tenant` would permanently bind all projects of the tenant to pods. Whoever writes a scheduler YAML to `_tenant` therefore gets a WARN line with exactly this hint. A cron that must run whether anyone is looking or not belongs in the project in which it is to run — or the project is pinned with `lifecycleType=PERMANENT`.

**Hot reload:** project and `_tenant` schedulers are not re-parsed on every lookup (that would be a bootstrap per tick). Instead:

- **At project bootstrap:** `UrsaSchedulerService` reads all scheduler docs of the project and registers them with the Spring `TaskScheduler`.
- **Refresh trigger:** tool `scheduler_refresh` and web UI button discard the current registration and re-read. Tenant-wide refresh triggers run over all active projects of the tenant.
- **Brain restart:** covered by the bootstrap path — but only because the project is brought up again afterwards at all. That is the job of `ownerRequired` (cluster-project-management.md §2.1): the **existence** of the scheduler YAML is what brings the project back onto a pod after a restart, without a human opening it. Until 2026-08-22 this sentence was not true — there was no path that brought a project back by itself, and schedulers silently stopped firing after every restart.
- **Missed cron dates are not caught up.** Only one-shots (`at:`) catch up (§10a). A cron whose time lay in a downtime is missed and noted nowhere.

---

## 4. Trigger path — what happens on a tick

**The tick does not run on the thread that ticks.** The Spring `TaskScheduler` only triggers the point in time; the tick thread stamps the time and queues the run into the `UrsaFireExecutor`, then it is free again. Reason: a run is not short. Single-shot engines (`jeltz`) do their whole LLM call including retries already in `start()`; if they ran on the scheduler thread, a few hanging runs would hold the whole pool and all other `@Scheduled` tasks would stand behind it.

- **Bounded on both axes:** `vance.scheduler.fire.pool-size` (default 128) = concurrently running runs, `vance.scheduler.fire.queue-capacity` (default 20,000) = waiting runs.
- **Full means discard, not run on the tick thread.** The run is counted as `rejected` (`vance.ursascheduler.fire`, outcome `rejected`) and logged at ERROR; a manual fire (`fireNow`) fails with `IllegalStateException`. That is the same result the system accepts under overload anyway (missed cron dates are not caught up, §3), only visible.
- **The slot of the cross-pod claim comes from the tick, not from the run.** The claim is per second slot; a run that stood in the queue must claim the slot of its tick, otherwise two pods with different waiting times claim different slots and both fire.
- **Metrics** (without tenant/project tags): `vance.ursascheduler.fire.queue`, `vance.ursascheduler.fire.active`, `vance.ursascheduler.fire.rejected`.

Two spawn variants that branch on the trigger target field (`recipe:` or `workflow:`).

### 4.1 Recipe trigger (default)

```
1. Tick → SchedulerExecutor.fire(tenantId, projectId, name)
2. Overlap check (see §5)
3. Resolve the system session of the form `_ursascheduler_<name>` (or create anew, §6)
4. RecipeResolver.applyDefaulting(recipeName, null, params)
5. processCreate(session=systemSession, recipe=resolved, initialMessage=...)
   Owner user of the spawned process = `runAs` user
6. Event log: scheduler:<name> TRIGGERED + STARTED (§7)
7. The process runs in the scheduler's lane (lane key = systemSession id)
8. Engine lifecycle terminates (done | stopped | failed)
   → ProcessLifecycleListener emits COMPLETED | FAILED into the event log
9. Errors or user asks land via inbox service with the `runAs` user
```

There is **no** special path "scheduler is a tool" or "scheduler calls the engine directly". The scheduler is a client like any other system client (cf. [execution-modes-trigger §2](execution-modes-trigger.md)) — it brings no tools, lives only briefly, does not close its session (see §6).

### 4.2 Workflow trigger

```
1. Tick → SchedulerExecutor.fire(tenantId, projectId, name)
2. Overlap check (see §5)
3. MagratheaWorkflowService.start(tenantId, projectId, workflowName, params, runAs)
   → 8-hex workflowRunId, frozen YAML in the StartRecord
4. Event log: scheduler:<name> TRIGGERED + STARTED with `workflowRunId` in the payload (§7)
5. The workflow run runs independently — TaskClaimer/ProjectLane/listeners take over
6. For one-shot (`at:`): source document is trashed immediately (analogous to the recipe path)
```

Workflow runs have **no** dedicated scheduler system session — workflows live outside the session concept. `agent_task`s within the workflow create their own `_magrathea_<runId>` sessions as needed. If `vance.services.magrathea=false` (Magrathea not active), the trigger is marked `FAILED` via the event log. See [workflows](workflows.md) §8.4 for the planned workflow trigger paths as a whole.

---

## 5. Overlap policy

Configurable per scheduler doc; default `skip`.

| Policy | Behavior on the tick if the last run is still running |
|---|---|
| `skip` | The tick is discarded. Event log: `SKIPPED` with `reason: "overlap"`. |
| `queue` | The tick is held in the internal queue. On `COMPLETED`/`FAILED` of the running run the next tick fires from the queue. Several queue entries are merged into **one** (max. 1 waiting run per scheduler). |
| `cancelPrevious` | The running process is terminated via `processStop(reason="scheduler-overlap")`; afterwards the new run starts. |

"Still running" means: a process exists under the scheduler's system session with status ∈ `{ready, running, paused, blocked, suspended}`.

---

## 6. System session per scheduler

Every scheduler has **one** dedicated session with the name `_ursascheduler_<scheduler-name>` in project scope:

- Created at the first tick (lazy), not at bootstrap.
- `system=true` flag on the `SessionDocument` → hidden in the UI by default, no auto-title, no user touch status (cf. [session-lifecycle §3](session-lifecycle.md)).
- `ownerUserId = runAs`. If `runAs` changes, the existing session is **not** re-hung — a new session with the current suffix is created (`_ursascheduler_<name>__<runAs>` is not the scheme; instead: the old session stays for history, the new session gets the same name with a suffix counter `_ursascheduler_<name>_v2` — details in the implementation, not in the spec).
- Lifecycle: the session is **not** closed between runs. It stays `IDLE`/`unbound`, collects the run history. Only on deleting the scheduler doc (or via an explicit admin action) is it archived.
- Lane serialization runs per session — thereby overlap `queue`/`skip` is naturally covered: two parallel schedule processes of the same session are already sequenced by the lane (cf. CLAUDE.md "Think process / scope peculiarities").

**Why one session per scheduler and not one per project?** Clean history per scheduler, inbox items route naturally, lane serialization is exactly where we want it (no cross-scheduler blocking). Tradeoff: one "technical" session document per scheduler — the `system=true` UI filtering makes that manageable.

---

## 7. Run history (Megadodo)

Instead of a scheduler-specific `lastRun` table the history lies in the **activity feed** [Megadodo](megadodo-system.md): per run a `START` and an `END` row, bracketed via `traceId = correlationId`, with `refType: SCHEDULER` and `refId: <name>`.

The scheduler asks exactly two questions of it:

- **Last run:** `megadodoService.latestForRef(tenant, project, SCHEDULER, name)` — no `lastRun` cache.
- **Run history for the UI:** `listForRef(...)` behind `GET /scheduler/{name}/events`, which now delivers `MegadodoEventDto` rows.

The **next** run is still computed live from the cron expression (`CronExpression.next(...)`) and not persisted.

> **History.** Until 2026-08 this lay in a collection of its own, `event_log`, with a lifecycle enum (`TRIGGERED → STARTED → COMPLETED|FAILED|SKIPPED`). Of its ten readers two carried correctness — the one-shot anchor (§10a) and the process→run assignment —, and both have moved to where the state belongs (scheduler document or `ThinkProcessDocument.triggerOrigin`). The remaining eight were display and are served by Megadodo; the collection was dropped by schema migration `2026-08-23_001`. Derivation: `planning/archive/megadodo.md`.


## 8. Bootstrap & refresh

### Project bootstrap

On activating a project on a brain pod (see [project-lifecycle](project-lifecycle.md)):

1. `UrsaSchedulerService.bootstrapProject(tenantId, projectId)` runs.
2. `documentService.listByPrefixCascade(tenantId, projectId, "_vance/scheduler/")` delivers all scheduler docs.
3. Per doc: parse YAML, validate (cron expression, recipe existence, `runAs` user existence), on success register a `ScheduledFuture` with the Spring `TaskScheduler`.
4. Validation errors are logged **and** sent as an inbox item to the `createdBy` of the doc — no bootstrap delay through a single broken doc.

### Project unload

On pod switch or project suspend: all `ScheduledFuture`s of the project are cancelled. System sessions stay in Mongo, are reused at the next bootstrap.

### Refresh

Three paths trigger a refresh:

- **Tool `scheduler_refresh`** — callable by the agent (cf. §9).
- **Web UI button** in the scheduler editor ("Reload").
- **Automatically after `scheduler_set`/`scheduler_delete`** — the respective tool handler calls refresh only for the affected scheduler name (delta refresh, no full re-bootstrap).

---

## 9. Agent tools

Five tools in the `scheduler` toolset, available by default for engines with worker-spawn right (Eddie, Arthur). All mutations go through the `lockMode` gate (§10b) before any write operation — `protected`/`hidden` entries are read-only or invisible from the tool's view.

| Tool | Label | Effect |
|---|---|---|
| `scheduler_list` | `read-only` | Delivers all non-`hidden` schedulers of the current project (name, description, cron or `at`, enabled, last run, `locked: true` for `protected`). |
| `scheduler_get(name)` | `read-only` | Delivers the full YAML of a scheduler. `hidden` answers like a missing address ("not found"). |
| `scheduler_set(name, yaml)` | `write` | Upsert: validates YAML, stamps `$meta.kind: vance-scheduler` (§2a), creates the document or replaces the body completely (the previous state is auto-archived by the document layer), triggers delta refresh. The answer carries `created: true|false`. Rejected if a cascade-resolved entry with the name carries `lockMode ≠ full`. **Timezone auto-fill:** if the YAML contains no `timezone:`, the caller's display timezone at write time is written firmly into the body (§10c). |
| `scheduler_delete(name)` | `write` | Removes the document and cancels the `ScheduledFuture`; same gate check. |
| `scheduler_refresh` | `admin` | Force reload of all schedulers of the project. Deactivated in the standard engine toolset, included in the `admin` toolset. |
| `scheduler_fire(name)` | `admin` | Triggers a registered scheduler immediately, bypassing the cron schedule. Goes through the same `fire()` path as a cron tick (overlap policy, event log, scheduler log, metrics) — the only difference: the scheduler log document carries `trigger: manual` instead of `trigger: cron`. The answer delivers `correlationId` + `logPath` of the run document, which the engine can afterwards inspect via `document_read`. |

---

## 9a. Scheduler log documents

Every run creates a **markdown document per correlation id** under

```
_vance/logs/scheduler/<name>/<isoStamp>-<correlationId>.md
```

in the firing project. That is the LLM/operator-readable materialization of the event log — no additional tool needed, the model finds the logs via `document_list` / `document_read`.

### Content

YAML front matter + markdown body. Example:

```markdown
---
kind: scheduler-log
scheduler: morning-briefing
correlationId: run_550e8400-e29b-41d4-a716-446655440000
trigger: cron        # cron | manual
runAs: user_alice
sessionId: sess_xyz
processId: proc_xyz
firedAt: 2026-06-09T08:15:00Z
completedAt: 2026-06-09T08:15:01.789Z
durationMs: 1789
outcome: completed   # pending | completed | failed | cancelled | skipped_overlap | skipped_overlap_queued
---

# Scheduler 'morning-briefing' — run_550e…

- **Fired:** 2026-06-09T08:15:00Z (cron)
- **Outcome:** completed (1789 ms)
- **RunAs:** user_alice
- **Process:** proc_xyz
- **Session:** sess_xyz

## Timeline

- 2026-06-09T08:15:00.123Z  TRIGGERED  source=ursascheduler:morning-briefing
- 2026-06-09T08:15:00.456Z  STARTED    process=proc_xyz session=sess_xyz
- 2026-06-09T08:15:01.789Z  TERMINATED outcome=completed
```

### Write pattern

`SchedulerLogService` upserts the document per lifecycle transition (TRIGGERED → STARTED → TERMINATED or FAILED / SKIPPED / CANCELLED). Until termination `outcome: pending` stands — the model can thus already inspect the run mid-flight.

### TTL

`DocumentDocument.expiresAt` carries a MongoDB TTL index (`@Indexed(expireAfterSeconds = 0)`). The scheduler log writer sets the field to `firedAt + retentionDays`. Regular documents leave the field `null` → no expiry.

**Retention configuration** (project cascade, first match wins):

1. Setting `scheduler.log.retentionDays` on `project/<projectId>` — adjustable per project (e.g. a compliance project wants 30 days).
2. Setting `scheduler.log.retentionDays` on `project/_tenant` — tenant-wide default.
3. `vance.scheduler.log.retention-days` from `application.yml` (operator fallback, default **7**).

**Value range (tri-state):**
- `> 0` → actual retention in days, clamped to `<= 365`.
- `0` → **infinite retention**. The document is written, but `expiresAt` stays `null` — Mongo's TTL monitor never cleans it up. Intended for compliance/audit projects where run logs are to be kept permanently. Manual deletion via the normal document API is possible.
- `< 0` → **disabled**. The service skips the document write completely; event log and metrics stay unchanged. Thereby the whole materialization path can be switched off per tenant/project, without touching the scheduler itself.

The value is resolved freshly per upsert — a setting change takes effect immediately on the next lifecycle event of a running scheduler, without a brain restart.

Important: TTL deletes the document row **permanently** — no archive, no trash step. A deliberate choice, because these documents are diagnostics.

### Relation to the activity feed

Three levels with clear roles (see [megadodo-system.md](megadodo-system.md) §1):

- **[Megadodo](megadodo-system.md)** is the overview: one row per run with outcome, searchable, and the link to the detail document.
- **Scheduler log document** is the log of a single run, readable for human and agent (`doc_read`).

In case of a crash between feed row and document upsert the document stays on `outcome: pending` — it is deleted after TTL anyway, and the feed carries the trace.

---

## 10. Web UI editor

In `vance-face` the scheduler editor lives next to the recipe and settings editor (cf. [web-ui §7](web-ui.md)):

- Editor entry: `packages/vance-face/scheduler.html`, as an HTML entry of its own like the other single pages.
- Listing: REST snapshot via `GET /brain/{tenant}/project/{project}/scheduler` — no live update in v1 (cf. "live updates exclusively in the chat editor").
- Editor: CodeMirror 6 with YAML mode, validation against the §2 schema before save.
- Cron helper: small UI component that renders the cron expression as "next 5 runs" (purely client-side via a cron parser lib).
- Run history: the right panel lists the last 20 entries from the event log (REST), clickable to the run detail view with process and session link.

REST endpoints (all in `vance-brain`):

```
GET    /brain/{tenant}/project/{project}/scheduler                # list
GET    /brain/{tenant}/project/{project}/scheduler/{name}         # detail
PUT    /brain/{tenant}/project/{project}/scheduler/{name}         # create/update (idempotent)
DELETE /brain/{tenant}/project/{project}/scheduler/{name}
POST   /brain/{tenant}/project/{project}/scheduler/refresh        # explicit refresh
POST   /brain/{tenant}/project/{project}/scheduler/{name}/fire    # manual trigger (returns correlationId + logPath)
GET    /brain/{tenant}/project/{project}/scheduler/{name}/events  # event log, paginated
```

---

## 10a. One-shot trigger (`at`)

Instead of `cron:` a scheduler may set `at:` — an ISO-8601 datetime that fires exactly once. The use case is "Eddie/Arthur says: start the morning program tomorrow morning at 8" — the engine writes a scheduler doc with `at: "2026-05-14T08:00:00"` via the `scheduler_set` tool, the brain fires exactly once and disables itself.

```yaml
description: "Morning program — one-time tomorrow morning."
at: "2026-05-14T08:00:00"          # local time; resolved against `timezone:`
timezone: "Europe/Berlin"
recipe: "morning-briefing"
```

**Time formats** (all SnakeYAML-tolerant — strings may stay unquoted):

| Form | Example | Zone |
|---|---|---|
| LocalDateTime | `2026-05-14T08:00:00` | `timezone:` field (prefilled by `scheduler_set` with the user zone, §10c) → fallback UTC |
| ZonedDateTime | `2026-05-14T08:00:00+02:00` | from the offset |
| Instant (UTC-Z) | `2026-05-14T06:00:00Z` | UTC |

**Registration:** instead of `CronTrigger`, `UrsaSchedulerService` calls Spring `TaskScheduler.schedule(Runnable, Instant)`. After the one fire the `ScheduledFuture` is automatically terminated — no follow-up ticks.

**Source of truth for "already fired":** a marker of its own in `ursa_oneshot_fires`, held by `UrsaOneShotFireService`, `_id = <tenant>/<project>/<scheduler>` and **without TTL**. The marker is written after a successful spawn — before the trash step —, whereby the path is crash-safe: a brain restart exactly between spawn and doc cleanup does not lead to a second run, but to self-healing. A failed spawn sets no marker and stays armed.

The marker carries the consumed `at:` value (`scheduledFor`) and counts only against a registration with the **same** `at:` — a document newly created under the same name with a new time is armed normally instead of being trashed immediately.

> Until 2026-08 this state lay as a `STARTED` row in the `event_log`. That was the wrong place for two reasons: the query was only tenant-scoped (same-named one-shots of two projects concealed each other), and a log that gets a retention would at some point have cleaned up the anchor — an `at:` scheduler would have run again after a restart. Derivation: `planning/archive/megadodo.md`.

**Bootstrap logic for `at` schedulers:**

```
register(at-scheduler):
  hasFired = oneShotFireService.hasFired(tenant, project, name, at)
  if hasFired:
    skip + pull the doc into _bin (self-healing)
  elif at < now():
    fire immediately (catch-up after brain downtime)
  else:
    taskScheduler.schedule(runnable, at)
```

**After a successful fire:** the executor moves the scheduler doc via `DocumentService.trash` into the project trash (`_vance/trash/<uuid>_<name>.yaml`). The doc thereby disappears from the `_vance/scheduler/` prefix — no re-register on the next bootstrap, no "expired" entry in the list. The run history stays in the event log; the original content lies soft-deleted in `_vance/trash/` and can be retrieved via `DocumentService.restore` if needed.

**Overlap policy** is irrelevant for `at` schedulers (only one fire possible) — the value is parsed, but not used.

---

## 10b. LLM lockdown (`lockMode`)

In the default setup the agent (Eddie/Arthur) has full CRUD rights on the scheduler via the `scheduler` toolset. For admin-maintained schedulers (backups, security scans, compliance checks) the LLM should be able to touch **nothing** — neither edit nor delete, possibly not even see. `lockMode:` on the scheduler YAML regulates that.

| `lockMode` | `scheduler_list` (tool) | `scheduler_get` (tool) | create / update / delete (tool) | Web UI / REST |
|---|---|---|---|---|
| `full` (default) | visible | visible | allowed | visible, editable |
| `protected` | visible, with `"locked": true` marker | visible | **rejected** (`ToolException`) | visible, editable |
| `hidden` | **filtered out** | **"not found"** | **rejected** (`ToolException`) | visible, editable |

**Gate rule for mutations:** before every `scheduler_set` / `scheduler_delete` the tool layer loads the scheduler via the normal cascade. If an entry with the name exists and its `lockMode` is ≠ `full`, the operation is rejected. Thereby the agent cannot circumvent a protected tenant scheduler with a project-local override of the same name either.

**`hidden` vs. `protected`:**
- `protected` is the normal choice: the agent knows that the scheduler exists, but cannot change it. The listing shows it as "read-only", which the LLM can factor into its decisions ("a nightly-cleanup at 03:00 is already running, I do not need to create a second one").
- `hidden` is intended for audit shielding / compliance triggers whose existence is not to be known to the agent at all. `scheduler_list` filters them out, `scheduler_get` answers like a deleted entry, and mutations fail with the same lock error — the *existence* therefore inevitably leaks as soon as an agent guesses the name and wants to write. Whoever wants to avoid that gives the entry a hard-to-guess name or uses the second line of defense: remove tools entirely from the worker's toolset via recipe `allowedToolsRemove`.

**REST and web UI** do **not** check `lockMode` — they already run behind the `Resource.Project` + `Action.WRITE/ADMIN` authority. The lock model is explicitly an LLM protection layer, no RBAC substitute.

**Setting via the tools themselves:** when creating a new scheduler the agent can set `lockMode: full` (default) — it may also write `protected` or `hidden`, because that would be self-restriction and is not dangerous. Escalating an existing `full` scheduler to `protected` by update is allowed for the same reason; the agent then merely loses future access to it.

---

## 10c. Timezone auto-fill on creation

A user says "remind me daily at 9" — meant is **their** local 9, not 9 UTC. So that this is right without the LLM doing anything, `scheduler_set` fills a missing `timezone:` on writing with the **display timezone of the caller** (setting `display.timezone`, cascade user → tenant → `UTC` — see [settings-system](settings-system.md)).

- **Time: at writing, not at execution.** The zone is solidified once into the scheduler YAML. This way a "9 o'clock Berlin" scheduler stays stable even if the user later switches their global preference to `Asia/Tokyo` — the intent once set does not move.
- **Explicit beats auto-fill.** If the YAML carries a non-empty `timezone:`, it is taken over unchanged.
- **DST-correct, internally still UTC.** The zone lands as the interpretation zone in the `CronTrigger` (`TaskScheduler.schedule(Runnable, CronTrigger)`), not as an expression statically shifted to UTC. Thereby `0 0 9 * * *` in `Europe/Berlin` fires year-round at 9 local time — across the daylight saving switch. Storage and comparison of the fire times stay `Instant`/UTC.
- **Implementation (no string hack):** `UrsaSchedulerLoader.applyDefaultTimezone(yaml, tz)` does a typed SnakeYAML map roundtrip (parse → put → dump); only with a missing/empty `timezone:` and an existing user zone is written, otherwise YAML verbatim. The tool layer (`UrsaSchedulerToolSupport.applyDefaultTimezone`) resolves the user zone via the `TimezoneResolver`.

Source of the user zone: the web UI profile (timezone selector, browser default seed) or the Foot command `/timezone`; without an active client connection the cascade falls back to the tenant default and finally UTC.

---

## 10d. Cron granularity (`vance.scheduler.granularity`)

How finely a cron scheduler ticks is decided by the **operator** of the installation, not by the scheduler: property `vance.scheduler.granularity`, enum `SchedulerGranularity` (`vance-api`), default `minutes`.

| Value | Effect on the registered trigger |
|---|---|
| `seconds` | Cron runs as written, seconds resolution (e.g. `*/20 * * * * *`). |
| `minutes` | Seconds field is clamped to `0` → at most once per minute. **Default.** |
| `hours` | Seconds `0`, minute is replaced by a **stable offset 0–59 per scheduler** → at most once per hour, but **not at a predictable minute**. Intended for the cloud: load protection, the runs spread over the hour instead of all falling on minute 0. |

- **The YAML stays untouched.** `scheduler_set` and the web editor accept any valid cron; only the trigger that the brain registers is normalized (`CronGranularityPolicy`). The brain logs the normalization (INFO) with old and new expression. `nextRunAt` in the list comes from the **effective** cron.
- **Offset computation:** `CRC32("<tenant>|<project>|<name>") mod 60` (`CronGranularityPolicy.spreadKey`, one definition for trigger and appointment index) — deterministic, the same on every pod and across restarts; the same scheduler thus always fires in the same minute, different ones spread. Hour, day, month and weekday of the expression are retained; `0 0 8 * * MON-FRI` fires with `hours` on weekdays at 8:*xx*, `0 */5 * * * *` hourly.
- **Not affected:** one-shots (`at:`, §10a) and `scheduler_fire` (manual run).
- **Invalid value** of the property aborts on first registration with a clear message (allowed: `seconds|minutes|hours`, case-insensitive).
- **Retrieval for the surface:** `GET /brain/{tenant}/project/{project}/scheduler-policy` → `SchedulerPolicyDto { granularity }` (project READ). With `hours` the web UI shows a hint in the form (section "When it fires") and in the insights scheduler tab, with `minutes` in the form only for a hand-written cron; with `seconds` nothing. The manual `scheduling` tells the agent the same.
- **Replaces** the former boolean `vance.scheduler.allow-seconds` (`false` ≙ `minutes`, `true` ≙ `seconds`).

## 10d-bis. Number of active schedulers (`ursa.quota.scheduler.maxActive`)

How many schedulers a project may have active at the same time is limited by the **tenant** via `ursa.quota.scheduler.maxActive` in `_tenant` (setting form `ursa-quota`; empty or `0` = unlimited). Together with the cron granularity (§10d) this yields the maximum load: number × runs per scheduler.

A scheduler above the limit keeps `enabled: true`, but is **not ticked**: the oldest stay active, the tick is dropped before fire claim, run log and session, the wakeup index advances anyway. A throttled row in the activity feed (one per scheduler and hour) names the reason. Schedulers inherited from the tenant do not count; `scheduler_fire` is excepted. The document is never changed. Details: [trigger-actions §10](trigger-actions.md).

## 10e. Wakeup and catch-up *(planned, behind `vance.cluster.wakeup.enabled`)*

With wakeup switched on (`cluster-project-management.md` §2.2) a project with schedulers does not stay permanently on a pod. The scheduler part of that:

- **Appointment index `scheduler_wakeups`:** per scheduler `nextFireAt`, derived from the document (cron including timezone and granularity §10d, or `at` §10a, as long as the one-shot has not fired). Disabled or invalid schedulers have no entry. Maintained from document events and after every tick; the cluster master reconciles it periodically against the documents (`SchedulerWakeupReconcileTick`: `vance.scheduler.wakeup.reconcile.batch-size` default 2000 projects per `…interval` PT60S, `0` switches off; counter `vance.scheduler.wakeup.repaired`, gauge `vance.scheduler.wakeup.pass.seconds`). The index always runs, even without wakeup switched on. A `_tenant` scheduler has no entry and fires only in resident projects (§3).
- **Registration stays at bootstrap** (§8): the project is brought up before the appointment, the cron trigger fires normally.
- **Catch-up:** if on registering the last appointment lies back at most `vance.scheduler.catch-up-window` (default 5 min), it fires **once** — via the same fire claim (§4), slot is the missed appointment, so never twice across pods. Older appointments appear in the scheduler log (§9a) as a run with `trigger: missed` and skipped, and are counted in `vance.ursascheduler.fires{outcome=missed}`. The basis is the index: it holds the time at which the scheduler was last due; if on registering it lies in the past, the appointment was missed. The index advances afterwards. Catch-up is active only with wakeup switched on; without it, as before: a missed cron is not caught up. The run carries `trigger: catch-up`.

## 11. What v1 does NOT do

- **No resource default schedulers.** Schedulers are always project- or tenant-specific.
- **No field-level merges** between tenant and project scheduler (override is all-or-nothing per name).
- Webhooks (`POST /brain/.../event/...`) and Ursahooks (lifecycle-event-driven) are trigger sources of their own with specs of their own ([events](events.md), [ursahooks](ursahooks.md)) — they use the same `ActionExecutorRegistry` as the scheduler. The event log takes their rows with `source = "event:<name>"` or `source = "hook:<event>:<name>"`.
- **No "run now" button with override params** — the web UI button fires exactly like the cron tick, without ad hoc param adjustment. Whoever wants to vary params edits the doc or spawns directly via `process_spawn`.
- **No dependency chains** (scheduler A triggers scheduler B). Whoever needs that writes a spawn step in the recipe.
- **No kit integration.** Schedulers are not part of the kit inherit chain — kits deliver recipes/skills/settings/tools (cf. [kits §2](kits.md)), the scheduler stays user/agent domain. If a need later arises, "standard schedulers from a kit", `scheduler/` will be taken up as a fourth top-level directory.

---

## 12. Open points

The following topics are **not yet** marked as binding in the spec — the respective defaults are set in the text, but the v2 behavior is deliberately open:

1. **TTL default for the event log** (§7): currently 90 days as a proposal; perhaps a tenant setting with a more conservative default (e.g. 30 days). The cleanup job runs daily, the volume is decided only after real operation.
2. **Multi-pod coordination**: the project runs on exactly one pod at a time (cf. [project-lifecycle](project-lifecycle.md)), therefore the Spring `TaskScheduler` suffices locally. If a project is later to be active on several pods, we need Mongo-based lock acquisition per tick — explicitly not in v1.
3. **Notification hook for `at` catch-up** (§10a): a one-shot that starts several hours too late because of brain downtime runs silently afterwards today. An inbox item to `runAs` with the hint "ran X minutes late" would be sensible — will follow when the need becomes concrete.

### Decisions cemented since spec creation

- **`runAs` change** (§6): the old system session stays as an audit trail, a new one is created with a suffix (`_ursascheduler_<name>_v2` etc.). Implemented in the `SystemSessionResolver`.
- **Cron syntax**: Quartz with 6 fields (seconds mandatory) — Spring `CronExpression` is native, and seconds resolution allows the 20-second heartbeats used in the ai-test — provided the operator sets `granularity: seconds` (§10d; default is `minutes`). The web UI renders the next runs as a helper.

---

*See also: [recipes](recipes.md) | [execution-modes-trigger](execution-modes-trigger.md) | [session-lifecycle](session-lifecycle.md) | [user-interaction](user-interaction.md) | [project-lifecycle](project-lifecycle.md) | [web-ui](web-ui.md)*
