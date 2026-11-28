# Cortex — Vereinte Arbeitsumgebung für Chat + Dokumente + Scripting

> Evolution der bestehenden `scripts.html` (ScriptCortexApp) zu einer
> projekt-gebundenen Arbeitsumgebung, in der Chat, Dokumente und Scripte in
> einer Sitzung zusammenliegen. Der Chat wird zum aktiven Begleiter eines
> Doc-Tabs — mit dynamischen, client-registrierten Tools über WebSocket.
>
> Konzept-Quelle: `instructions/cortex.md` (gemeinsam erarbeitet, dort die
> Entscheidungen mit Begründung). Vorgänger-Plan: `planning/archive/script-cortex.md`
> (ScriptCortex existiert produktiv, ist die Basis-Implementierung).

## 1. Ziel

Heute hat der User drei getrennte Erfahrungen: `chat.html` (Konversation),
`documents.html` (Dokumenten-Viewer), `scripts.html` (Script-Editor mit
Hactar-AI-Modal). Sie teilen kein Layout, kein Tool-Set, keinen Kontext.

**Cortex vereint sie in einer Session.** Der User öffnet aus einem Chat
heraus die Cortex-View, sieht Projekt-File-Tree links, ein oder mehrere
geöffnete Dokumente als Tabs, und den Chat als persistentes Panel rechts.
Der Chat-Agent kann das aktuell gebundene Dokument direkt bearbeiten — über
dynamisch registrierte Client-Tools, nicht über Server-Edit-Pfade.

`scripts.html` wird perspektivisch zu einem Filter-/Alias-Einstieg der
gleichen Cortex-View ("Cortex für Code-Files"). Kein paralleles UI mehr.

## 2. Voraussetzungen — was schon existiert

**Grundregel:** Cortex wird **parallel** zu ScriptCortex gebaut. `src/scripts/`
wird **nicht angefasst**. Wenn Cortex produktiv und stabil ist, wird
`src/scripts/` und `scripts.html` **gelöscht**. Bis dahin existieren beide
Welten nebeneinander.

### Framework-Komponenten (geteilt, werden importiert)

Liegen in `vance-face/src/components/` o.ä. — nicht ScriptCortex-spezifisch,
werden von mehreren Editoren genutzt. Cortex importiert wie sie sind.

| Baustein | Ort | Status |
|---|---|---|
| `EditorShell` mit Sidebar / Main / Right-Panel | `vance-face/src/components/` | Produktiv, allgemein |
| `CodeEditor` mit Mime-Type-Switch | `vance-face/src/components/` | Produktiv, allgemein |
| Form-Komponenten (`VButton`, `VInput`, `VModal`, `VSelect`, ...) | `vance-face/src/components/` | Produktiv |
| Doc-Renderer für viele Mime-Types | `vance-face/src/document/` (CodeView, ImageView, SheetView, ChartView, …) | Produktiv — werden als Tab-Renderer wiederverwendet |
| Chat-Komponenten (ChatView, MessageBubble, ChatComposer, ProgressFeed) | `vance-face/src/chat/` | Produktiv — werden in Container-Modus embedded |
| `ChatSession`-Modell mit Projekt-Bindung | Brain | Produktiv (Projekt-Pflicht heute schon) |

### ScriptCortex-interne Komponenten (werden NICHT geteilt)

Liegen unter `src/scripts/` und gehören zur ScriptCortex-App. Cortex erstellt
**eigene Kopien** unter `src/cortex/` und entwickelt sie dort weiter. Kein
Import von `src/scripts/`, keine Extraktion. Das verhindert Kopplung an
ScriptCortex's Lifecycle und macht die spätere Löschung von `src/scripts/`
trivial.

