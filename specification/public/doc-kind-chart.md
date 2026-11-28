# Vancetope — Document Kind `chart`

> Specifies the **`chart` payload** for documents that carry one or more data series with chart-rendering metadata. **One kind for all chart types** — the variant (`line`, `bar`, `candlestick`, …) is a discriminator inside the document, not a separate kind. Only JSON and YAML; Markdown is intentionally not supported.
> Siehe auch: [doc-kind-graph](doc-kind-graph.md) | [doc-kind-records](doc-kind-records.md) | [doc-kind-sheet](doc-kind-sheet.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Use-Cases: Zeitreihen-Charts (Line/Area), Vergleichs-Charts (Bar), Verteilungen (Pie/Donut), Korrelationen (Scatter), Finanz-/OHLC-Daten (Candlestick), Dichte-Visualisierungen (Heatmap). Eingebettet in Reports, geliefert als Worker-Output, manuell gepflegt in einem Projekt-Doc-Pool.

Abgrenzungen:
- **records**: Tabellarisch ohne Visualisierung. Wenn die Tabelle ein Chart bekommen soll, lebt der Chart als eigenes `kind: chart`-Document, das auf die Records verweist oder die Werte dupliziert.
- **sheet**: 2D-Sheet mit Formeln, nicht für Visualisierung gedacht.
- **graph**: Knoten + Kanten, kein numerisches Datendiagramm.
- **data**: Strukturlose Ablage. Wer einen Chart will, nimmt **diese** Kind und nicht `data` mit ad-hoc Struktur.

**Designprinzip — Ein Kind, viele Chart-Typen.** Alle Datendiagramme teilen denselben Document-Shape (Achsen, Serien, Titel, Legende). Der konkrete Typ ist ein Feld (`chart.chartType`), kein eigener Kind. Begründung: das Datenmodell ist über die Typen hinweg fast identisch; ein User der einen Line-Chart auf Bar umstellt, ändert ein Feld — kein Kind-Wechsel, kein Dateiwechsel. Etablierte Libraries (ECharts, Plotly, Vega) machen es genauso.

**Designprinzip — Eigenes schlankes Schema, ECharts-Option als Escape-Hatch.** Wir definieren in `vance-api` ein eigenes Mini-Schema (10-12 Felder), das der Vancetope-Face-Renderer auf ECharts-Option mappt. Begründung:
- Grafana-Spec ist an Panel-Datasources gekoppelt — wir haben statisches Document-Content, keinen Pull-Query.
- Vega-Lite ist akademisch sauber, aber zu sperrig für LLM-Generierung (Grammar-of-Graphics-Konzepte erschweren saubere YAML-Generation).
- Raw-ECharts-Option ist zu library-spezifisch und verbose (~50 Felder); wir wollen bei Library-Wechsel nicht alle Docs umschreiben müssen.
- Eigenes Schema deckt 80% der Use-Cases ab und ist AI-friendly; Power-User bekommen `echartsOptionOverride` als Deep-Merge-Slot.

**Was diese Spec festlegt:**
- Top-Level-Block `chart` mit `chartType` und Display-Metadaten.
- Achsen-Modell (`xAxis`, `yAxis`).
- Series-Modell mit Discriminator `chartType` (Document-Level; v2 erlaubt Per-Series-Override).
- Data-Point-Shapes pro Chart-Typ — eine geschlossene Tabelle.
- Format-Mapping JSON und YAML — kein Markdown.
- Web-UI-Aktivierung mit Apache ECharts als Renderer.
- Escape-Hatch `echartsOptionOverride` für Power-User.

**Was sie nicht festlegt:**
- Markdown-Form. Bewusst draußen — Chart-Daten als CSV-Light wären zwar lesbar, aber Achsen-/Serien-Konfiguration nicht. Documents mit `kind: chart` + Markdown bekommen nur den Raw-Editor.
- Datenquellen-Bindings (live-pull aus Records, SQL-Queries, externe APIs). v1 ist Statik; Documents tragen ihre Daten inline. Live-Bindings sind §6.
- Interaktive Chart-Features (Cross-Filter, Brush-Selection, Drilldown). v1 ist Display-only mit Tooltip + dataZoom für Zeitreihen.
- Per-Document-Theming jenseits von Farben pro Serie. Theme kommt vom DaisyUI-Layer.
- Chart-Composition (mehrere Charts in einem Document). Ein Document = ein Chart. Mehrere Charts = mehrere Documents.

---

## 2. Daten-Modell

### 2.1 Top-Level

| Feld              | Typ                          | Pflicht | Bedeutung                                                            |
|-------------------|------------------------------|---------|----------------------------------------------------------------------|
| `kind`            | `string` = `"chart"`         | ja      | Für die Dispatcher-Erkennung.                                        |
| `chart`           | `ChartHeader`                | ja      | Chart-Metadaten (Typ, Titel, Legende, Theme-Hints).                  |
| `xAxis`           | `Axis`                       | nein    | X-Achse. Default `{ type: 'category' }`. Bei pie/donut ignoriert.   |
| `yAxis`           | `Axis`                       | nein    | Y-Achse. Default `{ type: 'value' }`. Bei pie/donut ignoriert.      |
| `series`          | `Series[]`                   | ja      | Mindestens eine Serie. Datapoint-Shape hängt von `chartType` ab.    |
| `echartsOptionOverride` | `object`               | nein    | Roh-ECharts-Option, deep-merged auf die generierte Option (Escape-Hatch). |

Unbekannte Top-Level-Keys bleiben in `doc.extra` und werden beim Schreiben verbatim re-emittiert (analog zu allen anderen Kinds).

### 2.2 ChartHeader

| Feld         | Typ                         | Pflicht | Bedeutung                                                                                  |
|--------------|-----------------------------|---------|--------------------------------------------------------------------------------------------|
| `chartType`  | `enum`                      | **ja**  | Eins aus `line`, `bar`, `area`, `scatter`, `pie`, `donut`, `candlestick`, `heatmap`.       |
| `title`      | `string`                    | nein    | Display-Titel über dem Chart.                                                              |
| `subtitle`   | `string`                    | nein    | Zweite Zeile unter dem Titel, kleiner gerendert.                                           |
| `legend`     | `boolean`                   | nein    | Default `true`. Schaltet die Legende ein/aus.                                              |
| `stacked`    | `boolean`                   | nein    | Default `false`. Nur bei `bar`/`area`/`line` relevant — Serien werden gestapelt.           |
| `smooth`     | `boolean`                   | nein    | Default `false`. Nur bei `line`/`area` — kubische Spline-Interpolation statt Polyline.     |

### 2.3 Axis

| Feld    | Typ                                           | Pflicht | Bedeutung                                                                              |
|---------|-----------------------------------------------|---------|----------------------------------------------------------------------------------------|
| `type`  | `enum` `category` \| `value` \| `time` \| `log` | nein  | Default `category` für `xAxis`, `value` für `yAxis`.                                  |
| `label` | `string`                                      | nein    | Achsenbeschriftung.                                                                    |
| `min`   | `number`                                      | nein    | Forciert die untere Grenze (sonst auto).                                               |
| `max`   | `number`                                      | nein    | Forciert die obere Grenze (sonst auto).                                                |
| `categories` | `string[]`                               | (s.u.)  | Nur bei `type: category` — explizite Kategorien-Reihenfolge. Ohne Angabe leitet der Renderer die Tick-Liste aus den Datapoints der **ersten Serie** ab. |

Die Axis-Feldliste ist **abgeschlossen**: der Codec liest ausschließlich `type`, `label`, `min`, `max`, `categories`. Unbekannte Achsen-Keys landen **nicht** in `extra`, sondern werden verworfen — ein aus ECharts-Gewohnheit geschriebenes `xAxis.name` oder `axisLabel` verschwindet also still (kein Codec-Error, kein Render). Roh-ECharts-Achsen-Optionen gehören in `echartsOptionOverride`.

`categories` ist **Pflicht, sobald mehrere Serien auf einer Category-Axis nicht dieselbe `x`-Menge teilen**: da die Tick-Liste sonst nur aus der ersten Serie stammt, haben Punkte späterer Serien mit einem dort fehlenden `x` keinen Slot auf der Achse und rendern nicht — ohne Codec-Error. In dem Fall alle `x`-Werte aller Serien in Zeichenreihenfolge listen und `stacked: true` setzen, damit pro Kategorie ein Balken über die volle Slot-Breite steht statt sich auf alle Serien zu verteilen.

`type: time` interpretiert die X-Werte der Datapoints als ISO-8601-Strings oder Unix-Millis. `type: log` braucht positive Werte; bei Negativen Codec-Warning + Fallback auf `value`.

### 2.4 Series

| Feld    | Typ                | Pflicht | Bedeutung                                                                                      |
|---------|--------------------|---------|------------------------------------------------------------------------------------------------|
| `name`  | `string`           | **ja**  | Display-Name in der Legende und im Tooltip. Pro Document eindeutig.                            |
| `color` | `string` (HTML-Hex)| nein    | Farbe der Serie. Fehlt → ECharts Theme-Palette.                                                |
| `data`  | `DataPoint[]`      | **ja**  | Mindestens ein Datapoint. Shape hängt von `chart.chartType` ab — siehe §2.5.                  |

Per-Series-Override des `chartType` (Mischtypen wie Line-on-Bar) ist v2 — siehe §6.

### 2.5 Data-Point-Shapes pro Chart-Typ

| `chartType`     | Object-Form                                          | Tuple-Form (alternativ)            |
|-----------------|------------------------------------------------------|------------------------------------|
| `line` / `bar` / `area` | `{ x: string\|number, y: number }`           | `[x, y]`                           |
| `scatter`       | `{ x: number, y: number, size?: number }`            | `[x, y]` oder `[x, y, size]`       |
| `pie` / `donut` | `{ name: string, value: number, color?: string }`    | —                                  |
| `candlestick`   | `{ t: string\|number, o: number, h: number, l: number, c: number, v?: number }` | `[t, o, h, l, c]` oder `[t, o, h, l, c, v]` |
| `heatmap`       | `{ x: string\|number, y: string\|number, v: number }` | `[x, y, v]`                       |

**Regeln:**
- Beide Formen sind im Codec gleichwertig. Beim Lesen werden Tuple-Form-Punkte intern in Object-Form normalisiert; beim Schreiben gewinnt die Form, in der der Datapoint reinkam (Round-trip-stabil pro Punkt). Mixed innerhalb einer Serie ist erlaubt.
- `chartType` und `data`-Shape müssen passen. Mismatch (z.B. `chartType: candlestick` mit `{x, y}`-Punkten) → `ChartCodecError("Data shape does not match chartType: <type>")` beim Parse.
- `pie`/`donut` haben **keine** Achsen-Semantik; `xAxis`/`yAxis` werden ignoriert (Codec dropt Warnings).
- Bei `time`-Achsen: `x`/`t` ist ISO-8601-String (`2024-01-02` oder `2024-01-02T15:30:00Z`) oder Unix-Millis (`1704153600000`). Inkonsistente Typen innerhalb einer Serie → Codec-Warning, Fallback auf String-Sort.

### 2.6 Kanonische Form (JSON)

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

**Header-Konvention pro Format:** identisch zu [doc-kind-graph](doc-kind-graph.md) — sowohl JSON als auch YAML tragen `kind` in einem `$meta`-Mapping am Top-Level. Strukturierte Top-Level-Objekte (`chart`, `xAxis`, `yAxis`, `series`) bleiben außerhalb von `$meta`.

---

## 3. On-Disk-Formate

### 3.1 JSON

Siehe §2.6 für die kanonische Form.

**Reading-Regeln:**
- `kind` aus `$meta.kind` (mit Top-Level-Fallback für legacy Documents).
- Top-Level-Keys `chart`, `xAxis?`, `yAxis?`, `series`, `echartsOptionOverride?`. Andere Keys (außer `$meta`) → `doc.extra`.
- `chart.chartType` ist Pflicht und muss aus dem Enum sein; sonst Codec-Error.
- `series` muss ein Array of Object mit mindestens einem Eintrag sein. Pro Serie sind `name` und `data` Pflicht; ohne werden Einträge gedroppt.
- Datapoints: pro Serie wird die Shape gegen `chartType` validiert (siehe §2.5). Einzelne malformierte Punkte werden gedroppt mit Codec-Warning; die Serie überlebt, wenn mindestens ein Punkt valide bleibt.
- `echartsOptionOverride` wird **nicht** parsed-validiert; was drinsteht, wird beim Render direkt in ECharts gefüttert (`merge`-Strategie). Document-Owner trägt die Verantwortung für gültige ECharts-Optionen.

**Writing-Regeln:**
- 2-Space-Indent.
- Top-Level-Reihenfolge: `$meta`, `chart`, `xAxis`, `yAxis`, `series`, `echartsOptionOverride`, dann `extra`-Pass-through.
- Series-Key-Reihenfolge: `name`, `color?`, `data`, dann unbekannte Pass-through-Keys.
- Datapoints: pro Punkt gewinnt die Eingabe-Form (Object oder Tuple). Bei Code-Modifikation (z.B. neuer Punkt aus der UI eingefügt) wird Object-Form genutzt.
- Felder, die nicht gesetzt sind, fallen weg (kein `null`-Schreiben).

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

Single-Document: Top-Level-Mapping mit `$meta: { kind: chart }` als erstem Key, gefolgt von `chart`, `xAxis?`, `yAxis?`, `series`, `echartsOptionOverride?` auf derselben Ebene. Block-Style für Top-Level-Strukturen, Flow-Style erlaubt für kompakte Datapoints (siehe Beispiel oben).

### 3.3 Markdown

**Bewusst nicht unterstützt.** Markdown-Bodies mit `kind: chart` werden vom Codec abgelehnt; das Web-UI bietet **nur den Raw-Editor** an und keinen Chart-Tab. Begründung in §1 unter „Was sie nicht festlegt".

---

## 4. Server-Pfad

Wie graph/data/sheet: **kein eigener Endpoint**, kein server-seitiger Chart-Parser/-Renderer. Editor lädt via `GET /documents/{id}`, parsed im Browser, schreibt via `PUT /documents/{id}` zurück. `HeaderStrategy` mirrort `kind: chart` auf `DocumentDocument.kind` automatisch.

Server-seitiges Rendering (z.B. PNG-Export für Reports) ist nicht v1 — siehe §6.

`chart`/`xAxis`/`yAxis`/`series`-Blöcke sind für den Server transparent; er sieht sie wie alle Top-Level-JSON-/YAML-Keys.

---

## 5. Web-UI

### 5.1 Editor-Aktivierung

- **`kind === 'chart'`** + Format ∈ {json, yaml} → Tabs `Chart` (Default) / `Raw`.
- **`kind === 'chart'`** + Markdown → nur `Raw`-Editor, kein Chart-Tab.
- Sonst: nur `Raw`-Editor.

Beim Wechsel `Chart → Raw` wird das parsed Modell zurück serialisiert; beim Wechsel `Raw → Chart` reparst der Codec den aktuellen Body. Round-Trip ist idempotent. Bei Parse-Fehler zeigt der Chart-Tab eine fokussierte Fehler-Karte (gleicher Stil wie [doc-kind-data §5.5](doc-kind-data.md)).

### 5.2 Library

**Apache ECharts** (`echarts`, MIT, ~1 MB minified bei tree-shakable v5-Import):
- **Native Candlestick** (`series.type: 'candlestick'`) inkl. OHLC-Tooltip; Volume-Overlay als zweite Serie machbar.
- Alle v1-Chart-Typen out-of-the-box: line, bar, area (`line` + `areaStyle`), scatter, pie, candlestick, heatmap.
- Deklaratives Option-Objekt — sauberes Mapping vom Vancetope-Chart-Schema.
- Pan/Zoom (`dataZoom`-Komponente), Tooltip, Legende eingebaut.
- DaisyUI-Theme-Integration über CSS-Variablen (Hintergrund/Text-Farben aus `--b1`/`--bc`).

**Kein Vue-Wrapper** (`vue-echarts`): direkter `echarts.init()`-Aufruf auf einem DOM-Ref reicht für v1 und vermeidet eine zusätzliche Library mit eigener Release-Kadenz. Im `<script setup>` wird ECharts auf `onMounted` initialisiert, auf `onBeforeUnmount` disposed.

Alternativen abgewogen und verworfen:
- **Chart.js**: Candlestick nur via externem Plugin (`chartjs-chart-financial`), unzureichend gepflegt.
- **Plotly.js**: ~3 MB Bundle, viel Overhead für unsere Use-Cases.
- **Vega-Lite**: schöner Standard, aber Candlestick erfordert manuelle Layer-Konstruktion — schlecht für LLM-generierte Charts.
- **Lightweight Charts** (TradingView): super für OHLC, aber nur Finanz-Charts.

### 5.3 Funktionsumfang v1

| Feature                              | v1  | Notiz |
|--------------------------------------|-----|-------|
| Render aller v1 Chart-Typen          | ✓   | line, bar, area, scatter, pie, donut, candlestick, heatmap |
| Tooltip auf Hover                    | ✓   | ECharts-Standard, formatted pro Chart-Typ |
| Legende toggeln                      | ✓   | Klick auf Legenden-Eintrag blendet Serie aus |
| Pan/Zoom auf Zeitachse               | ✓   | `dataZoom`-Slider unter dem Chart bei `xAxis.type === 'time'` |
| Theme-Hook auf DaisyUI               | ✓   | Hintergrund/Text aus CSS-Variablen |
| Side-Panel: ChartType wechseln       | ✓   | Dropdown im Toolbar (line/bar/area/…) — schreibt `chart.chartType` |
| Side-Panel: Titel, Legende, Stacked  | ✓   | Inputs im Toolbar |
| Side-Panel: Achsen-Typ wechseln      | ✓   | xAxis/yAxis `type`-Dropdown |
| Per-Series-Color-Picker              | ✓   | HTML5 `<input type="color">` |
| `echartsOptionOverride`-Editor       | ✓   | Mini-JSON-Textarea im Toolbar (Power-User) |
| Datapoints im UI editieren           | ◯   | best-effort: für pie/bar Add-Row-Dialog; für time-series Bearbeitung über Raw-Tab |
| Live-Data-Binding (Records / SQL)    | ✗   | v2, siehe §6 |
| Server-Side-PNG-Export               | ✗   | v2 |
| Cross-Chart-Brush / Drilldown        | ✗   | v3 |

(◯) = best-effort, nicht voll wie spec'd

### 5.4 Komponenten

- `<ChartView>` — Top-Level. Bekommt `:doc: ChartDocument`, emittiert `update:doc`.
  - Hält lokale, mutable Kopie von `chart`/`xAxis`/`yAxis`/`series`.
  - Mappt das Vancetope-Schema → ECharts-Option via `chartSchemaToEChartsOption(doc)` (Pure-Function in `@vance/shared/chart`).
  - Initialisiert ECharts in `onMounted`, ruft `chart.setOption(option, true)` auf Schema-Änderung, disposed in `onBeforeUnmount`.
  - Mergt `echartsOptionOverride` per `lodash.merge` über die generierte Option (Document-Override gewinnt).
  - Side-Panel rechts: globale Chart-Properties (Type, Title, Legend, Axes); bei Serien-Selektion (Klick auf Legende) Color + Name editierbar.
  - Toolbar oben: `+ Datapoint` (für pie/bar), `+ Series`, `Reset Zoom`, Hinweis auf Raw-Tab für komplexe Edits.

- `<ChartTypePicker>` — Dropdown mit Icon-Buttons pro Chart-Typ, schaltet `chart.chartType` um. Beim Wechsel werden Datapoints auf das neue Shape validiert; passt's nicht, zeigt ein Warning-Dialog die Inkompatibilität und bietet „Daten löschen, Typ wechseln" vs. „abbrechen".

### 5.5 Visuelle Konventionen

- Chart-Container füllt den Editor-Content auf 65 vh / mind. 420 px Höhe (analog zu Mindmap/Graph).
- Default-Theme: ECharts mit dynamisch berechneten Farben aus DaisyUI-CSS-Variablen — Hintergrund `hsl(var(--b1))`, Text `hsl(var(--bc))`, Grid-Linien `hsl(var(--bc) / 0.1)`.
- Series-Default-Palette: ECharts-Standard, überschrieben pro Serie via `color`-Feld.
- Side-Panel rechts (oder unten auf schmalen Viewports): Properties, gegliedert in Sections „Chart", „X-Axis", „Y-Axis", „Series".
- Toolbar oben: ChartType-Picker, „Reset Zoom", Hinweis-Text mit Cheat-Sheet zur Bedienung.

### 5.6 Wechsel des Chart-Typs

Datapoint-Shapes sind pro Chart-Typ unterschiedlich (§2.5). Beim Wechsel via Side-Panel prüft `<ChartView>`:

1. Sind die existierenden Datapoints **kompatibel** mit dem neuen Typ?
   - `line` ↔ `bar` ↔ `area` ↔ `scatter` → ja, alle teilen `{x, y}`.
   - `pie` ↔ `donut` → ja, beide nutzen `{name, value}`.
   - Wechsel zwischen den Gruppen → **nein** (z.B. line → pie braucht andere Datapoints).
2. Bei Inkompatibilität: Modal mit zwei Optionen — „Daten verwerfen und Typ wechseln" oder „Abbrechen". Kein Auto-Mapping (z.B. line → pie würde `{name=x, value=y}` raten — fehleranfällig und verschlechtert das LLM-Trainings-Signal).

---

## 6. Future (nicht v1)

### 6.1 Live-Data-Binding

`series.data` wird zu `series.dataRef: { document: <docId>, query: <path> }` — der Renderer lädt zur Render-Zeit ein anderes Document (z.B. ein `kind: records`) und projiziert es auf die Datapoints. Damit lebt der Chart auf den Quelldaten und muss nicht bei Datenänderung manuell aktualisiert werden. Eigener Spec-Punkt, weil Query-Sprache (JSONPath? jq-Subset? Records-Spalten-Selektor?) und Caching/Refresh-Semantik geklärt werden müssen.

### 6.2 Per-Series-ChartType (Mixed Charts)

`series[i].chartType` überschreibt das Document-Level `chart.chartType` für diese eine Serie. Use-Case: Volume-Bar unter Candlestick, Line-Trend über Bar-Vergleich. v2-Erweiterung; v1 fordert nur das Document-Level-Feld, weil 80% der Charts sortenrein sind.

### 6.3 Server-Side-Rendering (PNG/SVG-Export)

Für Reports, Email-Embedding, externe Verlinkungen. ECharts kann via Node-Canvas auf dem Server gerendert werden (`echarts-server-renderer` o.ä.). Eigener Spec-Punkt, weil die Server-Pipeline (`vance-brain`) bisher keine Browser-Bibliotheken hat und entweder ein Node-Sidecar oder ein JVM-basierter Renderer (JFreeChart?) hinzukommen muss.

### 6.4 Zusätzliche Chart-Typen

- **Radar** — gleicher Shape-Wechsel-Aufwand wie pie/heatmap; kommt wenn ein Use-Case auftaucht.
- **Boxplot** — 5-Number-Summary pro Datapoint, ECharts unterstützt es nativ.
- **Treemap** / **Sankey** — Tree- bzw. Node-Link-Struktur, andere Datapoint-Shape (rekursiv / Knoten+Kanten). Erwägungswert: ob Sankey nicht eher in `kind: graph` mit einer Sankey-Render-Variante leben sollte.
- **Gauge** / **Funnel** — selten, später.

### 6.5 Annotations und Markers

`markPoint`/`markLine` auf Series — z.B. „Release-Datum als vertikale Linie", „Min/Max-Marker". ECharts unterstützt das nativ; nur Schema-Erweiterung im Vancetope-Schema nötig.

### 6.6 Recipe-Tool: chart_create

Ein `chart_create(documentName, chartType, series)`-Tool für Workers, das aus dem Recipe heraus einen Chart als Document anlegt. Heute können Worker das über `doc_write(kind="chart", …)` mit YAML-Body, aber ein typisiertes Tool wäre LLM-freundlicher. Folgt dem Muster der bestehenden `doc_write`-Routine.

---

## 7. Offene Punkte

- **Default-Format beim Anlegen:** `.json` oder `.yaml`? Vorschlag YAML — konsistent mit `data`/`graph`, kompakter, von LLMs zuverlässig generiert.
- **Tuple-Form vs. Object-Form als Default beim UI-Insert:** Wenn der User via UI einen Datapoint hinzufügt, schreibt der Codec Object-Form (besser lesbar). Bei großen Datasets (z.B. > 200 Punkte) wäre Tuple-Form kompakter — UI könnte das ab einer Schwelle automatisch umstellen. v1: immer Object-Form beim UI-Insert; LLM-Output mit Tuple-Form bleibt erhalten.
- **`echartsOptionOverride`-Validierung:** Roh-ECharts-Optionen werden zur Render-Zeit gefüttert; Tippfehler führen zu stillen Render-Defects, nicht zu Codec-Errors. Akzeptabel als Escape-Hatch — wer das nutzt, weiß was er tut. Optionale Lint-Warnung im Side-Panel ist Polish.
- **Bundle-Größe:** ECharts tree-shakable bei v5-Modular-Import (~600 KB für unsere Chart-Set) — vs. Full-Build ~1.1 MB. Wir importieren modular (`echarts/core` + spezifische Charts und Components). Lazy-Load von `<ChartView>` analog zu `<MindmapView>`/`<GraphView>` ist v1.
- **Time-Format-Ambiguität:** `2024-01-02` (Datum-only) vs. `2024-01-02T15:30:00Z` (Datetime). ECharts behandelt beide; Codec normalisiert nicht. Wenn LLMs mischen, kann der Tooltip-Format-String inkonsistent wirken — Polish-Punkt.
- **Inkompatibler ChartType-Wechsel:** Aktuelle Lösung verlangt „Daten verwerfen oder abbrechen". Smarter wäre ein „Daten transformieren wenn möglich"-Modus (z.B. line → pie aggregiert über X-Achse), aber das öffnet Aggregations-Logik-Komplexität, die in v1 nicht sein muss.
