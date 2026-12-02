# Vancetope — Document Kind `diagram`

> Specifies the **`diagram` payload** for documents that carry a single, text-defined diagram (flowchart, sequence, state, ER, gantt, gitGraph, …) rendered to SVG. Renderer is **Mermaid** (`mermaid`, MIT) — a text-DSL → SVG library. The diagram source is an opaque string in Mermaid syntax; the renderer parses it at display time, the codec does not.
> Siehe auch: [doc-kind-chart](doc-kind-chart.md) | [doc-kind-graph](doc-kind-graph.md) | [doc-kind-mindmap](doc-kind-mindmap.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Use-Cases: Flussdiagramme in Strategie-Documents, Sequenzdiagramme für API-Skizzen, State-Machines, ER-Modelle, Gantt-Zeitleisten, Git-Branches, C4-Architektur-Diagramme. Primär als **LLM-Output** gedacht — ein Worker beschreibt einen Prozess oder eine Architektur und legt das als visuelles Artefakt im Project-Doc-Pool ab. Sekundär manuell gepflegt durch den User im Raw-Tab.

Abgrenzungen:

- **chart**: numerische Datenreihen mit Achsen (Line/Bar/Pie/Heatmap/…). Wer Daten visualisieren will, nicht Prozesse.
- **graph**: Knoten + Kanten als strukturiertes JSON-Modell mit Drag-Edit. `diagram` ist Text-DSL → SVG ohne Edit-Interaktivität.
- **mindmap**: hierarchischer Outline mit radialem Render. Mermaid hat zwar selbst einen `mindmap`-Diagrammtyp, der ist hier aber nur eine von vielen möglichen Source-Varianten — semantisch saubere Mindmap-Documents bleiben `kind: mindmap`.
- **slides**: Foliendeck. Ein einzelnes Mermaid-Diagramm kann in einer Slide referenziert oder eingebettet werden (siehe `slides` §6.3), ist aber kein Slide-Document.

**Designprinzip — Text als Wahrheit.** Der `source` ist die Quelle. Keine strukturierte Repräsentation der Knoten/Kanten in Vancetope — Mermaid parst zur Render-Zeit selbst. Begründung:

- **LLM-Fluency:** Mermaid-Syntax ist in praktisch jedem LLM-Trainingsset (GitHub-Markdown, Doku-Sites, Stack Overflow). Modelle schreiben es kompakt und meist syntaktisch korrekt. Ein eigenes JSON-Schema dafür würde im Prompt erst erklärt werden müssen.
- **Token-Effizienz:** 5-10 Zeilen Mermaid vs. dutzende Zeilen JSON mit `x/y`-Koordinaten. Layout macht Mermaid (dagre intern) selbst.
- **Konsistent zum bestehenden Pattern:** markmap = Markdown→Mindmap, Marpit = Markdown→Slides, Mermaid = DSL-Text→Diagramm. Gleiche Persistenz-Form (`source: string`).
- **Library-Wechsel-fest:** falls wir später d2 oder PlantUML zusätzlich unterstützen wollen, ist das ein neuer `dialect`-Wert (siehe §2.1), kein neuer Kind und kein Schema-Migrationspfad.

**Designprinzip — Mermaid als Renderer, nicht als App.** Wir benutzen `mermaid` als reine Library (`mermaid.render(id, src) → { svg }`). Kein Pan/Zoom-Plugin, kein Live-Editor, keine eigene Toolbar im Render-Output. SVG kommt zurück, wir mounten es in einen Container. Begründung:

- Lib-Charakter (Funktion, kein Global-State, keine UI-Shell) passt zum Vancetope-Editor-Embedding analog zu `marked` für `kind: doc` und `marpit` für `kind: slides`.
- Industriestandard — GitHub, GitLab, Obsidian, Notion rendern Mermaid in Markdown nativ; Roundtrip in andere Tools ist trivial.
- Renderfehler werden als Exception zurückgegeben — UI kann sie als Banner anzeigen, der LLM kann sie als Tool-Result zurückbekommen ("source had a syntax error on line N").

**PlantUML / d2 / draw.io bewusst nicht:** PlantUML braucht eine JVM/Server, d2 ist weniger LLM-vertraut, draw.io ist XML-basiert und nicht-LLM-friendly. Mermaid ist die einzige Library, die zugleich (a) reines Client-Side-JS, (b) deklarativ-textuell und (c) LLM-nativ ist.

**Was diese Spec festlegt:**

- Top-Level-Felder `source` (Mermaid-DSL-String) und optionaler `diagram`-Block (Theme, Look).
- Format-Mapping md/json/yaml — kanonisch ist Markdown mit einer einzigen ```` ```mermaid ```` Code-Fence.
- Web-UI-Aktivierung mit zwei Tabs (`Diagram` / `Raw`).
- Render-Pfad mit Lazy-Load der Mermaid-Library.
- Error-Display bei kaputter Syntax, plus Error-Surfacing für LLM-Tool-Aufrufe.

**Was sie nicht festlegt:**

- Mermaid-Sub-Type-Validierung in `vance-api`. Der `source` ist opak; wir öffnen ihn nicht. Mermaid-Syntax-Updates landen automatisch beim Library-Upgrade ohne Spec-Änderung.
- In-Place-WYSIWYG-Edit. Edit läuft v1 ausschließlich über den Raw-Tab am Text. Mermaid hat keinen offiziellen Editor-Mode; Dritt-Tools wie Mermaid Live Editor sind eigene Apps.
- Live-Reload des `Diagram`-Tabs beim Tippen im `Raw`-Tab. v1: User wechselt den Tab, um das Ergebnis zu sehen. Side-by-Side-Live-Preview ist v2 (siehe §6.2).
- Mehrere Diagramme in einem Document. Ein Document = ein Diagramm. Mehrere Diagramme = mehrere Documents. Sammeldarstellung lebt in einem `kind: doc`-Markdown mit mehreren ```` ```mermaid ```` Fences (siehe §6.4).
- Custom-Theme-CSS pro Document. Themes sind die fünf Mermaid-Built-ins (`default`/`dark`/`forest`/`neutral`/`base`) — alles weitere ist v3+.
- PNG/PDF-Export. Mermaid kann SVG; SVG-Download ist trivial, PNG/PDF gehört in den `export`-Pfad eines Document-Operators (analog zu Records → CSV).
- Interaktive Diagramm-Features (klickbare Knoten, Tooltip-Drilldown). Mermaid unterstützt das mit `click <id> "url"`-Direktiven; das passiert ohne unsere Beteiligung im `source` — wir filtern es nicht, wir aktivieren es aber auch nicht aktiv.

---

## 2. Daten-Modell

### 2.1 Top-Level

| Feld      | Typ                     | Pflicht | Bedeutung                                                                 |
|-----------|-------------------------|---------|---------------------------------------------------------------------------|
| `kind`    | `string` = `"diagram"`  | ja      | Für die Dispatcher-Erkennung.                                             |
| `dialect` | `string`                | nein    | Renderer-Dialekt. Default `"mermaid"`. v1 ist `"mermaid"` der einzige akzeptierte Wert; unbekannte Werte fallen auf den Raw-Editor zurück. |
| `diagram` | `DiagramHeader`         | nein    | Render-Metadaten (Theme, Look). Default `{}`.                             |
| `source`  | `string`                | ja      | Der Diagramm-Source-Text in der Sprache aus `dialect`. Mindestens ein nicht-Whitespace-Zeichen. |

Unbekannte Top-Level-Keys bleiben in `doc.extra` und werden beim Schreiben verbatim re-emittiert (Pass-through wie bei allen anderen Kinds).

`dialect` ist als Feld jetzt vorhanden, damit ein späterer Wechsel auf d2 oder PlantUML kein Breaking Change wird. v1 schreibt das Feld nur, wenn es **nicht** dem Default entspricht — der kanonische Markdown-Default-Fall braucht es nicht.

### 2.2 DiagramHeader

| Feld         | Typ                                            | Default      | Bedeutung                                                                  |
|--------------|------------------------------------------------|--------------|----------------------------------------------------------------------------|
| `theme`      | `enum` `default`\|`dark`\|`forest`\|`neutral`\|`base` | `"default"` | Mermaid-Built-in-Theme. Andere Werte werden beim Lesen mit Codec-Warning auf `default` geclampt. |
| `look`       | `enum` `classic`\|`handDrawn`                  | `"classic"`  | Mermaid 10+: `handDrawn` aktiviert den rough.js-Sketch-Stil.               |
| `fontFamily` | `string`                                       | `null`       | Optionale Font-Family-Override. Fehlt → Mermaid-Default.                   |

Pass-through für unbekannte Header-Keys: ja, in `diagram.extra` (analog zu `chart.extra` und `slides.extra`).

**Bewusst draußen:** `securityLevel` ist nicht User-konfigurierbar — wir erzwingen `securityLevel: 'strict'` zentral im Renderer (siehe §5.4). Damit ist HTML im `source` nicht ausführbar; das ist sicherheitsrelevant und gehört nicht in das User-Document.

### 2.3 Mermaid als Source-Sprache

Was als `source` akzeptiert wird, ist exakt das, was Mermaid (Version pinned im `package.json` von `@vance/vance-face`) versteht. Aktuell deckt Mermaid u.a. ab:

| Diagramm-Typ         | Erste Source-Zeile                  | Anmerkung                                       |
|----------------------|-------------------------------------|-------------------------------------------------|
| Flowchart            | `flowchart TD` / `flowchart LR` / … | Primärer Use-Case.                              |
| Sequence Diagram     | `sequenceDiagram`                   |                                                 |
| Class Diagram        | `classDiagram`                      |                                                 |
| State Diagram        | `stateDiagram-v2`                   | `stateDiagram` (alt) wird auch akzeptiert.      |
| ER Diagram           | `erDiagram`                         |                                                 |
| User Journey         | `journey`                           |                                                 |
| Gantt                | `gantt`                             |                                                 |
| Pie Chart            | `pie`                               | Achtung: einfache Pie. Datenreiche Pies → `kind: chart`. |
| Gitgraph             | `gitGraph`                          |                                                 |
| Mindmap              | `mindmap`                           | Möglich, aber **Konvention:** echte Mindmap-Documents nutzen `kind: mindmap` mit markmap. |
| Timeline             | `timeline`                          |                                                 |
| C4                   | `C4Context` / `C4Container` / …     |                                                 |
| Block / Packet / Architecture | `block-beta` / `packet-beta` / `architecture-beta` | Beta-Diagrammtypen — funktionieren, sind aber instabil. |

Die Tabelle ist informativ, nicht erzwingend. Vancetope validiert die Source nicht — Mermaid macht das beim Render und wirft bei kaputter Syntax eine Exception, die im UI als Banner und im LLM-Tool-Result als Fehlertext landet.

**Mermaid's eigenes Frontmatter:** Mermaid erlaubt eine YAML-Front-Matter direkt **innerhalb** der Source (`---\ntitle: …\nconfig:\n  theme: dark\n---\nflowchart TD\n…`). Das ist Mermaid-eigene Syntax und für Vancetope opak — Pass-through, kein Konflikt mit dem Vancetope-Document-Front-Matter (das steht außerhalb der Code-Fence).

**Kanonische Form** (JSON):

```json
{
  "$meta": { "kind": "diagram" },
  "diagram": { "theme": "default", "look": "classic" },
  "source": "flowchart TD\n  A[Start] --> B{Entscheidung}\n  B -->|ja| C[OK]\n  B -->|nein| D[Ende]\n"
}
```

---

## 3. On-Disk-Formate

### 3.1 Markdown (kanonisch)

```markdown
---
kind: diagram
diagram:
  theme: default
  look: classic
---

\`\`\`mermaid
flowchart TD
  A[Start] --> B{Entscheidung}
  B -->|ja| C[OK]
  B -->|nein| D[Ende]
\`\`\`
```

**Reading-Regeln:**

- Front-Matter wie bei allen anderen Kinds (`---`-Fences am File-Anfang). Front-Matter ist optional — ohne ist der Kind aus dem Document-Header-Mapping (`HeaderStrategy`) bekannt.
- Body: Der Codec erwartet **genau eine** ```` ```mermaid ```` (oder ```` ```<dialect> ````) Code-Fence. Inhalt der Fence wird zu `source`.
- Mehrere Fences im Body: erster gewinnt, Codec-Warning, restliche Fences landen in `doc.extra._unparsedBody` als Rohtext (Round-trip-stabil).
- Keine Fence: leerer `source`. Codec-Warning, Render zeigt Empty-State.
- Text vor/nach der Fence wird in `doc.extra._preamble` / `doc.extra._postamble` als Rohtext geparkt — Round-trip-stabil, aber im `Diagram`-Tab nicht sichtbar.