| ScriptCortex-Original (nicht antasten) | Cortex-Pendant (neu, Kopie als Startpunkt) |
|---|---|
| `src/scripts/ScriptCortexApp.vue` | `src/cortex/CortexApp.vue` |
| `src/scripts/components/FileTreeSidebar.vue` | `src/cortex/components/FileTreeSidebar.vue` |
| `src/scripts/components/FileTreeNode.vue` | `src/cortex/components/FileTreeNode.vue` |
| `src/scripts/components/EditorTabs.vue` | `src/cortex/components/EditorTabs.vue` |
| `src/scripts/components/ExecutionDialog.vue` | `src/cortex/components/ExecutionDialog.vue` |
| `src/scripts/components/ValidatePanel.vue` | `src/cortex/components/ValidatePanel.vue` (falls übernommen) |
| `src/scripts/components/HactarPanel.vue` | **wird nicht kopiert** — persistenter Chat ersetzt die Rolle |
| `src/scripts/stores/scriptStore.ts` | `src/cortex/stores/cortexStore.ts` |
| `src/scripts/types.ts` | `src/cortex/types.ts` |

**Lücken die für Cortex neu gebaut werden:**

- Generisches Tab-Renderer-Routing nach Mime/Kind (ScriptCortex hat hardcoded `CodeEditor`)
- Dynamisches Client-Tool-Registry-System (Hactar ist single-shot REST + Polling)
- WS-basierte Tool-Call-Mechanik vom Brain zurück zum Client
- `ChatSession`-Erweiterung um `openDocumentIds` / `chatBoundDocumentId`
- ChatPanel-Container-Variante (heute ist `chat.html` Vollscreen-App)

## 3. Scope

**Drin in v1 (Reihenfolge der Implementierung):**

> Anmerkung Stand 2026-06-11: Phase 1-3 sind erledigt, Phase 4-5 stehen noch aus. "Execute mit Live-Log-Stream" für `.js`/`.mjs` ist die größte Lücke gegenüber ScriptCortex — siehe Phase 5.

- **Parallel-Build:** Cortex entsteht vollständig unter `src/cortex/`. `src/scripts/` und `scripts.html` bleiben **unangetastet**. Kein Import aus `src/scripts/`, kein gemeinsamer Store.
- Neue Page `cortex.html` mit eigenem Vite-Entry, eigener App `CortexApp.vue`
- Eintritt ausschließlich über `chat.html` → Button "In Cortex öffnen" → `cortex.html?sessionId=X`
- Layout: EditorShell mit File-Tree links, Tabs+Editor mittig, Chat-Panel rechts
- Doc-Type-Plugin-Registry: Tab-Renderer wird nach Mime/Kind ausgewählt
- Markdown- und Code-Tab-Renderer (basierend auf CodeEditor) als erste Plugins
- Image-Tab-Renderer als zweites Plugin (read-only View, server-vermittelte Edit-Tools später)
- `ChatSession`-Erweiterung: `openDocumentIds`, `chatBoundDocumentId`
- Auto-Save mit Debounce, dirty-Indicator, Flush bei Close/Switch
- Client-Tool-Registry: Cortex meldet Tools beim Brain via WS für den aktiven Tab an
- Tool-Call-Roundtrip: Brain → WS Tool-Request → Client → Antwort → Brain
- Tool-Set "current doc" (in-memory edit): `getContent`, `replaceRange`, `appendBlock`, `setContent`
- Tool-Set "doc management" (server-side): `listDocuments`, `openDocument`, `createDocument`, `deleteDocument`
- Soft-Lock-Label während Agent arbeitet (kein Hard-Lock)
- Execute-Button bleibt für `.js`/`.mjs` wie ScriptCortex heute (übernommen, nicht neu)
- "Zwei Pointer": viewed vs. bound, Header zeigt Bind-State, Button "Chat hierhin binden"
- Rückweg: Button "Plain Chat" → `chat.html?sessionId=X`

**Nicht in v1:**

- Sticky-Execution-Environment (Snippet 1 → Snippet 2 mit gemeinsamem State) — eigene Architektur-Frage
- Fenced Code-Blocks in Markdown ausführen — V2, sobald V1-Pattern trägt
- Image-Modify-Tools (Crop, Filter, Generate) — Server-Endpoints werden später designed; v1 zeigt Bild nur an
- In-place Projekt-Wechsel innerhalb Cortex — bewusst nicht, anderes Projekt = neue Session
- Multi-Cortex-Side-by-Side (zwei Projekte parallel im selben Tab) — neuer Browser-Tab löst es
- Collaboration / CRDT / Multi-User-gleichzeitig — V1 ist single-user
- Mobile-Layout (Chat untenliegend, einklappbar) — V1 Desktop-first, später nachziehen
- Migration des bestehenden `scripts.html` URL-Aliasing — bleibt parallel, Routing-Frage kommt erst wenn Cortex stabil ist

