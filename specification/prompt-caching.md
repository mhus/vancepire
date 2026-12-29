# Vancetope — Prompt Caching

> Prompt caching in the `vance-brain` LLM layer. Goal: 60–85% token cost reduction for medium to long sessions, without engines (Eddie, Arthur, Ford, Marvin, …) having to touch their code. Two separate things:
>
> 1. **Cache management** (Anthropic-explicit): `cache_control` markers, `CacheBoundary`, `CacheTtl`, tool sorting. Implemented in the **provider layer** (`vance-brain/ai/anthropic/`), engine-agnostic and transparent. OpenAI/Gemini cache provider-side **implicitly** — there is nothing to steer there, only prompt stability (§6, `planning/archive/tool-surface-stability.md`).
> 2. **Cache measurement** (provider-agnostic): every wire that reports cache counters is counted — Anthropic natively, OpenAI (`cached_tokens`) and Gemini (`cachedContentTokenCount`) via the `CacheAwareTokenUsageAdapter`. Gateways that bill a tail without itemizing are estimated (`ImplicitCacheEstimator`) and reported separately (§7.3). Evaluation in the insights (usage tab + cache tab, §7.2/§10.4).
>
> See also: [llm-resource-management](llm-resource-management.md) | [recipes](recipes.md) | [java-cli-module-structure](java-cli-module-structure.md) | [arthur-engine](arthur-engine.md)

---

## 1. Terms

| Term | What it is |
|---|---|
| **Cache marker** | `cache_control: { type: "ephemeral" }` on a block in the Anthropic request. Anthropic caches **everything before and including** this block as a prefix. |
| **Cache boundary** | Vancetope-internal enum (`CacheBoundary`) that says **where** in the request the marker is set (`SYSTEM_AND_TOOLS` is the default). |
| **Cache hit** | Follow-up call with an identical prefix hash. Anthropic bills `cache_read_input_tokens` — ~10% of the standard price. |
| **Cache creation** | First call of a prefix. Anthropic bills `cache_creation_input_tokens` — ~125% of the standard price. |
| **TTL** | Cache lifetime. 5min (default, no surcharge) or 1h (~2× write cost, beta header needed). |

**Cache mechanics (Anthropic):**

- Up to 4 cache markers per request.
- Cache key = complete prefix up to the marker. Bit identity required — a changed whitespace spot breaks the hit.
- Markers are set on the **last** system block / the **last** tool; all preceding blocks automatically land in the same cache entry.
- Cache content: `system` blocks, tool definitions, possibly message content blocks. Where the marker stands, the cached prefix ends.

---

## 2. CacheBoundary — where the marker sits

Four levels, in `de.mhus.vance.brain.ai.CacheBoundary`:

| Value | Marker on | When useful |
|---|---|---|
| `NONE` | nowhere | Debugging / cache-hostile sessions / global kill switch |
| `SYSTEM` | last system block | Tools change often (skills / mode filter), only the system prompt should cache |
| `SYSTEM_AND_TOOLS` | last system block **and** last tool definition | the sweet spot without a history marker |
| `SYSTEM_AND_TOOLS_AND_TAIL` | like `SYSTEM_AND_TOOLS` **plus** the last content block of the conversation history | **Default** — the growing history is written once, afterwards only read |

`CacheBoundary` is a field on `AiChatOptions`. Default `SYSTEM_AND_TOOLS_AND_TAIL`. Engines can override via the builder:

```java
AiChatOptions opts = AiChatOptions.builder()
    .cacheBoundary(CacheBoundary.SYSTEM)   // tools left dynamic
    .build();
```

**Demotion:** `…_TAIL` requires a model with the capability `mid-conversation-system` (§5). Without it the `AnthropicRequestMapper` demotes to `SYSTEM_AND_TOOLS` — a history marker before a mutating system tail would write a fresh full-prefix entry every round (~1.25× instead of 1×), and a `{role: "system"}` frame would be a hard 400 for models without the capability.

`FULL` (marker also after the skills block) is named in the plan but **not** in the code — skills are typically <500 tokens today, the additional marker saves hardly anything. If this becomes a hot spot, the enum can be extended.

---

## 3. CacheTtl — how long the cache lives

| Value | Anthropic behavior | Beta header |
|---|---|---|
| `DEFAULT_5MIN` | TTL 5 minutes — default, no surcharge | — |
| `LONG_1H` | TTL 60 minutes — write costs ~2× | `anthropic-beta: extended-cache-ttl-2025-04-11` |

The `AnthropicProvider` sets the beta header automatically when `cacheTtl == LONG_1H`. The `cache_control` object additionally gets `ttl: "1h"`.

