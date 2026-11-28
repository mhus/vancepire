# Prozess-Sichtbarkeit und -Steuerung in den Clients

Status: **Phase A + B gebaut** (2026-08-10). §4.A (Zähler-Push), §4.B (Detailansichten) und
§4.C (Steuern) sind implementiert und grün; die vier Entscheidungen in §5 sind getroffen und
umgesetzt. Was bewusst offen blieb, steht in §4a.2 und am Ende von §4a.3.

## 0. Problem

Ein Session-Chat spawnt Worker (`process_spawn`), Vogon fährt Phasen mit Sub-Prozessen, Marvin baut
einen Task-Tree. Aus Sicht des Users passiert das **blind**: er sieht nicht, wie viele Prozesse
laufen, kann nicht in einen hineinschauen, was der gerade tut, und ihn nicht steuern.

Vergleichspunkt Claude Code: dort wechselt man in der UI auf einen Sub-Agenten, sieht dessen Verlauf
und kann Eingaben machen. In Vancetope ist das teils vorhanden (foot), teils gar nicht (face) —
und die Trigger-Information „da läuft überhaupt was" fehlt in **beiden** Clients.

Ob das Hineinsteuern für jeden Prozess-Typ *sinnvoll* ist, ist ausdrücklich **keine**
Vorentscheidung: die Option wird angeboten; wo sie fachlich nicht passt, passiert eben nichts
Nützliches. Was es aber braucht, ist eine ehrliche Rückmeldung darüber (siehe §5.2).

## 1. Prozess-Arten — nach Entstehungspfad, nicht nach Engine

Die Engine ist für diese Anforderung die falsche Achse. Was zählt, ist, **wie** ein Process
entstanden ist — daraus folgt, wer ihn adressieren darf und wohin sein Ergebnis fließt.

| # | Art | Erzeuger | Parent | Session | in `process-list` |
|---|---|---|---|---|---|
| 1 | **Session-Chat** (Name `chat`) | `SessionChatBootstrapper` | — | User-Session, verlinkt über `session.chatProcessId` | ja |
| 2 | **Client-Process** | WS `process-create` (foot `/process-create`) | **null** (`ProcessCreateHandler.java:118`) | User-Session | ja |
| 3 | **LLM-Worker** | `process_spawn` aus einem Process | Aufrufer | dieselbe Session | ja |
| 4 | **Trigger-Spawn** | Scheduler / Hook / Event → `TriggerAction.Recipe` | oft keiner | oft System-Session | nur mit gebundener Session |
| 5 | **Service-Engine** | Checker / REST (Agrajag) | — | System-Session (`system:true`, `userId=_system`) | **nein, absichtlich** |
| 6 | **Hook-/Guard-Spawn** | Frankie Post-Completion-Hook, Completion-Guard | Frankie | dieselbe Session | ja |

Zwei Konsequenzen für die UI:

- **Nr. 2 ist der Sonderfall mit der größten Lücke.** Ein per `process-create` erzeugter Process ist
  parentlos — sein `summarizeForParent`-Report geht nirgendwohin. Wenn der User selbst spawnt, ist
  die UI der **einzige** Abnehmer des Ergebnisses. Heute gibt es diesen Abnehmer in face nicht.
- **Marvins Task-Tree-Knoten sind keine Prozesse.** PLAN/WORKER/AGGREGATE sind Dokument-Knoten;
  nur `CALL_RECIPE` spawnt einen echten Sub-Process (`MarvinEngine.java:76`). „Auf einen
  Marvin-Worker springen" bedeutet je nach Knoten zwei verschiedene Dinge. Vogon-Phasen dagegen
  sind echte Sub-Prozesse.

## 2. Lebensdauer und „Wiederverwendung"

Kein Engine-Verhalten, sondern **Namens-Semantik**: `name` ist eindeutig pro Session.

- Ein `process_spawn` mit bereits vorhandenem Namen legt **nichts Neues** an, sondern liefert
  `status: "already_exists"` als Soft-Success mit der bestehenden Id
  (`SpawnActionExecutor.java:338`). Das ist die „Wiederverwendung".
- Anonyme Spawns bekommen `run_<epochMs>_<uuid8>`, damit sie *nicht* kollabieren
  (`SpawnActionExecutor.java:435`).
