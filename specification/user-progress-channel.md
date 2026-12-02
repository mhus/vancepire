# Vancetope — User Progress Channel

> Live status for the user while engines work. **One** message class `PROCESS_PROGRESS` with three payload variants, separate from the authoritative chat stream. Ephemeral, not in the conversation history.
>
> Complement to: [client-protocol-extensibility](client-protocol-extensibility.md) | [websocket-protocol](websocket-protocol.md) | [arthur-engine](arthur-engine.md) | [eddie-engine](eddie-engine.md)

---

## 1. Why this exists

Today the user sees **nothing** during engine work:

- Tool calls (web search, file write, `process_spawn`) run as a black box — the user gets the result only after the lane turn ends.
- A sub-engine spawn (Eddie spawns Arthur) is invisible to the user until the `ProcessEvent(DONE)` runs back via `pendingMessages`. Eddie waits on the lane, the user waits on Eddie.
- Token consumption and LLM round trip count lie only in the TRACE log (`AiTraceLogger`), not with the user.
- Plan-driven engines (Marvin's task tree, Vogon's phase gates) track their progress internally — the user sees only the final summary.

The existing chat path (`CHAT_MESSAGE_STREAM_CHUNK` → `CHAT_MESSAGE_APPENDED`) is **authoritative**: what runs through it is part of the conversation history, goes back into the LLM context, is persisted. Status pings, tool-start markers and token counters have no place there — they would contaminate the context and make the chat unreadable.

Therefore: **a side channel of its own with a message class of its own, without context feedback, without persistence**.

**Terminology**: "feedback" describes the requirement ("the user needs feedback"). The solution to this requirement is called `progress` in the system — running progress channel, technically as well as semantically.

---

## 2. One message, three variants

| Variant | Frequency | Content | Who produces? |
|---|---|---|---|
| `metrics` | high (per LLM round trip) | numeric: tokens, LLM calls, wall clock | centrally in the AI layer |
| `plan` | low (on plan mutation) | structured: tree / phase snapshot | engine-own (Marvin, Vogon) |
| `status` | medium (tool boundaries, status asides) | free text + tag | tool layer + engine |

**One** `MessageType.PROCESS_PROGRESS`, one envelope with `source` and `kind`, three optional payload fields. The client distinguishes by the `kind` discriminator and renders accordingly (counter HUD vs. plan panel vs. toast stream).

Advantages over three separate message types:

- Routing/filtering in the client uniform (one subscribe point instead of three).
- The `source` block is defined exactly once and sent along everywhere.
- Later variants (e.g. `quota_warn`, `model_fallback`) are additive without a new top-level type.

---

## 3. Envelope

Every `PROCESS_PROGRESS` message **always** carries the source block. In a session the user often sees several processes in parallel (Eddie + spawned Arthur), and the client must be able to assign who produced the update.

```
ProcessProgressNotification {
  // === Source (mandatory) ===
  processId         String           // Mongo ObjectId — unique
  processName       String           // technical name (e.g. "security_audit")
  processTitle      String?          // display name (e.g. "Security Audit Q2")
  engine            String           // "arthur" | "eddie" | "marvin" | "vogon" | ...
  sessionId         String           // routing key for ClientEventPublisher
  parentProcessId   String?          // if sub-process — for hierarchy rendering

  // === Discriminator ===
  kind              ProgressKind     // METRICS | PLAN | STATUS

  // === Payload (exactly one set, depending on kind) ===
  metrics           MetricsPayload?
  plan              PlanPayload?
  status            StatusPayload?

  // === Telemetry ===
  emittedAt         Instant          // server timestamp
}

enum ProgressKind { METRICS, PLAN, STATUS }
```

`processName`/`processTitle`/`engine` are redundant to the `processId` lookup, but are **delivered along** so that the client can render without an additional REST call (also on late join, before it has the process list).

---

## 4. Variant `METRICS`

### Trigger

