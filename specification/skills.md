# Vancetope — Skills

> A **skill** is a reusable capability bundle that focuses a single LLM turn: description + auto trigger + prompt extension + tool whitelist + reference docs. Skills activate **implicitly** (Arthur recognizes a matching skill from the user intent), **explicitly by the user** (`/skill <name>`) or **explicitly by the agent** (`skill_activate` tool — the same funnel as `/skill`, see agent tools §4e). Deactivating runs mirror-imaged: `/skill clear [name]` on the user side, `skill_clear` as an agent tool (§4e). All paths land in the same Ford loading code. Skills are orthogonal to recipes: recipes configure *how* an engine runs (engine choice, defaults, lock), skills are hooked-in capabilities that determine *what* it does.
>
> **Persistence:** skills lie as document subtrees under `_vance/skills/<name>/SKILL.md` (front matter + markdown body) plus sibling reference files. Cascade `_user_<login> → project → _tenant → classpath:vance-defaults/_vance/skills/` runs via `DocumentService`. There is no Mongo collection of its own for skills any more — edit via the document editor.
>
> **Skill actions:** Beyond the pure prompt extension body a skill can on activation/deactivation fire **engine command sequences** (`activate:` / `deactivate:`) and control via a `lifecycle:` variant how long it lives: for **one task** (`turn`, the default — active for one turn, afterwards it cleans itself up), as a lasting capability (`sticky`) or as a macro that fires once (`shot`). A `shot` skill with a body is a **prompt macro** (the body *is* the fired turn), a `shot` skill with empty body and filled `activate:` a pure configuration macro — see §2a.
>
> **Place of execution:** A `run:` block decides **where** the activation takes effect — in the calling process (default) or with `target: spawn` in a freshly spawned worker that does not inherit the chat history. For review-like work inheriting is harmful, not helpful: the reviewer should judge the code, not the discussion that led to it — see §2c.
>
> **Activation level:** Two sides decide together how a skill is offered: the **recipe** says via `relevantSkills` which skills make sense for it (labels/names, exclusions with `!`), the **skill** says via `activation:` on which level of the ladder `hidden < manual < trigger < agent` it then appears. Not selected = `hidden`. No rights concept: every enabled skill stays deliberately activatable. Details §4g, §7e.
>
> **Invocation arguments:** `/skill <name> <rest>` can render the rest of the line into the skill (`{{ args.text }}` / `{{ args.<name> }}`) if the skill declares `arguments:` — see §2b. Author guide as a manual: `_vance/manuals/skill-authoring.md`.
>
> See also: [recipes](recipes.md) | [engine-commands](engine-commands.md) (command channel behind `activate:`/`deactivate:`) | [shooty](shooty.md) (`guard` verb, example skill `code-guard`) | [ford-engine](ford-engine.md) | [arthur-engine](arthur-engine.md) | [settings-system](settings-system.md)

---

## 1. Terms and delimitation

| Term | What it is | Cardinality | Location |
|---|---|---|---|
| **Engine** | Algorithm with lifecycle. Java code. | few (3-5) | `vance-brain/.../<name>/` |
| **Recipe** | Engine configuration bundle: which engine, which defaults, prompt prefix, tool adjustments, lock flag. | many (10-100) | YAML + Mongo |
| **Skill** | Capability bundle: description, auto trigger, prompt extension, tool whitelist, reference docs. Composable. | many (open-ended, incl. user skills) | Document subtree `_vance/skills/<name>/SKILL.md` (cascade) |
| **Process** | Running instance. Has a recipe and zero to N active skills. | n per session | Mongo |

**Recipe vs. skill — the delimitation:**

- The recipe decides the **engine lane** (Ford? Arthur? with which defaults? locked?). A spawn operation needs **exactly one** recipe.
- The skill decides the **task coloring** (which domain, which tools, which reference docs). A spawn operation can carry **0..N** skills.

**Example:** recipe `analyze` (engine=ford, model=default:analyze, locked=false) is spawned with skills `[code-review, typescript-style]`. Ford loads recipe defaults and merges prompt extensions/tool whitelists/reference docs of the two skills.

**What skills are NOT:**

- No engines. Skills define no lane lifecycle, no inbox processing, no status transitions.
- No recipes. Skills choose no engine, set no lock semantics, have no `default recipe` role.
- No tools. Tools are atomic capabilities (`web_search`, `process_spawn`); a skill **uses** tools, but is none.

---

## 2. Skill schema (YAML front matter + markdown body)

A skill is a document subtree:

```
_vance/skills/
  <name>/
    SKILL.md                  # front matter + body (= promptExtension)
    references/
      <something>.md          # associated reference documents
```

`<name>` comes from the directory name, not from a `name:` field. The SKILL.md contains YAML front matter (between `---` fences) followed by the markdown body. The body is the `promptExtension` — it **may be empty** (a config-only skill carries only `activate:`/`deactivate:`, see §2a).

| Front matter field | Type | Required | Meaning |
|---|---|---|---|
| `title` | `String` | yes | Display name (UI, skill picker) |
| `description` | `String` | yes | One line — what does the skill do? Used (a) for auto trigger matching (b) displayed in the UI tooltip (c) shown as a card in the "Available skills" advertising section of the turn context if the mode is `agent` (§4g) — write it as "use when …" |
| `version` | `String` (semver) | yes | `1.0.0`, `2.3.1`. Assigned manually |
| `triggers` | `List<SkillTrigger>` | no | Auto activation conditions (pattern match, intent keywords). Empty = activatable only explicitly |
| `tools` | `List<String>` | no | Tool names that the skill **requires**. With an active skill these are added to the engine/recipe whitelist — never removed |
| `manualPaths` | `List<String>` | no | Folder paths (relative to the document root) that the skill, as long as it is active, contributes to `manual_read`/`manual_list`. Pattern "short skill body + detail manuals on demand". Recipe paths from `params.manualPaths` take precedence — skill paths are appended at the back. Sanitization like `manual_read`: no `..`, no leading `/`, backslashes become `/` |
| `referenceDocs` | `List<SkillReferenceDoc>` | no | Sibling files within the skill subtree. Appended to the prompt after `promptExtension` or reloaded on demand via tool (see §5b) |
| `tags` | `List<String>` | no | Discovery hints **plus group membership**: every tag is a selectable `@label` for recipe `relevantSkills` (§7e) — "I can contribute to `coding`". Area labels: `coding`, `design`, `decision`, `writing`, `research`. Logic reads the field only for relevance — trigger, activation and tool logic never read it |
| `category` | `String` | no | Picker grouping key (kebab-case, normalized at parse to trim + lowercase). Pure display metadata — activation, trigger and tool logic never read the field. Group order and localized labels come from `_vance/config/skill_categories.yaml` (§4f). If the field is missing, the skill lands in the last "More" group of the panel |
| `activation` | `manual \| trigger \| agent` | no | Activation mode — **where** the skill is offered (monotonic: `manual` ⊂ `trigger` ⊂ `agent`, see §4g). If the field is missing → derivation from `triggers:` (present → `trigger`, otherwise → `manual`). An unknown value is a load error, no silent fallback to `manual` |
| `enabled` | `boolean` | default `true` | Disabled skills are neither explicitly nor implicitly activatable; a disabled override hides outer-layer skills of the same name |
| `delegation` | `carry \| stay` | default `carry` | Whether the skill goes along when its process delegates work to a worker (§7f). `stay` for skills that concern the conversation instead of the work |
| `lifecycle` | `turn \| sticky \| shot` | default `turn` | Activation lifetime (see §2a). `turn` = applies for **one task**: active for exactly one turn, afterwards auto-clear (`--sticky` holds it). `sticky` = stays active until `clear`, body goes into the system prompt per turn. `shot` = registers **never**; fires `activate:` once and the **body as turn prompt** (prompt macro), no `deactivate:` |
| `run` | Map (`target`/`recipe`/`inherit`) | no | **Where** the activation takes effect — in the calling process (default) or in a freshly spawned worker without chat history. See §2c |
| `arguments` | `true \| List<SkillArgument>` | no | Does the skill consume the rest of the invocation line? See §2b. Missing ⇒ no (the rest is injected as a normal user message) |
| `activate` | `List<String>` | no | [Engine command](engine-commands.md) sequence that fires **once** on activation (control plane, no LLM turn). Command notation like the `//` surface (`verb rest…`, e.g. `guard script _vance/guards/my-guard.js`) |
| `deactivate` | `List<String>` | no | Command sequence that fires **once** on `clear` (cleanup). Is **never** fired for `lifecycle: shot` |

`SkillTrigger`:

| Field | Type | Meaning |
|---|---|---|
| `type` | `PATTERN \| KEYWORDS` | Matching strategy |
| `pattern` | `String` (regex) | with `type=PATTERN` |
| `keywords` | `List<String>` | with `type=KEYWORDS` |

`SkillArgument` (schema identical to `scripts[].params`, §13.7 — one schema, no second dialect):

| Field | Type | Required | Meaning |
|---|---|---|---|
| `name` | `String` | yes | Variable name in the template (`{{ args.<name> }}`) |
| `type` | `String` | no (default `string`) | `string`, `number`, `integer`, `boolean`, `object`, `array` |
| `description` | `String` | no | For authors/UI; in v1 not LLM-facing |
| `required` | `boolean` | no (default `false`) | If the token is missing, the **activation** fails (`SkillArgumentException`) |

