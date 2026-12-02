# Vancetope — User-Progress-Channel

> Live-Status für den User während Engines arbeiten. **Eine** Message-Klasse `PROCESS_PROGRESS` mit drei Payload-Varianten, getrennt vom autoritativen Chat-Stream. Flüchtig, nicht in Conversation-History.
>
> Ergänzung zu: [client-protokoll-erweiterbarkeit](client-protokoll-erweiterbarkeit.md) | [websocket-protokoll](websocket-protokoll.md) | [arthur-engine](arthur-engine.md) | [eddie-engine](eddie-engine.md)

---

## 1. Warum es das gibt

Heute sieht der User während Engine-Arbeit **nichts**:

- Tool-Calls (Web-Search, File-Write, `process_spawn`) laufen blackbox — der User bekommt erst das Ergebnis nach Lane-Turn-Ende.
- Sub-Engine-Spawn (Eddie spawnt Arthur) ist für den User unsichtbar bis das `ProcessEvent(DONE)` über `pendingMessages` zurückläuft. Eddie wartet auf der Lane, der User wartet auf Eddie.
- Token-Verbrauch und LLM-Roundtrip-Anzahl liegen nur im TRACE-Log (`AiTraceLogger`), nicht beim User.
- Plan-getriebene Engines (Marvin's Task-Tree, Vogon's Phasen-Gate) tracken ihren Fortschritt intern — der User sieht erst die finale Zusammenfassung.

Der bestehende Chat-Pfad (`CHAT_MESSAGE_STREAM_CHUNK` → `CHAT_MESSAGE_APPENDED`) ist **autoritativ**: Was dort durchläuft, ist Teil der Conversation-History, geht in den LLM-Kontext zurück, ist persistiert. Status-Pings, Tool-Beginn-Markierungen und Token-Counter haben dort nichts verloren — sie würden den Kontext kontaminieren und den Chat unleserlich machen.

Deshalb: **eigener Side-Channel mit eigener Message-Klasse, ohne Kontext-Rückkopplung, ohne Persistenz**.

**Begriffsabgrenzung**: „Feedback" beschreibt die Anforderung („der User braucht Feedback"). Die Lösung dieser Anforderung heißt im System `progress` — laufender Fortschritts-Kanal, technisch wie semantisch.

---

## 2. Eine Message, drei Varianten

| Variante | Frequenz | Inhalt | Wer erzeugt? |
|---|---|---|---|
| `metrics` | hoch (pro LLM-Roundtrip) | numerisch: Tokens, LLM-Calls, Wall-Clock | zentral im AI-Layer |
| `plan` | niedrig (bei Plan-Mutation) | strukturiert: Tree / Phasen-Snapshot | engine-eigen (Marvin, Vogon) |
| `status` | mittel (Tool-Boundaries, Status-Asides) | freier Text + Tag | Tool-Layer + Engine |

**Eine** `MessageType.PROCESS_PROGRESS`, ein Envelope mit `source` und `kind`, drei optionale Payload-Felder. Der Client unterscheidet per `kind`-Discriminator und rendert entsprechend (Counter-HUD vs. Plan-Panel vs. Toast-Stream).

Vorteile gegenüber drei separaten Message-Typen:

- Routing/Filtering im Client einheitlich (ein Subscribe-Punkt statt drei).
- `source`-Block wird genau einmal definiert und überall mitgeschickt.
- Spätere Varianten (z.B. `quota_warn`, `model_fallback`) sind additiv ohne neuen Top-Level-Typ.

---

## 3. Envelope

Jede `PROCESS_PROGRESS`-Message trägt **immer** den Source-Block. Der User sieht in einer Session oft mehrere Processes parallel (Eddie + spawned Arthur), und der Client muss zuordnen können, wer das Update produziert hat.

```
ProcessProgressNotification {
  // === Source (Pflicht) ===
  processId         String           // Mongo ObjectId — eindeutig
  processName       String           // technischer Name (z.B. "security_audit")
  processTitle      String?          // Display-Name (z.B. "Security Audit Q2")
  engine            String           // "arthur" | "eddie" | "marvin" | "vogon" | ...
  sessionId         String           // Routing-Key für ClientEventPublisher
  parentProcessId   String?          // wenn Sub-Process — für Hierarchie-Rendering

  // === Discriminator ===
  kind              ProgressKind     // METRICS | PLAN | STATUS

  // === Payload (genau eines gesetzt, abhängig von kind) ===
  metrics           MetricsPayload?
  plan              PlanPayload?
  status            StatusPayload?

  // === Telemetrie ===
  emittedAt         Instant          // Server-Timestamp
}

enum ProgressKind { METRICS, PLAN, STATUS }
```

