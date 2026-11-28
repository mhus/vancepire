# Ford — Natural-Stop-Terminal (respond entfernt)

Status: **gebaut** (2026-08-05), grün. Betrifft nur **Ford** (implementiert `ThinkEngine` direkt,
eigener Loop — nicht `StructuredActionEngine`).

## 0. Problem

Ford erzwang ein Pflicht-Tool `respond(message, awaiting_user_input)` als Turn-Ende. Ein Modell, das
seine Aufgabe erledigte und die Antwort einfach als Klartext schrieb, galt als **Format-Fehler**:
Format-Correction-Sub-Loop → wenn der scheiterte, Worker-Close `INCOMPLETE` („⚠️ TASK FAILED"). Dazu
schnitt der harte `maxIterations = 8`-Cap jeden Turn ab, der mehr Schritte brauchte — ohne Möglichkeit
weiterzuarbeiten. Beides widerspricht Fords Wesen als **Reflex-Worker**.

## 1. Entscheidungen

1. **Natural-Stop ist das Terminal.** Solange das Modell Tool-Calls emittiert, führt der Loop sie aus
   und iteriert; die **erste** Assistant-Message **ohne** Tool-Call beendet den Turn und **ist** die
   Reply. Kein Pflicht-Terminal-Tool (Frankie- / Claude-Code-Modell).
2. **`respond` komplett raus.** Das Tool aus Fords Baseline, der Format-Correction-Sub-Loop,
   `RespondArgs`/`parseRespondArgs`, die Konstanten (`FORMAT_CORRECTION_SYSTEM`,
   `MAX_FORMAT_CORRECTION_ITERS`) und das Prompt-Mandat. `RespondTool` bleibt als Klasse (ungenutzt) —
   war ohnehin schon Ford-only (Arthurs Import war tot; Arthur/Eddie nutzen `*_action`).
3. **`awaiting` rollenbasiert.** Worker (Parent vorhanden) → `IDLE`; Primary (kein Parent) → `BLOCKED`.
   Ersetzt das explizite `respond.awaiting_user_input`-Flag verlustfrei für Fords Doppelrolle.
4. **`maxIterations` 8 → 100** als reines Runaway-Safety-Net. Die Deep-Work-Ford-Recipes (`analyze`,
   `code-read`, `web-research`, `python`, `creator`, `default`) bekommen denselben 100er-Backstop;
   `quick-lookup` bleibt bei 3 (harte Kürze ist Absicht).
5. **Mid-Loop-ESC.** Am Loop-Kopf Status-Flip (`SUSPENDED`/`PAUSED`/`CLOSED`) + Halt-Flag geprüft —
   wie Frankie und der `StructuredActionEngine`-Action-Loop. Neue `TurnOutcome`-Factories
   `terminal`/`recovered`/`interrupted`.
6. **Data-Relay-Validation-Korrektur** (`validation=on`) bleibt als Qualitäts-Guard: ist die Reply nach
   großem Tool-Result zu dünn, wird der Stop einmal korrigiert, bevor er akzeptiert wird.

## 2. ESC-Propagation (Arthur → Ford-Worker)

ESC ohne Prozessnamen (UI-Default) läuft über `SessionLifecycleService.pauseActiveInSession` und setzt
für **alle** aktiven Prozesse der Session sofort das Halt-Flag + queued `PAUSED`. Ein von Arthur
beauftragter Ford-Worker liegt in **derselben Session** → er wird mit-gestoppt. Fords Mid-Loop-Check
(Punkt 5) lässt ihn **prompt** an der nächsten Iteration aussteigen, statt seinen Tool-Loop bis zum
Turn-Ende zu grinden (vorher checkte nur der Drain-Loop das Halt-Flag, nicht der Tool-Loop).

## 3. Code

- `Ford.java` — `runToolLoop` (ESC-Head, Natural-Stop-Zweig, dispatch-all-and-loop), `runTurnFor`
  (Interrupt-Handling + `finally`), `TurnOutcome` mit Factories, respond-Maschinerie entfernt.
- `_vance/prompts/ford-prompt.md` — Natural-Stop statt respond-Mandat.
- `_vance/recipes/ford.yaml` + `analyze`/`code-read`/`web-research`/`python`/`creator`/`default` — Cap 100.

## 4. Abgrenzung

Arthur/Eddie sind **nicht** betroffen — sie nutzen `*_action` (StructuredActionEngine), siehe
structured-engine-output.md und
`planning/archive/action-loop-judge.md`.

## 5. Folge 2026-10 — Safety-Nets statt Runden-Cap

Der hier eingeführte Cap (100, später 40) ist entfallen: Er maß Volumen, nicht
Feststecken, und köpfte lange gesunde Aufgaben. Ford trägt jetzt die
Frankie-Netze (Idle-Stuck, leere Antwort, LLM-Fehler, Wallclock pro Turn),
`maxIterations` ist nur noch opt-in pro Recipe. Ausgang pro Rolle: Worker
`INCOMPLETE` mit Stop-Text, Chat fortsetzbar `BLOCKED`. Aktueller Stand:
[ford-engine.md §4/§4a](../../specification/public/ford-engine.md).
