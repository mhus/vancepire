# Vancetope — Marvin Think Engine

> **Marvin** is the **deep-think** engine. It builds a
> dynamic, persistent task tree in which every node is an
> **autonomous marvin worker**. Every node runs through a
> deterministic 5-phase state machine
> (`SCOPE → REFLECT → POST_CHILDREN → CONCLUDE → VALIDATE`).
> The plan IS the tree — a separate plan structure does not
> exist; before every LLM call the engine renders a live view
> of the tree as context. Brain the size of a planet, and for once
> it's allowed to use it on the actual problem.
>
> See also: [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [vogon-engine](vogon-engine.md) | [user-interaction](user-interaction.md) | [recipes](recipes.md)

---

## 1. Role and classification

Marvin v2 differs structurally from the other engines:

| Engine | Data model | Character |
|---|---|---|
| `arthur` | Chat history (linear) | Reactive session chat |
| `ford` | Chat history (linear) | Generalist worker, one question → one answer |
| `vogon` | State machine + strategy state (static) | Deterministic multi-phase plan |
| **`marvin`** | **Task tree (dynamically growing, Mongo-persistent)** | **Autonomous worker nodes with a 5-phase lifecycle** |

Marvin's use cases:

- "Research nuclear power and write me a report" — the root worker
  decomposes itself by aspects (history / tech / ecology), calls
  `web-research` via CALL_RECIPE, synthesizes.
- "Analyze these 5 PDFs for contradictions" — the worker spawns
  per-PDF children, each loads its PDF, then POST_CHILDREN
  synthesizes.
- "Plan and implement feature X" — the worker decomposes into
  requirements analysis → design → tasks per component.

What Marvin is **not**:

- No chat orchestrator (that is Arthur)
- No state machine runner with fixed phases (that is Vogon)
- No generalist worker with a tool loop (that is Ford) — Marvin **calls**
  specialized recipes via CALL_RECIPE; it itself plans,
  reflects, validates.

## 1.1 v1 → v2 switch

Marvin v2 is a **complete rewrite**. What has changed:

| v1 | v2 |
|---|---|
| TaskKinds: PLAN, WORKER, EXPAND_FROM_DOC, USER_INPUT, AGGREGATE | TaskKinds: WORKER, EXPAND_FROM_DOC, USER_INPUT |
| PLAN node decomposes the whole plan upfront | Root is a WORKER, the plan grows successively |
| AGGREGATE node synthesizes siblings | POST_CHILDREN phase of the parent synthesizes |
| `WORKER_SCHEMA_POSTFIX` on all workers | Phase schemas per LLM call; special recipes unchanged |
| `allowedSubTaskRecipes` / `recipesOnlyViaExpand` | `availableRecipes` (CALL_RECIPE whitelist) |
| Static plan in JSON schemas, KIND blocks in prompts | Dynamic plan snapshot as a live view, no KIND boilerplate |

The trigger of the rewrite was a recurring live observation
(2026-05-24): specialized workers (web-research, analyze, …)
to which the Marvin output contract was attached reproducibly chose
`NEEDS_SUBTASKS` as a convenient way out, instead of carrying out
the domain mandate. An LLM personality cannot reliably be
"domain worker + routing decider" in a single answer. The separation into **marvin worker** (orchestrator)
+ **CALL_RECIPE** (specialized workers in native mode) solves
that structurally.

## 2. Data model

### 2.1 Engine state

Marvin lives **outside** the `ThinkProcessDocument`. The process
carries standard fields + `engineParams`. The actual tree lies
in a separate collection.

```java
// vance-shared/src/main/java/de/mhus/vance/shared/marvin/MarvinNodeDocument.java
@Document(collection = "marvin_nodes")
public class MarvinNodeDocument {
    @Id String id;
    String tenantId;
    String processId;                      // Marvin's ThinkProcess id
    @Nullable String parentId;             // null for root
    int position;                          // sort order among siblings
    String goal;                           // what this node should achieve
    TaskKind taskKind;                     // WORKER | EXPAND_FROM_DOC | USER_INPUT
    Map<String, Object> taskSpec;          // kind-specific spec
    NodeStatus status;                     // PENDING | RUNNING | WAITING | DONE | FAILED | SKIPPED
    Map<String, Object> artifacts;         // result, summary, partialResult, recipeReplies
    @Nullable String failureReason;
    @Nullable String spawnedProcessId;     // for legacy reverse-lookup
    @Nullable String inboxItemId;          // USER_INPUT → inbox-item id

    // ───── State-machine cursor ─────
    @Nullable WorkerPhase currentPhase;    // SCOPE | REFLECT | POST_CHILDREN | CONCLUDE | VALIDATE
    int reflectIter;                       // 0..3
    int validateIter;                      // 0..2
    int concludeRetries;                   // 0..2
    boolean awaitingPostChildren;          // children-fanout in flight
    @Nullable String candidateResult;      // CONCLUDE candidate, awaiting VALIDATE
    List<String> calledSubProcessIds;      // CALL_RECIPE sub-processes
    List<PhaseIteration> phaseHistory;     // audit trail
}
```

`MarvinNodeService` is the only access to the collection.
Indexes: `(processId, status, position)`, `(processId, parentId,
position)`, `spawnedProcessId`, `inboxItemId`,
`calledSubProcessIds` (sparse).

### 2.2 TaskKind (vance-api)

```java
public enum TaskKind {
    WORKER,           // marvin worker with 5-phase lifecycle
    EXPAND_FROM_DOC,  // deterministic fanout from a list/tree/records document
    USER_INPUT        // inbox item wait point
}
```

PLAN and AGGREGATE from v1 are removed without replacement — the root is
a WORKER, POST_CHILDREN replaces AGGREGATE.

### 2.3 Phase records (vance-api)

Five records, one per phase. All non-null by default
(JSpecify) with explicitly nullable fields:

- `ScopeOutput(action, recipeCall, newTasks, userInput, problem, reason)`
- `ReflectOutput(action, recipeCall, newTasks, userInput, problem, reason)`
- `PostChildrenOutput(action, newTasks, problem, reason)`
- `ConcludeOutput(result, postActions, reason)`
- `ValidateOutput(verdict, issues, hint, reason)`

Plus action enums: `ScopeAction`, `ReflectAction`,
`PostChildrenAction`, `ValidateVerdict`.

Plus helper records: `RecipeCall`, `NewTaskSpec`, `UserInputSpec`,
`PostActionSpec`, `PhaseIteration`.

## 3. Lifecycle

`MarvinEngine` implements `ThinkEngine`. Lifecycle:

```
start  → createRoot(WORKER) + scheduleTurn
runTurn → drainPending → findNextActionableNode → executeNode → idle
steer  → scheduleTurn  (Marvin async, no synchronous reply)
stop   → closeProcess(STOPPED)
```

**Important**: Marvin's `asyncSteer() = true`. Parent engines (Arthur,
Vogon) do NOT block on a Marvin `process_steer` — they
queue the input and wait for the DONE ProcessEvent.

