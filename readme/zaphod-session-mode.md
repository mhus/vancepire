# Zaphod Session-Mode — Implementierungsdoku

> Feature: **reaktiver Council-Chat** (2026-09-11). Produkt-Wahrheit:
> `specification/public/zaphod-engine.md` §15; Design-Plan + Entscheidungsweg:
> `planning/archive/zaphod-session-mode.md`. Diese Datei beschreibt, **wie es gebaut
> ist** — Klassen, Mechanismen, und was beim nächsten Anfassen auffällt.

## Was es tut

Ein Zaphod-Process im `ZaphodMode.SESSION` (Recipe-Param `sessionMode: true`)
ist der Chat-Process einer Session: Er grüßt beim Start, wartet auf
User-Input, und faltet **jede** eingehende Nachricht in einen Council-Turn —
alle Köpfe antworten, der Synthesizer fasst zusammen, die Synthese ist die
eine echte Chat-Antwort. Der Process re-armt statt zu terminieren; die
Session überlebt beliebig viele Turns.

Einstieg: Session-Picker (Recipes `listed: true`, Kategorie `council`) bzw.
`SessionBootstrapRequest.chatRecipe`. Kein Spawn-Pfad der Engine musste
angepasst werden — `SessionChatBootstrapper` kann bereits jeden Process
aus jedem Recipe booten.

## Bausteine

| Ort | Inhalt |
|---|---|
| `vance-api` `zaphod/ZaphodMode` | Enum `BATCH` / `SESSION` |
| `ZaphodState` | + `mode`, `turnIndex` (**nullable Integer** — s. Jackson-Fallstrick), `turnGoal` |
| `ZaphodEngine.start` | SESSION: Greeting (mit Kopf-Namen) + IDLE, **kein** `scheduleTurn`; `sessionMode` nur mit `pattern: COUNCIL` |
| `ZaphodEngine.runTurn` | Modus-Verzweigung: BATCH-Terminal-Checks nur im BATCH; Turn-Boundary → `runSessionTurnBoundary`; Mid-turn weiter über die unangetastete Batch-Maschinerik |
| `runSessionTurnBoundary` | `ctx.drainPending()` → `foldUserInputs` (Multi-Sender mit `[name]`-Präfix) → heads reset → TodoList → RUNNING |
| `resetHeadsForTurn` | Per-Turn-Felder zurücksetzen; gesunde Köpfe behalten `spawnedProcessId` (Persona-Kontinuität), failed/verlorene → Respawn |
| `appendHeadReplyNote` | Pro Kopf-Antwort eine `**<Name>:** …`-Notiz, `KIND_INTERIM`, auf dem Council-Chat-Process |
| `finishSessionTurn` | TodoList leeren, IDLE, `pendingSize`-Re-Check → ggf. `scheduleTurn` für wartende Nachrichten — **nie** `closeProcess` |
| `ThinkProcessDocument.silent` | Machinery-Flag: Live-Push (`ChatMessageNotificationDispatcher`) und Scrollback (`ChatHistoryController.excludeSilent`) filtern diese Prozesse; gesetzt via `ThinkProcessService.setSilent` beim SESSION-Kopf-Spawn |
| `ZaphodCommandHandler` | Verb `zaphod`, Subcommand `info` / `info <kopf>`, `runsOnLane()=false` (Diagnose darf nicht hinter hängendem Kopf-Turn warten), State-Deserialisierung direkt aus `engineParams` ohne Engine-Import |
| Recipes | `council-chat` (3 Köpfe), `philosophical-council` (7 Philosophen) — beide `listed`, Kategorie `council`, `model: default:analyze,default:fast` gepinnt; `council-member` = Ford-Worker auf `default:fast`, `inheritContext: none` |

## Fallstricke (aus dem Feldtest gelernt)

