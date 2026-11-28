# Action-Loop Judge — unlimited Extend, Mid-Loop-ESC, Wallclock-Net

Status: **gebaut** (2026-08-05), grün. Betrifft die Single-Action-Engines **Arthur** und **Eddie**
(geteilte Basis `StructuredActionEngine`). **Frankie** hat einen eigenen Loop und ist nicht betroffen.

Jeder Arthur-/Eddie-Turn ist ein **Action-Loop**: das LLM ruft Read-/Work-Tools und muss den Turn mit
**genau einer Terminal-Action** (`ANSWER`/`DELEGATE`/…) beenden. Der Loop läuft ein Per-Runde-Budget
(`maxIterations`, Recipe-Param, Default `arthur.yaml: 6`); wird es ohne Terminal-Action erschöpft
(`max-iters`), entscheidet der **Action-Loop-Judge** (LightLlm, Recipe `action-loop-judge`), ob der
Loop *gesund* ist (→ verlängern) oder *festgefahren/fertig* ist (→ eine Antwort synthetisieren).

## 0. Problem

Der Judge durfte den Loop nur **einmal** verlängern (`JUDGE_MAX_EXTENSIONS = 1`, absolute Decke 6+6).
Ein Modell, das über diese Decke hinaus produktiv arbeitete — typisch glm-5.2, das eine **konkrete
nächste Aktion ankündigt** („ich erstelle jetzt die planning-Datei"), sie aber noch nicht ausgeführt
hat — lief in die Decke, der Judge **synthetisierte das Versprechen als Antwort**, und der Turn ging
`BLOCKED`. Ergebnis: Arthur bleibt mitten in der Arbeit stehen mit einem „ich mache gleich X", ohne X
je zu tun (siehe Session-Log 2026-08-05, `sess_b563…`).

Zweite Lücke: der geteilte Action-Loop hatte **keinerlei** Interrupt-Prüfung. Ein laufender
Tool-Loop reagierte **nicht** auf ESC / `/pause` — er lief bis zur nächsten Turn-Grenze durch. Das
widersprach dem in think-engines.md §54 dokumentierten
`pause`-Kontrakt („Lane fährt den Turn bis zum nächsten sicheren Boundary zu Ende und stoppt dann").
Nur Frankies eigener Loop erfüllte diesen Kontrakt.

## 1. Entscheidungen

1. **Konsolidierung.** Die Judge-Orchestrierung war in `ArthurEngine` und `EddieEngine` **wortgleich
   dupliziert**. Sie lebt jetzt einmal in `StructuredActionEngine.runActionLoopWithJudge(...)`. Beide
   Engines rufen nur noch diese Methode. `actionLoopJudgeService` und `thinkProcessService` sind aus
   den Subklassen in die Basis hochgezogen.

2. **Per-Runde-Budget bleibt.** `maxIterations` (z.B. 6) ist weiterhin das Intervall, nach dem der
   Judge die Gesundheit prüft — **kein** harter Cap.

3. **Absolute Extension-Decke raus.** `JUDGE_MAX_EXTENSIONS` und die gesamte `extensionsLeft`-Verkabelung
   (Helper, Service, `JudgeRequest`, Prompt, Test) sind entfernt. Der Judge verlängert **ohne Ende**,
   solange er den Loop für gesund hält.

4. **Judge-Prompt balanciert.** `extend` bei **neuem Material** *oder* einer **konkret angekündigten
   nächsten Aktion**, die noch nicht ausgeführt wurde (Datei schreiben, an Worker delegieren, Tool
   ausführen) — der Judge soll das Versprechen **nicht** stellvertretend synthetisieren, sondern das
   Modell es tun lassen. Explizit im Prompt: diese Engines **delegieren** (Arthur → Ford), eine kurze
   Tool-Call-Liste ist deshalb **kein** Loop-Signal. `synthesize` nur bei echtem Loopen (gleiche Calls,
   kein neuer Plan) oder wenn genug Material da ist und das Modell nur noch kreist.

5. **Mid-Loop-ESC.** `runStructuredActionLoop` prüft am Kopf **jeder** Iteration (vor dem nächsten
   LLM-Call, wie Frankie):
   - **Status-Flip** `SUSPENDED`/`PAUSED`/`CLOSED` → Exit, Status bleibt wie gesetzt.
   - **Halt-Flag** (`isHaltRequested`, für ESC-Pfade die den Status *nicht* flippen) → `clearHalt`,
     und die Engine parkt `PAUSED` (nächste User-Nachricht resumed).

   Neues `ActionLoopResult.interrupted(forcePause, …)`. Arthur/Eddie erkennen es, surfacen **keine**
   Fake-Antwort, verwerfen gepufferte History-Tags und lassen den Interrupt-Status stehen (bzw. parken
   `PAUSED` beim Halt-Flag-Pfad). Damit ist der `pause`-Kontrakt aus think-engines.md §54 auch für
   Arthur/Eddie real — vorher galt er faktisch nur für Frankie.

6. **Wallclock-Net.** Da der Judge unbegrenzt verlängern darf, ist die **automatische** Runaway-Bremse
   für **headless** Turns (Scheduler/Cron/Trillian-Worker, wo niemand ESC drückt) eine Turn-Deadline:
   `TURN_WALLCLOCK_MINUTES = 30`, **einmal** am Turn-Start berechnet und über **alle** Extension-Runden
   geteilt (sonst würde jede 6-Iter-Runde eine frische Uhr starten und das Net nie greifen). Bei
   Überschreitung: Fallback mit Reason `max-wallclock` (bewusst **nicht** `max-iters`, damit der Judge
   nicht neu triggert). Analog Frankies `maxWallclockMinutes` (60), etwas straffer für die interaktiven
   Single-Action-Engines.

## 2. Bounds-Modell (statt Iterations-Cap)

| Bremse | Wann | Für wen |
|--------|------|---------|
| **Judge → synthesize** | Loop festgefahren oder fertig | immer (Health-Gate) |
| **ESC / `/pause`** | User greift ein | interaktiv |
| **Wallclock (30 min)** | fehlurteilender Judge, kein Mensch da | headless |

Kein Iterations-Zähler. Der Judge ist das primäre Gate; ESC und Wallclock sind die Runaway-Bremsen.

**Warum keine Frankie-`isIdleStuck`-Mechanik:** Frankie erkennt Loops über einen Sliding-Window von
Tool-Call-Batch-Hashes. Arthur **delegiert** (an Ford) und ruft selten selbst viele Tools — Tool-Batch-
Hashing passt nicht. Die Loop-Detection macht bei Arthur/Eddie der LLM-Judge.

## 3. Abgrenzung zum Completion Guard

Verwandt, aber verschieden (completion-guard.md):

- **Completion Guard** läuft am **Yield-Punkt** eines *fertig aussehenden* Turns (Reply → IDLE) und
  fragt „ist das wirklich fertig?" → injiziert ggf. einen Follow-up-Prompt.
- **Action-Loop-Judge** läuft bei `max-iters` eines *unfertigen* Turns (kein Terminal-Action erreicht)
  und entscheidet extend-vs-synthesize.

Reihenfolge im Turn: Judge (bringt den Turn zu einer Terminal-Action) → dann ggf. Completion Guard am
Yield.

## 4. Code

- `StructuredActionEngine`
  - `runActionLoopWithJudge(...)` — Loop + Judge-Zyklus (unlimited), berechnet die Turn-Deadline einmal.
  - `runStructuredActionLoop(..., deadlineMs)` — Interrupt-Check (Status + Halt) + Wallclock-Check am
    Loop-Kopf; `currentStatus(process)`-Helper.
  - `ActionLoopResult.interrupted(forcePause, …)` / `isInterrupted()` / `interruptForcesPause()`;
    Konstante `TURN_WALLCLOCK_MINUTES`.
- `ArthurEngine` / `EddieEngine` — Aufruf von `runActionLoopWithJudge`, Interrupt-Short-Circuit
  (kein Append, Tags verwerfen) + Interrupt-Behandlung im `finally` (Halt → `PAUSED`, sonst Status
  stehen lassen).
- `ActionLoopJudgeService` / `ActionLoopJudgeHelpers` — `extensionsLeft` entfernt, `JUDGE_MAX_EXTENSIONS`
  entfernt, `JUDGE_EXTENSION_ITERS = 6` bleibt.
- Recipe `vance-defaults/_vance/recipes/action-loop-judge.yaml` — balancierter Prompt, `extensionsLeft`
  raus.