**Writing-Regeln:**

- Front-Matter mit `kind: diagram`. `diagram:`-Block nur, wenn er von Defaults abweicht (mindestens ein Nicht-Default-Feld).
- Body: leerzeilen-getrennt eine einzige ```` ```mermaid ```` Code-Fence mit dem `source`-Inhalt. Trailing-Newline am Source-Ende ist normalisiert (genau eines).
- `_preamble`/`_postamble`/`_unparsedBody` aus `doc.extra` werden in der Reihenfolge `preamble → fence → postamble → unparsedBody` re-emittiert.
- Wenn `dialect != "mermaid"`: das Fence-Info-String ist der Dialekt-Name. Damit ist späterer d2-Support reine Renderer-Erweiterung.

### 3.2 JSON

Identisch zur kanonischen Form aus §2:

```json
{
  "$meta": { "kind": "diagram" },
  "diagram": { "theme": "dark", "look": "handDrawn" },
  "source": "sequenceDiagram\n  Alice->>Bob: Hello\n  Bob-->>Alice: Hi\n"
}
```

- 2-Space-Indent.
- Reihenfolge der Top-Level-Keys: `$meta`, `dialect?`, `diagram`, `source`, dann unbekannte Pass-through-Keys in Insertion-Reihenfolge.
- `source` ist ein **String** (multi-line, mit `\n`). Wer das Document programmatisch baut, fügt vollständig formatierten Source-Text ein. Keine Array-Form, keine pro-Zeilen-Aufteilung.
- `dialect` wird nur emittiert, wenn ≠ `"mermaid"`.

### 3.3 YAML

```yaml
$meta:
  kind: diagram
