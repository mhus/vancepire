# Vancetope — Document Kind `mindmap`

> Specifies the **`mindmap` payload** for documents that carry a hierarchical, ordered set of items rendered as a radial mindmap. Reuses the `tree` schema 1:1 and adds optional per-node visual metadata (color, icon, link, tags) plus document-level rendering options.
> Siehe auch: [doc-kind-tree](doc-kind-tree.md) | [doc-kind-items](doc-kind-items.md) | [web-ui](web-ui.md)

---

## 1. Zweck

`kind: tree` (siehe [doc-kind-tree](doc-kind-tree.md)) modelliert hierarchische Items mit Outliner-UX. `kind: mindmap` ist **dieselbe Hierarchie**, aber:

- mit optionaler Pro-Knoten-Metadata für visuelle Auszeichnung (Farbe, Icon, Link, Tags),
- mit einem **Mindmap-Renderer** statt eines Outliner-Editors — radiales Layout ausgehend vom Wurzel-Item.

**Designprinzip:** Der Topic-Text pro Knoten und ein flüssiges Edit-Handling stehen im Zentrum. Die Zusatzfelder sind **alle optional** — ein Mindmap-Document kann ausschließlich aus `text` + `children` bestehen und voll funktional bleiben. Pflichtfelder über `text` hinaus gibt es bewusst keine.

Trennung von tree:

- **tree** ist textuell-strukturierter Outliner. Edit-fokussiert.
- **mindmap** ist visuell-strukturierte Mindmap. Anschau-fokussiert; in v1 read-only-Render auf einem zweiten Tab, Edit weiterhin im Tree-View.

**Was diese Spec festlegt:**
- Erweitertes Items-Modell (tree-Felder + optionale `color`, `icon`, `link`, `tags`).
- Top-Level-Mindmap-Optionen (`mindmap:` Block — `theme`, `direction`, `initialExpandLevel`).
- Format-Mapping md/json/yaml — derselbe Codec wie tree, mit Pass-through für die neuen Felder.
- Web-UI-Aktivierung (Tab `Mindmap` zusätzlich zu `Tree` und `Raw`).

**Was sie nicht festlegt:**
- Free-form-Knotenpositionen (`x`/`y`). Mindmap-Layouts werden aus der Tree-Topologie automatisch berechnet — sowohl `markmap` als auch `mind-elixir` arbeiten so. Concept-Map-artiges Free-Positioning wäre ein eigenes Kind (`graph`).
- In-Place-Mindmap-Editing (Knoten direkt im radialen Layout drag-&-droppen). Siehe §6.
- Mindmap-spezifische Server-Indexierung — Items leben weiter im `inlineText`-Body.
- Eingebettete Bilder pro Knoten. Bewusst draußen, um die Spec einfach zu halten — Bilder in Mindmaps sind selten der Wert-Treiber, und Hosting (Document-Attachment vs. remote URL) wäre ein eigener Spec-Schritt.

---

## 2. Items-Modell

Pro Item, gleicher Stamm wie tree:

| Feld       | Typ              | Pflicht | Bedeutung                                                                 |
|------------|------------------|---------|---------------------------------------------------------------------------|
| `text`     | `string`         | ja      | Knoten-Topic, ein- bis mehrzeilig.                                        |
| `children` | `Item[]`         | nein    | Untergeordnete Knoten, rekursiv. Fehlend / leeres Array = Blatt.          |

**Mindmap-spezifische Zusatzfelder** (alle optional — keines ist Pflicht, ein Knoten mit nur `text` ist gültig):

| Feld         | Typ        | Bedeutung                                                                                       |
|--------------|------------|-------------------------------------------------------------------------------------------------|
| `color`      | `string`   | Linien- und Textfarbe des Knotens als HTML-Hex (`#rrggbb` oder `#rgb`). Vererbt an Children, sofern diese kein eigenes `color` haben. |
| `background` | `string`   | Hintergrundfüllung der Knoten-Bubble als HTML-Hex.                                              |
| `icon`       | `string`   | Glyph vor dem Topic — Emoji oder kurzer Text. Ein einziges Icon (kein Array).                   |
| `link`       | `string`   | Hyperlink des Knotens (URL) — wird beim Klick geöffnet.                                         |
| `tags`       | `string[]` | Tag-Chips am Knoten. Reine Anzeige, keine semantische Verknüpfung mit Document-Tags.            |

