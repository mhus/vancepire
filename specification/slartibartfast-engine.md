# Slartibartfast Engine — Plan Architect

> **Status: implemented (M0–M6).** This spec describes the
> real implementation state. The original pre-implementation
> sketch (template selection + slot filling) was discarded — the
> real implementation is an evidence-based phase workflow with
> hard validation gates. See §2.

> **Naming note:** In the Adams universe Slartibartfast is the
> planet designer who won the award for the Norwegian fjords —
> an architect with a love of structured detail. Exactly the role
> of this engine.

## 1. Role and classification

Slartibartfast generates executable **plans** (recipes) from a
free user description. Input: description + output schema type
(see §4). Output: a parser-validated recipe YAML, persisted
as a document, plus a complete audit chain (which assumptions,
which evidence, which subgoals, which LLM calls).

**Default: Slartibartfast plans AND executes.** After PERSISTING
the engine itself spawns the generated recipe as a child process,
waits for its `ProcessEvent`, checks the produced artifacts
against the acceptance criteria (EXECUTION_VALIDATING +
ContentValidatingPhase) and only then closes with DONE. For
missing/too small artifacts a recovery loop back to
PROPOSING is triggered. With `planOnly=true` (engine parameter, see
§6) Slartibartfast stops after PERSISTING and leaves
execution to the caller.

**Identifying trait — the only LLM-driven write trace into the
project configuration.** Other engines write outputs *within*
a project (documents, tasks, chat replies); they change neither
recipes nor skill front matter nor settings. **Kits** also write
into the project configuration, but deterministically from
a git bundle and explicitly triggered by the user. Slartibartfast
is the only place where the project architecture (recipes,
strategies) arises or grows **through an LLM dialog**.
Hactar v2 is the corresponding **script execution engine**
(phase 3 of the split refactor, see
`planning/archive/script-architect-executor-split.md`): no authoring,
only loading + validating + executing sandboxed JS. Thereby
Slart is the **only LLM-driven authoring engine** in Vancetope —
JavaScript scripts (`outputSchemaType=SCRIPT_JS`) now
belong to Slart's output family, not to Hactar's.

| Engine | Mental model | Use case class |
|---|---|---|
| Vogon | Strict workflow — plan upfront, drive deterministically | "Do feature X following this procedure with gates" |
| Marvin | Task decomposition — the tree grows through NEEDS_SUBTASKS | "Break this into manageable pieces" |
| Trillian | Goal-anchored refinement — iterative approach | "Goal = X, find the way there and adapt it" |
| Hactar (v2) | Pure script executor — no LLM, only load + validate + execute | "Run this script with these args" |
| **Slartibartfast** | **Evidence-based authoring: goal + manuals + reasoning → recipe YAML OR script (+ optional self-execute)** | **"Generate the workflow / the script for this task for me — and ideally execute it right away"** |

**When Slartibartfast instead of Trillian?** When the task fits a
closable plan form that a downstream engine
(Vogon/Marvin/Zaphod) can execute. Trillian is the open variant for
long-running refinement tasks without a fixed endpoint.

## 2. Phased workflow

Slartibartfast is a state-machine-based engine with 12
lifecycle phases (10 plan phases + 2 execute phases with
`planOnly=false`). Each phase is a Spring `@Component` under
`vance-brain/src/main/java/de/mhus/vance/brain/slartibartfast/phases/`,
operates on the common `ArchitectState` structure, and records
its audit trail (PhaseIteration, rationale, LlmCallRecord) explicitly. **Every LLM phase has a hard re-prompt loop**
with concrete validation hints.

```
READY
  ↓
FRAMING            LLM: user text → FramedGoal with
                   statedCriteria (USER_STATED) + assumedCriteria
                   (INFERRED_CONVENTION/DOMAIN/CONTEXT, with
                   confidence + rationale).
  ↓
CONFIRMING         Pure logic: stated + high-conf assumed →
                   acceptanceCriteria. Low-conf assumed per
                   confirmationMode (DROP_LOW_CONF | KEEP_ALL |
                   ASK_LOW_CONF). With ASK_LOW_CONF: inbox dialog,
                   engine parks.
  ↓
GATHERING          Tool calls via DocumentService:
                   all manuals/ documents are read in as
                   EvidenceSources, with
                   gatheringRationaleId per source.
  ↓
CLASSIFYING        One LLM call per EvidenceSource: extracts
                   atomic claims, classifies each as
                   FACT / EXAMPLE / OPINION / OUTDATED. Non-FACT
                   claims carry classificationRationaleId.
  ↓
DECOMPOSING        ◄─────────┐  Recovery loop on BINDING fail
                   LLM: from │  (max maxRecoveries, default 5)
                   acceptanceCriteria + claims become subgoals,
                   each subgoal evidence-tied (evidenceRefs on
                   claim ids) OR speculative=true with rationale.
                   decompositionRationaleId for the plan form.
  ↓                          │
BINDING            Hard validator gate (6 rules):               │
                   - every subgoal has evidence OR speculative
                   - claim refs resolve                          │
                   - criterion refs resolve
                   - non-speculative cite at least 1 FACT/EXAMPLE
                   - every acceptanceCriterion is addressed by ≥1
                     subgoal (coverage)                          │
                   - speculation ratio ≤ maxSpeculativeRatio
                   On fail: pendingRecovery → DECOMPOSING ──────┘
  ↓ (pass)
PROPOSING          ◄─────────┐  Recovery loop on VALIDATING fail
                   LLM call with system prompt switched on
                   outputSchemaType:
                   - VOGON_PLAN: produces plan YAML (state machine,
                     `start:` + `states:` — the one plan grammar
                     shared with Magrathea, directed at judgments
                     instead of commands; VogonArchitect inherits
                     MagratheaArchitect)
                   - MARVIN_RECIPE: produces recipe YAML with
                     engine: marvin + params + promptPrefix
                   Delivers RecipeDraft with yaml + justifications
                   map (constraint key → sg-id) + shapeRationale.
  ↓                          │
VALIDATING         Hard validator gate (6 rules):               │
                   - YAML parses + is a mapping                 │
                   - recipe.name + recipe.engine present
                   - VOGON_PLAN: plan YAML parses via
                     MagratheaWorkflowLoader (state machine parse)
                     + agent_task.recipe existence (VogonArchitect
                     inherits MagratheaArchitect — one grammar, one
                     parser)
                   - MARVIN_RECIPE: promptPrefix non-blank +
                     params block present
                   - justification refs resolve to subgoal ids  │
                   On fail: pendingRecovery → PROPOSING ────────┘
  ↓ (pass)
PERSISTING         DocumentService writes
                   recipes/_slart/<runId>/<recipe-name>.yaml
                   (see §8) + sibling audit.json with the complete
                   ArchitectState. Builds TerminationRationale.
  ↓
                   (planOnly=true: → DONE; otherwise → EXECUTING)
  ↓
EXECUTING          ◄─────────┐  Recovery loop on
                   RecipeResolver loads the recipe written in
                   PERSISTING, ThinkEngineService
                   spawns a child with the target engine (Vogon /
                   Marvin / …). Slart's process parks BLOCKED
                   until the child's ProcessEvent arrives.
                   On child DONE → EXECUTION_VALIDATING. On
                   child FAILED/STOPPED → FAILED.
  ↓                          │   EXECUTION_VALIDATING fail
EXECUTION_VALIDATING          │
                   Pure logic (regex on subgoal texts): pulls
                   expected file paths from non-speculative
                   subgoals, checks via DocumentService.findByPath
                   whether every path exists + has ≥200 characters.
                   Afterwards optionally ContentValidatingPhase
                   (LLM judge against user criteria), if any
                   are set.
                   On fail: pendingRecovery → PROPOSING ────────┘
                   with a detailed hint (what is missing, what
                   remains, phase-add/phase-extend suggestions).
  ↓ (pass)
DONE
```

