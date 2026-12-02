# Vancetope — Document Kind `graph`

> Specifies the **`graph` payload** for documents that carry a (typically directed) graph: top-level `nodes` and `edges` arrays where edges are first-class entities with their own metadata. Layout matches the convention used by Cytoscape, GraphML/GEXF, vue-flow internally, and the JSON Graph Spec. Markdown is intentionally **not** supported on disk; only JSON and YAML.
> See also: [doc-kind-records](doc-kind-records.md) | [doc-kind-mindmap](doc-kind-mindmap.md) | [web-ui](web-ui.md)

---

## 1. Purpose

Use cases: dependency graphs, concept maps with real cross-links, small state machines, roadmap diagrams, anything where nodes are **m:n linked** and do not fit into a tree hierarchy.

Distinctions:
- **records**: tabular, without connections between rows.
- **tree**: strictly hierarchical, every node has exactly one parent.
- **mindmap**: a special case of tree with a different renderer.
- **graph**: nodes + free edges between them, directed or not. The layout is computed by the editor (or fixed by the user via drag).

**Design principle:** node IDs and edge structure are the center. Edges are **first-class entities** on the top level (not as a sub-field on the node) — the same convention as Cytoscape, vue-flow, GraphML. This makes edge metadata (label, color, later style/weight) cleanly encapsulable, multi-graphs and self-loops are naturally representable in the schema. Visual metadata (`label`, `color`, `position`) is all optional — a graph with only `nodes: [{ id }]` is valid.

**What this spec determines:**
- Node model (id, label?, color?, position?).
- Edge model as a top-level array (id?, source, target, label?, color?).
- Top-level block `graph: { directed }`.
- Format mapping JSON and YAML — no markdown.
- Web UI activation with `vue-flow` as renderer + editor.
- Backward-compat rule for legacy documents with `node.edges: string[]`.

**What it does not determine:**
- Markdown form. Deliberately out — edges + position tuples + color in CSV-light would be unreadable and round-trip fragile. Markdown bodies with `kind: graph` fall back to the raw editor.
- Per-edge metadata (label, color, style). In v1 edges are pure ID references. Extensible, see §6.
- Per-edge direction. Directedness is document-level (`graph.directed`), applies uniformly to all edges. Mixed-direction graphs are rare enough that v1 does not pay complexity for them.
- Graph algorithms (shortest path, cycle detection, etc.). A pure data/edit layer; analysis is a separate spec point.

---

## 2. Node and edge model

### 2.1 Node

| Field      | Type                           | Required | Meaning                                                                   |
|------------|--------------------------------|---------|---------------------------------------------------------------------------|
| `id`       | `string`                       | **yes** | Unique, stable identifier. A duplicate is an error.                       |
| `label`    | `string`                       | no      | Display name. If missing, the editor renders the `id`.                    |
| `color`    | `string` (HTML hex)            | no      | Node background/border. Format as with mindmap (`#rrggbb`/`#rgb`).        |
| `position` | `{ x: number, y: number }`     | no      | Persisted layout coordinates. Missing → auto layout on the first render.  |

**ID rules:**
- Mandatory and non-empty (after trim).
- Unique in the document — the codec throws `GraphCodecError("Duplicate node id: <id>")` on parse if two nodes carry the same ID.
- Can contain letters, digits, `-`, `_`, `.`; technically however everything is allowed that JSON/YAML carries as a string. Recommendation: kebab-case or snake_case, not mandatory.
- On rename in the UI (see §5.4): every edge that had the old ID as `source` or `target` is redirected to the new one.

**Resilience on reading (nodes):**
- Position missing or non-numeric: auto layout, no throw.
- Color in an unknown format: the codec normalizes as with mindmap.
- Unknown per-node fields: stay in `node.extra`.

### 2.2 Edge

| Field    | Type               | Required | Meaning                                                                                |
|----------|--------------------|---------|----------------------------------------------------------------------------------------|
| `source` | `string`           | **yes** | ID of a node — the starting node of the edge.                                          |
| `target` | `string`           | **yes** | ID of a node — the target node. With `directed: true` the arrow points here.           |
| `id`     | `string`           | no      | Stable edge ID. If missing → the renderer/editor synthesizes `<source>-><target>` as a key; the `id` field stays absent on disk. |
| `label`  | `string`           | no      | Display text on the edge (vue-flow renders it at the middle of the line).              |
| `color`  | `string` (HTML hex)| no      | Stroke color; the default is vue-flow's theme color.                                   |

