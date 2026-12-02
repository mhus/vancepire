# Vancetope — Plan Mode

> **Plan mode** is Vance's mechanics for *exploration before execution* on
> non-trivial requests. Plan, todo list and an explicit transition
> to execution are modeled as standalone actions in the schema.
>
> Plan mode lives as a **shared layer** under
> `vance-brain.thinkengine.plan` (`PlanModeActionSchema` +
> `PlanModeService`). Engines that support it (today Arthur and
> Eddie) union the four action types into their own schema and
> call `PlanModeService.dispatch(...)` at the start of their action loop.
> Engine-specific remain only persona prompts, tool filters and the
> dispatch stub. Ford, Marvin, Vogon do not use plan mode.
>
> See also: [arthur-engine](arthur-engine.md) (engine framework,
> action lifecycle), [eddie-engine](eddie-engine.md) (hub engine),
> [think-engines](think-engines.md) (mode/status separation),
> [recipes](recipes.md) (`planMode` property), [user-progress-channel](user-progress-channel.md)
> (complementary side channel — plan mode is **not** progress).

---

## 1. Role and classification

Plan mode is a **property of a plan-mode-capable think process**,
no process type of its own. The respective engine decides autonomously per
user request (via system prompt triggers) whether the task is worth a
plan mode run. Today Arthur (worker chat) and
Eddie (voice hub) support plan mode; they consume the same
`PlanModeService` and behave structurally identically.

**What plan mode solves:**

- For complex implementation tasks (architectural intervention,
  multi-module change, unclear requirement) the engine shows the user
  **a plan upfront**, obtains **approval**, and then executes in a
  structured way.
- During exploration the engine **physically cannot call write tools**
  (tool filter), the model cannot even come into the
  temptation.
- During execution the engine maintains a **todo list** that the
  user sees live.

**What plan mode is not:**

- No replacement for direct answers / simple delegation. For
  trivial requests the engine runs unchanged in NORMAL mode.
- No universal engine feature — worker engines (Ford, Marvin,
  Vogon) do not use it. Plan mode presupposes an LLM-driven
  action loop that only the chat/hub engines have.
