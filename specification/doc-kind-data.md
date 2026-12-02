# Vancetope — Document Kind `data`

> Specifies the **`data` payload** for documents that carry an arbitrary, free-form data tree — objects, arrays, and primitive types. Designed as a **container that other tools or processes consume**, not as a thing humans hand-edit through a structured editor. The Web-UI offers a preview-only viewer; raw editing is the only write path.
> See also: [doc-kind-items](doc-kind-items.md) | [doc-kind-records](doc-kind-records.md) | [web-ui](web-ui.md)

---

## 1. Purpose

`kind: data` is the *structureless* sister of the typed kinds. Where `list` / `tree` / `records` / `sheet` prescribe a clear item model and bring a matching editor, `data` is expressly **free**: the document holds some JSON / YAML object that is written and read by tools or processes.

**Use cases:**
- Configuration for a tool that lies in the project doc pool (`config.yaml` with `kind: data`).
- Output of a worker that produces structured data (e.g. a search result list with URLs + scores) that a recipe later reads in again.
- Input bundle for a worker (parameter set, fixture data).
- A general "structured notebook" — key-value collection, tag list, lookup table without schema constraint.

**Distinction from the other kinds:**

| Kind        | Structure                             | Editor                | Typical writer? |
|-------------|---------------------------------------|-----------------------|-----------------------|
| `list`      | Flat item list, one text per item     | List editor (CRUD)    | Human in the editor   |
| `tree`      | Hierarchical items                    | Tree editor           | Human in the editor   |
| `records`   | Table with a fixed schema             | Records editor        | Human in the editor   |
| `sheet`     | 2D sheet with formulas                | Sheet editor          | Human in the editor   |
| `mindmap`   | Graph with layout                     | Mindmap editor        | Human in the editor   |
| `graph`     | Nodes + edges                         | Graph editor          | Human in the editor   |
| **`data`**  | **Arbitrary (object / array / scalar)** | **Preview, no editor** | **Tools / processes**, occasionally a human in the raw editor |
| `text`      | Free text                             | Raw                   | Human in the raw editor |
| `schema`    | Schema definition                     | Raw                   | Human in the raw editor |

`data` and `text` are the two "no editor of its own" kinds — `text` for markdown prose, `data` for structured machine data.

**What this spec determines:**
- On-disk formats JSON and YAML.
- Header convention (the same `kind` mirror path as list/records).
- Pass-through guarantee: whatever comes in as top-level keys / values comes out again unchanged (lossless).
- Web UI activation: preview tab as the default (read-only tree view), raw tab for actual editing.

**What it does not determine:**
- Validation against a schema. `data` is unstructured by definition. Whoever wants a schema uses `records` (with a fixed header) or in future `kind: schema` as a validator sidecar.
- Markdown form. There is **no** `kind: data` for markdown — markdown carries structured data poorly and the editor path needs no md codec. Whoever wants "markdown with YAML front matter": `kind: text` suffices.
- Index paths or server-side structure access. The server reads and writes only the whole body; data path accesses (e.g. `data.users[0].id`) are the business of the consuming tools.
- Size limits beyond the existing document limits (inline threshold, storage-backed for larger bodies — the same rules as for any other doc).

---

## 2. Data model

A `data` document consists of two parts:

- **Header** (`$meta` in JSON, first doc in YAML). Carries at least `kind: data`, optionally further top-level scalar keys that the `HeaderStrategy` path mirrors.
- **Body** (everything else). Any JSON/YAML-conformant structure:
  - Objects (`Map<String, Value>`)
  - Arrays / lists (`List<Value>`)
  - Strings, numbers, booleans, `null`

There is **no** `items` wrapper, **no** `schema`, **no** prescribed top-level shape. The whole body is free. The top level can be an object, an array or even a scalar — anything that JSON / YAML accept as a top-level value.

**Round-trip guarantee:** reading + writing is lossless. The order of object keys is preserved (insertion order). Comments in YAML are lost — that is the only accepted round-trip loss and applies to all Vancetope codecs alike.

