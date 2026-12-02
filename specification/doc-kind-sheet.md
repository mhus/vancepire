# Vancetope — Document Kind `sheet`

> Specifies the **`sheet` payload** for documents that carry a 2D table with A1 cell addresses — a table with named columns and numbered rows, sparse cell storage, optionally per-cell formatting. Excel-compatible addressing. Formula strings are round-trip stable; evaluation is server-side (Apache POI) via a `$computed` overlay. Markdown is intentionally **not** supported; only JSON and YAML.
> See also: [doc-kind-records](doc-kind-records.md) | [doc-kind-graph](doc-kind-graph.md) | [web-ui](web-ui.md)

---

## 1. Purpose

Use cases: small data tables with cell references, simple calculation sheets, imported spreadsheet content from external tools, recipes or tools that produce structured numeric data.

Distinctions:
- **records**: tabular with a named schema, without cell addresses, without formulas.
- **graph**: first-class nodes + edges, no 2D grid.
- **sheet**: 2D grid with A1 addresses (`A1`, `B5`, `Z99`), sparse cells, Excel-compatible.

**Design principle:** sparse storage — only cells with content or formatting appear in the body. Mandatory per cell are only `field` (address) and `data` (content). All formatting fields are optional; resilient reading drops unknown/invalid cells with a warning instead of throwing.

**What this spec determines:**
- Cell model with `field: A1` address + `data` as a string.
- Schema list of the columns (`['A', 'B', 'C', ...]`) and optionally the row count.
- Optional per-cell formatting (`color`, `background`, `bold`, `italic`, `align`, `numberFormat`, `borders`).
- Format mapping JSON and YAML.
- Web UI activation with an HTML grid editor.
- Formula string convention (Excel subset) + server-side evaluation into a `$computed` overlay (see §4, §6).

**What it does not determine:**
- Markdown form (CSV-light would be unreadable for sparse cells; the raw editor suffices).
- A client-side formula engine (deliberately rejected — evaluation is server-authoritative, see §4).
- Multiple worksheets per document (one sheet per document; several sheets = several documents).

---

## 2. Data model

### 2.1 Cell

| Field        | Type                           | Required | Meaning                                                              |
|--------------|--------------------------------|---------|----------------------------------------------------------------------|
| `field`        | `string` (A1 address)          | **yes** | Excel standard: column letters + row number (`A1`, `B5`, `AB99`).    |
| `data`         | `string`                       | **yes** | Content of the cell. Can be a value (`"10"`, `"hello"`) or a formula (`"=A1+B1"`). |
| `color`        | `string` (HTML hex)            | no      | Font color, format as with mindmap/graph (`#rrggbb`/`#rgb`).         |
| `background`   | `string` (HTML hex)            | no      | Cell background.                                                     |
| `bold`         | `boolean`                      | no      | Bold (only `true` is written).                                       |
| `italic`       | `boolean`                      | no      | Italic (only `true` is written).                                     |
| `align`        | `string`                       | no      | Horizontal alignment: `left` \| `center` \| `right`.                 |
| `numberFormat` | `string`                       | no      | Excel number format code, e.g. `#,##0.00`, `0%`, `@` (text).         |
| `borders`      | `string`                       | no      | Cell border edges as a subset of `trbl` (top/right/bottom/left), e.g. `tb`. |

**A1 address rules:**
- Pattern: `^[A-Z]+[1-9][0-9]*$` (at least one letter, followed by a row number ≥ 1).
- Column range: `A` to `ZZ` (`A`-`Z`, then `AA`-`AZ`, ..., `ZZ`) — 702 columns max v1, sufficient.
- Row range: 1 to unbounded (limited by the UI to a default, see §5.5).
- Addresses are read case-insensitively, but written canonically in **uppercase** (`a1` → `A1`).
- Multiple occurrences of the same address: the codec throws `SheetCodecError("Duplicate cell: <addr>")`.

**Resilience on reading:**
- Cells with an invalid address (wrong pattern, empty string) are dropped with a codec warning, **not** thrown.
- Cells with a missing `data` line count as empty (`""`) — the cell is kept if it carries formatting.
- `data` is coerced to a string (number/boolean → `String(v)`, `null` → `""`).
- Unknown per-cell fields: in `cell.extra`, round-trip stable.

### 2.2 Top level