**Status of the beta header (as of 2026-10):** the Anthropic documentation shows `ttl: "1h"` without a beta header — presumably GA. The header continues to be set (uncritical as long as the API accepts it); the live cross-check is open as long as no Anthropic key is available.

**Default: 5min for all recipes.** Recipes that should use a 1h TTL must be in a tenant allowlist — setting `ai.cacheTtl.long`, cascade `process → project → _tenant`, comma-separated recipe names. Example: `analyze,deep-research`. `EngineChatFactory.applyDefaults` reads the setting and sets `cacheTtl=LONG_1H` if the recipe name of the process is in it and caching was not deactivated via `disableCache`/`vance.ai.cache.enabled`.

---

## 4. Provider behavior

### 4.1 AnthropicProvider — direct SDK path

The `AnthropicProvider` no longer builds `langchain4j-anthropic`, but the own direct adapter:

```
AnthropicProvider
  └── AnthropicDirectChatModel       implements ChatModel          (sync)
  └── AnthropicDirectStreamingChatModel implements StreamingChatModel (stream)
       ├── AnthropicRequestMapper    ChatRequest → MessageCreateParams
       └── AnthropicResponseMapper   Message     → ChatResponse (with AnthropicTokenUsage)
```

The adapter uses the official `anthropic-java` SDK (Maven `com.anthropic:anthropic-java`). The body is written as a raw JSON map via `MessageCreateParams.builder().putAdditionalBodyProperty(...)` — rationale:

- `cache_control` needs a bit-stable JSON form that does not drift between SDK versions.
- Tool sorting must be guaranteed (see §5).
- Future-proof: future Anthropic headers (extended thinking, structured outputs) are reachable without an SDK upgrade.

**`messages` is the exception — typed.** The SDK treats `messages` as a *required typed field* of `MessageCreateParams`; an additional body property serializes, but does not pass the mandatory check — the first live call died client-side with ``messages` is required, but was not set` (2026-10-05, found for exactly that reason: the path had never run live without an Anthropic key). `AnthropicMessageParams` therefore translates the mapper maps at this boundary into typed `MessageParam`s (`MessageParam.Role.SYSTEM` is SDK vocabulary, the blocks per shape: text/image/document/tool_use/tool_result). Checked losslessly via a wire equivalence test (`AnthropicMessageParamsTest`: serialized result == source map). Everything else (`system`, `tools`, `thinking`, `stop_sequences`) stays raw. `temperature`, `top_p` and `top_k` are never sent: since API version `2026-10-21` the Messages API rejects them with a 400.

**Gateways with Anthropic wire.** `ai.provider.<instance>.baseUrl` is respected on the chat path (`AnthropicProvider.newClient`) — an Anthropic-compatible gateway like OpenRouter (`https://openrouter.ai/api` → `POST /api/v1/messages`) speaks the same protocol behind another host; auth stays `x-api-key`, which compatible gateways accept as well (checked). Thereby the adapter can be accepted live even without a direct Anthropic key.

`langchain4j-anthropic` has been removed from the POM — `langchain4j-core` (ChatModel interfaces, ChatRequest, ToolSpecification) stays in. The engines continue to talk against the langchain4j interface, the direct adapter is invisible to them.

### 4.2 GeminiProvider — `cacheBoundary` ignored

Gemini has a caching API of its own (`cachedContents.create`), structurally different. v1: `GeminiProvider` silently ignores `cacheBoundary`. Extension is a step of its own — TODO in the code.

### 4.3 Embedding providers — no caching

Caching makes no sense for embeddings. `cacheBoundary` is ignored.

---

## 5. System prompt layout — mandatory convention

For caching to work, **static** content must be at the top and **dynamic** at the bottom. The layout convention for every engine:

```
┌─────────────────────────────────────────────────────────┐
│ [1] Engine default system prompt               STATIC   │
│     (e.g. arthur-prompt.md from the cascade)            │
├─────────────────────────────────────────────────────────┤
│ [2] Recipe promptOverride / promptPrefix       STATIC   │
│     (recipe layer, identical per recipe version)        │
├─────────────────────────────────────────────────────────┤
│ [3] Tool schemas                               STATIC   │
│     (sorted alphabetically, see §6)                     │
│                                                         │
│   ─────── CACHE MARKER (SYSTEM_AND_TOOLS) ───────       │
├─────────────────────────────────────────────────────────┤
│ [4] Skills block (active skills)          SEMI-STATIC   │
├─────────────────────────────────────────────────────────┤
│ [5] Working-memory block (delegated workers)  DYNAMIC   │
├─────────────────────────────────────────────────────────┤
│ [6] TodoList block (Arthur plan mode)         DYNAMIC   │
├─────────────────────────────────────────────────────────┤
│ [7] Mode indicator (Arthur plan mode)         DYNAMIC   │
├─────────────────────────────────────────────────────────┤
│ [8] Chat history (messages)                   DYNAMIC   │
├─────────────────────────────────────────────────────────┤
│ [9] Current user message                      DYNAMIC   │
└─────────────────────────────────────────────────────────┘
```

