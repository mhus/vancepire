# Hactar Agent-Identity (Session Mode, v2.1)

> Implementierung des Plans `planning/archive/hactar-agent-identity.md`
> (Entscheidungen F1–F4 dort und in `specification/public/hactar-engine.md` §8).
> Build: `mvn install` grün, Tests in `vance-brain`.

## Was gebaut wurde

Hactar hat eine **duale Identität** — die Phasenmaschine (LOADING →
[VALIDATING] → EXECUTING → DONE) blieb die Mechanik, der Agent wurde die
Identität (Wowbagger-Muster: Agent über Pool):

- **`HactarRunService`** (Mechanik): ein Background-Job pro Kick treibt die
  Phasenmaschine außerhalb der Engine-Lane. Jeder Phasenübergang persistiert
  den State; Terminal-Übergänge wecken den Agenten (Chat-History-Notiz +
  PendingMessage, Sender `hactar-run` — die Engine dedupliziert die gedrainte
  Kopie). Der **Kick ist bewusst eine History-Notiz ohne Pending**: Der
  Kicker weiß es schon, und ein Pending würde bei einem Worker-Spawn direkt
  nach dem Auto-Kick einen unnötigen Agenten-Turn feuern.
- **`HactarSessionLoop`** (Identität): Ford-adaptierter Chat-Loop (Streaming,
  Compaction, Guards, History-Strength-Filter; keine Skills). Der
  Run-Status steht im Prompt (Phase, Laufzeit, Progress-Ring-Tail, letztes
  Ergebnis/Fehler) — „wie läuft's?" ist ohne Tool-Call beantwortbar.
  **Lazy Identity**: kein Pending, kein Turn — ein Session-Process ohne
  Verkehr macht null LLM-Calls.
- **`HactarStateStore`**: der eine Owner des `deepThoughtState`-Codecs,
  geteilt zwischen Engine-Lane und Run-Runner.
- **`HactarProgressRing`**: die letzten 20 `vance.process.progress`-Notizen
  (in-Memory, 500-Zeichen-Cap pro Eintrag), gefüllt aus der existierenden
  `ExecutingPhase`-Progress-Bridge — also in **beiden** Modi (F3), ohne den
  Headless-Pfad durch den RunService zu leiten.

## Die Entscheidungen im Code

| # | Entscheidung | Umsetzung |
|---|---|---|
| F1 | Lebensdauer folgt der Spawn-Form | Spawn mit `scriptRef` = Worker-Form: Auto-Kick, Terminal → Reply + `closeProcess` (gemacht in der Engine-`runTurn`, weil nur sie den Engine-Context hat — der Runner schließt nie selbst). Spawn ohne `scriptRef` = Chat-Form (`chatIdentity` auf dem State): Re-arm statt close, der Process überlebt Run-Terminals. Session-/Process-Close cancelt laufende Runs hart (`engine.stop`), Suspend **nicht** (Script ist Server-Arbeit, nur die Gesprächs-Lane parkt). |
| F2 | Neustart setzt Stopp voraus | `hactar_start` verweigert bei laufendem Run; nach Terminal ist der Neustart frei, inkl. Scriptwechsel. `hactar_stop` unterbricht den Runner-Thread: zwischen den Phasen sauber, mitten im Script über den `CANCELLED`-Pfad des Executors (Watchdog-Cancel + `ctx.close(true)`). Ein trotz Stop abgeschlossener Lauf behält sein wahres DONE — nur der echte CANCELLED-Fall wird als Stop umbenannt. |
| F3 | Progress-Ring in beiden Modi | Ring-Record in der geteilten `ExecutingPhase`-Bridge. |
| F4 | Slart-Aufruf per normalem `process_spawn` | Kein `hactar_update`-Wrapper; der Prompt (`hactar-prompt.md`) regelt beide Flows — CREATE (`slart-script-author`, neue Scripts) und Update (bestehende Scripts): Anfrage → Slart → neues Script; der Agent ist nie Autor. |
| F5 | Script-Erstellung im Operator-Chat | Prompt-Fix (Option A): CREATE-Flow via `slart-script-author` (`mode=Create`, `planOnly: true`) — Slart persistiert in seinen versionierten `_slart`-Sandbox, DONE-Event trägt `recipePath` zurück, der Agent startet den Lauf. Stabile Script-Pfade (Option B) parken bei der Slart-Reoptimierung; State-Body (Option C) verworfen. Details: `planning/archive/hactar-agent-identity.md` §9. |

