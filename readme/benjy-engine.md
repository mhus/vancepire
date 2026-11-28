# Benjy (Iterative Orchestrierungs-Engine) — Implementierung

> Gebaut 2026-09-09. Design-Plan und -Historie: `planning/archive/benjy-engine.md`
> (dort stehen alle 22 Entscheidungen mit Begründungen — diese Datei
> beschreibt, *wie* es gebaut ist). Analysierte Grundlage: Belcak et al.
> (NVIDIA Research 2025), „Small Language Models are the Future of
> Agentic AI" (arXiv 2506.02153) — ohne den ML-Pfad (Vance finetunt nichts).

Frankie trägt die Loop-Kontrolle im Modell. Benjy trägt sie in der Engine:
Zustand, Verifikation, Retries und Eskalation sind deterministischer Code,
das Modell wird nur an schmalen, schema-gebundenen Rändern gerufen —
entscheiden (route), tun (ein frischer Ford-Worker pro Item), bewerten
(evaluate / reflect). Damit läuft die Orchestrierung auf kleinen / lokalen
Modellen, die Loop-Disziplin nicht selbst tragen können.

## Architektur in einem Blick

```
Queue (engineParams.benjyState)          persistiert, kompaktierungsfrei
   pop → dispatch → result handler → successors
   ├─ interpret  LightLm: Goal → Kriterien + erste Item-Charge (maxInitialItems)
   ├─ do         Ford-Doer spawnen (frisch pro Versuch) → IDLE, Reply weckt
   ├─ check     exec_run via WorkTarget (Ground Truth, kein LLM)
   ├─ evaluate  LightLm: Item-Result vs Kriterien → pass/fail/needs_change
   ├─ reflect   LightLm: Ziel-Ebene — achieved? (Gate vor DONE)
   ├─ route     LightLm: NUR an Verzweigungen → Queue-Operation
   └─ close/done  Mechanik (Todos-Projektion, Abschlusssynthese, DONE)
```

- **Queue ist der Zustand** (§4a): jeder Call/Spawn/Check ein Task;
  Happy-Path-Nachfolger sind Mechanik (Chain-Template pro `taskType`),
  Route feuert nur an Verzweigungen (Check fail, Item-Budget erschöpft,
  neue Message, Reflect-Gaps).
- **Persistenz-Ordnung** (Crash-Konsistenz): Queue-Transition atomar zuerst
  (`replaceEngineParams`), erst dann Seiteneffekte (Todos, Journal, Spawn).
- **State ≠ Chat-Memory** (§9a): Maschinendaten in `benjyState`
  (kompaktierungsfrei), Wissen + Dialog in der eigenen Prozess-Chat-History
  als Journal-Einträge (engine-geschrieben, enden immer mit dem offenen
  Rest) plus User-/Assistant-Turns (#22 — der Wortlaut von Anweisungen
  geht nicht in Zusammenfassungen verloren). Journal-Records sind
  **Markdown** (beide Oberflächen rendern es, nichts parst zurück):
  Record-Kopf fett, Worklist als `**Open:**`-Zeile mit Inline-Code-Chips
  (`BenjyEngine.journalRecord`, getestet in `BenjyJournalRecordTest`).
- **Todos als Projektion** (§9): Benjy nutzt `TodoItem`/`ThinkProcessService.
  addTodos/updateTodos/removeTodos` mit denselben Server-IDs — das LLM
  bekommt **keine** `todo_*`-Tools; jede Mutation ist abgeleiteter Effekt
  validierter Ergebnisse. Der Service persistiert nur — die Engine emittiert
  nach jeder Mutation den `TODOS_UPDATED`-Frame (`PlanModeEventEmitter`,
  wie Frankies `todo_*`-Tools), foot/Web zeigen dieselbe Progress-Box.
  Beim DONE wird die Projektion geleert + Empty-Frame (der Abschlussbericht
  trägt die Item-Liste), beim Reset emittiert die Engine die geleerte Liste.

## Dateien

