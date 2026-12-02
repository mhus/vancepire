# Vancetope — Document Kind `diagram`

> Specifies the **`diagram` payload** for documents that carry a single, text-defined diagram (flowchart, sequence, state, ER, gantt, gitGraph, …) rendered to SVG. Renderer is **Mermaid** (`mermaid`, MIT) — a text-DSL → SVG library. The diagram source is an opaque string in Mermaid syntax; the renderer parses it at display time, the codec does not.
> See also: [doc-kind-chart](doc-kind-chart.md) | [doc-kind-graph](doc-kind-graph.md) | [doc-kind-mindmap](doc-kind-mindmap.md) | [web-ui](web-ui.md)

---

## 1. Purpose

Use cases: flowcharts in strategy documents, sequence diagrams for API sketches, state machines, ER models, Gantt timelines, git branches, C4 architecture diagrams. Primarily intended as **LLM output** — a worker describes a process or an architecture and stores it as a visual artifact in the project doc pool. Secondarily maintained manually by the user in the raw tab.

Distinctions:

- **chart**: numeric data series with axes (line/bar/pie/heatmap/…). For whoever wants to visualize data, not processes.
- **graph**: nodes + edges as a structured JSON model with drag edit. `diagram` is text DSL → SVG without edit interactivity.
- **mindmap**: hierarchical outline with radial render. Mermaid itself has a `mindmap` diagram type, but here that is only one of many possible source variants — semantically clean mindmap documents stay `kind: mindmap`.
- **slides**: slide deck. A single Mermaid diagram can be referenced or embedded in a slide (see `slides` §6.3), but is not a slide document.

**Design principle — text as truth.** The `source` is the source. No structured representation of the nodes/edges in Vancetope — Mermaid parses itself at render time. Rationale:

- **LLM fluency:** Mermaid syntax is in practically every LLM training set (GitHub markdown, doc sites, Stack Overflow). Models write it compactly and mostly syntactically correct. A JSON schema of our own for it would first have to be explained in the prompt.
- **Token efficiency:** 5-10 lines of Mermaid vs. dozens of lines of JSON with `x/y` coordinates. Layout is done by Mermaid (dagre internally) itself.
- **Consistent with the existing pattern:** markmap = markdown→mindmap, Marpit = markdown→slides, Mermaid = DSL text→diagram. Same persistence form (`source: string`).
- **Library-change-proof:** if we later want to support d2 or PlantUML in addition, that is a new `dialect` value (see §2.1), no new kind and no schema migration path.

**Design principle — Mermaid as renderer, not as app.** We use `mermaid` as a pure library (`mermaid.render(id, src) → { svg }`). No pan/zoom plugin, no live editor, no toolbar of its own in the render output. SVG comes back, we mount it into a container. Rationale:

- The library character (function, no global state, no UI shell) fits the Vancetope editor embedding analogous to `marked` for `kind: doc` and `marpit` for `kind: slides`.
- Industry standard — GitHub, GitLab, Obsidian, Notion render Mermaid in markdown natively; round trip to other tools is trivial.
- Render errors are returned as exceptions — the UI can show them as a banner, the LLM can get them back as a tool result ("source had a syntax error on line N").

**PlantUML / d2 / draw.io deliberately not:** PlantUML needs a JVM/server, d2 is less LLM-familiar, draw.io is XML-based and not LLM-friendly. Mermaid is the only library that is at the same time (a) pure client-side JS, (b) declarative-textual and (c) LLM-native.

**What this spec determines:**

