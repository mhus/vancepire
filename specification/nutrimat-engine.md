# Vancetope — Nutrimat Engine (Loop Lab)

> **Nutrimat** is the experimental think engine for researching
> loop types. A framework (`AbstractNutrimat`) carries the turn shell and
> a closed outer contract (Ford worker interface); the
> loop types live in exchangeable **natures** — the first five
> (`janx`, `redbull`, `clubmate`, `absint`, `salitos`) and the coffee natures
> (`filter`, `cappuccino`, `espresso`, `ristretto`, `mokka`, `affogato`,
> `macchiato`, `cortado`, `lungo`) and `doppio`. A comparison lane in `qa/benchmark`
> measures them against each other (§8).
>
> See also: think-engines (registry, lifecycle),
> ford-engine (the base of `janx`),
> structured-engine-output (terminal contract),
> recipes, light-llm-service
> (judge calls). Design history: `planning/archive/nutrimat-engine.md`.

---

## 1. Purpose — and what Nutrimat deliberately is not

Nutrimat is a **lab**, no production strand: loop types are
implemented, preserved side by side and compared. Two consequences
are binding:

- **Independence.** The loop logic is *adapted*, not linked, against
  the productive engines (Ford, `StructuredActionEngine`,
  `ActionLoopJudgeService`). Only infrastructure is shared (AiChat,
  LightLlm, chat log, memory compaction, guards). Drift between Nutrimat
  and Ford is thereby a measurement result, not a defect — what proves itself in the lab
  moves by hand into the productive strand.
- **Preserve broken states.** A nature may stand in an unfinished
  state in the tree; it merely must not break `mvn install`.

The natures are **examples of openness, no catalog**: the list is not meant to be
complete. Only the outer contract (§3) is closed — every nature,
known or new, is thereby usable by Arthur as a worker and standalone like Ford.

## 2. Architecture: `AbstractNutrimat` + one bean per nature

```
vance-addon-brain-nutrimat/                     (addon module, de.mhus.vance.addon.brain.nutrimat)
  AbstractNutrimat          — turn shell + loop primitives, runLoop abstract (implements ThinkEngine)
  NutrimatInterruptedException — ESC/pause from round(), caught by the shell
  NutrimatExhaustedException — the reactivated "exhausted" (exception, no state)
  NutrimatJudge             — LightLlm judge for clubmate (exhaustion)
  janx/NutrimatJanx + JanxSafetyNet  redbull/NutrimatRedbull  clubmate/NutrimatClubmate  absint/NutrimatAbsint  salitos/NutrimatSalitos
  filter/  cappuccino/  espresso/  ristretto/ (+ RistrettoSafetyNet)  mokka/
  affogato/ (+ AffogatoCritic)  macchiato/  cortado/  lungo/        — the coffee natures, one package each
  doppio/NutrimatDoppio
  NutrimatCommandHandler      //nutrimat control plane (EngineCommandHandler)
```

- **`AbstractNutrimat` is a mandatory parent.** The lifecycle methods
  (`start`/`steer`/`runTurn`/`resume`/`suspend`/`stop`) are `final` and
  implement the Ford worker contract; a nature cannot
  break the shell. **The base delivers frame and mechanics, the nature owns
  the loop:** every nature implements `runLoop` itself and builds it from the
  primitives — `round()` (one model call; checks the interrupt **first**
  and throws `NutrimatInterruptedException`, the shell parks the turn —
  ESC thereby works in every loop without a check of its own), `dispatchTools()`,
  `appendInterimRoundText()`, `narrate()`/`narrateRound()`, `report()`
  (accounting channel: noted in the loop state, pushed as NOTIFY),
  `jsonObjectOf()` (read a JSON verdict of the model, tolerant of fences/prose),
  `haltRequested()`, `invokeTool()` (dispatch a single call without
  appending anything — for a loop with its own control tool, cortado),
  `withModel()` (the same turn inputs with a second model; shares
  messages and tools, resolves via `EngineChatFactory.forModelSpec` —
  macchiato), `LoopInputs.withToolSpecs()` (fixed other tool specs on
  the same message list, e.g. `List.of()` for a tool-less plan or
  reflection round) and `LoopInputs.withDerivedToolSpecs()` (specs derived from the
  current surface, e.g. plus a control tool). The outcome is a `TurnOutcome` (`terminal`, `failed` —
  hard failure with verbatim text, worker → `INCOMPLETE`; `recovered` —
  partial work, framed toward a parent as "TASK FAILED … partial"). Stop
  policy, budget, nets and exits belong to the nature; duplicating code
  between natures is expressly allowed — natures are
  independent experiments, a property of one never pulls via
  the base into another. The base knows only two nature-side
  queries: `iterationBudget()` (for `//nutrimat status`/`set maxturns`,
  `0` = no budget — enforced in the loop of the nature) and
  `exhaustedStopsUntilUserInput()` (continue gate of the shell, redbull only).
