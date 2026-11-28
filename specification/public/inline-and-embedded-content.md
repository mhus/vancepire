# Vancetope — Inline & Embedded Content

> Definiert, wie strukturierte Inhalte (Tabellen, Mindmaps, Graphen, Code, Bilder, PDFs, …) in Chat-Messages und Document-Bodies dargestellt werden. Zwei Liefer-Channels, ein gemeinsamer Render-Pfad im Frontend.
> Siehe auch: [web-ui](web-ui.md) · [recipes](recipes.md) · [doc-kind-mindmap](doc-kind-mindmap.md) · [doc-kind-sheet](doc-kind-sheet.md) · [doc-kind-graph](doc-kind-graph.md) · [doc-kind-slides](doc-kind-slides.md)

---

## 1. Zweck

LLMs erzeugen — und User uploaden — Inhalte, die in einer Chat-Konversation auftauchen: Code-Snippets, Tabellen, Mindmaps, Diagramme, Bilder, PDFs. Diese sollen im Web-UI **embedded** dargestellt werden (sortierbare Tabelle, gerenderte Mindmap, PDF-Viewer), in Plain-Text-Clients (Foot-CLI, externe Tools) sauber als Markdown durchlaufen und/oder einen klaren Hinweis hinterlassen, wo der binäre Inhalt liegt.

Wir definieren zwei orthogonale Lieferwege für solche Artefakte:

| Channel | Wo lebt der Inhalt | Lieferform | Wann |
|---------|--------------------|------------|------|
| **Inline** | Im Message-Text selbst (Fenced Code Block) | ` ```<kind>\n<content>\n``` ` | Streambare Text-Artefakte, ephemer, im Chat-Fluss |
| **Embedded** | Im Document-Store, referenziert | Markdown-Link / Image-Link mit `vance:`-URI: `[text](vance:/...)` bzw. `![alt](vance:/...)` | Binär-Inhalte (Bild, PDF, Audio, Video), Uploads, persistierte Deliverables |

Beide Channels landen in der Web-UI bei **demselben Renderer pro Kind**. Der Renderer entscheidet anhand des Liefer-Channels nur, ob er Content direkt rendert (inline) oder das referenzierte Document lädt und dann rendert (embedded). UX-mäßig sieht der User in beiden Fällen ein gleiches Mindmap- bzw. Tabellen-Element — beim embedded-Pfad zusätzlich mit „Open / Download"-Aktionen, die zum Document-Editor führen.

**Was diese Spec festlegt:**
- Fence-Syntax für Inline-Artefakte (`kind` als Language-Tag).
- URI-Schema `vance:` für Embedded-Referenzen (Markdown-Link und Image-Link).
- Frontend-Registry pro `kind` mit Inline- und Embedded-Adapter.
- Fallback-Verhalten für unbekannte Kinds und nicht-renderbare Kombinationen.
- Promote-Pfad (Inline → Embedded, User-Aktion).
- Recipe-/Engine-Instruktion: wie das LLM angewiesen wird, welcher Channel sich für welches Artefakt eignet.

**Was sie nicht festlegt:**
- Inhaltliche Schemata pro `kind` — die liegen in den jeweiligen `doc-kind-*`-Specs (`doc-kind-mindmap`, `doc-kind-sheet`, …).
- Speicherung von Documents im Store — siehe die doc-kind-Specs.
- Multimodal-Upstream zur LLM (wie ein Bild als Pixel an Vision-Modelle geht) — siehe `llm-resource-management.md` Erweiterung Multimodal (separater Spec-Punkt).
- WebSocket-Wire-Format der Chat-Message — siehe `client-protokoll-erweiterbarkeit.md`. Inline-/Embedded-Content lebt **innerhalb** des Message-Body-Markdowns; das Protokoll braucht keine Anpassung.

---

## 2. Inline-Channel — Fenced Code Block mit `kind`-Tag

**Syntax:** Standard-Markdown-Fenced-Code-Block. Der Language-Tag **ist** der `kind`:

````markdown
```mindmap
- Vancetope
  - Brain
    - Engines
  - Foot
  - Face
```
````

````markdown
```table
| Column A | Column B |
| -------- | -------- |
| 1        | 2        |
```
````

````markdown
```java
public record User(String name, int age) {}
```
````

