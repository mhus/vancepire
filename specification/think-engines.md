# Vancetope — Think Engines and Think Processes

> A **think engine** is an interchangeable algorithm. A **think process** is a running instance that works according to the algorithm of a think engine. The architecture is designed for several, individually registered think engines. Registered are (as of the code; the source of truth is the registry):
>
> - **Session/chat:** [`arthur`](arthur-engine.md), [`eddie`](eddie-engine.md), [`zaphod`](zaphod-engine.md) (multi-head council)
> - **Worker:** [`ford`](ford-engine.md), [`frankie`](frankie-engine.md), [`benjy`](benjy-engine.md), [`wonko`](wonko-engine.md) (review loop)
> - **Depth/structure:** [`marvin`](marvin-engine.md), [`vogon`](vogon-engine.md)
> - **Bulk/decision:** [`wowbagger`](wowbagger-engine.md), [`zem`](zem-engine.md), [`jeltz`](jeltz-engine.md)
> - **Autonomy:** [`trillian`](trillian-engine.md) — technically four engines `trillian-control`, `trillian-head`, `trillian-user`, `trillian-worker`
> - **Authoring/system:** [`slartibartfast`](slartibartfast-engine.md), [`hactar`](hactar-engine.md), [`agrajag`](agrajag-engine.md)
> - **Addon (experimental):** [`nutrimat-*`](nutrimat-engine.md) — one engine per loop type
>
> Not engines, but often mentioned alongside them: the workflow runtime `magrathea` ([workflows](workflows.md)) and the trigger subsystem `ursa`.
>
> **Engines vs. recipes:** engines are the algorithm layer (few, structurally different classes). The *user-facing* configuration is called a **recipe** — a named bundle of engine + default params + prompt prefix + tool adjustments. Recipes are the view through which Arthur and clients spawn. Details: [recipes](recipes.md).
>
> See also: [vision §6 thinking engine](vision.md) | [workflows](workflows.md) | [architecture-scopes-clients](architecture-scopes-clients.md) | [arthur-engine](arthur-engine.md)

---

## 1. Terms

The two terms are kept strictly apart:

| Term | What it is |
|------|-----------|
| **Think engine** | The **algorithm** (class / implementation) by which thinking is done. Stateless with respect to a concrete instance. Registered under a unique name in the think engine registry. |
| **Think process** | A **running instance** that works according to a think engine. Has a status (`ready/running/paused/blocked/suspended/done/stopped/stale`), a task tree, a goal, a session as owner. Persisted as `ThinkProcessDocument`. |

When a think process is created, the think engine is chosen by name. The choice stays fixed (no switching at runtime — see §10). The process holds only the name (`thinkEngine` field); the algorithm code is fetched fresh from the registry on every lifecycle call. This allows deployment-wide updates of a think engine without migrating running processes.

---

## 2. Think engine registry

The brain contains a **think engine registry** — a name→implementation mapping that is filled at brain startup and read at runtime when a process is started or resumed.

Entry schema:

| Field | Type | Purpose |
|------|-----|-------|
| `name` | String (unique, lowercase-kebab) | Technical key, persisted in `ThinkProcessDocument.thinkEngine`. A domain key, not a Mongo ID. |
| `title` | String | Display name for UI/CLI |
| `description` | String | Short description of what the algorithm does (for selection UIs) |
| `defaultSettings` | Settings schema | (Spec only, **not implemented in v1**) Typed parameter schema of the engine. Today this information is carried by the recipe belonging to the engine (see [recipes](recipes.md) §10) as an untyped map; schema validation is an open point. |
| `allowedTools` | `Set<String>` | The engine's default tool whitelist. Recipes can layer `allowedToolsAdd`/`Remove` on top. Empty set = unrestricted. |
| `version` | Semver | For compatibility checks when resuming persisted processes |

The registry is implemented as a Spring service (`ThinkEngineService`) with auto-discovery via `List<ThinkEngine>` autowiring.

A **plugin mechanism** (third parties bringing their own think engines) is **not v1**. In v1 all entries are built into the brain code.

