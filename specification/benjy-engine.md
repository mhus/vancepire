# Vancetope — Benjy Think Engine

> **Benjy** is the **iterative orchestration engine for small /
> local models**. It carries the loop control in the **engine**:
> state, verification, retries and escalation are deterministic
> code; the model is called only at narrow, schema-bound edges —
> deciding (interpret / route), doing (a fresh Ford worker per item),
> assessing (evaluate / reflect).
>
> Where Frankie is the **LM agency** variant (the model steers the
> loop itself), Benjy is the **engine agency** variant for setups
> whose models cannot carry loop discipline. Codename after
> H2G2: Frankie and Benjy are the two lab mice — two
> coding workers, a sibling pair.
>
> Design plan and history (22 decisions with rationales,
> rejected variants): `planning/archive/benjy-engine.md`. Implementation:
> `readme/benjy-engine.md`.
>
> See also: [think-engines](think-engines.md) | [frankie-engine](frankie-engine.md) | [ford-engine](ford-engine.md) | [light-llm-service](light-llm-service.md) | [recipes](recipes.md)

---

## 1. Role and classification

| Engine | Agency | Model assumption | Stop |
|---|---|---|---|
| `arthur` | LLM (conversational) | large — hub carries the thread | never DONE |
| `frankie` | **LM agency** — model steers the loop | large — loop discipline in the model | natural / terminate / safety net |
| `marvin` | upfront plan tree | large (PLAN call upfront) | DONE when root completes |
| `vogon` | frozen plan, does not think itself | n/a (verdicts = spawned workers) | end of plan |
| **`benjy`** | **engine agency, transitions LLM-validated** | **small/local — discipline in the engine** | **DONE when reflection gate `achieved: yes`** |

**Use cases:**

- **Iterative tasks with a verifiable result** —
  `benjy-coding`: delegate item work to Ford doers, check mechanically
  (build/test/lint as ground truth), assess against criteria,
  reflect against the goal at the end.
- **Setups without a large model**: all calls run small — the
  engine degrades cleanly (menu choice instead of planning, retry instead of
  escalation, mechanical fallbacks instead of a route LLM).

**Three delineation sentences** (that every reviewer asks):

- *Why no `benjy` recipe on Frankie?* Because Frankie has LM agency:
  a small model still **decides** itself where it is overwhelmed. The difference
  is structural (where the loop lives), not parametric — engine vs. recipe
  holds the right way round here.
- *Why not Marvin with a small model?* Marvin needs a large structured PLAN
  call upfront — exactly what small models cannot do reliably. Benjy
  interprets minimally (bounded first batch, `maxInitialItems`) and decomposes
  incrementally at branches.
- *Why not Vogon?* Vogon executes a pre-written, frozen plan and does not think
  itself. Benjy thinks at the transitions (route/eval are LightLm calls of the
  engine), its items are runtime data. Combination: a Vogon phase can
  hand micro-iteration to `agent_task` with recipe `benjy-coding`.

## 2. Core principle

> **Frankie carries the loop control in the model. Benjy carries it in
> the engine.** Mechanics (state, verification, retries, escalation)
> are deterministic code; the model is called only at narrow,
> schema-bound edges.

Consequences:

- Every controller call is a **LightLm single shot with a schema**
  (`callForJson`, Jeltz retry loop) — no tool use, no spawn per
  verdict (in contrast to Vogon, where every verdict is a worker).
- Every doing call starts with **virgin, tiny context**:
  one item per Ford doer spawn; a retry is a **new** spawn
  with error context in the prompt, never a re-steer (worker history
  does not grow).
- **Two-stage evaluation**: mechanical verification first
  (facts, no LLM), LLM eval only for what cannot be mechanized —
  and doing small/cheap (many calls), eval allowed large (few
  calls; a wrong verdict burns all savings).
- **"Solved well" is at every point in time a checkable list** in the
  process doc: the interpret call fixes the goal reading and the
  acceptance criteria; everything that follows is measured against it.

## 3. Architecture: the task queue is the state

Benjy's state is a **persisted FIFO queue of tasks** in
`engineParams.benjyState`; every LLM call, every worker spawn, every
check is a task. The loop: `pop → dispatch → result handler
enqueues successors`.