**Regeln:**
- Der erste Token nach den Backticks ist der `kind`. Lowercase, ASCII, kein Whitespace.
- Body ist Plain-Text. Inhaltliches Schema bestimmt das jeweilige Kind (z.B. `mindmap`-Body ist Bullet-Liste laut [doc-kind-mindmap §3.1](doc-kind-mindmap.md#31-markdown), `table`-Body ist Markdown-Tabelle oder CSV laut [doc-kind-sheet](doc-kind-sheet.md), `java`-Body ist Java-Source).
- Optionale Fence-Meta nach dem Kind, kommasepariert, `key=value`-Form: ` ```mindmap theme=dark,direction=right `. Reserviert für renderer-spezifische Hints. Unbekannte Meta-Keys werden ignoriert.
- Standard-Programmiersprachen (`java`, `python`, `sql`, `bash`, …) sind **gültige Kinds**. Der `code`-Renderer (Default für sprach-Tags) liefert syntax-highlighted `<pre>` (CodeMirror Read-Mode). Spezielle Vancetope-Kinds (`mindmap`, `table`, `graph`, `tree`, `sheet`, `records`, …) haben dedizierte Renderer.
- Die Liste der Kinds ist **offen**. Der Server kennt die Liste nicht; das Frontend hat eine Registry und fällt für Unbekannte auf den Plain-Renderer (`<pre>`-Box mit Copy-Button) zurück.

**Streaming:** Inline-Fences werden tokenweise vom LLM gestreamt und während des Eintreffens schon (mindestens als `<pre>`) im UI angezeigt. Sobald der schließende ` ``` ` ankommt, kann der Renderer auf den Spezial-Canvas wechseln, wenn die Registry den `kind` kennt.

---

## 3. Embedded-Channel — Markdown-Link mit `vance:`-URI

**Syntax:** Standard-Markdown-Link- bzw. Image-Link-Syntax. Das Link-Target ist ein `vance:`-URI:

```markdown
Siehe [Q1-Summary](vance:/documents/immobilien/summary.pdf?kind=pdf) für die Details.

![Architektur-Diagramm](vance:/diagrams/architecture.png?kind=image)

Cross-Project-Referenz: [Template](vance://templates-shared/documents/reports/q-template.md?kind=markdown)
```

Zwei Link-Syntaxen, zwei Default-Render-Modi:

| Markdown-Form | Default-Render-Mode | Typische Verwendung |
|---------------|---------------------|---------------------|
| `[text](vance:/...)` | **reference** — kompakte Card / Badge mit Open/Download-Aktionen | Links im Prosa-Fluss, Verweise, Listen |
| `![alt](vance:/...)` | **preview** — Inline-Render des Inhalts (Bild, Mindmap-Render, kleine PDF-Vorschau) | Visuelle Einbettung, Bilder, Diagramme |

Der Default-Mode ist über `?mode=preview` bzw. `?mode=reference` im Query-String überschreibbar.

### 3.1 URI-Schema

```
vance:/<path>                              → aktuelles Project (leere Authority)
vance://<projectId>/<path>                 → Cross-Project, gleicher Tenant (projectId als Authority)
```

Das ist exakt das `file:`-URI-Muster (`file:///local/path` vs. `file://server/path`). Standard-URI-Parser in allen Sprachen verarbeiten es ohne Custom-Code:

- JS: `new URL("vance:/documents/foo.pdf?kind=pdf")` → `protocol="vance:", hostname="", pathname="/documents/foo.pdf", searchParams.get("kind")="pdf"`
- Java: `new URI("vance://immobilien/documents/q1.pdf")` → `getAuthority()="immobilien", getPath()="/documents/q1.pdf"`
- Python: `urlparse("vance:/foo")` → `netloc="", path="/foo"`

**Pfad-Komponente** (`<path>`) ist der `name` des Documents (1:1, inklusive aller Slashes). Beispiele für reale Document-Namen:
- `documents/immobilien/summary.pdf`
- `roadmap/progress.json`
- `diagrams/architecture.png`

Es gibt keinen Magic-Prefix (`documents/` ist nicht implicit) — was im Document als `name` steht, steht im URI-Path. Pfad-Komponenten mit Sonderzeichen werden URI-encoded (Spaces → `%20`).

**Cross-Tenant ist explizit nicht definiert.** Es gibt kein `vance://<tenant>/<project>/...`-Schema. Wer Daten zwischen Tenants schieben will, exportiert und importiert — das ist Workflow, nicht Reference. Resolver akzeptiert keine URIs mit Tenant-Segment.

#### Führender Slash und die slash-lose Form

Der führende Slash in `vance:/<path>` ist **root-absolut** (Pfad ab Projekt-Wurzel). Es gibt zusätzlich eine **slash-lose Form** `vance:<path>` (ohne führenden `/`), deren Bedeutung **domänenabhängig** ist — hier liegt eine leicht zu übersehende Falle:

- **Embedded-Referenz (dieses Dokument — Link-/Image-/Embed-Resolver):** Es gibt **keine** folder-relative Auflösung. Der Resolver strippt einen etwaigen führenden Slash und behandelt den Rest als Projekt-Root-Pfad, d.h. `vance:foo` und `vance:/foo` lösen **identisch** auf. Kanonisch ist die Slash-Form (`vance:/…`) — alle Beispiele oben nutzen sie.
- **Damogran-Compose (`import`/`export`-`from`/`to`, `DamogranUri.resolveVance`):** Hier ist die slash-lose Form **folder-relativ zum Verzeichnis des compose-Dokuments**, und **nur** der führende Slash macht den Pfad root-absolut:
  - `vance:hello.tex` → relativ zum Ordner des compose-Dokuments (in `playground/` also `playground/hello.tex`),
  - `vance:/hello.tex` → root-absolut (`hello.tex` an der Projekt-Wurzel),
  - `vance://other-project/lib/x` → cross-project.

  (Bei leerem `baseDir` — z.B. Inline-`compose_run` ohne Dokument-Ordner — wird die relative Form root-relativ.) Details: `damogran-system.md` §„`vance:`-Pfadauflösung".

**Faustregel:** Wer projekt-absolut adressieren will, schreibt **immer** den führenden Slash (`vance:/<path>`). Das ist in beiden Domänen korrekt; nur die slash-lose Form verhält sich im Compose-Kontext anders.

### 3.2 Query-Parameter

| Parameter | Pflicht | Bedeutung |
|-----------|---------|-----------|
| `kind` | empfohlen | Render-Hint: bestimmt, welchen Canvas das Frontend ohne Metadata-Roundtrip baut. Optional — wenn weggelassen, lädt der Resolver die Document-Metadata und nutzt `document.kind`. |
| `mode` | optional | `preview` oder `reference` — überschreibt den Default aus der Link-Syntax. |
| `caption` | optional | Caption-Text unter dem Artefakt (für Image-Links sinnvoll, da der `alt`-Text bereits in `![alt](...)` steckt). |

Beispiel mit allen Parametern:
```markdown
![Quartals-Cover](vance:/diagrams/q1-cover.png?kind=image&mode=preview&caption=Cover%20Q1%202026)
```

Reserviert für später, **nicht** v1:
- `version=<n>` — spezifische Document-Version (siehe Versionierung-Spec, wenn die kommt)
- Fragment `#anchor` — Scroll-Target innerhalb des gerenderten Documents (z.B. `#item-3` in einem Items-Document)

### 3.3 Kind-Hint — Verhalten

Der `kind`-Hint ist die einzige Möglichkeit, ohne Metadata-Roundtrip zu wissen, welcher Renderer initialisiert wird. Konflikt-Verhalten:

1. **Hint vorhanden, Document-Kind matcht:** First-Paint mit Hint, danach Metadata-Verify silent.
2. **Hint vorhanden, Document-Kind weicht ab:** First-Paint mit Hint, beim Metadata-Load wechselt der Renderer auf den tatsächlichen Kind. Dev-Mode: kleine Warn-Toast („Kind-Hint stimmte nicht — Engine-Drift?"). Prod-Mode: silent fix. **Tatsächlicher Document-Kind gewinnt immer.**
3. **Hint fehlt:** Frontend zeigt kurz einen Skeleton-Loader, lädt Metadata, rendert mit `document.kind`.
4. **Document nicht auflösbar (Pfad stale / Cross-Project ohne Access):** Disabled-Card mit klarer Begründung. Kein Fallback auf Hint-Renderer mit Phantom-Content.

### 3.4 Auflösung

Frontend-Renderer-Pipeline beim Markdown-Render:

1. `marked`-Parser sieht Link/Image-Token mit `href`.
2. Link-/Image-Renderer-Override prüft `href` auf `vance:`-Scheme.
3. **Nicht-`vance:`-Scheme** (`https:`, `http:`, `mailto:`, …) → unverändert weiterreichen, normaler Markdown-Link.
4. **`vance:`-Scheme** → URI parsen, `EmbedRef`-Objekt bauen (siehe §4), an Dispatch-Komponente `<VanceEmbed>` übergeben.
5. `<VanceEmbed>` schaut in die Renderer-Registry (siehe §4) und delegiert an den `embedded`-Adapter des passenden Kinds.

---

## 4. Frontend-Renderer-Registry

Die Web-UI hält eine zentrale Registry, die jedem `kind` zwei optionale Adapter zuordnet:

```ts
type FenceMeta = Record<string, string>

type EmbedRef = {
  path: string                       // URI-Path (= document name), URI-decoded
  project?: string                   // undefined = aktuelles Project
  kindHint?: string                  // aus ?kind=
  mode: 'preview' | 'reference'      // aus ?mode= oder aus Link-Syntax abgeleitet (! → preview)
  caption?: string                   // aus ?caption=
  text: string                       // Link-Text oder Image-alt
  raw: string                        // originaler URI-String
}

type Renderer = {
  inline?: (content: string, meta: FenceMeta) => Component
  embedded?: (ref: EmbedRef) => Component
  // Display-Name für Empty-/Reference-States. Kann fehlen, dann "<kind>".
  label?: string
}

const registry: Record<string, Renderer> = {
  // Vancetope-Kinds (text-basiert, beide Pfade)
  mindmap:  { inline: InlineMindmap,  embedded: EmbeddedMindmap },
  tree:     { inline: InlineTree,     embedded: EmbeddedTree    },
  list:     { inline: InlineList,     embedded: EmbeddedList    },
  items:    { inline: InlineItems,    embedded: EmbeddedItems   },
  records:  { inline: InlineRecords,  embedded: EmbeddedRecords },
  // Binär-only — kein Inline-Adapter
  pdf:      {                          embedded: PdfViewer       },
  image:    {                          embedded: ImageViewer     },
  audio:    {                          embedded: AudioPlayer     },
  video:    {                          embedded: VideoPlayer     },
}
```

Standard-Sprachen-Fences (` ```java`, ` ```json`, ` ```yaml`, …) sind **bewusst nicht** in der Registry — sie fallen auf das normale Markdown-`<pre><code class="language-…">`-Rendering. Begründung: Inline-Code-Snippets im Chat als voller Editor-Canvas überreizen die Optik, und kaputte LLM-Outputs (Action-JSON in ` ```json` gewickelt) würden so unverhältnismäßig prominent aussehen. Konkrete Registry-Belegung siehe §11.4.

**Lookup-Logik beim Rendern:**

1. **Inline-Fence** mit `kind`:
   - Registry hat `kind` + `inline`-Adapter → Adapter rendert.
   - Registry hat `kind` aber **kein** `inline`-Adapter (z.B. `pdf` inline) → Fallback `<pre>` mit dezenter Warnung („`pdf` kann nur als Document angezeigt werden — siehe rechts den Speicher-Button").
   - Kind unbekannt → Fallback `<pre>` mit Copy-Button, Plain-Text-Anzeige.

2. **Embedded-Link** (` [text](vance:/...) ` oder ` ![alt](vance:/...) `):
   - URI parsen, `EmbedRef` bauen.
   - Effective-Kind bestimmen: erst `ref.kindHint`, danach (nach Metadata-Load) `document.kind`.
   - Registry hat Kind + `embedded`-Adapter → Adapter rendert mit dem (Hint-/geladenen) Document.
   - Registry hat Kind aber **kein** `embedded`-Adapter → generische Reference-Card (Name, Icon, Size, „Open / Download").
   - Kind unbekannt → generische Reference-Card.
   - URI nicht auflösbar (Pfad stale / Cross-Project ohne Access) → Disabled-Card mit Grund.

**Preview vs. Reference-Mode bei Embedded:**

- `mode: preview` (Default bei `![]()`-Syntax, oder explizit per `?mode=preview`): Renderer zeigt den Inhalt direkt eingebettet (Bild, kleine PDF-Vorschau erste Seite, gerenderte Mindmap, …). Klick auf das Element öffnet den Document-Editor in neuem Tab.
- `mode: reference` (Default bei `[]()`-Syntax, oder explizit per `?mode=reference`): kompakte Card oder Badge mit Icon, Filename, Größe — klickbar wie ein Link. Kein Inline-Preview.
- User-Toggle: jeder embedded-Block hat im Web-UI eine kleine Mode-Switch-Action („als Karte / als Vorschau"). User-Wahl ist eine View-Preference, ändert das Source-Markdown nicht.

**Channel-spezifische Default-Actions** (UI-Implementierungs-Details in §11.6):

- **Inline-Block:** Primär *Download* (Body als Datei, Filename = `<kind>-<timestamp>.<ext>`) + *Raw* (Toggle render ↔ source, zeigt den Fence-Body im Read-Only-Code-Editor). Sekundär *Copy* (Fence-Body in Zwischenablage) und *Save as Document* (Promote-Pfad §9).
- **Embedded-Block:** Primär *Copy* (Document-Content in Zwischenablage) + *Open* (Tab-Open des Document-Editors). Sekundär *Download* (Original-Datei aus Document-Store).

Raw ist bewusst Inline-only: Inline trägt den Source direkt im Fence-Body und der User möchte oft den raw Source einsehen oder kopieren, gerade bei Mindmap-/Graph-/Table-Kinds, wo der Canvas das Format kaschiert. Embedded zeigt das Document — wer dort die Source-Form will, klickt *Open* und sieht im Document-Editor die Raw-View-Tab.

Alle Actions sind via Hover-Toolbar am Block-Header sichtbar (gleiche Pattern wie ChatGPT/Claude.ai Artifacts).

---

## 5. Fallback-Kette

| Situation | Inline | Embedded |
|-----------|--------|----------|
| Kind bekannt, Renderer vorhanden | Spezial-Canvas | Spezial-Canvas (mit Doc-Load) |
| Kind bekannt, kein passender Adapter (z.B. `pdf` inline) | `<pre>`-Plain + Hinweis | Generische Reference-Card |
| Kind unbekannt | `<pre>`-Plain + Copy-Button | Generische Reference-Card mit Mime/Name |
| Kind-Hint vs. tatsächlicher Document-Kind weicht ab | — | Renderer wechselt auf tatsächlichen Kind nach Metadata-Load (Dev-Toast, sonst silent) |
| URI mit unbekanntem Scheme (`foo:`) | — | Standard-Markdown-Link (nicht von Vancetope angefasst) |
| `vance:`-URI mit stale Pfad (Document existiert nicht) | — | Disabled-Card „Document nicht gefunden: `<path>`" |
| `vance://<project>/`-URI, Project existiert nicht oder kein Read-Access | — | Disabled-Card „Kein Zugriff auf Project `<project>`" oder „Project nicht im Tenant" |
| `vance:`-URI mit Tenant-Segment (z.B. `vance:///<tenant>/<project>/...`) | — | Disabled-Card „Cross-Tenant-Referenzen nicht unterstützt" |
| Inline mit defekter Fence-Syntax (kein Lang-Tag) | `<pre>` ohne Kind, plain | — |

**Wichtig:** Ein Fallback ist nie ein Fehler. Der User sieht im schlechtesten Fall einen kompakten Hinweis-Block — niemals eine leere Fläche oder eine kryptische Stack-Trace-Meldung. Inline-Markdown-Konsumenten (externe Tools, Logs) sehen weiterhin valides Markdown.

---

## 6. Foot-CLI / Plain-Text-Clients

Foot rendert Markdown grundsätzlich textuell (siehe `instructions/foot-ui.md`). Für Inline- und Embedded-Blöcke gilt:

- **Inline-Fences** werden wie normale Markdown-Code-Blöcke angezeigt: Backticks bleiben sichtbar oder werden in einen Box-Frame umgewandelt (Lanterna-Excursion zeigt Box, Default-REPL zeigt raw Backticks). Body ist Plain-Text. Programmiersprachen kriegen ein dezentes Syntax-Highlight wenn JLine/Lanterna das hergibt; sonst monospace.

- **Embedded-Links** (`vance:`-URI) werden als kompakte Reference-Card-Äquivalente gerendert:
  ```
  ┌─ pdf  documents/immobilien/summary.pdf ───┐
  │  Quartalsbericht Q1                       │
  │  → /doc open documents/immobilien/...     │
  │  → /doc download documents/immobilien/... │
  └───────────────────────────────────────────┘
  ```
  Foot nutzt den `?kind=`-Hint aus dem URI direkt für das Icon/Label. Fehlt der Hint, zeigt Foot generisch „document" und fragt erst beim User-Open per WS die Metadata.

- **Externe Links** (`https:`-URI etc.) bleiben als anklickbarer Markdown-Link mit Underline-Format — Klick öffnet System-Default-Browser via OS-Open-Command.

- Foot bietet Slash-Commands `/doc open <path>` und `/doc download <path> [target]`, die mit `vance:`-Pfaden arbeiten (Cross-Project: `/doc open <projectId>/<path>` mit explizitem Project-Token). Damit hat der CLI-User Zugriff auf das Document, ohne dass Foot eigene PDF-/Bild-Renderer braucht.

Externe Plain-Text-Konsumenten (Exporte, Logs) sehen genau dasselbe: der Markdown-Text mit Fenced Blocks und Markdown-Links bleibt korrektes Markdown. `vance:`-URIs sind valide URIs nach RFC 3986 und brechen kein Tool — Worst Case ist ein nicht klickbarer Link-Text.

---

## 7. Recipe-/Engine-Instruktion

Der LLM-Prompt-Prefix (Recipe `promptPrefix` bzw. Engine-Default-Prompt, siehe [recipes §5](recipes.md#5)) instruiert das LLM, wann welcher Channel zu wählen ist. Konvention:

````markdown
## Rich Content Output

You can return structured artifacts in your messages. Use one of two channels:

### Inline — Fenced code block (for everything text-based)
Use a fenced code block with a kind tag for content you generate inline.
Streaming is supported. Kinds you may use:
- `java`, `python`, `sql`, `bash`, `json`, `yaml`, `xml` — code/config
- `table` — Markdown table or CSV
- `mindmap` — bullet-list mindmap (see vance docs)
- `tree`, `graph`, `records`, `items`, `sheet` — structured kinds

Example:
```mindmap
- Topic
  - Subtopic
```

### Embedded — Markdown link with vance: URI (for documents)
Use a Markdown link or image-link with a `vance:` URI ONLY when:
- you have generated a binary artifact (image, PDF) via a tool that returned a document path
- the user explicitly asked to save something as a Document
- you are referencing a Document the user uploaded earlier or that exists in the project

URI form:
- Same project: `vance:/<document-path>?kind=<kind>`
- Cross-project (same tenant): `vance://<projectId>/<document-path>?kind=<kind>`

Always include the `?kind=` hint — the frontend uses it for the initial render
without a metadata roundtrip. The path is the document's name (e.g.
`documents/immobilien/summary.pdf`), 1:1, including all slashes.

Link syntax:
- Reference (card/badge): `[Title](vance:/<path>?kind=<kind>)`
- Preview (inline render, e.g. image): `![alt](vance:/<path>?kind=<kind>)`

Examples:
- Reference a PDF: `Siehe [Q1-Bericht](vance:/documents/q1.pdf?kind=pdf) für Details.`
- Embed a generated image: `![Architektur](vance:/diagrams/arch.png?kind=image)`
- Cross-project: `[Vorlage](vance://templates-shared/reports/q-template.md?kind=markdown)`

Never invent paths. Embedded links must point to documents that exist
(either uploaded, generated via a tool, or referenced from context).
````

**Hard Rules:**

- LLM darf `vance:`-Links **nur** schreiben, wenn es einen **echten** Document-Pfad hat (entweder aus einem Tool-Aufruf, aus Project-Context oder aus User-Upload). Fake-Pfade sind ein Validierungs-Fehler.
- Der Recipe-Validator (Slartibartfast `ValidatingPhase`) prüft `vance:`-Links gegen das Schema; ein Link mit nicht-auflösbarem Pfad führt zu einem Re-Generate-Loop.
- LLM darf kein Tenant-Segment im URI verwenden — Cross-Tenant existiert im Schema nicht.
- `?kind=` ist strongly recommended für jeden `vance:`-Link. Fehlt der Hint, ist das kein Error (Renderer fällt auf Metadata-Load zurück), aber Engine-Recipes flaggen es als Drift.

**Tool-Surface für Document-Erzeugung:**
- `image_generate(prompt, …) -> { path, name, mime }` — erzeugt Bild, persistiert, gibt Document-Path zurück. LLM baut daraus `![alt](vance:/<path>?kind=image)`.
- `document_save(kind, content, name) -> { path }` — persistiert inline-Content als Document (Promote-Trigger; kann auch vom LLM autonom genutzt werden, wenn ein generierter Inhalt explizit als Document gewünscht ist).
- Standard-Document-Tools (`document_create`, `document_update`) existieren ohnehin (siehe `server-tools.md`) und liefern `path` zurück.

---

## 8. Format-Matrix (Default-Liste, offen erweiterbar)

| Kind | Inline-Fence | Embedded-Link-Syntax | Renderer-Notiz |
|------|:------------:|:---------------------|----------------|
**Aktuell registrierte Vancetope-Kinds** (siehe §11.4 für die Implementierung):

| Kind | Inline-Fence | Embedded-Link-Syntax | Renderer |
|------|:------------:|:---------------------|----------|
| `mindmap` | ✓ | `[name](vance:/…?kind=mindmap)` | markmap-Render. |
| `tree` | ✓ | `[name](vance:/…?kind=tree)` | Nested-Bullet-Outline. |
| `list`, `items` | ✓ | `[name](vance:/…?kind=list)` | Flache Bullet-List. |
| `records` | ✓ | `[name](vance:/…?kind=records)` | HTML-Tabelle mit Schema-Header. |
| `image`, `svg` | ✗ | `![alt](vance:/…?kind=image)` | `<img>`-Tag mit Click-to-Zoom-Lightbox. |
| `pdf` | ✗ | `![cover](vance:/…?kind=pdf)` (Preview) bzw. `name` (Reference) | pdfjs-dist Viewer mit Page-Navigation. |
| `audio` | ✗ | `[name](vance:/…?kind=audio)` | HTML5-`<audio>`-Player. |
| `video` | ✗ | `[name](vance:/…?kind=video)` | HTML5-`<video>`-Player. |
| `youtube` | ✓ (URL/ID im Body) | — | YouTube-Iframe via `youtube-nocookie.com` (Privacy-Mode). Fence-Body = `https://youtu.be/<id>`, `https://www.youtube.com/watch?v=<id>` oder bare 11-Char-ID. Meta-Keys: `start=N` (Sekunden-Offset), `title=...` (Caption). Kein Autoplay. Externe Source — kein Document-Store-Pfad. |
| `questions` | ✓ | `[name](vance:/…?kind=questions)` | Wizard im Chat (eine Seite pro Frage, Übersicht, Senden mit strukturierten Antworten); eingebettet/Editor read-only. Siehe [doc-kind-questions](doc-kind-questions.md). |
| `slides` | ✗ | `[name](vance:/…?kind=slides)` | Marpit-Render im Editor-Tab (siehe [doc-kind-slides](doc-kind-slides.md) §5). Embedded-Link öffnet Document. **Bewusst kein Inline-Fence**: Slides sind Präsentations-Artefakte, nicht Chat-Stream-Inhalt; `---` als Slide-Separator innerhalb eines Fenced-Blocks wäre semantisch eine zweite Markdown-Ebene ohne Mehrwert. |

**Deferred / nicht registriert** — fallen auf Standard-Markdown-Rendering:

| Kind | Status | Begründung |
|------|--------|------------|
| `graph` | Editor-only | Drag-Drop-Edges + VueFlow-Render zu verwoben mit Edit-Handlern für eine günstige Read-Only-Adaption. |
| `sheet` | Editor-only | Cell-Formula-Evaluation + Schema-Edit ist nicht-trivial read-only abzubilden. |
| `java`, `python`, `sql`, `json`, `yaml`, `xml`, `bash`, `markdown`, … | Standard-Markdown-`<pre>` | Bewusste Entscheidung: inline-Code-Snippets als voller Editor-Canvas ist visuelles Overshoot. Fallback ist `<pre><code class="language-…">` (marked + DOMPurify). Schützt zusätzlich gegen kaputte LLM-Outputs, die Action-JSON in ` ```json` wickeln. |
| **(unbekannt)** | Fallback `<pre>` | — |

Die Registry ist **offen** — neue Kinds werden im Frontend registriert, kein Server-Eingriff nötig. Recipes/Engine-Prompts dokumentieren den empfohlenen Subset (§10.2); das LLM darf andere Kinds vorschlagen, fällt dann auf den Plain-Renderer.

---

## 9. Promote-Pfad: Inline → Embedded

User-Aktion „Save as Document" auf einem Inline-Block:

1. Frontend liest Fence-Body + Kind.
2. Ruft `POST /brain/{tenant}/documents` mit Body `{ kind, content, name: <user-prompted> }`. Server persistiert als Document.
3. Server antwortet mit `{ path, name }` (Document-Path = `name`-Field).
4. Frontend ersetzt im Chat **lokal** den Inline-Block durch einen Embedded-Link `[<name>](vance:/<path>?kind=<kind>)` bzw. `![<name>](vance:/<path>?kind=<kind>)` (Image-Style für `image`/`svg`-Kinds, Link-Style sonst). Toast bestätigt: „Als Document gespeichert: <name>".
5. Künftige Chat-Antworten der Engine kennen das Document über die Project-Memory-Pipeline und können es per `vance:`-Link referenzieren.

**Original-Message-Inhalt bleibt unverändert** — der Inline-Fence ist Teil des Audit-Trails. Der Embedded-Link ist ein Frontend-State, der durch die Document-Existenz materialisiert wird. Bei einem Reload sehen wir den ursprünglichen Fence wieder — bis der User die Promote-Aktion erneut auslöst oder ein expliziter Edit-Pfad eingebaut wird (nicht v1).

Umgekehrt gibt es **keinen** automatischen Inline→Embedded-Promote durch die Engine. Die Engine entscheidet bei Erzeugung, welcher Channel passt; nachträgliches Verschieben ist User-Sache.

---

## 10. Engine-Integration

Drei Mechanismen sorgen dafür, dass Engines (und damit das LLM) Inline- und Embedded-Content **zuverlässig** nutzen — nicht als „kann der LLM machen, wenn er Lust hat", sondern als zentrales Output-Feature.

### 10.1 Tool `doc_link` — kanonischer Link-Builder

Der Kind eines Documents lebt in der MongoDB-Metadata, nicht im LLM-Kontext. Das LLM kennt zwar (oft) den Pfad oder den Namen eines Documents, aber den verlässlichen Kind muss es server-seitig erfragen. Statt zwei Schritte (`document_find` → manuelle URI-Konstruktion) gibt es **einen** Tool-Call, der das fertige Markdown-Link-String zurückgibt:

```
Tool: doc_link
Purpose: Build a Markdown link to a Document. Resolves path, kind, project,
         applies link-vs-image syntax automatically.

Parameters:
  query       string,    required.  Document-Pfad (z.B. "documents/q1/summary.pdf")
                                    oder Suchquery (z.B. "Q1 Quartalsbericht").
                                    Exakter Pfad-Match hat Vorrang.
  text        string,    optional.  Link-/Alt-Text. Default: document.title,
                                    Fallback: Pfad-Leaf-Segment.
  mode        enum,      optional.  "preview" | "reference". Default abgeleitet
                                    aus kind (siehe unten).
  imageStyle  boolean,   optional.  Force "![...](...)"-Syntax. Default: true für
                                    kind=image, false sonst.
  project     string,    optional.  Cross-Project-Name (gleicher Tenant). Default
                                    = aktuelles Project.

Returns:
  {
    markdownLink: "[Q1-Bericht](vance:/documents/q1/summary.pdf?kind=pdf)",
    path: "documents/q1/summary.pdf",
    kind: "pdf",
    project: null,            // null = aktuelles Project
    title: "Quartalsbericht Q1 2026"
  }

Errors:
  DOCUMENT_NOT_FOUND          query matched keinem Document
  DOCUMENT_AMBIGUOUS          mehrere Treffer; Top-3-Kandidaten im Error-Body
  CROSS_PROJECT_DENIED        project existiert, aber User hat keinen Read-Access
  CROSS_PROJECT_NOT_IN_TENANT project liegt in fremdem Tenant
```

**Default-Mode-Heuristik** im Tool:
- `kind in {image, svg}` → `mode=preview`, `imageStyle=true` → `![alt](...)`
- `kind in {pdf, video}` → `mode=preview`, `imageStyle=false` → `text` aber Renderer zeigt Inline-Preview
- `kind in {audio}` → `mode=reference`, `imageStyle=false` → kompakter Player-Card
- alle anderen → `mode=reference`, `imageStyle=false` → Reference-Card

User-Overrides via `mode`/`imageStyle`-Parameter haben Vorrang.

**Implementierung:** `vance-brain/.../tools/document/DocLinkTool.java`. Resolver nutzt den `DocumentService` (Datenhoheit-Konvention, kein Direct-Repository-Zugriff). Cross-Project-Lookup über `ProjectService.findInTenant(currentTenant, project)` mit Access-Check via `AccessService`. **Niemals** baut die Engine den `vance:`-URI selbst zusammen — der Tool ist die Single-Source-of-Truth für die URI-Form. Bei Schema-Änderung (z.B. neue Query-Parameter) wird genau diese Klasse angepasst.

**Hinweis:** Documents, die von anderen Tools erzeugt werden (`document_create`, `document_save`, `image_generate`, …), geben in ihrer Tool-Response neben dem `path` auch direkt das fertige `markdownLink`-Feld zurück — gleiche Logik wie `doc_link`, nur dass kein zweiter Tool-Call nötig ist. Das LLM kopiert den Link-String aus dem Tool-Result direkt in seine Antwort.

### 10.2 Recipe-Prompt-Snippet — immer im `promptPrefix`

Jedes Engine-Recipe (`eddie.yaml`, `arthur.yaml`, `ford.yaml`, `marvin.yaml`, `vogon.yaml`, `slartibartfast.yaml`) trägt die folgende Sektion fest im `promptPrefix`. Sie ist Engine-übergreifend identisch — Single-Source-of-Truth via YAML-Anchor:

```markdown
## Rich Content & Document Links

Rich artifacts go through two channels:

**Inline** — Fenced code block, for content you generate right now:
- Use ```mindmap, ```table, ```graph, ```tree, ```records, ```items for structured artifacts
- Use ```java, ```python, ```sql, ```json, ```yaml, ```xml, ```bash etc. for code/config
- Body is the content. Streams naturally during generation.

**Embedded** — Markdown link to a Document in the workspace:
- ALWAYS build the link via the `doc_link` tool. It returns the ready-to-insert
  `markdownLink` string with the correct `vance:` URI, kind hint, and link syntax.
- Use it after creating a Document (any `document_*` or `image_generate` tool — their
  responses already include a `markdownLink` field, no extra call needed) or when
  referencing a Document the user mentioned.
- NEVER hand-construct `vance:` URIs. The tool ensures correctness across renames,
  cross-project lookups, and access checks.

Channel choice:
- Quick conversational artifacts (a snippet, a small table, a brainstorm mindmap) → inline.
- Long content (>500 lines), binary outputs (image/pdf), or content the user asks to save → save as Document, then embed the returned link.
```

Token-Kosten: ~220 Tokens pro Turn — vertretbar für ein zentrales Feature. Mit Prompt-Caching (siehe `prompt-caching.md`) ist die Sektion praktisch gratis nach dem ersten Turn pro Session.

**Detail-Manual** unter `_vance/manuals/inline-and-embedded.md` (bundled per Default-Project-Kit, siehe `project-kits-catalog.md`): enthält die volle Format-Matrix, alle Edge-Cases (Cross-Project-URI, Fragment-Anker, Versionierung), Beispiele pro Kind. Wenn das LLM eine Sonderform braucht (selten), kann es das Manual via `document_read` aufrufen — einmaliger Round-trip, danach im Conversation-Memory.

**Skill-Mechanismus ist hier explizit falsch.** Skills sind für Capability-Activation („mach X, wenn der User Y verlangt"). Rich-Content-Output ist eine Always-On-Output-Konvention — Persona-Layer, nicht Skill-Layer. Skill-Description-Matching ist heuristisch; ein Always-On-Feature darf nicht durchrutschen.

### 10.3 Voice-Output — `MarkdownToSpeech`-Strip

Engines erzeugen Markdown einheitlich. Voice-Clients (Mobile-Voice, Foot-mit-TTS, später Web-Voice-Mode) strippen Markdown **client-seitig** vor dem TTS-Synth via `vance-shared/voice/MarkdownToSpeech.java`. Damit bleibt der Engine-Output uniform; nur die Client-Render-Pipeline unterscheidet sich.

**Strip-Regeln v1:**

| Markdown-Konstrukt | Voice-Repräsentation |
|--------------------|---------------------|
| `text` | `text` (URL fällt weg, Link-Text wird gesprochen) |
| `![alt](url)` | `alt` (Alt-Text als Beschreibung) |
| `text` mit leerem `text` | „Link zu `<host>`" (host aus URL extrahiert) |
| ` ```<kind>\n…\n``` ` | „(Code-Block mit N Zeilen)" — Body wird **nicht** vorgelesen |
| Headers (`#`/`##`/…) | Plain-Text + Punkt am Satzende (TTS-Pause-Hint) |
| Bullet-List (`- ` / `* `) | „Erstens: …; Zweitens: …; …" |
| Numbered-List (`1. ` etc.) | „Eins: …; Zwei: …; …" |
| Bold/Italic (`**…**`, `_…_`, `__…__`) | Marker entfernt, Text bleibt |
| Inline-Code (`` `…` ``) | Text ohne Markierung |
| Horizontal-Rule (`---`, `***`) | Pause-Token (zwei Punkte für TTS) |
| Tabellen (Pipe-Syntax) | „(Tabelle mit X Zeilen, Y Spalten)" — Inhalt wird nicht vorgelesen |
| Inline-Math (`$...$`, `\(...\)`) | LaTeX-Quelltext wird als Plain-Text vorgelesen (z.B. „backslash frac k over 2 hoch 2n") |
| Block-Math (`$$...$$`, `\[...\]`) | LaTeX-Quelltext wird als Plain-Text vorgelesen, mit Pause-Token (zwei Punkte) davor und danach |
| HTML-Tags (`<br>`, `<span>`, …) | gestrippt |
| Footnote-Refs (`[^1]`) | gestrippt |

**Wo der Strip sitzt:** Client-seitig in der TTS-Pipeline. Server sendet rohes Markdown über WebSocket. Voice-Client (Mobile-Voice-Layer, Foot-TTS-Subscriber) ruft `MarkdownToSpeech.strip(message)` und gibt das Ergebnis an den System-TTS (iOS/Android Speech-Synthesis, oder Cloud-TTS wenn konfiguriert).

**Java-Spec-Stub:**
```java
package de.mhus.vance.shared.voice;

public final class MarkdownToSpeech {
    /** Convert Markdown to voice-friendly plain text. Idempotent on plain text. */
    public static String strip(String markdown) { ... }
}
```

Liegt in `vance-shared`, weil sowohl Java-Foot (TTS-Subscriber-Mode) als auch perspektivisch ein Brain-Side-Push (z.B. Notification-TTS) es nutzen. Mobile (TypeScript) bekommt eine port-gleiche `markdownToSpeech.ts` in `@vance/shared/voice/` — Test-Suite mit gleichen Golden-Inputs (siehe `web-ui.md`).

**Eddie-Recipe-Note:** Eddie nutzt **dieselbe** Rich-Content-Section wie alle anderen Engines (§10.2). Es gibt **keinen** Voice-Spezial-Recipe. Eddie darf Markdown-Links und Inline-Fences ausgeben; die Strip-Pipeline normalisiert das pro Client. Das hält das Engine-Output uniform und vermeidet Recipe-Bifurkation („Voice-Eddie" vs. „Text-Eddie") — Output-Channel wird vom Client gewählt, nicht vom LLM.

**Test-Surface:** `MarkdownToSpeechTest` in `vance-shared/src/test/...` mit Golden-Files pro Regel — typische Engine-Output-Samples (mit Embed-Link, mit Mindmap-Fence, mit gemischter Bullet-/Header-Struktur) plus die erwartete Voice-Form. Sprach-Locale ist in v1 hardcoded `de` für Connector-Worte („Erstens", „Eins", „Tabelle mit") — späterer i18n-Pass macht das pro Tenant-Locale konfigurierbar.

**Was v1 nicht macht:**
- Sentence-Boundary-Smoothing (SSML-Pause-Markup) — überlassen wir der jeweiligen TTS-Engine.
- Inline-Code-Vorlesen mit phonetischer Aussprache (z.B. „underscore" statt `_`) — Symbolik klingt in TTS uneinheitlich, lieber strippen.
- Sprach-Wechsel innerhalb eines Outputs (Code-Auf-Englisch, Prosa-Auf-Deutsch) — der Strip nimmt alles als eine Locale.

### 10.4 External Link Previews — OpenGraph-Karten für https-Links

Jeder externe `https://`-Link, den der LLM in einer Chat-Reply hinterlässt (web_search-Treffer, User-genannte Quellen, image_search-Source-Pages), bekommt im Web-UI eine Slack-/Telegram-Stil-Vorschaukarte mit `og:title`, `og:description`, `og:image`, `og:site_name`. Der Inline-Link bleibt anklickbarer Text — die Karte erscheint **unter** dem Paragraph als zusätzlicher Kontext.

**Warum nicht pure-Frontend?** Browser-Fetch auf fremde Domains scheitert an CORS — die meisten Sites setzen `Access-Control-Allow-Origin: *` nicht. Slack/Discord/Telegram haben deshalb alle einen Server-Proxy. Vancetope auch: ein dünner `LinkPreviewService` im Brain holt OG-Tags einmal, cached sie tenant-agnostisch in `link_preview_cache` (Mongo, TTL-Index), und antwortet allen Clients via REST-Endpoint.

**Architektur:**

| Schicht | Komponente | Aufgabe |
|---|---|---|
| Brain | `LinkPreviewController` → `GET /brain/{tenant}/link-preview?url=<...>` | JWT-gated CORS-Bypass. Antwortet immer 200 — `ok=false` für tote/unzugängliche Links |
| Brain | `LinkPreviewService` | Fetch (Browser-UA, follow redirects, max 256 KiB body), Jsoup-Parse, OG/Twitter/HTML-Fallbacks, Cache |
| Brain | `LinkPreviewCacheDocument` | Mongo TTL-Index. OK 7 Tage, Failures 60 Min. Tenant-agnostisch |
| Frontend | `@vance/shared/rest/linkPreview.ts` | Wrapping um den REST-Endpoint, in-flight-Dedup, Tab-scoped LRU (50 Einträge) |
| Frontend | `LinkCard.vue` | Karte mit Bild + Titel + Site-Name. IntersectionObserver: fetcht erst beim Scroll-in-View |
| Frontend | `MarkdownView.vue` | Findet pro Paragraph bis zu **drei** externe https-Links, hängt jeweils `LinkCard` als VNode unter den Paragraph |

**OG-Tag-Resolution-Cascade** (jeder Wert nimmt erstes non-blank):
- `title`: `og:title` → `twitter:title` → `<title>`
- `description`: `og:description` → `twitter:description` → `meta[name=description]`
- `image`: `og:image` → `twitter:image` (relative URLs werden gegen die finale Page-URL aufgelöst)
- `siteName`: `og:site_name` → Hostname-Fallback
- `type`: `og:type` (lowercased)

**Non-HTML-Responses:** PDFs, Bilder, Videos etc. haben keine OG-Tags, sind aber legitime Links. Der Service liefert dann eine Minimalkarte mit Filename-aus-Pfad + Hostname + Content-Type-abgeleitetem `type` (`pdf`, `image`, `video`, `audio`, `binary`). UX-Output: „Q1-Report.pdf • example.com".

**Failure-UX:** Wenn der Proxy die URL nicht erreichen kann (4xx/5xx/Timeout/`no_metadata`-Verdict): die Karte zeigt eine gedämpfte „Preview unavailable" mit Hostname. So **sieht der User**, dass der Link tot ist — Phase B's Output-Validator fällt damit als Nebeneffekt mit ab.

**Was wird ausgenommen** (keine Karte):
- `vance:`-URIs → eigenes Embedded-Rendering (§3)
- `mailto:`, `tel:`, `#anchor`, andere Nicht-http-Schemes
- Bildlinks (`![alt](url)`) — Bild rendert selbst, Karte wäre redundant
- Same-origin-Links (ggf. später, v1: alle externen)

**Tuning** (alle via `_vance` / Project / Process Cascade):
- `web.linkPreview.timeoutMs` — Default 4000
- `web.linkPreview.cacheTtlOkHours` — Default 168 (7 Tage)
- `web.linkPreview.cacheTtlFailMinutes` — Default 60
- `web.linkPreview.maxBodyBytes` — Default 262144 (256 KiB)

**Was v1 nicht macht:**
- Pro-User-Setting zum Abschalten der Cards — kommt später als `webui.chat.linkPreview.enabled`
- Foot-CLI rendert keine Cards (plain Markdown bleibt foot's Konvention)
- Mobile-Client: noch keine RN-Card-Komponente (`@vance/shared/rest/linkPreview.ts` ist plattform-neutral, also auch dort nutzbar wenn die Komponente kommt)
- Cross-Origin-Avatare des `og:image`: keine Proxy-Resolution — wird direkt vom Client gefetcht (Bilder haben in der Regel `Access-Control-Allow-Origin: *`)

---

## 11. Web-UI Implementation

Konkrete Umsetzung in `packages/vance-face/`. Die abstrakten Adapter aus §4 hängen an Vue-Komponenten und einer Compile-Time-Registry. Keine Plugin-Mechanik, kein dynamisches Discovery: ein neuer Kind = neue View + Registry-Entry + `mvn install`.

### 11.1 Bestand

Existierende Document-Views in `packages/vance-face/src/document/`:

| Datei | Kind | Codec |
|-------|------|-------|
| `ListView.vue` | `list` | `listItemsCodec.ts` |
| `TreeView.vue` | `tree` | `treeItemsCodec.ts` |
| `MindmapView.vue` | `mindmap` | `mindmapAdapter.ts` (nutzt `treeItemsCodec` als Datenbasis) |
| `RecordsView.vue` | `records` | `recordsCodec.ts` |
| `GraphView.vue` | `graph` | `graphCodec.ts` |
| `SheetView.vue` | `sheet` | `sheetCodec.ts` |

`DocumentApp.vue` kennt heute Kind-Dispatch über expliziten Switch (`sel.kind === 'list'` etc.). Chat-`MessageBubble.vue` rendert aktuell nur `<MarkdownView>` — Fenced-Blocks erscheinen als generisches `<pre><code>`, `vance:`-Links als blanker Markdown-Link. Beides wird im Zuge dieser Spec angehoben.

### 11.2 Mode-Prop auf bestehenden Views

Jede der sechs Views bekommt einen Prop:

```ts
mode: 'editor' | 'inline' | 'embedded'
```

- `'editor'` (heutiges Verhalten): Full-Page, Edit-Controls, Tab-Bar, Edit-State-Management.
- `'inline'`: kompakter Read-Only-Render. Content kommt als `content: string` (Fence-Body), wird durch den existierenden Codec geparst.
- `'embedded'`: kompakter Read-Only-Render. Content kommt als `document: DocumentDto` (aus REST-Load).

Eine Codec-Logik, eine View-Komponente, drei Verwendungs-Modi. **Kein** parallel-Stack `InlineMindmap` vs `EmbeddedMindmap` vs `MindmapView` — der `mode`-Prop schaltet Layout und Toolbar. Edit-Pfade bleiben aktiv nur in `'editor'`.

### 11.3 Neue Views für Binär-Kinds

Neu in `packages/vance-face/src/document/`:

| Datei | Kind | Library |
|-------|------|---------|
| `PdfView.vue` | `pdf` | `pdfjs-dist` (in `web-ui.md` Tech-Stack erwähnt) |
| `ImageView.vue` | `image` | nativ `<img>` + Lightbox-Toggle |
| `AudioView.vue` | `audio` | HTML5 `<audio>` |
| `VideoView.vue` | `video` | HTML5 `<video>` |

Binär-Kinds haben **kein** `'inline'`-Mode (siehe §8). Mit `mode='editor'` rendern sie im Document-Editor als Full-Player; mit `mode='embedded'` als kompakter Inline-Player im Chat.

### 11.4 Registry

Neue Datei `packages/vance-face/src/kindRenderers/registry.ts`. Sie enthält **nur Vancetope-spezifische Kinds** — gewöhnliche Code-/Daten-Sprachen (` ```java`, ` ```json`, ` ```yaml`, …) fallen bewusst auf das Standard-Markdown-`<pre><code class="language-…">`-Rendering, damit eine kaputte LLM-Antwort die ihre Action-JSON in ` ```json` wickelt nicht zu einem fetten Canvas wird.

```ts
import { defineAsyncComponent, type Component } from 'vue'

export type KindRenderer = {
  inline?: Component
  embedded?: Component
  label: string
  icon: string
}

const MindmapView = defineAsyncComponent(() => import('@/document/MindmapView.vue'))
const ListView    = defineAsyncComponent(() => import('@/document/ListView.vue'))
const TreeView    = defineAsyncComponent(() => import('@/document/TreeView.vue'))
const RecordsView = defineAsyncComponent(() => import('@/document/RecordsView.vue'))
const ImageView   = defineAsyncComponent(() => import('@/document/ImageView.vue'))
const PdfView     = defineAsyncComponent(() => import('@/document/PdfView.vue'))
const AudioView   = defineAsyncComponent(() => import('@/document/AudioView.vue'))
const VideoView   = defineAsyncComponent(() => import('@/document/VideoView.vue'))

export const kindRegistry: Record<string, KindRenderer> = {
  // Vancetope structured kinds — share their full View across the three
  // modes (editor / inline / embedded) via the `mode` prop.
  mindmap: { inline: MindmapView, embedded: MindmapView, label: 'Mindmap', icon: '🧠' },
  tree:    { inline: TreeView,    embedded: TreeView,    label: 'Tree',    icon: '🌳' },
  list:    { inline: ListView,    embedded: ListView,    label: 'List',    icon: '•'  },
  items:   { inline: ListView,    embedded: ListView,    label: 'Items',   icon: '•'  },
  records: { inline: RecordsView, embedded: RecordsView, label: 'Records', icon: '▤'  },

  // Binary kinds — embedded only.
  image: { embedded: ImageView, label: 'Image', icon: '🖼' },
  svg:   { embedded: ImageView, label: 'SVG',   icon: '🖼' },
  pdf:   { embedded: PdfView,   label: 'PDF',   icon: '📄' },
  audio: { embedded: AudioView, label: 'Audio', icon: '🔊' },
  video: { embedded: VideoView, label: 'Video', icon: '🎬' },

  // External-source embeds — inline-only, no Document load. Fence
  // body carries the URL or video ID.
  youtube: { inline: YouTubeView, label: 'YouTube', icon: '▶' },

  // Graph + Sheet remain editor-only for now (drag-drop / cell-formula
  // logic too intertwined with edit handlers). Standard Markdown fallback
  // handles them via §5 until their Views grow the `mode` prop.
}

export function resolveRenderer(
  kind: string,
  channel: 'inline' | 'embedded',
): KindRenderer | null {
  const entry = kindRegistry[kind.toLowerCase()]
  if (!entry) return null
  if (channel === 'inline' && !entry.inline) return null
  if (channel === 'embedded' && !entry.embedded) return null
  return entry
}
```

`defineAsyncComponent` für jeden Eintrag → Initial-Bundle bleibt schlank. Pdfjs (~1.5 MB) lädt erst, wenn ein PDF im Chat oder Document-Editor zum ersten Mal auftaucht.

**`CodeView` existiert als Komponente** in `document/CodeView.vue`, ist aber **nicht in der Registry** registriert. Sie steht für später bereit, falls Syntax-highlighting-im-Chat doch Wert hat; bis dahin reicht das Standard-Markdown-Code-Rendering.

### 11.5 `<CodeView>` — verfügbar, aktuell nicht registriert

`<CodeView>` existiert als dünner Wrapper um `<CodeEditor :read-only="true">` mit Kind→Mime-Mapping (`java → text/x-java`, `python → text/x-python`, `json → application/json`, `yaml → application/yaml` etc.). `<CodeEditor>` hat einen `readOnly`-Prop (unabhängig vom `disabled`-Prop, ohne Dimming).

**In der Registry ist sie aktuell nicht eingetragen**, weil das Fenced-Code-Block-Rendering (`<pre><code class="language-…">`) für Chat-Inline-Snippets visuell passender ist als ein voller CodeMirror-Canvas. Wer's umschwenken will, fügt einen Eintrag in `kindRegistry` mit `CodeView` als `inline`/`embedded`-Adapter pro Sprache hinzu — kein weiterer Code-Change nötig.

### 11.6 `<KindBox>` und Channel-Wrapper

Neue Komponente `packages/vance-face/src/components/KindBox.vue` als gemeinsames Frame:

```vue
<template>
  <div class="kind-box border rounded">
    <div class="kind-box-header flex items-center gap-2 px-3 py-2 bg-base-200">
      <span class="kind-icon">{{ icon }}</span>
      <span class="kind-label font-medium">{{ label }}</span>
      <span v-if="title" class="text-base-content/60 truncate">— {{ title }}</span>
      <div class="ml-auto flex gap-1">
        <slot name="actions" />
      </div>
    </div>
    <div class="kind-box-body p-2">
      <slot />
    </div>
  </div>
</template>
```

Dazu zwei Wrapper, die die Channel-Defaults setzen und das Rendering aus der Registry holen:

- `<InlineKindBox kind="..." :content="..." :meta="...">` — Header-Actions: **Download**, **Raw** (toggle), Sekundär-Menü: Copy, Save as Document.
- `<EmbeddedKindBox kind="..." :ref="...">` — Header-Actions: **Copy**, **Open**, Sekundär-Menü: Download.

`<InlineKindBox>` rendert intern den Registry-`inline`-Renderer in `mode='inline'`. Bei Raw-Toggle ersetzt es den Body-Slot durch `<CodeEditor :read-only :mime-type>` mit dem Fence-Body als Source. Toggle-State persistiert pro Block-Position in `useChatViewState()` (oder einem leichtgewichtigen `ref` im umschließenden MessageBubble).

`<EmbeddedKindBox>` löst die `EmbedRef` über den Document-Cache (§11.8) auf, rendert dann den Registry-`embedded`-Renderer in `mode='embedded'`. Während des Loads zeigt es einen Skeleton-Frame in passender Höhe.

Action-Implementierungen:

- **Download (Inline):** `Blob`-Erzeugung aus `content`, `URL.createObjectURL`, programmatischer Klick. Filename `<kind>-<yyyymmddhhmm>.<ext>` mit Extension-Map (`mindmap → md`, `table → md`, `json → json`, `yaml → yaml`, Fallback `txt`).
- **Raw (Inline):** Body-Slot-Switch zwischen Renderer und `<CodeEditor :read-only :mime-type>`.
- **Copy (Embedded):** Bei Text-Kinds Document-Source-String (YAML/JSON/Markdown-Form) in die Zwischenablage. Bei Binär-Kinds: Filename + `vance:`-URI in Clipboard (echtes Binär-Copy via Browser-API unzuverlässig).
- **Open (Embedded):** `window.open('/document/' + projectId + '/' + path, '_blank')` (bzw. Router-Navigate, je nach MPA-Strategie).
- **Download (Embedded, sekundär):** Document-REST-API `GET /brain/{tenant}/documents/<path>/raw` als Blob, gleicher Trigger-Klick wie Inline.
- **Save as Document (Inline, sekundär):** Promote-Pfad §9 — Modal mit Name-Input, dann `POST /brain/{tenant}/documents`, dann lokal Block ersetzen.

### 11.7 Hook in `<MarkdownView>`

`<MarkdownView>` wird von rein-`v-html` (marked + DOMPurify) auf einen **Token-Walker** umgestellt:

```ts
const tokens = marked.lexer(source)
return tokens.map(token => {
  if (token.type === 'code' && token.lang) {
    const { kind, meta } = parseFenceLang(token.lang)
    const r = resolveRenderer(kind, 'inline')
    if (r?.inline) {
      return h(InlineKindBox, { kind, content: token.text, meta })
    }
    // Unbekannter Kind / kein Inline-Adapter → Standard-<pre><code>
  }
  if (token.type === 'link' && token.href.startsWith('vance:')) {
    const ref = parseVanceUri(token.href, { text: token.text, imageStyle: false })
    return h(EmbeddedKindBox, { kind: ref.kindHint ?? 'unknown', ref })
  }
  if (token.type === 'image' && token.href.startsWith('vance:')) {
    const ref = parseVanceUri(token.href, { text: token.text, imageStyle: true })
    return h(EmbeddedKindBox, { kind: ref.kindHint ?? 'image', ref })
  }
  // Alle anderen Tokens: einzeln durch marked.parser([token]) + DOMPurify → v-html
  return h('div', { innerHTML: DOMPurify.sanitize(marked.parser([token])) })
})
```

`parseFenceLang(lang)` zerlegt `mindmap theme=dark,direction=right` in `{ kind: 'mindmap', meta: { theme: 'dark', direction: 'right' } }`. Format v1: erstes Token = Kind, danach optional Whitespace und kommasepariertes `key=value`. Unbekannte Meta-Keys werden vom Renderer ignoriert.

```ts
function parseFenceLang(lang: string): { kind: string; meta: FenceMeta } {
  const [kind, ...rest] = lang.trim().split(/\s+/)
  if (rest.length === 0) return { kind, meta: {} }
  const meta = Object.fromEntries(
    rest.join(' ').split(',').map(p => {
      const [k, ...v] = p.split('=')
      return [k.trim(), v.join('=').trim()]
    }).filter(([k]) => k),
  )
  return { kind, meta }
}
```

`parseVanceUri(href, opts)` baut die `EmbedRef` (§4) aus dem URI:

```ts
function parseVanceUri(href: string, opts: { text: string; imageStyle: boolean }): EmbedRef {
  const url = new URL(href)
  const project = url.hostname || undefined  // empty = current project
  const path = decodeURIComponent(url.pathname.replace(/^\//, ''))
  const kindHint = url.searchParams.get('kind') ?? undefined
  const modeOverride = url.searchParams.get('mode') as 'preview' | 'reference' | null
  const mode = modeOverride ?? (opts.imageStyle ? 'preview' : 'reference')
  const caption = url.searchParams.get('caption') ?? undefined
  return { project, path, kindHint, mode, caption, text: opts.text, raw: href }
}
```

### 11.7.1 Math-Rendering (KaTeX)

LLM-Antworten enthalten regelmäßig mathematische Formeln in LaTeX-Notation. Diese werden im Web-UI via **KaTeX** gerendert — nicht als Fenced-Block-Kind, sondern als **marked-Extension** direkt im Markdown-Parser. Math ist kein `kind` im Sinne der Registry (§11.4), sondern eine Markdown-Erweiterung, die im normalen Prosa-Fluss erkannt wird.

**Warum als marked-Extension und nicht als Kind?** Formeln sind inline-Fluss-Content, keine eigenständigen Artefakte. Sie haben keinen Fence-Body, keinen Document-Store-Pfad, keine Action-Buttons. Eine marked-Extension erzeugt einen eigenen Token-Typ, der vom Token-Walker (§11.7) transparent durchgereicht wird — der Walker braucht keinen speziellen Math-Branch.

**Implementierung in `MarkdownView.vue`:**

```ts
import katex from 'katex'
import 'katex/dist/katex.min.css'

// marked-Extension: zwei Tokenizer/Renderer-Paare
marked.use({ extensions: 
  {
    name: 'mathBlock',     // display math (block-level)
    level: 'block',
    tokenizer(src) {
      const m = /^\$\$([\s\S]+?)\$\$(?:\n|$)|^\\\[([\s\S]+?)\\\/.exec(src)
      if (!m) return
      const math = (m[1] ?? m[2] ?? '').trim()
      return { type: 'mathBlock', raw: m[0], math, displayMode: true }
    },
    renderer: (token) =>
      katex.renderToString(token.math, { displayMode: true, throwOnError: false, strict: 'ignore' }),
  },
  {
    name: 'mathInline',    // inline math
    level: 'inline',
    start(src) { return src.search(/\$|\\\(/) },  // für Inline-Backtracking
    tokenizer(src) {
      const m = /^\$([^\n$][^\n$]*?)\$|^\\\(([\s\S]+?)\\\)/.exec(src)
      if (!m) return
      const math = (m[1] ?? m[2] ?? '').trim()
      // Schutz gegen Währungsangaben: $ 5, $ , etc.
      if (/^\s|\s$/.test(m[1] ?? '')) return
      return { type: 'mathInline', raw: m[0], math, displayMode: false }
    },
    renderer: (token) =>
      katex.renderToString(token.math, { displayMode: false, throwOnError: false, strict: 'ignore' }),
  },
]})
```

**Erkannte Delimiter:**

| Token-Typ | Level | Delimiter | displayMode |
|---|---|---|---|
| `mathBlock` | block | `$$...$$`, `\[...\]` | `true` (zentriert, Block) |
| `mathInline` | inline | `$...$`, `\(...\)` | `false` (inline) |

**DOMPurify:** Die Sanitizer-Config muss `mathMl: true` zusätzlich zu `html: true` setzen, da KaTeX neben HTML-Spans auch MathML-Output (für Screen-Reader) erzeugt:

```ts
DOMPurify.sanitize(html, { USE_PROFILES: { html: true, mathMl: true } })
```

**KaTeX-Optionen:**

| Option | Wert | Begründung |
|---|---|---|
| `throwOnError` | `false` | Kaputte Formeln → roter Fehler-Span statt Render-Abbruch der gesamten Message |
| `strict` | `'ignore'` | Toleranter Parser-Modus (wie in `TexPreview.vue`); akzeptiert nicht-strict-konforme LaTeX-Befehle |
| `displayMode` | vom Token-Typ | `true` für Block-Formeln (zentriert), `false` für Inline |

**Foot-CLI / Plain-Text:** Math-Delimiter bleiben als Literaltext stehen. `\(...\)` und `\[...\]` sind auch ohne Renderer lesbar — der Foot zeigt die LaTeX-Quelle. Kein Strip-Schritt nötig (siehe §10.3 für Voice).

**Abgrenzung zum TeX-Addon:** Das serverseitige `vance-addon-brain-tex` kompiliert echte `.tex`-Dateien zu PDF (via `latexmk` / tex2pdf-Webservice). Die Cortex-Komponente `TexPreview.vue` nutzt KaTeX für die Live-Vorschau beim Bearbeiten von `.tex`-Dateien. Die hier beschriebene marked-Extension ist eine **unabhängige** Integration in den allgemeinen Markdown-Renderer — sie nutzt dieselbe KaTeX-Dependency, hat aber keinen Bezug zum TeX-Addon.

### 11.8 Document-Cache

Embedded-Document-Loads gehen durch einen Pinia-Store `packages/vance-face/src/document/documentRefStore.ts`:

```ts
type CacheKey = `${string}::${string}` // `${projectId ?? ""}::${path}`

export const useDocumentRefStore = defineStore('documentRef', {
  state: () => ({
    cache: new Map<CacheKey, DocumentDto>(),
    pending: new Map<CacheKey, Promise<DocumentDto>>(),
  }),
  actions: {
    async resolve(ref: EmbedRef): Promise<DocumentDto> {
      const key: CacheKey = `${ref.project ?? ''}::${ref.path}`
      const hit = this.cache.get(key)
      if (hit) return hit
      const inflight = this.pending.get(key)
      if (inflight) return inflight
      const p = fetchDocument(ref.project, ref.path).then(doc => {
        this.cache.set(key, doc)
        this.pending.delete(key)
        return doc
      })
      this.pending.set(key, p)
      return p
    },
  },
})
```

- Cache-Lebenszeit: **Session** (page-reload löscht). Kein TTL-Ablauf in v1.
- Pending-Map verhindert N-fache parallele Loads desselben Refs (z.B. eine Mindmap, die im Chat fünfmal eingebettet ist).
- WebSocket-Invalidation (`Document_UPDATE` → Cache-Entry droppen) bleibt v2 offen — wer Stale-Sorge hat, reloaded den Tab.

### 11.9 Erweiterung um neuen Kind

Schritte für einen neuen Kind (z.B. `kind: timeline`):

1. View-Komponente `packages/vance-face/src/document/TimelineView.vue` mit `mode`-Prop schreiben.
2. Codec `timelineCodec.ts` (wenn Parse/Serialize nötig).
3. Registry-Eintrag in `kindRenderers/registry.ts` hinzufügen.
4. Engine-Recipe-Snippet (§10.2) erweitern, neuen Kind in die bekannten Kinds aufnehmen.
5. `mvn install` — fertig.

Keine Plugin-Registrierung, kein Hot-Reload-Discovery. Compile-Time-Map mit Type-Check und IDE-Autocomplete. Wenn das Frontend einen unbekannten Kind sieht (z.B. weil ein Engine in einem neueren Build kommt, das Frontend aber alt ist), greift §5 Fallback-Kette automatisch.

---

## 12. Offene Punkte

- **Stale-Pfad-Robustness:** Wenn ein referenziertes Document umbenannt/verschoben wird, bricht der `vance:`-Link. Optionen: (a) optionales `?id=<documentId>`-Fallback als Move-Robust-Reference; (b) Document-Rename-Hook, der alle aktiven Links in Open Chats nachzieht (kompliziert); (c) Akzeptanz der Stale-Card mit „Document umbenannt — neuer Pfad: …" via Server-Lookup. Vorschlag v1: Option (c), additional `?id=` als Tie-Breaker erst v2.
- **Embedded-Block mit Live-Vorschau bei großen Documents:** Soll eine 100-Seiten-PDF als embedded `mode: preview` direkt im Chat alle Seiten laden? V1: nur erste Seite (pdfjs unterstützt Page-Range). User klickt zum Vollbild.
- **Inline-Fence-Limit:** Wir setzen kein Hard-Limit für Inline-Body-Größe, aber praktisch sollten Mindmaps > 200 Items, Tabellen > 500 Zeilen, Code > 1000 Zeilen embedded werden. Recipe-Prompt enthält eine Heuristik („wenn der Inhalt länger als ~500 Zeilen ist, save als Document und schreibe einen `vance:`-Link"). Hard-Enforce nicht v1.
- **Fragment-Anker:** `vance:/<path>?kind=items#item-3` — Scroll-Target innerhalb eines gerenderten Documents. Reserviert für v2; Frontend ignoriert Fragments in v1.
- **Versionsspezifische Refs:** `?version=<n>` für deterministische Verlinkung auf eine konkrete Document-Version. Erfordert Versionierung im Document-Store — eigener Spec-Punkt.
- **Externe URLs als Embedded:** ` ```embed\nkind: pdf\nurl: https://… ` o.ä. — explizit nicht v1, externe Inhalte müssen erst via `document_import_url`-Tool in den Store importiert werden. Dann ist es ein normales Document mit `vance:`-Link.
- **Inline-Fence mit Embedded-Mix:** Darf ein Mindmap-Inline-Body einen `vance:`-Link referenzieren (Knoten verlinkt auf Document)? Indirekt ja, über das `link:`-Feld im Knoten (siehe doc-kind-mindmap §2) — die Verlinkungs-Semantik ist Sache des jeweiligen Kinds, nicht dieser Spec.
- **Same-URI im Mehrfach-Vorkommen:** Wenn die selbe Resource in derselben Message zweimal embedded ist (z.B. einmal Reference, einmal Preview), lädt der Resolver einmal und cached pro `<project,path>`-Schlüssel. Cache-Lebenszeit = Session.
