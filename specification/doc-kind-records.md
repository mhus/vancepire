# Vancetope — Document Kind `records`

> Specifies the **`records` payload** for documents that carry a flat, ordered table — a fixed schema in the metadata plus one record per item, with each record holding values for the schema's fields. Direct extension of [`kind: list`](doc-kind-items.md): same flat structure, same one-bullet-per-item form in Markdown, but per item a map of schema fields instead of a single `text` string.
> See also: [doc-kind-items](doc-kind-items.md) | [web-ui](web-ui.md)

---

## 1. Purpose

`kind: list` is a flat item list with only a `text` field. `kind: records` is the natural extension: **many uniform records**, each record has **several named fields**, the field set is declared once in the document header and applies to all records.

Use cases:
- CRUD-style lists with several columns (people, places, inventory, lookup tables).
- Input forms for recipes/tools where the fields are fixed.
- Structured note pads in the style "one line per entry, columns describe the entry".

Distinctions:
- **list**: one `text` per item, no schema, no columns. Records is the direct extension — same codec style, same on-disk form, only a richer item model.
- **records**: flat, fixed field set, one value per field per record. Table-like. Deliberately **no** hierarchy — the schema invariant applies equally to all records; sub-records would break the global schema notion and are unreliable with current LLM output quality.
- **sheet**: a kind of its own, to be specified later, for free 2D sheets without schema constraint.
- **dataset/tree-of-records** (hypothetical): hierarchy over record groups is additively possible, but **not** part of this spec — it would get a kind of its own.

**What this spec determines:**
- Schema declaration in the header (comma-separated in md, array in json/yaml).
- Per-record field values (positional in md, named in json/yaml).
- Resilience rules: missing fields → empty, unknown fields → pass-through.
- On-disk format for md/json/yaml.
- Web UI activation (tab `Records` in addition to the raw editor).

**What it does not determine:**
- Field types (string/number/date/…). In v1 everything is `string`. A type system is a spec step of its own.
- Server-side indexing per field. Records live in the `inlineText` body, not in Mongo columns of their own.
- Validation rules (required, length, regex). A later extension.
- Schema editing via the UI (add/rename/delete columns) — see §6.

**Naming:** The kind name is `records` (plural), matching the existing `KIND_CREATE_OPTIONS` in `DocumentApp.vue` and the list in `instructions/web-ui.md`. The singular `record` would follow the same convention as `list`/`tree`/`sheet`/`graph` — if desired, that is a simple rename, left explicitly open here (see §7).

---

## 2. Schema and records model

### 2.1 Schema

The `schema` declares the order **and** the names of the fields each record has. It lives as a **top-level field** in the document, not inside the records.

Permitted forms:

| Where                | Form                                       | Example                                     |
|-------------------|--------------------------------------------|----------------------------------------------|
| Markdown front matter | Comma-separated string (one line)   | `schema: name, email, role`                 |
| JSON              | Array of strings                           | `"schema": ["name", "email", "role"]`       |
| YAML              | Block or flow sequence of strings       | `schema: [name, email, role]`               |

**Field name rules:**
- Whitespace around the field names is trimmed on reading.
- Case-sensitive (`Name` ≠ `name`).
- An empty string as a field name is not allowed; the parser ignores empty entries (e.g. trailing comma `name, email, ` → 2 fields).
- Duplicate field names are not allowed; on conflict the parser takes the first occurrence and ignores the rest with a codec warning (no throw — resilience).
- Recommended form: `kebab-case` or `camelCase`. Special characters other than `-`, `_`, `.` are accepted but stylistically undesirable.

**Mandatory:** the `schema` field **must** be present and non-empty. If it is missing:
- Markdown: `kind: records` without `schema:` → the codec throws `RecordsCodecError("Missing schema in front-matter")`.
- JSON/YAML: no top-level `schema` (or an empty array) → `RecordsCodecError("Missing or empty schema")`.

The UI catches this and shows a clear error hint in the Records tab; the raw editor stays usable.

### 2.2 Record

A record is a **Map<FieldName, Value>**. v1: all values are strings; `null`/`undefined` are normalized to an empty string on reading.

| Field         | Type                            | Required | Meaning                                                                 |
|--------------|--------------------------------|---------|---------------------------------------------------------------------------|
| `<schemaField>` | `string`                    | no      | Value for the field; if missing, it counts as empty.                            |