**Farb-Format:** Kanonisch ist **HTML-Hex** — `#rrggbb` (z.B. `#3b82f6`) oder als Kurzform `#rgb` (z.B. `#39f`). Begründung:

- Eindeutig parsebar — keine Locale, keine Token-Auflösung, keine Theme-Abhängigkeit.
- Round-trip-stabil ohne Normalisierungs-Spielraum (genau ein String pro Farbe).
- Universal in Mindmap-/Diagramm-Tools (markmap, mind-elixir, draw.io, Mermaid).
- LLM-Output ist hier zuverlässig — Hex-Codes sind im Trainingsdata gut vertreten.

Beim Lesen werden auch CSS-Named-Colors (`red`, `blue`, …) und `rgb(…)`/`hsl(…)` akzeptiert; beim Schreiben normalisiert der Codec auf `#rrggbb` (kanonische Lower-Case-Sechs-Hex-Form). Alpha/Transparenz ist v1 nicht vorgesehen — wer durchsichtige Knoten will, wartet auf einen späteren Spec-Punkt.

**Forward-Kompatibilität:** Wie bei tree werden zusätzlich, unbekannte Felder per `extra`-Map durchgeschleift. Bekannte Mindmap-Felder leben **flach** neben `text`/`children` — der Tree-Codec kennt sie nicht namentlich, schleift sie aber durch (siehe §3.4).

**Markdown-Limitation:** Markdown kann nur `text` + `children` ausdrücken. Alle Mindmap-Zusatzfelder gehen beim md-Round-trip verloren. Wer ein Mindmap-Document mit Farben/Icons pflegt, hält es in JSON oder YAML — gleiche Konvention wie bei tree für Multi-Field-Items.

**Kanonische Form** (JSON):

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

