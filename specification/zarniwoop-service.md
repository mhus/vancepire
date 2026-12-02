# Vancetope — Zarniwoop Service (Research / Search Provider System)

> Persona: **Zarniwoop** (*The Hitchhiker's Guide to the Galaxy*) — the Imperial employee who has an electronic model of the universe in his office. Whoever wants to know something does not ask the universe directly — they ask Zarniwoop, and he knows which sub-index is responsible.
>
> Zarniwoop is Vancetope's **research / search provider system**: a central dispatcher, a plugin-capable protocol SPI, a project-bound factory and a thin LLM tool layer over several provider backends (Serper, Wikipedia, OpenAlex, arXiv, PubMed, OpenLibrary, HackerNews). One tool schema per task, a modality param axis, no hard provider coupling in the LLM contract.
>
> See also: [agrajag-engine](agrajag-engine.md) | [light-llm-service](light-llm-service.md) | [recipes](recipes.md) | [tool-availability](tool-availability.md) | [addon-system](addon-system.md)

---

## 1. Purpose & scope

**Problem.** Without a central layer every search modality (web, image, video, PDF, academic, encyclopedia, books, news) needs its own hard-wired tool with its own setting key, its own result shape and its own quota check. Provider outage = total outage of the modality; new provider = new tool + new LLM schema + new migration PR.

**Solution.** Zarniwoop separates three layers:

1. **`SearchProtocol` SPI** — one Spring bean per wire format (Serper JSON, Wikipedia REST, arXiv Atom, OpenAlex JSON, PubMed E-utilities, …). Knowledge implementation of the adapter.
2. **`SearchProviderInstance`** — a concrete URL + credentials + endpoint configuration, instantiated by the `SearchProviderFactory` from the documents under `_vance/config/research/`. Several instances of the same protocol are allowed (`serper-main`, `serper-eu`).
3. **`ZarniwoopService`** — the one dispatcher entry point. Resolves the candidate cascade for `(scope, modality, tier)`, dispatches, catches hard failures and passes them on to `AgrajagChecker` for cooldown setting.

The frontend surface is five LLM tools (see §6) that work with a modality param. The schema stays stable with new providers — add-ons bring `SearchProtocol` beans, not new tools.

**What Zarniwoop is not:**

- **No URL loader.** [`web_fetch`](server-tools.md) stays orthogonal — Zarniwoop delivers hit lists, fetch loads content.
- **No engine of its own.** Single-shot tool calls, no `ThinkProcess` lifecycle, no lane lock. Build like [Fenchurch](fenchurch-service.md) / Fook: Spring `@Service` + tool adapter.
- **No RAG index owner.** A `LocalIndexProtocol` could implement the SPI and access the RAG stack; Zarniwoop bundles only selection + dispatch.
- **No LLM-based re-ranking per hit.** The `ZarniwoopResearchService` (see §7) takes that over optionally as a curated pipeline — not the dispatcher itself.

---

## 2. Architecture overview

```
                            ┌─────────────────────────┐
   LLM ──tool-call────────► │ research_search /       │
                            │ research_search_expert /│
                            │ research_rich /         │
                            │ research_investigate /  │
                            │ research_providers      │
                            └────────────┬────────────┘
                                         │
                                         ▼
                            ┌─────────────────────────┐
                            │ ZarniwoopService        │
                            │ (dispatch, gating,      │
                            │  Agrajag cooldown)      │
                            └────────────┬────────────┘
                                         │
                            ┌────────────┴────────────┐
                            │ SearchProviderFactory   │
                            │ (per-project cache,     │
                            │  ProjectStop eviction)  │
                            └────────────┬────────────┘
                                         │
       ┌──────────────────┬──────────────┼──────────────┬──────────────┐
       ▼                  ▼              ▼              ▼              ▼
  SerperProtocol    WikipediaProtocol  OpenAlex...  PubMed...     arXiv...
  (Web/Img/Vid/PDF) (Encyclopedia)     (Academic)   (Academic)    (Academic)
```

**Classes involved** (all in the `vance-brain` package `de.mhus.vance.brain.zarniwoop`):

| Class | Responsibility |
|---|---|
| `ZarniwoopService` | Single-shot dispatcher. Resolves the instance cascade for `(scope, modality, tier)`, calls `search()` on the instance, catches throwables and passes them to `AgrajagChecker` (cooldown). |
| `ZarniwoopResearchService` | Curated multi-source pipeline. Calls plan recipe → parallel searches → evaluate recipe → ranking. Backend of the `research_investigate` tool. |
| `ZarniwoopGateService` | Pre-dispatch gate. Reads `enabled` from the configuration document (via the factory cache, not per setting query), checks cooldown via `ToolHealthService`, checks quota status. Hard-disabled endpoints are rejected before the call. |
| `ZarniwoopContentStore` | On-demand loader for hits with `ContentInline.STASH_ON_DEMAND`. Loads the body via `loadContent()` of the instance, persists in the `workspaceService` temp root of the project. |
| `ZarniwoopInsightsService` | Hits → knowledge graph insights (see [knowledge-graph](knowledge-graph.md)). Optional, activated by `research_investigate`. |
| `ZarniwoopUsageCounter` | Persistent recording of provider calls per instance/modality, MongoDB collection `research_call_records`. Feeds `QuotaStatus`. |
| `QuotaCache` | In-memory TTL cache for `QuotaStatus` answers. Avoids per-call quota polling at the provider. |
| `SearchProviderFactory` | Builds concrete `SearchProviderInstance` objects per project from the documents under `_vance/config/research/`, caches them (Caffeine, 5min TTL), cleans up on the `ProjectEnginesStopRequested` event. Holds the parsed configs next to the instances, so that the gate reads them instead of settings. |
| `ZarniwoopSettings` | Setting key constants (`PREFIX_ENDPOINT`, `cooldownSubject(...)`, …). One source of truth for factory, dispatcher, tools. |
| `ZarniwoopException` | RuntimeException for hard failures within the service layer. |

---

## 3. Lifecycle & scope

**Provider instances are project-bound.** The cache key is `(tenantId, projectId)`. A call without project scope → `ZarniwoopException("research tools require a project scope")`. That ensures:

- Lifetime hangs on the `ProjectLifecycle`. If the project suspends (`ProjectEnginesStopRequested` event), all instances fly out of the cache, `dispose()` is called on each.
- Loaded bytes (PDFs, HTMLs, image bins via `ZarniwoopContentStore`) land in the `workspaceService` temp root of the project. The temp root disappears with the workspace (close/archive); a suspend leaves it.
- Duplicate instances across projects (project A and B both with `serper-main`) are deliberately accepted. Each has its own quota cache, its own cooldown, its own workspace. No reference counting.

**Setting cascade.** Endpoint definitions can live on any level (tenant, project, process). `SettingService.findByPrefixCascade(...)` resolves them — innermost level wins per key. Recommendation: endpoints are set tenant-wide (`_tenant`), per-project overrides only in exceptional cases (e.g. a `_user_*` project deactivates expensive providers).

---

## 4. Search contract

Data types live in `vance-toolpack`, package `de.mhus.vance.toolpack.research`:

### 4.1 `SearchRequest`

```java
record SearchRequest(
    String query,                  // free text, required
    SearchModality modality,       // ACADEMIC, WEB, …, required
    SearchTier tier,               // NORMAL | EXPERT, required
    int maxResults,                // > 0
    @Nullable Locale locale,
    @Nullable String pinnedProviderId,    // EXPERT-only: instance pin
    Map<String,Object> expertParams,      // site, filetype, dateFrom, …
    Map<String,List<String>> facets       // declared dimensions, §4.1a
)
```

#### 4.1a Facets

`facets` is the **structured** filter next to the free `expertParams`, and the difference is the bindingness:

| | `expertParams` | `facets` |
|---|---|---|
| Vocabulary | source-specific, free | declared, with values and labels |
| Unknown key | the source ignores it | the **source drops out of the candidate list** |
| Tier | EXPERT only | any |

Declared via `SearchProviderInstance.facets()` (type `de.mhus.vance.toolpack.facet.Facet`, shared with Centauri — see `centauri-service.md` §4.3a for key convention, value systems and the 500 cap). Semantics: **conjunction across the keys, disjunction within a key.**

**No field on the hit, and here more compelling than with the feed.** A search has no cursor: a hit discarded locally is one that does not move up, from a ranking of twenty there would be three, and one cannot reload. Therefore a provider that does not declare a chosen dimension is **skipped** instead of asked — silently delivering the unrestricted answer would be the worse half.

`OdeSearchCapabilities.facets` and `OdeSearchQuery.facets` carry the same across the Ode boundary; `GET /ode/search/facets?key=&parent=` delivers one tree level for taxonomies that are too large.

### 4.2 `SearchModality` (enum, fixed in v1)

`WEB`, `IMAGE`, `VIDEO`, `PDF`, `NEWS`, `ACADEMIC`, `ENCYCLOPEDIA`, `BOOK`, `MAP`, `CODE`, `INTERNAL_DOC`, `RAG`. New modalities require a PR — a silent add via add-on is deliberately not allowed, because tool schemas enumerate the values explicitly.

### 4.3 `SearchTier`

| Tier | Behavior |
|---|---|
| `NORMAL` | Standard dispatch. Cascade over all enabled instances of the modality; **the first non-empty result wins** (§9.3). |
| `EXPERT` | Extended filters (`expertParams`). If `pinnedProviderId` is set: no cascade, exactly this instance or empty. |

### 4.4 `SearchResult` & `SearchHit`

```java
record SearchResult(
    String query, SearchModality modality, String providerInstanceId,
    SearchTier tier,
    List<SearchHit> hits,
    int returnedCount, int droppedCount,
    @Nullable String note, @Nullable String errorMessage,
    Map<String,String> upstreamHeaders
)

record SearchHit(
    String title, String url,
    @Nullable String snippet, @Nullable String source,
    SearchModality modality,
    @Nullable ContentReference content,    // EMBED_TEXT / STASH_ON_DEMAND
    Map<String,Object> extras              // per-modality additions
)
```

`ContentReference` with `ContentInline.EMBED_TEXT` carries short bodies inline (abstracts, wiki lead snippets). `STASH_ON_DEMAND` marks bodies that the `ZarniwoopContentStore` loads lazily via `SearchProviderInstance.loadContent(...)`.

#### 4.4.1 The body channel — who reads it, and how much of it

Until 2026-08-19 **nobody** read it: `ContentReference` occurred in the whole tree only in the contract files
and in the protocols that produce it. OpenAlex and arXiv fetched the abstract, Wikipedia the
article extract (with an HTTP call of its own per hit, budget 3) — and the tool layer discarded
all of it. That has been fixed; the rule has applied since to both consumers, but with **two
different limits**:

| Consumer | Field | Capping | Rationale |
|---|---|---|---|
| LLM tools (`research_search`, `_expert`, `_rich`) | `body` in the hit row | **1000 characters**, cut at the last word, ending in `…` | an abstract ≈ 300–500 tokens; ten academic hits would be 3–5k per search |
| Search app (REST, app-search) | `SearchHitView.body` | **none** | in the browser characters cost nothing |

The capping is a **cost decision, not a technical one**: a thousand characters suffice to
judge whether a paper is the right one, and that is exactly what a search result is for. The `…` is in
the tool description with the hint to read the URL instead of quoting a capped body as complete
— otherwise a model quotes half a sentence as a whole one.

The LLM form arises in **one** helper (`SearchHitRows.shape(hit)`), and that is the actual
reason there is one: **three** tools shaped their hit row themselves, and only
`research_search` ran title/snippet/source through `UntrustedContent.collapseWhitespace`. A
shaping rule in three copies is how two of them end up without a hardening that the third
has — and introducing a thousand-character foreign text there unprotected would have turned an untidiness into a
problem.

**Everything the provider wrote is hardened, `extras` included**, and the
canonical fields are set **last**. Both halves count: `extras` is as foreign as the
title next to it, and a provider that can put a `title` key into `extras` would overwrite the
already collapsed value with raw text — the hardening this helper centralizes would be opt-out at the
far end. Numbers and booleans pass through unchanged, everything textual through
`collapseWhitespace`.

**`STASH_ON_DEMAND` is still half wired.** `loadContent` is implemented only in `OdeSearchInstance`
(§5a), **none** of the ten built-in protocols overrides it, and the only
caller is the `content` endpoint of the search app. Short bodies therefore belong inline; for Wikipedia
(full text instead of snippet) and PubMed (which today delivers no abstract at all) a `loadContent`
is planned.

### 4.5 `SearchProtocol` (SPI)

```java
interface SearchProtocol {
    String id();                                    // "serper", "pubmed", …
    String displayName();
    Set<SearchModality> modalitiesSupported();
    Set<SearchTier> tiersSupported();
    SearchProviderInstance instantiate(ProviderInstanceConfig cfg);
}
```

`ProviderInstanceConfig` carries `instanceId`, `protocolId`, `baseUrl`, `credentialKey` and `extras` (all setting suffixes outside the four basic fields).

### 4.6 `SearchProviderInstance`

```java
interface SearchProviderInstance {
    String id(); String displayName();
    Set<SearchModality> modalities();
    Set<SearchDomain> domains();              // WEB / ACADEMIC / NEWS / …
    Set<SearchTier> tiers();
    ProviderAvailability availability(SearchScope);
    Optional<QuotaStatus> currentQuota(SearchScope);
    @Nullable String statusText(SearchScope); // default null
    String promptHint();                       // default ""
    SearchResult search(SearchRequest, SearchScope);
    default LoadedContent loadContent(ContentReference, SearchScope);
    default void dispose();
}
```

`promptHint()` is the markdown description that the plan recipe renderer injects into the source catalog — *"PubMed indexes biomedical literature…"*. Add-on providers carry their hint themselves.

---

## 5. Built-in provider catalog

The `vance-brain` default bundle brings these protocols:

| Protocol ID | Class | Modalities | Key needed? | Description |
|---|---|---|---|---|
| `serper` | `SerperProtocol` | WEB, IMAGE, VIDEO, PDF, NEWS | **yes** (`X-API-KEY`) | Commercial Google SERP provider. Free tier 2,500 calls/month. Serves the four multimedia modalities from one source. |
| `wikipedia` | `WikipediaProtocol` | ENCYCLOPEDIA, WEB (fallback) | no | REST API. One language per tenant (setting `baseUrl` with `de.wikipedia.org` / `en.wikipedia.org`). Lead snippets inline. |
| `openalex` | `OpenAlexProtocol` | ACADEMIC | no | Scholarly works, 250M+ papers. Polite pool via `contactEmail`. Abstracts inline (inverse-index reconstruction). |
| `arxiv` | `ArxivProtocol` | ACADEMIC | no | Atom XML API. STEM preprints. Abstracts inline. |
| `pubmed` | `PubMedProtocol` | ACADEMIC | no (optional API key for 10 req/s) | NCBI E-utilities, two-call flow (esearch → esummary). MEDLINE biomedicine. Abstracts v2 (efetch). |
| `openlibrary` | `OpenLibraryProtocol` | BOOK | no | Internet Archive book index. |
| `hackernews` | `HackerNewsProtocol` | NEWS, WEB (secondary) | no | Algolia HN search API. Tech news + discussions. |
| `searxng` | `SearXNGProtocol` | WEB, NEWS, IMAGE, VIDEO, PDF, ACADEMIC, CODE | no (self-hosted) | Metasearch over an own instance (`GET /search?format=json`). Category mapping per modality (`general`/`news`/`images`/`videos`/`files`/`science`/`it`); `format=json` must be on at the instance — otherwise a **configuration** message ("does not serve JSON"), no cooldown. |
| `exa` | `ExaProtocol` | WEB, NEWS, ACADEMIC | **yes** (`x-api-key`) | Neural search via the REST API (`POST /search`). `category: news`/`publication` maps NEWS/ACADEMIC; highlights as body channel. Free account: $10 credits/month, `402` = exhausted (§9.3). |
| `firecrawl` | `FirecrawlProtocol` | WEB, NEWS, IMAGE | **optional** (bearer; keyless = free tier) | `POST /v2/search`, `sources` per modality (web hits carry `description` as body, news `snippet`, images `imageUrl` as extra). `GET /v2/team/credit-usage` feeds `currentQuota()`. Keyless: per-IP limits without SLA (relaunch 2026-08-28) — belongs behind contract sources in the fallback chain. |
| `ode` | `OdeSearchProtocol` | **the source declares** | optional (bearer) | Third-party application that embeds `vance-ode-zarniwoop`. See §5a. |

Routing hint: with several ACADEMIC instances (OpenAlex + arXiv + PubMed active at the same time) the `ZarniwoopResearchService` decides via the plan recipe which source has which affinity to the concrete question — the `ZarniwoopService` dispatcher alone cascades rigidly in the defined order.

**Add-on protocols.** Any further `@Component` beans that implement `SearchProtocol` are collected by the `SearchProviderFactory` at boot (constructor `List<SearchProtocol>`). Add-ons need no intervention in `vance-brain` — they bring their protocol and their setting form extension.

---

## 6. LLM tools

Six tools, common `research_` prefix. All run via the `ZarniwoopService` dispatcher; modality is a parameter, not a tool axis. The first five are read-only (corpus back into the turn); `research_document` is the only **mutating** one — it persists the result (see §7a).

| Tool | What it does | When to use |
|---|---|---|
| `research_search` | Standard hit list for `(query, modality)`. `tier=NORMAL`. | First contact with a question — the LLM does not know the provider, wants to see hits. |
| `research_search_expert` | Extended filters (`site`, `filetype`, `dateFrom`, `dateTo`, `domain`, optional `pinnedProviderId`). `tier=EXPERT`. | Targeted deepening: "only arxiv.org", "only 2024-2026", "only PDFs". |
| `research_rich` | Mixed-modality pass: WEB + IMAGE + VIDEO + NEWS in one call, one query. | "What is there about X" — the LLM wants visual context + web in one step. |
| `research_investigate` | Curated pipeline (see §7). Plan recipe → multi-source search → evaluate recipe → RankedHitSet. | Deep research questions where hit filtering has value — biomed reviews, cross-discipline synthesis. |
| `research_document` | Curated pipeline **+ synthesis + persistence** (see §7a): writes a markdown document, attaches sources as notes, returns pointer + summary. Mutating (`CREATE`). | When the deliverable is a **document** instead of a chat answer — "research X and write it down", background research, handover to sub-work. |
| `research_providers` | Read-only: lists all instances in the current project scope plus availability, quota status, cooldown state. | The LLM may look before the search at what is available at all. The UI uses it for the provider overview. |

Tool schemas are modality-agnostic in `vance-toolpack` — a new modality comes as a new enum value, not a new tool.

The hit row of the three search tools carries `title`/`url`/`snippet`/`source`, the per-modality `extras`
(`imageUrl`, `doi`, `citedByCount`, `videoId`, …) and — where the source delivers text of its own — a
capped `body` (§4.4.1).

---

## 7. Curated research pipeline (`ZarniwoopResearchService`)

Three-phase pipeline behind `research_investigate`:

### Phase 1 — Plan

`LightLlmService.callForJson(...)` with recipe `zarniwoop-research-plan`. Input: free-text question + available providers (rendered as the Pebble variable `{{ providers }}` from the `promptHint()` strings). Answer:

```json
{
  "searches": [
    {"query": "…", "modality": "ACADEMIC", "sourceAffinity": {"openalex": 1.0, "pubmed": 1.4}},
    {"query": "…", "modality": "WEB", "sourceAffinity": {"serper-main": 1.0}}
  ],
  "rationale": "…"
}
```

The plan recipe is `internal: true` (see [light-llm-service §3](light-llm-service.md)) — no spawn path, only the LightLlm API.

### Phase 2 — Multi-source search

Parallel `ZarniwoopService.search(...)` calls (own `ExecutorService`), one `CompletableFuture` per plan entry. Hits are annotated with their source (`providerInstanceId`) and the plan affinity and deduplicated in a `Map<HitKey, HitWithKey>` (URL-normalized).

### Phase 3 — Evaluate

`LightLlmService.callForJson(...)` with recipe `zarniwoop-research-evaluate`. Input: the deduplicated hits + original question. Answer per hit:

```json
{
  "verdicts": [
    {"key": "…", "verdict": "keep|drop", "relevanceScore": 0.0..1.0, "reason": "…"}
  ]
}
```

Final score = `relevanceScore × sourceAffinity` (plan output). Survivors are sorted, dropped hits are returned separately as `DroppedHit` (with reason — important for audit + LLM explanation).

### v1 gaps (deliberate)

`RankedHitSet.refineDepth = 0` marks two reserved extension points:

- **Deepen.** No per-hit content fetch. The evaluate recipe sees title + snippet + source and decides without a body dive.
- **Refine.** No second query wave. The plan produces one wave; with a thin result the caller (or end user) decides whether to refine.

Both gaps are additively extensible without a contract change.

---

## 7a. Curated research → persisted document (`research_document`)

`ResearchDocumentService` sits **one layer above** `ZarniwoopResearchService` and is a **superset** of `research_investigate`, not a second research path: it calls the same `investigate(...)`, but processes its `RankedHitSet` not in the turn, but into a persisted document.

**Delimitation (the core decision).** `research_investigate` returns the corpus **into the turn** — good when the caller thinks about it inline. `research_document` returns only a **pointer + summary**; the corpus lands in the document instead of in the context window. A parent process can thereby hand over the (potentially large) document and afterwards continue with range reads / grep + the summary, instead of keeping the whole body in context.

**Flow (one call, no process spawn):**

1. `investigate(question, scope, ctx)` → `RankedHitSet` (empty `keptHits` ⇒ abort with a clear message, **no** empty document).
2. Synthesis via `LightLlmService.callForJson(...)` with recipe `research-synthesize` (`internal: true`, engine `jeltz`, alias `default:research-synthesize,default:analyze`). Input: question + the top hits (title/URL/snippet/relevanceNote) + `gaps` as Pebble vars. Output: `{title, body, summary, tags}`; `body` cites sources inline as `[n]`, **without** a reference list (the URLs hang on as notes).
3. `DocumentService.createText(...)` writes the document (default path `research/<slug-of-the-question>.md`, collision → `-N`; explicit `path` possible).
4. `setSummary(...)` stamps the summary machine-readably onto the document (cheap reuse handle for later processes).
5. Per `RankedHit` one `addNote(...)` — source as sticky-note citation (`title — relevanceNote`).

**Role separation in the document:** notes = source citations; `summary` field = abstract; `tags` = marker tag `research` + synthesizer tags + caller tags. Deliberately separated, not mixed.

**Permission.** No SYSTEM bypass: the tool resolves the project like `doc_write`, enforces `Action.CREATE` **before** the research (fail-fast, no burned tokens) and writes under the `WriteActor` authority of the caller. A caller can only create a document where they have `CREATE`.

**Body depth** inherits the v1 gap from §7: synthesis runs from snippet + relevanceNote, not from full texts. The **deepen** extension point (§12) is the lever for deeper documents — orthogonal, retrofittable without a contract change.

Routing hint for agents: manual `_vance/manuals/research-to-document.md` (+ cross-reference in `search-tools.md`), also discoverable via `how_do_i`.

---

## 8. Configuration

### 8.1 Endpoint documents

**One document per provider instance:** `_vance/config/research/<id>.yaml`. **The
file name is the id** and freely choosable (`serper-main`, `serper-eu`,
`pubmed`, `wiki-de`, `home-searxng`).

**Shipped source documents.** The classpath layer carries the keyless
built-ins (`wikipedia`, `openalex`, `arxiv`, `pubmed`, `openlibrary`,
`hackernews`, `firecrawl-keyless`) plus a **disabled** `searxng` example
(a runnable instance URL cannot be invented by anyone for the operator). A
fresh installation thereby has search sources immediately; a document of the same name
under `_tenant` or in the project replaces the shipped one completely.

The cascade is that of the `DocumentService` — project → `_tenant` → classpath,
innermost wins, and does so **as a whole per path**: a project document
replaces the same-named `_tenant` document completely, it is not merged
per field.

```yaml
# _vance/config/research/serper-main.yaml
$meta:
  kind: vance-research-source
protocol: serper
baseUrl: https://google.serper.dev
apiKey: "{{secret:research.serper-main.apiKey}}"
enabled: true
```

| Field | Type | Required | Meaning |
|---|---|---|---|
| `protocol` | string | **yes** | Protocol ID — must match a `SearchProtocol` bean. Without `protocol` the source is ignored by the `SearchProviderFactory`. |
| `baseUrl` | string | depends | Provider-specific endpoint. Default falls back protocol-internally (e.g. PubMed → `https://eutils.ncbi.nlm.nih.gov/entrez/eutils`). |
| `apiKey` | string | depends | Credential. Serper: required. PubMed: optional (lifts rate limit 3→10 req/s). See below. |
| `enabled` | bool | no | Missing value = `true`. `false` leaves the instance in the cache, but `ZarniwoopGateService` rejects dispatches. |
| any further | free | no | Passed on as `extras` to `instantiate(ProviderInstanceConfig)` — in their YAML form, a list stays a list. Examples: `contactEmail` (OpenAlex, PubMed), `capsTtlSeconds` (`ode`, §5a.4), `userAgent`. |

**The credential does not necessarily stand in the document.** `apiKey` takes two
forms, and which of them is right is decided by the person setting it up:

- `"{{secret:<key>}}"` — reference to a `PASSWORD` or `HIDDEN` setting or
  a vault entry. Encrypted at rest.
- `"{noop}sk-abc123"` — declared literal. Stands in plain text in the document, is
  therefore readable for anyone with project READ and travels via WebDAV and into an
  export.

It is resolved **per call** in the factory, via `resolveForConnector` (a
search source is a connector, not a dynamic element) — a rotated secret
takes effect without cache expiry. The protocols get a `Supplier` in the
`ProviderInstanceConfig` and no longer read settings themselves; that is the
reason why Serper's fallback on `web.serper.apiKey` was dropped (that
setting lives on, but belongs to the standalone `web_search` tools).

