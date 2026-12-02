# Vancetope — Trillian Engine

> **State of Vancepire:** There is exactly one server process. What stands here about moving between pods describes Vancetope.

> **Trillian** is Vancetope's **agentic user loop** — a layer above
> Arthur/Eddie/Marvin/Frankie. From Trillian's point of view these are the
> tools with which a human user works in Vancetope —
> Trillian *uses* them in just the same way, only without a human in front.
> Observe-think-act-reflect as an endless loop that sleeps when there is nothing
> to do.
>
> Trillian is **not** a worker (Frankie is a worker), **not** a
> plan engine (Marvin / Vogon), **not** a chat host (Arthur / Eddie).
> Trillian is the **counterpart of the human** — a user
> stand-in with its own identity, its own session and its own
> permissions.
>
> **Naming note:** In the Adams universe Trillian is the rational,
> observing voice of the Heart of Gold crew — the only one who does not
> lose sight of the overarching goal while Zaphod &
> Ford cause chaos around.
>
> See also: [think-engines](think-engines.md) | [frankie-engine](frankie-engine.md) | [arthur-engine](arthur-engine.md) | [eddie-engine](eddie-engine.md) | [recipes](recipes.md)

---

## 1. Role and classification

| Engine | Character | Owner | Termination |
|---|---|---|---|
| `arthur` | Reactive session chat hub | human | never DONE — STOPPED/SUSPENDED |
| `eddie` | Tenant hub, cross-project coordinator | human | never DONE |
| `frankie` | Multi-turn worker, terminate-driven | spawning user | DONE per task |
| **`trillian-control`** | **Reply-style chat host, without action schema** | **human** | **never DONE** |
| **`trillian-user`** | **Endless-but-sleepy orchestrator, cross-project** | **`_trillian-*` service account** | **never DONE** |
| `trillian-worker` | Frankie fork: per-task worker, may ask (§4.3) | `_trillian-*` (loop) | DONE per task |
| `trillian-head` | Frankie fork: conversation head, answers in the thread (§6f) | `_trillian-*` (head) | with the thread |

**Use cases (vision, actually usable from nature-A+ on):**

- PR review watchdog (Trillian observes GitHub, comments)
- Daily briefing from several sources
- CI/CD observer with autonomous reaction
- Cross-project mail triage (mail with PDF → move into target project workspace)
- Long research orders that run over days

## 2. Architecture: engine framework + nature behavior

Trillian will continue to develop structurally. Instead of bending every
generation into the engine, the **behavior layer** lies
in exchangeable `TrillianNature` implementations — the engine
itself knows only the interface.

```
┌─────────────────────────────────────────────────────────────┐
│  TrillianControlEngine / TrillianUserEngine (framework)    │
│  ──────────────────────────────────────────────────────────  │
│  • Loop mechanics (drainPending, LLM call, tool dispatch)   │
│  • Inbox persistence, ChatLog                               │
│  • Cross-project spawn routing                              │
│                                                              │
│         │  per turn: natureRegistry.resolve(                 │
│         ▼            engineParams.nature)                   │
│                                                              │
│  ┌──────────────────────────────────────────────────┐       │
│  │ TrillianNature (interface)                       │       │
│  │   • id(), title()                                │       │
│  │   • controlPromptAddendum / userPromptAddendum   │       │
│  │   • beforeControlTurn / afterControlTurn         │       │
│  │   • beforeUserTurn / afterUserTurn               │       │
│  │   • userLoopMayTerminate()                       │       │
│  └──────────────────────────────────────────────────┘       │
│         ▲                                                    │
│         │ implemented by                                     │
│  ┌──────┴────────────────┐                                  │
│  │ TrillianNatureVoid    │  nature `void`: all defaults     │
│  │ TrillianNatureA  …    │  nature-A: personality, …        │
│  └───────────────────────┘                                  │
└─────────────────────────────────────────────────────────────┘
```

**Class structure.** `TrillianNature` (SPI) → `TrillianNatureBase`
(abstract, all shared mechanics: attribute map and its rendering into
both prompts, peer lookup) → **one side of the head axis** → concrete
natures:

```
TrillianNatureBase (abstract)             — what every Trillian does
  ├─ TrillianNatureSingleHead (abstract)  — one loop carries everything
  │    ├─ TrillianNatureVoid
  │    ├─ TrillianNatureAdam
  │    └─ (EE) TrillianNatureFunkwill
  └─ TrillianNatureMultiHead (abstract)   — one head per conversation thread
       └─ TrillianNatureColin
```

`TrillianNatureVoid` is an **empty** derivation of `SingleHead` — exactly
that makes it the baseline. New natures derive **from a side of the axis**,
not from nature `void`: otherwise "what every Trillian does" and "what
generation 0 does" would be the same class, and a later nature `void` change
(or an experiment there) would silently land in every descendant. void and adam
are siblings, neither inherits from the other.

**The head axis.** `TrillianNature.multiHead()` says whether a nature has
**one** loop for everything (void, adam, funkwill) or its own
conversation head per discussion thread (`colin`, §6f). The axis is
structure, no switch: the interface gives **no** default (whoever implements it
directly must decide), and both intermediate classes answer it `final` — a nature changes side by deriving elsewhere, not by overriding. What a side brings lies in
its class; only what **every** Trillian does belongs in the base. The
MultiHead side carries the head prompt addendum: `headSystemAddendum(head)`
is `final` there = shared persona (base rendering `personaOf` via the
peer) **plus** `headPromptAddendum` — a hook of its own that only the
head engine calls; `controlPromptAddendum` of the human's control session
stays untouched and never gets head text.
`//trillian info` shows the side of the resolved nature (`heads`, §6a).
**Creating a new nature** = one Spring `@Component` with the right
`id()` plus override of the relevant hooks. The `TrillianNatureRegistry`
indexes at boot. Recipes pin via `params.nature: '<id>'`.

**Nature versioning:**

- **`trillian-void`** — architecture spike. **Current implementation.**
  Proves two-session mechanics, cross-project spawn, real
  identity separation. No personality, no reflection, no
  persistence — all nature hooks at defaults.
- **`trillian-adam`** (nature-A) — **the first nature with behavior of its
  own.** Character on creation, durable attributes, reflection
  after task completion. Spec of its own:
  `specification/trillian-nature-adam.md`.
- **`trillian-colin`** — **the first MultiHead nature.** Baseline of the
  conversation side: discussion threads are each answered by a head of its own
  (§6f), the loop stays work-side; call name "Colin", otherwise all
  hooks at defaults. Plan:
  `../../planning/archive/trillian-exposure.md`.
- Further natures … — personality, traits, mode switch, token
  budget.

**Nature IDs are words, not characters.** Allowed is `[a-z0-9]+` —
`0`, `a`, but also `alpha` or `fast`. The ID is inserted into the
account name and into three recipe names, therefore
`TrillianNatureRegistry` checks it at boot and **aborts the start** if
it contains a hyphen (then the account name could no
longer be split) or is `user`/`worker` (then the
control recipe `trillian-user` would collide with the user loop family). An
*unknown* ID is something else — it falls back at runtime with WARN to
nature `void`, because that is a configuration mismatch and must not kill a
running engine.

The former convention "digits = test, letters = production" is
dropped. It had no consumer, and with speaking IDs the
distinction stands in the name anyway.

**Recipe convention:**

| Recipe | Meaning |
|---|---|
| `trillian-void` | Nature `void` — baseline, no persistence |
| `trillian-adam` | Nature-A `adam` — persistent attributes |
| `trillian-colin` | Nature `colin` — MultiHead: discussions run in heads (§6f) |
| `trillian-user-<n>` | User loop recipe per nature — resolved by the bootstrap from `USER_RECIPE_PREFIX + nature` |
| `trillian-worker-<n>` | Per-task worker per nature — likewise derived (`WORKER_RECIPE_PREFIX + nature`) and passed to the user loop as `params.workerRecipe` |
| `trillian-head-<n>` | Conversation head per nature (MultiHead only) — derived by the head service from `TrillianNature.headRecipe()` (§6f) |

**There is no `trillian` any more.** As long as `void` was the only nature,
an alias to "the current one" was convenient and harmless. With `adam` it has become
wrong: the natures differ in *what they are* —
adam's attributes survive a restart, void's do not —, a recipe "take
the newest" would thus silently start a different agent on the next default change. Exactly that is what the pinned names are meant
to protect against; an alias next to them removes the protection for whoever uses it.
Both natures are instead `listed: true` and stand side by side in the
recipe picker. Where a default is nevertheless necessary because nobody
was asked — `trillian_session_create` without a recipe argument —, there now stands
`trillian-void` as a **named** nature (`DEFAULT_CONTROL_RECIPE`), not
as a moving target.

