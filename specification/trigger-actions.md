# Trigger Actions — Unified Spawning Model

> Binding schema for all spawn actions triggered from outside the
> engine layer — scheduler, events, workflow tasks,
> LLM tools (`process_spawn`, `script_run_*`,
> `workflow_start`), REST/WS spawns (`ScriptCortexController`,
> `SessionBootstrapHandler`). A single `TriggerAction` sealed hierarchy
> with three variants (`Recipe`, `Script`, `Workflow`), a central
> `ActionExecutorRegistry`, three `ActionExecutor` beans
> (`SpawnActionExecutor`, `ScriptActionExecutor`, `WorkflowActionExecutor`).
>
> Layers:
> - `vance-api`: DTOs (`TriggerAction` sealed, `ScriptSource`)
> - `vance-shared`: YAML parsing (`TriggerActionParser` + document loader)
> - `vance-brain`: executor components + action registry
>
> Engine-internal child spawns (Marvin worker tree, Vogon phases,
> Slart→Hactar, Zaphod head, Agrajag) **deliberately stay direct**:
> they have engine-specific parent inheritance logic and belong
> to the engine layer, not the trigger layer. See
> `planning/archive/trigger-pipeline-consolidation.md` §1.3.
>
> See also: [scheduler](scheduler.md) | [events](events.md) |
> [ursahooks](ursahooks.md) | [workflows](workflows.md) |
> [script-engine](script-engine.md)

## 1. Goal

A single, declarative action surface — no matter whether a scheduler kicks off
a run, an external event ignites a workflow, a
workflow task executes a sub-step or an LLM tool/REST call
triggers a spawn. Every trigger place parses the same
`TriggerAction` schema and delegates to the same executor.

Four spawn variants:

- **Execute recipe** — spawns a ThinkProcess via engine + recipe.
- **Execute script, source document** — JS via `ScriptExecutor`, the code
  lies in the document layer (kit/project/tenant — cascade as everywhere).
- **Start workflow** — spawns a Magrathea workflow run.

Additionally, **only** within workflow tasks (not as a
trigger action):

- **Execute shell** — a shell command on the runner of the project, in a
  root dir there.

Shell is deliberately not a trigger action, but stays at the
workflow task level. Rationale: shell runs need a clean
runner scope with a defined root dir, a deterministic
sequencing and an outcome mapping (exitCode→outcome). That is
Magrathea's job — whoever wants shell from a scheduler calls a
workflow that contains a `shell_task`.

**What trigger actions are not:** they do not replace the LLM tool set
(tools run *inside* an already spawned process), are not
the Ursahook system (Ursahooks react outbound to domain events without
spawning themselves — see §11.2) and are no permission layer.

## 3. `TriggerAction` schema

A common YAML/DTO schema. Exactly one of the four top-level fields
is set (disjunction, validated on load).

```yaml
# Variant 1 — recipe
recipe: analyze
params:
  model: "default:fast"
initialMessage: |
  Please create the daily briefing.
runAs: wile

# Variant 2 — script (document source)
script:
  source: document            # required: document
  path: scripts/daily.js      # for document: doc path relative to the project
  params:
    cutoff: "07:55"
  timeoutSeconds: 60
  runAs: wile

# Variant 3 — workflow
workflow: pr-review
params:
  pr_url: "..."
runAs: wile
```

### 3.1 Common fields

| Field | Type | Where | Meaning |
|---|---|---|---|
| `params` | `Map<String,Object>` | all | Passed freely through to recipe/workflow/script. For events additionally `params.payload` with the HTTP body |
| `runAs` | `String` | all | User identity. Default: trigger owner (`createdBy` for scheduler/event, workflow owner for the task, caller user for tool/REST) |
| `timeoutSeconds` | `int` | `script` only | Hard wall clock for `ScriptExecutor.run(...)` |
| `initialMessage` | `String` | `recipe` only | First user message to the ThinkProcess |

### 3.2 Disjunction

Exactly one of `recipe:`, `script:`, `workflow:` must be set.
`ActionValidator.validate(action)` fails with:

- `NONE_SET` — no field set
- `MULTIPLE_SET` — more than one
- `MISSING_FIELD` — sub-field missing (e.g. `script.source`)
- `BAD_VALUE` — e.g. `source: foo`, unknown value

Validation runs at document load (fail-fast, bootstrap path)
**and** at the trigger tick (defensive).

### 3.3 What does not belong here

- **Cron, `at`, trigger pattern, webhook auth** — trigger-specific,
  stays in `scheduler.md` / `events.md`. The `TriggerAction` schema is
  only the *action* side.
- **Outcome mapping** — belongs to the trigger context (a workflow task has
  one, a scheduler has none, an event answers as an HTTP response).
- **Source tags for the event log** (`scheduler:<name>`, `event:<name>`,
  …) — stays unchanged at the trigger level.

## 5. Code architecture

### 5.1 DTO layer (`vance-api`)

Package `de.mhus.vance.api.action`. Sealed hierarchy with three
nested record variants. The `Recipe` variant is the
spawn surface (both recipe-driven and engine-direct via
`engineOverride`), `Script` is the JS execute surface, `Workflow`
spawns a Magrathea workflow run:

```java
public sealed interface TriggerAction
        permits TriggerAction.Recipe,
                TriggerAction.Script,
                TriggerAction.Workflow {

    @Nullable String runAs();
    @Nullable Map<String, Object> params();

    record Recipe(
            @Nullable String recipe,            // XOR with engineOverride
            @Nullable String engineOverride,    // direct-engine path
            @Nullable String processName,
            @Nullable String title,
            @Nullable String goal,
            @Nullable String inheritContextLevel,
            @Nullable String connectionProfile,
            @Nullable String initialMessage,
            @Nullable Map<String, Object> params,
            @Nullable String runAs) implements TriggerAction {
        // XOR-Validation: exactly one of recipe / engineOverride non-blank
        public static Recipe of(String recipe,
                                @Nullable String initialMessage,
                                @Nullable Map<String, Object> params,
                                @Nullable String runAs);
    }

    record Script(
            ScriptSource source,
            String path,
            @Nullable Integer timeoutSeconds,
            @Nullable Map<String, Object> params,
            @Nullable String runAs) implements TriggerAction { ... }

    record Workflow(
            String workflow,
            @Nullable Map<String, Object> params,
            @Nullable String runAs) implements TriggerAction { ... }
}

public enum ScriptSource { DOCUMENT }
```

The `Recipe.of(...)` factory is the minimal form for callers that need only the
recipe-driven path with caller-merged params (scheduler,
event, workflow task, parser). Spawn tools (`process_spawn`,
`process_spawn`, `SessionBootstrapHandler`) use the full
constructor to set process name/title/goal/profile themselves.

JSpecify `@NullMarked` in `package-info.java`. The sealed hierarchy makes
pattern matching in executors readable.

### 5.2 YAML parsing (`vance-shared`)

A new `TriggerActionParser` with:

- `parse(Map<String,Object> yaml) → TriggerAction` — disjunction check,
  sub-field validation, clear error messages.
- `validate(TriggerAction) → List<ActionValidationError>` — defensive
  validation at the trigger tick.

Used by:

- `SchedulerLoader` (today it parses `recipe`/`workflow` fields itself
  inline) — switch to the parser.
- New `EventLoader` (today inline in `EventService`) — switch to the
  parser.
- `MagratheaWorkflowParser` (for the new `script_task` fields).

### 5.3 Executor components (`vance-brain`)

Four `ActionExecutor` beans, one per variant. Common interface:

```java
public interface ActionExecutor<A extends TriggerAction> {
    Class<A> actionType();
    ActionResult execute(ActionInvocation<A> invocation);
}

public record ActionInvocation<A extends TriggerAction>(
        A action,
        TriggerContext context,        // tenantId, projectId, runAs, correlationId, sourceTag
        TriggerKind triggerKind        // SCHEDULER | EVENT | WORKFLOW_TASK | TOOL | MANUAL
) { }

public record ActionResult(
        ActionOutcome outcome,         // SUCCESS | FAILURE | SCHEDULED (async)
        @Nullable String spawnedId,    // processId | workflowRunId — if async
        @Nullable Map<String,Object> output,   // sync output (script return, tool result)
        @Nullable String errorMessage
) { }
```

