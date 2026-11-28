# Vogon Agent-Identity (Session Mode, v1.1)

> Implementierung des Plans `readme/vogon-agent-identity.md`
> (Entscheidungen F1–F5 dort und in `specification/public/vogon-engine.md` §6).
> Build: `mvn install` grün, Tests in `vance-brain`.

## Was gebaut wurde

Vogon hat eine **duale Identität** — der Magrathea-Runner blieb die Mechanik,
ein Ford-adaptierter Chat-Agent wurde die Identität (Hactar/Wowbagger-Muster).
Der entscheidende Unterschied zu Hactar: **kein RunService** — der Runner
lief schon hinter der Engine-Lane, und der Owner-Notify-Kanal
(`MagratheaOwnerNotifier` → ProcessEvent) existierte schon. Gebaut wurde nur
die Identität und die Gabel, die entscheidet, wer antwortet.

- **`VogonSessionLoop`** (Identität): Ford-adaptierter Chat-Loop nach
  `HactarSessionLoop`-Blaupause (Streaming, Compaction, Guards,
  History-Strength-Filter, Halt-Check vor dem Drain, Interrupt ohne
  Re-Drain, Discovery-Blöcke). *(Nachtrag:
  der Loop-Kern ist inzwischen in `AbstractEngineSessionLoop` extrahiert —
  siehe `readme/session-loop-extraction.md`; der Adapter behält Status-Block,
  Gate-Hooks und `[run]`-Notizen.)* Status-Block pro Turn aus der
  `MagratheaStateProjector`-Projection (Status, Plan, aktueller State,
  Laufzeit, offenes Gate, letztes Result) — „wie läuft's?" ohne Tool-Call.
  **Lazy Identity**: kein Pending, kein Turn — null LLM-Calls ohne Verkehr.
- **`VogonEngine`-Gabel**: `sessionMode` schaltet start/steer/runTurn/
  suspend auf die zweite Codebahn; Headless bleibt byte-identisch
  (Regression: `VogonEngineStartTest`/`VogonEngineCloseTest` unverändert
  grün). Spawn-Formen werden als `engineParams.chatIdentity` persistiert.
- **`[run]`-Notizen (F3)**: die Session-Loop schreibt bei BLOCKED- und
  Terminal-Events eine neutrale History-Notiz — das Magrathea-Pending ist
  nur der Wecktrigger; das Terminal überlebt einen LLM-Fehler und bleibt
  via `process_history_text` forensisch. Der Runner bleibt unangetastet
  (Non-Goal §6 des Plans).

## Die Entscheidungen im Code

| # | Entscheidung | Umsetzung |
|---|---|---|
| F1 | Gate-Fast-Path bleibt, kein Tool | `prepareSessionMessage` läuft `tryAnswer` **vor** dem Agenten-Turn (konsumiert = null LLM-Kosten, ein Audit-Trail); `isHumanSender`-Guard unverändert. Die Identität bekommt kein Gate-Antwort-Tool — der Status-Block zeigt das offene Gate mit der Regel „der Mensch antwortet". Worker-Form: BLOCKED bleibt rein mechanisch (Status + Progress-Emit, kein Agenten-Turn — niemand hat ihn bestellt). |
| F2 | Intake — Weg A | `vogon_start` persistiert Plan-Ref + Params auf den engineParams und delegiert an die neue Engine-Methode `startPlan` (der geteilte Start-Pfad inkl. `VogonIntake`; `beginRun` behält den Headless-Close-on-Fail-Vertrag, `startPlan` wirft ohne zu schließen). Intake-Fehler = ToolException → Tool-Result → die Identität übersetzt. |
| F3 | `[run]`-Notiz | `VogonSessionLoop.splitInbox`: UCI → Chat-Log, ProcessEvent → `[run]`-Notiz (best-effort) + Turn-Extra. Nur in der Chat-Form — die Worker-Form endet am Terminal ohnehin. |
| F4 | Spawn-Formen (Hactar-F1 wörtlich) | Mit Plan: Worker-Form (Auto-Kick, mid-run steerbar, Terminal → `closeAndTellTheParent`). Ohne Plan: Chat-Form — wartet (kein Gruß-Turn), Terminal → IDLE (re-arm) + Agenten-Turn über das Event; BLOCKED → Status BLOCKED + Agenten-Turn, danach Re-Assert (der Turn-Exit überschreibt). Suspend: Chat-Form parkt nur die Lane (Run läuft weiter), Worker-Form pausiert den Run wie im Headless; Resume fasst den Run in der Chat-Form nicht an. `stop` = hard-stop + close in beiden Formen. |
| F5 | Operator-Persona in v1 | Prompt `_vance/prompts/vogon-prompt.md`: „the operator of written plans" — Slart-Regel (nie Plan-Dokumente editieren), Gate-Disziplin, Status-Block-Lese-Disziplin, Hook auf `manual_read('plans')`. |