**Both follow-up recipes are derived by the bootstrap from the nature**, nobody
types them. The worker name earlier stood as a literal in the user loop prompt
("take `trillian-worker-void`") — that would have forced every new nature to
fork the prompt just for one word, and a model that makes a typo
spawns nothing. Now the prompt reads
`{{ params.workerRecipe }}`; it is derived in exactly one place
in Java.

## 3. Two-session architecture

```
Tenant: acme

  Session 1 — Control           Project: <the human's current project>
    Owner: human (session owner)
    Profile: foot / web  (bound connection)
    Engine: trillian-control
    Primary process: 'chat'
    Tools: task_enqueue + user_* control tools + user_activity

         │ task_request ProcessEvent (cross-session)
         ▼

  Session 2 — Trillian user  (system=true, headless)
    Project: _user__trillian-<nature>-<instance>  (hub of the account, with home pod)
    Owner: _trillian-<nature>-<instance> (service account)
    Engine: trillian-user
    Primary process: 'trillian-user-loop'
    Tools: project_list, process_spawn, cross_process_create,
           process_steer, process_status, process_history_text,
           peer_read_chat_memory, task_complete/failed/needs_input,
           schedule_* (own appointments), session_* (sessions in projects)

         │ cross_process_create(projectId=X, recipe=trillian-worker-void)
         ▼

  Worker process — per task, in the Trillian user session but with
  process.projectId = <target project>
    Owner: _trillian-<nature>-<instance>
    Engine: trillian-worker (Frankie fork, §4.3; recipe trillian-worker-<nature>)
    Tools: full worker toolset (doc_*, file_*, exec_*) +
           trillian_done (result, closes) / trillian_ask (question, parks IDLE)

  Conversation head — only MultiHead natures (§6f), one per discussion thread,
  in the Trillian user session
    Owner: _trillian-<nature>-<instance>
    Engine: trillian-head (Frankie fork; recipe trillian-head-<nature>)
    Tools: thread_get, thread_message_add, inbox_archive, task_enqueue,
           doc_* (read + write, bound to the hub), web/research
```

**Why two sessions:**

| Aspect | Sibling processes (rejected) | Two sessions (nature `void`) |
|---|---|---|
| Identity at runtime | `userId` from session = human — `_trillian-*` is a phantom | Trillian user runs as `_trillian-*` (own session owner) |
| Tool surface | Trillian inherits the foot connection from the human → can use `client_*` directly | Trillian user session is headless → `client_*` is structurally missing |
| Chat pollution | Worker replies leak into the human chat | Own session = own chat container |
| Permissions/audit | wrong identity, wrong writer | correct identity, correct audit trail |

## 4. Engine classes

### 4.1 TrillianControlEngine

- **Loop:** reply-style — drainPending → LLM turn → possibly tool calls →
  natural stop → IDLE. Wakeup on user input OR incoming
  task event ProcessEvents.
- **No structured action schema** (unlike Arthur/Eddie). Tools
  chosen directly by the LLM; saves tokens + prevents the DELEGATE
  funnel trap (Arthur's structured "DELEGATE" action type
  forced the LLM into the process_spawn indirection, which for Trillian is
  semantically wrong).
- **Engine role:** `trillian-control` — gates the control tools
  (`task_enqueue`, `user_*`).
- **Model:** alias cascade `trillian-admin:analyze,trillian:analyze,default:analyze,default:fast`
  (D9) — without set `ai.alias.trillian*` it falls back to `default:analyze`.
  Analyze tier primary, because Gemini Flash occasionally delivers finish=STOP with output=null with ambiguous tool sets.
- **Single retry on empty** in the loop logic against the Gemini quirk.

### 4.2 TrillianUserEngine

- **Loop:** endless-but-sleepy, Frankie-like pattern. drainPending →
  LLM → tools → repeat → natural stop = IDLE. No `_terminate`,
  no wallclock/idle-stuck safety nets (orchestrator, not worker).
- **`allowsCrossProjectSpawn=true`** — the Trillian user can spawn workers in foreign projects via
  `cross_process_create`.
- **`asyncSteer=true`** — Trillian control does not wait synchronously on
  the `task_enqueue` dispatch.
- **Engine role:** `trillian-user`.
- **Model:** alias cascade `trillian-<nature>:analyze,trillian:analyze,default:analyze,default:fast`
  (D9), resolved in the hub — where the loop runs. Before the start the
  model gate `trillian.allowed-models` checks (§6b).
- **One turn cluster-wide:** the home pod of the hub wakes the loop, but
  a turn can nevertheless start elsewhere — the bootstrap starts the
  loop on the pod of the control session, and a message that is
  routed while the hub stands between two holders is delivered
  where it arrives (the lane serializes only per pod). A **turn lease** (`trillian_wakeup_claims`, key
  `lease/turn/<tenant>/<loopId>`, TTL 30 min for dead holders) lets
  exactly one turn run; a pod without the lease leaves its inbox to the
  running turn, which looks once more after the release.

**Memory context and compaction.** Both Trillian engines (control + user) use the same `MemoryContextLoader` + `MemoryCompactionService` path as Arthur/Eddie/Ford/Frankie: `buildPromptMessages` appends `composeBlock(...)` (languages, agent doc, ARCHIVED_CHAT summary, RAG auto-inject) to the system prompt; `runTurn` calls `compactIfNeeded(...)` before the first LLM call and rebuilds the prompt on `compacted()=true`. Otherwise the `void` nature user loop under the `_trillian-<nature>-<instance>` service account would run autonomously over many turns and blow the context window / trigger bill shock. See `planning/archive/memory-compaction.md` §7 and `memory-knowledge-management.md` §10.

### 4.3 Worker engine: `TrillianWorkerEngine extends FrankieEngine`

- Own engine `trillian-worker` (since 2026-08-14), a **fork** of
  Frankie: Frankie's loop, tools, wallclock net and guard unchanged, only
  the consequence of `_terminate` differs (Frankie's seam
  `onWorkerTerminate`). Recipe `trillian-worker-<nature>` pins the engine.
- Full doc/file/exec tool surface plus two named exits:
  - **`trillian_done(summary, data?)`** — result, closes the worker
    (CLOSED/DONE, §11).
  - **`trillian_ask(question)`** — question, the worker **parks IDLE** with
    full context instead of closing; marker `trillianAskPending` on the
    process (deleted at the next turn start — the turn itself *is* the
    answer). The loop passes the question on via `task_needs_input` and
    steers the answer via `process_steer` into the **same** worker.
- Why engine instead of prompt: the model was to ask a question by natural stop
  and instead called `trillian_done` — closed itself,
  the answer found no recipient any more. In a
  tool-calling loop "end the turn without a tool" is the hardest
  instruction; an exit of its own as a tool is the robust form.
- The worker has `parentProcessId = trillian-user-loop.id` — the DONE event
  flows via `ParentNotificationListener` back to the Trillian user.

## 5. Task lifecycle

```
Human                 Control               Trillian user             Worker
  │  "task X"            │                       │                       │
  ├─────────────────────►│                       │                       │
  │                      │ task_enqueue(desc)    │                       │
  │                      ├──────────────────────►│ task_request event    │
  │ "On it."             │                       │                       │
  │◄─────────────────────┤                       │                       │
  │                      │                       │ cross_process_create  │
  │                      │                       ├──────────────────────►│ spawn
  │                      │                       │                       │ doc_list (in X)
  │                      │                       │                       │ trillian_done(summary)
  │                      │                       │                       │ → CLOSED (DONE)
  │                      │                       │ DONE event with       │
  │                      │                       │ enriched summary      │
  │                      │                       │◄──────────────────────┤
  │                      │                       │                       │
  │                      │                       │ task_complete(        │
  │                      │                       │    taskId, result)    │
  │                      │ task_done event       │                       │
  │                      │◄──────────────────────┤                       │
  │ "Done — N docs."     │                       │                       │
  │◄─────────────────────┤                       │                       │
```

Routing between sessions is Vancetope standard: `EngineMessageRouter`
dispatches by processId, crosses session/pod boundaries transparently.

## 6. Trillian-specific tools

