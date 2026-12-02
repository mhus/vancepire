# Vancetope — Document Kind `slides`

> Specifies the **`slides` payload** for documents that carry a sequence of presentation slides, written as markdown sections separated by CommonMark thematic breaks (`---`). The renderer is **Marpit** (`@marp-team/marpit`) — a pure markdown→HTML+CSS library, no runtime framework.
> See also: [doc-kind-mindmap](doc-kind-mindmap.md) | [doc-kind-items](doc-kind-items.md) | [web-ui](web-ui.md)

---

## 1. Purpose

Use cases: strategy decks, brainstorming summaries, workshop material, think-process output that should be stored "presentable", onboarding documents for new project members. Embedded in reports, delivered as worker output, maintained manually in a project's document pool.

Distinctions:

- **data / records / tree**: no presentation dimension; if a slide deck is to come out of it, then as a `kind: slides` document of its own.
- **mindmap**: visual hierarchy, no linear slide deck.
- **chart**: one diagram per document; a deck can reference several charts (see §6.3).

**Design principle — markdown is the truth.** Slides are primarily markdown sections, separated by CommonMark thematic breaks (`---`). Exactly what reveal.js, Marp, Slidev and Obsidian Advanced Slides have as a common denominator. No Vancetope-specific dialect. This makes the source format trivially human-editable, LLM-friendly and round-trip stable.

**Design principle — Marpit as the renderer, no slide runtime.** We use `@marp-team/marpit` (MIT, TypeScript-native, ~15 KB minified without themes). Marpit is a pure function `markdown → { html, css }`. Rationale:

- The library character (no global state, no keyboard bindings, no app shell of its own) fits Vancetope editor embedding analogous to `marked` for `kind: doc`.
- A Microsoft-backed standard (official VS Code extension "Marp for VS Code"), actively maintained, no vendor lock-in.
- The slide separator is plain CommonMark — no proprietary syntax that will hurt at some point.
- CSS scope is trivial: Marpit emits the theme CSS as a string, we wrap it in a container with a class prefix or a shadow root.

**reveal.js deliberately not**: it brings its own theme system, its own runtime, its own keyboard bindings, its own plugins — more "app" than "lib". If we later need keynote-like live presentation, that lives as a separate export path (see §6.5), not as a render layer in the editor.

**What this spec determines:**

- Markdown as the canonical format, `---` as the slide separator.
- An optional top-level block `slides` (theme, aspect ratio, paginate, default class).
- Per-slide directives via Marpit's HTML comment syntax (`<!-- _class: ... -->`, `<!-- _backgroundColor: ... -->`).
- Speaker notes per Marpit convention (`<!-- Speaker note text -->` without an underscore prefix).
- JSON/YAML form as an alternative for machine generation (slides as a string array).
- Web UI activation with two tabs (`Slides` / `Raw`).

**What it does not determine:**

- Live presentation mode (fullscreen, remote control, speaker display). v1 is slide preview in the editor — arrow/keyboard navigable, but no fullscreen runtime. See §6.5.
- In-place WYSIWYG editing per slide. Editing runs exclusively via the raw tab (markdown directly) in v1.
- PDF export, PPTX export. Marpit cannot do that directly; `@marp-team/marp-cli` can, but is CLI-only and oversized for v1. See §6.4.
- Own theme definition per document. Themes are registered globally (DaisyUI-oriented), not inline.
- Interactive elements in slides (animations, click-to-reveal, fragments). Deliberately out — as soon as we had fragments, we would drift toward reveal.js special cases. Static slides are the 95% solution.
- Slide composition from several documents (include directives). One document = one deck.

---

## 2. Data model

### 2.1 Top level (canonical)

| Field    | Type               | Required | Meaning                                                                   |
|----------|--------------------|---------|---------------------------------------------------------------------------|
| `kind`   | `string` = `"slides"` | yes  | For dispatcher detection.                                                 |
| `slides` | `SlidesHeader`     | no      | Deck metadata (theme, aspect, paginate, default class). Default `{}`.     |
| `items`  | `string[]`         | yes     | Slide markdown strings in order. At least one entry.                      |

Unknown top-level keys stay in `doc.extra` and are re-emitted verbatim on writing (pass-through as with all other kinds).

### 2.2 SlidesHeader

