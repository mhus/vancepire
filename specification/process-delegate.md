# Vancetope — `process_create_delegate`

> A tool that starts a new think process **without the caller having to know the recipe name**. Instead the caller describes the task in natural language; a bundled selector recipe picks the matching entry from the project recipe inventory and delegates to the existing `process_spawn` spawn path. If nothing fits: `decision: NONE` — the caller decides on the fallback (typically: spawn Slartibartfast for a freshly generated strategy, or ask the user for clarification).
>
> The tool is **the answer to the engine/recipe selection problem**: every caller LLM layer (Arthur, Marvin's PLAN, Slart's PROPOSING) today has implicitly selected recipes, often with pattern-bleed effects ("Slart invents an Adams essay pipeline for a notes task"). With `process_create_delegate` the selection is centralized into an explicit, documented layer.
>
> See also: [recipes](recipes.md) | [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [slartibartfast-engine](slartibartfast-engine.md)

---

## 1. Distinction — which tool when?

Vancetope has two complementary spawn tools for LLM callers:

| Tool | The caller knows | Main schema param | Use case |
|---|---|---|---|
| `process_spawn` | Recipe name | `recipe: <name>` | "Spawn `essay-pipeline` for me" — the recipe choice is made, here is the spec. |
| `process_create_delegate` | Task | `task: <description>` | "Write me a short essay about X" — the system should find a suitable recipe. |

Both exist in parallel — no replacement. The LLM chooses based on what it has. If both are available (recipe name AND description), the explicit form (`process_spawn`) wins — the caller intent is clear.

A direct **`engine: <name>` spawn** via `process_spawn` stays unchanged for advanced cases. `process_create_delegate` works only with recipe resolution.

---

## 2. Architecture

```
Caller (Arthur, Marvin's PLAN LLM, manual CLI call, …)
  │
  ├── process_create_delegate({ name, task, … })
  │
  ▼
ProcessCreateDelegateTool                       [vance-brain.tools.process]
  │
  ├── RecipeSelectorService.select(callerProcess, task)
  │   │
  │   ├── EngineCatalog.renderForPrompt()       [bundled engines.yaml]
  │   ├── RecipeLoader.listAll(tenant, project) [project + tenant + bundled]
  │   ├── single LLM call (callerProcess's model preferences)
  │   └── parse → { decision: MATCH|NONE, recipe, rationale }
  │
  ▼
  ├── decision == NONE → return decision (no spawn)
  │
  └── decision == MATCH → ProcessCreateTool.invoke({ recipe: <picked>, … })
                            │
                            ▼
                          regular spawn path with cascade resolution,
                          profile inheritance, engine start, optional
                          initial steer.
```

Three properties that matter:

1. **Synchronous LLM call, no sub-process spawn** for the selection. One round trip per `delegate` call.
2. **Existing `ProcessCreateTool` as the spawn backend** — no duplicated spawn logic. After a successful selection nothing differs from the direct `process_spawn` call.
3. **`NONE` is first-class**, not an error. The caller gets the decision object back and decides on the fallback.

---

## 3. Tool contract

### 3.1 Schema

```json
{
  "name":         "<stable process name, unique per session>",
  "task":         "<natural-language task description>",
  "title":       "<optional human-readable title>",
  "steerContent":"<optional initial USER_CHAT_INPUT>",
  "params":      { … }
}
```

`name` and `task` are mandatory. `title`, `steerContent`, `params` are passed on 1:1 to the downstream `process_spawn` call (with the same semantics).

### 3.2 Output

```json
{
  "decision":  "MATCH" | "NONE",
  "recipe":    "<recipe-name>" | null,
  "engine":    "<engine-name>" | null,
  "rationale": "<why this recipe or why NONE — 1-2 sentences>",
  "process":   { … }   // only for decision=MATCH; the output of ProcessCreateTool
}
```

On `NONE` `process` is not set — no spawn took place. The caller LLM can decide from the `rationale` whether to call again with a more precise `task` description, spawn Slartibartfast or ask the user for clarification.

---

## 4. Selector internals

### 4.1 Engine catalog

`vance-defaults/catalog/engines.yaml` is the curated description of all engines. Per engine: `purpose`, `when_to_use`, `not_for`. Loaded statically at boot time by `EngineCatalog`, embedded in the selector prompt as a markdown list.

```yaml
engines:
  vogon:
    purpose: "Deterministic linear / branching pipeline runner …"
    when_to_use: "Workflow shape is known in advance. …"
    not_for: "Tasks where the shape of the plan only emerges …"
```

A new engine? Append an entry. No code change. The catalog is the source for the selector's "which engine solves what" heuristic.

### 4.2 Recipe inventory

`RecipeLoader.listAll(tenantId, projectId)` aggregates over the cascade (project → tenant → bundled defaults). Only user-pickable recipes land in the inventory:

- `_slart/*` excluded (Slart's own outputs are no human-curated workflows)
- `_*` (leading underscore) excluded (system-internal)
- Limit `RECIPE_LIST_LIMIT = 50` as a cap for prompt size

Per recipe `name`, `engine` and `description` are handed to the selector prompt. **The quality of the recipe description is a precondition for good selector performance** — thinly described default recipes tend to be matched wrongly or ignored.

### 4.3 Selector prompt

System prompt (static):
- Output schema with `decision: MATCH|NONE`, `recipe`, `rationale`
- Decision rules: MATCH only with verbatim recipe names; NONE if unclear or no fit
- Selection guidance: match on intent, not surface words; "NONE" is a respectable answer

User prompt (per call):
- Engine catalog (rendered)
- Recipe inventory (list with name/engine/description)
- Task description
- "Pick the matching recipe (or NONE) and emit a single JSON object now."

### 4.4 Existence check as defense in depth

Even if the selector prompt explicitly says "no inventing names": after parsing, `RecipeSelectorService` checks whether the returned `recipe` name stands verbatim in the inventory. If not → `NONE` with the diagnosis `"unknown recipe '<x>' — not in inventory"`. Symmetric to the existing `marvin-recipe-allowed-recipes-exist` validator in [Slart's VALIDATING phase](slartibartfast-engine.md).

### 4.5 LLM configuration

The selector calls the LLM with the **model preferences of the caller process** — via `ChatBehaviorBuilder.fromProcess(callingProcess, settings, resolver)`. The selector thereby inherits the same provider/model choice as the caller; no configuration of its own needed.

In tests `buildChat()` (package-protected) is overridden to bypass the credential cascade.

---

## 5. Decision flow for the caller LLM

```
Does the caller have a concrete recipe name?
├── Yes → process_spawn(recipe=<name>, …)
└── No → process_create_delegate(task=<description>, …)
            │
            ▼
       decision == ?
            ├── MATCH → spawned, return { process: …, … }
            └── NONE → fallbackOnNone? (default: true)
                        ├── true  → SlartibartfastFallback:
                        │             1. spawn Slart with task
                        │             2. wait for DONE (≤4 min)
                        │             3. spawn generated recipe
                        │             return { decision: NONE, fallback: { … }, process: … }
                        └── false → return { decision: NONE, rationale: … }
                                     The caller decides manually:
                                       - more precise `task` description
                                       - ask the user for clarification
                                       - spawn Slart itself
```

The caller LLM chooses between `process_spawn` and `process_create_delegate` based on the tool descriptions. Decision cue: does it have a recipe name or a task description?

### 5.1 Fallback behavior

`fallbackOnNone: true` (default) makes the tool the **full "give-me-a-running-process" routing layer**:

- Existing recipe → 1 LLM call, ~5 s latency
- Slart fallback (sync) → 1 LLM call + Slart pipeline, ~60-180 s latency
- Slart fails → return NONE with Slart failure info, no spawn

`fallbackOnNone: false` gives the caller full control — suitable for callers that want to ask back on ambiguity instead of blindly continuing.

`SlartibartfastFallback` sets a hard wallclock cutoff (`WAIT_TIMEOUT = 4min`) — if Slart is stuck, nothing is spawned.

### 5.2 Sync vs. async fallback

`asyncFallback: true` (default `false`): the tool spawns Slart and returns immediately with `outcome: PENDING` + `slartProcessId`. Slart runs in the background under the caller process (parentProcessId=caller). When Slart reaches CLOSED, the `ParentNotificationListener` fires a process event into the caller's pending queue. The caller observes that and can manually call `process_spawn` with the `_slart/<runId>/<name>` recipe path.

**Auto-spawn of the generated recipe is dropped in async mode** — the tool call is unblocked, the lifecycle of the spawned recipe lies with the caller. Suitable for caller LLMs that cannot block for 60-180 s (e.g. foot CLI user sessions).

| Mode | Tool wait time | Auto-spawn | Caller task |
|---|---|---|---|
| sync (default) | until Slart DONE | yes | nothing — the recipe is spawned |
| async | immediately | no | observe the Slart event, spawn the recipe |

---

## 6. Failure modes & fallbacks

| Failure mode | Selector behavior |
|---|---|
| Empty `task` description | `NONE` with `rationale: "empty task description"` (no LLM call) |
| Project has no recipes | `NONE` with `rationale: "no recipes available …"` (no LLM call) |
| LLM call throws an exception | `NONE` with `rationale: "LLM call failed: <e.getMessage()>"` |
| LLM answers empty / without JSON | `NONE` with `rationale: "LLM reply has no JSON object"` |
| LLM answers with malformed JSON | `NONE` with `rationale: "JSON parse error: …"` |
| LLM decision == `MATCH` but `recipe` hallucinated | `NONE` with `rationale: "unknown recipe '<x>' — not in inventory"` |
| LLM decision == `NONE` | propagated with the LLM rationale |

Pattern: the selector shifts every edge case to `NONE` — it never throws, it never spawns anything wrong. The caller layer has a consistent failure pattern.

---

## 7. What the tool does **not** do

- **No asynchronous disposition**. The Slart fallback waits synchronously — the caller LLM is blocked during the Slart pipeline. For long recipes an async variant (the tool returns immediately, Slart runs in the background, the caller polls) would be an iteration of its own.
- **No recipe generation in the selector itself**. If nothing existing fits, Slart takes over — the selector is single-purpose.
- **No multi-recipe match**. The selector picks at most one recipe. For "do A then B" the caller has to split this into two delegate calls OR find a recipe that encapsulates both steps.
- **No branching into several phases**. A linear pipeline through one engine — if phases are needed, that is a Vogon/Marvin recipe that phases itself.

---

## 8. Implementation — location

| Component | File |
|---|---|
| Engine catalog (resource) | `vance-brain/src/main/resources/vance-defaults/catalog/engines.yaml` |
| Catalog loader | `vance-brain/.../delegate/EngineCatalog.java` |
| Selector service | `vance-brain/.../delegate/RecipeSelectorService.java` |
| Slart fallback | `vance-brain/.../delegate/SlartibartfastFallback.java` |
| Tool | `vance-brain/.../tools/process/ProcessCreateDelegateTool.java` |
| Unit tests | `vance-brain/src/test/java/de/mhus/vance/brain/delegate/{EngineCatalog,RecipeSelectorService}Test.java` |

The tool is automatically registered in `BuiltInToolSource` via Spring `@Component` scan.

---

## 9. What next (open iterations)

| Item | Description | State |
|---|---|---|
| **E2E test** | Probe tests against UC2/UC3 — shows empirically whether delegate closes the hallucination gap | ✅ done |
| **Recipe description audit** | Bundled default recipes often have thin descriptions; for better matching: go through once and fill in | ✅ done (engine-default tag, web-research polish) |
| **NONE → Slart auto fallback** | Caller-side convenience — when `delegate` returns NONE, automatically spawn Slart, then spawn the generated recipe | ✅ done (`fallbackOnNone` default true) |
| **Caller migration (Arthur)** | DELEGATE action: `preset` is now optional, without preset the engine routes through `process_create_delegate`. Tool ALLOWED_TOOLS extended by delegate. Prompt docs in arthur-prompt.md/arthur-prompt-small.md updated with both modes and examples | ✅ done |
| **Caller migration (Marvin's PLAN)** | WORKER children may now arrive with or without `taskSpec.recipe`. Without recipe `runWorker` calls the `RecipeSelectorService` with `node.goal` as the task description and uses the returned recipe for the spawn. The validator accepts recipe-less WORKERs (with a non-blank goal). The PLAN system prompt explains both modes. EXPAND_FROM_DOC childTemplate.recipe stays mandatory (iteration of its own). | ✅ done (top-level WORKER) |
| **Marvin EXPAND childTemplate migration** | `childTemplate.recipe` is now optional. If omitted: every materialized child lands recipe-less in Marvin's pre-order DFS, and runWorker's `pickRecipeViaSelector` routes it on spawn. Cost: 1 selector LLM call per item — the PLAN prompt recommends explicit binding for very large batches | ✅ done |
| **Selector memoization for EXPAND batches** | `runExpandFromDoc` calls the selector ONCE on the childTemplate goal template before `DocumentExpander` materializes. The picked recipe is burned into the childTemplate — all N children spawn with the same recipe without further selector calls. On NONE: graceful fallback to the per-child selector. Cost reduction: N calls → 1 call per EXPAND batch. | ✅ done |
| **Async variant of the fallback** | `asyncFallback: true` param on the tool: spawns Slart and returns immediately with `outcome: PENDING` + `slartProcessId`. The caller observes Slart's terminal event via parent notification (Slart is spawned with `parentProcessId=caller`). Auto-spawn of the generated recipe is dropped in async mode — the caller is responsible. | ✅ done |
| **Catalog refresh** | `POST /brain/{tenant}/admin/catalog/engines/reload` triggers a re-read of the bundled `vance-defaults/catalog/engines.yaml` without a JVM restart. Idempotent + thread-safe (synchronized + atomic list replace). On a parse error the old entry list stays active. Tenant-scoped by convention (any tenant admin can trigger); the refresh effect is global since the catalog is a singleton. | ✅ done |
| **Tenant override for the catalog** | ~~Cascade pattern (project / tenant / bundled) for engines.yaml analogous to recipes.~~ Deliberately rejected: engines are code-bound and fixed (6 today, at most 3-5 more planned) — a new engine is always a hard software redeploy. Recipes, by contrast, number 10-100+, are dynamic, kit-installable — there a cascade pays off. Tenant-specific engine descriptions would have low ROI; per-tenant engine deactivation would be better via settings/tool allow lists. The existing admin reload endpoint covers the central update case. | not planned (architecturally unfitting) |
| **Multi-match with score** | ~~The selector returns top-N recipe suggestions with confidence scores instead of single-match-or-NONE.~~ Deliberately rejected: no concrete use cases that single-match-or-NONE does not already cover. A UI picker (show the user 3 options) is a chat UI feature, not intrinsic to the tool. The council pattern is solved via explicit `council-*` recipes. The fallback chain is taken over by the Slart fallback. If a concrete use case appears: follow up specifically. | not planned (solution looking for a problem) |
