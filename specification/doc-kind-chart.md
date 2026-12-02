# Vancetope — Document Kind `chart`

> Specifies the **`chart` payload** for documents that carry one or more data series with chart-rendering metadata. **One kind for all chart types** — the variant (`line`, `bar`, `candlestick`, …) is a discriminator inside the document, not a separate kind. Only JSON and YAML; Markdown is intentionally not supported.
> See also: [doc-kind-graph](doc-kind-graph.md) | [doc-kind-records](doc-kind-records.md) | [doc-kind-sheet](doc-kind-sheet.md) | [web-ui](web-ui.md)

---

## 1. Purpose

Use cases: time-series charts (line/area), comparison charts (bar), distributions (pie/donut), correlations (scatter), financial/OHLC data (candlestick), density visualizations (heatmap). Embedded in reports, delivered as worker output, maintained manually in a project doc pool.

Distinctions:
- **records**: tabular without visualization. If the table is to get a chart, the chart lives as a `kind: chart` document of its own that refers to the records or duplicates the values.
- **sheet**: 2D sheet with formulas, not meant for visualization.
- **graph**: nodes + edges, no numeric data diagram.
- **data**: structureless storage. Whoever wants a chart takes **this** kind and not `data` with ad-hoc structure.

**Design principle — one kind, many chart types.** All data diagrams share the same document shape (axes, series, title, legend). The concrete type is a field (`chart.chartType`), not a kind of its own. Rationale: the data model is almost identical across the types; a user who switches a line chart to bar changes one field — no kind change, no file change. Established libraries (ECharts, Plotly, Vega) do it the same way.

**Design principle — a lean schema of our own, ECharts option as an escape hatch.** We define in `vance-api` a mini schema of our own (10-12 fields) that the Vancetope face renderer maps onto the ECharts option. Rationale:
- The Grafana spec is coupled to panel datasources — we have static document content, no pull query.
- Vega-Lite is academically clean, but too unwieldy for LLM generation (grammar-of-graphics concepts make clean YAML generation harder).
- The raw ECharts option is too library-specific and verbose (~50 fields); on a library change we do not want to have to rewrite all docs.
- A schema of our own covers 80% of the use cases and is AI-friendly; power users get `echartsOptionOverride` as a deep-merge slot.

**What this spec determines:**
- Top-level block `chart` with `chartType` and display metadata.
- Axis model (`xAxis`, `yAxis`).
- Series model with discriminator `chartType` (document-level; v2 allows per-series override).
- Data point shapes per chart type — a closed table.
- Format mapping JSON and YAML — no Markdown.
- Web UI activation with Apache ECharts as renderer.
- Escape hatch `echartsOptionOverride` for power users.

**What it does not determine:**
- Markdown form. Deliberately out — chart data as CSV-light would be readable, but axis/series configuration would not. Documents with `kind: chart` + Markdown get only the raw editor.
- Datasource bindings (live pull from records, SQL queries, external APIs). v1 is static; documents carry their data inline. Live bindings are §6.
- Interactive chart features (cross-filter, brush selection, drilldown). v1 is display-only with tooltip + dataZoom for time series.
- Per-document theming beyond colors per series. The theme comes from the DaisyUI layer.
- Chart composition (several charts in one document). One document = one chart. Several charts = several documents.

---

## 2. Data model

### 2.1 Top level

| Field              | Type                          | Required | Meaning                                                            |
|-------------------|------------------------------|---------|----------------------------------------------------------------------|
| `kind`            | `string` = `"chart"`         | yes      | For dispatcher detection.                                        |
| `chart`           | `ChartHeader`                | yes      | Chart metadata (type, title, legend, theme hints).                  |
| `xAxis`           | `Axis`                       | no    | X axis. Default `{ type: 'category' }`. Ignored for pie/donut.   |
| `yAxis`           | `Axis`                       | no    | Y axis. Default `{ type: 'value' }`. Ignored for pie/donut.      |
| `series`          | `Series[]`                   | yes      | At least one series. The data point shape depends on `chartType`.    |
| `echartsOptionOverride` | `object`               | no    | Raw ECharts option, deep-merged onto the generated option (escape hatch). |

Unknown top-level keys stay in `doc.extra` and are re-emitted verbatim on writing (analogous to all other kinds).

### 2.2 ChartHeader