Concretely:

- **`SpawnActionExecutor`** — encapsulates the spawn logic distributed today
  (`SchedulerService.spawnRecipeProcess`,
  `WorkflowAgentTaskExecutor.spawnRecipeProcess`,
  `ProcessCreateTool.execute`). Path: `RecipeResolver.applyDefaulting`
  + `ThinkProcessService.create`. Outcome: `SCHEDULED` with
  `spawnedId = processId`.

  Also writes — for **every** trigger kind, not only for hooks —
  `ThinkProcessDocument.triggerOrigin` (`kind` / `source` / `runId` /
  `runAs`, the latter as a snapshot of the identity at spawn time). That is
  the answer to "who started this process", without having to query a log for it:
  the hook cycle brake reads `kind`, the
  scheduler termination listener `source` + `runId`, and `EngineChatFactory`
  decides based on `kind` whether a process runs unattended and gets a
  retry budget ([llm-resource-management.md](llm-resource-management.md) §8.2).
  The origin stands **already on the instance with which the engine is started**,
  not only after a reload from the database: engines that do all their
  work in `start()` (`jeltz`) would otherwise see no origin and count
  as interactive. `TriggerKind` therefore lives in `vance-api` (next to `TriggerAction`) instead of in `vance-brain`
  — a persisted field in `vance-shared` must not depend on `vance-brain`. Derivation: `planning/archive/megadodo.md`.

- **`ScriptActionExecutor`** — new. Path:
  1. `source == DOCUMENT` → `DocumentService.read(...)` with
     cascade lookup. (`source: workspace` and `dirName` no longer exist;
     the parser rejects both with an error message.)
  2. Instantiate `VanceScriptApi` with `scopeLevel` from `TriggerKind`
     (TRIGGER_SCOPED for SCHEDULER/EVENT/MANUAL,
     PROCESS_SCOPED for WORKFLOW_TASK/TOOL — see §8).
  3. `ScriptExecutor.run(source, params, vanceScriptApi, timeout)`.
  4. Pack the script return into `ActionResult` via the outcome mapping
     (see table below).
  Sandbox: the same GraalJS setup as today (`script-engine.md` §7) —
  `IOAccess.NONE`, `allowNativeAccess=false`, statement limit, fresh
  context per run.

  **Outcome mapping** (applies everywhere a script is executed —
  workflow `script_task`, scheduler `script:`, event `script:`,
  `script_run_*` tool):

  | Script return | Outcome | `output` (= `state[<storeAs>]` in workflows) |
  |---|---|---|
  | `{success: true, ...payload}` | `success` | `payload` (without the `success` field) |
  | `{success: false, ...payload}` | `business_error` | `payload` (incl. possibly `error`) |
  | Object without a `success` field, e.g. `{foo: 1}` | `success` | the whole object |
  | Object with `success` as a non-boolean (e.g. `{success: "yes"}`) | `technical_error` | `{error: "invalid-success-type"}` |
  | `null` / `undefined` / void | `success` | `{}` |
  | Primitive (String, Number, Boolean) | `success` | `{value: <primitive>}` |
  | Array | `success` | `{value: <array>}` |
  | Function / Promise / other non-serializable | `technical_error` | `{error: "non-serializable-return:<type>"}` |
  | `throw new Error("…")` (user exception) | `business_error` | `{error: e.message}` |
  | GraalJS sandbox crash (statement limit, native crash) | `technical_error` | `{error: "<kind>"}` |
  | Wall-clock timeout (`timeoutSeconds` exceeded) | `timeout` | `{error: "timeout"}` |
  | Script path not found | `technical_error` | `{error: "script-not-found:<path>"}` |

  Convention: permissive-structured. An explicit `{success: bool}`
  signals the outcome; without a `success` field everything plausible is
  `success`, the return becomes the `output`. Strict `technical_error` only
  for broken returns (wrong `success` types, non-serializables) and
  sandbox problems.