diagram:
  theme: dark
  look: handDrawn
source: |
  sequenceDiagram
    Alice->>Bob: Hello
    Bob-->>Alice: Hi
```

Single-Document: Top-Level-Mapping mit `$meta: { kind: diagram }` als erstem Key, gefolgt von `dialect?`, `diagram`-Block und `source` als `|`-Literal-Scalar. Block-Style-Mapping, 2-Space-Indent. `|` preserved Newlines ohne Escape-Theater.

### 3.4 Codec-Auswirkung

Eigener leichter Codec `diagramCodec.ts` in `@vance/shared`:

- Markdown → Parse: Front-Matter ablösen, Body nach Mermaid-Code-Fence durchsuchen (`fenced_code` mit Info-String == `dialect`), erste Fence extrahieren, Rest in `extra._preamble`/`_postamble`/`_unparsedBody`.
- Markdown → Write: Front-Matter + `<preamble>\n\n\`\`\`<dialect>\n<source>\n\`\`\`\n\n<postamble>`-Komposition.
- JSON/YAML: identisch zur Items-Codec-Konvention — `$meta`-Wrapper, optionaler `dialect`, `diagram`-Block, `source` als String.

Server-Seite: **kein eigener Endpoint, kein Server-seitiges Mermaid-Rendering**. Der `HeaderStrategy`-Pfad mirrort `kind: diagram` automatisch auf `DocumentDocument.kind`. Der `source` landet als Teil des `inlineText`-Body und ist damit RAG-indizierbar — der LLM kann "das Sequence-Diagramm zur Login-Flow" durchaus per Volltext-Suche wiederfinden.

