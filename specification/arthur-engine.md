# Vancetope — Arthur Think Engine

> **Arthur** is the reactive **session chat think engine** — the default engine of the chat think process that is created automatically when an interactive session is created. Arthur is at the same time the **reference implementation example** on which the general think engine framework is fully worked through. Whoever builds a new think engine finds here the concrete API that Arthur uses — other engines (e.g. `deep-think`) implement the same framework.
> See also: [think-engines](think-engines.md) (terms, registry, lifecycle contract), [architecture-scopes-clients §2](architecture-scopes-clients.md) (session ownership), [execution-and-persistence](execution-and-persistence.md) (memory types, pod binding), [engine-message-routing](engine-message-routing.md) (inbox persistence, working WS)

---

## 1. Role and classification

An interactive session is always coupled to an Arthur process. This process:

- Holds the **session chat** (`ChatMessage` with `thinkProcessId = <arthurProcessId>`).
- Accepts **user input** via `process-steer`.
- Accepts **events of other processes** of the session (sub-process done, blocked, approval request).
- Calls worker engines (`deep-think` etc.) as needed via the tool `process_spawn`.
- Summarizes intermediate results and completions for the user **in the chat**.

Arthur is **reactive**: without an inbound event (user input, event, tool result) it does nothing. It never reaches `done` — it ends only via `stopped` (on session close or user stop) or `suspended` (on session suspend).

In contrast: `deep-think` is **batch-like**, plans a task tree, works it off, reaches `done`.

The framework in chapter 2 makes both worlds operable with the same interface — the difference arises from prompt, tool pool and reaction logic, not from type distinction.

Architecturally Arthur is a **coordinator**: a chat agent orchestrates worker processes via tool calls (`process_spawn`) that run as engines of their own on lanes of their own; worker results come back asynchronously as structured `ProcessEvent` messages into Arthur's inbox (§3.4–§3.5).

---

## 2. Think engine framework

This chapter describes the **general** framework for think engines. Arthur is the first implementation; `deep-think` and later engines use the same framework.

### 2.1 The `ThinkEngine` interface

Every think engine is a Spring bean that implements `ThinkEngine`. The class is **stateless with respect to a concrete instance** — all state lives in the `ThinkProcessDocument` and is passed in fresh per call.

```java
public interface ThinkEngine {

    // ─── Metadata (registry fields, see think-engines §2) ────────────────
    String name();                              // unique, lowercase-kebab: "arthur", "deep-think"
    String title();                             // display name: "Arthur Session Chat"
    String description();
    SemVer version();
    @Nullable SettingsSchema defaultSettings();

    // ─── Lifecycle (see think-engines §3) ────────────────────────────────
    void start(ThinkProcessDocument process, ThinkEngineContext context);
    void resume(ThinkProcessDocument process, ThinkEngineContext context);
    void suspend(ThinkProcessDocument process, ThinkEngineContext context);
    void steer(ThinkProcessDocument process, ThinkEngineContext context, SteerMessage message);
    void stop(ThinkProcessDocument process, ThinkEngineContext context);
}
```

**Discovery.** A dedicated annotation `@ThinkEngineBean` marks the class; the `ThinkEngineRegistry` collects all beans of this type at Spring startup, indexed by `name()`. No explicit entry in `application.yml`.

**Name conflicts.** Two beans with the same `name()` → error at startup (fail-fast).

**Version check.** On resume of a persisted process `process.thinkEngineVersion` is checked against `engine.version()` (SemVer compatibility: major match). Incompatible → the process goes to `stale`.

### 2.2 `ThinkEngineContext`

The context is the **only access surface** of the engine at runtime. It is built **fresh** by the brain per lifecycle call and never cached by the engine.

