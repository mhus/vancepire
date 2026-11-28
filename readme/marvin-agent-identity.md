# Marvin Agent-Identity (Session Mode, v2.1)

> Implementierung des Plans `planning/archive/marvin-agent-identity.md`
> (Entscheidungen F1–F8 dort und in `specification/public/marvin-engine.md` §20).
> Build: `mvn install` grün, Tests in `vance-brain`.

## Was gebaut wurde

Marvin hat eine **duale Identität** — die Knoten-Maschine blieb die
Mechanik (fünf Phasen, DFS, Mongo-persistierte Nodes, Turn-decoupled),
ein Ford-adaptierter Chat-Agent wurde die Identität. Der entscheidende
Unterschied zu Vogon: **kein Runner und kein RunService** — der Tree
war schon der Zustand. Gebaut wurde nur die Identität, die Turn-Gabel
und die Projektion des Trees in die Prozess-Ansichten.

- **Live-Fund behoben**: `emitFinalReplyIfTreeTerminal` springt bei
  parentless Prozessen früh zurück — das Ergebnis eines headless
  Marvin ohne Parent erreichte nie einen Chat, danach schloss
  `finalizeIdle` mit DONE. Die Chat-Form erzählt jetzt das Terminal:
  Weck-Event mit dem vollen `summarizeForParent`-Ergebnis, Idempotenz
  über den `claimFinalReplyEmission`-Latch (den der Headless-Pfad
  nutzt), Re-Arm für den nächsten Run über die neue
  `ThinkProcessService.resetFinalReplyEmission`.
- **`MarvinSessionLoop`** (Identität): schlanke Kopie des
  VogonSessionLoop-Musters (Streaming, Compaction, Guards,
  History-Strength-Filter, Interrupt ohne Re-Drain, Discovery-Blöcke).
  Status-Block pro Turn aus den Node-Dokumenten (Run-Zustand, Root-Goal,
  Node-Statistik, aktueller Knoten + Phase, offene Inbox-Fragen,
  letztes Result) — „wie läuft's?" ohne Tool-Call. **Lazy Identity**:
  kein Pending, kein Turn. Bewusst **keine Extraktion** (F2): die vierte
  Kopie des Musters; die Extraktion ist ein eigener Folgeschritt, sobald
  eine vierte Engine dasselbe braucht.
- **`MarvinEngine`-Gabel**: `sessionMode` schaltet start/steer/runTurn
  auf die zweite Codebahn; der Walk ist geteilt (`walkTreeStep`), headless
  bleibt byte-identisch (Regression: `MarvinEnginePhaseMessageTest`
  unverändert grün). Spawn-Form persistiert als
  `engineParams.chatIdentity`.
- **`[tree]`-Notizen (F3)**: Baum-Events sind nur der Wecktrigger — der
  Loop schreibt die dauerhafte Kopie als `[tree]`-Notiz; das Terminal
  überlebt einen LLM-Fehler und bleibt via `process_history_text`
  forensisch.

## Die Entscheidungen im Code

| # | Entscheidung | Umsetzung |
|---|---|---|
| F1 | Spawn-Form = Parent, nicht Goal | `startSessionMode` schreibt `chatIdentity = (parentProcessId == null)` auf die engineParams und verhält sich danach: Chat-Form parkt ohne Goal IDLE (kein Gruß-Turn, der Tree kommt via `marvin_start`), auto-kickt mit Goal (die vor-pastete erste Nachricht erreicht die Identität statt zu versinken); Worker-Form failt ohne Goal wie headless und endet am Terminal mit `closeProcess(DONE)` + REPLY. |
| F2 | 4. Session-Loop-Kopie | siehe oben; `resetFinalReplyEmission` + `deleteTree` als Run-Grenzen: ein Root pro Prozess, jede Node-Query eindeutig, Terminal-Ergebnis lebt als Notizen + Narration weiter. *(Nachtrag: die Extraktion ist inzwischen gebaut — `AbstractEngineSessionLoop`, siehe `readme/session-loop-extraction.md`.)* |
| F3 | UCI-Batch → Identität, Tree-Schicht überspringt | `runSessionTurn` trennt den Drain: Chat-Input an `sessionLoop.turnFor` (Tools greifen vor — Stop, neues Goal), Tree-Events an `consumePending`; danach `scheduleTurn`, wenn der Tree lebt. `narrateTerminal`/`relayOpenQuestion` wecken per synthetischem ProcessEvent (BLOCKED/DONE) — Notes + Prompt-Extra, kein Fake-User-Post. |
| F4 | Terminal: Re-Arm + Narration | Chat-Form: kein Close, Weck mit vollem Result, Latch pro Run; Worker-Form: headless-Kontrakt unverändert (Test `terminal_workerFormKeepsTheHeadlessContract`). BLOCKED-Relay: einmal pro Inbox-Frage (Node-Flag `chatRelayEmitted` in `MarvinNodeDocument`), Re-Assert über den Status-Block in jedem Folge-Turn. |
| F5 | Identität behält die restriktive Tool-Liste | `allowedTools()` ist prozess-unabhängig; die Phase-Worker sehen die 8-Tool-Liste weiter, die Identität sieht das Toolpack plus die rollen-gegateden `marvin_*`. |
| F6 | Relay-only bei Inbox-Fragen | `relayOpenQuestion` weckt einmal, die Identität sagt dem Nutzer was gefragt wird; beantwortet wird via Inbox-Formular. Kein Chat-Antwort-Parser (v1 bewusst offen — Missverständnis-Gefahr bei mehrdeutigen Antworten). |
| F7 | `marvin.yaml` + `sessionMode: true` | ein Recipe für beide Formen (kein separates Chat-Recipe wie bei Vogon — Marvins Spawn-Form entscheidet der Parent, nicht der Plan). `promptDocument: _vance/prompts/marvin-prompt.md`. |
| F8 | TodoList = Tree-Projektion | `updateTreeTodos` im runTurn-finally: Item-ID = Node-ID, Frontier zuerst, Cap 12, FAILED → COMPLETED (Zaphod-Konvention), `setTodos` + `emitTodosUpdated`, modus-unabhängig — der Run-View zeigt headless dieselbe Frontier. |

## Tools & Diagnose

- `marvin_start` (Goal Pflicht, Folge-Lauf-Regel im Tool-Text: der Tree
  liest NUR das Goal; Overrides `availableRecipes`/`maxTreeNodes`/
  `maxTreeDepth` werden persistiert, Marvin-Control-Keys nie
  überschrieben), `marvin_stop` (FAILED/SKIPPED mit Reason, gespawnte
  CALL_RECIPE-Kinder gestoppt, offene Fragen UNDECIDABLE aufgelöst,
  Partial bleibt Partial, Prozess bleibt offen), `marvin_status` —
  alle role-gated auf `roles() = ["marvin"]`.
- `//marvin [state|info]` — read-only, `runsOnLane=false`, funktioniert
  headless (keine Identität) und bei hängendem Agent-Turn.

## Abweichungen vom Plan

Keine in den F1–F8-Entscheidungen. Zwei Umsetzungsdetails sind enger
als geplant: (1) Der Orphaned-Run-Check entfällt — der Tree ist
Mongo-persistent, es gibt keinen in-Memory-Zustand wie bei Hactar.
(2) Die Stop-Lane-Semantik ist dokumentiert statt gelöst: Node-Phasen
und Identitäts-Turns serialisieren auf derselben Engine-Lane, „Stop"
greift zwischen den Phasen — ein Inline-CALL_RECIPE läuft aus.
