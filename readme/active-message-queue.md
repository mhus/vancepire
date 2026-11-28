# Aktive Message-Queue — Senden während der Engine arbeitet

> Gebaut 2026-10-04. Design, Begründungen, verworfene Wege:
> `planning/archive/active-message-queue.md`. Die ergänzten Specs (steer-Kontrakt,
> Ack-/Event-Vertrag, Composer-Zustände) sind dort im Statusblock benannt.

Während ein Engine-Turn läuft, kann der User weiter tippen. Die Nachricht
geht **sofort** in die persistente Queue des Prozesses (`engine_messages`),
der Ack ist **persist-gebunden** — er bestätigt „ist gespeichert", nicht
„ist fertig bearbeitet". Der Engine nimmt die Message am nächsten
Loop-Rand auf; bis dahin zeigt die Oberfläche sie als *queued*.

Das ist der Unterschied zum früheren Verhalten, wo der `process-steer`-Ack
turn-gebunden war: Composer und CLI sperrten für den ganzen Turn (bis 30
min), eine zweite Nachricht konnte erst raus, wenn die erste beantwortet
war.

## Verlauf einer Message

1. **Senden** (Web-Composer / Fuß-REPL) — `process-steer` quittiert nach
   dem Queue-Write mit `messageId` + `queueDepth`.
2. **queued** — der Client zeigt die Message als „In der Warteschlange";
   Fuß notiert „⋯ queued", wenn ein Turn läuft.
3. **übernommen** — der Engine-Loop drained die Queue an einer
   Loop-Boundary; das `process-queue`-Event (`drainedIds`) flippt die
   Anzeige (Fuß: „✓ picked up", nur für eigene Nachrichten).
4. **beantwortet** — normaler Chat-Verlauf.

Die Queue selbst ist die eine bestehende Inbox pro Prozess
(`ThinkProcessService.appendPending`/`drainPending`, ack-on-persist,
dedup über `messageId`, restart-sicher) — es gibt keine zweite
Client-Queue. Wer sich verbindet, baut die Sicht über den WS-Read
`process-inbox` wieder auf.

## Aufnahme am Loop-Rand (Engine-Seite)

`ThinkEngineContext.hasPending()` meldet „es liegt etwas in der Queue";
der Action-Loop von **Arthur** und **Eddie** prüft das am Iterationskopf
(nach abgeschlossenem Tool-Result, nie mitten in einer Tool-Chain) und
beendet die laufende Runde dann ohne Terminal-Action. Der Turn gibt seine
In-Turn-Narration als ASSISTANT-Message aus (die Chat-History ist das
einzige Quer-Gedächtnis über Turns), und die frisch gedrainte Message wird
im nächsten Turn als Current-Turn-Input verarbeitet.

Opt-in pro Engine (`pickupPendingMidLoop`, Default **aus**) —
deterministische Runner (Hactar-Skript, Wowbagger-Chunks, Vogon-Gates)
behalten turn-atomare Verarbeitung. Worker/Sub-Prozesse ebenfalls: deren
Turn wird vom Parent abgewartet (`process_steer` blockt darauf). Über das
Recipe lässt sich die Aufnahme mit `params.midTurnPickup: false`
abschalten.

Semantik: eine Message ist per Default **Steer** („mach weiter, aber mit
X") — die Unterscheidung zu „nächste Anfrage" trifft das Modell anhand
einer Prompt-Regel, nicht der Client.

## Vorrang und Sonderfälle

- **ESC / `/pause` / `/stop` schlagen die Queue** jederzeit — ein
  Queue-Eintrag ist eine Steuerung, kein Interrupt.
- Eine User-Nachricht reaktiviert einen `PAUSED`-Prozess (Auto-Resume mit
  Resume-Kontext) — expliziter User-Input ist ein Continue-Signal.
- Ein Turn, der nach dem Ack stirbt, wird als `notify`-ERROR gemeldet; die
  gequeue'te Message ist sicher.

## Clients

- **Web:** der Turn sperrt das Abschicken nicht mehr
  (`sendBlocked` = nur eigener Send/Upload); die optimistic-User-Bubble
  bekommt ein Queue-Badge, das beim Drain verschwindet. Der Composer zeigt
  zwei feste Buttons: ▶ senden und ⏸ Pause/Stop — der Stop ist **jederzeit**
  feuerbar (auch per Esc, wie Fußs ESC) und nie über den Busy-Zustand
  gesperrt; die Engine entscheidet, was unterbrechbar ist
- **Fuß:** REPL sendet sofort; „⋯ queued (N waiting)" bei Send hinter
  einem laufenden Turn, „✓ picked up" beim Drain (`QueuedSendState`
  unterscheidet eigene von fremden Messages). Busy-Spinner und
  One-Shot-Turn-Gate hängen an den Turn-Boundaries
  (`engine_turn_start`/`engine_turn_end`), die `progress: off` überleben —
  seit dem Persist-Ack sind sie das einzige „läuft noch"-Signal.
- **Automation:** `POST /debug/chat` wartet weiterhin auf das Turn-Ende
  (Kompatibilitätsvertrag der QA-Treiber), `waitForTurn: false` liefert das
  REPL-Verhalten.

## Tests

- Unit: Queue-Events/Views (`ThinkProcessServiceQueueTest`),
  `process-queue`-Fanout (`PendingQueueNotificationDispatcherTest`),
  Entry-Mapping (`QueuedMessageEntryMapperTest`), Loop-Yield
  (`StructuredActionEnginePendingPickupTest`), Turn-Boundaries bei
  `progress: off` (`ProgressLevelTest`), Fuß-Queue-Tracking
  (`ChatInputServiceTest`).
- E2E (`qa/ai-test`, IT-Lane, deterministisch):
  `ActiveMessageQueueITTest` fährt den kompletten Weg über den echten
  Fuß↔Brain-WS: Ack während der Turn im Modell-Call parkt → Queue in
  `engine_messages` → Yield am Loop-Rand → Drain → Antwort; Fuß-Log zeigt
  „queued" und „picked up".
- Regressions: `SkillOneShotFootE2ETest` (One-Shot-Gate),
  `ArthurFordTest` mit echtem LLM (blocking `foot.chat()`-Vertrag).