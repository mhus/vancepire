# Vancetope — Prompts and Manuals

> How engine and recipe prompts stay compact: capabilities, how-tos and domain knowledge lie in **manuals** that the LLM loads on demand via `manual_read('name')`. The prompt names only **what exists** and **when to load it**, not the content itself.
>
> This spec defines the convention — manual anatomy, prompt hook notation, when to split, engine vs. skill scope. It applies to **all** engines (Arthur, Eddie, Ford, Marvin, Vogon, Slartibartfast, …) and all skills (`repos/vance-kits/`).
>
> See also: [recipes](recipes.md) | [skills](skills.md) | [arthur-engine](arthur-engine.md) | [eddie-engine](eddie-engine.md) | [tool-availability](tool-availability.md)

---

## 1. Problem and principle

**Problem:** engine prompts grow linearly with every new capability. Three hard effects:

1. **Token cost linear** — every turn pays the full prompt. Even if the respective capability is irrelevant in 99% of the turns.
2. **Attention dilution** — empirically, from ~5–8k tokens of system prompt the instruction-following quality falls ("lost in the middle"). More rules → less reliable compliance with the important ones.
3. **Maintainability** — every new capability means: touch all relevant prompts + doc drift guaranteed.

**Principle:** **lazy loading via manuals.** The prompt contains only stable identity, anti-patterns, tool inventory and **hooks** onto manuals. Manuals are loaded by the LLM on demand via `manual_read('name')`. What is unused in 99 of 100 turns does not belong in the prompt.

**Lesson from the Lisbon incident** (2026-05-26, Arthur told the user "I cannot embed images" although the web UI renders markdown images out of the box):

The bug was not "capability missing", but "capability was not described in the prompt — and there was no manual that the model could have consulted". Instead of extending the Arthur prompt by 30 lines of "how to embed images", we write a manual + hook. Three advantages: future capabilities follow the same pattern, the prompt stays small, the knowledge lives thematically by itself.

---

## 2. Layered picture

We have **four** layers of how LLM context arises. Each has a clear purpose:

| Layer | What is in it | When fed in | Optimized for |
|---|---|---|---|
| **Prompt** | identity, anti-patterns, tool inventory, action schema, manual hooks | every turn | stable, fixed rules |
| **Manual** | how-tos, capability details, domain conventions, examples | LLM calls `manual_read('name')` | thematically focused, compact |
| **RAG** | project documents, memory learnings (later) | semantic match on content | unlimited scaling, user-generated content |
| **User memory** (Eddie) | facts about user & session | every turn (small, fixed) | user-specific context |

**What belongs where?**

- **Prompt:** rules that apply to **every** turn and that the model cannot derive on its own (identity, validation schema, duty to act).
- **Manual:** capability-specific "how to do X" that is relevant only in **some** turns.
- **RAG:** user content that the LLM never has to know by heart.
- **User memory:** facts about *this* user that can be relevant in every turn.

**Rule of thumb:** if a prompt section describes >5 lines of capability detail and is not needed in a majority of turns → out of the prompt, into a manual + hook.

---

## 3. Manual anatomy

**File format:** plain markdown. Optionally up front a **manual header** — a simple key-value block between `---` lines. The header is **not YAML**: no YAML parser needed, no lists, no quoting, no nested objects. One line per field, `key: value`. Pure metadata (not for runtime configuration), but read by discovery (`how_do_i`) and the LoRA training set generator.

**Header fields:**

```markdown
---
audience: eddie
triggers: keyword1, Schlüsselwort, kw2, …
summary: One-line description of the topic.
requires-tools: research_investigate, web_fetch
requires-capabilities: workspace
---
```