| Datei | Rolle |
|---|---|
| `vance-brain/.../benjy/BenjyEngine.java` | Engine (Registry-Name `benjy`), Loop, alle Handler, Safety-Nets, `asyncSteer=true` |
| `vance-brain/.../benjy/BenjyState.java` | Persistierter Zustand: Kriterien, Items, Queue, inFlight, Zähler — Zaphod-Form in `engineParams.benjyState` |
| `vance-brain/.../benjy/BenjyTaskTypes.java` | Task-Vokabular: interpret / route / do / check / evaluate / reflect / close_item / done |
| `vance-brain/.../benjy/BenjyFeatureConfig.java` | Feature-Modell aus Recipe-Params (fail-fast): interpret/route/check/evaluate/reflect/escalation + taskTypes + Chain-Templates |
| `vance-brain/.../benjy/BenjyDigest.java` | Bounded State-Digest für die Controller-Calls (kleines Fenster für kleine Modelle) |
| `vance-brain/.../benjy/BenjyWorkerSpawner.java` | Ford-Doer-Spawn (AgentTaskExecutor-Muster: start + Prompt-Seeding in einem Lane-Task); `ObjectProvider` gegen den Bean-Zyklus |
| `vance-brain/.../benjy/package-info.java` | `@NullMarked` |
| Recipes `benjy.yaml`, `benjy-coding.yaml` | Spawnbare Haupt-Recipes (Engine `benjy`); benjy-coding zusätzlich reflect + escalation (→ Frankies `coding`) |
| Recipes `benjy-interpret/route/evaluate/reflect.yaml` | Interne LightLm-Profile (`internal: true`, Engine `jeltz`) — Modellstrategie: route klein (default:fast), interpret/evaluate/reflect default:analyze |
| Recipe `benjy-do-coding.yaml` | Ford-Doing-Recipe: ein Item pro Spawn, Backend-Defers wie coding.yaml, Reply-Format für die Evaluiierung |
| Recipes `benjy-research.yaml`, `benjy-do-research.yaml`, `benjy-batch.yaml` | Varianten: Research-Doer (`research_*`-Tools, taskTypes info/planning/analysis) und route-aus-Billig-Modus (`maxInitialItems: 10`) — Engine-Mechanik unverändert, nur Recipe-Konfiguration |
| `vance-brain/.../slartibartfast/architect/BenjyArchitect.java` | Slart-Authoring für Beny-Outer-Recipes (`OutputSchemaType.BENJY_RECIPE`): Shape-Delegation an `BenyFeatureConfig.fromParams`, Referenz-Resolve + Kind-Check, author-only (`benjy-architect`-Recipe, `planOnly`) |
| `qa/ai-test/.../BenjyCodingAiTest.java` | E2E mit LLM: echte Aufgabe (Python-Modul + Tests) → DONE + mechanische Verifikation + unabhängiger LLM-Judge |

## LightLm-Ergänzungen (additiv, geteilte Fläche)

Beide waren im Plan als Lücke benannt (§12.4, §8):

- **`params.thinking`** wird jetzt auch im LightLm-Pfad gelesen
  (`LightLlmServiceImpl.applyThinkingParam`) — gleiche Parsing- und
  Capability-Downgrade-Semantik wie der Engine-Pfad; Default bleibt OFF.
- **`LightLlmJsonAnswer.usage`** trägt die Token-Zahlen des antwortenden
  Versuchs (Zwei-Arg-Konstruktor bleibt kompatibel) — Grundlage für
  Benjys Controller-Token-Budget; Audit bleibt davon unberührt.

## Konfiguration (Recipe-Params)

```yaml
params:
  doRecipe: benjy-do-coding          # Pflicht
  taskTypes: [info, coding, planning, analysis]   # aktive Chain-Templates
  features:
    interpret: { recipe: benjy-interpret }       # Pflicht
    route:     { recipe: benjy-route }            # optional — aus = Billig-Modus
    check:     { command: "mvn test" }            # optional — aus = keine mech. Verifikation
    evaluate:  { recipe: benjy-evaluate }          # optional
    reflect:   { recipe: benjy-reflect }          # optional — aus = DONE bei leerer Queue
    escalation: { recipe: coding }                # optional — Frankie-Delegation
  criteriaSources: [{ ref: "req/checklist.yaml" }] # optional — doc_read-Injektion, Kriterien mit sourceRef
  maxStagnation: 15         # Tasks ohne beobachtbaren Fortschritt (Mechanik, kein Prompt)
  maxReflectNo: 3           # reflect-Verdicts partially/no ohne DONE → Checkpoint
  maxItemAttempts: 3       # mechanischer Item-Retry bis zu diesem Cap
  maxWallclockMinutes: 30  # pro Arbeitsphase (Frankie-Semantik)
  maxTokens: 2000000        # Controller-Budget über alle LightLm-Calls
  maxToolCalls: 15          # pro Item → Doer-maxIterations
  maxInitialItems: 5        # strukturelles Cap pro Item-Charge (interpret/split/revise)
  workTarget: { kind: RUNNER }  # Doer erben; targetName wird pro Spawn gepinnt
```