**Role vs. recipe:** the engine determines the *behavior* (lifecycle, inbox handling, tool loop, streaming). The *appearance* (system prompt, validator wording, default params, tool whitelist adjustment) lives in the recipe. When a process is spawned, the matching recipe (either named explicitly or via the `engine` name convention) is copied onto the process (snapshot); during a turn the engine consumes the override fields from the process, not from the recipe directly. This way running processes survive recipe edits unchanged, and engines stay stateless.

---

## 3. Think engine lifecycle contract

Every think engine implements a uniform lifecycle interface. All calls receive the `ThinkProcessDocument` (mutable persistence) and a `ThinkEngineContext` (access surface, §4). The think engine class itself is **stateless** — it holds no reference to a concrete instance, and no runtime-relevant state lives in instance variables.

| Method | Purpose |
|---------|-------|
| `start(process, context)` | First entry from status `INIT`. Initial plan (task tree) from goal + context. The first task is prepared and, depending on the think engine, executed directly or after user approval. Status transition: `INIT → IDLE` (or `RUNNING` if `start` runs a turn directly). |
| `pause(process, context)` | **User-driven pause.** The lane finishes the current turn up to the next safe boundary (tool boundary, step boundary, end of LLM call — engine-specific) and then stops. The process goes to `PAUSED`. Steering messages are still accepted but trigger **no** lane wakeup until `resume` is called. Distinction from `suspend`: there it is *system-driven*, here *user-driven*. Wakeup behavior is identical (no auto), trigger and resume trigger differ — see [session-lifecycle §3 + §11](session-lifecycle.md). |
| `resume(process, context)` | Continue from `PAUSED` or `SUSPENDED`. The lane is unlocked again, drains all pending messages (including steerings that arrived in the meantime) and runs a turn. Status transition: `PAUSED / SUSPENDED → IDLE → (drain) → RUNNING`. |
| `suspend(process, context)` | **System-driven halt.** Triggers: session suspend cascade (disconnect with `onDisconnect=SUSPEND`, idle sweep), pod shutdown, lease loss. Status transition: → `SUSPENDED`. The runner stops at the next boundary, state stays in `process`. Is *not* called by the pause path. |
| `steer(process, context, message)` | The user supplies new information/direction at runtime. The think engine decides how to integrate the information into memory and plan. Allowed in `RUNNING`, `IDLE`, `BLOCKED`, `PAUSED`; in the `PAUSED` case the correction waits in the pending queue for `resume`. A message that arrives **during a running turn** is queued and picked up at the next loop edge (active message queue — "Further contract requirements", `planning/archive/active-message-queue.md` §4 P1). |
| `stop(process, context)` | Final stop by user or parent. Status transition: → `CLOSED` with `closeReason=STOPPED`. No further continuation. |

### Further contract requirements

- **Lane serialization:** all lifecycle calls for a process run serially through its think-process lane. The think engine does not need to be thread-safe. See [architecture-scopes-clients §5](architecture-scopes-clients.md).
- **Pause/resume across brain restart:** all runtime-relevant data lives in the `ThinkProcessDocument`. After a brain restart every process must be resumable from its persisted state.
- **Version compatibility:** on an incompatible `version` difference between persistence and resume, the process goes to `stale`; it is not continued automatically.
- **No own LLM clients / tool handles:** all external access goes exclusively through the `ThinkEngineContext`.
- **Active message queue (pickup at the loop edge):** inbound that arrives during a turn stays in the inbox until the engine picks it up at a **safe boundary** (after a completed tool result, before the next LLM call — never in the middle of a tool chain). `context.hasPending()` reports "something is waiting"; the pickup itself is **opt-in per engine** (`pickupPendingMidLoop`, default off — deterministic runners such as Hactar/Wowbagger/Vogon keep turn-atomic processing, and so do sub-processes: their turn is awaited by the parent). The aborted round ends without a terminal action and emits its in-turn narration as an ASSISTANT message; the picked-up message is processed in the next turn as current-turn input. The persist-bound `process-steer` ack is the client side of the same chain — `planning/archive/active-message-queue.md` §2 + §4 P1.

---

## 4. ThinkEngineContext

The `ThinkEngineContext` is the **only access surface** a think engine gets at runtime. It abstracts:

| Area | Content |
|---------|-------|
| **Knowledge** | Memory API with scope cascade (tenant → project group → project → session), RAG queries, knowledge graph access, read access to project documents. |
| **Tools** | Uniform tool invocation (server-side tools, client-side tools via session, MCP tools). The think engine calls tools only through the context — it does not know whether the tool runs locally at the client or server-side. |
| **LLM** | Access via `LlmResourceManagement` with per-call client instantiation. The think engine holds no LLM clients of its own. |
| **Settings** | Typed settings with scope cascade. Keys belonging to a think engine live in that engine's namespace. |
| **Events** | Streaming of intermediate results and task-tree updates to the session's bound client. |

The context is **built fresh for every lifecycle call**. The think engine must not cache the context. Reason: session state changes (client binding, tool availability, active fingerprint) and the context must reflect the current state.

**Tool demand is dynamic:** which tools a task needs is decided at the concrete task — not across the board per think engine or per process. That is why there is no static tool category declaration at engine level. Which tools are available at call time follows from the session state (client-bound / autonomous).

---

## 5. Think-process status and session binding

### Status

Seven statuses, plus `closeReason` as an accompanying field to `CLOSED`. The full table including wakeup behavior is in [session-lifecycle §3](session-lifecycle.md); the short form here:

| Status | When | Auto-wakeup on a new pending message? |
|--------|------|---|
| `INIT` | Default on creation, before `engine.start()` | n/a |
| `RUNNING` | A lifecycle call is currently running inside the lane | (running) |
| `IDLE` | Between turns, pending queue empty | **yes** |
| `BLOCKED` | The engine asked via the inbox and is waiting for the user's answer | **yes** (the answer arrives as a pending message) |
| `PAUSED` | The user paused explicitly | no |
| `SUSPENDED` | The system halted it (cascade, pod shutdown, lease loss) | no |
| `CLOSED` | Terminal | (terminal) |

`closeReason` (accompanying field to `CLOSED`): `DONE` (goal reached), `INCOMPLETE` (terminated without the goal, e.g. tool iteration budget used up), `STOPPED` (user/parent stop via `engine.stop`), `FORCE` (force stop: `CLOSED` written off-lane, no `engine.stop` — the cut, see [session-lifecycle §12.1](session-lifecycle.md)), `STALE` (version mismatch, stuck), `ARCHIVED` / `USER_DELETE` / `ABANDONED` / `AUTO_CLOSE` (session cascades, see [session-lifecycle §3](session-lifecycle.md)). Audit information, no behavior.

`PAUSED` and `SUSPENDED` have the same wakeup behavior (no auto), but different triggers and resume triggers — see [session-lifecycle §3](session-lifecycle.md).

**Pause is a request, not a receipt.** It runs over two
channels, and only one of them is prompt: the halt flag (`requestHalt`) is
written synchronously and is what an engine loop head reads in the middle of
the turn — that is why ESC works *within* the running turn. The status
change to `PAUSED`, by contrast, is a lane task and only lands at the
next safe boundary, i.e. after the current model call.

**Nobody waits for this lane task.** The lane one would wait on
is by construction the busy one — that is why the pause was issued in the first place. The
caller is always a request thread (WS frame, REST), and a single model call
was measured at 70 s, which dragged the whole WS connection down with it
([live-ws §7.1a](live-ws.md)). `pausedProcessNames` in the
response therefore names what was *requested*; whoever needs the landed state
listens for the `ENGINE_PAUSED` progress ping.

`INIT` is transient: only `engine.start()` is allowed in status `INIT`; all other lifecycle calls in `INIT` → 409.

### Session as owner

In v1 the rule is: **a think process belongs to exactly one session**. The session is the owner:

- `ThinkProcessDocument` carries `sessionId` as a mandatory field.
- The list of all processes of a session is determined by a session query.
- Session close (see [session-lifecycle §9](session-lifecycle.md)): all non-`CLOSED` processes go through `engine.stop` and move to `CLOSED` with `closeReason=STOPPED`.
- The session inherits the `projectId` — so the process implicitly also lies in the project scope (for the memory cascade).

**Not in v1:** moving a process to another session (e.g. to an event-driven session for remotely controlling a thought process without a local client). The architecture does not block this in principle — the feature comes in v2 (see open points).