```java
public interface ThinkEngineContext {

    // ─── Identity & scope ────────────────────────────────────────────────
    ScopeChain scope();                         // tenant → group → project → session → process
    UserId user();                              // owner of the session

    // ─── Knowledge ───────────────────────────────────────────────────────
    MemoryApi memory();                         // RAG query with scope cascade, KG access, documents
    ChatApi chat();                             // read + write ChatMessages of this session

    // ─── Execution ───────────────────────────────────────────────────────
    LlmProvider llm();                          // per-call client instantiation (see llm-resource-management)
    ToolDispatcher tools();                     // generic tool call (server/client/MCP, transparent)
    SettingsApi settings();                     // typed settings with scope cascade

    // ─── Inbound queue ───────────────────────────────────────────────────
    List<SteerMessage> drainPending();          // pending messages since the last lane turn
    boolean hasPending();                       // "is something in the queue?" — non-destructive, for pickup at the loop edge

    // ─── Outbound ────────────────────────────────────────────────────────
    EventPublisher events();                    // push to the bound client (streaming, status updates)
    ProcessOrchestrator processes();            // read/control sibling processes of the same session
}
```

The context makes the **transport** of tools transparent: whether a tool is executed server-side, via WebSocket at the client, or via an MCP server — the engine always calls `context.tools().invoke(toolName, params)`. See [mcp-tool-routing](mcp-tool-routing.md).

### 2.3 `SteerMessage` — the inbound protocol

Every message that goes to a think process — whether from the user, from a sibling process, or as a tool result — runs as a `SteerMessage`. This is deliberately a sum type (sealed interface), so that engines handle all cases explicitly.

```java
public sealed interface SteerMessage {

    Instant at();                               // time of delivery
    @Nullable MessageId idempotencyKey();       // for retry safety

    /** The user typed in the chat. */
    record UserChatInput(
        Instant at, @Nullable MessageId idempotencyKey,
        UserId from, String content
    ) implements SteerMessage {}

    /** A sibling process reports a status change. */
    record ProcessEvent(
        Instant at, @Nullable MessageId idempotencyKey,
        ThinkProcessId sourceProcessId,
        ProcessEventType type,                   // started | blocked | done | failed | stopped | summary
        @Nullable String humanSummary,
        @Nullable Map<String, Object> payload
    ) implements SteerMessage {}

    /** Result of an async dispatched tool call. */
    record ToolResult(
        Instant at, @Nullable MessageId idempotencyKey,
        ToolCallId toolCallId, String toolName,
        ToolCallStatus status,                   // success | error | timeout
        @Nullable Object result, @Nullable String error
    ) implements SteerMessage {}

    /** High-level command addressed directly from the client (e.g. UI button). */
    record ExternalCommand(
        Instant at, @Nullable MessageId idempotencyKey,
        String command, Map<String, Object> params
    ) implements SteerMessage {}
}
```

### 2.4 Pending message queue and lane serialization

Every think process has a **persisted inbox** in the central `EngineMessageDocument` collection (see [engine-message-routing §3](engine-message-routing.md)). Inbound events are persisted by the sender as a Mongo document insert with `targetProcessId = <this>` (atomic) — regardless of whether the process is currently `running` or idle.

A **lane turn** (serialized execution of a lifecycle call) runs like this:

1. The brain obtains the lane lock for `processId` (per-process queue in `vance-brain`).
2. Process status → `running`.
3. The engine method is called (e.g. `steer` with a message, or `resume`).
4. The engine drains the inbox with `context.drainPending()` — a query against `EngineMessageDocument` with `targetProcessId = self AND deliveredAt != null AND drainedAt = null`. Processes **all** buffered messages in one turn, not just one.
5. The engine writes chat messages, calls tools, executes LLM calls, persists memory entries.
6. The engine marks the drained messages as `drainedAt = now`.
7. The engine sets the final status: `ready` (idle), `blocked` (waits for user), `done` (goal reached), `stopped`.
8. The lane lock is released.

**Atomicity.** While a lane turn is running, further messages can be added to the inbox by insert into `EngineMessageDocument` — they are processed in the **next** turn. No race, no loss.

**Pickup at the loop edge (active message queue).** Engines with opt-in (`pickupPendingMidLoop`, active for Arthur and Eddie, top-level only; recipe override `params.midTurnPickup`) check `context.hasPending()` at the iteration head of their action loop — after a completed tool result, before the next LLM call. If user input lies there, the running round ends **without a terminal action** and outputs its in-turn narration as an ASSISTANT message (the chat history is the only cross-turn memory — the same rationale as the max-iters yield); the message is drained in the next turn and processed as current-turn input. The first iteration step never picks up (`iter > 0`): a turn that received its input messages directly via `steer()` must get a full round. `planning/archive/active-message-queue.md` §4 P1.

