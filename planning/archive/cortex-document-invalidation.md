# Cortex — Document-Invalidation per Chat-WS, Deprecation der cortex_* Write-Tools

> Cortex hat heute zwei Schreibwege ins gebundene Doc: einerseits die
> `cortex_*`-Client-Tools (Schreiben durch den Browser-Buffer), andererseits
> die Server-seitigen `doc_*`-Tools (direkt auf MongoDB mit
> `DocumentChangedEvent` → documents-channel-Push). Beide enden auf denselben
> Daten. Das ist redundant und überlappend, mit zwei verschiedenen
> Konflikt-Strategien. Dieser Plan reduziert das auf **einen** Schreibweg
> (`doc_*`), nutzt einen leichtgewichtigen `DOCUMENT_INVALIDATE`-Frame über
> die Chat-WS als Cross-Pod-Fallback für die Cortex-Tab-Refresh-Coherence,
> und re-kreiert den „AI editing…"-Banner aus dem Frame-Stream rein
> clientseitig.
>
> Verwandte Specs: cortex.md §7,
> documents-channel.md,
> document-change-events.md.

## 1. Motivation

Cortex' `cortex_*` Client-Tool-Familie (`cortex_read`, `cortex_edit`,
`cortex_append`, `cortex_write`) wurde gebaut, als der Browser-Buffer
authoritativ über das Persist-State sein musste — ein Agent-`doc_write`
während der User tippte hätte den Buffer beim nächsten Auto-Save
überschrieben.

Mit dem documents-channel (Baseline-Tracking, 3-way-Merge via
`diff-match-patch`, Writer-Identity, ETag/`storageId`-basiertes Caching) ist
die Coherence-Logik aber so robust geworden, dass dieser Sonderschreibweg
nicht mehr notwendig ist. Ein Agent-`doc_write` triggert heute schon
korrekt:

- `DocumentChangedEvent` lokal (Spring-Event-Bus, in-JVM)
- Cross-Pod-Push via Redis-Pub/Sub, wenn Redis aktiv
- Buffer-Refresh mit 3-way-Merge im Browser

**Was fehlt** ist der Cross-Pod-Fall ohne Redis: Engine läuft auf Pod B,
User-Cortex-WS hängt auf Pod A — ohne Redis-Pub/Sub erreicht der
`documents.changed`-Push den User nicht, und der Buffer bleibt stale bis
zum nächsten manuellen Reload oder dem ETag-Save-Conflict.

Das ist die einzige Lücke, die `cortex_*` Writes heute noch absichern. Wir
schließen sie eleganter über die ohnehin existierende Chat-WS-Schiene
(`/internal/{tenant}/ws/chat`-Tunnel), die cross-pod sicher zustellt — und
sparen uns dafür einen ganzen Tool-Familienzweig.

## 2. Was wir NICHT bauen

- **Keine eigene Cross-Pod-Awareness-Roster ohne Redis.** Multi-User-Live-Presence
  bleibt Redis-Feature; nur die Single-User-Agent-Refresh-Coherence wird
  Redis-unabhängig gemacht.
- **Kein neues WorkTarget-Kind `DOC`.** `doc_*` und `file_*` adressieren
  unterschiedliche Storage-Surfaces (siehe Diskussionsstand). `cortex_*`-Tools
  werden nicht zu einem weiteren Backend, sondern aus dem aktiven
  Tool-Manifest entfernt.
- **Kein server-seitiges Debouncing/Coalescing der Invalidation-Frames.**
  Brain emittiert eins-zu-eins pro Doc-Mutation; das Coalescing passiert im
  Client per Trailing-Debounce. Spart Brain-State und Lifecycle-Hooks.
- **Kein `cortex_working_status`-Tool.** Der „AI editing…"-Indicator wird
  aus der Frame-Frequenz hergeleitet — keine zusätzliche LLM-Verantwortung,
  kein Vergessen-Risiko.