---

## 6. Suspend cascade and client fingerprint

### Disconnect behavior and suspend cascade

What happens on client disconnect depends on the typed property `onDisconnect` of the session (`SUSPEND` / `KEEP_OPEN` / `CLOSE`), not directly on the profile. The profile only feeds the defaults at `session-create` via the recipe — at runtime the lifecycle machine reads only the property. Consolidated overview in [session-lifecycle §5 + §8](session-lifecycle.md); here the effects for engines:

| `onDisconnect` | On disconnect | Engine effect |
|---------|----------------|-------------------|
| `SUSPEND` | Session → `SUSPENDED` (cascade), `suspendCause=DISCONNECT` | All non-`CLOSED` processes → `SUSPENDED`; `engine.suspend(process, ctx)` on every lane. |
| `CLOSE` | Session → `CLOSED` directly | All processes → `CLOSED` with `closeReason=STOPPED`; `engine.stop(process, ctx)` on every lane. |
| `KEEP_OPEN` | Session stays `OPEN` | Engines keep running. A later `SUSPENDED` comes only via idle detection ([session-lifecycle §7](session-lifecycle.md)). |

`SUSPENDED` means: no new lifecycle calls any more. A call that is currently running finishes up to the next safe point (lane boundary, next task boundary).

When the session resumes (new client bind or manual resume, [session-lifecycle §10](session-lifecycle.md)), all processes go back to `IDLE` — subject to the fingerprint policy below. `IDLE` ≠ automatic continuation: the next turn starts only when the pending queue carries a message (auto-wakeup) or through an explicit `process-resume`. Wi-Fi flicker should not make a process flap back and forth.

### Client fingerprint

Client-side tools (shell, filesystem, git) access **one concrete machine in one concrete working directory**. If the client context changes between suspend and resume, running tool references (e.g. "analyze `./paper.pdf`") point into the void or — worse — at a completely different file of the same name.

The session therefore stores a **fingerprint** at the first client bind:

- `machineId` — stable device identifier (queryable from the OS)
- `workingDir` — absolute path in which the client was started
- optional: `userHome`, OS username

On resume the brain checks the new fingerprint against the stored one:

| Case | Policy |
|------|--------|
| **identical** | Normal resume. All processes go from `suspended` to `ready`. |
| **`machineId` differs** | Resume refused (HTTP 409 or WS error code). The client must create a new session. The old session stays `suspended` and can be resumed by the original client. |
| **same machine, different `workingDir`** | Resume possible, but processes stay in `suspended` and get the flag `contextDrift=true`. The user decides explicitly per process: `resume` (at their own risk), `stop`, or `reset` (delete / restart the process). |

Background of the milder policy on `workingDir` change: the user might deliberately open the same client in a different subdirectory without the running analysis being affected. The decision lies with the user, not with the system.

**Known open issue:** client context drift cannot be solved completely. Files on the client can be moved, renamed, deleted, changed between suspend and resume — without the brain noticing. The fingerprint policy addresses only the coarse case "different location". Finer invalidation (e.g. a hash per referenced file) stays v2+.

---

## 7. Concrete think engines

### `ford` — minimal chat (walking skeleton)

Two heads, no brain. Minimal chat engine: user message → LLM → answer. No tools, no memory, no orchestration. Purpose: the first implementation that validates the whole think-engine framework end to end. Afterwards it stays in the registry as a debug/smoke-test engine.

Until Arthur is production-ready, Ford is the **default** for interactive sessions (via setting `session.defaultChatEngine`).

See **[ford-engine](ford-engine.md)**.

### `arthur` — session chat (reactive, with tools)

The target default engine of the session chat process. Reactive: keeps the chat with the user, orchestrates worker processes via tool calls (`process.start`, `process.steer`, `process.stop`), never reaches `done`.

See **[arthur-engine](arthur-engine.md)** — it also contains the concrete framework API (interface, context, SteerMessage, pending queue, persistence integration) that all engines orient themselves on.

### `marvin` — deep think (dynamic task tree)