| Field               | Type       | Default       | Meaning                                                            |
|---------------------|------------|---------------|--------------------------------------------------------------------|
| `theme`             | `string`   | `"default"`   | Theme name from the registered set. v1: `default`, `dark`, `vance`. |
| `aspect`            | `string`   | `"16:9"`      | `"16:9"` or `"4:3"`. Other values are clamped to `"16:9"`.         |
| `paginate`          | `boolean`  | `false`       | Slide page numbering at the bottom right.                          |
| `defaultClass`      | `string`   | `null`        | Applied to every slide that carries no `_class` directive of its own. |
| `header`            | `string`   | `null`        | Optional markdown header (at the top of every slide).              |
| `footer`            | `string`   | `null`        | Optional markdown footer (at the bottom of every slide).           |

Pass-through for unknown header keys: yes, in `slides.extra` (analogous to `chart.extra`).

### 2.3 Slide content

Every `items[i]` is a **markdown string** that describes the content of **one** slide. What Marpit understands per slide corresponds 1:1 to what the Marpit docs describe as "directives" and "spot directives":

| Construct                                          | Meaning                                                |
|----------------------------------------------------|--------------------------------------------------------|
| `# Title`                                           | Slide title (h1, markdown as usual).                   |
| Normal markdown content                             | Lists, code blocks, tables, images, links, emphasis.   |
| `<!-- _class: lead -->`                             | Spot directive: sets the class for this slide only.     |
| `<!-- _backgroundColor: #1a1a1a -->`                | Spot directive: background color for this slide only.   |
| `<!-- _color: white -->`                            | Spot directive: text color.                             |
| `<!-- _paginate: false -->`                         | Spot directive: switch page numbering off on this slide. |
| `<!-- Speaker note in plain comment -->`            | Speaker note (Marpit convention: an HTML comment without an `_` prefix directive). |

That is the **Marpit standard**, no Vancetope dialect. What Marpit does not support (e.g. `<!-- .slide: data-transition="zoom" -->` from reveal.js), we do not support either.

**Canonical JSON form:**

```json
{
  "$meta": { "kind": "slides" },
  "slides": {
    "theme": "default",
    "aspect": "16:9",
    "paginate": true
  },
  "items": [
    "# Vancetope\n\nA Think Tool, not a productivity app.",
    "<!-- _class: lead -->\n\n## Why?\n\n- Focus on thinking\n- Not on managing\n- LLM as the worker, not the toy",
    "## Architecture\n\n- Brain\n- Foot\n- Face\n\n<!-- Each layer has its own deployment cadence. -->"
  ]
}
```

---

## 3. On-disk formats

### 3.1 Markdown (canonical)

```markdown
---
kind: slides
slides:
  theme: default
  aspect: "16:9"
  paginate: true
---

# Vancetope

A Think Tool, not a productivity app.

---

<!-- _class: lead -->

## Why?

- Focus on thinking
- Not on managing
- LLM as the worker, not the toy

---

## Architecture

- Brain
- Foot
- Face

<!-- Each layer has its own deployment cadence. -->
```

**Reading rules:**

- Front matter as with all other kinds (`---` fences at the file start, **before** the first slide content). Front matter is optional — without front matter the kind is known from the document header mapping (`HeaderStrategy`).
- Slide separator: **CommonMark thematic break** (`---`, `***`, or `___` on a line, surrounded by blank lines). Canonically `---` is written.
- The first section after front matter is `items[0]`. Every further thematic break starts the next section.
- Blank lines directly after the separator are trimmed on parsing (leading blank lines per slide removed). Trailing whitespace is preserved.
- HTML comments within a slide section stay part of `items[i]` — Marpit interprets them at render time.

**Writing rules:**

- Front matter with `kind: slides` and the `slides:` block (if defaults are exceeded).
- Slides are joined with `\n\n---\n\n` (blank line + `---` + blank line).
- Trailing newline at the file end: yes, one.

### 3.2 JSON

Identical to the canonical form from §2:

```json
{
  "$meta": { "kind": "slides" },
  "slides": { "theme": "default", "aspect": "16:9", "paginate": true },
  "items": [
    "# Vancetope\n\nA Think Tool.",
    "## Why?\n\n- Focus"
  ]
}
```

- 2-space indent.
- Order of the top-level keys: `$meta`, `slides`, `items`, then unknown pass-through keys in insertion order.
- `items[i]` are **strings** (multi-line, with `\n`). Whoever builds a slide programmatically inserts fully formatted markdown text.

### 3.3 YAML

