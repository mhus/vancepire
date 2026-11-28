# Plan — Aktive Message-Queue: Senden während der Turn läuft

> Status: **implementiert** — Phasen 1–3 am 2026-10-04 gebaut und getestet
> (Details, Abweichungen und offene Punkte in §9). Feature-Beschreibung:
> `readme/active-message-queue.md`. Die Produkt-Wahrheit landet weiterhin
> in: `specification/public/think-engines.md` §3 (steer-Kontrakt),
> `specification/public/arthur-engine.md` §2.4 + §3.8/§3.9 (Aufnahme-Kadenz),
> `specification/public/websocket-protokoll.md` + `live-ws.md` (Ack- und
> Event-Vertrag), `specification/public/web-ui.md` (Composer-Zustände) —
> **diese Spec-Edits stehen noch aus** (§9). Dieses Dokument bleibt Design-
> Plan und Design-Historie (warum, verworfene Wege, Phasen).
>
> Stand: 2026-10-04. Ausgelöst durch die Beobachtung: *„Wenn eine Think
> Engine läuft und ich derweile was Neues eingeben will, geht das nicht —
> neuere Agent-Loops nehmen queued Messages beim nächsten Loop-Durchlauf
> mit."*
---

## 0. Auslöser

Während ein Engine-Turn läuft, kann der User keine Folge-Nachricht
abschicken. Moderne Agent-Loops (Claude Code u.a.) können das aber: die
Nachricht geht in eine Queue und der Agent nimmt sie beim nächsten
Loop-Durchlauf mit auf. Gewünscht sind drei Dinge:

1. **Engine-Seite:** der Loop weiß, dass eine Message vorliegt, und nimmt
   sie auf (mid-turn, am nächsten Loop-Rand).
2. **Client-Seite:** senden ist erlaubt, auch wenn der Engine noch nicht
   „Turn fertig" gemeldet hat.
3. **Client-Seite:** Anzeige der gequeue'ten Messages.

---

## 1. Befund: die Queue existiert — sie sitzt nur an den falschen Stellen