- Top-level fields `source` (Mermaid DSL string) and an optional `diagram` block (theme, look).
- Format mapping md/json/yaml — canonical is Markdown with a single ```` ```mermaid ```` code fence.
- Web UI activation with two tabs (`Diagram` / `Raw`).
- Render path with lazy loading of the Mermaid library.
- Error display on broken syntax, plus error surfacing for LLM tool calls.

**What it does not determine:**

- Mermaid sub-type validation in `vance-api`. The `source` is opaque; we do not open it. Mermaid syntax updates arrive automatically with the library upgrade without a spec change.
- In-place WYSIWYG edit. In v1 editing runs exclusively via the raw tab on the text. Mermaid has no official editor mode; third-party tools like the Mermaid Live Editor are apps of their own.
- Live reload of the `Diagram` tab while typing in the `Raw` tab. v1: the user switches the tab to see the result. A side-by-side live preview is v2 (see §6.2).
- Several diagrams in one document. One document = one diagram. Several diagrams = several documents. A collective display lives in a `kind: doc` markdown with several ```` ```mermaid ```` fences (see §6.4).
- Custom theme CSS per document. Themes are the five Mermaid built-ins (`default`/`dark`/`forest`/`neutral`/`base`) — everything else is v3+.
- PNG/PDF export. Mermaid can do SVG; SVG download is trivial, PNG/PDF belongs in the `export` path of a document operator (analogous to records → CSV).
- Interactive diagram features (clickable nodes, tooltip drilldown). Mermaid supports that with `click <id> "url"` directives; that happens in the `source` without our involvement — we do not filter it, but we do not actively enable it either.

---

## 2. Data model

### 2.1 Top level

| Field      | Type                     | Required | Meaning                                                                 |
|-----------|-------------------------|---------|---------------------------------------------------------------------------|
| `kind`    | `string` = `"diagram"`  | yes      | For dispatcher detection.                                             |
| `dialect` | `string`                | no    | Renderer dialect. Default `"mermaid"`. In v1 `"mermaid"` is the only accepted value; unknown values fall back to the raw editor. |
| `diagram` | `DiagramHeader`         | no    | Render metadata (theme, look). Default `{}`.                             |
| `source`  | `string`                | yes      | The diagram source text in the language from `dialect`. At least one non-whitespace character. |

Unknown top-level keys stay in `doc.extra` and are re-emitted verbatim on writing (pass-through as with all other kinds).

`dialect` exists as a field now so that a later switch to d2 or PlantUML is no breaking change. v1 writes the field only if it does **not** equal the default — the canonical Markdown default case does not need it.

### 2.2 DiagramHeader

| Field         | Type                                            | Default      | Meaning                                                                  |
|--------------|------------------------------------------------|--------------|----------------------------------------------------------------------------|
| `theme`      | `enum` `default`\|`dark`\|`forest`\|`neutral`\|`base` | `"default"` | Mermaid built-in theme. Other values are clamped to `default` on reading with a codec warning. |
| `look`       | `enum` `classic`\|`handDrawn`                  | `"classic"`  | Mermaid 10+: `handDrawn` activates the rough.js sketch style.               |
| `fontFamily` | `string`                                       | `null`       | Optional font family override. Missing → Mermaid default.                   |

Pass-through for unknown header keys: yes, in `diagram.extra` (analogous to `chart.extra` and `slides.extra`).

**Deliberately outside:** `securityLevel` is not user-configurable — we enforce `securityLevel: 'strict'` centrally in the renderer (see §5.4). Thus HTML in the `source` is not executable; that is security-relevant and does not belong in the user document.

### 2.3 Mermaid as the source language

What is accepted as `source` is exactly what Mermaid (version pinned in the `package.json` of `@vance/vance-face`) understands. Currently Mermaid covers among others:

| Diagram type         | First source line                  | Remark                                       |
|----------------------|-------------------------------------|-------------------------------------------------|
| Flowchart            | `flowchart TD` / `flowchart LR` / … | Primary use case.                              |
| Sequence diagram     | `sequenceDiagram`                   |                                                 |
| Class diagram        | `classDiagram`                      |                                                 |
| State diagram        | `stateDiagram-v2`                   | `stateDiagram` (old) is also accepted.      |
| ER diagram           | `erDiagram`                         |                                                 |
| User journey         | `journey`                           |                                                 |
| Gantt                | `gantt`                             |                                                 |
| Pie chart            | `pie`                               | Note: simple pie. Data-rich pies → `kind: chart`. |
| Gitgraph             | `gitGraph`                          |                                                 |
| Mindmap              | `mindmap`                           | Possible, but **convention:** real mindmap documents use `kind: mindmap` with markmap. |
| Timeline             | `timeline`                          |                                                 |
| C4                   | `C4Context` / `C4Container` / …     |                                                 |
| Block / Packet / Architecture | `block-beta` / `packet-beta` / `architecture-beta` | Beta diagram types — they work, but are unstable. |