Asynchronous tree runner: persistent, dynamically growing task tree (PLAN/WORKER/USER_INPUT/AGGREGATE nodes). Synchronous worker pattern (Marvin drives the worker lane directly, reads structured JSON output, routes). User IO happens indirectly — Marvin passes things on to Arthur via `summarizeForParent`, who decides whether it becomes an inbox item.

See **[marvin-engine](marvin-engine.md)**.

### `vogon` — strategy runner (deterministic multi-phase choreography)

Reads YAML strategies (bundled in `strategies.yaml`, later also tenant/project Mongo) and runs them phase by phase. Per phase: worker spawn (recipe-driven, synchronous) → optional inbox checkpoint → gate evaluation → next phase. State persistent in `engineParams.strategyState`, brain-restart-safe. v1: linear phase list, AND/OR gates. v2: loops, forks, escalations, bounds.

See **[vogon-engine](vogon-engine.md)**.

### `zaphod` — multi-head council (horizontal multi-view)

Several independent heads (each a Ford sub-process with its own persona) work on the same question; a synthesizer LLM call combines the answers into a single recommendation with consensus / differences / conclusion. v1: only the `council` pattern, sequential heads, direct synthesizer LLM call. v2: parallel heads, further patterns (`debate`, `generator-critic`, `branch-and-vote`).

See **[zaphod-engine](zaphod-engine.md)**.

### `deep-think` — batch-style deep analysis (historical)

First sketch of LLM-generated task-tree planning. Replaced by `marvin` — `marvin` is the concrete implementation of this pattern. The entry stays for the history of the vision; see `marvin-engine.md` for the current state.

References: [vision §6 thinking engine](vision.md), [workflows](workflows.md), [brainstorming think flow](reference/brainstorming think flow.md) (historical).

### `agrajag` — tool health diagnosis (service engine)

The first service engine (see §7b). Diagnoses ambiguous tool errors, classifies them, writes the tool health state to `tool_health`. The spawn is not user-driven but comes from an `AgrajagChecker` in the tool dispatch path or from the system event queue. Two-layer model — the synchronous checker does 80–90 % of the classification programmatically without an LLM, only ambiguous cases land with the LLM engine.

See **[agrajag-engine](agrajag-engine.md)** and **[tool-availability](tool-availability.md)**.

### Derivations of existing engines (forks)

Besides new algorithms there are **derivations**: an engine that inherits
the algorithm of another and deviates only at named seams —
for example `trillian-worker` and `trillian-head`, both `extends FrankieEngine`.
The rule "new capability = recipe, not engine" still holds; a fork is
the exception for exactly what a recipe cannot do: the consequence of an
outcome (`_terminate` parks instead of closing), tool *membership*
and engine roles, the rendering and persistence of steer messages, an
engine prompt that contradicts the one of the base. The base engine documents
its seams and derivations in its spec (Frankie:
[frankie-engine](frankie-engine.md) §11.4).

### Others — not binding

The registry opens the way for further algorithms. Concrete names and specifications come only when we actually build them — **do not anticipate**. Brainstorming directions (no commitment): lighter variants without iteration, multi-perspective variants with several roles, strictly template-driven variants without LLM planning.

---

## 7a. Hierarchy role: top-level vs. sub — a recipe property

Engines are **generically nestable**. A concrete process has a **hierarchy role** (top-level or sub), but it is **not in the engine code**; it is determined by the *recipe* with which the process was spawned.

**Concretely:**

| Component | Carries what |
|---|---|
| **Engine code** | Algorithm + default tool pool (`allowedTools()`). Does **not** know whether the running process is top or sub. No `if(parentProcessId == null)` logic. |
| **Recipe** | Configuration of a use case: prompt + param defaults + `allowedToolsAdd`/`allowedToolsRemove`. Turns an engine into either a top-level or a sub process. |
| **Spawner** | Chooses the matching recipe for the spawn context (session bootstrap → `arthur` recipe; Vogon phase → a sub recipe). |

**The central consequence: user-IO tools (`inbox_post` etc.) belong in top-level recipes — not in the engine default.**

Today exactly one top-level recipe exists (`arthur`) — its engine `arthur` has `inbox_post` in the default pool, its recipe prompt is oriented towards user chat. Other engines (`marvin`, `ford`, possibly `vogon`) do *not* have `inbox_post` in the default pool; their default recipes (`marvin`, `ford`, `marvin-worker`) are sub-oriented.