Chain-Templates (§4c): `info` → do→close; `coding` → do→check→evaluate→close;
`planning`/`analysis` → do→evaluate→close. Abgeschaltete Stufen fallen aus
der Kette — die Kette referenziert nie eine inaktive Stufe.

## Workspace-Pinning (Implementierungsdetail mit Begründung)

Ein RUNNER-Target mit leerem `targetName` löst sich **prozess-lokal** auf
(lazy temp RootDir, `WorkspaceDirResolver`). Benjys Check und sein Doer
würden in zwei verschiedenen RootDirs landen — der Check verifizierte ein
Verzeichnis, in das niemand geschrieben hat. `handleDo` löst deshalb den
RootDir-Namen des Benjy-Prozesses einmal auf und pinnt ihn in die
Spawn-Params des Doers; Check und Doer teilen sich einen Workspace.

## Safety-Nets (Fortschritt und Kosten — nie Volumen; Erschöpfung ist Checkpoint, nicht Urteil)

Stagnations-Streak (`maxStagnation` Tasks ohne beobachtbaren Fortschritt — Item-Terminalzustand,
Kriteriums-Übergang, neue Items/Kriterien, Reflect/DONE-Gate; vorher einmalige mechanische
Eskalation der anstehenden Do-Tasks offener Items an `escalation.recipe`), Wallclock pro Phase,
Controller-Token-Budget (Verbrauch − Grant-Baseline) und Reflect-Konvergenz (`maxReflectNo`)
parken auf einer **Checkpoint-Frage**: die Antwort re-granted (Streak/Convergence reset,
Token-Baseline ab aktuellem Verbrauch) und fließt an Route. BLOCKED ist der letzte Ausgang:
Route-Stuck (dieselbe Entscheidung 3× auf unverändertem Zustand), Route-`blocked`,
Schema-Erschöpfung eines Controller-Calls (LightLm-Retry-Budget), Engine-Fehler.
Route-`retry` an einem Item, dessen Attempt-Cap erschöpft ist, wird mechanisch verworfen
(Item `failed`) — das Reflect-Gate entscheidet den Ausgang. Das alte globale Rundenzähler-Netz
ist entfernt: Volumen ist keine Gefahr, Stillstand ist es (ein Coding-Item kostet ~5 Tasks,
ein Cap von 40 köpfte legitime 8-Item-Arbeit).

## Spawning

- **Arthur** delegiert über `process_spawn(recipe="benjy-coding", task=…)` —
  nichts an Arthur ist Benjy-spezifisch.
- **Vogon-Pläne** über `agent_task` mit Recipe `benjy-coding`.
- `asyncSteer=true` (wie Marvin): Steers blockieren die Parent-Lane nicht;
  Fortschritt läuft über die Journal-Chat-Einträge, Abschluss über
  `ProcessEvent` mit der Abschlusssynthese aus `summarizeForParent`.
- `ask_parent` parkt auf BLOCKED; `ParentNotificationListener` trägt die
  Frage als Event zum Parent, die Antwort kommt als Steer zurück in den
  Drain (Trillian-`trillian_ask`-Muster).


- **Doer-Spawns** (`BenjyWorkerSpawner`) laufen über den **vollen**
  `ThinkProcessService.create`-Overload — `defaultActiveSkills`/
  `allowedSkills` des Doer-Recipes (und `promptOverrideAppend`/
  `dataRelayCorrection`/`connectionProfile`) erreichen den Worker
  wirklich; der Mid-Overload warf sie still weg (gleiches Fix in
  `AgentTaskExecutor`/Magrathea).
- **Hub-Skill-Vererbung**: aktive (sticky) Skills des Benjy-Prozesses
  reiten in jeden Doer-Spawn — als normale Aktivierungen
  (`fromRecipe=false`, Args übernommen), zusätzlich zu den Recipe-Defaults,
  gefiltert durch die **Doer**-Whitelist; Verworfenes wird journaliert
  (`DoerSpawn.droppedSkills`), nie still gedroppt.

## Stage-Skills (`features.<stage>.skills`)

Controller-Stages sind LightLm-Single-Shots ohne Tool-Loop — konfigurierte
Skills werden dort **komponiert** (Body + INLINE-Docs in den Stage-Prompt,
Spec [light-llm-service](../specification/public/light-llm-service.md) §2a),
nicht aktiviert. Die Auswahl steht im Benjy-Recipe (nicht in den geteilten
internen Profilen — eine Evaluate-only-Skill würde sonst `benjy-evaluate`
für den ganzen Scope überschreiben), der Aktivierungs-Modus des Skills ist
irrelevant (bewusste Recipe-Entscheidung wie `defaultActiveSkills`).