---

## 4. Server-Pfad

Wie chart, graph, slides: **kein eigener Endpoint**, kein server-seitiger Mermaid-Parser. Diagramme sind Display-Inhalt; das Backend transportiert sie als Body.

`DocumentDocument.kind = "diagram"` über `HeaderStrategy`. Suche/RAG indiziert den `inlineText`-Body (= den vollen Markdown-Wrapper inkl. Mermaid-Source) wie gewohnt.

**LLM-Tool-Pfad** (informativ, gehört in die Tool-Spec): `document_create(kind="diagram", source="flowchart TD\n  ...")` ist der erwartete Aufruf. Tool-Implementation persistiert das Document; der Render-Roundtrip passiert erst, wenn ein Client (Web-UI, später Mobile) das Document öffnet. Damit hat das Backend keine Mermaid-Dependency und keine Render-Latenz im Hot Path.

---

## 5. Web-UI

### 5.1 Editor-Aktivierung

- **`kind === 'diagram'`** + `dialect === 'mermaid'` (oder Default) + Format ∈ {md, json, yaml} → zwei Tabs: `Diagram` (Default) / `Raw`.
- **`kind === 'diagram'`** + unbekannter `dialect` → nur `Raw`-Editor, Banner-Hinweis im Editor: "Unsupported diagram dialect: `<value>`".
- Sonst (kein Diagram-Document): unverändert.