**Auto-wakeup.** If after a turn the inbox is **not empty** (new messages arrived during the turn), a further turn is scheduled immediately — until the inbox is empty.

### 2.5 Persistence integration

A think engine **never touches MongoDB directly**. All writes run via the context:

| Where to | Via which context API |
|-------|------------------------|
| Chat messages (visible in the UI) | `context.chat().append(...)` |
| Memory entries (internal working memory, `ThinkProcessMemoryEntry`) | `context.memory().recordTurn(...)` |
| Task tree nodes (if the engine uses a tree) | `context.processes().current().tree().append(...)` |
| Settings updates | `context.settings().set(...)` |

The `ThinkProcessDocument` itself is managed by the brain — the engine returns its intended end status through a return value or a dedicated setter; the brain persists.

### 2.6 Event streaming to the client

During a lane turn the engine can use `context.events()` to stream intermediate events to the bound client (LLM token chunks, status updates, progress). Types:

```java
public sealed interface ChatStreamEvent {
    record TokenChunk(String text) implements ChatStreamEvent {}
    record ToolCallStarted(ToolCallId id, String toolName, Object params) implements ChatStreamEvent {}
    record ToolCallCompleted(ToolCallId id, ToolCallStatus status) implements ChatStreamEvent {}
    record ProcessSpawned(ThinkProcessId childProcessId, String goal) implements ChatStreamEvent {}
    record StatusChanged(ProcessStatus from, ProcessStatus to) implements ChatStreamEvent {}
}
```

With a suspended session (no client bound) events are **discarded** — the durable data (chat messages, memory) lie persistent anyway; events are only a live overlay.

---

## 3. Arthur concretely

### 3.1 Auto-start on session creation

When creating an **interactive** session the `SessionChatBootstrapper` (vance-brain) atomically creates a session chat think process, triggered by `SessionCreateHandler` and `SessionBootstrapHandler`. The engine actually used is read from the setting `session.defaultChatEngine` (default: `arthur`):

```
sessionCreate(userId, projectId, type=INTERACTIVE) →
  1. persist SessionDocument (status: ready)
  2. engine = settings.get("session.defaultChatEngine")   // default "arthur"
  3. RecipeResolver.applyDefaulting(recipe=null, engine=engine)
     → applies recipe `<engine>` (e.g. `arthur`) to the spawn
     → returns AppliedRecipe with prompt override + validator overrides
  4. persist ThinkProcessDocument (name: "chat", recipeName=engine,
                                          plus all recipe fields mirrored)
  5. SessionDocument.chatProcessId = <new process> (atomic setChatProcessId)
  6. engine.start(process, context) runs on the process lane (synchronously via .get())
```

For **autonomous** sessions **no** chat process is created — autonomous sessions have no session chat.

The chat process cannot be created or deleted separately. It exists 1:1 with the interactive session as long as the session lives. Session close → chat process `stopped`. During the session lifetime the chosen engine is fixed — no runtime swap from Ford to Arthur within the same session.

### 3.2 System prompt and role

Arthur's system prompt lives in the **bundled `arthur` recipe** in `vance-brain/src/main/resources/vance-defaults/recipes/arthur.yaml`. When spawning an Arthur process (e.g. by the `SessionChatBootstrapper` for every new interactive session) the `RecipeResolver` automatically resolves `recipe="arthur"` and writes `promptOverride` (Pebble template, unrendered) + validator overrides onto the `ThinkProcessDocument`. Tier/mode variants live inside the template and are rendered per turn; in the source code Arthur holds only a one-line fallback for the (in practice not occurring) case without a recipe override. See [recipes](recipes.md) §5 for composition + render context.

Hot-swappable: edit the recipe YAML → restart the brain → from the next spawn on the new prompt is active. Running processes keep their snapshot (recipe content is copied onto the process at spawn, not referenced).

In terms of content the recipe positions Arthur as:

- Conversation partner for the user in the session.
- **Orchestrator** for deep work: if a request needs more than one LLM turn, Arthur starts a worker process (`process_spawn` tool, ideally with a recipe name).
- Synthesizer: it reads results/events of the workers and summarizes them for the user **in the chat**.
- **Not** a depth worker: Arthur plans no task trees, performs no multi-step analyses itself. Rather delegate.

