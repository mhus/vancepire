# Vancetope — Frankie Think Engine

> **Frankie** is the **generic Pi-style executor engine**. It
> works off a task in several turns — LLM call → tool calls →
> next turn — until one of four stop conditions fires. Frankie
> knows **no `maxIterations` cap**: it is endless by design. Stop
> comes from *natural conversation*, *explicit tool terminate*,
> *external interrupt* or *safety net*.
>
> Frankie is the Vancetope adaptation of the Pi coding agent loop pattern
> (see `instructions/pi-analyse.md`). Where Arthur is **hub/host**
> and Marvin builds a **dynamic task tree**, Frankie is
> the **focused leaf worker**: drainPending → LLM → tools →
> repeat, until done.
>
> See also: [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [marvin-engine](marvin-engine.md) | [recipes](recipes.md) | [shooty](shooty.md) (sits at Frankie's two stop paths)

---

## 1. Role and classification

| Engine | Character | Stop |
|---|---|---|
| `arthur` | Reactive session chat hub | never DONE — only STOPPED/SUSPENDED |
| `ford` | Single-purpose worker, one question → one answer | DONE per turn |
| `marvin` | Plan tree with 5-phase nodes | DONE when the root WORKER completes |
| **`frankie`** | **Multi-turn worker, terminate-driven** | **natural / `_terminate` / external / safety net** |

**Use cases:**

- **Coding worker** (`coding` recipe) — read/edit files, run tests,
  check build output. The actual validator of the
  engine.
- **Service recipes** (later) — `frankie-repair` (MCP reconnect /
  token refresh), `frankie-fook-upstream` (GitHub ticket worker),
  more when the need becomes concrete.

What Frankie is **not**:

- No hub (that is Arthur)
- No plan tree (that is Marvin)
- No state machine runner (that is Vogon/Slartibartfast)
- No single shot with schema validation (that is Jeltz/Ford)

## 2. Two operating modes

Frankie runs either as a **worker** under a parent (classic,
spawned via `process_spawn`) or as **session primary** (directly
at the chat endpoint of a session — bootstrap with
`engine=frankie, recipe=<name>, parentProcessId=null`).

```
isWorker = process.getParentProcessId() != null
```

The loop is identical — the only behavioral difference lies
in the tool terminate branch (§4.2). Service wiring, stream behavior,
prompt assembly: identical.

## 3. Data model

Frankie lives **entirely** in the `ThinkProcessDocument`. No
external state, no collection footprint of its own.

| Field | Source | Meaning |
|---|---|---|
| `process.engineParams.workTarget` | Recipe default or `work_target_set` tool | Where generic `file_*` / `exec_*` tools dispatch to — see [work-target-and-tool-rename](../planning/archive/work-target-and-tool-rename.md) |
| `chatMessageService.activeHistory(...)` | Standard | Conversation history, persistent |
| `engineMessageService.drainInbox(processId)` | Standard | Inbox: USER_CHAT_INPUT, PROCESS_EVENT, TOOL_RESULT, EXTERNAL_COMMAND |

Frankie uses **no** MongoDB collections of its own. Everything via
existing shared services.

## 4. Stop paths

Frankie has **four hard-coded stop paths**. There is **no
recipe field for stop configuration** — no `maxIterations`, no
`stopConditions`. Stop comes from the loop itself.

### 4.1 Natural stop

The LLM answers without tool calls → persist the final answer, status
**`IDLE`** (context stays alive, follow-up input wakes the loop
without state loss). Worker and session primary mode identical.

### 4.2 Tool-driven terminate

A tool result contains the key `_terminate: true` (constant
`FrankieTermination.RESULT_TERMINATE_KEY`). If at least one tool
in the batch terminates: loop exit after this batch.

Behavior **mode-dependent**:

| Mode | Action |
|---|---|
| **Worker** (`parent ≠ null`) | `CloseReason.DONE` — process closes, the parent's delegation pointer is released, DONE event with last assistant reply via `ParentNotificationListener.enrichWithLastReply` |
| **Session primary** (`parent = null`) | Status `IDLE` — task done, session stays open for the next task |

Tool conventions per recipe. The convention belongs to the **tool** (it sets `_terminate` in its result), not the engine — Frankie only checks the key. Accordingly not every recipe has such a tool:

- **trillian-worker-void** / **trillian-worker-adam** — `trillian_done(summary=...)`, optionally with `data` for a structured payload. The second named exit is `trillian_ask(question=...)`, which leaves the worker parked instead of ending it.
- **coding** — **none**. The coding worker ends by natural stop with a text answer (what was changed, which files were affected).
- **frankie-repair** / **frankie-fook-upstream** (both planned, recipe and tool do not exist) — would bring `repair_complete(component=..., status=...)` or `ticket_handed_off(ticketId=..., action=...)`.

> `task_complete` / `task_failed` / `task_needs_input` are the report-back tools of the **`trillian-user`** engine (`taskId` + `result`), not Frankie's. The engine manuals had listed them until 2026-08-11 as a Frankie convention and additionally named `summary` instead of `result` — both wrong, since corrected.

### 4.3 External interrupt

The process status is set from outside to `SUSPENDED` or `CLOSED`
(via [process control tools](#62-control-tools), UI stop button,
session suspend cascade, lane kill). Frankie re-reads the status from Mongo at the
start of **every** loop iteration (`thinkProcessService.
findById(id).getStatus()`) and exits gracefully between turns.

No thread interrupt, no cancellation token. The status read is
an indexed `_id` lookup (<1 ms), negligible against LLM latency.

### 4.4 Safety nets

Both set status `BLOCKED` (no auto-close):

**Wall-clock timeout** (`vance.frankie.maxWallclockMinutes`, default 60,
overridable per recipe via `params.maxWallclockMinutes`): per
loop iteration it is checked against a deadline that is set anew **per turn**
— `runTurn` start plus budget, **not** from
`process.createdAt`. That is essential: a worker that waits for an
answer and is addressed again hours later would otherwise
run into the safety net with the first iteration, merely because its process
is old. What is measured is the time it *works*, not the time it
exists.

The recipe override exists because one number does not fit both cases:
a coding worker on a refactoring needs the hour, a
worker that is to list documents hangs if it
takes ten minutes. `0` is valid and means "exceeded immediately"; a negative
or non-numeric value is a typo and falls back with WARN to
the property, instead of disabling the safety net.

**Idle-stuck detection** (`vance.frankie.idleStuckThreshold`, default 5):
a sliding window of the last N tool call batch hashes (tool name +
JSON hash of the args). If all N hashes are identical → the loop is spinning
on the wrong track, BLOCKED with a diagnosis hint.

### 4.5 Empty LLM response

Special case: the LLM answers **neither text nor tool calls** (typically
provider collapse with too large a tool pool or a model bug). The loop
would otherwise interpret "natural stop with 0 chars" — silent drop,
the user sees nothing.

Instead: persist a visible error message
(`FrankieEngine.MODEL_COLLAPSE_MESSAGE`) as an assistant reply, status
`BLOCKED`. Thus the worker is visible in the inbox and not IDLE-silent.

## 5. Loop sketch

```java
public void runTurn(ThinkProcessDocument process, ThinkEngineContext ctx) {
    long deadlineMs = process.startedAt + maxWallclockMillis;
    boolean isWorker = process.getParentProcessId() != null;
    ThinkProcessStatus exitStatus = IDLE;
    Deque<String> recentToolHashes = new ArrayDeque<>();

    // Empty inbox → no turn, status unchanged. Every inbox append
    // schedules a lane turn of its own, the first drains everything; the
    // trailing wakes must not call an LLM (otherwise the model answers
    // its own last reply). Same contract as Ford.
    List<SteerMessage> drained = ctx.drainPending();
    if (drained.isEmpty()) return;

    updateStatus(process.getId(), RUNNING);
    try {
        List<SteerMessage> extras = persistUserInputAndCollectExtras(...);
        EngineChatBundle bundle = engineChatFactory.forProcess(process, ctx, NAME);
        List<ToolSpec> toolSpecs = ctx.tools().primaryAsLc4j();
        List<ChatMessage> messages = buildPromptMessages(...);

        while (true) {
            // External interrupt (§4.3)
            ThinkProcessStatus current = thinkProcessService.readStatus(process.getId());
            if (current == SUSPENDED || current == CLOSED) {
                exitStatus = null;  // already set externally
                return;
            }
            // Wallclock safety net (§4.4)
            if (System.currentTimeMillis() > deadlineMs) {
                exitStatus = BLOCKED;
                return;
            }

            AiMessage reply = streamOneIteration(bundle, messages, ctx, ...);

            // Natural stop (§4.1) — plus empty-response sub-branch (§4.5)
            if (!reply.hasToolExecutionRequests()) {
                String text = reply.text() == null ? "" : reply.text();
                if (text.isBlank()) {
                    persistAssistantReply(process, MODEL_COLLAPSE_MESSAGE, ...);
                    exitStatus = BLOCKED;
                } else {
                    persistAssistantReply(process, text, ...);
                    exitStatus = IDLE;
                }
                return;
            }

            // Idle-stuck safety net (§4.4)
            String batchHash = hashToolCalls(reply.toolExecutionRequests());
            if (isIdleStuck(recentToolHashes, batchHash)) {
                exitStatus = BLOCKED;
                return;
            }

            messages.add(reply);
            boolean terminate = executeToolBatch(reply.toolExecutionRequests(), ...);

            // Tool-driven terminate (§4.2)
            if (terminate) {
                if (isWorker) {
                    thinkProcessService.closeProcess(process.getId(), CloseReason.DONE);
                    exitStatus = null;
                } else {
                    exitStatus = IDLE;
                }
                return;
            }
            // Loop continues: next iter's LLM call sees the tool results.
        }
    } finally {
        if (exitStatus != null) updateStatus(process.getId(), exitStatus);
    }
}
```

Total productive size: ~150 lines of loop + ~300 lines of helpers
(prompt assembly, tool dispatch, stream handling). Small and
auditable.

## 6. Service and tool wiring

### 6.1 Mandatory reuse

Frankie shares with Arthur (and all LLM-driven engines) the
following services — drift-free:

| Service | What for |
|---|---|
| `EngineMessageService` | Inbox drain + markDrained |
| `CompactionTriggerService` + `MemoryCompactionService` | 3-tier compaction (planned for Frankie, not yet active) |
| `EngineChatFactory` | Prompt render + model bind + tool allowed set |
| `ToolPermissionService` | Recipe check per tool call |
| `ToolResultStorage` | Output truncation (32 KB threshold) |
| `ResilientStreamingChatModel` | LLM stream with retry / idle timeout |
| `LlmCallTracker` / `LlmTraceRecorder` | Token usage + trace persist (automatically via EngineChatFactory) |
| `MetricService` | Counter / timer / distribution |

### 6.2 Control tools

Frankie is steered from outside via the existing `vance-brain/.../tools/process/` tool family:

| Tool | Effect on Frankie |
|---|---|
| `ProcessStopTool` | `status = STOPPED` → exit at the next iter |
| `ProcessPauseTool` | `status = SUSPENDED` → graceful pause |
| `ProcessResumeTool` | `status = RUNNING` → the loop resumes work |
| `ProcessSteerTool` | Steer message into the inbox |

Trigger sources:
- User chat says "stop" → parent engine (Arthur) calls `ProcessStopTool`
- Arthur decides autonomously (worker obsolete, plan changed) → calls `ProcessStopTool`/`ProcessPauseTool`
- UI stop button (existing REST/WS path)
- Session suspend cascade (session pauses → all children inherit)
- Lane kill (operator)

### 6.3 Tool surface: core + worker pool

Frankie is a worker like Ford and shares its surface
([server-tools.md §15](server-tools.md)):

- **Core (`allowedTools()`)** = `WorkerEngineTools.CORE` (discovery,
  `process_spawn`/`process_status`, `vance_notify`, basics, scratchpad,
  document read side, research/web/memory, `setting_get`, the
  work target layer) **plus** the plan tools `todo_create`/`todo_update`/
  `todo_remove` (§9). That is the manifest.
- **Pool (`toolPoolLabels()` = `{worker}`)** — every tool that is
  released for workers is added per turn **deferred**: document writing,
  kinds and apps, scripting (`execute_javascript`,
  `script_run_*`, `python_*`/`node_*`), media, inbox, process control …
  Reachable via the discovery block, schema on demand; an activated tool
  stands in the manifest in the next round of the same turn.

Recipes continue to cut via `allowedToolsAdd` (pull into the manifest),
`allowedToolsDefer` and `allowedToolsRemove` (also by label). The effective
allow set at spawn stays `(core ∪ recipe.add) ∖ recipe.remove`
(`RecipeResolver.computeAllowed`); the pool lies above it per turn and is
not frozen — a newly released tool also reaches running
processes. `params.toolPool: false` switches it off; `all` — as in the bundled
`frankie` recipe — opens it for every tool except the destructive
operations ([server-tools.md §15.3](server-tools.md)).

Until 2026-10 the allowlist was the whole surface: Frankie had 12 baseline
tools, the `coding` recipe added files/exec/docs, everything else
did not exist — `execute_javascript` and `setting_get` were missing, and a
coding worker got around that by decrypting HIDDEN settings from Mongo itself.

## 7. Prompt assembly

Frankie uses the standard prompt pipeline pattern:

1. **Engine default prompt** — `_vance/prompts/frankie-prompt.md`
   via document cascade. Describes both modes (worker /
   session primary) neutrally, loop discipline, anti-patterns.
2. **Recipe overlay** — `params.promptPrefix` from the recipe is
   rendered by `SystemPromptComposer` over the engine default
   (Pebble template).
3. **Profile append** — `profiles.<profile>.params.promptPrefixAppend`
4. **Chat history** — `chatMessageService.activeHistory(...)`
5. **Inbox extras** — non-UCI messages (ProcessEvent, ToolResult,
   ExternalCommand) as `<process-event>` / `<tool-result>` /
   `<external-command>` XML user messages

The last-resort fallback (`FrankieEngine.ENGINE_FALLBACK_PROMPT`) is
exactly one line long — prevents a misconfigured spawn
from producing an unprompted LLM.

### 7.1 Manual pool

Frankie has a manual pool of its own:

```
_vance/frankie/manuals/
  frankie-loop.md          # engine-intrinsic
  frankie-task-complete.md # engine-intrinsic
  frankie-spawn.md         # engine-intrinsic
  coding-*.md               # coding-recipe-specific
  repair-*.md               # (planned)
  fook-upstream-*.md        # (planned)
```

Recipes reference via `params.manualPaths`:

```yaml
manualPaths:
  - frankie/manuals/   # engine-intrinsic first
  - manuals/            # global Vancetope as fallback
```

Recipe prefix obligation: recipe-specific manuals carry the
recipe name as a prefix (`coding-bug-fix.md` etc.) — so that on
lazy load via `manual_read('coding-bug-fix')` it is immediately clear to
which recipe the manual belongs.

### 7.2 Skills

Frankie supports the engine-agnostic skill system from
`specification/skills.md`. Skills are YAML bundles in the kit
(prompt fragment + tool list + optional scripts) and are activated
in two ways:

**Layer 1 — recipe pin (`defaultActiveSkills`)**

```yaml
# e.g. recipes.yaml or project recipe override
coding:
  engine: frankie
  defaultActiveSkills:
    - coding-style
    - project-glossary
```

`RecipeLoader` validates the names against the skill allowlist;
`ThinkProcessService.seedActiveSkills` pins them at spawn into
`ThinkProcessDocument.activeSkills`. Use this for skills that
thematically belong to the recipe and should always be there
(project style guide, domain glossary).

**Layer 2 — manually at runtime**

Foot CLI (`/skill add <name>`, `/skill clear`, `/skill list`) and
web UI attach via `ProcessSkillCommand` entries to `process.activeSkills`
or remove entries. Engine-agnostic — Frankie workers
behave identically here to Ford processes.

**How the skill activation flows into the turn:**

1. `runTurn` resolves `process.activeSkills` via `SkillResolver`
   through the user → project → tenant → bundled cascade.
2. `SkillPromptComposer.mergedTools(skills)` is merged onto the per-turn
   `ContextToolsApi` via `withAdditional(...)` — the
   persisted `allowedToolsOverride` stays unchanged.
3. `SkillPromptComposer.compose(skills, pebbleContext)` renders
   a skill system block that is attached **after** the engine default prompt +
   recipe overlay as an additional `SystemMessage`.
4. In the `finally` block: `dropOneShotSkills(process)` removes
   `oneShot` skills after the turn (analogous to Ford).

**No auto-trigger.** Unlike Ford / Arthur, Frankie calls
**no** `SkillTriggerMatcher`. Rationale: Frankie is
endless by design and per turn often drains tool-induced
inboxes (`EXEC_FINISHED`, child events) without new user input — per-turn triggers
would be spam. If a skill is to dock on automatically without an explicit recipe pin and without
`/skill add`, layer 3 (spawn-time
and ProcessEvent trigger) is the later extension point; it is deliberately
not built in v1.

## 8. Lifecycle / status transitions

```
INIT → RUNNING → IDLE (await steer / user)
              ↘ BLOCKED (safety net / collapse)
              ↘ SUSPENDED (external)
              ↘ CLOSED (worker tool terminate)

SUSPENDED → RUNNING (resume)
```

No mode transitions (no EXPLORING/PLANNING/EXECUTING — that is
the full plan mode concept from [plan-mode.md](plan-mode.md),
which only hub engines like Arthur and Eddie carry). Frankie uses the
**reduced plan tracking variant** from §9 — a todo list without
a mode machine. Status values come from the shared
`ThinkProcessStatus` enum.

## 9. Plan tracking (reduced plan mode variant)

For large tasks (multi-file refactor, architectural
intervention, longer coding stretches) Frankie gets **todo list tracking** — a visible
structure for the user, self-anchor for the LLM against plan drift.

**Deliberately not the full plan mode mechanics from [plan-mode.md](plan-mode.md):**

- No modes (no EXPLORING/PLANNING/EXECUTING)
- No action schema (Frankie is `implements ThinkEngine`, no
  `StructuredActionEngine` — see §5)
- No user approval step (the parent has authorized the worker,
  a second approval would be duplication)
- No read-only tool filter

Taken over from plan mode: the same **`ThinkProcessDocument.todos`**
persistence, the same **`todos-updated` WS notifications**, the same
**TodoItem granularity** (3-8 entries, logical phases, see
[plan-mode.md §4](plan-mode.md#4-todolist-konvention)).

### 9.1 Three tools (CRUD)

All three engine-intrinsic, in `ENGINE_DEFAULT_TOOLS` (§6.3).
The LLM schema stays compact — no ID has to be invented by the LLM,
no hard-rule explanations in the prompt.

| Tool | Schema | Effect |
|---|---|---|
| `todo_create` | `{ items: [{ content, activeForm? }] }` | Append. **IDs are server-assigned** (sequential, `max(existing numeric IDs) + 1`, start at 1, **never reused** — deleted IDs leave gaps). Status always `PENDING`. An item without `content` is silently discarded. Return: `{ ok, created: [{id, content, activeForm?}, ...] }`. |
| `todo_update` | `{ items: [{ id, status?, content?, activeForm? }] }` | Per-item partial mutate. `id` mandatory. Passed fields overwrite, omitted ones stay. Unknown IDs silently skipped. **Auto-clear**: if after the update all persisted items are `COMPLETED`, the list is cleared completely. Return: `{ ok, applied, changed, cleared }`. |
| `todo_remove` | `{ ids: ["3", "5"] }` | Delete per ID. Unknown IDs silently skipped. Return: `{ ok, removed }`. |

All three mutating (label `write`). All three delegate to three
new service methods on `ThinkProcessService` — `addTodos`,
`updateTodos(List<TodoPatch>)`, `removeTodos` — each with
optimistic-locking retry analogous to the existing
`updateTodoStatuses`. The latter stays in use for Arthur/Eddie plan mode;
the new methods are Frankie-specific.

`PlanModeEventEmitter.emitTodosUpdated` is fired after every successful
mutation. `emitPlanProposed` is fired **only** on the very first
`todo_create` of an empty list (banner hint for the UI).

### 9.2 Per-turn prompt block

`FrankieEngine.buildTodoListBlock` **always** renders something — either
an empty-state hint or the current list:

**Empty list:**
```
No active plan. Use `todo_create({"items":[{"content":"..."}, ...]})` to start one when the task needs structure.
```

**List with items** — **only non-`COMPLETED` ones are rendered**, IDs
visible:

```
## Plan

[~] (id=2) Adding streaming variant
[ ] (id=3) Migrate callers in vance-shared
[ ] (id=4) Run mvn -pl vance-shared test

Use `todo_update` to mark progress, `todo_create` to add steps, `todo_remove` to drop them.
```

Status markers: `[ ]` PENDING, `[~]` IN_PROGRESS. `COMPLETED` is
invisible — the plan **shrinks** in the prompt with every step,
exactly the point of the reduced variant. As soon as all items
are `COMPLETED`, the auto-clear in §9.1 takes over and the block
falls back into the empty state.

No hard-rule explanations in the block, no extensive
tool examples — all detail lives in the manual `frankie-plan`
(§9.3).

### 9.3 Trigger convention and manual

Recipe-specific in the `promptPrefix`. `coding` contains a
"plan first for large tasks" clause:

> For tasks that need more than 2-3 file edits or several logical phases:
> first `todo_create` with 3-8 steps, then work.
> Small tasks (one file, one fix) need no todo list.

A soft convention — no technical enforcement, no mode lock.

**Manual `frankie-plan`** (`_vance/frankie/manuals/frankie-plan.md`)
gives the LLM the details: when to plan / granularity / tool shapes /
auto-clear / delineation from Marvin and Arthur plan mode. Triggers
cover `plan`, `plan machen`, `todolist`, `todo_create`, `multi
step`, `große aufgabe` and synonyms, so that both
substring search (`manual_list`) and semantic search
(`how_do_i`) find it. The engine prompt hooks directly onto it:
"Before planning a non-trivial task, call
`manual_read('frankie-plan')`."

### 9.4 WS notifications

Reuse of the plan mode notification types from
plan-mode.md §8:

| Type | When |
|---|---|
| `todos-updated` (`TodosUpdatedNotification`) | After every `todo_create`, `todo_update`, `todo_remove`; additionally on auto-clear with an empty list |
| `plan-proposed` (`PlanProposedNotification`) | **Only** when `todo_create` is applied to an empty list (a hint to foot/web UI that a plan is now there) |

No new channel type. Foot and web UI renderers from plan mode
handle the notifications engine-agnostically.

### 9.5 What Frankie plan tracking does not do

- **No `plan-proposed → user approval` pipeline**. The plan is
  written and worked off immediately — no PLANNING state, no
  chat question "does the plan fit?". If the user aborts/steers,
  that happens via the normal control tools (§6.2).
- **No mode-aware tool filter**. All tools that are allowed in the recipe
  stay allowed in all phases — even if the plan is empty,
  even if it is full.
- **No `MODE:plan`/`MODE:execute` history tagging**. Frankie has
  no modes; the recompaction hook from plan-mode.md §15
  does not kick in for Frankie. Worker sessions compact via
  other mechanisms.
- **No `todo_read` tool**. The per-turn prompt block is the
  read path — a tool for it would burn tokens without
  information gain.
- **No LLM-supplied IDs**. On `todo_create` the LLM cannot set an
  ID; the server assigns. Thus there are no collisions,
  no LLM convention confusion, no stale reference bugs.

## 10. Configuration (`vance.frankie.*`)

```yaml
vance:
  frankie:
    maxWallclockMinutes: 60       # safety net §4.4
    idleStuckThreshold: 5         # safety net §4.4
```

Both tenant-setting-overridable via cascade. Recipe fields for
stop conditions do **not** exist — stop is hard-coded (see §4).

## 11. Recipes on Frankie

### 11.1 Default recipe (`frankie`)

`_vance/recipes/frankie.yaml` — a minimal fallback if a process
is spawned with `engine=frankie` without a more specific recipe. No
domain tools, only engine defaults.

### 11.2 First productive recipe (`coding`)

`_vance/recipes/coding.yaml` — Pi-style coding worker. Sets
`allowedToolsAdd` for foot client tools (`client_file_*`,
`client_exec_*`), its own `promptPrefix` with coding operating principles
and anti-patterns, own coding manuals. Detail in
[coding-recipe.md (planning)](../planning/archive/coding-recipe.md).

### 11.3 Planned service recipes

`frankie-repair` (MCP reconnect / token refresh, system-spawned),
`frankie-fook-upstream` (GitHub ticket worker). No engine code
needed — pure recipe + manuals + possibly service trigger wiring.

### 11.4 Derivations (engine forks)

A recipe changes prompt, model and tool classification — not the
consequence of an outcome, not the tool membership of an engine and
not how steer messages come into the prompt. Where exactly that has to be different,
Frankie is **derived**, instead of copied or bent via recipe. There are two
derivations:

| Engine | Class | What for | Spec |
|---|---|---|---|
| `trillian-worker` | `TrillianWorkerEngine` | Per-task worker of a Trillian that may ask and parks IDLE doing so (`trillian_ask`) | [trillian-engine](trillian-engine.md) §4.3 |
| `trillian-head` | `TrillianHeadEngine` | Conversation head of a MultiHead Trillian: answers in the thread, works with the hub documents, hands long runners to the loop | [trillian-engine](trillian-engine.md) §6f |

**The seams (contract).** Everything else — loop, stop paths (§4),
wall-clock net, guard, plan tracking — stays Frankie's and is not
overridden. Whoever changes Frankie checks the derivations too:

| Seam | Default (Frankie) | Overridden by |
|---|---|---|
| `onWorkerTerminate(process)` | closes CLOSED/DONE | `trillian-worker` (parks IDLE if a question is open) |
| `renderForLlm(SteerMessage)` | generic rendering | `trillian-head` (contributions with provenance, full task results) |
| `persistUserInputAndCollectExtras(...)` | only user input into the history, rest turn-local | `trillian-head` (everything into the history — a conversation lives across turns) |
| `defaultPromptPath()` / `engineFallbackPrompt()` | `frankie-prompt.md` (worker doctrine) | `trillian-head` (`trillian-head-prompt.md` — conversation doctrine; Frankie's "no chat partner" would be wrong, a `promptPrefix` cannot take it back) |
| `systemPromptAddendum(process)` | none | `trillian-head` (persona + nature text) |
| `onNaturalStop(process, finalText)` | nothing (the answer stands in the chat, where parent/user read) | `trillian-head` (posts the closing text into the thread — the counterpart reads only there) |
| `allowedTools()` / `toolPoolLabels()` / `roles()` | worker core, worker pool | `trillian-head` (conversation surface, no pool, role `trillian-task-requester`) |

The recipe param `promptDocument` continues to override the prompt path per
spawn — also for the derivations.

## 12. Reply channel and parent notification

Frankie emits its answers via standard mechanisms:

- **`ctx.emitReply(text, inResponseToAt, payload)`** — per natural stop.
  Push to the UI (`PROCESS_PROGRESS`/`REPLY`) always, parent inbox append
  only if a parent exists (worker mode).
- **`closeProcess(DONE)`** — per tool terminate in worker mode.
  `ParentNotificationListener` queues a DONE `ProcessEvent`,
  `enrichWithLastReply` attaches the last assistant message.

**Per-source collapse in Arthur**: with Frankie typically
two events thus land in Arthur's inbox (reply + DONE,
both from the same `sourceProcessId`). Arthur's
`resolveRelayEvent` tier 2 collapses per `sourceProcessId` into
a representative (BLOCKED > SUMMARY > DONE > FAILED > STOPPED),
so that Arthur can make a clean RELAY without an explicit `eventRef`. See
`arthur-engine.md` §RELAY resolution.

## 13. `producesUserFacingOutput()`

Frankie returns `true` (default). Its ASSISTANT messages are
natural-language answers — no technical plumbing as with
Hactar/Slart, which would have to be sent through the
`engine-output-translator`.

## 14. What Frankie cannot do

- **No full plan mode** with modes / approval / read-only
  filter — that stays Arthur/Eddie (see [plan-mode.md](plan-mode.md)).
  Frankie has only the reduced todo list variant (§9). Whoever wants to plan
  strategically (architecture decision, multi-aspect
  trade-off) spawns Marvin via `process_spawn(recipe='marvin')` and
  waits for the reply
- **No multi-phase state machine** — whoever needs phases uses
  Vogon / Slartibartfast
- **No schema output guarantee** — whoever needs structured output
  uses Jeltz
- **No user hub functionality** — whoever hosts user chat uses
  Arthur (or spawns Arthur as parent)
- **No auto-trigger for skills** — skills come in exclusively
  via recipe pin (`defaultActiveSkills`) or manually via
  `/skill add`. Trigger-based activation as in Ford is
  deliberately not implemented (see §7.2)

## 15. Tests

In `vance-brain/src/test/java/.../frankie/`:

- `FrankieEngineSkeletonTest` — metadata, lifecycle status writes,
  four stop paths (natural / tool-terminate worker+session /
  external-interrupt / wallclock / idle-stuck), empty response,
  `allowedTools()` baseline
- `tools/TodoCreateToolTest` — server-assigned IDs (sequential
  max+1), no `id` field on input, `plan-proposed` only on first
  insert into an empty list, malformed-input handling
- `tools/TodoUpdateToolTest` — per-item partial mutate (status /
  content / activeForm), unknown IDs silent skip, auto-clear when
  every item becomes COMPLETED
- `tools/TodoRemoveToolTest` — id-list removal, unknown IDs silent
  skip, `removed` counter return
- `FrankieTodoBlockTest` — prompt block renderer: empty list →
  empty-state hint; populated list → only non-COMPLETED items
  rendered; all-COMPLETED defensive fallback to empty-state

In `vance-brain/src/test/java/.../arthur/`:

- `ArthurEngineRelayCollapseTest` — per-source event collapse logic
  (see §11)

E2E tests per recipe in `qa/ai-test/` come with the respective
recipes — not in this engine spec.

## 16. Relation

- `instructions/pi-analyse.md` — Pi comparison notes
- `packages/agent/src/agent-loop.ts` — Pi loop reference
- `planning/archive/frankie-engine.md` — design notes before implementation
- `planning/archive/coding-recipe.md` — coding recipe design
- `planning/archive/agent-stop-conditions.md` — stop path catalog
- `planning/archive/work-target-and-tool-rename.md` — planned work-target /
  generic dispatch extension (separate chapter)
- `specification/think-engines.md` — engine framework contract
- `specification/arthur-engine.md` — comparison engine (hub)
- `specification/marvin-engine.md` — comparison engine (plan tree)
- `specification/recipes.md` — recipe system
- `specification/prompts-and-manuals.md` — prompt discipline
- `specification/skills.md` — skill system (user retrofitting of behavior)