## 4. Architektur

### 4.1 Datenmodell — `ChatSession`-Erweiterung

```java
// vance-brain ChatSessionDocument (oder analog)
private List<String> openDocumentIds = new ArrayList<>();
private String chatBoundDocumentId; // nullable
```

- `openDocumentIds`: Reihenfolge = Tab-Reihenfolge bei Wiederöffnen
- `chatBoundDocumentId`: muss in `openDocumentIds` enthalten sein oder `null`
- Initial-Wert: leer/null bei neuer Session. Erst gefüllt sobald in Cortex erstmals ein Doc geöffnet wird.
- Updates über `ChatSessionService` (keine direkte Mongo-Manipulation)
- Brain-API: REST-Endpoints zum Update via Cortex-Client, plus WS-Push wenn andere Session-Devices die Änderung sehen sollen (V1: nur REST, kein Cross-Device)

**Per-User vs. per-Session:** `openDocumentIds` und `chatBoundDocumentId`
liegen in V1 **direkt auf `ChatSessionDocument`**, nicht in einer separaten
per-User-Tabelle. Begründung: V1 ist single-user pro Session — Sessions
gehören einem Owner, geteilte Sessions sind kein Feature. Wenn V2 das ändert
(zwei User im selben Chat mit unterschiedlichen Tab-Sets), wird das auf eine
`Map<userId, CortexLayout>` umgestellt; bis dahin ist die flache Form
explizit gewollt und der Migrationspfad ist eine einzige Schema-Erweiterung.

### 4.2 Layout & Routing

**Neue Vite-Entry:** `cortex.html` mit `src/cortex/main.ts` → `CortexApp.vue`.

Layout-Skelett (basierend auf EditorShell):

```
EditorShell
 ├── #topbar:   Projekt · Chat-Titel · Schließen
 ├── #sidebar:  FileTreeSidebar (gefiltert auf Projekt-Docs)
 ├── #main:     EditorTabs + Tab-Renderer-Slot
 └── #right:    ChatPanel (lebt persistent)
```

**Tab-Renderer-Slot:** Ein neuer `<TabRendererHost :document="activeDoc" />`,
der nach `activeDoc.mimeType` / `activeDoc.kind` den passenden Renderer aus
einer Registry auflöst (siehe §4.3).

**ChatPanel:** Refactor des `ChatView` aus `vance-face/src/chat/`, sodass er
in einem Container statt als Vollscreen-Page lebt. Tools-Anzeige (welche
Tools aktiv für aktuellen Bind-Doc) als zusätzliche Sektion über der
Eingabe.

**Routing:**

- `cortex.html?sessionId=X` — Pflicht-Param; ohne → Redirect nach `chat.html`
- `chat.html?sessionId=X` — Plain-Chat-View bekommt Button "In Cortex öffnen"
- Beide Views teilen denselben Chat-Store (kein Server-State-Duplikat)

### 4.3 Doc-Type-Plugin-Registry — Wiederverwendung der Document-Views

`vance-face/src/document/` enthält bereits 20+ spezialisierte Views für die
verschiedenen Doc-Kinds (ChecklistView, ListView, TreeView, RecordsView,
SheetView, ChartView, MindmapView, GraphView, DiagramView, SlidesView,
PdfView, AudioView, VideoView, ImageView, DocxView, XlsxView, YouTubeView,
OfficeEditor, plus generischer CodeView/MarkdownView aus `src/components/`).
Dazu kommen die zugehörigen Codecs (`listItemsCodec`, `checklistCodec`,
`treeItemsCodec`, `recordsCodec`, `chartCodec`, `sheetCodec`, `slidesCodec`,
`diagramCodec`).

**Cortex baut keine parallelen Renderer pro Doc-Type.** Die Registry mapped
`(mime, kind)` auf eine **existierende View** plus den passenden Codec. Cortex
trägt darüber einen einzigen generischen Tab-Shell, der Toolbar (Path,
Reload, Dirty-Indikator, Properties-Deep-Link), Selection-Tracking und
Tool-Set-Registrierung übernimmt.

**Lookup-Reihenfolge in `resolveBinding(doc)`:**