| Field         | Type                         | Required | Meaning                                                                                  |
|--------------|-----------------------------|---------|--------------------------------------------------------------------------------------------|
| `chartType`  | `enum`                      | **yes**  | One of `line`, `bar`, `area`, `scatter`, `pie`, `donut`, `candlestick`, `heatmap`.       |
| `title`      | `string`                    | no    | Display title above the chart.                                                              |
| `subtitle`   | `string`                    | no    | Second line under the title, rendered smaller.                                           |
| `legend`     | `boolean`                   | no    | Default `true`. Switches the legend on/off.                                              |
| `stacked`    | `boolean`                   | no    | Default `false`. Relevant only for `bar`/`area`/`line` — series are stacked.           |
| `smooth`     | `boolean`                   | no    | Default `false`. Only for `line`/`area` — cubic spline interpolation instead of polyline.     |

### 2.3 Axis

| Field    | Type                                           | Required | Meaning                                                                              |
|---------|-----------------------------------------------|---------|----------------------------------------------------------------------------------------|
| `type`  | `enum` `category` \| `value` \| `time` \| `log` | no  | Default `category` for `xAxis`, `value` for `yAxis`.                                  |
| `label` | `string`                                      | no    | Axis label.                                                                    |
| `min`   | `number`                                      | no    | Forces the lower bound (otherwise auto).                                               |
| `max`   | `number`                                      | no    | Forces the upper bound (otherwise auto).                                               |
| `categories` | `string[]`                               | (see below)  | Only for `type: category` — explicit category order. Without it the renderer derives the tick list from the data points of the **first series**. |

The axis field list is **closed**: the codec reads exclusively `type`, `label`, `min`, `max`, `categories`. Unknown axis keys do **not** land in `extra`, but are discarded — an `xAxis.name` or `axisLabel` written out of ECharts habit thus silently disappears (no codec error, no render). Raw ECharts axis options belong in `echartsOptionOverride`.

`categories` is **mandatory as soon as several series on a category axis do not share the same `x` set**: since the tick list otherwise comes only from the first series, points of later series with an `x` missing there have no slot on the axis and do not render — without a codec error. In that case list all `x` values of all series in character order and set `stacked: true` so that per category one bar stands across the full slot width instead of spreading over all series.

`type: time` interprets the X values of the data points as ISO 8601 strings or Unix millis. `type: log` needs positive values; for negatives codec warning + fallback to `value`.

### 2.4 Series

| Field    | Type                | Required | Meaning                                                                                      |
|---------|--------------------|---------|------------------------------------------------------------------------------------------------|
| `name`  | `string`           | **yes**  | Display name in the legend and the tooltip. Unique per document.                            |
| `color` | `string` (HTML hex)| no    | Color of the series. Missing → ECharts theme palette.                                                |
| `data`  | `DataPoint[]`      | **yes**  | At least one data point. Shape depends on `chart.chartType` — see §2.5.                  |

Per-series override of the `chartType` (mixed types like line-on-bar) is v2 — see §6.

### 2.5 Data point shapes per chart type

| `chartType`     | Object form                                          | Tuple form (alternative)            |
|-----------------|------------------------------------------------------|------------------------------------|
| `line` / `bar` / `area` | `{ x: string\|number, y: number }`           | `[x, y]`                           |
| `scatter`       | `{ x: number, y: number, size?: number }`            | `[x, y]` or `[x, y, size]`       |
| `pie` / `donut` | `{ name: string, value: number, color?: string }`    | —                                  |
| `candlestick`   | `{ t: string\|number, o: number, h: number, l: number, c: number, v?: number }` | `[t, o, h, l, c]` or `[t, o, h, l, c, v]` |
| `heatmap`       | `{ x: string\|number, y: string\|number, v: number }` | `[x, y, v]`                       |

**Rules:**
- Both forms are equivalent in the codec. On reading, tuple-form points are normalized internally to object form; on writing the form in which the data point came in wins (round-trip stable per point). Mixed within a series is allowed.
- `chartType` and the `data` shape must match. Mismatch (e.g. `chartType: candlestick` with `{x, y}` points) → `ChartCodecError("Data shape does not match chartType: <type>")` on parse.
- `pie`/`donut` have **no** axis semantics; `xAxis`/`yAxis` are ignored (the codec drops with warnings).
- For `time` axes: `x`/`t` is an ISO 8601 string (`2024-01-02` or `2024-01-02T15:30:00Z`) or Unix millis (`1704153600000`). Inconsistent types within a series → codec warning, fallback to string sort.