**Resilience rules (reading):**
- If a schema field is missing in a record (md: fewer values than schema fields; json/yaml: key missing in the object), the value is treated as `""` (empty string) — **not** as an error.
- If a record has **more** values than schema fields:
  - Markdown: surplus values are pushed into an implicit `extra._overflow: string[]` and re-emitted at the end of the record line on writing (round-trip stable).
  - JSON/YAML: additional object keys that are not in the schema land in a per-record `extra: Record<string, unknown>` (pass-through as with list/tree).
- Values that are not strings (numbers, booleans, null in json/yaml): normalized on reading via `String(value)`; `null` → `""`.

**Forward compatibility:** As with list/tree, records have an `extra` field that carries unknown keys/surplus values along losslessly.

**Canonical form** (JSON):

```json
{
  "$meta": { "kind": "records" },
  "schema": ["name", "email", "role"],
  "items": [
    { "name": "Alice", "email": "alice@ex.com", "role": "admin" },
    { "name": "Bob",   "email": "bob@ex.com",   "role": "user" },
    { "name": "Eve",   "email": "eve@ex.com",   "role": "viewer" }
  ]
}
```

An empty records document (`items: []`) is valid — it is an empty table with a defined schema.

**Header convention per format:** identical to [doc-kind-items](doc-kind-items.md) — both JSON and YAML carry `kind` in a `$meta` mapping at the top level. `schema` deliberately stays **outside** `$meta` — as an array it is not a scalar and would be filtered by `JsonHeaderStrategy`/`YamlHeaderStrategy` anyway. The typed array form is easier to handle in the editor than a flat comma string.

---

## 3. On-disk formats

### 3.1 Markdown

```markdown
---
kind: records
schema: name, email, role
---
- Alice, alice@ex.com, admin
- Bob, bob@ex.com, user
- "Eve, M.D.", eve@ex.com, "viewer, read-only"
```

One bullet line per record. Values are assigned positionally to the schema — the first value is `name`, the second `email`, the third `role`.

**Reading rules:**
- Front matter like list/tree (`---` fences). `schema:` is mandatory; all other front-matter keys go into `doc.extra` (pass-through).
- Body: bullet lines (`\s*[-*]\s+`) are records. Each bullet line is parsed as **CSV-light**:
  - Values are comma-separated.
  - A value in `"…"` is a **quoted value**: a comma inside is part of the value, `""` inside the quotes is a literal `"`. Example: `"Eve, M.D."`.
  - Spaces around separator commas are trimmed; spaces inside a quoted value are preserved.
  - Empty value (two consecutive commas, `Alice, , admin`) → `""`.
- Continuation lines (multi-line values): not supported in v1. Whoever needs values with real newlines uses JSON/YAML. Markdown records stay single-line per bullet (resilience: follow-up lines without a bullet are ignored, not merged).
- Skip indent: `kind: records` is flat. Indented bullets are normalized to top level (like `kind: list`).

**Writing rules:**
- Pre-order, one record per bullet line.
- Value encoding per field:
  - If the value contains no special characters (`,` or `"` or leading/trailing whitespace): written unquoted, trimmed.
  - Otherwise: quoted (`"…"`), `"` inside escaped as `""`.
  - Values with newlines cannot be written in Markdown — the writer throws `RecordsCodecError("Value contains newline; not representable in markdown form")`. Resilience applies only when **reading** existing data; when **writing** the writer must abort honestly, otherwise the round trip would be broken.
- Trailing newline at EOF.
- `extra._overflow` values hang at the end of the bullet line (comma-separated).

### 3.2 JSON

```json
{
  "$meta": { "kind": "records" },
  "schema": ["name", "email", "role"],
  "items": [
    { "name": "Alice", "email": "alice@ex.com", "role": "admin" },
    { "name": "Bob",   "email": "bob@ex.com",   "role": "user" }
  ]
}
```

**Reading rules:**
- `kind` from `$meta.kind`. Backward compat: a legacy top-level `kind` is accepted as a fallback.
- Top-level object with `schema`, `items`. Other top-level keys (besides `$meta`) → `doc.extra`.
- `items` is an array of objects. Each object has 0..n schema field keys; all other keys land in the record `extra`.
- String coercion: non-string values (number/boolean/null/array/object) become strings via `String(v)`, except `null` → `""` and `undefined` → `""`.

**Writing rules:**
- 2-space indent.
- Order of the top-level keys: `$meta`, `schema`, `items`, then `extra` pass-through.
- Order of the record keys: first schema fields in schema order, then `extra` keys in insertion order.
- Fields that are empty in the record (`""`) are written as an `""` string (not omitted) — the round trip is meant to make clear that the field is known but empty. Fields that are in the schema but lay in the record `extra` (should not happen) are promoted to the schema value.