1. **`@vance/kind-registry`** zuerst — `resolveKindFor(doc.kind, doc.mimeType)`. Erfasst addon-contributed Kinds (Calendar) und alle Built-ins, die in die Registry migriert sind. Wenn ein `KindEntry` matcht, mountet der Shell `kindEntry.editor ?? kindEntry.view` und nutzt `kindEntry.parse` / `kindEntry.serialize`. Wenn `parse` fehlt, bekommt die View `:document="DocumentDto"` statt `:doc="model"`.
2. **Hand-rolled Bindings** — für die Kinds, die `DocumentApp.vue` noch hardcodiert dispatcht (list / checklist / tree / records / chart / sheet / graph / mindmap / slides / diagram) plus `image`. Werden in derselben Reihenfolge wie in DocumentApp gefangen.
3. **Catch-all `code`-Binding** — CodeEditor auf dem Roh-Text. Markdown ohne `kind`, Plain-Text, alles Unbekannte.

```typescript
// vance-face/src/cortex/docTypeRegistry.ts (Zusammenfassung)
type BindingMode = 'code' | 'image' | 'typed-model' | 'kind-registry';

interface DocTypeBinding {
  id: string;
  mode: BindingMode;
  editLocation: 'client-memory' | 'server-side';
  view?: Component;       // typed-model
  codec?: DocCodec;       // typed-model
  kindEntry?: KindEntry;  // kind-registry
}

export function resolveBinding(doc: CortexDocument): DocTypeBinding {
  const kindEntry = resolveKindFor(doc.kind, doc.mimeType);
  if (kindEntry) return { id: `kind-registry:${kindEntry.id}`, mode: 'kind-registry', ... };
  // hand-rolled (tree, list, checklist, records, chart, sheet, graph,
  //              mindmap, slides, diagram, image) — first match wins
  // catch-all: code
}
```

**Bootstrap:** `cortex/main.ts` ruft `registerBuiltInKinds()` und `await loadAddonRegistrations()` vor dem Mount auf — identisch zu `document/main.ts`, damit Addon-Kinds zum Render-Zeitpunkt registriert sind.

**Generischer Tab-Shell:** `<DocumentTabShell>` ist die einzige Cortex-eigene
Tab-Komponente. Sie

- löst per Registry die View + Codec auf (Kind-Registry zuerst, dann hand-rolled)
- parst `inlineText` per Codec on-render (computed), serialisiert auf `@update:doc` zurück
- rendert Toolbar einheitlich: Reload, Path, **View/Edit-Toggle** (typed-model + kind-registry), Properties-Deep-Link, Dirty-Indikator, **[binding-id] mime-type**-Debug-Anzeige
- View/Edit-Toggle resettet bei Tab-Switch auf "View"; im "Edit"-Modus zeigt der Shell den Raw-CodeEditor (gleiches Selection-Tracking-Wiring wie der Code-Mode)
- hängt den optionalen `selectionAdapter` an die View (Code/Markdown haben
  Text-Selection, Sheet/Tree haben Cell-/Knoten-Selection, Image/PDF haben
  in V1 keine — Adapter-Interface noch offen, siehe §6)
- emittiert `update` für Dirty-Tracking und Auto-Save

**Folge für die existierenden Cortex-Renderer:** `CodeTabRenderer.vue` und
`ImageTabRenderer.vue` werden gelöscht. Ihre Toolbar-Logik wandert in
`<DocumentTabShell>`, ihre View-Komponenten kommen direkt aus
`src/components/` (CodeEditor) bzw. `src/document/` (ImageView).

**Voraussetzung:** Die Views in `src/document/` müssen sich als pure
Komponenten verhalten (Model rein, Change-Event raus). Audit-Ergebnis (Stand
2026-06-11): praktisch alle Views sind bereits pure oder mit minimalem
Prop-Wrapper nutzbar. Keine NEEDS_BIG_REFACTOR-Fälle.

**View-Inventar — Cortex-Tauglichkeit pro Doc-Type:**

