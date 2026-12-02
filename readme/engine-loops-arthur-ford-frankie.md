# Engine-Loops: Arthur vs. Ford vs. Frankie

Drei LLM-getriebene Think-Engines, drei unterschiedliche Loop-Charaktere. Alle teilen denselben **inneren Tool-Loop** (LLM-Call → Tool-Calls → LLM-Call → …), unterscheiden sich aber darin, **wie der Loop stoppt**, **wann der Process stirbt** und **wer den Re-Entry triggert**.

Quellen:
- `specification/public/arthur-engine.md`
- `specification/public/ford-engine.md`
- `specification/public/frankie-engine.md`

## Gegenüberstellung

| Aspekt | **Arthur** | **Ford** | **Frankie** |
|---|---|---|---|
| **Rolle** | Reactive Session-Chat-Hub | Reflex-Worker („kleiner Frankie“), eine Frage → eine Antwort; Worker- oder Chat-Modus aus der Rolle | Multi-Turn-Worker, terminate-driven (Pi-style) |
| **Loop-Charakter** | Endless (Session-Lifetime), event-driven | Ein abgeschlossener Bogen pro Turn | Endless-by-design pro `runTurn` |
| **Loop-Exit-Bedingung** | LLM ruft ein `*_action`-Tool | Natural-Stop (Antwort ohne Tool-Call) / `external` / `safety-net` | 4 Stop-Pfade: `natural` / `_terminate` / `external` / `safety-net` |
| **Status nach Exit** | `IDLE` oder `BLOCKED` (wartet auf User-Antwort) | Natural-Stop: `IDLE` (beide Modi); Safety-Net: Worker `CLOSED`+`INCOMPLETE`, Chat `BLOCKED` (fortsetzbar) | `IDLE` / `DONE` (Worker + Tool-Terminate) / `BLOCKED` (Safety-Net) |
| **Erreicht je `DONE`?** | nie | nie (Worker bleibt `IDLE`, der Parent stoppt ihn) | nur Tool-Terminate im Worker-Mode |
| **`maxIterations`-Cap** | Recipe-Param | **keins** per Default — nur opt-in pro Recipe (`quick-lookup` 3) | bewusst **keins** — endless-by-design |
| **Wallclock-Deadline** | nein | ja, pro Turn, `vance.engine-loop.max-wallclock-minutes`, Default 60 | ja, `vance.frankie.maxWallclockMinutes`, Default 60 |
| **Idle-Stuck-Detection** | ja, gleicher Read-Tool-Batch 5× (`StructuredActionEngine`, auch Eddie), Status-Polls ausgenommen | ja, Sliding-Hash-Window (Default 5), Status-Polls ausgenommen + gedrosselt | ja, Sliding-Hash-Window (Default 5) |
| **External-Interrupt-Check pro Iter** | explizit pro Iter | explizit: Status + Halt-Flag am Anfang jeder Iter, Halt-Flag auch am Drain-Kopf | explizit: Status-Read am Anfang jeder Iter |
| **Inbox-Typen** | `UserChatInput`, `ProcessEvent`, `ToolResult`, `ExternalCommand` | alle vier (Nicht-UCI turn-lokal als XML im Prompt) | `UserChatInput`, `ProcessEvent`, `ToolResult`, `ExternalCommand` |
| **Spawnt Sub-Worker?** | ja, via `process_spawn` (fire-and-forget, async via ProcessEvent) | einzeln, via `process_spawn` (engine-default-tool), keine Orchestrierung | ja, via `process_spawn` (engine-default-tool) |
| **Tool-Pool** | klein: Process-Control + Recipe-Catalog + Discovery, keine Files/Shell | recipe-abhängig: Memory, RAG, ggf. Files | recipe-abhängig: typisch File-/Exec-Tools (Coding) + Engine-Defaults |
| **Mode-Konzept** | kein Plan-Mode in v1 (Plan-Mode kommt für Arthur/Eddie) | keins | reduzierte TodoList-Variante (kein EXPLORING/PLANNING/EXECUTING) |
| **Strukturierter Output** | ja, `respond(message, awaitingUserInput)` als Pflicht-Tool | nein (freier Assistant-Text) | nein (freier Assistant-Text + optionales `_terminate`-Map-Key in Tool-Result) |

Unabhängig von der Engine kürzt `RepeatedToolCalls` jede einzelne Modell-Antwort: von einem identischen Call (Name + Argumente) bleiben höchstens fünf, weitere Kopien erreichen keine Engine. Die Antwort trägt dazu eine Systemnotiz, damit das Modell nicht annimmt, alle Kopien seien gelaufen. Das fängt ein Modell, das innerhalb einer Antwort hängt; Wiederholungen über Antworten hinweg sind Sache der Idle-Stuck-Netze.