`SkillReferenceDoc`:

| Field | Type | Meaning |
|---|---|---|
| `title` | `String` | With `INLINE`: doc header for prompt embed. With `ON_DEMAND`: the `manual_read` argument with which the body is fetched later |
| `file` | `String` | Path relative to the skill subtree, e.g. `references/checklist.md` |
| `summary` | `String` | Optional. One-line teaser that appears after the title in the on-demand listing (`- <title> — <summary>`). Ignored with `INLINE` |
| `loadMode` | `INLINE \| ON_DEMAND` | `INLINE` = immediately into the prompt on skill activate. `ON_DEMAND` = body is *not* embedded. Instead a listing block "On-demand references — load via `manual_read`:" appears in the system prompt — fits the pattern "short skill body + detail manuals on demand" (see `manualPaths`) |

**Reference file layer pinning:** a `referenceDocs[i].file` is read **against the cascade level that delivered the `SKILL.md` itself** — never re-cascaded. Thus a user skill cannot accidentally pull a `references/checklist.md` from the `_tenant` layer just because its own layer has none.

---

## 2a. Skill actions: `activate:` / `deactivate:` + lifecycle

Besides the prompt body a skill has three optional control ingredients (all may be empty). No `kind:` discriminator — the former "prompt vs. config" split is gone: a "config skill" is simply a skill with an empty body and filled `activate:`.

| Ingredient | What | Timing | Level |
|---|---|---|---|
| **body** (`promptExtension`) | Context prompt (may be empty) | `sticky`: **every turn** as long as active · `shot`: **once** as turn prompt | LLM context / user turn |
| **`activate:`** | [Command](engine-commands.md) sequence | **once** on activation | Control plane (no LLM) |
| **`deactivate:`** | Command sequence (cleanup) | **once** on `clear` | Control plane |

### Why commands, not prompt

`activate:`/`deactivate:` are **engine commands** (`guard script …`, in future `status.set …`, `mode.set …`) — deterministic, no model, no token. They run via the [engine command channel](engine-commands.md): the `SkillCommandRunner` fires the sequence via the `EngineCommandDispatcher`, **on the lane** (lane-atomic, before the next turn), not scattered across turns. That cleanly separates the cheap, predictable control plane from a model turn.

**Convention: idempotent setters, no imperatives** (`guard script …` / `guard clear` instead of `enableGuard()`). Only so are double activation and cleanup well-defined. `deactivate:` runs **best-effort** and robustly even after *partial* activation (fires all steps, even if one fails) — which is why every cleanup step must stand on its own.

### Lifecycle variants

| Variant | In `activeSkills`? | Body | `tools:` | `deactivate:` | Purpose |
|---|---|---|---|---|---|
| **turn** (default) | yes, for **1 turn** | 1 turn in the system prompt (user/trigger) or as tool result (agent) | yes, this turn | on auto clear | Guidance for **one task** (write report, debugging procedure, review checklist) |
| **sticky** | yes, until `clear` | every turn in the system prompt | yes | on `clear` | lasting mode (house style, design blueprint over many turns) |
| **shot** | **no** | **once as turn prompt** | **no** | **no** | Prompt macro and/or configuration macro |

- **turn** is the normal case (since 2026-10-13, planning/archive/skill-activation-levels.md §8): most skills are guidance for a task, not a lasting state. After the turn the skill is gone — nothing drags through the context. How the text arrives depends on the point in time:
  - **before the turn** (word trigger, `/skill`, panel ▶): body in the system prompt of exactly this turn, incl. all tool rounds;
  - **in the middle of the turn** (`skill_activate` by the agent): the system prompt is already built — the guidance therefore comes back **as tool result** (*progressive disclosure*, like Claude Code) and takes effect immediately; it stands once in the history, not in every prompt.
- **sticky** has to be declared (`lifecycle: sticky`) or is enforced per activation (`/skill <name> --sticky`, `skill_activate(sticky=true)`). Recipe `defaultActiveSkills` are **always** sticky — there the recipe decides the duration, not the skill.
- **`--once`** (`oneShot`) remains the per-activation flag: it shortens every skill to one turn. `--once` and `--sticky` at the same time → `--once` wins.
- **shot** (`lifecycle: shot`) **never** registers in `activeSkills` and can therefore by construction contribute nothing to the system prompt. Its body **is** therefore the turn prompt: `/skill <name>` fires it once, afterwards nothing is active and nothing to clean up. A `shot` skill with an **empty** body and filled `activate:` remains the pure configuration macro it always was (`code-guard`) — the configuration set by idempotent setters outlives the skill, that is exactly the point.
- **Spawn skills** (`run.target: spawn`) always register sticky in the child, whatever the `lifecycle` — the child exists for exactly this work.

**Migration (deliberate break):** skills without `lifecycle` were `sticky` until 2026-10-13. Whoever wants a lasting mode now declares `lifecycle: sticky`. Already stored activations of running processes stay unchanged.

**Third axis: the place.** `lifecycle` and `--once` regulate how long an activation lives. **Where** it takes effect is decided by the independent `run:` block — `target: spawn` moves the work into a freshly spawned worker without chat history (§2c).

**`shot` vs. `turn`/`oneShot` — different axes, confusable names.** `shot` is **control plane/turn**: never in the system prompt, no tools, no cleanup. `turn` (and the flag `oneShot`) is **prompt plane**: an activation with lifetime 1 turn (body in the system prompt or as tool result, tools whitelisted, auto clear afterwards). Whoever wants guidance for a task takes `turn`; whoever wants a command takes `shot`.

### Turn prompt — precedence

A skill can trigger exactly **one** LLM turn on **fresh explicit** activation. Two sources, in this order:

1. `action:` (see below) — applies to every lifecycle.
2. Only with `lifecycle: shot`: the **body**.

A sticky body is **no** turn prompt — it goes into the system prompt. Both combined is allowed and the normal case for large skills: long methodology body (sticky, system prompt) + short `action:` as kick-off.

The turn prompt is rendered by the `PromptTemplateRenderer` (Pebble, incl. `args`). The render context is the process-derived one (`recipe`/`mode`/`profile`/`params`) **without** `tier`/`model`/`provider` — at activation time no model is resolved. That is intentional: a turn prompt is a user message; tier branching belongs in a sticky body that the engine renders per turn with full context.

### Example — `code-guard` (sticky, empty body)

```yaml
---
title: Code Guard
description: If code is finished, ask for build and spec
version: 1.0.0
activate:
  - |
    guard inline
    const res = vance.llm.callForJson("completion-guard", "Evaluate the guard condition.", {
      judge: "Has a development task of the user been completed?",
      task: vance.guard.task,
      output: vance.guard.output,
    });
    if (res && res.fire) {
      vance.guard.continueWith("Was the build run and the specification updated?");
    }
deactivate:
  - guard clear
---
```

Activating installs a [Shooty guard](shooty.md) via **one** setter; deactivating clears it again. The body is empty — the skill carries pure control plane configuration.

Why `inline` and not the bundled `guard script _vance/guards/llm-judge.js`: the runtime guard is built as `GuardConfig.scriptPath(path, …)` **without `params`** (only recipe `guard:` entries carry params). The param-driven `llm-judge.js` would therefore find neither `judge` nor `prompt` and fall through fail-open. Question and follow-up therefore ride along in the inline body. A **param-free** own script on the other hand is activatable without problems via `guard script <path>`.

### Immediate turn with `action:`

An optional `action:` field carries an **initial prompt that triggers a turn immediately on fresh activation** — in contrast to `activate:`, which never touches a model. Thereby a skill can kick off the work itself: `/skill code-review` activates the skill *and* starts the review, without the user typing anything more.

```yaml
---
title: Code Review
description: Review the current changes
version: 1.0.0
action: |
  Review the current code changes now. Gather the diff first, then report.
---
# Skill body (review method) …
```

Rules:

- **Order:** `activate:` commands run **first** (set mode/status/config), **then** the `action:` turn — so the turn sees the new state.
- **Only on fresh activation.** An already active skill (idempotent re-activate) does **not** fire `action:` again.
- **Who fires is decided by the path** (`ActivationRoute`): the user surface (`/skill`, `process-skill` WS) fires on fresh activation — there "activate + kick off" is one gesture. The worker activation of a spawn skill also fires (§2c: `action:` is there the first message of the child). The **agent** deliberately does **not** fire on `skill_activate` — the call happens in the middle of the turn, a scheduled kick-off would duplicate the running work; the agent kicks off explicitly with `skill_fire` (§4e). The implicit paths (auto trigger §4a, guard scripts) never fire — their surrounding turn covers the work.
- **`lifecycle: shot`** also fires `action:` (once), although the skill never registers in `activeSkills`.
- **No reentrancy risk:** the turn is **not executed inline**, but appended as a message to the process's pending queue + a lane turn scheduled (`appendPending` + `scheduleTurn`, sender `_skill`) — the same path as the [completion guard](shooty.md). The skill activation already runs on the process lane, a synchronous turn would call it reentrantly.
- **Optional & empty allowed.** If `action:` is missing (or blank), nothing happens — pure `activate:`/body behavior.