| Mime/Kind | View | Edit? | Cortex-Status | Bemerkung |
|---|---|---|---|---|
| `text/markdown` | `MarkdownView` (lesen) / `CodeEditor` (Edit) | ✓ | PURE | Edit via CodeEditor, optional Preview-Toggle |
| `text/*`, `application/*` (Code) | `CodeEditor` aus `src/components/` | ✓ | PURE | `CodeView` ist read-only — für Cortex-Edit `CodeEditor` |
| `kind: checklist` | `ChecklistView` | ✓ | PURE | Editor-Mode emittiert `@update:doc` typisiert |
| `kind: list` | `ListView` | ✓ | PURE | `@update:doc` mit `ListDocument` |
| `kind: tree` | `TreeView` | ✓ | PURE | `@update:doc` mit `TreeDocument`, rekursive Komponente |
| `kind: records` | `RecordsView` | ✓ | PURE | Schema + Tabellen-Edit, `@update:doc` typisiert |
| `kind: sheet` | `SheetView` | ✓ | NEEDS_SMALL_REFACTOR | Pflicht-Prop `doc: SheetDocument` (statt optional) — Wrapper im Tab-Shell reicht |
| `kind: chart` | `ChartView` | ✓ | PURE | Editor-Mode mit Toolbar/Sidebar, `@update:doc` |
| `kind: graph` | `GraphView` | ✓ | PURE | Vue-Flow Drag/Connect, `@update:doc` |
| `kind: mindmap` | `MindmapView` (lesen) / `TreeView` (Edit) | ~ | READ_ONLY_OK | markmap-view read-only; Edit läuft über TreeView mit gleicher TreeDocument-Struktur |
| `kind: diagram` | `DiagramView` | ✗ | READ_ONLY_OK | Mermaid-Render; Edit erfolgt im Mermaid-Source (also als Code-Tab) |
| `kind: slides` | `SlidesView` | ✗ | READ_ONLY_OK | Marpit-Render; Edit erfolgt im Markdown-Source |
| `image/*` | `ImageView` | ✗ | PURE | `documentContentUrl(doc.id)`, V1 read-only |
| `application/pdf` | `PdfView` | ✗ | PURE | pdfjs canvas-render, read-only |
| `audio/*` | `AudioView` | ✗ | PURE | HTML5 audio |
| `video/*` | `VideoView` | ✗ | PURE | HTML5 video |
| YouTube-Link | `YouTubeView` | ✗ | PURE | Parst Video-ID aus Content |
| `*.docx` | `DocxView` | ✗ | PURE | mammoth → DOMPurify, read-only |
| `*.xlsx` | `XlsxView` | ✗ | PURE | SheetJS → DOMPurify, read-only |
| `*.docx`/`*.xlsx` (mit Office-Backend) | `OfficeEditor` | ✓ | SKIP V1 | Eigene Server-Session-API (`/office/session/{docId}`) — koppelt eng, V1 NICHT in Cortex einbetten |

**Wichtige Erkenntnisse aus dem Audit:**

- **Editierbare Views emittieren typisiertes Model**, nicht Roh-Strings. Die
  Codecs (parse/serialize) liegen folglich im Cortex-Tab-Shell, nicht in den
  Views — Cortex parst beim Open einmal, hält das Model im Store, serialisiert
  beim Save. Die Views sehen nie einen rohen `text/*`-Inhalt.
- **`CodeView` ist read-only**, das eigentliche Code-Editing macht `CodeEditor`
  aus `src/components/`. Cortex bindet für Edit-Tabs immer `CodeEditor`.
- **Diagram/Slides sind Render-only** — der bearbeitete Quelltext ist Markdown
  bzw. Mermaid-Source. Cortex behandelt sie als Code-Tab plus optionalen
  Preview-Slot (V2-Polish, V1 nur Source-Edit).
- **Mindmap teilt sich `TreeDocument`** mit TreeView. Wenn der User in Cortex
  eine Mindmap "bearbeiten" will, mountet Cortex TreeView (Edit) statt
  MindmapView (View) — selber Codec, selbe Daten.
- **OfficeEditor ist eng an ein Server-Session-API gebunden** (`brainFetch`
  auf `office/session/{docId}`). Das ist kein Vue-Modell-Edit, sondern ein
  ONLYOFFICE-Embed mit eigener Lifecycle. **In Cortex V1 nicht integrieren**
  — User mit DOCX/XLSX bleibt für Edit auf `documents.html`.