**Creation happens via templates.** For every shipped protocol there is a
document template `research-source-<protocol>`, tag
`source`. It pins its target folder (`folder:`), asks only the
protocol-specific fields and writes the file to the right place.

**The document carries a kind: `vance-research-source`.** The marker
(`$meta.kind`) stands in every template, in the setup wizard and in the form itself;
it is what opens the document in the web UI in its editing form
(kind registry, like `vance-scheduler`). **Kind and location are independent**: a
document with this kind is a source definition anywhere in the project —
it is *active* only under `_vance/config/research/`. Documents from before the kind
get their kind line from the schema migration `2026-10-03_001` or on the
first save from the form — and a `doc_write` without `kind` into the
config tree assigns it automatically via location detection (next paragraph).

**Validation** via the `KindHandler` `ResearchSourceKindHandler`
(`kind_validate` / `POST /documents/validate`) — findings are adverbial and
block no write. The codes mirror what the
`SearchProviderFactory` otherwise does silently (drop the source):

| Code | Level | Trigger |
|---|---|---|
| `research-source-parse` | ERROR | Body is not a YAML mapping |
| `research-source-protocol` | ERROR | no `protocol` set |
| `research-source-protocol-unknown` | ERROR | Protocol id unknown (the message names those installed here) |
| `research-source-base-url` | WARNING | no `baseUrl` — most protocols refuse `instantiate` |
| `research-source-credential-undeclared` | WARNING | `apiKey` is neither a `{{secret:…}}` reference nor a declared `{noop}` literal |