- **Keine Migration aller bestehenden Doc-Mutations-Tools.** Nur die
  `doc_*`-Familie wird Emit-Quelle; andere Tools, die schreiben (Scheduler,
  Hook-Sinks, etc.) sind nicht im Scope dieses Plans.
- **Keine API-Versionierung.** Frame-Type ist additiv, alte Clients
  ignorieren unbekannte Message-Types ohnehin.

## 3. Architektur

### 3.1 Brain-Side — Emit per Doc-Mutation

Single Emit-Point in `DocumentService`-Listener oder direkt in den
`doc_*`-Tool-Implementierungen:

```
afterDocMutation(sessionId, docId):
    sessionWsRegistry.sendIfPresent(sessionId, new DocumentInvalidate(docId))
```

- **Quelle**: ein neuer schmaler Listener, der auf **beide** existierenden
  Events hört: `DocumentChangedEvent` (Body-Mutationen über
  `save(doc)`-Pfad) **und** `DocumentNotesChangedEvent` (atomare
  Note-Mutationen via `addNote/updateNote/deleteNote`, die den
  `save(doc)`-Pfad bewusst umgehen).
  Beide Events triggern denselben `DOCUMENT_INVALIDATE { docId }`-Frame —
  der Client reloads das gesamte Doc inklusive `notes`-Field. Granulare
  Frame-Types pro Surface (Body vs. Notes) sind nicht v1; ETag-Idempotenz
  fängt den No-op-Fall ab.
- **Frame**: WS-Side-Channel-Message `DOCUMENT_INVALIDATE { docId }`,
  flüchtig, nicht in Conversation-History (analog `PROCESS_PROGRESS`,
  `NOTIFY`).
- **Empfänger**: Session-WS des `ChatRequest`-Ursprungs. Wenn keine WS aktiv
  → silent no-op (kein Buffer, keine Persistierung).
- **Open-Doc-Filter** kann komplett im Client passieren (siehe §3.2). Brain
  emittiert unconditional pro Mutation. Frame ist klein (~50 Byte), kein
  Engineering-Aufwand für Server-Side-Filterung gerechtfertigt.

**Cross-Pod-Transport**: bestehendes `/internal/{tenant}/ws/chat`-Tunnel.
Der Frame reist mit den Engine-Output-Frames denselben Weg wie
ASSISTANT_MESSAGE, kein neuer Tunnel, kein neues Auth-Modell.

**Was-passiert-wenn-Redis-an**: dann feuert sowohl der documents-channel
`documents.changed`-Push **als auch** der `DOCUMENT_INVALIDATE`-Frame. Beide
landen im Client. Der zweite Reload-Versuch ist no-op via ETag-Check
(idempotent). Kein Server-Side-Dedup nötig.

### 3.2 Client-Side — Debounce + Banner

Cortex-Frontend bekommt einen neuen Frame-Handler:

```ts
const lastInvalidateAt = ref<number>(0);
const refreshTimers = new Map<string, number>();

function onDocumentInvalidate({ docId }: DocumentInvalidate) {
  lastInvalidateAt.value = Date.now();
  if (!store.openDocumentIds.includes(docId)) return;
  scheduleRefresh(docId);
}

function scheduleRefresh(docId: string) {
  clearTimeout(refreshTimers.get(docId));
  refreshTimers.set(docId, window.setTimeout(() => {
    refreshTimers.delete(docId);
    doRefreshWithMerge(docId);
  }, 500));
}
```

- **Trailing-Debounce 500ms pro Doc-Id**: Edit-Burst auf demselben Doc
  collapsed auf eine einzige Refresh-Aktion.
- **Filter auf `openDocumentIds`**: Tabs die nicht offen sind werden nicht
  gefetched. Awareness der Sub-Set-Liste lebt rein im Frontend-Store.
- **`doRefreshWithMerge`**: existierender Pfad aus `documents.changed`-Handling
  wiederverwenden — clean → silent reload, dirty → diff-match-patch
  3-way-merge. ETag-Idempotenz.

### 3.3 Client-Side — „AI editing…"-Banner

Aus dem Invalidate-Stream abgeleitet, keine Server-Beteiligung:

```ts
const now = useNow({ interval: 500 });
const isAgentEditing = computed(() =>
  now.value - lastInvalidateAt.value < 1500
);
```

- **Topbar-Pulse**: `<div v-if="isAgentEditing" class="...animate-pulse">AI editing…</div>`
  bleibt sichtbar so lange Frames reinkommen plus 1.5s Karenz nach dem
  letzten.
- **Pro-Tab-Variante** (optional v1+): `refreshTimers.has(tabId)` → Pulse
  nur auf dem konkret betroffenen Tab.
- **Kein Tool, kein LLM-Vertrag, kein Vergessen-Risiko**.

### 3.4 Fehlende `doc_*`-Tools nachziehen

Die `doc_*`-Familie ist heute **nicht symmetrisch** zu `cortex_*` /
`file_*`. Vor der Deprecation in §4 müssen die folgenden Tools existieren,
sonst verlieren Aufrufer Funktionalität:

#### 3.4.1 Body-Mutations

| Neues Tool | Mapping | Anmerkung |
|---|---|---|
| `doc_write` | komplette Body-Überschreibung | Schema = Doc-Selector + `content: string`. Fail wenn Doc nicht existiert (klare Trennung zu `doc_create`, das anlegt). Kein `create_if_missing`-Boolean — vermischt Semantik. |
| `doc_append` | Text am Ende anhängen | Schema = Doc-Selector + `content: string` + optional `separator` (Default: ein `\n` wenn Body nicht-leer und nicht mit `\n` endet, sonst leer). Implementierung: `readBody` + Concat + `writeBody` über `KindToolSupport`. |

Beide nutzen denselben `KindToolSupport`-Helper wie `DocEditTool`, sind je
~30-40 Zeilen Code plus Unit-Test. Feuern `DocumentChangedEvent` wie alle
Body-Mutationen — invalidations laufen automatisch über den Listener aus
§3.1.

#### 3.4.2 Note-Tools (komplette Familie)

Notes sind heute über REST manipulierbar (`POST/PUT/DELETE
/documents/{id}/notes[/{noteId}]`) und feuern `DocumentNotesChangedEvent`,
aber **kein einziges Tool exposed das dem LLM**. Damit kann ein Agent
Notes weder lesen noch ändern. Wir bauen die volle Familie:

| Neues Tool | REST-Pendant | Anmerkung |
|---|---|---|
| `doc_note_list` | `GET /documents/{id}` `→ notes`-Map | Liefert Notes als geordnete Liste (`id`, `text`, `done`, `line`, `userId`, `createdAt`, `updatedAt`). Kein read-Tool gibt sie heute zurück (`doc_read`/`doc_info` schließen Notes aus). |
| `doc_note_add` | `DocumentService.addNote` | Schema = Doc-Selector + `text: string` + optional `line: int`. Liefert generated `noteId` zurück. Cap-Exceeded (`NotesLimitExceededException`) → klare ToolException. |
| `doc_note_update` | `DocumentService.updateNote` | Schema = Doc-Selector + `noteId: string` + optional `text`/`done`/`line`. Mindestens ein Feld muss gesetzt sein. Unbekannte `noteId` → ToolException. |
| `doc_note_delete` | `DocumentService.deleteNote` | Schema = Doc-Selector + `noteId: string`. Idempotent (nicht-existente Note → return ok mit `deleted: false`). |

Alle vier feuern `DocumentNotesChangedEvent`, der Listener aus §3.1
emittiert daraufhin `DOCUMENT_INVALIDATE { docId }` — Cortex-Tab reloads
das Doc inklusive Notes-Map. Granulares per-Note-Live-Update wäre
hypothetisch günstiger (Notes-Map ist klein, ein voller Reload ist Overkill
für eine Note-Zeile), aber explizit nicht v1: das würde einen
zweiten Frame-Type erfordern und der Cortex-Frontend-Code müsste zwei
verschiedene Refresh-Pfade pflegen.