- **The tool surface lives** (`ToolSurface`, shared by all copies of the
  `LoopInputs`): if a batch activates a deferred tool via `tool_description`,
  `dispatchTools()` / `invokeTool()` reload the surface,
  and the next round offers it. The deferred tools stand by name in the
  prompt (server-tools §14.3). A nature therefore queries `toolSpecs()` / `tools()`
  per round instead of keeping them. All natures report `supportsDeferredTools()` and are thereby subject to the schema token budget (server-tools §14.2). Nutrimat has no worker pool
  (`toolPoolLabels()` empty).
- **One `ThinkEngine` bean per nature**, name `nutrimat-<nature>`. Pinned
  identity per nature (no floating `nutrimat` alias — Trillian lesson);
  a process is thereby always assigned to its loop. The nature ID must match
  `[a-z0-9]+` (the name is split once, the ID lands in recipe names) —
  a violation fails at boot via the registry indexing.
- **State** of the shell: per turn in the turn frame; what survives the turn lies
  in `engineParams.nutrimatState` (tolerant load, Zaphod lesson). There is
  **no** new `ThinkProcessStatus` — `exhausted` lives in the turn, not in
  the DB.

## 3. Outer contract (the Ford interface)

What a spawner sees of **every** nature — independent of the loop:

| Aspect | Contract |
|---|---|
| `steer` | Blocks the lane until the turn is finished and returns the reply (`asyncSteer = false`) |
| Turn end | The reply is the assistant message; persisted are user input + final reply as well as the intermediate round texts as an interim work log (`kind=interim`, filtered from every LLM path — see §7) |
| Status | A reply leaves the process in both roles `IDLE` (Ford state: `BLOCKED` means obstacle, not "done" — orchestrators read it as a question) |
| Runaway / hard case | Per nature (§4): redbull/clubmate their budget, janx the Ford nets, clubmate additionally a 30-min wall clock against a duration-extending judge, salitos/absint/doppio deliberately none (endless, the interrupt remains). An **empty answer** ends in every nature as a hard failure with text, never as a silent turn without a reply. Hard exits close a worker terminally `INCOMPLETE` (FAILED ProcessEvent to the parent) |
| Drain after turn | **Every drained inbox is processed exactly once as a turn** (live finding 2026-10-04: the double call let the original order restart after exhausted as a second turn — the continue gate saw a UserChatInput and correctly opened, the second processing of the same inbox was the error). The auto-wakeup loop stops when a turn has closed/parked the process (hard failure turn, ESC/`/pause`, CLOSED/PAUSED/SUSPENDED) — mid-turn messages from sub-workers stay in the queue, they fire **no** further turn on a terminated process (live finding redbull: the exhausted error had been sent, the drain loop nevertheless kept running) |
| Continue gate (redbull) | After a hard failure turn of a **primary** the shell discards incoming background events (exec_finished & friends) with a narration note instead of spinning a new loop — only a user input (e.g. "continue") starts the next loop run. Such a kick **resets the run state immediately** (not only at turn end): narration "loop reopened by user input", `nutrimatState` anew with `turns=0`, `awaitingUserContinue=false`, `lastOutcome=running` — `//nutrimat status` shows in the middle of the new run the open run, not the expired closed one. Marker: `nutrimatState.awaitingUserContinue`, hook `exhaustedStopsUntilUserInput()` (default `false` = Ford baseline; only redbull `true`) |
| Mid-loop ESC / `/pause` | Before every model call — structurally in `round()`, so for every nature, also with its own loop |
| Flags | `planShaped=false`, `producesUserFacingOutput=true`, `roles={}`, `allowedTools` = Ford worker baseline (discovery, spawn, doc read, research, settings read, work target layer) |
| SteerMessage | Only `UserChatInput`; everything else = warning + discard |

The terminal contract stays the existing one
(structured-engine-output §3,
think-engines §5).