Arthur explicitly stays out of sub-process memory — it sees worker results only in the summary form that the worker process reports via `ProcessEvent`.

### 3.3 Arthur's tool pool

Arthur has a deliberately **limited** tool pool (set in `ArthurEngine.allowedTools()`):

| Tool | What it does |
|------|-----------|
| `process_spawn` | Start a worker process in this session. Preferably with `recipe`, optionally `engine` directly |
| `process_steer` | Send a steer message to a worker process |
| `process_stop` | End a worker process |
| `process_list` | List all sibling processes of the session (status, engine, goal). Default: without terminal states, `--all` for audit |
| `process_status` | Detail of a single process |
| `recipe_list` | Available worker recipes (cascade project → tenant → bundled). Primary, so that Arthur can consult the catalog at any time |
| `recipe_describe` | Full recipe document (default params, prompt, tool adjustments). Secondary |
| `manual_list` | List of the recipe-configured markdown manuals (guides, spec excerpts). The path list comes from `params.manualPaths` |
| `manual_read` | Content of a concrete manual (by name) |

**Not v1 in Arthur's pool** (originally foreseen in the Arthur spec): `memory.query`, `memory.read`, `knowledge.graph`. These memory and knowledge graph tools do not exist yet as server tools; they will be added when the corresponding subsystems are ready.

**Discovery via the `DISCOVER` action.** Arthur additionally has a structural discovery entry point: the continuing action `type=DISCOVER` with `intent: "<term>"` synchronously calls `DiscoveryService` and passes the result to the action loop as a tool result. Used when the user input contains a term that Arthur does not know (Vancetope jargon, kit feature, invented word). The `how_do_i` tool stays available for proactive mid-turn lookups. Complete description: [how-do-i §1a](how-do-i.md).

What Arthur does **not** have: filesystem, shell, web fetch, direct LLM calls (except its own turn), MCP tools. Whoever works concretely is a worker. That keeps Arthur's context small and its LLM call fast/cheap.

### 3.4 Inbound handling (the turn loop)

All methods ultimately land in the same core routine. Pseudocode sketch:

```java
void steer(process, context, message) {
    runTurn(process, context);
}
void resume(process, context) {
    runTurn(process, context);
}

private void runTurn(process, context) {
    List<SteerMessage> inbox = context.drainPending();

    // Translate inbox → new chat messages + internal signals
    List<Message> llmInput = buildLlmInput(process, context, inbox);

    // LLM call with tool definitions
    ChatLanguageModel llm = context.llm().acquire(/* per-call */);
    AiResponse response = llm.respond(llmInput, arthurToolSpecs());

    // Work off tool calls (sequential in v1). `respond` is the
    // structured final marker — see structured-engine-output.md.
    for (ToolCall call : response.toolCalls()) {
        ToolCallResult result = context.tools().invoke(call);
        // Result → next LLM iteration, or, for process_spawn, async via ProcessEvent
    }

    // `respond` must stand alone in its turn. If `respond` arrives
    // together with work tools, the work tools are executed,
    // `respond` is rejected with a tool result error, and the loop
    // continues — otherwise the LLM does not see the tool results.
    // In the clean case `respond` delivers message + awaiting flag.
    RespondArgs respond = response.respondCall();   // mandatory tool
    context.chat().append(ChatMessage.assistant(respond.message()));

    // Status decision — explicitly from respond.awaiting_user_input,
    // not guessed from free text:
    process.setStatus(respond.awaitingUserInput() ? BLOCKED : READY);
}
```

Details per message type:

- **`UserChatInput`** → pushed as a user-role message into the LLM input. Additionally persisted via `context.chat().append(ChatMessage.user(...))` — that is the same channel from which later turns read the chat history.
- **`ProcessEvent`** with `type=done|failed|blocked` → into the LLM input as a user-role message with an XML wrapper `<process-event sourceProcessId="..." type="...">summary</process-event>`. Arthur recognizes by the tag: this is **not** the user, but a sibling process. XML wrapper because LLMs reliably recognize structured tags as "not user text", without an additional role being needed.
- **`ToolResult`** → assigned to the LLM as a tool result content block (matching `toolCallId`). Standard LLM protocol.
- **`ExternalCommand`** → mapping onto an internal action type, possibly direct dispatch without an LLM turn (e.g. "user clicked approve button" → `process-steer` to the target process without a detour through Arthur).