## 4. Node status transitions

```
PENDING ──→ RUNNING ──(sync done)──→ DONE
              │
              ├──(NEEDS_SUBTASKS)──→ DONE  (awaitingPostChildren=true; DFS-transparent)
              │                       │
              │                       └─(children all terminal, sweeper resurrects)──→
              │                          PENDING (phase=POST_CHILDREN) → RUNNING
              │
              ├──(NEEDS_USER_INPUT)─→ DONE (after USER_INPUT sibling created; sibling holds WAITING)
              │
              ├──(BLOCKED_BY_PROBLEM / HARD_FAIL / parse error)──→ FAILED
              │
              └──(idle / replan)──→ SKIPPED
```

WORKER nodes go directly from PENDING → RUNNING; during the
phase loop they stay RUNNING.

**Important — no WAITING phase for NEEDS_SUBTASKS parents.**
After NEEDS_SUBTASKS the engine marks the parent as DONE with
`awaitingPostChildren=true`. DONE is DFS-transparent — the
walker descends into the freshly spawned children. As soon as all
children are terminal, the `reactivatePostChildrenParents`
sweeper at the top of every runTurn resets the parent to
`PENDING + currentPhase=POST_CHILDREN`. The next DFS pick
then drives it through POST_CHILDREN → CONCLUDE → VALIDATE.

WAITING now exists only for `USER_INPUT` nodes (inbox item
spawned, waits for an answer).

## 5. The five phases

Every WORKER node runs through these phases in exactly this
order with hard iteration caps. Phase outputs are
JSON objects with phase-specific schemas.

