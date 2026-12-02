# Vancetope Cortex — Spezifikation

> Status: v1. Verbindliche Produkt-Spec für die vereinte Chat + Document + Execute-Arbeitsumgebung der Web-UI. Implementierung lebt in `client_web/packages/vance-face/src/cortex/` plus dem Backend unter `vance-brain/src/main/java/de/mhus/vance/brain/{python,script}/cortex/`.
>
> Siehe auch: [web-ui.md](web-ui.md) | [script-engine.md](script-engine.md) | [user-interaction.md](user-interaction.md)

## 1. Begriff und Abgrenzung

**Cortex** ist die projekt-gebundene Arbeitsumgebung der Web-UI: Chat, Dokumente und Skript-Ausführung in einer Browser-Session, mit dem Chat-Agent als aktivem Begleiter eines bearbeiteten Doc-Tabs. Cortex ersetzt den älteren ScriptCortex (`scripts.html`), den es nicht mehr gibt.

**Was Cortex ist:**

- Eine Route (`/cortex`) im Arbeitsbereich — siehe [web-ui](web-ui.md) §3.
- File-Tree des Projekts, mehrere Dokumente als Tabs, persistentes Chat-Panel rechts mit Help-Sub-Tab.
- Dynamisch beim Brain registrierte Client-Tools (WS), mit denen der Agent das chat-gebundene Doc direkt editieren kann.
- Run-Surface für ausführbare Doc-Typen (`.py` sowie `.js` mit `@server`-Header — §5.1), mit Validate + Slart-Generate/Update als zusätzliche Aktionen für JavaScript.

**Was Cortex nicht ist:**

- Kein Echtzeit-Status-Mirror jenseits des Chats — andere Editoren-Daten kommen per REST-Snapshot beim Page-Load (siehe [web-ui.md](web-ui.md) §1).
- Kein zweiter Auth-Kontext: dieselbe JWT-Session wie `/chat`.
- Keine eigene Persistenz-Schicht: alle Edits gehen über die normalen `documents`-REST-Endpoints.
- Keine eigene Scripting-Sprache. Cortex hängt am Brain-seitigen `ScriptCortexController` (JavaScript via GraalJS) und `PythonCortexController` (Python auf dem Runner, `_python`-RootDir; ohne `vance`-Helper).

## 2. Eintritt und Datenmodell

Cortex wird aus einem Chat heraus geöffnet (`/chat?sessionId=X` hat einen Button *"In Cortex öffnen"* → `/cortex?sessionId=X`) sowie direkt aus dem Datei-Explorer (`/documents`, Klick auf eine Zeile → `/cortex?project=…&doc=…`). Der Chat hat ein Projekt (Pflicht im Chat-Modell), damit ist das Cortex-Projekt bekannt. Kein in-place-Projekt-Wechsel — anderes Projekt = neue Cortex-Session (neuer Browser-Tab oder Close+Open).

`ChatSessionDocument` trägt zwei Cortex-Felder:

- `openDocumentIds: List<String>` — Reihenfolge der offenen Tabs beim letzten Cortex-Besuch.
- `chatBoundDocumentId: String?` — das Doc, an dem der Agent arbeitet (Tools operieren darauf). Muss in `openDocumentIds` enthalten sein oder `null`.

Persistiert via `PUT /brain/{tenant}/sessions/{id}/cortex-state` mit Body `{ openDocumentIds, chatBoundDocumentId }`. Restore beim Mount der Cortex-App.

## 3. Layout

```
+---------------------------------------------------------+
| Cortex · <Projekt> · <Chat-Titel>                  [x] |
+-----------+----------------------------------+----------+
|           | [Tab A *] [Tab B] [Tab C]  [+]  | [Chat][Help]
| File-Tree +----------------------------------+----------+
|           |                                  |          |
|           |   Document Tab Shell             | Chat-    |
|           |   (Toolbar + Body)               | Verlauf  |
|           |                                  |          |
|           |                                  | [input]  |
+-----------+----------------------------------+----------+
```

Drei Zonen:

- **Sidebar (links):** `FileTreeSidebar` über alle Doc-Pfade des Projekts (gleiche `documents`-API wie `/documents`).
- **Main (Mitte):** `EditorTabs` über die offenen Docs plus ein `DocumentTabShell` für das aktive Tab.
- **Right-Panel (rechts):** `CortexRightPanel` mit zwei Sub-Tabs — `Chat` und `Help`. Help ändert sich pro aktivem Doc (siehe §6).