One push per LLM round trip, triggered in the AI layer (hook in / after `AiTraceLogger`). Values are maintained on the `ThinkProcessDocument` anyway (for later quota evaluation); `metrics` is only the push event on update.

### Payload

```
MetricsPayload {
  tokensInTotal     long             // cumulative since process start
  tokensOutTotal    long             // cumulative
  llmCallCount      int              // cumulative
  elapsedMs         long             // cumulative (wall-clock sum of the round trips)
  modelAlias        String?          // which model the last call used
  lastCallTokensIn  int?             // delta of the last call (for incremental UI)
  lastCallTokensOut int?
}
```

### Rendering (recommendation)

CLI / web shows a compact status indicator ("Iron Man HUD"): `arthur · 4 calls · 12k in / 3k out · 8.2s`. Updates replace the indicator, no scrolling.

---

An empty answer that the resilient layer repeats or passes to the fallback model is never seen by the engine, but costs tokens. `EngineChatFactory` reports it via the `DiscardedResponseSink` to `LlmCallTracker.record`, so it counts in totals and call counter (exactly once per discarded answer), as a call, but without duration (`LlmCallTracker.recordDiscarded`; a zero duration would distort the latency metric).

## 5. Variant `PLAN`

Optional and engine-specific. Engines without a plan (Arthur, Eddie) do not emit it.

### Which engines

- **Marvin** — task tree (PLAN, WORKER, USER_INPUT, AGGREGATE), pre-order DFS
- **Vogon** — phases with gates / checkpoints / loops / forks

### Payload

```
PlanPayload {
  rootNode          PlanNode
}

PlanNode {
  id                String           // engine-internal, stable
  kind              String           // engine-specific ("plan", "worker", "phase", "gate")
  title             String           // display
  status            String           // "pending" | "running" | "done" | "failed" | "blocked"
  children          List<PlanNode>?
  meta              Map<String, Object>?  // engine-specific (phase index, loop iteration, …)
}
```

### Frequency

Snapshot push on every plan mutation (node created, status change, node finished). **No diff protocol in v1** — the whole tree flies through. With Marvin and hundreds of nodes an optimization is possible later (patch format), not now.

### Persistence

The plan **itself** is persisted (Marvin's `taskTreeNodes` in Mongo, Vogon's phase status on the engine doc). The `PROCESS_PROGRESS` message is only the push that something changed — late joiners can reload the current state via REST.

---

## 6. Variant `STATUS`

### Payload

```
StatusPayload {
  tag               StatusTag        // see below
  text              String           // recommendation: ≤ 120 characters, no hard limit
  detail            String?          // optional, longer context (tooltip / click-to-expand)
  tool              String?          // only on TOOL_START/TOOL_END: the bare tool name
  teaser            String?          // call teaser at _START, outcome teaser at _END (see below)
  failed            Boolean?         // only on close pings: operation ended in error
  operationId       String?          // correlates _START ↔ _END / NODE_DONE / PHASE_DONE
  usage             UsageDelta?      // filled only on "done" tags (see §6a)
}
```

`tool` and `failed` stand in a **structured way next to** the prose in `text`, not instead of it. The reason is the client: `text` is an English sentence ("Calling tool: doc_read"), from which neither a compact localized line ("doc_read · 4s") nor a success/error statement can be derived without parsing the wording — and thereby making a prose string into a wire contract.
`teaser` is the **call teaser** at `TOOL_START` (subject of the action: "src/Main.java, 42 lines, 1234 chars"; for `file_write`/`file_edit` additionally a capped preview block of the written lines in patch notation) and the **outcome teaser** at `TOOL_END` ("Wrote 1234 chars"). It is produced server-side by `ToolTeasers` (`vance-toolpack`) — a central, name-keyed implementation that the foot terminal (`ClientToolPrettyRenderer`) and web UI share, so that terminal and browser do not diverge. Important: the teaser is **distilled, never raw** — it names the subject of the call (path, command, query) and caps everything; parameter values like file contents or secret values never cross the wire. Soft caps: first line ≤ 120 characters, overall ≤ 8 lines / 480 characters. `text` stays the prose fallback line for tools without a teaser; clients render the teaser as is (it is wire contract, but not a format to parse).