**Edge rules:**
- `source`/`target` must point to existing node IDs. An edge with an unknown ID is kept in the document (round-trip stable), but not rendered by the editor — this avoids data loss when accidentally deleting a target node; as soon as the node returns, the edge is visible again.
- **Self-loops** (`source === target`) are allowed in the schema. The v1 editor blocks them on manual connecting via `onConnect`, but existing self-loops in the document are rendered.
- **Multi-graphs** (several edges between the same pair) are allowed by the schema as soon as `id` is set explicitly; without `id` the editor blocks duplicates (same `source`+`target`).
- Unknown per-edge fields: stay in `edge.extra`, round-trip stable.

### 2.3 Top level

| Field             | Type                            | Required | Meaning                                                                    |
|-------------------|---------------------------------|---------|----------------------------------------------------------------------------|
| `kind`            | `string` = `"graph"`            | yes     | For dispatcher detection.                                                  |
| `graph.directed`  | `boolean`                       | no      | Default `true`. Determines whether the renderer shows arrowheads.          |
| `nodes`           | `Node[]`                        | yes     | List of all nodes. Order without semantic meaning, round-trip stable.      |
| `edges`           | `Edge[]`                        | no      | List of all edges. Missing / empty = isolated nodes.                       |

Unknown top-level keys stay in `doc.extra` and are re-emitted verbatim on writing.

### 2.4 Backward compat: legacy `node.edges`

Earlier versions of this spec held edges as `string[]` directly on the node. The codec continues to read this old format and automatically lifts the entries into the top-level `edges` array (each string becomes `{ source: <node.id>, target: <string>, extra: {} }`). On writing only the new format is produced; a single save suffices for migration. Existing top-level `edges` entries win over legacy `node.edges` on conflict.

**Canonical form** (JSON):

```json
{
  "$meta": { "kind": "graph" },
  "graph": { "directed": true },
  "nodes": [
    { "id": "alice", "label": "Alice", "color": "#3b82f6", "position": { "x": 100, "y": 50 } },
    { "id": "bob",   "label": "Bob" },
    { "id": "carol" }
  ],
  "edges": [
    { "source": "alice", "target": "bob",   "label": "depends-on" },
    { "source": "alice", "target": "carol", "color": "#888" },
    { "source": "bob",   "target": "carol" }
  ]
}
```

**Header convention per format:** identical to [doc-kind-items](doc-kind-items.md) — both JSON and YAML carry `kind` in a `$meta` mapping at the top level. `graph: { directed }` stays as a structured top-level object outside `$meta` (a nested object would be filtered by `JsonHeaderStrategy`/`YamlHeaderStrategy` anyway).

---

## 3. On-disk formats

### 3.1 JSON

```json
{
  "$meta": { "kind": "graph" },
  "graph": { "directed": true },
  "nodes": [
    { "id": "alice", "label": "Alice" },
    { "id": "bob",   "label": "Bob" }
  ],
  "edges": [
    { "source": "alice", "target": "bob" }
  ]
}
```

**Reading rules:**
- `kind` from `$meta.kind` (with a top-level fallback for legacy documents).
- Top-level keys `graph?`, `nodes`, `edges?`. Other keys (besides `$meta`) → `doc.extra`.
- `nodes` must be an array. Non-object entries are dropped (resilience).
- Per node: `id` is mandatory (non-empty string); if it is missing, the node is dropped with a codec warning.
- `edges` is an array of objects. `source` and `target` (strings) are mandatory; without them entries are dropped. Optional: `id`, `label`, `color`, plus arbitrary pass-through fields.
- Backward compat: legacy `node.edges: string[]` is automatically promoted into top-level edges on reading (see §2.4).

**Writing rules:**
- 2-space indent.
- Top-level order: `$meta`, `graph`, `nodes`, `edges`, then `extra` pass-through.
- Node key order: `id`, `label`, `color`, `position`, then unknown pass-through keys.
- Edge key order: `id?`, `source`, `target`, `label?`, `color?`, then unknown pass-through.
- Fields that are not set are dropped (no writing of `null`). Synthetic edge IDs (`<source>-><target>`) are **not** written to disk — `id` appears only if the user set it explicitly.
- `position` is emitted only if both axes are numbers.

### 3.2 YAML

```yaml
$meta:
  kind: graph
graph:
  directed: true
nodes:
  - id: alice
    label: Alice
  - id: bob
    label: Bob
edges:
  - source: alice
    target: bob
```

Single document: a top-level mapping with `$meta: { kind: graph }` as the first key, followed by `graph: { directed }`, the `nodes` array and the `edges` array on the same level. Block-style mapping per node and edge.

### 3.3 Markdown

**Deliberately not supported.** Markdown bodies with `kind: graph` are rejected by the codec; the web UI offers **only the raw editor** and no graph tab. Whoever needs a graph in markdown changes the mime type of their document to `application/json` or `application/yaml` and converts the body.

Rationale in §1 under "What it does not determine".

---

## 4. Server path

