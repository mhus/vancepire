# Vancetope — Document Kind `mindmap`

> Specifies the **`mindmap` payload** for documents that carry a hierarchical, ordered set of items rendered as a radial mindmap. Reuses the `tree` schema 1:1 and adds optional per-node visual metadata (color, icon, link, tags) plus document-level rendering options.
> See also: [doc-kind-tree](doc-kind-tree.md) | [doc-kind-items](doc-kind-items.md) | [web-ui](web-ui.md)

---

## 1. Purpose

`kind: tree` (see [doc-kind-tree](doc-kind-tree.md)) models hierarchical items with outliner UX. `kind: mindmap` is **the same hierarchy**, but:

- with optional per-node metadata for visual marking (color, icon, link, tags),
- with a **mindmap renderer** instead of an outliner editor — radial layout starting from the root item.

**Design principle:** the topic text per node and fluid edit handling are at the center. The additional fields are **all optional** — a mindmap document can consist solely of `text` + `children` and remain fully functional. There are deliberately no mandatory fields beyond `text`.

Separation from tree:

- **tree** is a textual-structured outliner. Edit-focused.
- **mindmap** is a visually structured mindmap. View-focused; in v1 a read-only render on a second tab, editing continues in the tree view.

**What this spec determines:**
- Extended item model (tree fields + optional `color`, `icon`, `link`, `tags`).
- Top-level mindmap options (`mindmap:` block — `theme`, `direction`, `initialExpandLevel`).
- Format mapping md/json/yaml — the same codec as tree, with pass-through for the new fields.
- Web UI activation (tab `Mindmap` in addition to `Tree` and `Raw`).

**What it does not determine:**
- Free-form node positions (`x`/`y`). Mindmap layouts are computed automatically from the tree topology — both `markmap` and `mind-elixir` work like this. Concept-map-like free positioning would be a kind of its own (`graph`).
- In-place mindmap editing (dragging and dropping nodes directly in the radial layout). See §6.
- Mindmap-specific server indexing — items continue to live in the `inlineText` body.
- Embedded images per node. Deliberately out, to keep the spec simple — images in mindmaps are rarely the value driver, and hosting (document attachment vs. remote URL) would be a spec step of its own.

---

## 2. Item model

Per item, the same trunk as tree:

| Field      | Type             | Required | Meaning                                                                   |
|------------|------------------|---------|---------------------------------------------------------------------------|
| `text`     | `string`         | yes     | Node topic, one or several lines.                                         |
| `children` | `Item[]`         | no      | Subordinate nodes, recursive. Missing / empty array = leaf.               |

**Mindmap-specific additional fields** (all optional — none is mandatory, a node with only `text` is valid):

| Field        | Type       | Meaning                                                                                         |
|--------------|------------|-------------------------------------------------------------------------------------------------|
| `color`      | `string`   | Line and text color of the node as HTML hex (`#rrggbb` or `#rgb`). Inherited by children, if they have no `color` of their own. |
| `background` | `string`   | Background fill of the node bubble as HTML hex.                                                 |
| `icon`       | `string`   | Glyph before the topic — emoji or short text. A single icon (no array).                         |
| `link`       | `string`   | Hyperlink of the node (URL) — opened on click.                                                  |
| `tags`       | `string[]` | Tag chips on the node. Pure display, no semantic link to document tags.                         |

**Color format:** canonical is **HTML hex** — `#rrggbb` (e.g. `#3b82f6`) or as the short form `#rgb` (e.g. `#39f`). Rationale:

- Unambiguously parsable — no locale, no token resolution, no theme dependency.
- Round-trip stable without normalization leeway (exactly one string per color).
- Universal in mindmap/diagram tools (markmap, mind-elixir, draw.io, Mermaid).
- LLM output is reliable here — hex codes are well represented in the training data.

On reading, CSS named colors (`red`, `blue`, …) and `rgb(…)`/`hsl(…)` are also accepted; on writing the codec normalizes to `#rrggbb` (canonical lowercase six-hex form). Alpha/transparency is not provided for in v1 — whoever wants transparent nodes waits for a later spec point.

**Forward compatibility:** as with tree, additional unknown fields are passed through via the `extra` map. Known mindmap fields live **flat** next to `text`/`children` — the tree codec does not know them by name, but passes them through (see §3.4).

**Markdown limitation:** markdown can only express `text` + `children`. All mindmap additional fields are lost on the md round trip. Whoever maintains a mindmap document with colors/icons keeps it in JSON or YAML — the same convention as with tree for multi-field items.

**Canonical form** (JSON):