- **`audience:`** — engine name (`eddie`, `arthur`, …) if the manual makes sense only for a specific engine. **Missing** is the default and means "applies to all engines". Engine-specific manuals (e.g. under `eddie/manuals/`) should also carry the marker so that training/doc pipelines find it machine-readably — the folder convention alone is not reliable.
- **`triggers:`** — bilingual keyword list (German + English), comma-separated. Used by the discovery service as a routing hint; the more precise, the less often the wrong manual is loaded.
- **`summary:`** — one line on what the manual covers. Shown in the source list (`how_do_i` catalog) — when the LLM has to decide which manual to load, it reads only the summary, not the whole file.
- **`requires-tools:`** — comma-separated tool names. Optional. If set, `how_do_i` hides the manual from suggestions/catalog as soon as **one** of the tools is not in the engine allow set of the calling worker. Missing = "fits everywhere". Example: a manual about `research_*` workflows carries `requires-tools: research_investigate, research_search` — engines without research tools do not see it at all.

- **`requires-capabilities:`** — comma-separated capabilities **of the pod** (`ToolCapabilities`, today only `local-exec`). Optional. If one of them is missing (e.g. `vance.exec.isolation.strict=true`), the manual is neither in `manual_list` nor in the `how_do_i` catalog, and `manual_read` rejects it (`ManualCapabilityGate`). The same source as the tool gate (`PodCapabilities`) — tools and manual disappear together. Unlike `requires-tools` this does not depend on the calling engine: a manual about Python tools stays readable for Arthur, who commissions a Python worker, as long as the pod can do Python.

All fields are **optional**, but expected for new manuals (at least `triggers` + `summary`). Existing manuals without a header are legacy — catch up on the next edit.

**Size discipline:**

- **Target:** under 100 lines.
- **Hard limit:** ~200 lines. Whoever exceeds that **must** split (see §5).
- **Routing overview:** under 50 lines, contains exclusively "if X → `manual_read('Y')`" references.

**Content structure (recommendation):**

```markdown
# <Topic>

<1-2 sentences: what this manual covers, what not.>

## When to use

<1-3 bullet points: concrete triggers/situations.>

## Guide / examples

<The actual content. Concrete examples > abstract rules.>

## Cross-references (optional)

- For X see `manual_read('sibling')`
```

**No** redundant repetition of the hook from the prompt — the hook in the prompt says *when* to load; the manual itself says *what* to do.

---

**Prompt overrides and their management.** The bundled engine prompts lie as
markdown files under `_vance/prompts/<engine>-prompt.md` (plan mode variants
`…-exploring/-planning/-executing`) and are rendered per turn as a **Pebble template**
(`EnginePromptResolver`, tiered cascade: project → `_vance` project → classpath — tenants
shadow the bundled version by name, recipes can swap the paths per process).
The context of the engine is the source of the template variables; there are no pod-global variables any more (`workspaceMode` was dropped with the brain workspace). Pod-dependent paragraphs belong in manuals with `requires-capabilities`, not in prompt templates.
The override tree is managed as the **"Prompts" area** on the settings page
([settings-panel.md](settings-panel.md) §3): a flat, path-based inventory, creating with the
name of the prompt to be overridden, editing in the raw text editor inline. Server-side
the `PromptDocKindHandler` validates: a template syntax error is an **error** — it breaks
the turn, not a fallback; an empty override is a hint — the resolver filters
empty content and the bundled version stays in play.

## 4. Prompt hook convention

Three hard rules for the hook in the prompt:

### Rule 1: tool call syntax exact

In the prompt stands the **concrete call form**, not a prose reference.

| ❌ Weak (model ignores) | ✅ Strong (model calls) |
|---|---|
| "For UI embedding see the embedding manual." | `manual_read('embed-images')` |
| "Consult the manuals on topic X." | "Before answering on X: `manual_read('X')`." |

Rationale: the model sees the exact tool signature and copies it. Prose references vanish in the attention.

### Rule 2: trigger per manual

Every manual in the hook gets one line **when to load**, not *what is in it*. The manual explains itself — the hook is only the triage.