## 4. Deprecation der cortex_* Write-Tools

Die `cortex_*`-Familie zerfällt in **redundant** (→ raus) und **UI-State**
(→ bleibt):

| Tool | Status nach diesem Plan |
|---|---|
| `cortex_read` | **deprecate** → `doc_read` |
| `cortex_edit` | **deprecate** → `doc_edit` |
| `cortex_append` | **deprecate** → `doc_append` (oder `doc_edit` mit tail-match) |
| `cortex_write` | **deprecate** → `doc_write` |
| `doc_get_selection` | **bleibt** — Editor-UI-State, kein Doc-IO |
| `cortex_get_active_tab` | **bleibt** — UI-State |
| `cortex_open_file` | **bleibt** — UI-Steuerung |

**Migrationsschritte:**

1. `cortex_*` Write-Tools aus der `CortexClientToolService.attach(ws)`-Registration
   nehmen — werden nicht mehr beim Brain registriert.
2. Engines, die `cortex_*` in ihren `allowedTools()` listen, auf `doc_*`
   umstellen. Aktuell betroffen: keines im Standard-Bestand (Cortex-Tools
   sind client-registriert, nicht engine-allowed im klassischen Sinn).
3. Recipes, die `cortex_*` explizit defern oder listen: prüfen und
   bereinigen.
4. Spec `specification/public/cortex.md` §7: Liste reduzieren auf die drei
   UI-State-Tools, Begründung für den Wegfall der Write-Tools mit Verweis
   auf diesen Plan.

**Keine Backward-Compat-Phase mit doppelter Registrierung**: das würde das
Dual-Write-Problem konservieren. Sauberer Schnitt, eine Code-Release.

## 5. Bewusste Trade-offs

### 5.1 Frame-Cost

Jedes `doc_*`-Write emittiert einen Frame. 8 Edits auf demselben Doc → 8
Frames à ~50 Byte = 400 Byte. Vernachlässigbar gegenüber dem
Streaming-Token-Volumen einer Turn. Wenn das in Last-Tests doch auffällt,
kann später ein Server-Side-Coalescing-Layer ergänzt werden — aber nicht
prophylaktisch.

### 5.2 Doppel-Feuern bei Redis-an

Beide Pfade (`documents.changed` via Channel und `DOCUMENT_INVALIDATE` via
Chat-WS) feuern. Zweiter Refresh ist no-op via ETag. Akzeptabel, weil:

- Client-Code teilt sich den Refresh-Pfad zwischen beiden Triggern.
- Ein Frame mehr ist billiger als eine Capability-Detection-Branch im
  Brain.

Wenn produktiv Aufwand auftaucht (z.B. Pulse flickt doppelt), Server-Side-Branch
nachrüsten: `if (documentsChannelHasSubscriber(sessionId, docId)) skip`.

### 5.3 Awareness-Badge bleibt Redis-Feature

Der namentliche `⏺ Agent X`-Badge braucht den documents-channel-Writer-Identity-Roster
(Redis-HASH). Ohne Redis bleibt es bei dem anonymen „AI editing…"-Pulse aus
§3.3. Akzeptabel, weil:

- Single-User-Agent-Refresh-Coherence ist das primäre Ziel.
- Multi-User-Awareness ist eine andere UX-Klasse und legitim
  Redis-abhängig.

### 5.4 Latenz

User sieht den Refresh ~500ms nach letzter Mutation auf dem Doc (Debounce).
Akzeptabel — Live-feels-like-Live, ohne Edit-Storm-Flicker.

### 5.5 Banner-Genauigkeit

`isAgentEditing` läuft per Polling (`useNow({ interval: 500 })`). 500ms
Genauigkeit reicht für einen Pulse-Effekt. Kein WebSocket-Push für
„Agent-stopped"-Signal nötig.

## 6. Implementierungs-Schritte

Reihenfolge so gewählt, dass jeder Step für sich lauffähig ist und
backward-compat bleibt bis Schritt 7. Steps 2-3 müssen vor Step 7 stehen,
sonst verliert die Deprecation Funktionalität ohne Mapping-Ziel.