**What stays unobserved:**
- Cycles in the data structure: neither JSON nor YAML can do them natively. `data` does no cycle detection — a tool that produces cycles gets a codec error from the underlying library.
- Special YAML tags (`!!set`, `!!omap`, etc.): are not preserved; the YAML library uses only standard types on the round trip. Whoever needs set semantics models them as an array and de-duplicates on consumption.

---

## 3. On-disk formats

### 3.1 JSON

```json
{
  "$meta": { "kind": "data" },
  "anything": "user choice",
  "nested": {
    "tags": ["urgent", "review"],
    "count": 42,
    "active": true
  },
  "list_of_things": [
    { "id": 1, "label": "alpha" },
    { "id": 2, "label": "beta" }
  ]
}
```

**Reading rules:**
- `kind` from `$meta.kind`. Backward compat: a legacy top-level `kind: "data"` is accepted as a fallback.
- All other top-level keys next to `$meta` are the body — held losslessly in `doc.data` (a generic `Record<string, unknown>`/`unknown` field).
- The top level can also be an array or scalar. In that case no `$meta` wrapper slot exists; the codec accepts this, but does **not** automatically mirror `kind: data` — such documents must have their `kind` set via the document metadata API or are not recognized as `data` by the `HeaderStrategy` path. Recommendation: a top-level object with `$meta` is the canonical form.

**Writing rules:**
- 2-space indent.
- `$meta` always as the first top-level key in object form.
- Body keys in insertion order.
- Trailing newline at EOF.

### 3.2 YAML

```yaml
$meta:
  kind: data
anything: user choice
nested:
  tags: [urgent, review]
  count: 42
  active: true
list_of_things:
  - id: 1
    label: alpha
  - id: 2
    label: beta
```

Single document: a top-level mapping with `$meta` as the first key (carries `kind`), followed by arbitrary body keys on the same level. A top-level array/scalar is also accepted — then there is no place for `$meta`, the `kind` must be set via the document metadata API.

**Reading rules:**
- Top-level mapping → `$meta.kind` is read out and mirrored, the remaining top-level keys are the body.
- Mapping without `$meta` → no header mirror; the body is all top-level keys.
- Top-level array/scalar → body verbatim, no header.
- Comments are lost on the round trip — whoever wants to keep comments documents them in a sidecar `*.md`.

**Writing rules:**
- Single document, 2-space indent, `$meta` as the first key in object form.
- Block style for deep structures, flow style for compact arrays of scalars (analogous to records).
- Trailing newline at EOF.

### 3.3 Markdown

Not supported. `kind: data` in markdown front matter is rejected by the UI as "use JSON or YAML for data"; the raw editor stays usable (it remains an `.md` file after all), but the preview tab is deactivated. In practice: documents are created with the matching format (`.json` / `.yaml`), the `kind: data` mode presupposes this.

---

## 4. Server path

Like all other kinds: **no endpoint of its own**, no server-side data parser. `GET /documents/{id}` delivers the whole body, `PUT /documents/{id}` writes it back. The `HeaderStrategy` path (`JsonHeaderStrategy` / `YamlHeaderStrategy`) recognizes `kind: data` in `$meta` or the first doc and mirrors onto `DocumentDocument.kind` — the same code as for list/records/etc.

Tools / processes that consume or produce the document go via the normal document tool suite (`doc_read`, `doc_write`, `doc_import_url`) — they see the body as a string and parse it themselves. There is **no** path access to individual fields via REST; that would be the business of a `data_get(path)` tool at a higher level and is not part of this spec.

---

## 5. Web UI

### 5.1 Editor activation

- **`kind === 'data'`** + format ∈ {json, yaml} → tabs `Preview` (default) / `Raw`.
- **`kind === 'data'`** + format = md → raw editor only; a subtle hint in the toolbar recommends JSON or YAML.
- Other format/kind combinations: raw editor only.

Switch `Preview → Raw`: no re-serialize needed (preview is read-only — the raw body is the truth). Switch `Raw → Preview`: the codec parses the current body and renders the tree view; on a parse error the preview tab shows a compact error card (line, column, expectation) instead of the tree.

### 5.2 Scope of functions v1 — preview tab