- **Frankie uses a reduced variant** ([frankie-engine §9](frankie-engine.md#9-plan-tracking-reduced-plan-mode-variant)):
  todo list persistence + per-turn prompt block + two
  tools (`todo_write`, `todo_update`), but **no** mode switch,
  **no** approval, **no** read-only filter. The same `todos`
  persistence and WS notifications, different mechanics.
- No inbox approval workflow. The user's answer to the presented plan
  comes back as a completely normal chat message, no dedicated
  approval item. (Exception: the topic recompaction hook §15 uses
  an inbox item, but that happens *after* plan completion.)

Architecturally plan mode is a `ProcessMode` enum value of its own on
the process, complemented by a mode-aware action schema and a
mode-aware prompt variant — no permission layer flag, but a
real mode dimension next to `status`.

---

## 2. Mode model

A new field `mode: ProcessMode` on
`ThinkProcessDocument`.
Orthogonal to `status` — status says what the lane is currently doing (RUNNING /
IDLE / BLOCKED / …), mode says **what kind of work** Arthur does.

| Value | Meaning |
|---|---|
| `NORMAL` | Default. Arthur answers directly, delegates, or triggers plan mode. |
| `EXPLORING` | Exploration phase. Tool filter active (read-only). Action set: `PROPOSE_PLAN`, `ANSWER` (follow-up question), `START_PLAN` (sub-exploration). |
| `PLANNING` | Plan presented, waits for the user answer. Tool filter still read-only. Action set: `START_EXECUTION`, `PROPOSE_PLAN` (edit), `ANSWER`, `START_PLAN` (re-explore). |
| `EXECUTING` | User has accepted the plan. Tool filter relaxed. Action set: all Arthur actions incl. `TODO_UPDATE`. On completion → `NORMAL`. |

Mode transitions are atomic DB updates via
`ThinkProcessService.updateMode(processId, mode)`. Persisted and
race-free.

**Worker engines** (Ford, Marvin, Vogon, Slartibartfast, Zaphod)
ignore `mode` — the default implementation of
`ThinkEngine.filterAllowedToolsForMode(...)` leaves the tool set
unchanged. Plan-mode-capable engines (Arthur, Eddie) override
the filter analogously: in `EXPLORING` / `PLANNING` the
read-only whitelist applies (see §5).

---

## 3. Action vocabulary

Four new action types complement Arthur's existing schema (see
[arthur-engine §3](arthur-engine.md)):

### 3.1 `START_PLAN`

Optional: `goal` — goal summary formulated by the model.

**Allowed in:** NORMAL, EXPLORING, PLANNING, EXECUTING.
**Effect:** `process.mode = EXPLORING`. Read-only tool filter active from the
next turn. The engine continues auto-continue (see §6) without user input.

### 3.2 `PROPOSE_PLAN`

Required: `plan` (markdown), `summary` (one-liner), `todos` (list).

**Allowed in:** EXPLORING, PLANNING (edit variant).
**Effect:**
- The todo list is persisted atomically (full replace, no merge).
- `process.mode = PLANNING`.
- The plan markdown lands as a `role=ASSISTANT` ChatMessage.
- WS notifications: `TODOS_UPDATED`, `PLAN_PROPOSED`, possibly
  `PROCESS_MODE_CHANGED`.
- `awaitingUserInput=true` → status = BLOCKED. **No** auto-continuation.
  The user must answer.

### 3.3 `START_EXECUTION`

Optional: `notes` — hint from the user approval (e.g. "variant B
chosen").

**Allowed in:** PLANNING.
**Effect:** `process.mode = EXECUTING`. Tool filter relaxed. The engine
continues auto-continue — the next iteration works off the first
PENDING todo.

### 3.4 `TODO_UPDATE`

Required: `updates` — list `{id, status}`. Status: `PENDING |
IN_PROGRESS | COMPLETED`.

**Allowed in:** EXECUTING (NORMAL tolerated; otherwise rejected).
**Effect:** atomic per-item update with optimistic locking retry. Items
not in `updates` stay untouched. WS notification:
`TODOS_UPDATED` with the complete updated list.

**Auto-promote PLANNING → EXECUTING.** If after user approval the LLM
starts directly with `TODO_UPDATE` without first emitting `START_EXECUTION`
(Gemini occasionally does that — sees the user "ok" + the
plan in the history and just starts), `PlanModeService.
handleTodoUpdate` implicitly promotes the mode to `EXECUTING`, emits the
same `MODE_CHANGED` event as an explicit `START_EXECUTION` and
sets the `MODE:execute` history tag. Without that the process stays hanging in
PLANNING — the web UI keeps showing the approval banner, and
mode-aware tool filters stay in the read-only phase.

### 3.5 Per-mode permission

`ArthurActionSchema.typesForMode(mode)` (or the analogous
Eddie counterpart) contains per mode the allowed subset. The mode gate
in the engine (`ArthurEngine.handleAction` /
`EddieEngine.handleAction`) checks that before the dispatch — for a
non-allowed action a re-prompt hint comes back to the model.
The actual action handlers sit in the shared
`PlanModeService`; the engine calls `dispatch(action, process, ctx)`
at the start of its action loop and delegates to its own
switch only if `dispatch` returns `null` (the action was not a plan mode
type).

The schema itself is **flat** (all action types always visible in the
engine `*_action` tool). Rationale: schema stability for
prompt caching. The mode-specific system prompt tells the model
which subset it may currently use.

---

## 4. TodoList convention

An embedded list `todos: List<TodoItem>` on
`ThinkProcessDocument`. Persisted; survives suspend/resume.

**TodoItem schema:**

```java
record TodoItem(
    String id,                  // stable across status updates and edits
    TodoStatus status,          // PENDING | IN_PROGRESS | COMPLETED
    String content,             // imperative, e.g. "Migrate token storage"
    @Nullable String activeForm // progressive form for spinner/UI
) {}
```

**Granularity (mandatory convention):**

- **3 to 8 entries** per list.
- Each entry is a **logical phase with value of its own** — typically 1–3
  tool calls or a sub-delegation.
- **Not** atomic tool calls ("doc_read on X.java" → wrong).
- **Not** over-generalization ("carry out refactoring" → wrong).

The system prompt block in
`prompts/arthur-prompt-exploring.md`
specifies examples of good / bad lists.

When working on a todo Arthur decides situationally: call tools itself,
delegate to a worker, split further. Convention: before every
non-trivial tool call set the current todo to `IN_PROGRESS`,
afterwards to `COMPLETED` (via the `TODO_UPDATE` action).

**Note: the todo list is a generic chat checklist, not
plan-mode-exclusive.** Arthur/Eddie set it via `PROPOSE_PLAN`/
`TODO_UPDATE`, Frankie via his `todo_*` tools (§9), and Zaphod's
session mode drives it engine-side as turn progress (one item per
head + conclusion, full replace per step, cleared at turn end —
[zaphod-engine](zaphod-engine.md) §15.3). The UI renders the box whenever
the list is non-empty.

---

## 5. Tool filter (plan mode safety)

`ArthurEngine.filterAllowedToolsForMode(baseAllowed, mode, ctx)`
cuts the engine `allowedTools()` set back to a **label-driven**
read-only whitelist when `mode ∈ {EXPLORING, PLANNING}`.

### 5.1 Label convention `read-only`

Tools that **mutate no state** (no writing to MongoDB /
filesystem / workspace, no spawn process, no inbox post, no
tool loop trigger) carry the label `"read-only"`:

- **Server tools** override `Tool.labels()` and include
  `"read-only"` in the set — next to other selector labels
  (`"eddie"`, `"kind-data"`, …).
- **Client-pushed tools** (foot `ClientTool`) pass the label on via
  `ToolSpec.labels`; `ClientToolSource.ClientTool.labels()`
  mirrors that on the brain side, so that they are just as visible for
  selector-driven filters as server beans.

Filter algorithm:

```
readOnly = ⋃ { t.name() | t ∈ toolDispatcher.resolveAll(ctx),
                          "read-only" ∈ t.labels() }
        ∪ READ_ONLY_TOOLS_FALLBACK            // safety net, see below

if mode ∈ {EXPLORING, PLANNING}:
    if baseAllowed empty:                   // unrestrict + plan mode
        return readOnly
    return baseAllowed ∩ readOnly
else:
    return baseAllowed                      // NORMAL / EXECUTING
```

The lookup runs **live** per per-call context — newly registered
tools (e.g. a foot that has just connected) are
taken into account immediately, without a brain restart.

### 5.2 What `read-only` means

Currently tagged with the label (state: first plan mode release):

| Family | Tools |
|---|---|
| Discovery / identity | `current_time`, `whoami`, `tool_list`, `tool_description` |
| Web | `web_search`, `web_fetch` |
| Documents (read) | `doc_read`, `doc_list`, `doc_find`, `foreign_project_list`, `foreign_doc_list`, `foreign_doc_search`, `foreign_doc_read` |
| Scratchpad (read) | `scratchpad_get`, `scratchpad_list` |
| Catalog | `project_list`, `project_current`, `recipe_list`, `recipe_describe`, `manual_list`, `manual_read` |
| Data (read) | `data_get` |
| Knowledge graph (read) | `relations_find` |
| Process / status (read) | `process_list`, `process_status` |
| RAG / kit / exec (status) | `rag_list`, `kit_status`, `exec_status` |
| Foot workspace (read) | `client_file_read`, `client_file_list`, `client_exec_status` |

**Deliberately without a label:** everything that writes, spawns, posts to the inbox,
delegates or executes code — `doc_write`, `process_spawn*`,
`process_steer`, `process_stop/pause/resume`, `inbox_post`,
`scratchpad_set/delete`, `data_set`, `relations_add`, `rag_create`,
`rag_add_*`, `kit_install/apply/export`, `runner_exec_run`/`runner_exec_kill`, `respond`,
`client_file_edit/write`, `client_exec_run/kill`, `client_javascript`,
`runner_root_create`, `runner_root_delete`.

`respond` is deliberately blocked — the point of plan mode is
exploration before execution, no final answer in exploration mode.

### 5.3 Fallback list

`ArthurEngine.READ_ONLY_TOOLS_FALLBACK` is a hard-coded
safety net with the same tool names as §5.2. As long as individual
read tools are not yet tagged with `read-only` (e.g. newly
added, tagging migration incomplete), the list applies.
As soon as all relevant tools are tagged, it can be cleaned up
— the filter then works purely label-driven.

### 5.4 Recipe override

The properties `readOnlyToolsAdd` / `readOnlyToolsRemove` on
`arthur.yaml`
modify the set per recipe. Use case: a "code review" recipe
may use `relations_add` during exploration (via
`readOnlyToolsAdd`), or a particularly defensive pipeline can
remove `web_fetch` (via `readOnlyToolsRemove`).

### 5.5 How it works

The filter acts **physically in the action schema**: the model does not see the
blocked tool at all in the tool manifest of its LLM call and can call
it neither via action schema nor via free-form tool call.
Advantage over permission layer denial: no re-prompt loops, no
"model tries again with other wording".

---

## 6. Auto-continuation after a mode change

Mode transitions like `START_PLAN` and `START_EXECUTION` set
`awaitingUserInput=false` — i.e. the engine does **not** wait for the user.
But it nevertheless needs a follow-up turn to apply the new mode prompt.

`ArthurEngine.runTurn` and `EddieEngine.runTurn` solve this with a
**continuation budget**: after a mode change a further
turn with an empty inbox is triggered, provided the process after the current
turn stands at status `IDLE` (not `BLOCKED`). Budget: max 8
continuation turns per runTurn call — the natural progression
NORMAL → EXPLORING → PLANNING → EXECUTING needs 3, the rest buffers
step-wise TODO_UPDATE follow-ups during EXECUTING.

`PROPOSE_PLAN` sets `awaitingUserInput=true` → status `BLOCKED` →
**no** continuation. The user must answer, then the
engine continues via the normal pending pipeline.

**Silent-turn guard.** In addition to the continuation budget there is a
sharper circuit breaker: three silent turns in a row (no
ASSISTANT chat, no tool calls) → process to BLOCKED, the user
takes over. Stops LLM stuck loops before the full budget is consumed
(Gemini sometimes delivers STOP with empty content, which would otherwise keep running
silently — see §14a).

**Continuing actions (in-loop apply).** Some plan mode actions
do not end the LLM turn, but are applied directly in the action loop
and their result is played into the running conversation as a tool result message —
the model sees the new situation immediately and
can continue in the same turn. Without in-loop apply the
model gets an LLM amnesia: the next turn rebuilds the prompt from
the chat history, sees no trace of the just emitted action
and emits it idempotently again.

| Engine | Continuing actions | Rationale |
|---|---|---|
| Arthur | `TODO_UPDATE` | START_PLAN / START_EXECUTION stay terminal, because Arthur's recipe has mode-aware tool sets (EXPLORING/PLANNING strip `@write`/`@executive`). An in-loop mode change would leave the LLM sitting on the old tool manifest — the outer continuation rebuilds the next turn with the correct mode tool set. |
| Eddie | `START_PLAN`, `START_EXECUTION`, `TODO_UPDATE` | Eddie's recipe defines only the NORMAL mode block (the tool set does not change on mode change) — in-loop mode transitions are safe and save a continuation round trip. Observed effect: Eddie starts after `START_EXECUTION` directly with the first TODO_UPDATE + the first tool call in the same turn. |

In-loop apply is implemented via `StructuredActionEngine.
applyContinuingAction(...)` + `isTerminalAction(...)`. Subclasses
declare their continuing set via `CONTINUING_ACTIONS` and
return a feedback string (typically: the rendered todo list +
a "next step" hint); this feedback lands as a
tool result message in the LLM context.

---

## 7. System prompts per mode

Three separate prompt documents in
`vance-brain/src/main/resources/vance-defaults/prompts/`:

| File | Mode | Content |
|---|---|---|
| `arthur-prompt.md` | NORMAL, EXECUTING | Standard Arthur + trigger block for `START_PLAN` + `TODO_UPDATE` docs |
| `arthur-prompt-exploring.md` | EXPLORING | "You are read-only. 0–3 read tools, then `PROPOSE_PLAN`." |
| `arthur-prompt-planning.md` | PLANNING | "The user has answered. Interpret as approval/edit/reject." |

`EnginePromptResolver.resolveForMode(process, basePath, mode,
javaFallback)` chooses based on the current mode; the cascade (project →
`_tenant` → classpath) stays unchanged. Tier/model variants
live inside the template (Pebble), not in suffix files —
see `recipes.md` §5.

The trigger block in `arthur-prompt.md` lists 5 GOOD categories
(architectural intervention, multi-module, behavior change, unclear
requirement, worker pipeline) and 5 BAD categories
(research/lookup, clear delegation, trivial fix, specific
instruction, "let's continue"). Default rule of thumb: "When in doubt,
plan."

### 7.1 Dynamic TodoList block

In addition to the static mode prompts Arthur and Eddie build per
turn a **dynamic** plan state system message:

- **Mode header:** `## Current TodoList (mode=<X>)`.
- **TodoList:** all items with status marker (`[ ]` PENDING, `[~]`
  IN_PROGRESS, `[✓]` COMPLETED) and ID.
- **Guidance:** "take the first non-COMPLETED, set it to
  IN_PROGRESS, do the work, then COMPLETED" + hard rules
  ("NEVER downgrade", "NEVER re-emit START_EXECUTION").
- **Empty-todos fallback (Eddie):** if the process in EXPLORING /
  PLANNING is without todos (fresh after START_PLAN or after
  PROPOSE_PLAN before todos are persisted), the renderer
  delivers mode-specific one-liner instructions instead of an empty
  TodoList. Prevents the observed LLM idempotency loop in which
  the model emits the same mode transition again and again because it
  has no in-prompt hint that it is **already** sitting in the
  target mode.

Build sites: `ArthurEngine.buildTodoListBlock` and
`EddieEngine.buildTodoListBlock`. Near-identical in content; the
recommended tool families differ (Arthur:
`client_file_*` / `exec_*`; Eddie: `web_search` / `doc_write`
/ `DELEGATE_PROJECT`).

### 7.2 Progress chat hits per COMPLETED

Visible plan progress for the user: after every `TODO_UPDATE` that
flips an item to `COMPLETED`, the engine posts a one-line
ASSISTANT message "`✓ <step-content>`" into the chat. Hangs between
the silent TODO_UPDATE actions and the final `ANSWER` and
closes the UX gap that previously made a 2+ minute plan execution
visually indistinguishable from "hanging".

Implemented in the engine-specific `applyContinuingAction`
override via `appendProgressChatForCompletions(...)` —
diff-based against the pre-update todos, so that re-emitted
TODO_UPDATEs on already COMPLETED items produce no spam.

---

## 8. WS notifications to foot

Three new message types in `vance-api/ws/MessageType`:

| Type | Payload | Trigger |
|---|---|---|
| `process-mode-changed` | `ProcessModeChangedNotification` (oldMode, newMode) | Every mode transition |
| `todos-updated` | `TodosUpdatedNotification` (full list) | `PROPOSE_PLAN`, `TODO_UPDATE` |
| `plan-proposed` | `PlanProposedNotification` (summary, planVersion) | `PROPOSE_PLAN` |

`PlanModeEventEmitter` is the central emit path; foot handlers
each render a compact status block in the scrollback. TUI
polish (persistent status block above the prompt via
`LineReader.printAbove()`, mode indicator in the prompt itself) is
a follow-up.

---

## 9. Recipe properties

New in `arthur.yaml`:

```yaml
engine: arthur
params:
  planMode: auto              # auto | required | disabled (default auto)
  planOutputViaInbox: false   # if true: plan in inbox, not chat (edge case)
  readOnlyToolsAdd: []        # additionally allowed in EXPLORING/PLANNING
  readOnlyToolsRemove: []     # removed from the default
```

**`planMode` values:**

- `auto` (default) — Arthur decides per request via the
  trigger logic in the system prompt.
- `required` — Arthur must for every non-conversational request
  first choose `START_PLAN`. Sensible for production pipelines with
  high risk.
- `disabled` — `START_PLAN` is rejected in the action handler with a
  re-prompt hint. Plan mode is effectively off.

**Roll-back:** the global setting `vance.engine.planMode.globalDefault:
disabled` (default `auto`) deactivates plan mode tenant-wide without
recipe edits, if production problems occur.

---

## 10. User approval path

Plan approval runs **chat-driven**, not via inbox items:

1. Arthur emits `PROPOSE_PLAN` with `plan` + `todos`.
2. The plan markdown is rendered as a normal assistant ChatMessage.
   Foot additionally shows the `═══ Plan ═══` banner via the
   `plan-proposed` notification.
3. The user answers in the chat:
   - **"ok" / "do it this way" / "sounds good"** → Arthur emits
     `START_EXECUTION`.
   - **"not X, instead Y"** → Arthur emits `PROPOSE_PLAN` with
     a revised plan + todos. The old plan message stays in the
     chat history (audit), the new one is appended. The TodoList is
     replaced.
   - **"no, think differently"** → Arthur emits `START_PLAN`,
     switches back into EXPLORING.

The recognition is the LLM's task (steered by
`arthur-prompt-planning.md`). On ambiguity Arthur emits
`ANSWER` with a short follow-up question, no erratic auto-routing.

**Engine parameter `planOutputViaInbox: true`** is an optional
override for cases where the plan addressee is someone other than the
chat user. Edge case, not default.

---

## 11. Plan drift during execution

If in EXECUTING Arthur needs a tool call that is not in the
original plan:

- **Small** (additional reading, helper tool): just do it.
- **Medium** (extending the TodoList by 1–2 entries): `TODO_UPDATE`
  with the new entry, short `ANSWER` as a user hint.
- **Large** (plan architecture changes): `START_PLAN` again, new
  exploration + `PROPOSE_PLAN`.

A pure convention in the system prompt (`arthur-prompt.md`,
EXECUTING block). No technical enforcement — audit via the
emitted actions in the trace log.

---

## 12. Interface to Eddie

If Eddie hangs as a voice hub in front of Arthur (cross-project delegation):

- Arthur emits `PROPOSE_PLAN` as a normal ChatMessage of the
  delegated worker process.
- `ParentNotificationListener` (see
  [eddie-engine](eddie-engine.md)) passes that on as a ProcessEvent to
  Eddie's pending queue.
- Eddie's output routing (see `eddie-engine.md` §6) decides whether
  the plan is passed through 1:1 or redirected into the inbox.
- The user answer to Eddie is routed back to Arthur via `STEER_PROJECT(arthur, "...")`.
  Arthur receives it as a regular
  `process_steer`, recognizes approval/edit/reject in the
  PLANNING mode prompt.

**No special path in Arthur needed.** The plan mode mechanics are
Eddie-agnostic.

---

## 13. Mode + status — orthogonal fields

| | mode | status |
|---|---|---|
| What does it describe? | What kind of work | Where the lane currently stands |
| Values | NORMAL / EXPLORING / PLANNING / EXECUTING | INIT / RUNNING / IDLE / BLOCKED / PAUSED / SUSPENDED / CLOSED |
| Who changes it? | `START_PLAN` / `PROPOSE_PLAN` / `START_EXECUTION` / engine reset to NORMAL | Engine-internal after every turn |
| Persisted | yes | yes |
| In WS notification | `process-mode-changed` | `process-progress` (status tag) |

A PROPOSE_PLAN action sets e.g. mode=PLANNING **and** triggers
status=BLOCKED (via `awaitingUserInput=true`). Both fields
evolve in their own lifecycles.

---

## 14. Telemetry

Plan mode telemetry is part of the existing `llm_traces` log (see
[llm-resource-management](llm-resource-management.md) §7). From the
emitted action types one can reconstruct:

- How often was plan mode triggered autonomously?
- How many plan edits per approval phase?
- How many reject loops before the user accepts?
- Average TodoList size.

Aggregation in an insights dashboard (see
multi-user-collaboration) is a
follow-up. The data basis stands.

---

## 14a. Pacemaker — per-model action loop corrections

Plan execution drives the LLM through long tool call sequences
(Marvin/Eddie plans can easily accumulate 10+ tool invocations per plan).
With Gemini 2.5 Pro an **empty STOP** occasionally occurs after such sequences: the model stops with
`finishReason=STOP`, without free text, without a tool call. The action loop
treats that as "free text without action call" and re-prompts
with `noActionCorrection()`. With 2 default corrections that is often
not enough — the model answers empty twice in a row and the
action loop falls back to a free-text diagnosis.

**Pacemaker pattern.** `ai-models.yaml` carries per model entry
an optional `actionLoopCorrections: <int>` value; default 2,
parsed via `ModelCatalog.buildInfo` into `ModelInfo.
actionLoopCorrections()`. `StructuredActionEngine.
runStructuredActionLoop` takes it as a parameter; engines pass the
per-model value on the call (`modelInfo.actionLoopCorrections()`).
The action loop uses this value instead of the global constant
`MAX_ACTION_CORRECTIONS` for the "free text" and "invalid action"
corrections.

**Values set (today):**

| Model | actionLoopCorrections | Rationale |
|---|---|---|
| Default global | 2 | conservative, costs on average no extra turn |
| `gemini:gemini-2.5-pro` | 4 | empty STOP observed after long tool chains — 4 corrections let the model reliably find its way back into the action loop |

Tenants can raise the value via a document override in the `_tenant` project
or per project (the same cascade as all ai-models.yaml
fields).

**Graceful fallback.** If even after `actionLoopCorrections` many
attempts no tool call comes AND the LLM has delivered nothing at all
(`bestFreeText` empty), the engine must not replace the user answer by
an internal diagnosis string ("internal: action loop produced no
usable output"). Instead:

1. **The LLM delivered free text** → post this text as ANSWER.
2. **EXECUTING + all todos COMPLETED** → synthesize an automatic plan
   completion summary from the TodoList ("Plan
   completed — all steps done: …").
3. **Otherwise** → a friendly placeholder ("`_I just lost the thread —
   tell me briefly where to continue._`"); the technical diagnosis goes
   into a WARN log line with `loopResult.fallbackReason()` as the trace.

Implemented today in `EddieEngine.runTurnFor`; analogous handling in
Arthur is phase 1 (see §17 implementation path).

---

## 15. Topic recompaction hook at plan completion

If the last todo of a plan flips to `COMPLETED` and before the
`MODE:plan` marker there lay substantial pre-plan history (≥ 2 USER turns),
`PlanModeService.maybeOfferRecompaction(process)` automatically posts
a **recompaction offer inbox item** (`type=APPROVAL`, tag
`RECOMPACTION_OFFER`) to the user:

> "Plan completed — roll the topic into memory?"

User answer:

- **Accept** (`outcome=DECIDED, value={"approved": true}`) →
  `RecompactionOfferAnsweredListener` calls
  `MemoryCompactionService.compactRange(process, planStart, now,
  topicLabel)`. The plan range (from the `MODE:plan` marker until now)
  is summarized into an `ARCHIVED_CHAT` memory, the
  original chat messages get `archivedInMemoryId` set
  (they drop out of `activeHistory()`, stay audit-readable in
  `history()`), and a SYSTEM marker with tag
  `RECOMPACTION:<topicLabel>` is inserted at the range end.
- **Reject** / **other outcome** → no-op.

**Why here:** plan mode stretches are natural sub-topics —
isolated explorations with a clear start (`MODE:plan`) and end
(last `PLAN_STEP_DONE`). The inbox offer pattern (instead of an
LLM tool call) is more robust — the LLM would otherwise set the trigger
unreliably ("is a problem" — see
`planning/archive/topic-recompaction.md` §11).

**Threshold:** `MIN_PRE_PLAN_USER_TURNS = 2` (hard-coded in
`PlanModeService`). With fewer USER turns before the plan start
the plan was *the* conversation — recompaction would empty it.

**What plan mode engines need not do:** nothing. The hook is
structural (in the `handleTodoUpdate` path after a successful
status update), no tool call. Eddie and Arthur get the
functionality by merely using the shared service.

Details: `planning/archive/topic-recompaction.md`,
[memory-knowledge-management](memory-knowledge-management.md).

---

## 16. What plan mode does not do in v1

- **No foot TUI integration** (persistent status block above
  the prompt, mode indicator in the prompt string). v1 renders
  plan banner and TodoList as scrollback lines. Polish is a
  follow-up.
- **No plan versioning UI.** `planVersion` in
  `PlanProposedNotification` counts along (1, 2, 3, …), but old
  plan ChatMessages stay visible — the user can compare
  themselves.
- **No approval routing via inbox** as the default. Optionally via
  `planOutputViaInbox: true`.
- **No automatic mode reset** to NORMAL after EXECUTING
  completion. Arthur emits an `ANSWER` on plan completion and
  logically stays in NORMAL for the next user request; an explicit
  mode reset comes with the next turn.

---

## 17. Implementation path

| Layer | Where | Spec reference |
|---|---|---|
| `ProcessMode` enum, `TodoItem`, `TodoStatus` | `vance-api/thinkprocess/` | §2, §4 |
| Embedded fields `mode` + `todos`, atomic service methods | `vance-shared/thinkprocess/` | §2, §4 |
| `ThinkEngine.filterAllowedToolsForMode(base, mode, ctx)` | `vance-brain/thinkengine/` | §5 |
| **`PlanModeActionSchema` + `PlanModeService`** (shared dispatcher + 4 action handlers) | `vance-brain/thinkengine/plan/` | §3 |
| `READ_ONLY_TOOLS_FALLBACK`, label-driven filter | `vance-brain/arthur/` | §3, §5 |
| `ArthurActionSchema` unions the plan mode types, plus `typesForMode()` | `vance-brain/arthur/` | §3 |
| `EddieActionSchema` unions the plan mode types | `vance-brain/eddie/` | §3 |
| `Tool.labels()` tagged with `"read-only"` — 25 server read tools | `vance-brain/tools/**/` | §5 |
| `ToolSpec.labels` + `ClientToolSource.ClientTool.labels()` (wire pass-through) | `vance-api/tools/`, `vance-brain/tools/client/` | §5 |
| `ClientTool.labels()` (foot default + `toSpec()`) — 3 read tools tagged | `vance-foot/tools/` | §5 |
| `EnginePromptResolver.resolveForMode` + 2 new prompts | `vance-brain/thinkengine/`, `vance-defaults/prompts/` | §7 |
| Auto-continuation in `runTurn` (budget 4, status gate) | `vance-brain/arthur/` | §6 |
| `PlanModeEventEmitter` + 3 notification DTOs | `vance-brain/arthur/`, `vance-api/thinkprocess/` | §8 |
| `ProcessModeChangedHandler`, `TodosUpdatedHandler`, `PlanProposedHandler` | `vance-foot/connection/handlers/` | §8 |
| **`maybeOfferRecompaction` hook in `handleTodoUpdate`** | `vance-brain/thinkengine/plan/` | §15 |
| **`RecompactionTags`** (constants for inbox offer tag + payload keys) | `vance-brain/memory/` | §15 |
| **`RecompactionOfferAnsweredListener`** + filter in `InboxAnsweredListener` | `vance-brain/memory/`, `vance-brain/inbox/` | §15 |
| **`MemoryCompactionService.compactRange`** + `ChatMessageService.findActiveInRange` | `vance-brain/memory/`, `vance-shared/chat/` | §15 |
| **Eddie self-continuation + silent-turn guard in `runTurn`** (budget 8) | `vance-brain/eddie/` | §6 |
| **`EddieEngine.buildTodoListBlock`** (mirror Arthur, plus empty-todo mode hints) | `vance-brain/eddie/` | §7.1 |
| **Continuing actions in Eddie** (`CONTINUING_ACTIONS = {START_PLAN, START_EXECUTION, TODO_UPDATE}`, `applyContinuingAction` override) | `vance-brain/eddie/` | §6 (table) |
| **Auto-promote PLANNING → EXECUTING in `handleTodoUpdate`** | `vance-brain/thinkengine/plan/PlanModeService` | §3.4 |
| **Progress chat append (`appendProgressChatForCompletions`) in Eddie**, **Arthur** phase 1 (todo) | `vance-brain/eddie/`, `vance-brain/arthur/` | §7.2 |
| **`ModelInfo.actionLoopCorrections`** + parser in `ModelCatalog.buildInfo` | `vance-brain/ai/` | §14a |
| **`StructuredActionEngine.runStructuredActionLoop(...)` with `maxCorrections` parameter** | `vance-brain/thinkengine/action/` | §14a |
| **`actionLoopCorrections` override for gemini-2.5-pro** | `vance-defaults/ai-models.yaml` | §14a |
| **Graceful action loop fallback** (free text → use, all COMPLETED → synthesize, otherwise → friendly placeholder) in Eddie, **Arthur** phase 1 (todo) | `vance-brain/eddie/`, `vance-brain/arthur/` | §14a |
| **`ASK_USER.options` + picker renderer + gate loosening** in Eddie, **Arthur** phase 1 (todo) | `vance-brain/eddie/`, `vance-brain/arthur/` | [eddie-engine.md §5.6](eddie-engine.md), [§5.8](eddie-engine.md) |
| **`relayableActionParams` on `ProcessEvent`** + worker filler + Eddie RELAY reader (phase 2, todo) | `vance-shared/enginemessage/`, `vance-brain/arthur/`, `vance-brain/eddie/` | [eddie-engine.md §5.8](eddie-engine.md) |
| **Web UI picker buttons** (phase 3, todo) | `client_web/packages/vance-face/src/chat/` | [eddie-engine.md §11 open points](eddie-engine.md) |

---

## 18. Reference

- **End-to-end test:**
  `qa/ai-test/.../ArthurPlanModeAutoTriggerTest` (LLM-driven,
  provider-agnostic).
- **Deterministic tests:**
  `vance-brain/.../arthur/ArthurReadOnlyToolFilterTest`,
  `ArthurActionSchemaTest`,
  `vance-shared/.../thinkprocess/ThinkProcessServiceTest` (plan mode
  section).