1. **WS-Frame-Type definieren.** Neue Message-Class `DocumentInvalidate`
   in `vance-api/.../websocket/` mit `@GenerateTypeScript`. Beschreibung im
   `WebSocketEnvelope`-Union ergänzen. Spec-Update in
   `specification/public/websocket-protokoll.md`.
2. **`doc_write` + `doc_append` bauen.** Body-Mutations-Symmetrie zur
   `cortex_*`-Familie herstellen (siehe §3.4.1). Je 30-40 Zeilen plus
   Unit-Test. Feuern `DocumentChangedEvent` automatisch über
   `KindToolSupport.writeBody`.
3. **`doc_note_*`-Familie bauen.** `doc_note_list`, `doc_note_add`,
   `doc_note_update`, `doc_note_delete` (siehe §3.4.2). Dünne Wrapper um
   `DocumentService.addNote`/`updateNote`/`deleteNote`. `doc_note_list`
   liest die Map aus dem Document-Selector. Unit-Tests pro Tool.
4. **Brain-Emit-Listener.** Neuer Listener in `vance-brain` (z.B.
   `DocumentInvalidationEmitter`), hängt auf **beide** Events:
   `DocumentChangedEvent` *und* `DocumentNotesChangedEvent`. Ruft
   `sessionWsRegistry.sendIfPresent` mit demselben
   `DocumentInvalidate { docId }`-Frame.
   - Quelle der Session-Id: weder `DocumentChangedEvent` noch
     `DocumentNotesChangedEvent` tragen heute eine `sessionId`. Lösung:
     das jeweilige `doc_*`-Tool emittiert direkt aus dem
     Tool-Invocation-Context (wo `ContextToolsApi` die Session kennt),
     nicht aus `DocumentService` selbst. Damit ist die `sessionId` immer
     der `ChatRequest`-Ursprung, nicht der Mutation-Pod.
   - Pfad-Filter: `_vance/logs/...` (und andere bewusst ausgeschlossene
     Präfixe wie in `DocumentChangeRouter` schon definiert) werden nicht
     emittiert.
5. **Cortex-Client Handler.** WS-Listener in `cortex/clientToolService.ts`
   oder einem neuen `cortex/invalidationService.ts`. Trailing-Debounce-Map
   und `doRefreshWithMerge`-Aufruf. Existierender Refresh-Pfad aus
   `documents.changed`-Handling wiederverwenden. Refresh lädt das ganze
   Doc (inklusive `notes`-Field) — Note-Änderungen sind damit
   mit-abgedeckt.
6. **Banner-Logik.** `isAgentEditing` als `computed` im Cortex-Store oder
   in `EditorApp.vue`. Topbar-Element rendern.
7. **Deprecation der `cortex_*` Write-Tools.** Registrierung in
   `CortexClientToolService.attach` entfernen. Spec `cortex.md` §7
   aktualisieren.
8. **E2E-Test in `qa/ai-test/`.** Ein Test der einen Agent in einer
   anderen Pod-konstellation simuliert, `doc_write` und `doc_note_add`
   triggert, und prüft dass das `DocumentInvalidate`-Frame beim
   Cortex-Mock ankommt mit korrektem `docId` für beide Varianten.

## 7. Offene Fragen / v2-Material

- **Per-Tab-Banner vs. Global-Topbar-Banner**: v1 starten mit
  Global-Topbar; pro-Tab als optional later. Entscheidung im UX-Review.
- **Sub-Worker-Spawn-Inheritance**: Sub-Worker erbt die Session-Id für
  Emits aus dem Parent (Process-Lane bleibt auf derselben Session). Kein
  expliziter Pfad nötig, fällt aus dem ToolContext-Inheriting.
- **Multi-Session-Refresh**: ein Doc kann in mehreren Sessions
  gleichzeitig offen sein. v1 emittiert nur an die Session, deren Engine
  schrieb — andere Sessions sehen es via documents-channel (mit Redis) oder
  beim nächsten Save-Conflict (ohne Redis). Erweiterung wäre
  `sessionsByOpenDoc(docId)`-Broadcast — explizit nicht in Scope, weil's
  wieder einen Subscribe-Roster braucht.