```markdown
- `manual_read('embed-images')` — when the user wants to see images/photos/screenshots
- `manual_read('embed-fences')` — for mindmap, chart, youtube and other inline renderers
- `manual_read('embed-documents')` — when linking own project documents
```

### Rule 3: catch anti-pattern / negation explicitly

If a manual addresses a failure mode that the model **frequently** runs through, forbid it explicitly:

```markdown
**Never say "I cannot show / display / embed X"** without first
checking the relevant manual. The UI renders more than you think.
```

Rationale: models have default reflexes ("I'm a text model, I can't show images") that the **Vancetope setup refutes**. The negation block prevents the model from prematurely saying "not possible" without having done the manual check.

### Complete hook example

```markdown
## Showing things to the user

When the user wants to see images, diagrams, videos, documents,
or any embedded content — **before** answering, consult the
relevant manual:

- `manual_read('embed-overview')` — entry point, routes to specifics
- `manual_read('embed-images')` — external URLs, web_search results, project images
- `manual_read('embed-fences')` — mindmap, chart, youtube inline blocks
- `manual_read('embed-documents')` — vance: URIs, doc_link

**Never say "I cannot show/display/embed X"** without first
checking. The UI renders more than you think.
```

---

## 5. When to split a manual

**Criteria (any "yes" → split):**

- Manual >150 lines.
- Three or more distinct topics that each make sense standalone.
- The "load frequency" of the topics diverges strongly (topic A relevant in 80% of turns, topic B in 5%).
- Cross-references within the manual pile up (>3 self-references).

**Split pattern: routing overview + special manuals**

```
manuals/embedding/
  overview.md       ~40 lines — only the "if X → manual_read('Y')" table
  images.md         ~70 lines
  fences.md         ~70 lines
  documents.md      ~70 lines
```

**Procedure:**

1. Write the routing overview manual first. It is the cheapest first port of call.
2. Sub-manuals contain **1–2 complete examples**, not only rules. Examples are more powerful in LLM context than abstract instructions.
3. In the prompt hook list the overview **plus** the most frequent special manuals. The overview is not obligatory — if the hook already routes precisely, the model can load the special manual directly.

**Anti-patterns when splitting:**

- Splitting into <30-line fragments. Manual overhead (header, cross-refs) destroys the compression.
- "API reference style" with one manual per constant/function. Manuals are grouped thematically, not alphabetically.

---

## 6. Engine manual vs. skill manual

Manuals live in two places — the choice is **architectural**, not stylistic.

| Property | **Engine manual** | **Skill manual** |
|---|---|---|
| Place | `vance-brain/.../vance-defaults/_vance/manuals/` or `vance-addon-brain-<id>/.../vance-defaults/_vance/manuals/` (cascade) | `<kit>/documents/skills/<skill>/manuals/` (skill-bundled) |
| Activation | recipe `manualPaths` — always available | skill trigger (keywords/intent) — only when the skill is active |
| Available in | every worker with the recipe | only in turns with an active skill |
| Best example | UI embedding, tool families (rest/imap/smtp), process lifecycle | synthesis methodology, threat modeling, test craft, code review style |

**Decision tree:**

- **The capability is intrinsic to the client or server** (UI renders X, tool family does Y) → **engine manual**.
- **The capability is a domain method** (this is how synthesis is done; this is how a threat modeling workshop is run) → **skill manual**.
- **The capability is user/project-specific** (style guide of a customer) → **skill manual** in the kit.

**Engine manuals live in the document cascade.** Tenants/projects can override them via the document editor (`_vance/manuals/<topic>/...` or `<project>/manuals/<topic>/...`). The recipe order in `manualPaths` determines precedence on name conflicts.

### 6.1 Kind manuals — two-form convention

Manuals for **inline-renderable** document kinds (`kind-chart`, `kind-graph`, `kind-mindmap`, `kind-diagram`) must for the LLM distinguish **both forms** explicitly, because the same payload has to be delivered with or without a fence wrapper depending on context:

| Context | Form | Consequence |
|---|---|---|
| User wants to render *now in the chat* | ` ```<kind>\n<payload>\n``` ` fence | Web UI renders inline (live in the assistant message) |
| User wants to *save* via `doc_write` | raw JSON or YAML (body **without** fence) | Codec persists, web UI renders in the document tab |

Wrong form → the user sees either plain text (fence in the stored body → web UI falls back to the raw editor) or a markdown code fence instead of a render (raw body as an inline message). Both modes give "no render", but for different reasons.

**Mandatory manual structure** for inline-renderable kind manuals:

1. **Decision table at the top** with clear user phrasings per path
2. **Inline form FIRST** — a complete code example in the ` ```<kind> ` block, plus an explicit reminder *"The reply must CONTAIN this fence verbatim — narrating without the actual fenced block leaves the user with no render."*
3. **Stored form SECOND** — a `doc_write(kind="<kind>", content=<raw>)` call with raw content, plus an explicit warning *"The content must NOT be wrapped in a ```<kind> fence."*
4. **Anti-pattern section** names at least (a) library defaults from training data (Chart.js instead of Vancetope chart, Cytoscape instead of Vancetope graph, OPML/Freemind instead of Vancetope mindmap) and (b) the wrap-the-stored-body error

**Order rationale:** LLMs often pattern-match the *first seen* code example. If the stored example stands first, the model will omit the fence for inline requests. If the inline example stands first, the decision table at the top is the safety net for stored requests — reinforced by the hard rule in the engine prompt (see §6.2).

**Exception — `kind-diagram`:** diagram is the only Vancetope kind for which the fence in the stored body is **desired** (markdown with a `\`\`\`mermaid` fence is the canonical on-disk form per `doc-kind-diagram` §1.5). The manual makes this exception explicit; the engine prompt hard rule (§6.2) references it as a special case.

### 6.2 Hard-rule pattern in the engine prompt

Some tools have conventions that the manual lazy-load path does **not enforce by itself**. Example: `doc_write(kind=X, content=…)` with the wrong body format produces a syntactically valid document that however does not render in the web UI — no compile error, no codec error, just a broken UX. Models without a strong bias toward Vancetope conventions (esp. cloud models that are NOT fine-tuned on Vancetope) then guess by training data and mostly miss.

**Solution:** a **"hard rule"** in the engine prompt (Arthur, Eddie, …) that forces the model to call `how_do_i('…')` or `manual_read('<topic>')` before the tool call. The hard rule delivers:

- the **trigger** (which tool call triggers it)
- the **concrete action** (`how_do_i(…)` with a recommended intent string)
- the **rationale with concrete library defaults** against which it is delimited (Chart.js, Cytoscape, OPML, harmony format) — otherwise the model thinks "I know the format" and skips
- the **symptoms** of the failure case in one line ("User opens the chart doc and sees plain text instead of a chart") — gives the model a concrete picture
- if applicable **exceptions** explicitly (`kind: diagram` with a `\`\`\`mermaid` fence is exactly right in the stored body — see §6.1)

**When a hard rule makes sense** (not for every tool call!):

- The tool call may load the manual only **once per session** for a specific topic — the hard rule says "before the first time this session, …"
- The training data bias is strong enough that the decision table in the manual alone does not suffice (typical when popular OSS libs define a deviating schema)
- The consequence of an error is a silently broken UX, no clear codec error

