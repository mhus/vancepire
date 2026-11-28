---
triggers: search, web search, recherche, suchen, "look up", find information online, "what does the web say", project memory, do we have, haben wir was zu, research_search, research_rich, research_search_expert, research_providers, research_investigate, research_document, investigate, "research the topic", "best sources", "find me the best", "research and save", "write up the research", web_search, memory_search
summary: How to pick between memory_search (project-local), research_search / research_rich / research_investigate (web corpus), research_document (research saved as a document), and the deferred legacy web_search tool. Check memory first; on the web side everything goes through the research_* family.
---
# Search tools — picking the right one

The web-search surface is **`research_search`** (modality-aware) plus
**`research_rich`** (multi-modality fan-out) — both routed through the
project's search-source documents so the operator controls
which provider serves each modality. The legacy `web_search` tool still
exists as a fallback; prefer the `research_*` successors. Images, videos,
PDFs and news are modalities of `research_search`.

## Before going to the web — check the project first

If the user could plausibly already have something on this topic
(notes, prior research, documents they uploaded), reach for
`memory_search query=<text>` first. It searches the project's
auto-indexed memory (`documents/` and friends) and is the
cheapest, freshest, most context-aware source you have. Hits
there save a web round-trip and tie the answer to the user's own
material — which is almost always what they want.

Web tools below kick in when the project memory comes up empty
or when the user explicitly asks for fresh external information
("what's the latest", "search the web for …").

## When to consult

You're about to call a search tool and want to make sure the
mix of results matches the user's intent — or you got back too
little of the right kind and want to know which `modality` or
which tier to use.

## The toolset

### `research_search` — modality-aware default

`research_search query=<text> modality=<web|image|video|pdf|news|academic|book|encyclopedia|internal_doc> num=<1..10>`

The one search-tool to know. `modality` defaults to `web`; set it
explicitly when you want images, videos, PDFs, news, …. The
dispatcher routes to the project's configured endpoint for that
modality (`research.default.<modality>`) and falls back through
`research.fallback.<modality>` on failure.

Result shape per hit: `title`, `url`, `snippet`, `source`, plus
per-modality extras inlined directly (e.g. `imageUrl` for images,
`embedFence` for YouTube videos, `sizeBytes` / `contentType` for
PDFs). Render in your reply by drawing from whichever extras are
present:

- web/news/encyclopedia/internal_doc hits → `[Title](url)` Markdown
- image hits → `![alt](imageUrl)` Markdown (validated by the
  protocol — drop in verbatim)
- video hits → drop the `embedFence` verbatim
- pdf hits → `[Title](url)` Markdown (the Web-UI renders PDF
  cards automatically)

Use when:

- *"Search for something about X"*, *"find articles about Y"*, *"references for Z"*
- The user asks for a specific media type — pass `modality=image`
  for pictures, `modality=video` for videos, `modality=pdf` for
  papers/reports/standards.

### `research_rich` — mixed view of a topic

`research_rich query=<text>`

Fans out web + image + video + pdf in parallel and returns one
bucketed result:

```
{
  "query": "Lisbon",
  "text":   { "results": [...], "count": 4 },
  "images": { "results": [...], "count": 4 },
  "videos": { "results": [...], "count": 2 },
  "pdfs":   { "results": [...], "count": 2 }
}
```

Each bucket is independently validated (images HEAD-probed,
videos oEmbed-checked, PDFs Content-Type-checked). Compose your
reply by drawing from whichever buckets fit.

Use when:

- *"Show me something about X"*, *"what do you find on Y"*, *"give me
  an impression"*, *"images and videos of Z"*
- Topic-style questions where the user might want a few of each
  format.
- You're unsure which single modality fits best.

Sub-limits are fixed in v1 (text=4, images=4, videos=2, pdfs=2).
For deeper text research, call `research_search modality=web num=10`
directly — `research_rich`'s text bucket is intentionally capped.

### `research_search_expert` — precise filter control (deferred)

