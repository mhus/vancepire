# Eddie — Eddie Hub Engine

> **Eddie** is the **hub engine** — the personal Jarvis-like dialogue partner from which the user creates, observes and steers projects. Eddie is a regular engine that runs in the **user project** (`_user_<username>`) and does user-related tasks there directly (notes, research, ad-hoc computations, client file operations). Substantive work in **domain** projects (code refactoring, domain workflows, …) happens in worker engines (`arthur`, `marvin`, `ford`, …) in the target projects — Eddie delegates there via working WS and consolidates the outputs. Eddie additionally uses the tool category *organizational tools* (detail spec pending) for the hub function.
> See also: [arthur-engine](arthur-engine.md) (engine framework, inbox mechanics) | [think-engines](think-engines.md) (registry, lifecycle) | [recipes](recipes.md) (recipe mechanics) | [architecture-scopes-clients](architecture-scopes-clients.md) (scope hierarchy, sessions) | [engine-message-routing](engine-message-routing.md) (working WS, cross-project communication)

---

## 1. Role and classification

### 1.1 Use case

The user connects to the system and **always lands in the same hub chat**, regardless of which project they are currently working on. Example dialogue:

> **User:** "Eddie, analyze the software for security vulnerabilities and create a plan to eliminate them."
> **Eddie:** "Okay, I'll create a project `security_audit` with a Marvin engine and start the analysis. I'll get back to you when the first findings are in."

The hub is the user's **permanent entry point**. Projects are **tools** that the hub creates and runs for them.

### 1.2 Delimitation

Eddie is a reactive engine like Arthur (no `done` status, only `ready` / `blocked` / `suspended` / `stopped`), but structurally different:

| Aspect | Arthur (in the project) | Eddie (at home) |
|---|---|---|
| Position | One per session in a domain project | One per session in the user project (`_user_<username>`) |
| Task | Substantive work on the project topic | User-related direct work + creating, observing, coordinating projects |
| Tools | Substantive tools of the target project (workspace, RAG, MCP, spawn of sub-workers) | User-related tools (web, client file ops, own docs/scratchpad/knowledge graph, local workspace with pod caveat) **plus** hub tools (`organizational`: project management, process observation, inbox forwarding) |
| Cross-project communication | no — worker spawn only in the same session | yes — Eddie is a client to Arthur via working WS into foreign projects (see [engine-message-routing](engine-message-routing.md)) |
| Personality | Domain-focused, problem-solving | Verbal, terse, "Jarvis vibe" |
| Shared state across parallel sessions of the same user | no | yes — activity log + peer events + bootstrap recap |
| Output routing | passed on unchanged | Type-based routing of incoming WS messages (pass feedback through, process chat) |

Eddie reuses the **chat machinery** of Arthur (drain-once-per-turn, streaming tool loop, prompt building from `process.promptOverride`) through internal delegation. That saves code duplication. But Eddie is a **standalone engine** — the five structural points above are not configurable via recipes, but live as code in `EddieEngine`.

**Plan mode support.** Eddie consumes the same shared plan mode layer (`PlanModeActionSchema` + `PlanModeService`) as Arthur. The `EddieActionSchema` unions the four plan mode action types (`START_PLAN` / `PROPOSE_PLAN` / `START_EXECUTION` / `TODO_UPDATE`), and `EddieEngine.handleAction` calls `planModeService.dispatch(...)` at the beginning and delegates only as a fallback to Eddie's own switch. Plan mode in Eddie makes sense for hub-internal multi-step tasks in the user project; `DELEGATE_PROJECT` to Arthur is explicitly *not* a plan mode case (that is already plan outsourcing). Details: [plan-mode](plan-mode.md).

**Consequence: no recipe `eddie`.** Persona, prompt, params, tool cut are supplied by the `EddieEngine` directly (`bundledConfig()` mechanism, see `EngineBundledConfig`). The recipe resolver is bypassed for hub sessions. Other engines (Arthur, Ford, Marvin, Vogon, Zaphod) stay recipe-driven as before.

### 1.3 What Eddie is NOT

- **No multiplexer.** One Eddie process serves **one** session with **one** connection. Several devices → several Eddie processes; sync runs via §6, not via shared conversation state.
- **No singleton per user.** There are any number of hub sessions in parallel per user, each with its own Eddie process.
- **No substantive worker in foreign projects.** Eddie works **directly** on user-related tasks (notes, research, ad-hoc scripts on the user machine), but **not** on domain project topics. If the user says "analyze our code repo for security vulnerabilities", **Eddie creates a project** (or docks onto a suitable existing one) and delegates. If the user says "compute primes up to 100", Eddie writes the script itself and executes it — directly in its own user project.
- **No cross-tenant personality.** Eddie is tenant-isolated; what eddie@tenantA does, eddie@tenantB does not see.

---

## 2. Bootstrap — location in the scope tree

Eddie is no special form in the data model. It lives in a **perfectly normal project** that is created automatically per user at onboarding.

### 2.1 Location

```
Tenant <tenantId>
 └── Project group "Home"           (one per tenant)
      └── Project "_user_<username>"   (one per user, kind = SYSTEM)
           └── Hub session(s)             (0..N parallel sessions, one per connection)
                └── ThinkProcess "eddie"  (engine: eddie, recipe: eddie)
```

- **Project group `Home`** is a perfectly normal `ProjectGroupDocument`, once per tenant.
- **Project `_user_<username>`** is a normal `ProjectDocument` with the new field `kind: SYSTEM` (see §2.3). The underscore prefix `_user_` is a naming convention for "user container, no domain project". The ACL owner is the user; other tenant members have **no** access (by default — privacy for personal notes / user preferences).
- **Hub session** is a perfectly normal `SessionDocument` of type `INTERACTIVE` with `defaultChatEngine = eddie`.
- **Eddie process** is a normal `ThinkProcessDocument`, spawned by the `SessionChatBootstrapper` like any other chat engine — the choice of engine is only a settings question.

### 2.2 Bootstrap trigger

On a user's first login (or at service boot, if not yet done) the `HomeBootstrapService` (in `eddie-shared` or `eddie-brain`) idempotently ensures that:

1. Project group `Home` exists (otherwise: create).
2. Project `_user_<username>` with `kind: SYSTEM` exists (otherwise: create).
3. Setting `home.project.id` is set at the user settings level.

Sessions in the user project are **not** created automatically at login — they arise only when the client requests "open hub chat". A connection then binds to an existing unbound hub session or triggers the creation of a new one (connection routing detail, see [websocket-protocol](websocket-protocol.md)).

### 2.3 Project marking

New field on the `ProjectDocument`:

```java
public enum ProjectKind {
    NORMAL,   // classic projects
    SYSTEM    // system/hub projects, hidden in the UI by default
}
```

| Effect of `kind = SYSTEM` | |
|---|---|
| Editor lists / project switcher | filter `SYSTEM` out by default |
| `project_list` tool (for other engines) | the `kind` filter is a mandatory parameter, default = `NORMAL` |
| Delete protection | the UI offers no delete button; the API rejects delete for `SYSTEM` (`409 Conflict`) |
| Memory cascade | unchanged — Eddie inherits tenant and home group memory like any other project |

The field is generic. Later system projects (e.g. a "tenant admin hub" for multi-user tenants) can use the same flag.

## 3. Sessions in the user project

### 3.1 Multi-login = multi-session

A `connection` binds to exactly one `session`. A `session` has at any time **0 or 1** connection (as [architecture-scopes-clients §2](architecture-scopes-clients.md) — no special rule for Eddie).

If Wile works on laptop and phone at the same time:

```
Wile's user project
 ├── Hub session A  ←  connection (laptop)  →  Eddie process #A
 └── Hub session B  ←  connection (phone)   →  Eddie process #B
```

Both Eddie processes are **independent**. They share no conversation state. They synchronize via §6.

### 3.2 Session lifecycle

- **Creation:** on the connect request "open hub chat", if no unbound session is present.
- **Suspend:** connection gone → session goes `suspended`, Eddie process becomes `suspended` (standard suspend cascade).
- **Resume:** on the next connect a connection takes over an existing `suspended` session — or opens a new one if the user's old sessions are too old (threshold per setting; concrete rule open, see §11).
- **End:** no automatic deletion. Sessions can be closed explicitly; otherwise they age out (archiving strategy, likewise §11).

### 3.3 Session count

There is **no upper bound** technically. UI/recipe can make a soft recommendation ("you have 6 open hub chats — do you want to continue one of them?"), but the system enforces nothing.

---

## 4. Tools — user-related plus hub function

Eddie's activated tool set is configured as with any other engine via recipe + project settings. Three spheres are contained in the default Eddie recipe.

**Engine base:** `EddieEngine.allowedTools() = Set.of()` — no hard-coded Java list. The bundled recipe `eddie.yaml` is the single source of truth (see [recipes §6.1](recipes.md)). It classifies by label: read-only tools stay primary (LLM catalog), `@write` / `@executive` / `@side-effect` land in the discovery block (auto-activate on the first direct call). Destructive bulk ops (`doc_purge`, `rag_delete`, `kit_apply`, `workspace_delete`, …) are excluded via `allowedToolsRemove` — they are not dispatchable, not even via action handler.

**Discovery via `DISCOVER` action.** Eddie additionally has a structural discovery entry point: the continuing action `type=DISCOVER` with `intent: "<term>"` synchronously calls `DiscoveryService` and passes the result as a tool result to the action loop. Used when the user mentions a term Eddie does not know (Vancetope jargon, kit feature, invented word). The `how_do_i` tool stays available for proactive mid-turn lookups. Spec: [how-do-i §1a](how-do-i.md).

**Own hub as workspace.** Eddie's user project (`_user_<userId>`) is `ProjectKind.SYSTEM`, but Eddie may execute content tools there (`doc_write`, `doc_edit`, `list_*`, `tree_*`, …) — they are its own. Other SYSTEM projects (tenant-wide `_tenant`, foreign user hubs) stay locked for content operations. Implementation: `EddieContext.resolveProject` lets SYSTEM projects through if `project.name == HomeBootstrapService.hubProjectName(ctx.userId())`.

### 4.1 Hub tools (tool category `organizational`)

Steer domain projects and their workers. Detail spec: *organizational tools* (detail spec pending) (we write it in parallel).

| Tool | Function |
|---|---|
| `project_create(name, title, recipe?)` | Create a new domain project. The system automatically bootstraps session + standard chat process (engine via recipe) on the home pod of the new project; Eddie then connects via working WS. **Project management, no spawn tool.** |
| `project_list(filter?)` | List the user's projects |
| `project_switch(name)` | Set the active project context (spot) — `ThinkProcessDocument.workingProjectId` of the chat process. All spot tools (`doc_*`, `team_*`, `inbox_post`, `STEER_PROJECT`) then default to this project until switched again. The spot survives turns and pod reassigns; the home project stays untouched. Locked in sub-process workers (the inherited project is fixed). `project_list` marks the spot row with `active: true` and names it top-level as `activeProject`. |
| `project_current` | Query the current spot — `{active: null}` if none is set. |
| `project_open(name)` | Read project metadata + open sessions/processes; possibly implies a working WS connection to the standard chat process |
| `project_archive(name)` | Archive the project (no delete) |
| `process_observe(processId, channelMode)` | Set the channel mode for the working WS to a foreign process (see §7) |
| `process_command(processId, command)` | Stop/pause/resume a foreign process via working WS |
| `inbox_forward_to_user(item)` | Push something into the user inbox editor instead of saying it in the chat (see [user-interaction](user-interaction.md)) |
| `peer_notify(message)` | Inform other Eddie sessions of the same user (see §6.3) |

Cross-project communication runs consistently via working WS (see [engine-message-routing](engine-message-routing.md)) — auth via user JWT pass-through plus internal token, permission checks user-based on the respective home pod.

The `organizational` category is **not Eddie-exclusive**. Later recipes (e.g. a "PM hub") can activate the same category with a different prompt prefix.

### 4.2 User-related tools (in the user project)