## 4. Loop taxonomy

Every nature is a **standalone experiment** with its own loop; the
reference is `janx`. Common to all is only what the base delivers:
natural stop as the basic form (the first message without a tool call ends
the round), interrupt from `round()`, answer → `IDLE`, empty answer →
hard failure. A comparison against `janx` measures a whole loop.

| Nature | Loop |
|---|---|
| `janx` | **The Ford worker loop** (state 2026-10, ford-engine §4/§4a), copied, not linked: tool calls until the first message without a tool call **is** the reply; no routine round limit. Nets (`JanxSafetyNet`) measure getting stuck: idle-stuck (same batch 5×, `params.idleStuckThreshold`; status polls excepted + throttled), empty answer, model error, wall clock per turn 60 min (`params.maxWallclockMinutes`); `params.maxIterations` only opt-in. Safety stop → worker "⚠️ TASK FAILED" + `INCOMPLETE`, chat continuable `BLOCKED` ("continue"). Optional `params.validation` (data relay correction, up to 2×) |
| `redbull` | **Hard budget:** at most `params.maxIterations` rounds (default 40, recipe 12). Reached → `NutrimatExhaustedException`, the turn ends as a **visible error** — no continuation, no partial work rescue (not even model errors). On a primary exhausted ends the **work** of the process: trailing background events are discarded (continue gate, §3), only a user input starts the next run. Otherwise no nets — the budget limits |
| `clubmate` | **Budget with judge:** one budget segment of `params.maxIterations` rounds (default 12); exhausted → a **judge** (one LightLlm call, §5) sees the work (longest text **and** the tool calls) and decides: fresh budget with nudge (`extend`, without a fixed upper limit) or answer (`synthesize`, normal turn completion). Its own 30-min wall-clock net per turn brakes a duration-extending judge; a model error rescues the partial work |
| `absint` | **The stop is an accounting that the loop itself delivers:** a turn-local system instruction demands at the stop exactly one JSON object with a string field — `{"report": "…"}` (what the loop did and what came out). The report **is** the reply, is appended in the loop state (`nutrimatState.roundReports`, capped) and pushed as NOTIFY; no continue decision. No JSON → format correction, after 2 corrections the raw text counts as the report (the accountability is never empty). Round note with the words of the model. No nets except the interrupt |
| `salitos` | **The stop is a decision that the loop itself makes:** at the stop exactly one JSON object `{"done": true\|false, "reason": "…", "answer": "…"}` (turn-local system instruction). `done=false` → continue, the own reasoning is the nudge; `done=true` → `answer` is the reply (without `answer` = format error). **Endless by design:** no round limit, no decision limit. Every decision is published via `report()`. No JSON → format correction, after 2 corrections the raw text counts as the reply. No nets except the interrupt |
| `doppio` | **Every round is followed by a decision:** a work round (one model call, its tool calls dispatched), then always a separate decision call that must answer `{"done": true\|false, "reason": "…", "answer": "…"}`. Tool calls and their absence decide nothing; only `done=true` ends the turn, `done=false` puts the reason back as the nudge. The question is transient (not kept in the history); the call keeps the tool specs so the cached prompt prefix holds, a tool call there is not dispatched and counts as a format error. After 2 corrections the latest work text (else the raw decision text) is the reply. About twice the model calls of `salitos`. **Endless by design**, no nets except the interrupt |

### 4.1 The coffee natures

Each tests **one hypothesis** and has a measure in the comparison lane
(§8); planning document with hypotheses and order:
`planning/archive/nutrimat-coffee-natures.md`. Protocols are turn-local
system instructions — the shared prompt stays the same for all.