Der erste Eindruck („es gibt keine Queue") trifft nicht zu. Serverseitig ist
die aktive Queue **gebaut und produktiv**:

| Baustein | Wo | Stand |
|---|---|---|
| Persistente Inbox pro Process | `EngineMessageDocument` (via `PendingMessageMapper` gegen das Legacy-`PendingMessageDocument`), `ThinkProcessService.appendPending` | write-through, **ack-on-persist**, idempotent dedup über `messageId` |
| Drain im Loop | `ThinkEngineContext.drainPending()` → `ThinkProcessService.drainPending` | holt **alle** gepufferten Messages eines Lane-Turns |
| Auto-Wakeup | Lane-Scheduling + Wakeup-Pfad | „New messages that arrive after this call become available for the next lane-turn (Auto-Wakeup)" — JavaDoc `drainPending` |
| Crash-Safety | `EngineMessageReplayer` (Bootstrap) | ein kurz vor dem Restart eingetroffener Steer wird beim Resume gespielt |
| Mid-Turn-Ankündigung | `ProcessEventEmitter`, `ParentNotificationListener` | Prozess-zu-Prozess-Events laufen über dieselbe Queue |

Und die Engines drainen **bereits an Loop-Rändern**: Arthurs `runTurn` ist
eine äußere Schleife, die pro Iteration `drainPending()` zieht
(`ArthurEngine.java:539`, Halt-Check direkt davor); Frankie
(`FrankieEngine.java:401`), Benjy (`BenjyEngine.java:272`), Marvin
(`MarvinEngine.java:380`) und Nutrimat (`AbstractNutrimat.java:392`)
drainen in ihren Iterationen; Hactar verwirft Inbound während der
Skript-Ausführung bewusst (`HactarEngine.java:329`).

Was tatsächlich fehlt — und was die Beobachtung aus §0 auslöst:

1. **Der WS-Ack ist turn-gebunden, nicht persist-gebunden.**
   `ProcessSteerHandler` beschreibt zwei Phasen: Receive-Thread hängt die
   `USER_CHAT_INPUT` an und quittiert *nicht*; ein Lane-Task
   (`runLaneTurn`) ruft `runTurnNow` auf und schickt den
   `process-steer`-Ack **nach dem kompletten Turn**
   (`ProcessSteerHandler.java:291`). Ein „empfangen, wird bearbeitet“
   gibt es auf dem Wire nicht.
2. **Die Clients verwechseln Ack mit Turn-Ende.** Web-Composer hält sein
   `sending`-Flag bis zum Reply (`ChatComposer.vue`), Fuß wartet
   synchron auf denselben Reply. Beide bauen daraus eine
   **clientseitige, unsichtbare, nicht-persistente Queue** (Details §5).
3. **Kein Aufnahme-Vertrag mid-turn.** Gedraint wird an der *nächsten
   Iteration der äußeren Schleife* — also nach `runTurnFor`, und ein
   Arthur-Turn kann sich über `maxIterations` LLM-Roundtrips +
   Tool-Ketten + Action-Loop-Judge-Verlängerungen strecken (Wallclock-Net
   30 min). Innerhalb von `runTurnFor` sieht niemand die Queue.

Die Latenz, die der User spürt, ist also nicht „keine Queue", sondern
„Ack = Turn-Ende" + „Pickup = Turn-Ende".

---

## 2. Die tragende Wire-Entscheidung

**`process-steer` quittiert das *Persistieren*, nicht das *Bearbeiten*.**

Der Persist-Ack ist serverseitig schon Realität (`appendPending` ist
ack-on-persist) — er muss nur nach außen gegeben werden:

- **Ack sofort** nach `appendPending` (Status-Beifeld unverändert, plus
  die Nachrichten-Id für die Queue-Anzeige).
- **Turn-Ende ist ein Event**, kein Request-Reply (der Client hat dafür
  schon `engine_turn_start`/`engine_turn_end` auf dem Progress-Kanal —
  `BusyIndicator` in Fuß konsumiert sie bereits).
- Der bestehende „collab"-Pfad beweist, dass der Immediate-Ack schon
  existiert: in Multi-User-Sessions quittiert `ProcessSteerHandler` eine
  *nicht an den Agenten adressierte* Nachricht sofort
  (`ProcessSteerHandler.java:190`), weil gar kein Turn läuft.

Damit lösen sich P2 (Senden erlaubt) und die Hälfte von P3 („queued"
kann bestätigt angezeigt werden) in einem Schritt — und die
Client-Fußfallen §5 (Kontext-Fang zu spät, FIFO-Blockade) weitgehend mit.

**Reihenfolge-Garantien bleiben wie heute:** Insert-Reihenfolge der Queue
ist die Verarbeitungsreihenfolge; dedup über `messageId`; „Kein Race,
kein Verlust" ist schon dokumentiert (arthur-engine §2.4).

---

## 3. Semantik: Steer vs. nächste Anfrage

Die Vorfrage, die vor P1 zu entscheiden ist: **Was bedeutet eine Message,
die mitten in der Arbeit eintrifft?**

- **Steer:** „mach weiter, aber mit X" — Korrektur/Info zur laufenden
  Arbeit. Soll mid-turn integriert werden.
- **Nächste Anfrage:** neues Thema *nach* der laufenden Arbeit. Soll die
  laufende Arbeit nicht zerreden.

Wenn alles ungefragt „mitgenommen" wird, wird aus einer Korrektur
versehentlich ein neuer Task (oder umgekehrt). V1-Entscheidung:

- **Eine eingehende User-Message ist per Default Steer-Intent** — so wie
  `steer()` im Lifecycle-Kontrakt schon definiert ist („Die Think Engine
  entscheidet, wie sie die Info in Memory und Plan integriert").
- Die Unterscheidung trifft das Modell, nicht der Client: eine
  Prompt-Regel im Engine-/Recipe-Manual — „user sent this while you were
  working: integrate into the running task; only treat it as a follow-up
  task if it clearly is one" (Wortlaut in `agent/prompts.md`-Disziplin,
  englisch).
- Mehrere gequeue'te Messages werden **gemeinsam** aufgenommen (ist heute
  schon das Drain-Verhalten) und in der Reihenfolge präsentiert.