`failed` is deliberately three-valued: `null` means *not applicable* (open pings, single pings). If it were a primitive `false`, a client could not distinguish the absence of an error flag on the open ping from a successful completion. The cause stands human-readable in `detail`.

```

enum StatusTag {
  TOOL_START,        // "Calling tool: web_search"
  TOOL_END,          // "Tool web_search done (3 results)"
  SEARCH,            // "Searching for: 'iron man helmet specs'"
  FETCH,             // "Fetching: https://example.com/article"
  FILE_WRITE,        // "Writing file: /workspace/notes.md"
  FILE_READ,
  DELEGATING,        // "Spawning sub-process: arthur (security_audit)"
  WAITING,           // "Waiting for user input on inbox item #42"
  NODE_DONE,         // Marvin: task tree node finished (with usage)
  PHASE_DONE,        // Vogon: phase completed (with usage)
  SCRIPT_PROGRESS,   // explicit `vance.process.progress(...)` from the script (Hactar)
  INFO               // catch-all for engine-own status asides
}

UsageDelta {
  tokensIn          int              // delta of this operation
  tokensOut         int
  llmCalls          int              // 0 for purely local tools (no LLM involved)
  elapsedMs         long             // measured server-side — operation duration
  modelAlias        String?          // dominant model alias of the operation
  costMicros        long?            // 1/1_000_000 EUR, optional (from ai-models.yaml)
}
```

### Important

- **Not in the conversation history.** The text does NOT flow into `pendingMessages`, NOT into the LLM context at the next round trip. A pure side-channel push.
- **Ephemeral.** Whoever misses the moment does not see it. No Mongo persist, no reconnect replay. Past status is irrelevant — `status` is a real-time ping, no audit log.
- **Soft limit 120 characters.** A recommendation in the engine implementation; no server-side cut. A hard 140-character cut led to cryptic abbreviations, which we do not want.
- **`usage` is optional.** The server effort per operation is a subtraction on the process totals — no additional measurement. If the values are unknown or uninteresting (e.g. a pure filesystem tool), omit the field. The `metrics` variant stays the high-frequency push per LLM round trip; `status.usage` is the rarer "stage done" view.

### Tool reporting concretely

**Local tools** (executed in `vance-brain` — `web_search`, `process_spawn`, `process_steer`, etc.):

- A wrapper / listener on the tool executor (analogous to `ArthurEngine.invokeOne`) emits `status(TOOL_START)` before execution, `status(TOOL_END)` after. At `TOOL_END`, `usage` is computed from the token delta of the process total since the start (see §6a) — for tools with a nested LLM call (sub-engines, summarize, RAG) these are the real costs of this tool, for pure FS tools `tokensIn=tokensOut=llmCalls=0` with a filled `elapsedMs`.
- The tool implementation can additionally send engine-own pings (e.g. `web_search` pushes `status(SEARCH, query)` with the concrete query string, not only the tool name).
- The teaser is computed at the dispatch place (`ContextToolsApi` → `ToolTeasers.describe`) and attached to both pings; the `ToolInvocationListener` sees only the distilled teaser, never the raw args/results.
- **Delegated legs emit no ping of their own.** A wrapper (`file_write`) dispatches its backend (`client_file_write`) via `invokeDelegate`; the wrapper ping carries the same teaser — a second, identical line per call would only be noise in the activity list. Analogously the usage counter does not count delegated legs (measured 2026-08-12).

**Workspace tools** (executed in the client via `CLIENT_TOOL_INVOKE` — file operations on the user machine):