- **`DocumentPreview`, `DocumentArchives`, `DocumentIcon`** sind Host-UI in
  `DocumentApp.vue`, keine Inhalts-Views. Bleiben dort.

**Tool-Set wird automatisch dynamisch:** beim Tab-Switch /
`chatBoundDocumentId`-Wechsel liest Cortex die Tools des neuen Bind-Docs aus
der Registry und meldet sie via `clientTools.register({ sessionId, tools })`
neu beim Brain an.

### 4.4 Tool-Mechanismus (Client-Tools via WebSocket)

**Flow:**

1. Cortex öffnet WS zum Brain (vermutlich existiert die WS-Pipe bereits für Chat-Push)
2. Cortex sendet `clientTools.register` mit Tool-Schemas für den aktuellen Bind-Doc
3. Brain hält pro Session eine "ClientToolRegistry" — vergänglich, lebt mit der Session
4. Wenn das Modell ein Client-Tool aufruft, sendet das Brain einen `tool.invoke`-Request via WS an den Client
5. Client führt aus (Memory-Edit, oder DOM-Interaktion, oder ein Aufruf an einen anderen lokalen Service), antwortet mit `tool.result`
6. Brain leitet das Ergebnis als Tool-Result an die Sampling-Loop weiter

**Wichtig — Erzwingung der Architektur:**

- "Edit current doc"-Tools werden **ausschließlich** als Client-Tools angemeldet
- Server-side `editDocumentById(id, content)` o.ä. wird im Cortex-Kontext **nicht** als Tool exposed
- Das Modell hat damit keinen Pfad das offene Doc auf dem Server zu schreiben — strukturell, nicht via Prompt-Guidance
- Server-Tools (`listDocuments`, `createDocument`, `openDocument`, `deleteDocument`) bleiben verfügbar — sie operieren ausserhalb des aktiven Docs

### 4.5 Save-Strategie

- **Auto-Save mit Debounce** ca. 2s nach letztem Edit, pro Doc
- Dirty-Indicator wie ScriptCortex (`*` am Tab-Titel)
- Flush bei: Tab-Close, Tab-Switch zwischen Docs (bei Wechsel weg vom Doc), Cortex-Close, Window-Close
- `beforeunload`-Handler für abrupte Tab-Schließungen — best-effort Save
- Optional V2: Server-Heartbeat erkennt abgebrochene Sessions, schreibt letzten Memory-Snapshot

### 4.6 Soft-Lock während Agent arbeitet

- Wenn ein Agent-Tool gerade einen Edit ausführt: Tab zeigt Label "Agent bearbeitet …"
- Tools bleiben registriert (kein Hard-Lock)
- User kann theoretisch parallel tippen — V1 akzeptiert "last write wins" innerhalb der ~ms-Spanne der Tool-Ausführung
- Bei Bedarf später: Optimistic Locking pro Range, oder UI-Pause der Eingabe während Tool läuft

### 4.7 Verhältnis zu ScriptCortex — parallel, dann löschen

**V1 bis V4 (alle Phasen aus §5):** `src/scripts/`, `scripts.html` und alle
zugehörigen Brain-Endpoints werden **nicht angefasst**. Cortex baut komplett
parallel.

**Nach Cortex-Produktivstart:** ScriptCortex wird **gelöscht** — `scripts.html`
entfernt, `src/scripts/` entfernt, ggf. unbenutzte Brain-Endpoints (die nur
ScriptCortex nutzt) entfernt. Cortex übernimmt die Code-Editing-Rolle
vollständig.

**Warum parallel statt Refactor:**

- ScriptCortex-Komponenten sind zwar gute Vorlagen, aber Cortex braucht in
  Tab-Renderer, Tools, Chat-Anbindung andere Verträge. Geteilte Komponenten
  würden zu vielen optional-prop-Verzweigungen führen.
- Während Cortex reift, muss ScriptCortex weiter funktionieren — User
  arbeiten damit produktiv. Refactor an `src/scripts/` riskiert Regression
  ohne Mehrwert für Cortex.
- Löschung am Ende ist ein einzelner sauberer Commit: `rm -rf src/scripts/ &&
  rm scripts.html && rm vite-entry`. Kein Migrationspfad mit halb-modernen
  Komponenten.

**Konkrete Folge für die Implementierung:**