Beim Wechsel `Diagram → Raw` wird das parsed Modell zurück serialisiert; beim Wechsel `Raw → Diagram` reparst der Codec den aktuellen Body und re-rendert.

### 5.2 `Diagram`-Tab

Read-only-Render auf Basis von `mermaid`:

- Adapter `diagramToMermaidInput(doc: DiagramDocument): { source: string, config: MermaidConfig }` baut aus `diagram`-Block die Mermaid-Init-Config (`theme`, `look`, `fontFamily`) und reicht `source` durch.
- Render-Aufruf: `mermaid.render(uniqueId, source).then(({ svg }) => { container.innerHTML = svg })`.
- `mermaid` wird **lazy** geladen (`import('mermaid')`), nicht beim Editor-Boot. Erst beim Aktivieren des `Diagram`-Tabs. Mermaid wiegt ~700 KB minified gzipped — wer kein Diagramm aufmacht, bezahlt das nicht. Markmap macht es bei `kind: mindmap` schon so.
- Layout: Diagramm-Container füllt den Editor-Content auf 65 vh / mind. 420 px Höhe (analog zu Mindmap und Graph). SVG ist initial auf `width: 100%, height: auto` skaliert.
- Pan/Zoom **nicht** in v1. Wer ein zu großes Diagramm hat, scrollt — oder splittet das Diagramm. Pan/Zoom ist §6.1.
- SVG-Download-Button unten rechts: speichert das gerenderte SVG als Datei (`<document.title>.svg`). Reine Client-Action, kein Server-Roundtrip.

### 5.3 `Raw`-Tab