`research_search_expert query=<text> modality=<...> instance=<endpoint-id> site=<host> filetype=<ext> dateFrom=<yyyy-MM-dd> dateTo=<yyyy-MM-dd> domain=<...> locale=<tag> num=<1..10>`

Deferred (not in the default tool manifest) — activate via
`tool_description` when the user explicitly asks for finer control:

- **Pin a specific endpoint** (`instance=wiki-de` to force the
  German Wikipedia mirror, `instance=serper-eu` to force a
  specific Serper region). Pinned endpoints bypass the default
  cascade — no fallback.
- **Site / filetype filters** when the user wants results only
  from `arxiv.org` or only PDFs from a topic search.
- **Date range** for "only from 2024", "before March".
- **Locale** for `de` / `en-US` / `fr-CA` routing where the
  protocol speaks language-specific endpoints.

Use when:

- *"Find me only arxiv papers from 2024"*
- *"From the English Wikipedia"*
- *"Only PDFs on topic X"*
- The default-cascade picked a provider that the user didn't want
  (look at `research_providers` to see the inventory, then pin).

### `research_investigate` — curated, scored corpus

`research_investigate question=<text>`

The slow path. Hands the question to a plan-LLM that decides which
modalities to query (web, encyclopedia, academic, …), runs the
searches in parallel through `research_search`'s dispatcher, then
asks an evaluate-LLM to score and filter the hits. Returns a
ranked corpus (`results` sorted by `finalScore` desc plus a
`dropped` list with reasons) — **not a written report**. You
compose the user-facing answer from those hits yourself.

`finalScore = relevanceScore × sourceAffinity`. The plan-LLM
decides source affinity per question ("medieval guild" → high
encyclopedia/academic, low news; "AI launch this week" → high
news/web, low encyclopedia). Each hit row carries both numbers
plus the multiplier that was applied, so you can see why a hit
ranks where it does.

Use when:

- *"Research X for me"*, *"find the best sources on Y"*, *"what
  is known about Z"* — anything where the user wants curation.
- The first `research_search` returned a flat list and the user
  wants a quality-ranked, multi-source pass instead.
- A question where source authority matters (academic, news,
  encyclopedia mixing) and you'd otherwise have to weight by hand.

Expect 5–30 seconds of latency — two LLM calls (plan + evaluate)
plus the search fan-out. `research_search` is the right answer
when you only want raw hits.

Anti-patterns:

- Calling `research_investigate` and then ignoring its scoring.
  If the user asked for raw results, `research_search` is faster
  and cheaper.
- Asking it to "answer" the question. Output is hits, not prose.
- Calling it for memory-lookups. If the user's project already has
  notes on the topic, `memory_search` is the right first stop.

### `research_document` — research saved as a document

`research_document question=<text> [path=<...>] [tags=[...]]`

Same pipeline as `research_investigate`, but instead of handing the
corpus back into the turn it **writes a document**: it synthesizes a
Markdown answer, saves it (default `research/<slug>.md`), stores a short
summary on it, and attaches every source as a sticky-**note** citation.
Returns a *pointer* — `path`, `summary`, `tags` — not the body.

Use when the deliverable is a *document*, not a chat answer: "research X
and write it up", "make a document about Y", "look into Z in the
background". The point is to keep a large corpus **out** of your context
— afterwards work the document with `doc_read` ranges / grep plus the
returned summary, don't pull the whole body back in.

Pick `research_investigate` instead when you want the raw ranked hits in
front of you to reason over right now. Full how-to:
`manual_read('research-to-document')`. It creates a document, so it needs
write access to the project.

### `research_providers` — inventory probe (deferred)

`research_providers` (no params)

Returns the list of provider instances assembled for the current
project — instance id, protocol, modalities served, availability
(`READY` / `NO_CREDENTIALS` / `QUOTA_EXHAUSTED` / `COOLDOWN` /
`DISABLED`), and current quota where the protocol exposes one.

Use when:

- You want to pin a specific endpoint via `research_search_expert`
  and need to know what's available.
- A search returned `"no provider instance"` and you want to tell
  the operator what's missing.
- The user asks "which search backends do we have configured?".

## Default providers per modality (out of the box)

