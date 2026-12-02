# Vancetope — Inline & Embedded Content

> Defines how structured content (tables, mindmaps, graphs, code, images, PDFs, …) is presented in chat messages and document bodies. Two delivery channels, one common render path in the frontend.
> See also: [web-ui](web-ui.md) · [recipes](recipes.md) · [doc-kind-mindmap](doc-kind-mindmap.md) · [doc-kind-sheet](doc-kind-sheet.md) · [doc-kind-graph](doc-kind-graph.md) · [doc-kind-slides](doc-kind-slides.md)

---

## 1. Purpose

LLMs produce — and users upload — content that appears in a chat conversation: code snippets, tables, mindmaps, diagrams, images, PDFs. These are to be displayed **embedded** in the web UI (sortable table, rendered mindmap, PDF viewer), pass through cleanly as markdown in plain-text clients (Foot CLI, external tools) and/or leave a clear hint where the binary content lies.

We define two orthogonal delivery paths for such artifacts:

| Channel | Where the content lives | Delivery form | When |
|---------|--------------------|------------|------|
| **Inline** | In the message text itself (fenced code block) | ` ```<kind>\n<content>\n``` ` | Streamable text artifacts, ephemeral, in the chat flow |
| **Embedded** | In the document store, referenced | Markdown link / image link with `vance:` URI: `[text](vance:/...)` or `![alt](vance:/...)` | Binary content (image, PDF, audio, video), uploads, persisted deliverables |

Both channels land in the web UI at **the same renderer per kind**. The renderer decides based on the delivery channel only whether it renders content directly (inline) or loads the referenced document and then renders (embedded). UX-wise the user sees the same mindmap or table element in both cases — with the embedded path additionally with "Open / Download" actions that lead to the document editor.

**What this spec defines:**
- Fence syntax for inline artifacts (`kind` as language tag).
- URI scheme `vance:` for embedded references (markdown link and image link).
- Frontend registry per `kind` with inline and embedded adapter.
- Fallback behavior for unknown kinds and non-renderable combinations.
- Promote path (inline → embedded, user action).
- Recipe/engine instruction: how the LLM is instructed which channel suits which artifact.

**What it does not define:**
- Content schemas per `kind` — those lie in the respective `doc-kind-*` specs (`doc-kind-mindmap`, `doc-kind-sheet`, …).
- Storage of documents in the store — see the doc-kind specs.
- Multimodal upstream to the LLM (how an image goes as pixels to vision models) — see `llm-resource-management.md` extension multimodal (separate spec point).
- WebSocket wire format of the chat message — see `client-protocol-extensibility.md`. Inline/embedded content lives **inside** the message body markdown; the protocol needs no adjustment.

---

## 2. Inline channel — fenced code block with `kind` tag

**Syntax:** standard markdown fenced code block. The language tag **is** the `kind`:

````markdown
```mindmap
- Vancetope
  - Brain
    - Engines
  - Foot
  - Face
```
````

````markdown
```table
| Column A | Column B |
| -------- | -------- |
| 1        | 2        |
```
````

````markdown
```java
public record User(String name, int age) {}
```
````