**Rule:** engines that put a timestamp, a user id, a pod IP or anything else that changes into the block above the marker **break the cache of every one of their sessions**. Such content belongs in the dynamic block (positions 5–9) or in the chat history.

**Recipe promptOverride** must be constant. Recipes with dynamic content in the `promptPrefix` (e.g. "current project inventory", "weather") must move the dynamic part into a separate block that lies behind the marker.

### 5.0 History breakpoint (`SYSTEM_AND_TOOLS_AND_TAIL`)

With the default boundary a second marker sits on the **last content block of the
conversation history** (position 8/9). Precondition: positions 4–7 (skills,
working memory, todo, mode indicator) leave the system array. Anthropic invalidates
the message cache on every change to `system` — mutating blocks there would turn
the history marker into an expensive full-prefix entry every round.

For models with the capability `mid-conversation-system` (`ai-model-catalog`, see the
manual) the mapper therefore appends the dynamic blocks **behind** the marker as
`{role: "system"}` messages — the documented pattern for dynamic blocks next to
a cached conversation. They thereby stand behind the last cache position and
are explicitly exempt from the cache; the static blocks (positions 1–3) stay in
`system`. In this mode the mapper renders **all** messages in block-array form
(no string variant for text-only user messages), so that the form of the last message
does not flip between calls and prefix stability is kept.