---

## 2b. Invocation arguments (`arguments:`)

`/skill <name> <rest of the line>` carries the rest as **raw arguments** to the skill. Whether the skill consumes them is decided solely by the `arguments:` field — and **exactly one** side gets the text:

| `arguments:` | Effect on the rest of the line |
|---|---|
| missing (or `false`) | **Not** bound. Injected as a normal **user message** into the pending queue (with the identity of the calling user) — thus lands in the same lane turn at the model, only unplaced |
| `true` | Raw consumption: `{{ args.text }}` (whole rest) + `{{ args.words }}` (token list). **No** additional user message |
| List of `SkillArgument` | Raw view **plus** named binding: `{{ args.<name> }}` |

**Binding is positional** (shell convention, identical to the arg grammar of the `//` command surface in [engine-commands](engine-commands.md) §42): tokenization on whitespace, every declared argument takes one token, the **last** argument of type `string` binds the rest greedily. Surplus tokens are no error (stay reachable via `args.text`/`args.words`). A missing token for `required: true` makes the **activation** fail (`SkillArgumentException`) — instead of rendering an empty spot into a prompt. Optional arguments without a token stay unset and render empty in lenient mode. `k=v` parsing is **not** v1.

**Lifetime.** The raw argument string lies on `ActiveSkillRefEmbedded.args` (§5d) — a sticky body is rendered anew every turn and therefore needs the arguments beyond the activation. Binding happens freshly per turn against the **current** declaration (no caching of the parsed map: cheap, and a skill edit takes effect immediately). Re-activating an already active skill with new arguments is a **parameter update**; the turn prompt does not fire again then (rule "only on fresh activation").

**Security boundary.** Arguments go as **data into the render context**, never into the template *source*. Otherwise a `/skill` line could smuggle template syntax into an untrusted author template and thereby bypass the `DenyMethodAccessValidator` ([recipes](recipes.md) §5.2).

**Example — prompt macro with argument:**

```yaml
---
title: Code Review
description: Review the current changes
version: 1.0.0
lifecycle: shot
arguments:
  - name: scope
    type: string
    description: What to review — a path, a git range, or empty for the working tree.
---
Review the current code changes now.
{% if args.scope %}Scope: {{ args.scope }}.{% else %}Gather the diff first (git status / git diff).{% endif %}
Report bugs with a concrete failure scenario; skip style nits.
```

`/skill code-review src/main/java` → `activate:` commands (none here) → body rendered with `args.scope` → one turn → skill not active.

---

## 2c. Place of execution (`run:`) — inline or in a freshly spawned worker