| Nature | Loop | Hypothesis |
|---|---|---|
| `filter` | **Fresh context per round:** before every round the working context is rebuilt — prompt + history of the turn, a note message (protocol + "YOUR NOTES SO FAR"), plus **only** the exchange of the previous round (assistant message + its tool results). Older tool outputs are gone; what the agent wants to keep it writes into a `NOTES:` block (if the marker is missing, the whole round text becomes the note). Natural stop = reply. A net only opt-in `maxIterations` → partial work (the notes) | A short fresh context beats growing history on long tasks / small models |
| `cappuccino` | **Visible budget:** the redbull loop (hard `maxIterations`, default 20, recipe 12 like redbull; exhausted → exhausted error), but before every round a transient budget message ("round 7 of 12 (5 left), 4 min elapsed", in the last round "LAST ROUND: answer now without calling tools"), which is removed again after the call. **No** continue gate — that is redbull's property | A visible budget changes behavior (answer earlier, less often exhausted) — counter-test to redbull |
| `espresso` | **Plan first:** round 1 without tools delivers a numbered plan (in the context, via `report()`), then execution with a `STEP <n>:` prefix per round; `PLAN REVISED:` reports a changed plan. Natural stop = reply. A net only opt-in `maxIterations` | Planning beforehand helps with multi-step tasks, costs with short ones |
| `ristretto` | **Mandatory reflection:** the janx loop with janx's nets (copy `RistrettoSafetyNet`), plus after every `reflectEvery` tool rounds (default 3; `0` = off) a tool-less reflection round ("what worked, where are you stuck, what is the next step") that stays in the context and is published via `report()`. Default 3, not 5: with 5 the idle-stuck net (threshold 5) fired before the first reflection | Regular reflection prevents getting stuck earlier than janx's idle-stuck net |
| `mokka` | **Prediction:** every tool round names `EXPECT: …`, the follow-up message begins with `MATCH: yes\|no` — the model evaluates its own prediction. Missing `EXPECT` → reminder (non-blocking). `mismatchThreshold` (default 2) misses in a row → tool-less reflection round. At the stop `report("predictions: H hits, M misses, X missing EXPECT")`; a leading `MATCH:` line is removed from the reply. Nets: opt-in `maxIterations`, wall clock `maxWallclockMinutes` (default 60) | Prediction errors are a confusion signal that a hash comparison does not deliver |
| `affogato` | **Critic from outside:** at the natural stop a LightLlm critic (§5) attacks the answer — it sees goal, draft **and** the tool calls with results. `revise` → the critique goes back as a user message, the loop keeps working (tools allowed); `accept` → reply. `maxCritiques` (default 3, `0` = unlimited), after which the next draft is taken without critique. Every verdict via `report()`. Nets: opt-in `maxIterations`, wall clock 60 min | An external adversary improves the answer more than the self-decision of salitos |
| `macchiato` | **Two models:** `macchiatoMode: worker-first` (default) — the `workerModel` does the tool rounds, at the stop the `answerModel` writes the answer from the work in a tool-less round (if it fails/empty, the worker draft counts); `planner-first` — the `answerModel` plans tool-less, the `workerModel` executes and answers. If a model param is missing, the role takes the recipe `model`. Narration names per round role + model. Nets: opt-in `maxIterations` (worker rounds), wall clock 60 min | Quality comes from the answer or plan; the tool work a small model can do |
| `cortado` | **salitos with a tool instead of JSON:** the decision runs via a loop control tool `loop_decide(done, reason, answer)` that the nature itself answers (never dispatched via the tool layer). `loop_decide` alongside other calls is rejected; `done=false` → continue with the own reasoning; `done=true` + `answer` → reply. Plain-text stop → correction, after 2 corrections the raw text counts. Endless by design | Does the form of the protocol (tool vs. JSON) influence the decision? |
| `lungo` | **absint in every round:** every tool round begins with `REPORT: …` (published via `report("round n: …")`; if missing → reminder), at the stop the absint JSON `{"report": …}` as the reply. No nets except the interrupt | Does formulating in every round make the work better? |

The `exhausted` mechanism is an **exception** (the historical form of the
old Ford implementation), no persisted state — the turn shell
catches it and maps it onto the existing terminal vocabulary.

## 5. The judge

`NutrimatJudge` is a standalone implementation (independence rule)
with an internal LightLlm recipe, only for clubmate:

- `nutrimat-judge-clubmate` — verdict `extend` (with `nudge`) vs. `synthesize` (with
  `answer`); Pebble vars `userGoal`/`gatheredText`/`iterations`.
  `gatheredText` is the longest text of the model plus the tool calls of the
  turn (name + shortened arguments, the last 30) — without the calls
  the judge would judge "is more work worth it?" without knowing the work.

**A judge that cannot deliver never blocks the turn:** it
degrades to `synthesize` with the gathered work — refusing
to stop would produce exactly the deadlock that the judge is meant to prevent.
The recipe is `internal: true` (no spawn, no recipe selector).