- Jeder Verweis aus Cortex-Code geht auf `src/cortex/...`, nie auf `src/scripts/...`
- Wenn ein ScriptCortex-Pattern hilfreich ist, wird der Code **kopiert** und
  unter `src/cortex/` lokal adaptiert. Kein Symlink, kein Re-Export.
- Code-Duplikation in der Übergangszeit ist explizit OK und temporär.
- HactarPanel wird gar nicht erst kopiert — sein Zweck (AI-Generierung) wird
  vom persistenten ChatPanel übernommen.

## 5. Phasen

### Phase 1 — Skelett (Frontend-only, no chat tools)

- `cortex.html` + `CortexApp.vue` + `main.ts`
- EditorShell-Layout mit Sidebar/Main/Right, Right ist leerer Placeholder
- File-Tree, Tabs, dirty-Tracking — funktional identisch zu ScriptCortex
- `ChatSession`-Erweiterung um `openDocumentIds` / `chatBoundDocumentId` im Brain
- Tab-Renderer-Registry mit nur Code/Text-Renderer
- Eintritt von `chat.html` → "In Cortex öffnen"-Button funktioniert
- Save/Load von Docs über existierende Document-APIs

**Demo-Ende:** Cortex aus Chat öffnen, mehrere Docs als Tabs öffnen, editieren, speichern. Rechtes Panel zeigt nur "Chat (noch nicht angebunden)".

### Phase 2 — Chat-Panel integriert ✓ erledigt (Stand 2026-06-11)

- ✓ `CortexChatPanel.vue` als Container-Variante (existiert)
- ✓ ChatPanel im rechten Slot, eigener Tool-Service-Wiring
- ✓ "Zwei Pointer": `chatBoundDocumentId` Ref in `CortexApp.vue`, Bind-Button in Topbar, `onBindActiveTab()` + Menüeintrag, Truncated Path-Display
- ✓ Persistenz via `PUT sessions/{id}/cortex-state` mit `openDocumentIds` + `chatBoundDocumentId`; Restore beim Mount
- ✓ Auto-Bind aufs erste geöffnete Doc, Auto-Prune wenn bound doc geschlossen wird
- ✓ URL-Sync: aktive Tab wird in `?doc=…` gespiegelt, popstate respektiert

**Demo-Ende:** Aus Chat heraus arbeiten, Tabs wechseln ohne Bind-Verlust, Session-Wiederherstellung — funktioniert.

### Phase 3 — Tool-Mechanismus ✓ erledigt (Stand 2026-06-11)

- ✓ WS-Protokoll: `client-tool-register` / `client-tool-invoke` / `client-tool-result`
- ✓ `CortexClientToolService` in `cortex/clientToolService.ts` mit Handler-Registry, In-Flight-Counter, Soft-Lock-Indikator
- ✓ Tool-Set angemeldet: `doc_get_selection`, `cortex_read`, `cortex_edit` (find-and-replace, exact match), `cortex_append`, `cortex_write`
- ✓ Soft-Lock-Label "agent editing…" in `CortexApp.vue` (animate-pulse, sitzt im Topbar)
- ✓ Edits gehen ausschließlich über den Client-Tool-Pfad — keine Server-Edit-Tools auf das gebundene Doc exposed

**Noch offen in dieser Schicht:**
- Server-Tool-Set für `list/open/create/delete Document` (existieren teils, müssen für Cortex-Kontext gezielt verfügbar gemacht werden)
- System-Prompt-Erweiterung mit Cortex-Mode-Beschreibung (welche Tools, was ist das bound Doc)
- Selection-Adapter pro Doc-Type — heute liefert `doc_get_selection` nur Text-Range vom CodeEditor; Sheet/Tree/List/Records brauchen eigene Semantik (siehe §6)

**Demo-Ende:** Im Cortex sagen "Füge einen Abschnitt über X hinzu", Agent schreibt direkt ins offene Doc — funktioniert.

### Phase 4 — Image-Type + Polish

- ✓ Image-Tab-Renderer (read-only via ImageView)
- Image-Tool-Definitions ausarbeiten (Architektur-Entscheidung: WS-Tool vs. dedicated Endpoint)
- UX-Schliff: Dirty-Warnings bei Tab-Close, Responsive-Verhalten, Keyboard-Shortcuts
- Performance-Check bei großen Files