CodeMirror 6 mit Markdown-Mode (für md) bzw. JSON/YAML-Mode. **Innerhalb** des Mermaid-Code-Fences greift kein Mermaid-spezifisches Syntax-Highlighting in v1 — der CodeMirror-Markdown-Modus zeigt den Fence-Inhalt als Code-Block (monospace, leicht abgesetzt), das reicht. Mermaid-spezifischer CodeMirror-Modus existiert nicht out-of-the-box; eigener Modus wäre v2/v3.

Edit am Quelltext, Live-Preview ist v1 nicht synchronisiert — User wechselt auf `Diagram`-Tab, um das Ergebnis zu sehen.

### 5.4 Render-Konfiguration & Sicherheit

Mermaid wird mit folgendem Init aufgerufen — **immer**, nicht User-konfigurierbar:

```js
mermaid.initialize({
  securityLevel: 'strict',  // blockt HTML/JS im source
  startOnLoad: false,       // wir rendern manuell pro Document
  theme: doc.diagram?.theme ?? 'default',
  look: doc.diagram?.look ?? 'classic',
  fontFamily: doc.diagram?.fontFamily ?? undefined,
})
```

`securityLevel: 'strict'` ist Pflicht. Damit kann ein LLM, das via Tool ein Diagram-Document erzeugt, keinen `<script>`-Tag im `source` einschleusen, der dann beim Render im Browser feuert. `click <id> "url"` (Mermaid-eigene Interaktion) bleibt aktiv, wird aber als sichere Link-Navigation behandelt — kein JS-Hook.

### 5.5 Error-Display

Mermaid wirft beim Render eine Exception, wenn `source` syntaktisch kaputt ist. Der `<DiagramView>` fängt das ab und zeigt:

- Banner oben im Diagram-Tab: rotes Alert (`VAlert`) mit der Mermaid-Fehlermeldung (z.B. `Parse error on line 3: Expecting '...' got '...'`).
- Darunter der ursprüngliche Source als Code-Block (read-only, mit Zeilennummern) — damit der User sofort sieht, wo Mermaid stehengeblieben ist.
- Kein Crash, kein leerer Tab — der Editor bleibt bedienbar, der Raw-Tab funktioniert.

Bei LLM-Tool-Calls (z.B. `document_create(kind="diagram", source="...")`) wird die Mermaid-Render-Validierung **nicht** im Tool-Pfad ausgeführt — der Backend persistiert blind, der Fehler erscheint erst beim ersten Client-Render. Begründung: Backend ohne Headless-Browser kann kein Mermaid sicher rendern. Wer den LLM zwingen will, "valid Mermaid" zu schreiben, kann optional einen Validator-Roundtrip via `LightLlmService` mit Render-Probe im Client einrichten — out of scope für v1.

### 5.6 Funktionsumfang v1

| Feature                                | v1 | Notiz |
|----------------------------------------|----|-------|
| Diagramm-Render (Mermaid)              | ✓  | SVG, scoped Container |
| Theme `default`/`dark`/`forest`/`neutral`/`base` | ✓ | über `diagram.theme` |
| Look `classic`/`handDrawn`             | ✓  | Mermaid 10+ |
| Lazy-Load der Library                  | ✓  | erst beim Aktivieren des `Diagram`-Tabs |
| Syntax-Error-Banner                    | ✓  | Mermaid-Exception als Alert |
| SVG-Download                           | ✓  | unten rechts, Filename = Document-Title |
| Pan / Zoom                             | ✗  | siehe §6.1 |
| Mermaid-CodeMirror-Modus               | ✗  | siehe §6.3 |
| Side-by-Side Live-Preview              | ✗  | siehe §6.2 |
| In-Place WYSIWYG-Edit                  | ✗  | nicht geplant — keine Library leistet das gut |
| Mehrere Diagramme pro Document         | ✗  | siehe §6.4 |
| PNG/PDF-Export                         | ✗  | siehe §6.5 |
| Custom-Theme-CSS                       | ✗  | v3+ |
| Klickbare Knoten (Mermaid `click`)     | (◯)| **persistiert** im Source, **aktiviert** im Render (Mermaid eigenes Feature) — wir filtern nicht, wir bewerben nicht |