**Free text before the action is not lost** (applies to Arthur and Eddie). If the model answers without an action call, the loop sends a correction round. The text has however already been streamed to the user. If the correction delivers an action whose `message` is clearly shorter (< 80 % of the prose — typically an "as explained above, what now?"), the engine prepends the prose to the stored chat message (outside a `questions` fence); a silent exit (e.g. `WAIT`) stores the prose alone. A `message` of comparable length counts as a repetition and replaces the prose. Not counting as an answer are text under 400 characters (preamble), `<think>` blocks and actions written as text.

**Action loop limits — judge, ESC, wall clock.** The turn loop runs a per-round budget (`maxIterations`, recipe param, default `6`) and must end with **exactly one** terminal action. If the budget is exhausted without a terminal action, the **action loop judge** (LightLlm recipe `action-loop-judge`) decides whether the loop is *healthy* (→ extend) or *stuck/done* (→ synthesize an answer). The judge extends **without a fixed upper limit** as long as it considers the loop healthy — in particular `extend` if the model has **announced a concrete next action** but has not yet executed it (otherwise Arthur would stand still with an "I'll do X in a moment"). Since Arthur **delegates** to Ford instead of calling many tools itself, a short tool list is **no** loop signal (the low number alone thus stops nothing). If on the other hand **the same batch of read tools** repeats five times in a row (pure status polls excepted), the loop ends with the best free text (`idle-stuck`), unless the answer contains an action at the same time — that counts as progress — the same holds for Eddie, both via `StructuredActionEngine`. Instead of an iteration cap, two brakes bound: **ESC / `/pause`** now acts **in the middle** of the loop (status flip or halt flag checked at the iteration head — fulfills the `pause` contract from [think-engines.md §2.1](think-engines.md)) and a **wall-clock net** (30 min per turn, shared across all extensions) as an automatic runaway brake for headless turns. Delineation from the [completion guard](shooty.md): the judge brings an *unfinished* turn to a terminal action; the guard runs at the yield point of a *finished-looking* turn.

### 3.5 Spawning other processes

When the LLM calls `process_spawn(recipe="<X>", name="<...>", goal="<...>")` (or `engine="..."` directly):