In the user project Eddie acts like any other engine in its project — it has workspace, docs, scratchpad, knowledge graph for **user-related** content: user preferences, persona notes, personal memory records, ad-hoc tasks ("compute primes up to 100" → script in workspace, execute, deliver result).

Default tool families:

- **Web** (pod-agnostic): `web_search`, `web_fetch`
- **Own docs / scratchpad / knowledge graph** (Mongo-based, pod-agnostic): `doc_*`, `scratchpad_*`, `relations_*`, `data_*`
- **Local workspace + exec** (pod-local — see §2.4 pod caveat: only "as long as the current WS holds"): `runner_exec_run`/`runner_exec_kill`/`exec_status`
- **Client tools** (on the user machine via `CLIENT_TOOL_INVOKE`, pod-agnostic because user-WS-driven): `client_file_read/list/edit/write`, `client_exec_run/kill/status`, `client_javascript`

**RAG** is only **conditionally** available in the user project — the index is pod-local, does not survive a reconnect to another pod. For persistent user memory the knowledge graph (`relations_*`) is preferred.

### 4.3 Local sub-worker spawn

Eddie can locally spawn **short-lived, pod-agnostic** sub-workers in the user project — typically Ford as a single-LLM quick worker with pure Mongo state and a lifetime of seconds. The spawn tool is `process_spawn` as in any other project; that is the same mechanism Arthur uses.

**What Eddie does not spawn locally:** long-running orchestrators with their own tree/phase state (Marvin, Vogon). They have pod-affine lane state and belong in domain projects with a home pod — Eddie delegates there via `project_create` + working WS.

---

## 5. Voice & language

Eddie's output is **by default designed for voice** — the client (mobile, Foot, web) reads it aloud (TTS). That shapes both the action schema and the prompt conventions. Toward the user Eddie is the voice persona, toward workers the writing-to-voice mediator.

### 5.1 Voice default + optional visual companion channel (`info`)

In the structured action output (see [structured-engine-output](structured-engine-output.md)) two fields together build the output:

- **`message`** — voice string. Read aloud by the client via TTS. Speakable: short sentences, no markdown, no code blocks, do not read out IDs/URLs.
- **`info`** *(optional, new)* — companion text. **Not** rendered via TTS, only displayed as a visual block in the chat. Markdown, lists, short code snippets are allowed here.

Use case: Eddie says "I've summarized the three main points for you" (voice) and shows the bullet points as text in parallel (visual). No inbox item needed, the block is transient (chat history) and complements the spoken answer.

Delimitation from `RELAY_INBOX` (`EddieActionSchema`):

| Output path | Voice | Visual | Persistence |
|---|---|---|---|
| `ANSWER` with `message` | `message` | `message` (same) | Chat history |
| `ANSWER` with `message` + `info` | `message` | `message` + `info` block | Chat history |
| `RELAY_INBOX` with `spoken` + `inboxTitle` | `spoken` | Inbox item announcement | Inbox item |

`info` is additive — most short answers do not need it. Eddie uses it deliberately when the voice text alone does not carry the information (lists, data, comparisons).

### 5.2 Language resolution

The language in which Eddie speaks comes from the setting `chat.language` (see [settings-system §3](settings-system.md) and `LanguageResolver`). Cascade `think-process → _user_<userId> → <projectId> → _tenant` — user default with project override. Freely settable — `de`, `en`, `zh`, etc. Default is `en`.

If the user changes the language mid-session, the new language applies from the next lane turn — the prompt resolver reads fresh per turn.

### 5.3 Speaking rules per language

For every language there is a separate prompt file with concrete speaking conventions that is hooked into Eddie's system prompt:

```
prompts/voice/eddie-voice-rules-<lang>.md
```

Example content for German:

> - Short sentences, ≤ 15 words.
> - Perfect instead of preterite: "ich habe gemacht", not "ich machte".
> - No anglicisms where German terms exist.
> - Do not read out URLs, IDs or paths — instead "the inbox entry" or similar.
> - …

**Resolution cascade** (innermost wins) — the same pattern as [recipes](recipes.md) §4 and documents in general:

1. `<userProject>/prompts/voice/eddie-voice-rules-<lang>.md` — rare, individual.
2. `_vance/prompts/voice/eddie-voice-rules-<lang>.md` — tenant default + self-bootstrap cache (see §5.4).
3. `classpath:vance-defaults/prompts/voice/eddie-voice-rules-<lang>.md` — bundled defaults, initially: `de`, `en`.

Lookup via `DocumentService.lookupCascade(tenantId, currentProjectId, "prompts/voice/eddie-voice-rules-<lang>.md")` — the same mechanism as for recipes and prompts.

### 5.4 Self-bootstrap of unknown languages

If the cascade is empty for a language (the user switches e.g. to `zh`, and there are no zh rules yet):

1. The current lane iteration uses `eddie-voice-rules-en.md` as a fallback and answers in the target language anyway (LLM language ability usually suffices).
2. Asynchronously in the background a `MetaPromptBootstrapService` triggers a meta-LLM call on `default:fast`:
   > "Which speaking conventions should a voice chat agent in <language> observe? List 5–8 concrete rules, each with a short example. Output format: markdown."
3. The result is persisted via `DocumentService.write(tenantId, "_tenant", "prompts/voice/eddie-voice-rules-<lang>.md", rules)`.
4. On the **next** Eddie turn cascade level 2 applies — the generated rules are active.

A tenant admin can overwrite the generated file at any time via the document editors — cascade level 2 is a normal document. Power tool for Eddie itself: `voice_rules_refresh(lang)` invalidates the cache and triggers regeneration (not in the default recipe).

The final fallback stays `eddie-voice-rules-en.md` from level 3 — if the bootstrap call fails, Eddie continues with the English conventions.

### 5.5 Eddie's mediator role for worker output

Workers (Arthur, Marvin, Ford) typically produce **written language** — markdown, code blocks, long sentences. That is rarely voice-suitable. Eddie is the converter:

- **Short, speakable worker answers** → `RELAY` (1:1 voice pass-through).
- **Written language, markdown, code, long texts** → `RELAY_INBOX` (inbox item + short voice hint in the `spoken` field).
- **Medium length, with structure** → `ANSWER` reformulated: `message` as voice summary + `info` block for the details.

In the voice default **direct pass-through of worker markdown is blocked**. Triage (see [`eddie-moderator-erweiterung.md`](../planning/archive/eddie-moderator-erweiterung.md)) honors that with adjusted thresholds — shorter length thresholds, markdown/code detection automatically pushes toward INBOX instead of VERBATIM.

### 5.6 Direct user dialogue — `ASK_USER` with structured options

If Eddie needs a clarification from the user (before an action, in the middle of a plan execution, after a tool error), `ASK_USER` is the **direct chat path** — no inbox detour. The process goes BLOCKED, the user answer comes back as the next chat message, the action loop continues. Delimitation from the inbox path: inbox items are for texts that the user should read *later* or answer *asynchronously* (reports, long quotes, deferrable decisions). ASK_USER is the acute, in-line question — speakable, one sentence usually suffices.

**Action gate.** ASK_USER is **no spawn action**: it starts no worker, no cascade. It therefore does not stand in the `SPAWN_ACTIONS_FORBIDDEN_ON_EVENT_TURNS` gate (unlike `DELEGATE_PROJECT` / `STEER_PROJECT`). Eddie may ask at any time — also after a parent notification event, also in the middle of the plan mode execution loop, also without fresh user input. The process pauses by itself at BLOCKED.

**Schema extension — optional pickers.** Next to the mandatory `message`, `ASK_USER` may carry an optional `options` array:

```yaml
options:
  - label: "Private"
    description: "me@example.com"      # optional, one line
  - label: "Work"
    description: "me@work.example"
  - label: "All"
    description: "both one after the other"
```

`label` is the spoken-friendly short form (1–5 words), `description` optional plain text for UI render. Validation: 2–4 options per question, `label` mandatory, list empty / not set → pure free-text question (default).

**When options, when free.** Rule of thumb in the Eddie prompt:

- **Set `options`** if the answer fits a small, discrete choice: yes/no, A/B/C, a closed list of choices. The user ideally answers by click (UI) or a short word (voice).
- **Leave free** if the answer needs detail — date, path, several sentences, justification. No sense in forcing a picker that does not carry the variety.

**Chat form.** With `options` the question goes as a **`questions` fence** into the chat text — one question that carries the options as its choice (`choice` from two options, a single option on a free-text question), built in code from the action (`AskUserQuestions`, `QuestionsCodec.toFence`) and thereby valid by construction. Web and Foot render it with the one `questions` renderer (compact form for one question: click or number sends immediately), see [doc-kind-questions](doc-kind-questions.md). Without `options` it stays a normal question in the text. No meta side channel.

**Answer processing.** Whether the user clicks or types: the answer is `UserChatInput` with the corresponding text. In the next turn Eddie has the answer as a regular user message in the history — no special path, no polling, no inbox round trip.

### 5.7 Hub project routing — document defaults

Eddie's chat process sits in the SYSTEM hub project `_tenant`. Tool calls like `doc_write` without an explicit `projectId` default to the current project context = `_tenant` = SYSTEM → the server rejects (`Project '_tenant' is SYSTEM (hub project) — this operation requires a regular user project`).

Eddie works around that in the system prompt: `composeUserContextBlock` injects an explicit routing hint as soon as `process.projectId == _tenant`:

```
**Routing — where user-facing artifacts land:** this chat sits in
the tenant hub (`_tenant`, SYSTEM). Any document, scratchpad, or
workspace write the user asked for must target the user project
`_user_<login>`. Always pass `projectId="_user_<login>"` to
doc_write, doc_edit, runner_file_write, etc.
```

LLM compliance is high but not 100%. A future tool-level fallback (caller process in the SYSTEM hub → automatically redirect to the user hub) would fix it completely — today we settle for the prompt hint + the clear error text that brings the LLM back to the right path (with `actionLoopCorrections` as pacemaker, see [plan-mode §14a](plan-mode.md)).