## 4. DocumentTabShell — Body-Dispatch

Ein einziger Tab-Shell, der jede Doc-Kind rendert. Resolver: `resolveBinding(doc): DocTypeBinding`. Lookup-Reihenfolge:

1. **`@vance/kind-registry`** zuerst — `resolveKindFor(doc.kind, doc.mimeType)`. Erfasst addon-contributed Kinds (z.B. Calendar) plus alle Built-ins, die in die Registry migriert sind. Mountet `kindEntry.editor ?? kindEntry.view`. Nutzt `kindEntry.parse` / `kindEntry.serialize` wenn vorhanden, sonst wird die View mit `:document="DocumentDto"` statt `:doc="model"` gefüttert.
2. **Hand-rolled Bindings** für die Kinds, die `DocumentApp.vue` (in `src/document/`) noch hardcodiert dispatcht: `tree`, `list`, `checklist`, `records`, `chart`, `sheet`, `graph`, `mindmap`, `slides`, `diagram`, plus `image`. Bindings referenzieren die Views aus `src/document/` direkt — keine Cortex-eigenen Renderer-Klassen.
3. **Catch-all `code`-Binding** — `CodeEditor` aus `@vance/components` auf dem Roh-`inlineText`.

Vier Modes der `BindingMode`-Enum:

- `'code'` — CodeEditor mit Text-Selection-Mirroring in den Cortex-Store (für `doc_get_selection`).
- `'image'` — `ImageView`, read-only.
- `'typed-model'` — Codec-parsed `inlineText` → typed Model → View mit `:doc`. Bei `@update:doc` wird zurückserialisiert.
- `'kind-registry'` — strukturell identisch zu `typed-model`, Source der Pair ist der `KindEntry`.

**Toolbar des Shells (immer):** Reload, Path, View/Edit-Toggle (nur typed-model + kind-registry), Properties-Deep-Link (`↗`) zu `/documents`, Dirty-Indicator (`●`), Debug-Pill `[binding-id] mime-type` mit Tooltip `binding=… mode=… kind=… mime=…`.

**Toolbar pro Mode zusätzlich** (siehe §5).

**Parse-Error-Fallback:** typed-model + kind-registry parsen `inlineText` on-render. Bei Fehler zeigt der Shell einen Error-Banner und einen `CodeEditor` auf dem Roh-Text, sodass der User die malformed Datei reparieren kann.

## 5. Run / Validate / Slart — Sprach-Adapter

Run-Capability ist orthogonal zum Doc-Type-Binding. `resolveRunAdapter(doc): RunAdapter | null` findet pro Doc den passenden Sprach-Adapter.

### 5.1 RunAdapter

Interface:

```ts
interface RunAdapter {
  id: string;                          // 'js' | 'py' | …
  label: string;                       // 'Run JS' | 'Run Python'
  matches(doc): boolean;               // mime / extension
  execute(input): Promise<RunHandle>;  // start + return live handle
}

interface RunHandle {
  id: string;
  state: Ref<RunState>;                // 'idle'|'starting'|'running'|'finished'|'failed'|'cancelled'
  logLines: Ref<string[]>;
  result: Ref<unknown>;
  error: Ref<string | null>;
  durationMs: Ref<number | null>;
  cancel(): Promise<void>;
  detach(): void;
}
```

Aktive Adapter:

| Adapter | Match | Backend-Endpunkt | Transport | Log-Streaming |
|---|---|---|---|---|
| `jsRunner` | (`.js` / `.mjs` / `.mjsh` / `.cjs` oder `*/javascript`) **und** `@server` im Header | `POST /brain/{tenant}/scripts/execute` + `script-execution-*` WS-Events | WebSocket-Push + Polling-Fallback | Live |
| `pythonRunner` | `.py` oder `text/x-python` | `POST /brain/{tenant}/python/execute` + `GET /brain/{tenant}/python/executions/{id}` | REST + Polling (1.5 s Takt) | ~1.5 s Latenz |

Ein Adapter ist registriert in `cortex/runners/runnerRegistry.ts`. Neue Sprache (Shell, R, …) = neuer Adapter-Eintrag, Shell + Backend-REST analog.

