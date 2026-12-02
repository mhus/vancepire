# Vancetope — Zaphod Think Engine

> **Zaphod** is the **multi-head** engine: several independent agents ("heads") work on the same question and Zaphod synthesizes their views into one answer. While Marvin decomposes **vertically** (sub-tasks deeper) and Vogon structures **in time** (phases with gates), Zaphod works **horizontally**: parallel perspectives on the same thing. Two heads, three brains, one answer.
>
> See also: [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [ford-engine](ford-engine.md) | [marvin-engine](marvin-engine.md) | [vogon-engine](vogon-engine.md) | [recipes](recipes.md)

---

## 1. Role and classification

Zaphod is the fifth engine class next to Arthur, Ford, Marvin, Vogon. It fills a previously free architecture axis: **multi-perspective on the same question**.

| Engine | Axis | Data model |
|---|---|---|
| `arthur` | Reactive chat, user IO | Chat history (linear) |
| `ford` | Generalist worker, one question → one answer | Chat history (linear) |
| `vogon` | Structured in time, phases with gates | Strategy state (static) |
| `marvin` | Vertical decomposition, sub-trees | Task tree (dynamic) |
| **`zaphod`** | **Horizontal multi-view, parallel heads** | **Flat heads list** |

**Use cases:**

- **Advice with several views**: "Should I choose architecture A or B?" → optimist / skeptic / pragmatist
- **Structured review**: "Is this plan viable?" → proponent / critic / risk analyst
- **Multi-model diversity**: run the same question through several providers/models, then synthesis
- **Self-consistency** (V2 / branch-and-vote pattern): N parallel attempts, best-of-N

**What Zaphod is not:**

- No tree builder — the heads are a *flat* list, no hierarchy. (Marvin's job)
- No phases — all heads work on the same step. (Vogon's job)
- No direct user chat — the user sees only the synthesis, via Arthur. (Arthur's job)

---

## 2. Patterns

Zaphod currently knows **two** patterns (synonym: "modes"). Two more remain open points for later:

| Pattern | Mechanics | Rounds | Implemented |
|---|---|---|---|
| **`council`** | All heads get the same question once. A synthesizer LLM call summarizes: consensus + dissent + recommendation. | 1 (single-shot) | ✓ |
| **`debate`** | 2-N heads with opposing roles. Round 0: initial position. Round 1..N-1: each head sees the answers of the others from the previous round and reacts. Between the rounds a LightLlm call checks whether consensus has been reached; otherwise the next round runs, until consensus or `maxRounds` applies. The synthesizer summarizes the last round. | N (1..maxRounds) | ✓ |
| `generator-critic` (later) | Generator produces, critic criticizes, generator iterates. Bounded to max-N rounds or "critic accepts". | N | — |
| `branch-and-vote` (later) | N heads solve the same task independently (same persona, slightly different temperature). A judge chooses the best solution. | 1 + judge | — |

V1 assumptions (loosen later):

- **Sequential** instead of parallel — the heads are driven one after the other synchronously (analogous to Vogon phases / Marvin workers). Parallelism is a performance optimization, no V1 feature; it does not change the round semantics though.
- **Direct synthesizer LLM call** — Zaphod itself calls the LLM at the end (analogous to Marvin's PLAN/AGGREGATE), no synthesizer sub-process of its own.
- **Consensus check via LightLlm**, not self-report — see §6. Heads end their answers *without* a marker (no `[CONSENSUS]`); a separate light LLM call (recipe `zaphod-consensus`, `internal: true`) decides per round.

---

## 3. Data model

`ZaphodState` lives on `ThinkProcessDocument.engineParams.zaphodState` — analogous to Vogon's `strategyState`. Per process only a handful of heads (typically 2–5), therefore embedded instead of a Mongo collection of its own.

```
ZaphodState {
  pattern             "council" | "debate"
  heads               List<ZaphodHead>
  currentHeadIndex    int                // 0..heads.size()-1, cursor within the current round
  currentRound        int                // 0-indexed; for council always 0
  maxRounds           int                // from recipe; council=1, debate default=3
  consensusReached    boolean            // set by the consensus check (debate only)
  consensusReason     String?            // justification from the LightLlm check, audit/debug
  synthesizerPrompt   String?            // taken from the recipe, or null = engine default
  synthesis           String?            // final result, after the synthesizer call
  status              "spawning" | "running" | "checking_consensus" | "synthesizing" | "done" | "failed"
  failureReason       String?
}

ZaphodHead {
  name              "optimist" | "skeptic" | …      // unique within the heads list
  recipe            String                          // Ford recipe that realizes the head
  persona           String?                         // optional steer postfix per head
  spawnedProcessId  String?                         // set at the first spawn (round 0)
                                                     // — for debate the same sub-process is reused over all
                                                     // rounds, NOT spawned anew per round
  replies           List<String>                    // one per round; length == state.currentRound+1
                                                     // when the head has completed the current round
  status            "pending" | "running" | "done" | "failed"
                                                     // "done" = last round successful
                                                     // "failed" = any round empty/exception, head is out
  failureReason     String?
}
```

**Reuse of the heads across rounds (debate):** a head is spawned once and driven further over all rounds via `steer(...)`. The worker process keeps its chat history, so it implicitly sees what *it itself* said in the previous rounds. The Zaphod engine injects the last-round replies of the *other* heads as an additional user message before the next round. Only after the synthesizer turn (or on abort) is the head process ended via `stop(...)`.

**Council stays unchanged:** `maxRounds=1`, `currentRound=0`, `consensusReached` and `consensusReason` unused. Council heads are spawned as before, driven once, then stopped.

**Mongo persistence:** the complete state document is written atomically via `ThinkProcessService.replaceEngineParams` (same pattern as Vogon).

---

## 4. Engine lifecycle

```
start(process, ctx):
  1. Load pattern + heads spec from recipe params (engineParams).
  2. Validate:
       - pattern in {"council", "debate"}.
       - heads non-empty, each head has name+recipe, name unique.
       - for debate: heads.size() >= 2 (a single-head debate is pointless).
       - maxRounds: council always 1; debate from recipe param maxRounds
         (default 3, hard cap 10 — see §13).
  3. Initialize ZaphodState:
       pattern: from recipe
       heads: List<ZaphodHead> with status=pending, replies=[] per head
       currentHeadIndex: 0
       currentRound: 0
       maxRounds: 1 (council) | params.maxRounds (debate)
       consensusReached: false
       synthesizerPrompt: from params.synthesisPrompt (or null)
       status: "running"
  4. persistState(); ThinkProcessStatus.READY
  5. eventEmitter.scheduleTurn(self) — the lane is started

runTurn(process, ctx):
  1. drainPending() — defensive for InboxAnswer / ProcessEvents (V1 not expected
     in the sync pattern, but harmlessly drained).
  2. Load state.
  3. If status == "done"  → ThinkProcessStatus.DONE, return.
     If status == "failed" → ThinkProcessStatus.STALE, return.

  4. If currentHeadIndex < heads.size():
       // Within the running round: drive the next head.
       head := heads[currentHeadIndex]
       driveHeadForRound(head, currentRound)   // see §5
       state.currentHeadIndex++
       persistState()
       eventEmitter.scheduleTurn(self)
       return

  5. Otherwise (all heads in this round processed):
       If pattern == "council" OR currentRound + 1 >= maxRounds:
         // The round loop is over — either because single-shot or
         // because maxRounds was reached (backstop without consensus).
         runSynthesis()                         // §7
         finalizeDone()
         return

       // pattern == "debate" AND rounds are left — consensus check.
       state.status = "checking_consensus"; persistState()
       result := runConsensusCheck()           // §6
       state.consensusReached = result.consensus
       state.consensusReason  = result.reason
       persistState()

       If result.consensus:
         runSynthesis(); finalizeDone(); return

       // Start the next round — heads stay the same, sub-processes
       // are NOT spawned again.
       state.currentRound++
       state.currentHeadIndex = 0
       state.status = "running"
       persistState()
       eventEmitter.scheduleTurn(self)
       return
```

**One round = one pass of all heads.** The round counter is incremented *only* when all living heads (`status != failed`) have produced an answer in the current round — after that the consensus check runs (debate only), and either synthesis happens or the next round begins.

**Lane discipline** as with Vogon and Marvin: `runTurn` does **one action** per call (drive one head, or consensus check, or synthesis), then scheduleTurn for the next step. Thus the lane stays occupied briefly, other tasks (e.g. Arthur's `process_steer` no-op) can run in between. The consensus check counts as *one* runTurn step — it is a synchronous LightLlm call (typically <2 seconds), no sub-process of its own.

---

## 5. Head spawn and sync drive

```
driveHeadForRound(head, round):
  // ── Spawn (only in round 0, or if debate later allows re-runs — not V1) ──
  If head.spawnedProcessId == null:
    Resolve recipe via RecipeResolver.apply(tenantId, projectId, head.recipe).
    Spawn sub-process (parentProcessId = zaphod.id):
       name = "zaphod-<zaphodId>-<head.name>"
       title = "Zaphod head: <head.name>"
       goal = process.goal     // same question for all heads
    head.spawnedProcessId = child.id; persistState().
    thinkEngineService.start(child).

  Otherwise:
    child = thinkProcessService.findById(head.spawnedProcessId)   // existing sub-process

  // ── Steer content for this round ──
  If round == 0:
    steerContent = process.goal
                   + (head.persona != null ? "\n\n[Your role / persona]\n" + head.persona : "")
  Otherwise:   // debate, round >= 1
    steerContent = "[Round " + (round+1) + " of " + maxRounds + "]\n\n"
                   + "Previous view of the other heads:\n"
                   + foreach otherHead in heads where otherHead.name != head.name:
                       "\n--- " + otherHead.name + " ---\n"
                       + (otherHead.replies.last() ?? "[failed in the previous round]")
                   + "\n\nTake a position on this — confirm, refine, contradict. "
                   + "If your previous view was legitimately corrected by another "
                   + "argument, say so explicitly."

  // ── Drive (synchronous, lane-bound) ──
  driveSync(child, steerContent):
    laneScheduler.submit(child.id, () -> engine.steer(child, msg)).get()

  // ── Collect the reply ──
  reply = readLastAssistantText(child)   // last ASSISTANT message in the worker chat
  If reply == null or blank:
    head.status = "failed"
    head.failureReason = "worker produced no assistant reply in round " + round
  Otherwise:
    head.replies.append(reply)
    head.status = "running"   // stays running until synthesis runs
  persistState()
```

**Worker process reuse across rounds:** the worker keeps its chat history across the rounds. In round 1 the worker therefore sees in the system prompt + chat history its own round 0 output plus the block with the answers of the others fed in by the Zaphod engine code. The worker is **stopped only after the Zaphod process is completed** — synthesizer turn (or failure / stop by the user) is the stop trigger.

**Persona mechanics:** the persona is given as a steer postfix under the goal in **round 0** (not repeated in every round — the worker history carries it). The recipe prompt defines the *engine role* (e.g. "You are a Ford worker..."); the *personality* (optimist / skeptic / pro / contra) is the persona.

**Worker engine choice:** typically `ford` as the engine (= generalist worker, one answer). Theoretically also `marvin-worker` possible (= a head that itself runs a deep research) — works without an engine code change, the recipe resolver takes care of that. V1 documents only the Ford use case.

**Failure per head:** if a head fails in a round (empty reply, exception), it is set to `failed` and skipped in following rounds. As long as at least two heads are alive, debate continues. If it thereby falls below two → abort the round loop, synthesis with the available replies. Only when ALL heads have failed does the entire process go to STALE.

---

## 6. Consensus check (debate only)

After every complete round (all living heads have answered in the current round) Zaphod checks whether consensus is already there. Implementation: a synchronous call against `LightLlmService` with the bundled recipe `zaphod-consensus` (`internal: true` — ignored by the standard recipe selector).

```
runConsensusCheck() -> { consensus: bool, reason: string }:
  1. Collect the last-round replies (replies[currentRound]) of all heads with status != failed.
  2. Render user message:
       Question: <process.goal>

       Current views (round <currentRound+1> of <maxRounds>):
       --- <head1.name> ---
       <head1.replies[currentRound]>
       --- <head2.name> ---
       <head2.replies[currentRound]>
       ...

       Do the heads agree in content? Deliver JSON
       { "consensus": true|false, "reason": "<one sentence justification>" }.
  3. lightLlmService.call(recipe="zaphod-consensus", user=<the above block>, schema=ConsensusCheckResult.class)
  4. On schema error / budget exhaustion: consensus=false, reason="check failed: <error>" — no
     process failure, but a fall-through into the next round (or the maxRounds backstop).
```

**Threshold:** the LightLlm prompt defines consensus as "the heads agree in the **action-relevant conclusions** — minimal nuances, different justifications for the same recommendation or complementing instead of contradicting views count as consensus. True dissent = the heads draw different practical conclusions." This avoids the check firing on purely stylistic differences.

**Cost bound:** one check call per round, so at most `maxRounds - 1` additional LightLlm calls per process. The check runs via the `default:fast` alias (see the `zaphod-consensus` recipe), not the expensive synthesis model alias.

**The consensus prompt** lies in the recipe `_vance/recipes/zaphod-consensus.yaml` as `promptPrefix` (Pebble template). Unlike the synthesizer prompt there is no separate cascade path under `_vance/prompts/` — LightLlm recipes carry their system prompt directly in the YAML, tenants/projects override via the standard recipe cascade (project → tenant → bundled).

---

## 7. Synthesizer (direct LLM call)

After the round loop is completed (consensus or maxRounds reached) Zaphod calls an LLM **directly** — analogous to Marvin's AGGREGATE step. No sub-process, no recipe.

```
runSynthesis():
  1. Collect all heads with replies.last() != null. Failed heads are
     either left out or mentioned with a "[head failed: <reason>]" marker,
     so that the synthesizer understands why a view is missing.
  2. Build prompt:
       systemMessage  = SYNTHESIS_SYSTEM_PROMPT  (engine default; cascade
                                                    from _vance/prompts/zaphod-synthesis.md,
                                                    recipe override via promptDocument)
       userMessage    = (state.synthesizerPrompt ?: "")
                        + "\n\nQuestion: " + process.goal
                        + (pattern == "debate"
                            ? "\n\n[Debate over " + (state.currentRound+1)
                              + " round(s), consensus="
                              + (state.consensusReached ? "yes — " : "no (maxRounds reached) — ")
                              + (state.consensusReason ?? "—") + "]"
                            : "")
                        + "\n\nFinal head answers:\n"
                        + foreach head in heads:
                            "--- " + head.name + " ---\n"
                            + (head.replies.last() ?? "[head failed: " + head.failureReason + "]")
  3. AiChat.chatModel().chat(request)   — non-streaming, like Marvin AGGREGATE.
  4. state.synthesis = response.text (via structured JSON, see ZaphodEngine.java §6).
  5. state.status = "done".
  6. persistState().
```

**The synthesizer sees only the last round.** The assumption: converged views are consolidated in the last round; older rounds serve only the debate process itself. If the whole round history is useful for the synthesizer, the recipe would have to request that explicitly — V1 is focused on the last round (cost + clarity).

**The engine default synthesizer system prompt** lies under `_vance/prompts/zaphod-synthesis.md` (cascade path, recipe override via `promptDocument`). Typically structures the recommendation into consensus / differences / recommendation.

The recipe param `synthesisPrompt` is attached to the userMessage prefix — suitable for giving pattern-specific synthesis instructions ("Summarize the three views with structure: 1. consensus, 2. differences, 3. recommendation").

---

## 8. Recipe schema

### 8.1 Council (single-shot)

```yaml
- name: council-three-perspectives
  description: |
    3-person consultation on a decision question: optimist, skeptic,
    pragmatist. Each gives their view, then synthesis.
  engine: zaphod
  params:
    pattern: council
    heads:
      - name: optimist
        recipe: ford
        persona: |
          You are an optimistic advisor. Actively look for opportunities,
          positive effects, feasible solution paths.
      - name: skeptic
        recipe: ford
        persona: |
          You are a skeptical reviewer. Question assumptions, look for
          risks, identify worst-case scenarios.
      - name: pragmatist
        recipe: ford
        persona: |
          You give the down-to-earth view: what is feasible with the
          available means, in what time, at what effort?
    synthesisPrompt: |
      Summarize the three views. Structure:
      1. What do all agree on?
      2. Where are the central differences?
      3. One concrete recommendation for action.
```

### 8.2 Debate (multi-round, consensus stop)

```yaml
- name: debate-pro-contra
  description: |
    Pro/contra debate with max. 3 rounds. After every round a
    LightLlm check examines whether consensus has been reached; otherwise the next
    round runs. The synthesizer summarizes the final position.
  engine: zaphod
  params:
    pattern: debate
    maxRounds: 3              # optional — default 3, hard cap 10
    heads:
      - name: pro
        recipe: ford
        persona: |
          You argue FOR the proposal. Look for the strongest
          reasons why it works. Answer counterarguments
          factually; change your position only if the counterargument
          is objectively stronger.
      - name: contra
        recipe: ford
        persona: |
          You argue AGAINST the proposal. Look for the strongest
          reasons why it could fail. Answer counter-
          arguments factually; change your position only if the
          counterargument is objectively stronger.
    synthesisPrompt: |
      Summarize the final position of both heads. Structure:
      1. What did pro and contra agree on (or: where does the
         dissent remain after 3 rounds)?
      2. Which arguments were decisive?
      3. One concrete recommendation for action with justification.
```

### 8.3 Validation at spawn

- `pattern` must be `council` or `debate`.
- `heads`: non-empty list, each element with `name` + `recipe`. For `debate` at least 2 heads.
- `name`s must be unique within the list (the same name would give a sub-process name collision).
- `maxRounds`: evaluated only for `debate`. Default 3, hard cap 10 (see §13). Ignored for `council` (the engine enforces 1).
- `synthesisPrompt` is optional — if missing, the default prompt from the engine.

---

## 9. Composition with other engines

| Constellation | Works? | Remark |
|---|---|---|
| Arthur → Zaphod | ✓ | Default use case. Arthur spawns a `council-*` or `debate-*` recipe, gets the synthesis back as a ProcessEvent. |
| Vogon → Zaphod | ✓ | A Vogon phase can spawn a Zaphod council/debate as a phase worker (e.g. "Phase: architecture council"). The synthesis lands as a phase artifact. |
| Marvin → Zaphod | ✓ | A Marvin WORKER node can use a council/debate recipe if the sub-task is multi-perspective. Clean recursion: the Marvin tree node is horizontally multi-perspective. |
| Zaphod → Marvin/Vogon | ✓ | A head can itself be a Marvin worker (e.g. an "architect" head that researches deeply) or run a Vogon phase plan. Via recipe indirection without an engine code change. |
| Zaphod-in-Zaphod | technically ✓, questionable | A double synthesis dilutes information. Only sensible with clearly different patterns (e.g. an outer council with an inner debate head — rather exotic). |

---

## 10. summarizeForParent

Zaphod overrides the hook (analogous to Marvin/Vogon):

```java
ParentReport summarizeForParent(process, eventType):
  state := loadState(process)
  payload := {
    eventType,
    pattern,
    rounds: state.currentRound + 1,        // 1-based for readability
    maxRounds: state.maxRounds,
    consensusReached: state.consensusReached,
    consensusReason: state.consensusReason,
    heads: [{name, status, replyCount: replies.size()}, ...],
    synthesisChars: state.synthesis?.length ?? 0
  }
  if (state.status == "done" && state.synthesis != null):
    return new ParentReport(state.synthesis, payload)
  if (state.status == "failed"):
    return new ParentReport(
        "Zaphod " + pattern + " failed: " + state.failureReason,
        payload)
  // Intermediate event (STOPPED by the user; V1 otherwise not expected)
  int doneCount = state.heads.count(h -> h.replies.size() > state.currentRound)
  return new ParentReport(
      "Zaphod " + pattern + " in progress (round " + (state.currentRound+1)
        + "/" + state.maxRounds + ", " + doneCount + "/" + state.heads.size()
        + " heads done in this round)",
      payload)
```

Thus in the DONE case Zaphod delivers **directly the synthesis as humanSummary** — Arthur (or Vogon) can quote it or present it to the user via an inbox item. The `consensusReached` flag in the payload allows calling engines to distinguish between "real consensus" and "maxRounds backstop".

---

## 11. Bundled recipes

Initial repertoire:

| Name | Purpose |
|---|---|
| `zaphod` | Engine default — deliberately minimal: the pattern must be set explicitly, otherwise error. Catch-all for engine-direct spawns (tests). |
| `council-three-perspectives` | Optimist / skeptic / pragmatist, single-shot synthesis |
| `debate-pro-contra` | Pro / contra, max 3 rounds with consensus stop |
| `zaphod-consensus` | LightLlm recipe (`internal: true`), called per round by the engine code — decides `consensus: bool`. No direct spawn by tools/user. |
| `council-chat` | SESSION mode session chat (§15): 3 heads (optimist/skeptic/pragmatist), `listed`, category `council` |
| `philosophical-council` | SESSION mode session chat (§15): 7 philosophers from Socrates to Laozi, `listed`, category `council` |
| `council-member` | Ford worker for heads: `default:fast`, `inheritContext: none` — cost regulator, referenced by the council recipes |

Specialists are added with experience — analogous to recipe series for Marvin/Vogon. Plausible V1.5 candidates:
- `council-architecture-review` (architecture / security / UX)
- `council-decision-quick` (two views, shorter synthesis — for quick decisions)
- `debate-buy-vs-build`, `debate-now-vs-later`

---

## 12. State machine status mapping

`ThinkProcessStatus` is derived from `ZaphodState` — analogous to Marvin's tree → status:

```
state.status == "spawning" / "running" / "checking_consensus" / "synthesizing"
                                                          → RUNNING (transient during a lane turn)
                                                          → READY  (between lane turns)
state.status == "done"                                   → DONE
state.status == "failed"                                 → STALE
ALL heads failed AND no synthesis                        → STALE

**Visibility and error path of the synthesis.** The synthesis is the longest
silent stretch of a council run — a heavy model turn that lands in provider retries with
sluggish models (observed 2026-09-28: five attempts over
five minutes; the user read the bare "transient failure" notes as
"system error"). The engine therefore reports before the synthesizer call a
`WAITING` status ("Synthesizing …") under which the resilience notes hang
(`StatusTag.PROVIDER`, with engine name prefix and "attempt n/m"); the
SESSION variant additionally draws its conclusion todo. An exhausted
retry chain lands as an exception at the call site and is treated like a failed attempt,
not as a crashed turn. If the synthesis finally fails,
the parent chat in BATCH gets a reply with reason and drafts path
(`_zaphod-drafts/<processId>/`) — the close continues as STALE, but no
longer silently.
```

The `ParentNotificationListener` reacts to the transition to DONE and calls `summarizeForParent` (see §10).

---

## 13. Bounds and quotas

- **Max heads per process:** soft cap 10 (warning + cut-off, no hard exception). More than 10 heads is usually a configuration error.
- **Min heads for debate:** 2 (a single-head debate is pointless — rejected at spawn).
- **Max rounds for debate:** recipe param `maxRounds`, default 3, hard cap 10. Values > 10 are clamped to 10 + warning.
- **Consensus check budget:** one call per round, so `maxRounds - 1` additional LightLlm calls at most. Model default: `default:fast` via the `zaphod-consensus` recipe.
- **Per-head lane timeout:** no timeout of its own in V1 — sub-process behavior applies as before.
- **Token bound for the synthesizer:** not yet in V1; if needed later analogous to Marvin AGGREGATE `maxOutputChars`.

Later extensions analogous to Vogon §11: `maxTotalCostUsd`, `maxWallclockSeconds`, `maxHeadSpawns` as recipe bounds.

---

## 14. Open points (later)

- **Parallel heads.** V1 sequential. Later: drive heads in parallel on their own lanes, wait for all DONE of the current round, then consensus check + possibly next round. Performance × N per round.
- **Generator-critic pattern.** Alternating step G→C→G→C, bounded to max-N rounds or "critic accepts". Structurally like debate, but asymmetric roles (only one head revises its artifact, the other criticizes).
- **Branch-and-vote.** Self-consistency with identical heads + judge. Recipe param `votingStrategy` (`majority`, `judge-llm`, `longest-reply` heuristic).
- **Brainstorm mode.** Multi-round without a hard consensus claim — the stop criterion is "idea saturation" (a new round brings nothing new) instead of "heads agree". A check prompt of its own is needed.
- **Per-head consensus vote.** Today the LightLlm check decides wholesale. Variant: every head additionally answers with `[CONSENSUS]`/`[DISSENT]`; consensus reached if all live heads signal `[CONSENSUS]`. More self-report risk, but no additional LLM call.
- **Model diversity.** A per-head recipe can already choose different models today via recipe params. Later: explicitly documented + a bundled recipe that demonstrates it.
- **Persona composition.** V1: persona is append-only to the steer message. Later: a separate persona library with reusable roles (`@personas/skeptic`, `@personas/cost-optimizer`, ...).
- **User steering during the run.** "Add another head", "end the synthesis now with what is there", "let the skeptic argue differently again". External commands, not implemented in V1.
- **Persisted round histories.** With higher `maxRounds` the replies grow — a Mongo collection of its own `zaphod_replies` analogous to `marvin_nodes`, if the state size bursts the engineParams embedding.
- **Synthesis validation.** Does the synthesizer reply explicitly include all heads? Later: a validator loop as with Marvin worker output (1-2 correction re-prompts if a head is not referenced).

---

## 15. Session mode (reactive council chat)

> Implemented 2026-09-11. Design plan with decision path:
> `planning/archive/zaphod-session-mode.md`; implementation docs:
> `readme/zaphod-session-mode.md`.

The session mode (`ZaphodMode.SESSION`, recipe param `sessionMode: true`)
makes a Zaphod process a **reactive session chat**: the user starts
a session with a council recipe (`SessionBootstrapRequest.chatRecipe`
or the session picker), and **every** user message is driven deterministically
through the council — no LLM decides whether the council
convenes. `ZaphodMode.BATCH` is the previous one-shot behavior
(still default; persisted old states load as BATCH).

**Core rule:** *A session turn is a batch run.* The round/head/
synthesis machinery stays unchanged; the session mode adds three
things: it **waits** instead of autostarting, it folds user input at the
**turn boundary** into a `turnGoal`, and it **re-arms** instead of
terminating.

### 15.1 Lifecycle

```
start:   Greeting as an ASSISTANT chat message (with the head names),
         status IDLE, NO scheduleTurn — wait for input.
runTurn: Turn boundary (state not mid-turn):
             drainPending → fold all UserChatInput into the turnGoal
             (multi-sender with [name] prefix; no user input → IDLE)
             heads reset (PENDING, replies=[], failureReason=null;
                 failed/lost children → respawn, healthy ones keep
                 their spawnedProcessId = persona continuity)
             turnIndex++, set TodoList (N heads + conclusion, PENDING)
             → the next runTurn drives the heads as in batch.
Mid-turn: do NOT drain — messages that arrive while a head
             is being driven stay in the queue and start the NEXT turn
             (turn end checks pendingSize and schedules afterwards).
Turn end: Synthesis as a chat reply, clear TodoList, status IDLE —
             NO closeProcess. Crash/all-heads-failed → turn FAILED
             with chat note, session stays open.
stop:    stopAllHeads + closeProcess (session close cascade).
```

**Validation:** `sessionMode` only with `pattern: COUNCIL` in v1 (DEBATE
per turn would be mechanically free, but the cost profile is adjusted only with
experience). `maxRounds` stays batch-only.

### 15.2 Long-lived heads

Heads are spawned in the first turn and live across all turns — their
own chat history carries the conversation (the optimist *remembers*
what it said in turn 3). The round 0 steer content uses `turnGoal`
instead of `process.goal`. Ford's auto-compaction bounds the head histories
(trigger at 90 % of the context window — condition: `contextWindowTokens
> 0` in the ModelCatalog, otherwise the trigger silently never fires).

### 15.3 Visibility

| Channel | Content |
|---|---|
| Chat, `KIND_INTERIM` | **per head answer** a readable, attributed note `**<Name>:** …` on the council chat process — visible live, dimmed in the scrollback, excluded from every LLM replay/compaction path (Frankie's `persistInterimAssistantReply` pattern). |
| Chat (ASSISTANT) | Greeting once; per turn exactly **one** real message: the synthesis (without draft footer — the session mode writes **no** draft documents; chat + head histories are the visible surfaces, BATCH continues to write drafts). |
| TodoList | Turn progress: one item per head + `Conclusion`, ticks per head, cleared at turn end. Uses the generic `todos` checklist (cf. [plan-mode](plan-mode.md) §4, Frankie §9) — the UI renders it engine-agnostically. |
| Head raw transcripts | **Silent machinery**: `ThinkProcessDocument.silent` (set at spawn) filters the internal steer/reply rows from the live push and session scrollback — there also stands the internal single-voice framing text. Audit stays via `//zaphod info <head>` and `process_history_text`. BATCH heads stay visible. |

### 15.4 Synthesis continuity

The synthesizer is stateless; from turn 2 the user message carries
a context block `[Previous council conclusion (turn N)]` with title + summary
of the previous turn (state fields, constantly small). The heads do not need it
— their histories carry the conversation.

### 15.5 Engine command `//zaphod`

A read-only diagnosis verb (guard style, one verb `zaphod` with a subcommand in the
`text` arg; empty falls back to `info`):

- `//zaphod` or `//zaphod info` — head list: pattern, mode, turn/round
  cursor, per head status/recipe/reply count/process name/failureReason,
  plus title + summary of the last synthesis.
- `//zaphod info <head>` — head details: persona preview, recipe, status,
  failure reason, last reply (~300 characters preview), head process name
  (pointer for the runs view / `process_history`).
- Unknown head / foreign engine / missing state → a defined
  ERROR outcome, no crash. `runsOnLane() = false` — pure reading, the
  verb must not wait behind a hanging head turn.

Mutating verbs (`//zaphod add`, `//zaphod reset`, …) are reserved for §14
user steering and will then run on the lane.

### 15.6 Bounds

Fixed per turn: N head turns + 1 synthesis (council) — in the
`council-chat` default 4, in `philosophical-council` 8 calls per
user message; all quota/metric-tracked via `llmCallTracker`. No
turn cap — a chat is unbounded by design, the quota system is the
damper. Recipes pin the synthesis models explicitly
(`model: default:analyze,default:fast`), so that a broken tenant
default pair (provider instance without wire type) cannot
hard-kill the turn; the heads pin `default:fast` via `council-member`.
