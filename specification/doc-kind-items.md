# Vancetope — Document Kinds with Items

> Specifies the **`items` payload** for documents that carry an ordered list of small records — currently the privileged `kind: list`. Defines a single canonical model that maps to three on-disk formats (markdown, JSON, YAML) and round-trips losslessly.
> See also: [web-ui](web-ui.md) | [recipes](recipes.md) | DocumentDocument / DocumentHeader

---

## 1. Purpose

Documents in Vancetope have a `kind` header (see `DocumentHeader.kind`). For some kinds — `list` is the first — the actual content consists of an **ordered sequence of small, uniform items**. For such documents the web UI should:

- offer **specialized editors/views** (CRUD, drag and drop, multi-select), in addition to the existing raw editor.
- work **format-agnostically** — the same editor serves markdown, JSON and YAML documents.

For this to work, server and client need a shared item schema and a deterministic round-trip convention between the three formats and a typed item model.

**What this spec determines:**
- The canonical item schema (fields, required/optional, forward compatibility).
- The on-disk form per format (md, json, yaml).
- Round-trip guarantees on reading/writing.
- A stub for `kind: tree` as a logical extension — **not in v1**.

**What it does not determine:**
- UI layout, keyboard shortcuts, drag-and-drop library — see `web-ui.md`.
- Storage in the DB document itself — the items continue to live in the `inlineText` body, the same persistence as all documents.

---

## 2. Item model

A document with `kind: list` is **flat** — a single item sequence without nesting. Every item is an object with:

| Field   | Type     | Required | Meaning |
|---------|----------|---------|-----------|
| `text`  | `string` | yes     | Display text of the item, one or several lines allowed. |

**Forward compatibility:** later fields (`done`, `tags`, `id`, `dueAt`, …) are possible without breaking the schema — parsers accept unknown fields and carry them back unchanged (lossless round trip). The initial v1 implementation **writes** only `text`; additional fields present on reading are preserved and are output again on writing.

**Canonical form** (JSON):

```json
{
  "$meta": { "kind": "list" },
  "items": [
    { "text": "first item" },
    { "text": "second item" }
  ]
}
```

`items` is a `List<Item>`; an empty document (`items: []`) is valid.

**Header convention per format** (read by the server `HeaderStrategy` path, which mirrors `kind` onto `DocumentDocument.kind`):

| Format   | Header | Body |
|----------|--------|------|
| Markdown | `---` front matter with `kind: list` (see §3.1) | Bullet list after the closing fence |
| JSON     | Top-level object `"$meta": { "kind": "list" }` | remaining top-level keys (`items`, etc.) next to `$meta` |
| YAML     | Top-level mapping with `$meta: { kind: list }` as the first key | `items` etc. on the same level next to `$meta` |

Background: the server-side `JsonHeaderStrategy` and `YamlHeaderStrategy` recognize `kind` exclusively in the canonical `$meta` form — otherwise `kind` is not mirrored and kind filters break. JSON and YAML are exactly symmetric in the header convention.

---

## 3. On-disk formats

### 3.1 Markdown — `kind: list`

The on-disk form is a **pure bullet list** in the body, after the usual front-matter block:

```markdown
---
kind: list
---
- first item
- second item
```

**Reading rules:**
- The front-matter parser reads `kind: list` from the `---` fences (see `MarkdownHeaderStrategy`); for the items only the body **after** the closing fence counts.
- A line that begins with `- ` (dash + space) or `* ` is an item; everything after the marker is `text` (trimmed).
- Multi-line items: every following line that is indented by at least **2 spaces** and does not itself begin a bullet becomes part of the `text` of the previous item (with `\n` as separator).
- Nesting through deeper indentation (`  - sub-item`) is **not allowed** in `kind: list`. If a parser sees such lines, it treats them like a continuation `text` part or ignores them — it never produces sub-items. (That becomes `kind: tree`, see §5.)
- Blank lines between items are ignored, but not reproduced on writing.

**Writing rules (round trip):**
- Front matter is kept unchanged (the server write path leaves the header pre-block alone).
- Items are output as `- {text}`, one line per item, in order.
- Multi-line `text` is output with two spaces of continuation indent.
- Items that carry additional fields other than `text` are **not** serialized persistably in markdown — they would be lost on a round trip. Practical consequence: whoever uses the typed editors with markdown items lives with `text`-only. Whoever needs more (`done`, `tags`, …) switches to json/yaml.

### 3.2 JSON

```json
{
  "$meta": { "kind": "list" },
  "items": [
    { "text": "first item" },
    { "text": "second item" }
  ]
}
```

**Reading rules:**
- The parser accepts the object form. `kind` is read from `$meta.kind`; a legacy top-level `kind` is accepted as a fallback (backward compat).
- Optional: `items` as `string[]` (compact shorthand) — each string is then promoted to `{ "text": "..." }`.
- Unknown top-level keys (other than `$meta`, `items`) are preserved and written back as top level (passthrough). Unknown item keys likewise.
- Order of the top-level keys: canonically `$meta` first, then `items`, then passthrough.

**Writing rules:**
- 2-space indent, one item per line (or pretty-printed over several lines if the item has additional fields).
- Trailing newline at EOF.

### 3.3 YAML

```yaml
$meta:
  kind: list
items:
  - text: first item
  - text: second item
```

**Reading rules:**
- Top-level mapping with `$meta` as a reserved key that carries `kind` (and possibly further scalar keys); remaining top-level keys (`items`, passthrough) form the body.
- Optional: `items` as a plain string sequence (`- first item`) — then the same `text` promote as with JSON.
- Unknown keys are preserved (passthrough).