### Phase 5 — ScriptCortex-Parität: Execute mit Live-Log

ScriptCortex kann heute `.js`/`.mjs` ausführen (ExecutionDialog, Live-Log-Stream, ggf. Run-Configurations). Cortex hat das **nicht übernommen** — `grep -rn execute` auf `src/cortex/` ist leer. Diese Phase schließt die Lücke und ist Voraussetzung für die ScriptCortex-Löschung (§6).

- ExecutionDialog (oder Inline-Log-Panel) aus `src/scripts/components/` adaptiert nach `src/cortex/components/`
- Run-Button im DocumentTabShell, sichtbar nur wenn Binding-Mode `code` UND mime-type-Heuristik `text/javascript` / `application/javascript` / `application/x-mjs` (oder `.mjsh`-Extension)
- Brain-Run-Endpoint: prüfen ob ScriptCortex' Endpoint übernommen werden kann oder ob Cortex einen eigenen braucht (sauberer für die spätere ScriptCortex-Löschung)
- Live-Log via WebSocket-Stream — Pattern aus ScriptCortex übernehmen
- Run-Configurations (falls ScriptCortex sie hat): pro-Tab-Memory, optional persistiert

## 6. Offene Fragen

- **Tab-Close mit unsaved Changes:** Confirmation-Dialog, oder auto-save-then-close still? Tendenz: still, mit "Du hast unsaved changes — gespeichert"-Toast.
- **`chatBoundDocumentId`-Initialisierung:** Erstes geöffnetes Doc automatisch binden? Oder explizit per Button/Tool? Tendenz: erstes Doc auto-binden, danach explizit.
- **Image-Tool-Architektur:** Server-Endpoint `POST /document/{id}/image/crop` vs. WS-Tool-Roundtrip mit Bytes? Hängt davon ab wie groß die Image-Payloads sind und ob das Modell direkt Bytes sieht.
- **Mobile/schmale Screens:** V2 — V1 ist Desktop-first.
- **Cortex-Chat-Darstellung in `chat.html`-Liste:** Badge "Cortex" oder Icon? Oder unsichtbar, weil jeder Chat sowieso ein Projekt hat?
- **WS-Kanal:** existiert bereits eine WS-Verbindung von `vance-face` zum Brain (Chat-Push) die wiederverwendet wird, oder neuer Kanal? Muss vor Phase 3 verifiziert werden.
- **ScriptCortex-Löschzeitpunkt:** Welcher Reifegrad von Cortex rechtfertigt die Löschung von `src/scripts/`? Tendenz: erst wenn User-Feedback positiv und alle Workflows aus ScriptCortex in Cortex möglich (insb. Execute mit Live-Log-Stream).
- ~~**Pure-Views-Audit (vor §4.3-Umsetzung):**~~ **erledigt 2026-06-11** — Ergebnis siehe View-Inventar in §4.3. Keine NEEDS_BIG_REFACTOR-Fälle, einzige Sondersituationen: `SheetView` (Pflicht-Prop, Wrapper) und `OfficeEditor` (Server-Session-API, V1 nicht integrieren).
- **Selection-Adapter pro View:** Selection-Tracking ist heute an `CodeEditor` gebunden (Text-Range). Für Sheet/Tree/List/Records ist "Selection" was anderes (Zelle, Knoten, Item-IDs) — eventuell garnichts in V1. Vorschlag: `SelectionAdapter`-Interface mit `getSelection(view)` pro Doc-Type-Binding, der `doc_get_selection` einheitlich konsumiert. V1: nur Code/Markdown haben einen Adapter; alle anderen liefern `null`. V2: pro Doc-Type entscheiden welche "Selection"-Semantik dem Agent helfen würde.

## 7. Verweise

- `instructions/cortex.md` — Konzept-Diskussion mit Begründungen
- `planning/archive/script-cortex.md` — Vorgänger-Plan, Basis-Implementierung
- `vance-face/src/scripts/ScriptCortexApp.vue` — heutige Referenz-Implementierung
- `vance-face/src/chat/ChatApp.vue` — Chat-Komponenten zur Wiederverwendung
- `vance-face/src/document/` — existierende Doc-Renderer für Plugin-Registry
