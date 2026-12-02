# Vancetope — Recipe Routing

> How a spawn call arrives at a concrete **recipe**. The standard trio **eddie / arthur / ford** carries the default path without LLM dispatch; all other engines are loaded via their recipes only on **explicit request**. Without an explicit `recipe=` the `RecipeSelectorService` decides: a **curated trigger keyword hit** routes deterministically (no LLM), otherwise a **semantic LLM call over the full inventory**. A blind recipe **name** match on free goal text deliberately does **not** exist (it cannot separate intent from content — "a mindmap *about* Python" is no Python task).
>
> See also: [recipes](recipes.md) | [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [eddie-engine](eddie-engine.md) | [process-delegate](process-delegate.md)

---

## 1. Motivation

In the first iteration `process_spawn` could be called without `recipe` and without `engine` — the LLM-driven `RecipeSelectorService` then guessed a recipe, and if none fit, `SlartibartfastFallback` synchronously generated a new recipe. This produced two problems:

- **Mis-routing**: the selector chose special engines (marvin/vogon) where eddie/arthur/ford would have been right — or conversely did not choose them where they were needed.
- **Latency and cost**: every "empty" spawn cost an LLM call (selector), on NONE even a complete Slart run (60–180 s).

The new rule: **the default is deterministic.** All non-standard engines are chosen only if the user (or a skill) *explicitly requests* them — via a trigger in the text (engine/recipe name or a configured category phrase). The selector thereby becomes an escalation gate instead of the default dispatcher.

---

## 2. Three standard recipes — the default path

| Recipe | Engine | Role |
|---|---|---|
| `eddie` | eddie | User frontend (hub project chat). Talks to project Arthurs via `DELEGATE_PROJECT` / `STEER_PROJECT` |
| `arthur` | arthur | Project frontend (session chat in the user project). Orchestrates workers via `process_spawn` |
| `ford` | ford | Worker. Tool loop, validation, RAG, no sub-spawn |

**Default traffic flow (without trigger):**

```
user ─► eddie (hub chat)
          ├─► arthur  (via DELEGATE_PROJECT into a user project)
          └─► ford     (directly spawned, cross-project)

arthur ─► ford       (via process_spawn, default recipe `default` or `ford`)
```

Other engines (marvin, vogon, slartibartfast, hactar, zaphod, jeltz, …) are **not** part of this default path. They exist as recipes and engines and are activated only via triggers or explicit recipe selection.

---

## 3. Entry points and default resolution

Three places resolve recipes — all go through `RecipeResolver.applyDefaulting(...)`:

| Entry point | Default behavior |
|---|---|
| `SessionChatBootstrapper` (session chat at login) | Hub project → recipe `eddie`; otherwise → recipe `arthur`. Override via setting `session.defaultChatEngine` possible (emergency exit, no magic path) |
| `ProcessCreateHandler` (WS message `PROCESS_CREATE`) | Like ProcessCreateTool — explicit recipe / explicit engine / defaulting to recipe `default` |
| `ProcessCreateTool` (LLM tool, primary spawn path) | Explicit `recipe=` / explicit `engine=` / selector-routed (see §4) |

**`RecipeResolver.applyDefaulting`** (see `recipes.md` §9):

```
applyDefaulting(recipeName, engineName, ...) →
  recipeName != null         → apply(recipeName)
  recipeName == null,
  engineName == X            → if recipe X exists → apply(X)
                                else                → empty (engine-direct fallback)
  both null                  → apply("default")     // → bundled recipe `default` → engine ford
```

The default recipe name (`default`) is deliberately engine-agnostic — today it points to `ford`, but can be overridden tenant-side without the code knowing.

---

## 4. `RecipeSelectorService` — trigger fast path + semantic LLM routing

The selector is called via the `goal` variable in `process_spawn` — and only if neither `recipe=` nor `engine=` is set (the explicit recipe/`preset` path bypasses it entirely). Two stages.

### 4.1 Stage 1 — trigger keyword fast path (deterministic, no LLM)

Recipes declare curated intent phrases in their YAML (`triggers.keywords`, §5). Substring match, case-insensitive, on the lowercased `goal`. **Exactly one** hit → directly `MATCH(recipe=<name>)`, no LLM. Curated phrases are collision-safe: `run python` / `python script` match a real Python execution, but not "a mindmap about Python".

### 4.2 Stage 2 — semantic LLM routing (full catalog)

Zero or several trigger hits → **one** LightLlm call (recipe `recipe-selector`, `internal: true`) over the **entire** routable inventory (names + descriptions). The LLM reads the goal against the whole catalog and answers in a structured way with `MATCH(recipe)` or `NONE`; the returned name is cross-checked against the candidate list (hallucination → NONE).

The call is deliberately accepted: it runs whenever neither an explicit `preset` (upstream in the engine) nor an unambiguous trigger has already resolved the recipe. Compared with the "magic routing" that proved unreliable in early field tests (§1) it is hardened in three points: (a) **structured output** (`MATCH`/`NONE` + name cross-check) instead of free-text guessing, (b) `preset` and the trigger fast path catch the unambiguous cases before the call, (c) a `NONE` no longer triggers a **synchronous Slart run**, but silently falls back to `default` (§4.3). For a core function such as routing, a LightLlm call is the right price for correctness.

### 4.3 NONE fallback

The `triggerObserved` flag in the `Result` separates the two NONE classes:

- **no trigger fired** → `default` recipe (= ford via bundled `default.yaml`) — the regular worker including `doc_write`.
- **trigger fired, but LLM NONE** → `routing.fallback.recipe` (default `slart-and-run`, §6).

### 4.4 No blind recipe name match

An earlier version had as a first stage a word-boundary match of every recipe **name** in the goal text (longest wins). That has been **removed**: a string matcher cannot separate a routing intent ("do Python work") from content ("a mindmap *about* Python, Java, Scala") — the content word `python` routed to the `python` recipe, whose ford worker then had no `doc_write` and ran into a spawn cascade without ever writing the document. Intent vs. content is a semantic distinction; it belongs to the model (`preset`), to curated trigger phrases (§4.1) or to the semantic LLM stage (§4.2) — never to a name substring.

### 4.5 When the selector runs at all

In the current code path the selector is called only in `ProcessCreateTool`, and even there only if neither `recipe=` nor `engine=` is set. **This condition stays.** That is, the selector hangs explicitly on the "you decide" mode of the spawn tool — it does not intervene by itself in the chat loop of Eddie or Arthur.

If Eddie/Arthur want to route the user text, they have two ways:
- a direct `process_spawn(recipe="...", goal="...")` from the engine prompt (preferable for clear user wishes)
- `process_spawn(goal="...")` without a recipe — the selector then runs with the trigger pre-check

---

## 5. Recipe schema: `triggers.keywords`

Recipes can carry an optional trigger block that is read by the selector's pre-check:

```yaml
description: Deep-thinking task-tree decomposition for ambiguous goals.
engine: marvin
triggers:
  keywords:
    - marvin                    # engine name (redundant, but explicitly OK)
    - "deep think"              # EN category
    - "tiefgehend nachdenken"   # DE category
    - "ausführliche analyse"
```

**Semantics:**

- `triggers.keywords` is a `List<String>`, each entry a match pattern (substring match, case-insensitive — no regex in v1).
- Several recipes can carry the same trigger → the pre-check delivers several candidates to the LLM stage (§4.1 step 3).
- Engine default recipes (`marvin.yaml`, `vogon.yaml`, …) carry their engine names plus 1–2 category phrases (DE/EN).
- Standard recipes `eddie`, `arthur`, `ford`, `default` have **no** `triggers` list — they are called structurally, not via user text.
- Tenant/project recipes can carry their own triggers to introduce their own categories.

**Validation on recipe load:**
- An empty list is allowed (effectively no trigger).
- Whitespace-only entries are silently filtered.
- Duplicates are de-duped (case-insensitive).

---

## 6. Fallback recipe — configurable via setting

`SlartibartfastFallback` as a hardcoded class is dropped. In its place comes a **setting-driven fallback recipe**:

| Setting | Default | Meaning |
|---|---|---|
| `routing.fallback.recipe` | `slart-and-run` | Recipe name that is spawned if the selector recognized a trigger but could not match a concrete recipe. Empty value = no fallback |

**When the fallback fires:** exclusively if the pre-check recognized a trigger (§4.1 step 3) and the LLM stage (§4.1 step 4) returned `NONE`. In the triggerless default path it never fires — there `default` → ford applies.

**Why `slart-and-run` as the default:** the recipe bundles Slart (SCRIPT_JS authoring with evidence binding + audit chain) and Hactar (sandboxed executor) in one spawn — Slart writes a JavaScript to accomplish the task, Hactar executes it. That is more generic than any standard engine and covers arbitrary user goals. Slart-only remains usable via `routing.fallback.recipe = slartibartfast`; Hactar-only (for existing scripts) via `hactar-run`. See `planning/archive/script-architect-executor-split.md` §6.4.

**Cascade:** tenant override beats bundled default (`vance-shared`/`SettingService` as usual). A per-project override is theoretically possible, but not provided for in v1 — the fallback is a tenant policy.

**Empty-string semantics:** `routing.fallback.recipe = ""` deactivates the fallback only for the trigger-observed path. `ProcessCreateTool` then returns a bare `NONE` to the caller on trigger NONE. The no-trigger path is unaffected — it always lands in recipe `default`.

**Both NONE paths side by side:**

| Case | Condition | Behavior |
|---|---|---|
| Default path | no trigger in the goal | spawns recipe `default` (= ford via bundled `default.yaml`) |
| Setting fallback | trigger recognized, LLM gives NONE | spawns `routing.fallback.recipe` (default `slart-and-run`) |
| Setting fallback off | trigger recognized, LLM gives NONE, setting = `""` | bare NONE to the caller; no spawn |
| `fallbackOnNone=false` | tool param overrides both | bare NONE; no spawn, regardless of trigger or not |

**Configuration slot for the future:** as soon as a more flexible authoring recipe than `slart-and-run` is available (e.g. a later `deep-think` variant), the setting value changes. No code change needed.

---

## 7. Updated `ProcessCreateTool` mode matrix

| Call | Routing |
|---|---|
| `process_spawn(recipe="X", goal="…")` | RecipeResolver → apply X |
| `process_spawn(engine="ford", goal="…")` | RecipeResolver → engine-direct (with recipe `ford` if present) |
| `process_spawn(goal="write me something nice")` | Selector → no trigger → semantic LLM stage over the full inventory → `MATCH` or `NONE(triggerObserved=false)` → the tool spawns recipe `default` → ford |
| `process_spawn(goal="use Marvin to …")` | Selector → no trigger fast path → semantic LLM stage (sees marvin's description) → usually `MATCH marvin`. A mere content word "marvin" **no longer** routes blindly |
| `process_spawn(goal="make a mindmap about Python, Java, Scala")` | no trigger (`python` is content, no execution phrase) → semantic LLM stage → authoring recipe/`NONE`→`default`; **never** `python` |
| `process_spawn(goal="I need in-depth analysis")` | Selector → trigger keyword `tiefgehend nachdenken`: exactly 1 hit → deterministic `MATCH`; several → semantic LLM stage → `MATCH` (or NONE-after-trigger → setting fallback) |
| `process_spawn(goal="…")`, the selector delivers NONE AFTER a trigger match | The tool consults `routing.fallback.recipe` (default `slart-and-run`); with an empty setting → NONE back to the caller |
| `process_spawn(recipe="X", engine="Y", …)` | Conflict → `recipe` wins, `engine` is logged with a warning |

`fallbackOnNone` (tool param) is the hard emergency exit: with `false` it suppresses **both** fallback paths (default recipe as well as setting fallback) — the caller sees only the bare NONE result and decides itself. Default `true`. The former `asyncFallback` param has been dropped, because the setting fallback is synchronous and fast (no more Slart generation).

---

## 8. What changes in the existing code

| Component | Change |
|---|---|
| `recipes.md`, recipe schema | `triggers.keywords` documented as an optional top-level field |
| `vance-api` recipe DTO + `vance-brain` `RecipeLoader`/`ResolvedRecipe` | Take on the trigger field (List<String>, case-insensitively de-duped) |
| `RecipeSelectorService.select(...)` | Pre-check before the LLM call; cap logic as today, but only over matched candidates |
| `SlartibartfastFallback.java` | deleted. Replaced by a generic method in `ProcessCreateTool` / a `RecipeFallbackInvoker` that reads the setting and spawns the configured recipe |
| `SettingsRegistry` / `application.yaml` | New key `routing.fallback.recipe` with default `slart-and-run` registered |
| `vance-defaults/recipes/marvin.yaml`, `vogon.yaml`, `hactar.yaml`, `slartibartfast.yaml`, `zaphod.yaml` | each `triggers.keywords: […]` with engine name + 1–2 category phrases (DE/EN) |
| `vance-defaults/recipes/arthur.yaml`, `eddie.yaml`, `ford.yaml`, `default.yaml` | unchanged (no triggers — called structurally) |
| `ProcessCreateTool` schema docs (`description`/`paramsSchema`) | Plain text on the new routing: trigger-based, no magic fallback without a trigger |
| Kits `vance-author`, `school-essay` | Review recipes whether trigger keywords have to be added (use-case-specific) |
| `qa/kits/school-essay-script-kit`, `school-essay-script-loop-kit`, `qa/essay`, `qa/essay-slart`, `qa/school-essay-slart` | Adjust fixtures to the new trigger mechanics, if they build on the Slart fallback |
| `qa/ai-test` classes that use `SlartibartfastFallback` directly | Migrate to an explicit recipe spawn or to the `routing.fallback.recipe` path |

---

## 9. Migration: what breaks, what does not

**Existing tests / QA fixtures that built on the selector + Slart fallback:**

- A `process_spawn(goal="…")` without a trigger used to land in the LLM selector and (on NONE) at Slart. With the new logic the same call lands directly in the `default` recipe (= ford). Tests that expect a Slart spawn have to either set a trigger or explicitly send `recipe="slartibartfast"`.
- Tests that mock explicitly against `SlartibartfastFallback` have to be switched to the new setting-driven fallback.
- `essay-slart`, `school-essay-slart` QA fixtures: switch explicitly to `recipe="slartibartfast"` (test Slart-specific behavior specifically), not via fallback.

**What does not break:**

- `process_spawn(recipe="X", …)` and `process_spawn(engine="X", …)` — both paths are unchanged.
- `SessionChatBootstrapper` — behavior is unchanged (hub→eddie / otherwise→arthur).
- `RecipeResolver`, `RecipeLoader`, `AppliedRecipe`, `applyDefaulting` — interfaces stay the same.

---

## 10. Open points

- **Trigger language cascade**: currently DE/EN default phrases are in the bundled recipes. If further languages come, a trigger catalog of its own (analogous to `engines.yaml`) makes more sense than per-recipe duplication. V1: phrases directly in the recipe YAML.
- **Trigger on tool result / sibling event**: today only the selector scans the `goal` string from the `process_spawn` call. No scan on tool results or sibling events. Engine-to-engine routing stays explicit (`process_spawn(recipe=…)`).
- **Skill layer over triggers**: skills (see `skills.md`) can later register their own trigger phrases as a convenience layer — the mechanism for that is not v1, because the selector's trigger pre-check already does the same today.
- **Recipe visibility for selector vs. trigger**: recipes with the tag `engine-default` are today filtered out of the selector inventory list (see `RecipeSelectorService.INTERNAL_TAG`). With the new trigger logic these recipes must remain selectable via triggers — their own `triggers.keywords` are taken into account, the filter acts only on the LLM inventory list.
