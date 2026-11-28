# Process-Engine Reply-Channel — Design + Migration

> Refactor des Parent-Child-Notification-Modells: explizit emittierte
> `REPLY`-Events ersetzen die status-getriebene
> `ParentNotificationListener`-Inferenz. Auto-WAIT in `ArthurEngine`
> entfällt. Lane-Status und Parent-Notification werden orthogonal.

Status: **Draft, kein Code-Patch**. Konsens-Findung mit User.

---

## 1. Warum

Drei Bugs, alle aus derselben Wurzel:

1. **Auto-WAIT verschluckt Worker-Reply** (`analysis/sess_fb385930/FINDINGS.md`,
   `analysis/sess_97483d45/FINDINGS.md`). Arthur sieht ein BLOCKED-Event vom
   Delegation-Worker und yieldet ohne LLM-Turn — der Worker-Reply landet nie
   beim User.
2. **`awaiting=false` → IDLE feuert kein Event** (Worker #2 auf mini).
   Ford-Worker, die mit `respond(awaiting=false)` final terminieren, gehen
   nach IDLE; `mapStatus(IDLE) → null` → kein Parent-Event, Reply geht
   verloren.
3. **BLOCKED ist semantisch mehrdeutig.** Ford/Arthur/Eddie nutzen BLOCKED
   als „awaiting=true, finaler Reply liegt vor" — Slart/Marvin nutzen
   BLOCKED als „parking auf Child, kein User-Inhalt". Derselbe Status, zwei
   Bedeutungen, keine Diskriminierung im Listener.

Die Wurzel: `ThinkProcessStatus` ist ein **Lane-Scheduling-Modell**, wird
aber als **Parent-Notification-Protokoll** missbraucht. Status-Übergänge →
ProcessEvents reichen nicht aus, um „Worker hat dem User was zu sagen" von
„Worker macht intern was" zu unterscheiden.

## 2. Zielmodell

Zwei orthogonale Achsen mit klarer Verantwortung:

| Achse | Wer setzt | Wer liest | Zweck |
|---|---|---|---|
| **Lane-Status** (`INIT/RUNNING/IDLE/BLOCKED/WAIT/SUSPENDED/PAUSED/CLOSED`) | Runtime + Engine via `updateStatus` | Scheduler, Persistenz, UI-Statusspalte | Wer darf wann auf der Lane laufen, wann darf evicted/persistiert/resumed werden |
| **Reply-Channel** (REPLY-Events) | Engine via `context.emitReply(text)` | Parent (Inbox), Client (UI live-rendering) | „Engine hat ein vollständiges Ergebnis für den Parent" |

Zusätzlich der bestehende **PROGRESS-Channel** (METRICS/PLAN/STATUS) — unverändert,
nur für Live-Status am Client, nicht für Parent-Entscheidungen. REPLY wird
eine neue Variante derselben `PROCESS_PROGRESS`-Message.

### 2.1 REPLY — der semantische Output-Kanal

- **Vollständigkeitsdisziplin:** jedes REPLY ist ein in sich
  abgeschlossenes Ergebnis. Kein „Teil 1 von 2", keine
  inkrementellen Fragmente. Wer Streaming braucht, nimmt PROGRESS.
- **Default 1, multi erlaubt:** pro Worker-Leben standardmäßig genau ein
  REPLY (Antwort auf den User-Goal). Mehrere REPLYs sind erlaubt, wenn die
  Engine sinnvoll mehrere voneinander unabhängige Ergebnisse produziert
  (Beispiel-Hypothese: Worker stellt erst eine Klärungsfrage als REPLY,
  bekommt Antwort, liefert dann die finale Antwort als zweites REPLY).
  **Discipline:** jedes der N REPLYs muss vom Parent unabhängig vom
  nächsten verarbeitbar sein.
- **Push-as-it-happens:** der Parent reagiert auf jedes REPLY sofort. Kein
  Buffering im Parent-Pfad. Wer wirklich sammeln will (Marvin's
  Aggregate-Knoten, Vogon's Phasen-Worker), sammelt in seinem **eigenen
  Engine-State** — nicht durch verzögertes Drainen der Inbox.
- **Self-Contained Attribution:** REPLY-Event trägt mit, welche User-Input-Turn
  es beantwortet (heute schon im Listener als `inResponseToAt` errechnet —
  zieht in den REPLY-Envelope um).

### 2.2 Lifecycle — DONE / FAILED / STOPPED

- **DONE** = Worker geplant geschlossen, kein weiteres REPLY mehr. **Inhalt
  ist leer** (Reply kam vorher).
- **FAILED** = Worker geschlossen wegen Fehler. Trägt `reason` (kurz).
  Inhalts-Body (falls vorhanden) wurde *vorher* als REPLY emittiert.
- **STOPPED** = extern gestoppt (User / Parent via `process_stop` / Cleanup
  via Archive/Abandon). Trägt optional `reason`.
- **BLOCKED / IDLE / WAIT / RUNNING / PAUSED / SUSPENDED** = **kein** Event
  an den Parent. Pure Lane-Logik.

Der Lifecycle-Event verbleibt im heutigen `ParentNotificationListener`-Pfad
(Pendant zu `mapStatus(CLOSED) → mapClosedToEventType`), aber **stark
abgespeckt**: kein `enrichWithLastReply`, kein `engine-output-translator`-Hook,
keine Branch auf `producesUserFacingOutput`. Reine Lifecycle-Markierung.

### 2.3 PROGRESS — unverändert

`ProgressEmitter` bleibt mit `METRICS/PLAN/STATUS`, ergänzt um `REPLY`
als vierte Variante. Routing der ersten drei: nur Client (wie heute).
Routing von REPLY: Client + Parent-Inbox (neu).

## 3. API

### 3.1 Engine-Side: REPLY emittieren

```java
// Neue Methode auf ThinkEngineContext
void emitReply(String content);
void emitReply(String content, ReplyMeta meta);  // mit Attribution etc.

// ReplyMeta optional:
record ReplyMeta(
    @Nullable Instant inResponseToAt,   // welche User-Input-Turn?
    @Nullable Map<String,Object> payload // strukturierter Side-Channel für Vogon-style Parents
) {}
```

Implementierung in `ThinkEngineContextImpl` routet an `ProgressEmitter.reply(...)`.

### 3.2 PROGRESS-Envelope: neue Variante

```java
enum ProgressKind { METRICS, PLAN, STATUS, REPLY }    // ← +REPLY

record ReplyPayload(
    String content,
    @Nullable Instant inResponseToAt,
    @Nullable Map<String,Object> payload
) {}

class ProcessProgressNotification {
    // existing fields...
    @Nullable ReplyPayload reply;    // ← new, genau eines der payload-Felder gesetzt
}
```

### 3.3 ProgressEmitter — REPLY-Routing

```java
public void reply(ThinkProcessDocument process, String content, ReplyMeta meta) {
    // a) wie heute: PROCESS_PROGRESS auf sessionId-Topic publishen
    publishToClient(process, ProgressKind.REPLY, ...);

    // b) NEU: REPLY in Parent-Inbox enqueuen
    String parentId = process.getParentProcessId();
    if (parentId != null) {
        SteerMessage.Reply replyMsg = new SteerMessage.Reply(
            process.getId(), process.getName(),
            content, meta.inResponseToAt(), meta.payload());
        thinkProcessService.appendPending(parentId, replyMsg);
        wakeLane(parentId);
    }
}
```

Cross-Pod-Routing läuft über den existierenden `DocumentService`-Trigger
(wie heute für ProcessEvents).

### 3.4 SteerMessage — neuer Typ

`SteerMessage` ist die sealed-type-Familie der Inbox-Nachrichten. Heute:
`UserChatInput`, `ProcessEvent`, `ToolResult`, `ExternalCommand`. **Neu:**

```java
sealed interface SteerMessage permits UserChatInput, ProcessEvent, Reply, ToolResult, ExternalCommand {}

record Reply(
    String sourceProcessId,
    String sourceProcessName,
    String content,
    @Nullable Instant inResponseToAt,
    @Nullable Map<String,Object> payload
) implements SteerMessage {}
```

`ProcessEvent` bleibt für Lifecycle-Events (`DONE`/`FAILED`/`STOPPED`) — kein
Body-Inhalt mehr, nur Marker.

### 3.5 ParentNotificationListener — abgespeckt

| Status-Übergang | Heute | Neu |
|---|---|---|
| `→ BLOCKED` | Event `BLOCKED` mit enriched Last-Reply | **kein Event** |
| `→ IDLE` | kein Event | **kein Event** |
| `→ CLOSED (DONE)` | Event `DONE`, optional translator-pass | Event `DONE`, leer |
| `→ CLOSED (FAILED)` | Event `FAILED`, optional translator-pass | Event `FAILED` mit `reason` |
| `→ CLOSED (STOPPED/AUTO_CLOSE)` | Event `STOPPED` | Event `STOPPED` mit optional `reason` |
| `→ CLOSED (ARCHIVED/USER_DELETE/ABANDONED)` | Event `STOPPED` | Event `STOPPED` mit `reason="archived/deleted/abandoned"` |

`enrichWithLastReply`, `shouldTranslateEngineOutput`, `translateEngineOutput`,
`findLastUserInputAt` → entfallen oder wandern in den
Engine-`emitReply`-Pfad (siehe §4.5 Hactar).

### 3.6 ArthurEngine — REPLY-Handling im Drain

- `tryAutoWaitOnDelegationPointerBlocked` + `shouldAutoWaitOnDelegationPointerBlocked` → **entfallen vollständig**.
- Drain-Logik des Inbox: behandelt `Reply`-Messages neben `UserChatInput`
  und `ProcessEvent` (Lifecycle). REPLY in der Inbox → der Parent-LLM sieht
  den Worker-Inhalt als `<process-event sourceProcessId=…>` (gleiches XML
  wie heute, nur ohne Status-Marker).
- `<process-event>`-Rendering: Inhalt aus dem REPLY (statt aus
  `enrichWithLastReply`). Type-Attribut wird `reply` statt `blocked`.
- `updateDelegationPointer` läuft unverändert (Pointer-Pflege ist nicht von
  diesem Refactor betroffen).
- `Active workers`-Block: zeigt Worker mit Status (`running`/`blocked`/
  `waiting`) wie heute — Status-Lookup bleibt Pull-Mechanik.

## 4. Per-Engine-Migration

### 4.1 FordEngine (web-research, einfacher Reactive-Worker)

**Heute:** `Ford.steer` ruft am Turn-Ende `thinkProcessService.updateStatus(BLOCKED/IDLE)` je nach `awaitingUserInput`. Bei BLOCKED feuert der Listener.

**Neu:** Direkt nach dem `respond()`-Append der ASSISTANT-Chat-Message:

```java
context.emitReply(finalText, ReplyMeta.builder()
    .inResponseToAt(lastUserInputAt)
    .build());
```

Lane-Status wechselt danach IDLE oder BLOCKED — beide werden vom Parent
ignoriert. Dadurch ist Bug #2 (awaiting=false → IDLE → kein Event)
automatisch gelöst.

### 4.2 ArthurEngine (chat-Parent)

**Heute:** RELAY-Action sendet Worker-Content an User per
`chatLog.append(ASSISTANT)`. Auto-WAIT verschluckt erste BLOCKED-Events.

**Neu:**
- Auto-WAIT raus.
- Im Drain: bei `SteerMessage.Reply`-Item — gerendert als
  `<process-event type="reply" …>` in den LLM-Prompt; Arthur LLM entscheidet
  RELAY/ANSWER/DELEGATE/etc.
- Bei eigener User-facing Response (`ANSWER`/`ASK_USER` action) →
  `context.emitReply(text)` (für den Fall dass *Arthur* selbst Sub-Engine
  eines Eddie/Multi-Engine-Setups ist).
- Bei `RELAY` (Arthur reicht Worker-Text durch) →
  `context.emitReply(text)` — dass Arthur selbst auch einen Parent haben
  könnte (Eddie-spawned-Arthur), darf nicht verschluckt werden.

### 4.3 EddieEngine (Personal-Hub, kann Arthur spawnen)

**Heute:** Empfängt ProcessEvents via Listener-Enrichment (analog Arthur).
Kein Auto-WAIT, aber dieselbe `enrichWithLastReply`-Abhängigkeit.

**Neu:**
- Drain handelt `SteerMessage.Reply` wie Arthur.
- Bei eigener Reply an Parent / User → `context.emitReply(text)`.
- WS-Pooling (Working-WS zu Worker) und `findWorkerLink`-Pfad bleiben
  unverändert — die WS-Side-Channel ist orthogonal zum REPLY-Mechanism
  und liefert Live-View, nicht Steer-Input.

### 4.4 MarvinEngine (Tree-of-Tasks)

**Heute:** liest Kind-Resultate direkt aus den Knoten-Mongo-Dokumenten
(`renderChildrenResultsBlock`). Hängt nicht am Listener-Enrichment.

**Neu:**
- Kein Eingangs-Pflichtumbau — Marvin's `handleProcessEvent` darf REPLY-Events
  einfach ignorieren (Knoten-State ist Quelle der Wahrheit). Optional kann
  Marvin den REPLY-Inhalt zusätzlich in den Knoten-State synchronisieren.
- **Ausgangs-Migration:** Wenn ein Marvin-Root-Worker CONCLUDE-Knoten
  fertig hat, emittiert er via `context.emitReply(rootConcludeText)` für
  seinen Parent. Heute baut `MarvinEngine.summarizeForParent` das in den
  DONE-Listener-Pfad ein — neu: gleicher Text via `emitReply` *vor* dem
  DONE-Übergang.

### 4.5 VogonEngine (Phased Strategy-Runner)

**Heute:** synchroner `spawnAndAwaitWorker` + `readLastAssistantText` aus
Chat-History. Kein Listener-Enrichment, kein Auto-WAIT.

**Neu:**
- Kein Eingangs-Pflichtumbau — Vogon's deterministische Phasenlogik ist
  blind für REPLY-Inbox-Items (drain bleibt defensiv).
- **Ausgangs-Migration:** Bei Phasen-Worker-DONE *könnte* Vogon (heute
  optional) eine Per-Phase-REPLY emittieren, wenn `phaseArtifacts` einen
  user-facing Output haben. v1: skip — Vogon emittiert nur eine finale
  REPLY beim Run-Ende (oder gar keine, falls Vogon nur in Artefakten
  arbeitet).

### 4.6 ZaphodEngine (Multi-Head-Council/Debate)

**Heute:** synchron Head-Replies in State-List, kein Listener-Enrichment.

**Neu:**
- Kein Eingangs-Pflichtumbau (Heads laufen synchron, Inbox-Drain defensiv).
- **Ausgangs-Migration:** Beim Round-Abschluss (Consensus erreicht oder
  max-rounds) → `context.emitReply(finalSummary)`.

### 4.7 SlartibartfastEngine (Recipe-Author + Hactar-Spawner)

**Heute:** spawnt Hactar als Child, geht BLOCKED während Hactar läuft —
genau der Fall, gegen den Auto-WAIT gebaut wurde.

**Neu:**
- **Parking-Path emittiert kein REPLY.** Wenn Slart auf Hactar wartet,
  bleibt Slart still gegenüber dem Parent. Lane geht BLOCKED, aber kein
  Event nach oben. Damit fällt der Auto-WAIT-Use-Case weg.
- **Final-Path:** wenn Slart sein Recipe gebaut hat + Hactar gelaufen ist
  + Final-Output zusammengestellt → `context.emitReply(finalOutput)`. Der
  Output kann durch den `engine-output-translator` rendern, **bevor** er
  emittiert wird (Translator wird Engine-Konzern, nicht Listener-Konzern).

### 4.8 HactarEngine (Script-Runner)

**Heute:** `producesUserFacingOutput=false`. Bei DONE läuft im Listener
der `engine-output-translator` LightLlm-Call und ersetzt die humanSummary.

**Neu:**
- Hactar emittiert pre-DONE einen REPLY: rohe Script-Return-Value, dann
  durch `engine-output-translator` (oder belässt sie roh wenn Parent
  Hactar-Output verarbeiten kann — Slart, Cortex).
- DONE folgt mit leerem Body.

## 5. Migration-Order

```
Schritt 1: Infrastruktur
  - ProgressKind.REPLY + ReplyPayload
  - ProgressEmitter.reply(...) mit Parent-Routing
  - SteerMessage.Reply
  - ThinkEngineContext.emitReply()
  - Drain-Stelle in ArthurEngine + EddieEngine kann SteerMessage.Reply lesen
    (rendering als <process-event type="reply" …>)
  → Existing Engines emittieren noch nichts. ParentNotificationListener
    macht weiter wie heute. Kein User-sichtbarer Effekt.

Schritt 2: Ford als Pilot
  - Ford.steer → context.emitReply nach respond()
  - Bug Repro-Test (qa/ai-test/) wird grün
  → Parent (Arthur) sieht jetzt sowohl alten BLOCKED-Event als auch neuen
    REPLY-Event. Drain dedupliziert: bevorzugt REPLY, ignoriert BLOCKED
    wenn REPLY mit gleichem inResponseToAt schon da.

Schritt 3: Listener-Slim-Down
  - mapStatus(BLOCKED) → null
  - enrichWithLastReply / translator-Hooks raus
  - DONE/FAILED tragen keinen Inhalt mehr
  → Engines die noch nicht migriert sind (Marvin/Vogon/Zaphod/Eddie/Slart/
    Hactar) verlieren ihre Listener-Content-Anreicherung. Müssen vorher
    migriert sein!

Schritt 4: Restliche Engines migrieren
  - Eddie (emitReply in RELAY-Path)
  - Slart (parking emittiert nichts, final emittiert REPLY)
  - Hactar (pre-DONE REPLY mit translation)
  - Marvin (root-CONCLUDE emittiert REPLY)
  - Zaphod (round-end emittiert REPLY)
  - Vogon (final-phase emittiert REPLY, optional)

Schritt 5: Cleanup
  - ArthurEngine.tryAutoWaitOnDelegationPointerBlocked entfernen
  - ArthurEngine.shouldAutoWaitOnDelegationPointerBlocked entfernen
  - alle BLOCKED-Event-Render-Pfade aus Arthur/Eddie raus
  - Test: ArthurEngineAutoWaitTest entfernen / als
    NoBlockedEventToParentTest neu schreiben
```

Zwischen Schritt 2 und 3 läuft das System mit Doppel-Events (BLOCKED + REPLY)
— da müssen wir verhindern, dass Arthur doppelt RELAYed. Drain-Dedup auf
`(sourceProcessId, inResponseToAt)` als Schlüssel.

## 6. Test-Plan

### 6.1 Unit

- `ArthurEngineDrainTest`: Drain mit `SteerMessage.Reply` → erzeugt
  `<process-event type="reply">`-Block im LLM-Prompt; Drain mit
  `SteerMessage.ProcessEvent(DONE)` → erzeugt Lifecycle-Block.
- `ProgressEmitterTest`: `reply(child, content)` enqueued
  `SteerMessage.Reply` an `parent`'s Inbox + published WS-Frame.
- `ParentNotificationListenerTest`: BLOCKED-Transition feuert **nicht**
  mehr. DONE/FAILED/STOPPED feuern weiterhin, ohne Content.

### 6.2 E2E (`qa/ai-test/`)

- **`ArthurRelaysWorkerReplyTest`** (DER Gemini-Repro aus
  `analysis/sess_fb385930/`): User-Prompt → Arthur DELEGATE → Ford emittiert
  REPLY → Arthur RELAYs innerhalb ≤2 s. Heute rot, nach Schritt 2 grün.
- **`FordIdleReplyEmittedTest`**: Worker terminiert mit `awaiting=false`
  (Final-Reply ohne weiter zu warten) → REPLY landet beim Parent. Heute
  völlig stumm.
- **`SlartParkingNoNoiseTest`**: Slart spawnt Hactar, geht BLOCKED →
  Parent bekommt **kein** Event (heute kriegt er BLOCKED-Spam mit Slart's
  stalem Last-Reply).
- **`MultiWorkerOrderTest`**: Arthur spawnt Worker A → Worker A REPLY →
  Arthur RELAYs A. Dann User-Folgeprompt → Arthur DELEGATE auf Worker B →
  Worker B REPLY → Arthur RELAYs B. Pointer-Pflege wie heute.

### 6.3 Integrationsregression

- Marvin Tree-Test: Root-Worker CONCLUDE läuft → Parent (Arthur) sieht
  REPLY mit AGGREGATE-Inhalt, nicht mehr Listener-enriched Marvin-Last-Reply.
  Inhalt äquivalent.
- Hactar Script-Test: Hactar-Script return value endet als REPLY beim
  Parent durch Translator gerendert. Inhalt äquivalent zu heute.

## 7. Risiken & Offene Fragen

- **Order REPLY-vor-DONE:** Wenn Engine bei einem Lane-Turn-Ende kurz
  hintereinander REPLY emittiert und sofort `updateStatus(CLOSED)` aufruft,
  müssen beide Appends in derselben Pending-Queue serialisiert landen.
  Sonst überholt DONE den REPLY und Parent drop-t den Pointer bevor er
  den Content gesehen hat. → Lösung: ProgressEmitter.reply() + Status-Update
  in einer Lane-Transaction wrappen, oder `appendPending` mit Sequence-Garantie
  benutzen.

- **Doppel-Events während Migration (Schritt 2):** Ford emittiert REPLY +
  Listener feuert BLOCKED. Arthur sieht beides, würde doppelt RELAYen. →
  Drain-Dedup-Logik (siehe §5) auf `(sourceProcessId, inResponseToAt)`.

- **Engine-Output-Translator-Verlagerung:** Hactar/Slart's Translator-Call
  läuft heute im Listener, dadurch hat der Parent immer den finalen Text.
  Nach Migration läuft der Translator im Engine-Emit-Pfad. Wenn der
  Translator-Recipe fehlt (z.B. lokale Dev-Umgebung ohne LLM-Keys), kommt
  ungerenderter Hactar-Output beim Parent an — Verhalten ist heute
  identisch (Listener fällt auf rawSummary zurück), aber Stelle ist neu.

- **`activeDelegationWorkerId` bleibt unverändert.** Pointer-Verwaltung,
  Auto-Forward (User-Input während Worker BLOCKED → forward an Worker),
  alles bleibt wie heute. Falls dort ebenfalls Bugs sind (Pointer-Clear
  bei Re-DELEGATE, FINDINGS Bug #2/#4) — **separater Refactor**.

- **`workerLinks` bleibt leer in der heutigen Realität.** Die
  `workerLinks`-Liste in `ThinkProcessDocument` wird heute nur von Eddie
  per `process_create` mit Working-WS gefüllt. Arthur lässt es leer. Bleibt
  so — kein Teil dieses Refactors.

- **Marvin's spawned-by-WORKER-Knoten emittieren REPLY an Marvin (nicht an
  den Marvin-Root-Worker's Parent).** Default-Pfad: jeder Sub-Worker hat
  Marvin als `parentProcessId`, REPLY landet bei Marvin, Marvin entscheidet
  ob/wann sie nach oben weitergegeben werden (siehe §4.4).

- **Big-Bang vs. inkrementell:** Migration in 5 Schritten ist
  inkrementell. Jeder Schritt soll für sich grün-baubar sein und keine
  Sessions kaputt machen. Schritt 3 (Listener-Slim-Down) ist der riskanteste —
  dort muss alles davor migriert sein.

## 8. Code-Touch-Punkte (Übersicht)

```
api/
  ProgressKind                    + REPLY
  ProcessProgressNotification     + reply payload field
  SteerMessage (sealed)           + Reply record

shared/
  ThinkEngineContext              + emitReply(...)
  ThinkEngineContextImpl          ↳ route to ProgressEmitter

brain/
  progress/ProgressEmitter        + reply(child, content)
                                  ↳ publishToClient + appendPending(parent)
  thinkengine/
    ParentNotificationListener    slim down (BLOCKED → null, no enrich/translate)
    ThinkEngine                   no API change (summarizeForParent bleibt
                                  als Lifecycle-Hook nutzbar)

  arthur/ArthurEngine             - tryAutoWaitOnDelegationPointerBlocked
                                  - shouldAutoWaitOnDelegationPointerBlocked
                                  + Drain handles SteerMessage.Reply
                                  + emitReply on ANSWER/ASK_USER/RELAY
  eddie/EddieEngine               + Drain handles SteerMessage.Reply
                                  + emitReply on equivalent action-handlers
  ford/Ford                       + emitReply after respond()
  slartibartfast/SlartibartfastEngine
                                  + emitReply before final DONE
                                  - producesUserFacingOutput-Branch (translator
                                    moves into emit-path)
  hactar/HactarEngine             + emitReply with translated output before DONE
  marvin/MarvinEngine             + emitReply on root CONCLUDE
  vogon/VogonEngine               + emitReply on final phase (v1: skip optional)
  zaphod/ZaphodEngine             + emitReply on round-end

qa/ai-test/
  ArthurRelaysWorkerReplyTest         (neu)
  FordIdleReplyEmittedTest            (neu)
  SlartParkingNoNoiseTest             (neu)
  MultiWorkerOrderTest                (neu)
```

Geschätzter Aufwand: 2-4 Tage konzentriert. Hauptzeit fließt in
Engine-Migration + E2E-Tests, nicht in Infrastruktur.

## 9. Was NICHT in diesem Refactor

- `activeDelegationWorkerId`-Pointer-Bugs (Re-DELEGATE-Pfad, Pointer-Reset
  nach RELAY) — eigenes Item, ggf. Plan-Doc-Folger.
- `workerLinks`-Konsistenz (heute leer für Arthur, voll für Eddie) — bleibt
  Status quo.
- Multi-Tenant-Cluster-Pod-Awareness von REPLY-Routing — nutzt den
  existierenden Cross-Pod-Trigger via DocumentService, keine neue
  Pod-Adressierung nötig.
- PROGRESS-Channel-Erweiterungen (z.B. erzwungenes Heartbeat) — separate
  Diskussion.