## Innerer Loop im Detail

### Arthur (`runTurn`)

```
drainPending
  → buildLlmInput (Inbox → User-Role-Messages, ProcessEvents als <process-event>-XML)
  → LLM-Call mit Arthur-Tool-Pool
    → Tool-Calls ausführen (sequentiell)
    → wenn `respond(...)` allein im Batch: EXIT
    → wenn `respond(...)` mit Work-Tools: Work-Tools ausführen,
      `respond` mit Tool-Result-Error zurückweisen, Loop läuft weiter
    → sonst: nächster LLM-Call mit Tool-Results
  → Chat-Message persistieren (respond.message)
  → Status = respond.awaitingUserInput ? BLOCKED : READY
```

Stop ist **strukturell erzwungen**: das LLM muss `respond(message, awaiting_user_input)` aufrufen, sonst beendet sich der Turn nicht. Damit kann Arthur den Status sauber zwischen `READY` und `BLOCKED` trennen, ohne aus Freitext zu raten.

Quelle: `specification/public/arthur-engine.md:255-283`.

### Ford (`runTurn` → `runToolLoop`)

```
while (true) {                                   // runTurn: Drain-Schleife
    if (haltRequested) return;                   // Pause-Vertrag am Drain-Kopf
    inbox = drainPending(); if (inbox.isEmpty()) return;
    turn(inbox);                                 // UCI → History, Rest → XML im Prompt
    if (CLOSED/PAUSED/SUSPENDED || interrupted) return;
}

turn: for (iter = 0; ; iter++) {
    if (SUSPENDED/PAUSED/CLOSED) → interrupted (keine Antwort)
    if (haltRequested)           → interrupted, PAUSED
    if (maxIterations > 0 && iter >= maxIterations) → safety-stop   // opt-in
    if (now >= turnDeadline)     → safety-stop                     // Wallclock pro Turn
    reply = stream(...)          // Fehler → safety-stop (immer mit Stop-Text)
    if (!reply.hasToolCalls) {
        if (text.isBlank())      → safety-stop                     // leere Antwort
        (validation: Data-Relay-Gap → bis zu 2 Korrekturen)
        → Natural-Stop: text IS the reply
    }
    if (!pollingOnly && sameBatch N×) → safety-stop                // Idle-Stuck
    execute tools; pollingOnly → throttle
}

Natural-Stop:  Worker → IDLE            Chat → IDLE
Safety-Stop:   Worker → Reply „⚠️ TASK FAILED …“ + CLOSED/INCOMPLETE
               Chat   → Reply „⚠️ I stopped … continue“ + BLOCKED
```

Klassischer ReAct-Loop: think → act → observe → think → … → answer. Kein Runden-Limit per Default: die Netze messen Feststecken, nicht Volumen (gemeinsame Komponente `thinkengine/loop/ToolLoopSafetyNet`, auch von Wowbagger und `AbstractEngineSessionLoop` genutzt). `BLOCKED` heißt Hindernis, nicht „fertig" — eine Antwort lässt Ford `IDLE`. Der Worker schließt nach einem Safety-Stop, statt fortsetzbar zu parken — ein BLOCKED-Worker würde von Arthur als fragend behandelt (Auto-Forward), von synchronen Treibern als Ergebnis gelesen und vom Delegation-Watchdog abgeräumt.

Quelle: `specification/public/ford-engine.md` §4/§4a.

### Frankie (`runTurn`)

```java
long deadlineMs = process.startedAt + maxWallclockMillis;
boolean isWorker = process.getParentProcessId() != null;

while (true) {
    // §4.3 External Interrupt
    if (currentStatus == SUSPENDED || CLOSED) return;
    // §4.4 Wallclock Safety-Net
    if (now > deadlineMs) { status=BLOCKED; return; }

    AiMessage reply = streamOneIteration(...);

    // §4.1 Natural Stop (+ §4.5 Empty-Response-Sub-Branch)
    if (!reply.hasToolExecutionRequests()) {
        if (text.isBlank()) { persist(MODEL_COLLAPSE); status=BLOCKED; }
        else                { persist(text); status=IDLE; }
        return;
    }

    // §4.4 Idle-Stuck Safety-Net
    if (isIdleStuck(hashOf(reply.toolCalls))) { status=BLOCKED; return; }

    boolean terminate = executeToolBatch(reply.toolCalls);

    // §4.2 Tool-Driven Terminate
    if (terminate) {
        if (isWorker) closeProcess(DONE);
        else          status=IDLE;
        return;
    }
    // sonst: nächste Iter mit Tool-Results
}
```

