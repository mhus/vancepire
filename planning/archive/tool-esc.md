# Server-Tool-ESC — Interrupt innerhalb langlaufender Tools

Status: **gebaut** (2026-08-05), grün. Ergänzt die Engine-/Orchestrator-ESC-Fixes
(action-loop-judge, ford-natural-stop,
[orchestrator-esc](orchestrator-esc.md)) um die **Tool-Ebene**.

## 0. Problem

Die Engine-Loops prüfen das Halt-Flag nur **zwischen** Tool-Calls (`invokeOne` ist synchron-blockierend).
Ein Tool, das intern über mehrere Stufen sekundenlang blockiert, läuft bei ESC/`/pause` bis zum Ende
durch — die Engine bailt erst am nächsten Loop-Kopf danach. Zarniwoop/Fenchurch/Damogran prüften das
Per-Prozess-Halt-Flag **gar nicht** (nur `ProjectEnginesStopRequested` = Projekt-Suspend). Asymmetrie:
`client_*`-Tools werden bei ESC schon mid-flight gecancelt (`cancelAllForSession`), Server-Tools nicht.

## 1. Reusable Kern

`de.mhus.vance.brain.tools.ToolInterruptChecker` + `ToolInterruptedException` (`extends ToolException`).
Ein langlaufendes Server-Tool ruft an seinen internen Stufengrenzen mit der `ToolInvocationContext`-
`processId`:
- `throwIfHalted(pid)` — wirft (→ Tool-Error, Engine bailt am Loop-Kopf), oder
- `isHalted(pid)` — bool, für Tools, die lieber ein sauberes „cancelled"-Result zurückgeben.

Geprüft wird **nur das Halt-Flag** (das `pauseActiveInSession` sofort setzt); der `PAUSED`-Status-Flip
liegt hinter der busy Lane und kann mid-tool eh nicht landen.

## 2. Angewandt

- **Zarniwoop** (`research_investigate` / `research_rich` / `research_search`): `throwIfHalted` an den
  drei Pipeline-Stufengrenzen in `investigate` (vor plan / execute / **evaluate** — spart den zweiten
  LLM-Call) + Top-Check in `ZarniwoopService.search` (deckt direkte Suchen + jede parallele
  investigate-Suche).
- **Damogran** (`compose_run` / `compose_block_run`): `isHalted` am Kopf jeder Task-Iteration in beiden
  Runnern (`WorkspaceComposeRunner`, abstrakter `RemoteExecComposeRunner`), neben dem bestehenden
  `run.isCancelRequested()` — **sauberes „cancelled"-Result, kein throw**, damit Provisioning normal
  abräumt. Deckt sync-`run` und async-Background-`runAsync`.
- **Fenchurch** (`image_generate`): Pre-Call-`throwIfHalted` nach `loadProcess`, **vor** Quota-Reserve +
  Heartbeat + Provider-Call — ein bereits anliegendes ESC bailt ohne Quota-Verbrauch. (Der laufende
  Provider-HTTP selbst bleibt unabbrechbar — Single-Op.)

## 3. Bewusst nicht angefasst

- **Single-External-Op** (`web_fetch`, `pdf_read`, `video_transcript`, `work_exec_run`/`r_script`/Script-
  Runner): ein Op, der Loop-Kopf-Check greift direkt danach; ein Pre-Call-Check brächte kaum was.
  (`client_exec_*` wird ohnehin client-seitig gecancelt.)
- **Single-LightLlm-Tools** (`how_do_i`, follow-up, fook, title-gen, recipe-selector, doc-summary,
  session-metadata): je ein LLM-Call, kurz — niedrigste Priorität.

## 4. Code

- `tools/ToolInterruptChecker.java`, `tools/ToolInterruptedException.java` (+ Test).
- `zarniwoop/ZarniwoopResearchService.java`, `zarniwoop/ZarniwoopService.java`.
- `damogran/WorkspaceComposeRunner.java`, `damogran/RemoteExecComposeRunner.java`.
- `fenchurch/FenchurchService.java`.