`processName`/`processTitle`/`engine` sind redundant zum `processId`-Lookup, werden aber **mitgeliefert**, damit der Client ohne zusätzlichen REST-Call rendern kann (auch bei Late-Join, bevor er die Process-Liste hat).

---

## 4. Variante `METRICS`

### Trigger

Pro LLM-Roundtrip ein Push, ausgelöst im AI-Layer (Hook in / nach `AiTraceLogger`). Werte werden ohnehin am `ThinkProcessDocument` gepflegt (für spätere Quota-Auswertung); `metrics` ist nur das Push-Event bei Update.

### Payload

```
MetricsPayload {
  tokensInTotal     long             // kumuliert seit Process-Start
  tokensOutTotal    long             // kumuliert
  llmCallCount      int              // kumuliert
  elapsedMs         long             // kumuliert (Wall-Clock-Summe der Roundtrips)
  modelAlias        String?          // welches Modell der letzte Call genutzt hat
  lastCallTokensIn  int?             // Delta des letzten Calls (für inkrementelle UI)
  lastCallTokensOut int?
}
```

### Rendering (Empfehlung)

CLI / Web zeigt einen kompakten Status-Indikator („Iron-Man-HUD"): `arthur · 4 calls · 12k in / 3k out · 8.2s`. Updates ersetzen den Indikator, kein Scroll.

---

Eine leere Antwort, die der Resilient-Layer wiederholt oder an das Fallback-Modell weiterreicht, sieht die Engine nie, kostet aber Tokens. `EngineChatFactory` meldet sie über die `DiscardedResponseSink` an `LlmCallTracker.record`, sie zählt also in Totalen und Aufrufzähler mit (je verworfener Antwort genau einmal), als Aufruf, aber ohne Dauer (`LlmCallTracker.recordDiscarded`; eine Null-Dauer verfälschte die Latenz-Metrik).

## 5. Variante `PLAN`

Optional und engine-spezifisch. Engines ohne Plan (Arthur, Eddie) emittieren das nicht.

### Welche Engines

- **Marvin** — Task-Tree (PLAN, WORKER, USER_INPUT, AGGREGATE), pre-order DFS
- **Vogon** — Phasen mit Gates / Checkpoints / Loops / Forks

### Payload

```
PlanPayload {
  rootNode          PlanNode
}

PlanNode {
  id                String           // engine-intern, stabil
  kind              String           // engine-spezifisch ("plan", "worker", "phase", "gate")
  title             String           // Display
  status            String           // "pending" | "running" | "done" | "failed" | "blocked"
  children          List<PlanNode>?
  meta              Map<String, Object>?  // engine-spezifisch (Phase-Index, Loop-Iteration, …)
}
```

### Frequenz

Snapshot-Push bei jeder Plan-Mutation (Knoten erzeugt, Status-Wechsel, Knoten beendet). **Kein Diff-Protokoll in v1** — der ganze Tree fliegt durch. Bei Marvin mit hunderten Knoten später Optimierung möglich (Patch-Format), nicht jetzt.

### Persistenz

Der Plan **selbst** ist persistiert (Marvin's `taskTreeNodes` in Mongo, Vogon's Phasen-Status am Engine-Doc). Die `PROCESS_PROGRESS`-Message ist nur der Push, dass sich was geändert hat — Late-Joiner können den aktuellen Stand via REST nachladen.

---

## 6. Variante `STATUS`

### Payload

```
StatusPayload {
  tag               StatusTag        // siehe unten
  text              String           // Empfehlung: ≤ 120 Zeichen, kein hartes Limit
  detail            String?          // optional, längerer Kontext (Tooltip / Click-to-Expand)
  tool              String?          // nur an TOOL_START/TOOL_END: der nackte Tool-Name
  teaser            String?          // Call-Teaser am _START, Outcome-Teaser am _END (siehe unten)
  failed            Boolean?         // nur an Close-Pings: Operation endete im Fehler
  operationId       String?          // korreliert _START ↔ _END / NODE_DONE / PHASE_DONE
  usage             UsageDelta?      // nur an „fertig"-Tags gefüllt (siehe §6a)
}
```

`tool` und `failed` stehen **strukturiert neben** der Prosa in `text`, nicht statt ihr. Grund ist der Client: `text` ist ein englischer Satz („Calling tool: doc_read"), aus dem sich weder eine kompakte lokalisierte Zeile („doc_read · 4s") noch eine Erfolgs-/Fehler-Aussage gewinnen lässt, ohne die Formulierung zu parsen — und damit einen Prosa-String zum Wire-Contract zu machen.
`teaser` ist der **Call-Teaser** am `TOOL_START` (Betreff der Aktion: „src/Main.java, 42 lines, 1234 chars“; bei `file_write`/`file_edit` zusätzlich ein gecappter Vorschau-Block der geschriebenen Zeilen in Patch-Notation) und der **Outcome-Teaser** am `TOOL_END` („Wrote 1234 chars“). Erzeugt wird er serverseitig von `ToolTeasers` (`vance-toolpack`) — eine zentrale, name-keyed Umsetzung, die Fuß-Terminal (`ClientToolPrettyRenderer`) und Web-UI teilen, damit Terminal und Browser nicht auseinanderlaufen. Wichtig: der Teaser ist **destilliert, nie roh** — er benennt das Subjekt des Aufrufs (Pfad, Command, Query) und kapped alles; Parameterwerte wie Dateiinhalte oder Secret-Werte kreuzen die Leitung nie. Soft-Caps: erste Zeile ≤ 120 Zeichen, insgesamt ≤ 8 Zeilen / 480 Zeichen. `text` bleibt die Prosa-Fallback-Zeile für Tools ohne Teaser; Clients rendern den Teaser als-is (er ist Wire-Contract, aber kein Format zum Parsen).

`failed` ist absichtlich drei-wertig: `null` heißt *nicht anwendbar* (Open-Pings, Einzel-Pings). Wäre es ein primitives `false`, könnte ein Client die Abwesenheit eines Fehler-Flags am Open-Ping nicht von einem erfolgreichen Abschluss unterscheiden. Die Ursache steht menschenlesbar in `detail`.

```

enum StatusTag {
  TOOL_START,        // "Calling tool: web_search"
  TOOL_END,          // "Tool web_search done (3 results)"
  SEARCH,            // "Searching for: 'iron man helmet specs'"
  FETCH,             // "Fetching: https://example.com/article"
  FILE_WRITE,        // "Writing file: /workspace/notes.md"
  FILE_READ,
  DELEGATING,        // "Spawning sub-process: arthur (security_audit)"
  WAITING,           // "Waiting for user input on inbox item #42"
  NODE_DONE,         // Marvin: Task-Tree-Knoten beendet (mit usage)
  PHASE_DONE,        // Vogon: Phase abgeschlossen (mit usage)
  SCRIPT_PROGRESS,   // expliziter `vance.process.progress(...)` aus dem Skript (Hactar)
  INFO               // catch-all für Engine-eigene Status-Asides
}

UsageDelta {
  tokensIn          int              // Delta dieses Vorgangs
  tokensOut         int
  llmCalls          int              // 0 für rein lokale Tools (kein LLM beteiligt)
  elapsedMs         long             // server-seitig gemessen — Vorgangsdauer
  modelAlias        String?          // dominanter Modell-Alias des Vorgangs
  costMicros        long?            // 1/1_000_000 EUR, optional (aus ai-models.yaml)
}
```

### Wichtig

- **Nicht in der Conversation-History.** Der Text fließt NICHT in `pendingMessages`, NICHT in den LLM-Kontext beim nächsten Roundtrip. Reiner Side-Channel-Push.
- **Flüchtig.** Wer den Moment verpasst, sieht's nicht. Kein Mongo-Persist, kein Reconnect-Replay. Past-Status ist irrelevant — `status` ist ein Real-Time-Ping, kein Audit-Log.
- **Soft-Limit 120 Zeichen.** Empfehlung in der Engine-Implementierung; kein Server-side Cut. Hartes 140-Zeichen-Cut führte zu kryptischen Abkürzungen, das wollen wir nicht.
- **`usage` ist optional.** Server-Aufwand pro Vorgang ist eine Subtraktion auf den Process-Totalen — keine zusätzliche Messung. Wenn die Werte unbekannt oder uninteressant sind (z.B. reines Filesystem-Tool), Feld weglassen. Das `metrics`-Variant bleibt der hochfrequente Push pro LLM-Roundtrip; `status.usage` ist die seltenere „Etappe fertig"-Sicht.

### Tool-Reporting konkret

**Lokale Tools** (im `vance-brain` ausgeführt — `web_search`, `process_spawn`, `process_steer`, etc.):

- Wrapper / Listener am Tool-Executor (analog zu `ArthurEngine.invokeOne`) emittiert `status(TOOL_START)` vor Execution, `status(TOOL_END)` danach. Beim `TOOL_END` wird `usage` aus dem Token-Delta des Process-Totals seit dem Start berechnet (siehe §6a) — bei Tools mit verschachteltem LLM-Call (Sub-Engines, Summarize, RAG) sind das die echten Kosten dieses Tools, bei reinen FS-Tools `tokensIn=tokensOut=llmCalls=0` mit gefülltem `elapsedMs`.
- Tool-Implementierung kann zusätzlich engine-eigene Pings senden (z.B. `web_search` pusht `status(SEARCH, query)` mit dem konkreten Query-String, nicht nur dem Tool-Namen).
- Der Teaser wird am Dispatch-Ort berechnet (`ContextToolsApi` → `ToolTeasers.describe`) und an beide Pings gehängt; der `ToolInvocationListener` sieht nur den destillierten Teaser, nie die rohen Args/Results.
- **Delegated Legs emittieren keinen eigenen Ping.** Ein Wrapper (`file_write`) dispatcht sein Backend (`client_file_write`) via `invokeDelegate`; der Wrapper-Ping trägt denselben Teaser — eine zweite, identische Zeile pro Aufruf wäre nur Rauschen in der Aktivitätsliste. Analog zählt der Usage-Counter delegated legs nicht mit (gemessen 2026-08-12).

**Workspace-Tools** (im Client ausgeführt via `CLIENT_TOOL_INVOKE` — File-Operations auf User-Maschine):

- **Brain pusht den `status(TOOL_START)`-Ping**, sobald er den `CLIENT_TOOL_INVOKE` rausschickt. Begründung: einheitlicher Code-Pfad, der Client braucht keine eigene Status-Logik. Kosten ist eine zusätzliche WS-Message — vernachlässigbar.
- Bei `CLIENT_TOOL_RESULT` zurück: `status(TOOL_END)`. `usage.elapsedMs` ist die Brain-Innenarbeit (Aussenden bis Resultat) — nicht die Client-seitige Wall-Clock.

---

## 6a. Operation-Lifecycle

`operationId` koppelt einen `_START`-Ping an seinen `_END`-Ping. Damit:

- **läuft bei parallelen Operationen kein Tool-Trace durcheinander** (Eddie startet drei Sub-Tools nacheinander, die TOOL_END-Pings können in beliebiger Reihenfolge eintreffen);
- **kann der Client End-to-End-Wall-Clock messen** (siehe unten);
- **kann der Client einen Spinner pro Operation rendern** (mehrere gleichzeitig, jede mit eigenem Label).

### Vergabe

`ProgressEmitter` vergibt eine ULID/UUID beim Erzeugen der `_START`-Variante und liefert sie an den Aufrufer zurück. Aufrufer (Tool-Wrapper, Engine-Knoten-Code) trägt die ID bis zum `_END`-Aufruf. Bei `CLIENT_TOOL_INVOKE` wird die ID außerdem über die `CLIENT_TOOL_INVOKE`-Message an den Client gegeben — der `CLIENT_TOOL_RESULT` zurück trägt sie, damit der Brain den passenden `TOOL_END`-Ping baut.

### Welche Tags öffnen / schließen

| Open | Close | Wer |
|---|---|---|
| `TOOL_START` | `TOOL_END` | Tool-Executor-Decorator (Brain) |
| `DELEGATING` | `TOOL_END` (oder eigener `NODE_DONE`) | Eddie / Marvin (Sub-Process-Spawn) |
| (Knoten-Status `running`) | `NODE_DONE` | Marvin (Knoten-Übergang `done`/`failed`) |
| (Phase-Start `INFO`) | `PHASE_DONE` | Vogon (Phasen-Wechsel) |

`SEARCH`, `FETCH`, `FILE_*`, `WAITING`, `SCRIPT_PROGRESS`, `INFO` haben **kein** Lifecycle-Pendant — sie sind Einzel-Pings ohne `operationId`. Wer Lifecycle braucht, nimmt `TOOL_START`/`TOOL_END` und beschreibt das Tool in `text`.

> **Baustand weicht ab (Stand 2026-08-25).** Nur `TOOL_START`/`TOOL_END` ist tatsächlich korreliert (`ProgressToolListener`). `DELEGATING` (Marvin, Magrathea), `NODE_DONE` (Marvin) und `PHASE_DONE` (Slartibartfast) gehen alle durch schlichtes `emitStatus` **ohne** `operationId`, sind also faktisch Einzel-Pings. Clients müssen sie deshalb als abgeschlossen behandeln — als offene Operation modelliert dreht ihre Zeile ewig. Die Tabelle beschreibt das Ziel, nicht den Ist-Zustand; wer sie einlöst, zieht die Client-Reduktion (`chatActivity.ts`, §6b) mit.

### Token-Delta-Berechnung (Server)

Der Tool-Executor-Decorator nimmt vor dem Tool-Aufruf einen Snapshot der Process-Totale (`tokensInTotal`, `tokensOutTotal`, `llmCallCount` aus `ThinkProcessDocument` — selbe Quelle wie `metrics`-Variant). Nach Tool-Ende wird die Differenz gebildet und an `UsageDelta` gehängt. Damit zählen auch LLM-Calls, die _innerhalb_ eines Sub-Engine-Tools liefen, korrekt zur aufrufenden Operation.

Marvin- und Vogon-Knoten halten denselben Snapshot beim Knoten-Eintritt und rechnen beim `NODE_DONE`/`PHASE_DONE`-Ping. Sub-Knoten-Subtotale rollen über die Tree-Aggregation des jeweiligen Engines hoch — die Spec dort ist die autoritative.

### Wall-Clock im Client

Der Client misst Wall-Clock **selbst** vom `_START`- bis zum `_END`-Eintreffen, gekeyt auf `operationId`. Das ist die Latenz, die der User _fühlt_ (inkl. WS-Roundtrip, Render-Verzögerung). Server-`usage.elapsedMs` zeigt die Brain-Innenarbeit — beide Werte sind sinnvoll, primär rendert der Client seine eigene Messung. Bei verbose-Mode kann er die Server-Zeit zusätzlich zeigen (`2.8s · brain 2.4s`).

Implementation v1 (vance-foot): `Map<operationId, Instant started>` füllt sich bei `_START`, beim `_END` wird die Differenz gerendert, der Eintrag verfällt nach kurzem Fade (~5 s). Spinner-Repaint-Loop läuft nur, solange die Map nicht leer ist.

### 6b. Aktivitäts-Strip (Web-UI)

Die Web-UI rendert den Kanal an **zwei** Orten, und die Trennung ist die zwischen Nachschlagen und Wahrnehmen:

- **`ProgressFeed`** im rechten Panel von `/chat` — die vollständige Liste aller Kinds, aufzuschlagen wenn man etwas wissen will.
- **`ChatActivityStrip`** in `ChatView` — *eine* Zeile zwischen Transkript und Composer, die beantwortet, ob überhaupt noch etwas passiert. Weil sie in `ChatView` sitzt, gilt sie für `/chat` **und** für das Cortex-Seitenpanel (`ChatSidePanel`), das vorher gar nichts vom Kanal abonnierte und damit während langer Tool-Läufe stumm blieb.

Der Strip ist **keine Chat-Message**, und das ist die tragende Entscheidung: der Kanal ist per Definition flüchtig (nicht persistiert, kein Replay). Als Bubbles gerendert wären Tool-Calls nach jedem Reload verschwunden und hinterließen Lücken im Transkript — eine Historie, die lügt. Eine Zeile, die im Leerlauf zur Zusammenfassung kollabiert, hat dieses Problem nicht: sie behauptet nie, Historie zu sein.

Reduktion in `chatActivity.ts` (framework-frei, damit die Korrelation testbar ist ohne Komponenten-Mount):

- `TOOL_START`/`TOOL_END` werden über `operationId` gepaart; ein Close ohne offenes Gegenstück wird als bereits fertiger Eintrag aufgenommen statt verworfen.
- **Einzel-Pings** über Vergangenes, die nie eine laufende Uhr starten: `PROVIDER`, `COMPACTION`, `SCRIPT_PROGRESS`, `DELEGATING`, `SEARCH`, `FETCH`, `FILE_READ`, `FILE_WRITE`, `NODE_DONE`, `PHASE_DONE`, `INFO`. Dass `DELEGATING` und `PHASE_DONE` hier stehen, **widerspricht der Lifecycle-Tabelle in §6a** und folgt der Realität: Marvin, Magrathea und Slartibartfast senden sie durch schlichtes `emitStatus` ohne `operationId`. Als korrelierte Opens modelliert würden ihre Zeilen ewig drehen. (`SEARCH`, `FILE_READ`, `FILE_WRITE` haben aktuell **keinen** Emitter im Baum — abgebildet weil sie zum Wire-Enum gehören, nicht weil sie vorkommen. `INFO` erreicht den Client nur bei `progress=verbose`.)
- `ENGINE_TURN_START`/`_END` dienen **nur** als Klammer (Liste leeren, auf Zusammenfassung umschalten), sie werden nicht als Zeilen angezeigt. Gezählt wird die Klammer ausschließlich vom **eigenen Chat-Process**: das Turn-Ende eines Workers darf den Strip nicht kollabieren, während der Chat noch arbeitet.
- Läuft etwas **ohne** aktiven Chat-Turn (Hintergrund-Worker), bleibt der Strip sichtbar — genau diese Stille will er erklären.

**`WAITING` bekommt einen eigenen Slot** statt einer Listenzeile, aus zwei gemessenen Gründen. Fenchurch heartbeatet denselben Wartezustand alle paar Sekunden mit *wechselndem* Text („… 1:23 elapsed") — als Liste wären das Dutzende Fast-Duplikate. Und ein Wartezustand ist kein Ereignis, das passiert ist, sondern eine Bedingung, die anhält: die interessante Zahl ist ihre **Dauer**, und die überlebt nur, wenn der Ping einen Slot auffrischt statt eine Zeile anzulegen (`since` bleibt beim ersten Ping der Strecke stehen).

Daraus folgen drei Regeln:

- **Koexistenz mit dem laufenden Tool.** Eine Bildgenerierung ist ein laufendes `image_generate` **und** ein Warten auf den Provider. Der Strip zeigt beides: das Tool in der Kopfzeile (es benennt, *was* passiert), den Wartezustand als zweite Zeile (er erklärt, *warum es dauert*). Die Dauer in der Kopfzeile gehört immer zum Text daneben.
- **Geräumt wird prozess-scoped.** Ein Tool-Boundary oder Einzel-Ping löscht den Slot nur, wenn er vom **selben Process** kommt. Die Tool-Arbeit eines Workers sagt nichts darüber aus, ob der Chat-Process noch an seinem Gate hängt.
- **`ENGINE_TURN_END` räumt den Slot NICHT.** Am Gate zu parken *ist* die Art, wie ein Turn endet (Vogon geht `BLOCKED` und yieldet) — dort zu löschen würde genau die Zeile tilgen, die erklärt, warum nichts mehr folgt. Ein Wartezustand, der nur *innerhalb* des Turns saß, wird vom Close seines eigenen Tools geräumt; er braucht die Turn-Klammer dafür nicht.

Angezeigt wird ein Wartezustand mit `⏳`, nie mit dem Spinner: Warten ist kein Fortschritt, und ein Spinner würde Arbeit behaupten, die nicht stattfindet.

---

## 7. Transport — Side-Channel via `ClientEventPublisher`

Bestehende Infrastruktur reicht aus, keine neuen Komponenten nötig:

```
Engine / AI-Layer / Tool-Wrapper
        │
        ▼
ProgressEmitter.emit(notification)         // dünner Wrapper, setzt source-Block
        │
        ▼
ClientEventPublisher.publish(sessionId, notification)
        │
        ├─► SessionConnectionRegistry.find(sessionId)
        │       │
        │       └─► (kein Client verbunden) → silent drop
        │
        └─► WebSocketSender.sendNotification(connection, message)   // non-blocking
```

- **Asynchron** (non-blocking) — Engine/Lane-Turn wird nicht blockiert.
- **Silent-Drop** bei fehlender Verbindung — Pings sind ephemer, kein Buffering.
- **`ProgressEmitter`** ist der einzige Aufrufer für `PROCESS_PROGRESS`. Verantwortung: Source-Block befüllen (`processId`, `processName`, `processTitle`, `engine`, `sessionId`, `parentProcessId`) anhand des aktuellen Engine-Contexts. Engines/Tools bauen nur den Payload; das Envelope ist zentral. So sehen wir nie eine `PROCESS_PROGRESS`-Message ohne Source.
- **Multi-Pod-Routing**: solange `SessionConnectionRegistry` single-pod ist, gehen Cross-Pod-Pings verloren. Wenn Eddie auf Pod A läuft und der User auf Pod B verbunden ist, braucht der Registry-Lookup ein Cluster-Backplane (Redis-Pub/Sub o.ä.) — Skalierungs-Followup, nicht v1.

### Neuer `MessageType`-Eintrag

In `vance-api/src/main/java/de/mhus/vance/api/ws/MessageType.java`:

- `PROCESS_PROGRESS` — Server→Client, ohne Request-Korrelation

**Genau einer**, nicht drei.

---

## 8. Eddie & Sub-Engine-Topologie

Kritischer Use-Case:

```
User ──"analysiere das"──▶ Eddie ──spawn──▶ Arthur (Sub-Process)
                            │
                            wartet auf ProcessEvent(DONE)
                            via pendingMessages-Lane
```

Heute: Während Arthur arbeitet (Minuten-Range), sieht der User nichts. Eddie ist auf seiner Lane geparkt, Arthur kommuniziert über Mongo-Messages „nach oben".

**Lösung**: Arthur (und jede Sub-Engine) pusht `PROCESS_PROGRESS`-Messages **direkt an die `sessionId`** über `ProgressEmitter`/`ClientEventPublisher`, **nicht** über die Eddie-Lane. Eddie hört das nicht — der User schon. `parentProcessId` im Envelope macht die Hierarchie für den Client sichtbar.

```
Arthur ──PROCESS_PROGRESS (source=arthur, parent=eddie)──▶ User-WS
   │
   └──ProcessEvent(DONE)─────────────────────────────────▶ Eddie's pendingMessages
                                                            (autoritativ, Lane-Turn)
```

**Trennung**:

- **Side-Channel** (`PROCESS_PROGRESS`): direkt an Session, ephemer, für User-Sichtbarkeit.
- **Lane-Channel** (`pendingMessages` / `ProcessEvent`): Engine-zu-Engine, persistent, autoritativ.

Eddie reagiert beim nächsten Lane-Turn auf `DONE` und produziert seine User-facing Antwort als regulären Chat-Stream. Der Side-Channel hat darauf keinen Einfluss.

Der Client kann anhand `parentProcessId` entscheiden, ob er Sub-Process-Updates eingerückt unter dem Parent rendert oder als eigenständigen HUD-Eintrag — Rendering-Frage, nicht Protokoll-Frage.

---

## 9. Konfiguration

Pro Process via Recipe-Param (siehe [recipes](recipes.md)):

```yaml
params:
  progress: normal      # off | normal | verbose
```

- `off` — keine `metrics`, keine `status`-Asides, `plan` **und die Turn-Boundaries** (`ENGINE_TURN_START`/`ENGINE_TURN_END`) weiterhin — beides ist strukturell, nicht plaudernd: Busy-Spinner, foots One-Shot-Turn-Gate und Remote-Treiber tracken Turns darüber, und seit dem persist-gebundenen `process-steer`-Ack (`planning/archive/active-message-queue.md` §2) sind die Turn-Pings das einzige Signal, dass ein Turn läuft
- `normal` — `metrics` aggregiert, `status` für Tool-Boundaries und expliziter `SCRIPT_PROGRESS` aus Skripten
- `verbose` — zusätzlich Engine-eigene `INFO`-Pings, jedes Tool-Detail

`SCRIPT_PROGRESS` ist bewusst kein `INFO`: ein expliziter `vance.process.progress(...)`-Aufruf im Skript wird vom Skript-Autor *gewollt* — der gehört nicht in den filterbaren Engine-Aside-Bucket.

Default: `normal`. User-globaler Override später über Settings (`ux.progress.default`), nicht v1.

---

## 10. v1-Scope

**Drin**:

- `MessageType.PROCESS_PROGRESS` + Envelope-DTO + drei Payload-Klassen + `UsageDelta` in `vance-api`
- `ProgressEmitter`-Service in `vance-brain` (zentraler Source-Block-Filler, vergibt `operationId` für `_START`-Pings)
- AI-Layer-Hook für `metrics` (an `AiTraceLogger`-Erweiterung gekoppelt)
- Tool-Executor-Decorator für `status(TOOL_START/END)` mit Token-Delta-Snapshot → `usage` am `TOOL_END`
- `CLIENT_TOOL_INVOKE`-Path emittiert `status(TOOL_START)` beim Aussenden, `operationId` wandert über `CLIENT_TOOL_INVOKE`/`CLIENT_TOOL_RESULT`
- Marvin & Vogon emittieren `plan` bei Mutation, plus `status(NODE_DONE)` / `status(PHASE_DONE)` mit `usage` am Knoten-/Phasen-Ende
- Arthur emittiert `status` für Tool-Boundaries und Sub-Process-Spawn
- Eddie emittiert `status(DELEGATING)` beim Sub-Engine-Spawn (gepaart mit `TOOL_END` beim Sub-Process-Ergebnis)
- vance-foot rendert alle drei Varianten (HUD-Zeile, Plan-Panel, Toast-Stream) und misst Wall-Clock pro `operationId` clientseitig
- `params.progress` honoriert

**Draußen**:

- Web-UI-Rendering (Plan-Panel-Komponente, HUD-Widget) — Followup mit Web-UI-Editor-Arbeit
- Cross-Pod-Routing über Cluster-Backplane
- Plan-Diff-Protokoll (volle Snapshots reichen)
- Persistenz von `status`-Verlauf (per Definition flüchtig)
- Late-Join-Replay (Reconnect zeigt aktuellen `metrics`/`plan`-State per REST-Pull, kein Event-Replay)
- Per-User-globales Default-Setting (`params`-Override reicht v1)

---

## 11. Umsetzungsschritte

1. `MessageType.PROCESS_PROGRESS` + Envelope-DTO (`ProcessProgressNotification`) + Enums (`ProgressKind`, `StatusTag`) + drei Payload-Klassen (`MetricsPayload`, `PlanPayload`, `StatusPayload`) + `UsageDelta` + `PlanNode` in `vance-api/ws`. Alle mit `@GenerateTypeScript` für Web-UI.
2. `ProgressEmitter` in `vance-brain/events`: zentraler Service, der den Source-Block aus `ThinkProcessDocument`/Engine-Context befüllt und an `ClientEventPublisher` weiterreicht. Methoden: `emitMetrics(...)`, `emitPlan(...)`, `emitStatus(...)` plus `openOperation(tag, text)` (vergibt `operationId`, pusht `_START`) / `closeOperation(operationId, tag, text, usage)` (pusht `_END`-Variante mit gefülltem `usage`).
3. AI-Layer-Hook (an `AiTraceLogger` oder `ChatResponse`-Wrapper): kumuliert Tokens am Process-Doc, ruft `ProgressEmitter.emitMetrics(...)` nach jedem Roundtrip. Token-Totale am `ThinkProcessDocument` sind die Quelle für die `UsageDelta`-Snapshots in §6a.
4. `ToolExecutionInterceptor` in `vance-brain`: Decorator um den Tool-Executor-Pfad (Arthur's `invokeOne`). Vor Execution: `openOperation(TOOL_START, …)` + Snapshot (`tokensInTotal`, `tokensOutTotal`, `llmCallCount`, `Instant.now()`). Nach Execution: Differenz bilden, `closeOperation(operationId, TOOL_END, …, usage)`. Bei reinen FS-Tools sind die Token-Felder 0 — `elapsedMs` bleibt gefüllt.
5. `CLIENT_TOOL_INVOKE`-Path: Brain pusht `status(TOOL_START)` beim Aussenden, hängt `operationId` an die `CLIENT_TOOL_INVOKE`-Message; bei `CLIENT_TOOL_RESULT` zurück baut der Brain den `TOOL_END`-Ping mit `usage` (`elapsedMs` = Brain-Roundtrip-Zeit).
6. Marvin & Vogon: `emitPlanSnapshot()` an Mutationspunkten, ruft `ProgressEmitter.emitPlan(...)` mit aktuellem Tree. Beim Knoten-Eintritt Snapshot der Process-Totale halten; beim Knoten-Übergang auf `done`/`failed` `closeOperation(NODE_DONE, …, usage)` (Marvin) bzw. `PHASE_DONE` (Vogon).
7. `params.progress` in `RecipeResolver` als Default-Param; `ProgressEmitter` filtert vor Push (kein Konstanten-Check in jeder Engine).
8. vance-foot: drei Renderer (HUD-Zeile mit `\r`-Overwrite, Plan-Panel via Lanterna, Toast-Stream als ANSI-Dim-Lines unter dem Chat) — alle hängen am gleichen `PROCESS_PROGRESS`-Subscribe-Punkt, dispatchen per `kind`. Pro `operationId` wird `Instant started` lokal gehalten; bei `_END` wird Wall-Clock-Differenz gerendert (Spinner-Tick ~250 ms, läuft nur bei nicht-leerer Operation-Map).