1. **Mid-turn nie drainen.** `drainPending()` konsumiert. Eine Nachricht, die
   ankommt, während Kopf 2 von 7 getrieben wird, darf nicht im laufenden Turn
   verschwinden — der Mid-turn-Pfad ruft `drainPending()` nicht, das
   Turn-Ende scheduled über `pendingSize` nach. Der Batch-Pfad discarded
   unverändert.

2. **Jackson 3 + Legacy-States.** ZaphodState deserialisiert über den
   Lombok-All-Args-Creator; fehlende Keys (States, die vor dem Session-Mode
   persistiert wurden) kommen als **null** an — bei primitiven Feldern wirft
   Jackson 3 (`FAIL_ON_NULL_FOR_PRIMITIVES` ist dort default an). Deshalb
   `turnIndex` als `Integer` + Normalisierung in `loadState` (mode→BATCH,
   turnIndex→0). Gilt für **jedes** State-DTO, dem nachträglich ein
   Primitiv-Feld wächst.

3. **Sichtbarkeit zweischichtig.** Die Kopf-Rohtranscripts (inkl. des
   internen Single-Voice-Steer-Framings) sind `silent` und aus Chat gefiltert;
   die **lesbare** Fläche sind die attribuierten `KIND_INTERIM`-Notizen pro
   Kopf-Antwort auf dem Chat-Process (Frankies `persistInterimAssistantReply`-
   Muster: live sichtbar, scrollback gedimmt, aus jedem LLM-Replay-Pfad
   ausgeschlossen). Erste Iteration war „silent ohne Ersatzfläche" — im
   Feldtest kam sofort die Rückmeldung, dass der User die einzelnen Aussagen
   lesen will.

4. **Synthese-Modell pinnen.** Ohne `params.model` fällt der Combine-Step auf
   das rohe Tenant-Default-Paar — eine Provider-Instanz ohne bekannten
   Wire-Type schießt den Turn hart ab (`Unknown provider wire-name`). Die
   Recipes pinnen deshalb `model: default:analyze,default:fast`; die Köpfe
   pinnen über `council-member` selbst.

5. **Keine Drafts im SESSION-Mode.** Der User sitzt im Chat; Chat-Reply,
   Interim-Notizen und Kopf-Histories sind die Sichtflächen. BATCH schreibt
   weiterhin `_zaphod-drafts/` (Tests decken das ab; nicht „aufräumen").

## Kosten

N Kopf-Turns + 1 Synthese pro User-Nachricht (`council-chat` = 4,
`philosophical-council` = 8). Köpfe laufen auf `default:fast`, die Synthese
auf `default:analyze` mit `default:fast`-Fallback; alles über
`llmCallTracker` quota-/metrik-erfasst. Auto-Compaction von Ford begrenzt
die Kopf-Histories — Bedingung: das Kopf-Modell braucht
`contextWindowTokens > 0` im ModelCatalog, sonst feuert der Trigger nie.

## Tests

- `ZaphodSessionModeTest` (14): Start/Greeting, Boundary-Fold
  (Single + Multi-Sender), No-Op bei leerer Inbox, failed-Head-Respawn,
  Mid-turn ohne Drain + Interim-Notiz + kein Draft, Synthese ohne Footer +
  Re-Arm ohne closeProcess, pendingSize-Nachlauf, Kontinuitäts-Block ab
  Turn 2, BATCH-Regressionen, Legacy-State-Normalisierung, Silent-Marking
  beim Spawn.
- `ZaphodStateRoundTripTest` (2): Legacy-Map ohne neue Keys deserialisiert
  tolerant; SESSION-State überlebt die Runde.
- `ZaphodCommandHandlerTest` (8): Liste, Kopf-Details, ERROR-Outcomes,
  Legacy-Normalisierung, `runsOnLane=false`.
- `ChatMessageNotificationDispatcherSilentTest` (3) +
  `excludeSilent`-Fälle im `ChatHistoryScrollbackCapTest` (2): die zwei
  Filter-Punkte der `silent`-Machinery, inkl. fail-open bei unbekanntem
  Prozess.