| Feature                                | v1 | Note |
|----------------------------------------|----|-------|
| Read-only tree view                    | ✓  | JSON/YAML structure as a collapsible tree |
| Expand / collapse per node             | ✓  | click toggle, Cmd/Ctrl-click expands recursively |
| Type badges (object / array / primitive) | ✓ | small label to the right of the key |
| Search / filter in the tree            | ✗  | v2 |
| Copy path to node                      | ✗  | v2 |
| Editing in the preview                 | **deliberately no** | "free storage, editor only preview, editing happens in the file itself" — spec requirement |

**Edit path:** tab switch to `Raw`. There the unchanged file body is editable like any other text-based document. Save goes via the raw editor; the preview mirrors automatically after save.

### 5.3 Visual conventions

- **Tree layout:** indented list, one node per line. Indent in 1.25 rem steps, twisty (`▸`/`▾`) at the start of every node line, key in `font-mono`, value in the default font with type coloring (strings normal, numbers bluish, booleans green/red, `null` gray italic).
- **Arrays:** index as key (`[0]`, `[1]`, …) in `font-mono` plus type badge `Array(<n>)`.
- **Objects:** key in quotes if whitespace / special characters, otherwise bare. Type badge `Object(<n keys>)`.
- **Deep structures:** no hard cut of the nesting depth; the UI is the vertical scroll container. Default state on render: all top-level nodes expanded, everything deeper collapsed — otherwise large configs become unwieldy.
- **Long values:** strings > 200 characters are cut off with `…` and expand on click into a small modal/popover.
- **No DaisyUI classes** outside the component library (`VCard` for the outer box, pure Tailwind layout classes for grid and spacing).

### 5.4 Components

- `<DataView>` — top-level container. Gets `:doc: DataDocument` (parsed body + meta), shows preview or raw according to the active tab. Emits `update:doc` only from the raw tab — the preview tab is mute.
- `<DataNode>` — recursive component for a tree node. Renders itself plus all children. Own `expanded` state, no global store need.

### 5.5 Parse errors in the preview tab

If the raw body is not valid JSON / YAML, the preview tab shows a focused error card instead of the tree:

```
─ Parse error ──────────────────────────
This document is not valid <json|yaml>.

  Line 7, column 12:
    expected ',' or '}' before string

  Edit the file in the Raw tab to fix.
─────────────────────────────────────────
```

No automatic repair. No render attempt of a partial tree — all or nothing. The raw tab stays fully functional and is the fix path.

---

## 6. Future (not v1)

### 6.1 Path access via tools

A `data_get(documentId, path)` / `data_set(documentId, path, value)` tool that allows selective reads and writes on a `data` document structure — similar to `jq`/`yq` paths. This would give the whole document pool a structure operator level. A spec step of its own.

### 6.2 Schema validation as a sidecar

An optional `schema:` field in the header (or `schemaRef:` to another document with `kind: schema`) against which the codec can validate. v1 is deliberately schemaless, because the majority of use cases need no hard structure.

### 6.3 Diff view on save

If a tool overwrites the document, a "diff since last save" view would be useful so that the user sees what the machine changed. UI layer, no codec concern.

### 6.4 Search in the preview

Full-text search across keys and values with highlight in the tree. Nice UX, but not v1.

---

## 7. Open points

- **Canonical form for a top-level array:** should the codec accept a top-level array or wrap it into an object with key `items` before saving? v1 accepts both; recommendation in the UI: a top-level object, because `$meta` can be placed there cleanly.
- **YAML anchors / aliases:** the library default expands them on reading. The round trip is therefore not really lossless if the user uses anchors — the anchors become inline values. An accepted trade-off, because Vancetope tools rarely produce anchors.
- **Very large bodies (> inline threshold):** the document becomes storage-backed (the same mechanism as for other kinds). The preview tab must be able to stream the contents, or one shows a "Body too large for preview, use a tool to access" fallback. v1: the inline threshold suffices; storage-backed `kind: data` is a spec point for later.
- **Default format on creation:** when the user chooses "new `kind: data` document", should the stub be `.json` or `.yaml`? Proposal: YAML — more compact, more human-readable, consumable by tools just as well.