The table is informative, not enforcing. Vancetope does not validate the source — Mermaid does that at render and throws an exception on broken syntax, which lands in the UI as a banner and in the LLM tool result as error text.

**Mermaid's own front matter:** Mermaid allows a YAML front matter directly **inside** the source (`---\ntitle: …\nconfig:\n  theme: dark\n---\nflowchart TD\n…`). That is Mermaid's own syntax and opaque to Vancetope — pass-through, no conflict with the Vancetope document front matter (which stands outside the code fence).

**Canonical form** (JSON):

```json
{
  "$meta": { "kind": "diagram" },
  "diagram": { "theme": "default", "look": "classic" },
  "source": "flowchart TD\n  A[Start] --> B{Decision}\n  B -->|yes| C[OK]\n  B -->|no| D[End]\n"
}
```

---

## 3. On-disk formats

### 3.1 Markdown (canonical)

```markdown
---
kind: diagram
diagram:
  theme: default
  look: classic
---

\`\`\`mermaid
flowchart TD
  A[Start] --> B{Decision}
  B -->|yes| C[OK]
  B -->|no| D[End]
\`\`\`
```

**Reading rules:**

- Front matter as with all other kinds (`---` fences at the file start). The front matter is optional — without it the kind is known from the document header mapping (`HeaderStrategy`).
- Body: the codec expects **exactly one** ```` ```mermaid ```` (or ```` ```<dialect> ````) code fence. The content of the fence becomes `source`.
- Several fences in the body: the first wins, codec warning, the remaining fences land in `doc.extra._unparsedBody` as raw text (round-trip stable).
- No fence: empty `source`. Codec warning, render shows an empty state.
- Text before/after the fence is parked in `doc.extra._preamble` / `doc.extra._postamble` as raw text — round-trip stable, but not visible in the `Diagram` tab.

**Writing rules:**

- Front matter with `kind: diagram`. The `diagram:` block only if it deviates from the defaults (at least one non-default field).
- Body: separated by blank lines a single ```` ```mermaid ```` code fence with the `source` content. The trailing newline at the end of the source is normalized (exactly one).
- `_preamble`/`_postamble`/`_unparsedBody` from `doc.extra` are re-emitted in the order `preamble → fence → postamble → unparsedBody`.
- If `dialect != "mermaid"`: the fence info string is the dialect name. Thus later d2 support is a pure renderer extension.

### 3.2 JSON

Identical to the canonical form from §2:

```json
{
  "$meta": { "kind": "diagram" },
  "diagram": { "theme": "dark", "look": "handDrawn" },
  "source": "sequenceDiagram\n  Alice->>Bob: Hello\n  Bob-->>Alice: Hi\n"
}
```

- 2-space indent.
- Order of the top-level keys: `$meta`, `dialect?`, `diagram`, `source`, then unknown pass-through keys in insertion order.
- `source` is a **string** (multi-line, with `\n`). Whoever builds the document programmatically inserts fully formatted source text. No array form, no per-line splitting.
- `dialect` is emitted only if ≠ `"mermaid"`.

### 3.3 YAML

```yaml
$meta:
  kind: diagram
diagram:
  theme: dark
  look: handDrawn
source: |
  sequenceDiagram
    Alice->>Bob: Hello
    Bob-->>Alice: Hi