**Existing hard rules:**
- **Inline fence hard rule** in `arthur-prompt.md` / `eddie-prompt.md` (inline fence ≠ training data — before the first ` ```mindmap `/` ```graph `/` ```chart `/` ```mermaid `, ` ```records `/` ```tree `/` ```list ` → `how_do_i('show a <kind> inline')`)
- **Stored doc hard rule** in both prompts (stored schema ≠ training data — before the first `doc_write(kind=X, content=…)` → `how_do_i('save a <X> as a stored document')` or `manual_read('kind-<X>')`)

Both rules sit directly next to the "Quick channel choice" section in the prompt, so that they apply next when reading the tool inventory.

**Structurally defused via tool consolidation:** a formerly third hard-rule candidate ("model chose a text tool because of the `.md` file extension instead of a kind-typed tool") lapsed with the unification of the former three legacy tools (`doc_create_text` / `doc_create_kind` / `doc_write_text`) into the single `doc_write(kind, path, content)` upsert tool. With only one tool and a mandatory `kind` param, the decision "which tool" is gone — the model only has to choose the right kind value, which is structurally more reliable than a prompt hint (see benchmark `MermaidVarietyBenchmark` — 3/9 → 9/9 after the consolidation). The old aliases have been completely removed since 2026-06-09.

---

## 7. Directory conventions

**Engine manuals** under `vance-defaults/_vance/manuals/` in the respective
module:

- **Core manuals** (for the host capability): `vance-brain/src/main/resources/vance-defaults/_vance/manuals/`
- **Addon-specific manuals**: `vance-addon-brain-<id>/src/main/resources/vance-defaults/_vance/manuals/`

Both are treated equally by the cascade loader — Spring scans with
`classpath*:vance-defaults/...` across all JARs (brain + loader-path
addons), no central registration. Addons MIGRATE their manuals
along when they are cut out of `vance-brain` (example:
calendar stage 2.x — `git mv` of 6 manuals sufficed). For details see
[addon-system §7a](addon-system.md).

- **Flat:** one topic, one file (`processes.md`, `python.md`).
- **Hierarchical:** a subdirectory per topic family (`embedding/overview.md`, `embedding/images.md`, `slartibartfast/zaphod-architect/SHAPE.md`).
- **Engine-specific:** `eddie/manuals/<topic>.md` for manuals that say something to only one engine.

**Manual name in `manual_read`:** the **basename without extension**. From `manuals/embedding/images.md` becomes `manual_read('images')`. Conflicts between subdirectories are resolved by the recipe `manualPaths` order (first hit wins).

**Recipe patch** for activation:

```yaml
params:
  manualPaths:
    - manuals/embedding/   # ← new topic
    - manuals/             # ← existing
```

Recipe order = precedence. When extending, list new topic dirs **before** the fallback wildcards.

---

## 7a. Addon fragments — Pebble snippets per engine

Manuals cover the on-demand path (hook in the prompt → `manual_read` when needed). Some capabilities however need **always-visible trigger instructions** in the prompt — e.g. *"if the user says `calendar` → use `calendar_create`"*. These lines are useless if the matching addon (calendar, kanban, …) is not installed, and false promises if the engine default prompt includes them unconditionally. Solution: **addon fragments**.

**Convention** — one markdown snippet per engine per addon, in the addon JAR:

```
vance-addon-brain-<id>/src/main/resources/vance-defaults/_vance/prompts/<engine>/<addon-id>.md
```

Example: `vance-addon-brain-calendar/.../prompts/arthur/calendar.md` injects the calendar trigger instructions into the Arthur prompt as soon as the calendar addon JAR is on the classpath. Engines for which the addon delivers no fragment (e.g. Marvin) stay untouched.

**Mechanics** — `AddonPromptFragmentRegistry` scans at boot via `classpath*:vance-defaults/_vance/prompts/*/*.md` across all JARs, validates every fragment via Pebble compile (fail-fast), caches per engine sorted by addon ID (deterministic). `SystemPromptComposer` (`@Service` in `vance-brain.thinkengine`) bundles Pebble renderer + fragment registry, so that engines inject **one** bean instead of two and **need not know** the fragment wiring themselves.

**Composer API — four render paths:**

| Method | When | Who uses it today |
|---|---|---|
| `compose(process, engineDefault, ctxBuilder)` | Standard path — one LLM call per turn with engine default + recipe override + profile append + addons merged | Arthur, Eddie, Ford (via `StructuredActionEngine.composer`) |
| `withAddons(engine, ctxBuilder)` | The engine builds its system prompt itself, wants only the addon block as a Pebble variable | Zaphod (synthesis), Marvin (worker node) |
| `renderAddons(engine, ctxMap)` | The engine works with a **map** instead of a builder (custom variables like `goal`, `toolInventory`) | Hactar/DraftingPhase, Hactar/FramingPhase |
| `render(template, ctx)` / `compile(template)` | Pure Pebble pass-through without addon mechanics | Marvin (postAction templates), Slart/MarvinArchitect (compile validation) |

**Addon-capable engines today** (fragment under `prompts/<engine>/<addon-id>.md` is played out at boot): `arthur`, `eddie`, `ford`, `zaphod`, `marvin`, `hactar`. Other engines (`jeltz`, `vogon`, `agrajag`, `slartibartfast`) are deliberately **not** addon-capable — they are internal mechanics pipelines (schema loop, architecture validation, strategy runner) and no user-facing prompt loop.

`SystemPrompts.compose` stays static pure logic (override mode blending, auto-append fallback) — the composer service is the Spring orchestration above it.

**Placement in the engine default prompt** — the engine default template references the variable explicitly:

```
{% if addonSections %}

{{ addonSections }}
{% endif %}
```

If the template does **not** reference `{{ addonSections }}`, `SystemPrompts.compose` appends the block automatically at the end (analogous to `profileAppend`). Recipe overrides may also reference the variable — an OVERWRITE recipe without a reference deliberately drops the addon contents.

**Fragment vs. manual — which when?**

| Content | Where |
|---|---|
| Trigger instruction *"if the user says X → use tool Y"* | Fragment (always in the prompt) |
| Hard rule *"Before first call this session, `manual_read('Z')`"* | Fragment (the hook stays in the prompt) |
| Schema details, RRULE syntax, color palette | Manual (on demand) |
| Cross-reference between tools | Manual |

Fragments are compact (≤50 lines per engine): trigger word list, tool call pattern, anti-hand-write warning, hook onto the detail manual. Everything above that belongs in the manual.

**Pebble context** — fragments see the same render context as the engine default (`tier`, `provider`, `mode`, `profile`, `recipe`, `engine`, `lang`, `params`, `voiceMode`), so they can branch tier-specifically if needed.

---

## 8. Anti-patterns

What should **no longer** stand in the prompt when the convention is applied:

| Anti-pattern | Instead |
|---|---|
| 30 lines of capability explanation in the prompt | Hook + manual |
| "See the manual on X" (without tool call syntax) | `manual_read('X')` |
| Manual list without trigger description | One line per manual with *when to load* |
| Huge monolith manual (>200 lines) | Routing overview + sub-manuals |
| Hook missing for a known failure pattern | Negation block ("Never say 'I cannot' without checking") |
| Engine-specific manual without an `audience:` marker | Manual header with `audience: <engine>` (§3) |
| Manual duplication (same content under two names) | One source, cross-refs |
| Duplicating capability lists per engine | Engine manual (once, central) |
| Trigger instructions for addon tools (`calendar_create`, `kanban_move`, …) in the core engine prompt | Addon fragment under `prompts/<engine>/` in the addon JAR (§7a) |

---

## 9. Migration of existing prompts

Existing engine prompts (Arthur ~700 lines, Eddie ~600 lines) are **not** to be rebuilt in one go. Iterative procedure:

1. **Identify:** which prompt sections are >5 lines of capability detail and irrelevant in the majority of turns?
2. **Write a manual** under `manuals/<topic>/<name>.md` (convention §3).
3. **Insert a hook into the prompt** per §4. Replace the old section **completely**, do not keep it in parallel.
4. **Recipe patch** if a new topic path is needed (`manualPaths`).
5. **Anti-pattern known?** Add a negation block in the hook.
6. **One prompt per PR.** No collective refactorings — risk that behavior regressions overlap.

**Validation:** per migration add an end-to-end test in `qa/ai-test/` that verifies the manual pull (example: the `manual-pull-test` skill in `repos/vance-kits/qa/`). Optional: chat log assertion *"`manual_read('name')` was called"*.

---

## 10. Tool contract

`manual_list()` and `manual_read(name)` are the two tools through which the pattern runs. Implementation:

- `vance-brain/.../tools/manual/ManualListTool.java` — lists manuals from `params.manualPaths` (recipe + active skills additive).
- `vance-brain/.../tools/manual/ManualReadTool.java` — loads a single manual from the cascade. The cascade automatically takes classpath resources from addon JARs into account (Spring `classpath*:`).
- `vance-brain/.../tools/manual/ManualPaths.java` — collects paths from recipe + skill front matter.

**Tool description** (seen by the model, in `ManualListTool.java`):

> *"List the manuals available in this scope (see params.manualPaths). Read one with `manual_read(name)`. Consult these whenever the user …"*

That is the **self-documentation** of the tool — models that get a tool inventory already learn the call here. The prompt hook is the **additional** triage per topic.

---

## 11. Scaling limit — when manual hooks no longer suffice

The `manual_read('name')` pattern scales well up to ~20 manuals. Beyond that the prompt hooks grow linearly with the capability count and the original three problems (§1) return — this time per hook instead of per section.

**Escalation path:** from ~30 engine manuals plus the skill manuals (i.e. when the discovery question is really non-trivial) the discovery tool `how_do_i(intent)` complements the pattern. The prompt gets **one** discovery line instead of N manual hooks; internally the `DiscoveryService` uses the recipe `how-do-i` as a config profile and calls `ChatModel` directly (Jeltz-style single shot with schema loop — no process spawn). The complete source catalog (manuals + skills + tool descriptions) is injected via the Pebble variable `{{ sources }}`; prompt caching makes this cost-effective. The LLM answers with `{ loaded }`, `{ alternatives }` or `{ hint }`.

Spec for that: [how-do-i](how-do-i.md). Spec decision 2026-05-26: in v1 `how_do_i` runs **in parallel** to the manual hooks — no prompt migration. Hot-path topics with a negation trap (e.g. `embed-*`) stay explicitly hooked, because the trap is topic-specific.

---

## 12. Status & next steps

The spec as of 2026-05-26 is binding for **new** capabilities. Planned migrations, iteratively:

| Step | What | Status |
|---|---|---|
| M1 | UI embedding: 4 manuals + Arthur prompt hook | done 2026-05-26 |
| M2 | Scan Eddie and other engine prompts for >5-line capability sections | open |
| M3 | Check the convention in pre-commit or linter (warn on manuals >200 lines) | later |
| L1–L4 | `LightLlmService` as the central single-shot helper (see [light-llm-service](light-llm-service.md)) | done 2026-05-26 — 18 tests green |
| D1–D5 | Implement the `how_do_i` tool (see [how-do-i §12](how-do-i.md#12-phased-rollout)) | done 2026-05-26 — unit tests + E2E (Gemini-2.5-flash) green |
| D8 | Replace manual hooks in the prompt by `how_do_i`, as far as no negation trap is needed | open (v2) |
| F1 | Addon prompt fragment mechanism (`AddonPromptFragmentRegistry`, `{{ addonSections }}`, Arthur + Eddie wired) | done 2026-06-05 |
| F2 | Calendar and kanban trigger blocks moved out of `arthur-prompt.md` into `vance-addon-brain-{calendar,kanban}` | done 2026-06-05 |
| F3 | `SystemPromptComposer` introduced as a Spring service — bundles renderer + registry, `StructuredActionEngine` passes it through to subclasses | done 2026-06-05 |
| F4 | Composer wiring for all render-active engines: Ford, Zaphod (synthesis), Marvin (worker + postAction), Hactar (drafting + framing), Slart/MarvinArchitect (compile validation) | done 2026-06-05 |