- **`WorkflowActionExecutor`** — encapsulates the spawn logic distributed today
  (`SchedulerService.spawnWorkflow`, `EventService.dispatchEvent`,
  `WorkflowStartTool`, `WorkflowTaskExecutor`). Path:
  `MagratheaRunService.start(workflowName, params, ownerUserId,
  startedBy)`. Outcome: `SCHEDULED` with `spawnedId = runId`.

- **`ShellActionExecutor`** — extract from today's
  `ScriptTaskExecutor` (which after the rename is called `shell_task`). Called only from
  workflow tasks.

Dispatch via `ActionExecutorRegistry.executorFor(action.getClass())` —
sealed types enforce exhaustive Spring bean discovery.

### 5.4 Trigger connection (sequential refactoring)

Migration order:

1. **Scheduler** — today `SchedulerService` parses and spawns itself.
   Switch to `actionExecutorRegistry.executorFor(action).execute(...)`.
2. **Workflow tasks** — rename `ScriptTaskExecutor` → `ShellTaskExecutor`,
   a new `ScriptTaskExecutor` (with
   `TriggerAction.Script`). `AgentTaskExecutor` stays
   standalone (it has Magrathea-specific outcome mapping that does not belong in the
   `ActionExecutor` interface — it calls the
   `SpawnActionExecutor` internally and puts the Magrathea layer on top).
3. **Events** — `EventService.dispatchEvent` today hard on workflow.
   Switch to `actionExecutorRegistry`, unlock new spec fields.
4. **LLM tools** — `ProcessRunTool` (today skill scripts) becomes
   `ScriptRunTool` (with a `source` param). `ProcessCreateTool` and
   `WorkflowStartTool` stay unchanged (they are already single-variant).
5. **Manual REST/WS** — no new endpoint needed, today's REST
   and WS spawns are variant-specific and stay so. If a
   uniform `POST /action` endpoint is wanted later, it is built
   on top — not a v1 goal.

## 6. Trigger-specific restrictions

Not every trigger can sensibly execute every variant:

| Trigger | recipe | script:doc | script:ws | workflow |
|---|---|---|---|---|
| Scheduler | ✅ | ✅ | ✅ | ✅ |
| Event | ✅ | ✅ | — | ✅ |
| Workflow task | ✅ (as `agent_task`) | ✅ (as `script_task`) | ✅ (as `script_task`) | ✅ (as `workflow_task`) |
| LLM tool | ✅ (`process_spawn`) | ✅ (`script_run`) | ✅ (`script_run`) | ✅ (`workflow_start`) |
| Manual | ✅ | ✅ | — | ✅ |


### 6.2 Recipe in events

Today events spawn only workflows. With the `recipe:` extension,
webhooks can also kick off ThinkProcesses directly — use case: a Slack command
"analyze this link" as a REST event that spawns an `analyze` recipe.
Outcome to the caller: `202 Accepted + processId`, the same
response form as today for the workflow spawn.

## 8. Sandbox & surface

Scripts in trigger actions share the sandbox configuration from
`script-engine.md`:

- GraalJS, `HostAccess` with allow list
- `IOAccess.NONE`, `allowNativeAccess=false`, `allowCreateThread=false`
- Statement limit from setting `script.statementLimit`
- Wall-clock timeout from `action.timeoutSeconds`
- `VanceScriptApi` as a top-level binding

**But:** how far the `VanceScriptApi` reaches (calling tools, reading documents,
…) depends on the caller context. Two scope levels:

- **`TRIGGER_SCOPED`** (scheduler/event action without a process, manual
  REST trigger): tool calls are filtered. Spawn tools are hard
  rejected (see deny list below). The read surface stays full
  (`vance.doc.read`, `vance.setting`, `vance.context`, `vance.log`).