**Future extensions without engine code changes:**

```yaml
# Sub variant of an engine that is top-level today:
- name: arthur-sub
  engine: arthur
  promptPrefix: |
    You are a sub-Arthur under a Vogon. Your result flows
    back to your caller. You do NOT talk directly to the user.
  allowedToolsRemove: [inbox_post]

# Top-level variant of an engine that is sub-oriented today:
- name: vogon-cron
  engine: vogon
  promptPrefix: |
    You are an automatic workflow runner without user chat. At the end,
    create an OUTPUT_TEXT inbox item with your synthesis.
  allowedToolsAdd: [inbox_post]
```

The engine code does not have to know anything about this — it has its default pool, the recipe modifies it, the `ContextToolsApi` filters tool calls against the effective pool. Whoever is not in the pool cannot call it, done.

**Project binding: sub-process vs. engine confinement.** A sub-process
(with `parentProcessId`) stays in its inherited project for project-addressed tools — a hallucinated `projectId` is silently redirected
(`EddieContext.resolveProject`), a protection against hallucination. Stricter is
the engine property **`ThinkEngine.confinedToOwnProject()`** (since
2026-10-14): a trust boundary for processes that act on behalf of third parties
(the Trillian conversation head talks to an external counterpart
with the rights of the Trillian). A foreign `projectId` is **rejected**
("out of reach") instead of redirected — otherwise the model reports the foreign project
as empty — and a document loaded by id must lie in the own project
(`EddieContext.requireReadableById`).

**What flows up through the hierarchy:**

Regardless of where a process stands: when it moves to a terminal status (`DONE`, `BLOCKED`, `STOPPED`, `FAILED`), its **parent** is notified via a `ProcessEvent`. The content of the event is supplied by the engine itself through the hook:

```java
default ParentReport summarizeForParent(
        ThinkProcessDocument process, ProcessEventType eventType);
```

The default produces a generic status line. Engines that synthesize a standalone final result (Marvin's tree AGGREGATE, Vogon's phase synthesis) override the hook and deliver the real content — `humanSummary` (markdown for LLM consumption) plus an optional `payload` (structured, for workflow orchestrators).

`ParentNotificationListener` calls the hook on every relevant status transition. Top-level processes (no parent) ignore the signal — for that they have user-IO tools in the pool and use them directly (e.g. Arthur `inbox_post` with the rule of thumb in the recipe prompt: for substantial DONE reports an inbox item, for quick lookups chat only).

**This makes arbitrary nesting depth recursively consistent**: Arthur → Vogon → Marvin, Arthur → Vogon → Arthur-Sub → Ford, all with the same mechanics.

---

## 7b. Service engine topology

Besides top-level and sub-processes (§7a) there is a third topology: **service engines**. They are not a separate class hierarchy and not a new interface — but a combination of recipe markers and spawn mechanics that together yield a different life cycle than a user worker.

### Worker vs. service — the axis

| Aspect | Worker (e.g. Ford as sub) | Service (e.g. Agrajag) |
|---|---|---|
| Who triggers the spawn? | A user engine via `process_spawn` | System event, AgrajagChecker in the dispatcher, or REST endpoint |
| Does a caller wait for the result? | Yes — the parent engine gets a `ParentReport` | No — the result is a side effect (doc update, inbox item) |
| Output path | `ProcessEvent` to the parent | Doc update + optional inbox item |
| Owner session | The parent's user session | System session per project with `system: true`, `userId: _system` |
| User visibility | Indirect (via the parent in the chat) | Hidden — only via inspector / admin UI |
| Lifecycle | depends on the task | spawn-per-task, short |

Both topologies share the same engine lifecycle contract (§3). A service engine is, in every structural sense, a regular think engine; what makes it a "service" engine is the trigger and owner side plus the recipe markers below.

### Recipe markers

Service engines declare themselves in the recipe:

```yaml
agrajag:
  engine: agrajag
  category: service                   # UI filter, session listing skip
  roles: [tool-prober, tool-health-writer]
  ...
```