`detects()` is deliberately **not** implemented for this kind: the body form
is the shared `SourceConfig` form (feeds and Jaglan mounts look exactly the same),
a detector would claim foreign documents. But `detectsPath()` is:
the folder `_vance/config/research/` belongs exclusively to
this subsystem, so *the location* is the marker. A `doc_write` without `kind`
into this tree lands as `vance-research-source` instead of as `text` — so that
the validation above also runs on that path, and a broken body reports itself
instead of silently disappearing as prose. The body marker `$meta.kind` remains the
lasting safeguard; location is detected before body (order in
`KindRegistry.detectKind(path, content)`).

### 8.2 Routing defaults

| Key | Meaning |
|---|---|
| `research.default.<modality>` | Default provider instance ID that the dispatcher tries first (lower-case modality). E.g. `research.default.academic = openalex`. |
| `research.fallback.<modality>` | Comma-separated list of fallback instances. E.g. `research.fallback.academic = pubmed,arxiv`. |

**Shipped defaults (since 2026-10-05).** Without a setting, the delivery chain stored in
`ZarniwoopSettings` runs — it names desired instances, and an
**unconfigured instance id is silently skipped**: the chain degrades instead of
failing (what does not exist as a source document incurs no cost and creates no
error).

| Modality | `research.default.<m>` | `research.fallback.<m>` |
|---|---|---|
| `web` | `exa` | `firecrawl,firecrawl-keyless,searxng,wikipedia,hackernews` |
| `news` | `exa` | `firecrawl,hackernews,searxng` |
| `image` | `firecrawl` | `serper,searxng` |
| `video` | `serper` | `searxng` |
| `pdf` | `serper` | `searxng` |
| `academic` | `openalex` | `pubmed,arxiv` |
| `encyclopedia` | `wikipedia` | — |
| `book` | `openlibrary` | — |