```
       ┌─────────┐
       │  SCOPE  │  ← what is to be done?
       └────┬────┘
            │
   ┌────────┼─────────┬─────────────┬──────────────┐
   ▼        ▼         ▼             ▼              ▼
 CALL_     PROCEED  NEEDS_       NEEDS_         BLOCKED_
 RECIPE    TO_      SUBTASKS     USER_INPUT     BY_PROBLEM
   │       CONCLUDE                                (TERMINAL)
   │         │         │             │
   │         │         ▼             ▼
   │         │   [children          USER_INPUT
   │         │    execute]          sibling (TERMINAL)
   │         │         │
   │         │         ▼
   │         │   POST_CHILDREN
   │         │         │
   │         │   ┌─────┴────┬────────────┐
   │         │   ▼          ▼            ▼
   │         │  PROCEED   NEEDS_       BLOCKED_
   │         │  TO_       SUBTASKS    BY_PROBLEM
   │         │  CONCLUDE  (bounded     (TERMINAL)
   │         │            by depth)
   │         │   │          │
   │         │   │          └─→ another level
   │         │   ▼
   │         ▼   ▼
   ▼      CONCLUDE
 REFLECT     │
 (iter ≤ 3)  ▼
   │      VALIDATE (iter ≤ 2)
   │         │
   │   ┌─────┼────────────┬──────────┐
   │   ▼     ▼            ▼          ▼
   │  PASS  RETRY_      NEED_     HARD_
   │   │    CONCLUDE   MORE_      FAIL
   │   ▼      │        DATA       (TERMINAL)
   │  DONE  back to    │
   │       CONCLUDE   back to
   │                  REFLECT (if cap left)
   └──── (CALL_RECIPE next iteration)
```

### 5.1 SCOPE — initial decision

First LLM call. Sees: goal, availableRecipes list, live plan
snapshot. Decides the initial movement immediately.

**Output**:
```json
{"action": "CALL_RECIPE" | "PROCEED_TO_CONCLUDE" | "NEEDS_SUBTASKS"
         | "NEEDS_USER_INPUT" | "BLOCKED_BY_PROBLEM",
 "recipeCall":  {"recipe": "...", "steerContent": "..."},
 "newTasks":    [{"goal":"...","taskKind":"WORKER","taskSpec":{}}],
 "userInput":   {"type":"DECISION","title":"...","body":"..."},
 "problem":     "<short>",
 "reason":      "<one-line>"}
```

### 5.2 REFLECT — post-CALL_RECIPE evaluation

Reached via CALL_RECIPE. Cap: **3 iterations per node**.
Sees goal + plan + previous recipe replies (each as
`<<< Result of CALL_RECIPE('...'): … >>>` blocks).

The reply blocks stand from the first CALL_RECIPE on in **every** phase
message, not only here — CONCLUDE and VALIDATE also need the material
(otherwise the candidate synthesizes without evidence and the validator
checks against nothing). Reason: the phase turns are memoryless
(`[system, user]`, no history) — the payload is all the worker
sees. Persisting alone does not suffice: the result must be rendered in
`buildPhaseUserMessage`.

Schema identical to SCOPE (same actions). On cap exhaustion
(3 CALL_RECIPEs already run) → forced PROCEED_TO_CONCLUDE.

### 5.3 POST_CHILDREN — children fanout synthesis

Reached after NEEDS_SUBTASKS, as soon as **all** children are terminal.
Sees plan snapshot + an explicit children results block.

**Output**:
```json
{"action": "PROCEED_TO_CONCLUDE" | "NEEDS_SUBTASKS" | "BLOCKED_BY_PROBLEM",
 "newTasks": [...],
 "problem":  "...",
 "reason":   "..."}
```

NEEDS_SUBTASKS is allowed here only if the tree depth is < `maxTreeDepth`
(default 5). Otherwise forced PROCEED_TO_CONCLUDE.

### 5.4 CONCLUDE — final answer

Synthesis phase. Produces the candidate result + optional
engine-side postActions.

**Output**:
```json
{"result":     "<complete markdown answer>",
 "postActions": [{"tool":"doc_write",
                  "args":{"path":"...","kind":"text","content":"{{ node.result }}"}}],
 "reason":     "..."}
```

CONCLUDE may run through up to **2 retries** (RETRY_CONCLUDE
verdict from VALIDATE).

### 5.5 VALIDATE — critical review

A fresh LLM call with a critical prompt. Sees goal + candidate
result + plan snapshot. Cap: **2 iterations per node**.

**Output**:
```json
{"verdict": "PASS" | "RETRY_CONCLUDE" | "NEED_MORE_DATA" | "HARD_FAIL",
 "issues":  ["<problem 1>", "<problem 2>"],
 "hint":    "<what to improve>",
 "reason":  "..."}
```

**Verdict routing**:
- `PASS` → markDone(candidate) + runPostActions → TERMINAL DONE
- `RETRY_CONCLUDE` → back to CONCLUDE; `issues`+`hint` as a
  memory hint. If `concludeRetries` < 2.
- `NEED_MORE_DATA` → back to REFLECT with `hint`. If
  `reflectIter` < cap.
- `HARD_FAIL` → markFailed → TERMINAL FAILED. **HARD_FAIL wins
  against cap-forced DONE** — at iter 2 with HARD_FAIL it stays
  FAILED.

On `validateIter` >= cap: forced markDone(last candidate) +
audit warning.