- `BenjyFeatureConfig.parseStageSkills`: nur `interpret`/`route`/`evaluate`/
  `reflect` nehmen `skills:` an — `check`/`escalation` failen fast statt
  still nichts zu komponieren.
- **Preflight beim Start** (`BenjyEngine.stageSkillPreflight`): alle Stage-
  Skills werden **einmal** gegen den Prozess-Scope geprüft
  (`SingleShotSkillComposer` — dieselbe Prüfung, die LightLlm pro Call
  macht); ein nicht auflösender/disableder/nicht komponierbarer Skill parkt
  den Lauf **BLOCKED mit Diagnose, bevor der erste Controller-Call läuft**.
  Whitelist-verweigerte Namen stehen einmal im Journal, `callLlm` filtert
  pro Call (`features` in jeden `callLlm`-Aufruf, `userId` aus der Session
  für die USER-Cascade-Stufe).

## Tests

- **Unit** (`vance-brain`): `BenjyStateCodecTest` (Round-Trip durch die
  engineParams-Form), `BenjyFeatureConfigTest` (fail-fast + Chain-Templates),
  `BenjyDigestTest` (bounded), `BenjyRecipeConsistencyTest` (gebündelte
  Recipes parsen, referenzierte Profile existieren und sind internal),
  `BenjyTodosProjectionTest` (`todos-updated`-Emit nach jeder Projektions-
  Mutation, Empty-Clear bei DONE), `BenjyCheckpointTest`
  (Checkpoint-Grant-Semantik: Antwort re-granted, Counter bleiben
  wahrheitsgemäß), `BenjyItemCapTest` (Charge-Cap),
  `BenjyJournalRecordTest` (Markdown-Form der Journal-Records).
  Engine-Agency-Vorteil (#21): die Handler sind gegen gefakte LightLm-Antworten
  deterministisch testbar — der volle Pfad steckt im E2E.
- **Architect-Unit** (`vance-brain`): `BenjyArchitectTest` — Slart-Shape-Validierung delegiert an `BenyFeatureConfig.fromParams`, Referenz-Resolve + Kind-Check (Controller = internal-Profile, Doer/Eskalation = spawnbar).
- **Architect-E2E** (`qa/ai-test`, `@Tag("llm")`, `scripts/qa.sh BenjyArchitectRecipeShapeLlmTest`): echter Slart-Lauf mit `outputSchemaType: benjy-recipe`, **kit-los** (Evidence aus dem gebündelten `SHAPE.md`) — prüft DONE, persistierten Recipe-Pfad, Engine-Kontrakt, live auflösende Referenzen und die intakte Audit-Chain; empirisch inkl. VALIDATING-Recovery-Loop.
- **E2E** (`qa/ai-test`, `@Tag("llm")`, `scripts/qa.sh BenjyCodingAiTest`):
  echte Aufgabe → Benjy interpretiert (Kriterien + Items), spawnt Ford-Doer,
  mechanischer Check (`python3 test_greet.py`), evaluate, reflect, DONE.
  Dreifache Akzeptanz: mechanisch (Dateien + Test-Run des *Tests*, nicht
  Benjys), strukturell (Doer-Prozesse, Kriterien alle pass, Journal),
  und ein unabhängiger **LLM-Judge** (eigenes internes Recipe, per
  Dokument-Cascade geseedet) der Task + Kriterien + Artefakte gegen
  `achieved: yes` prüft.

## Bewusste Grenzen (v1)

- Serial (v2: zwei ready-Tasks poppen — die Queue macht's zur Historie),
  Worker-Mode only (Session-Primary ist benannter v2-Punkt, Modus-Tabelle
  im Plan §12.1), Route-Reset übersetzt Nachrichten, aber Engine-Commands
  (`/benjy …`) existieren nicht (generisches Command-System kann folgen).
- `plan`-Feature (Step-Templates) und `report` (Compliance-Matrix als Doc)
  aus §4e des Plans sind v2 — die Feature-Registry-Bauform (Map<Name,
  Handler>) ist vorbereitet, der Katalog ist engine-intern.
- Kriterien aus `criteriaSources` werden über `doc_read` injiziert;
  das Interpret-Schema nimmt `sourceRef` pro Kriterium entgegen.