Später (v2) kann eine Message das Intent-Feld bekommen oder der Client
eine „als Nächstes" / „jetzt einwirken"-Wahl anbieten. Nicht v1.

---

## 4. Die drei Bausteine

### P1 — Aufnahme-Kadenz am Think-Engine-Loop (mid-turn)

Nicht „alle Engines müssen jetzt mid-turn injizieren", sondern ein
**Capability-Contract**:

- `ThinkEngineContext` bekommt `hasPending()` (bzw. `peekPending()` für
  eine Anzahl/Previews ohne Drain).
- Die Stelle, an der geprüft wird, ist dieselbe wie beim Halt-Flag:
  der Loop-Kopf am **safe boundary** — nach abgeschlossenem Tool-Result,
  vor dem nächsten LLM-Call. **Nie** mitten in einer Tool-Chain
  (Vokabular aus dem Pause-Contract, think-engines §3: „Tool-Grenze,
  Step-Grenze, LLM-Call-Ende").
- **Opt-in pro Engine** (Engine-Default, Recipe-Override). Engines, bei
  denen Mid-Turn-Aufnahme strukturell falsch ist, behalten ihr heutiges
  Verhalten:
  - `hactar` — reine Skript-Execution, Inbound während des Laufs wird
    verworfen (bewusst so).
  - `wowbagger` — mechanischer Worker-Pool, Chunk-Doc-Publish als Commit.
  - `vogon` — Phasen/Gates; ein Gate entscheidet über einen definierten
    Zustand, nicht über „was der User gerade tippt".
  - `arthur` — **ist das Haupt-Ziel**: im Action-Loop von `runTurnFor`
    am Iterationskopf `hasPending()` prüfen; bei Treffer die laufende
    Runde höflich beenden (Terminal-Action „antworten") oder die Message
    als Current-Turn-Input der nächsten Runde mitnehmen.
- Synergie mit dem Action-Loop-Judge: ein Pending-Input ist ein legitimer
  Grund, einen Turn zu **beenden** („der User will was") — das verkürzt
  Runaway-Turns zusätzlich zum Wallclock-Net.

### P2 — Clients senden, während der Turn läuft

- **Web** (`ChatComposer.vue`): `sending = localSend || turnActive`
  blockiert heute Abschicken, Send-Button `:disabled="sending || …"`.
  Nach §2 (Ack persist-gebunden) fällt `localSend` nach Millisekunden;
  `turnActive` darf dann **nur noch** Talk-Modus/Auto-Send/Spinner
  steuern, nicht mehr das Abschicken.
- **Fuß** (`ChatInputService`): Chat-Content geht sofort raus, nicht
  mehr serialized hinter dem vorigen Round-Trip (Details §5).
- **Vorrang-Regel (unverändert):** ESC / `/pause` / `/stop` schlagen die
  Queue jederzeit. Fuß bypassed den Chat-Executor dafür schon heute
  (`ChatInputService.java:284`).
- **PAUSED-Auto-Resume:** `ProcessSteerHandler` flippt `PAUSED → IDLE`
  beim *Empfang* einer User-Nachricht („user-typed input is implicitly a
  continue signal", mit Resume-Präambel). Mit sofortigem Senden passiert
  der Flip wieder im richtigen Moment (Tippen), nicht beim späten
  Queue-Abfluss. Diese Regel bleibt — sie ist bewusst User-Input-getrieben
  und nicht das Gleiche wie das Wakeup-Verbot für `PAUSED`
  (think-engines §5), das nur Queue-Messages aus *anderen* Quellen
  betrifft.

### P3 — Anzeige als queued

Der Client soll **abbilden**, nicht selbst führen (Datenhoheit: die Queue
ist `EngineMessageDocument`):

- **Read pro Process:** undrainde Messages (WS-Request oder REST), mit
  `messageId`, Sendezeit, Absender, Kurztext. Ein Reconnect rekonstruiert
  die Queue-Sicht vollständig.
- **Drain-Event:** heute ist `markDrained` still. Ein kleines Event
  („message picked up", `messageId`) pro Drain — vermutlich über den
  bestehenden `progress`-Kanal — flippt die Client-Anzeige
  `queued → übernommen`.
- **Web:** baut auf dem bestehenden Optimistic-Echo auf
  (`ChatComposer.vue`: `optimisticId` + `rollback-echo`) — statt Rollback
  bekommt die Karte ein `queued`-Badge.
- **Fuß:** `❯`-Echo bekommt eine Zusatzzeile/-marke („2 Nachrichten
  werden nach dem Turn gesendet" bzw. nach §2 „gesendet, wird
  übernommen").
- Zustandsmodell: `gesendet (persist-ack)` → `übernommen (drained)` →
  `beantwortet`. „Beantwortet" ist v1 nur implizit über den Chat-Verlauf.

---

## 5. Client-Analyse (belegt, Stand 2026-10-04)

### Web-UI (`client_web` → `repos/vance/client`)

- `packages/vance-face/src/chat/ChatComposer.vue`:
  - `sending = localSend || props.turnActive` (Z. 345); Send-Frühabbruch
    `if (sending.value || !props.chatProcessName) return` (Z. 1003);
    Send-Button `:disabled="sending || uploading || …"` (Z. 1662).
  - `localSend` wird erst im `finally` des **abgewarteten**
    `process-steer`-Replies geleert → wegen des turn-gebundenen Acks
    (§1) ist der Composer **allein dadurch** für den ganzen Turn
    gesperrt. `turnActive`-Gate entfernen reicht also nicht — erst §2
    entsperrt den Composer tatsächlich.
  - Optimistic-Echo mit `rollback-echo` beim Fehlschlag — die
    Grundlage für P3.
- `packages/vance-face/src/chat/chatActivity.ts`: `turnActive` (für
  Activity-Strip / Talk-Modus) — bleibt für Anzeige-Zwecke erhalten.

### Fuß (`vance-foot`)

- **Tippen geht, Abschicken wartet:** `ChatRepl.onSubmit` → Echo →
  `submitFromRepl` → Chat-Content auf einen **Single-Thread-Executor**
  (`ChatInputService.java:92`, FIFO). `sendChatLocked` wartet
  **synchron** auf den Reply (`connection.requestStreaming`, 10 min
  Stille-Timeout, `DEFAULT_CHAT_TIMEOUT`), und der Reply kommt erst nach
  dem Turn (§1) → Folgezeilen frieren ein, ohne jede Anzeige.
- **Bewusst sauber getrennt (nicht anfassen):** REPL-Prompt bleibt
  während des Turns frei (ESC-Path); ESC/`/pause`/`/stop` bypassen den
  Executor; Prompt-Antworten (login, sandbox-permission, ask-user-Picker)
  laufen sofort auf dem Input-Thread (`offerToActivePrompt` — sonst
  Deadlock); Slash-Commands synchron auf dem REPL-Thread.
- **Fußfallen 1 — Kontext wird zu spät gefangen:**
  `ideContextBuilder.buildAndConsumeForSteer()`,
  `pendingAttachments.drain()` und `audit.appendUserInput` laufen **beim
  Senden**, nicht beim Tippen. Eine gequeued Nachricht bekommt die
  IDE-/App-Selektion und Attachments, die *später* aktiv sind; die
  One-shot-Selektion wird von der falschen Nachricht gegessen; das
  `.jsonl`-Audit weicht in der Reihenfolge ab. **Korrektheitsproblem,
  nicht Kosmetik** — P2 muss Kontext- und Attachment-Bindung an den
  Tippen-Zeitpunkt holen.
- **Fußfallen 2 — doppelte Authority:** Remote-Control
  (`RemoteControlService`, eigener `inputExecutor`) und `/debug/chat`
  (REST) dispatchen **neben** der REPL-Queue → deren Nachrichten landen
  sofort im Brain-Pending (mid-turn möglich), REPL-Text wartet. Zwei
  Pfade, zwei Semantiken. Nach §2/P2 laufen alle über dieselbe Queue.
- **Fußfallen 3 — Busy-Signal:** `BusyIndicator` wird zusätzlich von
  `engine_turn_start`/`engine_turn_end` getrieben — nach §2 ist das die
  alleinige Quelle für „läuft noch", der Round-Trip-Teil entfällt.

---

## 6. Verworfene Wege

- **Client-seitige Queue als führende Instanz** (was Fuß heute implizit
  tut): verworfen. Sie verliert bei Absturz/Disconnect, ist in zwei
  Clients doppelt zu implementieren, und verletzt die Datenhoheit — die
  Queue ist `EngineMessageDocument`, der Client bildet ab.
- **Ack turn-gebunden belassen + Client nur entsperren:** verworfen. Der
  Client könnte die Zeile dann zwar tippen, aber nicht losschicken
  (Fuß-Executor-FIFO, Web-`localSend`) — und der Persist-Ack, den der
  Server längst geben kann, bliebe ungenutzt.
- **Mid-Turn-Injection als Pflicht für alle Engines:** verworfen. In
  deterministischen Runnern (Vogon-Gates, Wowbagger-Chunks, Hactar-
  Skript) macht eine Eingabe den definierten Zustand kaputt; dort bleibt
  es beim Drain am Iterations-/Phasenrand.
- **Message bricht den laufenden Turn ab:** verworfen. Abbruch bleibt
  ESC/`/pause` — ein Queue-Eintrag ist eine Steuerung, kein Interrupt.
  Sonst hat der User zwei Knöpfe mit unklarer Hierarchie.
- **Getrennte Message-Typen „steer" vs. „next" im Wire-Format (v1):**
  zurückgestellt. Erst Verhalten beobachten, dann Typen — die
  `SteerMessage`-Sum-Type kann später ergänzt werden.

---

## 7. Offene Punkte

- **Rückholbarkeit:** gequeue'te Message vor Pickup editieren/löschen
  (Claude-Code-typisch, großer UX-Gewinn). `messageId` macht es sauber
  machbar; v2.
- **Multi-User:** Sender-Identity an der Queue-Anzeige (steht schon am
  `EngineMessageDocument`/`UserChatInput`); Mention-Routing
  (`multi-user-sessions.md` §3.3) beeinflusst, wer welche Queue sieht —
  in Collab-Sessions zeigt die UI die Queue des *adressierten*
  Prozesses.
- **Naming-Drift:** Specs reden vom `EngineMessageDocument`, der
  Legacy-Typ heißt `PendingMessageDocument` (Mapping in
  `PendingMessageMapper`). Beim Spec-Update bereinigen oder benennen.
- **`ProcessSteerCommand` in Fuß** (`/process-steer <name> <msg>`)
  blockiert mit `connection.request` synchron die REPL — nach §2 wird
  daraus ein kurzer Persist-Ack und der Befund gleicht sich an.
- **Voice/Talk-Modus:** Spracheingabe während eines Turns folgt P2;
  Voraussetzung ist die Queue-Anzeige, sonst redet der User ins Leere.

---

## 8. Phasenplan

| Phase | Inhalt | Ergebnis |
|---|---|---|
| **1** | §2: persist-gebundener Ack + Turn-Ende als Event; P3-Read und Drain-Event; Web- und Fuß-Composer senden sofort | Man *kann* während des Turns senden, sieht `queued`, nichts geht verloren |
| **2** | Fuß-Fußfallen: Kontext/Attachments/Audit beim Tippen binden; Remote-/REST-Pfad über dieselbe Queue | Fuß korrekt und konsistent |
| **3** | P1: `hasPending()`-Capability, opt-in pro Engine, Arthur als erste Implementierung + Prompt-Regel | Der Agent nimmt die Message am nächsten Loop-Rand mit auf |
| **4** (v2) | Edit/Löschen der Queue, Intent-Unterscheidung am Wire | Fein-UX |

**Bauen & Testen:** Unit-Tests mitliefern (neuer Code in `vance-shared` /
`vance-brain` / `vance-foot`), Fertigstellungsprüfung `./wb build` mit
Log-Datei, `wb qa` nur auf Aufforderung — Details `agent/build-test.md`.
Für Phase 1 bieten sich Lane-Tests an (Ack kommt vor Turn-Ende,
Drain-Event, Queue-Sicht nach Reconnect) und ein Fuß-/Web-Test je auf
„zwei Nachrichten während eines laufenden Turns".

---

## 9. Implementierungs-Record (2026-10-04)

Phasen 1–3 sind gebaut. Was wo steht:

| Baustein | Ort |
|---|---|
| Persist-Ack mit `messageId` + `queueDepth` | `ProcessSteerHandler` — Ack direkt nach `appendPending`, der Turn läuft detached und meldet über seine eigenen Kanäle; Turn-Fehler werden als `notify`-ERROR gemeldet, nicht mehr als Error-Reply (der Request ist längst quittiert) |
| Queue-Read `process-inbox` | `ProcessInboxHandler` (WS, session-scoped wie `process-messages`) + `ProcessInboxRequest/Response`, `QueuedMessageEntry` |
| Queue-Event `process-queue` | `PendingQueueChangedEvent` (shared, bei `appendPending`/`drainPending`) → `PendingQueueNotificationDispatcher` (brain) → `ProcessQueueNotification` mit `added`/`drainedIds`; Mapping einmalig in `QueuedMessageEntryMapper` |
| Mid-Turn-Pickup (P1) | `ThinkEngineContext.hasPending()` + `pickupPendingMidLoop(process)`-Hook in `StructuredActionEngine` (Default **aus**), aktiv in **Arthur und Eddie** (`params.midTurnPickup` als Recipe-Override, nur top-level). Der Loop-Kopf checkt am Boundary (`iter > 0`, nie mid tool-chain) und liefert `ActionLoopResult.pendingInput(...)` mit der In-Turn-Narration aus — die wird als ASSISTANT-Message persistiert (gleiche Begründung wie der max-iters-Yield), ohne Completion-Guard |
| Web | `ChatComposer`: `sendBlocked` (nur lokaler Send + Upload) vs. `sending` (auch `turnActive`) — der Turn sperrt nicht mehr das Abschicken; zwei feste Buttons (▶ senden, ⏸ Pause/Stop **jederzeit** feuerbar, auch per Esc — nie über den Busy-Zustand gesperrt wie Fußs ESC); `ChatView`: „queued"-Badge am Optimistic-Echo bei `turnActive`, weg bei `process-queue`-Drain |
| Fuß | `sendChatLocked` ohne Busy-Blip (Busy = Turn-Boundaries), Ack-Bound 30 s (`DEFAULT_CHAT_TIMEOUT`), Queue-Notiz bei Send hinter einem laufenden Turn; `QueuedSendState` + `ProcessQueueHandler` melden „✓ picked up" nur für eigene Nachrichten |
| Turn-Boundaries strukturell | `ProgressLevel`: `ENGINE_TURN_START/END` überleben `progress: off` — Spinner, One-Shot-Gate und Remote-Treiber tracken Turns darüber, und seit dem Persist-Ack sind sie das einzige „läuft noch"-Signal |

**Abweichungen vom Plan:**

1. **Phase 2 (Kontext beim Tippen binden) ist gegenstandslos geworden.** Mit dem Persist-Ack liegt zwischen Tippen und Send Millisekunden statt Minuten; die Fuß-Fußfallen (IDE-Selektion, Attachments, Audit) entfallen dadurch. Eine Restfenster-Verteidigung (30-s-Ack-Bound statt 10-min-Streaming-Timeout) ist eingebaut.
2. **Kompatibilitäts-Shim für Automation:** `POST /debug/chat` wartet weiterhin auf das Turn-Ende (One-Shot-Turn-Gate), weil QA-Tests und Remote-Treiber den turn-gebundenen Ack als Vertrag haben (`foot.chat()` kehrt zurück, wenn der Turn gelöst ist). `waitForTurn: false` schaltet ab und liefert das REPL-Verhalten. Der interaktive REPL-Pfad sendet immer sofort.
3. **PAUSED-Auto-Resume bleibt** (Receive-zeitlich flippt eine User-Nachricht `PAUSED → IDLE`): die Annahme aus der Diskussion, queued Messages sollten einen pausierten Prozess nicht reaktivieren, gilt nur für Queue-Messages aus *anderen* Quellen — expliziter User-Input ist ein Continue-Signal.

**Tests:**

- Unit: `ThinkProcessServiceQueueTest` (Events, Queue-Views), `PendingQueueNotificationDispatcherTest`, `QueuedMessageEntryMapperTest`, `StructuredActionEnginePendingPickupTest` (Yield am Boundary, `iter > 0`, Opt-in), `ProgressLevelTest` (Turn-Boundaries bei `progress: off`), `ChatInputServiceTest` (Fuß: Queue-Tracking nur hinter laufendem Turn).
- E2E (`@Tag("it")`, deterministisch via `ScriptedAiProvider`): `ActiveMessageQueueITTest` — echter Fuß↔Brain-WS-Pfad: Ack kommt während der Turn im Modell-Call parkt, Message liegt ungedraint in `engine_messages`, der Arthur-Turn yieldet am Loop-Rand (die erste Modell-Antwort ist Free-Text → Correction → zweite Iteration sieht die Queue), die gequeue'te Message wird gedraint und beantwortet, Fuß-Log zeigt „queued" und „picked up".
- Regressions: `SkillOneShotFootE2ETest` (One-Shot-Turn-Gate über die Turn-Pings) und `ArthurFordTest` (**echtes LLM**) — `foot.chat()`-Kompatibilität bestätigt.
- Kein eigener LLM-Test: die Queue-Mechanik ist provider-unabhängig (die E2E deckt den Mid-Turn-Yield mit einem scripted Multi-Iteration-Turn ab); was ein echtes Modell zusätzlich zeigt, ist Prompt-Verhalten und gehört ins Benchmark-Fach.

**Nachtrag 2026-10-04:** die geplanten Spec-Edits sind geschrieben — `websocket-protokoll.md` §6 (Katalog: persist-gebundener Ack, `process-inbox`/`process-queue`), `live-ws.md` §5.2a (Turn-Pings als einziges Busy-Signal), `think-engines.md` §3 (steer-Kontrakt + Bullet „Aktive Message-Queue"), `arthur-engine.md` §2.2/§2.4/§3.8/§3.9 (`hasPending()`, Aufnahme am Loop-Rand, Status-Tabelle), `web-ui.md` §6.7 (Composer-Zustände, zwei feste Buttons, Queue-Badge), `user-progress-channel.md` §9 (Turn-Boundaries strukturell bei `progress: off`).

**Offen:**

- Naming-Drift `EngineMessageDocument`/`PendingMessageDocument` bereinigen (§7) — bewusst nicht im selben Umbau.
- v2: Edit/Löschen gequeue'ter Messages, Intent-Unterscheidung am Wire (§3/§6), Queue-Sicht nach Reconnect über den `process-inbox`-Read (der Read steht, die Web-Anbindung an das Session-Resume fehlt noch).