### 5.6 Iteration cap overview

| Phase | Cap | On cap hit |
|---|---|---|
| SCOPE | 1 | — |
| REFLECT | 3 CALL_RECIPEs | forced PROCEED_TO_CONCLUDE |
| POST_CHILDREN | 1 + (tree-depth-bounded NEEDS_SUBTASKS) | forced PROCEED_TO_CONCLUDE |
| CONCLUDE | 1 initial + 2 re-conclude | last candidate accepted |
| VALIDATE | 2 | see §5.5 |

**Worst-case LLM calls per node**: 1+3+1+3+2 = **10 calls**.
**Best case**: 1+1+1 = **3 calls** (SCOPE→CONCLUDE→VALIDATE PASS).
**Typical**: 1+1+1+1 = **4 calls** (with 1 recipe call).

## 6. Plan snapshot — the dynamic plan

The **tree IS the plan**. There is no separate plan data structure.
Before every LLM call `PlanSnapshotRenderer` (vance-brain)
renders a compact text view from the Mongo nodes.

### 6.1 Render format

```
┌─ LIVE PLAN (current state — supersedes any earlier view) ───────┐
│ ROOT (running) — Nuclear power deep research                    │
│   #1 (DONE) — History & political context                       │
│        └ First reactors 1942; Chernobyl 1986; phase-out 2011    │
│   #2 (running) — State of the art of modern reactors  [YOU ARE HERE] │
│        #2.1 (DONE) — SMR concepts                               │
│             └ SMRs are smaller modules, NuScale certified       │
│        #2.2 (running) — ITER update                             │
│   #3 (planned) — Ecological effects                             │
└─ end of plan ───────────────────────────────────────────────────
```

- One line per node: `<path> (<status>) — <title>`
- For DONE: additionally `└ <truncated summary, max 200 chars>`
- Current node: `[YOU ARE HERE]`
- Hard cap: **4000 chars overall**

### 6.2 Pruning for large trees

If the full render would be > 4000 chars, prune like this:
1. Path to root: full
2. Direct siblings: full with summary
3. Own children: full with summary
4. Remote branches: `#3.2 (+ 5 subtasks, 4 DONE, 1 planned)`

### 6.3 Memory rotation

Plan snapshots are **ephemeral**. The `MarvinEngine` builds the
LLM memory per call fresh from:
- System prompt (static marvin worker system prompt)
- Phase control user message **with the current plan snapshot
  embedded**

Earlier reasoning turns (assistant answers, recipe replies)
stay in the persistent chat history; they are not patched
between turns with outdated plan snapshots.

### 6.4 SCOPE prompt instruction for the plan

The system prompt explicitly says:

```
Before deciding your action, check the PLAN:
- Is your goal already covered by a sibling or cousin node?
  → reply with PROCEED_TO_CONCLUDE pointing to that, or
    BLOCKED_BY_PROBLEM "duplicate of #X.Y".
- Are you a fine-grained branch of an aspect already explored?
  → don't re-decompose; do the work yourself.
- Are there gaps in the PLAN you should NOT spawn because they
  belong to a sibling? → stay in your lane.
```

## 7. CALL_RECIPE mechanics

The most important routing mechanism. Sequence on SCOPE or REFLECT
`CALL_RECIPE`:

1. The engine validates: `recipeCall.recipe` ∈ `params.availableRecipes`.
   Otherwise a failure marker in the reply.
2. **Block: marvin via CALL_RECIPE**. If the called recipe
   has `engine: marvin` → reject. Prevents unbounded
   cross-Marvin nesting in v1.
3. **Block: self-recursion**. If the called recipe is identical
   to the running Marvin recipe → reject.
4. The engine synchronously spawns a sub-process with `recipeCall.recipe`
   and `recipeCall.steerContent` as the initial steer.
5. **Special recipes run in native mode** — the Marvin phase
   contract is NOT layered on top.
6. The engine waits until the sub-process is CLOSED (DONE/STOPPED/FAILED).
7. The engine reads the last assistant text, appends it as a
   USER message in the marvin worker's memory (hard-truncated at
   `recipeReplyTruncateChars`, default 8000):

```
<<< Result of CALL_RECIPE('web-research'):
<reply text>
[truncated; full reply persisted in sub-process history]
>>>
```

8. The engine triggers the next LLM turn in phase REFLECT.

## 8. NEEDS_SUBTASKS mechanics

On SCOPE / REFLECT / POST_CHILDREN `NEEDS_SUBTASKS`:

1. The engine appends `newTasks` as WORKER children (or
   EXPAND_FROM_DOC, USER_INPUT) under the node.