## Tools & Recipe & Diagnose

- `hactar_start` / `hactar_stop` — role-gated auf `hactar`
  (`requiresEngineRoles`), anderen Engines unsichtbar. Bewusst `start` statt
  `run`: das existierende `hactar_run`-Tool im General-Pool spawnt einen
  Process, ein Session-Agent sieht beide.
- `hactar-chat`-Recipe (`hactar-chat.yaml`, listed): `sessionMode: true`,
  `validateBeforeRun: true` (Operator-Chats sind der Deep-Validate-Katalogfall),
  `model: default:ford,default:analyze`, Prompt
  `_vance/prompts/hactar-prompt.md`.
- `//hactar state` (Einzeiler) und `//hactar` (Vollbild inkl. Progress-Tail)
  — read-only, `runsOnLane=false`, funktioniert auch im Headless-Mode.

## Live-Console + Kick-Reset (Live-Fund 5)

Mid-run zeigte der Status-Block nur „Hello, world! #1" — zwei Ursachen: (a) Der
persistierte `consoleTail` entsteht erst am Terminal, mid-run gab es keine
aktuelle Quelle; das sichtbare `#1` war **Stale-State vom vorherigen
(TypeError-)Lauf**, weil der Kick die per-Run-Felder nicht resettete. Fixes:

- **Kick-Reset**: `HactarRunService.start` nullt `executionResult`,
  `executionError(Class)`, `failureReason`, `consoleTail`,
  `executionDurationMs` — ein neuer Lauf startet mit sauberem State.
- **Live-Tap**: `ScriptRequest` hat einen optionalen
  `consoleLineConsumer` (14. Komponente, 13-arg-Kompat-Konstruktor für alle
  Bestands-Call-Sites); die `ConsoleCapture` emittiert jede abgeschlossene
  Zeile. `HactarConsoleLog` (Zeilen-Ring, 100 Zeilen, `startRun` beim Kick,
  `finishRun` an jedem Terminal-Pfad) sammelt sie. Status-Block und
  `//hactar` lesen den Ring während des Laufs, fallen danach auf den
  persistierten Tail zurück. Nicht zu verwechseln mit einem Flush-Problem:
  die Capture schrieb immer live — es gab nur keinen Lesepfad mid-run.

**Review-16-Nachziehen am selben Subsystem:**

- **Secret-Maskierung der Capture**: der Tail fließt in LLM-facing Flächen
  (Status-Block im Prompt, Terminal-Note, `hactar_status`, `//hactar`) —
  `GraaljsScriptExecutor` maskiert ihn jetzt mit den gezogenen
  `vance.secret`-Werten wie den String-Rückgabewert; der Live-Tap ist
  ebenfalls gewrappt. Ein `console.log(vance.secret(...))` landet als `***`
  im Prompt, nicht im Klartext (Regression:
  `ScriptExecutorTest.consoleOutput_isSecretMasked`).
- **Oversize-Write in der Capture**: ein Einzelschreib > Cap (64 KB) warf
  `ArrayIndexOutOfBounds` statt den eigenen Tail zu behalten —
  implementiert wie dokumentiert (`ConsoleCaptureTest`).
- **CLOSE-Eviction**: `HactarRunService.onProcessClosed` räumt bei jedem
  CLOSED-Prozess Handle + Progress-Ring + Console-Ring ab — die drei
  processId-Keyed Maps wuchsen sonst über die Lebensdauer eines Pods
  (Scheduler-Kurzläufer).
- **Pause-Härtung**: der Session-Loop cleart das Halt-Flag nicht mehr
  (die PAUSED-Lane-Task owned das Clearing), und die Engine wertet den
  `TurnOutcome.interrupted` aus — eine mid-turn angekommene Nachricht
  wird trotz Pause nicht in einen frischen LLM-Turn re-drained
  (`HactarEngineLifecycleTest.runTurn_sessionMode_interruptedTurn_…`).

## Warum der Agent Slart nicht autonom fixen konnte (Live-Fund 8)

Live-Fall „Primzahlen bis 10 Mio": Der Agent re-spawnte Slart siebenmal,
obwohl **jeder** Child ein Skript persistierte. Drei Schichten:

1. **Das DONE-Event loggt**: `SlartibartfastEngine` legt den persistierten
   Pfad als `recipePath` in den Event-Payload — aber
   `HactarSessionLoop.renderForLlm` renderte nur `type` + `humanSummary`,
   der Payload fiel weg. Der Child-Summary-Text aber behauptete
   „nur der Plan existiert" (LLM-Selbstbeschreibung ≠ Maschinen-Fakt).
   Der Parent sah nur die Lüge und spawnte neu. Fix: `machine facts:`-Block
   (Payload, Skalare + Listen) VOR dem `report:` im `<process-event>`;
   Regression `HactarSessionLoopRenderEventTest` (4).
2. **Unsichtbare Budgets**: Statement-Limit (1 Mio) stand in keinem
   Prompt/Tool-Schema — Agent UND Slart authored gegen die Wand; jedes
   Derivat starb an RESOURCE_EXHAUSTED (10 Mio Items > 1 Mio Statements,
   egal welcher Algorithmus). Fix: Budget-Cascade + Abschätz-Anweisung
   in `hactar_start`-Description und Prompt.
3. **Slart-Selbstbeschreibung** (Fix ausständig, Review): die
   Abschlussmeldung des Authoring-LLM sollte maschinell mit den
   Persistenz-Fakten angereichert werden.

## Pause frisst gequeueute Nachrichten (Live-Fund 7)