### 2.6 Canonical form (JSON)

```json
{
  "$meta": { "kind": "chart" },
  "chart": {
    "chartType": "line",
    "title": "Daily Active Users",
    "legend": true,
    "smooth": true
  },
  "xAxis": { "type": "time", "label": "Date" },
  "yAxis": { "type": "value", "label": "DAU" },
  "series": [
    {
      "name": "Web",
      "color": "#3b82f6",
      "data": [
        { "x": "2024-01-01", "y": 1200 },
        { "x": "2024-01-02", "y": 1340 },
        { "x": "2024-01-03", "y": 1280 }
      ]
    },
    {
      "name": "Mobile",
      "color": "#10b981",
      "data": [
        ["2024-01-01", 800],
        ["2024-01-02", 920],
        ["2024-01-03", 1010]
      ]
    }
  ]
}
```

**Header convention per format:** identical to [doc-kind-graph](doc-kind-graph.md) — both JSON and YAML carry `kind` in a `$meta` mapping at the top level. Structured top-level objects (`chart`, `xAxis`, `yAxis`, `series`) stay outside `$meta`.

---

## 3. On-disk formats

### 3.1 JSON

See §2.6 for the canonical form.

**Reading rules:**
- `kind` from `$meta.kind` (with a top-level fallback for legacy documents).
- Top-level keys `chart`, `xAxis?`, `yAxis?`, `series`, `echartsOptionOverride?`. Other keys (besides `$meta`) → `doc.extra`.
- `chart.chartType` is mandatory and must be from the enum; otherwise codec error.
- `series` must be an array of objects with at least one entry. Per series `name` and `data` are mandatory; without them entries are dropped.
- Data points: per series the shape is validated against `chartType` (see §2.5). Individual malformed points are dropped with a codec warning; the series survives if at least one point remains valid.
- `echartsOptionOverride` is **not** parse-validated; whatever is in it is fed directly into ECharts at render (`merge` strategy). The document owner bears the responsibility for valid ECharts options.

**Writing rules:**
- 2-space indent.
- Top-level order: `$meta`, `chart`, `xAxis`, `yAxis`, `series`, `echartsOptionOverride`, then `extra` pass-through.
- Series key order: `name`, `color?`, `data`, then unknown pass-through keys.
- Data points: per point the input form (object or tuple) wins. On code modification (e.g. a new point inserted from the UI) object form is used.
- Fields that are not set are dropped (no writing of `null`).

### 3.2 YAML

```yaml
$meta:
  kind: chart
chart:
  chartType: candlestick
  title: AAPL 2024
xAxis:
  type: time
  label: Date
yAxis:
  type: value
  label: USD
series:
  - name: AAPL
    data:
      - { t: 2024-01-02, o: 187.15, h: 188.44, l: 183.89, c: 185.64, v: 82488700 }
      - { t: 2024-01-03, o: 184.22, h: 185.88, l: 183.43, c: 184.25, v: 58414500 }
      - [2024-01-04, 182.15, 183.09, 180.88, 181.91, 71983600]
```

Single document: a top-level mapping with `$meta: { kind: chart }` as the first key, followed by `chart`, `xAxis?`, `yAxis?`, `series`, `echartsOptionOverride?` on the same level. Block style for top-level structures, flow style allowed for compact data points (see the example above).

### 3.3 Markdown

**Deliberately not supported.** Markdown bodies with `kind: chart` are rejected by the codec; the web UI offers **only the raw editor** and no chart tab. Rationale in §1 under "What it does not determine".

---

## 4. Server path

Like graph/data/sheet: **no endpoint of its own**, no server-side chart parser/renderer. The editor loads via `GET /documents/{id}`, parses in the browser, writes back via `PUT /documents/{id}`. `HeaderStrategy` mirrors `kind: chart` onto `DocumentDocument.kind` automatically.

Server-side rendering (e.g. PNG export for reports) is not v1 — see §6.

The `chart`/`xAxis`/`yAxis`/`series` blocks are transparent to the server; it sees them like all top-level JSON/YAML keys.

---

## 5. Web UI

### 5.1 Editor activation

- **`kind === 'chart'`** + format ∈ {json, yaml} → tabs `Chart` (default) / `Raw`.
- **`kind === 'chart'`** + Markdown → only the `Raw` editor, no chart tab.
- Otherwise: only the `Raw` editor.

