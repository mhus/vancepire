# Vancetope — Document Kind `slides`

> Specifies the **`slides` payload** for documents that carry a sequence of presentation slides, written as Markdown sections separated by CommonMark thematic breaks (`---`). Renderer is **Marpit** (`@marp-team/marpit`) — a pure markdown→HTML+CSS library, no runtime framework.
> Siehe auch: [doc-kind-mindmap](doc-kind-mindmap.md) | [doc-kind-items](doc-kind-items.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Use-Cases: Strategie-Decks, Brainstorming-Zusammenfassungen, Workshop-Material, Think-Process-Output das "präsentierbar" abgelegt werden soll, Onboarding-Dokumente für neue Projektmitglieder. Eingebettet in Reports, geliefert als Worker-Output, manuell gepflegt im Document-Pool eines Projekts.

Abgrenzungen:

- **data / records / tree**: keine Präsentationsdimension; wenn ein Foliendeck draus werden soll, dann als eigenes `kind: slides`-Document.
- **mindmap**: visuelle Hierarchie, kein lineares Foliendeck.
- **chart**: ein Diagramm pro Document; ein Deck kann mehrere Charts referenzieren (siehe §6.3).

**Designprinzip — Markdown ist die Wahrheit.** Slides sind primär Markdown-Sections, getrennt durch CommonMark Thematic Breaks (`---`). Genau das, was reveal.js, Marp, Slidev und Obsidian Advanced Slides als gemeinsamen Nenner haben. Kein Vancetope-spezifischer Dialekt. Damit ist das Quellformat trivial human-editable, LLM-friendly und round-trip-stabil.

**Designprinzip — Marpit als Renderer, kein Slide-Runtime.** Wir benutzen `@marp-team/marpit` (MIT, TypeScript-nativ, ~15 KB minified ohne Themes). Marpit ist eine reine Funktion `markdown → { html, css }`. Begründung:

- Lib-Charakter (kein Global-State, keine Keyboard-Bindings, keine eigene App-Shell) passt zum Vancetope-Editor-Embedding analog zu `marked` für `kind: doc`.
- Microsoft-getragener Standard (offizielle VS-Code-Extension "Marp for VS Code"), aktiv gepflegt, kein Vendor-Lock.
- Der Slide-Separator ist plain CommonMark — kein proprietärer Syntax, der irgendwann weh tut.
- CSS-Scope ist trivial: Marpit emittiert das Theme-CSS als String, wir wrappen es in einen Container mit Klassen-Prefix oder einem Shadow-Root.

**reveal.js bewusst nicht**: bringt eigenes Theme-System, eigene Runtime, eigene Tastatur-Bindings, eigene Plugins — mehr "App" als "Lib". Wenn wir später keynote-artige Live-Präsentation brauchen, lebt die als separater Export-Pfad (siehe §6.5), nicht als Render-Layer im Editor.

**Was diese Spec festlegt:**

- Markdown als kanonisches Format, `---` als Slide-Separator.
- Optionaler Top-Level-Block `slides` (Theme, Aspect-Ratio, Paginate, Default-Class).
- Per-Slide-Directives via Marpit's HTML-Kommentar-Syntax (`<!-- _class: ... -->`, `<!-- _backgroundColor: ... -->`).
- Speaker-Notes per Marpit-Konvention (`<!-- Speaker note text -->` ohne Underscore-Prefix).
- JSON/YAML-Form als Alternative für maschinelle Erzeugung (Slides als String-Array).
- Web-UI-Aktivierung mit zwei Tabs (`Slides` / `Raw`).

**Was sie nicht festlegt:**

- Live-Präsentationsmodus (Vollbild, Remote-Control, Speaker-Display). v1 ist Slide-Preview im Editor — pfeil-/keyboard-navigierbar, aber kein Fullscreen-Runtime. Siehe §6.5.
- In-Place-WYSIWYG-Editing pro Slide. Edit läuft in v1 ausschließlich über den Raw-Tab (Markdown direkt).
- PDF-Export, PPTX-Export. Marpit kann das nicht direkt; `@marp-team/marp-cli` schon, ist aber CLI-only und v1-überdimensioniert. Siehe §6.4.
- Eigene Theme-Definition pro Document. Themes sind global registriert (DaisyUI-orientiert), nicht inline.
- Interaktive Elemente in Slides (Animationen, Click-to-reveal, Fragments). Bewusst draußen — sobald wir Fragments hätten, drifte wir Richtung reveal.js-Spezial. Statische Slides sind die 95%-Lösung.
- Slide-Composition aus mehreren Documents (Include-Direktiven). Ein Document = ein Deck.

---

## 2. Daten-Modell

### 2.1 Top-Level (kanonisch)

| Feld     | Typ                | Pflicht | Bedeutung                                                                 |
|----------|--------------------|---------|---------------------------------------------------------------------------|
| `kind`   | `string` = `"slides"` | ja  | Für die Dispatcher-Erkennung.                                             |
| `slides` | `SlidesHeader`     | nein    | Deck-Metadaten (Theme, Aspect, Paginate, Default-Class). Default `{}`.    |
| `items`  | `string[]`         | ja      | Slide-Markdown-Strings in Reihenfolge. Mindestens ein Eintrag.            |

Unbekannte Top-Level-Keys bleiben in `doc.extra` und werden beim Schreiben verbatim re-emittiert (Pass-through wie bei allen anderen Kinds).

### 2.2 SlidesHeader

| Feld                | Typ        | Default       | Bedeutung                                                          |
|---------------------|------------|---------------|--------------------------------------------------------------------|
| `theme`             | `string`   | `"default"`   | Theme-Name aus dem registrierten Set. v1: `default`, `dark`, `vance`. |
| `aspect`            | `string`   | `"16:9"`      | `"16:9"` oder `"4:3"`. Andere Werte werden auf `"16:9"` geclampt.   |
| `paginate`          | `boolean`  | `false`       | Folien-Seitennummerierung unten rechts.                            |
| `defaultClass`      | `string`   | `null`        | Wird auf jede Slide angewendet, sofern sie keine eigene `_class`-Direktive trägt. |
| `header`            | `string`   | `null`        | Optionaler Markdown-Header (oben auf jeder Folie).                  |
| `footer`            | `string`   | `null`        | Optionaler Markdown-Footer (unten auf jeder Folie).                 |

Pass-through für unbekannte Header-Keys: ja, in `slides.extra` (analog zu `chart.extra`).

### 2.3 Slide-Inhalt

Jedes `items[i]` ist ein **Markdown-String**, der den Inhalt **einer** Folie beschreibt. Was Marpit pro Folie versteht, entspricht 1:1 dem, was die Marpit-Doku als "directives" und "spot directives" beschreibt:

| Konstrukt                                          | Bedeutung                                              |
|----------------------------------------------------|--------------------------------------------------------|
| `# Title`                                           | Folien-Titel (h1, Markdown wie sonst).                 |
| Normale Markdown-Inhalte                            | Listen, Code-Blocks, Tabellen, Bilder, Links, Emphasis. |
| `<!-- _class: lead -->`                             | Spot-Direktive: setzt Klasse nur für diese Folie.       |
| `<!-- _backgroundColor: #1a1a1a -->`                | Spot-Direktive: Hintergrundfarbe nur für diese Folie.   |
| `<!-- _color: white -->`                            | Spot-Direktive: Textfarbe.                              |
| `<!-- _paginate: false -->`                         | Spot-Direktive: Seitennummerierung auf dieser Folie aus. |
| `<!-- Speaker note in plain comment -->`            | Speaker-Note (Marpit-Konvention: HTML-Kommentar ohne `_`-Prefix-Direktive). |

Das ist der **Marpit-Standard**, kein Vancetope-Dialekt. Was Marpit nicht unterstützt (z.B. `<!-- .slide: data-transition="zoom" -->` aus reveal.js), unterstützen wir auch nicht.

**Kanonische JSON-Form:**

```json
{
  "$meta": { "kind": "slides" },
  "slides": {
    "theme": "default",
    "aspect": "16:9",
    "paginate": true
  },
  "items": [
    "# Vancetope\n\nA Think Tool, not a productivity app.",
    "<!-- _class: lead -->\n\n## Why?\n\n- Focus on thinking\n- Not on managing\n- LLM as the worker, not the toy",
    "## Architecture\n\n- Brain\n- Foot\n- Face\n\n<!-- Each layer has its own deployment cadence. -->"
  ]
}
```

---

## 3. On-Disk-Formate

### 3.1 Markdown (kanonisch)

```markdown
---
kind: slides
slides:
  theme: default
  aspect: "16:9"
  paginate: true
---

# Vancetope

A Think Tool, not a productivity app.

---

<!-- _class: lead -->

## Why?

- Focus on thinking
- Not on managing
- LLM as the worker, not the toy

---

## Architecture

- Brain
- Foot
- Face

<!-- Each layer has its own deployment cadence. -->
```

**Reading-Regeln:**

- Front-Matter wie bei allen anderen Kinds (`---`-Fences am File-Anfang, **bevor** der erste Folien-Content). Front-Matter ist optional — ohne Front-Matter ist der Kind aus dem Document-Header-Mapping (`HeaderStrategy`) bekannt.
- Slide-Separator: **CommonMark Thematic Break** (`---`, `***`, oder `___` auf einer Zeile, umgeben von Leerzeilen). Kanonisch geschrieben wird `---`.
- Erste Section nach Front-Matter ist `items[0]`. Jeder weitere Thematic Break startet die nächste Section.
- Leerzeilen direkt nach dem Separator werden beim Parsen getrimmt (führende Leerzeilen pro Slide entfernt). Trailing-Whitespace bleibt erhalten.
- HTML-Kommentare innerhalb einer Slide-Section bleiben Teil von `items[i]` — Marpit interpretiert sie zur Render-Zeit.

**Writing-Regeln:**

- Front-Matter mit `kind: slides` und `slides:`-Block (sofern Defaults überschritten).
- Slides werden mit `\n\n---\n\n` joint (Leerzeile + `---` + Leerzeile).
- Trailing-Newline am File-Ende: ja, eine.

### 3.2 JSON

Identisch zur kanonischen Form aus §2:

```json
{
  "$meta": { "kind": "slides" },
  "slides": { "theme": "default", "aspect": "16:9", "paginate": true },
  "items": [
    "# Vancetope\n\nA Think Tool.",
    "## Why?\n\n- Focus"
  ]
}
```

- 2-Space-Indent.
- Reihenfolge der Top-Level-Keys: `$meta`, `slides`, `items`, dann unbekannte Pass-through-Keys in Insertion-Reihenfolge.
- `items[i]` sind **Strings** (multi-line, mit `\n`). Wer eine Slide programmatisch baut, fügt vollständig formatierten Markdown-Text ein.

### 3.3 YAML

```yaml
$meta:
  kind: slides
slides:
  theme: default
  aspect: "16:9"
  paginate: true
items:
  - |
    # Vancetope

    A Think Tool, not a productivity app.
  - |
    <!-- _class: lead -->

    ## Why?

    - Focus on thinking
    - Not on managing
  - |
    ## Architecture

    - Brain
    - Foot
    - Face
```

Block-Style-Sequenzen mit `|`-Literal-Scalars für die Slides (preserve Newlines, kein Escape-Theater). 2-Space-Indent. `$meta:` als erster Top-Level-Key.

### 3.4 Codec-Auswirkung

Eigener leichter Codec `slidesCodec.ts` in `@vance/shared`:

- Markdown → Parse: Front-Matter ablösen, Body an Thematic Breaks splitten, trim-führende Leerzeilen pro Slide.
- Markdown → Write: Front-Matter + Join mit `\n\n---\n\n`.
- JSON/YAML: identisch zur Items-Codec-Konvention — `$meta`-Wrapper, `slides`-Block, `items`-Array.

Server-Seite: **kein eigener Endpoint, kein Slide-Parser**. Der `HeaderStrategy`-Pfad mirrort `kind: slides` automatisch auf `DocumentDocument.kind`. Der `slides:`-Block ist für den Server transparent — wie alle anderen Top-Level-Keys.

---

## 4. Server-Pfad

Wie tree, mindmap, items: **kein eigener Endpoint**, kein server-seitiger Slide-Renderer. Slides sind Display-Inhalt; das Backend transportiert sie als Body.

`DocumentDocument.kind = "slides"` über `HeaderStrategy`. Suche/RAG indiziert den `inlineText`-Body wie gewohnt — Slides sind Volltext-durchsuchbar (LLM kann nach "die Slide mit der Architektur" greifen).

---

## 5. Web-UI

### 5.1 Editor-Aktivierung

- **`kind === 'slides'`** + Format ∈ {md, json, yaml} → zwei Tabs: `Slides` (Default) / `Raw`.
- Sonst (kein Slides-Document): unverändert.

### 5.2 `Slides`-Tab

Read-only-Render auf Basis von `@marp-team/marpit`:

- Adapter `slidesDocumentToMarpitInput(doc: SlidesDocument): { markdown: string, options: MarpitOptions }` baut aus `slides`-Block + `items[]` einen einzigen Markdown-String, den Marpit kennt (mit `---` joint).
- `new Marpit(options).render(markdown) → { html, css }`.
- HTML wird in ein gescoptes Container-Element gemountet, CSS als `<style scoped>` direkt davor injiziert. Wir prefixen den CSS-Selector-Scope per Marpit's `container`-Option, damit DaisyUI/Tailwind-Styles nicht durchschlagen und umgekehrt.
- Layout: vertikaler Slide-Stream **oder** Single-Slide-View mit Pfeiltasten/Buttons. v1: **Single-Slide-View** ist Default; Schalter unten links toggelt auf "alle Slides untereinander" (Stream-Modus für Druckvorschau/Long-Scroll-Reading).
- Navigation: `←` / `→`, `PgUp` / `PgDown`, optional `Home` / `End`. Slide-Index unten mittig (`3 / 12`).
- Thumbnails-Strip (links, schmal, scrollbar) ist **v2**. v1 reicht der Index.

### 5.3 `Raw`-Tab

CodeMirror 6 mit Markdown-Mode (für md) bzw. JSON/YAML-Mode entsprechend. Edit am Quelltext, Live-Preview ist v1 nicht synchronisiert — User wechselt auf `Slides`-Tab, um das Ergebnis zu sehen.

Side-by-Side-Live-Preview (CodeMirror links, Marpit-Render rechts) ist **v2**. Begründung: in v1 wollen wir nicht in den Editor-Layout-Apparat eingreifen; das Pattern lebt erst, wenn mindestens zwei Kinds davon profitieren.

### 5.4 Funktionsumfang v1

| Feature                                | v1 | Notiz |
|----------------------------------------|----|-------|
| Slide-Render (Marpit)                  | ✓  | per-slide HTML + scoped CSS |
| Single-Slide-View + Nav                | ✓  | Tastatur + Buttons |
| Stream-View (alle Slides untereinander) | ✓  | Toggle |
| Theme-Auswahl per Document             | ✓  | `slides.theme`, registrierte Themes |
| Paginate-Toggle                        | ✓  | `slides.paginate` |
| Per-Slide-Direktiven (`_class`, `_backgroundColor`, …) | ✓ | Marpit-Pass-through |
| Speaker-Notes                          | (◯)| **persistiert** im Markdown-Kommentar, **nicht angezeigt** in v1 |
| Thumbnails-Strip                       | ✗  | v2 |
| Side-by-Side Live-Preview              | ✗  | v2 |
| In-Place WYSIWYG-Edit                  | ✗  | v3+ |
| Fullscreen-Präsentationsmodus          | ✗  | siehe §6.5 |
| PDF/PPTX-Export                        | ✗  | siehe §6.4 |
| Bild-Embedding (Document-Attachments)  | (◯)| externe URLs ja, Document-interne Attachments ist eigener Spec-Punkt |

(◯) = Daten gehen Round-trip-stabil durch, aber UI bedient sie noch nicht.

### 5.5 Komponenten

- `<SlidesView>` — top-level Slides-Tab. Bekommt `:doc: SlidesDocument`, ruft Adapter + Marpit, mountet HTML+CSS in Shadow-Root oder gescopten Container.
- `<SlidesNav>` — Index-Anzeige unten, Pfeil-Buttons, Stream/Single-Toggle.
- Tab-Bar wie bei mindmap (`content-tab`-Klasse aus `DocumentApp.vue`).

### 5.6 Themes

v1-Set:

- `default` — heller Hintergrund, dunkler Text, neutrale Serifenlose. Marpit's eingebautes Default reicht.
- `dark` — dunkler Hintergrund, heller Text.
- `vance` — abgestimmt auf DaisyUI-Tokens (CSS-Variablen-basierter Theme, light/dark folgt dem aktiven DaisyUI-Theme).

Themes leben unter `packages/vance-face/src/components/slides/themes/*.css`, sind Marpit-Theme-CSS (registriert via `marpit.themeSet.add(css)`). Selber-Theme-bauen per Document ist v2 — bis dahin reicht das Set.

---

## 6. Future (nicht v1)

### 6.1 Thumbnails-Strip

Links neben der Slide-View ein vertikales Strip mit Mini-Previews. Click springt zur Folie. Marpit kann pro Slide das HTML einzeln liefern (`render(markdown).html` hat Slide-Boundaries), damit lassen sich kleine Previews iframen oder mit CSS-`transform: scale()` einfach realisieren.

### 6.2 Side-by-Side Live-Preview

CodeMirror links, Marpit-Render rechts, scroll-synchronisiert pro Slide. Sobald wir das Pattern haben, gilt es auch für `kind: doc` mit Markdown — also Kind-übergreifender Layout-Component-Spec, kein Slides-Solo.

### 6.3 Embed-Direktiven (Chart, Mindmap, …)

Eine Slide referenziert ein anderes Document im selben Project per Vancetope-URI: `![](vance:document/<id>)` rendert das verlinkte Document inline (Chart wird zu SVG, Mindmap zu markmap-Render, etc.). Konvention für `vance:`-URLs gehört in eine eigene Spec, dann hängt diese hier dran.

### 6.4 Export — PDF, PPTX, HTML

`@marp-team/marp-cli` kann das (Chromium-headless für PDF, OOXML-Generator für PPTX, statisches HTML mit `bespoke`-Player). Server-seitig als Export-Action eines Document-Operators — gehört in den `export`-Pfad (analog zu Records → CSV), nicht in den Editor.

### 6.5 Fullscreen-Präsentationsmodus

Wenn wir keynote-artig zeigen wollen: separater Viewer-Route (`/present/:documentId`), Browser-Fullscreen-API, Pfeil-/Klick-Navigation, optional Speaker-Notes auf einem zweiten Fenster. Render-Engine bleibt Marpit; der Viewer ist additiv. Erst sinnvoll, wenn echte Nutzer das Deck "live halten".

### 6.6 In-Place WYSIWYG-Edit pro Slide

Statt Raw-Markdown-Edit ein Click-into-Slide-Edit (Doppelklick auf Titel ändert h1, Doppelklick auf Bullet-Liste editiert Bullets). Würde Marpit's Output mit `contenteditable`-Patches überschreiben und auf den Markdown-Source zurückprojizieren. Erfordert robusten Markdown-Roundtrip — nicht-trivial, frühestens nachdem die Markdown-Edit-Erfahrung im `kind: doc`-Editor saturiert ist.

### 6.7 Speaker-Notes-Anzeige

Marpit liefert Speaker-Notes pro Slide via `comments`-Array auf jeder rendered Slide. UI-Variante: kleines Panel unter der Single-Slide-View, das die Notes der aktiven Folie anzeigt. Triviale Ergänzung — wartet auf den ersten Use-Case, in dem jemand wirklich Speaker-Notes pflegt.

### 6.8 Theme-Authoring im Editor

User registriert ein neues Theme inline im Document (`slides.themeCss: |\n  ...`). Marpit kann's, aber wir gewinnen Sicherheits-Probleme (User-CSS, das aus dem Container ausbricht) — also v3+ und nur in Verbindung mit Shadow-DOM-Mount.

---

## 7. Offene Punkte

- **Slide-Identität bei Edit:** wenn der User im Raw-Tab Folien umsortiert oder einfügt, gibt es keine stabile Slide-ID. Speaker-Notes, Edit-Cursor-Position etc. werden positional referenziert. Für v1 OK (Raw-Edit, keine UI-State-Mapping pro Slide), aber sobald Thumbnails-Strip + per-Slide-Komponenten ins Spiel kommen, brauchen wir ggf. unsichtbare Slide-IDs (`<!-- _slide-id: ulid-... -->`). Entscheidung schiebt sich auf v2.
- **Default-Aspect:** `16:9` ist Industrie-Default, aber für In-Editor-Preview (Editor-Höhe meist begrenzt) ist `4:3` lesbarer. Ggf. trennen wir "On-Screen-Aspect" (Render-Box) von "Logical-Aspect" (Theme-Layout). v1: nur `16:9`/`4:3` als Theme-Layout, Render-Box passt sich proportional an.
- **Image-Hosting:** externe URLs (`https://…`) funktionieren sofort. Document-interne Bilder (`vance:document/<id>` für ein `kind: image`-Document) brauchen erst den `vance:`-URI-Spec-Punkt aus §6.3. Bis dahin lebt jeder, der Bilder will, mit externen URLs.
- **CSS-Scoping-Strategie:** Marpit's `container`-Option (Klassen-Prefix) **oder** Shadow-DOM-Mount. Klassen-Prefix ist einfacher zu debuggen; Shadow-DOM ist isolationssicherer. Entscheidung beim ersten echten Theme-Konflikt mit DaisyUI — wahrscheinlich Klassen-Prefix reicht, weil Marpit selbst kein utility-CSS (Tailwind-artig) emittiert.
- **Single-Source vs. Slides-Array im Storage:** Markdown speichert linear (Slides als Sections im File), JSON/YAML speichert als Array. Beim Markdown→JSON-Roundtrip via Codec ist das transparent; beim externen Tooling, das nur JSON sieht, muss klar sein, dass `items[i]` ein Markdown-String ist und nicht etwa eine vorab-strukturierte Slide-Repräsentation. Doku-Hinweis reicht.