| Field    | Type                 | Required | Meaning                                                          |
|----------|----------------------|---------|------------------------------------------------------------------|
| `kind`   | `string` = `"sheet"` | yes     | For dispatcher detection (in `$meta`).                           |
| `schema` | `string[]`           | no      | Ordered list of the visible columns (`['A','B','C']`). If missing → the editor derives from the existing cells + a buffer of one empty column. |
| `rows`   | `number`             | no      | Number of visible rows. If missing → the editor derives from the highest referenced row + a buffer of one empty row. |
| `cells`  | `Cell[]`             | yes     | Sparse list of the cells carrying content or formatting. Order without semantic meaning, round-trip stable. |
| `$computed` | `object`          | no      | **Derived** overlay of the server-evaluated formula results (`computedAt` + `values[]`). **Dropped** on parsing (never part of the input model) and written exclusively by `/sheet/calc` or `sheet_calc` — see §4.1. |

**Schema rules:**
- The order is significant — it determines the column display left→right. Gaps (`['A', 'C']` without B) are allowed, the editor shows them the same way.
- On writing sorted canonically by column index? No — canonical as on disk (the user's order is preserved). The editor offers a sort button that explicitly orders columns alphabetically.

**Canonical form** (JSON):

```json
{
  "$meta": { "kind": "sheet" },
  "schema": ["A", "B", "C"],
  "rows": 5,
  "cells": [
    { "field": "A1", "data": "Item" },
    { "field": "B1", "data": "Qty" },
    { "field": "C1", "data": "Total" },
    { "field": "A2", "data": "Apples" },
    { "field": "B2", "data": "10" },
    { "field": "C2", "data": "=B2*1.5", "background": "#fef3c7" },
    { "field": "A3", "data": "Bananas" },
    { "field": "B3", "data": "5" },
    { "field": "C3", "data": "=B3*1.5", "background": "#fef3c7" }
  ]
}
```

An empty sheet (`cells: []`) is valid — the editor shows a default grid (e.g. 5×3).

---

## 3. On-disk formats

### 3.1 JSON

As the §2.2 example. **Reading rules:**
- `kind` from `$meta.kind` (with top-level fallback for legacy documents).
- Top level: `schema?`, `rows?`, `cells`. Other top-level keys → `doc.extra`.
- `cells` must be an array. Non-object entries are dropped.
- Per cell: `field` and `data` validated as in §2.1.

**Writing rules:**
- 2-space indent.
- Top-level order: `$meta`, `schema?`, `rows?`, `cells`, then pass-through; a derived `$computed` overlay (only via `/sheet/calc`) is appended last.
- Cell key order: `field`, `data`, `color?`, `background?`, `bold?`, `italic?`, `align?`, `numberFormat?`, `borders?`, then pass-through.
- Cells with only `field` and empty `data` and without formatting **are not written** — they are the UI default form, not worth persisting.
- Cells are not sorted implicitly; the round trip preserves the disk order.

### 3.2 YAML

```yaml
$meta:
  kind: sheet
schema: [A, B, C]
rows: 5
cells:
  - field: A1
    data: Item
  - field: B1
    data: Qty
  - field: C1
    data: Total
  - field: A2
    data: Apples
  - field: B2
    data: "10"
  - field: C2
    data: "=B2*1.5"
    background: "#fef3c7"
```

Single document: a top-level mapping with `$meta: { kind: sheet }` as the first key, followed by `schema`, `rows`, `cells` on the same level. Block-style mapping per cell, schema canonically as a flow sequence.

**YAML quoting note:** formula strings must be quoted, otherwise YAML interprets them as a map or reserved token (`=A1` is fine, but `=YES` would otherwise be misinterpreted as a YAML boolean). The codec quotes automatically on writing.

### 3.3 Markdown

**Deliberately not supported** — sparse cells in CSV-light would be unreadable, and a full markdown pipe table round trip with formatting is more code than value. Markdown bodies with `kind: sheet` fall back to the raw editor.

---

## 4. Server path

For pure persistence the same applies as for list/tree/records/graph: `HeaderStrategy` mirrors `kind: sheet` automatically, sparse cells and schema are transparent to storage (read through like all top-level keys). **For formula evaluation** however there is indeed a dedicated server path.

### 4.1 Formula evaluation (`$computed` overlay)

Formulas are evaluated **server-side** with Apache POI, not in the client. The result lies in a separate `$computed` overlay — the finance-style separation of source (`cell.data`) and computed value. `cell.data` stays the only truth and is never overwritten; `$computed` is purely derived.

**`SheetEvalService`** (`vance-brain/.../sheet/`) is the core engine: builds an in-memory `XSSFWorkbook` from the sparse cells, sets literals or `setCellFormula` (leading `=` cut off), evaluates and delivers a `SheetComputed`. Only formula cells (`data` begins with `=`) appear in the overlay; literals are read by the client directly from `data`. Every formula is evaluated in isolation — a broken formula degrades to an `error` value (`#DIV/0!`, `#ERROR!`, …) instead of throwing the whole recalc.

`SheetComputed` model: `computedAt` (ISO timestamp) + `values[]` each with `field`, `value` (as a string), `type` (`number`/`text`/`boolean`/`error`/`empty`), optionally `error` (error message).

### 4.2 REST routes (`/brain/{tenant}/sheet/...`)

`SheetController`:

| Route | Effect |
|-------|--------|
| `POST /brain/{tenant}/sheet/calc` | Recompute **and persist** the `$computed` overlay into the document (server-authoritative, `Action.WRITE`). |
| `GET /brain/{tenant}/sheet/snapshot` | Recompute **without** persisting (for embed reads, `Action.READ`). |
| `GET /brain/{tenant}/sheet/export` | Export as `xlsx` (default) or `csv`. |
| `POST /brain/{tenant}/sheet/import` | Import of an uploaded `xlsx`/`csv` file into the sheet (`SheetXlsxService`). |

### 4.3 LLM/agent tools

Eight `kind-sheet` tools are available to the agent (`vance-brain/.../tools/kinds/`):

| Tool | Purpose |
|------|-------|
| `sheet_set_cell` | Set a cell (content + formatting); formula = data with a leading `=`, stored verbatim. |
| `sheet_get_cell` | Read a single cell; formula cells carry the server-computed `computedValue`. |
| `sheet_get_range` | Read all filled cells of an A1 range (`A1:C3`); formula cells with `computedValue`. |
| `sheet_clear_cell` | Remove a cell (data + format). |
| `sheet_add_row` | Append a row to the visible row count. |
| `sheet_add_column` | Append the next free column letter (A→…→Z→AA). |
| `sheet_find` | Find cells whose content contains a substring (case-insensitive). |
| `sheet_calc` | **Recompute all formulas (POI) and persist the computed values** — the agent counterpart to `POST /sheet/calc`. |

`sheet_get_cell`/`sheet_get_range` compute the overlay transiently on reading (no persist); only `sheet_calc` writes it back.

---

## 5. Web UI

### 5.1 Editor activation

- **`kind === 'sheet'`** + format ∈ {json, yaml} → tabs `Sheet` (default) / `Raw`.
- **`kind === 'sheet'`** + markdown → `Raw` editor only, no sheet tab.
- Otherwise: `Raw` editor only.

### 5.2 Scope of functions v1

| Feature                                  | v1 | Note |
|------------------------------------------|----|-------|
| Render grid with column headers + row numbers | ✓ | HTML table, no external grid lib |
| Cell edit (inline, click → input)        | ✓  | Same UX as the records editor |
| Cell navigation via keyboard             | ✓  | Tab/Shift+Tab horizontal, Enter/Shift+Enter vertical |
| Add row / add column                     | ✓  | Toolbar buttons; the new column is the next free letter |
| Delete row / delete column               | ✓  | Via right-click header or toolbar |
| Cell color + background                  | ✓  | Side panel or toolbar on selection |
| Persist formula strings                  | ✓  | `=…` values are stored round-trip stable |
| **Formula evaluation**                   | ✓  | Server-side (Apache POI) via `/sheet/calc`; the editor recalcs debounced and renders the `$computed` overlay — see §4 |
| Select cell ranges                       | ✓  | Rectangle selection (`selectionRect`) for bulk format |
| Bold/italic/align/numberFormat/borders   | ✓  | Per cell via toolbar/side panel + `sheet_set_cell` |
| CSV/XLSX import/export                   | ✓  | `/sheet/export` + `/sheet/import` (`SheetXlsxService`) |
| Multiple worksheets                      | ✗  | not planned — one document = one sheet |

### 5.3 Keyboard shortcuts

| Key              | Action |
|------------------|--------|
| `Enter`          | Commit the cell, jump to the same column of the next row (or create a row at the end) |
| `Tab` / `Shift+Tab` | Next / previous cell (left→right→next row, with wrap at the end) |
| `Esc`            | Cancel the current edit |
| `Backspace` (empty) | If the cell is empty, the codec drops it — no "delete row" effect |

### 5.4 Components

- `<SheetView>` — top-level container. Gets `:doc: SheetDocument`, emits `update:doc`.
  - Holds local, mutable copies of `cells`, `schema`, `rows`.
  - Computes the displayed grid: `schema.length` columns × `rows` rows. Cells are resolved via a map lookup `cellsByAddress: Map<string, SheetCell>`.
  - Inline edit via `<input type="text">` per selected cell.
  - Add row appends a row at the end (`rows++`); add column appends the next free letter (`A`, `B`, … `Z`, `AA`, `AB`, …).
  - Delete row deletes all cells of this row + decrements `rows`. Delete column likewise with the column letter.
  - Side panel (or toolbar menu) for cell format: color and background picker.

### 5.5 Visual conventions

- **Grid layout:** CSS grid `grid-template-columns: 2.5rem repeat(<n>, minmax(6rem, 1fr));` — row number column on the left, then N columns. Header row with column letters at the top.
- **Default size:** 5 rows × 3 columns for an empty sheet.
- **Sticky header:** column headers (`A`, `B`, `C`) and row number column sticky on scrolling.
- **Active cell:** border highlight in primary, shadow.
- **Cell with formula:** a subtle indicator (e.g. a left stroke in primary `box-shadow: inset 2px 0 0 hsl(var(--p))`) so that the user recognizes formula cells; on edit the formula string appears.
- **Formula render:** formula cells show the evaluated value from the `$computed` overlay; on edit the formula string (`=B2*1.5`) appears. Without a persisted overlay (e.g. an embed without doc identity → no `/sheet/calc`) the cell falls back to the last known computed value or the formula text.

---

## 6. Formula evaluation — model & state

The evaluation runs **server-side** (Apache POI, `SheetEvalService`), not in the client — an early considered HyperFormula client approach was rejected in favor of the server-authoritative variant (one truth, no dual-engine drift). The wire path is in §4.

**No** artificial function subset is enforced — POI's formula evaluator covers the full Excel function pool (arithmetic `+ - * / ^ %`, cell/range refs `A1`, `A1:B5`, `A:A`, `1:1`, `SUM`/`AVERAGE`/`MIN`/`MAX`/`COUNT`/`IF`/`AND`/`OR`/`NOT`/`CONCAT`/`LEN`/`UPPER`/`LOWER`/`ROUND`/`INT`/`MOD` and far beyond). Array formulas, external refs and custom functions remain unsupported — what POI cannot evaluate degrades to an `error` value.

**Use cases:** recipes or tools that take a sheet as a structured calculation template — the server puts user inputs into source cells, calls `sheet_calc` and reads the result cells from the `$computed` overlay.

Also implemented (formerly marked as future): **cell range selection** with bulk format (§5.2), **extended per-cell formatting** (`bold`/`italic`/`align`/`numberFormat`/`borders`, §2.1) and **XLSX/CSV import/export** (§4.2).

### 6.1 Still open: more columns

ZZ → 702 columns suffices currently. If realistic use cases exceed that, the codec can be extended to the `AAA` form (`AAA`-`ZZZ` = 18,278 columns max). A pure address parser extension.

---

## 7. Open points

- **Default grid size** for an empty sheet: 5×3 vs. 10×5? Depends on the aspect ratio of the editor. v1: 5×3, can be adjusted.
- **Cell value data type:** v1 stores everything as a string. That makes JSON unwieldy (`"data": "10"` instead of `"data": 10`). Trade-off: with number storage the codec would have to do number/string coercion on every edit, and formulas (`"=A1*2"`) are strings anyway — a mixed type gets ugly. v1 string-only is pragmatic; v2 with a real type system (see §6.4) can introduce data types formally.
- **Formula quoting in YAML**: the codec quotes automatically on writing (`data: "=A1*2"`). On reading the value is coerced to a string even if it was written without quotes (`data: =A1*2` would be parsed by YAML as a string, provided the `=` is not a reserved indicator token at that place).
- **Consistency of schema/rows with the cells:** what happens if `schema: ['A', 'B']` is set, but `cells` contains an entry with `field: C5`? v1: the cell is kept in the body (round-trip stable), but not displayed in the editor — the user sees only columns A and B. As soon as they add column C via "Add column", the cell appears. The codec warning is optional.
- **Performance on large sheets:** a custom HTML table is fine up to ~1000 cells. Beyond 1000 virtualization becomes necessary — then a switch to `revogrid` or similar is due. Until then v1 suffices.