On the switch `Chart → Raw` the parsed model is serialized back; on the switch `Raw → Chart` the codec re-parses the current body. The round trip is idempotent. On a parse error the chart tab shows a focused error card (same style as [doc-kind-data §5.5](doc-kind-data.md)).

### 5.2 Library

**Apache ECharts** (`echarts`, MIT, ~1 MB minified with a tree-shakable v5 import):
- **Native candlestick** (`series.type: 'candlestick'`) incl. OHLC tooltip; volume overlay as a second series feasible.
- All v1 chart types out of the box: line, bar, area (`line` + `areaStyle`), scatter, pie, candlestick, heatmap.
- Declarative option object — clean mapping from the Vancetope chart schema.
- Pan/zoom (`dataZoom` component), tooltip, legend built in.
- DaisyUI theme integration via CSS variables (background/text colors from `--b1`/`--bc`).

**No Vue wrapper** (`vue-echarts`): a direct `echarts.init()` call on a DOM ref suffices for v1 and avoids an additional library with its own release cadence. In `<script setup>` ECharts is initialized on `onMounted`, disposed on `onBeforeUnmount`.

Alternatives weighed and rejected:
- **Chart.js**: candlestick only via an external plugin (`chartjs-chart-financial`), insufficiently maintained.
- **Plotly.js**: ~3 MB bundle, a lot of overhead for our use cases.
- **Vega-Lite**: a nice standard, but candlestick requires manual layer construction — bad for LLM-generated charts.
- **Lightweight Charts** (TradingView): great for OHLC, but only financial charts.

### 5.3 Scope of functions v1

| Feature                              | v1  | Note |
|--------------------------------------|-----|-------|
| Render all v1 chart types          | ✓   | line, bar, area, scatter, pie, donut, candlestick, heatmap |
| Tooltip on hover                    | ✓   | ECharts standard, formatted per chart type |
| Toggle legend                      | ✓   | Click on a legend entry hides the series |
| Pan/zoom on time axis               | ✓   | `dataZoom` slider under the chart for `xAxis.type === 'time'` |
| Theme hook onto DaisyUI               | ✓   | Background/text from CSS variables |
| Side panel: change chart type       | ✓   | Dropdown in the toolbar (line/bar/area/…) — writes `chart.chartType` |
| Side panel: title, legend, stacked  | ✓   | Inputs in the toolbar |
| Side panel: change axis type      | ✓   | xAxis/yAxis `type` dropdown |
| Per-series color picker              | ✓   | HTML5 `<input type="color">` |
| `echartsOptionOverride` editor       | ✓   | Mini JSON textarea in the toolbar (power user) |
| Edit data points in the UI           | ◯   | best effort: for pie/bar an add-row dialog; for time series editing via the raw tab |
| Live data binding (records / SQL)    | ✗   | v2, see §6 |
| Server-side PNG export               | ✗   | v2 |
| Cross-chart brush / drilldown        | ✗   | v3 |

(◯) = best effort, not fully as spec'd

### 5.4 Components

- `<ChartView>` — top level. Gets `:doc: ChartDocument`, emits `update:doc`.
  - Holds a local, mutable copy of `chart`/`xAxis`/`yAxis`/`series`.
  - Maps the Vancetope schema → ECharts option via `chartSchemaToEChartsOption(doc)` (pure function in `@vance/shared/chart`).
  - Initializes ECharts in `onMounted`, calls `chart.setOption(option, true)` on schema change, disposes in `onBeforeUnmount`.
  - Merges `echartsOptionOverride` via `lodash.merge` over the generated option (document override wins).
  - Side panel on the right: global chart properties (type, title, legend, axes); on series selection (click on the legend) color + name editable.
  - Toolbar at the top: `+ Datapoint` (for pie/bar), `+ Series`, `Reset Zoom`, hint at the raw tab for complex edits.

- `<ChartTypePicker>` — dropdown with icon buttons per chart type, switches `chart.chartType`. On the switch the data points are validated against the new shape; if they do not fit, a warning dialog shows the incompatibility and offers "Delete data, change type" vs. "cancel".

### 5.5 Visual conventions