Vier hartcodierte Stop-Pfade, **kein** Recipe-Feld zur Stop-Konfiguration. Endless-by-design durch Wallclock + Idle-Stuck abgesichert.

Quelle: `specification/public/frankie-engine.md:142-211`.

## LLM-Call ist immer atomar (alle drei)

Bei allen drei Engines wartet jeder einzelne LLM-Call **vollständig** auf seinen Stream — inklusive Reasoning/Thinking-Phasen. Konsequenzen:

- **Kein Mid-Stream-Abort.** Status-Reads, Wallclock-Checks und externe Interrupts greifen **zwischen** Iterationen, nicht mitten im Stream. Ein Stop-Button hält den laufenden LLM-Call nicht an — der wird zu Ende gebracht, *dann* exit-t der Loop graceful.
- **Reasoning-Tokens bleiben im Provider-Context.** Thinking-Blöcke werden im nächsten Turn mit der Message-History wieder mitgeschickt — das Modell „vergisst" seinen Gedankengang nicht.
- **Tool-Calls kommen atomar.** Der LLM committet sich für ein Tool-Batch erst am Stream-Ende. Keine halben Tool-Calls möglich.

Trade-off: ein einzelner Turn kann theoretisch lange dauern (großes Modell mit viel Thinking). Abgesichert durch:
- `ResilientStreamingChatModel`-Idle-Timeout (Provider-Stream stockt)
- Ford/Frankie: zusätzliche Wallclock-Deadline pro Turn (60 min Default)
- Arthur: Operator-Lane-Kill als Notausstieg

## Äußerer „Loop" — Event-Driven Re-Entry

Alle drei Engines hängen am selben Drain-Pending-/Lane-Mechanismus des Engine-Frameworks (siehe CLAUDE.md „Pending-Queue + ProcessEvent"). Wenn ein Process nach IDLE/READY/BLOCKED am Leben bleibt, weckt eine neue Inbox-Message (User-Input, Sibling-`ProcessEvent`, Tool-Result, External-Command) den nächsten Lane-Turn.

| Engine | Wer triggert Re-Entry typischerweise? | Wie oft? |
|---|---|---|
| **Arthur** | User-Chat **+** Worker-Events (jeder DONE/BLOCKED/FAILED eines Sub-Workers landet als `<process-event>` in Arthurs Inbox) | sehr häufig — Hub-Charakter |
| **Ford** | Parent-Steer (Worker, bis der Parent ihn stoppt) bzw. User-Chat (Chat-Modus); Rückmeldungen eigener Sub-Worker | je Auftrag |
| **Frankie** | User-Steer (Session-Primary) oder Parent-Steer (Worker) — selten Sibling-Events | selten — wartet auf expliziten Input |

Das ist **nicht** Engine-spezifisch, sondern Framework-Mechanik. Was Engine-spezifisch ist: welche Inbox-Typen die Engine versteht und wie sie darauf reagiert.

## Wann nehme ich welche Engine?

- **Arthur** — wenn der User chatten soll und potentiell andere Worker spawnt. Dauerhafter Hub-Chat, Process-Control statt direkte Arbeit, strukturierter `respond`-Output für saubere Status-Trennung. Niemals DONE.
- **Ford** — wenn eine Aufgabe in einem Bogen erledigt werden soll, auch eine lange. Klassischer Worker für Arthur/Marvin/Vogon/Zaphod/Benjy, oder Top-Level-Chat ohne Workflow. Gleiche Safety-Nets wie Frankie, aber ohne `_terminate` und TodoList.
- **Frankie** — wenn ein Worker über mehrere zusammenhängende Arbeitsphasen am Ball bleiben soll (Coding-Session, Repair-Run, GitHub-Ticket-Handling). Endless-by-design mit hartcodierten Safety-Nets, optionalem Post-Completion-Hook (z.B. Code-Review nach Coding-Worker).

## Bezug

- `specification/public/think-engines.md` — Engine-Framework-Vertrag, Lifecycle
- `specification/public/arthur-engine.md` — Arthur im Detail, RELAY-Resolution, Spawn-Mechanik
- `specification/public/ford-engine.md` — Ford als Walking Skeleton und Worker
- `specification/public/frankie-engine.md` — Frankie-Loop, Stop-Pfade, Plan-Tracking, Post-Completion-Hook
- `specification/public/marvin-engine.md`, `vogon-engine.md`, `frankie-engine.md` — weitere Engine-Charaktere zum Vergleich