- `category: service` switches on the UI and listings filter (the process does not appear in the user process list; the session is `system: true`).
- `roles: [...]` are audience tags that match against `requiresEngineRoles` in tool manifests — service engines see special tools that are not available to other engines.

### Engine roles as an audience filter

Tool manifests can declare `requiresEngineRoles: [...]`. The manifest builder filters per engine when listing tools — tools whose roles are not carried by the engine are invisible in the manifest. This makes LLM-facing special tools (tool health writers, audit read APIs, repair actors) **safe even if** an engine knew them by name — for it they simply do not exist.

Plus an orthogonal `safety` marker (`SAFE_PROBE` vs. `MUTATING`) that an engine can enforce strictly if needed (Agrajag's probe turn allows only `SAFE_PROBE` tools).

### System session bootstrap

Service engines live in a system session per `(tenantId, projectId, serviceName)`:

- `userId: _system`, `displayName: _<service>`, `system: true`.
- Lifecycle properties: typically `onIdle: SUSPEND`, short `idleTimeoutMs` (e.g. 5 min), `onSuspend: KEEP`.
- Bootstrapping works analogously to the scheduler pattern — lazily at the first job or eagerly on project bring-up on the hosting pod.
- User context threading: the spawn job carries `originatingUserId`; the service process is instantiated with this user in the `ThinkEngineContext` (relevant for tools such as Agrajag's `tool_probe_as_user`).

### Who else is coming?

Agrajag is the first concrete service engine. Already named in the Adams universe and foreseeable as the same engine type:

- **Frankie** — generic Pi-style executor engine, active (see [frankie-engine](frankie-engine.md)). So far with a user-spawnable `coding` recipe; planned service recipes: `frankie-repair` (MCP reconnect, token refresh trigger; roles: `tool-health-writer`, `repair-actor`), `frankie-fook-upstream` (GitHub ticket worker).
- **Prak** — audit engine (read scan over tool calls + anomaly detection). Roles: `audit-reader`, `audit-writer`.
- **Agrajag** — failure tracking (categorizes recurring engine failures). Roles: `audit-reader`, `failure-tracker`.

The infrastructure defined here (queue with coalescing, system session bootstrap, engine roles, `category: service`) is generic for all four — see [agrajag-engine §12](agrajag-engine.md).

---

## 8. Client view

- **Process creation** (WS): the client sends goal + `thinkEngine` (name from the registry). Implicitly bound to the current session. Default if `thinkEngine` is not given: `deep-think`.
- **Process list**: retrievable per session; each process carries status, goal, think engine name, last task, possibly the `contextDrift` flag.
- **Discovery**: an endpoint (`GET /think-engines` or WS handler `thinkengines-list`) returns the available registry entries (`name`, `title`, `description`, `defaultSettings`) for selection UIs.
- **Lifecycle commands**: the client sends high-level commands (`process-create`, `process-start`, `process-pause`, `process-resume`, `process-steer`, `process-stop`, `process-reset`) — the brain resolves them into lifecycle calls of the think engine.

---

## 9. Relation to workflows

Workflows (task tree templates, see [workflows](workflows.md)) are **orthogonal** to think engines. A template instantiates a prefilled task tree — which think engine then executes this tree is a separate choice at process start.

In v1 every template start is executed with `deep-think`. Later, templates may optionally prescribe a think engine (e.g. "this workflow requires the `debate` algorithm"), but that is not v1 scope.

---

## 10. Open points

- **No runtime switching of the think engine:** a process cannot change its think engine. If that ever changes, it is a version bump with a migration story.
- **Removed registry entries:** what happens if a persisted process has `thinkEngine=x`, but `x` is no longer in the registry? Default: the process goes to `stale`, no fallback algorithm.
- **Session-end policy for processes:** are processes set to `stopped` on session close or deleted along with it? Specify details per policy (timeout cleanup, user close, admin force) when cleanup is built.
- **Moving processes (v2):** moving a think process to another session, including an autonomous session for remotely controlling a thought process without a local client. Not today, the architecture does not block it.
- **Finer fingerprint invalidation:** per-file hash or git HEAD as an additional fingerprint component. v2, if it turns out that `machineId + workingDir` is not enough.