**Rules:**
- The first token after the backticks is the `kind`. Lowercase, ASCII, no whitespace.
- The body is plain text. The content schema is determined by the respective kind (e.g. the `mindmap` body is a bullet list per [doc-kind-mindmap §3.1](doc-kind-mindmap.md#31-markdown), the `table` body is a markdown table or CSV per [doc-kind-sheet](doc-kind-sheet.md), the `java` body is Java source).
- Optional fence meta after the kind, comma-separated, `key=value` form: ` ```mindmap theme=dark,direction=right `. Reserved for renderer-specific hints. Unknown meta keys are ignored.
- Standard programming languages (`java`, `python`, `sql`, `bash`, …) are **valid kinds**. The `code` renderer (default for language tags) delivers syntax-highlighted `<pre>` (CodeMirror read mode). Special Vancetope kinds (`mindmap`, `table`, `graph`, `tree`, `sheet`, `records`, …) have dedicated renderers.
- The list of kinds is **open**. The server does not know the list; the frontend has a registry and falls back to the plain renderer (`<pre>` box with copy button) for unknown ones.

**Streaming:** inline fences are streamed token by token by the LLM and already displayed (at least as `<pre>`) in the UI while arriving. As soon as the closing ` ``` ` arrives, the renderer can switch to the special canvas if the registry knows the `kind`.

---

## 3. Embedded channel — markdown link with `vance:` URI

**Syntax:** standard markdown link or image link syntax. The link target is a `vance:` URI:

```markdown
See [Q1-Summary](vance:/documents/real-estate/summary.pdf?kind=pdf) for the details.

![Architecture diagram](vance:/diagrams/architecture.png?kind=image)

Cross-project reference: [Template](vance://templates-shared/documents/reports/q-template.md?kind=markdown)
```

Two link syntaxes, two default render modes:

| Markdown form | Default render mode | Typical use |
|---------------|---------------------|---------------------|
| `[text](vance:/...)` | **reference** — compact card / badge with open/download actions | Links in the prose flow, references, lists |
| `![alt](vance:/...)` | **preview** — inline render of the content (image, mindmap render, small PDF preview) | Visual embedding, images, diagrams |

The default mode can be overridden via `?mode=preview` or `?mode=reference` in the query string.

### 3.1 URI scheme

```
vance:/<path>                              → current project (empty authority)
vance://<projectId>/<path>                 → cross-project, same tenant (projectId as authority)
```

That is exactly the `file:` URI pattern (`file:///local/path` vs. `file://server/path`). Standard URI parsers in all languages process it without custom code:

- JS: `new URL("vance:/documents/foo.pdf?kind=pdf")` → `protocol="vance:", hostname="", pathname="/documents/foo.pdf", searchParams.get("kind")="pdf"`
- Java: `new URI("vance://immobilien/documents/q1.pdf")` → `getAuthority()="immobilien", getPath()="/documents/q1.pdf"`
- Python: `urlparse("vance:/foo")` → `netloc="", path="/foo"`

**Path component** (`<path>`) is the `name` of the document (1:1, including all slashes). Examples of real document names:
- `documents/immobilien/summary.pdf`
- `roadmap/progress.json`
- `diagrams/architecture.png`

There is no magic prefix (`documents/` is not implicit) — what stands in the document as `name` stands in the URI path. Path components with special characters are URI-encoded (spaces → `%20`).

**Cross-tenant is explicitly not defined.** There is no `vance://<tenant>/<project>/...` scheme. Whoever wants to move data between tenants exports and imports — that is workflow, not reference. The resolver accepts no URIs with a tenant segment.

#### Leading slash and the slash-less form

The leading slash in `vance:/<path>` is **root-absolute** (path from the project root). There is additionally a **slash-less form** `vance:<path>` (without a leading `/`), whose meaning is **domain-dependent** — here lies an easily overlooked trap:

- **Embedded reference (this document — link/image/embed resolver):** there is **no** folder-relative resolution. The resolver strips a possible leading slash and treats the rest as a project root path, i.e. `vance:foo` and `vance:/foo` resolve **identically**. The slash form (`vance:/…`) is canonical — all examples above use it.
- **Damogran compose (`import`/`export` `from`/`to`, `DamogranUri.resolveVance`):** here the slash-less form is **folder-relative to the directory of the compose document**, and **only** the leading slash makes the path root-absolute:
  - `vance:hello.tex` → relative to the folder of the compose document (in `playground/` thus `playground/hello.tex`),
  - `vance:/hello.tex` → root-absolute (`hello.tex` at the project root),
  - `vance://other-project/lib/x` → cross-project.

  (With an empty `baseDir` — e.g. inline `compose_run` without a document folder — the relative form becomes root-relative.) Details: `damogran-system.md` §"`vance:` path resolution".

**Rule of thumb:** whoever wants to address project-absolute **always** writes the leading slash (`vance:/<path>`). That is correct in both domains; only the slash-less form behaves differently in the compose context.

### 3.2 Query parameters

| Parameter | Required | Meaning |
|-----------|---------|-----------|
| `kind` | recommended | Render hint: determines which canvas the frontend builds without a metadata round trip. Optional — if omitted, the resolver loads the document metadata and uses `document.kind`. |
| `mode` | optional | `preview` or `reference` — overrides the default from the link syntax. |
| `caption` | optional | Caption text under the artifact (sensible for image links, since the `alt` text is already in `![alt](...)`). |

Example with all parameters:
```markdown
![Quarter cover](vance:/diagrams/q1-cover.png?kind=image&mode=preview&caption=Cover%20Q1%202026)
```

Reserved for later, **not** v1:
- `version=<n>` — specific document version (see versioning spec, when it comes)
- Fragment `#anchor` — scroll target within the rendered document (e.g. `#item-3` in an items document)

### 3.3 Kind hint — behavior

The `kind` hint is the only way to know without a metadata round trip which renderer is initialized. Conflict behavior:

1. **Hint present, document kind matches:** first paint with hint, afterwards metadata verify silent.
2. **Hint present, document kind deviates:** first paint with hint, on the metadata load the renderer switches to the actual kind. Dev mode: small warning toast ("kind hint did not match — engine drift?"). Prod mode: silent fix. **The actual document kind always wins.**
3. **Hint missing:** the frontend briefly shows a skeleton loader, loads metadata, renders with `document.kind`.
4. **Document not resolvable (path stale / cross-project without access):** disabled card with a clear reason. No fallback to the hint renderer with phantom content.

### 3.4 Resolution

Frontend renderer pipeline during markdown render:

1. The `marked` parser sees a link/image token with `href`.
2. The link/image renderer override checks `href` for the `vance:` scheme.
3. **Non-`vance:` scheme** (`https:`, `http:`, `mailto:`, …) → pass on unchanged, normal markdown link.
4. **`vance:` scheme** → parse URI, build an `EmbedRef` object (see §4), pass to the dispatch component `<VanceEmbed>`.
5. `<VanceEmbed>` looks into the renderer registry (see §4) and delegates to the `embedded` adapter of the matching kind.

---

## 4. Frontend renderer registry

The web UI holds a central registry that assigns every `kind` two optional adapters:

```ts
type FenceMeta = Record<string, string>

type EmbedRef = {
  path: string                       // URI path (= document name), URI-decoded
  project?: string                   // undefined = current project
  kindHint?: string                  // from ?kind=
  mode: 'preview' | 'reference'      // from ?mode= or derived from link syntax (! → preview)
  caption?: string                   // from ?caption=
  text: string                       // link text or image alt
  raw: string                        // original URI string
}

type Renderer = {
  inline?: (content: string, meta: FenceMeta) => Component
  embedded?: (ref: EmbedRef) => Component
  // Display name for empty/reference states. May be missing, then "<kind>".
  label?: string
}

const registry: Record<string, Renderer> = {
  // Vancetope kinds (text-based, both paths)
  mindmap:  { inline: InlineMindmap,  embedded: EmbeddedMindmap },
  tree:     { inline: InlineTree,     embedded: EmbeddedTree    },
  list:     { inline: InlineList,     embedded: EmbeddedList    },
  items:    { inline: InlineItems,    embedded: EmbeddedItems   },
  records:  { inline: InlineRecords,  embedded: EmbeddedRecords },
  // Binary only — no inline adapter
  pdf:      {                          embedded: PdfViewer       },
  image:    {                          embedded: ImageViewer     },
  audio:    {                          embedded: AudioPlayer     },
  video:    {                          embedded: VideoPlayer     },
}
```

Standard language fences (` ```java`, ` ```json`, ` ```yaml`, …) are **deliberately not** in the registry — they fall back to the normal markdown `<pre><code class="language-…">` rendering. Rationale: inline code snippets in the chat as a full editor canvas overshoot visually, and broken LLM outputs (action JSON wrapped in ` ```json`) would thereby look disproportionately prominent. Concrete registry assignment see §11.4.

**Lookup logic on rendering:**

1. **Inline fence** with `kind`:
   - Registry has `kind` + `inline` adapter → adapter renders.
   - Registry has `kind` but **no** `inline` adapter (e.g. `pdf` inline) → fallback `<pre>` with a subtle warning ("`pdf` can be displayed only as a document — see the save button on the right").
   - Kind unknown → fallback `<pre>` with copy button, plain-text display.

2. **Embedded link** (` [text](vance:/...) ` or ` ![alt](vance:/...) `):
   - Parse URI, build `EmbedRef`.
   - Determine effective kind: first `ref.kindHint`, afterwards (after metadata load) `document.kind`.
   - Registry has kind + `embedded` adapter → adapter renders with the (hint/loaded) document.
   - Registry has kind but **no** `embedded` adapter → generic reference card (name, icon, size, "Open / Download").
   - Kind unknown → generic reference card.
   - URI not resolvable (path stale / cross-project without access) → disabled card with reason.

**Preview vs. reference mode for embedded:**

- `mode: preview` (default with `![]()` syntax, or explicitly via `?mode=preview`): the renderer shows the content directly embedded (image, small PDF preview of the first page, rendered mindmap, …). A click on the element opens the document editor in a new tab.
- `mode: reference` (default with `[]()` syntax, or explicitly via `?mode=reference`): compact card or badge with icon, filename, size — clickable like a link. No inline preview.
- User toggle: every embedded block has in the web UI a small mode switch action ("as card / as preview"). The user choice is a view preference, does not change the source markdown.

**Channel-specific default actions** (UI implementation details in §11.6):

- **Inline block:** primary *Download* (body as a file, filename = `<kind>-<timestamp>.<ext>`) + *Raw* (toggle render ↔ source, shows the fence body in the read-only code editor). Secondary *Copy* (fence body to clipboard) and *Save as Document* (promote path §9).
- **Embedded block:** primary *Copy* (document content to clipboard) + *Open* (tab open of the document editor). Secondary *Download* (original file from the document store).

Raw is deliberately inline-only: inline carries the source directly in the fence body and the user often wants to inspect or copy the raw source, especially with mindmap/graph/table kinds, where the canvas conceals the format. Embedded shows the document — whoever wants the source form there clicks *Open* and sees in the document editor the raw view tab.

All actions are visible via a hover toolbar on the block header (same pattern as ChatGPT/Claude.ai artifacts).

---

## 5. Fallback chain

| Situation | Inline | Embedded |
|-----------|--------|----------|
| Kind known, renderer present | Special canvas | Special canvas (with doc load) |
| Kind known, no matching adapter (e.g. `pdf` inline) | `<pre>` plain + hint | Generic reference card |
| Kind unknown | `<pre>` plain + copy button | Generic reference card with mime/name |
| Kind hint vs. actual document kind deviates | — | Renderer switches to the actual kind after metadata load (dev toast, otherwise silent) |
| URI with unknown scheme (`foo:`) | — | Standard markdown link (not touched by Vancetope) |
| `vance:` URI with stale path (document does not exist) | — | Disabled card "Document not found: `<path>`" |
| `vance://<project>/` URI, project does not exist or no read access | — | Disabled card "No access to project `<project>`" or "Project not in tenant" |
| `vance:` URI with tenant segment (e.g. `vance:///<tenant>/<project>/...`) | — | Disabled card "Cross-tenant references not supported" |
| Inline with broken fence syntax (no language tag) | `<pre>` without kind, plain | — |

**Important:** a fallback is never an error. In the worst case the user sees a compact hint block — never an empty area or a cryptic stack trace message. Inline markdown consumers (external tools, logs) continue to see valid markdown.

---

## 6. Foot CLI / plain-text clients

Foot renders markdown fundamentally textually (see `instructions/foot-ui.md`). For inline and embedded blocks the following applies:

- **Inline fences** are displayed like normal markdown code blocks: backticks stay visible or are converted into a box frame (Lanterna excursion shows box, default REPL shows raw backticks). The body is plain text. Programming languages get subtle syntax highlighting if JLine/Lanterna provides it; otherwise monospace.

- **Embedded links** (`vance:` URI) are rendered as compact reference card equivalents:
  ```
  ┌─ pdf  documents/immobilien/summary.pdf ───┐
  │  Quarterly report Q1                      │
  │  → /doc open documents/immobilien/...     │
  │  → /doc download documents/immobilien/... │
  └───────────────────────────────────────────┘
  ```
  Foot uses the `?kind=` hint from the URI directly for the icon/label. If the hint is missing, Foot shows generically "document" and asks for the metadata via WS only when the user opens it.

- **External links** (`https:` URI etc.) stay as a clickable markdown link with underline format — a click opens the system default browser via the OS open command.

- Foot offers slash commands `/doc open <path>` and `/doc download <path> [target]` that work with `vance:` paths (cross-project: `/doc open <projectId>/<path>` with an explicit project token). Thereby the CLI user has access to the document without Foot needing own PDF/image renderers.

External plain-text consumers (exports, logs) see exactly the same: the markdown text with fenced blocks and markdown links stays correct markdown. `vance:` URIs are valid URIs per RFC 3986 and break no tool — worst case is a non-clickable link text.

---

## 7. Recipe/engine instruction

The LLM prompt prefix (recipe `promptPrefix` or engine default prompt, see [recipes §5](recipes.md#5-prompt-composition)) instructs the LLM when to choose which channel. Convention:

````markdown
## Rich Content Output

You can return structured artifacts in your messages. Use one of two channels:

### Inline — Fenced code block (for everything text-based)
Use a fenced code block with a kind tag for content you generate inline.
Streaming is supported. Kinds you may use:
- `java`, `python`, `sql`, `bash`, `json`, `yaml`, `xml` — code/config
- `table` — Markdown table or CSV
- `mindmap` — bullet-list mindmap (see vance docs)
- `tree`, `graph`, `records`, `items`, `sheet` — structured kinds

Example:
```mindmap
- Topic
  - Subtopic
```

### Embedded — Markdown link with vance: URI (for documents)
Use a Markdown link or image-link with a `vance:` URI ONLY when:
- you have generated a binary artifact (image, PDF) via a tool that returned a document path
- the user explicitly asked to save something as a Document
- you are referencing a Document the user uploaded earlier or that exists in the project

URI form:
- Same project: `vance:/<document-path>?kind=<kind>`
- Cross-project (same tenant): `vance://<projectId>/<document-path>?kind=<kind>`

Always include the `?kind=` hint — the frontend uses it for the initial render
without a metadata roundtrip. The path is the document's name (e.g.
`documents/immobilien/summary.pdf`), 1:1, including all slashes.

Link syntax:
- Reference (card/badge): `[Title](vance:/<path>?kind=<kind>)`
- Preview (inline render, e.g. image): `![alt](vance:/<path>?kind=<kind>)`

Examples:
- Reference a PDF: `See [Q1 report](vance:/documents/q1.pdf?kind=pdf) for details.`
- Embed a generated image: `![Architecture](vance:/diagrams/arch.png?kind=image)`
- Cross-project: `[Template](vance://templates-shared/reports/q-template.md?kind=markdown)`

Never invent paths. Embedded links must point to documents that exist
(either uploaded, generated via a tool, or referenced from context).
````

**Hard rules:**

- The LLM may write `vance:` links **only** if it has a **real** document path (either from a tool call, from project context or from a user upload). Fake paths are a validation error.
- The recipe validator (Slartibartfast `ValidatingPhase`) checks `vance:` links against the schema; a link with a non-resolvable path leads to a re-generate loop.
- The LLM must not use a tenant segment in the URI — cross-tenant does not exist in the schema.
- `?kind=` is strongly recommended for every `vance:` link. If the hint is missing, that is no error (the renderer falls back to the metadata load), but engine recipes flag it as drift.

**Tool surface for document creation:**
- `image_generate(prompt, …) -> { path, name, mime }` — creates an image, persists it, returns the document path. The LLM builds `![alt](vance:/<path>?kind=image)` from it.
- `document_save(kind, content, name) -> { path }` — persists inline content as a document (promote trigger; can also be used autonomously by the LLM if a generated content is explicitly desired as a document).
- Standard document tools (`document_create`, `document_update`) exist anyway (see `server-tools.md`) and return `path`.

---

## 8. Format matrix (default list, openly extensible)

**Currently registered Vancetope kinds** (see §11.4 for the implementation):

| Kind | Inline fence | Embedded link syntax | Renderer |
|------|:------------:|:---------------------|----------|
| `mindmap` | ✓ | `[name](vance:/…?kind=mindmap)` | markmap render. |
| `tree` | ✓ | `[name](vance:/…?kind=tree)` | Nested bullet outline. |
| `list`, `items` | ✓ | `[name](vance:/…?kind=list)` | Flat bullet list. |
| `records` | ✓ | `[name](vance:/…?kind=records)` | HTML table with schema header. |
| `image`, `svg` | ✗ | `![alt](vance:/…?kind=image)` | `<img>` tag with click-to-zoom lightbox. |
| `pdf` | ✗ | `![cover](vance:/…?kind=pdf)` (preview) or `name` (reference) | pdfjs-dist viewer with page navigation. |
| `audio` | ✗ | `[name](vance:/…?kind=audio)` | HTML5 `<audio>` player. |
| `video` | ✗ | `[name](vance:/…?kind=video)` | HTML5 `<video>` player. |
| `youtube` | ✓ (URL/ID in body) | — | YouTube iframe via `youtube-nocookie.com` (privacy mode). Fence body = `https://youtu.be/<id>`, `https://www.youtube.com/watch?v=<id>` or bare 11-char ID. Meta keys: `start=N` (second offset), `title=...` (caption). No autoplay. External source — no document store path. |
| `questions` | ✓ | `[name](vance:/…?kind=questions)` | Wizard in the chat (one page per question, overview, send with structured answers); embedded/editor read-only. See [doc-kind-questions](doc-kind-questions.md). |
| `slides` | ✗ | `[name](vance:/…?kind=slides)` | Marpit render in the editor tab (see [doc-kind-slides](doc-kind-slides.md) §5). Embedded link opens the document. **Deliberately no inline fence**: slides are presentation artifacts, not chat stream content; `---` as slide separator within a fenced block would semantically be a second markdown level without added value. |

**Deferred / not registered** — fall back to standard markdown rendering:

| Kind | Status | Rationale |
|------|--------|------------|
| `graph` | Editor-only | Drag-drop edges + VueFlow render too intertwined with edit handlers for a cheap read-only adaptation. |
| `sheet` | Editor-only | Cell formula evaluation + schema edit is non-trivial to map read-only. |
| `java`, `python`, `sql`, `json`, `yaml`, `xml`, `bash`, `markdown`, … | Standard markdown `<pre>` | Deliberate decision: inline code snippets as a full editor canvas is visual overshoot. Fallback is `<pre><code class="language-…">` (marked + DOMPurify). Additionally protects against broken LLM outputs that wrap action JSON in ` ```json`. |
| **(unknown)** | Fallback `<pre>` | — |

The registry is **open** — new kinds are registered in the frontend, no server intervention needed. Recipes/engine prompts document the recommended subset (§10.2); the LLM may suggest other kinds, then falls back to the plain renderer.

---

## 9. Promote path: inline → embedded

User action "Save as Document" on an inline block:

1. The frontend reads fence body + kind.
2. Calls `POST /brain/{tenant}/documents` with body `{ kind, content, name: <user-prompted> }`. The server persists as a document.
3. The server answers with `{ path, name }` (document path = `name` field).
4. The frontend replaces in the chat **locally** the inline block with an embedded link `[<name>](vance:/<path>?kind=<kind>)` or `![<name>](vance:/<path>?kind=<kind>)` (image style for `image`/`svg` kinds, link style otherwise). A toast confirms: "Saved as document: <name>".
5. Future chat answers of the engine know the document via the project memory pipeline and can reference it via `vance:` link.

**The original message content stays unchanged** — the inline fence is part of the audit trail. The embedded link is a frontend state that is materialized by the existence of the document. On a reload we see the original fence again — until the user triggers the promote action again or an explicit edit path is built in (not v1).

Conversely there is **no** automatic inline→embedded promote by the engine. The engine decides at creation which channel fits; moving afterwards is the user's business.

---

## 10. Engine integration

Three mechanisms ensure that engines (and thereby the LLM) use inline and embedded content **reliably** — not as "the LLM can do it if it feels like it", but as a central output feature.

### 10.1 Tool `doc_link` — canonical link builder

The kind of a document lives in the MongoDB metadata, not in the LLM context. The LLM (often) knows the path or the name of a document, but the reliable kind it has to ask server-side. Instead of two steps (`document_find` → manual URI construction) there is **one** tool call that returns the finished markdown link string:

```
Tool: doc_link
Purpose: Build a Markdown link to a Document. Resolves path, kind, project,
         applies link-vs-image syntax automatically.

Parameters:
  query       string,    required.  Document path (e.g. "documents/q1/summary.pdf")
                                    or search query (e.g. "Q1 quarterly report").
                                    Exact path match takes precedence.
  text        string,    optional.  Link/alt text. Default: document.title,
                                    fallback: path leaf segment.
  mode        enum,      optional.  "preview" | "reference". Default derived
                                    from kind (see below).
  imageStyle  boolean,   optional.  Force "![...](...)" syntax. Default: true for
                                    kind=image, false otherwise.
  project     string,    optional.  Cross-project name (same tenant). Default
                                    = current project.

Returns:
  {
    markdownLink: "[Q1 report](vance:/documents/q1/summary.pdf?kind=pdf)",
    path: "documents/q1/summary.pdf",
    kind: "pdf",
    project: null,            // null = current project
    title: "Quarterly report Q1 2026"
  }

Errors:
  DOCUMENT_NOT_FOUND          query matched no document
  DOCUMENT_AMBIGUOUS          several hits; top-3 candidates in the error body
  CROSS_PROJECT_DENIED        project exists, but user has no read access
  CROSS_PROJECT_NOT_IN_TENANT project lies in a foreign tenant
```

**Default mode heuristic** in the tool:
- `kind in {image, svg}` → `mode=preview`, `imageStyle=true` → `![alt](...)`
- `kind in {pdf, video}` → `mode=preview`, `imageStyle=false` → `text` but the renderer shows inline preview
- `kind in {audio}` → `mode=reference`, `imageStyle=false` → compact player card
- all others → `mode=reference`, `imageStyle=false` → reference card

User overrides via the `mode`/`imageStyle` parameters take precedence.

**Implementation:** `vance-brain/.../tools/document/DocLinkTool.java`. The resolver uses the `DocumentService` (data sovereignty convention, no direct repository access). Cross-project lookup via `ProjectService.findInTenant(currentTenant, project)` with access check via `AccessService`. The engine **never** assembles the `vance:` URI itself — the tool is the single source of truth for the URI form. On a schema change (e.g. new query parameters) exactly this class is adapted.

**Note:** documents created by other tools (`document_create`, `document_save`, `image_generate`, …) return in their tool response next to the `path` also directly the finished `markdownLink` field — the same logic as `doc_link`, only that no second tool call is needed. The LLM copies the link string from the tool result directly into its answer.

### 10.2 Recipe prompt snippet — always in the `promptPrefix`

Every engine recipe (`eddie.yaml`, `arthur.yaml`, `ford.yaml`, `marvin.yaml`, `vogon.yaml`, `slartibartfast.yaml`) carries the following section firmly in the `promptPrefix`. It is identical across engines — single source of truth via YAML anchor:

```markdown
## Rich Content & Document Links

Rich artifacts go through two channels:

**Inline** — Fenced code block, for content you generate right now:
- Use ```mindmap, ```table, ```graph, ```tree, ```records, ```items for structured artifacts
- Use ```java, ```python, ```sql, ```json, ```yaml, ```xml, ```bash etc. for code/config
- Body is the content. Streams naturally during generation.

**Embedded** — Markdown link to a Document in the workspace:
- ALWAYS build the link via the `doc_link` tool. It returns the ready-to-insert
  `markdownLink` string with the correct `vance:` URI, kind hint, and link syntax.
- Use it after creating a Document (any `document_*` or `image_generate` tool — their
  responses already include a `markdownLink` field, no extra call needed) or when
  referencing a Document the user mentioned.
- NEVER hand-construct `vance:` URIs. The tool ensures correctness across renames,
  cross-project lookups, and access checks.

Channel choice:
- Quick conversational artifacts (a snippet, a small table, a brainstorm mindmap) → inline.
- Long content (>500 lines), binary outputs (image/pdf), or content the user asks to save → save as Document, then embed the returned link.
```

Token cost: ~220 tokens per turn — acceptable for a central feature. With prompt caching (see `prompt-caching.md`) the section is practically free after the first turn per session.

**Detail manual** under `_vance/manuals/inline-and-embedded.md` (bundled per default project kit, see `project-kits-catalog.md`): contains the full format matrix, all edge cases (cross-project URI, fragment anchor, versioning), examples per kind. If the LLM needs a special form (rare), it can call the manual via `document_read` — a one-time round trip, afterwards in the conversation memory.

**The skill mechanism is explicitly wrong here.** Skills are for capability activation ("do X when the user demands Y"). Rich content output is an always-on output convention — persona layer, not skill layer. Skill description matching is heuristic; an always-on feature must not slip through.

### 10.3 Voice output — `MarkdownToSpeech` strip

Engines produce markdown uniformly. Voice clients (mobile voice, Foot with TTS, later web voice mode) strip markdown **client-side** before the TTS synth via `vance-shared/voice/MarkdownToSpeech.java`. Thereby the engine output stays uniform; only the client render pipeline differs.

**Strip rules v1:**

| Markdown construct | Voice representation |
|--------------------|---------------------|
| `text` | `text` (URL drops out, link text is spoken) |
| `![alt](url)` | `alt` (alt text as description) |
| `text` with empty `text` | "Link to `<host>`" (host extracted from URL) |
| ` ```<kind>\n…\n``` ` | "(code block with N lines)" — the body is **not** read aloud |
| Headers (`#`/`##`/…) | Plain text + period at the end of the sentence (TTS pause hint) |
| Bullet list (`- ` / `* `) | "First: …; second: …; …" |
| Numbered list (`1. ` etc.) | "One: …; two: …; …" |
| Bold/italic (`**…**`, `_…_`, `__…__`) | Marker removed, text stays |
| Inline code (`` `…` ``) | Text without marking |
| Horizontal rule (`---`, `***`) | Pause token (two periods for TTS) |
| Tables (pipe syntax) | "(table with X rows, Y columns)" — content is not read aloud |
| Inline math (`$...$`, `\(...\)`) | LaTeX source is read aloud as plain text (e.g. "backslash frac k over 2 to the power 2n") |
| Block math (`$$...$$`, `\[...\]`) | LaTeX source is read aloud as plain text, with pause token (two periods) before and after |
| HTML tags (`<br>`, `<span>`, …) | stripped |
| Footnote refs (`[^1]`) | stripped |

**Where the strip sits:** client-side in the TTS pipeline. The server sends raw markdown via WebSocket. The voice client (mobile voice layer, Foot TTS subscriber) calls `MarkdownToSpeech.strip(message)` and passes the result to the system TTS (iOS/Android speech synthesis, or cloud TTS if configured).

**Java spec stub:**
```java
package de.mhus.vance.shared.voice;

public final class MarkdownToSpeech {
    /** Convert Markdown to voice-friendly plain text. Idempotent on plain text. */
    public static String strip(String markdown) { ... }
}
```

Lies in `vance-shared`, because both Java Foot (TTS subscriber mode) and prospectively a brain-side push (e.g. notification TTS) use it. Mobile (TypeScript) gets a port-identical `markdownToSpeech.ts` in `@vance/shared/voice/` — test suite with the same golden inputs (see `web-ui.md`).

**Eddie recipe note:** Eddie uses the **same** rich content section as all other engines (§10.2). There is **no** special voice recipe. Eddie may emit markdown links and inline fences; the strip pipeline normalizes that per client. That keeps the engine output uniform and avoids recipe bifurcation ("voice Eddie" vs. "text Eddie") — the output channel is chosen by the client, not by the LLM.

**Test surface:** `MarkdownToSpeechTest` in `vance-shared/src/test/...` with golden files per rule — typical engine output samples (with embed link, with mindmap fence, with mixed bullet/header structure) plus the expected voice form. The language locale is in v1 hard-coded `de` for the connector words ("Erstens", "Eins", "Tabelle mit") — a later i18n pass makes that configurable per tenant locale.

**What v1 does not do:**
- Sentence boundary smoothing (SSML pause markup) — we leave that to the respective TTS engine.
- Reading inline code with phonetic pronunciation (e.g. "underscore" instead of `_`) — symbolism sounds inconsistent in TTS, better to strip.
- Language switch within an output (code in English, prose in German) — the strip takes everything as one locale.

### 10.4 External link previews — OpenGraph cards for https links

Every external `https://` link that the LLM leaves in a chat reply (web_search hit, user-named sources, image_search source pages) gets in the web UI a Slack/Telegram-style preview card with `og:title`, `og:description`, `og:image`, `og:site_name`. The inline link stays clickable text — the card appears **below** the paragraph as additional context.

**Why not pure frontend?** Browser fetch to foreign domains fails because of CORS — most sites do not set `Access-Control-Allow-Origin: *`. Slack/Discord/Telegram therefore all have a server proxy. Vancetope too: a thin `LinkPreviewService` in the brain fetches OG tags once, caches them tenant-agnostically in `link_preview_cache` (Mongo, TTL index), and answers all clients via a REST endpoint.

**Architecture:**

| Layer | Component | Task |
|---|---|---|
| Brain | `LinkPreviewController` → `GET /brain/{tenant}/link-preview?url=<...>` | JWT-gated CORS bypass. Always answers 200 — `ok=false` for dead/inaccessible links |
| Brain | `LinkPreviewService` | Fetch (browser UA, follow redirects, max 256 KiB body), Jsoup parse, OG/Twitter/HTML fallbacks, cache |
| Brain | `LinkPreviewCacheDocument` | Mongo TTL index. OK 7 days, failures 60 min. Tenant-agnostic |
| Frontend | `@vance/shared/rest/linkPreview.ts` | Wrapper around the REST endpoint, in-flight dedup, tab-scoped LRU (50 entries) |
| Frontend | `LinkCard.vue` | Card with image + title + site name. IntersectionObserver: fetches only on scroll-into-view |
| Frontend | `MarkdownView.vue` | Finds up to **three** external https links per paragraph, hangs a `LinkCard` as a VNode under the paragraph for each |

**OG tag resolution cascade** (each value takes the first non-blank):
- `title`: `og:title` → `twitter:title` → `<title>`
- `description`: `og:description` → `twitter:description` → `meta[name=description]`
- `image`: `og:image` → `twitter:image` (relative URLs are resolved against the final page URL)
- `siteName`: `og:site_name` → hostname fallback
- `type`: `og:type` (lowercased)

**Non-HTML responses:** PDFs, images, videos etc. have no OG tags, but are legitimate links. The service then delivers a minimal card with filename from path + hostname + content-type-derived `type` (`pdf`, `image`, `video`, `audio`, `binary`). UX output: "Q1-Report.pdf • example.com".

**Failure UX:** if the proxy cannot reach the URL (4xx/5xx/timeout/`no_metadata` verdict): the card shows a muted "Preview unavailable" with hostname. This way **the user sees** that the link is dead — phase B's output validator drops out as a side effect.

**What is excluded** (no card):
- `vance:` URIs → own embedded rendering (§3)
- `mailto:`, `tel:`, `#anchor`, other non-http schemes
- Image links (`![alt](url)`) — the image renders itself, a card would be redundant
- Same-origin links (possibly later, v1: all external)

**Tuning** (all via `_vance` / project / process cascade):
- `web.linkPreview.timeoutMs` — default 4000
- `web.linkPreview.cacheTtlOkHours` — default 168 (7 days)
- `web.linkPreview.cacheTtlFailMinutes` — default 60
- `web.linkPreview.maxBodyBytes` — default 262144 (256 KiB)

**What v1 does not do:**
- Per-user setting to switch off the cards — comes later as `webui.chat.linkPreview.enabled`
- Foot CLI renders no cards (plain markdown remains Foot's convention)
- Mobile client: no RN card component yet (`@vance/shared/rest/linkPreview.ts` is platform-neutral, so usable there too when the component comes)
- Cross-origin avatars of the `og:image`: no proxy resolution — fetched directly by the client (images usually have `Access-Control-Allow-Origin: *`)

---

## 11. Web UI implementation

Concrete implementation in `packages/vance-face/`. The abstract adapters from §4 hang on Vue components and a compile-time registry. No plugin mechanics, no dynamic discovery: a new kind = new view + registry entry + `mvn install`.

### 11.1 Existing inventory

Existing document views in `packages/vance-face/src/document/`:

| File | Kind | Codec |
|-------|------|-------|
| `ListView.vue` | `list` | `listItemsCodec.ts` |
| `TreeView.vue` | `tree` | `treeItemsCodec.ts` |
| `MindmapView.vue` | `mindmap` | `mindmapAdapter.ts` (uses `treeItemsCodec` as data base) |
| `RecordsView.vue` | `records` | `recordsCodec.ts` |
| `GraphView.vue` | `graph` | `graphCodec.ts` |
| `SheetView.vue` | `sheet` | `sheetCodec.ts` |

`DocumentApp.vue` today knows kind dispatch via an explicit switch (`sel.kind === 'list'` etc.). Chat `MessageBubble.vue` currently renders only `<MarkdownView>` — fenced blocks appear as a generic `<pre><code>`, `vance:` links as a bare markdown link. Both are lifted in the course of this spec.

### 11.2 Mode prop on existing views

Each of the six views gets a prop:

```ts
mode: 'editor' | 'inline' | 'embedded'
```

- `'editor'` (today's behavior): full page, edit controls, tab bar, edit state management.
- `'inline'`: compact read-only render. Content comes as `content: string` (fence body), parsed by the existing codec.
- `'embedded'`: compact read-only render. Content comes as `document: DocumentDto` (from REST load).

One codec logic, one view component, three usage modes. **No** parallel stack `InlineMindmap` vs `EmbeddedMindmap` vs `MindmapView` — the `mode` prop switches layout and toolbar. Edit paths stay active only in `'editor'`.

### 11.3 New views for binary kinds

New in `packages/vance-face/src/document/`:

| File | Kind | Library |
|-------|------|---------|
| `PdfView.vue` | `pdf` | `pdfjs-dist` (mentioned in `web-ui.md` tech stack) |
| `ImageView.vue` | `image` | native `<img>` + lightbox toggle |
| `AudioView.vue` | `audio` | HTML5 `<audio>` |
| `VideoView.vue` | `video` | HTML5 `<video>` |

Binary kinds have **no** `'inline'` mode (see §8). With `mode='editor'` they render in the document editor as a full player; with `mode='embedded'` as a compact inline player in the chat.

### 11.4 Registry

New file `packages/vance-face/src/kindRenderers/registry.ts`. It contains **only Vancetope-specific kinds** — ordinary code/data languages (` ```java`, ` ```json`, ` ```yaml`, …) deliberately fall back to the standard markdown `<pre><code class="language-…">` rendering, so that a broken LLM answer that wraps its action JSON in ` ```json` does not become a fat canvas.

```ts
import { defineAsyncComponent, type Component } from 'vue'

export type KindRenderer = {
  inline?: Component
  embedded?: Component
  label: string
  icon: string
}

const MindmapView = defineAsyncComponent(() => import('@/document/MindmapView.vue'))
const ListView    = defineAsyncComponent(() => import('@/document/ListView.vue'))
const TreeView    = defineAsyncComponent(() => import('@/document/TreeView.vue'))
const RecordsView = defineAsyncComponent(() => import('@/document/RecordsView.vue'))
const ImageView   = defineAsyncComponent(() => import('@/document/ImageView.vue'))
const PdfView     = defineAsyncComponent(() => import('@/document/PdfView.vue'))
const AudioView   = defineAsyncComponent(() => import('@/document/AudioView.vue'))
const VideoView   = defineAsyncComponent(() => import('@/document/VideoView.vue'))

export const kindRegistry: Record<string, KindRenderer> = {
  // Vancetope structured kinds — share their full View across the three
  // modes (editor / inline / embedded) via the `mode` prop.
  mindmap: { inline: MindmapView, embedded: MindmapView, label: 'Mindmap', icon: '🧠' },
  tree:    { inline: TreeView,    embedded: TreeView,    label: 'Tree',    icon: '🌳' },
  list:    { inline: ListView,    embedded: ListView,    label: 'List',    icon: '•'  },
  items:   { inline: ListView,    embedded: ListView,    label: 'Items',   icon: '•'  },
  records: { inline: RecordsView, embedded: RecordsView, label: 'Records', icon: '▤'  },

  // Binary kinds — embedded only.
  image: { embedded: ImageView, label: 'Image', icon: '🖼' },
  svg:   { embedded: ImageView, label: 'SVG',   icon: '🖼' },
  pdf:   { embedded: PdfView,   label: 'PDF',   icon: '📄' },
  audio: { embedded: AudioView, label: 'Audio', icon: '🔊' },
  video: { embedded: VideoView, label: 'Video', icon: '🎬' },

  // External-source embeds — inline-only, no Document load. Fence
  // body carries the URL or video ID.
  youtube: { inline: YouTubeView, label: 'YouTube', icon: '▶' },

  // Graph + Sheet remain editor-only for now (drag-drop / cell-formula
  // logic too intertwined with edit handlers). Standard Markdown fallback
  // handles them via §5 until their Views grow the `mode` prop.
}

export function resolveRenderer(
  kind: string,
  channel: 'inline' | 'embedded',
): KindRenderer | null {
  const entry = kindRegistry[kind.toLowerCase()]
  if (!entry) return null
  if (channel === 'inline' && !entry.inline) return null
  if (channel === 'embedded' && !entry.embedded) return null
  return entry
}
```

`defineAsyncComponent` for every entry → the initial bundle stays lean. Pdfjs (~1.5 MB) loads only when a PDF appears in the chat or document editor for the first time.

**`CodeView` exists as a component** in `document/CodeView.vue`, but is **not registered in the registry**. It stands ready for later, in case syntax highlighting in the chat is worth it after all; until then the standard markdown code rendering suffices.

### 11.5 `<CodeView>` — available, currently not registered

`<CodeView>` exists as a thin wrapper around `<CodeEditor :read-only="true">` with kind→mime mapping (`java → text/x-java`, `python → text/x-python`, `json → application/json`, `yaml → application/yaml` etc.). `<CodeEditor>` has a `readOnly` prop (independent of the `disabled` prop, without dimming).

**It is currently not entered in the registry**, because the fenced code block rendering (`<pre><code class="language-…">`) is visually more fitting for chat inline snippets than a full CodeMirror canvas. Whoever wants to switch adds an entry in `kindRegistry` with `CodeView` as `inline`/`embedded` adapter per language — no further code change needed.

### 11.6 `<KindBox>` and channel wrappers

New component `packages/vance-face/src/components/KindBox.vue` as a common frame:

```vue
<template>
  <div class="kind-box border rounded">
    <div class="kind-box-header flex items-center gap-2 px-3 py-2 bg-base-200">
      <span class="kind-icon">{{ icon }}</span>
      <span class="kind-label font-medium">{{ label }}</span>
      <span v-if="title" class="text-base-content/60 truncate">— {{ title }}</span>
      <div class="ml-auto flex gap-1">
        <slot name="actions" />
      </div>
    </div>
    <div class="kind-box-body p-2">
      <slot />
    </div>
  </div>
</template>
```

Plus two wrappers that set the channel defaults and fetch the rendering from the registry:

- `<InlineKindBox kind="..." :content="..." :meta="...">` — header actions: **Download**, **Raw** (toggle), secondary menu: Copy, Save as Document.
- `<EmbeddedKindBox kind="..." :ref="...">` — header actions: **Copy**, **Open**, secondary menu: Download.

`<InlineKindBox>` internally renders the registry `inline` renderer in `mode='inline'`. On the raw toggle it replaces the body slot with `<CodeEditor :read-only :mime-type>` with the fence body as source. Toggle state persists per block position in `useChatViewState()` (or a lightweight `ref` in the enclosing MessageBubble).

`<EmbeddedKindBox>` resolves the `EmbedRef` via the document cache (§11.8), then renders the registry `embedded` renderer in `mode='embedded'`. During the load it shows a skeleton frame of fitting height.

Action implementations:

- **Download (inline):** `Blob` creation from `content`, `URL.createObjectURL`, programmatic click. Filename `<kind>-<yyyymmddhhmm>.<ext>` with extension map (`mindmap → md`, `table → md`, `json → json`, `yaml → yaml`, fallback `txt`).
- **Raw (inline):** body slot switch between renderer and `<CodeEditor :read-only :mime-type>`.
- **Copy (embedded):** for text kinds the document source string (YAML/JSON/markdown form) to the clipboard. For binary kinds: filename + `vance:` URI into the clipboard (real binary copy via browser API unreliable).
- **Open (embedded):** `window.open('/document/' + projectId + '/' + path, '_blank')` (or router navigate, depending on MPA strategy).
- **Download (embedded, secondary):** document REST API `GET /brain/{tenant}/documents/<path>/raw` as blob, the same trigger click as inline.
- **Save as Document (inline, secondary):** promote path §9 — modal with name input, then `POST /brain/{tenant}/documents`, then replace the block locally.

### 11.7 Hook in `<MarkdownView>`

`<MarkdownView>` is switched from pure `v-html` (marked + DOMPurify) to a **token walker**:

```ts
const tokens = marked.lexer(source)
return tokens.map(token => {
  if (token.type === 'code' && token.lang) {
    const { kind, meta } = parseFenceLang(token.lang)
    const r = resolveRenderer(kind, 'inline')
    if (r?.inline) {
      return h(InlineKindBox, { kind, content: token.text, meta })
    }
    // Unknown kind / no inline adapter → standard <pre><code>
  }
  if (token.type === 'link' && token.href.startsWith('vance:')) {
    const ref = parseVanceUri(token.href, { text: token.text, imageStyle: false })
    return h(EmbeddedKindBox, { kind: ref.kindHint ?? 'unknown', ref })
  }
  if (token.type === 'image' && token.href.startsWith('vance:')) {
    const ref = parseVanceUri(token.href, { text: token.text, imageStyle: true })
    return h(EmbeddedKindBox, { kind: ref.kindHint ?? 'image', ref })
  }
  // All other tokens: individually through marked.parser([token]) + DOMPurify → v-html
  return h('div', { innerHTML: DOMPurify.sanitize(marked.parser([token])) })
})
```

`parseFenceLang(lang)` splits `mindmap theme=dark,direction=right` into `{ kind: 'mindmap', meta: { theme: 'dark', direction: 'right' } }`. Format v1: first token = kind, afterwards optional whitespace and comma-separated `key=value`. Unknown meta keys are ignored by the renderer.

```ts
function parseFenceLang(lang: string): { kind: string; meta: FenceMeta } {
  const [kind, ...rest] = lang.trim().split(/\s+/)
  if (rest.length === 0) return { kind, meta: {} }
  const meta = Object.fromEntries(
    rest.join(' ').split(',').map(p => {
      const [k, ...v] = p.split('=')
      return [k.trim(), v.join('=').trim()]
    }).filter(([k]) => k),
  )
  return { kind, meta }
}
```

`parseVanceUri(href, opts)` builds the `EmbedRef` (§4) from the URI:

```ts
function parseVanceUri(href: string, opts: { text: string; imageStyle: boolean }): EmbedRef {
  const url = new URL(href)
  const project = url.hostname || undefined  // empty = current project
  const path = decodeURIComponent(url.pathname.replace(/^\//, ''))
  const kindHint = url.searchParams.get('kind') ?? undefined
  const modeOverride = url.searchParams.get('mode') as 'preview' | 'reference' | null
  const mode = modeOverride ?? (opts.imageStyle ? 'preview' : 'reference')
  const caption = url.searchParams.get('caption') ?? undefined
  return { project, path, kindHint, mode, caption, text: opts.text, raw: href }
}
```

### 11.7.1 Math rendering (KaTeX)

LLM answers regularly contain mathematical formulas in LaTeX notation. These are rendered in the web UI via **KaTeX** — not as a fenced block kind, but as a **marked extension** directly in the markdown parser. Math is no `kind` in the sense of the registry (§11.4), but a markdown extension that is recognized in the normal prose flow.

**Why as a marked extension and not as a kind?** Formulas are inline-flow content, no standalone artifacts. They have no fence body, no document store path, no action buttons. A marked extension creates a token type of its own, which the token walker (§11.7) passes through transparently — the walker needs no special math branch.

**Implementation in `MarkdownView.vue`:**

```ts
import katex from 'katex'
import 'katex/dist/katex.min.css'

// marked extension: two tokenizer/renderer pairs
marked.use({ extensions: 
  {
    name: 'mathBlock',     // display math (block-level)
    level: 'block',
    tokenizer(src) {
      const m = /^\$\$([\s\S]+?)\$\$(?:\n|$)|^\\\[([\s\S]+?)\\\/.exec(src)
      if (!m) return
      const math = (m[1] ?? m[2] ?? '').trim()
      return { type: 'mathBlock', raw: m[0], math, displayMode: true }
    },
    renderer: (token) =>
      katex.renderToString(token.math, { displayMode: true, throwOnError: false, strict: 'ignore' }),
  },
  {
    name: 'mathInline',    // inline math
    level: 'inline',
    start(src) { return src.search(/\$|\\\(/) },  // for inline backtracking
    tokenizer(src) {
      const m = /^\$([^\n$][^\n$]*?)\$|^\\\(([\s\S]+?)\\\)/.exec(src)
      if (!m) return
      const math = (m[1] ?? m[2] ?? '').trim()
      // Protection against currency amounts: $ 5, $ , etc.
      if (/^\s|\s$/.test(m[1] ?? '')) return
      return { type: 'mathInline', raw: m[0], math, displayMode: false }
    },
    renderer: (token) =>
      katex.renderToString(token.math, { displayMode: false, throwOnError: false, strict: 'ignore' }),
  },
]})
```

**Recognized delimiters:**

| Token type | Level | Delimiter | displayMode |
|---|---|---|---|
| `mathBlock` | block | `$$...$$`, `\[...\]` | `true` (centered, block) |
| `mathInline` | inline | `$...$`, `\(...\)` | `false` (inline) |

**DOMPurify:** the sanitizer config must additionally set `mathMl: true` besides `html: true`, since KaTeX produces next to HTML spans also MathML output (for screen readers):

```ts
DOMPurify.sanitize(html, { USE_PROFILES: { html: true, mathMl: true } })
```

**KaTeX options:**

| Option | Value | Rationale |
|---|---|---|
| `throwOnError` | `false` | Broken formulas → red error span instead of render abort of the whole message |
| `strict` | `'ignore'` | Tolerant parser mode (as in `TexPreview.vue`); accepts non-strict-conforming LaTeX commands |
| `displayMode` | from the token type | `true` for block formulas (centered), `false` for inline |

**Foot CLI / plain text:** math delimiters stay as literal text. `\(...\)` and `\[...\]` are readable even without a renderer — Foot shows the LaTeX source. No strip step needed (see §10.3 for voice).

**Delimitation from the TeX add-on:** the server-side `vance-addon-brain-tex` compiles real `.tex` files to PDF (via `latexmk` / tex2pdf web service). The Cortex component `TexPreview.vue` uses KaTeX for the live preview when editing `.tex` files. The marked extension described here is an **independent** integration into the general markdown renderer — it uses the same KaTeX dependency, but has no relation to the TeX add-on.

### 11.8 Document cache

Embedded document loads go through a Pinia store `packages/vance-face/src/document/documentRefStore.ts`:

```ts
type CacheKey = `${string}::${string}` // `${projectId ?? ""}::${path}`

export const useDocumentRefStore = defineStore('documentRef', {
  state: () => ({
    cache: new Map<CacheKey, DocumentDto>(),
    pending: new Map<CacheKey, Promise<DocumentDto>>(),
  }),
  actions: {
    async resolve(ref: EmbedRef): Promise<DocumentDto> {
      const key: CacheKey = `${ref.project ?? ''}::${ref.path}`
      const hit = this.cache.get(key)
      if (hit) return hit
      const inflight = this.pending.get(key)
      if (inflight) return inflight
      const p = fetchDocument(ref.project, ref.path).then(doc => {
        this.cache.set(key, doc)
        this.pending.delete(key)
        return doc
      })
      this.pending.set(key, p)
      return p
    },
  },
})
```

- Cache lifetime: **session** (page reload clears). No TTL expiry in v1.
- The pending map prevents N-fold parallel loads of the same ref (e.g. a mindmap that is embedded five times in the chat).
- WebSocket invalidation (`Document_UPDATE` → drop the cache entry) stays open for v2 — whoever worries about staleness reloads the tab.

### 11.9 Extension by a new kind

Steps for a new kind (e.g. `kind: timeline`):

1. Write view component `packages/vance-face/src/document/TimelineView.vue` with a `mode` prop.
2. Codec `timelineCodec.ts` (if parse/serialize is needed).
3. Add a registry entry in `kindRenderers/registry.ts`.
4. Extend the engine recipe snippet (§10.2), take the new kind into the known kinds.
5. `mvn install` — done.

No plugin registration, no hot reload discovery. Compile-time map with type check and IDE autocomplete. If the frontend sees an unknown kind (e.g. because an engine comes in a newer build, but the frontend is old), the §5 fallback chain applies automatically.

---

## 12. Open points

- **Stale path robustness:** if a referenced document is renamed/moved, the `vance:` link breaks. Options: (a) optional `?id=<documentId>` fallback as a move-robust reference; (b) document rename hook that updates all active links in open chats (complicated); (c) acceptance of the stale card with "Document renamed — new path: …" via server lookup. Proposal v1: option (c), additional `?id=` as tie-breaker only v2.
- **Embedded block with live preview for large documents:** should a 100-page PDF as embedded `mode: preview` load all pages directly in the chat? V1: only the first page (pdfjs supports page range). The user clicks for full screen.
- **Inline fence limit:** we set no hard limit for inline body size, but practically mindmaps > 200 items, tables > 500 rows, code > 1000 lines should be embedded. The recipe prompt contains a heuristic ("if the content is longer than ~500 lines, save as a document and write a `vance:` link"). Hard enforcement not v1.
- **Fragment anchor:** `vance:/<path>?kind=items#item-3` — scroll target within a rendered document. Reserved for v2; the frontend ignores fragments in v1.
- **Version-specific refs:** `?version=<n>` for deterministic linking to a concrete document version. Requires versioning in the document store — a spec point of its own.
- **External URLs as embedded:** ` ```embed\nkind: pdf\nurl: https://… ` or similar — explicitly not v1, external content must first be imported into the store via the `document_import_url` tool. Then it is a normal document with a `vance:` link.
- **Inline fence with embedded mix:** may a mindmap inline body reference a `vance:` link (node links to a document)? Indirectly yes, via the `link:` field in the node (see doc-kind-mindmap §2) — the linking semantics are a matter of the respective kind, not of this spec.
- **Same URI occurring multiple times:** if the same resource is embedded twice in the same message (e.g. once reference, once preview), the resolver loads once and caches per `<project,path>` key. Cache lifetime = session.