2. The node is marked **DONE** with `awaitingPostChildren=true`
   and `artifacts.spawnedChildren=<count>`. DONE is
   DFS-transparent — the walker descends into the children.
   (If the node were set to WAITING, the DFS
   would block and never reach the children — see §4.)
3. Marvin's DFS works off the children pre-order. Each child
   runs through its own 5-phase state machine.
4. At the top of every `runTurn` runs `reactivatePostChildrenParents`:
   finds DONE nodes with `awaitingPostChildren=true` whose
   children are all terminal, resets them to
   `PENDING + currentPhase=POST_CHILDREN`, clears the flag.
5. The next DFS pick drives the reactivated parent through
   POST_CHILDREN → CONCLUDE → VALIDATE → DONE.

**Tree depth cap**: NEEDS_SUBTASKS from POST_CHILDREN is allowed only
if the current depth is < `maxTreeDepth`. Otherwise forced
PROCEED_TO_CONCLUDE.

## 9. NEEDS_USER_INPUT mechanics

On SCOPE / REFLECT `NEEDS_USER_INPUT`:

1. The engine inserts a `USER_INPUT` node as a sibling directly
   after the current node (`insertSiblingAfter`).
2. The current node goes DONE with `artifacts.awaitingUserInputNode`.
3. The `USER_INPUT` node goes in the next runTurn to RUNNING
   (`runUserInput`), creates the inbox item, parks in WAITING.
4. When the user answer arrives (`InboxAnswer` event),
   `handleInboxAnswer` closes the node DONE.
5. Marvin's DFS continues through the tree.

## 10. EXPAND_FROM_DOC

Unchanged from v1. Deterministic fanout from a
`list`/`tree`/`records` document. `DocumentExpander` reads the
document, iterates the items, spawns per item a child according to
`childTemplate` with `{{ item.text }}` / `{{ record.<field> }}`
substitution. No LLM call.

`taskSpec`:
```json
{"documentRef": {"path": "essays/outline.md"},
 "treeMode": "FLAT" | "RECURSIVE",
 "childTemplate": {
   "taskKind": "WORKER",
   "goal": "Write chapter: {{ item.text }}",
   "taskSpec": {
     "postActions": [{"tool":"doc_write", "...": "..."}]
   }
 }}
```

## 11. postActions (engine-side persistence)

The worker emits `postActions` as part of the CONCLUDE output.
The engine executes them **deterministically** after VALIDATE PASS —
no LLM tool call, no hallucination risks.

**Supported tools (v1)**:
- `doc_write` — canonical, upsert by path (find → update, else create).
  Required: `path`, `kind`, `content`. See `MarvinEngine.execDocCreate`.

**Arguments**:
- `path` (string, required) — project-relative
- `kind` (string, required) — document kind; `"text"` for free-text outputs
- `content` (string, required) — body to write
- `title` (string, optional)

**Pebble render context**:
- `{{ node.result }}` — the worker's CONCLUDE result
- `{{ node.goal }}`
- `{{ node.summary }}` (fallback)
- `{{ process.goal }}` — root process goal
- `{{ process.id }}`
- `| slug` filter — URL-safe slug

**Reserved path prefixes** (engine-owned, must NEVER be
written): `recipes/`, `_user/`, `_vance/`, `_slart/`,
`_tenant/`, `_zaphod-drafts/`, `_vogon-drafts/`, `_marvin-drafts/`.

## 12. ParentReport (summarizeForParent)

When Marvin runs as a child process (typically: Arthur spawns
Marvin via `process_spawn`), it reports to the parent after `DONE`:

1. Primary: the root WORKER's `artifacts.result` (that is the final
   CONCLUDE answer).
2. Fallback: concatenation of the root children results with header
   `N of M succeeded`.

Plus `payload` metadata (rootNodeId, nodeCount, failedChildren).

## 13. Recipe conventions

### 13.1 marvin-worker (`recipes/marvin-worker.yaml`)

The only worker recipe — the engine itself knows its name
as `WORKER_RECIPE_NAME` and uses it implicitly. The system prompt
lies under `prompts/marvin-worker-system.md` (document cascade).

### 13.2 Recipe for the Marvin process (`recipes/marvin.yaml`)

A convenience recipe for `engine: marvin` without further configuration:

```yaml
engine: marvin
params:
  model: default:analyze
  availableRecipes: []      # empty = work directly only
  maxTreeNodes: 200
  maxTreeDepth: 5
  reflectMaxIterations: 3
  validateMaxIterations: 2
  concludeMaxRetries: 2
```

### 13.3 Special tool recipes

`web-research`, `analyze`, `code-read`, etc. keep their
native system prompt. They are NEVER used directly as Marvin WORKER
nodes — the marvin worker calls them via CALL_RECIPE.