**`@server` — Sprache ≠ Ausführbarkeit (§5.1b).** `matches` beantwortet nicht „welche Sprache", sondern „kann *dieses* Dokument der Adapter ausführen". Für JS sind das zwei Fragen: seit im selben Editor auch **Frontend-JS** liegt, ist die Endung kein Beleg mehr dafür, dass der Brain das Skript ausführen soll. Deklariert wird es deshalb vom Author — eine wertlose Flag-Zeile `@server` im ersten JSDoc-Block (`hasServerTag` in `cortex/runners/jsDocument.ts`, Block-Erkennung deckungsgleich mit dem `ScriptHeaderParser` des Brains, damit eine spätere Erwähnung in normaler Doku den Button nicht scharf schaltet). Dafür trägt `RunnerDocument` ein optionales `inlineText` — ein Matcher, der eine Deklaration *im* Dokument liest, braucht den Body; ein noch nicht geladener Tab liest als „nicht deklariert" und re-evaluiert, sobald der Inhalt da ist.

Die Grenze läuft entlang **Fähigkeit vs. Sprache**, nicht entlang „JS ja/nein": Validate ist ein Sprach-Feature und gilt für beide Sorten (§5.3), Run ist eine Fähigkeit und braucht die Deklaration. Konsequenz für die Konsumenten: `isJsLanguage` und die Help-Auflösung (§6) hängen an `isJsDocument`, **nicht** mehr an einem gefundenen Adapter.

Bewusst **nur UI**: `POST /scripts/execute` prüft den Tag nicht. Eine Backend-Durchsetzung würde jedes Bestandsskript brechen (Guards, Kit-Skripte, `hactar_run`, Scheduler tragen den Tag nicht), und der Tag beantwortet eine Editor-Frage — „biete ich diesen Knopf an" —, keine Sicherheitsfrage. Der `ScriptHeaderParser` kennt `@server` deshalb nicht; weil sein `TAG_PATTERN` einen Wert verlangt, fällt die wertlose Zeile stillschweigend durch (kein Unknown-Tag-Warn).

**Save-vor-Run:** Wenn der Tab dirty ist, flusht der Shell synchron vor dem Adapter-Aufruf (`store.saveTab`). Der Backend-Pfad lädt den Doc-Body via `scriptId` aus MongoDB — ohne Pre-Save würde der vorige Stand laufen.

**UI im Toolbar:** `▶ Run X` Button, Args-Input (single-line JSON, default `{}`), Cancel-Button während Running. Log-Panel fährt unter dem Editor auf (collapsible, max 45 % Höhe), zeigt Status-Badge + Duration + farb-codierte Logzeilen + Result. Schließt-Button entkoppelt den Handle (Backend-Job läuft weiter).

### 5.1a Script Document API

Jeder Cortex-Run hat von innen Zugriff auf die Projekt-Dokumente seines Owner-Projekts via `vance.documents.*` — `read`, `write`, `list`, `exists`, `delete`, `meta`. JS sieht das als nativen Host-Binding, Python via gebundeltem `import vance` über loopback-REST. Vertrag, ENV-Variablen, SCRIPT_RUN-JWT-Format und Label-Konvention sind in [script-document-api.md](script-document-api.md) festgelegt — der dort beschriebene `cortex.runId`-Label fließt zurück in die Runs-Listing-Logik (zukünftiges Cortex Runs-Panel).

### 5.2 PEP 723 Inline-Dependencies (Python)

`PythonExecutionService` parst PEP-723-Block (`# /// script ... # ///`) im Python-Source und installiert deklarierte `dependencies` ins projekt-eigene venv bevor das Skript läuft. Hash-Marker `.vance_inline_deps_hash` im RootDir cached den letzten erfolgreich installierten Stand — unveränderte Deps überspringen den pip-Schritt. Fehlgeschlagenes pip lässt den Marker unverändert, der nächste Run versucht's nochmal.

### 5.3 Validate + Slart (JavaScript only)

Zusätzliche Toolbar-Buttons wenn `isJsDocument(doc)` — **Sprache, nicht Adapter** (§5.1). Ein Frontend-JS ohne `@server` hat keinen Run-Adapter, bekommt aber dieselben Sprach-Aktionen, soweit sie ohne Server-Semantik Sinn ergeben:

- **`✓ Validate`** (Quick: Parse + JSDoc-Header + Tool-Allowlist via `POST /scripts/validate`) und **`🔍 Deep Review`** (LLM-Review via `POST /scripts/validate-deep`, server-seitig per Content-Hash gecached) sind **zwei eigene Toolbar-Buttons**. Backend delegiert beide Endpoints intern an `HactarService.validate(...)` bzw. `HactarService.deepValidate(...)`. Ergebnisse rendert `CortexValidatePanel` **inline unter dem Editor** in der Bauform des Run-Log-Panels; beide Panels dürfen gleichzeitig offen sein (Deep-Review nach einem FAILED-Run ist genau der Fall, wo man beides will). Cached Deep-Review erscheint mit Indikator *"matches current"* / *"content changed since"*. State liegt in `useScriptValidation` und wird beim Tab-Wechsel verworfen — ein Ergebnis gehört zu dem Dokument, für das es entstand.

  Der frühere `CortexValidateDialog` ist **entfernt**: das Modal bot beide Läufe hinter einem Button an, war also ein Klick, der keine Entscheidung trug, und verdeckte dabei genau den Code, auf den seine Warnungen zeigen.
- **`✨ Generate`** (sichtbar wenn Editor leer / neuer Script-Doc) öffnet `CortexHactarDialog` mit `mode=CREATE`. Description-Input + Submit via `POST /scripts/generate { mode: "CREATE", prompt }` mit Polling auf `GET /scripts/generations/{id}/result`. Backend spawnt Slart mit `outputSchemaType=SCRIPT_JS`. Bleibt bewusst **ohne** `@server`-Gate: bei leerer Datei gibt es noch keinen Header, ein Gate hier machte den Bootstrap-Pfad unerreichbar. Stattdessen schreibt der `JsScriptArchitect` das Flag als Pflicht-Tag in den generierten Header — sonst landete jedes generierte Skript ohne Run-Button.
- **`✨ Update`** (sichtbar wenn Editor Inhalt hat **und** das Dokument `@server` deklariert — Slart's `JsScriptArchitect` schreibt gegen die server-seitige `vance.*`-API, für ein Frontend-Skript wäre das Ergebnis falsch) öffnet denselben Dialog mit `mode=UPDATE`, sendet zusätzlich `existingScriptId` + optional `failureReason` (von einem letzten FAILED-Run aus dem Run-Panel). Slart's `JsScriptArchitect` injects das existierende Script als „EXISTING SCRIPT"-Block + den Failure-Reason als „what to fix"-Hint in den User-Prompt. *"Apply to editor"* schreibt den neuen Code via `update`-Emit durch die normale Pipeline (dirty → auto-save).

Python hat keine Validate-/Generate-Endpoints — die Buttons sind dann versteckt.

## 6. Chat-Binding und Help-Tab

**Bind-Pointer:** Höchstens ein Doc ist zur Zeit chat-bound. Topbar zeigt den Bind-Status als `🔗 <status>`; Tools des Agenten zielen auf das gebundene Doc. Das gebundene Doc wird pro Turn als `ProcessSteerRequest.boundDocumentId` mitgesendet (per-turn LLM-Kontext, nicht persistiert).

**Bind-Modus** (umschaltbar über das `Chat`-Menü der Topbar):

- **`auto`** (Default): das gebundene Doc folgt dem aktiven Tab — der Agent sieht immer das Doc, das der User gerade offen hat. Zusätzlich reist die aktuelle Textselektion des aktiven Tabs als `boundDocSelection` (`{from,to}`-Range, nur wenn nicht-leer und im gebundenen Doc) mit dem Steer mit; das Modell liest den selektierten Text on-demand über `doc_get_selection`.
- **`pinned`**: das gebundene Doc ist auf ein bestimmtes Doc fixiert (Menü „Pin to current tab"), unabhängig vom aktiven Tab. Wird der gepinnte Tab geschlossen, fällt der Modus automatisch auf `auto` zurück.
- **`off`** (Menü „Unbind chat"): nichts ist gebunden, keine Selektion wird gesendet.

### Die URL *ist* der Zustand

Cortex hält seine ganze Sicht in der URL — kein verstecktes Storage. Ein früherer
`sessionStorage`-Ansatz ist aufgegeben worden, weil er beim Moduswechsel Zustand verlor und
Restore-/Echo-Races erzeugte. Damit überlebt die Sicht harte Navigationen (Chat ↔ chatless),
Browser-History, F5 und Bookmarks, und jeder Browser-Tab bleibt unabhängig.

| Param | Bedeutung |
|---|---|
| `open` | offene Tabs als Dokument-Ids, in Tab-Reihenfolge |
| `doc` | der sichtbare Tab; immer Mitglied von `open` |
| `bind` / `pin` | Chat-Bindung (`pinned`/`off`) und ggf. das gepinnte Doc |
| `at` / `sg` | Spiegel zweier `localStorage`-Präferenzen (Auto-Target, Follow-ups) — dort liegt die Wahrheit, die URL trägt sie nur für geteilte Links |
| `entry` | **Sub-Position je App-Tab** (siehe unten) |
| `q` | **Lese-Parameter je Tab** (siehe unten) |

Aktive-Tab-Wechsel sind navigierbar (`pushState`), reine Öffnen/Schließen- oder Präferenz-Änderungen
schreiben den aktuellen Eintrag um (`replaceState`).

Dazu kommen zwei **einmalige Handoff-Parameter**, die `writeCortexView` beim ersten Umschreiben
*immer* entfernt (sonst würde F5 den Create-Dialog erneut auslösen): `create` und `path`. `path`
adressiert per **Pfad** statt per Id — ein Stern-Eintrag oder ein Run-Link speichert `(projekt,
pfad)`, weil das der stabile fachliche Schlüssel ist; Cortex löst ihn beim Boot in eine Id auf und
schreibt die kanonische URL. Die Id-Form bleibt der Zustand, der Pfad ist der Eingang.

**`q` — mit welchen Parametern ein Tab gelesen wurde.** Dieselbe `<docId>:<wert>`-Form wie `entry`
und aus demselben Grund: zwei parametrisierte Tabs dürfen nicht um **einen** Parameter streiten. Der
Wert ist die Query einer parametrisierten Sicht (`from=…&to=…`) ohne führendes
`?`, prozent-kodiert, weil `&` und `=` ihre eigene Grammatik sind.

Sie gehört zur **Sicht**, nicht zum Dokument — dieselbe Mongo-Zeile antwortet je Parametersatz
anders. Genau deshalb muss sie in die URL: ein Diagramm über ein Zeitfenster ist nur dann teil- und
bookmarkbar, wenn das Fenster mitreist. Drei Folgen, die zusammengehören: der Content-Abruf des Tabs
trägt die Query, ein Tab mit Query ist **read-only** (ein Save beträfe das *Dokument*, nicht die
berechnete Antwort), und dieselbe Datei mit einem anderen Fenster zu öffnen ist ein **Reload
desselben Tabs**, kein zweiter.

Erzeugt wird das auf drei Wegen: ein `vance:`-Link mit Query (der Klick reicht den fremden Teil der
Query durch — Ref-eigene Wörter wie `kind`/`entry`/`mode`/`caption` bleiben hier, exakt die Liste
aus `MountQuery.RESERVED`), der Handoff `?path=<pfad>?<query>` für einen von Hand getippten Link,
und Back/Forward.

**`entry` — welcher Ort in einer App offen ist.** Komma-getrennte `<docId>:<handle>`-Paare, Handle
prozent-kodiert, beschränkt auf Mitglieder von `open`. Der Handle ist app-eigen und opak — siehe
inter-links.

Der Host besitzt diesen Zustand, nicht die App. Workbook und Wiki schrieben früher jeweils ein nacktes
`?page=` direkt auf die Location; mit zwei solchen Tabs stritten sie um **einen** Parameter und der
zweite gewann. Die Bindung an die Tab-Dokument-Id ist genau das, was sie unabhängig macht — und die
Tab-Ids kennt nur der Host.

Apps sprechen über zwei Injections mit ihm: `vance:app-entry` (reaktive Map zum Lesen) und
`vance:report-app-entry` (melden, was jetzt offen ist), gekapselt in `useAppEntry`. Ohne Host
degradieren beide zu null/no-op — die App läuft weiter, nur ohne URL-Gedächtnis. Back/Forward ist
damit Sache des Hosts; die Apps haben ihre eigenen `popstate`-Handler verloren.

**Right-Panel — Chat + Help:** `CortexRightPanel` hat zwei Sub-Tabs.

- *Chat* — `CortexChatPanel`, eigene WS-Connection, Tool-Service-Attachment, Message-Stream. Bleibt mounted (`v-show`) wenn Help aktiv ist, damit die WS und der Message-Buffer überleben.
- *Help* — `CortexHelpPanel`. Lädt Markdown via `useHelp`-Composable (`help/{lang}/{path}`). Path-Resolution in `cortex/help.ts`:
  1. `isJsDocument(doc)` → `script-cortex.md` — an der **Sprache**, nicht am Adapter (§5.1): ein Frontend-JS ohne `@server` hat keinen Adapter, und die Header-/Validate-Doku gilt trotzdem. Eine zweite Frontend-Help-Datei gibt es nicht — `script-cortex.md` deckt beide Sorten ab und führt mit dem `@server`-Abschnitt, statt die Frontend-Seite ohne Hilfe zu lassen.
  2. `runAdapter.id === 'py'` → `python-cortex.md`
  3. `kind-registry`-Binding → `doc-kind-<kindId>.md` (Konvention)
  4. Hand-rolled Binding → festes Mapping in `BINDING_HELP`
  5. Default → `cortex.md`

Fehlende Help-Datei (404) → Hinweis *"No help available"*, kein Crash.

## 7. Client-Tools via WebSocket

Cortex meldet pro Session ein **kleines UI-State-Tool-Set** beim Brain an (`CortexClientToolService.attach(ws)`):

- `doc_get_selection` — gibt die aktuelle Text-Selection im aktiven Tab zurück (Code + Markdown — typisierte Views haben in v1 keinen Selection-Adapter).
- `cortex_get_active_tab` — welches Doc gerade im Vordergrund ist (kann vom chat-gebundenen Doc abweichen).
- `cortex_open_file` — User-Tab im Cortex öffnen / in den Vordergrund bringen.

**Was hier NICHT mehr ist:** die Body-Mutations-Familie (`cortex_read` / `cortex_edit` / `cortex_append` / `cortex_write`). Document-Edits durch den Agenten laufen seit dem Refactor (`planning/archive/cortex-document-invalidation.md`) über die regulären Server-Side-`doc_*`-Tools. Cortex wird über `DOCUMENT_INVALIDATE`-Frames auf der Session-WS informiert und holt frische Inhalte per REST — Buffer-Coherence via 3-way-Merge bei dirty State.

**WS-Frames:**

- Client → Brain: `client-tool-register { tools: ToolSpec[] }`
- Brain → Client: `client-tool-invoke { name, params, correlationId }`
- Client → Brain: `client-tool-result { correlationId, result, error? }`
- Brain → Client: `document-invalidate { documentId, path, kind }` — Side-Channel-Frame, sagt der Tab dass der Server ein Doc dieser Session gerade gemutiert hat.

Tool-Set ist statisch pro Session — Tab-Switch ändert nicht das angemeldete Set, sondern verschiebt nur die Bind-Pointer-Auflösung innen.

**„AI editing…"-Banner:** wird heute aus der Frequenz der `DOCUMENT_INVALIDATE`-Frames abgeleitet (clientseitig — keine Server-Beteiligung, kein zusätzlicher LLM-Vertrag). Sichtbar solange Frames innerhalb der letzten ~1.5s ankamen.

## 8. Save-Strategie

- **Auto-Save mit Debounce ≈ 2 s** pro Doc. Watcher auf `(id, inlineText.length, dirty)`-Schlüssel-Tuple.
- **Dirty-Indicator** (`●`) im Tab-Header + im DocumentTabShell-Toolbar.
- **Flush bei**: Tab-Close, Tab-Switch (vom alten Tab weg), Cortex-Close, `beforeunload`-Handler.
- **Pre-Run-Flush** synchron in `onRun()` (siehe §5.1).

`store.saveTab(id)` schreibt via `PUT /brain/{tenant}/documents/{id}/content` mit Body als Raw-Text. Content-Type ist das aktuelle Mime des Docs; der Server klassifiziert ggf. neu.

## 9. Path-Extension-MIME-Bias

Der Server liefert für `.js`/`.py`/`.ts`/... typischerweise `text/javascript`/`text/x-python`/`text/typescript` — aber nicht jede Datei hat das (Upload, Migration, Drittsysteme). Der Shell leitet die **Sprache fürs Syntax-Highlighting aus der Datei-Endung** ab. Server-MIME ist Fallback für unbekannte Endungen. Map siehe `effectiveMimeType` in `DocumentTabShell.vue`.

Spiegelbildlich: der Brain-Side `DocumentService.mimeFromPath()` kennt dieselbe Endung-Map und setzt das richtige Mime beim Anlegen via `POST /documents`, wenn der Client kein Mime mitliefert.

## 10. Menü-Einhängepunkt (View / Actions / Extras)

Die Menüleiste ist nicht mehr vollständig hart verdrahtet. **View**, **Actions**
und das neue **Extras** tragen unten je einen Beitrags-Slot, gespeist aus einer
Registry (`platform/cortexMenu.ts`). Zwei Quellen, eine Registry:

- **der Host selbst** — Translate (§11) registriert seine zwei Einträge über
  dieselbe Schnittstelle, die ein Addon bekommt;
- **installierte Addons** — deklarativ im Manifest (`menu:`-Block, siehe
  [addon-system.md](addon-system.md) §7e). Der Host rendert den Eintrag aus dem
  Manifest und holt das Addon-Bundle erst beim **Klick**.

**Was hart verdrahtet bleibt.** File / View / Actions / Chat behalten ihre
bestehenden Einträge im Template. Sie tragen Häkchen, Tastenkürzel und
Disabled-Zustände, für die ein Item-Modell je ein Feld bräuchte — und der Zweck
des Einhängepunkts ist, *neue* Einträge zuzulassen, nicht die vorhandenen
umzuformulieren. Beiträge stehen deshalb immer **unter** den Host-Einträgen,
hinter einem Trenner: ein Addon darf ergänzen, nicht umsortieren.

**Extras** hat keine eigenen Einträge und wird nicht gerendert, solange niemand
etwas beiträgt — ein leeres Menü ist ein Versprechen, das die Leiste nicht
halten kann.

Ein Eintrag besteht aus `id` / `slot` / `label` / optional `sortIndex` /
optional `visible(ctx)` / optional `enabled(ctx)` / `run(ctx)`. Registrierung ist
**idempotent über die id** — der Workspace-Router mountet den Cortex mehrfach,
und eine Registry, die pro Mount wächst, zeigt Translate dreimal. `label` darf
eine Funktion sein, damit die Übersetzung eines Host-Eintrags dem Locale folgt;
ein Addon-Label kommt aus dem Manifest und ist ein fester String.

`ctx` trägt `projectId`, das aktive Dokument (mit dem **Editor**-Text, also ggf.
ungespeichert), die Selektion und `openDocument`/`revealPath`. Ein `visible`, das
wirft, versteckt seinen Eintrag; ein `run`, das wirft, wird als benannte Zeile
unter der Menüleiste gemeldet — der Leser hat geklickt, und „nichts passiert" ist
der einzige Ausgang, der sich nicht erklären lässt.

## 10a. Quick-Open (File → Open…)

**Öffnen…** im File-Menü (⌘O; ⌘P bleibt beim Browser und druckt —
die Druckansicht zeigt das Dokument) öffnet ein Single-Field-Modal über `GET documents/search`:
dieselbe Route, die der Link-Picker nutzt — projektweiter rekursiver Match auf Pfad
und Titel, `_vance` eingeschlossen, nur `.trash` ausgeschlossen. Keine neue
Backend-Fläche.

Der Dialog folgt dem Quick-Open-Vertrag jedes Editors (`OpenDocumentModal.vue`):

- Der **Fokus verlässt das Suchfeld nie** — die hervorgehobene Zeile ist eine
  visuelle Auswahl, kein fokussiertes Element.
- ↑/↓ bewegen die Auswahl (mit Wrap-around), **Enter** öffnet, **Esc** schließt —
  das letzte gratis: VModal ist ein natives `<dialog>`, dessen `cancel`-Event den
  Open-State synchron hält.
- Nach jeder Suche ist das **erste Ergebnis selektiert** — ein eindeutiger Treffer
  wie ein exakt eingefügter Pfad ist mit einem bloßen Enter geöffnet.
- Suchanfragen sind entprellt (200 ms, wie der Link-Picker); die Liste ist auf 100
  Treffer gekappt (der Server clampt auf 200). Veraltete Antworten werden per
  **Sequenznummer** verworfen, nicht per Guard-Flag: eine langsame frühere Antwort
  darf auch nach einer schnelleren späteren landen — und `loading` darf genau
  dann wechseln, wenn die neueste Anfrage fertig ist.

## 11. Translate

Zwei Einträge in **Extras**, beide über den Einhängepunkt aus §10 registriert
(`cortex/translateMenu.ts`):

- **Übersetzen…** — das ganze Dokument. Fragt Zielsprache und Dateinamen ab
  (vorbelegt `<name>.<lang>.<ext>`, abgeleitet aus dem *Quell*-Namen, damit zwei
  Sprachwechsel kein `manual.de.en.md` stapeln), legt das Ergebnis im **selben
  Ordner** an und öffnet es. Ein vergebener Name kommt als Konflikt vom Server
  und wird gemeldet, nicht umbenannt — `manual.de.2.md` zu wählen verstecken
  würde, dass es die Übersetzung schon gibt.
- **Auswahl übersetzen…** — die markierte Passage. Zeigt das Ergebnis **im
  Dialog** mit „In die Zwischenablage": ein Fragment hat keinen naheliegenden
  Platz im Projekt, und pro markiertem Absatz eine Datei anzulegen ist kein
  Gefallen.

**Zwei Sichtbarkeitsregeln, weil die beiden Modi Verschiedenes riskieren.**

- **Übersetzen…** schreibt eine *Datei* → nur Prosa: `text/markdown` /
  `text/plain` (bzw. `.md`/`.txt`, wenn der Server kein MIME liefert) **und**
  leerer oder prosaischer Kind. Ausgeschlossen sind YAML, JSON, Quelltext und
  die strukturierten Kinds (`list`, `records`, `sheet`, `workpage`): eine
  übersetzte YAML ist eine YAML, die ihr eigener Parser nicht mehr liest.
- **Auswahl übersetzen…** schreibt *nichts* — das Ergebnis landet im Dialog —
  also gilt die enge Regel nicht: sichtbar bei **jedem nicht-binären
  Dokument**, Konfigurationen und Quelltext eingeschlossen (ein Kommentar in
  einem `.py`, ein `description:` in einer YAML). Das ist dieselbe Schranke,
  die entscheidet, ob der Code-Editor das Dokument überhaupt anzeigt. Ein
  Dokument ohne Textfläche (Tabelle, Canvas) liefert nie eine Selektion und
  bleibt deshalb von selbst deaktiviert — es muss nicht namentlich
  ausgeschlossen werden.

Folge fürs Menü: bei einer YAML steht **Extras** mit genau einem Eintrag da.

**Backend ist ein Recipe, kein Prozess.** Ein Aufruf von
`POST /brain/{tenant}/light-llm/{project}` mit dem gebündelten Recipe
`translate` (`internal: true` **und** `web: true` — das erste gebündelte
Recipe, das für Web-Aufrufer freigegeben ist). Kein Spawn, keine Lane, kein
Prozess-Dokument. Alle Regeln darüber, was eine Übersetzung überleben muss
(Struktur, Code, Links, Front-Matter-**Schlüssel**), stehen im Recipe.

**Die Grenze, die man kennen muss.** Ein Aufruf übersetzt so viel, wie das
Modell auszugeben bereit ist — und ein Modell, das früh aufhört, hört *lautlos*
auf: die Antwort endet einfach, und das daraus geschriebene Dokument sieht
vollständig aus. Zwei Abwehrmaßnahmen, von denen keine eine Lösung ist: eine
harte Zeichenobergrenze (20 000) lehnt zu langen Input **vor** dem Aufruf ab,
und ein Ergebnis, das deutlich kürzer ist als seine Quelle, wird als womöglich
unvollständig gemeldet. Ein Dokument in Abschnitte zu zerlegen und wieder
zusammenzusetzen wäre die echte Antwort und ist **nicht** implementiert.

## 12. Spec-überspannende Verweise

| Thema | Wo dokumentiert |
|---|---|
| Editor-Inventar (allgemein) | [web-ui.md](web-ui.md) §3 |
| Pflicht-Komponenten + Style-Guide | [web-ui.md](web-ui.md) §7 |
| JavaScript-Sandbox (GraalJS) | [script-engine.md](script-engine.md) |
| Knowledge-Graph + Document-Kinds | [knowledge-graph.md](knowledge-graph.md) |
| Inbox + Notification-Dispatcher | [user-interaction.md](user-interaction.md) |