- The chart container fills the editor content at 65 vh / min. 420 px height (analogous to mindmap/graph).
- Default theme: ECharts with dynamically computed colors from DaisyUI CSS variables — background `hsl(var(--b1))`, text `hsl(var(--bc))`, grid lines `hsl(var(--bc) / 0.1)`.
- Series default palette: ECharts standard, overridden per series via the `color` field.
- Side panel on the right (or below on narrow viewports): properties, divided into sections "Chart", "X-Axis", "Y-Axis", "Series".
- Toolbar at the top: chart type picker, "Reset Zoom", hint text with an operating cheat sheet.

### 5.6 Changing the chart type

Data point shapes differ per chart type (§2.5). On a switch via the side panel `<ChartView>` checks:

1. Are the existing data points **compatible** with the new type?
   - `line` ↔ `bar` ↔ `area` ↔ `scatter` → yes, all share `{x, y}`.
   - `pie` ↔ `donut` → yes, both use `{name, value}`.
   - Switch between the groups → **no** (e.g. line → pie needs different data points).
2. On incompatibility: a modal with two options — "Discard data and change type" or "Cancel". No auto-mapping (e.g. line → pie would guess `{name=x, value=y}` — error-prone and degrades the LLM training signal).

---

## 6. Future (not v1)

### 6.1 Live data binding

`series.data` becomes `series.dataRef: { document: <docId>, query: <path> }` — the renderer loads another document at render time (e.g. a `kind: records`) and projects it onto the data points. Thus the chart lives on the source data and does not have to be updated manually when data changes. A spec point of its own, because the query language (JSONPath? jq subset? records column selector?) and caching/refresh semantics have to be clarified.

### 6.2 Per-series chart type (mixed charts)

`series[i].chartType` overrides the document-level `chart.chartType` for this one series. Use case: volume bar under candlestick, line trend over bar comparison. A v2 extension; v1 requires only the document-level field, because 80% of charts are of a single type.

### 6.3 Server-side rendering (PNG/SVG export)

For reports, email embedding, external linking. ECharts can be rendered on the server via node-canvas (`echarts-server-renderer` or similar). A spec point of its own, because the server pipeline (`vance-brain`) so far has no browser libraries and either a Node sidecar or a JVM-based renderer (JFreeChart?) would have to be added.

### 6.4 Additional chart types

- **Radar** — same shape-switch effort as pie/heatmap; comes when a use case appears.
- **Boxplot** — 5-number summary per data point, ECharts supports it natively.
- **Treemap** / **Sankey** — tree or node-link structure, a different data point shape (recursive / nodes+edges). Worth considering: whether Sankey should not rather live in `kind: graph` with a Sankey render variant.
- **Gauge** / **Funnel** — rare, later.

### 6.5 Annotations and markers

`markPoint`/`markLine` on a series — e.g. "release date as a vertical line", "min/max markers". ECharts supports that natively; only a schema extension in the Vancetope schema is needed.

### 6.6 Recipe tool: chart_create

A `chart_create(documentName, chartType, series)` tool for workers that creates a chart as a document from within the recipe. Today workers can do that via `doc_write(kind="chart", …)` with a YAML body, but a typed tool would be more LLM-friendly. Follows the pattern of the existing `doc_write` routine.

---

## 7. Open points

- **Default format on creation:** `.json` or `.yaml`? Proposal YAML — consistent with `data`/`graph`, more compact, reliably generated by LLMs.
- **Tuple form vs. object form as default on UI insert:** if the user adds a data point via the UI, the codec writes object form (more readable). With large datasets (e.g. > 200 points) tuple form would be more compact — the UI could switch automatically above a threshold. v1: always object form on UI insert; LLM output with tuple form is preserved.
- **`echartsOptionOverride` validation:** raw ECharts options are fed at render time; typos lead to silent render defects, not codec errors. Acceptable as an escape hatch — whoever uses it knows what they are doing. An optional lint warning in the side panel is polish.
- **Bundle size:** ECharts tree-shakable with v5 modular import (~600 KB for our chart set) — vs. full build ~1.1 MB. We import modularly (`echarts/core` + specific charts and components). Lazy loading of `<ChartView>` analogous to `<MindmapView>`/`<GraphView>` is v1.
- **Time format ambiguity:** `2024-01-02` (date only) vs. `2024-01-02T15:30:00Z` (datetime). ECharts handles both; the codec does not normalize. If LLMs mix, the tooltip format string can look inconsistent — a polish point.
- **Incompatible chart type switch:** the current solution demands "discard data or cancel". Smarter would be a "transform data if possible" mode (e.g. line → pie aggregates over the X axis), but that opens aggregation-logic complexity that need not be in v1.