- **`PROCESS_SCOPED`** (`script_run_*` tool from a ThinkProcess,
  `script_task` from a workflow): full `VanceScriptApi` with
  tool calls, sub-process spawn, document write access — as today.

`VanceScriptApi` gets an additional constructor param
`ScopeLevel scopeLevel` (default `PROCESS_SCOPED` for
backwards compat). In `TRIGGER_SCOPED` mode `ScriptToolsApi.call(name, params)` checks
whether the tool carries the `@SpawnTool` marker annotation
— on a hit → `ScriptHostException("Tool '<name>' not allowed
in trigger-scoped script — wrap in a workflow if you need it")`.

**Spawn tool marker.** A new annotation `@SpawnTool` on the tool class
(or on the `name()` return). Tools that carry this annotation:

- `process_spawn`, `process_create_delegate`
- `process_spawn` (or `script_run_doc` after
  the rename)
- `workflow_start`
- `scheduler_create`, `scheduler_update`, `scheduler_delete`
- `event_create`, `event_update`, `event_delete`
- `hook_create`, `hook_update`, `hook_delete`

A static test (`AllSpawnToolsAnnotatedTest` in `vance-brain`) scans
all tool implementations reflection-based and matches against an
explicit expectation list — if someone forgets the annotation on a
new spawn tool, the test fails with a clear message.

Trade-off: the annotation has to be maintained. The static test
catches drift — without the annotation a tool cannot enter the
`@SpawnTool` allowed set, because the test mirrors against the expectation list.

## 9. Telemetry & event log

The `event_log` schema stays unchanged. Per trigger variant (one
common `TriggerAction`, but three different spawning paths)
the executor writes:

- `STARTED` — with `payload.actionType: recipe|script|workflow`
- `COMPLETED` / `FAILED` — with `payload.spawnedId` (process or
  workflow run ID; for `script` with `null` and instead
  `payload.scriptOutput`)
- Optional `SKIPPED` — on overlap policy, validation fail, missing
  root dir.

The source tag stays trigger-specific (`scheduler:<name>`,
`event:<name>`, `workflow:<runId>:<taskState>`).

## 10. Limiting load (Ursa)

Schedulers, events and Ursahooks share the `TriggerAction` contract and thereby **one calculation for the load they can generate:**

> **Maximum load per project = number of active configs × load per config.**

Both factors are bounded. What is counted are configs (documents), **not runs** — there is no project-wide run counter. Everything lies in memory.

### 10.1 Load per config

| Source | Bounded by |
|---|---|
| Scheduler | Cron granularity of the operator (`vance.scheduler.granularity`; in the cloud `hours` → at most 24 runs per day), overlap policy |
| Event | Token bucket per event (`rateLimit`, `429` + `Retry-After`) and upper bound for asynchronous script events — [events §5.3b](events.md) |
| Ursahook | Token bucket per hook (`rateLimit`) and `maxConcurrent` — [ursahooks §7.1](ursahooks.md) |

A source above its limit is **skipped, never queued** (a queue would only shift the load and would grow behind a source that feeds itself). The skip stays visible: for events as `429`, for hooks and schedulers as a throttled line in the [activity feed](megadodo-system.md) (one per config and hour, with the number of runs it stands for).

### 10.2 Number of active configs (`ursa.quota.*`)

Settings in the project `_tenant`, setting form `ursa-quota` (category `quotas`, offered only there), in the pattern of `project.quota.maxActive`:

| Setting | Counts, per project |
|---|---|
| `ursa.quota.scheduler.maxActive` | active schedulers |
| `ursa.quota.event.maxActive` | active events |
| `ursa.quota.hook.maxActive` | active Ursahooks, across all events together |

Empty, `0` or negative = unlimited (default). The keys are on the deny list for agent writes (`vance.settings.agent-write-deny-keys`): an agent must not raise its own limit.

**What the project itself owns is counted** — `enabled` and from the project layer. Configs inherited from the tenant (`_tenant`) are written by the operator, they always run and do not count.