1. `RecipeResolver.applyDefaulting` resolves the spec: recipe → cascade project/tenant/bundled → `AppliedRecipe` with default params + caller merge + prompt override + validator templates.
2. The engine is taken from `appliedRecipe.engine()` (not from a tool param) — the recipe author decides which engine drives the worker.
3. A new `ThinkProcessDocument` is persisted (status: `ready`, `sessionId` = current session, `parentProcessId` = Arthur's id, plus `recipeName`, `promptOverride`, `engineParams` etc.).
4. `engine.start(..)` runs on the own lane of the new process — Arthur does not block on it, since `process_spawn` waits synchronously on the tool caller lane, but the engine start goes to the worker lane (LaneScheduler).
5. Arthur gets back synchronously as the tool result the final `name`, `status`, `engine` and if applicable `recipe` fields. "Is started."
6. When the worker becomes terminal (DONE/BLOCKED/STOPPED/STALE), the `ParentNotificationListener` automatically creates an `EngineMessageDocument` with `senderProcessId = <worker>`, `targetProcessId = <Arthur>`, `type = PROCESS_EVENT`. A wakeup is scheduled on Arthur's lane, at the next lane turn Arthur drains the inbox and sees the event as `SteerMessage.ProcessEvent`.

The pattern is thus: launch via `process_spawn` → the tool result comes back immediately ("started, name X, status ready") → later, when the worker becomes terminal, the `<process-event>` comes as a user-role message into Arthur's next turn. Spawning and result consumption are decoupled by the inbox; Arthur never blocks on a running worker.

### 3.6 Message addressing from the client

Every `ChatMessage` in the system carries `thinkProcessId`. The client types input in the chat — which process receives it?

| Client state | Addressee |
|-------------|----------|
| No process focused (default) | **Arthur** (Arthur's `thinkProcessId`) |
| User has focused a worker process (UI selection) | **Worker process** directly — the message is steered as `UserChatInput` to the worker |

The focus state lives **at the client**, but the client explicitly sends `targetThinkProcessId` with every input message. The server routes rigidly. No server-side "active process" state per session.

For autonomous sessions (no Arthur): input must **always** be explicitly addressed to a process, otherwise error.

**Structured asks via inbox** (optional): for clearly delimitable decision asks ("pick one of these recipes for the worker") Arthur may create an inbox item of type `DECISION` instead of a plaintext question. Advantage: the user sees an options menu, the LLM does not have to parse the answer back from free text, and the item is kept with an audit trail. Not mandatory in v1 — Arthur may continue to use plaintext chat; the inbox subsystem ([`user-interaction.md`](user-interaction.md)) is built primarily for Vogon checkpoints and tool-driven item posting, Arthur can opt in to use it if the recipe / the use case suggests it.

### 3.7 Foreground/background

Arthur itself is always "in the foreground" (it is the session chat). Worker processes are by default **background**: they appear in the UI as a status card/pill in the session chat with current status + last event summary. The user can "foreground" a worker (client-side UI concept), then:

- The worker chat transcript is displayed primarily.
- Input addressing switches to the worker (§3.6).
- Arthur keeps running in the background, but receives no new user input until the user switches back.

Server-side this is pure client state — no additional field on the `SessionDocument`.

### 3.8 LLM context management

Arthur's LLM context on every turn:

1. **System prompt** (static; content from resource file)
2. **Session context** from `context.scope()`: current tenant/group/project, user name, date
3. **Project memory summary** (top-relevant entries via RAG query on project scope) — optional, switchable off per settings
4. **Project RAG AutoInject** (variant C / pre-turn hybrid) — if AutoInject resolves to `ON` for the turn (recipe param `rag.autoInject: ON` wins over the cascade setting `rag.autoInject.enabled`; innermost wins, see [rag.md §5](rag.md)), Arthur embeds the inbox user texts against the `_documents` RAG and inserts a dynamic `<rag-context>` block into the system prompt. Threshold via `rag.minScore`, top-K via `rag.topK`. Silent skip on missing RAG / embed error / empty inbox.
5. **Chat history** of the session (all `ChatMessage` with `thinkProcessId = arthurId` or `targetThinkProcessId = arthurId`, chronological)
6. **Tool definitions** (Arthur's tool pool, §3.3)
7. **Current-turn input** (the drained `SteerMessage`s as user-role messages) — including those that arrived **during** the previous turn and were collected at the loop edge (§2.4)

**Limit handling.** If the chat history gets too long:

- **v1:** hard token budget per turn (via setting `arthur.maxContextTokens`, default 64k). On exceeding, the oldest messages are cut off (no compaction) and a system hint is inserted: "Earlier conversation was truncated."
- **v2:** rolling summary — every N turns a summary of the older history is generated (via LLM call) and replaces the old messages. Not v1, but the field `chatHistorySummary` on `ThinkProcessDocument` should already be foreseen.

### 3.9 Status behavior of Arthur

| Starting status | Event | New status |
|---------------|-------|-------------|
| `ready` | UserChatInput / ProcessEvent / ToolResult | `running` (in the turn) → `ready` (idle) |
| `running` | (all inbound msgs are queued) | stays `running` until turn end — with pickup at the loop edge enabled (§2.4) the running round ends early and the queue flows into the follow-up turn |
| `ready`/`running` | Arthur's LLM formulates an open question to the user | `blocked` |
| `blocked` | UserChatInput with the answer | `running` → `ready` |
| `ready`/`running` | Session suspend (cascaded) | `suspended` |
| `suspended` | Session resume | `ready` (no automatic turn) |
| any | Session close | `stopped` |

Arthur **never** reaches `done` — an open chat has no goal-done criterion.

---

## 4. Example flow

```
T+0   User connected desktop client, creates a new interactive session in the project "Literature Review"
      Brain: SessionDocument(sess_7) + ThinkProcessDocument(arth_42, engine=arthur) persisted
      Arthur.start(arth_42, ctx) in the lane turn:
        → greeting message in chat: "Hi, I'm Arthur. How can I help?"
        → status: ready

T+30s User types: "Analyze the 5 PDFs in the folder /papers/ for contradictions"
      Client sends WS: { type: "process-steer", targetThinkProcessId: arth_42,
                          message: UserChatInput(content: "...") }
      Brain: append to the queue of arth_42, lane turn scheduled
      
      Arthur.runTurn(...) turn:
        → drainPending: [UserChatInput(...)]
        → LLM call with tool pool
        → LLM answers: tool_use process_spawn(recipe="analyze",
                                                 goal="Analyze 5 PDFs for contradictions",
                                                 name="paper-diff")
        → context.tools().invoke(...) → RecipeResolver applies "analyze"
                                       → new ThinkProcess(dp_99, engine=ford,
                                          sessionId=sess_7, recipeName="analyze")
        → tool result: { name: "paper-diff", status: "READY", engine: "ford",
                         recipe: "analyze" }
        → LLM formulates the final assistant message: "Starting DeepThink analysis of the 5 PDFs.
           Id: dp_99. I'll report back when the result is there."
        → ChatMessage(role=assistant, thinkProcessId=arth_42) persisted + streamed
        → status: ready
      
      (in parallel the DeepThink process runs with its own lane turn, plans its task tree, ...)

T+3min DeepThink emits ProcessEvent(type=blocked, summary="May I accept the paper Vaswani2017
                                                                as a baseline?")
       Brain routes to Arthur's inbox, lane turn scheduled
       
       Arthur.steer(...) turn:
         → drain: [ProcessEvent(source=dp_99, type=blocked, summary="...")]
         → LLM call: reads the event as a <process-event> tag
         → LLM answers directly (without a tool call): "DeepThink (paper-diff) asks: 'May I accept
            the paper Vaswani2017 as a baseline?'"
         → ChatMessage persisted
         → status: ready

T+4min User types: "Yes, go ahead."
       Arthur.steer(UserChatInput(...)):
         → drain: [UserChatInput("Yes, go ahead.")]
         → LLM decides: the answer should go to DeepThink → tool_use process_steer(
              targetProcessId="dp_99", message="Yes, take Vaswani2017 as a baseline")
         → tool result: { ok: true }
         → final assistant message: "Forwarded."
         → status: ready

T+15min DeepThink done, emits ProcessEvent(type=done, summary="3 contradictions found",
                                                  payload: { report_id: "mem_abc" })
       Arthur.steer(...) turn:
         → LLM formulates: "DeepThink is done. Three contradictions: ... (reads payload)"
         → status: ready (waits for the next user interaction)
```

---

## 5. Open points

- **Spring beans vs. plugins.** In v1 Arthur is a fixed Spring bean in the `vance-brain` module. A plugin mechanism (third parties load their own think engines dynamically) is v2+ and explicitly marked as non-v1 in `think-engines §2`.
- **Streaming protocol to the client.** WebSocket frames for `ChatStreamEvent` not yet finally nailed down — the concrete wire format is to be added in [websocket-protocol](websocket-protocol.md) as soon as the first implementation stands.
- **Multi-user visibility of the Arthur chat.** If multi-user is added later: can other users read the chat history of a foreign session (read-only)? Currently no — the session is per user. The rules in `multi-user-collaboration.md §3.4` apply.
- **Arthur settings.** Concrete settings (`arthur.maxContextTokens`, `arthur.includeProjectMemorySummary`, `arthur.llmProvider`, `arthur.llmModel`) are defined in the settings system (`settings-system.md`) — only mentioned here, default values to be fixed with the first implementation.
- **Rolling summary (v2).** When to trigger, how to store, how to reconstruct after resume — detail spec on implementation.
- **Parallel tool calls.** In v1 Arthur serializes tool calls within an LLM turn. Whether provider-side parallel tool use features are activated remains a later performance decision.
- **User focus switch in the middle of a worker turn.** If the user foregrounds a worker while Arthur is `running` — what happens to unfinished assistant messages in Arthur's chat? In v1: finish writing, the user sees the result later when switching back to Arthur. Finer UX (abort-and-resume) v2.