- **Server-Side-Coalescing**: nicht in v1. Wenn produktiv Flicker oder
  Last-Probleme, dann nachschalten. Designs offen: pro-Process-Buffer mit
  Tool-Boundary-Flush, oder Token-Bucket pro `(sessionId, docId)`.
- **Awareness ohne Redis**: Local-In-Memory-Roster als single-pod-Variant.
  Wenn produktiv User-Wunsch entsteht, in eigenem Plan adressieren.

## 8. Acceptance-Kriterien

- `doc_write` und `doc_append` existieren mit konsistenter Semantik zur
  bisherigen `cortex_write`/`cortex_append`-Familie.
- `doc_note_list`/`doc_note_add`/`doc_note_update`/`doc_note_delete`
  existieren und mappen 1:1 auf die `DocumentService`-Note-Methoden.
- `doc_write` auf einer anderen Pod als die Cortex-WS-Connection
  triggert einen sichtbaren Buffer-Refresh im Browser-Tab (Redis off,
  Multi-Pod).
- `doc_note_add` auf demselben Pfad triggert ebenfalls einen
  `DOCUMENT_INVALIDATE`-Frame; der Cortex-Tab reloads das Doc und zeigt
  die neue Note im UI.
- Edit-Burst (10× `doc_edit` in 200ms) ergibt **einen** sichtbaren Reload,
  nicht zehn.
- „AI editing…"-Banner erscheint während eines Agent-Edit-Sequence und
  verschwindet 1.5s nach der letzten Mutation.
- Doc-Tab geschlossen → keine Refresh-Versuche, keine ETag-Requests.
- `cortex_read`/`cortex_edit`/`cortex_append`/`cortex_write` sind aus dem
  Tool-Manifest verschwunden; Engines nutzen `doc_*`.
- E2E-Test in `qa/ai-test/` deckt den Cross-Pod-Fall ab.

## 9. Verbleibendes Risiko

- **Engines, die `cortex_*` Write-Tools intern annehmen**: derzeit keine
  bekannt, weil cortex-Tools client-registriert sind. Falls Recipes auf
  `cortex_*` per Name verweisen (z.B. `allowedTools`-Liste), brechen die
  beim Übergang. Mitigierung: vor Step 7 grep über alle Recipe-YAMLs und
  Engine-`allowedTools()`-Sets.
- **Reihenfolge-Disziplin in §6**: Step 7 (Deprecation) darf nicht vor
  Steps 2-3 stehen, sonst gibt's `cortex_write`/`cortex_append`-Aufrufer
  ohne Mapping-Ziel. Das Risiko ist beim Sequencing zu beachten — die
  CI-Pipeline könnte das nicht von alleine erkennen, weil die
  `cortex_*`-Calls auf einem Browser-Pfad liegen.
- **Notes-Cap (`NotesLimitExceededException`)**: `doc_note_add` muss die
  Exception sauber in eine `ToolException` mit Hinweis auf den Cap
  übersetzen. Schlechte Fehler-UX hier führt zu LLM-Confusion, weil das
  Modell den Cap-Grund nicht kennt.
- **Externe Clients, die `cortex_*` ähnliche Pfade nutzen**: Robot-Client,
  MCP-Bridge usw. Da `cortex_*` aber explizit Cortex-Tab-bound waren,
  unwahrscheinlich. Vor Step 5 prüfen via
  `grep -r "cortex_read\|cortex_edit\|cortex_write\|cortex_append"`.
- **ETag-Idempotenz hängt am `storageId`-Verhalten**: wenn Refresh ohne
  Inhaltsänderung dennoch einen neuen `storageId` produziert (z.B. wegen
  Metadaten-Touch), wird das Doppel-Feuern bei Redis-an doch sichtbar.
  Vorher prüfen im `DocumentService`.