**Header-Konvention:** wie bei [doc-kind-items §2](doc-kind-items.md#2-items-modell) — sowohl JSON als auch YAML tragen `kind` in einem `$meta`-Mapping am Top-Level. Der `mindmap:`-Block bleibt am Body-Top-Level (nested object, in `$meta` ohnehin gefiltert).

Genau ein Top-Level-Item ist die kanonische Mindmap-Form (das Wurzel-Item wird radial in die Mitte gesetzt). Mehrere Top-Level-Items sind erlaubt — der Renderer behandelt sie als „Forest" und rendert sie als parallele Bäume nebeneinander.

---

## 3. On-Disk-Formate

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

**Reading-Regeln:**
- Front-Matter wie tree (`---`-Fences). `mindmap:`-Block (Mindmap-Optionen) ist optional und steht unter `kind:`.
- Body: identisch zu tree — `\s*[-*]\s+`-Bullets mit 2-Space-Indent, Tabs = 4 Spaces, Skip-Level wird aufs nächst-flache geclampt.
- **Keine Pro-Knoten-Felder** — Markdown hat keine Syntax für Color/Icon/Link auf Bullet-Ebene, die Round-trip-stabil wäre. Dokumentierte Limitation.

**Writing-Regeln:**
- Pre-order DFS, identisch zu tree.
- Pro-Knoten-Mindmap-Felder werden **nicht** geschrieben (ginge beim Lesen verloren — also gar nicht erst rein).
- Top-Level-`mindmap:`-Block bleibt im Front-Matter erhalten (Pass-through wie alle Front-Matter-Keys).

### 3.2 JSON

Identisch zu tree, mit:

- `$meta`-Wrapper für `kind` (siehe [doc-kind-items §2](doc-kind-items.md#2-items-modell)).
- Top-Level-Key `mindmap` (Object) **vor** `items`.
- Pro Item beliebige zusätzliche Keys aus §2 (color/icon/etc.) als Pass-through.

Beim Schreiben:
- 2-Space-Indent.
- Reihenfolge der Top-Level-Keys: `$meta`, `mindmap`, `items`, dann unbekannte Pass-through-Keys in Insertion-Reihenfolge.
- Reihenfolge der Item-Keys: `text`, `children`, dann mindmap-Felder (`color`, `background`, `icon`, `link`, `tags`) in genau dieser Reihenfolge — gefolgt von unbekannten Pass-through-Keys. Felder, die für einen Knoten nicht gesetzt sind, fallen weg (kein `null`-Schreiben).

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

Single-Document: Top-Level-Mapping mit `$meta: { kind: mindmap }` als erstem Key, gefolgt von `mindmap:`-Block und `items` auf derselben Ebene. Block-Style-Sequenzen, 2-Space-Indent. Kein String-Shorthand für Items (selbe Regel wie tree — Trennung Item-Text vs. Sub-Item bliebe sonst mehrdeutig).

### 3.4 Codec-Auswirkung

**Wichtig:** Der bestehende `tree`-Codec (`treeItemsCodec.ts` + Server-`HeaderStrategy`) bleibt **unverändert**. Mindmap-Felder reisen automatisch durch `TreeItem.extra: Record<string, unknown>` mit. Die Mindmap-View liest sie aus `extra`, die Mindmap-Edit-View (wenn sie kommt) schreibt sie ebenfalls in `extra`. Damit kostet `kind: mindmap` keinen neuen Codec, kein neues Server-Mapping — nur Renderer-Code im Web-UI.

Erst wenn die Mindmap-spezifischen Felder in der Editor-UI erstklassig werden (Farb-Picker, Icon-Picker), promotet der Codec sie aus `extra` zu typisierten Properties auf einem `MindmapItem`-Subtyp. Das ist additive Erweiterung, kein Breaking Change.

---

## 4. Server-Pfad

Wie tree und list: **kein eigener Endpoint**, kein server-seitiger Mindmap-Parser. Der `HeaderStrategy`-Pfad mirrort `kind: mindmap` automatisch auf `DocumentDocument.kind`.

Der `mindmap:`-Top-Level-Block ist für den Server transparent — er landet wie alle Front-Matter-Keys (Markdown) bzw. wie alle Top-Level-JSON/YAML-Keys ungeparst im Body und kommt unverändert zurück.

---

## 5. Web-UI

### 5.1 Editor-Aktivierung

- **`kind === 'mindmap'`** + Format ∈ {md, json, yaml} → drei Tabs: `Mindmap` (Default) / `Tree` / `Raw`.
- Sonst (kein Mindmap-Document): unverändert.

Der `Tree`-Tab nutzt **die bestehende `<TreeView>`-Komponente** unverändert — die Hierarchie ist dieselbe. Pro-Knoten-Mindmap-Felder werden in v1 im Tree-View **nicht** angezeigt oder editiert (sie bleiben aber via `extra` Round-trip-stabil).

Der `Mindmap`-Tab ist **read-only render** auf Basis von `markmap-lib` + `markmap-view`. Begründung:

- markmap nimmt unsere Markdown-Bullet-Form direkt entgegen — Adapter ist trivial.
- markmap ist ~50 KB minified, MIT, aktiv gepflegt.
- Read-only-Mindmap deckt den Anschau-Use-Case ab (Brainstorming-Vorlage, Strategie-Entwurf), Edit bleibt im Tree-View bequem.

### 5.2 Funktionsumfang v1

| Feature                                | v1 | Notiz |
|----------------------------------------|----|-------|
| Mindmap-Render (radiales Layout)       | ✓  | markmap |
| Pan / Zoom                             | ✓  | markmap built-in |
| Expand / Collapse pro Knoten           | ✓  | markmap built-in (Klick auf Disclosure) |
| Edit (über Tree-Tab)                   | ✓  | bestehender `<TreeView>` |
| Pro-Knoten-Color/Icon/Link/Tags        | (◯)| **persistiert** (Round-trip), aber **nicht editierbar** und nur teilweise gerendert in v1 |
| In-Place-Edit im Mindmap-Layout        | ✗  | siehe §6 |
| Custom Theme / direction-Optionen      | (◯)| **persistiert** im `mindmap:`-Block, aber UI-Bedienung nur über Raw in v1 |
| Forest (mehrere Wurzeln)               | ✓  | markmap rendert mehrere Top-Level-Bullets nebeneinander |

(◯) = Feature ist nicht aktiv editierbar in v1, aber Daten gehen Round-trip-stabil durch.

### 5.3 Komponenten

- `<MindmapView>` — top-level Mindmap-Tab. Bekommt `:doc: TreeDocument` (gleicher Typ wie TreeView), wandelt es in markmap-Markdown um, instantiiert markmap. Read-only.
- `<TreeView>` — bestehender Tree-Editor, unverändert. Bedient den `Tree`-Tab.
- Tab-Bar wie bei tree (`content-tab`-Klasse aus `DocumentApp.vue`), erweitert auf drei Tabs.

### 5.4 Markmap-Adapter

Adapter ist eine Funktion `treeToMarkmapMarkdown(doc: TreeDocument): string`:

- Pre-order DFS.
- Pro Item: Indent (Tiefe × 2 Spaces) + `- ` + erste Topic-Zeile.
- Wenn `link` gesetzt: Topic wird zu `<text>`.
- `icon` wird als Prefix vor den Topic-Text gesetzt (Emoji direkt, danach ein Leerzeichen).
- `tags`/`color`/`background` werden in v1 **nicht** an markmap durchgereicht (kein direktes markmap-Pendant — color geht über `colorFreezeLevel` global, tags-Render hat markmap nicht). Sie liegen aber im Document und werden bei einer späteren Edit-/Render-Iteration aktiv.
- Top-Level: `mindmap:`-Block aus dem Document wird als markmap-Front-Matter (`---\nmarkmap:\n  ...\n---`) vorangestellt — `theme`, `direction`, `initialExpandLevel` mappen 1:1.

### 5.5 Visuelle Konventionen

- Mindmap-Tab füllt den Editor-Content vollständig (kein zweites Vertikal-Scrolling — markmap nimmt 100% Höhe).
- Pan/Zoom-Hinweis dezent unten rechts („Mausrad zoomt, Drag pannt") als kleiner Help-Tooltip.
- Default-Theme orientiert sich am DaisyUI-Theme via CSS-Variablen — markmap erlaubt CSS-Override, sodass Light/Dark-Mode mitschwimmen.

---

## 6. Future (nicht v1)

### 6.1 In-Place-Mindmap-Editing

`mind-elixir` (https://github.com/ssshooter/mind-elixir-core, MIT, ~70 KB minified) ersetzt markmap im `Mindmap`-Tab. Damit:

- Doppelklick auf Knoten → Topic-Edit inline.
- Drag-&-Drop von Knoten zwischen Eltern (echtes 2D-Re-Parent).
- Kontextmenü pro Knoten: Color-Picker, Icon-Picker, Link-Editor, Tag-Editor.
- Tastatur-Shortcuts wie im Tree-Editor (Tab/Shift+Tab/Enter).

mind-elixir hat ein eigenes Data-Model (`{ topic, id, style, tags, icons, hyperLink, expanded, children }`, plus optional `image`, das wir nicht nutzen); Adapter zwischen unserer `TreeItem`-Form und mind-elixir-Form ist 1:1 — alle in §2 definierten Felder mappen direkt.

Migrations-Pfad: codec bleibt gleich, nur `<MindmapView>` wird ausgetauscht. Tree-Tab und Raw-Tab unverändert.

### 6.2 Aktive Mindmap-Felder im Tree-Editor

Pro-Knoten-Color/Icon/Link/etc. werden auch im Tree-View angezeigt und editierbar (Inline-Picker oder Side-Panel). Damit lebt die Mindmap-Metadata nicht nur im Mindmap-Tab. Sinnvoll erst, wenn echte Nutzer das brauchen — bis dahin reicht der Mindmap-View.

### 6.3 Mindmap-Linker / Cross-Document-Verlinkung

Knoten könnten auf andere Documents im selben Project verweisen (`link: doc:<documentId>` oder `link: vance:document/<id>`). Renderer löst das in einen App-internen Tab-Open auf. Erfordert Convention für `vance:`-URLs — eigener Spec-Punkt.

### 6.4 Persistente Expand/Collapse

Wie bei tree (§6.3 dort): per-User-Setting oder per-Item-Feld. Nicht jetzt.

---

## 7. Offene Punkte

- **Single-Root-Pflicht:** Sollen wir `kind: mindmap` auf genau **ein** Top-Level-Item beschränken? markmap rendert auch Forests, aber UX-mäßig erwartet ein Mindmap-Nutzer einen einzigen radialen Mittelpunkt. Vorschlag: erlauben, aber im Editor warnen, wenn mehr als ein Top-Level-Item vorhanden.
- **markmap vs. mind-elixir Default:** Wenn die erste reale Mindmap-Erstellung zeigt, dass Anschau ohne Edit zu wenig ist, kippt der Default direkt auf mind-elixir. Bis dahin Markmap, weil schlanker Adapter.
- **Tags-Rendering:** markmap hat keine Tag-Anzeige. Entweder als Inline-Code-Spans (`` `tag` ``) ans Topic anhängen oder bei mind-elixir-Migration nativ. Entscheidung pendet bis zum ersten Use-Case.