```yaml
$meta:
  kind: slides
slides:
  theme: default
  aspect: "16:9"
  paginate: true
items:
  - |
    # Vancetope

    A Think Tool, not a productivity app.
  - |
    <!-- _class: lead -->

    ## Why?

    - Focus on thinking
    - Not on managing
  - |
    ## Architecture

    - Brain
    - Foot
    - Face
```

Block-style sequences with `|` literal scalars for the slides (preserve newlines, no escape theater). 2-space indent. `$meta:` as the first top-level key.

### 3.4 Codec impact

A light codec of its own `slidesCodec.ts` in `@vance/shared`:

- Markdown → parse: detach front matter, split the body at thematic breaks, trim leading blank lines per slide.
- Markdown → write: front matter + join with `\n\n---\n\n`.
- JSON/YAML: identical to the items codec convention — `$meta` wrapper, `slides` block, `items` array.

Server side: **no endpoint of its own, no slide parser**. The `HeaderStrategy` path automatically mirrors `kind: slides` onto `DocumentDocument.kind`. The `slides:` block is transparent to the server — like all other top-level keys.

---

## 4. Server path

Like tree, mindmap, items: **no endpoint of its own**, no server-side slide renderer. Slides are display content; the backend transports them as the body.

`DocumentDocument.kind = "slides"` via `HeaderStrategy`. Search/RAG indexes the `inlineText` body as usual — slides are full-text searchable (the LLM can reach for "the slide with the architecture").

---

## 5. Web UI

### 5.1 Editor activation

- **`kind === 'slides'`** + format ∈ {md, json, yaml} → two tabs: `Slides` (default) / `Raw`.
- Otherwise (no slides document): unchanged.

### 5.2 `Slides` tab

A read-only render based on `@marp-team/marpit`:

- The adapter `slidesDocumentToMarpitInput(doc: SlidesDocument): { markdown: string, options: MarpitOptions }` builds from the `slides` block + `items[]` a single markdown string that Marpit knows (joined with `---`).
- `new Marpit(options).render(markdown) → { html, css }`.
- The HTML is mounted into a scoped container element, the CSS is injected as `<style scoped>` directly before it. We prefix the CSS selector scope via Marpit's `container` option, so that DaisyUI/Tailwind styles do not bleed through and vice versa.
- Layout: a vertical slide stream **or** a single-slide view with arrow keys/buttons. v1: the **single-slide view** is the default; a switch at the bottom left toggles to "all slides below each other" (stream mode for print preview/long-scroll reading).
- Navigation: `←` / `→`, `PgUp` / `PgDown`, optionally `Home` / `End`. Slide index at the bottom center (`3 / 12`).
- A thumbnails strip (left, narrow, scrollable) is **v2**. For v1 the index suffices.

### 5.3 `Raw` tab

CodeMirror 6 with markdown mode (for md) or JSON/YAML mode accordingly. Editing on the source text, live preview is not synchronized in v1 — the user switches to the `Slides` tab to see the result.

Side-by-side live preview (CodeMirror left, Marpit render right) is **v2**. Rationale: in v1 we do not want to intervene in the editor layout apparatus; the pattern lives only once at least two kinds benefit from it.

### 5.4 Scope of functions v1

| Feature                                | v1 | Note |
|----------------------------------------|----|-------|
| Slide render (Marpit)                  | ✓  | per-slide HTML + scoped CSS |
| Single-slide view + nav                | ✓  | keyboard + buttons |
| Stream view (all slides below each other) | ✓ | toggle |
| Theme selection per document           | ✓  | `slides.theme`, registered themes |
| Paginate toggle                        | ✓  | `slides.paginate` |
| Per-slide directives (`_class`, `_backgroundColor`, …) | ✓ | Marpit pass-through |
| Speaker notes                          | (◯)| **persisted** in the markdown comment, **not displayed** in v1 |
| Thumbnails strip                       | ✗  | v2 |
| Side-by-side live preview              | ✗  | v2 |
| In-place WYSIWYG edit                  | ✗  | v3+ |
| Fullscreen presentation mode           | ✗  | see §6.5 |
| PDF/PPTX export                        | ✗  | see §6.4 |
| Image embedding (document attachments) | (◯)| external URLs yes, document-internal attachments are a spec point of their own |

(◯) = data passes through round-trip stable, but the UI does not yet serve it.

### 5.5 Components

- `<SlidesView>` — top-level slides tab. Gets `:doc: SlidesDocument`, calls adapter + Marpit, mounts HTML+CSS in a shadow root or scoped container.
- `<SlidesNav>` — index display at the bottom, arrow buttons, stream/single toggle.
- Tab bar as with mindmap (`content-tab` class from `DocumentApp.vue`).