```
┌─ INTERPRET  LightLm: goal → taskType, criteria, first item batch
├─ DO         spawn Ford doer (async) → IDLE; reply wakes the lane
├─ CHECK      exec_run via WorkTarget (ground truth, no LLM)
├─ EVALUATE   LightLm: item result vs criteria → pass|fail|needs_change
├─ CLOSE      mechanics: close item, todos projection
├─ REFLECT    LightLm: goal level — achieved? (gate before DONE)
├─ ROUTE      LightLm: ONLY at branches → queue operations
└─ DONE       mechanics: closing synthesis, closeProcess(DONE)
```

**Where the intelligence sits:**

- **Happy-path successors are mechanics** — chain template per
  `taskType` (§4): `do → check → evaluate → close` for coding etc.
  Eval `fail` is a **mechanical retry** with error context up to
  the attempt cap — no route call.
- **Route fires only at branches**: check failed,
  item cap reached, new inbound message, reflect gaps, queue empty with
  open items. Route **emits queue operations**
  (`retry | split | revise | escalate | ask_parent | done | reset |
  blocked`), there is no abstract action type.
- **Persistence order** (crash consistency): every queue transition
  is first persisted atomically in `benjyState` (one Mongo doc),
  only afterwards do side effects run (todos projection, journal,
  spawn). Queue and items are the authority; todos and journal are
  projections and regenerate from the caught-up
  result handling. Stop/restart at any time: resume = keep popping.

**Async boundaries**: a `do` task spawns the doer (parented to Benjy)
and ends the turn (status IDLE). The doer's answer comes as
`SteerMessage.Reply` via the pending queue and wakes the lane
(auto wakeup); the reply handler enqueues the rest of the item's chain.
`ask_parent` parks on BLOCKED — the question goes as a ProcessEvent
to the parent, the answer comes back as steer into the drain.

**Inbound → queue operations** (two levels, one translation point;
drained at the cycle edge):

| Inbound | Queue operation |
|---|---|
| First user message (goal) | Set goal, interpret enqueued |
| Message during the run | Route task with the message |
| Answer to `ask_parent` | Question cleared, route task with the answer |
| Reply of the in-flight doer | Rest of chain enqueued, doer closed |
| Terminal event of the doer without reply | Route task (worker ended before answering) |
| Everything else (ToolResult, PeerEvent …) | ignored (logged) |

## 4. Chain templates and features

The verification stages apply per `taskType` (§4c classification —
the interpret call delivers `taskType` as a field, no call of its own):

| taskType | Chain | Per-item eval |
|---|---|---|
| `info` | `do → close` | no |
| `coding` | `do → check → evaluate → close` | yes |
| `planning` / `analysis` | `do → evaluate → close` | yes (quality) |

Features are **recipe configuration** (mechanics fixed, semantics as
feature, composition in the recipe):

```yaml
params:
  doRecipe: benjy-do-coding            # mandatory
  taskTypes: [info, coding, planning, analysis]
  features:
    interpret:   { recipe: benjy-interpret }    # mandatory
    route:       { recipe: benjy-route }         # off = mechanical fallback policy
    check:       { command: "mvn test" }          # off = no mech. verification
    # skills = stage skill composition (§4a): bodies + INLINE docs
    # of configured skills move into the stage prompt
    evaluate:    { recipe: benjy-evaluate, skills: [review-method] }
    reflect:     { recipe: benjy-reflect }        # off = DONE on empty queue
    escalation:  { recipe: coding }               # delegation to Frankie
  criteriaSources: [{ ref: "req/checklist.yaml" }]   # optional
  maxStagnation: 15         # safety net, see §6 — tasks without progress, not volume
  maxReflectNo: 3           # convergence cap, see §6 — reflect verdicts without DONE
  maxItemAttempts: 3
  maxWallclockMinutes: 30
  maxTokens: 2000000
  maxToolCalls: 15          # → doer maxIterations (tool budget per item)
  maxInitialItems: 5        # structural cap per item batch (#23)
  workTarget: { kind: RUNNER }
```

Rules:

- **Fail-fast on the first loop entry**: unknown feature keys,
  unknown task types, missing interpret/do recipe report with
  a clear message — recipe snapshot semantics as everywhere.
- Switched-off stages **drop out of the chain** — the chain
  never references an inactive stage. `route: false` is the
  cheap mode ("Vogon-light for dynamic item lists"): retry up to
  cap → escalation → BLOCKED, purely mechanical.
- `criteriaSources`: documents (brain) are injected via
  `doc_read`; every criterion optionally carries `sourceRef`
  (traceability). The plan decides per criterion: item
  or end check.