Recovery branches at BINDING, VALIDATING and EXECUTION_VALIDATING
count collectively against `maxRecoveries`. On exhaustion: per
`escalationMode` either directly `ESCALATED` or via `ESCALATING`
→ inbox dialog → user decides.

**LLM hardening per phase (pattern):** system prompt with "EXACTLY one
JSON object", "no markdown wrapper". Output schema strictly
checked. On schema violation: re-prompt with the concrete
validator output as a hint. Max 2 corrections per LLM call.

## 3. ArchitectState

Persisted on
`ThinkProcessDocument.engineParams.architectState`. Single source
of truth for the audit chain. Most important fields:

```
runId                      "3a4f7c91"  — 8-hex UUIDv4 prefix, assigned once
                                        at spawn, storage
                                        bucket key
userDescription            verbatim user text
outputSchemaType           VOGON_PLAN | MARVIN_RECIPE | ZAPHOD_RECIPE | SCRIPT_JS | MAGRATHEA_WORKFLOW | BENJY_RECIPE
mode                       CREATE | EDIT | UPDATE — drives the
                                        invent vs. patch branch, the
                                        LOADING_EXISTING phase, and the
                                        PERSISTING write-path
existingScriptRef          String — SCRIPT_JS UPDATE only; document
                                        path of the existing script
existingScriptCode         String — loaded body for UPDATE mode
                                        (filled by LOADING_EXISTING)
priorFailureReason         String — UPDATE-mode optional context from
                                        a prior Hactar-FAILED run
status                     ArchitectStatus enum
goal                       FramedGoal { framed, sourceUserText,
                                        statedCriteria[], assumedCriteria[] }
acceptanceCriteria         Criterion[] — output of CONFIRMING
evidenceSources            EvidenceSource[] — output of GATHERING
evidenceClaims             Claim[] — output of CLASSIFYING
subgoals                   Subgoal[] — output of DECOMPOSING
decompositionRationaleId   rationale ref for the plan form
proposedRecipe             RecipeDraft — output of PROPOSING
rationales                 Rationale[] — append-only pool, every
                                        phase appends its justifications
iterations                 PhaseIteration[] — one entry per phase
                                        run, audit history
llmCallRecords             LlmCallRecord[] — one entry per LLM
                                        call (auditLlmCalls=true)
validationReport           ValidationCheck[] — last gate results
pendingRecovery            RecoveryRequest — set by
                                        BINDING/VALIDATING on fail
recoveryCount              int — total recoveries (BINDING +
                                        VALIDATING together)
maxRecoveries              int (default 5)
confirmationThreshold      double (default 0.85)
maxSpeculativeRatio        double (default 0.30)
auditLlmCalls              boolean (default true)
confirmationMode           ConfirmationMode (see §6)
escalationMode             EscalationMode (see §6)
pendingInboxItemId         String — InboxItem id the engine is
                                        currently waiting on (see §7)
pendingInboxKind           CONFIRMATION | ESCALATION | NONE
terminationRationale       TerminationRationale — set by
                                        PERSISTING
persistedRecipePath        recipes/_slart/<runId>/<name>.yaml
failureReason              String on FAILED
```

Structures all in `vance-api/.../slartibartfast/`, Lombok builders,
Jackson-roundtrip-stable.

> **`VOGON_PLAN` used to be called `VOGON_STRATEGY`, and the `@JsonAlias` for it stays.**
> It is no cleanup remnant, but what made the renaming survivable:
> a Slart process that was running at deploy time carries the old
> name persisted in its `engineParams`, and `loadState` deserializes
> this state on **every** further turn. Without the alias Jackson rejects it
> and the process is stuck for good — the lenient fallback for
> spawn parameters never sees the persisted state.

### Audit chain invariant

Every non-trivial artifact references another by ID:

```
EvidenceSource.gatheringRationaleId        → Rationale.id
Claim.sourceId                             → EvidenceSource.id
Claim.classificationRationaleId            → Rationale.id (non-FACT only)
Criterion(assumed).rationaleId             → Rationale.id (INFERRED_*)
Subgoal.evidenceRefs[]                     → Claim.id
Subgoal.criterionRefs[]                    → Criterion.id
RecipeDraft.shapeRationaleId               → Rationale.id
RecipeDraft.justifications[constraint-key] → Subgoal.id
PhaseIteration.llmCallRecordId             → LlmCallRecord.id
TerminationRationale.criterionCoverage[c]  → Subgoal.id[]
```

Validators (BINDING, VALIDATING) check referential integrity
and demand regeneration on dangling refs.

## 4. Output schema types

Which schema types Slartibartfast can generate. The set is
**additively extensible** — every schema type carries a
schema-specific system prompt (for PROPOSING) and a
schema-specific parser (for VALIDATING); the rest of the lifecycle
(FRAMING, GATHERING, CLASSIFYING, DECOMPOSING, BINDING, PERSISTING,
EXECUTING, EXECUTION_VALIDATING) is schema-agnostic.

| Schema type | Status | Validator (in VALIDATING) | Spawn engine |
|---|---|---|---|
| `vogon-plan` (alias `vogon-strategy`) | **production** | `VogonArchitect` — inherits `MagratheaArchitect`: `MagratheaWorkflowLoader.validateYaml(...)` (state machine parse) + `agent_task.recipe` existence check | none (author-only — persists flat to `_vance/workflows/`; start via Vogon recipe/`workflow_start`) |
| `marvin-recipe` | **production** | `MarvinArchitect` — promptPrefix non-blank + Pebble template compile + `params` map + `allowedSubTaskRecipes`/`recipesOnlyViaExpand` resolve via `RecipeLoader` | Marvin |
| `zaphod-recipe` | **production** | `ZaphodArchitect` — `ZaphodHeadsParser.parseRecipe` (mirrors the `ZaphodEngine.buildInitialState` validation) | Zaphod |
| `script-js` | **production** | `JsScriptArchitect` — delegates to `HactarService.validate(...)` (parse + JSDoc header + tool allowlist) | Hactar (via `DirectExecutionSpawn`) |
| `magrathea-workflow` | **production** | `MagratheaArchitect` — delegates to `MagratheaWorkflowLoader.validateYaml(...)` (state machine parse) + `agent_task.recipe` existence check | none (author-only, `planOnly`) |
| `benjy-recipe` | **production** | `BenjyArchitect` — delegates the params shape to the engine's own fail-fast (`BenjyFeatureConfig.fromParams`, no parallel validator schema) + RecipeLoader resolve of every reference (doer, controller profiles, escalation) + kind check (controller = `internal: true` LightLlm profile, doer/escalation = spawnable workers) | Benjy (author-only — the bundled `benjy-architect` recipe sets `planOnly: true`) |

Schema-specific knowledge lives in `SchemaArchitect` beans under
`de.mhus.vance.brain.slartibartfast.architect.*`. The lifecycle
phases (`ProposingPhase`, `ValidatingPhase`, `PersistingPhase`) are
schema-agnostic and resolve the architect via
`Map<OutputSchemaType, SchemaArchitect>`. New schema type ⇒
new bean, no edits in the phase classes.

**Recipe schemas vs. script schemas:** `vogon-strategy`,
`marvin-recipe`, `zaphod-recipe`, `benjy-recipe` produce
recipe YAML
(persisted under `_vance/recipes/_slart/<runId>/<name>.yaml`,
EXECUTING goes through the `RecipeResolver`).
`script-js` produces JavaScript (persisted under
`_vance/scripts/_slart/<runId>/<name>.js`, EXECUTING spawns
Hactar directly via `architect.directExecutionSpawn(...)` — see
`SchemaArchitect.DirectExecutionSpawn`). For `script-js` VALIDATING skips
the recipe-specific YAML parse + `engine:` field checks (controlled
by `architect.isRecipeOutput()`).

`magrathea-workflow` produces a workflow document (state
machine, NOT a recipe — no `engine:` field). Magrathea is a
workflow orchestration subsystem, no `ThinkEngine` that
Slart could spawn as a child and wait on a terminal `ProcessEvent` for.
The `MagratheaArchitect` is therefore **author-only**:
`isRecipeOutput()=false` (VALIDATING skips the recipe-specific
checks), `persistsAtFlatPath()=true` (PERSISTING
writes **directly** to `_vance/workflows/<name>.yaml` — the path
that the `MagratheaWorkflowLoader` resolves, so immediately startable
via `workflow_start`, instead of into the `_slart` sandbox bucket).
The bundled `magrathea-architect` recipe sets
`params.planOnly: true` — the run ends after PERSISTING with DONE,
without EXECUTING/EXECUTION_VALIDATING. Executing the workflow
is a separate step (`workflow_start` tool, scheduler or
REST). The architect is only a bean with
`vance.services.magrathea=true` (like the loader).

**MARVIN_RECIPE output form:**
```yaml
name:        <recipe-name>
description: |
  <description>
engine: marvin
params:
  rootTaskKind: PLAN
  maxPlanCorrections: 2
  # optional Marvin constraints (from phase M-Q)
  allowedSubTaskRecipes: [...]
  recipesOnlyViaExpand: [...]
  allowedExpandDocumentRefPaths: [...]
  requiredChildTemplateRecipeParams: { ... }
  disallowedTaskKinds: [AGGREGATE]
  defaultExecutionMode: SEQUENTIAL | PARALLEL
promptPrefix: |
  You are the <name> PLAN node.
  Create EXACTLY N children: ...
```

Slartibartfast decides shape **plus** sub-recipe existence: every
name in `allowedSubTaskRecipes` / `recipesOnlyViaExpand` must
resolve via the project `RecipeLoader`, otherwise `MarvinArchitect`
VALIDATING rejects the recipe and drives a re-PROPOSE.

