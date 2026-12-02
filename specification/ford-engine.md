# Vancetope — Ford Think Engine

> **Ford** is the full-fledged single-LLM engine — the field researcher of the Guide. Quick answer, no frills, knows where his towel is: it receives a user message, calls an LLM (with tools, memory access, RAG/knowledge graph), writes the answer into the chat. **No workflow properties** — no orchestrating sub-processes, no task tree, no phase gates. The default worker for all orchestrator engines (Arthur/Marvin/Vogon/Zaphod) and at the same time directly usable when no workflow is needed.
> See also: [arthur-engine](arthur-engine.md) (framework API that Ford implements), [think-engines](think-engines.md) (registry, lifecycle)

---

## 1. Purpose

Ford is the **single-LLM engine** in the Vancetope engine set: one turn = one LLM call (with tool loop), no control across several phases or sub-processes. It thereby covers two roles:

- **Generalist worker** for the orchestrator engines. Arthur, Marvin, Vogon and Zaphod spawn Ford recipes (`analyze`, `quick-lookup`, `web-research`, `code-read`, `marvin-worker`, …) for the operative individual tasks arising in the respective workflow.
- **Direct top-level chat** for sessions that need no workflow — short research, quick answers, tool-driven lookups. In these cases Ford is the session engine and no orchestrator sits in between.

Historically Ford was in addition the **walking skeleton** for the think-engine framework: registry discovery, auto-start on session create, pending queue, lane turn, `ThinkEngineContext`, LLM call, `ChatApi`, WebSocket streaming, suspend/resume — everything was first validated end to end with Ford. This function remains as a side effect, but is no longer the primary reason for existing.

---

## 2. What Ford deliberately cannot do

Ford has **no workflow properties**. What a turn does not contain:

- **No orchestration.** Ford controls no foreign processes and runs no workflow. A single sub-worker for a partial task is allowed via `process_spawn` (part of the engine baseline) — but coordinating several workers is Arthur's job (or one of the other orchestrators), which in turn spawn Ford.
- **No task tree.** No `Node` persistence, no planning, no sub-tasks. Marvin does that.
- **No phases / gates / checkpoints.** No deterministic multi-step flow. Vogon does that.
- **No multi-head consultation.** No parallel personas on the same question. Zaphod does that.
- **No foreground/background logic at session level.** If Ford is top-level, it is the only process of the session.

> Memory access (RAG, knowledge graph, project documents) and tools are **allowed** and configured via recipe — Ford is no longer a "dumb" LLM wrapper. What distinguishes it from Arthur is the absence of orchestration and persistent task structure, not the ability to consult external data.

---

## 3. What Ford can do

A lane turn does exactly this:

1. `drainPending()` → the collected inbox becomes **one** turn. `UserChatInput` lands in the chat history; `ProcessEvent`, `ToolResult` and `ExternalCommand` are turn-local and go into the prompt as `<process-event>`/`<tool-result>`/`<external-command>` XML (a sub-worker spawned by Ford reports back this way).
2. START guards (Shooty), skill triggers, active skills.
3. System prompt from the recipe (Pebble, document cascade) plus memory block, tool hints, skill section, compaction summaries, date/client env/scratchpad, then the active chat history.
4. Memory compaction if the prompt threatens to fill the context window — afterwards prompt rebuild.
5. **Tool loop** (§4a) with streaming: text chunks live to the client via `CHAT_MESSAGE_STREAM_CHUNK`.
6. After the loop: persist the assistant message, flush history tags, reply via `emitReply` to the parent inbox and session clients.
7. Exit status by role (§4).

Only user input and the final reply are persisted. Tool calls and results live only within the turn — they control **this** turn, not the next.

---

## 4. Lifecycle behavior in detail

| Method | Behavior |
|---------|-----------|
| `start(process, ctx)` | No greeting (a worker spawned with `steerContent` drains its task immediately). Status → `idle`. No LLM call. |
| `resume(process, ctx)` | Status → `idle`; the queue wakes the next turn. |
| `suspend(process, ctx)` | No cleanup work. Status → `suspended`. |
| `steer` / `runTurn` | Core routine (§3). `runTurn` drains in a loop; before every drain `haltRequested` is checked (pause contract: the inbox stays in the queue for the resume). After a turn that has closed or parked the process (worker safety stop, ESC/`/pause`, CLOSED/PAUSED/SUSPENDED), the loop ends — mid-turn messages fire no further turn on a dead process. |
| `stop(process, ctx)` | Closes the process (`stopped`). |