Without the capability the mapper demotes to `SYSTEM_AND_TOOLS` (today's layout, see above).
**None** of the bundled Anthropic models (Haiku 4.5, Sonnet 4.5, Opus 4) carries the
capability — they do not accept mid-conversation system messages. The feature is
thereby built and unit-tested, but **dormant** for the bundled models:
activation is one line in the model YAML. Model names must never be
guessed for that (a wrong assumption = hard 400), the capability is declared explicitly.

**Compaction/rewrite** of the history (memory compaction, arc pins) rewrites what lies before
the marker and kills the hit — the next turn rewrites the prefix. Accepted (the write side is affected by rewriting anyway).

**Only one marker** (boundary, not tiers): the API grants write credits only for
set markers, and the segment behind the history marker is empty. A second marker
at the older end of a window would only come into question from ≥20 blocks of lookback (API limit)
and would enforce the idle limit of 5 minutes per marker — not for now.

**Measurement consequence:** the history marker produces measured `cache_creation` tokens over the
full history. Exactly this number previously ran as an estimate (§7.3) — measured
and estimated are still never added.

**Content of the tail: context, no imperatives.** Models check content that comes after the user message for plausibility — a synthetic "answer X when asked Y" instruction in the tail was suspected as prompt injection and ignored (live observation 2026-10-05, §10.6). Working-memory, todo and mode contents are context and run without complaint; imperative overrides do not belong in this block.

### 5a. Multiple system blocks and `SystemBlockKind`

Engines emit several `SystemMessage` blocks — the `AnthropicRequestMapper` lifts them all into the top-level `system` array of Anthropic. Where the cache marker lands is controlled by the **last STATIC block**:

| Engine pattern | Marker placement |
|---|---|
| All blocks `STATIC` (= default for `SystemMessage.from(...)`) | On the last block — corresponds to "classic" behavior |
| `STATIC` … `STATIC` … `DYNAMIC` … `DYNAMIC` | On the last `STATIC` — dynamic tail outside the cache hash |
| All blocks `DYNAMIC` | No system marker (the tools marker stays independent depending on `CacheBoundary`) |

Engines mark dynamic blocks explicitly via the wrapper class:

```java
// static prefix — gets cached
messages.add(SystemMessage.from(staticPrompt));
messages.add(SystemMessage.from(skillsBlock));
//   ────── cache marker lands here ──────
// dynamic tail — turn-specific, behind the cache
messages.add(VanceSystemMessage.dynamic(workingMemory));
messages.add(VanceSystemMessage.dynamic(planTodos));
```

`SystemBlockKind.STATIC` is the default — engines that are not migrated stay backwards-compatible (one `SystemMessage`, marker on it, as before).

**Current engine lineup** (state of the migration):

| Engine | Static blocks | Dynamic blocks | Status |
|---|---|---|---|
| Arthur | Engine default + recipe prompt | Date block, client env block, scratchpad block, recipe catalog, memory cascade block, persona/facts, active workers, TodoList, tool hints | ✅ migrated |
| Eddie | Engine default + recipe prompt + user context | Date block, client env block, scratchpad block, persona block, facts block, memory cascade block, delegated workers, working project, tool hints, TodoList | ✅ migrated |
| Ford | Engine default + tool hints + skills block | Date block, client env block, scratchpad block, ARCHIVED_CHAT (semi-static) | ✅ migrated |
| Frankie | Engine default (incl. memory) + skills block | Date block, client env block, scratchpad block, TodoList (§9.2) | ✅ migrated |
| TrillianControl | Engine default + nature addendum + recipe prompt | Date block, client env block, scratchpad block | ✅ migrated |
| TrillianUser | Engine default + nature addendum + recipe prompt | Date block, client env block, scratchpad block | ✅ migrated |
| Marvin | Engine default | — | ✅ no dynamic content in the system |

Three of the listed blocks are **conditional** and are missing entirely in some of the turns: the
date block, if the recipe sets `promptDateGranularity: none` (§5b); the client env block, as long as
no CLIENT work-target connection is bound — i.e. in all headless and web turns
(`PromptEnvironmentBlock`); the scratchpad block, as long as the process has created no slots
(§5c). All three are DYNAMIC, their appearing and disappearing thus does not break
the static prefix.

---

## 5b. Current-date block

Engines can give the LLM the current date directly in the prompt, instead of having it fetch it via a `current_time` tool call — for longer sessions that saves one round trip per turn. The block is rendered as a **DYNAMIC** SystemMessage and is therefore cache-neutral: it sits behind the `cache_control` marker (Anthropic) and does not break the stable prefix.

**Position in the layout:** directly at the first DYNAMIC block, i.e. before all other turn-volatile system content (memory blocks, plan-mode TodoList, ARCHIVED_CHAT summaries).

**Granularity — tier-aware by default.** The helper `PromptDateBlock.resolve(paramValue, tier)` renders one of three granularities:

| Value | Format | Cache lifetime |
|---|---|---|
| `NONE` | (block is skipped) | — |
| `DAY` | `Current date: 2026-06-24` | 24h |
| `HOUR` | `Current date: 2026-06-24 14h UTC` or `+02:00` | 1h |

**Control via recipe param `promptDateGranularity`:**

| Param value | Behavior |
|---|---|
| (not set) | `auto` — same as the `auto` value below |
| `auto`, `true` | Tier-based: `SMALL` → `DAY`, `LARGE` → `HOUR`, tier unset → `DAY` |
| `none`, `off`, `false` | Block suppressed |
| `day`, `date` | Force DAY |
| `hour` | Force HOUR |
| (unknown value) | Falls back to `auto` — a recipe typo does not silently deactivate the feature |

**Default is `auto`** — all engines deliver the block until a recipe explicitly sets `none`. Whoever wants to deactivate the feature for trim-token recipes (e.g. Slart/LightLlm helpers) sets `params.promptDateGranularity: none`.

**Timezone — the user's, not the server's.** The block is rendered in the **display timezone of the process owner**, not in the server JVM zone. That affects both: for `HOUR` the appended offset (`14h +05:30`), for `DAY` the day boundary (a user in `Asia/Kolkata` sees their local date, not the UTC date). `14h` alone would be ambiguous — hence always the zone offset; UTC is output as `UTC` (instead of the ISO letter `Z`), other zones as an offset (`+02:00`, `-05:00`).

The zone comes from the `TimezoneResolver` (setting `display.timezone`, cascade user → tenant → `UTC` fallback — see [settings-system](settings-system.md)). For that the `PromptDateContextResolver` lifts `process → session → userId` and is **headless-proof**: the scheduler stamps `session.userId = runAs`, so that auto-wakeup/scheduler turns without an open client connection also resolve the right zone. Only if the user (and the tenant) have set no zone does the block fall back to `UTC`.

The same `display.timezone` is also the default zone of the `current_time` tool: without an explicit `zone` parameter it answers in the user zone instead of UTC.

**Code paths:**

- Helper: `PromptDateBlock` — `resolve(...)`, `render(...)`, `appendDynamicMessage(...)`.
- Zone lift: `PromptDateContextResolver` (`brain/context`) → `TimezoneResolver` (`vance-shared`).
- Constant: `PromptDateBlock.RECIPE_PARAM` (`"promptDateGranularity"`), setting key `TimezoneResolver.Keys.DISPLAY_TIMEZONE` (`"display.timezone"`).
- Tests: `PromptDateBlockTest`, `TimezoneResolverTest`, `CurrentTimeToolTest`.

Trillian (control + user) had no ModelCatalog access before this migration — it was injected in the course of the date integration, so that `tier` is available there too in the Pebble context and for the auto granularity.

---

## 5c. Scratchpad block

Slots that the process created via `scratchpad_set` appear as a **DYNAMIC** block in the prompt
(`ScratchpadPromptBlock` + `ScratchpadPromptContributor`) — otherwise the model would have to
guess a title that it assigned 30 turns earlier. Slot contents change per turn, the block
therefore sits like the date block behind the `cache_control` marker.

**An empty inventory renders nothing.** That is the condition for the block to run along on all six
engines: the `scratchpad_*` tools are non-primary, but not blocked, so an
unconditional block would cost budget in every turn of every engine. Deliberately different from the
plan-mode TodoList (§9.2), which renders an invitation for an empty list.

**Bounded by construction:** single-line slots ≤200 characters inline, everything else as a size hint
(`- \`findings\` — 1240 chars, read with \`scratchpad_get('findings')\``), total block ≤2000
characters; what no longer fits is reported as a count instead of silently disappearing.

**Slot text is untrusted.** An engine in doubt parks an excerpt of a fetched page in the
slot — text that arrived correctly wrapped as a tool result in the *user* role. Reproduced
unwrapped, it would be *system* text from the next turn on. The slot list therefore lies in an
`UntrustedContent.wrap` block (`<scratchpad-notes>`), titles are whitespace-collapsed (a
newline in the title could otherwise open a heading at the start of a line), and content with any
line terminator is never rendered inline.

**Order trap.** The marker sits on the **last STATIC** block, and `buildSystemBlocks`
collects system messages from the **whole** message list — also those that only stand behind the
history. An untagged `SystemMessage.from(...)` after the dynamic blocks thus pulls them
into the cached prefix, where every change breaks it. Two places ran into it and are
fixed: Ford appended the `ARCHIVED_CHAT` summaries after the dynamic blocks (now before them), and
Trillian's `toLangchain` renders chat log lines with `ChatRole.SYSTEM` — written by
`MemoryCompactionService` — now as DYNAMIC.

Scope limit v1: the lookup is process-bound — slots of an ended process appear in
no block. See `planning/archive/scratchpad-review.md` §7.

---

## 6. Tool schema stability

Tools are cached, so order and schema must be bit-identical. `AnthropicRequestMapper.buildTools()` sorts the tool list **alphabetically by name** before building the JSON:

```java
List<ToolSpecification> sorted = new ArrayList<>(raw);
sorted.sort(Comparator.comparing(ToolSpecification::name));
```

Engines that assemble tool lists from `Map`/`Set` previously had no sorting guarantee — same tools, different order → different cache hash. The central sorting in the mapper closes this race condition.

JSON schemas of the individual tools are mapped from the `JsonSchemaElement` trees of langchain4j — strictly deterministic (`LinkedHashMap` for property order, sorted `required` list).

---

## 7. Response mapping & cache token telemetry

`AnthropicResponseMapper.toChatResponse(message)` builds a langchain4j `ChatResponse` from the SDK `Message`. The `TokenUsage` is an **`AnthropicTokenUsage`** (subclass) with additional fields:

```java
public class AnthropicTokenUsage extends TokenUsage {
    long cacheCreationInputTokens;
    long cacheReadInputTokens;
}
```

The cache counters are read from `Usage._additionalProperties()` — the keys `cache_creation_input_tokens` / `cache_read_input_tokens` come unchanged from Anthropic.

### 7.1 Trace logging

`AiTraceLogger` renders the cache tokens and a hit rate into the trace log:

```
<<< [anthropic:claude-sonnet-4-7] response
[ai/text]
…
[tokens] TokenUsage { input=12340, output=523, total=12863 } cache_create=0 cache_read=8200 hit_rate=39.9%
[finish] STOP
```

The hit rate is computed against the full input token counter:
`cache_read / (input_tokens + cache_creation + cache_read) × 100`.

### 7.2 Persistent trace

`LlmTraceDocument` (Mongo) has these fields:

| Field | Type | Assignment |
|---|---|---|
| `cacheCreationInputTokens` | `Integer?` | from `AnthropicTokenUsage`, OUTPUT rows only, cache-aware providers only |
| `cacheReadInputTokens` | `Integer?` | ditto |
| `implicitCacheReadTokens` | `Integer?` | ditto — the estimate from §7.3, never mixed with `cacheReadInputTokens` |
| `providerModel` | `String?` | `providerInstance:model` of the responding wire (for fallback chains the one that actually billed) |
| `modelAlias` | `String?` | the model name configured by the engine (`request.parameters().modelName()`) |

`LlmTraceRecorder.recordResponse(...)` sets the counters via an `instanceof` check. `null` means: the provider reports no cache counters (typically Ollama/LM Studio, but also OpenAI/Gemini gateways that do not output `cached_tokens`). OUTPUT rows without cache fields are thereby **not** an Anthropic trait — counting is provider-agnostic, since `CacheAwareTokenUsageAdapter` (OpenAI/Gemini) and `ImplicitCacheEstimator` (tail-billing gateways) stand next to it.

`providerModel`/`modelAlias` stand on **every** row of the round trip and answer "which provider produced these cache numbers?" — the question the cache tab could not answer without them.

These fields are the data basis of the insights cache view (cache hit rate per process, split by wire, §10.4).


### 7.3 Implicit cache — detecting unreported cache tokens (estimate)

Some gateways serve the prompt from their own prefix cache and report only the **uncached tail** as `prompt_tokens` — without a `cached_tokens` detail (observed on a DeepSeek Pro route: 226 reported input tokens at effectively ~78k tokens of request volume). From the outside that is indistinguishable from an honestly fully reported small prompt — Vance cannot measure the missing counters, but it can **detect** the difference.

**Rule (`ImplicitCacheEstimator`, `vance-brain/ai`):** a call counts as implicitly cached if both hold:

1. reported input tokens < 50 % of the estimated request volume (messages + tool schemas, ~4 chars/token), **and**
2. the gap > 1,000 tokens (absolute floor against tokenizer estimation noise).

In addition: usage objects that themselves carry cache counters (`CacheAwareTokenUsage` — Anthropic direct, OpenAI/Gemini via bridge) are **never** estimated; the measurement beats the estimate, otherwise it would be counted twice.

**Processing as a clearly labeled estimate, not as a measurement:**

- Ledger: `UsageMeasurement.implicitCacheReadTokens` → `UsageWrite` → `LlmUsageDocument.implicitCacheReadTokens` (per call) and `LlmUsageDailyDocument.implicitCacheReadTokens` (daily bucket) → `UsageBucketDto.implicitCacheReadTokens` → usage tab ("From cache (est.)", shown only if > 0).
- **No cost share**: the provider billed only the tail, the cost computation on the reported tokens is already correct. The estimate is purely informational — it shows how much cache saving the gateway "gave away" without reporting it.
- **Never mixed** with the measured `cacheReadTokens`; UI column and totals separate the two explicitly ("(est.)"/"≈").

**One computation path per attempt (decision 2026-10-05).** The estimate is computed exactly once: in the cache normalization layer (`CacheAwareUsageChatModel` / streaming twin), which attaches it to the usage object (`ImplicitCacheTokenUsage`). Ledger and trace read the same number from there (`ImplicitCacheEstimator.implicitCacheReads`) — no second estimator run, no two truths. If the normalization layer is absent (tests, special wires), the caller computes it afterwards — the same pure function.

The estimate is deliberately conservative (threshold 50 % + absolute floor): a wrong conclusion must never appear as a measurement. A normal small prompt or tokenizer jitter does not trigger it.

### 7.4 Write split 5m/1h in the billing

Anthropic reports the write counters in two parts: `usage.cache_creation.ephemeral_5m_input_tokens` / `ephemeral_1h_input_tokens` (sum = `cache_creation_input_tokens`). Since 1h writes cost **~2×** (5m: 1.25×), the ledger books both shares separately:

- `AnthropicTokenUsage.cacheCreation1hInputTokens` from the typed `Usage.cacheCreation()`.
- `UsageMeasurement` / `UsageWrite` / `LlmUsageDocument` / `LlmUsageDailyDocument` carry `cacheWrite1hTokens` as a share of `cacheWriteTokens` (stays the total).
- Costs: `(cacheWrite − cacheWrite1h) × priceCacheWrite + cacheWrite1h × 2 × priceCacheWrite` in `LlmUsageService.Costs`.
- **Fallback**: if the `cache_creation` object is missing (old SDKs, proxies), `cacheWrite1hTokens = 0` stays and everything is billed at the 5m price — the old behavior, without invented shares.

The 1h shares appear as a column of their own in the usage table ("Cache write (1h TTL)") and as a row of their own in the usage tab — next to the total, never instead of it.

---

## 8. Cache disable — three levels

| Level | Where | When |
|---|---|---|
| **Per call** | `AiChatOptions.cacheBoundary = NONE` | Engine sets itself, e.g. debugging |
| **Per recipe** | YAML `params.disableCache: true` | A single recipe is cache-hostile |
| **Global** | `application.yml` → `vance.ai.cache.enabled: false` | Operator kill switch (dev / compliance / provider issue) |

**Evaluation order:**

1. The engine builds `AiChatOptions` with the desired boundary (default `SYSTEM_AND_TOOLS_AND_TAIL`).
2. `EngineChatFactory.applyDefaults` reads `process.engineParams.disableCache` — if `true` → boundary to `NONE`.
3. `AnthropicProvider.applyGlobalCacheKill` checks `vance.ai.cache.enabled` — if `false` → boundary to `NONE`, immutable copy via `toBuilder()`.

Three switches are deliberately enough: a tenant setting (cascade) is conceivable, but YAGNI — the boundary lookup point is central, adding it later costs little.

---

## 9. Tests

### 9.1 Unit tests (`vance-brain/src/test/java/...ai/anthropic/`)

- `AnthropicRequestMapperTest`
  - `cacheBoundary=SYSTEM` → `cache_control` only on the last system block
  - `cacheBoundary=SYSTEM_AND_TOOLS` → additionally on the last tool
  - `cacheBoundary=NONE` → no `cache_control` in the body
  - `cacheTtl=LONG_1H` → `ttl: "1h"` in the marker
  - Tools sorted alphabetically over two calls with different insertion order
  - `cacheBoundary=SYSTEM_AND_TOOLS_AND_TAIL` → marker on the last history block, dynamic system blocks as `{role:"system"}` messages behind it (model with `mid-conversation-system`)
  - the same without the capability → demotion to `SYSTEM_AND_TOOLS`, no history marker, today's layout
  - Tail mode → all messages in block-array form (the form of the last message does not flip between calls)
  - Tool loop → marker on the `tool_result` block
- `AnthropicResponseMapperTest`
  - Text-only response → `AiMessage` with text
  - Tool-use response → `AiMessage` with `ToolExecutionRequest`
  - Cache counters correctly extracted from `_additionalProperties`
  - `stop_reason: tool_use` → `FinishReason.TOOL_EXECUTION`


### 9.1a Implicit cache tests (`vance-brain/ai`)

- `ImplicitCacheEstimatorTest`
  - Tail billing → gap is detected as an estimate
  - Tool schemas count toward the volume
  - Fully reported call → no estimate (both thresholds)
  - Small gap = noise, no cache
  - `CacheAwareTokenUsage` (Anthropic / OpenAiTokenUsage with details) → never estimate
  - `null` usage / 0 input / `null` request → 0
- `CacheAwareUsageChatModelTest.accountingDetectsImplicitCacheFromTheBilledTail`
  - End-to-end over the decorator stack: the estimate lands in `implicitCacheReadTokens`, separate from the measured `cacheReadTokens`

### 9.2 Integration test (opt-in, costs API calls)

In `qa/ai-test/`:

```java
@Test
@EnabledIfApiKeys
void cacheHit_secondCallWithSamePrefix_recordsReadTokens() {
    // 1. Spawn Arthur process, steer "hi"
    // 2. drainTraces; trace[0].cacheCreationInputTokens > 0
    //                 trace[0].cacheReadInputTokens == 0
    // 3. Steer "what's the time"
    // 4. drainTraces; trace[1].cacheReadInputTokens > 0
    //                 trace[1].cacheCreationInputTokens == 0
}
```

The test is tagged `@EnabledIfApiKeys` — runs only locally with real keys, not in CI.

---

## 10. Open points

### 10.1 1h TTL allowlist (✅ implemented)

Setting `ai.cacheTtl.long` (cascade `process → project → _tenant`),
comma-separated recipe names. `EngineChatFactory.applyDefaults` sets
`cacheTtl=LONG_1H` if the recipe name of the process is in the
allowlist. Applies only if caching was not deactivated via
`vance.ai.cache.enabled=false` or `params.disableCache=true`.
Default empty = all recipes on 5min.

### 10.2 Recipe audit for the layout convention (✅ done)

Audit + migration of the engines (Arthur, Eddie) to `SystemBlockKind`-based
multiple blocks has been done — see §5a.

### 10.3 Sub-agent cache inheritance

On `process_create_delegate` a new process spawns with its own system prompt — it does **not** inherit the parent's cache. That is a design decision: hierarchical agents (Eddie → Arthur → Ford) have their own personas, cache inheritance would be complicated. v1: do not implement.

### 10.4 Insights dashboard (✅ implemented)

Cache tokens are persisted on `LlmTraceDocument` (§7.2) and aggregated per process:

```
GET /brain/{tenant}/admin/processes/{processId}/cache-stats
→ CacheStatsDto {
    roundTrips, inputTokens, outputTokens,
    cacheCreationInputTokens, cacheReadInputTokens,
    implicitCacheReadTokens,
    hitRate, hitRateIncludingEstimate,
    providers: [ { providerModel, roundTrips, …, hitRate,
                   minCacheableInputTokens } ] }
```

`hitRate = cacheReadInputTokens / (inputTokens + cacheCreation + cacheRead)` — measured, fraction in [0.0, 1.0].
`hitRateIncludingEstimate = (cacheRead + implicit) / (input + creation + read + implicit)` — the only number in which measurement and estimate meet; marked everywhere as "≈ / incl. estimate".

`providers` is the slice per `providerModel` (fallback chain = one row per responding wire) and answers "is this Anthropic-only?" directly in the tab. `minCacheableInputTokens` comes from `ModelInfo` (YAML field `minCacheableInputTokens`; Anthropic: 512–4,096 tokens depending on the family) and makes "0 %, because too small for the cache" distinguishable from "0 %, because the provider reports nothing" — `null` if the catalog does not know the wire.

Aggregation in `LlmTraceService.cacheStatsByProcess` as a pure-Java walk (TTL-bounded collection, typically < 100 trace rows per process). Tenant/session-scope aggregations would be Mongo `$group` pipelines — will come when the need becomes real. The display is implemented (`vance-face/src/insights/CacheStatsTab.vue`): hit rate with bar, token breakdown (measured/estimated separate), per-provider table.

### 10.5 langchain4j upstream PR

Optional in the long term: a PR to `langchain4j-anthropic` that exposes cache markers. That would remove our double dependency. Not relevant today — the direct adapter works and is closer to the SDK mainstream.

---

### 10.6 Live acceptance of the history breakpoint (✅ 2026-10-05 via gateway, rest open)

Accepted with `qa/ai-test/PromptCacheAcceptanceE2ETest` (`@Tag("manual")`, start:
`scripts/qa.sh PromptCacheAcceptanceE2ETest`) against OpenRouter's Anthropic messages endpoint
(`https://openrouter.ai/api/v1/messages`, model `anthropic/claude-sonnet-5.5`) — two turns
over the real product path (`AnthropicProvider.createChat`):

```
turn 1 (write): cacheCreate=4958  cacheRead=0     input=35  answer='READY'
turn 2 (read):  cacheCreate=17   cacheRead=4958  input=35  answer='WOMBAT'
```

- **Shape accepted:** trailing `{role:"system"}` messages pass through. The 35
  uncached `input` tokens per turn are exactly the dynamic tail — it stays outside
  the cache.
- **History written once, then read:** the full turn-1 prefix is read despite the
  mutated tail (4,958 = 4,958), the rewrite need per turn is the new
  17 tokens. Exactly the difference from the old layout: with the mutating block in
  `system`, its change invalidates the message cache, and turn 2 would be at ~0.
- **Tail reaches the model:** the moved context variable (project codename) appears in
  the answer of turn 2.

Observed during acceptance (concretely for §5.0): imperative instructions in the tail are
suspected by the model as prompt injection ("answer X when asked Y" next to the
user message) and ignored; neutral facts pass without complaint. And hybrid reasoning
models think by default — output caps must account for thinking tokens (64-token cap
→ 64 thinking tokens, empty answer).

**Open:**

- Beta header cross-check for `ttl: "1h"` (§3) — gateways accept `ttl`, whether Anthropic
  still needs the beta header is not visible through that.
- Repetition against the pure Anthropic API: a strong indication, not the last proof —
  the gateway normalizes requests. Pin provider routing to `anthropic`, so that the
  call does not run via Bedrock/Vertex (different cache management).

The test reads the key from `OPENROUTER_API_KEY` or `confidential/openrouter-key.txt`,
model/URL are overridable via `VANCE_OPENROUTER_MODEL`/`VANCE_OPENROUTER_BASE_URL` —
and it stays `manual`, because it is model-dependent (only models with `mid-conversation-system`
run the tail layout; otherwise the mapper demotes and the assertions measure the wrong thing).

## 11. Interface to other topics

- **Arthur plan mode** (`arthur-engine.md`): TodoList and mode indicator belong in the dynamic block (positions 5–7 in §5). Plan-mode system prompts (`arthur-prompt-exploring.md`, `arthur-prompt-planning.md`) stay static, the cache applies.
- **Eddie triage** (`eddie-engine.md`): the working-memory block lands in the dynamic block (position 5).
- **Reactive compaction** (future): compaction changes the chat history. Without a history marker the cache is not affected (everything behind the marker); with `SYSTEM_AND_TOOLS_AND_TAIL` the history hit dies on the rewrite and is rewritten in the next turn (§5.0, accepted).
- **Recipes** (`recipes.md`): recipe property `disableCache: true` is the recipe escape; see §8.
- **LLM resource management** (`llm-resource-management.md`): per-call provider selection is orthogonal to caching — per `AiChat` the cache boundary is decided once at build and stays fixed for all calls of this instance.

---

## 12. Reference

- Anthropic prompt caching: https://docs.anthropic.com/en/docs/build-with-claude/prompt-caching
- Anthropic Java SDK: https://github.com/anthropics/anthropic-sdk-java
- Implementation: `vance-brain/src/main/java/de/mhus/vance/brain/ai/anthropic/`
- Trace schema: `vance-shared/src/main/java/de/mhus/vance/shared/llmtrace/LlmTraceDocument.java`
