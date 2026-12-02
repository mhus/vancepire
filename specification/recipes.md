# Vancetope — Recipes

> A **recipe** is a named, reusable blueprint for a worker process: engine + default params + prompt prefix + tool adjustments. At spawn (e.g. by Arthur via `process_spawn`) the recipe is resolved into a concrete `ThinkProcessDocument`. The engine ↔ recipe separation is the clean two-layer architecture with which Vancetope scales without engine sprawl.
>
> **Persistence:** recipes live as YAML documents under `recipes/<name>.yaml` in the document layer. The cascade lookup `project → _tenant → classpath:vance-defaults/recipes/` runs via `DocumentService.lookupCascade` — the same mechanics as documents/prompts. There is no separate Mongo collection for recipes any more.
>
> See also: [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [settings-system](settings-system.md) | [server-tools](server-tools.md) | [inline-and-embedded-content](inline-and-embedded-content.md) (rich-content output via the `doc_link` tool + `vance:` URIs, belongs by default in every engine `promptPrefix`)

---

## 1. Terms and distinctions

| Term | What it is | Cardinality | Location |
|---|---|---|---|
| **Engine** | Algorithm with a lifecycle (start/resume/steer/stop), tool loop, streaming. Stateless with respect to instances. Java code. | few (3-5) | `vance-brain/.../<name>/` |
| **Recipe** | Recipe: which engine, which defaults, which prompt prefix, which tools on/off. Configuration. | many (10-100) | YAML document under `recipes/<name>.yaml` (cascade) |
| **Process** | Running instance, born from exactly one recipe (or none — a direct `engine` spawn is still allowed). Persisted as `ThinkProcessDocument`. | n per session | Mongo |

**Engines** are rare and structural. A new engine type is a big feature: different lifecycle (reactive vs. batch), different inbox processing, possibly different persistence. Today we have `arthur` and `ford`; `deep-think` is planned.

**Recipes** are many and feature-driven. A new recipe is a configuration change: "spawn `analyze` with ford, validation on, Sonnet model, prompt prefix for analysis workers". No code change.

---

## 2. Recipe schema (YAML)

A recipe is a YAML file with the following top-level fields. The `name` comes from the file name (`recipes/<name>.yaml`), not from a field:

| Field | Type | Required | Meaning |
|---|---|---|---|
| `description` | `String` | yes | One line on what the recipe does — rendered in `recipe_list` and in the Arthur prompt |
| `engine` | `String` | yes | Engine name (`ford`, `arthur`, `marvin`, …) |
| `params` | `Map<String, Object>` | no | Default `engineParams`. Merged with caller params (see §4). Common keys: `model`, `validation`, `maxIterations`, `modelSize`, `rag.autoInject`, `rag.minScore`, `rag.topK` (see [rag.md §5](rag.md) — RAG auto-inject is active in Arthur today). LLM sampling knobs see §5c |
| `promptPrefix` | `String` (Pebble template) | no | System prompt content for the engine — single source of truth for the engine persona. Is sent **as a Pebble template** through the renderer, with access to `tier`, `model`, `provider`, `mode`, `profile`, `recipe`, `engine`, `params` (see §5 for the render context and §5b for the syntax subset) |
| `promptMode` | `APPEND \| OVERWRITE` | default `APPEND` | How `promptPrefix` is combined with the engine default fallback (see §5) |
| `dataRelayCorrection` | `String` | no | Override for the "data-relay-gap" validator correction (see §5a) |
| `allowedToolsAdd` | `List<String>` | no | Tools added to the engine default. Entries with the `@` prefix are resolved as label selectors — via [server-tools](server-tools.md) **and** via the client-tool registration of the session (see §6.2) |
| `allowedToolsRemove` | `List<String>` | no | Tools removed from the engine default (same `@` selector syntax) |
| `allowedToolsKeep` | `List<String>` | no | **Pure ranking, no visibility.** These tools stay in the manifest when the tool-surface budget has to cut ("important"). Entries may be names, `@` label selectors or prefix patterns (`doc_*`). Without `maxTools` at the endpoint it has no effect — see [server-tools §14](server-tools.md) |
| `allowedToolsDropFirst` | `List<String>` | no | Counterpart: these tools are moved to deferred first ("less important"). Same entry syntax; `allowedToolsKeep` wins on overlap |
| `defaultActiveSkills` | `List<String>` | no | Skills that are sticky-active from spawn (`fromRecipe=true`). See §6c |
| `allowedSkills` | `List<String>` | no | Whitelist: only these skills may ever become active (trigger / default / `/skill`). Missing ⇒ no restriction. Empty list ⇒ lockdown. See §6c |
| `relevantSkills` | `List<String>` | no | Which skills make sense for the recipe: names, `@label`, `!` exclusions. Unselected ones are `hidden` (not shown, no trigger, not in "Available skills"), but can still be activated deliberately. Missing ⇒ everything relevant. See §6c |
| `locked` | `boolean` | default `false` | If `true`: caller overrides are ignored (the recipe is binding) |
| `listed` | `boolean` | default `false` | Opt-in for the user-facing recipe picker (web UI session-start modal). The server additionally hard-filters out `internal: true`. Foot still lists all recipes — the flag only concerns discovery clients (see §6e) |
| `projectKind` | `String` | default `normal` | Picker filter by project kind: `normal` (default) ⇒ selectable only in regular projects, `system` ⇒ only in SYSTEM hub projects (`_user_*`, `_tenant`), `any` ⇒ everywhere. Reason: the hub chat is always Eddie (`SessionChatBootstrapper` ignores recipe overrides there), regular projects run on Arthur/workers — a recipe in the wrong picker is a clickable lie. Unknown values fail the recipe load (no silent fallback). Only a display filter: explicit names via `--recipe`/`session-bootstrap`/spawn tools stay free (see §6e) |
| `web` | `boolean` | default `false` | Approval for **web callers**: only with `web: true` may the generic light-LLM route `POST /brain/{tenant}/light-llm/{project}` execute this recipe. A second gate **on top of** `internal` (which the `LightLlmService` demands anyway), not its alternative. Deliberately on the recipe and not on the caller: a custom app **is** a web client, every web client reaches the same route with the same session — a per-app permission would be a fiction that looks like a boundary. Purpose-bound routes (`/follow-up`) keep their own contract and do not need the flag. See [light-llm-service.md](light-llm-service.md) |
| `tenants` | `List<String>` | no | For which tenants this recipe applies. Missing or empty ⇒ **all** — every recipe written without this field thus stays valid. Needed because a bundled recipe sits on the classpath and the classpath layer of the lookup cascade is tenant-agnostic: whatever an addon ships is found by **every** tenant — the wrong reach for a recipe that starts an agent with its own credentials. **Enforced in `RecipeLoader.load`, not at a display point** (see §2a) |
| `title` | `String` | no | Display name for recipe picker UIs. Falls back to the recipe `name` if not set |
| `category` | `String` | no | Picker grouping key (kebab-case, normalized to trim + lowercase on parse). Pure display metadata for the user-facing recipe picker — spawn, engine and tool logic never read the field. Group order and localized labels come from [`_vance/config/recipe_categories.yaml`](#6e-user-facing-recipe-picker) (§6e). If the field is missing, the recipe lands in the last "More" group of the picker |
| `surface` | `String` | default `standard` | Picker filter by surface level: `standard` (default) ⇒ visible to all, `expert` ⇒ in the recipe picker (new chat) only for readers who selected the surface `expert` in their profile (`webui.uiLevel`). The server lists both with the field `surface`, the client filters (`visibleForLevel`). Unknown values fail the recipe load. Only a display filter like `projectKind`: explicit names (`--recipe`, `chatRecipe`, spawn tools) stay free |
| `webTheme` | `String` | no | Chat theme name (`[a-z0-9-]+`, validated on load) — the CSS the web UI lays over the chat transcript of the session. Pure UI metadata like `title`/`category`: spawn, engine and tool logic never read the field; an invalid name **fails the recipe load** (the value becomes a path segment of the theme endpoint), a name that cannot be resolved degrades on serve to the rule-free `default` theme. See chat-themes |
| `tags` | `List<String>` | no | Free for discovery (e.g. `[research, code, web]`) |
| `guard` | `List<Map>` | no | **Cross-engine** (Frankie, Arthur, Eddie). List of [Shooty guards](shooty.md): a JS guard script at a **point** — yield point (`continueWith` injects a follow-up into the own queue so that the engine keeps working), turn start (`activateSkill`) or command dispatch (`deny`, fail-closed). Per entry: `script` **or** `scriptBody` (required, exactly one), `params` (optional, → `vance.params.*`), `trigger` (`start`\|`command`\|`stop`\|`terminate`\|`both`, default `stop`), `maxRounds` (stop/terminate only), `allowTools`. Without the block = no-op. Full semantics in [shooty.md](shooty.md) |

> **Trap: `params` swallows misplaced top-level fields.** `params`
> is an open map — unknown keys end up as `engineParams` on the
> process. A field indented one level too deep is therefore accepted
> without complaint and never takes effect. This really happened:
> `coding.yaml` and `trillian-worker-void.yaml` carried their entire
> `promptPrefix` under `params` and ran without a line of it — the
> symptom looked like a model ignoring instructions rather than like
> instructions that never arrived. `RecipeLoader` has warned on load
> since then, and `BundledRecipeStructureTest` checks all bundled recipes for
> this shape.

There is **no Mongo collection** for recipes. Persistence, versioning and audit come from the document layer (soft delete, `createdBy`, storage backend for inline vs. blob, etc.).

---

## 2a. `tenants:` — a load barrier, not a display filter

The field answers a question that could not be asked before: **who does a shipped recipe belong to?** An addon that bundles a recipe puts it on the classpath — and the classpath layer of the cascade (§3) is tenant-agnostic. So every tenant finds it. For most recipes that is right; for one that starts an agent with its own credentials it is the wrong reach.

**The check happens in `RecipeLoader.load`.** That is the one place every use goes through — `RecipeResolver`, all four spawn paths, the `LightLlmService`. A recipe rejected there is **not reachable**, not merely invisible.

The distinction is the whole point: if the check sat in a list route, "is not displayed" would mean something different from "cannot be used", and a `process_create(recipe: "…")` from a foreign tenant would bypass it. `listAll` filters too — a listed name that answers "does not exist" on load would be a trap.

Three determinations belong to it:

- **Missing or empty means "all".** Any other choice would have disabled every existing recipe.
- **Rejection is reported as "not found"**, not as a separate error. An "exists, but not for you" would be an oracle about the recipes of foreign tenants.
- **The cascade does not search further.** If it hits a recipe that does not apply here, the result is empty — the selector says "this does not apply here", not "take another one". A tenant with its own recipe of the same name gets its own first anyway, because the cascade starts at it.

**What the field does not do.** It limits reach, not effect. The recipe document sits on the brain's classpath; whoever looks there sees it. And what an agent started with it can *do* depends on its settings and the permissions of its account — not on the recipe name.

---

## 3. Cascade — how a recipe name is resolved

On `process_spawn(recipe="analyze")` the resolver runs through `RecipeLoader`, which in turn uses `DocumentService.lookupCascade`:

```
load(tenantId, projectId, name) → Optional<ResolvedRecipe> :=
  documentService.lookupCascade(tenantId, projectId,
                                "recipes/" + name + ".yaml")
    1. Project:  <project>/recipes/<name>.yaml         → source = PROJECT
    2. _tenant:   _vance/recipes/<name>.yaml            → source = VANCE
    3. Resource: classpath:vance-defaults/recipes/<name>.yaml → source = RESOURCE
    4. → empty
```

**First hit wins** — innermost wins. Project override beats `_tenant` override beats resource default. No field merge between levels: whoever overrides rewrites all fields, otherwise it becomes unclear which values are currently active.

**Resource recipes are the source of truth for standard functionality.** They live under `vance-brain/src/main/resources/vance-defaults/recipes/<name>.yaml` and survive Mongo data loss. `_tenant` and project recipes exist only if they were actively configured.

**Hot reload:**
- Resource recipes need a brain restart (classic classpath read).
- `_tenant` and project recipes are read fresh on every lookup — this is the identical cascade mechanics as for documents.

**Listing** (`recipe_list` and the embedded catalog in the Arthur/Marvin prompt) runs via `DocumentService.listByPrefixCascade(tenantId, projectId, "recipes/")` and merges inner over outer by path.

---

**Kind and management.** Recipe documents carry the kind `vance-recipe` — the folder is the marker
(server-side `RecipeDocKindHandler`, `detectsPath` on `_vance/recipes/`, including Slart's working trees
`_user/`/`_slart/`). The validation reports exactly what makes a recipe **silently
unusable** — the loader logs WARN and then acts as if the recipe did not exist: missing
`description`/`engine`, unknown engine, `params` without map form, a `promptPrefix` that Pebble
does not compile. The deep validation (profiles, modes, guards) stays with the loader, the one
place that parses recipes for all callers. The folder is managed as the **"Recipes" area** on
the settings page ([settings-panel.md](settings-panel.md) §3): a flat, path-based inventory
(what the loader resolves by name — without the Slart subfolders), creation with a minimal body
(`description` + `engine` are mandatory), editing in a raw-text editor **inline** (deliberately without
a form view: recipe YAMLs are the most complex configuration documents of the system; a form
would either render a fraction or duplicate the loader parser).

## 4. Caller params and override semantics

At spawn the caller (Arthur via tool, Foot via bootstrap, REST client) can pass `params` in addition to `recipe`:

```
process_spawn(
    recipe = "analyze",
    name   = "pom-analyzer",
    goal   = "Analyze pom.xml structure",
    params = { "model": "claude-haiku-4-5" }    // override
)
```

**Merge rules** (recipe unlocked, default):

```
effectiveParams = recipe.params ⊕ caller.params
                  // caller wins per key
```

If `recipe.locked == true`: `caller.params` is ignored and the override is noted with a warning in the log. This is the "binding recipe" variant for tenant compliance cases.

**Audit logging**: every override is logged at INFO level:

```
INFO RecipeResolver: recipe='analyze' override applied
     overridden_keys=[model]
     caller=process:69e8c8d... tenant=acme
```

This makes it possible to trace later which workers ran with recipe defaults and which with overrides.

---

## 5. Prompt composition

**Recipes are the single source of truth for engine prompts.** In source code, engines hold only a one-line fallback prompt for the edge case that no recipe override is present (this does not happen in practice, since the `default`/`arthur`/`ford` recipes are mandatory in `vance-defaults/recipes/`).

### 5.1 Render context

`promptPrefix` is a **Pebble template**. Tier/model/mode/profile variants live **inside** the template body, not in separate fields. The renderer (`PromptTemplateRenderer`) is called at turn start and fills the following variable context:

| Variable | Type | Value |
|---|---|---|
| `tier` | `String` | `"small"` / `"large"` — from `ModelInfo.size` (lowercase) |
| `model` | `String` | Resolved model name, e.g. `"claude-sonnet-4-6"`, `"gemini-2.5-flash"` |
| `provider` | `String` | `"anthropic"`, `"google"`, `"openai"`, … (lowercase) |
| `mode` | `String` | `"NORMAL"`, `"EXPLORING"`, `"PLANNING"`, `"EXECUTING"` (plan mode) |
| `profile` | `String` | `"foot"`, `"web"`, `"default"` |
| `recipe` | `String` | Recipe name |
| `engine` | `String` | Engine name |
| `lang` | `String` | Chat language from the memory cascade (empty until language settings land) |
| `params` | `Map<String, Object>` | Merged recipe params, read access via `{{ params.maxIterations }}` |
| `profileAppend` | `String` | Pre-rendered content of the active `profileBlock.promptPrefixAppend`. The recipe template can insert `{{ profileAppend }}` at any place — e.g. **before** the hard rules instead of at the end. If the variable is **not** referenced AND the append is non-blank, the renderer glues it to the end as a fallback (backwards compat). See `planning/archive/prompt-inlining.md` §3 |

The effective tier value can be forced per recipe call via `params.modelSize` (`SMALL` / `LARGE` / `AUTO`, default `AUTO`) — e.g. to deliberately run the small variant on a large model or to test not-yet-classified models. `AUTO` ⇒ the catalog wins.

### 5.2 Pebble syntax & security boundary

The **full Pebble grammar** is available — `{{ var }}`, `{% if/elseif/else/endif %}` (note: `elseif`, **not** `elif`), `{% for %}`, `{% raw %}…{% endraw %}`, Boolean operators (`and`/`or`/`not`), built-in and the registered custom filters (`slug`, `yamlIndent`) as well as the Jinja2-compat test `{% if model is matching("regex") %}`.

**The security boundary is not a syntax subset, but the deactivation of method/reflection access.** Prompt/recipe/setting-form/wizard/template bodies effectively come from DB documents that anyone with doc-write can create — they are thus untrusted. The renderer therefore pins a **deny-all `MethodAccessValidator`** (`DenyMethodAccessValidator`): from a template **no** method and **no** getter can be called. This closes the classic SSTI→RCE chain (`{{ x.getClass().forName(…) }}`) and makes the context content irrelevant for security — a render that tries to call a method fails closed. Map/list/array access (`{{ m.key }}`, `{{ xs[0] }}`) and filters bypass this check and work normally.

Control structures (`for`/`if`/`include`) are **no** privilege escalation beyond `{{ }}` for an untrusted author (same engine, same locked validator) — they therefore remain allowed. Two deliberate **style** recommendations (not a hard boundary): hand-written recipe prompts should not be iterative (`{% for %}` bloats the prompt), and `{% include %}` re-renders a variable value as a template (footgun with indirectly injected data) — avoid where not needed. Internal recipes (e.g. `zarniwoop-*`, `zaphod-*`, `fook`) use `{% for %}` legitimately to render candidate lists.

> **Residual DoS risk (deliberately open):** `{% for i in range(0, 10000000) %}` remains possible (CPU/heap). Method access is closed, so RCE is too; a render timeout/output cap is a separate, still open hardening point.

### 5.3 Composition

At turn start `SystemPrompts.compose(process, engineDefault, renderer, ctx)` runs:

```
renderedDefault   = renderer.render(engineDefault, ctx)
renderedOverride  = renderer.render(process.promptOverride, ctx)

if renderedOverride is empty:
    finalSystemPrompt = renderedDefault                       // no recipe override
elif promptMode == APPEND:
    finalSystemPrompt = renderedDefault
                      + "\n\n--- recipe extension ---\n\n"
                      + renderedOverride
elif promptMode == OVERWRITE:
    finalSystemPrompt = renderedOverride
```

The profile `promptPrefixAppend` (Pebble template) is glued to `recipe.promptPrefix` with a `\n\n` separator in `RecipeResolver.apply`, before the render stage — i.e. the profile append takes part in the same render run. The profile append is always additive, even in OVERWRITE mode.

**Arthur special case**: after the compose step, Arthur additionally appends the recipe catalog so that the LLM sees the worker recipes to choose from. Marvin does something similar for its planner.

### 5.4 Compile validation

`RecipeLoader` calls `PromptTemplateRenderer.compile(promptPrefix)` and `compile(profileBlock.promptPrefixAppend)` on load. Syntax errors fail as `RecipeParseException` with a clear diagnosis (Pebble line number, token). `ValidatingPhase` (Slartibartfast) does the same compile check for LLM-generated drafts under `RULE_PROMPT_PREFIX_TEMPLATE_VALID`.

Compile validation is **syntax-only** (catch parse errors early). The security boundary (§5.2) is the deny-all `MethodAccessValidator` and takes effect at **render time** — a template that attempts method/reflection access compiles, but fails closed at render.

### 5.5 Storage on the process

At spawn the following are written to the process: `recipeName`, `promptOverride` (unrendered Pebble string), `promptMode`, `dataRelayCorrectionOverride`, `allowedToolsOverride`, `engineParams`. Rendering happens per turn — tier/mode/model can change between turns (model switch, plan-mode transition). Recipe edits do not affect running processes (snapshot semantics).

### 5.6 Stance / proactiveness

The **engine base** (`prompts/<engine>-prompt.md`) supplies the default stance — how the model reacts to requests with missing detail information. Currently:

- **Arthur**: balanced. Mandatory info (what, on what) → ASK_USER. Optional details (path, title, format) → choose sensibly, execute directly, name the chosen defaults in the ANSWER.
- Other engines (Eddie, Ford, Marvin, …): the engine base gives a sensible default for the engine role; recipes override as needed.

**Recipe override via `promptPrefixAppend`**. Every recipe (profile block) can flip the default by appending its own stance section. Convention:

- A markdown subsection (`## Style — …`) that unmistakably describes how the model deals with vagueness: choose defaults more aggressively, ASK_USER more restrictively, or with specific domain rules (citation duty, source validation, …).
- Plain text, no schema variable. Drift tolerance is acceptable — every personality may have its own nuances.

**Examples in the bundled recipes:**

- **eddie.yaml** — frontman stance: for creative open requests ("write a poem") default autonomously, choose topic/title/path yourself, name them in the ANSWER. Ask only if the answer depends on user knowledge. The block is repeated per profile (eddie, foot, web, default), because `promptPrefixAppend` lives per profile and some profiles additionally have client-context sections — a YAML anchor (`*frontman_stance`) deduplicates where possible.
- **arthur.yaml** — no override, the engine default (balanced) suffices for the orchestrator use case.
- **(future)** `analyze`, `web-research` — strict stance: citation duty, no assumptions, ASK_USER on gaps; the recipe author decides per use case.

**Why free-form instead of a schema variable.** A schema enum (`proactiveness: strict|balanced|creative`) would be more consistent, but couples the personality vocabulary to an engine edit as soon as a new nuance is wanted. Free-form `promptPrefixAppend` uses an existing mechanism, shows directly in the recipe what happens, and lets different recipes express different personalities. The drift risk is low — recipes are rare and reviewed together.

**When to move up to a schema mechanism.** If 10+ recipes repeat similar stance texts, or tenant/UI wants to expose a choice between stances, a recipe top-level append slot + named stance constants is worthwhile. Until then: free-form per recipe, YAML anchor for DRY.

---

## 5a. Validator corrections

Engines with validation enabled (`params.validation: true`) inject a corrective `SystemMessage` when a failure pattern is detected. Both triggers are language-agnostic (structural, not regex-based) — see [structured-engine-output](structured-engine-output.md):

- **No tool call** — the LLM reply contains no tool call at all (neither a work tool nor `respond`). Engine default wording, no recipe override (the correction text is tightly coupled to the `respond` tool).
- **Data-relay gap** — tool result large (≥ 500 characters), reply short (≤ 200 characters). Indicates that the LLM did not pass the tool data on. Override via `dataRelayCorrection` (format string with two `%d` placeholders: `toolDataChars`, `replyLen`).

`null`/empty → the engine default (one-line fallback) is used. The bundled recipes `default`, `arthur`, `ford` carry more detailed wordings tailored to the engine context for the data-relay variant.

`formatSafe(...)` protects against wrongly formatted templates: on a format exception the template string is taken literally instead of crashing the turn.

The old regex-based "intent-without-action" heuristic (`INTENT_PATTERNS`) has been replaced by the structured `respond` tool convention plus the no-tool-call validator.

---

## 5c. LLM sampling params

The following `params` keys control the LLM wire parameters per call. They are read by the `EngineChatFactory` from `EngineChatFactory.effectiveParams(process)` — the recipe `engineParams` merged with the runtime overlay `engineParamOverrides` in front (see override semantics below) — and placed on `AiChatOptions`; the respective `AiModelProvider` maps to the wire field of the backend. Providers that do not know a field ignore it silently — so recipes run portably across providers without every mapping gap breaking a spawn.

| Key | Type | Default | Effect |
|---|---|---|---|
| `temperature` | `Double` (0..2) | `0.7` | Sampling temperature. The recipe wins over the caller default (`temperature` has no `null` default — so no caller detection is possible). |
| `maxTokens` | `Integer` | `null` (provider default) | Hard cap on generated tokens. Caller-explicit values win. |
| `topP` | `Double` (0..1) | `null` | Nucleus sampling. |
| `topK` | `Integer` | `null` | Top-K cutoff. |
| `stopSequences` | `List<String>` | `null` | Hard-stop strings. YAML single strings are wrapped into a one-element list. Empty entries are filtered. |
| `seed` | `Long` | `null` | Determinism seed for replay/QA. |
| `frequencyPenalty` | `Double` | `null` | Penalty proportional to frequency. |
| `presencePenalty` | `Double` | `null` | Penalty for every token already seen. |

### Override semantics

- **Nullable fields** (all except `temperature`): the recipe param is written only if the caller has not already set the field. Calling code that builds `AiChatOptions.builder().topP(0.1)…` wins.
- **`temperature`**: has a non-null default (`0.7`), caller-explicit and default are indistinguishable. Here the recipe always wins if `params.temperature` is set. This fits the single-source-of-truth rule for recipes; callers that need to force a fixed value set it on the options instance after the `EngineChatFactory.forProcess(...)` call.
- **Runtime overlay** (`engineParamOverrides`): set live via the `//llm` engine command (reasoning additionally via `//thinking`), wins over the recipe default — precedence **override > recipe > option default**. Merged fresh per turn, no respawn. Sub-callers with `lockSampling` (judges/validators) skip `applySamplingParams` and are unaffected. Details: [engine-commands.md §9](engine-commands.md).

### Type tolerance

YAML parsers deliver numbers as `Integer`, `Long` or `Double` depending on the path. The reader accepts any `Number` subtype and also parses strings (`"0.4"` → `0.4`). Invalid values are dropped with a WARN log line instead of crashing the spawn.

### Provider coverage

| Param | OpenAI | LM Studio | Anthropic | Gemini | Ollama / Ollama Cloud |
|---|---|---|---|---|---|
| `temperature` | ✓ | ✓ | ✓ | ✓ | ✓ |
| `maxTokens` | ✓ | ✓ | ✓ (required, default 4096) | ✓ (as `maxOutputTokens`) | ✓ (as `numPredict`) |
| `topP` | ✓ | ✓ | ✓ | ✓ | ✓ |
| `topK` | ignored | ignored | ✓ | ✓ | ✓ |
| `stopSequences` | ✓ (`stop`) | ✓ (`stop`) | ✓ (`stop_sequences`) | ✓ | ✓ (`stop`) |
| `seed` | ✓ (integer cast) | ✓ (integer cast) | ignored | ✓ (integer cast) | ✓ (integer cast) |
| `frequencyPenalty` | ✓ | ✓ | ignored | ✓ | ignored |
| `presencePenalty` | ✓ | ✓ | ignored | ✓ | ignored |

**"Ignored"** means: the value is silently discarded on the Java side, no API call and no error. Recipe authors can deploy the same YAML block across all providers.

`seed` is `Long` everywhere in the recipe, but is cast to `Integer` for OpenAI/Gemini/Ollama (the native SDKs expect the `int` range). Values > 2^31 silently lose their upper bits — acceptable, because seeds are values for reproduction, not semantic numbers.

### Example — deterministic worker

```yaml
engine: ford
params:
  model: default:fast
  temperature: 0.0
  topP: 0.1
  seed: 1
  stopSequences:
    - "END_OF_REPORT"
  maxTokens: 2048
```

Anthropic ignores `seed`, all other providers give reproducible outputs with these settings.

### Example — creative long-form recipe (OpenAI/Gemini)

```yaml
engine: arthur
params:
  model: default:large
  temperature: 0.9
  topP: 0.95
  frequencyPenalty: 0.3
  presencePenalty: 0.2
```

On Anthropic `frequencyPenalty`/`presencePenalty` are ignored; the recipe runs, only the long-form effect is missing on Claude.

---

## 6. Tool pool adjustment

Engines declare their default tool whitelist via `allowedTools()`. Recipes can adjust it:

```
finalAllowed = (engine.allowedTools ∪ recipe.allowedToolsAdd) ∖ recipe.allowedToolsRemove
```

With an empty engine whitelist (= unrestricted, Ford default) the add has no effect (everything is there anyway), but remove produces a concrete whitelist of "all minus removed". This is the path to e.g. start a Ford worker temporarily without shell tools.

### 6.1 Convention: engine base empty, recipe is the single source of truth

Engines such as Arthur and Eddie declare `allowedTools() = Set.of()` — no hardcoded Java list. Rationale:

- **No double maintenance.** A new tool in the brain is automatically picked up by `dispatcher.resolveAll(ctx)`; the engine does not have to be updated in Java.
- **Single source of truth.** The recipe YAML completely describes what the engine sees and how it classifies it (`allowedToolsAdd / Remove / Defer`, plus label selectors such as `@write`, `@executive`).
- **Classification via labels, not lists.** A recipe says e.g. *"defer @write, @executive, @side-effect; remove @destructive — bulk wipes like doc_purge / kit_apply"*, instead of enumerating 80 tool names individually. New tools are classified correctly right away when they set their labels.

With `base.isEmpty() && filter`, `ContextToolsApi.classify` expands at runtime to the full dispatcher pool and applies the recipe overlays (see the Java doc of the method). Specialty engines (Marvin worker, Vogon strategy, Zaphod) may still keep narrow static lists — for them the narrow scope is a feature, not a maintenance burden.

**Implication for action-internal tools.** Tools such as `project_create`, `project_chat_send`, which engines call only via `invokeInternal` from action handlers, are visible in the LLM catalog (the recipe does not hide them). This is allowed — with auto-activate-on-direct-call the LLM can also call them directly, and the action handler translates the same vocabulary (endpoint restriction see server-tools.md §13: on endpoints with restricted tool-call decoding the prompt prescribes activate-first, because direct calls there can silently fall away). System prompt instructions (Arthur: *"DELEGATE instead of process_spawn"*) steer the model towards the structured path, but are not a constraint.

### 6.2 Label selectors over client tools

An `@<label>` selector resolves against **two** sources:

1. **Server tools** — `ServerToolService.findByLabel` (tenant/project-scoped, see [server-tools.md](server-tools.md)).
2. **Client tools of the session** — the registration of the connected client (`ClientToolRegistry`). Foot pushes its labels onto `ToolSpec.labels`; an MCP pack from `foot-tools/*.json` (global and/or project-local, see [foot-tool-packs.md](foot-tool-packs.md)) carries the `labels:` from the pack file plus automatically `mcp`, `mcp:<pack>` and `side-effect`. The same applies to the desktop app: its packs from `mcp.json` ([desktop-agent-tools](desktop-agent-tools.md) §12) register the same label set — a `@browser` recipe works unchanged on the foot side as well as on the desktop side.

A recipe thus addresses a **capability**, not generated names:

```yaml
allowedToolsAdd:
  - "@browser"        # → chrome__navigate_page, chrome__take_snapshot, … (29 tools)
```

Two properties fall out of the design and are intended:

- **Only per turn, never at spawn.** The spawn path (`applyDefaulting` → `allowedToolsOverride`) has no session scope and thus expands client labels to nothing. Resolution happens on **every turn** in `toolFilterFor`. A `/tools reload` in the foot (different pack set) therefore takes effect immediately, without a name list frozen in the process going stale. If the pack is missing (client disconnected, pack disabled), the label expands to empty like any unresolved selector.
- **`add` extends the dispatch pool.** An `allowedToolsAdd` entry that names a tool **outside** `base` is taken into the pool by `ContextToolsApi.classify` instead of being discarded — otherwise a client tool resolved per turn could never reach the allow set frozen at spawn. Names already in `base` keep the old meaning ("raise to primary"); newly added ones keep their **own** `deferred()` flag. A pack with `defaultDeferred: true` is thus reachable via `tool_list` without putting 29 schemas into every turn. Role gate, profile gate and `allowedToolsRemove` apply unchanged to newly added names too.

---

## 6a. Connection-profile block

Recipes can carry an optional override block per connection profile. The profile block adjusts the recipe for the concrete client class, without having to duplicate the recipe per client.

**The profile value comes from the WebSocket handshake** as an open string (`?profile=…`, see [client-protokoll-erweiterbarkeit](client-protokoll-erweiterbarkeit.md) §2.1a). Profile block keys are open strings too — tenants can introduce their own profiles (e.g. `ci-bot`, `kiosk`) via recipe configuration without the brain having to be changed in code. The canonical values (`foot`, `desktop`, `web`, `mobile`, `daemon`) are documented as string constants in `de.mhus.vance.api.ws.Profiles`.

**Motivation:** `foot` (terminal client) brings filesystem and shell tools and the worker should use them actively; `web` runs in the browser without local tools — `client_*` tools must be removed, otherwise the LLM hallucinates calls that do nothing; `desktop` is the facelift desktop app (Electron): web UI surface, but with the Electron bridge local capabilities — the coding recipes arm the same `client_file_*`/`client_exec_*` there as at the foot ([desktop-agent-tools](desktop-agent-tools.md) §3); `mobile` wants shorter/cheaper sessions. Three recipes (`foot_arthur`, `web_arthur`, `mobile_arthur`) would be sprawl at recipe level — the profile block keeps this in one recipe.

### Schema

```yaml
arthur:
  engine: arthur
  promptPrefix: |
    You are Arthur, the coordinator...
  allowedToolsAdd: [...]                 # base
  params:
    manualPaths: [docs/]                 # base — see §6b
  profiles:
    foot:
      promptPrefixAppend: |
        You are connected to a terminal client. The user is editing
        local files; reach them via client_file_read / client_exec_run.
    web:
      allowedToolsRemove: [client_file_read, client_file_write, client_exec_run, …]
      promptPrefixAppend: |
        Web client — no local filesystem. Use workspace_* for project files.
    desktop:
      params:
        workTarget:
          kind: CLIENT                  # local machine via Electron bridge
      promptPrefixAppend: |
        You are connected to the Facelift desktop app. Use
        client_file_* / client_exec_* like at the CLI.
    mobile:
      allowedToolsRemove: [client_file_*, client_exec_*]
      params: { maxIterations: 6 }       # mobile: shorter sessions
    default:                             # catch-all for unknown profile values
      allowedToolsRemove: [client_file_*, client_exec_*]
      promptPrefixAppend: |
        Non-CLI client — workspace_* only.
  protected: false                       # base visibility (search/spawn list)
```

### Block fields

| Field | Type | Meaning |
|---|---|---|
| `allowedToolsAdd` | `List<String>` | In addition to `recipe.allowedToolsAdd` (same `@` selector syntax) |
| `allowedToolsRemove` | `List<String>` | In addition to `recipe.allowedToolsRemove` |

**Family selectors (`client_*`)** apply in all three visibility lists
(`allowedToolsAdd` / `allowedToolsDefer` / `allowedToolsRemove`, on the recipe base
**and** in profile/mode blocks): an entry with a trailing `*` matches
**all** tools of the family by prefix — exact names still come first. `*` cannot
occur in a tool name, so the forms never collide (the same
rule as with `allowedToolsKeep`/`allowedToolsDropFirst` in the budget). The point:
a family that grows — such as `client_*` with the desktop agent tools — is
fully handled with one entry, instead of every new tool having to be added in every
recipe. In addition to the `client_*` selectors, the same pattern
works for any name family (`doc_*`, `runner_exec_*`).
Two special cases: an **add** selector can only expand per turn
(dispatch-dependent, session tools included) — at spawn it is
skipped; a **remove** selector works in both places.
| `promptPrefixAppend` | `String` (Pebble template) | Appended **after** `recipe.promptPrefix` — additive, not replacing. Pebble is allowed here too (e.g. `{% if profile == "foot" %}…{% endif %}` branches). For `OVERWRITE` mode the recipe stays the master, the profile append is appended anyway (the profile append is always additive) |
| `params` | `Map<String, Object>` | Profile-specific param defaults — merged between recipe defaults and caller params. Commonly used: `manualPaths` (see §6b), `maxIterations`, `model` |

### Profile block lookup with fallback

The resolver selects the effective profile block along a cascade:

```
profileBlock(connectionProfile) :=
  1. recipe.profiles.get(connectionProfile)         → exact match wins
  2. recipe.profiles.get("default")                 → catch-all block, if defined
  3. ∅                                              → recipe base without profile overlay
```

The fallback thus applies in two cases:
1. **Profile not given** — the wire default `web` (see extensibility spec §2.1a) goes through the same lookup; without a `profiles.web` block you land at `profiles.default` or the recipe base.
2. **Profile given, but no block configured** — e.g. a tenant custom profile `ci-bot` for which the recipe has no explicit block yet: `profiles.default` applies.

`profiles.default` is the only profile key with reserved semantics (catch-all). All other keys are freely selectable.

### Recipe visibility

On the recipe top level, not in the profile block:

| Field | Type | Meaning |
|---|---|---|
| `protected` | `boolean` | If `true`: the recipe is selectable only as a login/bootstrap recipe, not visible in the search/spawn list (for default engines such as `arthur`, which should not be chosen by accident as a worker recipe) |

A profile-specific visibility (`visibleTo: [foot, web]`) is not in the schema — whoever wants to hide a recipe for a profile simply omits the profile block and uses the `default` fallback, or the recipe is generally `protected`.

### Merge semantics

```
effectiveTools     = (engine.allowed
                      ∪ recipe.allowedToolsAdd
                      ∪ profile.allowedToolsAdd)
                     ∖ (recipe.allowedToolsRemove
                        ∪ profile.allowedToolsRemove)

effectivePrompt    = render(recipe.promptPrefix, ctx + {profileAppend: rendered(profile.promptPrefixAppend)})
                     // If the template does not reference {{ profileAppend }} AND
                     // profile.promptPrefixAppend is non-blank, the renderer glues
                     // the rendered append to the end automatically (auto-append
                     // fallback). See planning/archive/prompt-inlining.md §3.

effectiveParams    = recipe.params ⊕ profile.params ⊕ caller.params   // last wins
```

With `recipe.locked == true` caller params are ignored (see §4) — profile params **are still applied**, since they are recipe-author intent, not a caller override.

### Daemon

`daemon` is reserved as the canonical profile value for `vance-foot -d` (planned), but has no special effect in the current resolver — it flows through the same block lookup cascade as any other profile. When daemon mode is implemented, the special handling moves into the connect handler in the brain (no chat bootstrap, instead a `DaemonRegistry` entry), not into the recipe schema.

---

## 6b. Manuals — recipe-configurable how-to docs

`manual_list` and `manual_read` are the generic documentation tools: they read a folder list from `params.manualPaths` and union the markdown files found.

```yaml
params:
  manualPaths:
    - manuals/                # general manuals
    - eddie/manuals/          # engine-specific (Eddie hub)
profiles:
  web:
    params:
      manualPaths:         # the web profile additionally shows web-specific manuals
        - manuals/
        - manuals/web/
        - eddie/manuals/
```

### Resolution

For each path in `manualPaths`:

```
DocumentService.listByPrefixCascade(tenantId, projectId, "<folder>/")
```

— thus running through project → `_tenant` → classpath:vance-defaults/. Then the hits of all paths are merged in **recipe order**: the first hit per `<name>` wins. This lets an engine-specific path override a same-named hit from the general path (specificity order: specific first).

`manual_read(name)` walks the same path list and takes the first `<folder>/<name>.md` the cascade delivers.

### Distinction from other doc sources

| Tool | What | Where configured |
|---|---|---|
| `manual_list` / `manual_read` | Curated how-to docs (markdown files) | Recipe `params.manualPaths` |
| `workspace_*` | The project's own files (uploaded by the user / produced by the worker) | Storage backend per project |
| `client_file_*` | Local FS on the foot client | Foot process |
| Server tool `doc_lookup` | A single pinned document as its own tool | `ServerToolDocument` with type `doc_lookup` |

`manual_*` replaces the old engine-specific `docs_*` and `eddie_docs_*` tools — one implementation, several paths, recipe-configured.

---

## 6c. Skill integration

Recipes control skills along two axes — *which skills are active from spawn* and *which skills may become active at all*. Both fields are optional and can be used independently of each other. Skills themselves are described in [skills.md](skills.md) — recipes only determine which subset of their spawn bubble comes into question.

### Schema

```yaml
analyze:
  engine: ford
  defaultActiveSkills:
    - naming-conventions          # sticky active from spawn
  allowedSkills:                  # whitelist
    - naming-conventions
    - code-review
    - typescript-style
```

### `defaultActiveSkills`

List of skill names written onto the fresh process as sticky active skills at spawn. Each entry becomes an `ActiveSkillRefEmbedded` with:
- `fromRecipe: true` — the `/skill clear` path respects this (recipe-bound skills cannot be cleared if the recipe is locked; see `skills.md` §7a)
- `oneShot: false` — sticky, runs until the end of the session
- `resolvedFromScope: RESOURCE` as a safe default; engines re-resolve on the turn

Entries are **exact** skill names — activation is always a named decision. An `@label` or `!` selector is a parse error here; selectors only decide which skills are relevant (`relevantSkills`).

If the recipe cascade does not find the named skill names at spawn time, the entry is silently carried along — engines (`Ford.resolveActiveSkills`) then discard it on the next turn with a warn log. The recipe author can verify this with a spawn smoke test.

### `relevantSkills` — which skills make sense here

List of exact skill names, `@label` group selectors and `!` exclusions of both forms (details [skills.md](skills.md) §7e). The recipe says which skills **make sense** for it; the skill says via `activation:` at which level it then appears (`manual` / `trigger` = word activation / `agent` = "Available skills" list for the model, [skills.md](skills.md) §4g). What is not selected is `hidden` on processes of this recipe: collapsed in the skill panel, no trigger, not in the list — it can still be activated deliberately. **Nothing is activated.**

```yaml
relevantSkills: ["!@coding"]   # chat: everything except the coding group
relevantSkills: ["@coding", "@design"]  # coding worker: coding + design (designer web files)
```

| Value | Effect |
|---|---|
| Field not set | everything relevant (backwards compatible) |
| only `!` exclusions | everything except the excluded |
| with inclusions | only the included, minus exclusions |
| `[]` | nothing relevant |

It is evaluated per turn against the process scope — newly tagged skills and recipe edits take effect without a respawn, and every worker gets the relevance of its own recipe. The `RecipeLoader` checks only the form (`@`, `!`, `!@` without content = parse error). The former field `advertisedSkills` is a load error with a pointer to `relevantSkills`.

### `allowedSkills` — whitelist

| Value | Effect |
|---|---|
| Field not set / `null` | No restriction — today's behavior. Trigger match, default-active and `/skill <x>` work against the full skill cascade visibility |
| List with entries | Whitelist. Trigger-match iteration filters to these names; `/skill <x>` with a non-listed skill fails with `SkillNotAllowedByRecipeException` ("Skill 'foo' is not allowed by recipe 'analyze'") |
| Empty list `[]` | Hard lockdown — no skill can ever become active. `defaultActiveSkills` must then be empty too, otherwise recipe parse error |

**Validation at recipe parse:** if `allowedSkills` is set, `defaultActiveSkills ⊆ allowedSkills` must hold. Otherwise `RecipeLoader.parse` throws `IllegalStateException`.

### Snapshot persistence

At spawn, `allowedSkills` is written as a `Set<String>` into `ThinkProcessDocument.allowedSkillsOverride` — a snapshot, same pattern as `allowedToolsOverride`. If the recipe is edited or deleted later, nothing changes on the running process. The `defaultActiveSkills` entries move directly into `process.activeSkills` and are subject to the normal skill lifecycle logic from then on.

### Relation to recipe lock

`recipe.locked == true` protects `engineParams` from caller overrides. On the skill level this works differently: `defaultActiveSkills` are written either way (recipe-author intent), and `allowedSkills` is a spawn-time snapshot decision — after the spawn there is no "caller", only user input (`/skill`). The rule here: the user may *not* clear recipe skills if the recipe is locked, and may activate new skills only from `allowedSkills`. Both rules are implemented in `SkillSteerProcessor`.

### Profile block override (not in v1)

Profile blocks (`profiles.foot:`) cannot override `allowedSkills` / `defaultActiveSkills` today. Thin use case: skills are mostly client-agnostic. If a concrete need arises (e.g. a client-specific style skill only for `foot`), the schema can be extended — this breaks no existing configuration.

---

## 6d. Completion guard block (`guard:`)

A recipe can ship one or more **completion guards** as a spawn default. A guard is a **JS script** that runs at a yield point (Frankie stop, Arthur/Eddie reply→IDLE) and decides whether the engine delivers or keeps working — via `vance.guard.continueWith(prompt)` it injects a follow-up into the own queue, and the engine runs again.

```yaml
guard:
  - script: _vance/guards/llm-judge.js   # cascade path OR inline scriptBody
    params:                              # optional → vance.params.*
      judge: "Has a development task been completed with this?"
      prompt: "Was the build also done and the specification updated?"
    trigger: stop          # stop | terminate | both   (default: stop)
    maxRounds: 2
    allowTools: false      # false: supervisor surface; true: full process tools
```

Exactly **one** of `script`/`scriptBody` is mandatory. The bundled `_vance/guards/llm-judge.js` is a reusable "LLM judge + fixed prompt" guard, configured via `params: {judge, prompt}` — the 90% case without writing JS. The recipe block is the **spawn default**; in operation an additional runtime guard can be installed additively via the [`guard` command family](engine-commands.md) (`//guard script <path>`) — typically by a skill with an `activate:` sequence ([skills.md §2a](skills.md)). Mechanics (script run, `continueWith`, round cap, fail-open, loop/session scratch, per-user-turn reset) are fully described in [shooty.md](shooty.md).

---

## 6e. User-facing recipe picker

At session start (`+` button in the picker) the web UI opens a modal with selectable recipes. Which recipes appear there is controlled by the `listed` flag from §2 — no auto-collection over the whole recipe list, because 90% of the recipes are helper / validator / light-LLM profiles that have no business in a user picker.

**REST surface:**

```
GET /brain/{tenant}/projects/{project}/recipes/listed
  → 200 {
       categories: [ { id, title? } ],   // doc order; title = locale → text
       recipes:   [ { name, title?, description?, category? } ]
     }
```

- Permission: `Resource.Project(tenant, project)` READ
- Cascade resolution as with `recipe_list` (project → `_vance` → bundled), merge per recipe name
- Filter: `listed == true && internal == false` **plus project-kind filter** (`projectKind`, §2): `system` recipes (Eddie) appear only in SYSTEM hub projects, `normal` (default) only in regular projects, `any` everywhere. The hub chat is always Eddie — an Arthur entry in the hub picker would be a choice that `SessionChatBootstrapper` silently ignores; an Eddie entry in a regular project would spawn a hub engine without a hub
- Sorting (server-side, `RecipeCategoriesService`): **(1)** category group — documented categories in doc order, then undocumented categories alphabetically, recipes without `category` last — **(2)** within it `title || name`, case-insensitive. The list stays flat; the client groups by key by first occurrence and trusts the server sorting.

**Categories document `_vance/config/recipe_categories.yaml`:**

```yaml
categories:
  - id: coding
    title:
      en: Coding
      de: Programmierung
```

The document is a **sorting aid, not a registry** — deliberately soft:

- **Neither complete nor mandatory.** Categories it does not name appear anyway (alphabetically after the documented ones); a missing document means alphabetical group order without labels; recipes without `category` form the last "More" group.
- **Fail-open.** A malformed document (wrong type, missing/empty `id`, duplicate `id`, empty title entries) is logged with WARN and ignored — the picker then shows the no-document fallback, but never blocks the session start.
- **Locale map, no locale resolution on the server.** `title` is an open language→text map; the server passes it through, the client resolves: exact UI locale → base language (`de-CH` → `de`) → `en` → humanized id (`code-read` → `Code Read`). Tenant categories are an open vocabulary, real i18n is impossible for them — humanize is the only generic fallback.
- **Cascade like recipes:** project → `_vance` → bundled (`vance-brain` resource `vance-defaults/_vance/config/recipe_categories.yaml`), first hit wins, no field merge — whoever overrides rewrites all fields.
- **No cache, no event listener:** the document is read per picker request (parse on every read like recipes).

**Client behavior:**

- The modal entry "Default" is rendered by the client and sends `chatRecipe: null` to `session-bootstrap` → the server `RecipeResolver.applyDefaulting` takes effect as before (`recipe → engine → default`). As a result the "Default" selection automatically reflects every project/tenant-wide override of the `default` recipe — no separate sentinel needed. "Default" stands ungrouped above all category groups.
- Above the list is a narrow search field that narrows the display: case-insensitive substring filter over `title || name` and `description` (`filterListedRecipes`). Filtering happens before grouping — groups without hits disappear, "Default" stays selectable regardless of the filter. The filter is reset every time the modal opens.
- The bundled `default.yaml` is therefore **not** marked `listed: true`; otherwise there would be duplicate "Default" entries.
- Foot has the same picker as a UI command: `/ui-new` (fullscreen Lanterna, search field, default + category groups, Enter starts, Esc aborts) — it calls the same REST endpoint and starts the pick via `session-bootstrap` with `chatRecipe`. `/new [recipe]` is the text counterpart without a dialog. Explicit names stay free everywhere: `--recipe`, `/session-bootstrap` and spawn tools still accept **all** recipes, not only listed ones — `listed`/`category` control only the discovery pickers.

**Bundled defaults with `listed: true`** (with category): `arthur`, `eddie`, `discuss` (*chat*); `trillian-adam`, `trillian-void` (*agents*); `coding`, `benjy-coding`, `code-read`, `app-builder` (*coding*, app builder from the Bistromath addon); `web-research`, `analyze`, `quick-lookup` (*research*); `ford`, `frankie`, `benjy`, `marvin`, `creator` (*workers*). Of these only `eddie` carries **`projectKind: system`** — it appears exclusively in the hub picker (`_user_*`, `_tenant`), all others only in regular projects. **`surface: expert`** is carried by `arthur`, all `trillian-*`, `council-chat`, `app-builder`, `benjy`, `benjy-research`, all *workers* as well as all *experimental* (`nutrimat-*`); on the standard surface `eddie`, `discuss`, `coding`, `code-read`, `benjy-coding`, `philosophical-council` and the *research* recipes `web-research`, `analyze`, `quick-lookup` remain. Tenant and project layers can opt-in mark any further recipes or remove bundled entries from the picker with an override file without `listed: true`.

---

## 7. Fields on the ThinkProcessDocument

So that engines see the recipe-derived values on the turn, they are projected onto the process:

| Field | Source |
|---|---|
| `recipeName` | for audit/UI — not for engine logic |
| `connectionProfile` | active profile value at spawn (`foot`/`web`/`mobile`) — for audit, in case one later wants to trace under which profile a process was created |
| `activeSkills` | seeded at spawn from recipe `defaultActiveSkills` (each entry with `fromRecipe=true`, sticky). Afterwards normal skill lifecycle |
| `allowedSkillsOverride` | Snapshot of recipe `allowedSkills` as `Set<String>?`. `null` = no restriction; non-null = whitelist against which trigger match and `/skill` validate. Mirror of `allowedToolsOverride` |
| `engineParams` | filled with `effectiveParams` (recipe defaults + profile defaults + caller merge) |
| `promptOverride` | Recipe `promptPrefix` + profile `promptPrefixAppend` as an unrendered Pebble template (rendering happens per turn with the current tier/mode/profile context) |
| `promptMode` | `APPEND` / `OVERWRITE` |
| `dataRelayCorrectionOverride` | Recipe `dataRelayCorrection`, if set |
| `allowedToolsOverride` | `effectiveAllowed`, if != engine default |

After the spawn the recipe is no longer referenced — the process carries its effective configuration itself. This way processes survive if the original recipe is later deleted or edited.

---

## 8. Discovery — how Arthur finds recipes

**Statically in the prompt:** when the Arthur system prompt boots, a section is hooked in:

```
## Available worker recipes

- `analyze` — Worker for substantive analysis: reads files, inspects state,
  returns findings with cited evidence. Use for "analyse X", "compare Y".
- `quick-lookup` — Cheap one-shot fact retrieval. Use when one tool call
  with a short answer suffices.
- `web-research` — Multi-source web research with summarization.
- `code-read` — Reads codebases, summarises structure, finds references.
```

The static list contains exactly the **bundled** recipes (from YAML). Tenant and project recipes are not embedded there — they must be discovered via the tool (see below). Advantage: bundled defaults are known to the LLM without an extra round trip; the list changes only on a brain restart.

**Dynamically via tool:** `recipe_list` (primary for Arthur) returns the effective catalog for the current tenant/project view — i.e. bundled + tenant + project with correct override accounting. Arthur calls it when needed, if the built-in default set is not enough.

Schema:

```
recipe_list() → {
  recipes: [ { name, description, engine, tags, locked, source: BUNDLED|TENANT|PROJECT }, … ],
  count: int
}
```

An optional `recipe_describe(name)` as a secondary tool — returns the full recipe document, if Arthur wants to see the default params/prompt.

---

## 9. Spawn cascade — `RecipeResolver.applyDefaulting`

Every spawn path outside the engine internals goes through a central defaulting method. After the trigger-pipeline consolidation, the actual `create + start` runs through exactly **one** executor (`SpawnActionExecutor` via the `ActionExecutorRegistry`); `ProcessCreateTool` / `ProcessRunTool` / `SessionBootstrapHandler` / `ScriptCortexController` are thin callers that build a `TriggerAction.Recipe` and dispatch it. `SessionChatBootstrapper` is the only spawn site that calls `thinkProcessService.create` directly — it needs very tight lifecycle control (see [arthur-engine](arthur-engine.md)). See [trigger-actions](trigger-actions.md) for the pipeline vocabulary.

```
applyDefaulting(tenantId, projectId, recipeName, engineName, callerParams) →
  recipeName != null         → apply(recipeName)
                                (error if recipe unknown)
  recipeName == null,
  engineName == X            → if recipe X exists  → apply(X)
                                else                → empty Optional
                                (the caller then falls back to engine-direct)
  both null                  → apply("default")
                                (error if the `default` recipe is missing — bundled, so always there)
```

Spawn examples:

| Call | Behavior |
|---|---|
| `process_spawn(recipe="analyze", params={...})` | apply `analyze`, merge caller params |
| `process_spawn(engine="ford", params={...})` | apply recipe `ford` (bundled) — gives prompt + validator overrides; merge caller params |
| `process_spawn(engine="arthur")` | apply recipe `arthur` |
| `process_spawn(name="foo")` (neither engine nor recipe) | apply recipe `default` (ford-based, generic prompt) |
| `process_spawn(engine="custom-x")` (no recipe `custom-x`) | engine-direct fallback without recipe override (engine fallback prompt) |
| `process_spawn(engine="ford", recipe="analyze", ...)` | Conflict — `recipe` wins, the `engine` argument is logged and ignored |

Arthur's system prompt recommends the recipe path as the standard. Engine-direct is a fallback for non-cataloged custom engines.

---

## 10. Initial repertoire (bundled resources)

Current delivery as individual YAML files in `vance-brain/src/main/resources/vance-defaults/recipes/`. Three convention recipes plus a series of specialized workers:

| Name | Engine | Role | Usage |
|---|---|---|---|
| `default` | ford | Generalist fallback | Called when neither recipe nor engine is set. Validation on, `default:analyze` model |
| `arthur` | arthur | Engine default for Arthur | Full Arthur system prompt (coordinator role), validator override for intent-without-action. Auto-applied for `engine="arthur"` without a recipe |
| `ford` | ford | Engine default for Ford | Worker personality + both validator overrides. Auto-applied for `engine="ford"` without a recipe |
| `quick-lookup` | ford | Quick one-shot | Validation on, `default:fast` (SMALL model), 3 iterations |
| `analyze` | ford | Multi-step analysis | Validation on, `default:analyze` (LARGE), 10 iterations, dedicated small-variant prompt |
| `web-research` | ford | Multi-source web research | `default:web`, 12 iterations |
| `code-read` | ford | Read-only codebase inspection | `default:code`, removes write tools (`client_file_write`, `client_file_edit`, `workspace_write`, `workspace_delete`) |

**Convention:** recipes named after an engine (`arthur`, `ford`, later `deep-think`) are its default bundles and carry the source-of-truth prompts. Specialized recipes (`analyze`, `code-read`, …) sit on top of them — same engine, different prompt prefix + different params.

With the introduction of `deep-think`, e.g. `deep-think` (engine default), `task-tree-plan`, `deep-analyze` are added — on the same recipe track, a new engine underneath.

---

## 11. Tenant and project customization

Recipes are documents — editing therefore runs via the document layer:

- **Tenant-wide override:** a document with the path `recipes/<name>.yaml` in the `_tenant` project. Beats the resource default without further configuration.
- **Project override:** a document with the path `recipes/<name>.yaml` in the respective user project. Beats `_tenant` and resource.
- **Rollback to the default:** delete the document — the next lookup falls back to the next outer cascade level.

There is no dedicated recipe REST controller any more — the document editor (CLI / web UI document editor) suffices. Who may do what comes from the document ACL model, once that is defined.

---

## 11a. Model alias resolution

Recipe `params.model` ideally references aliases, not concrete provider models:

```yaml
params:
  model: default:analyze    # alias, resolved via settings
```

Resolution rules (see `llm-resource-management.md` for details):

```
input := <prefix>:<rest>

  prefix ∈ registered providers (gemini, anthropic, …)
    → use directly: (prefix, rest)

  setting `ai.alias.<prefix>.<rest>` set
    → resolve recursively with the resolved value

  prefix == "default" and no alias configured
    → fall back to (ai.default.provider, ai.default.model)

  otherwise
    → UnknownModelException
```

Thus:
- Recipes run out of the box on every tenant — no matter whether it has Gemini, Anthropic or OpenAI keys. `default:fast`/`default:analyze`/`default:deep` only have to be configured as aliases by the tenant (or silently fall back to `ai.default.*`).
- Models come and go without a recipe edit. `gpt-5` released? Set the tenant setting `ai.alias.default.deep = openai:gpt-5`, done.
- Directly provider-concrete specs (`anthropic:claude-sonnet-4-5`) remain valid — e.g. when a recipe author deliberately wants to bind to a specific model.

---

## 12. Open points

- **Versioning of recipes**. Today: a recipe is mutable, edits overwrite in place. For reproducibility (which version of a recipe ran on day X?) the recipe would have to be versioned, with the process referencing the specific version. Not v1, but not blocked by the schema.
- **Recipe composition**. Can recipes extend other recipes (`extends: analyze`)? Not v1 — retrofit if needed.
- **Schema validation of `params`**. Today a free `Map<String,Object>`. If engines get a typed `defaultSettings()` schema (see `think-engines.md` point 4), the recipe resolver can validate against the engine schema before triggering the spawn.
- **Recipe cost model**. Recipes could carry a `costClass` (`cheap/normal/expensive`) that feeds into the quota system (`llm-resource-management.md`). A clean connection would be to ask the quota system per recipe call before the spawn is allowed.
- **Recipe discovery from a worker engine**. May workers (Ford, deep-think) inspect recipes themselves or spawn sub-workers via recipe? V1 no — only Arthur orchestrates; with multi-level orchestration (deep-think → sub-deep-think) this has to be reconsidered.