**Writing rules:**
- Single document, 2-space indent, `$meta` as the first top-level key, block-style sequences (`- text: …`).
- Trailing newline at EOF.

---

## 4. Server path

**No new endpoint, no server-side parser for items.** The list editor loads the document via the existing `GET /documents/{id}` (with `inlineText` in the body), parses in the browser, edits locally, writes the newly serialized body back with `PUT /documents/{id}` (or the existing update path). Rationale:

- A duplicate parser path (server + client) would be redundancy if the editor needs a typed item model in the browser anyway.
- Forward-compatible fields are passed through by the client parser via an `extra` map — on save the entire body is serialized anew; untouched fields are preserved.
- Both editors (raw + list) write via the same document update path — no separate conflict/ETag handling.

On the server side only the existing **`HeaderStrategy` pipeline** remains (front-matter parser for the `kind` mirror, see `MarkdownHeaderStrategy` / `JsonHeaderStrategy` / `YamlHeaderStrategy`) — it is independent of the item body and already there.

If CLI/mobile later need the same item logic, the parser is added there separately — YAGNI for v1.

---

## 5. Web UI

### 5.1 Editor activation

The document editor already knows the `kind` value per item in the list (see `DocumentSummary.kind`). When the user opens a document:

- **`kind === 'list'`** + format ∈ {md, json, yaml} → the list editor is offered **in addition** to the raw editor. Tab switch at the top (`List` / `Raw`), default `List`.
- Otherwise: raw editor only as before.

On the switch `Raw → List` the client parses the current body **in-memory** (no server round trip); on the switch `List → Raw` the item model is serialized back and written into the raw editor. The save button writes the serialized body via the **existing** document update path (`PUT /documents/{id}`) — no new endpoint.

An in-flight switch between tabs throws an "unsaved changes" confirmation if the currently visible editor has unsaved changes.

### 5.2 Scope of functions v1

| Feature        | v1 | Note |
|----------------|----|-------|
| Read-only render | ✓ | first incarnation |
| Add / edit / delete | ✓ | inline edit per item |
| Reorder (drag-drop) | ✓ | library: `vue-draggable-plus` |
| Multi-select | ✓ | shift/ctrl click, then bulk delete |
| Indent / outdent | ✗ | belongs to `kind: tree` |
| Done toggle | ✗ | when a `done` field comes |
| Tags per item | ✗ | when a `tags` field comes |

### 5.3 Components

- `<ListView>` — read-only render, a `<ul>` with a per-item row.
- `<ListEditor>` — wraps `<ListView>` + drag handle, edit mode, multi-select.
- Uses **DaisyUI primitives** for buttons (`btn-ghost btn-sm`), inputs (`input input-bordered`) — no classes of its own outside `src/components/`.

### 5.4 Keyboard shortcuts (target)

- `Enter` on an item row → new row after it, cursor in edit.
- `Backspace` on an empty row → delete row, focus into the previous item.
- `Esc` in edit mode → cancel.
- `Cmd/Ctrl-Click` → multi-select toggle.
- `Shift-Click` → range select.

---

## 6. `kind: tree` (future, **not** in v1)

As soon as nesting is needed, `kind: tree` comes as the second items variant. Schema sketch:

```yaml
$meta:
  kind: tree
items:
  - text: parent
    children:
      - text: child
        children: []
```

- Same `ItemsService` pipeline, separate `TreeItem` record type with `children: List<TreeItem>`.
- The markdown form uses indent nesting (`  - sub-item`), which is expressly forbidden for `kind: list`.
- The editor gets `Tab` / `Shift+Tab` for indent/outdent.
- A tree **cannot** be loaded as a list and vice versa — the editor choice strictly follows the `kind` value.

Goal of the separation: list and tree have different UI affordances (drag and drop is 1D for a list, 2D for a tree); a shared editor with a mode switch would be needlessly complex.

---

## 7. `kind: checklist` (separate spec)

Third items variant: a flat item sequence **with a status per item** (open, done, in_progress, blocked, review, needs_info, deferred, delegated, waiting) plus an optional `priority` field. The markdown form uses the GFM checkbox syntax extended to single-char status (`- [<char>] text`). A kind of its own instead of an optional field on `list`, so that the editor always has a status column and the MD round trip is unambiguous per kind.

Full specification: **[doc-kind-checklist.md](doc-kind-checklist.md)**.

Relation to this spec:
- The item model, top-level schema (`$meta` / `items` / `extra`), format mapping conventions (JSON/YAML/MD), server path (no server parser, client round trip via `PUT /documents/{id}`) and UI component family (`<ListView>`/`<ListEditor>` analogous to `<ChecklistView>`/`<ChecklistEditor>`) are shared.
- Delta: `status` field per item (mandatory with default), `priority` field (optional), char mapping in the MD bullet box, status dropdown + aggregate header in the editor.

A possible combination with nesting (`kind: tree-checklist`) is touched on in the open points section of the checklist spec, **not in v1**.

---

## 8. Open points

- **Multi-line item texts in the markdown round trip** — continuation indent works, but is stylistically not everyone's taste. Alternative: force single-line, discard additional lines. The decision is pending until the first real use case.
- **Sort order on writing** — keys within an item: `text` first, then `extra` in insertion order. Enough for now; if the LLM output round-trip quality suffers, this is regulated separately in `recipes.md` § tooling.
- **DB index on `kind`** — already exists via `DocumentDocument.kind`. Items themselves do not land in Mongo columns of their own; the item sequence stays exclusively in the `inlineText` body. If bulk queries ("all items with `done: false` across all list documents") are needed, that is a separate spec point.