```

Single document: a top-level mapping with `$meta: { kind: diagram }` as the first key, followed by `dialect?`, the `diagram` block and `source` as a `|` literal scalar. Block-style mapping, 2-space indent. `|` preserves newlines without escape theater.

### 3.4 Codec impact

A light codec of its own `diagramCodec.ts` in `@vance/shared`:

- Markdown → parse: detach the front matter, search the body for the Mermaid code fence (`fenced_code` with info string == `dialect`), extract the first fence, rest into `extra._preamble`/`_postamble`/`_unparsedBody`.
- Markdown → write: front matter + `<preamble>\n\n\`\`\`<dialect>\n<source>\n\`\`\`\n\n<postamble>` composition.
- JSON/YAML: identical to the items codec convention — `$meta` wrapper, optional `dialect`, `diagram` block, `source` as a string.

Server side: **no endpoint of its own, no server-side Mermaid rendering**. The `HeaderStrategy` path automatically mirrors `kind: diagram` onto `DocumentDocument.kind`. The `source` lands as part of the `inlineText` body and is thus RAG-indexable — the LLM can well find "the sequence diagram for the login flow" via full-text search.

---

## 4. Server path

Like chart, graph, slides: **no endpoint of its own**, no server-side Mermaid parser. Diagrams are display content; the backend transports them as a body.

`DocumentDocument.kind = "diagram"` via `HeaderStrategy`. Search/RAG indexes the `inlineText` body (= the full Markdown wrapper incl. Mermaid source) as usual.

**LLM tool path** (informative, belongs in the tool spec): `document_create(kind="diagram", source="flowchart TD\n  ...")` is the expected call. The tool implementation persists the document; the render round trip happens only when a client (web UI, later mobile) opens the document. Thus the backend has no Mermaid dependency and no render latency in the hot path.

---

## 5. Web UI

### 5.1 Editor activation

- **`kind === 'diagram'`** + `dialect === 'mermaid'` (or default) + format ∈ {md, json, yaml} → two tabs: `Diagram` (default) / `Raw`.
- **`kind === 'diagram'`** + unknown `dialect` → only the `Raw` editor, a banner hint in the editor: "Unsupported diagram dialect: `<value>`".
- Otherwise (no diagram document): unchanged.

On the switch `Diagram → Raw` the parsed model is serialized back; on the switch `Raw → Diagram` the codec re-parses the current body and re-renders.

### 5.2 `Diagram` tab

Read-only render based on `mermaid`:

- Adapter `diagramToMermaidInput(doc: DiagramDocument): { source: string, config: MermaidConfig }` builds the Mermaid init config (`theme`, `look`, `fontFamily`) from the `diagram` block and passes `source` through.
- Render call: `mermaid.render(uniqueId, source).then(({ svg }) => { container.innerHTML = svg })`.
- `mermaid` is loaded **lazily** (`import('mermaid')`), not at editor boot. Only when the `Diagram` tab is activated. Mermaid weighs ~700 KB minified gzipped — whoever opens no diagram does not pay that. Markmap already does it this way for `kind: mindmap`.
- Layout: the diagram container fills the editor content at 65 vh / min. 420 px height (analogous to mindmap and graph). The SVG is initially scaled to `width: 100%, height: auto`.
- Pan/zoom **not** in v1. Whoever has a diagram that is too large scrolls — or splits the diagram. Pan/zoom is §6.1.
- SVG download button at the bottom right: saves the rendered SVG as a file (`<document.title>.svg`). A pure client action, no server round trip.

### 5.3 `Raw` tab

CodeMirror 6 with markdown mode (for md) or JSON/YAML mode. **Inside** the Mermaid code fence no Mermaid-specific syntax highlighting applies in v1 — the CodeMirror markdown mode shows the fence content as a code block (monospace, slightly set off), which suffices. A Mermaid-specific CodeMirror mode does not exist out of the box; a mode of our own would be v2/v3.

Edit on the source text, live preview is not synchronized in v1 — the user switches to the `Diagram` tab to see the result.

### 5.4 Render configuration & security

Mermaid is called with the following init — **always**, not user-configurable:

```js
mermaid.initialize({
  securityLevel: 'strict',  // blocks HTML/JS in the source
  startOnLoad: false,       // we render manually per document
  theme: doc.diagram?.theme ?? 'default',
  look: doc.diagram?.look ?? 'classic',
  fontFamily: doc.diagram?.fontFamily ?? undefined,
})
```