- **The brain pushes the `status(TOOL_START)` ping** as soon as it sends out the `CLIENT_TOOL_INVOKE`. Rationale: a uniform code path, the client needs no status logic of its own. The cost is an additional WS message — negligible.
- On the return of `CLIENT_TOOL_RESULT`: `status(TOOL_END)`. `usage.elapsedMs` is the brain's inner work (sending out until result) — not the client-side wall clock.

---

## 6a. Operation lifecycle

`operationId` couples a `_START` ping to its `_END` ping. Thereby:

- **no tool trace gets mixed up with parallel operations** (Eddie starts three sub-tools in a row, the TOOL_END pings can arrive in any order);
- **the client can measure end-to-end wall clock** (see below);
- **the client can render a spinner per operation** (several simultaneously, each with its own label).

### Assignment

`ProgressEmitter` assigns a ULID/UUID when creating the `_START` variant and returns it to the caller. The caller (tool wrapper, engine node code) carries the ID until the `_END` call. For `CLIENT_TOOL_INVOKE` the ID is additionally passed to the client via the `CLIENT_TOOL_INVOKE` message — the returning `CLIENT_TOOL_RESULT` carries it so that the brain builds the matching `TOOL_END` ping.

### Which tags open / close

| Open | Close | Who |
|---|---|---|
| `TOOL_START` | `TOOL_END` | tool executor decorator (brain) |
| `DELEGATING` | `TOOL_END` (or own `NODE_DONE`) | Eddie / Marvin (sub-process spawn) |
| (node status `running`) | `NODE_DONE` | Marvin (node transition `done`/`failed`) |
| (phase start `INFO`) | `PHASE_DONE` | Vogon (phase change) |

`SEARCH`, `FETCH`, `FILE_*`, `WAITING`, `SCRIPT_PROGRESS`, `INFO` have **no** lifecycle counterpart — they are single pings without `operationId`. Whoever needs a lifecycle takes `TOOL_START`/`TOOL_END` and describes the tool in `text`.

> **The actual build deviates (as of 2026-08-25).** Only `TOOL_START`/`TOOL_END` is actually correlated (`ProgressToolListener`). `DELEGATING` (Marvin, Magrathea), `NODE_DONE` (Marvin) and `PHASE_DONE` (Slartibartfast) all go through plain `emitStatus` **without** `operationId`, so they are de facto single pings. Clients must therefore treat them as completed — modeled as an open operation their row spins forever. The table describes the target, not the actual state; whoever fulfills it also pulls along the client reduction (`chatActivity.ts`, §6b).

### Token delta calculation (server)

The tool executor decorator takes a snapshot of the process totals before the tool call (`tokensInTotal`, `tokensOutTotal`, `llmCallCount` from `ThinkProcessDocument` — the same source as the `metrics` variant). After the tool ends the difference is formed and attached to `UsageDelta`. Thus LLM calls that ran _inside_ a sub-engine tool also count correctly toward the calling operation.

Marvin and Vogon nodes hold the same snapshot on node entry and compute at the `NODE_DONE`/`PHASE_DONE` ping. Sub-node subtotals roll up via the tree aggregation of the respective engine — the spec there is the authoritative one.

### Wall clock in the client

The client measures wall clock **itself** from the arrival of `_START` to the arrival of `_END`, keyed on `operationId`. That is the latency the user _feels_ (incl. WS round trip, render delay). Server `usage.elapsedMs` shows the brain's inner work — both values are sensible, primarily the client renders its own measurement. In verbose mode it can additionally show the server time (`2.8s · brain 2.4s`).

Implementation v1 (vance-foot): `Map<operationId, Instant started>` fills at `_START`, at `_END` the difference is rendered, the entry expires after a short fade (~5 s). The spinner repaint loop runs only as long as the map is not empty.

### 6b. Activity strip (web UI)

The web UI renders the channel in **two** places, and the separation is the one between looking up and perceiving:

- **`ProgressFeed`** in the right panel of `/chat` — the complete list of all kinds, to be opened when one wants to know something.
- **`ChatActivityStrip`** in `ChatView` — *one* line between transcript and composer that answers whether anything is still happening at all. Because it sits in `ChatView`, it applies to `/chat` **and** to the Cortex side panel (`ChatSidePanel`), which previously subscribed to nothing of the channel and thereby stayed mute during long tool runs.

The strip is **not a chat message**, and that is the load-bearing decision: the channel is by definition ephemeral (not persisted, no replay). Rendered as bubbles, tool calls would have disappeared after every reload and left gaps in the transcript — a history that lies. A line that collapses to a summary when idle does not have this problem: it never claims to be history.

Reduction in `chatActivity.ts` (framework-free, so that the correlation is testable without a component mount):

- `TOOL_START`/`TOOL_END` are paired via `operationId`; a close without an open counterpart is taken in as an already finished entry instead of being discarded.
- **Single pings** about the past that never start a running clock: `PROVIDER`, `COMPACTION`, `SCRIPT_PROGRESS`, `DELEGATING`, `SEARCH`, `FETCH`, `FILE_READ`, `FILE_WRITE`, `NODE_DONE`, `PHASE_DONE`, `INFO`. That `DELEGATING` and `PHASE_DONE` stand here **contradicts the lifecycle table in §6a** and follows reality: Marvin, Magrathea and Slartibartfast send them through plain `emitStatus` without `operationId`. Modeled as correlated opens their rows would spin forever. (`SEARCH`, `FILE_READ`, `FILE_WRITE` currently have **no** emitter in the tree — mapped because they belong to the wire enum, not because they occur. `INFO` reaches the client only with `progress=verbose`.)
- `ENGINE_TURN_START`/`_END` serve **only** as brackets (clear the list, switch to summary), they are not displayed as lines. The brackets are counted exclusively from the **own chat process**: the turn end of a worker must not collapse the strip while the chat is still working.
- If something runs **without** an active chat turn (background worker), the strip stays visible — precisely this silence is what it wants to explain.

**`WAITING` gets a slot of its own** instead of a list line, for two measured reasons. Fenchurch heartbeats the same waiting state every few seconds with *changing* text ("… 1:23 elapsed") — as a list those would be dozens of near-duplicates. And a waiting state is not an event that happened, but a condition that persists: the interesting number is its **duration**, and that survives only if the ping refreshes a slot instead of creating a line (`since` stays at the first ping of the stretch).

Three rules follow:

- **Coexistence with the running tool.** An image generation is a running `image_generate` **and** a wait for the provider. The strip shows both: the tool in the header line (it names *what* is happening), the waiting state as a second line (it explains *why it takes long*). The duration in the header line always belongs to the text next to it.
- **Clearing is process-scoped.** A tool boundary or single ping clears the slot only if it comes from the **same process**. A worker's tool work says nothing about whether the chat process is still stuck at its gate.
- **`ENGINE_TURN_END` does NOT clear the slot.** Parking at the gate *is* the way a turn ends (Vogon goes `BLOCKED` and yields) — clearing there would erase exactly the line that explains why nothing more follows. A waiting state that sat only *within* the turn is cleared by the close of its own tool; it does not need the turn bracket for that.

A waiting state is shown with `⏳`, never with the spinner: waiting is not progress, and a spinner would claim work that is not taking place.

---

## 7. Transport — side channel via `ClientEventPublisher`

Existing infrastructure suffices, no new components needed:

```
Engine / AI layer / tool wrapper
        │
        ▼
ProgressEmitter.emit(notification)         // thin wrapper, sets the source block
        │
        ▼
ClientEventPublisher.publish(sessionId, notification)
        │
        ├─► SessionConnectionRegistry.find(sessionId)
        │       │
        │       └─► (no client connected) → silent drop
        │
        └─► WebSocketSender.sendNotification(connection, message)   // non-blocking
```