(◯) = Daten gehen Round-trip-stabil durch, Aktivierung via Mermaid eigener Syntax.

### 5.7 Komponenten

- `<DiagramView>` — top-level Diagram-Tab. Bekommt `:doc: DiagramDocument`, ruft Adapter + Mermaid (lazy), mountet SVG in einen gescopten Container. Hält Error-State und rendert Banner bei Exception.
- `<DiagramDownloadButton>` — kleiner Button unten rechts; serialisiert das aktuelle SVG zu Blob, triggert Download.
- Tab-Bar wie bei mindmap/slides (`content-tab`-Klasse aus `DocumentApp.vue`).

### 5.8 Visuelle Konventionen

- Default-Theme orientiert sich am DaisyUI-Theme über Mermaid's `default`/`dark` — light/dark folgt dem aktiven DaisyUI-Theme (Wechsel des DaisyUI-Themes triggert Re-Render mit passendem Mermaid-Theme).
- SVG wird ohne zusätzlichen Rahmen gemountet, der Editor-Hintergrund schimmert durch. Keine Card, keine Border.
- Render-Latenz typisch <50 ms für kleine Diagramme (<50 Knoten). Loading-Spinner für die initiale Library-Ladung (~700 KB) zeigt ein dezenter Skeleton-Block.

---

## 6. Future (nicht v1)

### 6.1 Pan / Zoom

Mermaid liefert pures SVG ohne eigene Pan/Zoom-Funktionalität. Library wie `svg-pan-zoom` (~10 KB, MIT) lässt sich nachträglich auf den SVG-Knoten anwenden. Sinnvoll, sobald reale Diagramme zu groß für den Editor-Viewport werden — bis dahin reicht Browser-Scrolling.

### 6.2 Side-by-Side Live-Preview

CodeMirror links, Mermaid-Render rechts, beim Tippen mit Debounce (~300 ms) neu rendern. Sobald wir das Pattern haben, gilt es auch für `kind: doc` mit Markdown und `kind: slides` mit Marpit — also Kind-übergreifender Layout-Component-Spec, kein Diagram-Solo. Bis dahin: Tab-Wechsel.

### 6.3 Mermaid-spezifischer CodeMirror-Modus

Eigener CodeMirror-6-Mode für Mermaid-Syntax (Keywords wie `flowchart`, `sequenceDiagram`, Arrow-Operatoren `-->`, Block-Klammern). Erhöht die Editier-Komfortabilität deutlich, ist aber nicht-trivial — kein offizieller Mode existiert, eigene Implementation wäre 200-500 Zeilen Lezer-Grammatik. Wartet auf echte User-Pain.

### 6.4 Mehrere Diagramme pro Document