| Tool | Role gate | Caller | Purpose |
|---|---|---|---|
| `task_enqueue(description)` | `trillian-control` | Control | Push a task into the user loop inbox |
| `user_status` | `trillian-control` | Control | Status + inbox depth of the user loop |
| `user_stop` / `user_continue` | `trillian-control` | Control | Pause/continue the user loop |
| `user_clear` / `user_reset` | `trillian-control` | Control | Clear inbox / soft reset |
| `user_attr_set(name, value)` | `trillian-control` | Control | Set a free-form attribute on the user loop |
| `user_attr_clear` / `user_attr_list` | `trillian-control` | Control | Delete / list all attributes |
| `user_activity` | `trillian-control` | Control | Live picture of the work side: running workers, inbox, next self-check, last lines — answer to "what are you doing right now?" (A1) |
| `user_project_request(projectId, …)` | `trillian-control` | Control | Request access to a further project |
| `task_complete(taskId, result)` | — | User loop | Task success to control |
| `task_failed(taskId, reason)` | — | User loop | Task failure to control |
| `task_needs_input(taskId, question)` | — | User loop | Escalation to control |
| `cross_process_create(projectId, recipe, name, goal, …)` | `trillian-user` | User loop | Spawn a worker in any project |
| `peer_read_chat_memory(processName)` | — | User loop | Observe a sub-worker live |
| `schedule_add` / `_list` / `_update` / `_remove` | `trillian-user` | User loop | Own lasting appointments in the hub (§6c) |
| `session_open` / `_send` / `_read` / `_list` / `_close` | `trillian-user` | User loop | Sessions in projects under own identity (§6d) |
| `trillian_done(summary, data?)` | — | Worker | Signal DONE + summary into chatLog |
| `trillian_session_create(initialMessage)` | — | external engines | Spawn a Trillian session by tool (without recipe argument: `trillian-void`) |
| `trillian_session_send(sessionId, message)` | — | external engines | Address an existing Trillian session |