**The documents are never touched.** A config above the limit keeps `enabled: true`, as its author wrote it; it is merely **not executed**. Thus kit documents stay unchanged (no drift, no conflict on kit update), nothing is lost when the limit rises, and every entry path is covered — kit apply, WebDAV, restore, move, REST —, because the decision is made where the config is **used**, not where it is written.

**The oldest stay active** (`createdAt` of the document ascending; tie and unknown time are decided by the name — the same choice on every pod). A newly added document never displaces one that is already running.

| Source | Where checked | What a surplus one does |
|---|---|---|
| Scheduler | at the tick, **before** fire claim, run log and session | Tick lapses (metric `skipped_quota`), the wakeup index advances nevertheless; `scheduler_fire` (manual) is not affected |
| Event | after resolving, before auth and payload | `404` like a switched-off event (no hint to a caller who has not yet identified themselves), outcome `over_quota` |
| Ursahook | in the dispatcher, before the rate/concurrency check | Run lapses, throttled feed line |

**The decision is cached for 30 seconds** (per project and kind; `vance.ursa.quota.cache-ttl`, default `PT30S`). A changed limit or a new document thus takes effect within half a minute — without the check having to read documents every time on paths that run per request (event endpoint). Without a limit nothing is read.

**Early rejection for interactive writers.** Whoever saves via a tool or REST — `scheduler_set`, `hook_set`, `event_set`, `PUT …/scheduler/{name}`, `PUT …/hooks/{event}/{name}` — gets a **rejection** if saving would result in one active config too many: as a tool error with the message ("… already has 2 of 2 active hooks the tenant quota allows — disable another one, or ask an administrator to raise `ursa.quota.hook.maxActive`"), as `409` with `{ error: "ursa_quota_exceeded", kind, active, limit, message }`. The author learns it immediately, not only from the fact that nothing runs. The check reads the stock **live**, not from the cache. It applies only if the config is **saved active** and does not yet count: editing a running config or saving a switched-off one never needs a free slot. Documents that arrive another way (kit apply, restore, WebDAV, the document editor) are **never** rejected — there only the decision above keeps the surplus one from running.

**The state is visible.** The lists carry `overQuota: true` on every config that is written active but does not run: `GET …/scheduler`, `GET …/hooks`, `GET …/events` (`SchedulerSummary`, `UrsaHookSummary`, `EventSummary`) and the list tools `scheduler_list`, `hook_list`, `event_list`. The insights tabs Scheduler, Hooks and Events show it as a hint next to `enabled`. The number of skipped runs stands in the throttled feed line.

**What this does not regulate:** what a single run costs (a `recipe:` spawns a process — that is regulated by the LLM cost budgets, [llm-resource-management §5a](llm-resource-management.md)), and the feedback between hooks (the direct case is broken: a process spawned by a hook does not fire lifecycle hooks again; for indirect chains the limit per hook is the floor, not a net).

## 11. What trigger actions do NOT do

### 11.1 No inline script block

A fourth `source: inline` with a script body directly in the trigger YAML
is **not** supported. Rationale:

- YAML is a bad editor for code (no syntax highlighting, no
  lint).
- Documents are the source into which code belongs — with versioning
  (document layer), diff tools and independently editable.
- Ursahooks have an inline script (`script:` field), but that is a different
  use case (short outbound reaction ≤ 30s). Trigger actions are
  potentially long-lived and should use shared paths.

### 11.2 Ursahook unification — done

Ursahooks (`ursahooks.md`) have routed since the pipeline consolidation through
the same `ActionExecutorRegistry` as scheduler and event. An
Ursahook YAML contains a `TriggerAction` (`recipe:` / `script:` /
`workflow:`); the `UrsaHookDispatcher` is a thin adapter
(lifecycle event → `actionExecutorRegistry.execute(action, ctx,
TriggerKind.HOOK)`). The old bespoke runners (`JsHookRunner`,
`LlmHookRunner`) and the Ursahook-specific host API (`HookHostApi` with
`http`/`inbox`/`workflows`/`log`) are removed — Ursahook scripts use
the full `VanceScriptApi` in `TRIGGER_SCOPED` mode, LLM Ursahooks
are modeled as a script Ursahook with `vance.lightllm.call(...)`.