`securityLevel: 'strict'` is mandatory. Thus an LLM that creates a diagram document via a tool cannot smuggle a `<script>` tag into the `source` that then fires in the browser at render. `click <id> "url"` (Mermaid's own interaction) stays active, but is treated as safe link navigation — no JS hook.

### 5.5 Error display

Mermaid throws an exception at render if `source` is syntactically broken. The `<DiagramView>` catches that and shows:

- Banner at the top of the diagram tab: a red alert (`VAlert`) with the Mermaid error message (e.g. `Parse error on line 3: Expecting '...' got '...'`).
- Below it the original source as a code block (read-only, with line numbers) — so that the user sees immediately where Mermaid stopped.
- No crash, no empty tab — the editor stays operable, the raw tab works.

For LLM tool calls (e.g. `document_create(kind="diagram", source="...")`) the Mermaid render validation is **not** executed in the tool path — the backend persists blindly, the error appears only at the first client render. Rationale: a backend without a headless browser cannot render Mermaid safely. Whoever wants to force the LLM to write "valid Mermaid" can optionally set up a validator round trip via `LightLlmService` with a render probe in the client — out of scope for v1.

### 5.6 Scope of functions v1

| Feature                                | v1 | Note |
|----------------------------------------|----|-------|
| Diagram render (Mermaid)              | ✓  | SVG, scoped container |
| Theme `default`/`dark`/`forest`/`neutral`/`base` | ✓ | via `diagram.theme` |
| Look `classic`/`handDrawn`             | ✓  | Mermaid 10+ |
| Lazy load of the library                  | ✓  | only when the `Diagram` tab is activated |
| Syntax error banner                    | ✓  | Mermaid exception as alert |
| SVG download                           | ✓  | bottom right, filename = document title |
| Pan / zoom                             | ✗  | see §6.1 |
| Mermaid CodeMirror mode               | ✗  | see §6.3 |
| Side-by-side live preview              | ✗  | see §6.2 |
| In-place WYSIWYG edit                  | ✗  | not planned — no library does that well |
| Several diagrams per document         | ✗  | see §6.4 |
| PNG/PDF export                         | ✗  | see §6.5 |
| Custom theme CSS                       | ✗  | v3+ |
| Clickable nodes (Mermaid `click`)     | (◯)| **persisted** in the source, **activated** in the render (Mermaid's own feature) — we do not filter, we do not advertise |

(◯) = data goes through round-trip stable, activation via Mermaid's own syntax.

### 5.7 Components

- `<DiagramView>` — top-level diagram tab. Gets `:doc: DiagramDocument`, calls adapter + Mermaid (lazy), mounts the SVG into a scoped container. Holds the error state and renders a banner on exception.
- `<DiagramDownloadButton>` — small button at the bottom right; serializes the current SVG to a blob, triggers the download.
- Tab bar as with mindmap/slides (`content-tab` class from `DocumentApp.vue`).

### 5.8 Visual conventions

- The default theme is oriented to the DaisyUI theme via Mermaid's `default`/`dark` — light/dark follows the active DaisyUI theme (switching the DaisyUI theme triggers a re-render with the matching Mermaid theme).
- The SVG is mounted without an additional frame, the editor background shines through. No card, no border.
- Render latency typically <50 ms for small diagrams (<50 nodes). A loading spinner for the initial library load (~700 KB) shows a discreet skeleton block.

---

## 6. Future (not v1)

### 6.1 Pan / zoom

Mermaid delivers pure SVG without pan/zoom functionality of its own. A library like `svg-pan-zoom` (~10 KB, MIT) can be applied to the SVG node afterwards. Sensible as soon as real diagrams become too large for the editor viewport — until then browser scrolling suffices.

### 6.2 Side-by-side live preview

CodeMirror on the left, Mermaid render on the right, re-rendering while typing with debounce (~300 ms). Once we have the pattern, it also applies to `kind: doc` with markdown and `kind: slides` with Marpit — so a cross-kind layout component spec, no diagram solo. Until then: tab switch.

### 6.3 Mermaid-specific CodeMirror mode

A CodeMirror 6 mode of its own for Mermaid syntax (keywords like `flowchart`, `sequenceDiagram`, arrow operators `-->`, block brackets). Raises editing comfort considerably, but is non-trivial — no official mode exists, an implementation of our own would be 200-500 lines of lexer grammar. Waits for real user pain.

### 6.4 Several diagrams per document

Currently: one document = one diagram. If collective displays arise (e.g. "system overview with five sub-diagrams"), the natural form would be a `kind: doc` markdown document with several ```` ```mermaid ```` code fences — no schema change on `kind: diagram` needed. The `kind: doc` renderer would then need the Mermaid adapter as an additional markdown renderer plugin. A spec point of its own on `kind: doc`.

### 6.5 Export — PNG, PDF

`mermaid.render()` returns SVG; PNG goes via a canvas intermediate step (`svg-to-png` or similar, ~5 KB), PDF via `jsPDF` (probably already in the bundle for `kind: chart`). Server-side export via headless Chromium would be the clean path — belongs in the `export` path of a document operator, not in the editor.

### 6.6 LLM-side auto-repair

If the LLM writes a syntactically wrong diagram, that is currently an error at render. Future pattern: `document_create(kind="diagram", source=...)` validates via `LightLlmService` (single-shot LLM call with a Mermaid render probe as schema replacement), retries on error up to 2×. Requires browser- or node-side Mermaid headless render in the brain — a standalone spec point, waits for need.

### 6.7 Embed directive in slides / markdown documents

A `kind: slides` or `kind: doc` references a `kind: diagram` document via a Vancetope URI: `![](vance:document/<id>)` renders the diagram inline. The convention for `vance:` URLs belongs in a spec of its own, then this one hangs on it (the same point as [doc-kind-slides §6.3](doc-kind-slides.md#63-embed-directives-chart-mindmap-)).

### 6.8 Further dialects: d2, PlantUML

`dialect: "d2"` or `dialect: "plantuml"`. d2 is an npm package (`@terrastruct/d2`), runs client-side, ~300 KB — comparable to Mermaid in style and LLM prevalence. PlantUML needs a render server (Java) — not compatible with the v1 no-backend-render principle; sensible only as a server-side export path. A decision comes only when real user need exists.

---

## 7. Open points

- **Dialect validation on writing:** does the codec accept arbitrary `dialect` values in pass-through (for forward compat), or does it reject unknown dialects with a codec warning? Proposal: accept with a warning, render then falls back to the raw editor (see §5.1). Thus a future Vancetope client with d2 support can read an old Vancetope v1 document without it looking broken.
- **Theme auto-switch:** when the browser user switches between DaisyUI light and DaisyUI dark, should the `Diagram` tab automatically jump between Mermaid `default` and `dark`? Proposal: yes, provided `diagram.theme` is not set explicitly (i.e. the default case). With an explicitly set theme the user's choice stays.
- **Multiple render performance:** if a user clicks the `Diagram` tab open and shut often, does Mermaid want to render it anew every time? Cache the last SVG output, invalidate on `source`/`diagram` change. Trivial memoization, belongs in the `<DiagramView>` implementation.
- **Server-side RAG indexing:** the `inlineText` body contains the raw Mermaid source. RAG finds "sequence diagram for the login flow" because "sequenceDiagram" and "login" appear as tokens — that is OK. Should extracted labels (node names, edge labels) additionally be indexed as a structured meta field? v1 no, because that would need a server-side Mermaid parser, which we deliberately avoid. If search by node name becomes relevant, a full-text fallback is usually sufficient.
- **Document title vs. Mermaid front matter title:** Mermaid accepts in its own source front matter a `title:` field that is rendered above the diagram. The Vancetope document likewise has a `title`. Conflict behavior: both stay independent, the user decides. We do not intervene in the `source`.