`affogato` has a **critic of its own** (`AffogatoCritic`, recipe
`nutrimat-critic-affogato`, `internal: true`) — deliberately not in the
`NutrimatJudge`, so that the two experiments do not touch each other. Verdict
`{"verdict": "accept"|"revise", "critique": "…"}`; Pebble vars
`userGoal`/`draftText`/`toolTrace`. The tool trace contains per call name,
arguments (≤ 300 characters) and result (≤ 1500 characters); from 12,000 characters
the **oldest** entries drop out (the draft builds on the latest work).
Fail-open: error, unknown verdict or `revise` without critique →
`accept`.
salitos and absint have **no** judge any more (until 2026-10:
`nutrimat-judge-salitos`/`-absint`): decision and accounting come from the
loop itself, as JSON (§4).

## 6. Recipes, prompt, category

- **One recipe per nature:** `nutrimat-<nature>` for all fifteen
  natures — `listed: true`, `category: experimental`, bundled in the addon
  (`vance-defaults/_vance/recipes/`). Internal LightLlm recipes:
  `nutrimat-judge-clubmate`, `nutrimat-critic-affogato`.
- **One shared prompt** `_vance/prompts/nutrimat-prompt.md` (adapted from
  `ford-prompt.md`) for all natures: a loop comparison is only honest if
  the prompt does not vary with the loop. Nature-specific words run via
  `promptPrefix` in the recipe.
- **Category `experimental`** in the bundled `recipe_categories.yaml`
  (en: "Experimental", de: "Experimentell").
- **Spawnable as a worker:** every calling recipe names the nature explicitly
  (`process_spawn(recipe="nutrimat-janx", …)`) — no floating alias.
  Arthur can thereby start Nutrimat instead of Ford as a worker, without a code change.
- **Model chain like Ford:** `model: default:analyze,default:fast` +
  `fallbackModels: [default:fast]` (judge reciprocals). The comma form is an
  **alias resolution cascade** (the first *defined* alias wins — one model!),
  no runtime fallback chain; that lies in `params.fallbackModels`
  (live finding 2026-10-04: the provider threw `deepseek-v4-pro` out with 404, the chain
  had only one entry — "All 1 chat-model chain entries exhausted" killed every
  turn after exhausted, the working flash fallback was never tried).

## 7. Diagnosis and control plane: `//nutrimat`

One command handler (`verb: nutrimat`) applies to **all** natures — the
commands are properties of the lab, not of a loop:

| Command | Effect |
|---|---|
| `//nutrimat` / `//nutrimat status` | Nature, loop type, effective budget **with source** (default / recipe / runtime override), override list, loop stats of the last turn |
| `//nutrimat set maxturns <n>` | Runtime override of the iteration budget — takes effect from the next turn |
| `//nutrimat set maxturns` | Clear the override, back to the recipe default |
| `//nutrimat set validation on\|off` | Data relay validation (janx path) |

`set` writes into the **runtime overlay** (`engineParamOverrides`,
precedence override > recipe) via the atomic `$set` per key — the recipe
stays the baseline, and the same overlay is also used by `//llm`,
so that the two do not get in each other's way. The handler deliberately does **not**
hang on the lane (`runsOnLane=false`, `//wowbagger info` argument): a status that
queues behind a hanging turn is useless precisely when it is needed.

The shell persists after every turn the loop stats of the turn (consumed
iterations, stop candidates, extensions, turn counter **of the current run** (reset
to 0 when the continue gate reopens — see §3; the iteration budget
is fresh per turn anyway, only the persisted counter needed the reset),
last outcome, continue gate marker `awaitingUserContinue`) into
`engineParams.nutrimatState` — read tolerantly like every Nutrimat state.

**Loop narration** (experiment observability): the shell persists per
iteration round a dimmed interim note (`kind=interim` — filtered from
every LLM replay/compaction/Prak/RAG path, never model context, never
parent inbox) and live-emits it onto the user progress channel. The
**wording of the round note is nature property** (the nature calls
`narrateRound` with its wording, budget vocabulary does not belong in the
base class): a bare counter (`[janx] round 3`, salitos), `redbull`/`clubmate` count against the
hard budget (`[redbull] round 3/40`, `[clubmate] round 3/40 (extended 2×)`),
`absint` quotes the words of the model
(`[absint] round 12: TypeScript 7 removed baseUrl. …` — text of the
previous round, for text-less rounds a bare counter); plus the loop
decisions — `[salitos] stop decision: continue — <own reasoning>`,
`[clubmate] judge: extend — <judge-reason>`, `[janx] safety net: …`. Recipe knob
`params.loopNarration`: `all` (default) | `rounds` (round notes only,
decisions suppressed — structurally separate, no string filter) |
`off`.