Live-Fall: Der letzte Check-Wakeup-Turn des Langläufers machte EINEN
92-sekündigen Model-Call (cortecs-Latenz, ein Request, kein Retry).
Währenddessen fragte der User zweimal (16:46:22, 16:47:23) und drückte
Pause (16:47:21). Der Hactar-Drain-Loop prüfte `isHaltRequested` erst
im Tool-Loop — er drainte also die zwei Nachrichten und STARTETe einen
Turn, der sofort parkte („no answer surfaced"). Die Nachrichten waren
im Chat-Log, wurden aber erst beim nächsten Stear nebenbeantwortet.

Der Pause-Vertrag (`SessionLifecycleService`: „the halt flag goes out
before the lane task is queued, so an engine whose runTurn drain-loop
is still gobbling pendings sees it and bails out") verlangt den Check
vor dem Drain — Arthur macht es vor. Fix: `HactarEngine.runTurnSession`
prüft `isHaltRequested` am Schleifenkopf und yieldet, ohne die Inbox
anzufassen; Regression `runTurn_sessionMode_haltRequested_yieldsWithoutDraining`.

Nebenbefund, KEIN Defekt: der Check-Wakeup feuerte einmal in den
bereits fertigen Lauf (Terminal-Turn hatte den 8 s vorher geplanten
Timer nicht gecancelt; der Agent meldete korrekt „nichts zu prüfen").
Timer-Hygiene ist Agenten-Verhalten — die Terminal-Note bleibt
bewusst frei von Wakeup-Anweisungen (Terminal-Output und Wakeup sind
getrennte Sorgen). **Gleichgeformter Defekt in `Ford.runTurn`
ausständig** (Halt-Check nur im Tool-Loop).

## Fehlender Discovery-Block + `hactar_status` (Live-Fund 6)

Der Agent bestritt, einen Timer zu haben — zu Recht, aus seiner Sicht:
`wakeup_in` wurde vom Budget demoted, und der Hactar-Loop renderte im
Gegensatz zu Arthur **weder** den cache-stabilen Deferred-Block noch den
Budget-Demoted-Block im Prompt (0 Vorkommen in den Request-Traces). Für
den Agenten war das Tool also nirgends sichtbar; `tool_list` hätte es
zwar gezeigt (available-Bucket), aber nur wenn er aktiv danach sucht.
Zusätzlich fehlte ein on-demand Status-Read: der Statusblock ist ein
passiver 5-Zeilen-Excerpt — „gib mir das volle Log" war nicht bedienbar.

- **Discovery-Parität**: `HactarSessionLoop.buildPromptMessages` hängt
  jetzt wie Arthur `discoveryBlockMarkdown()` an die Base und
  `demotedDiscoveryBlockMarkdown()` als dynamische Message an.
- **`wakeup_in`-Description** nennt jetzt das Konzept „timer for your
  own process" + Check-back-Muster — hilft `how_do_i`-Semantik UND dem
  Discovery-Block-Leser. (`tool_list` bleibt bewusst Name-only-Listing;
  Keyword-Suche wurde 2026-08 mit `find_tools` abschafft entfernt.)
- **`hactar_status` (neues Tool, role-geated wie Start/Stop)**: Phase,
  elapsedMs, Result/Error/Failure + Console — `consoleLines` (default
  20, max 100), live-first über den Ring, fallback auf den persistierten
  Tail. Der Prompt dokumentiert es neben hactar_start/stop.
- Der Hactar-Prompt lehrt das Timer-Muster: „report every 30 s" →
  `wakeup_in` pro Intervall statt den User zum Pingen auffordern.

## Self-Anchoring des Modells (Live-Fund 5a)

Beim ersten Langläufer-Test **funktionierte der Live-Tap perfekt** — die
Request-Traces zeigten pro Turn frische Zeilen (12 s: #1,#2 · 28 s: #1–#3 ·
40 s: #1–#4 · 57 s: #2–#6 · 66 s: #3–#7). Trotzdem antwortete der Agent
systematisch mit dem Stand des **vorvergangenen** Turns („12 s, #1,#2", dann
„26 s, #1,#2", „39 s, #1,#2 … klebt fest") — klassisches Context-Anchoring:
die eigenen älteren „Stand"-Antworten in der Historie wogen für das Modell
stärker als der frische Statusblock im System-Prompt. Der Server lieferte
alles richtig; das Modell log sich selbst an. Fixes:

- **Zeitstempel pro Zeile**: `HactarConsoleLog.renderTail` rendert jede
  Ring-Zeile mit Ankunftszeit (`HH:mm:ss`) — Statusblock und `//hactar`
  nutzen es. Wenn dort `15:44:32  [info] … #6` steht, kann das Modell
  „aktuell ist #1,#2" nicht mehr aufrechterhalten.
- **Prompt-Schärfung**: der Statusblock-Header sagt explizit „re-rendered
  every turn, quote THIS, not your earlier replies"; die Behaviour-Rule
  ergänzt: bei Konflikt gewinnt der Block, nie Elapsed/Console-Zeilen aus
  der Historie wiederholen.
- Unit-Test `HactarConsoleLogTest` (7) pinnt Kick-Clear, Cap, Finish-Keep
  und das Stempel-Format.

## Vance-Surface-Check + `vance.sleep` (Live-Fund 4)

Das Sleep-Script starb im EXECUTING: `TypeError: invokeMember (sleep) …
Unknown identifier` — `vance.sleep` existierte nicht, und **kein Gate vor
dem Lauf konnte das sehen**: Syntax-Check, Header, Tool-Allowlist prüfen
keine Member-Zugriffe; das LLM-Deep-Validate kennt die exakte
Host-Oberfläche nicht zuverlässig. Zwei Fixes:

- **Deterministischer Host-Surface-Check** im Minimal-Gate
  (`HactarServiceImpl.validate`): Regex-Scan aller `vance.*`-Zugriffe
  gegen die per Reflexion gesammelten `@HostAccess.Export`-Mitglieder
  der `VanceScriptApi` (kann nicht driften). Unbekannter Call → ERROR
  (Slart-Authoring UND Hactar-LOADING failen damit vor dem ersten
  Statement), unbekannter Bare-Read → WARN. Kommentare werden grob
  gestrippt.
- **`vance.sleep(ms)`** als echte Warte-Primitive (die Sandbox hat kein
  `setTimeout`, ein Busy-Wait verbrennt das Statement-Limit) —
  interruptibel, damit `hactar_stop`/Timeout mitten im Sleep als
  CANCELLED abbauen.

## Framework-Fix: Engine-Role-Gate auf dem Unrestricted-Pfad (Live-Fund 3)

Der Operator rief beim Script-Update `cross_process_create` auf — ein Tool,
das auf `trillian-user` role-gefährt ist und **kein `params`-Feld** hat
(Engine-Params wie `mode`/`existingScriptRef` kann es prinzipiell nicht
transportieren; der Agent steckte sie in den `steerContent`-Text, wo Slart
sie als reine Aufgabe las und EDIT ableitete). Warum war das Tool überhaupt
sichtbar? **`ContextToolsApi.classify` sprang bei unbeschränkten Engines
(leeres `allowedTools()`, Ford-Default — auch Hactar) auf einen
Marker-Frühpfad, dessen `visibleResolved`/`budgetUnrestricted`-Fallback die
Role-Prüfung übersprang** — jede unbeschränkte Engine sah alle
role-gefährteten Familien. Fix (Framework, betrifft alle Engines):
Materialisierung der Basis aus dem vollen Universum **vor** allen
Sonderwegen, role-gefiltert; Marker-Frühpfad und `budgetUnrestricted`
entfernt; `ContextToolsApiClassifyTest` um die §7b-Regression ergänzt.
Nebenbei: Der Operator-Prompt nennt jetzt `process_spawn` mit
`params.mode`/`params.existingScriptRef` explizit (das Tool, das
Engine-Params tragen kann).

## Console-Sichtbarkeit (Live-Fund 2, Session 2026-10)

Der Operator konnte die Script-Ausgabe (`console.log`) nicht sehen — der
Executor lief ohne explizite `out`/`err`-Streams, GraalJS schrieb auf den
JVM-stdout (Container-Log). Fix entlang der Schichten:

- **Executor**: `ConsoleCapture` (Tail-Buffer 64 KB, oldest-half-drop; `out`
  und `err` teilen einen Puffer → chronologisch). Zweiter Kanal:
  **`vance.log.*`** läuft ohne Tee nur auf SLF4J — der Executor setzt
  deshalb einen Default-Log-Tee (`[<stream>] <line>` in dieselbe Capture,
  Caller-Tees wie Cortex werden nicht angetastet). Tail reist auf
  `ScriptResult.consoleOutput` und `ScriptExecutionException.consoleOutput()`
  (mit `withConsoleOutput` für den eval-failure-Mapping-Punkt).
- **ExecutingPhase**: persistiert als `HactarState.consoleTail` (8-KB-Persist-Cap —
  der State reist über engineParams in jeden Prompt).
- **Sichtbar in**: Terminal-Note (letzte 10 Zeilen, 1,5 KB, als ```-Block),
  Status-Block (letzte 5 Zeilen), `//hactar info` (letzte 10 Zeilen) —
  Renderer geteilt über `ConsoleExcerpt`.
- Pre-Eval-Fehler (Header/Capability) passieren vor dem Context-Bau → kein
  Console-Output. Mid-run ist der Tail noch nicht da (Phase persistiert erst
  am Terminal) — live-Streaming wäre ein §6.5-artiger Folgebautrag.

## Robustheits-Details, die im Code begraben sind

- **Interrupt-Flag-Clear im Task-finally** des Runners: der
  CachedThreadPool verwendete Thread würde sonst das Flag in den nächsten
  Task desselben Threads tragen — ein alter Stop könnte einen fremden Run
  „canceln".
- **Orphan-Erkennung beim Resume**: Ein Brain-Restart mitten im Run hinterlässt
  einen State, der LOADING/VALIDATING/EXECUTING behauptet, aber keinen
  Live-Handle mehr hat. Das Resume markiert ihn FAILED („interrupted") statt
  Kontinuität zu simulieren — der no-recovery-Vertrag gilt auch hier; der
  Agent bietet einen frischen Kick an.
- **`scriptRef`-Override geht nur in den State, nie in die Engine-Params**:
  Die Spawn-Form (Worker vs. Chat) wird beim Start aus der Param-Präsenz
  abgeleitet und als `chatIdentity` persistiert — ein späterer Scriptwechsel
  per `hactar_start` darf die Form nicht umdeklarieren.
- **State-Kompatibilität**: `HactarState` erhielt `chatIdentity` (boolean,
  Legacy-Default false = Worker-Verhalten) und `runStartedAtMs` (`Long`,
  null-tolerant — Zaphod-Jackson-3-Lektion).

## Tests

- `HactarRunServiceTest` — Kick/Terminal-Wakeups (Kick nur History, Terminal
  Pending), Phase-Progression mit gemockten Phasen, Stop zwischen den Phasen
  und im Script (CANCELLED-Relabel), DONE-trotz-Stop, Re-Kick nach Terminal,
  Verweigerung bei laufendem Run, Orphan-Fail, Ring-Caps.
- `HactarSessionLoopSplitInboxTest` — Wakeup-Dedup des Chat-Logs
  (Wowbagger-Vertrag), Extras für ProcessEvents.
- `HactarEngineLifecycleTest` — Headless-Regression unverändert grün plus
  Session-Mode-Routing: Chat-Form wartet (kein Auto-Kick, kein Turn),
  Worker-Form kickt, Terminal-Handling der Worker-Form (Reply + close, kein
  Agenten-Turn), Resume-Orphan-Delegation, `sessionMode`-Param-Parsing.

## Nicht gebaut (bewusst)

- Keine Slart-Reoptimierung (F4-Scope: nur der Aufruf).
- Kein Heartbeat-Timer — steer ist der Meldungsweg, der Ring die Substanz.
- Kein Resume eines gecancelten Runs — jeder Kick ist ein neuer Lauf.