### 13.4 Slart Marvin architect

Generates Marvin recipes with:
- `engine: marvin`
- `params.availableRecipes: [recipe1, ...]`
- `promptPrefix` — narrative goal steering (Pebble template)
- Optional: `maxTreeDepth`, iteration caps

Three templates (`research-aggregate-write`, `doc-driven-chapters`,
`decide-with-user-input`) cover the most frequent patterns. Details
in `vance-brain/.../slartibartfast/architect/MarvinArchitect.java`.

## 14. Engine params (`params:`)

| Param | Default | Description |
|---|---|---|
| `model` | `default:analyze` | LLM model alias |
| `availableRecipes` | `[]` | Whitelist for CALL_RECIPE |
| `maxTreeNodes` | 200 | Global tree size cap |
| `maxTreeDepth` | 5 | NEEDS_SUBTASKS depth cap |
| `reflectMaxIterations` | 3 | REFLECT loop cap per node |
| `validateMaxIterations` | 2 | VALIDATE loop cap per node |
| `concludeMaxRetries` | 2 | CONCLUDE retry cap per node |
| `parseCorrectionMax` | 2 | Parse error correction loop per phase call (see §17) |
| `defaultExecutionMode` | (kind default) | SEQUENTIAL/PARALLEL for DFS |
| `defaultExecutionModePerKind` | — | Per-TaskKind override |
| `sessionMode` | `false` | Unlocks the chat identity (§20) — the tree walk stays unchanged |

## 15. Persistence / audit

### 15.1 PhaseHistory

Every LLM call places an entry in `node.phaseHistory`:

```java
record PhaseIteration(
    WorkerPhase phase,
    int iterationIndex,
    String outputJson,       // parsed output, JSON-serialised
    String model,            // "provider:modelName" alias
    @Nullable Integer promptTokens,
    @Nullable Integer completionTokens,
    Instant timestamp)
```

Not faded into LLM memory — only for UI/audit/replay.

### 15.2 CalledSubProcessIds

On CALL_RECIPE the sub-process ID is appended to
`node.calledSubProcessIds`. Reverse lookup via
`MarvinNodeRepository.findByCalledSubProcessIdsContaining`.

### 15.3 Draft persistence (`_marvin-drafts/`)

Every WORKER node that passes VALIDATE PASS (or cap-forced DONE) with a
substantial `result` automatically writes a
markdown file under:

```
_marvin-drafts/<processId>/<position-path>__<slug>.md
```

`position-path` is the hyphen-separated path of the positions
from the root to the node (e.g. `0-1-2` = root.child[1].child[2]).
`slug` is the slug version of the node goal (URL-safe, max 60 chars).

Content: YAML front matter with node metadata (`nodeId`, `taskKind`,
`status`, `currentPhase`, iteration counters, `completedAt`,
`phaseHistory` overview) + raw markdown result.

Deterministic, engine-side, no LLM tool call. Failures are
logged and ignored — drafts do not break the engine.

Use: audit & debugging — an operator can inspect every
intermediate state without digging in Mongo / chat logs.

### 15.4 Chat history

The engine also writes CALL_RECIPE replies as USER messages into
the normal chat history (`ChatMessageService.append`) — best
effort, inspector/web UI visibility. Failures are logged
and ignored (the source of truth stays
`node.artifacts.recipeReplies`).

## 16. Plan snapshot to progress channel

At the end of every runTurn `emitPlanSnapshot` pushes a
`PlanPayload` to the user progress side channel (see
`user-progress-channel.md`). The web UI renders the tree from it
live. Format: `PlanNode` records with `id`, `kind`, `title`,
`status`, `meta.phase`, `meta.failureReason`, `children`.

## 17. Failure modes and limits

| Failure | Detection | Effect |
|---|---|---|
| Phase parser error | invalid JSON / missing mandatory fields / unknown enum token (e.g. `NEEDS_MORE_DATA` instead of `NEED_MORE_DATA`) | Correction loop: the error goes back to the LLM, retry up to `parseCorrectionMax` (like `StructuredActionEngine` on malformed JSON); only after that the node FAILED with the parse error |
| BLOCKED_BY_PROBLEM | LLM emits in SCOPE/REFLECT/POST_CHILDREN | Node FAILED with `problem` |
| HARD_FAIL (VALIDATE) | LLM critique | Node FAILED |
| Cap exhausted (REFLECT/CONCLUDE) | Counter reaches the cap | Forced PROCEED_TO_CONCLUDE / forced markDone |
| Cap exhausted (VALIDATE) | Counter reaches the cap | Forced markDone + audit warning |
| `maxTreeNodes` exceeded | runTurn check | Node FAILED, finalizeIdle |
| `maxTreeDepth` reached | POST_CHILDREN check | Forced PROCEED_TO_CONCLUDE |
| CALL_RECIPE on unknown recipe | RecipeResolver lookup | Failure marker in the reply, REFLECT evaluates |
| CALL_RECIPE on a marvin recipe | Engine check | Failure marker, REFLECT evaluates |
| Self-recursion (same recipe) | Engine check | Failure marker, REFLECT evaluates |
| Sub-process FAILED/STOPPED | ProcessEvent | Failure marker in the reply, REFLECT evaluates |