- **Stage skills** (`features.<stage>.skills`, only interpret/route/evaluate/reflect):
  the controller stages are LightLm single shots without a tool loop — configured skills
  are **composed**, not activated (body + INLINE reference docs into the stage prompt;
  details [light-llm-service](light-llm-service.md) §2a). The selection deliberately lies in the **Benjy recipe**,
  not in the shared internal profiles: a skill only for the evaluate stage of `benjy-coding`
  would otherwise have to override `benjy-evaluate` for the whole scope. The activation mode of the
  skill does not matter (a deliberate recipe decision like `defaultActiveSkills`); the
  `allowedSkills` whitelist of the process is respected — refused names stand once at start
  in the journal and are filtered per call. **Checked once at start**
  (`SingleShotSkillComposer`, against the scope of the process): a stage skill that does not resolve,
  is disabled or is not composable (ON_DEMAND docs, tools-only) parks the
  run **BLOCKED with a diagnosis before the first controller call runs**. Bundled recipes
  stay without stage skills — tenant/project configure via recipe override. Entries are **exact**
  skill names: a stage skill is composed into the call, so it is deliberately chosen — a `@label`
  or `!` entry is a configuration error (selectors decide only about relevance,
  [skills.md](skills.md) §7e). The doers have a tool loop; their recipe says via
  `relevantSkills` which skills make sense: `benjy-do-coding` chooses `["@coding", "@design"]`, the
  bundled coding skills are set to `activation: agent` and thus appear in the "Available
  skills" list of the doer — it activates itself what fits the item.
- **Hub skill inheritance**: active (sticky) skills on the Benjy process move into every
  doer spawn — as normal activations (`fromRecipe=false`, args taken over), in addition to
  the `defaultActiveSkills` of the doer recipe, filtered through **its** `allowedSkills` whitelist.
  Whoever sets `/skill typescript-style` on a Benjy run means the work, not the routing —
  the controller stages stay deterministic through the recipe configuration. A skill discarded by the
  doer whitelist produces a visible journal entry, no silent drop.
