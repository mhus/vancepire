# Vancetope — `how_do_i` Discovery Tool

> A discovery tool with which engines, when unsure about the right approach, give a natural-language intent description to an internal `DiscoveryService`. The service uses a recipe (`how-do-i`) as a config layer (model alias + Pebble template), calls the LLM **directly** (no process spawn) and passes the full source catalog (all engine manuals + skills + tool descriptions) via the Pebble variable `{{ sources }}`.
>
> Purpose: prompt scaling. Instead of mentioning a manual hook in the engine prompt for every new capability, the prompt gets **a single** discovery line — O(1) in prompt footprint, no matter how many manuals/skills/tools exist.
>
> See also: [prompts-and-manuals](prompts-and-manuals.md) | [skills](skills.md) | [recipes](recipes.md) | [prompt-caching](prompt-caching.md) | [jeltz-engine](jeltz-engine.md)

---

## 1. Purpose & delineation

**Problem.** With every new capability the engine prompt grows by a manual hook. With 15 manuals that works. With 50+ the pattern collapses in three places: token cost per turn (linear), attention dilution in the LLM, maintainability (drift between prompt hooks and actual manuals).

**Solution.** A tool that is called by the caller LLM when it is not sure how to do something. The tool internally calls a `DiscoveryService` that uses the recipe `how-do-i` as a config layer (model, Pebble template) and calls the LLM **directly** (Jeltz-style single-shot call with a schema validation loop — **no** process spawn, **no** lane lock). The worker LLM sees the full source catalog in the prompt (via `{{ sources }}`) and answers with the matching hit in one of three JSON shapes. The caller prompt contains only **one** line about it (plus the negation trap from [prompts-and-manuals §4](prompts-and-manuals.md#rule-3-catch-anti-pattern--negation-explicitly)).

**What it is not:**
- No replacement for `manual_read('name')` — these tools stay primitives for direct lookup when the manual name is already known.
- No RAG endpoint for project documents — see [rag](rag.md). Discovery is for **capability knowledge**, not for user content.
- No recipe selector for `DELEGATE` decisions — recipe selection stays in the engine code (`RecipeResolver`). Recipes are **not** indexed in v1.

### 1a. `DISCOVER` action vs. `how_do_i` tool (two entry points, one backend)

Discovery today has **two entry points**, both running on the same `DiscoveryService`:

| Entry point | When | Where defined |
|---|---|---|
| `DISCOVER` action (`type: "DISCOVER"`, `intent: …`) | **The user names a term that the engine does not know** — Vancetope jargon, kit feature, invented word, ambiguous metaphor. Top-level decision: "before I build an answer at all, I have to look it up". | `ArthurActionSchema.TYPE_DISCOVER` / `EddieActionSchema.TYPE_DISCOVER` |
| `how_do_i` tool | **The engine knows the term, but wants to validate a detail** — e.g. check the fence syntax before the first fence block, or confirm the schema of the kind before `doc_write`. A mid-turn tool call, no action type of its own. | `tools/discovery/HowDoITool.java` |

**Engine lifecycle for DISCOVER (continuing action):** the LLM emits `arthur_action(type=DISCOVER, intent=…)`; the engine calls `DiscoveryService.discover(intent)` synchronously, formats the result as JSON (the same shape as `how_do_i`: `loaded` / `alternatives` / `hint`), passes it back to the action loop as a tool result. The next iteration sees the result and chooses the real action (ANSWER / DELEGATE / ASK_USER / …).

**Why two paths?** Structural separation in the model prompt. The `DISCOVER` action forces the LLM to answer "do I know this or not?" as the **first** question, before it even reaches the tool pick phase. The tool stays for in-flight refinement. The benchmark `HowDoIReflexBenchmark` validates: 1/5 → 4/5 after the introduction of DISCOVER.

---

## 2. API

```
Tool: how_do_i

Parameters:
  intent  string, required. One-sentence description of what you
                            want to do, in natural language.
                            Example: "show the user a picture from
                            a web search result". Max 500 chars.

Returns (parsed from the DiscoveryService's structured LLM reply):
  {
    intent: "show the user a picture from a web search result",
    loaded: {                                      // confident match
      type: "manual" | "skill" | "tool",
      name: "embed-images",
      source: "engine" | "skill-bundled" | "project" | "user",
      summary: "How to show a picture in chat.",
      content: "<full manual body>"               // type:manual only,
                                                  // server-side loaded
    } | null,
    alternatives: [                                // ambiguous
      { type: "manual", name: "embed-overview",
        source: "engine",
        summary: "Routing index for embedding visual content",
        score: 0.71 }
    ],
    hint: null   // or "no match — be more specific" when nothing fits
  }

  Two-stage server-side contract:
  - LLM picks a pointer (`type` + `name` + optional `summary`).
  - DiscoveryService validates the name against the catalog and,
    for `loaded` + `type:manual`, loads `manuals/<name>.md` via the
    document cascade and inlines the body as `loaded.content`.
  - Hallucinated names (or names that resolve in the catalog but
    fail to load from disk) trigger a retry — up to 3 attempts —
    with a correction note that lists the bad picks. After the
    budget is exhausted the response degrades to a `hint`.

  Alternatives carry name + summary only; the caller picks one and
  calls `manual_read('<name>')` itself.

Errors:
  CatalogUnavailable      — Source-catalog snapshot not yet built
                            (early boot). Caller retry or fall back
                            to manual_list/manual_read.
  LlmCallFailed           — Underlying LLM call errored (provider 5xx,
                            quota exhausted, etc.). Surface the
                            provider's error message.
  SchemaValidationFailed  — LLM reply did not match the expected JSON
                            shape after maxAttempts retries.
  InvalidIntent           — Intent is empty or longer than 500 chars.
```

---

## 3. Sources of truth — what goes into the catalog (v1)

Three sources, all pre-computable per tenant:

| Source | What goes into the catalog | Update trigger |
|---|---|---|
| **Engine manuals** (`vance-defaults/manuals/*.md` + subfolders) | **Summary card**: H1 title + front matter `triggers` + front matter `summary` (fallback: first paragraph after H1, shortened to ~400 characters) | Spring Boot start (idempotent via content hash); document save hook for tenant/project overrides |
| **Skill definitions** (`SKILL.md` from kits) | `title` + `description` + `triggers.keywords` + `promptExtension` (shortened to ~150 characters) | Kit install/update |
| **Tool descriptions** (`@Component` tools) | `name()` + `description()` from Java code | Spring Boot start |

**Manual header convention** (optional, no YAML — see [prompts-and-manuals §3](prompts-and-manuals.md#3-manual-anatomy)):

```markdown
---
triggers: image, picture, screenshot, Bild
summary: How to show a picture in chat.
requires-tools: image_generate, doc_write
---
# Embedding — Images

<full body — only shown by manual_read, not in the catalog>
```

- `triggers` is a comma-separated keyword list, multilingual where sensible. Helps the discovery LLM find the manual via keyword match.
- `summary` is a one-line description that lands in the catalog as a description block. If it is missing, the builder falls back to the first prose paragraph after the H1 (shortened to ~400 characters).
- **`requires-tools`** is a comma-separated tool name list. If set, the `DiscoveryService` hides the manual from the catalog as soon as **one** of the tools is not in the engine allow set of the calling worker — the LLM then sees only manuals whose prerequisites it can actually fulfill. Missing = no condition. Implementation: `CatalogFilter.filter(snapshot, allowedTools)` in the 5-arg `discover(intent, tenantId, projectId, processId, allowedTools)` path; the 4-arg path stays unchanged (no filter).
- Manuals without a header keep working — only title + first paragraph land in the catalog. The header is additive enrichment, not mandatory.

**Allow-set filter for tools:** tool entries in the catalog are also filtered against the allow set in the 5-arg `discover` path. Every tool entry trivially "requires" itself — if the tool name is not in the allow set, the entry drops out of the catalog handed to the LLM. Thus `how_do_i` never suggests a tool that the calling worker cannot call. Skill entries always stay in (activation mechanics of their own).

**What v1 deliberately does NOT index:**

- Recipes — selection stays programmatic (`RecipeResolver`). Would be a double path.
- RAG documents (project content) — a different subsystem with different cache semantics.
- Memory learnings — does not yet exist productively.
- Workflow snippets (Vogon strategies etc.) — comes in v2 when the stock grows.

**Catalog format** (markdown, consumable by the worker):

```markdown
## Manuals

### embed-overview

**Title:** Embedding — Overview
**Triggers:** embed, embedding, einbetten, render, show, surface, …
**Summary:** Routing index for showing visual / structured content.

### embed-images

**Title:** Embedding — Images
**Triggers:** image, picture, photo, screenshot, Bild, Foto, …
**Summary:** How to show a picture in chat — external URLs, project
documents, or image_search results.

…

## Skills

Skills land as cards (name, title, description, trigger keywords) in the catalog and always pass the `CatalogFilter`. **Addition:** skills with effective level `agent` (mode `agent` and selected as relevant by the process recipe) are additionally injected as a card into the "Available skills" section of the turn context ([skills](skills.md) §4g) — the agent then finds them without a `how_do_i` round trip. Discovery stays the surface for everything that does not stand in the list: `manual`/`trigger` skills, details on arguments and reference docs.

**`hidden` skills are ranked, not filtered.** If a skill is `hidden` on the calling process (mode `hidden`, or not selected by the recipe via `relevantSkills`), `DiscoveryService` moves its card **per call** into a closing section "Hidden skills (not meaningful in this context — pick one only when the intent asks for it explicitly)" behind everything else (`CatalogFilter.demoteEntries`, names from `SkillLevelResolver.hiddenSkillNames(processId)`). A deliberate question thus still finds them; the cached catalog stays process-independent. Without a `processId` or on an error the catalog stays unchanged.

### synthesis
**Triggers:** synthesis, synthese, aggregate, zusammenführen, …

The user has gathered material — sources, notes, quotes, data —
and needs to turn it into one coherent thing. …

…

## Tools

### web_search
Search the web for information about a topic. Returns titles,
URLs, and snippets. …

### doc_link
Build a Markdown link to a Document. Resolves path, kind, project. …

…
```

The worker gets this block as `{{ sources }}` via Pebble into the prompt — see §4.

---

## 4. Backend — DiscoveryService on LightLlmService

No process spawn. Discovery is the **first consumer** of the central [`LightLlmService`](light-llm-service.md) — a recipe-config-driven single-shot caller with a Jeltz-style schema loop. The `DiscoveryService` thereby becomes a thin wrapper.

**Path per call:**

```
how_do_i(intent)
  → DiscoveryService.discover(intent, ctx)
       1. load catalog snapshot for tenant (cached, hash-invalidated)
       2. lightLlm.callForJson(LightLlmRequest{
            recipeName:  "how-do-i",
            userPrompt:  intent,
            pebbleVars:  { intent, sources },
            schema:      DISCOVERY_SCHEMA,
            ctx:         ctx
          })
       3. cross-check returned `name` against catalog (anti-hallucination)
       4. return structured result
```

The `LightLlmService` takes over: recipe resolve, Pebble render, ChatModel build with fallbacks, schema loop. `DiscoveryService` brings **only** what is discovery-specific: catalog rendering and name cross-check against hallucinations.

**Recipe `how-do-i.yaml`:**

```yaml
title: How Do I — Discovery
description: |
  Configuration profile for the DiscoveryService. Defines the model
  alias, prompt template, and schema retry budget. Not spawned as a
  worker — the service calls ChatModel directly with these settings.
engine: jeltz                    # documentary only — not actually spawned;
                                  # signals "single-shot schema-validated call"
params:
  model: default:fast
  maxAttempts: 3                  # schema-retry budget
promptPrefix: |
  You are the Discovery component of Vancetope. The caller's LLM has an
  intent it needs to resolve — point it to the right capability
  (manual, skill, or tool) from the catalog below.

  Available capabilities:

  {{ sources }}

  Caller's intent (verbatim):

  > {{ intent }}

  Respond with **one** of these JSON shapes:

  - When you're confident about a single match (the catalog
    contains a clear best fit):

    {
      "loaded": {
        "type": "manual",
        "name": "embed-images",
        "source": "engine",
        "content": "<full content of that capability — copy verbatim from the catalog above>"
      }
    }

  - When two or three could fit and the caller should decide:

    {
      "alternatives": [
        { "type": "manual", "name": "embed-overview", "source": "engine",
          "summary": "Routing index for embedding visual content", "score": 0.7 },
        { "type": "tool", "name": "image_search", "source": "engine",
          "summary": "Search the web for images …", "score": 0.6 }
      ]
    }

  - When nothing in the catalog matches:

    {
      "hint": "no match — describe more concretely, or call manual_list"
    }

  Rules:
  - Do not invent capability names not in the catalog.
  - Prefer the manual that directly addresses the intent over a
    related tool or skill.
  - Scores are your subjective confidence (0–1). Be honest.
  - Respond with exactly one JSON object. No prose, no markdown
    fences, no commentary outside the JSON.
```

**Service sketch (Java):**

```java
@Service
@RequiredArgsConstructor
public class DiscoveryService {
    private final SourceCatalogService catalogService;
    private final LightLlmService lightLlm;

    public Map<String, Object> discover(String intent, ToolInvocationContext ctx) {
        String catalog = catalogService.renderForTenant(ctx.tenantId());

        Map<String, Object> raw = lightLlm.callForJson(
            LightLlmRequest.builder()
                .recipeName("how-do-i")
                .userPrompt(intent)
                .pebbleVars(Map.of("intent", intent, "sources", catalog))
                .schema(DISCOVERY_SCHEMA)
                .ctx(ctx)
                .build());

        return crossCheckAgainstCatalog(raw, catalog);
    }
}
```

Everything that is not discovery-specific sits in the `LightLlmService` — details see [light-llm-service](light-llm-service.md).

**The engine field in the recipe** is only documentary — the service spawns nothing. We set `engine: jeltz` as a signal *"single-shot, schema-validated call"*; the field could just as well be called `engine: discovery-service`. What matters is only that the recipe is not accidentally picked up by the standard spawn path (for that the recipe is anyway **not** listed in the public recipe catalog, but marked as an internal config profile — detail in §9).

**Pebble render context.** The `PromptTemplateRenderer` (see `recipes.md` §5) gets **two** additional variables for this path:

- `intent` — the unchanged intent string of the caller.
- `sources` — the rendered catalog markdown block.

The remaining standard render variables (`tier`/`model`/`provider`/`mode`/…) stay available.

---

## 5. Return mode

The LLM answers with **one of the three JSON forms** (see recipe prompt). `DiscoveryService` parses, validates against `DISCOVERY_SCHEMA`, checks capability names against the catalog and — for `loaded` + `type: manual` — reloads the manual body server-side. Final states:

| LLM output | Server behavior | Tool response (caller sees) |
|---|---|---|
| `{ "loaded": { name, type:manual, summary } }` with a valid name | `documentService.lookupCascade("manuals/<name>.md")` → body in `loaded.content` | `{ loaded: { …, content: "<body>" }, alternatives: [], hint: null }` |
| `{ "loaded": { name, type:skill\|tool } }` | No auto-load (no on-disk body), pointer passed through | `{ loaded: { name, type, summary }, alternatives: [], hint: null }` |
| `{ "alternatives": [ … ] }` | Unknown names discarded, rest passed through | `{ loaded: null, alternatives: […], hint: null }` |
| `{ "hint": "…" }` | Passed through directly | `{ loaded: null, alternatives: [], hint: "…" }` |
| `loaded.name` not in the catalog **or** cascade lookup empty | **Retry** — a new LLM call with correction variable (`{{ correction }}`) up to `MAX_DISCOVERY_ATTEMPTS = 3` | after attempts exhausted: `{ hint: "Discovery couldn't resolve a usable manual after 3 attempts. Bad picks: …" }` |

The caller processes:
- `loaded` with `content` (type:manual) → **use directly**, no further tool call. The backend has already loaded the body.
- `loaded` without `content` (type:skill/tool) → use the respective skill/tool API.
- `alternatives` → choose one (by `summary`/`score`), then `manual_read(name)` for the body.
- `hint` set → adapt the intent or `manual_list()` as a last-resort enumeration.

**Why full text inline despite the summary card catalog?** Clean separation: the **LLM** sees only summary cards (the catalog stays small, token-efficient, ~5 KB), the **server code** loads the body from the same document cascade that the catalog summarized. Thereby:

- The catalog scales (the LLM sees O(KB) instead of O(MB) with 100+ manuals).
- No hallucination risk in the body — the server path is deterministic, no LLM token generation of the content.
- The happy path stays 1 tool call (`how_do_i` → done).
- The anti-hallucination retry loop secures the ID selection against LLM invention of names.

**Confidence heuristic** lies in the LLM, not in a score table. Advantage: context-sensitive (e.g. if the manual addresses the intent directly, the confidence is higher than with a remote match).

---

## 6. Source catalog — storage & lifecycle

**v1 (current state): in-memory cache.** `SourceCatalogService` holds per `(tenantId, projectId)` key a `CatalogSnapshot` in a process-local `ConcurrentHashMap`. Built lazily on the first `renderForTenant` call, stays warm until `invalidate(tenantId)` or `invalidateAll()`. Suffices for single-pod deployments.

```java
public record CatalogSnapshot(String markdown, String contentHash) {}
```

**Build behavior:**

| Trigger | Action |
|---|---|
| First call per tenant/project | `SourceCatalogBuilder.build(tenantId, projectId)` renders manuals (via `DocumentService.listByPrefixCascade("manuals/")`) + skills (via `SkillResolver.listAvailable`) + tools (all Spring `@Component` tool beans, only `primary()`). Sorted alphabetically → stable hash. |
| Subsequent call | Cache hit, no rebuild. |
| Manual invalidation | `invalidate(tenantId)` via code call — the document save hook is not yet wired up. |

**v2 (planned): Mongo persistence.** When Vancetope runs multi-pod, the local cache layer is complemented by a `DiscoveryCatalogDocument` Mongo collection as a shared source of truth:

```java
@Document("discovery_catalog")
class DiscoveryCatalogDocument {
    @Id String tenantId;
    String markdown;
    String contentHash;
    Map<String, String> sourceHashes;
    Instant updatedAt;
}
```

Plus a document save hook on the `manuals/` cascade and kit install events for automatic invalidation.

**Snapshot size:** per tenant depending on content ~5–15 KB markdown. With 200 manuals + 50 skills + 100 tools the snapshot would be ~50 KB — still uncritical for Mongo and for prompt caching.

---

## 7. Prompt convention in the caller prompt

The tool lives **in parallel** to `manual_read`/`manual_list`. No migration of the existing hooks in v1 (spec decision 2026-05-26).

Recommended hook line in the engine prompt — **one** compact section:

```markdown
## When you're not sure how to do something

Before saying "I cannot X" or guessing — ask the system:

  how_do_i('<one-sentence description of what you want to do>')

The tool returns one of three shapes:
- `loaded` — confident single match. For `type:manual` the body is
  **already inlined** as `loaded.content` (server-side load). Use
  the content directly; no follow-up `manual_read` needed.
- `alternatives` — ranked candidates (`name` + `summary` + `score`).
  Pick one and call `manual_read('<name>')` for the body.
- `hint` — no match; refine the intent.

**Never claim something is impossible** without calling
`how_do_i` first. The system often knows more than your training
data does.
```

Hooks for **hot-path topics** with a known failure mode (e.g. `embed-*`) **additionally stay** in the prompt — rationale: the negation trap (*"Never say 'I cannot show images' without …"*) is topic-specific and not replaceable by a generic `how_do_i`.

---

## 8. Failure modes

| Situation | Behavior |
|---|---|
| Intent empty / >500 characters | `InvalidIntent` |
| Catalog snapshot not yet ready (boot running) | `CatalogUnavailable`, the tool description advises retry in 30 s or `manual_list` as a fallback |
| LLM call fails (provider 5xx, timeout, quota) | `LlmCallFailed` with provider reason; the standard resilient layer (fallback models from the recipe) applies before |
| LLM answers non-parseable (no valid JSON) | Schema validator loop: correction message appended, retry up to `maxAttempts`. On repeated fail: `SchemaValidationFailed` |
| LLM invents capability names | `DiscoveryService` cross-checks the returned `name` against the catalog. On mismatch a new LLM iteration is run with a `{{ correction }}` Pebble variable that names the previous failed attempts — up to `MAX_DISCOVERY_ATTEMPTS = 3`. After that `hint` with a list of the failed attempts. |
| `loaded.name` is in the catalog header, but `manuals/<name>.md` cannot be loaded (catalog/filesystem drift) | same retry loop as for hallucination — the name lands in the `badPicks` buffer, the next iteration gets the correction. |
| LLM nevertheless delivers a `content` field | is ignored by the `DiscoveryService`. `content` is filled exclusively server-side by `documentService.lookupCascade`. |

**Trust signal:** the tool response contains `source` (engine/tenant/project) — the caller can recognize where the information comes from.

---

## 9. Settings

**v1 (current state):** discovery-specific settings are deliberately minimal — recipe name + schema retry are controlled via the `LightLlmService` cascade `lightllm.*`; a tenant override of the discovery recipe is possible today via the document cascade (`_vance/recipes/how-do-i.yaml`), not via a setting of its own.

- `DiscoveryService.DEFAULT_RECIPE_NAME = "how-do-i"` (hard-coded constant).
- Schema retry runs via `LightLlmRequest.maxAttempts` (3) or `lightllm.maxAttempts.default`.
- The master switch is the global `lightllm.enabled`.

**v2 (planned): own `discovery.*` namespace,** cascade project → tenant → system default:

| Key | Type | Default | Status | Meaning |
|---|---|---|---|---|
| `discovery.enabled` | bool | true | v2 | Discovery-specific switch (in addition to `lightllm.enabled`) |
| `discovery.recipe` | string | `how-do-i` | v2 | Tenant override of the recipe name (today via document cascade) |
| `discovery.catalog.maxBytes` | int | 60_000 | v2 | Hard limit for catalog size — truncation heuristic when exceeded |
| `discovery.maxAttempts` | int | 3 | v2 | Discovery-specific override over `lightllm` defaults |

The recipe `how-do-i` is marked as an **internal config profile** with `internal: true`. Thereby it is not listed in the public recipe catalog of the selector and cannot accidentally be spawned via `process_spawn(recipe="how-do-i")`. Recipe-own settings (model, prompt, fallback models) go via the standard recipe system.

---

## 10. Relation to `manual_list` / `manual_read`

| Tool | Use case | When to use |
|---|---|---|
| `manual_list()` | Enumeration of all manuals in the scope | Rarely — debug or general overview |
| `manual_read(name)` | direct lookup with a known name | When the prompt hook explicitly names the name, or `how_do_i` has recommended a name (via `alternatives`) |
| `how_do_i(intent)` | semantic search when unsure | Default path for "how do I do X" |

`how_do_i` is not mandatory — if the LLM already has the manual name (via prompt hook), it calls `manual_read` directly. `how_do_i` is the port of call for *new* or *uncertain* intents.

---

## 11. Cost model

**Per call (without cache, summary card catalog):**

- Catalog: ~1–3 K tokens as input. Cache creation surcharge ~25%.
- Intent + recipe boilerplate: ~300 tokens.
- LLM output: 50–200 tokens (`{ loaded: { name, summary } }` or `{ alternatives: [...] }`).
- Latency: ~400–1200 ms depending on the model. No spawn/lane overhead, because a direct `ChatModel.chat` call.

**Plus per success case a `manual_read('<name>')`:** ~500–3000 tokens for the actual manual body. Thus the overall hop path is two tool calls, but loads only the **one** body actually needed, not all 30 manuals in the discovery catalog.

**Per call with an Anthropic prompt cache hit (within 5 min TTL):**

- Catalog: ~10% of the standard price (cache read).
- Intent + output: full price.
- Effective token cost: ~500–1000 token equivalent for the discovery call.

**Comparison with the old full-text catalog (before 2026-05-28):**

| | Full-text catalog | Summary card catalog |
|---|---|---|
| Catalog tokens | 5–15 K (scales with manual count) | 1–3 K (scales linearly, slower) |
| Discovery output | up to 2000 tokens (`content` inline) | 50–200 tokens (only name + summary) |
| Hops on hit | 1 | 2 (how_do_i → manual_read) |
| Cache invalidations | every manual edit invalidates everything | only edits to manual front matter or first paragraph affect the hash |
| Routing accuracy | falls with manual count (attention dilution) | constantly higher (curated triggers + summary) |

**Index build cost:** once at boot/source edit. Per snapshot a single string render — no LLM call.

---

## 12. Phased rollout

**Precondition:** [`LightLlmService`](light-llm-service.md) from L1–L4 productive. ✓

| Phase | Result | Status |
|---|---|---|
| **D1** | `CatalogSnapshot` + `SourceCatalogBuilder` + `SourceCatalogService.renderForTenant`. **In-memory** cache (Mongo persistence in v2). | done 2026-05-26 — 13 tests green |
| **D2** | Recipe `how-do-i.yaml` as an internal config profile (`internal: true`), Pebble render context extended by `intent` + `sources` | done |
| **D3** | `DiscoveryService` as @Service: catalog render + `LightLlmService.callForJson` + name cross-check against hallucinations | done — 10 tests green |
| **D4** | `HowDoITool` as @Component, a thin wrapper around `DiscoveryService.discover`. **Note:** the constructor uses `@Lazy DiscoveryService` — otherwise `DiscoveryService → SourceCatalogService → Builder → List<Tool> → HowDoITool → DiscoveryService` would give a bean cycle at Spring startup. The lazy proxy is resolved only on the first `invoke()`. | done — 9 tests green |
| **D5** | Prompt hook in the Arthur prompt (parallel to existing hooks). E2E test `HowDoIDiscoveryAiTest` in `qa/ai-test/`: 4 realistic intents + catalog sanity + garbage intent. | done — 6/6 green against Gemini-2.5-flash |
| **D5.1** | **Summary card refactor 2026-05-28:** `SourceCatalogBuilder` now renders per manual only title + front matter `triggers` + front matter `summary` (fallback: first paragraph). 22 routing manuals have the front matter convention. Caller prompts (Arthur/Eddie/Ford) updated. Catalog ~150 KB → ~5 KB. | done — 46 tests green |
| **D5.2** | **Server-side auto-load + retry loop 2026-05-28:** despite the summary card catalog the tool delivers the body inline for `loaded` + `type: manual` — `DiscoveryService` calls `documentService.lookupCascade("manuals/<name>.md")` directly and fills `loaded.content`. On hallucination (name not in the catalog OR cascade lookup empty) a retry with the `{{ correction }}` Pebble variable follows, up to 3 attempts. The caller gets 1-hop behavior as before, without the LLM being trusted with body generation. | done — 32 tests green |
| **D6** *(v2)* | Add RAG documents as a source (selective snippet extraction, not full docs). | open |
| **D7** *(v2+)* | Mongo-persisted `DiscoveryCatalogDocument` with document save hook (see §6). Settings namespace `discovery.*` (see §9). | open, low priority (single pod does it) |
| **D8** *(v2+)* | Migration: replace existing `manual_read` hooks in the prompt by `how_do_i`, as far as no negation trap is needed. One PR per engine. | open |

---

## 13. Open questions (for later)

- **Multi-tenant cache sharing:** if 100 tenants have identical bundled defaults, a shared catalog snapshot pays off. Today separate per tenant — storage trivial, so not a priority.
- **Discovery for wizards/workflows:** should Vancetope wizards and stored workflows be further catalog sources?
- **Per-user catalog:** should the catalog know user memory sources? Clarify privacy boundaries.
- **Catalog size vs. selective inclusion:** if the catalog gets >60 KB, manuals have to go in selectively (e.g. by tenant frequency). A heuristic is then needed.
- **Catalog sync between pods:** with a multi-pod deployment — rebuild per pod (idempotent) or a shared Mongo snapshot? Probably shared (one source of truth).

---

## Status

**v1 productive since 2026-05-26.** Spec decisions:

- Sources v1: engine manuals + skills + tools (not recipes, not RAG).
- Parallel coexistence with `manual_read` hooks; no prompt migration in v1.
- **The backend is a `DiscoveryService`** that uses the central `LightLlmService` (recipe `how-do-i` as a config profile, `ChatModel` call with Jeltz-style schema loop) — **no** process spawn.
- **The source catalog is injected into the system prompt via the Pebble variable `{{ sources }}`** — **summary cards** (title + triggers + summary), no full texts. The LLM picks only names. The **server loads** the manual body on a confident `loaded` hit via `documentService.lookupCascade` and inlines it into `loaded.content` — 1-hop for the happy path. Anti-hallucination retry loop with `{{ correction }}` up to 3 attempts (state 2026-05-28).
- Pure recipe config path, no embedding quick path.
- The v1 cache is in-memory (`ConcurrentHashMap`); Mongo persistence v2.
- v1 settings minimal (`lightllm.*` suffice); own `discovery.*` namespace v2.