Order logic: **contract before keyless before self-hosted before built-in** — a paid
source answers first, an exhausted one steps aside (§9.3), the next takes over.
A set setting replaces the chain completely; a setting set **explicitly empty**
means "no chain" — then the order from `SearchProviderFactory.assemble(scope)` applies.

Both keys are preferably maintained via the setting form **`research-routing`** (§8.4); raw they remain settable via `setting_set`, and project overrides override the `_tenant` values via the normal cascade.

### 8.3 Service-wide knobs

| Key | Default | Meaning |
|---|---|---|
| `research.quota.cache.ttlMinutes` | 5 | `QuotaCache` TTL per provider instance/modality. |
| `research.factory.cache.ttlMinutes` | 5 | `SearchProviderFactory` cache TTL before a rebuild from the documents happens. A change to a source document shortens that via `SourceConfigDocumentListener` — a `_tenant` write invalidates **all** projects of the tenant, because the configuration cascades and the cache is keyed per project. |
| `research.log.retentionDays` | 30 | Retention period of the `research_call_records` audit log. |

### 8.4 No setting form any more

There was one (`_vance/setting_forms/research.yaml`) with eight hard-wired
instance ids and a `computed:` block per endpoint that added the `.protocol` setting.
It is **deleted**. The reason was never convenience: the id sat in the
setting *key*, and the form engine renders only the *value* as a template — a
form for `research.endpoint.<freely-chosen>.*` is not buildable. Hence the
fixed slots, hence "further ones run via raw settings".