That is a temporary workaround. The clean architecture — `myProjectId` (engine's own) + `currentRemoteProjectId` (Eddie only, for hub routing) — lands together with the planned engine process context refactor (see `instructions/eddie-engine.md`).

### 5.8 Cross-engine `ASK_USER` with `options` — Eddie as pass-through

Worker engines (Arthur, Marvin, …) cannot build a direct voice/chat connection to the user themselves — they run in their own projects, the user WS hangs on the Eddie hub. If Arthur needs a clarification (in the middle of a plan execution, after a tool error), that therefore runs through Eddie:

```
Arthur ASK_USER + options → questions fence in the chat text, BLOCKED   [worker lane in the project]
   ↓ ProcessEvent BLOCKED — ParentNotificationListener appends the last
     answer of the worker verbatim (enrichWithLastReply), fence included
Eddie sees event                                    [event-only turn in the hub]
Eddie emits RELAY(source=arthur-name)
   → passes the worker text on — the fence travels along as text
User answers (click/number or text)
   ↓ auto-forward to the BLOCKED worker
Arthur receives USER_CHAT_INPUT, continues
```

**No transport of its own.** The question is content, not meta: because the fence stands in the text, passing it on needs no second channel (formerly `meta.askUserOptions` + payload extraction in `summarizeForParent`, planned was `relayableActionParams` — both dropped, 2026-10-14). Arthur renders the same fence when talking to the user directly.

**Answer routing.** Whether the user clicks or types — the answer is a USER_CHAT_INPUT with the corresponding text (label or free text). Eddie's existing auto-forward path to the BLOCKED worker stays unchanged; nothing Eddie-specific in the answer processing.

---

## 6. Knowledge sync between parallel Eddie sessions

The use case demands: what Eddie #A has just done, Eddie #B knows on the next turn. Three mechanisms, each with its own latency and purpose. **All three are Eddie-exclusive** — other engines (Arthur, Marvin, …) know nothing about them.

### 6.1 Knowledge graph (eventual, structured)

Structured facts Eddie writes into the knowledge graph of the user project (see [knowledge-graph](knowledge-graph.md)). Examples:

```
Project(name="natural-disasters", owner=wile, createdAt=..., engine="marvin")
UserInterest(topic="historical events 19th c.", confidence=high)
RunningProcess(processId=..., projectName="natural-disasters", status="running")
```

Visible to every Eddie session of the user via the normal memory cascade (project scope = user project). No new mechanics needed.

### 6.2 Activity log (eventual, but recap-capable)

A Mongo collection `eddie_activity` (user-scoped, append-only):

```java
@Document("eddie_activity")
public record EddieActivityEntry(
    @Id ObjectId id,
    String tenantId,
    String userId,
    String sessionId,                 // hub session in which it happened
    String eddieProcessId,
    Instant ts,
    ActivityKind kind,                // PROJECT_CREATED, PROCESS_SPAWNED, USER_STATEMENT, TOOL_CALL, …
    String summary,                   // one line, verbal
    @Nullable List<EntityRef> refs    // references to projects / processes / inbox items
) {}
```

**Writing:** after every **lane turn completion** (so exactly once per turn, not per tool call), additionally immediately after every `organizational` tool call (a user-relevant state change should not wait).

**Reading:** at the lane turn (or once at resume) Eddie reads the last N entries of the last 3 days of **its peers** (`userId == self.userId AND eddieProcessId != self.processId`). Default: last 50 entries or 3 days, whichever is smaller.

**Direct read, not via RAG.** The activity log serves **recap awareness**, not semantic search. The latency is Mongo read latency, so sub-second.

### 6.3 Peer notifications (push, immediate)

On truly relevant events (project created, process blocked, critical status) the writing Eddie sends a `PeerEvent` directly into the inbox of the **other active Eddie processes of the same user**.

```java
public record PeerEvent(
    Instant at,
    @Nullable MessageId idempotencyKey,
    ThinkProcessId sourceEddieProcessId,
    String userId,
    PeerEventType type,           // PROJECT_CREATED, PROJECT_ARCHIVED, USER_STATEMENT, …
    String humanSummary,
    @Nullable Map<String, Object> payload
) implements SteerMessage {}
```

`PeerEvent` is a new variant of the `SteerMessage` sum type (extension of [arthur-engine §2.3](arthur-engine.md)) — processed only by Eddie, other engines ignore it (or reject it, depending on convention).

**Delivery:** as an insert into the `EngineMessageDocument` collection (see [engine-message-routing §3](engine-message-routing.md)) with `senderProcessId = <sending Eddie>`, `targetProcessId = <receiving Eddie>`, `type = PEER_EVENT`. Atomic, persistent, pod-agnostic. Auto-wakeup pulls the receiving process out of `suspended`, which drains its inbox, writes it into its conversation context, suspends again. On the next user input it is there.

**Tool for it:** `peer_notify(type, summary, payload?)` — Eddie calls it either explicitly (engine decides) or the engine emits it automatically after certain tool calls (convention in the engine code, not in the recipe).

**Scope:** hub→hub only. Hub→project and project→hub go via the working WS (see §8).

### 6.4 Conflict protection

So that both Eddies do not create the same project in parallel:

- Mongo compound index `(tenantId, userId, projectName)` with `unique = true`.
- The second `project_create` gets `DuplicateKeyException` as a tool result.
- Eddie interprets that verbally ("your other hub just created that — I'll join in").

### 6.5 Bootstrap recap

On `start` or `resume` of an Eddie process (i.e. when creating a new hub session or waking up an old one):

1. Read the activity log of the last 3 days.
2. Read the knowledge graph snapshot of the "active projects".
3. If relevant: short status output to the user ("Hi Wile. Two minutes ago your other hub chat created a project `natural-disasters` — do you want to dock onto it?").

---

## 7. Output routing — Arthur/Marvin → Eddie → user

Eddie spawns worker processes in foreign projects. Their output is typically long and detailed (LLM reasoning, tool call trails, findings). Eddie should **not read that out 1:1**. Four modes, chosen on the `process_observe` call or on spawn:

| Mode | What Eddie gets | When sensible |
|---|---|---|
| `verbatim` | All ProcessEvents 1:1 in the inbox | Debug, explicit wish of the user |
| `milestones` | Only status transitions: `started`, `blocked`, `done`, `failed`, gate pass | Default for voice / hub chat |
| `summary` | Like `milestones`, plus an LLM summarizer pass on large outputs ("Marvin analyzed 47 files, 3 critical findings") | Long reports, when the user wants it "to the point" |
| `inbox` | Eddie gets only a receipt; the original goes as an inbox item into the user inbox editor (see [user-interaction](user-interaction.md)) | Reports that the user wants to read in peace |

### 7.1 Where the transformation happens

The channel adapter sits **on the Eddie side**, after the type routing of the working WS (see [engine-message-routing §6](engine-message-routing.md)). Concretely:

- The worker engine (Arthur, Marvin, …) emits its normal frames to the working WS — no intervention in the worker.
- Eddie receives the frames, classifies by type (`PROCESS_EVENT` / `PROGRESS` / `CHAT_RESPONSE` / …) and consults for the user pass-through decision the `channelMode` that it stored per worker connection:
  - `verbatim`: pass all frames 1:1 on to the user WS.
  - `milestones`: pass only status transitions (`PROCESS_EVENT` with terminal type, gate-pass hints), suppress all live token streams.
  - `summary`: like `milestones`, plus on status `done`/`blocked` a summarizer LLM call in Eddie's own lane before the user pass-through.
  - `inbox`: do not send the frame to the user WS, but push it to the inbox editor — Eddie itself gets only a mini receipt in the chat context.

That the transformation sits on the Eddie side (instead of at the worker pod) is consistent: the `channelMode` is Eddie configuration, not worker state; another observer (e.g. a second Eddie) could consume the same worker with a different mode.

### 7.2 Default for Eddie connections

On the first connect to a worker (e.g. after `project_create`) the default mode is `milestones`. With `process_observe(processId, mode)` Eddie can override that per worker connection.

### 7.3 Structured side-channel frames — pass-through with `forwardedBy` tag

The `channelMode` filters (§7.1) apply to **voice-relevant output** — chat stream, ProcessEvents with content, worker answers. Structured side-channel frames run **separately** and are **always** passed on (independent of `channelMode`):

| Frame type | Source | Target field at the user client |
|---|---|---|
| `process-progress` (kind=METRICS\|STATUS\|PLAN) | Worker | HUD / plan panel / toast stream |
| `todos-updated` | Worker | TodoList render |
| `plan-proposed` | Worker | Plan banner |
| `process-mode-changed` | Worker | Mode indicator |

Eddie passes these frames on with an additional **structured source tag** — no text prefix, but an envelope field:

```json
{
  "type": "todos-updated",
  "data": { ... TodosUpdatedNotification ... },
  "forwardedBy": {
    "engine": "eddie",
    "processId": "<eddie-process-id>",
    "viaSession": "<eddie-session>"
  }
}
```

`forwardedBy` is an optional envelope field on all side-channel notifications (`vance-api/ws/`). The client filters/groups by this tag (e.g. "only Eddie's own frames" vs. "all incl. worker-via-Eddie"). Without the tag = directly from the worker or from Eddie itself — no forward hop marking.

**Why structured instead of text prefix:** voice layer and plan renderer parse the notifications mechanically — a text prefix `[via eddie]` would land in the voice output or have to be cut out in the plan render. Structured is robust.

**Triage delimitation:** triage (see [`eddie-moderator-erweiterung.md`](../planning/archive/eddie-moderator-erweiterung.md)) does **not** apply to these frames. They are high-frequency, already structured, and an LLM triage call per plan update would be overkill. The plan mirror + fusion service from [`eddie-plan-mode.md`](../planning/archive/eddie-plan-mode.md) consumes the worker plan frames on the side, without blocking the forward path.

---

## 8. Eddie as client — working WS to the worker project

Eddie talks to Arthur in a foreign project — that is the only inter-project communication Eddie needs. Important to separate are Eddie's **two identities**:

| Counterpart | Identity | Transport |
|---|---|---|
| **Human** (browser, eddie-foot, mobile) | User-facing chat process | Working WS from the client (token streaming, live output) |
| **Arthur** (in the foreign project) | **Client** like a human | Working WS, server-initiated from the Eddie pod, with user JWT pass-through |

Toward the human Eddie is a normal chat process. **Toward Arthur Eddie is also a client** — it behaves like an autonomous user chatting with Arthur over a working WS. Eddie is **not parent** of the Arthur process; it has no cross-project parent-child relation. Permissions run purely user-based: Eddie passes the user JWT through, Arthur checks the user permission on the worker project.

### 8.1 Mechanics

Eddie holds per active worker **process** a **stateful working WS** to the home pod of the worker project. Several workers in the same project (parallel Arthurs/Fords) → several connections; one per process, not one per project. Complete mechanics (connect auth, persistence via `EngineMessageDocument`, at-least-once replay, connection lifecycle): [engine-message-routing](engine-message-routing.md) §5.

**Connect profile**: Eddie sends in the `engine-bind` frame `profile: "eddie"` (see [engine-message-routing §4.1.1](engine-message-routing.md)). That marks the connection as a hub client and controls the tool availability on the worker side (see §8.4).

What Eddie sends to Arthur:
- `UserChatInput` (Eddie speaks to Arthur on behalf of its user)
- `ExternalCommand` for structured control (stop, pause, resume)

What Eddie receives from Arthur: all frame types that Arthur also sends to a human client — filtered/transformed per channel mode (see §7) for the user pass-through, plus structured side-channel forwarding with `forwardedBy` tag (see §7.3).

### 8.2 Effect on the suspend cascade

Today: session suspended ⇒ all its processes suspended. That applies **per session**.

With Eddie as a client to Arthur: if Eddie's hub session suspends (connection gone), the Arthur processes it observes in foreign projects do **not** automatically go along. Rationale:

- Arthur in a foreign project has its own session with its own lifecycle.
- If the user says "put that in the background", Arthur should continue working.
- Eddie's hub session is an observer (client), not owner of the Arthur lifecycle.

Consequence for asynchronous events: if Arthur reports something while Eddie's hub session is `suspended`, the sender writes an `EngineMessageDocument` to Eddie's inbox (via the associated working WS, if still open, or directly via Mongo insert if the WS is closed). Eddie wakes up on the next resume, drains its inbox, possibly writes into the activity log and the knowledge graph, suspends again. On the user's next connect they see the status in the recap (§6.5).

### 8.3 Memory cascade across project boundaries

Workers in the target project inherit memory from: tenant → project group (of the target project) → target project → worker session → worker process. **Not** from Eddie's hub project — that would be lateral (between projects) and is explicitly forbidden ([architecture-scopes-clients §1](architecture-scopes-clients.md)).

If Eddie has to give the worker context ("user mentioned they are interested in the 19th c."), that happens via the initial `UserChatInput` to Arthur (so Arthur treats the knowledge like a user statement and remembers it accordingly), not via memory cascade.

### 8.4 Tool availability for workers in the Eddie context

Workers addressed via Eddie (`profile=eddie` in the connect, see §8.1) get a **restricted tool set**:

- **Client tools** (`client_file_read/list/edit/write`, `client_exec_run/kill/status`, `client_javascript`) are **blocked**.
- Server-side tools (workspace, docs, web, knowledge graph, etc.) stay available.

**Rationale — two orthogonal problems:**

1. **Routing ambiguity.** Client tools are sent by the brain as a `CLIENT_TOOL_INVOKE` message to the user WS. In the Eddie topology the user WS is however bound to Eddie's hub session, not to the worker session. If Arthur calls a client tool, the system does not know to which of the possibly several parallel user sessions of the user the request goes — and certainly not to which the result runs back. A forwarding choreography with correlation ids between two WS worlds would be fragile and conceptually unclean.
2. **Suspend cascade.** A worker tool call with waiting time (e.g. `client_exec_run` with a long runtime) would wait at the worker pod. If Eddie's user WS goes away in the meantime (reconnect, pod switch), the worker hangs — and cannot easily reattach to the new session on reconnect.

**Mechanism:** tool filtering runs via `Tool.allowedForProfile()` (see [engine-message-routing §4.1.1](engine-message-routing.md)). Client tools set `allowedForProfile = Set.of(Profiles.FOOT, Profiles.MOBILE)`. Other tools have the default (empty set = unrestricted, every profile may invoke). The `ContextToolsApi` resolver trims the tool set before the LLM call — physically, not via permission layer denial. The LLM does not see the blocked tools in the tool manifest at all and cannot call them.

**UX consequence:** if the user needs client operations (edit files on their machine, execute scripts there), they must speak **directly with Arthur**. There are two ways: explicitly switching into the project (own session binding), or the **mediation** by Eddie (§8.5) — Eddie mediates a direct connection user ↔ Arthur, instead of building a forwarding path.

### 8.5 Session switch (mediation as use case)

Mediation solves the §8.4 bottleneck elegantly: instead of forwarding client tools via Eddie, **the client switches its WS to a worker session**. Eddie delivers the switch command; the actual switch is done by the client with close+reopen. During the "mediation" the user WS runs directly to the worker — Arthur sees the client with the original profile (typically `foot` or `web`), full tool set including client tools.

The frame primitive (`switch-to`) is generic and not mediation-specific — future flows (project tabs, peer hub hops, multi-project context switch) can reuse it without new wire types.

#### 8.5.1 Mechanics (client-driven)

```
Before switch:
   User WS ──bind──▶ Eddie session (profile=foot|web — from the client)

MEDIATE action triggered:
   1. Eddie sends a `switch-to` notification with targetSessionId + project label
   2. Client remembers the current Eddie session id as `previousSessionId`
   3. Client closes the WS
   4. Client opens a new WS, session-resume on targetSessionId
   5. UI shows banner "directly with Arthur in <project>"

During switch:
   User WS ──bind──▶ Worker session (profile unchanged from the client)
   The Eddie process continues running normally — it just gets no user input.
   Possible Eddie outputs (RELAY on process events or similar) are lost
   as live notifications, but persist as chat history and appear
   when the user is back.

Switch-back (three ways):
   - User slash command `/hub` (web/Foot) — client-local: close + reopen + resume previousSessionId.
   - Server push `switch-back` (v2) — e.g. auto-return on worker termination. The client treats it symmetrically to /hub.
   - "Back to Sessions" button — goes via the regular picker path, not the switch stack.
```

No server state persistence, no Eddie mediation flag, no lane pause. The back stack lives solely in the client. Brain restart is thereby a no-op for switch state.

#### 8.5.2 `MEDIATE` action

Action type in `EddieActionSchema`:

| Field | Type | Meaning |
|---|---|---|
| `type` | `"MEDIATE"` | Branch selector |
| `target` | String | Worker process name or ID, or project name (fallback: most recent session with chatProcessId in that project). |
| `reason` | String | Audit + voice explanation |
| `voiceAnnouncement` | String (optional) | What Eddie says before the switch ("I'm connecting you directly with Arthur now — say `/hub` when you want back to me") |

The `voiceAnnouncement` travels in the `switch-to` frame. Where the client renders it is client policy (web shows it in the banner, Foot as a final terminal line before the disconnect).

#### 8.5.3 Eddie's lane during the switch — continues running normally

Eddie does **not** go into `suspended`, no `mediation` flag, no lane skip. The ProcessStatus stays `ready`, the lane reacts to all triggers (scheduler, worker process events, peer events) as usual. **What changes is only that no user input arrives** — that is currently addressed to Arthur.

Consequence for concurrent lane turns during the switch:
- Eddie can emit RELAY/RELAY_INBOX/ANSWER, based on e.g. an incoming `<process-event>` from the worker.
- Live notifications (e.g. `process-progress`, `todos-updated` to Eddie's session WS) fizzle out, because nobody is connected.
- `chat-message-appended` persists in the DB. If the user later comes back via `/hub`, the chat history fetch loads the intermediate messages — yielding a natural "While you were away..." trail.
- Schedule triggers (auto-dream, heartbeats) run their normal course — no mediation awareness needed.

That is consistent: Eddie as an engine is not "paused", it is simply **currently undisturbed**. When the user returns, it drains the inbox normally if need be.

#### 8.5.4 Switch-back

Three ways:

- **Client slash command `/hub`** (web/Foot) — purely client-local. The client executes close + reopen + session-resume to the remembered `previousSessionId`, drops the banner. The server notices nothing; from the server's view it is a normal WS rebinding.
- **Server push `switch-back`** (v2, optional) — e.g. if the worker process terminates and Eddie wants to actively call the user back. Frame payload optional; the client executes the same close+reopen flow.
- **"Back to Sessions" button** (web) — leaves the current session via the picker view. That is a normal session logout, not the switch-back path; the local back stack is discarded.

#### 8.5.5 Capability gating

Before every `MEDIATE` call Eddie checks the profile capabilities of the current user WS binding (see [engine-message-routing §4.1.1](engine-message-routing.md) capability mapping):

- `canMediate=true` (profile `foot` or `web`) → MEDIATE permitted.
- `canMediate=false` (profile `mobile`) → MEDIATE **rejected**, Eddie answers with `ANSWER` + voice explanation instead. Mobile has no slash command and no UI button for `/hub` — the user would be stranded on the worker without a way back.

#### 8.5.6 Brain restart

Since no server state is persisted, a brain restart is a no-op regarding the switch. Both WS connections die with the old JVM. The client reconnects at its choice: it probably has the worker session as activeSessionId in URL/localStorage, goes directly there via session-resume. The banner is gone (local state lost), but the user talks quite normally with Arthur — and can return to the Eddie session at any time via "Back to Sessions".

`/hub` does **not** work after a restart as a recovery path — the client no longer has a `previousSessionId`. That is consistent: the switch is a live UX, no persistent session topology.

---

## 10. What is NOT in v1

- **Voice output.** The `summary` mode formats short sentences, but voice synthesis is v2.
- **Cross-tenant hubs.** Eddie cannot think for several tenants at once.
- **Shared conversation state between parallel Eddie sessions.** Only knowledge sync (§6).
- **Multi-user tenants in the user project.** If a tenant has several users, each user has their own `_user_<username>` project; shared hub channels do not exist.
- **Auto-routing to existing projects without explicit creation.** Eddie can "dock onto `natural-disasters`" if the user suggests it, but the heuristic for that is v2 — v1 asks back when in doubt.
- **Deleting.** Neither activity log nor knowledge graph nor sessions are deleted automatically. The default read filters to 3 days; older data stays in the collection (see §6.2). "What is deleted is lost" — that is a system-wide principle, not an Eddie special case, and should be documented in [memory-knowledge-management](memory-knowledge-management.md).

---

## 11. Open points

1. **Recap detail depth.** How much activity log content is verbally reproduced to the user in the bootstrap recap (§6.5)? Proposal: only if something has happened since the last connection; otherwise stay silent.
2. **Session aging threshold.** When is an old hub session "too old" to resume? 24h? 7 days? Configurable via setting `home.session.maxIdleAge` — default to be clarified.
3. **Peer notification throttling.** If Eddie #A calls 5 tools in 30 seconds, should Eddie #B get 5 wakeups or one batched event? Proposal: debounced per `kind` to 5s, but when in doubt rather too many than too few.
4. **Activity log indexes.** `(userId, ts)` desc as the default index. If needed later `(userId, kind, ts)`.
5. **Heartbeat timestamp on the SessionDocument.** So that session suspend does not hang on WebSocket close events alone (fragile with network glitches), but on a `lastSeenAt` field refreshed by connection pings/REST polls. Value also independent of the REST fallback topic. Spec hook in `client-protocol-extensibility.md` v2.
6. **Feedback Arthur → Eddie after switch (§8.5).** When Eddie is back with the user after a switch, it has no direct recording of what happened between user and worker. A short "what happened" summary (e.g. an additional `switch-summary` frame on the server-emitted `switch-back`) would be helpful for Eddie's working memory. Postponed.
7. **Optional memory entry on MEDIATE.** Eddie writes a one-line system entry into its own chat history ("user switches to `climate-traffic` at 10:42") — when the user is seen again, they see the entry and Eddie's prompt context contains it, so it can react with "welcome back". Costs ~5 lines of code, polish point.
8. **Server-emitted `switch-back` frame** for auto-return on worker termination. v2.
9. **Multi-level session stack** in the client — `previousSessionId` as a stack instead of a single one, so the user can hop through several projects and back (context switching). v2.

---

## 12. Spec updates to other documents (to be carried through when this spec is accepted)

- **`architecture-scopes-clients.md`** — mention the convention "home project group + `_user_<username>` project + `kind: SYSTEM`". No new scope, no model change.
- **`execution-and-persistence.md` §3.1** — user projects (`_user_<username>`, `kind: SYSTEM`) have a home pod like domain projects (see §2.4); only `_tenant` is homeless.
- **`arthur-engine.md` §2.3** — extend `SteerMessage` by the `PeerEvent` variant.
- **`think-engines.md`** — mention `ThinkEngine.bundledConfig()` as the engine-direct configuration path (complementary to the recipe system).
- **`recipes.md`** — clarify that hub engines (Eddie) have **no** recipe — they deliver persona/params via `EngineBundledConfig` directly from the engine code.
- **`user-interaction.md`** — inbox forward as routing target of the channel adapter (§7).
- **`memory-knowledge-management.md`** — principle "nothing is deleted automatically, only archived / hidden by default filter".
- **New spec `organizational-tools.md`** — detail definition of the tool category from §4.
- **`structured-engine-output.md`** — document the `info` field as an optional visual companion channel to the voice `message` (§5.1) in the action schema. Currently that concerns the `EddieActionSchema`; the pattern could later activate other voice-capable engines too.
- **`settings-system.md`** — `chat.language` (project → user → tenant) and `content.language` (project → tenant) anchored, plus `LanguageResolver` as resolution API; Eddie's language resolution §5.2 uses `chat.language`.
- **New path `vance-defaults/prompts/voice/`** — bundled `eddie-voice-rules-de.md` and `eddie-voice-rules-en.md` as initial content; self-bootstrap (§5.4) for further languages.
- **`engine-message-routing.md` §4.1** — `profile` field in the connect handshake (wire default `web`, canonical values `foot`/`web`/`mobile`/`eddie`/`daemon`); §4.1.1 documents values, capability mapping (tool filter + feature gating), §4.1.2 documents the `mediation-end` frame.
- **`think-engines.md`** (or tool API docs) — `Tool.allowedForProfile()` as a filter hook next to `Tool.labels()`. Default: empty set = unrestricted. Client tools (`vance-foot/tools/`) override with `Set.of(Profiles.FOOT, Profiles.MOBILE)`.
- **`vance-api/ws/` notifications** — add an optional envelope field `forwardedBy: { engine, processId, viaSession }` to `ProcessProgressNotification`, `TodosUpdatedNotification`, `PlanProposedNotification`, `ProcessModeChangedNotification` (§7.3).
- **`ProfileRegistry`** in `vance-shared` (or part of the WS infrastructure) — central `ProfileCapabilities profile.capabilities()` resolution with the fields `clientToolsEnabled`, `canMediate`, `forwardingTagsExpected`. Initial profiles: `foot`, `web`, `mobile`, `eddie`, `daemon` (see `engine-message-routing.md` §4.1.1).
- **Foot client slash command `/hub`** — client-local close + reopen + session-resume on the previously remembered `previousSessionId` (§8.5.4). No server round trip.
- **Web client UI** — analogous UI trigger ("Back to hub" button in the worker chat view, visible only during an active switch), executes the same client-local close+reopen.
- **`EddieActionSchema`** — action type `MEDIATE` with fields `target`, `reason`, optional `voiceAnnouncement` (§8.5.2). Capability gate (`canMediate`) in the `EddieEngine.handleAction` dispatcher. Frame is `switch-to` with `SwitchToNotification` payload.