**VOGON_PLAN output form** (since the Vogon/Magrathea merge: one plan
grammar — the same as a workflow, see
`specification/workflows.md` §2; the difference from the
`MAGRATHEA_WORKFLOW` output is the advice of the `VogonArchitect` —
judgments and iteration instead of commands —, not the format):
```yaml
start: <state-name>
states:
  <name>:
    type: agent_task | gate_task | condition_task | ...
    recipe: <worker-recipe>
    storeAs: <var>
    on: { <outcome>: <next-state> }
  ...
  <terminal-state>:
    type: terminal
```
Persisted flat to `_vance/workflows/<name>.yaml` (directly startable via
cascade); Slart never starts the plan itself — the run ends
after PERSISTING (planOnly or the author-only skip in
EXECUTION_PLANNING), starting is a separate step (Vogon
recipe, `workflow_start`, scheduler).

**ZAPHOD_RECIPE output form:**
```yaml
name:        <recipe-name>
description: ...
engine: zaphod
params:
  pattern: COUNCIL
  heads:
    - name: <unique kebab-case head-name>
      recipe: <recipe-name from project, typically ford>
      persona: |
        <distinct perspective / bias / role>
    - ...
  synthesisPrompt: |
    <instruction for the synthesizer turn>
```

Council shape rules (validated by `ZaphodHeadsParser`):
2-5 heads sweet spot, hard cap at
`ZaphodEngine.MAX_HEADS`, unique head names, every head
references a project recipe. The architect's `appendProposingContext`
delivers the project recipe list to the Slart LLM,
so that head recipes are not hallucinated.

**SCRIPT_JS output form** (JavaScript orchestrator script, NOT
recipe YAML):
```js
/**
 * @description <one-liner>
 * @timeout 30m
 * @statements 10M
 * @requiresTools imap_fetch, light_llm_call, inbox_create
 * @allowTools imap_fetch, light_llm_call, inbox_create, mail_move
 */
(function () {
    // …orchestrator logic, vance.tools.call(...), vance.process.spawn(...)…
})();
```

`JsScriptArchitect` is a schema architect bean like the
others, but with three essential differences:

1. `isRecipeOutput()` returns `false` — VALIDATING skips
   YAML parse, `engine:` field check and path persistence check.
2. `outputPathSegment()` / `outputExtension()` return `"scripts"`
   / `".js"` — PERSISTING writes under
   `_vance/scripts/_slart/<runId>/<name>.js`.
3. `directExecutionSpawn(state)` returns a
   `DirectExecutionSpawn(engineName="hactar", engineParams={scriptRef,
   language})` — EXECUTING bypasses the `RecipeResolver` and spawns
   Hactar directly with the persisted script.

Validation: `JsScriptArchitect.validateDraftShape` delegates to
`HactarService.validate(...)` — parse + JSDoc header + tool
allowlist intersect (single owner from
`planning/archive/script-architect-executor-split.md` §5.6).

**Mode CREATE/UPDATE for SCRIPT_JS** (engine param
`mode`, default `CREATE`):
- `CREATE` — create the script from scratch from goal + manuals.
- `UPDATE` — the caller supplies `existingScriptRef` (+ optional
  `failureReason`). `LoadingExistingPhase` loads the body into
  `state.existingScriptCode`; `JsScriptArchitect.appendProposingContext`
  injects it as an "EXISTING SCRIPT" block into the user prompt.
  PERSISTING writes a new version into the `_slart/<newRunId>/`
  bucket — no in-place edit of the original file (analogous to the
  EDIT guarantee in §8 for recipes).

**MAGRATHEA_WORKFLOW output form** (workflow state machine, NOT
recipe YAML — no `engine:` field):
```yaml
description: |
  <description>
version: "1"                  # optional
parameters:                   # optional — validated at workflow_start
  <key>: { type: string, required: true, default: <value> }
bounds:                       # optional — HARD stop
  maxTotalCostUsd: <number>
  maxWallclockSeconds: <number>
  maxTaskSpawns: <number>
start: <state-name>           # MANDATORY — must exist in states
states:                       # MANDATORY — at least one state
  <state-name>:
    type: agent_task          # agent_task | tool_task | shell_task |
                              # script_task | gate_task | timer_task |
                              # condition_task | workflow_task | terminal
    recipe: <recipe-name>     # agent_task: must be a known recipe
    params: { prompt: "...", schema: { ... } }
    on: { success: <state> }  # outcome → next state (exact match)
    catch: { technical_error: <state> }
    retry: { maxAttempts: 3, on: [technical_error, timeout], backoffSeconds: 30 }
```

`MagratheaArchitect` differs from the recipe architects:

1. `isRecipeOutput()` returns `false` — VALIDATING skips the
   YAML `engine:` field check, justifications resolve and
   path persistence check; `validateDraftShape` is the only
   shape validation entry.
2. `persistsAtFlatPath()` returns `true` — PERSISTING writes to
   `_vance/workflows/<draft-name>.yaml` (flat, directly startable),
   not into the `_slart` sandbox. An existing document there
   is overwritten (the document version layer keeps history).
3. `wantsExecutionValidation()` returns `false` and the recipe
   sets `planOnly: true` — no EXECUTING/EXECUTION_VALIDATING.