## Tools & Recipe & Diagnose

- `vogon_start` / `vogon_stop` / `vogon_status` — role-gated auf `vogon`
  (`VogonBaseTool`/`requiresEngineRoles`), anderen Engines unsichtbar.
  `vogon_start` verweigert bei lebendem Run (Journal-Status über
  `runIsLive`), nach Terminal freier Neustart inkl. Planwechsel; workflow
  und workflowPath alternativ (das andere Feld wird beim Wechsel
  geräumt); Vogon-Control-Keys (`isControlKey`) werden nie Plan-Parameter.
- `vogon-chat`-Recipe (`vogon-chat.yaml`, listed): `sessionMode: true`,
  `model: default:ford,default:analyze` (kein Runden-Cap mehr — Safety-Nets
  aus `thinkengine/loop`, ford-engine.md §4a), Prompt wie
  oben, `manualPaths: _vance/manuals/`.
- `//vogon [state|info]` — read-only, `runsOnLane=false`, funktioniert auch
  headless (Hactar-§4.6-Argument: ein Diagnose-Verb, das hinter einem

  headless (Hactar-§4.6-Argument: ein Diagnose-Verb, das hinter einem
  hängenden Turn wartet, ist nutzlos genau dann, wenn man es braucht).

## Slart-Anschluss (nachgereicht)

Der Hactar-Analyse nachgereicht: die Identität braucht für „schreib/ändere
mir einen Plan" einen sauberen Slart-Kontrakt. Drei Dinge kamen dazu:

- **Author-only-Skip in `ExecutionPlanningPhase`** (echter Bug, Merge-
  Schuld): die Decision-Regel „VOGON_PLAN + konkrete Mission → EXECUTING"
  lief in ein EXECUTING, das Pläne nicht starten kann — Plan geschrieben,
  Lauf FAILED („persistedRecipePath has unexpected shape"). Jetzt:
  `SchemaArchitect.supportsChildExecution()` (default `isRecipeOutput()`,
  `JsScriptArchitect` true, `VogonArchitect`/`MagratheaArchitect` false)
  und die Phase entscheidet ohne LLM-Call SKIP. Getestet in
  `ExecutionPlanningPhaseTest` (4).
- **`vogon-architect`-Recipe** (Pendant zu `slart-script-author`):
  `engine: slartibartfast`, `outputSchemaType: vogon-plan`, `planOnly:
  true`, spawn-by-name ohne Trigger-Surface. Plan landet flach in
  `_vance/workflows/<name>.yaml`, DONE-Event trägt `recipePath`.
- **Vogon-Prompt präzisiert** (Hactar-Lektion): beide Flows exakt — CREATE
  via `vogon-architect` + Start aus dem `recipePath` der Machine-Facts;
  Änderung = neuer Plan (Original unangetastet, aktuelle YAML via
  `doc_read` in den Request), NICHT `mode=Update`.
- **Plan-UPDATE als Offen-Punkt** dokumentiert
  (`specification/public/slartibartfast-engine.md` §11): `ArchitectMode.
  UPDATE` ist v1 SCRIPT_JS-only; für Pläne wäre das Persisting-Ziel
  LLM-namens-abhängig (Rename → stille Fork, gleicher Name → Overwrite
  des kanonischen Plans). Slart-Scope, nicht Vogon-Scope — dieselbe
  Grenzdisziplin wie Hactars „keine Slart-Reoptimierung in diesem
  Auftrag".

## Abweichungen vom Plan

Keine in den F1–F5-Entscheidungen. Ein Umsetzungsdetail ist schmaler als
geplant: Der orphaned-run-Check bei Resume (Plan §3.2 „wie Hactar") entfällt
bewusst — Magrathea-Runs sind journal-persistent und werden vom
Reclaim-Scanner über Pods hinweg wiedergefunden; es gibt keinen Waisen-Zustand
wie bei Hactars in-Memory-Handle nach einem Brain-Restart.