```json
{
  "$meta": { "kind": "mindmap" },
  "mindmap": {
    "theme": "default",
    "direction": "right",
    "initialExpandLevel": -1
  },
  "items": [
    {
      "text": "Vancetope",
      "color": "#3b82f6",
      "children": [
        {
          "text": "Brain",
          "icon": "🧠",
          "children": [
            { "text": "Engines", "tags": ["arthur", "ford"], "children": [] }
          ]
        },
        {
          "text": "Foot",
          "icon": "🐾",
          "link": "https://example.com/docs/foot",
          "children": []
        },
        {
          "text": "Face",
          "children": []
        }
      ]
    }
  ]
}
```

**Header convention:** as with [doc-kind-items §2](doc-kind-items.md#2-item-model) — both JSON and YAML carry `kind` in a `$meta` mapping at the top level. The `mindmap:` block stays at the body top level (nested object, filtered in `$meta` anyway).

Exactly one top-level item is the canonical mindmap form (the root item is placed radially in the center). Several top-level items are allowed — the renderer treats them as a "forest" and renders them as parallel trees next to one another.

---

## 3. On-disk formats

### 3.1 Markdown

```markdown
---
kind: mindmap
mindmap:
  theme: default
  direction: right
---
- Vancetope
  - Brain
    - Engines
  - Foot
```

**Reading rules:**
- Front matter like tree (`---` fences). The `mindmap:` block (mindmap options) is optional and stands under `kind:`.
- Body: identical to tree — `\s*[-*]\s+` bullets with 2-space indent, tabs = 4 spaces, skip level is clamped to the next flatter level.
- **No per-node fields** — markdown has no syntax for color/icon/link at the bullet level that would be round-trip stable. A documented limitation.

**Writing rules:**
- Pre-order DFS, identical to tree.
- Per-node mindmap fields are **not** written (they would be lost on reading — so they are not put in at all).
- The top-level `mindmap:` block stays in the front matter (pass-through like all front matter keys).

### 3.2 JSON

Identical to tree, with:

- `$meta` wrapper for `kind` (see [doc-kind-items §2](doc-kind-items.md#2-item-model)).
- Top-level key `mindmap` (object) **before** `items`.
- Per item arbitrary additional keys from §2 (color/icon/etc.) as pass-through.

On writing:
- 2-space indent.
- Order of the top-level keys: `$meta`, `mindmap`, `items`, then unknown pass-through keys in insertion order.
- Order of the item keys: `text`, `children`, then mindmap fields (`color`, `background`, `icon`, `link`, `tags`) in exactly this order — followed by unknown pass-through keys. Fields that are not set for a node are dropped (no writing of `null`).

### 3.3 YAML

```yaml
$meta:
  kind: mindmap
mindmap:
  theme: default
  direction: right
  initialExpandLevel: -1
items:
  - text: Vancetope
    color: "#3b82f6"
    children:
      - text: Brain
        icon: "🧠"
        children:
          - text: Engines
            tags: [arthur, ford]
            children: []
      - text: Foot
        icon: "🐾"
        link: https://example.com/docs/foot
        children: []
```

Single document: a top-level mapping with `$meta: { kind: mindmap }` as the first key, followed by the `mindmap:` block and `items` on the same level. Block-style sequences, 2-space indent. No string shorthand for items (the same rule as tree — the separation item text vs. sub-item would otherwise stay ambiguous).

### 3.4 Codec impact

**Important:** the existing `tree` codec (`treeItemsCodec.ts` + server `HeaderStrategy`) stays **unchanged**. Mindmap fields travel along automatically through `TreeItem.extra: Record<string, unknown>`. The mindmap view reads them from `extra`, the mindmap edit view (when it comes) also writes them into `extra`. `kind: mindmap` thus costs no new codec, no new server mapping — only renderer code in the web UI.

Only when the mindmap-specific fields become first-class in the editor UI (color picker, icon picker) does the codec promote them from `extra` to typed properties on a `MindmapItem` subtype. That is an additive extension, no breaking change.

---

## 4. Server path

Like tree and list: **no endpoint of its own**, no server-side mindmap parser. The `HeaderStrategy` path automatically mirrors `kind: mindmap` onto `DocumentDocument.kind`.

The `mindmap:` top-level block is transparent to the server — like all front matter keys (markdown) or all top-level JSON/YAML keys it lands unparsed in the body and comes back unchanged.

---

## 5. Web UI

### 5.1 Editor activation

- **`kind === 'mindmap'`** + format ∈ {md, json, yaml} → three tabs: `Mindmap` (default) / `Tree` / `Raw`.
- Otherwise (no mindmap document): unchanged.

The `Tree` tab uses **the existing `<TreeView>` component** unchanged — the hierarchy is the same. Per-node mindmap fields are **not** shown or edited in the tree view in v1 (they do remain round-trip stable via `extra`).

The `Mindmap` tab is a **read-only render** based on `markmap-lib` + `markmap-view`. Rationale:

- markmap takes our markdown bullet form directly — the adapter is trivial.
- markmap is ~50 KB minified, MIT, actively maintained.
- A read-only mindmap covers the viewing use case (brainstorming template, strategy draft), editing stays convenient in the tree view.

### 5.2 Scope of functions v1

| Feature                                | v1 | Note |
|----------------------------------------|----|-------|
| Mindmap render (radial layout)         | ✓  | markmap |
| Pan / zoom                             | ✓  | markmap built-in |
| Expand / collapse per node             | ✓  | markmap built-in (click on disclosure) |
| Edit (via tree tab)                    | ✓  | existing `<TreeView>` |
| Per-node color/icon/link/tags          | (◯)| **persisted** (round trip), but **not editable** and only partly rendered in v1 |
| In-place edit in the mindmap layout    | ✗  | see §6 |
| Custom theme / direction options       | (◯)| **persisted** in the `mindmap:` block, but UI operation only via raw in v1 |
| Forest (several roots)                 | ✓  | markmap renders several top-level bullets next to one another |

(◯) = the feature is not actively editable in v1, but data passes through round-trip stable.

### 5.3 Components

- `<MindmapView>` — top-level mindmap tab. Gets `:doc: TreeDocument` (the same type as TreeView), converts it to markmap markdown, instantiates markmap. Read-only.
- `<TreeView>` — the existing tree editor, unchanged. Serves the `Tree` tab.
- Tab bar as with tree (`content-tab` class from `DocumentApp.vue`), extended to three tabs.

### 5.4 Markmap adapter

The adapter is a function `treeToMarkmapMarkdown(doc: TreeDocument): string`:

- Pre-order DFS.
- Per item: indent (depth × 2 spaces) + `- ` + first topic line.
- If `link` is set: the topic becomes `<text>`.
- `icon` is placed as a prefix before the topic text (emoji directly, then a space).
- `tags`/`color`/`background` are **not** passed on to markmap in v1 (no direct markmap counterpart — color goes via `colorFreezeLevel` globally, markmap has no tags render). They do lie in the document and become active in a later edit/render iteration.
- Top level: the `mindmap:` block from the document is prepended as markmap front matter (`---\nmarkmap:\n  ...\n---`) — `theme`, `direction`, `initialExpandLevel` map 1:1.

### 5.5 Visual conventions

- The mindmap tab fills the editor content completely (no second vertical scrolling — markmap takes 100% height).
- Pan/zoom hint subtly at the bottom right ("mouse wheel zooms, drag pans") as a small help tooltip.
- The default theme follows the DaisyUI theme via CSS variables — markmap allows CSS override, so that light/dark mode swim along.

---

## 6. Future (not v1)

### 6.1 In-place mindmap editing

`mind-elixir` (https://github.com/ssshooter/mind-elixir-core, MIT, ~70 KB minified) replaces markmap in the `Mindmap` tab. This brings:

- Double-click on a node → inline topic edit.
- Drag-and-drop of nodes between parents (real 2D re-parent).
- Context menu per node: color picker, icon picker, link editor, tag editor.
- Keyboard shortcuts as in the tree editor (Tab/Shift+Tab/Enter).

mind-elixir has a data model of its own (`{ topic, id, style, tags, icons, hyperLink, expanded, children }`, plus optional `image`, which we do not use); the adapter between our `TreeItem` form and the mind-elixir form is 1:1 — all fields defined in §2 map directly.

Migration path: the codec stays the same, only `<MindmapView>` is exchanged. Tree tab and raw tab unchanged.

### 6.2 Active mindmap fields in the tree editor

Per-node color/icon/link/etc. are also shown and editable in the tree view (inline picker or side panel). This way the mindmap metadata lives not only in the mindmap tab. Sensible only once real users need it — until then the mindmap view suffices.

### 6.3 Mindmap linker / cross-document linking

Nodes could refer to other documents in the same project (`link: doc:<documentId>` or `link: vance:document/<id>`). The renderer resolves this into an app-internal tab open. Requires a convention for `vance:` URLs — a spec point of its own.

### 6.4 Persistent expand/collapse

As with tree (§6.3 there): a per-user setting or per-item field. Not now.

---

## 7. Open points

- **Single-root requirement:** should we restrict `kind: mindmap` to exactly **one** top-level item? markmap also renders forests, but UX-wise a mindmap user expects a single radial center. Proposal: allow it, but warn in the editor if there is more than one top-level item.
- **markmap vs. mind-elixir default:** if the first real mindmap creation shows that viewing without editing is too little, the default flips directly to mind-elixir. Until then markmap, because of the lean adapter.
- **Tags rendering:** markmap has no tag display. Either append as inline code spans (`` `tag` ``) to the topic or natively on the mind-elixir migration. The decision is pending until the first use case.