Shipped keyless source documents live under `_vance/config/research/` on the
classpath and are overridden per tenant/project by a document of the same
name. The routing chain (`research.default.<modality>` /
`research.fallback.<modality>`) walks the candidates in order; a source that
is not configured is skipped silently, so the chain degrades instead of
failing.

| Modality | Default | Fallback chain | Notes |
|---|---|---|---|
| `web` | `exa` | `firecrawl`, `firecrawl-keyless`, `searxng`, `wikipedia`, `hackernews` | contract → keyless → self-hosted → built-in |
| `news` | `exa` | `firecrawl`, `hackernews`, `searxng` | |
| `image` | `firecrawl` | `serper`, `searxng` | |
| `video` | `serper` | `searxng` | |
| `pdf` | `serper` | `searxng` | |
| `academic` | `openalex` | `pubmed`, `arxiv` | polite-pool via `contactEmail` |
| `encyclopedia` | `wikipedia` | — | inline extract |
| `book` | `openlibrary` | — | |

Shipped and enabled (keyless): `wikipedia`, `openalex`, `arxiv`, `pubmed`,
`openlibrary`, `hackernews`, `firecrawl-keyless`. `searxng` ships as a
disabled example until an instance URL is placed. `exa`, `firecrawl` (with
key) and `serper` need credentials — until an operator creates those source
documents they are simply skipped.

**Exhausted sources step aside.** When a credited source runs out (402 /
"out of credits") it is cooled down until its quota returns, and the next
candidate in the chain answers. A source that answers "nothing found" does
not end the chain either — an empty default does not starve its fallbacks.
Neither is an error you need to react to: compose the answer from what came
back. If *everything* came back empty, say so.

Operators can override defaults / fallbacks in any project via
`research.default.<modality>` and `research.fallback.<modality>` settings
(Setting-Form "Research — Search Routing"). Use `research_providers` to list
the inventory live.

Each source is itself a document — `_vance/config/research/<id>.yaml`,
one per provider instance, the filename being the instance id, always
carrying the `$meta.kind: vance-research-source` marker (it opens the
document in its editing form). An
operator adds one via the per-protocol create-dialog template
("Search source: …") or, on explicit request, the setup creator — a
chat agent does not set sources up on its own.

## Decision shortcut

| User signal | Tool |
|---|---|
| "What's there about X?", "show me something about Y" | `research_rich` |
| "Find me the sources on X", citations needed | `research_search modality=web num=10` |
| "Images of Lisbon", "what does X look like?" | `research_search modality=image` |
| "Video about X", "play a video" | `research_search modality=video` |
| "Find me the PDF", "where is the paper on X?" | `research_search modality=pdf` |
| "Current news on X" | `research_search modality=news` |
| "Wikipedia on Y" | `research_search modality=encyclopedia` or `research_search_expert instance=wiki-de` |
| "Find papers about Z" | `research_search modality=academic` |
| "Only arxiv, only PDFs from 2024" | `research_search_expert` |
| "Research X", "find the best sources", multi-source quality ranking | `research_investigate` |
| "Research X and write it up / make a document / look into it in the background" | `research_document` |
| Which provider is configured? | `research_providers` |

## Anti-patterns

- Calling `research_search` four times in a row when `research_rich`
  would handle a "show me everything about X" in one call. Four
  tool-calls cost four turn-validations and burn quota.
- Using `research_rich` for deep text research. The text bucket is
  capped at 4 — pass `modality=web num=10` to `research_search`
  directly.
- Calling `research_search modality=web` and trying to extract
  image URLs from the snippets. The hits are pages, not images.
  Pass `modality=image` if you want images.
- Pinning an `instance` you found in `research_providers` whose
  availability is not `READY`. The dispatcher returns the result
  with `error` set instead of falling back — pinning is the
  "strict" path.

## Legacy fallback

The original `web_search` tool is still wired up. It keeps working for
recipes that reference it by name, but don't reach for it from fresh code
paths — the `research_*` tools have the project-aware provider cascade, the
cooldown isolation, and the usage counters the operator looks at in the
Insights "Research" tab.