- `maxToolCalls` is the tool budget per item (#16): `>0` cap,
  iteration belongs to Benjy, not the doer.
- `maxInitialItems` is the **structural item batch cap** (#23):
  interpret `initialItems` as well as route `split`/`revise` items are
  capped to the value (truncate + journal entry — never silent; cap < 1
  = explicitly "no cap"). The number replaces the earlier purely
  prompt-based minimal rule ("first 1–3 items"): the shape of the question
  limits the shape of the answer. The rest of a larger task
  follows via reflect gaps → route split — with the facts of the
  previous items in the digest. Default 5 instead of 3, because reflect is the
  continuation organ and a premature DONE is the more expensive error;
  whoever knows the structure of a task raises the value. Per-task `thinking`
  (reasoning level) can be set by the route; small local models
  degrade automatically to OFF via the capability downgrade.
- **Variants are recipe configuration** — mechanics stay, only the
  doer and stage set change. Bundled: `benjy-coding` (full
  pipeline, check command pins the project), `benjy-research`
  (research doer `benjy-do-research` via the `research_*` tools,
  taskTypes info/planning/analysis), `benjy-batch` (route-off
  cheap mode, `maxInitialItems: 10` — structure from the
  task text). Project-specific variants arise as a
  project recipe or via Slart (`benjy-architect`,
  `OutputSchemaType.BENJY_RECIPE`): the architect validates against
  the same `BenjyFeatureConfig` fail-fast and resolves every
  reference — a broken variant recipe fails in the authoring
  gate, not only at the first loop entry.

## 5. State model: `benjyState` and chat memory

**Two stores with different protection needs** (only one of them is
compactable):

| | where to | why |
|---|---|---|
| **Machine data**: queue, items, criteria, counters, in-flight worker ref, taskType | `engineParams.benjyState` (structured) | Compaction must **never** touch it — a compacted counter is a deleted counter; after resume the machine must continue exactly |
| **Knowledge**: route decisions with `reason`, check facts, eval verdicts, doer summaries, **dialog** | **own process chat history** | Compactable **by intent**; the digest renders bounded anyway |

The chat history is **one chronological thread with three
entry kinds** (journal + dialog, one medium):

- **Journal entries** (engine-written): short task records
  (type, item ref, result), always ending with the **open rest**
  (worklist from the queue — lab notebook principle; older worklist blocks
  are history). Formatted as **markdown** — both surfaces
  render it (web: MarkdownView, foot: MarkdownAnsiRenderer), and
  nothing parses the journal back, so style is free: record head
  (stage + item ref, up to the first `": "`) bold, worklist as an
  `**Open:**` line with inline code chips (`·`-separated).
- **User turns** (framework): spawn goal as the first message, every
  steer message in **verbatim wording** — the journal summarizes,
  the dialog must not ("things in sequence" needs the wording).
- **Assistant turns** (engine-written): ask_parent question,
  BLOCKED diagnoses, closing synthesis.

The LLM **never** writes itself. Execution authority stays the
queue; the journal is never parsed back.

**Todos as a projection** (§9): Benjy uses `TodoItem` /
`ThinkProcessService.addTodos|updateTodos|removeTodos` with the same
server IDs (sequential, never reused). The service only persists
— the engine emits the derived
`TODOS_UPDATED` frame to the session after every mutation (`PlanModeEventEmitter`,
the same emit path as Frankie's `todo_*` tools), so that foot/web
show the same progress box. The LLM gets **no** `todo_*` tools;
every mutation is a derived effect of validated route/eval
results. On DONE Benjy throws the projection away (`setTodos` empty +
empty frame): the final report carries the item list, foot keeps the
last box in the scrollback; on reset the engine likewise emits the emptied
list. `TodoItem`/`TodoStatus` stay untouched — fails,
escalation, counters are `benjyState`-internal.

**Three-layer rule**: client sees todos (projection) → engine
holds `benjyState` (authority) → route/eval calls read a
**bounded digest** from the authority (a small, structurally stable
window for small models, never the raw history; open
dialog turns verbatim — as long as they are open, they are at the
tail and survive the sliding window).

## 6. Safety nets (mechanics, no prompt admonitions)

**Volume is no danger — stagnation is.** A round counter measures the
wrong quantity: too low it decapitates legitimate work, too high a loop burns
the quota before it dies — there is no good value. The nets
therefore measure state progress and costs, never the amount of tasks executed.

**Two effects, clearly separated:**

- **Checkpoint question** (BLOCKED with a question instead of a verdict): the diagnosis goes as
  `pendingQuestion` to user/parent (ProcessEvent). The answer **grants
  anew** (streak/convergence counter reset, token budget re-baselined from the current
  consumption, wallclock phase restarts) and flows as a
  route trigger into the loop — the model is never asked to judge its own
  limit. Nobody answers or "stop" → the process stays on
  BLOCKED.
- **BLOCKED with diagnosis** (terminal): only the last exit — route
  decides `blocked`, route stuck, schema exhaustion, engine error.

| Path | Source | Effect |
|---|---|---|
| Stagnation streak | `maxStagnation` tasks **without observable progress** | first mechanical escalation of the open items to `escalation.recipe` (once), otherwise checkpoint question |
| Wallclock per phase | `maxWallclockMinutes` (Frankie semantics: per running work) | checkpoint question + diagnosis |
| Controller token budget | consumption (tokens − grant baseline) > `maxTokens` | checkpoint question + diagnosis — LightLm bypasses lane locks, the budget protects the tenant quota; answer re-grants |
| Convergence cap | `maxReflectNo`× reflect `partially/no` without DONE | checkpoint question — the verdict of the controller does not converge (the "no loop") |
| Route stuck | identical route decision 3× on unchanged state | BLOCKED + diagnosis |
| Item attempt cap | mechanical retries > `maxItemAttempts` | route (branch) → escalation; a route `retry` on the capped item is discarded mechanically: item `failed`, reflection gate decides the outcome |
| Schema exhaustion | LightLm retry budget of a controller call exhausted | BLOCKED — escalation trigger, no loop |

**Progress (stagnation metric)** is explicit and exclusive: item reaches terminal state, criterion changes status, new items or criteria arise, reflection/DONE gate runs. Everything else — spawn, check, verdict without state effect, retry — counts as stagnation. The terminal gates always run (their convergence is guarded by the reflect counter, not by stagnation). All counters live in the `benjyState` (compaction-free); an answered question resets streak and convergence counter, only a token checkpoint shifts the grant baseline — the cost counters stay truthful for the final report.

Escalation is **error-based** (the small model fails), not a performance optimization: it fires via route, after item cap or after stagnation (the pending do tasks of open items are switched to `escalation.recipe` instead of duplicating them), delegation to e.g. Frankie's `coding`.

## 7. Lifecycle and status

- `start`: initialize state; if a goal is present, interpret is
  enqueued; status IDLE. No greeting — the first message drives.
- `runTurn` / `steer`: drain inbox → translate into queue operations and
  dialog turns → loop, until the queue is empty or an async boundary
  (IDLE with a waiting doer, BLOCKED with a question).
- `resume`: **keep popping** — the queue can hold ready tasks from before
  the suspend; resume does not mean "wait for a message".
- `suspend`/`stop`: framework status flips; the loop checks the
  live status at the head of every iteration (like Frankie).
- `asyncSteer() = true` (like Marvin): steers do not block the
  parent lane; completion via ProcessEvent, `summarizeForParent`
  delivers the closing synthesis (or the open question on BLOCKED).
- **DONE path**: the `llm:reflect` gate takes precedence over route's `done`
  — `achieved: yes` sets all open criteria to pass and
  closes with DONE; `partially/no` goes as a branch to route
  (gaps → items), the no loop is caught by the convergence cap (`maxReflectNo`, §6). The
  DONE report is a deterministic closing synthesis from the
  state (goal, criteria with evidence, items, counters) — no
  additional LLM call.

**Spawners**: Arthur (`process_spawn`, recipe `benjy-coding`) and
Vogon plans (`agent_task`). Nothing about Arthur is Benjy-specific;
the choice Frankie-vs-Benjy is the spawner's business (model landscape
of the tenant), never Benjy runtime. A delegation manual for
orchestrators lies under `_vance/manuals/benjy-delegation.md`.

**RootDir pinning**: a RUNNER target without `targetName` resolves
process-locally (lazy temp root dir). Benjy resolves the root dir name
once per do spawn and pins it into the doer params — check and
doer share a workspace. (Without pinning the
check verified a directory into which nobody had written.) Artifacts
that are to survive the DONE close need a **named**
root dir (set `workTarget.targetName`) — temp root dirs are disposed of when
the creator process closes.

## 8. Model strategy (heterogeneous, per alias)

| Call kind | Frequency | Model |
|---|---|---|
| `benjy-route` | medium (branches only) | small (e.g. `default:fast`) |
| Doing (Ford doer) | high | small with fallback chain (`default:code`) |
| `benjy-evaluate` | low (1× per item) | medium/large permissible (`default:analyze`) |
| `benjy-interpret` | 1× per task | medium/large permissible |
| `benjy-reflect` | 1–2× per task | medium/large permissible |

All alias-based via the settings cascade; the tenant reconfigures,
Benjy code stays unchanged. On a purely local setup all
calls run small — feasibility is the primary goal (speed is
no selection criterion against Frankie).

## 9. What Benjy is NOT / v1 limits

- **Not a hub** — no user chat; ambiguity goes out as `ask_parent`.
- **No upfront plan tree** (Marvin), **no phase YAML** (Vogon),
  **no LM agency loop** (Frankie — stays for large models the
  cheaper coding worker: a turn with Frankie costs less than
  three LightLm calls if the model can carry the discipline).
- **No `todo_*` tools**, no tool use in controller calls
  (LightLm is single shot), no direct access to MongoDB.
- **v1 is serial and worker mode**. Named v2 points (mode table
  in the plan §12.1): session primary (session stays open for
  follow-up tasks), parallel items (pop two ready tasks), `plan`
  feature (step templates), `report` (compliance matrix as a doc),
  engine commands (`/benjy …`), Lunkwill connection.

## 10. Tests

- **Unit** (deterministic — engine agency advantage: LightLm answers
  are mockable single shots, queue handlers are pure functions):
  state codec round trip, feature config fail-fast + chain templates,
  digest bounding, recipe consistency of the bundled recipes,
  checkpoint grant semantics (answer re-grants, counters stay true).
- **E2E** (`qa/ai-test`, `@Tag("llm")`, `BenjyCodingAiTest`): a real
  task, full chain up to DONE; threefold acceptance — mechanical
  (files + test run of the test), structural (doer processes,
  criteria pass, journal) and an **independent LLM judge**.
- **Implementation boundary** (plan §11a): other think engines and
  framework surfaces stay untouched; shared LightLm additions
  (`params.thinking`, usage in `LightLlmJsonAnswer`) are additive.

## 11. Relation

- `planning/archive/benjy-engine.md` — design plan and history (binding
  for *why*; this spec is the product truth for *what*)
- `readme/benjy-engine.md` — implementation docs (files, details)
- [think-engines](think-engines.md) — lifecycle contract, registry
- [frankie-engine](frankie-engine.md) — sibling (LM agency)
- [light-llm-service](light-llm-service.md) — controller calls
- [recipes](recipes.md) — recipe system, spawn path
- Belcak et al. (NVIDIA Research 2025), arXiv 2506.02153 — analyzed
  basis (without the ML path)