Aktuell: ein Document = ein Diagramm. Falls Sammeldarstellungen aufkommen (z.B. "System-Übersicht mit fünf Sub-Diagrammen"), wäre die natürliche Form ein `kind: doc`-Markdown-Document mit mehreren ```` ```mermaid ```` Code-Fences — kein Schema-Change am `kind: diagram` nötig. `kind: doc`-Renderer bräuchte dann den Mermaid-Adapter als zusätzlichen Markdown-Renderer-Plugin. Eigener Spec-Punkt am `kind: doc`.

### 6.5 Export — PNG, PDF

`mermaid.render()` gibt SVG; PNG geht über Canvas-Zwischenschritt (`svg-to-png` o.ä., ~5 KB), PDF über `jsPDF` (existiert vermutlich schon im Bundle für `kind: chart`). Server-seitiger Export via Headless-Chromium wäre der saubere Pfad — gehört in den `export`-Pfad eines Document-Operators, nicht in den Editor.

### 6.6 LLM-side Auto-Repair

Wenn der LLM ein syntaktisch falsches Diagramm schreibt, ist das aktuell ein Fehler beim Render. Future-Pattern: `document_create(kind="diagram", source=...)` validiert via `LightLlmService` (Single-Shot LLM-Call mit Mermaid-Render-Probe als Schema-Replacement), retried bei Fehler bis 2x. Erfordert Browser- oder Node-side Mermaid-Headless-Render im Brain — eigenständiger Spec-Punkt, wartet auf Bedarf.

### 6.7 Embed-Direktive in Slides / Markdown-Documents

Ein `kind: slides` oder `kind: doc` referenziert ein `kind: diagram`-Document per Vancetope-URI: `![](vance:document/<id>)` rendert das Diagramm inline. Konvention für `vance:`-URLs gehört in eine eigene Spec, dann hängt diese hier dran (gleicher Punkt wie [doc-kind-slides §6.3](doc-kind-slides.md#63-embed-direktiven-chart-mindmap-)).

### 6.8 Weitere Dialekte: d2, PlantUML

`dialect: "d2"` oder `dialect: "plantuml"`. d2 ist ein npm-Paket (`@terrastruct/d2`), läuft Client-Side, ~300 KB — vergleichbar mit Mermaid in Stil und LLM-Verbreitung. PlantUML braucht einen Render-Server (Java) — nicht vereinbar mit dem v1-No-Backend-Render-Prinzip; nur sinnvoll als Server-side Export-Pfad. Entscheidung kommt erst, wenn echter User-Bedarf da ist.

---

## 7. Offene Punkte

- **Dialect-Validierung beim Schreiben:** akzeptiert der Codec beliebige `dialect`-Werte im Pass-through (für Forward-Compat), oder lehnt er unbekannte Dialekte mit Codec-Warning ab? Vorschlag: akzeptieren mit Warning, Render fällt dann auf Raw-Editor zurück (siehe §5.1). Damit kann ein Future-Vancetope-Client mit d2-Support ein altes Vancetope-v1 Document lesen, ohne dass es kaputt aussieht.
- **Theme-Auto-Switch:** wenn der Browser-User zwischen DaisyUI-Light und DaisyUI-Dark wechselt, soll der `Diagram`-Tab automatisch zwischen Mermaid `default` und `dark` springen? Vorschlag: ja, sofern `diagram.theme` nicht explizit gesetzt ist (also Default-Fall). Bei explizit gesetztem Theme bleibt User's Wahl.
- **Mehrfach-Render-Performance:** wenn ein User das `Diagram`-Tab oft auf und zu klickt, will Mermaid das jedes Mal neu rendern? Cache den letzten SVG-Output, invalidate auf `source`/`diagram`-Change. Triviale Memoization, gehört in `<DiagramView>`-Implementation.
- **Server-side RAG-Indexing:** der `inlineText`-Body enthält die rohe Mermaid-Source. RAG findet "Sequence-Diagramm zum Login-Flow", weil "sequenceDiagram" und "Login" als Tokens auftauchen — das ist OK. Soll man zusätzlich extrahierte Labels (Knoten-Namen, Kanten-Beschriftungen) als strukturiertes Meta-Feld indizieren? v1 nein, weil das einen Server-side Mermaid-Parser brauchen würde, den wir bewusst vermeiden. Falls Suche-nach-Knoten-Name relevant wird, ist Volltext-Fallback meist ausreichend.
- **Document-Title vs. Mermaid-Frontmatter-Title:** Mermaid akzeptiert in seiner eigenen Source-Frontmatter ein `title:`-Feld, das oben über dem Diagramm gerendert wird. Das Vancetope-Document hat ebenfalls einen `title`. Konflikt-Verhalten: beide bleiben unabhängig, der User entscheidet. Wir greifen nicht in den `source` ein.