Validation: `MagratheaArchitect.validateDraftShape` delegates to
`MagratheaWorkflowLoader.validateYaml(...)` (the same parser that
the runtime freezes into `StartRecord` at start — checks
`start`/`states`, transition targets, task types) and then checks
that every `agent_task.recipe` resolves via the project
`RecipeLoader` (analogous to Vogon's worker check). The
`appendProposingContext` delivers the project recipe list to the Slart LLM, so that `agent_task` recipes are not hallucinated.

**Tools.** The same applies to `tool_task.tool`: the architect lists for the
LLM the **integration tools** of the project (those with `service`, i.e. REST
and MCP packs) with parameters (`*` = required) and the keys of the
`json` in the result, so that a later state can read `${state.x.json.key}` —
read from the same dispatcher as the endpoint `workflow-tools`
(`workflows.md` §3.3). The ~450 built-in tools are **not** in the
prompt. The check rule `magrathea-tool-task-tools-exist` rejects a
`tool_task` whose tool name does not exist in the project, and names in the
correction the closest names (same word); names with `${…}` are
not checked, and if the inventory cannot be read, the
draft does not fail because of it. `VogonArchitect` inherits both. Details on the
workflow data model: `specification/workflows.md`.

**BENJY_RECIPE output form** (outer recipe of the Benjy orchestration
worker — engine + params, no `promptPrefix`):
```yaml
description: ...
engine: benjy
params:
  doRecipe: <recipe-name>                       # mandatory — Ford doer, one spawn per item
  taskTypes: [info, coding, planning, analysis]   # subset; default: all four
  features:
    interpret:  { recipe: <light-llm-profile> }  # mandatory
    route:      { recipe: <light-llm-profile> }  # optional — false = mechanical fallback policy
    check:      { command: "<build/test-cmd>" }  # optional — mechanical verification (coding items)
    evaluate:   { recipe: <light-llm-profile> }  # optional
    reflect:    { recipe: <light-llm-profile> }  # optional
    escalation: { recipe: <spawnable recipe> }   # optional — stronger worker for stuck items
  maxInitialItems: 5                              # safety-net caps, see benjy-engine.md §4/§6
  workTarget: { kind: RUNNER }
```

The architect deliberately produces **only the outer recipe**: a
Benjy configuration is a suite (outer + doer + 4 controller
profiles), but Slart emits one artifact per run. References
are validated (resolve via the project `RecipeLoader` + kind
check); missing sub-recipes drive a re-PROPOSE with an inventory hint —
the same open point as with MARVIN_RECIPE (§11, recursive spawn).
The bundled `benjy-*` profiles and `benjy-do-*` doers cover the
common case; shape validation delegates to `BenjyFeatureConfig.
fromParams` (the fail-fast that the engine itself runs on first loop entry — no parallel validator schema, no drift).

**Author-only** like `magrathea-workflow`: the bundled
`benjy-architect` recipe sets `params.planOnly: true` — the run
ends after PERSISTING with DONE, the generated recipe is then spawned as
a separate step (the DONE payload carries the path). A Benjy run
is a long-running iterative worker with doer spawns and
controller calls of its own; its cost profile has no place
in an authoring run, and EXECUTION_VALIDATING's file path heuristic
does not fit a params-only recipe. `wantsExecutionValidation()`
and `wantsPathPersistenceCheck()` are defensively `false`
(Zaphod/Magrathea precedent).

**Output form additively extensible.** A new
`SchemaArchitect` bean ⇒ new enum value in `OutputSchemaType` ⇒
new output form section here. `ProposingPhase`,
`ValidatingPhase` and `PersistingPhase` are NOT changed
(the latter reads `outputPathSegment`, `outputExtension`,
`persistsAtFlatPath` + `artefactNoun` from the architect).

## 5. Lifecycle and recovery

### Engine.runTurn

Lane-triggered like all engines. Pseudocode:

```
runTurnInner:
  state = loadState(process)

  // Terminal check FIRST (avoid spurious flickers).
  if state.status in {DONE, FAILED, ESCALATED}:
    closeProcess; return

  // Drain — InboxAnswer flips state in place.
  for msg in ctx.drainPending():
    if msg is InboxAnswer:
      handleInboxAnswer(state, msg)
        // Matches state.pendingInboxItemId; depending on
        // pendingInboxKind calls applyConfirmationAnswer or
        // applyEscalationAnswer.

  advanceOnePhase(state)
  persistState(state)

  // Park check: inbox dialog running?
  if state.pendingInboxItemId != null:
    process.status := BLOCKED
    return

  if state.status in {DONE, FAILED, ESCALATED}:
    closeProcess
    return

  process.status := IDLE
  scheduleTurn
```

### Recovery mechanics

```
advanceOnePhase:
  // 1. Recovery consumption FIRST.
  if state.pendingRecovery != null:
    recoveryCount++
    if recoveryCount > maxRecoveries:
      switch escalationMode:
        case FAIL:     state.status := ESCALATED
        case ASK_USER: postEscalationInbox(); state.status := ESCALATING
      pendingRecovery := null
      return
    state.status := pendingRecovery.toPhase
    // pendingRecovery stays set for now — the target phase
    // reads the hint, resets it after acting.

  // 2. Phase dispatch.
  switch state.status:
    case READY:        → FRAMING
    case FRAMING:      framingPhase.execute() → CONFIRMING
    case CONFIRMING:   confirmingPhase.execute() → GATHERING (unless parked)
    case GATHERING:    gatheringPhase.execute() → CLASSIFYING
    case CLASSIFYING:  classifyingPhase.execute() → DECOMPOSING
    case DECOMPOSING:  decomposingPhase.execute() → BINDING
    case BINDING:      bindingPhase.execute()
                       if pendingRecovery: stay (rolled-back next turn)
                       else: → PROPOSING
    case PROPOSING:    proposingPhase.execute() → VALIDATING
    case VALIDATING:   validatingPhase.execute()
                       if pendingRecovery: stay
                       else: → PERSISTING
    case PERSISTING:   persistingPhase.execute()
                       if planOnly: → DONE
                       else:        → EXECUTING
    case EXECUTING:    executeChildIfNeeded() (idempotent spawn);
                       process parks BLOCKED until the ProcessEvent
                       of the child arrives via drainPending.
                       Child DONE     → EXECUTION_VALIDATING
                       Child FAILED   → FAILED
    case EXECUTION_VALIDATING:
                       executionValidatingPhase.execute()
                       + ContentValidatingPhase (if user criteria)
                       if pendingRecovery: → PROPOSING (recovery loop)
                       else: → DONE
    case ESCALATING:   no-op (parked, drainPending wakes us)

  // 3. Safety net: clear stale recovery if phase didn't.
  if pendingRecovery == consumedRecovery:
    pendingRecovery := null
```

Re-entry after recovery: the target phase (DECOMPOSING or PROPOSING)
reads `state.pendingRecovery.hint` as its first step and puts it
into the next LLM prompt — then it clears pendingRecovery.
The engine's safety-net clear is relevant only for stub/no-op phases.

## 6. Engine parameters (control)

The recipe author or spawn caller sets these on `engineParams`:

| Param | Values | Default | Effect |
|---|---|---|---|
| `userDescription` | string | (falls back to `process.goal`) | Free-text user order |
| `outputSchemaType` | see §4 | `vogon-strategy` | Which recipe form is generated |
| `planOnly` | boolean | `false` | `true` ⇒ the engine stops after PERSISTING with DONE; `false` ⇒ the engine spawns the generated recipe as a child and validates its outputs (EXECUTING + EXECUTION_VALIDATING, see §2) |
| `proposingHints` | string | (empty) | Free-text append to the PROPOSING system prompt — used by kits/wrapper recipes to smuggle recipe shape conventions in without changing the engine prompts |
| `confirmationMode` | `DROP_LOW_CONF` \| `KEEP_ALL` \| `ASK_LOW_CONF` | `DROP_LOW_CONF` | How low-conf assumed criteria are treated — see §7 |
| `escalationMode` | `FAIL` \| `ASK_USER` | `FAIL` | What happens on recovery budget exhaustion — see §7 |
| `confirmationThreshold` | double 0..1 | 0.85 | Confidence boundary for "high-conf assumed" |
| `maxSpeculativeRatio` | double 0..1 | 0.30 | Max share of speculative subgoals |
| `maxRecoveries` | int | 5 | Total budget for BINDING+VALIDATING recoveries |
| `auditLlmCalls` | boolean | true | Append an LlmCallRecord per LLM call |
| `mode` | `CREATE` \| `EDIT` \| `UPDATE` | inferred | Explicit mode choice. Default derivation: `existingScriptRef` set → UPDATE; `targetRecipeName` set → EDIT; otherwise CREATE. EDIT is recipe-only (in-place overwrite in `_user/`); UPDATE writes into a new `_slart/<runId>/` bucket |
| `existingScriptRef` | string | (empty) | UPDATE mode for SCRIPT_JS: document path to the existing script. Mandatory for UPDATE; LOADING_EXISTING reads the body and stashes it on `state.existingScriptCode` |
| `failureReason` | string | (empty) | UPDATE mode optional: Hactar `TerminationRationale.failureReason` from a prior FAILED run. Surfaced in the PROPOSING prompt as "what went wrong last time" context. Mapped internally to `state.priorFailureReason` |
| `targetRecipeName` | string | (empty) | EDIT mode: existing recipe to patch in `_vance/recipes/_user/<name>.yaml`. The FRAMING LLM can also extract it from the user description |

Values are case-insensitive and tolerant of dash↔underscore.
Unknown values → default with a WARN log.

## 7. Inbox dialog (M6.2)

Two places can make the engine wait for a user answer:

### CONFIRMATION (mode=ASK_LOW_CONF)

**Trigger:** at least one assumed criterion has
`confidence < confirmationThreshold`.

**Mechanics:**
1. ConfirmingPhase posts a `MaximegalonType.APPROVAL` with:
   - `title`: "Slartibartfast: confirm N assumption(s)?"
   - `body`: list of the low-conf criteria with text + confidence
   - `payload.kind = "slartibartfast.confirmation"`,
     `payload.criteria = [{id, text, origin, confidence, rationaleId}]`
2. The phase sets `pendingInboxItemId` + `pendingInboxKind=CONFIRMATION`,
   returns without setting `acceptanceCriteria`.
3. The engine sees pendingInboxItemId, sets process status `BLOCKED`.
4. The user answers via inbox: `{approved: true|false}`.
5. Engine.drainPending matches the inboxItemId, calls
   `applyConfirmationAnswer`:
   - `approved=true`: every low-conf assumed criterion gets
     `origin → USER_CONFIRMED` (passes afterwards).
   - `approved=false`: no update (passive abort — the
     originals stay low-conf INFERRED_* and are dropped in the
     next ConfirmingPhase round).
6. ConfirmingPhase runs again, sees pendingInboxItemId=null,
   no low-conf any more (either USER_CONFIRMED or equal)
   → normal partition → status → GATHERING.

### ESCALATION (mode=ASK_USER)

**Trigger:** `recoveryCount > maxRecoveries`.

**Mechanics:**
1. The engine's recovery handler posts a `MaximegalonType.APPROVAL` with:
   - `title`: "Slartibartfast: recovery budget exhausted — retry?"
   - `body`: last recovery reason + hint
   - `payload.kind = "slartibartfast.escalation"`,
     `payload.validationReport`, `payload.recipeDraft`.
2. The engine sets `pendingInboxItemId` +
   `pendingInboxKind=ESCALATION`, status `ESCALATING`.
3. Process status → BLOCKED.
4. The user answers `{approved: true|false}`.
5. drainPending → `applyEscalationAnswer`:
   - `approved=true`: `recoveryCount=0`, status → PROPOSING
     (fresh attempt).
   - `approved=false`: status → ESCALATED (terminal close).

### Answer granularity (v1)

Both dialogs are binary (yes/no for the whole batch). Per-
criterion decisions would be feasible via `MaximegalonType.STRUCTURE_EDIT`
— if practice shows that the binary answer is too coarse.

## 8. Storage convention for generated artifacts

Slartibartfast persists recipes as documents under the
standard path `recipes/<name>.yaml`. So that generated recipes do not
collide with hand-authored or kit-installed recipes, every
Slartibartfast spawn runs in its own **run bucket**:

```
recipes/_slart/<runId>/<recipe-name>.yaml
recipes/_slart/<runId>/audit.json
```

| Component | Meaning |
|---|---|
| `_slart/` | Namespace prefix; matches the convention of `_tenant` for system projects |
| `<runId>` | 8-hex-char prefix of a UUIDv4, assigned once at spawn (`architectState.runId`) |
| `<recipe-name>` | Name from `RecipeDraft.name` (LLM-generated, kebab-case) |
| `audit.json` | Pretty-printed Jackson dump of the complete ArchitectState — audit + reproducibility |

Recipe schemas (`marvin`/`zaphod`) are directly spawnable with `process_spawn(
recipe="_slart/<runId>/<recipe-name>")` —
`RecipeLoader` reads subdirs under `recipes/` transparently.
VOGON_PLAN and MAGRATHEA_WORKFLOW write flat to
`_vance/workflows/<name>.yaml` instead (no spawn target, but a
document that starts via the workflow cascade or `workflowPath`);
SCRIPT_JS stays in the `_slart/<runId>/` bucket.

PERSISTING is idempotent (find-or-update). Audit write failure is
non-fatal — if the recipe is written, the run counts as
successful.

**Guarantee of bucket separation.** As long as Slartibartfast
writes exclusively into `recipes/_slart/<runId>/`, its outputs and kit-installed recipes (`recipes/<name>.yaml`
on the same level) **physically cannot overwrite each other**. This
guarantee is the basis for the two write paths into the
project configuration (deterministic kit import, LLM-driven
Slart run) existing side by side without conflict today. Any
later extension that would allow Slartibartfast to patch existing
recipes outside the `_slart/` bucket (edit mode)
must renegotiate this guarantee explicitly — otherwise
a `kit update` silently overwrites a Slart patch or vice versa.

## 9. DONE payload (contract)

When the run reaches DONE, the engine emits a ProcessEvent
with the ArchitectState as payload. Key fields for the
caller:

| Field | Content |
|---|---|
| `runId` | 8-hex bucket id |
| `outputSchemaType` | see §4 |
| `persistedRecipePath` | `recipes/_slart/<runId>/<name>.yaml` |
| `proposedRecipe.name` | recipe name (resolver form: `_slart/<runId>/<name>`) |
| `proposedRecipe.confidence` | 0..1 |
| `childExecutionProcessId` | (only with `planOnly=false`) ID of the child execution process that executed the generated recipe |
| `childExecutionOutcome` | (only with `planOnly=false`) `DONE` \| `FAILED` \| `STOPPED` of the child run |
| `terminationRationale.statedCriteriaSatisfied` | IDs of addressed stated criteria |
| `terminationRationale.assumedCriteriaTakenForGranted` | high-conf inferred assumptions |
| `terminationRationale.assumedCriteriaUserConfirmed` | confirmed via inbox (M6.2) |
| `terminationRationale.evidenceCoverage` | 1.0 - speculative ratio |
| `terminationRationale.iterationCount` | how many PhaseIterations |
| `terminationRationale.recoveryEvents` | how many recoveries were run through |
| `terminationRationale.finalConfidence` | RecipeDraft.confidence |

With `planOnly=true` the caller (typically Arthur) reads the
payload and either:
- spawns directly: `process_spawn(recipe="_slart/<runId>/<name>")`
- user approval: shows recipe + TerminationRationale in the chat,
  asks for confirmation, then spawns.

With `planOnly=false` the recipe has already been executed — the caller
shows the result (`childExecutionOutcome` plus the output documents checked in
EXECUTION_VALIDATING) and usually has
nothing more to spawn.

## 10. Relation to Trillian

Trillian (not yet implemented) would be **the open variant** —
goal without a fixed endpoint, iterative skeleton building with
reflection. When which?

| Aspect | Slartibartfast | Trillian |
|---|---|---|
| Input | Description + schema type | Goal (free text) |
| Preamble | Phased workflow (10 stages) | Goal internalization |
| Output | Persisted recipe YAML | Live run with skeleton+detail |
| Adaptive | No (finished after DONE) | Yes (skeleton can mutate mid-run) |
| Latency | Low (~30-90s typical, 6-8 LLM calls) | High (reflection per step) |
| Determinism | High | Medium |
| When | Task fits recipe form | Truly open, long-running task |

They are not mutually exclusive: Trillian could call Slartibartfast internally for
skeleton generation, and otherwise generate
freely.

## 11. Open points

- **Self-execute applies only to spawnable schemas.** EXECUTING +
  EXECUTION_VALIDATING (+ ContentValidatingPhase + recovery loop
  back to PROPOSING, see §2 + §5) run for recipe schemas
  (Marvin, Zaphod) and SCRIPT_JS (direct Hactar spawn). VOGON_PLAN
  and MAGRATHEA_WORKFLOW are **author-only**: `SchemaArchitect.
  supportsChildExecution()` is false, EXECUTION_PLANNING decides
  SKIP without an LLM call, and starting the artifact is a separate
  step (Vogon recipe, `workflow_start`, scheduler). Before the skip fix
  the decision LLM routed a concrete mission into an EXECUTING that
  failed on the path shape — the plan was written, the run FAILED.
- **Sub-recipe generation for MARVIN_RECIPE output**: today
  `MarvinArchitect.validateDraftShape` checks via `RecipeLoader`
  that every name in `allowedSubTaskRecipes` /
  `recipesOnlyViaExpand` is an existing project recipe;
  missing names fail VALIDATING and drive a re-PROPOSE
  with a concrete recipe inventory hint. What remains open: if the
  LLM needs a truly new sub-recipe, today the user has to import an extended kit — a recursive
  Slartibartfast spawn per missing sub-recipe could automate that.
  Applies equally to **BENJY_RECIPE**: the `BenjyArchitect` produces
  only the outer recipe and references doer + controller profiles —
  missing sub-recipes are the same open point, not a new one.
- **Per-criterion decisions in the inbox dialog** (extension of M6.2):
  instead of binary for the batch — `MaximegalonType.STRUCTURE_EDIT` with
  one bool per criterion. Waiting for concrete UX feedback.
- **Cost caps** (`maxLlmCallsPerSpawn`): currently unbounded. With
  6-15 calls per run (FRAMING + N×CLASSIFYING + DECOMPOSING +
  PROPOSING + recoveries) ~$0.005-0.02 per run — acceptable, but
  a hard cap for derailed recovery loops would be sensible.
- **Constraint recursion** (informational): if Slartibartfast
  itself spawns a Marvin recipe via `marvin-recipe` output, its
  own controlling recipe is also a Marvin recipe. That is the
  level-three recursion from `instructions/engines.md` §"Level
  three". Mechanics unchanged — every layer is a normal run.
- **Edit mode for existing recipes (future):** "In
  recipe X replace persona head Y with Z" — today architecturally
  excluded, because PERSISTING writes exclusively into
  `recipes/_slart/<runId>/` (see §8 guarantee). If
  built in, the bucket separation must be renegotiated against `kit update`.
- **UPDATE mode for plans (VOGON_PLAN / MAGRATHEA_WORKFLOW):**
  `ArchitectMode.UPDATE` is deliberately SCRIPT_JS-only in v1 (new version in the
  `_slart/<runId>/` bucket, no in-place overwrite). For plans it runs
  mechanically, but the persisting target would be flat
  `_vance/workflows/<llm-name>.yaml` — a rename forks silently, the
  same name **overwrites** the canonical plan, and a plan under an
  arbitrary path (`workflowPath`) ends up somewhere else. Until that is
  clarified (variant bucket as with scripts or a deliberate
  caller-chosen target path), the prompt rule applies for agents: a
  plan change is a Slart CREATE of a new version (original
  untouched), started via the `recipePath` from the DONE event.
  Belongs with the recipe edit mode above in a design round.

## 12. Implementation state

**State: implemented (M0–M6).** All phases real, all engine
parameters controllable, inbox dialog functional.

| Milestone | What | Tests |
|---|---|---|
| M0 | Data model (DTOs, enums) | Roundtrip test green |
| M1 | Engine skeleton with stub phases | Lifecycle test green |
| M2 | FRAMING (real LLM) | + ai-test |
| M3.1 | CONFIRMING (pure logic) | unit |
| M3.2 | GATHERING (DocumentService) | unit |
| M3.3 | CLASSIFYING (real LLM) | unit |
| M4.1 | DECOMPOSING + BINDING + recovery | unit |
| M4.2 | PROPOSING + VALIDATING | unit |
| M4.3 | PERSISTING + TerminationRationale | unit + ai-test (full pipeline) |
| M5 | MARVIN_RECIPE output — production via `MarvinArchitect` (system prompt + 4 shape validators incl. `allowedSubTaskRecipes` resolve). | unit + ai-test (`SlartibartfastMarvinRecipeLlmTest`) |
| EX | EXECUTING + EXECUTION_VALIDATING + ContentValidatingPhase | unit + ai-test (FullPipeline) |
| AR | Schema architects refactor — `SchemaArchitect` interface + `VogonArchitect` / `MarvinArchitect` / `ZaphodArchitect` beans; `ProposingPhase` + `ValidatingPhase` schema-agnostic. Plus ZAPHOD_RECIPE as the third output schema, production-ready. | unit (`ZaphodHeadsParserTest`) + ai-test (`ZaphodArchitectRecipeShapeLlmTest`) |
| M6.1 | confirmationMode + escalationMode (DROP/KEEP/FAIL) | unit |
| M6.2 | ASK_LOW_CONF + ASK_USER (inbox dialog) | (test gap; see §11) |
| MW | MAGRATHEA_WORKFLOW output — author-only `MagratheaArchitect` (`MagratheaWorkflowLoader.validateYaml` + `agent_task.recipe` check, `persistsAtFlatPath` to `_vance/workflows/<name>.yaml`, `planOnly`). SPI extended by `persistsAtFlatPath()` + `artefactNoun()`. | unit (`MagratheaArchitectTest`) |
| BA | BENJY_RECIPE output — author-only `BenyArchitect` (shape delegation to `BenjyFeatureConfig.fromParams` + reference resolve/kind check, bundled `benjy-architect` wrapper recipe with `planOnly`). Plus the bundled Benjy variants `benjy-research` (research doer), `benjy-batch` (route-off cheap mode) and `benjy-do-research`. | unit (`BenjyArchitectTest` + extended `BenjyRecipeConsistencyTest`) + ai-test (`BenjyArchitectRecipeShapeLlmTest` — kit-less, evidence from the bundled SHAPE manual; recovery loop empirically: VALIDATING recovery → re-PROPOSE → PASS) |

Prerequisites — all met:
- Phase F (Vogon inline strategyPlanYaml; **history** — since the
  Vogon/Magrathea merge VOGON_PLAN produces a plan YAML, see §5)
- §2.5/§2.6 Vogon branch actions — internal decider/JSON output
  patterns as a template for the phase system prompts.
- Phase M/L/O/Q (Marvin constraint params) — the configuration
  knobs that Slartibartfast sets for MARVIN_RECIPE.
- Phase N (Marvin sequencing) + phase P (idempotent postActions) —
  so that a generated Marvin recipe runs end-to-end.

**Empirically verified (M5+M4.3 ai-tests):**
- VOGON_PLAN output with a completely parser-valid plan (history: at the
  time of the M5 verification still as a recipe incl. inline
  strategyPlanYaml, 4-6 phases; today plan YAML, see §5)
- MARVIN_RECIPE output with engine: marvin, params (automatically
  defaultExecutionMode + disallowedTaskKinds + allowedExpandDocumentRefPaths
  matching manuals), structured promptPrefix
- Recovery loop takes effect live (VALIDATING #1 → PROPOSING #2 → VALIDATING #2)
- 0 hallucinations in the tested runs against the essay-slart kit