See `specification/ursahooks.md` for the current Ursahook YAML schema
and `planning/archive/hook-trigger-unification.md` for the refactor history.

### 11.3 No universal `POST /action` endpoint

Manual REST calls stay variant-specific (`POST
/projects/{p}/processes`, `POST /projects/{p}/workflows/{w}/start`).
A generic endpoint that takes `TriggerAction` as a body and chooses an
executor is conceivable, but not a v1 goal. The REST surface is
today separated per domain concept — that fits the web UI editor
structure (one endpoint per editor).

### 11.4 No automatic retry

`ActionResult.outcome = FAILURE` stays terminal. Retry logic belongs in
the trigger context (scheduler overlap, workflow `catch:` branches), not
in the executor.

### 11.5 No cross-trigger data passing

Trigger actions are isolated. A scheduler cannot "hand on" the result of
a previous tick — that belongs in workflows
(Magrathea state).

## 12. Decisions

The five questions that were open when writing the plan — all decided:

### 12.1 `agent_task` stays as a workflow task type of its own

`agent_task` is **not** consolidated into `task_type: action` with
`action: { recipe: … }`. Rationale: `agent_task` carries
Magrathea-specific fields (`storeAs:`, `catch:` branches per outcome,
Jeltz wrapper parsing from the last assistant message, CloseReason →
outcome mapping) that do not belong in the generic `TriggerAction` schema.
A consolidation would either bloat the schema or
force a wrapper layer that again calls an executor.

Concretely: `AgentTaskExecutor` internally calls `SpawnActionExecutor.execute(...)`
for the spawn and puts its Magrathea outcome mapping on top. Analogously
`WorkflowTaskExecutor` delegates internally to `WorkflowActionExecutor`.
The spawn logic thus lies centrally, the task-specific semantics
(outcome mapping, completion listener wiring) stay in the
task executors.

### 12.2 Sub-spawn from trigger scripts: explicitly forbidden + code

Trigger-scoped scripts must not spawn ThinkProcesses, workflows,
schedulers or Ursahooks. Enforced via the `@SpawnTool`
annotation and tool filter in `ScriptToolsApi.call` — see §8.

Whoever wants "a cron script decides whether analyze runs" builds a
workflow with a `condition_task` (SpEL check or pre-`script_task`) and
a downstream `agent_task`. The decision thereby lands in the
Magrathea state and is traceable in the event log — which would not be the case with a
hidden spawn from a script return.

### 12.4 `script_run` tool

`script_run_doc(path, params)` builds the `TriggerAction.Script` DTO and delegates to
`ScriptActionExecutor`. A workspace variant no longer exists; code lies in the document layer.

### 12.5 Outcome mapping for JS scripts: permissive-structured

Full table in §5.3. In short:

- `{success: true, ...}` → `success` (wrapper pattern if the author
  wants it).
- `{success: false, ...}` → `business_error`.
- Object without a `success` field → `success`, the whole object becomes the
  `output`.
- Primitive/array → `success` with `{value: <x>}`.
- `null`/`undefined`/void → `success` with `{}`.
- Exception → `business_error`. Sandbox crash → `technical_error`.
  Timeout → an outcome of its own `timeout` (analogous to `shell_task`).
- Broken return (wrong `success` type, non-serializable) →
  `technical_error`.

Convention: the wrapper pattern is optional. Scripts do not have to wrap trivial cases,
but signal explicitly with `success: false`
if they need workflow `catch:` routing.

## 13. Reference

- `specification/scheduler.md` — trigger definition + cron/at path
- `specification/events.md` — webhook inbound + auth + payload routing
- `specification/workflows.md` — Magrathea, task types, outcome mapping
- `specification/script-engine.md` — sandbox, statement limit,
  `VanceScriptApi` surface
- `planning/kit-scripts.md` — predecessor plan for skill-script-loop kits
- `planning/archive/brain-hooks.md` — separate hook system, stays untouched