### 3.3 YAML

```yaml
$meta:
  kind: records
schema: [name, email, role]
items:
  - name: Alice
    email: alice@ex.com
    role: admin
  - name: Bob
    email: bob@ex.com
    role: user
```

Single document: a top-level mapping with `$meta: { kind: records }` as the first key, followed by `schema` and `items` on the same level. Block-style sequences for `items`, flow style for the `schema` array.

**Reading rules:**
- `kind` is read from `$meta.kind`; `schema` and `items` lie as top-level keys next to `$meta`.
- Schema block and flow form accepted equally; canonically written as flow.

**Writing rules:**
- Single document, 2-space indent, `$meta` as the first top-level key.
- Schema canonically as a flow sequence (`[…]`) — compact and matching the Markdown CSV string.
- Records canonically as a block mapping (key/value per line).

---

## 4. Server path

Like list/tree/mindmap: **no endpoint of its own**, no server-side records parser. The editor loads the document via `GET /documents/{id}`, parses in the browser, writes the serialized body back with `PUT /documents/{id}`. The `HeaderStrategy` path automatically mirrors `kind: records` onto `DocumentDocument.kind`.

`schema` stays transparent to the server — it is just a front-matter key (md) or a top-level JSON/YAML key that passes the `HeaderStrategy` path unchanged.

---

## 5. Web UI

### 5.1 Editor activation

- **`kind === 'records'`** + format ∈ {md, json, yaml} → tabs `Records` (default) / `Raw`.
- Otherwise: raw editor only.

On the switch `Records → Raw` the parsed model is serialized back, the raw editor shows the canonical form. On the switch `Raw → Records` the codec re-parses the current body. The round trip is idempotent — no oscillation over the watch loop.

### 5.2 Scope of functions v1

| Feature                                | v1 | Note |
|----------------------------------------|----|-------|
| Read-only render (table)             | ✓  | Columns from `schema`, one row per record |
| Edit per cell (inline)                | ✓  | Click → edit, Enter → commit + next row, Tab → next cell |
| Add row                                | ✓  | "+ Entry" at the end, focuses the first cell |
| Delete row                             | ✓  | ✕ icon per row |
| Reorder (drag-drop) of the rows         | ✓  | Drag handle as with list, vue-draggable-plus |
| Multi-select over rows + bulk delete | ✓  | Cmd/Ctrl-click + shift-click as with list |
| Edit schema (columns)               | ✓v2| Header editor: rename, add, delete, move — see §5.6 |
| Validation per field                    | ✗  | v2 |
| Sort / filter                    | ✗  | v2 |

### 5.3 Keyboard shortcuts

| Key            | Action |
|------------------|--------|
| `Enter`          | Commit the current cell, jump to the same column of the next row (or create a new row if at the end) |
| `Tab` / `Shift+Tab` | Next / previous cell (across rows, left→right→next row) |
| `Esc`            | Cancel the current edits |
| `Backspace` (empty) | If all cells of the row are empty and backspace comes in an empty cell: delete the row, focus the previous row/column |
| `Cmd/Ctrl-Click` | Multi-select toggle per row |
| `Shift-Click`    | Range select per row |

### 5.4 Components

- `<RecordsView>` — top-level container. Gets `:doc: RecordsDocument`, emits `update:doc`. Manages:
  - local schema array (mutable copy + re-emit after mutation).
  - local items array (mutable copy + re-emit after mutation).
  - inline edit state (which cell is currently being edited).
  - multi-selection set (Set<number> of the row indices).
  - schema mode flag (see §5.6).
  - drag handler via `vue-draggable-plus`.
- The schema header shows the field names as column titles — read-only in display mode, fully editable in schema mode.
- Uses `VButton` for actions, pure Tailwind layout classes for the grid. No DaisyUI classes outside the library.

### 5.5 Visual conventions

- **Grid layout:** CSS grid with `grid-template-columns: 1.25rem repeat(<n>, minmax(8rem, 1fr)) auto;` — drag handle, n columns, action slot (delete row in display mode, "+ column" button in schema mode).
- **Schema header row:** sticky top, font-mono for field names, in schema mode with a contrasting background tint (`hsl(var(--p) / 0.06)`).
- **Empty cell:** italic gray placeholder (`—`), clickable like a filled cell.
- **Active cell:** border highlight, shadow analogous to the list editor.
- **Body in schema mode:** `opacity: 0.55 + pointer-events: none` — rows stay visible but are inert against cell edit, drag and row delete.
- **Bulk action bar:** sticky at the bottom edge, identical to the list editor (`{count} selected · Clear · Delete selected`). Hidden in schema mode.

