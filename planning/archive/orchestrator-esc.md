# Orchestrator-ESC — Mid-Loop-Interrupt für Marvin / Vogon / Zaphod

Status: **gebaut** (2026-08-05), grün. Betrifft die drei worker-treibenden Engines Marvin, Vogon,
Zaphod (implementieren `ThinkEngine` direkt).

## 0. Problem

Diese drei sind **Orchestratoren**: sie haben keinen LLM-Tool-Loop (also **kein** `maxIterations`, keinen
Judge — die Fixes dafür betreffen sie nicht), sondern treiben Worker **synchron** über
`laneScheduler.submit(child, () -> steer(child, msg)).get()` in beschränkten Loops (Vogon:
Phase-/Scorer-/Schema-Loops; Marvin: Node-Phase-State-Machine; Zaphod: Head-Runden).

Bei ESC/`/pause` halt-flaggt + pausiert `pauseActiveInSession` **alle** Session-Prozesse — Orchestrator
und Worker. Der Worker bailt jetzt prompt (Frankie/Ford/Arthur/Eddie-Fixes). **Aber** der Orchestrator-Loop
prüfte seinen **eigenen** Status/Halt zwischen den Drives **nicht** (verifiziert: 0 Checks) → er trieb die
nächste Runde; der gequeuete `PAUSED`-Task kann (Lane-Serialisierung) erst nach dem Turn laufen. Ergebnis:
verschwendete Re-Drive-Versuche + verzögerte Orchestrator-Pause (bounded, aber unsauber).

## 1. Lösung

Geteilter Helfer `de.mhus.vance.brain.thinkengine.OrchestratorInterrupt` + `OrchestratorInterruptedException`:

- `OrchestratorInterrupt.check(svc, processId)` prüft Halt-Flag (Priorität) und Live-Status
  (`SUSPENDED`/`PAUSED`/`CLOSED`) und wirft bei Treffer die Exception mit `Kind` (`HALT` vs `STATUS`).
- **Check-Punkte pro Engine:** am **Turn-Kopf** (vor der Arbeit) und im **synchronen Drive-Primitiv**
  (`driveWorkerTurn` / `driveSubProcessOnce` / `driveHeadTurn`) — dem gemeinsamen Choke-Point, den jeder
  Loop pro Runde durchläuft. Damit bailt jede Re-Drive-Runde sofort.
- **Turn-Boundary-Handler** (im jeweiligen `runTurn`/`runTurnInner`): `HALT` → `clearHalt` + `PAUSED`;
  `STATUS` → Status stehen lassen. **Kein** `STALE`/`INCOMPLETE`-Close — die Orchestratoren persistieren
  ihren Fortschritt (Strategy-State / Task-Tree), auf Resume läuft der Turn weiter.

## 2. Die Rethrow-Guard-Subtilität

Die Engines wrappen synchrone Drives in **breite `catch (RuntimeException)`**-Blöcke, die „worker turn
failed" bedeuten (Phase/Node/Head → failed). Da `OrchestratorInterruptedException extends RuntimeException`,
würde ein solcher Block den Interrupt als **Failure** fehldeuten. Deshalb trägt **jeder Catch auf dem
Drive-Pfad** einen vorangestellten `catch (OrchestratorInterruptedException ie) { throw ie; }`, sodass der
Interrupt zum Turn-Boundary-Handler durchreicht statt eine Phase zu „failen".

Guarded (verifiziert per Drive-Site → umschließender Catch):
- **Vogon:** Drive-Catches 709 (Phase), 784 (Scorer), 1256 (Schema), 1540 (Decider) + 446 (runTurnInner);
  Handler in `runTurn`.
- **Marvin:** 1371 (CALL_RECIPE-Drive), 707 (Node-Phase-Loop); Handler direkt am `runTurnInner`-Catch (385,
  ersetzt den `STALE`-Close-Pfad für den Interrupt).
- **Zaphod:** 560 (Head-Drive); Handler am `runTurn`-Catch (379, ersetzt `STALE`-Close + `stopAllHeads`).

## 3. Abgrenzung

max-iters/Judge/Wallclock (Arthur/Eddie: `planning/archive/action-loop-judge.md`) und Natural-Stop (Ford:
`planning/archive/ford-natural-stop.md`) betreffen die **Chat-Engines** mit LLM-Tool-Loop. Die Orchestratoren haben
davon nichts — nur diesen ESC-Check. Die von ihnen gespawnten Worker stoppen über ihre eigenen Fixes.

## 4. Code

- `thinkengine/OrchestratorInterrupt.java` + `OrchestratorInterruptedException.java` (neu).
- `vogon/VogonEngine.java`, `marvin/MarvinEngine.java`, `zaphod/ZaphodEngine.java` — Checks + Rethrow-Guards
  + Turn-Boundary-Handler.