- Ein Worker verschwindet nach dem Task **nicht**: natural stop → `IDLE` (Kontext bleibt, die
  nächste Message weckt ihn ohne Verlust). Nur ein Tool-Terminate im Worker-Mode schließt ihn
  (`CLOSED` + `CloseReason.DONE`).

Ein IDLE-Worker ist also jederzeit weiter ansprechbar — die Voraussetzung für „reinschauen und
steuern" ist serverseitig da.

## 3. Ist-Zustand der Kanäle (verifiziert)

### 3.1 Brain kann mehr, als die Clients nutzen

- **WS-Request/Reply:** `process-list` (versteckt `CLOSED`, `includeTerminated:true` zeigt sie),
  `process-create`, `-steer`, `-pause`, `-resume`, `-stop`, `-command` (`//verb`), `-compact`,
  `-skill`.
- **REST:** `GET /brain/{tenant}/process/{processId}/messages` — Historie **jedes** Prozesses inkl.
  Status, Autz auf Projekt-`READ` (`ProcessMessagesController`).
- **Streaming:** `chat-message-stream-chunk` und `chat-message-thinking-chunk` tragen
  `thinkProcessId` **und** `processName` und werden von allen Engines gepublished (Ford, Frankie,
  `StructuredActionEngine`, Trillian).

### 3.2 Kein Push für Prozess-Existenz oder -Status

`MessageType` kennt **keinen** `process-created` / `process-status-changed`-Frame. Was es gibt:

| Signal | deckt ab | Lücke |
|---|---|---|
| `process-progress` (`StatusTag`) | `EngineLifecycleProgressListener` mappt nur `ENGINE_PAUSED`, `ENGINE_CLOSED`, `ENGINE_RESUMED` | Erstellung (`INIT→IDLE`) und `RUNNING↔IDLE` werden bewusst verworfen („internal noise", `mapTransition()`) — man erfährt das Ende, nie den Anfang |
| `chat-message-*` | trägt `thinkProcessId`/`processName` | ein Prozess wird erst sichtbar, wenn er **redet**; ein Frankie im Tool-Loop schweigt minutenlang |
| `process-list` | vollständig, korrekt | Pull — jemand muss fragen |

**Der serverseitige Aufhänger existiert aber vollständig:** `ThinkProcessService` publiziert bei
jeder Transition `ThinkProcessStatusChangedEvent` (`:715`, `:749`) mit `processId`, `priorStatus`,
`newStatus`; zehn Listener hängen bereits daran. Es fehlt kein Event, nur ein Push-Listener.

### 3.3 foot

Vorhanden: `/process [<name>]` (setzt den aktiven Process — freie Zeilen gehen danach per
`process-steer` dorthin statt in den Chat), `/process-list`, `/process-create`, `/process-steer`,
`/compact`, `/pause`, `/stop`. Funktional also fast komplett, aber rein zeilenbasiert — keine
Übersicht, kein Verlauf eines fremden Prozesses, kein Statusfeld.

Für eine Lanterna-Ansicht gibt es drei Vorbilder: `/ui-documents`, `/ui-exec`, `/ui-inbox`.

### 3.4 face

Kein Prozess-Surface. `process-steer` wird ausschließlich für den Chat-Process gesendet
(`ChatComposer.vue:906`, adressiert über den aufgelösten Chat-Process-Namen), `process-list` wird
nirgends aufgerufen.

**Dabei kommt Worker-Output schon an — nur halb:** `ChatView.vue` legt Streaming-Drafts **pro
`processName`** an (`:487`) und pusht `chat-message-appended` ungefiltert in `liveMessages`
(`:448`). Der History-Reload holt aber nur `chatProcessId` (`ChatHistoryController.java:97`).
Ergebnis: **Worker-Output erscheint live im Chat und ist nach einem Reload verschwunden.** Das ist
ein Halb-Feature, nicht bloß eine Lücke — die Anforderung muss entscheiden, in welche Richtung es
aufgelöst wird (§5.3).

## 4. Anforderung

### A. Zähler-Push als Trigger-Information (beide Clients) — **gebaut**

Ziel: in der Statuszeile steht, wie viele Prozesse laufen; der User springt von dort in die
Detailansicht. Keine Einzelauflistung im Push, nur Zahlen.

Umgesetzt als Frame **`process-counts`** (nicht der Arbeitstitel `process-summary` — `ProcessSummary`
ist schon die Listen-Row aus `process-list`, die Begriffe hätten kollidiert). Was gebaut wurde,
steht in §4a.1.

- Server→Client-Frame mit **drei** Zahlen statt einer:
  `running` (arbeitet), `waiting` (`IDLE`/`PAUSED`, ansprechbar), `blocked` (wartet auf den User).
  `blocked` ist die eigentlich wertvolle Information — da hängt etwas am User. Der `chat`-Process
  selbst zählt nicht mit, sonst steht dauerhaft „1".
- **Blueprint ist die Inbox**, die dieses Muster zweimal fertig hat:
  `InboxPendingSummaryPusher` → einmaliger Welcome-Push aus `SessionCreateHandler` /
  `SessionResumeHandler` / `SessionBootstrapHandler` (Statusleiste stimmt ohne Roundtrip), und
  `WsNotificationChannel` → Deltas danach.
- Quelle der Deltas: ein neuer Listener auf `ThinkProcessStatusChangedEvent`.
- **Coalescing ist Pflicht.** `RUNNING↔IDLE` flippt pro Turn — genau deshalb verwirft der
  Progress-Listener diese Transitionen heute. Ein Zähler braucht sie, gepusht werden darf aber nur,
  wenn sich die **Zahlen** ändern, nicht jede Transition (sonst ein Frame pro LLM-Turn pro Worker).
- **Scope-Filter:** das Spring-Event ist pod-global, der Push geht über die Connections der
  jeweiligen Session (`SessionConnectionRegistry`). Prozesse aus System-Sessions (Nr. 4/5) dürfen
  nicht in den User-Zähler laufen.

### B. Detailansicht — **gebaut**

Beide Clients konsumieren dieselben vorhandenen Endpunkte: `process-list` für die Übersicht,
`GET /process/{id}/messages` für den Verlauf, die `chat-message-*`-Frames für Live-Fortschritt.

- **foot:** `/ui-process` als vierte Lanterna-Ansicht neben `/ui-documents`, `/ui-exec`,
  `/ui-inbox` — Liste mit Status/Engine/Goal, Auswahl öffnet den Verlauf, Eingabezeile steuert
  (setzt implizit den aktiven Process wie `/process <name>`).
- **face:** Badge in der `EditorShell`-Topbar (aus dem Frame von A), Klick öffnet ein
  Prozess-Panel; darin Liste, Verlauf pro Prozess und Steuerung.
- Terminierte Prozesse sind `CLOSED` und heute ausgeblendet — die Detailansicht sollte
  `includeTerminated` anbieten (Nachlesen, was ein Worker getan hat).

### C. Steuern — **gebaut**

`process-steer`, `-pause`, `-resume`, `-stop`, `-command` existieren serverseitig für **jeden**
Prozess. Die Anforderung ist, sie in der Detailansicht anzubieten — ohne Vorab-Filterung nach
„sinnvoll".

## 4a. Was am Prozess selbst berührt wird

### 4a.1 Stand Phase A (gebaut 2026-08-10)

| Baustein | Datei |
|---|---|
| Frame-Konstante | `vance-api/.../ws/MessageType.java` → `PROCESS_COUNTS = "process-counts"` |
| Payload | `vance-api/.../thinkprocess/ProcessCountsNotification.java` (+ generiertes TS, `index.ts`-Export) |
| Zählung (Datenhoheit) | `ThinkProcessService.countBySession(tenant, session, excludeName)` + nested record `ProcessCounts` |
| Push + Coalescing | `vance-brain/.../progress/ProcessCountsPusher.java` (`@EventListener` + `pushInitial`) |
| Welcome-Verdrahtung | `SessionCreateHandler`, `SessionResumeHandler`, `SessionBootstrapHandler` |
| face | `src/process/processCountsStore.ts` (module-level Singleton, **kein** Pinia — wie `notificationStore`), `useProcessCountsSubscription.ts`, `components/ProcessCountsBadge.vue`, eingehängt in `EditorTopbar` + `EditorShell`, i18n-Keys `processCounts.*` |
| foot | `ui/ProcessCountsState.java`, `connection/handlers/ProcessCountsHandler.java`, Segment `· procs=1/3 blocked=1` in `StatusBar.buildRightContext()` |
| Tests | `ThinkProcessServiceCountsTest` (5), `ProcessCountsPusherTest` (8), `ProcessCountsStateTest` (5) |

Zwei Design-Entscheidungen, die beim Bauen dazukamen:

- **Stale-Schutz ohne Reset-Plumbing:** der Frame trägt seine `sessionId`, und `ProcessCountsState.countsFor(sessionId)`
  antwortet nur bei Übereinstimmung. Ein Session-Wechsel kann damit keine alte Zahl stehen lassen.
  face resettet zusätzlich beim Socket-Verlust.
- **Selbstreinigende Coalescing-Map:** liefert `ClientEventPublisher.publish` `false` (niemand
  verbunden), wird die Baseline verworfen — sonst würde ein Reconnect gegen Zahlen coalesced, die
  kein Client je gesehen hat. Das hält die Map auch ohne Session-Close-Hook klein.

Nicht abgedeckt: kein E2E-Test in `qa/ai-test` (der Frame ist nicht Brain→Client durchgemessen), die
Welcome-Verdrahtung in den drei Handlern ist nur compile-geprüft, und das Rendering in face/foot ist
nicht visuell verifiziert.

### 4a.2 Grundsatz

Der Plan ist **additiv**. Nicht angetastet werden: Engine-Lifecycle-Kontrakt, Lane-Serialisierung,
Spawn-Mechanik, Status-Modell inkl. `CloseReason`, Pending-Queue, Recipe-Auflösung. Der Server
bekommt einen Listener und einen Frame obendrauf; die Clients konsumieren Endpunkte, die es schon
gibt. Der Coalescing-Zustand aus §4.A (letzte gesendete Zahlen pro Session) lebt im Pusher, nicht
am Prozess.

Drei Stellen sind trotzdem echte Eingriffe und gehören bewusst abgesegnet:

1. **`createdAt` auf `ThinkProcessDocument` fehlt.** `ProcessListHandler.toSummary()` setzt heute
   `createdAt(null)` mit dem Kommentar *„ThinkProcessDocument has no createdAt; populate when
   added"*. Sobald die Detailansicht nach Alter sortiert oder „läuft seit" anzeigt, ist das ein
   neues Feld — die einzige absehbare **Datenmodell-Erweiterung** des Plans. Additiv und nullable:
   Bestands-Dokumente tragen `null`, das braucht keine Migration, aber die UI muss den Fall
   darstellen können. Nicht nötig für Phase A (Zähler).
2. **Lese-Zugriff auf den Lane-Zustand** für die Rückmeldung aus §5.2. Kein neuer Pfad nötig —
   `LaneScheduler.queueDepth(laneId)` existiert bereits, dazu der Live-Status des Prozesses. Der
   Steer-Handler liest nur; die Lane-Semantik selbst (Serialisierung, Reihenfolge) bleibt
   unverändert.
3. **Das Output-Modell aus §5.3 ist die einzige sichtbare Verhaltensänderung** des ganzen Plans.
   Beide Auflösungen ändern etwas Bestehendes — entweder bleibt Worker-Output nach einem Reload im
   Chat stehen (heute verschwindet er), oder er verschwindet ganz aus dem Hauptchat (heute erscheint
   er live). Präsentationslayer, kein Prozess, aber für den User spürbar.

### 4a.3 Stand Phase B (gebaut 2026-08-10)

| Baustein | Datei |
|---|---|
| Reload-Symmetrie (§5.3) | `ChatMessageRepository.findByTenantIdAndSessionIdAndArchivedInMemoryIdIsNull`, `ChatMessageService.activeHistoryWithInterimForSession`, `ChatHistoryController` (Scrollback session-weit, Crop bleibt chat-scoped) |
| Notiz bleibt Notiz | `ChatMessageDto.processName` (neu) + `ChatHistoryController` löst die Namen **einmal pro Seite** auf (kein N+1); Client leitet `isWorkerMessage()` daraus ab statt aus einem live-gefüllten Set |
| Verlauf pro Prozess | WS `process-messages` (`MessageType.PROCESS_MESSAGES`, `ProcessMessagesRequest/Response`, `ProcessMessagesHandler`) — **session-scoped by construction**, siehe §5.1 |
| foot | `command/UiProcessCommand.java` (`/ui-process`): Liste mit Live/All-Filter, Detail mit Transcript, Buttons Activate / Steer / Pause / Resume / Stop / Reload |
| face | `components/ProcessPanel.vue` (Master/Detail im `VModal`), `process/processPanelState.ts`, Badge aus Phase A ist jetzt der Öffner (`ProcessCountsBadge` auf `VBadge` umgestellt), i18n `processPanel.*` |

**Nachtrag aus dem Code-Review (2026-08-10).** Drei Korrekturen am Phase-B-Stand:

- **Der Scrollback-Cap durfte die eigene Konversation verdrängen.** Der 500er-Head-Cut lief *nach*
  dem Merge über alle Prozesse — ein Frankie-Lauf mit ein paar hundert Interim-Notizen hätte das
  ganze Menschen-Gespräch aus dem Reload-Fenster geschoben, also genau den Datenverlust erzeugt, den
  §5.3 beheben sollte. `ChatHistoryController.applyScrollbackCap` gibt jetzt den Chat-Prozess-Zeilen
  das Budget zuerst; Worker-Notizen füllen den Rest. Ein langes Gespräch zeigt dadurch weniger
  Notizen statt sich selbst zu verlieren.
- **Die session-weite Query hatte keinen Index.** `tenant_session_process_time_idx` hat
  `thinkProcessId` zwischen Equality-Prefix und Sort-Key, taugt für den Session-Sort also nicht →
  blockierender In-Memory-Sort mit 32-MB-Risiko bei langen Sessions. Neu:
  `tenant_session_time_idx` auf `(tenantId, sessionId, createdAt)`. Das Limit bleibt bewusst in Java
  — der `removed`-Filter arbeitet auf `$meta`, ein Query-`limit` würde zu wenige Zeilen liefern, und
  der Cap oben braucht die volle Liste, um Chat-Zeilen priorisieren zu können.
- **Die Coalescing-Map leakte.** Nur ein fehlgeschlagener Publish räumte auf; eine Chat-only-Session
  (ein `pushInitial`, danach keine Transition) behielt ihren Eintrag für die Pod-Lebenszeit. Zweiter
  Eviction-Pfad: `ProcessCountsPusher.onRosterChanged` verwirft den Eintrag, sobald
  `SessionConnectionRegistry` für die Session keine Verbindung mehr kennt.

**Nachtrag zum Rendering.** Die Nachrichten im face-Panel laufen durch `MarkdownView` — denselben
Renderer wie die Chat-Bubbles, inklusive Fenced-Code, Tabellen, KaTeX und `vance:`-Embeds. Der
Renderer zieht den **Pinia**-gestützten Document-Ref-Store, den nur 6 der ~15 MPA-Entries
registrieren; deshalb mountet `EditorShell` das Panel erst, wenn Counts angekommen sind. Das ist
genau in den session-tragenden Editoren (chat, cortex) der Fall, und die haben Pinia. In foot bleibt
der Verlauf Plaintext — die Lanterna-`TextBox` stellt keine ANSI-Sequenzen dar, ein Markdown-Renderer
hätte dort nichts zu rendern.

**Nachtrag zur Badge-Sichtbarkeit.** In Phase A versteckte sich der Badge bei `total == 0` — mit dem
Panel dahinter war das ein Fehler: der Badge ist der **einzige** Einstieg in die Prozessliste, also
war die Liste genau dann unerreichbar, wenn nur der Chat läuft. Sichtbarkeit hängt jetzt an
`countsAvailable` (= es kam überhaupt ein `process-counts`-Frame), was gratis „Session ist gebunden"
bedeutet, weil der Welcome-Push bewusst unbedingt ist und auch Nullen meldet. Bei `0` zeigt der Badge
`0` mit eigenem Tooltip; Editoren ohne Session bekommen nie einen Frame und rendern weiterhin
nichts.
| Tests | `ProcessMessagesHandlerTest` (6), `ChatMessageServiceSessionHistoryTest` (3) |

Drei Entscheidungen, die beim Bauen dazukamen:

- **Der Verlauf läuft über WS, nicht über den REST-Endpoint.** Das war die Konsequenz aus der
  §5.1-Fußangel: `GET /process/{id}/messages` ist projekt-scoped und muss das bleiben (Damogran).
  Ein WS-Handler hat die gebundene Session als Bezugsrahmen, also gilt der Session-Scope dort
  ohne Zusatzprüfung — und foot (WS-only) kann denselben Kanal nutzen wie face.
- **`workerMessageIds` ist entfallen.** Der Client trackte Worker-Nachrichten in einem Set, das nur
  live gefüllt wurde — nach Reload wären die Notizen zu normalen Chat-Bubbles geworden. Jetzt wird
  „ist Worker" aus `processName` abgeleitet: gilt für History und Live gleich und korrigiert sich
  selbst, sobald `chatProcessName` aus dem Bootstrap eintrifft.
- **face hat kein „Activate".** foot kennt einen aktiven Prozess-Zeiger (`/process <name>`), der
  Web-Composer nicht — er adressiert immer den Chat-Prozess. Statt das Konzept nachzubauen, steuert
  man im Panel direkt. Wenn der Zeiger in face gewünscht ist, ist das eine eigene Anforderung.

Nicht gebaut / bewusst offen: `createdAt` (§4a.2 Punkt 1) blieb ungenutzt — beide Ansichten
übernehmen die Server-Reihenfolge, niemand sortiert nach Alter. Die §5.2-Rückmeldung ist heute aus
dem Prozess-**Status** abgeleitet (`RUNNING` → „eingereiht"), nicht aus
`LaneScheduler.queueDepth`; das ist die einfachere Hälfte und reicht für den Fall „Orchestrator
treibt gerade". Kein E2E-Test in `qa/ai-test`, keine visuelle Verifikation der beiden Ansichten.

### 4a.4 Prozess-Vorschau aus der Session-Liste (gebaut 2026-08-13)

Das Panel war bis hierhin nur *innerhalb* einer Session erreichbar (Badge in der Topbar). Aus der
Session-Liste in `chat.html` war es damit genau dann unerreichbar, wenn es am meisten wert ist:
„läuft in dieser Session noch was?" musste man beantworten, indem man die Session **öffnet** — bei
einer fremden/gebundenen Session also durch Beitreten oder Hijack. Jede Session-Karte hat jetzt
einen 🧵-Button, der dasselbe `ProcessPanel` als **Vorschau** öffnet.

| Baustein | Datei |
|---|---|
| REST-Liste + Verlauf pro Session | `session/SessionProcessController.java` — `GET /brain/{tenant}/sessions/{id}/processes` und `.../processes/{name}/messages` |
| Geteilte Projektionen | `shared/thinkprocess/ThinkProcessSummaryMapper`, `shared/chat/ChatMessageDtoMapper` (die drei bestehenden `toDto`-Kopien ziehen jetzt darauf) |
| Client-REST | `@vance/shared` `listSessionProcesses` / `getSessionProcessMessages` |
| face | `ProcessPanel.vue` Preview-Modus (`sessionId`/`sessionLabel`-Props, `open-session`-Emit), Button + Panel-Instanz in `chat/PickerView.vue`, i18n `processPanel.preview*` / `chat.picker.processesTooltip` |
| Tests | `SessionProcessControllerTest` (6) |

Zwei Entscheidungen dabei:

- **REST statt WS — und trotzdem session-scoped.** `process-list`/`process-messages` lösen gegen die
  **gebundene** Session auf; im Picker ist keine gebunden, sie sind dort also konstruktiv unbrauchbar.
  Der bestehende projekt-gescopte `GET /process/{id}/messages` bleibt unangetastet (§5.1-Fußangel):
  der neue Endpunkt nennt die Session **im Pfad**, prüft `Resource.Session` + `READ` und resolved
  Prozesse nur innerhalb dieser Session — ein Prozess einer anderen Session ist nicht gefunden, nicht
  verboten.
- **Das Panel selektiert die erste Zeile selbst** (beide Modi, nicht nur die Vorschau). Der
  Chat-/Orchestrator-Prozess entsteht beim Bootstrap und führt damit die Liste — die leere
  „Prozess auswählen"-Fläche war als Default-Ansicht nur ein Pflicht-Klick. Eine bestehende Auswahl
  überlebt einen Reload und weicht nur, wenn ihre Zeile verschwunden ist (Live-Filter).
- **Die Vorschau ist read-only.** Steer/Pause/Resume/Stop wirken auf die Lane der gebundenen Session;
  sie hier anzubieten hieße, auf einer Session zu handeln, die niemand hält. Statt dessen steht im
  Detail ein „Session öffnen"-Button, der dieselbe Routing-Logik nimmt wie ein Klick auf die Karte
  (inkl. Hijack-Rückfrage).

**Nachtrag: Default-Filter „alle" + Close-Reason-Markierung (2026-09-10).** Die Vorschau einer
**archivierten** Session kam leer: die Archive-Kaskade schließt jeden Prozess (`closeReason=ARCHIVED`,
`SessionLifecycleService.archiveWithCascade`), und der Panel-Default war live-only — „Keine Prozesse",
obwohl die Historie vollständig in Mongo liegt. Zwei Änderungen, beide rein in `ProcessPanel.vue`:

- `includeTerminated` startet auf `true` (beide Modi, WS wie REST — der Client schickt den Wert
  explizit, Server-Defaults bleiben unverändert). Der Toggle verengt weiter auf „Filter: aktiv".
- Terminale Zeilen sind sichtbar markiert: gedimmt, mit Close-Reason-Badge („archiviert",
  „gestoppt", …) statt eines nackten „closed"; der Detail-Header zeigt den Grund ebenfalls.
  Die Labels liegen unter `processPanel.closeReason.*` (de/en), die Enum-Keys kommen aus
  `@vance/generated` (`CloseReason` musste dafür in den handgepflegten Barrel
  `packages/generated/src/index.ts` aufgenommen werden).

## 5. Entscheidungen

Alle vier am 2026-08-10 getroffen — hier mit Begründung, weil die Umsetzung von §4.B/§4.C daran
hängt.

### 5.1 Adressraum — **entschieden: nur die gebundene Session**

Sichtbar und steuerbar sind die Prozesse der **gebundenen Session** (Arten 1–3, 6). Trigger-Spawns in
System-Sessions und Service-Engines (Arten 4/5) bleiben draußen; sie sind Sache von Inspector /
Admin-UI. Kein Admin-Modus in dieser Story.

Phase A erfüllt das bereits ohne Zusatzarbeit: der `process-counts`-Frame ist session-adressiert
(`ClientEventPublisher.publish(sessionId, …)`), also erreichen Prozesse aus System-Sessions nie eine
User-Connection.

**Eine Fußangel für Phase B:** `process-list` enforced `Resource.Session` + `READ`, der Verlaufs-Endpoint
`GET /process/{id}/messages` aber nur `Resource.Project` + `READ` — absichtlich, weil er auch chatlose
Damogran-Agenten in System-Sessions bedienen muss (`ProcessMessagesController`). Eine Detailansicht,
die ihn naiv verwendet, umgeht damit die Session-Grenze, die hier gerade beschlossen wurde. Phase B
muss deshalb entweder zusätzlich prüfen, dass der Prozess zur gebundenen Session gehört, oder einen
session-gescopten Endpunkt nutzen. Nicht am bestehenden Endpoint drehen — dessen breiterer Scope hat
seinen eigenen Grund.

### 5.2 Semantik eines User-Steers auf einen fremden Worker — **entschieden: anbieten, aber ehrlich melden**

Technisch möglich (Pending-Queue), läuft aber über die **Lane** des Ziel-Prozesses. Treibt gerade
ein Orchestrator (Marvin/Vogon/Zaphod) diese Lane synchron, wird die Eingabe eingereiht und wirkt
erst nach dem laufenden Turn — und der Orchestrator erfährt nichts davon.

Die Option wird angeboten, ohne Vorab-Filterung nach „sinnvoll". Aber der Client bekommt eine
**ehrliche Rückmeldung** statt einer stillen Verzögerung: „eingereiht — Prozess arbeitet gerade
(fremdgesteuert)". Kein Blocken, kein Ablehnen, keine Schätzung, wann es wirkt.

Die dafür nötige Information ist schon abrufbar, es braucht keinen neuen Introspektionspfad:
`LaneScheduler.queueDepth(processId) > 0` plus der Live-Status des Prozesses (`RUNNING` = Lane
arbeitet). Der Steer-Handler liest beides und hängt den Hinweis an die `process-steer`-Antwort.

### 5.3 Output-Modell — **entschieden: Notiz im Chat, Tiefe über den Prozess-Wechsel**

Der Hauptchat behält die Prozess-Info als **Notiz**, so wie heute: `ChatMessageNotificationDispatcher`
pusht jede `append` der Session an alle Connections, und der Client rendert fremde Prozesse mit dem
`[processName · role]`-Präfix (`MessageBubble.vue:315`). Das ist die richtige Menge an Information im
Chat — wer es genauer wissen will, wechselt auf den Prozess (§4.B).

Zu tun ist damit **nicht** filtern, sondern **Symmetrie herstellen**: was live als Notiz erscheint,
muss der History-Reload auch liefern. Heute liefert `ChatHistoryController` nur `chatProcessId`
(§3.4), weshalb die Notizen bei F5 verschwinden.

Annahme für die Umsetzung: die History liefert die Worker-Notizen **vollständig**, nicht verdichtet.
Ein Verdichten (nur terminale Message pro Worker) wäre Server-Logik, die live niemand anwendet — und
`ChatHistoryController` hat mit seinem 500-Message-Head-Cut schon die Stellschraube, falls es in der
Praxis zu laut wird.

**Update 2026-09-11 — Ausnahme `silent`-Machinery:** Zaphod-Session-Köpfe sind der erste
Fall, bei dem die Worker-Notiz *nicht* gewollt ist: sieben Köpfe × jede User-Nachricht
fluten den Chat, und ihre Roh-Transcripts tragen auch den internen Steer-Framing. Das neue
`ThinkProcessDocument.silent`-Flag (gesetzt vom spawnenden Engine) filtert Live-Push
(`ChatMessageNotificationDispatcher`) und Scrollback (`ChatHistoryController.excludeSilent`);
die lesbare Ersatzfläche sind die attribuierten `KIND_INTERIM`-Notizen pro Kopf-Antwort auf
dem Council-Chat-Process selbst. Default bleibt `false` — Frankie-artige Worker-Transparenz
gilt weiter für alle anderen. Siehe `planning/archive/zaphod-session-mode.md` §5.

### 5.4 Live-Verlauf eines fremden Prozesses — **entschieden: v1 filtert client-seitig**

Die Detailansicht bekommt **kein** eigenes Subscribe. Die Frames fliegen bereits: `chat-message-stream-chunk`,
`chat-message-thinking-chunk` und `chat-message-appended` tragen alle `thinkProcessId` + `processName`
und gehen an jede Connection der Session. Der geöffnete Prozess-View filtert darauf — kein neuer
Kanal, kein Roster, kein Cross-Pod-Thema.

Bewusster Verzicht: das skaliert nicht auf „viele Prozesse × viel Traffic", weil jeder Client alles
bekommt und wegwirft. Ein explizites Subscribe (Muster: `documents`-Channel) bleibt der Weg, wenn das
je weh tut — dann als eigene Anforderung mit Messung, nicht prophylaktisch.

## 6. Nicht-Ziele

- Kein neuer WS-Channel und kein Redis: A ist ein session-gebundener Frame auf dem bestehenden
  externen WS.
- Keine Sichtbarkeit fremder User-Sessions.
- Kein Umhängen von Prozessen auf andere Sessions (bleibt v2, `think-engines.md` §10).
- Keine Vereinheitlichung von Marvins Task-Tree mit der Prozess-Liste — zwei verschiedene Ebenen,
  die auch getrennt dargestellt werden dürfen.

## 7. Code-Anker

| Thema | Ort |
|---|---|
| Status-Event (Push-Aufhänger) | `vance-shared/.../thinkprocess/ThinkProcessService.java:715,749`, `ThinkProcessStatusChangedEvent` |
| Heutiger Lifecycle-Push | `vance-brain/.../progress/EngineLifecycleProgressListener.java` |
| Push-Blueprint | `vance-brain/.../inbox/InboxPendingSummaryPusher.java`, `.../notifications/WsNotificationChannel.java` |
| Prozess-Liste | `vance-brain/.../ws/handlers/ProcessListHandler.java` |
| Verlauf pro Prozess | `vance-brain/.../chat/ProcessMessagesController.java` |
| Chat-History-Filter | `vance-brain/.../chat/ChatHistoryController.java:97` |
| Spawn-/Reuse-Semantik | `vance-brain/.../action/SpawnActionExecutor.java:338,435`, `.../tools/process/ProcessSpawnTool.java` |
| Client-Spawn ohne Parent | `vance-brain/.../ws/handlers/ProcessCreateHandler.java:118` |
| face Live-Empfang | `vance-face/src/chat/ChatView.vue:448,487` |
| foot Commands | `vance-foot/.../command/Process*Command.java`, `Ui*Command.java` |

## 8. Referenzen

- `specification/public/think-engines.md` §5 (Session als Owner), §7a (Top-Level vs. Sub), §7b
  (Service-Topologie)
- `specification/public/frankie-engine.md` §2 (Worker vs. Session-Primary)
- `specification/public/user-progress-channel.md` (flüchtiger Status-Side-Channel)
- `specification/public/engine-commands.md` (`//verb`-Kanal, geplantes `statusLabel`)
- `specification/public/user-interaction.md` (Inbox — Vorbild für Summary+Delta-Push)