A skill by default takes effect **in the calling process**: the sticky body goes into its system prompt, `action:` into its pending queue. For a part of the skills that is wrong. A code review should judge the code, not the discussion that led to it — the chat history of the caller is actively harmful there (anchoring on the author's justifications, context costs, role mixing). The same applies to second opinions, verification steps and long research that should not litter the main thread.

The `run:` block is an **axis of its own**, orthogonal to `lifecycle:` (lifetime) and to the `--once` flag: it decides the *place*, not the duration.

```yaml
run:
  target: spawn          # inline (default) | spawn
  recipe: code-read      # mandatory for spawn — the engine lane of the worker
  inherit: none          # default for spawn
```

| Field | Type | Required | Meaning |
|---|---|---|---|
| `run.target` | `inline \| spawn` | no (default `inline`) | Where the skill takes effect |
| `run.recipe` | `String` | yes for `spawn` | Recipe of the child process |
| `run.inherit` | `String` | no (default `none` for spawn) | Like the recipe param `inheritContext` — `none` starts the worker without the caller's chat history |

### What happens with `target: spawn`

| | Caller | Child |
|---|---|---|
| `activeSkills` entry | **no** | **yes, sticky** |
| Body (`promptExtension`) | not injected | system prompt of every turn |
| `tools:` / `manualPaths:` | not merged | merged |
| `activate:` / `deactivate:` | not fired | on the child lane / on close |
| Turn prompt (`action:`) | not into the own queue | first user message of the child |

The caller thus retains **nothing**: no active skill, no injected message, nothing to clean up. The worker reports its terminal status including the last answer via the regular `ProcessEvent` path into the caller's inbox; its lane wakes up and processes the result.

**Implementation without intervention in the process layer:** `SkillSpawnRunner` creates the child via the unchanged `TriggerAction.Recipe` path — **without** `initialMessage`, which is why the engine starts but drives no turn. Afterwards the same `SkillSteerProcessor.activate` that a `/skill` triggers runs on the **child lane**. There the skill is a perfectly normal sticky skill: `allowedSkills` of the host recipe is checked, `args` land on the `ActiveSkillRefEmbedded` (so the body renders them every turn), and `fireAction` hangs the rendered `action:` as the first message. The host recipe need not know the skill.

### Rules and limits

- **`action:` is mandatory.** For the spawn skill the body is the system prompt of the worker, not its order — without `action:` the worker would start and idle. If it is missing, the skill load fails.
- **`lifecycle: shot` is excluded** (load error). `shot` means "registers nowhere", `spawn` means "registers sticky in the child" — there is no reading that satisfies both.
- **Only the explicit paths spawn.** User surface (`/skill`) and agent (`skill_activate`) may start the worker — both are deliberate gestures. The implicit paths (auto trigger, guard scripts) activate skills *during* a running turn; starting a worker as a side effect of a keyword hit would be expensive and surprising — there the activation of a spawn skill is a silent no-op (nothing registered, nothing spawned). `triggers:` on a spawn skill are the no-op case → WARN on load.
- **No grandchild.** The activation in the child does not run through the spawn branch again; even a direct `/skill <name>` on the worker spawns nothing, because the skill is already active there.
- **Child names are indexed** (`code-review-1`, `code-review-2`, …). Process names are unique per session, and a collision at the executor is **no error**, but an idempotent soft success without `processId` — it is recognized and retried with the next index, instead of passing as a silent success.
- **"No context" concerns the chat history.** The worker sits in the same session, so the memory/RAG cascade continues to filter along session → project. For a review that is exactly intended: project knowledge yes, conversation history no.

### Example

```yaml
---
title: Code Review
description: Review the current changes in a fresh worker, without the chat history
version: 2.0.0
arguments: true
run:
  target: spawn
  recipe: code-read
  inherit: none
action: |
  Review the current code changes now. Gather the diff first, then report.
  {% if args.text %}Scope: {{ args.text }}.{% endif %}
---
# Review methodology … (system prompt of the worker, not of the chat)
```

---

## 3. Cascade — how a skill is resolved

On `lookupByName("code-review", scopeContext)` the `SkillLoader` runs:

```
load(tenantId, userId, projectId, name) → Optional<ResolvedSkill> :=
  1. _user_<userId>/_vance/skills/<name>/SKILL.md   → source = USER
  2. DocumentService.lookupCascade(tenantId, projectId,
                                   "_vance/skills/" + name + "/SKILL.md")
       a. <project>/_vance/skills/<name>/SKILL.md   → source = PROJECT
       b. _tenant/_vance/skills/<name>/SKILL.md     → source = VANCE
       c. classpath:vance-defaults/_vance/skills/<name>/SKILL.md → source = RESOURCE
  3. → empty
```

**First hit wins.** User override beats project, project beats `_tenant`, that beats resource. Step 1 is skipped if `userId` is null (system spawn without user binding). Step 2 runs with `_tenant` as project default if `projectId` is null.

**Listing (skill picker, auto trigger search):** `listAvailable(scopeContext)` delivers the **union** of all levels with cascade dedup by `name` (inner layer beats outer). For auto trigger matching Arthur iterates over this list. `enabled: false` in a layer removes a skill from the result — even if outer layers deliver it.

**Bundled skills are the source of truth for standard capabilities.** They lie as directories under `vance-brain/src/main/resources/vance-defaults/_vance/skills/<name>/SKILL.md` (+ optional reference doc files). Format see §9.

**Hot reload:**
- Resource skills (classpath) need a brain restart.
- USER/PROJECT/`_tenant` skills are read freshly from Mongo on every lookup.

---

## 4. Activation paths

### 4a. Implicit (auto trigger by conversation engine)

Every conversation engine (`Ford`, `Arthur`, in future more) calls the `SkillTriggerMatcher` as a pre-turn hook as soon as the user message is written to the chat log and before the system prompt is assembled:

1. Build `SkillScopeContext` from the process (tenant + project + user from the session)
2. `SkillResolver.listAvailable(scope)` — all skills visible for this scope (cascade)
3. Filter:
   - `enabled == true`
   - `triggers` not empty
   - Skill is not already active on the process
   - Effective activation mode ≠ `manual` (§4g — an override to `manual` disarms the triggers)
   - If `process.allowedSkillsOverride != null`: the skill must be in the whitelist
4. Trigger match against the user input (lowercase, PATTERN compile cache):
   - `PATTERN`: Java regex `find()` on the lowercased input (CASE_INSENSITIVE)
   - `KEYWORDS`: tokenization of the input (`[^a-z0-9]+ → split`, tokens ≥ 2 characters). The trigger fires if ≥ 50% of the keywords occur as whole tokens
5. Per match: `SkillSteerProcessor.activate(process, name, oneShot=true)` — the skill is active only for this turn. On a whitelist violation (race) warn log, the turn continues
6. Several matches are allowed — the LLM gets the combined prompt extensions and tool whitelists

**One `listAvailable` call per turn** (Mongo + classpath) plus O(skills × triggers) matching. Compiled regex patterns are cached in the matcher. No listing cache in v1 — Mongo costs dominate anyway.

**Sub-process spawn is orthogonal.** If Arthur wants to spawn a worker, it calls `process_spawn(recipe=…)` — the worker recipe carries its own skill configuration (`defaultActiveSkills` / `allowedSkills` from §7). Auto trigger and spawn decide independently of each other.

### 4b. Explicit (user command)

The user types in the chat:

```
/skill code-review
```

Optionally with a user message in the same line:

```
/skill code-review look at PR #42
```

**Behavior:**

- **Sticky activation (default):** the skill stays active for the following turns of this session until `/skill clear` or session end.
- **Duration:** a `turn` skill (default) applies to the next turn; `--sticky` holds it, `--once` shortens every skill to one turn. `/skill <name> <text>` starts the turn immediately with the text; `/skill <name>` alone waits for the next message (exception: skills with `action:` fire immediately).
- **Several at the same time:** `/skill review` followed by `/skill typescript-style` yields the active list `[review, typescript-style]`.

**List / status / clear:**

| Command | Effect |
|---|---|
| `/skill list` | Lists available skills in the current scope, marking which are active |
| `/skill clear` | Deactivates all active skills for this session |
| `/skill clear <name>` | Deactivates only `<name>` |
| `/skill mode <name> manual\|trigger\|agent [user\|project\|tenant]` | Sets the activation mode (§4g) as an override in the user tier — `mode` is the third reserved subcommand word next to `list`/`clear`; REST write path, no `process-skill` round trip |

### 4c. Conflict resolution implicit ↔ explicit

**Explicit always wins.** If the user said `/skill foo`, Arthur's auto match will not run over `foo`. Arthur can additionally activate skills implicitly, but not deactivate explicit ones.

### 4d. UI visibility

Active skills are displayed in the chat UI as a badge (`Skill: code-review active`), independent of the activation path. The web UI `<EditorShell>` reserves a slot above the input line for that (see `web-ui.md` §7).

The skill panel of the web UI (chat, right sidebar) and `/ui-skill` in the Foot additionally list the complete skill list with state — active (`✓`), one-time, recipe-bound, macro (`lifecycle: shot`) — and offer the same controls as the slash commands: activating (in the web via the composer, so that arguments stay specifiable; in the Foot via dialog with argument prompt), deactivating per skill (recipe-bound ones stay, §7a — the control is disabled or reports that) and a detail view with all metadata (auto trigger, arguments, tools, manual paths, reference docs, scripts, activate/deactivate sequences).

### 4e. Agent tools (`skill_activate` / `skill_fire` / `skill_clear`)

The agent (the LLM in the turn) controls skills with **three** tools. All are tools in the `BuiltInToolSource` (non-`primary`, labels `eddie`/`skill`/`process`) and call **the same funnel** (`SkillSteerProcessor`) as the `/skill` surface — recipe whitelist locks, argument binding, disabled refusal and `deactivate:` cleanup behave identically on all paths:

| Tool | Funnel | Corresponds to |
|---|---|---|
| `skill_activate` | `SkillSteerProcessor.activate(...)` with route `AGENT` | `/skill <name> [--once\|--sticky] [args…]` — **without** `action:` auto fire: the agent activates in the middle of the turn, a scheduled kick-off would duplicate the running work. The result carries the **rendered guidance** (`instructions`: body, INLINE reference docs, ON_DEMAND pointer — as the system prompt would carry it), so that it takes effect in the same turn; Ford and Frankie then rebuild the tool list, so that `tools:` of the skill are available from the next tool round (in Arthur/Eddie/Nutrimat/Wowbagger only from the next turn — so not for a `turn` skill). A `shot` skill runs only its `activate:` commands |
| `skill_fire` | `SkillSteerProcessor.fire(...)` | the `action:` part of a fresh `/skill` as an explicit call: schedules the turn prompt as a new turn. Sticky skills must be active for that (first `skill_activate`), `shot` skills fire directly (prompt macro execution), spawn skills honestly report the worker path. Never runs `activate:` sequences and never registers anything |
| `skill_clear` | `SkillSteerProcessor.clear` / `clearAll` | `/skill clear [name]` — recipe-bound skills stay (§7a), `deactivate:` fires best-effort |

**All process-bound.** Without `processId` in the invocation context there is nothing to steer — CLI one-shots and MCP calls get a clear ToolException instead of a silent no-op.

**No mode gate (§4g):** the activation mode regulates only where a skill is offered, not who may activate it. `skill_activate` and `skill_fire` activate every enabled skill — also a `manual` skill that the agent found via `how_do_i`. Refused are only `disabled` skills and skills outside the recipe whitelist (`allowedSkills`). Offered skills stand under "Available skills" in the context (§4g), the rest stays `how_do_i` discovery.

**Why the split of activation/fire.** On the user surface "activate + kick off" is one gesture — there the funnel fires on fresh activation (§2a). The agent on the other hand calls `skill_activate` in the middle of a turn to get the instructions of the skill for *this* work; an automatically scheduled turn would kick off the same work twice. Therefore: `skill_activate` only switches on, `skill_fire` is the explicit kick-off — the same level separation that `activate:` (control plane) and `action:` (LLM turn) have in the skill schema.

**`skill_clear` reports honestly instead of silently.** The tool does not guess whether a skill is still wanted; it answers with one of three note sentences: *cleared* (instructions end from the next turn, cleanup commands ran), *was not active*, or *recipe-bound — stays for the process lifetime*. Without `name` it clears all non-recipe skills; the tool description steers the model to named clears — clean up a finished phase, not blanket-delete the state of the user.

**Delimitation from §4c.** §4c regulates the *implicit* auto trigger path: Arthur's trigger match must not deactivate user-explicit skills. A deliberate `skill_clear` call is an *explicit* control path and follows the same rule as the user surface — everything except recipe-bound is clearable. A sharper boundary by activation source (`activatedBy: user|agent`) is a deliberately open point (§15).

**Why a clear tool for the agent.** `turn` skills clean themselves up. A sticky skill that the agent activated itself holds its body in the system prompt every following turn and its tools in the whitelist. If the phase that justified it is over, the agent should end it instead of dragging the context along — the same hygiene that the user applies with `/skill clear`.

### 4f. Categories (`category:` + `_vance/config/skill_categories.yaml`)

The skill panel of the web UI and later pickers group the LIST results by the `category:` front matter field — the same concept as the recipe picker ([recipes.md](recipes.md) §6e). Parts involved:

- **`SkillCategoriesService`** (brain) reads `_vance/config/skill_categories.yaml` via `DocumentService.lookupCascade` — `<project>/…` → `_vance` tenant document → bundled resource — the same cascade level via which every skill is resolved. Without a project in scope (hub chat), as everywhere, `SkillLoader.effectiveProjectId` falls back to `_tenant`.
- **Sorting server-side, in the `process-skill` LIST:** **(1)** category group — documented categories in doc order, then undocumented categories alphabetically, skills without `category` last — **(2)** within `title || name`, case-insensitive. The response (`ProcessSkillResponse`) carries the list flat plus the `categories` metadata; the client groups by key by first occurrence and trusts the server sorting — no second round trip.
- **Open locale definition:** every entry is `{ id, title: { <lang>: <text> } }`. The server never resolves a locale; the client chooses by UI language with fallback chain `title[locale] || title[<base-lang>] || title.en || humanized id` (`code-read` → "Code Read").
- **Neither complete nor mandatory.** Categories that the document does not name appear anyway (alphabetically behind the documented ones); a missing document means alphabetical group order without labels; skills without `category` form the last "More" group. A malformed document is logged and ignored (fail-open) — a broken config file must not keep anyone from the skill listing.
- **Pure display metadata.** `category` controls only the discovery display: activation, auto trigger, spawns and tool whitelists never read the field; `/skill <name>` continues to accept all skills independent of any category.

### 4g. Activation level: `activation:`, recipe relevance, override doc and "Available skills"

The level is **configuration** and answers the question *how is this skill offered here?*
It arises from two sides that need not know each other
(planning/archive/skill-activation-levels.md §7):

- **Recipe → relevance.** `relevantSkills` (§7e) says which skills make sense for the recipe.
  What it does not select is `hidden` on processes of this recipe. If the field is missing, everything is relevant.
- **Skill → level.** `activation:` says how the skill appears *if* it is relevant —
  overridable via override doc (below).

Effective level = `hidden` if the recipe does not select the skill or its mode is `hidden`;
otherwise the mode. Computed at **one** place (`SkillLevelResolver`) that all consumers read from.
The recipe never raises a level — it only filters.

| Level | Skill panel | Word trigger | List "Available skills" | deliberately activatable |
|---|---|---|---|---|
| `hidden` — not sensible | hidden, visible via toggle | – | – | yes |
| `manual` | visible | – | – | yes |
| `trigger` — word | visible | **yes** (`triggers:` provides the patterns) | – | yes |
| `agent` — AI | visible | **no** — the model decides | **yes** | yes |

"Deliberately activatable" means: `/skill`, ▶ in the panel, `skill_activate`/`skill_fire`, `defaultActiveSkills`
work on **every** level — the level is no right. Locked are only `enabled: false` (hard
kill switch) and skills outside the recipe whitelist `allowedSkills`. The active state on the process
(`ActiveSkillRef`) is an **axis of its own**: an active skill stays active and visible in the panel,
even if it is `hidden` in the context.

**`agent` switches off the triggers.** With `agent` the model decides based on the list whether the skill
fits; a word hit would preempt this decision. A `triggers:` block stays valid and
takes effect as soon as the level (e.g. via override) is `trigger`.

**Derivation with a missing field:** `triggers:` present → `trigger`, otherwise → `manual`. The bundled
coding skills declare `activation: agent` (exception: the macro `commit-message`, `manual`),
`design-blueprint` likewise; `hidden` suits experimental or internal skills.

**Override doc** `_vance/config/skill_activation.yaml` — map `name → mode`:

```yaml
skills:
  code-review: agent
  typescript-style: hidden
```

Values: `hidden | manual | trigger | agent`. The override changes the **mode**, not the relevance —
a user cannot permanently show a skill hidden in the recipe, only see it via toggle and
deliberately activate it.

- **Merge per entry** over the tiers `_tenant` → project → `_user_<login>`: for every skill the
  innermost entry wins; skills that no document names keep their front matter/derivation mode.
  Deliberately different from skill cascade and categories doc (whole document, first hit): this document
  is a list of independent single decisions — its whole purpose is to override a field
  without forking the SKILL.md.
- **Reading fail-open** (malformed tier is logged and skipped), **writing strict**: a malformed
  existing document is not overwritten — the rewrite would discard its entries. An
  override for a skill that does not resolve in the scope is refused (a typo would otherwise look like
  success).
- **Cache:** parsed tier documents per `(tenant, project)` in RAM, invalidation via
  `RoutedDocumentChangedEvent` (`SkillActivationDocumentListener`), 60 s TTL as a net.
- **Runtime effect:** from the next turn (compose time) — on trigger matching and the context list;
  also in running processes. The same applies to recipe edits on `relevantSkills` (resolution per turn).

**Effect on the agent:** no lock — `skill_activate`/`skill_fire` follow only `enabled` and the
recipe whitelist. The auto trigger matcher arms exclusively skills with effective level
`trigger`. It runs before the skill resolve of every turn in all skill-capable engines: Arthur, Eddie,
Ford, Frankie (incl. `TrillianWorkerEngine`), Nutrimat and Wowbagger (there only on real
user input, never on pool wakeups).

**List "Available skills"** (all skill-capable engines with tool loop — Ford, Frankie, Arthur, Eddie, Nutrimat, Wowbagger):

- A system prompt section of its own directly behind the active skills section — both change together,
  one cache break instead of two:

  ```
  ## Available skills — activate with the skill_activate tool

  - code-review: Review the current code changes for correctness, security and quality
  ```
- Under the heading stands an action line: if a skill fits the task, activate it before starting work.
  If at least one skill stands in the list, `skill_activate` is **in the manifest** in this turn
  (`SkillTurnSupport.turnTools`) — as a deferred pool tool it would be invisible in engines without
  discovery block (Ford, Frankie), and the model could not follow the list.
- A skill is included if its **effective level is `agent`** — mode `agent` and selected as relevant by the
  recipe of the process (§7e). The list is pure discovery — it activates
  nothing.
- **Active skills drop out** — offering something that is already running makes no sense.
- Line = **name + description** (title if the description is missing), never the body. Stable
  name sorting, so that equal skill sets render byte-identically.
- Gates: `enabled`, cascade dedup, `allowedSkillsOverride` whitelist.
- Cap (`MAX_ADVERTISED = 12`): the section ends with "+M more — use how_do_i", never silently cut off.
- **Not** in the tool description of `skill_activate` (static, but scope-dependent set); the
  static description text points to the section. Single-shot surfaces (LightLlm) get no
  advertising — there the **composition** applies instead ([light-llm-service](light-llm-service.md) §2a).

**`how_do_i`** continues to find `hidden` skills (deliberate search), but ranks them per call into
a closing section "Hidden skills" of its own behind everything that makes sense in the process
([how-do-i.md](how-do-i.md)); the cached catalog stays process-independent.

**Surfaces for the mode change** (§3.5 of the plan):

| Surface | Form |
|---|---|
| foot | `/skill mode <name> hidden\|manual\|trigger\|agent [user\|project\|tenant]` — `mode` is the third reserved subcommand word next to `list`/`clear` (a skill named `mode` is reachable only via panel/`skill_activate`); `/skill list` shows the level column, with recipe hiding as `→ hidden(recipe)` |
| Web UI | `/skill mode …` in the composer (both hosts) + level dropdown (four values) per skill in the panel detail modal (writes the **USER tier** override; origin hint author vs. own override, hint "not relevant for this recipe"). The panel lists **process-related** (`ProcessSkillResponse` → `SkillSummaryDto.relevant`): badge shows the effective level, `hidden` skills are collapsed behind the toggle "Show hidden (N)" (per-viewer preference in the browser) |
| REST | `POST /brain/{tenant}/skills/{name}/activation` (`SkillModeRequest { mode, scope }`) — scope configuration **without process relation**, therefore no `process-skill` command; F1 enforcement at the document source. The answer names the **effective** mode — if an inner tier overrides the written entry, it says so |

---

## 5. Loading in the engines

An active skill takes effect at lane turn time at three places. **All** skill-capable engines are involved: `Ford`, `FrankieEngine` (incl. `TrillianWorkerEngine`), `Arthur` and `Eddie` (both via `StructuredActionEngine`), `WowbaggerEngine` and the Nutrimat natures (`AbstractNutrimat`). Engines without a chat loop of their own with tools (Benjy, Marvin, Zaphod, Vogon, Slart, Jeltz, Agrajag, Hactar, Zem) carry no active skills — Benjy stages compose stage skills per recipe (§7, [benjy-engine](benjy-engine.md) §4); **Wonko** (LightLlm, no tool loop) composes into **every** model call the skills chosen via recipe param `skills` (names, `@label`, `!` exclusion — grammar of `relevantSkills`) plus those activated on the process; non-composable ones are named once per run with reason in the report (`WonkoSkills`); the others reach skills via their Ford/Frankie workers. The common entry is `SkillTurnSupport` in `vance-brain/.../skill/` — cascade resolve of the `activeSkills`, prompt section, tool union at one place, so that the engines do not drift apart.

### 5a. System prompt

Before the LLM call the engine assembles the system prompt from:

```
[1] Engine default prompt (Ford.SYSTEM_PROMPT)
[2] Recipe promptPrefix (APPEND/OVERWRITE per promptMode)
[3] Active skills, in activation order:
       --- Skill: <name> ---
       <description>
       <promptExtension>
       --- Reference-Doc: <title> ---
       <content>     (for every SkillReferenceDoc with loadMode=INLINE)
[4] "## Available skills" — advertising cards (§4g), directly behind [3]:
       - **<name>** — <title>: <description>   *(active)*
       (only skills with effective mode `agent`, never the body;
        no message if nothing is advertised)
```

The merging happens in `SkillPromptComposer` (`vance-brain/.../skill/`), called via `SkillTurnSupport.composeSection(process, skills, pebbleContext)`. The section is a **separate** system message, so that a skill activation does not break the cache marker of the static prompt prefix. The advertising section [4] (`SkillTurnSupport.advertiseSection`) stands directly behind it — both change together, one cache break instead of two; active ones are **marked** in it, not filtered out (details §4g).

Every body is rendered per skill with **its** arguments (`args` from `ActiveSkillRefEmbedded.args`, bound via `SkillArgumentBinder`) — two skills active in the same turn do not see each other's arguments. A skill with broken Pebble or arguments that no longer bind is skipped with `WARN`; the others compose normally.

### 5b. Tool whitelist

The tool pool results from:

```
allowed = (engine.allowedTools()
            ∪ recipe.allowedToolsAdd)
            \ recipe.allowedToolsRemove
            ∪ ⋃ skill.tools (for every active skill)
```

The union is passed to the `ContextToolsApi` of the turn (`withAdditional`) — not only to the spec list, because the action loop dispatches tool calls via the same surface; an advertised but not allowed tool would be rejected on the call.

A `lifecycle: shot` skill contributes **no** tools — it never registers. Whoever needs additional tools for a task: `turn` (default).

Skills can **only add** tools, not remove. If a recipe removes a tool `tool_x` from the whitelist, but a skill explicitly demands `tool_x`, **skill wins** (tool is available). Rationale: a skill that runs without its required tool is broken — recipe restrictions should not silently break skills.

### 5c. Reference docs

`INLINE` docs are hooked into the system prompt (see §5a). `ON_DEMAND` docs are reloaded lazily via the tool `skill_reference_doc(skill, title)` — not in v1.

### 5d. Storage location of the active skills

`ThinkProcessDocument` gets a new field:

```java
private List<ActiveSkillRef> activeSkills;   // serialized in Mongo

record ActiveSkillRef(
    String name,
    SkillScope resolvedFromScope,    // where it was found
    boolean oneShot,                  // --once flag
    boolean fromRecipe,               // from recipe.defaultActiveSkills
    Instant activatedAt,
    @Nullable String args             // raw invocation rest (§2b)
) {}
```

On the next turn Ford reads `process.getActiveSkills()`, resolves each via the scope (cache per turn) and merges them as above. One-shot skills are removed from the list after the turn.

---

## 6. Slash command `/skill`

### 6a. Client side (vance-foot, later web UI)

Both clients implement `/skill` as a slash command. In vance-foot via a new `SkillSlashCommand` (bean, `SlashCommand` interface) in the directory `vance-foot/src/main/java/de/mhus/vance/foot/command/`.

**Subcommands:**

| Input | Output action |
|---|---|
| `/skill <name> [args...]` | `ProcessSkillRequest{ command=ACTIVATE, skillName, args, oneShot=false }` |
| `/skill <name> --once [args...]` | `ProcessSkillRequest{ command=ACTIVATE, skillName, args, oneShot=true }` |
| `/skill <name> --sticky [args...]` | `ProcessSkillRequest{ command=ACTIVATE, skillName, args, sticky=true }` — holds a `turn` skill beyond its turn |
| `/skill list` | REST call `GET /brain/{tenant}/skills/active` + `GET /brain/{tenant}/skills/effective` (no round trip through the engine) |
| `/skill clear` | `ExternalCommand("skill.clearAll")` |
| `/skill clear <name>` | `ExternalCommand("skill.clear", { name })` |

The rest of the line goes **exclusively** as `ProcessSkillRequest.args` to the brain — the client sends **no** follow-up message of its own. The client cannot know whether the skill declares `arguments:`; the server decides (§2b) and in the non-consume case injects a `UserChatInput` itself with the identity of the user. Before, the client decided that — with the result that Foot sent a follow-up message and the web UI silently discarded the rest of the line.

### 6b. Server side (vance-brain)

The `ProcessSkillHandler` (WebSocket message `process-skill`) enforces the permission, serializes the mutation onto the process lane and calls `SkillSteerProcessor`, which either:

- atomically updates the `activeSkills` list of the process (`MongoTemplate.findAndModify`), or
- on listing operations answers directly, without an engine turn.

**Important:** the slash command is a **structured SteerMessage**, no text. The LLM does not see the activation as user input — on the next turn it sees only the extended system prompt. So `/skill foo bar baz` is not interpreted as a question to the LLM, but as a control signal.

### 6c. Auto-complete

vance-foot uses a JLine 3 completer that fills `/skill <TAB>` with names from `SkillResolver.listAvailable(scope)`. The web UI uses a `<VSlashCommandPicker>` analogously (see `web-ui.md` §7).

---

## 7. Composition with recipes

Recipes control skills on three axes — *which skills are active from spawn*, *which skills make sense here* and *which skills may become active at all*. Schema detail in [recipes.md](recipes.md) §6c; here the skill view.

| Recipe field | Type | Meaning for skills |
|---|---|---|
| `defaultActiveSkills` | `List<String>` | Exact skill names — written at spawn onto `process.activeSkills` as sticky `fromRecipe=true`. A `@label` or `!` entry is a parse error here: activation is always a named decision |
| `relevantSkills` | `List<String>?` | Names, `@label` selectors and `!` exclusions (§7e): which skills make sense for the recipe. Non-selected ones are `hidden`; selected ones appear on the level that the skill itself declares (§4g). If the field is missing, everything is relevant; `[]` = nothing. Nothing is activated |
| `allowedSkills` | `List<String>?` | Whitelist. If set, only these skills may ever become active — trigger match, default active, `/skill`. Snapshot as `process.allowedSkillsOverride` |

### 7a. Spawn behavior

`RecipeResolver.applyDefaulting(...)` passes both fields on to the `AppliedRecipe`. `ThinkProcessService.create(...)`:

1. Converts `defaultActiveSkills` names into `ActiveSkillRefEmbedded` entries (`fromRecipe=true`, sticky, `resolvedFromScope=RESOURCE` as default — engines re-resolve on the turn)
2. Persists `allowedSkills` as `Set<String>?` onto `allowedSkillsOverride` — snapshot. Later recipe edits do not affect the running process

**Validation at recipe parse:** if `allowedSkills` is set, `defaultActiveSkills ⊆ allowedSkills` must hold — otherwise `IllegalStateException` in `RecipeLoader.parse`.

### 7b. Whitelist filter in the activation path

Three activation paths respect `process.allowedSkillsOverride`:

| Path | Behavior for a skill outside the whitelist |
|---|---|
| `/skill <name>` (user explicit) | `SkillSteerProcessor.activate` throws `SkillNotAllowedByRecipeException` ("Skill 'foo' is not allowed by recipe 'analyze'") |
| Trigger match (future, [§4a](#4a-implicit-auto-trigger-by-conversation-engine)) | `listAvailable` is filtered to the whitelist before the match — trigger skills outside are invisible |
| `defaultActiveSkills` at spawn | Already validated at recipe parse — the recipe could not even be loaded |

A `null` whitelist means "no restriction" (today's behavior). An empty list `[]` means "lockdown — no skill ever active".

### 7c. Lock semantics

| Recipe lock | User `/skill clear` | Trigger match | User `/skill <name>` |
|---|---|---|---|
| `locked=false` | allowed (also fromRecipe skills) | allowed | allowed |
| `locked=true` | only skills that do NOT come from the recipe | allowed (additive, in whitelist) | allowed (additive, in whitelist) |

Recipe-bound skills (`fromRecipe=true`) are a default — they are active because the recipe needs them. The user may activate additional ones (if in `allowedSkills`), but not shut down the recipe set if `locked=true`.

### 7d. Conflicts between recipe skills and user skills

If `recipe.defaultActiveSkills = ["typescript-style"]` and the user calls `/skill typescript-style`: idempotent — the existing `fromRecipe=true` entry is retained, no double add. If the user wanted the same skill as one-shot, the `oneShot` flag flips (sticky stays sticky on conflict — recipe author intent wins).

Cascade resolution: activation is done against the cascade visibility of the process (`SkillScopeContext` from tenant + project + user). The recipe default skill `typescript-style` resolves at spawn time against the cascade — if a project override exists, it wins. The recipe fixes only the name, not the source.

### 7e. Relevance per recipe (`relevantSkills`) — which skills make sense here

`relevantSkills` says which skills **make sense** for the recipe. A recipe author does not know all skills when
writing — they say *which kind* of skill fits; the skill says with its tag "I
can contribute to `coding`" and with `activation:` *how* it is then offered (§4g). Neither side
needs to know the other.

| Entry | Meaning |
|---|---|
| `@label` | every skill whose `tags:` carry the label (trim + case-insensitive) |
| `name` | exactly this skill |
| `!@label` / `!name` | Exclusion — beats every inclusion |

- **Field missing → everything relevant** (backward compatible for the many recipes without skill relation).
- **Only exclusions → base "everything":** `["!@coding"]` = everything except the coding group. That is the
  form for chat recipes: new, untagged tenant skills stay visible there.
- **With inclusions → base "nothing":** `["@coding", "@design"]` = only coding and design group (coding worker).
- **`[]` → nothing relevant**, all skills `hidden`.

**Relevance ≠ activation.** A relevant skill is at most *offered* (level `agent` → list
"Available skills", `trigger` → word activation); a non-relevant one is `hidden`, but stays deliberately
activatable. That is why selectors are allowed only in `relevantSkills` — `defaultActiveSkills` and
Benjy stage skills ([benjy-engine.md](benjy-engine.md) §4) take exclusively exact names; a
`@label`/`!` entry there is a parse error. The former field `advertisedSkills` is a load error
with a pointer to `relevantSkills`.

**Notation collision, field separation:** tool labels (`@write` in `allowedTools*`) and skill labels
(`@coding` in `relevantSkills`) share the `@` notation **in the same recipe file**. The
namespaces are separate, because they are bound to different fields.

```yaml
# Chat recipe (arthur, eddie, discuss) — everything except coding:
relevantSkills: ["!@coding"]

# Coding worker (coding, benjy-do-coding, code-read, python) — coding plus
# design (designer designs are web files that a coding worker builds):
relevantSkills: ["@coding", "@design"]

# Skill — tags itself into the group and says how it appears there:
tags: [coding, review]
activation: agent
```

**Down into the worker recipes.** It is evaluated **per turn** against the recipe of the process (the same
recipe resolution that the tool filter does per turn) and against `SkillResolver.listAvailable` of the
process scope (tenant + project + user). Every process — chat, Ford/Frankie worker, Benjy doer —
gets the relevance of its own recipe; nothing is inherited on spawn. Newly tagged skills and
recipe edits take effect without respawn. The `RecipeLoader` validates only the form (`@`, `!`, `!@` without content
= parse error). A recipe that no longer resolves makes everything relevant (logged) — relevance is
display and must never cost a turn.

**Rules:**

- Gates for the list "Available skills" remain (§4g): `enabled`, not already active, `allowedSkills` whitelist
- An empty group is **no error** — `@no-such-label` selects nothing; the bundled recipes are bound by
  test to bundled tags (`BundledSkillsTest`)
- `allowedSkills` itself stays name-based — labels there would make the whitelist dynamic
- Area labels for the bundled skills: `coding`, `design`, `decision`, `writing`, `research`
  (manual `skill-authoring.md`)

**YAML detail:** `@` and `!` are reserved characters in YAML — selectors must be quoted: `["@coding", "!@design", code-review]`.

### 7f. Handing skills along on delegation (`delegation:`, `process_spawn.skills`)

If a process delegates work to a worker (`process_spawn`, Arthur's `DELEGATE`), the worker often needs the guidance that the delegator had for the task — a report format, a debugging procedure. Retelling the one-line description from "Available skills" in the order text does not suffice: format and storage rules get lost in the process (observed in the browser test of 2026-10-13). Two ways, one mechanism:

| Way | Who decides | Behavior |
|---|---|---|
| **automatic** | the skill: `delegation: carry` (default) | Active skills of the delegator go along — incl. `turn` skills of this turn (word trigger, `/skill`, `skill_activate`). Recipe-bound skills and `delegation: stay` stay. **Lenient:** if the worker recipe does not allow a skill (`allowedSkills`), it is skipped with a log line — nobody explicitly demanded it |
| **explicit** | the model: `process_spawn(skills=[…])`, Arthur `DELEGATE.skills` | Names from the own list "Available skills" or the active skills. **Strict:** unknown, disabled or not allowed → the spawn fails with a clear message, the half-created process is closed |

**In the worker** handed-along skills are activated before the first turn, **always sticky** (the worker exists for exactly this task, whatever the `lifecycle`), route `IMPLICIT` (no `action:` turn — the order is the first message; no spawn from here). Implemented centrally in the `SpawnActionExecutor` (`TriggerAction.Recipe.skills` + parent process from the `TriggerContext`) — thereby applies to every spawn path with a parent process, not only for Arthur.

**`delegation: stay`** for skills that concern the conversation itself instead of the work — `decision-frame` (helps the user decide in the chat) is the bundled example. A typo in the value is a load error (silently treated as `carry` it would give a conversation skill to every worker).

Deliberately not: Eddie's `DELEGATE_PROJECT` hands over to a project chat, no task worker — nothing is handed along there.

---

## 8. CRUD via the document editor

Skills are documents — editing therefore runs via the document layer:

- **Tenant-wide skill (`_tenant`):** document subtree with path `_vance/skills/<name>/SKILL.md` in the `_tenant` project.
- **Project skill:** the same path within the respective user project.
- **User skill:** the same path within the per-user `_user_<login>` system project.
- **Reference files:** sibling paths under the same skill directory (`skills/<name>/references/checklist.md` etc.) in the **same project** — not resolved via the cascade.
- **Rollback to default:** delete SKILL.md → the next lookup falls back to the next outer cascade level.

There is no dedicated skill REST controller any more. Who may do what comes from the document ACL model, once defined. The document paths themselves carry the visibility — a user skill lies in the `_user_<login>` project and is thereby by definition visible only to this user (another user has no access to the project).

---

## 9. Bundled skills

Bundled skills lie as directories under `vance-brain/src/main/resources/vance-defaults/_vance/skills/<name>/`:

```
vance-defaults/_vance/skills/
  code-review/
    SKILL.md             # front matter (YAML) + markdown body
    references/
      checklist.md       # ReferenceDoc 1
      patterns.md        # ReferenceDoc 2
  typescript-style/
    SKILL.md
```

`SKILL.md` format (the same on every cascade level — also in Mongo documents in `_tenant` / project / `_user_<login>`):

```markdown
---
title: Code Review
version: 1.0.0
description: Use when user asks to review PRs, diffs, or code changes
tags: [code, coding, review, quality]
triggers:
  - type: KEYWORDS
    keywords: [review, diff, PR, pull request]
  - type: PATTERN
    pattern: "look.*(diff|PR|change)"
tools:
  - file_read
  - shell_exec
referenceDocs:
  - file: references/checklist.md
    title: Review Checklist
    loadMode: INLINE
  - file: references/patterns.md
    title: Common Patterns
    loadMode: INLINE
---

# Skill body (= promptExtension)

You are in code review mode. Your task:
- ...
```

The markdown body **after** the front matter is the `promptExtension`. Reference doc files are separate, because they can get large.

**Pebble templating:** the body is sent at compose time through the same `PromptTemplateRenderer` that renders recipe `promptPrefix` and engine default prompts. The render context is identical (`tier`, `model`, `provider`, `mode`, `profile`, `recipe`, `engine`, `lang`, `params`) — see [recipes](recipes.md) §5. Thereby a skill can hold tier, mode or provider-specific variants within its body (`{% if tier == "small" %}…{% endif %}`), instead of writing two skills per variant. Reference doc content is **not** rendered — docs are author-controlled data, no templates, and literal `{% %}` text in a doc file must pass through unchanged. Skills with a Pebble syntax error are skipped with a `WARN` log; other active skills compose normally.

`BundledSkillRegistry` parses at boot:
- Iterates `classpath:vance-defaults/_vance/skills/*/SKILL.md`
- Parses front matter (SnakeYAML) + body
- Loads referenced reference doc files from the **same layer** as the SKILL.md
- Validates (`<name>` matches directory, `triggers`/`tools` well-formed)
- Parse errors on a single skill are logged and skipped — the brain continues to start, defective skills are invisible in `recipe_list`/`/skill list`.

---

## 10. Service API

`SkillLoader` in `vance-brain/.../skill/` is the sole source:

```java
public Optional<ResolvedSkill> load(
    String tenantId, @Nullable String userId,
    @Nullable String projectId, String name);

public List<ResolvedSkill> listAvailable(
    String tenantId, @Nullable String userId, @Nullable String projectId);
```

`SkillResolver` is a thin facade:

```java
public Optional<ResolvedSkill> resolve(SkillScopeContext ctx, String name);
public List<ResolvedSkill> resolveAll(SkillScopeContext ctx, List<String> names);
public List<ResolvedSkill> listAvailable(SkillScopeContext ctx);
```

`SkillScopeContext` is a record `(tenantId, userId, projectId)` — analogous to `ToolInvocationContext`, only stripped for skill lookups.

`ResolvedSkill` additionally carries `source: SkillScope` (USER/PROJECT/VANCE/RESOURCE), so that UI/logging can display the origin.

---

## 11. Data sovereignty

`SkillLoader` is the only place that materializes skills — it calls `DocumentService.lookupCascade` and `findByPath`, nobody else does that for skill paths. Other services call `SkillResolver.resolve(...)` / `listAvailable(...)`. The convention is hard, per CLAUDE.md.

---

## 12. DTOs (vance-api)

With the `@GenerateTypeScript` annotation for web UI generation:

| Class | Purpose |
|---|---|
| `SkillScope` | Enum (USER/PROJECT/VANCE/RESOURCE) — cascade source of a resolved skill |
| `SkillTriggerDto` | Trigger representation (KEYWORDS/PATTERN) |
| `SkillReferenceDocDto` | Reference doc in listing form — title, teaser (`summary`), load mode; the content itself goes via no listing surface |
| `SkillTriggerType` | Enum (PATTERN/KEYWORDS) |
| `SkillReferenceDocLoadMode` | Enum (INLINE/ON_DEMAND) |
| `SkillSummaryDto` | Complete read-only view for pickers (`process-skill` LIST): identity, tags, category (§4f), **effective activation mode + source + override tier** (§4g), auto trigger, lifecycle (`turn`/`sticky`/`shot`), tools, manual paths, arguments, reference docs, scripts, activate/deactivate sequences. The prompt body deliberately does not belong to it — that goes via the document editor |
| `SkillArgumentDto` | Declared invocation argument (§2b) — field shape identical to `ScriptParamDto` (one author schema) |
| `SkillScriptDto` / `ScriptParamDto` | Skill script descriptor (§13) including parameter contract for the virtual tool |
| `ActiveSkillRefDto` | Active skill reference in the process — for UI badge rendering; `fromRecipe` marks recipe-bound entries that a user clear does not remove (§7a) |
| `SkillActivation` / `SkillActivationSource` | Activation mode (`manual`/`trigger`/`agent`) and provenance of the effective mode (front matter/derived/override — §4g) |
| `SkillModeScope` / `SkillModeRequest` / `SkillModeResponse` | REST write path `POST /brain/{tenant}/skills/{name}/activation` (§4g): target tier (user/project/tenant), request `{ mode, scope }`, answer with the **effective** mode |
| `SkillCategoryDto` | Category metadata from `_vance/config/skill_categories.yaml` (§4f): normalized `id` + open `title` locale map. Sent along only in the LIST response of `ProcessSkillResponse` — sorting aid, no registry |

---

## 13. Skill scripts (phase plan)

A skill can **bring its own JavaScript snippets**. Unlike the external tools referenced in `tools`, scripts are part of the skill subtree — they are versioned, activated and pinned to the same cascade level as the SKILL.md.

### 13.1. Schema (phase 1 — data model, not yet implemented in the SkillLoader)

In the skill subtree:

```
skills/<name>/
  SKILL.md
  scripts/
    fetch-diff.js       — one file per script
    post-comment.js
```

The front matter lists the scripts:

```yaml
scripts:
  - name: fetch-diff
    target: BRAIN
    file: scripts/fetch-diff.js
    params:
      - name: range
        type: string
        description: Git range for the diff.
        required: true
  - name: post-comment
    target: FOOT
    file: scripts/post-comment.js
```

The optional `params` block declares the input parameters of a script (see §13.7). Several scripts per skill are explicitly allowed — a skill bundles thematically related operations ("PR review" with `fetch_diff`, `lint`, `post_comment`). Lookup for the script files runs via the same sibling reader as ReferenceDocs (same layer, no cross-layer lookup).

### 13.2. Trigger model

**Primary mode (phase 2):** script = tool. When a skill is active (via recipe, auto trigger or `/skill`), the engine lifecycle registers per script a virtual tool in the tool loop of the turn. Convention: `skill_<skillname>__<scriptname>`. The LLM decides as with any other tool when to call it. On deactivating the tool goes away again.

Skill triggers (PATTERN/KEYWORDS, §4) explicitly trigger **no** script — triggers decide about activation of the skill, the LLM tool loop decides about script calls. Cleanly separated.

### 13.3. Place of execution

| `target` | Engine | Purpose |
|---|---|---|
| `BRAIN` | `JsEngine` (brain, GraalJS/Rhino) | Server-side operations — workspace files, memory, other brain tools, REST calls. |
| `FOOT` | `ClientJsEngine` (Foot CLI, GraalJS/Rhino) | Client-side operations on the user machine — local FS, local subprocess, editor integration. The brain sends script + args via the WS connection; the Foot evaluates and sends the result back. |

`BRAIN` and `FOOT` use the same sandboxed GraalJS (`allowAllAccess(false)`) — no Java interop, no automatic FS access. **What the script can do is decided via injected host bindings** (see §13.4).

### 13.4. Host bindings — the trust boundary (phase 3, deferred)

Today the JS sandbox is narrow: pure compute, no project context. For scripts to do useful things, the engine lifecycle has to inject a `vance` global into the GraalJS context per call. The final surface is part of the phase 3 implementation; proposed sketch:

```js
// in the script
const diff = vance.tool('git_diff', { range: 'HEAD~1' });          // call brain tool
vance.documents.write('reports/diff.md', diff);                    // brain only
// Result = value of the last expression (no top-level `return` — that would be a SyntaxError)
({ lines: diff.split('\n').length });
```

Proposed surface (brain):

| Binding | Purpose |
|---|---|
| `args` | Input parameters from the LLM tool call (JSON object) |
| `vance.tool(name, params)` | Synchronously call another registered brain tool — re-entrancy depth limited |
| `vance.documents.read/write/list/delete(path)` | Project documents — project-bound, authorization via the caller |
| `vance.context()` | Active process/skill/recipe metadata (read-only) |
| `vance.log(level, msg)` | Trace logging into the skill output |

Proposed surface (Foot):

| Binding | Purpose |
|---|---|
| `args` | as brain |
| `vance.tool(name, params)` | Client tool from the Foot tool set (e.g. local filesystem tools) |
| `vance.fs.read/write/list/delete(path)` | Local FS, scoped to the Foot working dir of the user |
| `vance.exec(cmd, args)` | Local subprocess execution — if at all, then with explicit user approval |
| `vance.log(level, msg)` | Identical to brain — output lands in the brain trace |

Sandbox boundary: what is not exposed via `vance` the script cannot do. Open points (sub-spec): re-entrancy limit, approval flow for `vance.exec`, timeout semantics, quota.

### 13.5. FOOT routing (phase 3, deferred)

On calling a script with `target=FOOT`:

1. The brain serializes `{ skillName, scriptName, args }` into a WS frame `process-skill-script-execute`.
2. The Foot receives, evaluates in `ClientJsEngine` with local bindings, sends the result back.
3. The brain passes the result as a tool result to the LLM loop.

Requires an extension of the client protocol (see `client-protocol-extensibility.md`). Until phase 3 is implemented, the brain can be configured to answer FOOT scripts with "ERROR: foot routing not implemented".

### 13.6. Phase state

| Phase | Content | State |
|---|---|---|
| 1 | Data model (`scripts` field, DTOs, embedded), editor UI with JS CodeEditor | implemented |
| 2 | Skill-as-tool mounting (engine lifecycle registers scripts as tools in the loop) | open |
| 3 | Host bindings (`vance.*` surface), sandbox tightening, quota | open |
| 4 | FOOT routing (WS protocol extension) | open |

In v1 (phase 1) the `scripts` field is only **stored and edited** — the engine lifecycle ignores it. That is intentional: editor and data model stand, the runtime contract is not rushed.

### 13.7. Script param schema

A script entry can declare its input parameters in a typed way:

```yaml
scripts:
  - name: greet
    target: BRAIN
    file: scripts/greet.js
    params:
      - name: name
        type: string
        description: The person to greet.
        required: true
```

| Field | Type | Required | Meaning |
|---|---|---|---|
| `name` | `String` | yes | Parameter name — the key that the LLM passes and that the script reads from `args` |
| `type` | `String` | yes | JSON schema primitive: `string`, `number`, `integer`, `boolean`, `object`, `array` |
| `description` | `String` | no | Description visible to the LLM |
| `required` | `Boolean` | no (default `false`) | Whether the LLM must supply the parameter |

`SkillScriptTool.paramsSchema()` renders the declaration into the JSON schema of the virtual tool: per entry a `properties` property with `type` (+ `description`), `required` parameters land in the `required` array. `additionalProperties` stays `true` — scripts may continue to read undeclared optional args. Without a `params` block the tool stays **free-form** (empty `properties`, `additionalProperties: true`) — the script then makes its own shape checks. The use of the declaration: even weaker models get an explicit, typed parameter list instead of only the prose in the skill body — otherwise they call the tool with empty args and the script falls back to its literal defaults.

---

## 14. Visibility & administration

| Scope | Who can read | Who can write |
|---|---|---|
| `RESOURCE` | all | only code commit (resource file under `vance-defaults/_vance/skills/`) |
| `VANCE` | all tenant users | tenant admin via document editor in the `_tenant` project |
| `PROJECT` | all project members | project admin via document editor in the respective project |
| `USER` | only the owner | only the owner via document editor in the `_user_<login>` project |

Authorization comes from the document ACL model — the document editor decides who has write access to which project, and thereby indirectly who may edit skills on which cascade level. A user skill lies in the `_user_<login>` project and is thereby by definition writable only for this user; another user has no access to the project.

---

## 15. Open points

- **Auto trigger language.** Today regex + keyword matching. If implicit detection works badly: a downstream LLM call ("which skill fits?") as a second stage — separate spec.
- **Skill marketplace.** Sharing between tenants is not planned in v1. If it is: extra scope `PUBLIC` with its own sync mechanism.
- **Versioning.** Today manual `version` strings, no migration. With breaking changes the user has to clean up themselves.
- **Reference doc `ON_DEMAND`.** v1 is all `INLINE`. `ON_DEMAND` needs a new tool `skill_reference_doc(skill, title)` and changes the token balance dynamically — to be tackled separately.
- **Recipe `skills` lock granularity.** Today `recipe.locked=true` locks *all* recipe skills atomically. If finer is needed (individual ones removable): `recipe.skillLocks: [name]` as a later extension.
- **Skill telemetry.** Which skills were activated how often (implicit/explicit), with what success? We need that as soon as the list grows — separate spec.
- **Argument grammar.** v1 is positional (§2b). `k=v` / flags only when a concrete need exists — then together with the `//` command surface ([engine-commands](engine-commands.md) §42), not as a dialect of its own.
- **Argument form in the web UI.** The declaration (`arguments:`) already carries everything a form needs (name, type, description, required) — the skill picker does not render it yet. A round of its own, the same form engine as wizards/setting forms.
- **`lifecycle` names.** `shot` (control plane/turn) and `oneShot`/`turn` (prompt plane, 1 turn) sound similar with completely different meaning. A rename (`shot` → `macro`) would be clearer, but is anchored in docs/tests/bundles — only with a deprecated alias and in a step of its own.
- **Models use the list differently.** With `skill_activate` in the manifest and the action line, `deepseek-v4-pro` (Frankie, `coding`) activates reliably on explicit request, but not by itself for a fitting task without a hint; `default:fast` (Ford, E2E) does. Further prompt tuning in the engine prompt, if necessary.
- **Activation source (`activatedBy`).** `skill_clear` (§4e) today follows the same rule as the user surface: everything except recipe-bound is clearable. A sharper boundary would be an `activatedBy: user|agent` marking on `ActiveSkillRefEmbedded` that lets the agent clear only its own activations. Needs schema change + migration — only if in practice the agent cleans away user-wanted skills.