## 18. What is deliberately NOT in v1

- **Per-child supervisor**: the parent gets a mini-reflect phase after EVERY child.
  Tricky to prompt correctly.
- **Different models per phase**: VALIDATE could use a smaller,
  faster model. Engine param
  `phaseModels: {validate: "default:fast"}`.
- **Custom phase prompts**: a recipe could override phase-specific
  system prompts.
- **Marvin via CALL_RECIPE**: blocked. v2 could limit and allow
  cross-Marvin depth.
- **Streaming output during CONCLUDE**: today a batch reply.
- **NEEDS_USER_INPUT mid-VALIDATE**: today modeled as
  HARD_FAIL.

## 19. Example flow

Goal: "Research nuclear power and write a report."
Recipe: `params.availableRecipes: [web-research]`.

```
Tick 1 (root WORKER, phase SCOPE):
  LLM sees: goal, [web-research] available, plan snapshot (root running).
  Output: action=CALL_RECIPE, recipeCall={web-research, "Research nuclear power history"}
  → The engine spawns the web-research sub-process.

Tick 2 (root WORKER, phase REFLECT iter 1/3):
  LLM sees: goal, plan, "<<< Result of CALL_RECIPE('web-research'): ... >>>".
  Output: action=CALL_RECIPE, recipeCall={web-research, "Research the state of the art"}.
  → Sub-process #2.

Tick 3 (root WORKER, phase REFLECT iter 2/3):
  LLM sees: goal, plan, 2 recipe replies.
  Output: action=PROCEED_TO_CONCLUDE, reason="sufficient material".

Tick 4 (root WORKER, phase CONCLUDE):
  LLM sees: goal, plan, 2 recipe replies (in chat history).
  Output: result="# Nuclear power report\n...",
          postActions=[{doc_write, path="research/nuclear/report.md",
                         kind="text", content="{{ node.result }}"}].

Tick 5 (root WORKER, phase VALIDATE iter 1/2):
  LLM sees: goal, plan, candidate.
  Output: verdict=PASS, reason="complete and well-structured".

→ markDone(result), runPostActions(write file), node TERMINAL DONE.
→ Tree terminal → process CLOSED.
→ Parent (Arthur) gets a ParentReport with the report text.
```

5 LLM calls total, 2 recipe calls, one file written. The worker
saw no siblings in the plan snapshot → knew that it is
solely responsible.

## 20. Session mode — the chat identity

Modeled on Vogon §6 (and before that Hactar): with `params.sessionMode: true`
the tree walk stays unchanged, but Marvin additionally gets a
chat identity — `MarvinSessionLoop`, a Ford-adapted agent loop
above the node machine. The user speaks in the chat **with the supervisor
of the deep-think run**, not with a node: the identity starts and
stops runs, relays open inbox questions, narrates the terminal result
and takes the next goal. Plan, location and constitution:

- **The spawn form is the parent** (decision F1): a spawn without
  a parent = chat form (persisted as `engineParams.chatIdentity: true`) —
  survives run terminals, the terminal result is narrated in the chat, the
  next goal comes via `marvin_start`. A spawn WITH a parent keeps the
  headless result contract (REPLY to the parent, `closeProcess(DONE)`) and
  becomes merely steerable mid-run.
- **Turn fork** (F3): a drain with chat input goes to the identity —
  the tree step skips this turn (tools of the identity take
  precedence: `marvin_stop`, new goal); everything else is the normal walk. The
  walk itself is shared (`walkTreeStep`), headless stays byte-identical.
- **`[tree]` notes** (F3): tree events (child DONE/FAILED, open
  questions, terminal) are only the wake trigger — the loop writes the
  durable copy as a `[tree]` note into the chat history. An agent turn
  that fails on an LLM error does not lose the result thereby
  (`process_history_text` forensics).
- **Terminal narration instead of close** (F4): the chat-form tree becomes
  terminal → no `closeProcess(DONE)`, but a wake event with the
  full `summarizeForParent` result; the identity narrates it in the chat,
  the process parks IDLE. Idempotent via the `claimFinalReplyEmission`
  latch (the headless path uses the same), `marvin_start` re-arms it for
  the next run (`resetFinalReplyEmission`).