With one document per instance the problem disappears, and in place of the
form come the templates from §8.1 and, on the document itself, the
editing form of the kind `vance-research-source`. What **remains** is the routing
(§8.2): there the key names a modality, i.e. an enum value, and a form can
render that: the setting form **`research-routing`**
(`_vance/setting_forms/research-routing.yaml`) — per modality a `default` field
as a picker over the configured sources (`choicesFrom: research-sources`,
[setting-forms §3](setting-forms.md#dynamic-choices-choicesfrom)) and a
`fallback` field as a comma list. Research configuration thereby has a surface for both
sides: sources as documents with a kind form (§8.1),
routing as a setting form. When creating new source templates the form
need not be touched — the choices come live from the document inventory.

Add-on protocols bring their own template — it lies in the resources
of the module that defines the protocol. A template without its protocol would be
useless.

---

## 9. Failure handling & cooldowns

Zarniwoop has **no cooldown mechanics of its own**. Hard failures are passed on to `AgrajagChecker`, which writes a cooldown entry via `ToolHealthService`:

```
Subject:    research:<providerInstanceId>:<modality>
Scope:      PROJECT
Source:     Throwable (provider-specific classification in AgrajagChecker)
```

That has two important properties:

1. **Modality-isolated.** An image 429 from `serper-main` does not cut off web searches of the same instance.
2. **Instance-isolated.** An outage of `serper-main` does not cut off `serper-eu`.

During an active cooldown `ZarniwoopGateService` skips the instance and the dispatcher continues through the cascade.

### 9.1 ProviderAvailability steps

| `ProviderAvailability` | What the dispatcher does |
|---|---|
| `READY` | Call. |
| `EXHAUSTED` (quota empty) | Skip, without a new cooldown — quota state is revalidated periodically via `QuotaCache`. |
| `COOLDOWN` (`AgrajagChecker` active) | Skip until cooldown end. |
| `DISABLED` (`enabled=false` or no `baseUrl`) | Skip permanently (until setting reload). |

### 9.2 Soft vs hard failure

`SearchResult.errorMessage != null` → soft failure, no cooldown, dispatcher cascades on. (Example: PubMed is called with `modality=WEB` — soft failure, since the modality is not supported.)

Throwable from `search(...)` → hard failure, goes to Agrajag, cooldown entry.

### 9.3 Typed states: exhaustion and rate limit (since 2026-10-05)

Two states are **not analysis cases** and therefore do not run as a generic
hard failure through Agrajag:

| State | Signal (contract in `vance-toolpack.research`) | What the dispatcher does |
|---|---|---|
| **Quota exhausted** | `SearchQuotaExceededException` with `resetsAt` — the protocols throw it on `402` / "out of credits" (Exa: credits/key budget, Firecrawl: plan credits) | Quota cooldown until `resetsAt` (otherwise 24 h) on `research:<instance>:<modality>`, **cascade continues**: the source steps aside instead of taking the search with it. No Agrajag — an empty quota is a known, scheduled state, not a defect |
| **Rate limit / pressure** | `SearchProviderHttpException` (status + parsed `Retry-After`; implements `RetryAfterError`) | Hard failure → Agrajag; the pattern rule `cooldown: header:retry-after` now triggers the **real** hint — the line had always stood in `_vance/agrajag/error-patterns.yaml`, before it silently fell back to 30 s |

Both paths share `applyQuotaCooldown` with the proactive gate (§9.1): the same
subject form, the same userId logic. That **empty results are passed on** (§4.3) is
the same way of thinking: a default that knows nothing does not starve its fallbacks —
"empty is no error" and "empty is no result" apply at the same time.

---

## 10. Metrics

Micrometer counters and timers, all under `vance.research.*`. Tags are low-cardinality (see CLAUDE.md §Metrics) — never `tenantId`/`projectId`/Mongo ids as a tag.

| Metric | Tags | What |
|---|---|---|
| `vance.research.dispatch` | `modality`, `tier`, `outcome` (`success`/`empty`/`error`/`disabled`/`cooldown`) | Counter of all dispatcher calls. |
| `vance.research.provider.calls` | `protocol`, `instance`, `modality`, `outcome` | Counter per provider instance call. |
| `vance.research.provider.duration` | `protocol`, `instance`, `outcome` | Timer per provider call. |
| `vance.research.curated.runs` | `outcome` (`success`/`plan_failed`/`evaluate_failed`/`empty`) | Counter over `ZarniwoopResearchService` pipeline runs. |
| `vance.research.curated.duration` | `outcome` | Timer of the curated pipeline (phase 1 + phase 2 + phase 3 together). |
| `vance.research.quota.lookups` | `instance`, `modality`, `source` (`cache`/`provider`) | How often quota was drawn from cache vs. provider call. |

Scrape endpoint: `/actuator/prometheus`.

---

## 11. Audit & usage counter

`ZarniwoopUsageCounter` writes a row into the MongoDB collection `research_call_records` for every provider call:

```
{ tenantId, projectId, instanceId, protocol, modality, tier,
  queryHash,                  // SHA-256 of the query string, not the plain text
  hitCount, ok, errorMessage,
  startedAt, durationMs }
```

Retention via `research.log.retentionDays`. No plain-text query in persistence (privacy / logs are not for content). From it `currentQuota()` (provider-specific) gets its consumption numbers for locally tracked quotas.

---

## 12. Status & roadmap

**v1 (productive).** All classes named in §2 are implemented, all protocols listed in §5 run — including `ode` (§5a), whose Ode counterpart `vance-ode-zarniwoop` lies in the Ode repo, and since **2026-10-05** the three REST sources `searxng`/`exa`/`firecrawl` including exhaustion fallbacks (§9.3), delivery routing (§8.2) and shipped keyless source documents (§8.1). Wire decision "REST instead of MCP" incl. free-tier calculation and live probes: `planning/archive/zarniwoop-exa-firecrawl-searxng.md`. Setting form `research-routing.yaml` (§8.4) maintains the routing. `ZarniwoopResearchService` runs behind `research_investigate`; `ResearchDocumentService` behind `research_document` (§7a). Tests in `vance-brain/src/test/java/de/mhus/vance/brain/zarniwoop/`.

**v2 — extension points:**

- **Deepen.** Per-hit body fetch (`loadContent()`) as an optional step between phase 2 and phase 3 of the curated pipeline. Helps with abstracts that do not come inline (e.g. PubMed efetch). Activation flag: `RankedHitSet.refineDepth > 0`.
- **Refine.** Second plan wave if phase 3 delivers hits under threshold. The LightLlm recipe renders "the first hits were X, rephrase the search".
- **Re-rank recipe** (`research.rerank.recipe`) — generic LLM-based re-ranking as an optional phase, orthogonal to the curated pipeline.
- **`LocalIndexProtocol`** — connecting the RAG stack to the SPI, so that knowledge base hits land in the same pipeline as web/academic hits.
- **Multi-language Wikipedia** — per tenant currently one language. v2: several `wiki-<lang>` instances in parallel with language routing.

The order is prioritized by caller need — so far there is no hard driver for a concrete roadmap.

---

## References

- Implementation: `repos/vance/server/vance-brain/src/main/java/de/mhus/vance/brain/zarniwoop/`
- Toolpack contract: `repos/vance/server/vance-toolpack/src/main/java/de/mhus/vance/toolpack/research/`
- Setting form: `repos/vance/server/vance-brain/src/main/resources/vance-defaults/_vance/setting_forms/research.yaml`
- Recipes: `repos/vance/server/vance-brain/src/main/resources/vance-defaults/_vance/recipes/zarniwoop-research-plan.yaml`, `zarniwoop-research-evaluate.yaml`, `web-research.yaml`, `research-synthesize.yaml` (§7a)
- Manuals: `_vance/manuals/search-tools.md`, `_vance/manuals/research-to-document.md` (§7a), `_vance/manuals/ode-search-source.md` (§5a)
- Ode counterpart (§5a): `repos/vance-ode/vance-ode-zarniwoop/`, guard in `repos/vance-ode/vance-ode-core/src/main/java/de/mhus/vance/ode/inbound/`
- Tests: `repos/vance/server/vance-brain/src/test/java/de/mhus/vance/brain/zarniwoop/`
- Planning history (older, broader, partly forward-looking): `planning/archive/zarniwoop-service.md`, `planning/zarniwoop-ode.md` (§5a)
