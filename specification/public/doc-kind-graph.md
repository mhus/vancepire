# Vancetope — Document Kind `graph`

> Specifies the **`graph` payload** for documents that carry a (typically directed) graph: top-level `nodes` and `edges` arrays where edges are first-class entities with their own metadata. Layout matches the convention used by Cytoscape, GraphML/GEXF, vue-flow internally, and the JSON Graph Spec. Markdown is intentionally **not** supported on disk; only JSON and YAML.
> Siehe auch: [doc-kind-records](doc-kind-records.md) | [doc-kind-mindmap](doc-kind-mindmap.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Use-Cases: Abhängigkeitsgraphen, Konzept-Karten mit echten Cross-Links, kleine State-Machines, Roadmap-Diagramme, alles wo Knoten **m:n verlinkt** sind und nicht in eine Baum-Hierarchie passen.

Trennungen:
- **records**: tabellarisch, ohne Verbindungen zwischen Zeilen.
- **tree**: streng hierarchisch, jeder Knoten hat genau einen Parent.
- **mindmap**: Spezialfall von tree mit anderem Renderer.
- **graph**: Knoten + freie Kanten zwischen ihnen, gerichtet oder nicht. Layout wird vom Editor errechnet (oder vom User per Drag fixiert).

**Designprinzip:** Knoten-IDs und Kantenstruktur sind das Zentrum. Edges sind **erstklassige Entities** auf dem Top-Level (nicht als Sub-Feld am Knoten) — gleiche Konvention wie Cytoscape, vue-flow, GraphML. Damit sind Edge-Metadaten (Label, Farbe, später Style/Weight) sauber kapselbar, Multi-Graphs und Self-Loops sind im Schema natürlich abbildbar. Visuelle Metadaten (`label`, `color`, `position`) sind alle optional — ein Graph mit nur `nodes: [{ id }]` ist gültig.

**Was diese Spec festlegt:**
- Knoten-Modell (id, label?, color?, position?).
- Kanten-Modell als Top-Level-Array (id?, source, target, label?, color?).
- Top-Level-Block `graph: { directed }`.
- Format-Mapping JSON und YAML — kein Markdown.
- Web-UI-Aktivierung mit `vue-flow` als Renderer + Editor.
- Backward-Compat-Regel für legacy Documents mit `node.edges: string[]`.

**Was sie nicht festlegt:**
- Markdown-Form. Bewusst draußen — Edges + Position-Tupel + Farbe in CSV-Light wären unleserlich und round-trip-fragil. Markdown-Bodies mit `kind: graph` fallen auf den Raw-Editor zurück.
- Per-Edge-Metadaten (Label, Farbe, Stil). Edges sind v1 reine ID-Referenzen. Erweiterbar, siehe §6.
- Per-Edge-Direction. Gerichtetheit ist Document-Level (`graph.directed`), gilt für alle Edges einheitlich. Mixed-Direction-Graphen sind selten genug, dass v1 nicht dafür Komplexität bezahlt.
- Graph-Algorithmen (Kürzester-Pfad, Cycle-Detection, etc.). Reine Daten-/Edit-Schicht; Analyse ist ein separater Spec-Punkt.

---

## 2. Knoten- und Kanten-Modell

### 2.1 Node

| Feld       | Typ                            | Pflicht | Bedeutung                                                                 |
|------------|--------------------------------|---------|---------------------------------------------------------------------------|
| `id`       | `string`                       | **ja**  | Eindeutiger, stabiler Bezeichner. Mehrfach-Vorkommen ist ein Fehler.      |
| `label`    | `string`                       | nein    | Display-Name. Fehlt es, rendert der Editor die `id`.                      |
| `color`    | `string` (HTML-Hex)            | nein    | Knotenhintergrund/-rahmen. Format wie bei mindmap (`#rrggbb`/`#rgb`).     |
| `position` | `{ x: number, y: number }`     | nein    | Persistierte Layout-Koordinaten. Fehlt → Auto-Layout beim ersten Render. |

**ID-Regeln:**
- Pflicht und nicht-leer (nach Trim).
- Eindeutig im Document — Codec wirft `GraphCodecError("Duplicate node id: <id>")` beim Parse, wenn zwei Knoten dieselbe ID tragen.
- Kann Buchstaben, Ziffern, `-`, `_`, `.` enthalten; technisch aber alles erlaubt, was JSON/YAML als String trägt. Empfehlung: kebab-case oder snake_case, nicht-zwingend.
- Beim Rename in der UI (siehe §5.4): jede Edge, die als `source` oder `target` die alte ID hatte, wird auf die neue umgebogen.

**Resilienz beim Lesen (Knoten):**
- Position fehlt oder ist nicht-numerisch: Auto-Layout, kein Throw.
- Color in unbekanntem Format: Codec normalisiert wie bei mindmap.
- Unbekannte Pro-Knoten-Felder: bleiben in `node.extra`.

### 2.2 Edge

| Feld     | Typ                | Pflicht | Bedeutung                                                                              |
|----------|--------------------|---------|----------------------------------------------------------------------------------------|
| `source` | `string`           | **ja**  | ID eines Knotens — Ausgangsknoten der Kante.                                          |
| `target` | `string`           | **ja**  | ID eines Knotens — Zielknoten. Bei `directed: true` zeigt der Pfeil hierhin.          |
| `id`     | `string`           | nein    | Stabile Kanten-ID. Fehlt → Renderer/Editor synthetisiert `<source>-><target>` als Schlüssel; auf der Disk bleibt das `id`-Feld dabei weg. |
| `label`  | `string`           | nein    | Display-Text auf der Kante (vue-flow rendert ihn an die Mitte der Linie).             |
| `color`  | `string` (HTML-Hex)| nein    | Strichfarbe; default ist vue-flow's Theme-Farbe.                                       |

**Edge-Regeln:**
- `source`/`target` müssen auf existierende Knoten-IDs zeigen. Eine Kante mit unbekannter ID bleibt im Document erhalten (Round-trip-stabil), wird aber vom Editor nicht gerendert — Datenverlust beim versehentlichen Löschen eines Zielknotens wird so vermieden; sobald der Knoten zurückkommt, ist die Kante wieder sichtbar.
- **Self-Loops** (`source === target`) sind im Schema erlaubt. Der v1-Editor blockiert sie beim manuellen Verbinden via `onConnect`, aber existierende Self-Loops im Document werden gerendert.
- **Multi-Graphs** (mehrere Kanten zwischen demselben Paar) sind durch das Schema erlaubt, sobald `id` explizit gesetzt wird; ohne `id` blockt der Editor Duplikate (gleiches `source`+`target`).
- Unbekannte Pro-Kanten-Felder: bleiben in `edge.extra`, Round-trip-stabil.

### 2.3 Top-Level

| Feld              | Typ                             | Pflicht | Bedeutung                                                                  |
|-------------------|---------------------------------|---------|----------------------------------------------------------------------------|
| `kind`            | `string` = `"graph"`            | ja      | Für die Dispatcher-Erkennung.                                              |
| `graph.directed`  | `boolean`                       | nein    | Default `true`. Bestimmt, ob der Renderer Pfeilspitzen zeigt.              |
| `nodes`           | `Node[]`                        | ja      | Liste aller Knoten. Reihenfolge ohne semantische Bedeutung, Round-trip-stabil. |
| `edges`           | `Edge[]`                        | nein    | Liste aller Kanten. Fehlt / leer = isolierte Knoten.                        |

Unbekannte Top-Level-Keys bleiben in `doc.extra` und werden beim Schreiben verbatim re-emittiert.

### 2.4 Backward-Compat: legacy `node.edges`

Frühere Versionen dieser Spec hielten Edges als `string[]` direkt am Knoten. Der Codec liest dieses alte Format weiterhin und liftet die Einträge automatisch in das Top-Level-`edges`-Array (jeder String wird zu `{ source: <node.id>, target: <string>, extra: {} }`). Beim Schreiben wird ausschließlich das neue Format produziert; ein einmaliges Save genügt zur Migration. Existierende Top-Level-`edges`-Einträge gewinnen über legacy `node.edges` beim Konflikt.

**Kanonische Form** (JSON):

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

**Header-Konvention pro Format:** identisch zu [doc-kind-items](doc-kind-items.md) — sowohl JSON als auch YAML tragen `kind` in einem `$meta`-Mapping am Top-Level. `graph: { directed }` bleibt als strukturiertes Top-Level-Object außerhalb von `$meta` (nested object würde von `JsonHeaderStrategy`/`YamlHeaderStrategy` ohnehin gefiltert).

---

## 3. On-Disk-Formate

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

**Reading-Regeln:**
- `kind` aus `$meta.kind` (mit Top-Level-Fallback für legacy Documents).
- Top-Level-Keys `graph?`, `nodes`, `edges?`. Andere Keys (außer `$meta`) → `doc.extra`.
- `nodes` muss ein Array sein. Nicht-Object-Einträge werden gedroppt (Resilienz).
- Pro Knoten: `id` ist Pflicht (nicht-leerer String); fehlt sie, wird der Knoten gedroppt mit Codec-Warning.
- `edges` ist ein Array of Object. `source` und `target` (Strings) sind Pflicht; ohne werden Einträge gedroppt. Optional: `id`, `label`, `color`, plus beliebige Pass-through-Felder.
- Backward-Compat: legacy `node.edges: string[]` wird beim Lesen automatisch in Top-Level-Edges promoted (siehe §2.4).

**Writing-Regeln:**
- 2-Space-Indent.
- Top-Level-Reihenfolge: `$meta`, `graph`, `nodes`, `edges`, dann `extra`-Pass-through.
- Knoten-Key-Reihenfolge: `id`, `label`, `color`, `position`, dann unbekannte Pass-through-Keys.
- Edge-Key-Reihenfolge: `id?`, `source`, `target`, `label?`, `color?`, dann unbekannte Pass-through.
- Felder, die nicht gesetzt sind, fallen weg (kein `null`-Schreiben). Synthetische Edge-IDs (`<source>-><target>`) werden **nicht** auf die Disk geschrieben — `id` erscheint nur, wenn der User sie explizit gesetzt hat.
- `position` wird nur emittiert, wenn beide Achsen Numbers sind.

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

Single-Document: Top-Level-Mapping mit `$meta: { kind: graph }` als erstem Key, gefolgt von `graph: { directed }`, `nodes`-Array und `edges`-Array auf derselben Ebene. Block-Style-Mapping pro Knoten und Edge.

### 3.3 Markdown

**Bewusst nicht unterstützt.** Markdown-Bodies mit `kind: graph` werden vom Codec abgelehnt; das Web-UI bietet **nur den Raw-Editor** an und keinen Graph-Tab. Wer einen Graph in Markdown braucht, ändert die Mime-Type seines Documents auf `application/json` oder `application/yaml` und konvertiert den Body.

Begründung in §1 unter „Was sie nicht festlegt".

---

## 4. Server-Pfad

Wie list/tree/records: **kein eigener Endpoint**, kein server-seitiger Graph-Parser. Editor lädt via `GET /documents/{id}`, parsed im Browser, schreibt via `PUT /documents/{id}` zurück. `HeaderStrategy` mirrort `kind: graph` auf `DocumentDocument.kind` automatisch.

`graph:`-Block und `nodes`-Array sind für den Server transparent — er sieht sie wie alle Top-Level-JSON-/YAML-Keys.

---

## 5. Web-UI

### 5.1 Editor-Aktivierung

- **`kind === 'graph'`** + Format ∈ {json, yaml} → Tabs `Graph` (Default) / `Raw`.
- **`kind === 'graph'`** + Markdown → nur `Raw`-Editor, kein Graph-Tab.
- Sonst: nur `Raw`-Editor wie bisher.

Beim Wechsel `Graph → Raw` wird das parsed Modell zurück serialisiert; beim Wechsel `Raw → Graph` reparst der Codec den aktuellen Body. Round-Trip ist idempotent.

### 5.1a Inline und Embedded Modes

`<GraphView>` hat einen `mode`-Prop mit drei Werten — `editor` (Default, voll editierbar), `inline` (read-only, aus Fence-Body) und `embedded` (read-only, aus geladenem Document). Spec analog zu Mindmap/Chart-View.

- **Inline** (` ```graph` Fence im Chat): `content`-Prop trägt den Body. Der Parser entscheidet anhand des ersten Non-Whitespace-Chars: `{` → JSON, sonst → YAML. Fehlschläge fallen still auf einen leeren Graph zurück — `console.warn` mit Original-Fehler.
- **Embedded** (`vance:`-Link auf ein graph-Document): `document.inlineText` wird mit der Document-MimeType geparst (Default: `application/json`).

Im non-editor Mode gilt:
- Toolbar, Side-Panel und Empty-Selection-Hint sind ausgeblendet.
- `nodes-draggable`, `nodes-connectable`, `elements-selectable`, `edges-updatable` sind auf `false` gepinnt — vue-flow ignoriert User-Interaktion außer Pan/Zoom.
- `onNodesChange`/`onEdgesChange`/`onConnect`/`onKeyDown` sind über `isEditor.value`-Guard inert; defensive Verteidigung gegen vue-flow-interne Re-Layout-Events.
- `emitDoc()` und `toggleDirected()` sind no-ops — nichts wird zurückgegeben.
- Canvas-Höhe `22 rem` (min `16 rem`) statt 65 vh — kompakter für die Chat-Viewport.

**Auto-Layout im read-only Mode:** Wenn **kein** Knoten eine `position` trägt (typisch für LLM-emittierte inline-graphs), läuft Dagre einmalig in einem `computed` (`layoutPositions`) und liefert eine `Map<nodeId, {x,y}>`. `vfNodes` greift in dieser Reihenfolge: `node.position` → `layoutPositions.get(id)` → Grid-Fallback. Sobald **mindestens ein** Knoten eine Position hat (User hat im Editor gezogen), respektiert der Renderer diese und überspringt das Auto-Layout — Mischung aus dagre + manual würde unleserliche Mischlayouts produzieren.

**Save-as-Document** aus dem Chat-Fence: über `InlineKindBox`-Action wird der Body als `documents/graph-<ts>.json` mit `application/json` persistiert (MimeType-Mapping in `extForKind`/`mimeForKind`). YAML-Bodies bleiben dabei valide, weil JSON syntaktisch ein YAML-Subset ist.

### 5.2 Library

**vue-flow** (`@vue-flow/core`, MIT, Vue-3-native, ~80 KB minified):
- Node-Drag mit Auto-Save der Position.
- Drag-from-Handle-to-create-Edge — der Renderer hat pro Knoten implizite In/Out-Handles.
- Pan/Zoom built-in.
- Auto-Layout für Knoten ohne `position` über die initiale Render-Phase (vue-flow positioniert dann auf `(0,0)` und der User zieht sie zurecht — alternativ kann ein Layouter wie `dagre` integriert werden, das ist v3).

DaisyUI hat nichts vergleichbares; eigenen SVG-Renderer schreiben wäre 2-3× mehr Code für identischen v1-Funktionsumfang.

### 5.3 Funktionsumfang v1

| Feature                          | v1 | Notiz |
|----------------------------------|----|-------|
| Render Knoten + Kanten           | ✓  | vue-flow `<VueFlow>` |
| Pan / Zoom                       | ✓  | vue-flow built-in |
| Knoten verschieben (Drag)        | ✓  | Position wird persistiert |
| Knoten hinzufügen                | ✓  | Toolbar-Button `+ Node`, Default-ID `node_<N>` |
| Knoten umbenennen (id + label)   | ✓  | Side-Panel mit zwei Inputs |
| Knoten löschen                   | ✓  | Side-Panel oder `Delete`-Taste auf Selection |
| Kante hinzufügen                 | ✓  | Drag von Knoten-Handle zum Ziel |
| Kante löschen                    | ✓  | Klick auf Kante + `Delete`-Taste |
| Knotenfarbe ändern               | ✓  | Side-Panel-Color-Input (HTML5 `<input type="color">`) |
| Per-Edge-Label                   | ✓  | Side-Panel-Input bei selektierter Kante |
| Per-Edge-Color                   | ✓  | Side-Panel-Color-Picker bei selektierter Kante |
| Auto-Layout (dagre)              | ✓v2| Toolbar-Button `Auto-Layout` rechnet alle Positionen via `@dagrejs/dagre` neu — siehe §5.7. |
| Per-Edge-Style (dashed/weight)   | ✗  | v3 |
| Subgraph / Cluster               | ✗  | v3 |
| Snap-to-Grid                     | ✗  | v3 |

(◯) = best-effort, nicht voll wie spec'd

### 5.4 Komponenten

- `<GraphView>` — Top-Level. Bekommt `:doc: GraphDocument`, emittiert `update:doc`.
  - Hält lokale, mutable Kopien von `nodes` und `edges` (`localNodes`/`localEdges`).
  - Mappt `GraphNode` → vue-flow-Node (`{ id, position, data: { label }, type: 'default', style? }`).
  - Mappt `GraphEdge` → vue-flow-Edge (`{ id: edgeKey(e), source, target, label, type: 'default', markerEnd?, style? }`) — keine Adapter-Schicht für die Edge-Form, da `source`/`target`-Naming nativ passt.
  - Listened auf `@nodes-change` (position auf drag-end, remove), `@edges-change` (remove), `@connect` (neue Edge in `localEdges` einfügen).
  - Side-Panel rechts: bei Knoten-Selection Edit von `id`/`label`/`color`+Delete; bei Edge-Selection Anzeige von `source → target` (read-only) plus Edit von `label`/`color`+Delete; ohne Selection ein dezenter Hinweis.

### 5.5 Tastatur und Maus

| Aktion                    | Bedienung |
|---------------------------|-----------|
| Knoten verschieben        | Drag |
| Kante erzeugen            | Drag von Knoten-Handle (rechts/unten) zum Ziel-Knoten |
| Selektieren               | Klick auf Knoten oder Kante |
| Knoten/Kante löschen      | Selektieren, dann `Delete` oder `Backspace` |
| Pan                       | Drag im leeren Canvas |
| Zoom                      | Mausrad |

### 5.6 Visuelle Konventionen

- Canvas füllt den Editor-Content auf 65 vh / mind. 420 px Höhe (analog zu Mindmap).
- Default-Theme: vue-flow's Theme über CSS-Variablen aus DaisyUI eingespielt — Knoten in `hsl(var(--b1))` Hintergrund, `hsl(var(--bc) / 0.4)` Border.
- Selektierter Knoten: stärkerer Border-Stroke, primary-Farbe.
- Side-Panel rechts (oder unten auf schmalen Viewports): Inputs für ID, Label, Color, Delete-Button.
- Toolbar oben: `+ Node`, `Auto-Layout`, `Directed`-Checkbox, kleiner Hinweis-Text mit Bedienungs-Cheat-Sheet.

### 5.7 Auto-Layout (v2)

Toolbar-Button `Auto-Layout` ruft `@dagrejs/dagre` auf und rechnet Knoten-Positionen für **alle** Knoten neu — auch für solche, die der User händisch positioniert hatte. Bewusst kein „nur unbestimmte Positionen" — Mischung aus dagre-positionierten und manuellen Knoten produziert hässliche Layouts.

Konfiguration v2:
- `rankdir: 'LR'` — Left-to-Right, lesbar für gerichtete Flow-Graphen.
- `nodesep: 50`, `ranksep: 90` — kompakt aber luftig genug für Default-Knotengrößen.
- Knoten-Boxgröße: 160×44 px, passt zu vue-flow-Default-Nodes.

dagre liefert Center-Koordinaten; der Editor zieht halbe Box ab, damit vue-flow's Top-Left-Konvention passt.

Future-Erweiterungen (nicht v2): Direction-Dropdown (TB/BT/LR/RL), Tweak-Slider für nodesep/ranksep, manueller Schutz bestimmter Knoten gegen Auto-Layout. Bibliothek (~50 KB) ist nur eingebunden, weil sie in v2 echte Use-Cases bedient.

---

## 6. Future (nicht v1, nicht v2)

### 6.1 Edge-Style (dashed/weight/marker-types)

Aktuelles Edge-Modell trägt `id`/`source`/`target`/`label`/`color`. Erweiterungen wären `style: 'solid'|'dashed'|'dotted'`, `weight: number` (Strichstärke), oder zusätzliche Marker-Typen (`markerStart`/`markerEnd` mit Pfeil/Diamond/Circle). vue-flow unterstützt das Out-of-the-Box; reine UI-Erweiterung.

### 6.2 Subgraphs / Clustering

Knoten können einer Gruppe angehören (`group: <name>`). Renderer zeichnet eine umrandete Bounding-Box um alle Mitglieder. Eigener Spec-Punkt — Storage und Editor-UX brauchen Klärung.

### 6.3 Per-Edge-Direction

Heute ist Direction Document-Level. Falls reale Use-Cases auftauchen, die Mixed-Direction brauchen: `edges: [{ to: id, directed: false }]` als Erweiterung. Renderer zeichnet die ungerichteten Edges ohne Pfeilspitze.

### 6.4 Graph-Algorithmen

Cycle-Detection, Topologische Sortierung, Reachability-Queries. Wäre eine separate Toolchain auf der GraphDocument-Schicht — kein Editor-Feature, mehr für Recipes/Tools, die mit `kind: graph`-Documents arbeiten.

---

## 7. Offene Punkte

- **Default-Layout für Knoten ohne Position:** vue-flow positioniert sie bei `(0,0)` und stapelt sie übereinander. Akzeptabel für kleine Graphen (≤ ~5 Knoten); für größere ist §6.1 dagre die Lösung. Bis dahin würde ein einfacher zufälliger Spread (`x: i * 180`, `y: i * 90`) Beim Add automatisch Knoten verteilen — sinnvoll als Zwischenlösung, hier offen gelassen ob das zu hacky ist.
- **Color-Format:** kanonisch HTML-Hex wie bei mindmap (`#rrggbb`). Beim Lesen werden Named-Colors und `rgb()`/`hsl()` toleriert; beim Schreiben Hex. Konsistent über kinds.
- **ID-Validation in der UI:** Beim Rename muss eindeutig + non-empty geprüft werden, analog zum Records-Schema-Editor. Default-IDs für neue Knoten: `node_<N>` mit smallest-free N.
- **Position-Persistence-Granularität:** Jeder Drag-End-Event speichert die neue Position und triggert einen `update:doc`-Emit, der den Save-Button aktiviert. Bei kollaborativem Editieren würde das einen Save-Punkt pro Drag-Operation erzeugen — okay für v1, da kein Real-Time-Sync.
- **Bundle-Größe:** vue-flow ist ~80 KB minified (über die schon ~1.2 MB-große documents-Bundle drauf). Lazy-Load von `<GraphView>` (und ebenso `<MindmapView>`) wäre ein eigener Polish-PR; v1 ohne.