- **Relay-only on inbox questions** (F6): if a node parks on
  NEEDS_USER_INPUT, the engine wakes the identity once per question
  (node flag `chatRelayEmitted`, persisted) — the identity tells the
  user what is being asked; it is answered via the inbox form.
  The identity has no tool that could write the answer, and the
  status block lists open questions in every turn (re-assert).
- **Follow-up run rule**: the tree reads ONLY the goal — its phases
  are memoryless and a chat process has no parent whose history
  `inheritContext` could read. `marvin_start` therefore demands a
  self-contained goal; if the user builds on an earlier run,
  the identity distills its findings into the new goal.
- **One run per process** (F2): `marvin_start` refuses with a live
  tree; after a terminal the restart is free — the old (terminal)
  tree is deleted (one root per process keeps every node query unambiguous),
  the result lives on as `[tree]` notes + narration.
  `marvin_stop` marks RUNNING/WAITING FAILED / PENDING SKIPPED, stops
  spawned CALL_RECIPE processes and resolves open inbox questions as UNDECIDABLE
  — partial stays partial.

**TodoList projection** (F8): `updateTreeTodos` projects the tree into
the process TodoList — item ID = node ID, open frontier first, cap 12,
FAILED → COMPLETED (TodoStatus has no failed, Zaphod convention).
Mode-independent: the run view shows the same
frontier headless and session. The hook is the runTurn finally next to the plan snapshot.

**Tools of the identity** (role-gated on `roles() = ["marvin"]`):
`marvin_start` (goal mandatory, overrides `availableRecipes`/`maxTreeNodes`/
`maxTreeDepth` are persisted), `marvin_stop`, `marvin_status`
(full read finding beyond the status block).

**`//marvin state|info`**: read-only diagnosis without a lane queue — shows the
tree also headless (there is no identity there) and with a hanging
agent turn.

**Recipe**: `recipes/marvin.yaml` carries `sessionMode: true` (F7) +
`promptDocument: _vance/prompts/marvin-prompt.md`. Prompt:
`prompts/marvin-prompt.md` — supervisor role, relay discipline,
follow-up run rule.

### 20.1 Engine params (session mode only)

| Param | Description |
|---|---|
| `sessionMode` | `true` unlocks the identity; the walk stays unchanged |
| `chatIdentity` | persisted spawn form (F1), written on `start()`. If the key is missing: parent check as a fallback |

### 20.2 What v1 deliberately cannot do

- **Chat answer parser**: an answer in the chat does NOT fill any inbox question
  (risk of misunderstanding with ambiguous answers) —
  relay-only, answer via the inbox form.
- **Tree extraction**: `MarvinSessionLoop` is a deliberately slim
  fourth copy of the session loop pattern (Ford→Hactar→Vogon→Marvin), no
  shared extract. An extraction is a follow-up step of its own, as soon as
  a fourth engine needs the same pattern.
- **Stop is prompt, not instant**: node phases run on the same
  lane as the identity — `marvin_stop` takes effect between the phases.

## 20. References

- Plan doc: `planning/archive/marvin-node-state-machine.md` — development-
  accompanying architecture sketch (covers the model).
- Implementation: `vance-brain/.../marvin/MarvinEngine.java`,
  `PlanSnapshotRenderer.java`, `MarvinNodeStateMachine.java`,
  `PhaseOutputParser.java`.
- vance-api: `de.mhus.vance.api.marvin.*` (records + enums).
- vance-shared: `MarvinNodeDocument`, `MarvinNodeService`.
- marvin worker system prompt: `prompts/marvin-worker-system.md`
  (tenant-overridable in the document cascade).
- Slart Marvin architect manual:
  `manuals/slartibartfast/marvin-architect/SHAPE.md`.
- Tests: `vance-brain/.../marvin/PlanSnapshotRendererTest`,
  `PhaseOutputParserTest`, `MarvinNodeStateMachineTest`;
  `qa/ai-test/.../ArthurMarvinRecipeTest`,
  `SlartibartfastMarvinRecipeLlmTest`.
- Session mode: `planning/archive/marvin-agent-identity.md` (decisions
  F1–F8), `vance-brain/.../marvin/MarvinSessionLoop.java`,
  `MarvinStartTool`/`MarvinStopTool`/`MarvinStatusTool`,
  `command/MarvinCommandHandler.java`; tests
  `MarvinEngineSessionTest`, `MarvinSessionLoopSplitInboxTest`,
  `MarvinStartToolTest`, `MarvinTreeTodoProjectionTest`,
  `MarvinCommandHandlerTest`.