Ford **never** reaches `done` (just like Arthur). Ford has **two modes**, derived from the role — there is no mode flag:

| Turn end | **Worker** (parent present) | **Chat** (primary, no parent) |
|---|---|---|
| Natural stop (answer) | Reply → `idle` (the parent can steer again) | Reply → `idle` (ready for the next message) |
| Safety stop (§4a) | Reply "⚠️ TASK FAILED — …" with reason + partial work → **terminal `incomplete`** (FAILED ProcessEvent to the parent) | Reply "⚠️ I stopped this turn because …" with reason + partial work → `blocked`; "continue" resumes |
| ESC / `/pause` | no reply; halt flag → `paused`, status flip → stays as set | same |

**`blocked` means "obstacle", not "done".** An answer leaves Ford `idle` in both modes (like Frankie); `blocked` exists only on the chat safety stop. Orchestrators read `blocked` as a question: Magrathea maps `RUNNING → BLOCKED` to `needs_input` (→ `gate_task`), `RUNNING → IDLE` to `success` — a Ford `agent_task` (spawned without a parent) thus delivers `success` for an answer and `needs_input` only for a stuck agent. (Until 2026-10 a primary Ford also parked `blocked` after an answer, every Magrathea Ford step ended as `needs_input` that way.)

Why the worker **closes** instead of parking resumably: a `blocked` worker is, for the orchestrators, a questioning worker — Arthur automatically forwards the next user message to it (`activeDelegationWorkerId`), synchronous drivers (Marvin `CALL_RECIPE`, Zaphod heads, `process_spawn wait=true`) read the stop text as the result, and the delegation watchdog cleans it up as `stopped` after inactivity. A worker that does not manage its task therefore reports that unambiguously and ends; continuing means: a fresh worker with narrower scope. In chat mode the user themselves is there — there continuing is the right exit.

Ford is `asyncSteer = false` — the default. `process_steer` blocks the calling lane until Ford's turn is finished and returns the reply as `newMessages`. Exactly what Arthur and other orchestrators expect. Terminal contract details: [structured-engine-output §3](structured-engine-output.md).

### 4a. Tool loop and safety nets

The turn ends by **natural stop**: as long as the model emits tool calls, they are executed and the loop iterates; the first assistant message **without** a tool call **is** the reply. There is no mandatory terminal tool and **no routine round limit** — a long, healthy task runs until its natural stop.

Every round first checks the **interrupt** (status SUSPENDED/PAUSED/CLOSED or halt flag) — before the next LLM call, i.e. promptly. The safety nets measure **getting stuck, not volume**; the time net is the generous last resort:

| Net | Trigger | Configuration |
|---|---|---|
| Idle-stuck | the same tool batch (name + arguments) N times in a row. Pure status polls (`exec_status`, `client_exec_status`, `exec_status`) are exempt and throttled instead (growing pause between polls, ESC-capable) | `vance.engine-loop.idle-stuck-threshold` (default 5, `0` = off); `vance.engine-loop.poll-throttle-step-ms` / `poll-throttle-max-ms` |
| Empty answer | neither text nor tool call — no clean stop, but a collapse; without a net the turn ended without a reply and an asynchronous parent waited forever | — |
| LLM error | stream error / retry budget exhausted — even without text so far there is a stop text (formerly: exception) | — |
| Wallclock | per **turn** (not per process lifetime) | `vance.engine-loop.max-wallclock-minutes` (default 60), per recipe `params.maxWallclockMinutes` |
| Round limit | **opt-in**: only recipes with a deliberately hard limit | `params.maxIterations` (missing/`0` = off); set by `quick-lookup` (3), `council-member` (15), `feeds-digest` (8), Benjy doer (`maxToolCalls`) |

Every safety stop carries the **best free text** of the rounds out as partial work and always has a non-empty stop text — the reply is often the only signal for the parent (with working-WS parents the FAILED event is suppressed).

The nets are a shared component (`thinkengine/loop`: `ToolLoopSafetyNet`, `LoopLimits`, `SafetyStop`, properties `vance.engine-loop.*`), which is also used by the Ford-adapted Wowbagger agent (pool status polls `wowbagger_status` additionally exempt, same exits as Ford) and by the session identities via `AbstractEngineSessionLoop` (Hactar/Vogon/Marvin) — there a safety stop parks the identity in **both** forms resumably `blocked`, because the machine (run, phases, tree) owns the lifecycle, not the agent turn. Frankie has its own, similar nets (`vance.frankie.*`); Nutrimat deliberately stays independent.