**Mechanical safety net for task completion** (since 2026-10-14).
If the loop does not report a task even though its worker is done — observed
live: to the DONE of the worker it answered "Task … done, awaiting
more." and without a tool call —, the result never reached the client. The
loop engine therefore keeps books (`engineParams.taskWorkers`, worker → task,
entry-wise atomic): a turn that received **exactly one** task and
spawned **exactly one** worker links both (everything else is ambiguous
and remains the model's business). If the DONE/FAILED of a linked worker
arrives and the turn does not report the task itself, the engine reports it at the
turn end — DONE as `result`, FAILED as `reason`, text is the summary of the
worker — via the same path as the tools
(`TrillianInternalApi.concludeTask`, also used by `task_complete`/`task_failed`):
to the head that handed it over, otherwise to control. Applies to every
task, not only to conversations. A reported task loses its
link.

The second loss path: a turn that receives a task and ends **without
a single tool call** (live: "Worker spawned, awaiting result."
without `process_spawn`). The engine pushes in the same turn **one** hint
("spawning means calling a tool — act or report"); if again
no tool call comes, it reports the task as not taken over
(`task_failed`), instead of letting the client wait for a worker
that never existed.

In addition the generic `wakeup_in(seconds, label, payload)` /
`wakeup_cancel(correlationId)` in the user loop: the loop can have itself
woken later, instead of ending a turn without continuation. The
wakeup registry is **in-memory** — a brain restart discards planned
wakeups without a trace, and a `PAUSED`/`SUSPENDED`/`CLOSED` process swallows
them (otherwise expired ticks would pile up during an hours-long pause in
an inbox that nobody drains). It is thereby suited for polling over minutes
to hours; the standing agenda over days are the `schedule_*` appointments
(§6c).

**Visibility.** The role-gated tools stand in the base toolset of the
respective engine (`ENGINE_DEFAULT_TOOLS`) — a role-gated tool
that is missing there is invisible to the model, even if it is registered as a bean
and works via `invoke`. The E2E probe for it is
`TrillianToolSurfaceE2ETest`.

Where Vance itself knows the time, polling is the wrong form anyway:
`PermissionRequestEffect` notifies the requesting
process directly as soon as its access request has been decided —
no interval to guess, no LLM turn that states "not yet".

## 6a. Direct control: `//trillian`

The `user_*` tools do the same, but only if control happens to be
answering and chooses the right tool. The command channel is the way for
the **human**: deterministic, without tokens, and available while a
turn is stuck — i.e. exactly when one wants to look or stop something.

| Command | Effect |
|---|---|
| `//trillian` / `//trillian info` | State picture: control (status/session/nature, head axis `heads` of the resolved nature — `single`/`multi`, §2), worker (account name, status, inbox depth, attributes), list of running task workers with **target project** and age |
| `//trillian queue` | Content of the worker inbox: per entry kind (`task_request` / `task_done` / …), taskId, shortened description, age |
| `//trillian task <description>` | Enqueue a task directly, without control LLM |
| `//trillian stop` | Worker loop to `PAUSED` |
| `//trillian continue` (alias `resume`) | back to `IDLE` + wake the lane |
| `//trillian clear` | discard waiting **task requests**, result events stay |
| `//trillian clear all` | discard the whole inbox, results included |
| `//trillian attr` | List the attributes of the worker |
| `//trillian attr set <name> <value>` | Set an attribute — the rest of the line is the value, no quoting needed |
| `//trillian attr del <name>` / `attr clear` | remove a single attribute / all |

**The queue is no task list.** In the engine inbox of the worker, next to waiting `task_request`s, lie also the result events
(`task_done`, worker replies) that the loop picks up on the next turn and
reports to control. A blanket clearing would thus
throw away finished work: the loop never learns the result, and the task stays
open forever. Therefore `clear` separates the two, and `queue` shows the kind
per entry — one sees before deleting what one hits.

**`task` makes the user loop individually testable.** It otherwise hangs on
control: if the chat LLM does not formulate the task or its
provider call hangs, the loop never gets its turn. The command enqueues via
the same `TrillianInternalApi.enqueueTask` as `task_enqueue` — a
task posed by hand cannot be distinguished from one posed by control;
the difference is only who formulates the text (control
with follow-up question discipline, or the human literally).

**Lane semantics.** The handler reports `runsOnLane() = false`. Every
subcommand reads or targets the **peer**, never the addressed
control process; mutations serialize on the **peer lane** (in
`TrillianInternalApi.pausePeer` / `resumePeer`). Waiting on the control lane
would be the wrong way round: a stop that stands behind the turn it
is meant to interrupt is no stop. See
[engine-commands](engine-commands.md) §5.

**`pausePeer` does not wait on the peer lane either.** It immediately sets the
out-of-band `requestHalt` flag and only enqueues the `PAUSED` write
— without a join. That is the difference between "takes effect in the
running turn" and "takes effect after the running turn": both Trillian engines
read `OrchestratorInterrupt.probe(...)` in the loop head, so see the flag
mid-turn and exit at the next safe boundary. The
enqueued lane task afterwards writes `PAUSED` and clears the flag — the same
form as `SessionLifecycleService.pauseActiveInSession`, only without the join.
Waiting on the lane would mean waiting for exactly the turn one is aborting.

`pausePeer` is idempotent: a peer that is already `PAUSED` or `CLOSED` is returned
unchanged. The counterpart `resumePeer` clears the halt flag
**always**, even if the status was not `PAUSED` — a pause that never reached
a turn leaves it standing, and a resume without clearing would give the peer
a turn that exits again at its first loop head check.

**One implementation, two entrances.** Command handler and
`user_*` tools call the same `TrillianInternalApi`. Anything else
drifts apart, and then one debugs the control instead of the matter.

**No ESC substitute.** ESC / `/pause` act per session
(`pauseActiveInSession` → `findBySession`) and do **not** reach the
peer session — that is intentional: the recipes set
`onIdle: NONE` and the bootstrapper pins the same daemon policy, because
the worker *should* continue to run while the human is currently doing nothing. A
control cascade across the session boundary would destroy this property
and incidentally control a foreign, differently owned session. The
lifetime cascade on session close (§9) is unaffected — it is
lifecycle, not control.

## 6b. Insights view and kill switch

The web insights surface sees every Trillian of the tenant as a **pair**
and can stop/continue the user loop. Read and write are
deliberately separated: the read surface (`InsightsAdminController`) stays
read-only, the two mutations lie on an admin controller of their own
(`TrillianLoopController`) — the read-only guarantee of the inspector should
stay readable as a property.

| Endpoint | Effect |
|---|---|
| `GET /brain/{tenant}/admin/trillian` | State picture per pair: control (session, holding user + title, process status/nature), worker (account + title, session, status, last run, inbox depth, attributes), task workers, pending inbox, `loopsEnabled` |
| `POST /brain/{tenant}/admin/trillian/{controlProcessId}/pause` | Worker loop to `PAUSED` — the same semantics as `//trillian stop` |
| `POST /brain/{tenant}/admin/trillian/{controlProcessId}/resume` | back + lane wakeup — like `//trillian continue` |

The view is the **read twin of `//trillian info`**: the same sources
(`TrillianInternalApi.findPeer` / `snapshotPeerState` / `readAttributes` /
`listPending` / `listTaskWorkers`), but typed DTOs
(`TrillianInsightsDto` + subtypes in `vance-api`) instead of rendered maps.
The definition "which processes are task workers" (not the loop itself,
not `CLOSED`, target project visible) lies exactly once in
`TrillianInternalApi.listTaskWorkers` and is read by command and view
together. pause/resume run via `TrillianInternalApi.pausePeer`/
`resumePeer` (lane opt-out as in §6a) and answer with the **freshly
read state of the pair** — the row is replaced instead of reloading the whole
list. Addressing via the **control process** Mongo id,
gate `Action.ADMIN` on the session.

**Two gates on the user loop**, both relaxed by default and self-healing
(suppressed loop → the next control turn tries again to build, the
control conversation says once why and stays fully operable):

- **Model gate** `trillian.allowed-models` (default `*`): the loop identity
  runs only on released models. Resolved hub
  (`_user_<trillian>`) → project → `_tenant`, **without** think-process scope —
  a `setting_set` must not open its own gate. The first
  **non-empty** value wins: an empty value (e.g. a field emptied in the setting form) is skipped, so that it does not silently open a tenant restriction
  to `*` — lifting it for a project works only with an explicit `*`.
  It is set via the setting form `agent-model-allowlists`, together
  with `wowbagger.allowed-models`.
- **Self-check beat** `trillian.wakeup.ladder` (default `10,20,40,60`) and
  `trillian.wakeup.night-minutes` (default `120`): how often a quiet loop
  looks in — per Trillian via the same cascade (hub project overrides
  tenant). Details and the immediate wakeup on a conversation contribution:
  [trillian-nature-adam](trillian-nature-adam.md) §7.
- **Kill switch** `trillian.enabled` (default on): `false` means **no new**
  user loop starts. Checked in `TrillianSessionBootstrapper.doBootstrap`
  **before** any minting (no account, no home, no session, no loop
  remain) and fail-fast in the tool `trillian_session_create` (before the
  session create, `ToolException`). The same cascade, the same scope ban.

**Running loops are never affected.** Both gates block starts; stopping
happens individually — `//trillian stop`, the pause endpoint, or stop/force stop
from [session-lifecycle §12.1](session-lifecycle.md). A global toggle
kills no foreign, possibly nearly finished work. `loopsEnabled` in the view
answers with the same cascade "would a new loop be allowed to start?" — so
not "is something running right now", but "will the next turn build a
loop".

## 6c. Appointments and standing goals (A4, A5)

A Trillian has a calendar of its own: one YAML per appointment under
`_vance/trillian/schedules/<name>.yaml` in the **hub** — survives restarts
and comes back as a `[schedule_due]` line in the `<self-check>`. Deliberately
**not** `_vance/scheduler/` (there Ursa loads its runs) and **not**
Ursa as an execution path: Ursa is only a semantics reference.

- **One concept:** `due` (ISO-8601) + optional `next` (`30m`, `2h`, `1d`,
  floor 5 min). After firing, `next` computes **from now** (D10) —
  missed appointments never materialize, nothing piles up.
  Without `next` a one-shot: fires once (also caught up) and sets
  itself to `enabled: false`.
- **Names** are a path segment (`[a-z0-9][a-z0-9_-]{0,63}`) — a `/`
  would have put the appointment into a subfolder whose name the store
  cannot write back; the appointment would then fire on every wake.
  Hand-edited documents: an unquoted timestamp
  (YAML 1.1 date) is read, an incomputable `next` makes the entry
  ineffective instead of permanently firing.
- **Beat independent of the ladder.** The self-check ladder
  (10/20/40/60 min, measured in silence) says when the loop looks
  around; the **schedule mark** (`engineParamOverrides.trillianNextScheduleAt`
  = earliest active `due`) says when an appointment is due. The
  heartbeat fires appointments in the scan grid (≤ 1 min) — also while a
  worker runs and the ladder is therefore off. The mark is written by the
  `schedule_*` tools and the delivery; a missing mark is computed by the
  heartbeat, and every ladder wake recomputes it (so that hand-edited
  documents are noticed too).
- **Delivery:** exactly the **reported** appointments are advanced
  — not "what is due now" (a one-shot that became due in between would otherwise be
  switched off unseen), individually, so that one broken entry does not hold the others back.
- **`[bored]` (A5), opt-in per nature** (`TrillianNature.acceptsBoredFindings`,
  today `adam`): after an hour of silence and with standing goals in
  `_vance/trillian/goals.yaml` the self-check carries a `[bored]` line —
  the loop deliberately spends idle tokens on a small step.
  A watchdog nature stays with empty-discard.
- **`goals.yaml` is written by the human.** The Trillian is MEMBER (§8), `_vance/`
  is only readable for it (project ADMIN needed); a SYSTEM write path like for appointments and
  attributes deliberately does not exist for goals.

Doctrine for the model: manual `trillian-schedules`, hook in the loop prompt.

## 6d. Sessions in projects (A6, D6)

Instead of spawning a worker, the loop can **go** into a project and
talk to the agent there (flavor 2): `session_open`
creates a session in the target project — **owner = the Trillian account**,
never `system=true`, client name `trillian-session:<mode>:<account>`.

- **Own sessions, proven by the owner.** The client name is a
  claim (a WS client sets it freely at the handshake), the owner is the
  proof: every place checks `session.userId == <account in the name>`. A
  human who names their session after a Trillian achieves nothing.
  The home session of the loop carries no marking — `session_close`
  cannot end the own loop.
- **One stay per (project, recipe):** a second `session_open`
  delivers the open session (`status: reused`). Idleness ends it:
  `onIdle SUSPEND` after 4 h, `onSuspend CLOSE`.
- **Rights:** `START` in the target project on opening, `EXECUTE`/`READ` on the
  session on **every** `session_send`/`session_close`/`session_read` —
  a withdrawn membership also ends the steering.
- **Addressing like a human:** `session_send` prepends `@ai`; a
  message that begins with `@<person>` lands only in the chat, the engine
  does not run. Delivery via the `EngineMessageRouter` (cross-pod).
- **The strength of collaboration is decided by the nature** (`sessionCollab`, default
  `JOIN`) on opening; the mode stands in the client name. `JOIN` and `SOLO`
  (private, `allowMultipleClients=false`) flow back, `WATCH` does not.
- **Return flow** (`TrillianSessionReplyListener`): the answer of the
  chat process and lines of **humans** become the
  `<session-reply session from>` event; not forwarded are
  interim notes, worker lines, own messages and lines without
  sender. The target is the **currently living** loop of the account (the loop
  is fluid, D1); several lines before the next turn are drained
  together. The text is foreign and is rendered with «…» and origin hint.
- **End:** if the control session closes, the lifecycle hook closes all
  open sessions of the account along (§9).

Doctrine for the model: manual `trillian-sessions`, hook in the loop prompt.

## 6e. Way of working "operator" (P7)

The recipe fixes the tool surface, the nature the doctrine — the turn
chooses no way of working. `trillian-operator` is the same nature `void`,
but pins via `params.userRecipe` the loop `trillian-user-operator`,
which additionally carries the `foreign_*` document tools (`foreign_project_list`,
`foreign_doc_list|search|read|copy`): small cross-project jobs ("look
it up", "bring the document over") the loop does itself, longer ones
continue to go to workers. Writing *in* a foreign project stays with the worker,
which has rights and context there.

## 6f. Conversation heads (MultiHead, nature `colin`)

A MultiHead nature answers every **discussion thread** that is addressed to
its account with a conversation head process of its own —
the loop stays free of foreign conversation texts. Plan and decision history:
`../../planning/archive/trillian-exposure.md` (phase 1 and 2 implemented; the door to the outside:
[trillian-exposure](trillian-exposure.md)).

**What a conversation is** (`TrillianHeadService.isConversation`): an open
thread with the tag `discussion` (`MaximegalonService.TAG_DISCUSSION` —
set by every discussion opener: `POST /inbox/discussions`, the
agents door), which is no ask and carries no effect. A notification
that only lands on the Trillian's desk — a shared document, a
process output, a scheduler note — often carries a body, but was
not opened to be answered: no head, no sweep, no
conclusion. Without this boundary every notification would cost a head slot and
a model call and answer "system". The opening contribution of a
body-only thread (the form of every opener) counts as a contribution — for the
listener as for the sweep (`TrillianHeadService.openerOf`).

```
Contribution in thread T (not by the Trillian itself)
  → MaximegalonMessageEvent / MaximegalonCreatedEvent
  → TrillianThreadListener: conversation? MultiHead? live loop?
  → TrillianHeadService.ensureHead(loop, nature, T)
  → EngineMessageRouter → head for T: <thread-message …> as turn input
  → Head: reads/writes hub documents, researches, task_enqueue for long-runners
  → Turn end: the answer is posted into T (onNaturalStop)
  → Farewell of the counterpart / agent_close / idleness → T archived
  → Sweep closes the head (one place, all causes)
```

- **The head is an engine of its own: `TrillianHeadEngine extends
  FrankieEngine`** — the same fork as the per-task worker
  (`TrillianWorkerEngine`, §4.3): Frankie's loop form (drainPending → LLM →
  tools → natural stop → IDLE, no termination tool), with the
  conversation surface instead of the work surface. Five seams of the fork,
  none touches Frankie's protocol (Frankie's side: [frankie-engine](frankie-engine.md) §Derivations):
  - **Surface and role.** `allowedTools()` is the surface of the head:
    the conversation (`thread_get`, `thread_message_add`, `inbox_archive`), the
    **hub documents** reading (`doc_list`/`find`/`count`/`grep`/`read`/
    `info`/`summary`, `pdf_read`) and writing (`doc_write`/`edit`/
    `append`/`replace_lines` — the same as the Trillian workers; rights are
    those of the account, MEMBER, so never `_vance/`), **research** (`web_fetch`,
    `web_search`, `research_*`), `task_enqueue` plus discovery and
    scratchpad. The head looks things up itself — the live test (2026-10-14)
    showed that a head that has to delegate for every lookup does not find the
    handover and declines. Not included: `exec`/`file`,
    and **deliberately no worker pool** — that carries `process_list`/`stop`/
    `steer`, `inbox_list` and the `wakeup_*` tools, and the head lives in the
    loop session next to the loop and all other heads: a counterpart must
    neither list nor steer nor stop them and list no other conversations.
    Only control can do that.
  - **The boundary is the Trillian, not the head** (decided 2026-10-14).
    A head is a face of the Trillian, no actor of its own: it acts
    with the rights of the Trillian account, and all conversations — also
    those of foreign counterparts of other heads — are conversations of this account. The
    thread tools therefore check the right of the account, **not** whether the
    `threadId` is the head's own thread; a foreign thread
    is reached by a head only via a known id (no `inbox_list`). Likewise it
    reads the whole hub **including `_vance/`** (journal,
    `goals.yaml`, `exposure.yaml`, attributes) — deliberately, the content counts as
    uncritical toward the counterpart. Only writing is protected:
    `_vance/` via R4, and the standing instructions therefore lie under
    `_vance/trillian/agent.md` (recipe param `agentDocument` in all
    Trillian recipes, [agent-document](agent-document.md)) instead of in the
    hub root — a head is MEMBER on the hub and must not rewrite
    what loop and worker follow. The head prompt does not mention these boundaries:
    a rejected write action is answer enough for the head.
  - **Bound to the hub**
    (`ThinkEngine.confinedToOwnProject()`): the Trillian is MEMBER on the
    project of its human (§8) — a `projectId` argument or a document id
    outside the hub is **rejected** ("out of reach"), not silently redirected to
    the hub: otherwise the model reports the foreign project as empty (observed
    live). An active project slot is ignored
    (`EddieContext.resolveProject` / `requireReadableById`). Sub-processes
    keep the silent redirecting — there it is hallucination protection, no boundary. For work that runs long, `task_enqueue` to the loop remains. No
    `user_*`. The role is
    `trillian-task-requester`, **not** `trillian-control`: `task_enqueue`
    is gated on the requester role that control and heads share; the
    control role would release the `user_*` control, and an
    `allowedToolsAdd` in the head recipe could then actually fetch it.
  - **Prompt.** Own engine prompt `_vance/prompts/trillian-head-prompt.md`
    (conversation doctrine: the answer is the turn conclusion, asking
    back allowed, working oneself, handing over long-runners by task, conclusion by the
    counterpart) instead of Frankie's worker prompt — which says
    "no chat partner, no follow-up questions", and a recipe `promptPrefix`
    can only append, not take back. In addition the engine appends
    `TrillianNature.headSystemAddendum(head)`: on the MultiHead side
    `final` = shared persona (the attributes of the loop, read via the peer link)
    + `headPromptAddendum` of the nature. Control never gets head text.
  - **Rendering.** Contributions as `<thread-message>` with provenance/«…»,
    task results with full `result`/`reason`.
  - **Persistence** of the steer messages as chat history (§10 contract — a
    conversation lives across turns, a worker task is turn-local).
  - **The answer is the turn conclusion** (`onNaturalStop`, since
    2026-10-14). If a head turn ends with text, the engine posts it as a
    contribution of the account into the thread — once (if the same text already stood there since the
    last message of the counterpart, via `thread_message_add`,
    not again) and always without reasoning markup
    (`LlmResponseSanitizer.stripUnconditional`, also an orphaned
    `</think>`), because the thread goes outward. `thread_message_add`
    stays for intermediate states. Occasion live test: answers that the model
    wrote as plain text — the natural turn conclusion — reached
    nobody; the reminder ladder caught that only after minutes.

  **Conclusion: the counterpart ends the conversation.** Answers or a
  completed task do not end it; the head archives only on a
  farewell signal of the counterpart (or `<thread-conclude>`), everything else is
  closed by the inactivity sweep. Observed live: a head that is told "when the
  matter is done, archive" archives after the first
  answer — the next question then runs into "conversation archived".

  The recipe `trillian-head-<nature>` pins only engine, nature and model
  and classifies the worker-deferred built thread tools with
  `allowedToolsAdd` to *primary* (the same pattern as adam's loop recipe).
- **One head per thread, in the hub, in the loop session.** The join is the
  `engineParams` marker `trillianHeadThread`. Name `trillian-head-<threadId>`,
  for every further head of the same thread `-2`, `-3`, … — names are unique per
  session, **also for CLOSED processes**; a thread whose head has
  died (force stop, crash, thread reopened) thus gets
  a new one instead of an eternal collision. The name is deterministic from
  the session state: two pods that serve the same thread at the same time
  collide at the unique index, the loser reads again and takes over the
  head of the winner — the contribution in hand is not lost.
  A head limit per Trillian (`TrillianNature.headLimit()`, default 5) limits
  parallel conversations — the exposure config may lower it, never raise it (it
  is the barrier against costs and thread flooding); head model gate like that of the loop
  (`trillian.allowed-models`).
- **Task return flow: results go to the client.** `task_enqueue`
  carries the own process id as `replyTo` — unless it is the peer of the
  loop (control): its results go there anyway. The loop
  records the assignment on drain (`engineParams.taskReplies`);
  `task_complete`/`task_failed` consume it, `task_needs_input` only reads
  it (the task is not at an end, its result must still find the head). A head gets the result as a `<process-event>` (with full
  `result`/`reason`) and writes it into the thread. If a head closes,
  it takes along the addresses that still point to it — a late
  result then falls back to the peer.
- **Write discipline on `engineParams` of the loop.** Two lanes write
  the same process: the loop (`taskReplies`) and control (`attributes` via
  `user_attr_*` / `//trillian attr`). Both therefore write **only single
  entries atomically** (`ThinkProcessService.setEngineParamEntry` —
  `$set`/`$unset` on `engineParams.<key>.<entry>`), never the whole map
  back; a whole-map write would roll back the change of the other lane.
- **Head and thread end together.** The sweep (`TrillianHeadSweepTick`,
  home pod of the hub, standard beat 60 s) is the **one** closing place for
  heads: a thread that is archived (by the head itself, by the
  counterpart, by a human, by the sweep) takes its head along —
  deliberately **not** via archive event, because the head that archives in the turn
  would be closed in the middle of the turn. In addition the mechanical ends:
  unanswered contributions get after `vance.trillian.head.reminder-after-ms`
  (default 5 min) a follow-up round (`reminder=true`), after `fallback-after-ms`
  (default 1 h) a fixed fallback contribution; the message limit closes at
  ~480 with a nudge and ~495 mechanically (hard wall stays `MAX_MESSAGES` = 500);
  **idleness** is closed by the sweep with a farewell contribution: nothing owed
  (the last message is from the Trillian), the head is not running
  (RUNNING/INIT), none of its tasks is open in the loop (`taskReplies`),
  and since the last activity — last contribution or last head turn,
  whichever was later — the window has expired
  (`vance.trillian.head.idle-ms`, default 1 h; per Trillian `idleMinutes` in
  the exposure config). Measured at the head, not only at the thread: whoever works
  for an hour or waits for their loop is not empty, even if
  nobody writes. An owed contribution runs first through follow-up round and
  fallback; its post starts the window. Heads have no
  wakeup tools — appointments are the loop's business.
- **Conversations without a head.** An open thread with an unanswered contribution
  and without a living head (rejected on arrival at the head limit or model gate,
  head died, contribution came while the loop lay — also an
  unanswered body-only opener) is
  redelivered every round — a freed slot picks it up. If that does not succeed by the end of the reminder window, the sweep declines in the thread
  ("cannot take this conversation right now, please try again later") — the
  counterpart never waits for silence; if it writes again, it starts anew.
- **`headConcluded`: once per conversation, with the real cause.**
  `COMPLETED` (head or human archived), `LIMIT`, `INACTIVITY`,
  `ACCOUNT_ENDED`. If the sweep ends a conversation with a head, it sets the
  cause **before** archiving as an override marker (`headConclusion`) on
  the head; the closing round reads it and reports. A conversation without a head
  has no closing round and reports directly on ending. A thread in which
  the Trillian was never involved (headless, archived by hand) reports
  nothing.
- **Trillian end archives open conversations along.** The lifecycle hook
  closes for MultiHead natures every open conversation thread with a
  farewell contribution, before account and hub fall — the counterpart should
  not write into a thread that nobody reads any more. The heads are by then
  already dead with the cascade of the loop session (without closing round),
  therefore this path reports `ACCOUNT_ENDED` itself, once per thread. SingleHead threads
  are human matters and stay untouched.
- **Heads are no task workers** (`listTaskWorkers` filters them): they are
  the Trillian in conversation, not the Trillian at work.
- **Delimitation from `inbox_unread`:** that is SingleHead behavior (adam §7).
  The loop of a MultiHead nature has neither thread tools nor thread
  findings — a thread that arrived at head and loop would be answered
  twice.

## 7. Cross-project mechanics

The Trillian user can spawn workers in foreign projects via
`cross_process_create(projectId, …)`. Mechanics:

1. The tool validates: `projectId` exists in the tenant + is not
   SYSTEM.
2. The tool dispatches via `ActionExecutorRegistry` with `TriggerContext.
   sessioned(tenantId, projectId=TARGET, …)` — overrides
   `ctx.projectId()` in the action path.
3. `SpawnActionExecutor` calls `ThinkProcessService.create` with
   `projectId=TARGET`. Precondition: the engine must
   declare `allowsCrossProjectSpawn=true` — the Trillian user does.
4. The spawned worker has `process.projectId=TARGET`,
   `process.sessionId=Trillian user session.id`.

**Unlike Eddie:** Eddie's `DELEGATE_PROJECT`/`STEER_PROJECT`
run via structured action schema and create a NEW session
in the target project. Trillian's `cross_process_create` is a direct
tool without a structured action funnel, and the worker lands in
Trillian's own session with projectId override — no new
session lifecycle per task. Consequence: fewer sessions in the tenant, all
workers of a Trillian held together under one session,
parallelizable.

## 8. Bootstrap

`TrillianSessionBootstrapper` is called by `SessionChatBootstrapper`
after the chat process was created, and — because the loop
is fluid (D1) — at the head of every control turn and every `//trillian`
command (`ensureUserLoop`). Trigger:
`process.thinkEngine == "trillian-control"` (nature-agnostic).

**Serialized per control process, cluster-wide:** a bootstrap lease
(`trillian_wakeup_claims`, `lease/bootstrap/<tenant>/<controlId>`, TTL
2 min for dead holders). Whoever does not get the lease leaves the build to the
holder. Under the lease the control process is **read fresh** — a
copy from before the waiting would not carry the wiring that the holder
has written in the meantime.

Sequence — everything that can reject, **before** minting:

1. **Kill switch** `trillian.enabled` (§6b). Off → loop suppressed,
   nothing created.
2. Nature from `controlProcess.engineParams.nature` (default `void`).
3. **Adopt the account or choose a name.** If a process
   of this session carries a `trillianUserName` and the account still exists,
   it is reused (reactivation, rebuild of the fluid loop).
   Otherwise a fresh name **`_trillian-<nature>-<instance>`** (four
   random digits; free means: no account **and no hub** of this
   name — an incompletely swept hub would otherwise be inherited). Only
   choose, write nothing yet.
4. Resolve the user recipe (`params.userRecipe` or `trillian-user-<nature>`) via
   `RecipeResolver.applyDefaulting`.
5. **Model gate** `trillian.allowed-models` (§6b): model resolved in the
   future hub, allowlist via hub → control project → `_tenant`.
   Rejected → loop suppressed, announced once, **nothing minted**.
6. Resolve the engine of the user recipe.
7. **Minting** (only with a fresh name): `createServiceAccount`, title
   `Trillian <nature>-<instance>`; the name is written **immediately** onto the
   control process — if something fails afterwards, the
   next attempt adopts this account instead of minting another.
8. **Hub** `ensureHome` → `_user__trillian-<nature>-<instance>`; after
   creating the loop re-derive `ownerRequired` (a living loop is
   waiting work) and place the hub here (`bring`; if another pod already holds it,
   that one wakes).
9. **Seed authority** — `RoleBootstrap.grantProjectMember(tenant,
   controlProject, account)`, on **every** bootstrap (idempotent; an
   attempt that died between mint and seed would otherwise leave an
   account without a right). Scope deliberately only the control project; further
   projects by request (§13). **MEMBER, never ADMIN** (since 2026-10-14): a
   Trillian works in the project of its human, it does not administer it —
   ADMIN would mean granting members and rewriting `_vance/`, and a
   Trillian is steered by agents, from exposure on also by counterparts.
   Re-seeding lowers the ADMIN that earlier versions seeded; a role set deliberately by a human it leaves standing. On
   its own hub the Trillian as a service account is likewise MEMBER
   ([permission-system](permission-system.md) §3.1) — its stores (attributes, journal, schedules)
   write as `WriteReason.SYSTEM`.
10. Loop session in the **hub** — owner = account **name**, profile
    `headless`, `system=true`, daemon lifecycle.
11. Primary process `trillian-user-loop`, `parentProcessId =
    controlProcess.id` (cross-session parent); carried attributes
    (`carriedWorkerAttributes`, otherwise `Nature.initialAttributes`).
    If the create fails on a duplicate process, the just-created empty
    session is deleted again.
12. Wiring in `engineParams` of both processes (`peerProcessId`,
    `peerSessionId`, `trillianUserName`).
13. **Announce identity in the control chat** — persistent ASSISTANT
    row with account name and hub. Best-effort.
14. Start the user process on its own lane.

**Rebuild of the fluid loop** (`ensureUserLoop`): if the loop process or
session is dead, the attributes of the old loop are parked and the
wiring removed — **in one** write (two writes
from the same copy had deleted the parked attributes again) —, then the
sequence above runs with adoption. Errors here do not leave the control turn
hanging on `RUNNING`; `//trillian` names the reason when the loop is suppressed.

## 9. Cleanup lifecycle

**Lifetime = control session (D1).** `TrillianSessionLifecycleHook`
(§9a) removes the Trillian on **closing and on deleting** the
control session completely, in this order:

1. Close the loop session (`closeWithCascade`) — the processes run *as*
   the account and must end before it.
2. Discard the stored attributes of the nature (`accountDiscarded`).
3. Withdraw roles (`RoleBootstrap.revokeAll`) — a role must not outlive
   its subject, even if the account is already gone.
4. **Close all open sessions of the account** — also those opened via
   `session_open` in foreign projects (§6d).
5. **Sweep the hub** via `TrillianHubSweeper` (`UserHubSweeper` SPI): close
   living sessions of the hub, then run **every `ProjectDataHandler`** on
   the hub, the project document only afterwards and only if
   all got through. Deleting only the project document (formerly:
   `ProjectService.deleteUserHub`) left schedules, goals, settings,
   loop session and chat lying under the hub name — inherited by the next
   Trillian of the same name. The sweeper is the **named exception** to
   "the brain calls no maintenance handlers": the gate is the closing of the
   session by the human, narrowly bounded by the **form** (it refuses everything
   except `_user__trillian-…`).
6. **Delete the account** — only if the hub is gone. Otherwise it stays as a
   name reservation until a repeated run (or `user delete`)
   finishes sweeping the hub.

Archiving the control session only pauses (account and hub stay,
§9a). The end of a Trillian via **project deletion** (anus
`project delete`) runs via `TrillianProjectDataHandler` (order 50): it
first sweeps per account its hub via the same `UserHubSweeper` (implemented
in the shell via `ProjectMaintenanceService.deleteUserHub`) and
deletes the account only if the hub is gone — otherwise the account stays,
the handler reports the run as incomplete, and `user delete` on the
account is the repair path.

### 9a. Session lifecycle cascade

The process status is the wrong hook for something that hangs on the
**session**: every path that ends a session without setting exactly
this process to CLOSED bypassed the cleanup
silently — a deleted control left the worker session with
ChatMessages, processes and memories behind as a shell (invisible, because
`system=true`).

`TrillianSessionLifecycleHook` therefore implements the generic
[`SessionLifecycleHook`](session-lifecycle.md) and takes the
worker session along:

| Control | Worker session | Service account |
|---|---|---|
| closed | closed | **deleted**, hub swept (§9) |
| archived | **archived** | **stays** (with hub) |
| reactivated | old deleted, new built | **the same** (adoption, §8) |
| deleted | **hard deleted** | deleted, hub swept |

The loop session itself is **fluid**: if it is closed or
archived without the control session ending, the next
control turn rebuilds it with the same account (§8) — its end removes
nothing.

**Attributes travel along.** They lie in the `engineParams` of the
worker **process** (§10a) — Mongo-persistent, thus survive restart,
pod switch and the archiving itself. Only reactivating deletes the
old worker session and thereby its carrier. The hook therefore rescues them
beforehand onto the closed control process
(`engineParams.carriedWorkerAttributes`), and the bootstrap sets them on
adoption onto the new worker — and clears the intermediate store again,
so that no outdated persona resurrects.

**The account survives archiving** — archived means put away,
not thrown away. A Trillian that comes back with a different identity, without
attributes and without rights has not come back.
The flip side: an archived Trillian continues to hold its project memberships
although nobody uses them (visible via `role_list`); whoever wants to
get them back **deletes** the session instead of archiving it.

**Recursion protection via the engine, not via the wiring.** The
hook becomes active only on a session that has a process with the engine
`trillian-control`. The wiring is not suited for that: **both**
sides carry `peerSessionId`, each pointing to the other (the
bootstrap sets it in §8 step 6 on control *and* user loop). Whoever
keys on that sends the deletion back and forth between the two sessions
until the stack is full — observed as `StackOverflowError` on the first
reactivate — and on the way lets the worker side delete the shared
service account, because `trillianUserName` also stands on both.

Nature `void` remains ephemeral insofar as the account is bound to *its* session
— beyond its end it does not exist. Across
brain restarts, pod switches and archiving it is on the other hand preserved
(§10b).

## 10. ProcessEvent persistence

Both engines (`TrillianControlEngine`, `TrillianUserEngine`)
persist **all** non-UserChatInput SteerMessages
(ProcessEvent, Reply, ToolResult, ExternalCommand) as USER role in
`ChatMessageDocument`. Background:

Without persistence a ProcessEvent lives only in the current lane turn
(as an extras list). After natural stop it disappears. With
multi-turn correlation — task_request (turn N) ↔ worker reply
(turn N+M) — the LLM can no longer find the `taskId` in N+M.
Persisting makes the XML-rendered event markup a lasting
part of the chat history that the LLM sees as context in every turn.

`SteerMessage.Reply` (worker natural stop) and
`SteerMessage.ProcessEvent` (terminal DONE/FAILED) are
rendered differently (`<worker-reply …>` vs.
`<process-event type="done" …>`) — both are explained in the
Trillian user prompt as valid task result signals.

## 10a. Trillian user attributes (free-form)

Control can set via `user_attr_set(name, value)` arbitrary
key-value pairs on the Trillian user loop process. Storage:
`process.engineParams.attributes` (`Map<String, Object>`) — at
runtime for **every** nature, also for `adam`. What distinguishes the natures
is the **durability** (§10a, "durability").

The active `TrillianNature` decides how the attributes are interpreted. Nature
`void` does both:

- **`userPromptAddendum(process)`** — renders
  `process.engineParams.attributes` (= the own attributes of the
  user loop) as a markdown block into the user loop prompt.
- **`controlPromptAddendum(process)`** — follows
  `process.engineParams.peerProcessId` to the user loop and renders
  the **same** attributes also in the control prompt.

Thereby control + user loop behave **consistently**: if the human sets via
`user_attr_set(persona="witty Swabian …")`, both control's chat answer and all spawned workers speak
in the style of this persona. Storage stays single source of truth on the
user loop; control reads cross-process via peer lookup.

**Writing only entry-wise.** `user_attr_set`/`_clear` and
`//trillian attr` write every attribute as a single atomic entry
(`engineParams.attributes.<key>`, `ThinkProcessService.setEngineParamEntry`),
never the whole `engineParams` map back: the loop writes into the same
process from its own lane (`taskReplies`, §6f), and a whole-map write
of one side would roll back the change of the other. The nature gets
in `attributesChanged` the map as it stands in Mongo after the write.

Render example (the same markup on both sides, only one word
of context different):

```markdown
## Attributes (currently active on this Trillian)
- **persona:** witty Swabian who speaks only Swabian
- **language:** German
- **tone:** matter-of-fact
```

Nature-A+ can read the same map as a typed persona schema
(trait vector, mode default, token budget hint), as a memory cascade
source for reflection phases, or as a routing hint for sub-worker
recipe choice. The convention of the attribute names lies with the control
LLM — the nature doc recommends well-known names per nature. And yes:
nature-A can **decide differently** whether control should also see the attributes
(e.g. if control, instead of answering itself, only delegates)
— the hook is overridable.

Tools: `user_attr_set` / `user_attr_clear` / `user_attr_list`,
all engine-role-gated on `trillian-control`. API:
`TrillianInternalApi.setPeerAttribute` /
`clearPeerAttributes` / static `readAttributes(process)`.

### Nature-specific: durability, character, reflection

How a nature deals with the attributes is its decision and
not that of the framework. Nature `void` holds them in `engineParams`, where they die with
the process rows. Nature-A `adam` gives every Trillian a
character, stores the attributes as a document and keeps a
reflection journal — all via the hooks below, without the engine
knowing about it.

Described completely in **`specification/trillian-nature-adam.md`**.

The hooks that the framework offers for this:

| Hook | Who calls | What for |
|---|---|---|
| `callName(attributes)` | Bootstrap (greeting) | Call name, default `"Trillian"` |
| `initialAttributes(tenant, project, account)` | Bootstrap, if nothing was passed | Start values for a fresh worker loop |
| `attributesChanged(worker, attributes)` | `TrillianInternalApi` after every mutation | Establish durability |
| `taskConcluded(worker, taskId, outcome, summary)` | `dispatchTaskEvent`, only `done`/`failed` | Learn from a conclusion |
| `accountDiscarded(tenant, project, account)` | `TrillianSessionLifecycleHook`, before account deletion | Release everything that lies under the name |
| `controlPromptAddendum` / `userPromptAddendum` | Both engines per turn | Prompt overlay |
| `headSystemAddendum(head)` → `headPromptAddendum(head)` | Head engine per turn (MultiHead only, §6f) | Persona + nature text in the head |
| `headConcluded(tenant, account, thread, cause)` | Head sweep / Trillian end (§6f) | Once per ended conversation |
| `beforeControlTurn` / `afterControlTurn` / `beforeUserTurn` / `afterUserTurn` | Both engines | Turn lifecycle |

`attributesChanged` hangs deliberately on the **mutation funnel** in
`TrillianInternalApi`, not on the tools: `user_attr_set` and
`//trillian attr set` share this API, and a nature that learned only of
one of the two would be worse than one that learns of neither.
The same applies to `taskConcluded` and `dispatchTaskEvent`. All hooks
swallow errors — the authoritative write has
already happened at this point.

## 10b. Resilience: pod restart, cross-pod move, suspend

Trillian is persistent in Mongo (session/process documents,
ChatMessage history, engine inbox messages, engineParams.attributes).
In-memory is only the lane queue + the Foot WS binding of the
control session — both are reconstructible at boot.

**The loop lives in the hub, and the hub has a home pod** (since
2026-10-13 — D2 "no home pod" is revised, plan
`planning/user-hub-home.md`). The hub `_user__trillian-…` is placed like any
project via a lease:

- **Placement:** a living loop is waiting work —
  `TrillianOwnerRequirement` reports it to `ProjectOwnerRequirementService`
  (`ownerRequired`), distributor and boot pull thereby hold the hub on
  a pod. Re-derived at bootstrap and on closing the loop.
- **Waking:** `TrillianHeartbeatTick` wakes only the loops in hubs that
  its pod holds (`findRunningByHomePodId` + an indexed query of the
  living loops, `engine_status_idx`). Whether an appointment or self-check is
  due stands on the process (`engineParamOverrides`) — if the holder dies, the distributor re-places the hub, and its next round
  finds the loop still due.
- **Turn:** the turn lease (§4.2) holds the loop cluster-wide to one
  turn; the lane serializes only per pod.
- **Build:** the bootstrap lease (§8) holds the rebuild of the pair on one
  pod.

The **control session** continues to follow the home cluster of its project.

**Suspend behavior:** Trillian runs daemon-style — the control recipes
(`trillian-void.yaml`, `trillian-adam.yaml`) explicitly set
`onIdle: NONE`, and `TrillianSessionBootstrapper` pins the same
daemon policy explicitly onto the user session via
`SessionService.applyLifecycleConfig`. Thereby:

- Async `task_done` events from the user loop are processed even if
  the human is not actively chatting at the moment
- Control does not first wait for the resume cascade on reconnect
- The sweeper (`SessionIdleSweeper`) skips NONE sessions automatically

`onSuspend: KEEP` with default `suspendKeepDurationMs: 24h`. On an
explicit suspend action (e.g. via `process_pause`) there is a 24h
period before the suspend sweeper closes — enough buffer for longer
breaks.

**Cross-project worker on pod move:** the worker process has
`process.projectId = target project`, the pod that claims this
target project drives the lane. If the Trillian user session lies in
project A (pod 1) and spawns a worker for project B (pod 2),
that is normal Vancetope cross-pod operation — `EngineMessageRouter`
routes ProcessEvents between the pods.

## 11. Worker termination and `enrichWithLastReply`

Frankie in worker mode skips its normal `persistAssistantReply` path on
tool terminate — therefore workers that terminate via
`trillian_done` have to write the summary **themselves** into
`chatLog`. `TrillianDoneTool` does that before the return
of the `_terminate=true` result:

1. Look up the current process from `ctx.processId()`
2. Append the summary as an ASSISTANT message in `ChatMessageDocument`
3. Return the result map with `_terminate=true` + summary

Thereby `ParentNotificationListener.enrichWithLastReply` finds the
summary and attaches it to the DONE ProcessEvent. The Trillian user
gets the real summary instead of the generic "Child process X
status=done".

**The second exit: `trillian_ask`.** It also leaves the turn via
`_terminate`, but `TrillianWorkerEngine.onWorkerTerminate` sees the
marker `trillianAskPending` and parks the worker **IDLE** instead of closing it
(§4.3). Because the `_terminate` path notifies nobody,
`TrillianAskTool` delivers the question itself: ASSISTANT message into the
`chatLog` and `emitReply` — the same channel as a natural stop, so that the
loop sees the known `<worker-reply>` form —, plus an acknowledgment as a
USER message in the history of the worker (otherwise the model asks the question
again in the next turn).

## 12. Vancetope core adaptation — `ThinkEngineService.newContext`

Before Trillian, `ThinkEngineService.newContext()` always read the `projectId`
for the `ToolInvocationContext` from the session
(`session.getProjectId()`). For cross-project workers
(`process.projectId != session.projectId`) this led to
tools like `doc_*` / `file_*` always operating on the session project, not on the worker project.

Fix (Trillian precondition, generally valid):

```java
String processProjectId = process.getProjectId();
String projectId = (processProjectId != null && !processProjectId.isBlank())
        ? processProjectId
        : session.getProjectId();
```

Process projectId takes precedence. Risk-free for non-cross-project
engines (there both are equal). Eddie's `DELEGATE_PROJECT` is
unaffected, because there a new session is created in the target project anyway.

## 13. Limitations of nature `void`

Deliberately left out (comes from nature-A on; what `adam` already
redeems of it is marked):

- **Personality** (traits, principles)
- **Reflection phases** (light / full / error analysis / periodic) —
  a simple form built in nature-A `adam` (one line per
  conclusion, success as well as failure); the grading by type is open
- **Mode switch** low/high/sleep with cadence tiering
- **Token budget** soft/hard with setting cascade
- **Plan revision** / correction check between sub-goals
- **Trillian user persistence** beyond session destroy — solved for
  attributes in nature-A `adam` (see its spec), open for the rest
- **Automatic cross-project rights** for `_trillian-*`. The bootstrap
  makes it MEMBER of **exactly one** project (that of the control session, §8
  step 9); `cross_process_create` into a foreign project runs without
  release into a DENY. That stays so — an ephemeral, LLM-steered
  account cannot give itself rights (otherwise self-escalation).
  The way there is since 2026-08-10 the **explicit release**:
  `user_project_request(projectId, reason)` (control-role-gated) poses
  a request that an administrator of the target project approves via the inbox
  — only then does `allowsCrossProjectSpawn=true` (§7)
  become practically effective. The generated account name stays internal; the tool
  fills subject and role (MEMBER) itself. Mechanics:
  `planning/archive/permission-request-inbox.md`.
- **Self-evolution** of traits between runs
- **Cortex right panel display** for Trillian user status

These points are reflected in nature-A+ as an override of the
`TrillianNature` hooks — no new engine build necessary.

## 14. Tenant setup & discovery

Bundled default recipes (in the cascade under
`vance-brain/src/main/resources/vance-defaults/_vance/recipes/`):

- `trillian-void.yaml` — nature `void` control (`listed`)
- `trillian-user-void.yaml` — nature `void` user loop
- `trillian-operator.yaml` / `trillian-user-operator.yaml` — nature `void`,
  way of working "operator" with `foreign_*` tools (§6e)
- `trillian-worker-void.yaml` — nature `void` worker
- `trillian-adam.yaml` — nature `adam` control (`listed`)
- `trillian-user-adam.yaml` / `trillian-worker-adam.yaml` /
  `trillian-adam-reflect.yaml` — the adam family
- `trillian-colin.yaml` / `trillian-user-colin.yaml` /
  `trillian-worker-colin.yaml` — the colin family (control `listed`,
  loop **without** thread tools, §6f)
- `trillian-head-colin.yaml` — the conversation head (§6f), `listed: false`:
  never picked by humans, spawned by the head service by name

Foot start:

```bash
java -jar vance-foot.jar --recipe trillian-void     # nature `void`
java -jar vance-foot.jar --recipe trillian-adam     # nature `adam`
```

Brain logs on bootstrap show identity assignment + session pair:

```
Minted Trillian service-account '_trillian-<nature>-<instance>' for control session '…'
Trillian user-session created id='…' owner='<trillian-id>' project='…'
TrillianUser.start tenant='…' session='<user-session>' id='<user-process>'
Bootstrapped Trillian pair: control id='…' session='…' / user id='…' session='…' trillianUser='_trillian-<nature>-<instance>'
```

## 15. References

- `planning/archive/trillian-engine.md` — design process history (v1
  sibling processes → v2 pivot to two sessions, discussion of
  Eddie reuse, cross-project pattern decision,
  telephone game analysis). Remains as a design note; this spec is
  authoritative.
- `planning/archive/trillian-next-gen.md` — Trillian next-gen: home, identity,
  model gate, appointments, sessions (A1–A6, D1–D10).
- Manuals `_vance/manuals/trillian-schedules.md` and
  `_vance/manuals/trillian-sessions.md` — doctrine of the loop for §6c/§6d.
- `specification/trillian-nature-adam.md` — nature-A `adam`:
  character, durable attributes, reflection journal, worker episodes.
- `specification/think-engines.md` — engine registry,
  `allowsCrossProjectSpawn`, lifecycle contract.
- `specification/frankie-engine.md` — worker loop pattern,
  `_terminate` convention, ParentNotificationListener.enrichWithLastReply.
- `specification/eddie-engine.md` — cross-project pattern via
  structured action schema; Trillian deliberately chooses a different way.
- `specification/recipes.md` — recipe cascade, `allowedToolsAdd` vs.
  spawn-time membership.
- `specification/architecture-scopes-clients.md` — session/process
  scope hierarchy.
- `CLAUDE.md` section "Think process / scope peculiarities" —
  ProcessEvent, drainPending, auto-wakeup.
