# Vancetope — Vogon Think Engine

> **Vogon** is the engine for a **plan that belongs to someone**. It runs a written state machine — the same one that workflows use — but bound to the session from which it was started: it can ask there and answers back there.
>
> See also: [workflows](workflows.md) | [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [marvin-engine](marvin-engine.md) | [recipes](recipes.md)
>
> Since 2026-10 Vogon has a **second identity**: in session mode (§6) not
> only the worker runs the plan — a Ford-adapted chat agent operates the same runner.
> Design: readme/vogon-agent-identity.md,
> implementation: `readme/vogon-agent-identity.md`.

---

## 1. Role and classification

Vogon is a ThinkEngine next to Arthur, Ford and Marvin. What it executes is **data** — a plan document, the same grammar as a workflow (see [workflows.md](workflows.md) §2).

| Engine | Character | Example |
|---|---|---|
| `arthur` | Reactive session chat orchestrator | "Talk and delegate" |
| `ford` | Generalist worker (one task, one answer) | Read a file, deliver an analysis |
| `marvin` | Thinks for itself: plans a task tree via a model call and extends it on the way | Complex analysis without a structure known in advance |
| `vogon` | Runs a **pre-written** plan and decides nothing itself | Waterfall with approval gates, write-evaluate-revise loop |

**When Vogon instead of Ford or Marvin?**

- One question, one action → Ford recipe.
- The structure is known only at runtime → Marvin.
- The flow is fixed beforehand, with gates and iterations → Vogon.

### 1.1 Vogon and Magrathea

Mechanically a Vogon run is a Magrathea run: the same journal, the same task types, the same deadlines, the same watchdog. The difference is the **task**, and it shows in who owns the run:

| | Magrathea workflow | Vogon plan |
|---|---|---|
| Belongs to | a project — nobody in particular | a session with a human |
| Triggered by | scheduler, event, hook, tool, REST | a process (typically Arthur) that waits for the result |
| Asks | via the inbox, and waits for anybody | via the inbox **plus** in the conversation that started it |
| Result | lies in the journal | goes back to the parent as `REPLY` |
| Progress | silent | appears in the chat |
| Carried by | the plan; a task succeeds or not | the model work; whether a step succeeded is itself a judgment |

The last row explains why Vogon plans look different: where success is an exit code, one needs retry and error classes. Where success is a **quality**, one needs evaluation and iteration — `score:`, `decide:`, `enterCounter:`.

**The task inventory is open anyway.** A Vogon plan may run a script, a workflow may evaluate an answer. The separation is guidance for the author (see the two Slartibartfast presets, §4), no validation.

### 1.2 Vogon does not think for itself

Important for the distinction from Marvin: Vogon's `allowedTools()` is **empty** and stays so. It calls no model, it makes no decision — it keeps model work in shape. Every judgment in a run is made by a worker that the plan spawned, with its own tools.

Exactly for that reason the mechanics can be shared with Magrathea. With Marvin they could not.

This statement holds for the **run** — in both modes. The session identity (§6) is
a Ford agent *above* the runner: it starts and stops runs, reads the journal,
narrates what the run is doing — but it executes no state itself, makes no judgment that
the plan wants to make, and never writes on the plan.

### 1.3 Why no recipe

Recipes configure what an engine does. They cannot determine **what is bound at spawn** — session and owner process — and every capability above follows from that. Hence an engine of its own and no recipe flag on Magrathea.

---

## 2. Spawn

Vogon is started by default as a **worker**. A recipe names the plan:

With `sessionMode: true` (§6) the spawn takes on one of the **two forms**: with a
named plan the worker form (auto-kick, steerable mid-run, the process ends with
the run), without a plan the chat form (the identity is the purpose of the process;
the plan comes via the `vogon_start` tool, the process survives run terminals).

```yaml
- name: waterfall-feature
  description: Sequential plan with approval gates and evaluated review.
  engine: vogon
  params:
    workflow: waterfall          # plan name, via the workflow cascade
    planningRecipe: analyze      # everything else is plan parameters
```

| Parameter | Meaning |
|---|---|
| `workflow` | Plan name, resolved via the cascade (`workflows.md` §6) |
| `workflowPath` | Plan document at a concrete path in the project |
| *everything else* | passed through to the plan as caller params |

`workflow` and `workflowPath` are alternatives. If both are missing and nothing can be read from the task text either (§2.1), the spawn fails immediately and the process is closed — no process that stands idle forever.

### 2.1 Intake — from the task text to the plan parameters

A worker gets its task as a sentence, a plan wants named values. In between stands the intake: **explicit params always win**, a model call happens only if mandatory fields are still missing afterwards and there is a text from which they could be read. Whoever spawns precisely pays nothing.

If the **plan itself** has to come from the text, there are **two** stages: first the choice of the plan (as an enum over the plans that actually resolve — a hallucinated name that happens to exist would start the wrong plan), then its parameters. One stage cannot do both: which fields exist is a property of the plan that the first stage only chooses. If the chosen plan brings nothing that the caller has not already set, the second stage is dropped.

`params.intake: none` switches off the whole step — this plan is never fed from prose, and a missing parameter is a start error instead of a question to a model. A document path in the text is taken over without a model; it already stands there verbatim.

After the start the run id stands under `engineParams.workflowRunId`; that is the only connection between process and run. The plan itself is **not** copied: it is frozen as a snapshot in the journal at `start()` (`workflows.md` §7).

From Arthur's point of view Vogon plans are **recipes like any other** — `recipe_list` shows them, the description decides. There is no `strategy_list` tool.

---

## 3. What Vogon can do that a pure workflow cannot

Three things, all tied to the binding:

### 3.1 Representation outward

If the run stops at a `gate_task`, the owner process gets a `ProcessEvent(BLOCKED)`. The parent — typically Arthur — can point the user to it in the chat. **The run does not do this itself**: Vogon is no agent, it does not sit in the conversation, it hangs underneath.

The inbox item is always created, in both operating modes. It is the waiting point; the representation comes in addition.

### 3.2 Second answer path

Besides the structured inbox answer, a chat text passed through by the parent is accepted as an answer:

| Gate type | Evaluation |
|---|---|
| `APPROVAL` | Word list (`yes`/`ok`/`continue` → approved, `no`/`stop` → rejected), only on the whole utterance |
| `DECISION` | Match against the declared `options` |
| `FEEDBACK` | Full text |

If nothing fits, **the gate stays open** and the question can be repeated. "Yes, but check X first" is no yes — that would be a consent that nobody gave.

Technically the chat path writes **the same inbox answer** that the form would have written: one completion path, one audit trail, one exactly-once protection.

**Only a human answers on this path.** A `UserChatInput` is no proof of that: an orchestrator that steers via `process_message` sends the same type with `fromUser = "process:<id>"`, a trigger spawn its source tag. Vogon therefore lets through only senders that look like a `UserDocument.name` — no `process:`, no `_` service account, no `@system` — and **does not replace a missing sender** with the session owner. This replacement was the gap: an agent's "ok" landed as the human's consent in the inbox item. Whether the named human may answer *this* item is then decided by the authorization in the gate service.

### 3.3 Return channel

At the terminal the result goes via `summarizeForParent` to the parent — text plus typed payload from the `result:` block. Vogon reads it from the journal instead of keeping a copy of its own: the run is the authority over its result.

### 3.4 Context for workers

`inheritContext:` on an `agent_task` puts a `## Parent context` block in front of the worker prompt (`none` / `summary` / `all` / `last:<n>` / `strength:<min>`), rendered from the conversation of the owner process. If there is nothing to inherit, a pointer to `process_history_text` stands there — pull instead of push.

This requires an owner process and is checked **at the start**: a plan with `inheritContext:`, started headless, is rejected instead of silently running without context.

---

## 4. Writing a plan

Grammar, task types, transitions, bounds, deadlines: [workflows.md](workflows.md). What is typical for a Vogon plan:

```yaml
writer:
  type: agent_task
  recipe: ford
  enterCounter: rounds
  params: { prompt: "Write the chapter. Feedback: ${state.review}" }
  storeAs: draft
  on: { success: review }

review:
  type: agent_task
  recipe: ford
  params: { prompt: "Evaluate the draft. Answer as JSON with score 0.0–1.0." }
  score:
    bands:
      - { atLeast: 0.7, outcome: approved }
      - { default: true, outcome: revise }
  storeAs: review
  on: { approved: publish, revise: check_rounds }

check_rounds:
  type: condition_task
  transitions:
    - if: "#state['rounds'] >= 4"
      to: ask_human
    - else: writer
```

The `resetCounters: [rounds]` belongs on the state that **begins** the section — otherwise a second pass inherits the counter value of the first and gives up after one round.

**Slartibartfast** writes such plans with the preset `slartibartfast` (manual: `_vance/manuals/slartibartfast/vogon-architect/SHAPE.md`). The sister preset `magrathea-architect` writes the same grammar for headless-running automations — the difference is the advice, not the format.

---

## 5. Lifecycle

```
start   → binds session + owner process, starts the run, remembers the run id, → IDLE
runTurn → UserChatInput  : attempt to answer a waiting gate (§3.2)
          ProcessEvent   : BLOCKED → process BLOCKED; DONE/FAILED → close the process
suspend → pause the run      (pauseRun)      + process to SUSPENDED
resume  → resume the run     (resumeRun)     + process to IDLE
stop    → stop the run       (stopRun)       + close the process (STOPPED)
```

The second column is not bookkeeping: `ThinkEngineService` only delegates, so the engine is the only place that writes the status. A process that merely pauses its run stays schedulable in a SUSPENDED session; one that merely stops its run leaves the caller a delegation pointer to something that never finishes. `stop` therefore also closes if **no** run had been started yet (intake window, see §2.1).

Conversely the same holds from below: if the run ends without task completion — stop, watchdog fail, bounds exhausted, no matching transition —, the runner reports this to the owner process via the same `ProcessEvent` path as a regular terminal. Otherwise the Vogon waits for an event that never comes.

Everything else — state transitions, retries, counters, judgments, bounds, watchdog — belongs to the runner and is deliberately not duplicated here.

`planShaped()` is **false**: the run with steps is the run underneath, and the runs view shows it there (with a session link back). Listing both would mean showing the same plan twice.

---

## 6. Session mode: the chat identity (2026-10)

With `engineParams.sessionMode: true` Vogon becomes reactive: **the runner stays the
mechanics, a Ford-adapted chat agent becomes the identity** (Hactar/Wowbagger
pattern; design and decisions F1–F5:
`readme/vogon-agent-identity.md`).

**Spawn forms (F4).** Spawned with `workflow`/`workflowPath`: worker form —
auto-kick as in the headless path, steerable mid-run ("how is it going?" from the parent turns the
identity), the terminal closes the process as always. Spawned without a plan: chat form —
the engine waits (Ford semantics, no greeting turn), the plan comes via `vogon_start`,
**re-arm instead of close**: DONE/FAILED concern the run, the identity survives and
narrates the result. The form is persisted as `engineParams.chatIdentity`.

**Gate answers stay mechanical (F1).** The `tryAnswer` word list path runs
**before** the agent turn: a consumed answer ("yes", "ok", "no") costs zero
LLM calls and lands in the one audit trail as in headless mode. The identity has
**no** gate answer tool — the answering authority stays with the human plus the
inbox form; the agent explains and reminds (open gate in the status block).

**Run events as wakeups (F3).** BLOCKED parks the process as always on
`BLOCKED` (§3.1) and wakes the chat identity; terminal events re-arm (IDLE) and
wake. The session loop additionally writes a neutral `[run]` history note —
the terminal survives an LLM error and is forensic via `process_history_text`.

**Status from the journal.** The status block in the prompt is rendered per turn from the
Magrathea projection (status, plan, current state, runtime, open
gate, last result) — "how is it going?" without a tool call. `vogon_status` reads on
request the full projection (variables, result payload).

**Start and intake (F2, way A).** `vogon_start` (workflow/workflowPath as alternatives,
plus plan params and `task` text) delegates to the same start path as a spawn,
including `VogonIntake` — intake errors come as a tool result into the turn, the
chat form survives a failed start. A start presupposes that the previous run is
stopped or terminal (`vogon_stop`). Plan changes go through a
Slart spawn (`vogon-architect`) — the identity never edits a plan document.

**Suspend (chat form).** Parks only the conversation lane; the run keeps running —
a Magrathea run is server work in the runner, no chunk factory like Wowbagger's
pool. Resume does not touch the run. `stop` (session/process close) stops the run
hard and closes — also in the chat form.

**Surfaces.** Tools `vogon_start`/`vogon_stop`/`vogon_status`, role-gated to
`vogon` (invisible to other engines); recipe `vogon-chat` (listed, prompt
`_vance/prompts/vogon-prompt.md`); diagnosis `//vogon [state|info]` — read-only,
`runsOnLane=false`, also works headless.

---

## 7. Open points

- **Bounds vs. session quota.** The run counts against the quota of its session, the plan brings its own `bounds`. Which applies first is not decided.
- **Assignment of the second answer path.** If several Vogon runs hang under the same Arthur, a passed-through chat text is ambiguous. Today the run whose process receives the message gets it; the inbox path stays open for all.
- **Marvin might need the same start validation.** It checks `ctx.userId()` only at runtime and lets a node fail in the middle of the run — the capability check at start is the better answer.

History and rationale of the rebuild: `planning/archive/vogon-magrathea-merge.md`.
