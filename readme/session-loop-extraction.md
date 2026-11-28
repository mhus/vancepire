# Session-Loop-Extraktion — AbstractEngineSessionLoop

> Implementierung des Plans `planning/archive/session-loop-extraction.md`
> (F1–F7 dort). Build: `mvn install` grün; 459 Tests der betroffenen
> Engines + 7 neue Kern-Tests, alle bestehenden Loop-/Engine-Tests
> unverändert grün.

## Was gebaut wurde

Der Ford-adaptierte Kontroll-Loop der drei Session-Identitäten (Hactar,
Vogon, Marvin) ist jetzt **eine Template-Methoden-Basis**:
`vance-brain/.../thinkengine/AbstractEngineSessionLoop.java` (755 Z.).
Die drei Loops sind schlanke Adapter geworden (260/279/296 Z. statt
767/780/800) — 2347 → 1590 Zeilen, und die vierte Identität kostet
künftig ~200 statt ~800 Zeilen plus einen getesteten Kern.

**In der Basis (einmal, final bzw. static):** `turnFor` (Turn-Schale:
Status RUNNING, Guards, Inbox-Split, Engine-Chat-Bundle, Compaction,
Reply-Persistenz + Emission, Exit-Status im finally), `runToolLoop`
(Status-/Halt-Interrupts, die gemeinsamen Safety-Nets aus `thinkengine/loop` — seit 2026-10 statt Best-Free-Text-Recovery + maxIters-Backstop,
awaiting-Semantik `parentProcessId == null`), `streamOneIteration`
(Chunk-Batching, WS-Stream, LlmCallTracker, Timeouts), der komplette
Prompt-Assembly-Skelett, `renderForLlm` + Machine-Facts-Renderer,
Tool-Dispatch, param-Helfer und die Records `TurnOutcome`/
`ToolLoopResult`/`StreamResult`.

**Hooks der Adapter:** `engineName()` (Logs, Chat-Factory, Prompt-
Builder), `fallbackSystemPrompt()`/`defaultPromptPath()` (Persona +
Document-Cascade), `statusBlock(process)` — **die Authority-Projektion
der jeweiligen Engine** (Hactar: Phase-Zustand + Live-Console-Tail;
Vogon: Journal-Projection + offenes Gate; Marvin: Node-Dokumente +
offene Inbox-Fragen; unverändert aus den drei Loops übernommen),
`skipUserInput()` (nur Hactar: Run-Service-Wake-Wecks) und
`eventNoteWriter()` (Vogon `[run]`, Marvin `[tree]`, Hactar null —
seine Engine schreibt die Notes selbst).

**F2 wie geplant:** `splitInbox` ist eine parametrisierte Static auf der
Basis (Skip-Predikat + `EventNoteWriter`-Funktionalinterface); jeder
Adapter behält seine 3-arg-Static als Wrapper für die Tests — die drei
`*SessionLoopSplitInboxTest` sind **unverändert** grün. Ebenso erbt
`HactarSessionLoopRenderEventTest` den öffentlichen `renderForLlm`.

## Der neue Kern-Test

`AbstractEngineSessionLoopTest` (7 Tests) testet die Logik, die
zuvor dreifach ungetestet nur über die Engines lief: Exit-Status-
Mapping (Chat-Form parkt BLOCKED, gesteerter Worker geht IDLE),
Status-Interrupt (SUSPENDED — keine Antwort, Tag-Sink discarded,
kein Exit-Status-Write), Halt-Interrupt (forcePause) — mit einer
gescripteten Streaming-Chat-Model-Fassade (Trillian-Test-Muster).
Seit 2026-10 (gemeinsame Safety-Nets aus `thinkengine/loop`, siehe
`specification/public/ford-engine.md` §4a) statt Best-Free-Text-Recovery
und maxIters-Backstop: kein Runden-Cap (50-Runden-Turn läuft durch),
Idle-Stuck parkt auch die Worker-Form BLOCKED und schließt nie, LLM-Fehler
und leere Antwort enden immer mit fortsetzbarem Stop-Text, opt-in
`maxIterations`.

## Nebenwirkungen

- **PMD-Baseline**: die zwei `PreserveStackTrace`-Einträge (Vogon +
  Marvin SessionLoop) sind auf **einen** Eintrag für die Basis
  kollabiert — der Hash-Konflikt existierte in allen drei Kopien.
- **Log-Differenz-Drift beseitigt**: der Zufallsunterschied
  („Hactar.steer" vs „Vogon.turn"/„Marvin.turn") ist auf
  `{}.turn` via `engineName()`-Hook normalisiert; `preview` ist auf
  die 2-arg-Form vereinheitlicht.
- **Konstruktoren**: die Adapter haben explizite Konstruktionen
  (18 geteilte Deps per `super(...)` + die eigenen 2–4) — Lombok
  `@RequiredArgsConstructor` vererbt nicht; die expliziten Deps sind
  der F1-Preis und zugleich ehrlich.
- **Zaphod bleibt draußen** (Plan §1): sein Session-Mode ist ein
  anderes Kontrollmodell (Fold → Head-Fan-out → Synthese), die
  Extraktion zwingt ihm nichts über.

## Abweichung vom Plan

Eine: `turnFor` ist nicht `final` — die Engine-Session-Tests mocken die
konkreten Loops, und Mockito kann final deklarierte Basismethoden auf
Subclass-Mocks nicht abfangen. Der Template-Method-Vertrag steht im
Javadoc der Basis.