- **Asynchronous** (non-blocking) — the engine/lane turn is not blocked.
- **Silent drop** on a missing connection — pings are ephemeral, no buffering.
- **`ProgressEmitter`** is the only caller for `PROCESS_PROGRESS`. Responsibility: fill the source block (`processId`, `processName`, `processTitle`, `engine`, `sessionId`, `parentProcessId`) from the current engine context. Engines/tools build only the payload; the envelope is central. Thus we never see a `PROCESS_PROGRESS` message without a source.
- **Multi-pod routing**: as long as `SessionConnectionRegistry` is single-pod, cross-pod pings are lost. If Eddie runs on pod A and the user is connected to pod B, the registry lookup needs a cluster backplane (Redis pub/sub or similar) — a scaling follow-up, not v1.

### New `MessageType` entry

In `vance-api/src/main/java/de/mhus/vance/api/ws/MessageType.java`:

- `PROCESS_PROGRESS` — server→client, without request correlation

**Exactly one**, not three.

---

## 8. Eddie & sub-engine topology

Critical use case:

```
User ──"analyze this"──▶ Eddie ──spawn──▶ Arthur (sub-process)
                            │
                            waits for ProcessEvent(DONE)
                            via the pendingMessages lane
```

Today: while Arthur works (minutes range), the user sees nothing. Eddie is parked on its lane, Arthur communicates "upward" via Mongo messages.

**Solution**: Arthur (and every sub-engine) pushes `PROCESS_PROGRESS` messages **directly to the `sessionId`** via `ProgressEmitter`/`ClientEventPublisher`, **not** via the Eddie lane. Eddie does not hear that — the user does. `parentProcessId` in the envelope makes the hierarchy visible to the client.

```
Arthur ──PROCESS_PROGRESS (source=arthur, parent=eddie)──▶ user WS
   │
   └──ProcessEvent(DONE)─────────────────────────────────▶ Eddie's pendingMessages
                                                            (authoritative, lane turn)
```

**Separation**:

- **Side channel** (`PROCESS_PROGRESS`): directly to the session, ephemeral, for user visibility.
- **Lane channel** (`pendingMessages` / `ProcessEvent`): engine to engine, persistent, authoritative.

Eddie reacts at the next lane turn to `DONE` and produces its user-facing answer as a regular chat stream. The side channel has no influence on that.

The client can decide based on `parentProcessId` whether to render sub-process updates indented under the parent or as a standalone HUD entry — a rendering question, not a protocol question.

---

## 9. Configuration

Per process via recipe param (see [recipes](recipes.md)):

```yaml
params:
  progress: normal      # off | normal | verbose
```

- `off` — no `metrics`, no `status` asides, `plan` **and the turn boundaries** (`ENGINE_TURN_START`/`ENGINE_TURN_END`) continue — both are structural, not chatty: busy spinner, foot's one-shot turn gate and remote drivers track turns through them, and since the persist-bound `process-steer` ack (`planning/archive/active-message-queue.md` §2) the turn pings are the only signal that a turn is running
- `normal` — `metrics` aggregated, `status` for tool boundaries and explicit `SCRIPT_PROGRESS` from scripts
- `verbose` — additionally engine-own `INFO` pings, every tool detail

`SCRIPT_PROGRESS` is deliberately no `INFO`: an explicit `vance.process.progress(...)` call in the script is *wanted* by the script author — it does not belong in the filterable engine aside bucket.

Default: `normal`. A user-global override later via settings (`ux.progress.default`), not v1.

---

## 10. v1 scope

**In**:

- `MessageType.PROCESS_PROGRESS` + envelope DTO + three payload classes + `UsageDelta` in `vance-api`
- `ProgressEmitter` service in `vance-brain` (central source block filler, assigns `operationId` for `_START` pings)
- AI layer hook for `metrics` (coupled to the `AiTraceLogger` extension)
- Tool executor decorator for `status(TOOL_START/END)` with token delta snapshot → `usage` at `TOOL_END`
- The `CLIENT_TOOL_INVOKE` path emits `status(TOOL_START)` on sending out, `operationId` travels via `CLIENT_TOOL_INVOKE`/`CLIENT_TOOL_RESULT`
- Marvin & Vogon emit `plan` on mutation, plus `status(NODE_DONE)` / `status(PHASE_DONE)` with `usage` at node/phase end
- Arthur emits `status` for tool boundaries and sub-process spawn
- Eddie emits `status(DELEGATING)` on sub-engine spawn (paired with `TOOL_END` at the sub-process result)
- vance-foot renders all three variants (HUD line, plan panel, toast stream) and measures wall clock per `operationId` client-side
- `params.progress` honored

**Out**:

- Web UI rendering (plan panel component, HUD widget) — follow-up with web UI editor work
- Cross-pod routing via a cluster backplane
- Plan diff protocol (full snapshots suffice)
- Persistence of the `status` history (ephemeral by definition)
- Late-join replay (reconnect shows the current `metrics`/`plan` state via REST pull, no event replay)
- Per-user global default setting (`params` override suffices in v1)

---

## 11. Implementation steps

1. `MessageType.PROCESS_PROGRESS` + envelope DTO (`ProcessProgressNotification`) + enums (`ProgressKind`, `StatusTag`) + three payload classes (`MetricsPayload`, `PlanPayload`, `StatusPayload`) + `UsageDelta` + `PlanNode` in `vance-api/ws`. All with `@GenerateTypeScript` for the web UI.
2. `ProgressEmitter` in `vance-brain/events`: a central service that fills the source block from `ThinkProcessDocument`/engine context and passes it on to `ClientEventPublisher`. Methods: `emitMetrics(...)`, `emitPlan(...)`, `emitStatus(...)` plus `openOperation(tag, text)` (assigns `operationId`, pushes `_START`) / `closeOperation(operationId, tag, text, usage)` (pushes the `_END` variant with filled `usage`).
3. AI layer hook (on `AiTraceLogger` or a `ChatResponse` wrapper): accumulates tokens on the process doc, calls `ProgressEmitter.emitMetrics(...)` after every round trip. Token totals on the `ThinkProcessDocument` are the source for the `UsageDelta` snapshots in §6a.
4. `ToolExecutionInterceptor` in `vance-brain`: a decorator around the tool executor path (Arthur's `invokeOne`). Before execution: `openOperation(TOOL_START, …)` + snapshot (`tokensInTotal`, `tokensOutTotal`, `llmCallCount`, `Instant.now()`). After execution: form the difference, `closeOperation(operationId, TOOL_END, …, usage)`. For pure FS tools the token fields are 0 — `elapsedMs` stays filled.
5. `CLIENT_TOOL_INVOKE` path: the brain pushes `status(TOOL_START)` on sending out, attaches `operationId` to the `CLIENT_TOOL_INVOKE` message; on the return of `CLIENT_TOOL_RESULT` the brain builds the `TOOL_END` ping with `usage` (`elapsedMs` = brain round-trip time).
6. Marvin & Vogon: `emitPlanSnapshot()` at mutation points, calls `ProgressEmitter.emitPlan(...)` with the current tree. On node entry hold a snapshot of the process totals; on node transition to `done`/`failed` `closeOperation(NODE_DONE, …, usage)` (Marvin) or `PHASE_DONE` (Vogon).
7. `params.progress` in `RecipeResolver` as a default param; `ProgressEmitter` filters before the push (no constant check in every engine).
8. vance-foot: three renderers (HUD line with `\r` overwrite, plan panel via Lanterna, toast stream as ANSI-dim lines under the chat) — all hang on the same `PROCESS_PROGRESS` subscribe point, dispatch by `kind`. Per `operationId` an `Instant started` is held locally; at `_END` the wall-clock difference is rendered (spinner tick ~250 ms, runs only with a non-empty operation map).