Optionally (`params.validation: true`) Ford corrects a suspiciously terse natural stop after large tool results up to twice (data-relay gap) before it is accepted.

---

## 5. Today's role in the architecture

Ford has two productive forms of use:

**As a worker for orchestrator engines:**

- **Arthur** → spawns Ford recipes (`analyze`, `quick-lookup`, `web-research`, `code-read`) for operative user requests.
- **Marvin** → spawns `marvin-worker` (engine: ford, with JSON output schema in the system prompt) for every WORKER node in the tree.
- **Vogon** → spawns phase-specific Ford recipes (one per phase).
- **Zaphod** → spawns Ford recipes per head (with per-head persona append).

**As a top-level engine without workflow:** sessions in which no orchestrator, no task tree and no phases are needed — typical for quick research, tool-driven lookups and simple chat tasks with memory/RAG context.

Ford itself knows none of these constellations — it simply does "one question → one answer" with a tool loop and optional memory context. Which tools are allowed, which system prompt, which persona, which memory sources — all recipe matters.

**Tool surface.** Ford shares the worker core with Frankie (`WorkerEngineTools.CORE` — the manifest) and takes the worker pool along per turn: every tool with label `worker` is reachable deferred ([server-tools.md §15](server-tools.md)). The recipes `ford` and `default` set `params.toolPool: all`: then every tool is reachable deferred, destructive operations excepted (§15.3). The deferred tools stand by name in the prompt; a tool activated via `tool_description` is callable in the next round. Recipes pull tools into the manifest via `allowedToolsAdd` or remove them via `allowedToolsRemove`; `params.toolPool: false` deliberately keeps a worker lean (Zaphod heads and Magrathea `agent_task` set it, because they remove delegation).

---

## 6. What Ford validates as a test

When Ford runs in a real CLI session, the following paths are proven functional:

- [x] `ThinkEngineRegistry` finds beans, indexed by `name()`.
- [x] `SessionService.create(type=INTERACTIVE)` creates session + process atomically.
- [x] The CLI connects via WebSocket, handshake including client fingerprint.
- [x] The `process-steer` command lands atomically in `ThinkProcessDocument.pendingMessages`.
- [x] The lane scheduler starts the turn → status `running` → engine steer → status `ready`.
- [x] `ThinkEngineContext` is built fresh per turn, all sub-APIs reachable.
- [x] The `AiChat` provider delivers a functioning client (settings cascade, trace logging).
- [x] `ChatMessageService` writes/reads in MongoDB in order.
- [x] `ClientEventPublisher.publish(CHAT_MESSAGE_STREAM_CHUNK)` lands live at the client.
- [x] Client disconnect → session/process `suspended`. Reconnect → resume.

The tool loop itself is doubly secured:

- `FordLoopTest` (vance-brain, unit, scripted streaming model) — every safety net in both modes, status poll exception, halt at the drain head, drain abort after close; plus a 60-round turn without a cap.
- `FordLoopLlmTest` (qa/ai-test, `@Tag("llm")`, real provider) — a chat turn with a tool round ends by natural stop → `idle`; opt-in `maxIterations: 1` forces the safety stop: in chat resumably `blocked` with stop text, as an Arthur worker "⚠️ TASK FAILED" + `closed`/`incomplete`.

This is the **foundation plate**. On it stand Arthur (tools + orchestration), Marvin (tree runner), Vogon (strategy), Zaphod (multi-head).

---

## 7. Transition to Arthur (historical)

As long as Arthur was not finished, **Ford was the default** for interactive sessions. With Arthur production-ready this default was switched — Arthur takes over sessions that need orchestration. Ford however remains available both as a worker engine in the pool **and** as a top-level engine for sessions without workflow claims (see §5).

---

## 8. Open points

- **Memory compaction.** A first implementation exists (`MemoryCompactionService` triggers via token estimate, once per turn before the loop — not mid-loop like Frankie). Validation of the path still belongs in the test plan.
- **Validator loop.** Today pattern-based (data-relay gap). A structured JSON output validator like Marvin's `marvin-worker` is recipe-specific, not an engine concept.
- **Error marker on the reply.** Synchronous drivers (Marvin `CALL_RECIPE`, Zaphod heads, `process_spawn wait=true`) today recognize a safety stop only by the text or by the process status, not by a structured flag.