Like list/tree/records: **no endpoint of its own**, no server-side graph parser. The editor loads via `GET /documents/{id}`, parses in the browser, writes back via `PUT /documents/{id}`. `HeaderStrategy` automatically mirrors `kind: graph` onto `DocumentDocument.kind`.

The `graph:` block and the `nodes` array are transparent to the server — it sees them like all top-level JSON/YAML keys.

---

## 5. Web UI

### 5.1 Editor activation

- **`kind === 'graph'`** + format ∈ {json, yaml} → tabs `Graph` (default) / `Raw`.
- **`kind === 'graph'`** + markdown → `Raw` editor only, no graph tab.
- Otherwise: `Raw` editor only as before.

On the switch `Graph → Raw` the parsed model is serialized back; on the switch `Raw → Graph` the codec re-parses the current body. The round trip is idempotent.

### 5.1a Inline and embedded modes

`<GraphView>` has a `mode` prop with three values — `editor` (default, fully editable), `inline` (read-only, from a fence body) and `embedded` (read-only, from a loaded document). Spec analogous to the mindmap/chart view.

- **Inline** (a ` ```graph` fence in the chat): the `content` prop carries the body. The parser decides by the first non-whitespace char: `{` → JSON, otherwise → YAML. Failures silently fall back to an empty graph — `console.warn` with the original error.
- **Embedded** (a `vance:` link to a graph document): `document.inlineText` is parsed with the document MIME type (default: `application/json`).

In non-editor mode:
- Toolbar, side panel and empty-selection hint are hidden.
- `nodes-draggable`, `nodes-connectable`, `elements-selectable`, `edges-updatable` are pinned to `false` — vue-flow ignores user interaction except pan/zoom.
- `onNodesChange`/`onEdgesChange`/`onConnect`/`onKeyDown` are inert via an `isEditor.value` guard; defensive protection against vue-flow-internal re-layout events.
- `emitDoc()` and `toggleDirected()` are no-ops — nothing is returned.
- Canvas height `22 rem` (min `16 rem`) instead of 65 vh — more compact for the chat viewport.

**Auto layout in read-only mode:** if **no** node carries a `position` (typical for LLM-emitted inline graphs), Dagre runs once in a `computed` (`layoutPositions`) and delivers a `Map<nodeId, {x,y}>`. `vfNodes` takes in this order: `node.position` → `layoutPositions.get(id)` → grid fallback. As soon as **at least one** node has a position (the user dragged in the editor), the renderer respects it and skips the auto layout — a mixture of dagre + manual would produce unreadable mixed layouts.

**Save as document** from the chat fence: via the `InlineKindBox` action the body is persisted as `documents/graph-<ts>.json` with `application/json` (MIME mapping in `extForKind`/`mimeForKind`). YAML bodies stay valid because JSON is syntactically a YAML subset.

### 5.2 Library

**vue-flow** (`@vue-flow/core`, MIT, Vue-3-native, ~80 KB minified):
- Node drag with auto-save of the position.
- Drag-from-handle-to-create-edge — the renderer has implicit in/out handles per node.
- Pan/zoom built in.
- Auto layout for nodes without `position` via the initial render phase (vue-flow then positions at `(0,0)` and the user drags them into place — alternatively a layouter such as `dagre` can be integrated, that is v3).

DaisyUI has nothing comparable; writing an own SVG renderer would be 2-3× more code for an identical v1 scope of function.

### 5.3 Scope of functions v1

| Feature                          | v1 | Note |
|----------------------------------|----|-------|
| Render nodes + edges             | ✓  | vue-flow `<VueFlow>` |
| Pan / zoom                       | ✓  | vue-flow built in |
| Move nodes (drag)                | ✓  | Position is persisted |
| Add nodes                        | ✓  | Toolbar button `+ Node`, default ID `node_<N>` |
| Rename nodes (id + label)        | ✓  | Side panel with two inputs |
| Delete nodes                     | ✓  | Side panel or `Delete` key on the selection |
| Add edge                         | ✓  | Drag from the node handle to the target |
| Delete edge                      | ✓  | Click on the edge + `Delete` key |
| Change node color                | ✓  | Side panel color input (HTML5 `<input type="color">`) |
| Per-edge label                   | ✓  | Side panel input on a selected edge |
| Per-edge color                   | ✓  | Side panel color picker on a selected edge |
| Auto layout (dagre)              | ✓v2| Toolbar button `Auto-Layout` recomputes all positions via `@dagrejs/dagre` — see §5.7. |
| Per-edge style (dashed/weight)   | ✗  | v3 |
| Subgraph / cluster               | ✗  | v3 |
| Snap to grid                     | ✗  | v3 |

(◯) = best effort, not fully as spec'd

### 5.4 Components

- `<GraphView>` — top level. Gets `:doc: GraphDocument`, emits `update:doc`.
  - Holds local, mutable copies of `nodes` and `edges` (`localNodes`/`localEdges`).
  - Maps `GraphNode` → vue-flow node (`{ id, position, data: { label }, type: 'default', style? }`).
  - Maps `GraphEdge` → vue-flow edge (`{ id: edgeKey(e), source, target, label, type: 'default', markerEnd?, style? }`) — no adapter layer for the edge form, since the `source`/`target` naming fits natively.
  - Listens to `@nodes-change` (position on drag end, remove), `@edges-change` (remove), `@connect` (insert a new edge into `localEdges`).
  - Side panel on the right: on node selection edit of `id`/`label`/`color`+delete; on edge selection display of `source → target` (read-only) plus edit of `label`/`color`+delete; without a selection a subtle hint.

### 5.5 Keyboard and mouse

| Action                    | Operation |
|---------------------------|-----------|
| Move node                 | Drag |
| Create edge               | Drag from the node handle (right/bottom) to the target node |
| Select                    | Click on node or edge |
| Delete node/edge          | Select, then `Delete` or `Backspace` |
| Pan                       | Drag in the empty canvas |
| Zoom                      | Mouse wheel |

### 5.6 Visual conventions

- The canvas fills the editor content at 65 vh / min. 420 px height (analogous to mindmap).
- Default theme: vue-flow's theme injected via CSS variables from DaisyUI — nodes in `hsl(var(--b1))` background, `hsl(var(--bc) / 0.4)` border.
- Selected node: stronger border stroke, primary color.
- Side panel on the right (or below on narrow viewports): inputs for ID, label, color, delete button.
- Toolbar at the top: `+ Node`, `Auto-Layout`, `Directed` checkbox, a small hint text with an operating cheat sheet.

### 5.7 Auto layout (v2)

The toolbar button `Auto-Layout` calls `@dagrejs/dagre` and recomputes node positions for **all** nodes — also for those that the user had positioned by hand. Deliberately no "only undetermined positions" — a mixture of dagre-positioned and manual nodes produces ugly layouts.

Configuration v2:
- `rankdir: 'LR'` — left-to-right, readable for directed flow graphs.
- `nodesep: 50`, `ranksep: 90` — compact but airy enough for default node sizes.
- Node box size: 160×44 px, fits vue-flow default nodes.

dagre delivers center coordinates; the editor subtracts half a box so that vue-flow's top-left convention fits.

Future extensions (not v2): a direction dropdown (TB/BT/LR/RL), tweak sliders for nodesep/ranksep, manual protection of certain nodes against auto layout. The library (~50 KB) is included only because it serves real use cases in v2.

---

## 6. Future (not v1, not v2)

### 6.1 Edge style (dashed/weight/marker types)

The current edge model carries `id`/`source`/`target`/`label`/`color`. Extensions would be `style: 'solid'|'dashed'|'dotted'`, `weight: number` (stroke width), or additional marker types (`markerStart`/`markerEnd` with arrow/diamond/circle). vue-flow supports that out of the box; a pure UI extension.

### 6.2 Subgraphs / clustering

Nodes can belong to a group (`group: <name>`). The renderer draws a bordered bounding box around all members. A spec point of its own — storage and editor UX need clarification.

### 6.3 Per-edge direction

Today direction is document-level. If real use cases appear that need mixed direction: `edges: [{ to: id, directed: false }]` as an extension. The renderer draws the undirected edges without an arrowhead.

### 6.4 Graph algorithms

Cycle detection, topological sorting, reachability queries. Would be a separate toolchain on the GraphDocument layer — no editor feature, more for recipes/tools that work with `kind: graph` documents.

---

## 7. Open points

- **Default layout for nodes without a position:** vue-flow positions them at `(0,0)` and stacks them on top of each other. Acceptable for small graphs (≤ ~5 nodes); for larger ones §6.1 dagre is the solution. Until then a simple random spread (`x: i * 180`, `y: i * 90`) would automatically distribute nodes on add — sensible as an interim solution, left open here whether that is too hacky.
- **Color format:** canonically HTML hex as with mindmap (`#rrggbb`). On reading named colors and `rgb()`/`hsl()` are tolerated; on writing hex. Consistent across kinds.
- **ID validation in the UI:** on rename uniqueness + non-empty must be checked, analogous to the records schema editor. Default IDs for new nodes: `node_<N>` with the smallest free N.
- **Position persistence granularity:** every drag-end event saves the new position and triggers an `update:doc` emit that activates the save button. With collaborative editing this would create a save point per drag operation — OK for v1, since there is no real-time sync.
- **Bundle size:** vue-flow is ~80 KB minified (on top of the already ~1.2 MB documents bundle). Lazy loading of `<GraphView>` (and likewise `<MindmapView>`) would be a polish PR of its own; v1 without.