### 5.6 Themes

v1 set:

- `default` — light background, dark text, neutral sans-serif. Marpit's built-in default suffices.
- `dark` — dark background, light text.
- `vance` — tuned to DaisyUI tokens (a CSS-variable-based theme, light/dark follows the active DaisyUI theme).

Themes live under `packages/vance-face/src/components/slides/themes/*.css`, are Marpit theme CSS (registered via `marpit.themeSet.add(css)`). Building your own theme per document is v2 — until then the set suffices.

---

## 6. Future (not v1)

### 6.1 Thumbnails strip

To the left of the slide view a vertical strip with mini previews. A click jumps to the slide. Marpit can deliver the HTML per slide individually (`render(markdown).html` has slide boundaries), so small previews can be iframed or simply realized with CSS `transform: scale()`.

### 6.2 Side-by-side live preview

CodeMirror left, Marpit render right, scroll-synchronized per slide. As soon as we have the pattern, it also applies to `kind: doc` with markdown — so a cross-kind layout component spec, no slides solo.

### 6.3 Embed directives (chart, mindmap, …)

A slide references another document in the same project via a Vancetope URI: `![](vance:document/<id>)` renders the linked document inline (chart becomes SVG, mindmap becomes a markmap render, etc.). The convention for `vance:` URLs belongs in a spec of its own, then this one hangs on it.

### 6.4 Export — PDF, PPTX, HTML

`@marp-team/marp-cli` can do this (headless Chromium for PDF, an OOXML generator for PPTX, static HTML with the `bespoke` player). Server-side as an export action of a document operator — belongs in the `export` path (analogous to records → CSV), not in the editor.

### 6.5 Fullscreen presentation mode

If we want to present keynote-like: a separate viewer route (`/present/:documentId`), browser fullscreen API, arrow/click navigation, optionally speaker notes in a second window. The render engine stays Marpit; the viewer is additive. Only sensible once real users "hold the deck live".

### 6.6 In-place WYSIWYG edit per slide

Instead of raw markdown editing a click-into-slide edit (double-click on the title changes h1, double-click on a bullet list edits bullets). Would overwrite Marpit's output with `contenteditable` patches and project back onto the markdown source. Requires a robust markdown round trip — non-trivial, at the earliest after the markdown edit experience in the `kind: doc` editor is saturated.

### 6.7 Speaker notes display

Marpit delivers speaker notes per slide via the `comments` array on every rendered slide. UI variant: a small panel below the single-slide view that shows the notes of the active slide. A trivial addition — waits for the first use case in which someone really maintains speaker notes.

### 6.8 Theme authoring in the editor

The user registers a new theme inline in the document (`slides.themeCss: |\n  ...`). Marpit can do it, but we gain security problems (user CSS that breaks out of the container) — so v3+ and only in connection with a shadow DOM mount.

---

## 7. Open points

- **Slide identity on edit:** if the user reorders or inserts slides in the raw tab, there is no stable slide ID. Speaker notes, edit cursor position etc. are referenced positionally. For v1 OK (raw edit, no UI state mapping per slide), but as soon as thumbnails strip + per-slide components come into play, we may need invisible slide IDs (`<!-- _slide-id: ulid-... -->`). The decision shifts to v2.
- **Default aspect:** `16:9` is the industry default, but for in-editor preview (editor height usually limited) `4:3` is more readable. We may separate "on-screen aspect" (render box) from "logical aspect" (theme layout). v1: only `16:9`/`4:3` as theme layout, the render box adapts proportionally.
- **Image hosting:** external URLs (`https://…`) work immediately. Document-internal images (`vance:document/<id>` for a `kind: image` document) first need the `vance:` URI spec point from §6.3. Until then everyone who wants images lives with external URLs.
- **CSS scoping strategy:** Marpit's `container` option (class prefix) **or** shadow DOM mount. A class prefix is easier to debug; shadow DOM is more isolation-safe. The decision comes at the first real theme conflict with DaisyUI — probably a class prefix suffices, because Marpit itself emits no utility CSS (Tailwind-like).
- **Single source vs. slides array in storage:** markdown stores linearly (slides as sections in the file), JSON/YAML stores as an array. On the markdown→JSON round trip via the codec this is transparent; for external tooling that sees only JSON it must be clear that `items[i]` is a markdown string and not a pre-structured slide representation. A documentation note suffices.