**Work log of the rounds:** every intermediate round (tool dispatch,
judge continuation) persists its text as an interim message
(`kind=interim`) — the round whose text becomes the reply is never
persisted (the shell commits the reply).
The client renders interim dimmed and never speaks it; the
streaming draft of the round is replaced by the identical interim message
(`isDraftCommit`) — no freeze, no duplicate. A
narration note instead freezes the visible draft as a live-only
transcript entry (`working-` prefix) until a canonical commit
with identical content replaces it (janx ACCEPT) (live finding 2026-10-04:
every round note deleted the text that the user was just reading). Interim
is filtered from every LLM replay/compaction/Prak/RAG path
(`ChatMessageService.activeHistory`), but stays in the scrollback — after
reload visible dimmed — and flows neither into the export nor into the
follow-up context. Implementation:
`AbstractNutrimat.appendInterimRoundText` (server),
`vance-face/src/chat/workingLog.ts` (client).
## 8. Tests

- **Unit tests in the addon** (154, of which 79 for the coffee natures): framework contract (naming, ID validation,
  tool baseline, worker flags, budget default), the loop primitives
  (`NutrimatPrimitivesTest`: working log persistence, tool dispatch,
  interrupt from `round()`, report channel, narration modes, `jsonObjectOf`),
  per nature a loop test with a scripted streaming model via the
  common `NutrimatLoopHarness` (janx: nets + validation; redbull:
  budget → exhausted, no rescue; clubmate: extend/synthesize, the judge sees
  the tool work; salitos: JSON decision, endless, format correction;
  absint: JSON report, format fallback), judge parsing + degradation,
  `//nutrimat` commands (incl. budget-less natures), drain loop (one inbox
  = one turn, continue gate).
- **E2E (`qa/ai-test`, `@Tag("llm")`)** with real model calls:
  `NutrimatLoopsLlmTest` (all five natures answer standalone to a
  bootstrapped session), `NutrimatWorkerLlmTest` (Arthur spawns
  `nutrimat-janx` as a worker and gets the reply — the Ford contract
  proven E2E). The coffee natures are deliberately not entered there
  (`llm` tests are opt-in); their E2E path is the comparison lane.
- **Comparison lane (`qa/benchmark`, package `…benchmark.nutrimat`):**
  `AbstractNutrimatLoopBenchmark` carries a fixed task set, per
  nature a three-line subclass (`Nutrimat<Nature>Benchmark`) — the
  class is the nature, the method the task, the report reads as a
  matrix nature × task. A worker that is not settled when its time is up is interrupted
  through the halt flag (the ESC channel), which every nature honours.
  Every task spawns the nature as a **worker**
  (`process_spawn`, recipe `nutrimat-<nature>`) and waits until it is
  `IDLE`/`BLOCKED`/`CLOSED`. Tasks: short without a tool (17 × 23),
  short with a tool (`current_time`), long (summarize two documents),
  trap missing data (honest "not found" instead of an invented number),
  trap open search (all documents with "parachute"), ambiguous order
  (follow-up question instead of guessing). Scoring per task (4.0): settled 1.0,
  reply 1.0, task-specific check 2.0 — mechanical, without a judge. The
  detail row carries status, rounds, outcome and reports from
  `nutrimatState`; usage (tokens/costs) from the process tree. Call:
  `scripts/qa.sh benchmark -Dtest='Nutrimat*Benchmark'` (or one class);
  results like every benchmark into `qa/benchmark/results/`.
- **Comparison tasks (same lane, `…benchmark.nutrimat.task.LoopTasks`):**
  the six tasks above are the smoke set; loops are compared on generated
  tasks with a known solution — `trail` (ten-station reference chain),
  `invoiceSum` (thirty documents), `legacyConfigs` (completeness with near
  misses), `amendments`, `supplier` (five conditions), `movedDocument` (dead
  reference), `partlyUnknown`. The worker answers on an `ANSWER:` line; the
  score is solved or not (1.0). Each run gets a fresh project with the
  documents and a recipe override without `process_spawn`, the web and
  research tools and `memory_search`. `LoopTasksTest` proves without a model
  that every task is solvable from its documents.

## 9. Creating a new nature