### 5.6 Schema editor (v2)

A toggle-based mode in which the schema header row becomes an editable column bar. Reachable via the `Edit schema` button in the toolbar at the top. Implemented in `RecordsView.vue` v2.

**Operations** (all direct-apply, no separate commit step; every mutation immediately emits a fresh `RecordsDocument`):

| Operation       | UI                                          | Effect on records |
|-----------------|---------------------------------------------|--------------------|
| Rename column | Inline input per header cell, commit on `blur`/`Enter` | The value moves in every record from the old key to the new key. |
| Add column | `+` button in the action-slot column on the right | New column with default name `column_<N>` (smallest free index); every record gets `""` for the new field. |
| Delete column   | `✕` button per column                       | Schema entry removed; corresponding key deleted in every record. Disabled if only one column is left (schema must stay non-empty). |
| Move column | `←`/`→` buttons per column                | Schema index swap; record values unchanged. |

**Validation:**
- Rename to an empty string → reverted, toolbar shows an error ("Column name cannot be empty").
- Rename to a name that already belongs to another column → reverted, toolbar shows an error ("Another column is already named '<name>'").
- Delete attempt on the last column → no-op, toolbar shows an error ("A records document needs at least one column.").
- The default name generator automatically picks a free `column_<N>`, so `addColumn` never collides.

**Constraints in schema mode:**
- Cell edit (body cells) is disabled — `startEdit` is a no-op.
- Row drag is disabled (`VueDraggable :disabled="schemaMode"`).
- The row delete button disappears from the body rows.
- Multi-select / bulk bar are hidden.

**Reorder strategy**: column reorder via `←/→` instead of drag, because the header grid and the body grid columns need exactly the same positions — drag-and-drop for columns would force a layout re-sync between header and body, which the UX complexity does not justify versus the benefit.

**Renames are explicit** and not derived from a position diff: every header has an input bound to its current schema entry (`:value="field"`, `@change="renameColumn"`), so that "rename to X" and "delete + add X" stay semantically different — the first is lossless, the second loses the old values. Add/delete are separate buttons; no writing in the input triggers any add/delete logic.

---

## 6. Future (not v1, not v2)

### 6.1 Field types

The schema is extended to `[{ name: string, type: 'string'|'number'|'date'|'boolean' }]`. Type-specific inputs (date picker, number stepper, checkbox). Validation and format round trip per type. A spec point of its own — the string default in v1 is intentional so that existing records need no migration path.

### 6.2 Sorting, filtering, searching

Column headers become clickable (sort), plus a filter input per column or a global search box. Both are a UI layer that virtually projects the `items` array — the on-disk order does not change.

### 6.3 Validation rules

Per field: required, regex, min/max, enum list. The schema becomes `[{ name, type, validation? }]`. The editor shows inline errors. Comes after field types.

### 6.4 Export (CSV / TSV)

Records are close to CSV. An "Export CSV" button in the editor produces RFC-4180-compliant CSV. Optional import via file picker — the column name is matched against the schema. A spec point of its own.

### 6.5 Soft delete for columns

When deleting a column the values are discarded from every record. A safer variant would park them under `extra._removed.<oldName>` so that an undo stays possible. v2 deliberately chooses hard delete for simplicity; the v3 variant is additive.

---

## 7. Open points

- **Kind name `records` vs. `record`:** the plural matches the existing `KIND_CREATE_OPTIONS`, the singular would be more consistent with `list`/`tree`/`mindmap`/`graph`/`sheet`. The default here is plural; switching to the singular is a rename PR over `KIND_CREATE_OPTIONS` + spec file + `buildKindStub`.
- **CSV-light vs. real RFC 4180:** v1 implements quoting for comma and double quote, but **no** newlines in values. Real RFC 4180 allows embedded newlines in quoted values. For Vancetope records with multi-line texts JSON/YAML is the documented way.
- **`extra._overflow`** vs. silent drop: surplus values in Markdown are preserved. The alternative would be silent loss on saving. Preservation wins — otherwise data is lost when going back and forth through UI tabs.
- **Order of the schema fields on multiple mention** (`schema: name, email, name`): the parser takes the first occurrence and drops duplicates. The alternative would be to throw — we stay with resilient.
- **Whitespace in field names:** trimmed at comma splitting, but `"name with spaces"` as a quoted schema field? Not foreseen in v1 — field names are token-like. Sharpen on real need.