1. Subclass of `AbstractNutrimat` (`natureId()` = `[a-z0-9]+`,
   `loopType()` = one-liner), `@Component` — the registry finds it at
   boot.
2. Build `runLoop` from the primitives — copy `janx` (or the nature that is closest to
   the experiment) as a template. The interrupt is delivered by
   `round()`; never swallow `NutrimatInterruptedException` (rethrow before every
   broad `catch`). Never accept an empty answer as a reply.
3. A recipe `nutrimat-<n>` (`listed: true`, `category: experimental`) +
   optionally its own prompt section in the `promptPrefix`.
4. Unit test for the policy + optionally an E2E call in
   `NutrimatLoopsLlmTest`.

## 10. History

- `planning/archive/nutrimat-engine.md` — design plan, decisions, open points
  (naming world drinks/teas from `../../instructions/archive/nutrimat-engine.md`).
- Built 2026-10: framework + `janx` (commit "feat(nutrimat): loop-lab
  framework"), `redbull`/`mate`/`salitos` (commit "feat(nutrimat):
  redbull/mate/salitos loop natures"), E2E lanes, this document.
- Renamed 2026-10: nature `mate` → `clubmate` — engine `nutrimat-clubmate`,
  recipes `nutrimat-clubmate`/`nutrimat-judge-clubmate`, class
  `NutrimatClubmate` in the package `…nutrimat.clubmate`. Running processes with the
  old engine name are not migrated (experiment lane, no
  production strand).
- New 2026-10: nature `absint` — the natural stop with a duty of accountability:
  a non-empty LightLlm round report per stop (`nutrimat-judge-absint`),
  noted in `nutrimatState.roundReports` and sent as NOTIFY to the client.
- Rebuilt 2026-10: **loop form is nature property.** `iterationBudget()`
  replaces the base budget (`maxIterations` has since been a property of
  redbull/clubmate, each with its own default; janx/salitos/absint run
  unlimited until the natural stop, the wall-clock net caps every turn
  per round). The accounting channel became the nature call `report(state,
  text)` — the nature sends whenever it makes sense (absint per stop,
  salitos with the verdict), the base notes live in `nutrimatState`
  (`//nutrimat status` sees reports in the middle of the turn) and notifies; the
  round note wording is a nature hook (`roundNarration`).
- Rebuilt 2026-10: **`janx` is the reference with its own loop.** The base
  got the loop primitives (`round()` with built-in interrupt,
  `dispatchTools()`, `haltRequested()`; narration/work log
  `protected`), `runLoop` is overridable, the former kernel stays
  the default of the hook natures. `janx` maps the Ford loop after its
  rebuild (safety nets instead of round cap, answer → `IDLE`, worker safety stop →
  `INCOMPLETE`, chat → `BLOCKED`); before that `janx` was the kernel with
  wall-clock rescue — a Ford state that no longer exists.
- Rebuilt 2026-10: **every nature owns its loop**, the default kernel
  and the loop hooks (`onNaturalStopCandidate`, `onExhausted`,
  `onLlmFailure`, `roundNarration`, `LoopState`/`StopDecision`/
  `ExhaustionDecision`, base validation, base wall clock) are removed —
  they pulled properties of individual natures through all (the
  validation was silently inherited by redbull/clubmate, salitos/absint lost it;
  budget segments and extensions belonged only to clubmate). salitos decides
  itself via JSON instead of via judge and has no `maxDecisions` any more
  (that was a hidden round limit); absint reports itself via JSON
  instead of via a judge who summarized the draft without seeing the tool work.
  Kernel errors fixed along the way: an empty answer ended silently without a
  reply (an asynchronous parent waited forever), a primary parked `BLOCKED` after
  every answer.
- New 2026-10: **the coffee natures** `filter`, `cappuccino`, `espresso`,
  `ristretto`, `mokka`, `affogato`, `macchiato`, `cortado`, `lungo` (§4.1)
  and the **comparison lane** in `qa/benchmark` (§8). For that three
  base primitives were added (`invokeTool`, `withModel`,
  `LoopInputs.withToolSpecs`) and in `vance-brain`
  `EngineChatFactory.forModelSpec` / `ChatBehaviorBuilder.forSpec` (a
  second model per turn with the same defaults and the same
  accounting). New natures are named after coffee drinks; the first five
  keep their names.
- Open: `//nutrimat info` diagnosis; first lane runs (baseline across all
  fifteen natures).
