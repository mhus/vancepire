# Marvin v2 — autonome Knoten, dynamischer Plan-Snapshot

> Komplette Neufassung der Marvin-Engine. Ersetzt das alte
> PLAN-decomposed-front-loaded / WORKER / AGGREGATE-Modell durch
> autonome marvin-worker-Knoten mit einer 5-Phasen-State-Machine.
> Der Plan IST der Tree, baut sich successiv auf, jeder Knoten
> bekommt vor jedem LLM-Call eine Live-Sicht.
>
> Auslöser: Live-Beobachtung 2026-05-24 — `web-research`-Worker,
> denen Marvin's strukturierter Output-Contract als Postfix
> angehängt wurde, wählten reproduzierbar `NEEDS_SUBTASKS` als
> Ausweg statt zu recherchieren. Single-Shot-LLM kann "fachlicher
> Worker + Routing-Entscheider" nicht zuverlässig in einer
> Antwort kombinieren.

## 1. Was heute schief läuft

Heutige Marvin hat zwei strukturelle Probleme:

**(a) Strukturkonflikt bei spezialisierten WORKER-Recipes.**
`MarvinEngine.runWorker` hängt an JEDEN Worker-Steer den
`WORKER_SCHEMA_POSTFIX` an. Der Worker bekommt sein fachliches
System-Prompt ("du bist web-research, sammle Quellen") plus den
Postfix ("Deine Antwort MUSS in JSON enden: outcome=DONE |
NEEDS_SUBTASKS | …"). Empirisch: web-research emittiert
NEEDS_SUBTASKS weil der LLM die Option im Schema sieht und als
"bequemen Ausstieg" wählt — statt das Recherche-Mandat
durchzuziehen.

**(b) Statischer Front-loaded-PLAN.** Der PLAN-Knoten dekomponiert
einmalig alle Children am Anfang. Bei dynamischen Themen weiß der
PLAN-LLM aber zu Beginn nicht genug, um sinnvoll zu zerlegen.
Außerdem kann ein WORKER-Knoten zwar via `NEEDS_SUBTASKS` weitere
Children einfordern, sieht dabei aber nicht, was Geschwister
schon abgedeckt haben → derselbe Subtask wird mehrfach gespawnt.

## 2. Architektur-Idee

**Es gibt nur noch EINEN Knotentyp für LLM-Arbeit: `marvin-worker`.**
Jeder Knoten ist autonom, durchläuft eine 5-Phasen-State-Machine,
und sieht in jeder Phase einen frisch gerenderten Plan-Snapshot
des gesamten Baums. Der Plan ist nicht eine separate Datenstruktur
und nicht ein Set von Memory-Einträgen — **der Tree IST der Plan**.
PlanSnapshotRenderer zieht ihn pro LLM-Call neu aus den Mongo-Knoten.

**Spezialisierte Recipes (`web-research`, `analyze`, `code-read`)
sind Werkzeuge**, die der marvin-worker via einer
`CALL_RECIPE`-Phase aufruft. Sie operieren in ihrem nativen
Free-Text-Modus — Marvin's Contract wird ihnen NICHT aufgezwungen.
Ihr Reply landet als USER-Message in marvin-worker's Memory, der
in REFLECT entscheidet, ob das Material reicht.

## 3. Knotentypen (TaskKind)

Reduziert von 5 auf 3:

| TaskKind | Zweck | Wann | LLM-Calls |
|---|---|---|---|
| `WORKER` | Standard-Knoten. marvin-worker mit 5-Phasen-Lifecycle. | Root, NEEDS_SUBTASKS-Children, alles default. | 3-10 pro Knoten |
| `EXPAND_FROM_DOC` | Deterministisches Fanout aus kind:list/tree-Document. | Wenn der Plan in einem strukturierten Document liegt (Outline, Requirements-Liste). | 0 (mechanisch) |
| `USER_INPUT` | Inbox-Item; wartet auf User-Antwort. | Wenn ein WORKER in einer Phase `NEEDS_USER_INPUT` emittiert. | 0 (Wait-Point) |

**Entfernt: `PLAN` und `AGGREGATE`.**
- `PLAN` wird redundant — Root ist ein WORKER, der in SCOPE selbst
  entscheidet, ob er teilen soll. Der Tree wächst von dort aus.
- `AGGREGATE` wird redundant — die `POST_CHILDREN`-Phase eines Parents
  übernimmt die Synthese, sobald alle Children terminal sind.

## 4. Die fünf Phasen pro WORKER-Knoten

```
              ┌─────────┐
       ┌─────►│  SCOPE  │  ← was ist zu tun?
       │      └────┬────┘    (Plan-Snapshot ist sichtbar)
       │           │
       │  ┌────────┴───────┬─────────────┬──────────────┐
       │  ▼                ▼             ▼              ▼
       │ CALL_RECIPE   NEEDS_SUBTASKS  NEEDS_USER_INPUT  PROCEED_TO_CONCLUDE
       │  │                │             │              │
       │  ▼                │             │              │
       │ [spawn sub-proc, wait,           ▼              │
       │  reply → USER msg]             USER_INPUT-     │
       │  │                              child created  │
       │  ▼                              (TERMINAL pf)  │
       │ REFLECT (loop ≤3)                              │
       │  │                                             │
       │  ├──► CALL_RECIPE (next; back)                 │
       │  ├──► NEEDS_SUBTASKS                           │
       │  ├──► NEEDS_USER_INPUT                         │
       │  ├──► BLOCKED_BY_PROBLEM                       │
       │  └──► PROCEED_TO_CONCLUDE                      │
       │                  │              │              │
       │                  └──────────────┴──────────────┘
       │                                 ▼
       │                              CONCLUDE  ← finale Antwort
       │                                 │       (+ 2 retries möglich)
       │                                 ▼
       │                              VALIDATE (loop ≤2)
       │                                 │
       │       ┌─────────────────────────┼─────────────────┐
       │       ▼          ▼              ▼                 ▼
       │     PASS    RETRY_CONCLUDE   NEED_MORE_DATA    HARD_FAIL
       │       │          │              │                 │
       │       ▼          └─ back to ────┤              FAILED (TERMINAL)
       │      DONE          CONCLUDE     │
       │                                 ▼
       └─────────────────────── back to REFLECT
                                       (if REFLECT-cap not exhausted)

  Beim Auftreten von NEEDS_SUBTASKS:
  [Children werden gespawnt; Parent-Knoten geht WAITING]
                  ▼
            [DFS executes children]
                  ▼
            (alle Children terminal)
                  ▼
            POST_CHILDREN  ← Kinder fertig, synthetisieren?
                  │
                  ├──► PROCEED_TO_CONCLUDE
                  ├──► NEEDS_SUBTASKS (weiter zerlegen, Tree-Depth-bounded)
                  └──► BLOCKED_BY_PROBLEM (TERMINAL)
```

### 4.1 SCOPE — "was ist zu tun?"

Erster LLM-Call eines Knotens. Sieht:
- Goal des Knotens
- Plan-Snapshot des gesamten Baums (siehe §5)
- Liste verfügbarer Recipes für CALL_RECIPE (Recipe-Param
  `availableRecipes`)

Output-Schema:
```json
{
  "phase": "SCOPE",
  "action": "CALL_RECIPE" | "PROCEED_TO_CONCLUDE"
          | "NEEDS_SUBTASKS" | "NEEDS_USER_INPUT" | "BLOCKED_BY_PROBLEM",
  "recipeCall":  {"recipe": "web-research", "steerContent": "..."},
  "newTasks":    [{"goal": "...", "taskSpec": {...}}],
  "userInput":   {"type": "DECISION", "title": "...", "body": "..."},
  "problem":     "<short>",
  "reason":      "<one-line>"
}
```

### 4.2 REFLECT — "recipe lief, wars das?"

Nur erreicht über CALL_RECIPE. Bounded Loop **max 3** Iterationen
pro Knoten (= max 3 CALL_RECIPEs). Sieht:
- Goal
- aktualisierter Plan-Snapshot
- bisherige CALL_RECIPE-Replies in Memory (als
  `<<< Result of CALL_RECIPE('<recipe>'): … >>>`-Blöcke,
  hard-truncated bei 8000 chars pro Reply mit Marker)

Output-Schema identisch zu SCOPE, aber:
- Wenn iter 3 erreicht → forced `PROCEED_TO_CONCLUDE`

### 4.3 POST_CHILDREN — "Kinder fertig, synthetisieren?"

Nur erreicht wenn der Knoten in SCOPE oder REFLECT
`NEEDS_SUBTASKS` emittiert hat UND alle Children terminal sind.
Sieht:
- Goal
- aktueller Plan-Snapshot (inkl. Children-Summaries)
- expliziter Children-Results-Block

Output-Schema:
```json
{
  "phase": "POST_CHILDREN",
  "action": "PROCEED_TO_CONCLUDE" | "NEEDS_SUBTASKS" | "BLOCKED_BY_PROBLEM",
  "newTasks":  [...],
  "problem":   "...",
  "reason":    "..."
}
```

NEEDS_SUBTASKS in POST_CHILDREN nur erlaubt wenn aktuelle
Tree-Tiefe < `params.maxTreeDepth` (Default 5). Sonst forced
PROCEED_TO_CONCLUDE.

### 4.4 CONCLUDE — "hier ist mein Ergebnis"

Synthese. Sieht:
- Goal
- aktueller Plan-Snapshot
- alle gesammelten Materialien (Recipe-Replies oder
  Children-Results)

Output-Schema:
```json
{
  "phase":  "CONCLUDE",
  "result": "<vollständige Markdown-Antwort>",
  "reason": "..."
}
```

Liefert nur einen *Kandidaten*. Terminales DONE ist VALIDATE
vorbehalten.

### 4.5 VALIDATE — "erfüllt das Ergebnis das Ziel?"

Frischer LLM-Call mit kritischem Prompt. Sieht:
- Goal
- Result (NICHT die Memory der vorherigen Phasen, bewusst
  isoliert — sonst "auf dem Erfolg reiten")
- Plan-Snapshot

Output-Schema:
```json
{
  "phase":   "VALIDATE",
  "verdict": "PASS" | "RETRY_CONCLUDE" | "NEED_MORE_DATA" | "HARD_FAIL",
  "issues":  ["<konkretes Problem 1>"],
  "hint":    "<was beim Re-Run zu verbessern ist>",
  "reason":  "..."
}
```

Verdict-Routing:
- `PASS` → markDone(result), TERMINAL DONE
- `RETRY_CONCLUDE` → zurück zu CONCLUDE; `issues`+`hint` als
  Memory-Hint
- `NEED_MORE_DATA` → zurück zu REFLECT (nur wenn REFLECT-Cap
  nicht ausgeschöpft); `hint` als Steuerung
- `HARD_FAIL` → markFailed(reason), TERMINAL FAILED

Iteration-Cap: VALIDATE läuft **max 2 mal**. Bei Cap-Hit:
- Letzter Verdict war `RETRY_CONCLUDE` oder `NEED_MORE_DATA`
  → forced markDone(letzter Candidate) + Audit-Warning
- Letzter Verdict war `HARD_FAIL` → markFailed (HARD_FAIL
  gewinnt gegen Cap-Forced-DONE)

## 5. Plan-Snapshot — der dynamische Plan

**Kernidee**: der Tree IST der Plan. Vor jedem LLM-Call rendert
`PlanSnapshotRenderer` aus den Mongo-Knoten eine kompakte
Text-Sicht. Diese Sicht wird in die **letzte User-Message** der
Phase eingebettet — und durch einen Filter im ChatMemoryProvider
in **älteren** Phasen-Messages durch einen Marker ersetzt, damit
die Memory nicht mit veralteten Snapshots vollwächst.

### 5.1 Render-Format

```
┌─ LIVE PLAN (current state — supersedes any earlier view) ───────┐
│ ROOT (running) — Atomkraft Deep-Research                        │
│   #1 (DONE) — Historie & politischer Kontext                    │
│        └ Erste Reaktoren 1942; Tschernobyl 1986; Phase-Out 2011 │
│   #2 (running) — Tech-Stand moderner Reaktoren  [YOU ARE HERE]  │
│        #2.1 (DONE) — SMR-Konzepte                               │
│             └ SMRs sind kleinere Module, NuScale zertifiziert   │
│        #2.2 (running) — ITER-Update                             │
│   #3 (planned) — Ökologische Auswirkungen                       │
└─────────────────────────────────────────────────────────────────┘
```

- Zeilen-Format: `<position-path> (<status>) — <title>`
- Bei DONE-Knoten zusätzlich `└ <truncated-summary, max 200 chars>`
- Aktueller Knoten erhält `[YOU ARE HERE]`
- Hard-Cap: **4000 chars insgesamt**

### 5.2 Pruning bei großen Trees

Wenn der volle Render > 4000 chars wäre, prune auf:
1. Pfad-zur-Wurzel (full)
2. Direkte Geschwister (full + summary)
3. Eigene Children (full + summary)
4. Alle anderen Knoten: kompakte Übersicht
   `#3.2 (+ 5 subtasks, 4 DONE, 1 planned)`

### 5.3 Memory-Rotation

Implementierung über `PlanSnapshotRotatingMemoryProvider`:
- Live-Plan-Snapshot wird in der aktuell zu sendenden
  User-Message eingebettet
- In allen vorherigen User-Messages (die mal selbst eine
  Live-Sicht waren) wird der Block zwischen den Tags
  `┌─ LIVE PLAN ───…` und `└──────…` durch einen einzeiligen
  Marker ersetzt:
  `[plan snapshot rotated — see latest below]`
- Permanente Persistenz: die Original-Snapshots werden in
  `MarvinNodeDocument.phaseHistory` mitgeschrieben, damit
  Audits den Verlauf rekonstruieren können

### 5.4 Anweisung im SCOPE-Prompt

```
Before deciding your action, check the PLAN:
- Is your goal already covered by a sibling or cousin node?
  → reply with PROCEED_TO_CONCLUDE pointing to that, or BLOCKED_BY_PROBLEM
    "duplicate of #X.Y".
- Are you a fine-grained branch of an aspect already explored?
  → don't re-decompose; do the work yourself (CALL_RECIPE if needed).
- Are there gaps in the PLAN you should NOT spawn because they are
  someone else's job (e.g. a sibling's territory)?
  → stay in your lane.
```

## 6. CALL_RECIPE Mechanik

Wenn SCOPE oder REFLECT `CALL_RECIPE` emittiert:

1. Engine validiert: `recipeCall.recipe` ∈ `availableRecipes`
   (Recipe-Param-Whitelist). Andernfalls forced REFLECT-Reentry
   mit Fehlerhinweis.
2. **Block: marvin-Recipes via CALL_RECIPE.** Wenn die gerufene
   Recipe selbst `engine: marvin` hat → Reject. Engine setzt
   den nächsten REFLECT-Reentry mit Hint "X is a marvin recipe,
   cannot be called via CALL_RECIPE in v1".
3. Engine spawnt synchron einen Sub-Process mit dem Recipe +
   `recipeCall.steerContent` als Initial-Steer.
4. **Sub-Process bekommt KEINEN Marvin-Postfix.** Er operiert
   im nativen Modus seiner Engine (Ford / Vogon / …).
5. Engine wartet bis Sub-Process CLOSED (DONE/STOPPED/FAILED).
   - DONE → Reply lesen
   - STOPPED/FAILED → Reply lesen + Failure-Marker anhängen,
     Phase routet auf REFLECT
6. Engine liest den letzten ASSISTANT-Text + ParentReport.
7. Engine hängt als USER-Message in der marvin-worker-Memory an:
   ```
   <<< Result of CALL_RECIPE('<recipe>'):
   <reply text, hard-truncated to 8000 chars>
   [truncated; full reply persisted in sub-node #X]
   >>>
   ```
8. Engine triggert nächsten LLM-Turn in Phase REFLECT.

**B2-Schutz** (vom alten Modell übernommen): marvin-worker darf
nicht via CALL_RECIPE die EIGENE laufende Recipe rufen. Plus die
Generalisierung von §6.2: kein Marvin-Recipe via CALL_RECIPE.

## 7. NEEDS_SUBTASKS Mechanik

Wenn ein Knoten in SCOPE, REFLECT oder POST_CHILDREN
`NEEDS_SUBTASKS` emittiert:

1. Engine appended `newTasks` als WORKER-Children unter den
   Knoten (jeder erbt automatisch `availableRecipes` von der
   Parent-Recipe; keine LLM-Wahl pro Child).
2. Knoten geht auf `WAITING`.
3. Marvin's DFS arbeitet die Children pre-order ab (jeder
   durchläuft seine eigene State-Machine).
4. Wenn ALLE Children terminal: Engine triggert POST_CHILDREN-
   Phase des Parents.
5. POST_CHILDREN-LLM bekommt zusätzlich einen
   Children-Results-Block:
   ```
   <<< Child '#2.1' (DONE) — goal: "SMR-Konzepte"
       result: <markdown, max 4000 chars> >>>
   <<< Child '#2.2' (FAILED) — goal: "..."
       failureReason: "..." >>>
   ```

**Tree-Depth-Cap**: NEEDS_SUBTASKS jeglicher Art nur erlaubt
solange aktuelle Tiefe < `params.maxTreeDepth` (Default 5).
Sonst forced PROCEED_TO_CONCLUDE.

## 8. Iteration-Caps zusammengefasst

| Phase | Cap | Bei Cap-Hit |
|---|---|---|
| SCOPE | 1 (kein Loop) | — |
| REFLECT | 3 CALL_RECIPEs | forced PROCEED_TO_CONCLUDE |
| POST_CHILDREN | 1 NEEDS_SUBTASKS-Re-Decompose (Depth-Cap aktiv) | forced PROCEED_TO_CONCLUDE |
| CONCLUDE | 1 initial + 2 Re-Conclude | letzter Candidate akzeptiert |
| VALIDATE | 2 | siehe §4.5 (HARD_FAIL gewinnt) |

**Worst-Case LLM-Calls pro Knoten**: 1 (SCOPE) + 3 (REFLECT) + 1
(POST_CHILDREN) + 3 (CONCLUDE × 1 initial + 2 retries) + 2
(VALIDATE × 2) = **10 Calls**.

**Best-Case** (Worker antwortet sofort): SCOPE → CONCLUDE →
VALIDATE = **3 Calls**.

**Typical** (1 Recipe-Call): SCOPE → REFLECT → CONCLUDE →
VALIDATE = **4 Calls**.

## 9. Phasen-Prompts (Skizze)

System-Prompt von marvin-worker ist statisch (gemeinsamer
Vertrag). Pro Phase liefert die Engine eine **Phase-Steuer-
User-Message** mit:
- Phase-Name + Iteration-Counter
- Live-Plan-Snapshot
- Goal
- Phase-spezifische Frage-Anweisung
- Schema-Hinweis

Vollständiger Lifecycle eines einfachen Knotens:

```
[system] Static contract — phases, JSON schemas, do's and don'ts.

[user]   Goal: <node.goal>
         Available recipes for CALL_RECIPE:
           - web-research: gathers web sources, returns summary
           - analyze: reads files, returns analysis
         <LIVE PLAN snapshot>
         Phase: SCOPE
         Decide your next action. Schema: {phase, action, ...}.

[assistant] {"phase":"SCOPE","action":"CALL_RECIPE",
             "recipeCall":{"recipe":"web-research",
                           "steerContent":"Recherchiere ..."},
             "reason":"need fresh data"}

[user]   <<< Result of CALL_RECIPE('web-research'):
         <reply text> >>>
         <LIVE PLAN snapshot (rotated; previous superseded)>
         Phase: REFLECT (iteration 1/3)
         Is the gathered material sufficient (PROCEED_TO_CONCLUDE)?
         Need another recipe call (CALL_RECIPE)? Or decompose
         (NEEDS_SUBTASKS)? Schema: {phase, action, ...}.

[assistant] {"phase":"REFLECT","action":"PROCEED_TO_CONCLUDE",
             "reason":"sufficient material gathered"}

[user]   <LIVE PLAN snapshot>
         Phase: CONCLUDE
         Synthesize the gathered material into a final Markdown answer.
         Schema: {phase, result, reason}.

[assistant] {"phase":"CONCLUDE","result":"# Bericht\n...",
             "reason":"complete answer ready"}

[user]   Goal: <node.goal>
         Candidate result:
         <result markdown>
         <LIVE PLAN snapshot>
         Phase: VALIDATE (iteration 1/2)
         Critically evaluate: does this answer the goal completely?
         Check length, structure, factual coherence, all required
         aspects. Schema: {phase, verdict, issues, hint, reason}.

[assistant] {"phase":"VALIDATE","verdict":"PASS",
             "reason":"complete and well-structured"}

→ markDone(result), TERMINAL.
```

## 10. Persistenz

### 10.1 MarvinNodeDocument erweitert

```java
class MarvinNodeDocument {
    // ... vorhandene Felder bleiben ...

    /** State-machine cursor — current phase the node is in.
     *  Null/PENDING for never-touched nodes. */
    @Nullable WorkerPhase currentPhase;

    /** Iteration counter for the current REFLECT loop (0..3). */
    int reflectIter;

    /** Iteration counter for the current VALIDATE loop (0..2). */
    int validateIter;

    /** Iteration counter for CONCLUDE retries (0..2). */
    int concludeRetries;

    /** Audit trail — each LLM call's parsed output JSON,
     *  in chronological order. NOT loaded into LLM memory —
     *  only for UI / debugging. */
    List<PhaseIteration> phaseHistory;

    /** When NEEDS_SUBTASKS spawned children. Cleared once
     *  POST_CHILDREN processed them. */
    boolean awaitingPostChildren;
}

record PhaseIteration(
    WorkerPhase phase,
    int iterationIndex,        // within phase (0 for SCOPE etc.)
    String outputJson,         // raw LLM output parsed into a Map and re-serialized
    Instant timestamp,
    String model,              // "provider:modelName" alias
    int promptTokens,
    int completionTokens
) {}
```

### 10.2 Sub-Process-Link für CALL_RECIPE

Pro CALL_RECIPE-Aufruf wird der Sub-Process als Marvin-Sub-Node
NICHT angelegt — der Sub-Process lebt nur in
ThinkProcessDocument. Die Verknüpfung erfolgt über eine
zusätzliche Liste:

```java
/** Sub-process IDs for CALL_RECIPE invocations.
 *  Indexed for reverse-lookup when their ProcessEvent arrives. */
List<String> calledSubProcessIds;
```

Reverse-Lookup: `MarvinNodeRepository.findByCalledSubProcessIdsContaining(...)`.

## 11. Recipe-Konventionen

### 11.1 marvin-worker (`recipes/marvin-worker.yaml`)

Der ALLE-Knoten-default. System-Prompt enthält:
- Identität: "You are a Marvin worker"
- Phasen-Verständnis (5 Phasen erklärt)
- JSON-Schemas pro Phase referenziert
- Plan-Snapshot-Verwendung (siehe §5.4)
- Don'ts: keine TaskKinds erfinden, keine Recipe-Namen
  jenseits der availableRecipes

### 11.2 Recipe für Marvin-Process (`recipes/marvin.yaml`)

Convenience-Recipe für `engine: marvin`. Params:
```yaml
engine: marvin
params:
  model: default:analyze
  maxTreeDepth: 5
  maxTreeNodes: 50          # globaler Hard-Cap, wie bisher
  availableRecipes: []      # leer = nur direkt-arbeiten (kein CALL_RECIPE)
  reflectMaxIterations: 3
  validateMaxIterations: 2
  concludeMaxRetries: 2
```

### 11.3 Spezialwerkzeug-Recipes

Behalten ihr natives System-Prompt (z.B. web-research,
analyze, code-read). Sie werden NIE direkt als
MarvinWORKER-Knoten verwendet — marvin-worker ruft sie
via CALL_RECIPE.

### 11.4 Slart-Marvin-Architect Templates

Templates erzeugen jetzt Marvin-Recipes mit:
- `engine: marvin`
- `params.availableRecipes: [recipe1, recipe2, ...]` (Whitelist)
- `params.maxTreeDepth`, etc.
- `promptPrefix` (Pebble-Template) — wird VOM ROOT-Worker als
  zusätzlicher Goal-Kontext gesehen ("Du sollst X erreichen.
  Vorgehen: ..."). Kein KIND-Block-Boilerplate mehr — der Tree
  wächst dynamisch.

Die 3 Templates werden vereinfacht:
- `research-aggregate-write`: Recipe mit availableRecipes=[web-research],
  Root-Prompt "Recherchiere zu {{ goal }}, dann schreibe Bericht
  nach {{ outputPath }}".
- `doc-driven-chapters`: Recipe mit Root-Prompt "Erstelle Outline,
  dann pro Kapitel via EXPAND_FROM_DOC".
- `decide-with-user-input`: Recipe mit Root-Prompt "Stelle dem
  User N Fragen via NEEDS_USER_INPUT, dann entscheide".

**postActions** bleiben auf Knoten-Ebene möglich — Recipe-Autor
schreibt sie in den Root-Prompt als Anweisung "wenn DONE,
schreibe Result nach <pfad>". marvin-worker emittiert
postActions als Teil des CONCLUDE-Output-JSONs (neues optionales
Feld `postActions`).

## 12. Migrations-Strategie

**Big-Bang.** Kein parallel `MarvinEngineV2`. Alter
`MarvinEngine`-Code wird ersetzt; PLAN- und AGGREGATE-Pfade
gelöscht; `WORKER_SCHEMA_POSTFIX` gelöscht;
`MarvinWorkerOutput`-Klasse gelöscht (durch die neuen
PhaseOutput-Records ersetzt).

**Behalten**:
- MarvinNodeDocument (mit den §10-Erweiterungen)
- MarvinNodeService (mit Anpassungen für phase-history,
  Lookup für CALL_RECIPE-Sub-Process-IDs)
- DocumentExpander (für EXPAND_FROM_DOC)
- MarvinProperties (mit Defaults für die neuen Caps)

**Entfernt**:
- `prompts/marvin-plan.md`, `prompts/marvin-aggregate.md`
- TaskKind PLAN, AGGREGATE
- MarvinEngine.runPlan(), runAggregate()
- MarvinEngine.WORKER_SCHEMA_POSTFIX
- MarvinWorkerOutput, MarvinWorkerOutputParser
- WorkerOutcome

**Recipes auf Disk werden gelöscht** wenn sie auf das alte
Modell setzen; bundled `marvin.yaml` und `marvin-worker.yaml`
werden neu geschrieben.

## 13. Implementation-Schritte (für den Rewrite)

**Phase α — vance-api (1-2h)**
1. Neues Enum `WorkerPhase {SCOPE, REFLECT, POST_CHILDREN, CONCLUDE, VALIDATE}`
2. Neues Enum `ScopeAction`, `ReflectAction`, `PostChildrenAction`,
   `ValidateVerdict`
3. Records: `ScopeOutput`, `ReflectOutput`, `PostChildrenOutput`,
   `ConcludeOutput`, `ValidateOutput`, `RecipeCall`,
   `NewTaskSpec` (mit nur 3 TaskKinds), `UserInputSpec` (bleibt),
   `PhaseIteration`
4. TaskKind: PLAN + AGGREGATE entfernen
5. Lösche MarvinWorkerOutput, WorkerOutcome

**Phase β.1 — PlanSnapshotRenderer (2-3h)**
Pure Logic. Input: List<MarvinNodeDocument> + currentNodeId.
Output: String (≤4000 chars).
- Tree-Build (parentId-Maps)
- Render mit Status / Title / Truncated-Summary
- Mark `[YOU ARE HERE]`
- Pruning bei Größen-Cap

**Phase β.2 — Phase-Parser (2-3h)**
Ein Parser pro Phase. Strikte Pflichtfeld-Checks.
Robust gegen LLM-Phantasie-Felder.

**Phase β.3 — MarvinNodeStateMachine (2-3h)**
Pure Logic. Method `next(currentPhase, output, counters,
treeDepth, maxTreeDepth, caps) → Transition`.
Transitions: Continue(nextPhase, …), Terminal(DONE|FAILED),
SpawnChildren(specs), CallRecipe(spec), AskUserInput(spec).

**Phase β.4 — MarvinEngine.runWorker komplett neu (4-6h)**
- Phase-Loop pro Knoten (synchron oder geyielded je nach
  Phase-Output)
- ChatMemoryProvider mit Plan-Snapshot-Rotation
- CALL_RECIPE-Spawn + Wait + Reply-Append
- POST_CHILDREN-Trigger bei Children-DONE-Event
- PhaseIteration-Persistenz
- postActions-Pipeline (aus dem ConcludeOutput übernommen)

**Phase γ.1 — marvin-worker recipe neu (1h)**
Static System-Prompt mit Phasen-Doku.

**Phase γ.2 — Marvin-Architect Templates anpassen (2-3h)**
3 Templates auf das neue Modell.
Tests in MarvinArchitectTemplateRenderTest umstellen.

**Phase δ.1 — Unit-Tests (3-4h)**
- Parser-Tests
- Renderer-Tests (klein, groß, pruning, [YOU ARE HERE])
- StateMachine-Tests (alle Transitions, Caps)

**Phase δ.2 — ai-test E2E (2-3h)**
End-to-End-Test mit echtem Gemini. Mindestens 1 Test der
einen kompletten Marvin-Run durchläuft (SCOPE → CALL_RECIPE →
REFLECT → CONCLUDE → VALIDATE → DONE) und File-Output prüft.

**Spec-Update marvin-engine.md (1-2h)**
Komplette Neufassung am Ende.

**Total**: 20-30 Stunden. Realistisch ein längerer Tag bis
zwei.

## 14. Was bewusst NICHT in v1

- **Per-Child-Supervisor**: Parent kriegt nach JEDEM Child
  eine Mini-Reflect-Phase. Trickreich richtig zu prompten.
- **Andere Modelle pro Phase**: VALIDATE könnte ein kleineres
  schnelleres Modell nutzen. Engine-Param
  `phaseModels: {validate: "default:fast"}`.
- **Custom Phase-Prompts**: Recipe könnte phasen-spezifische
  System-Prompts überschreiben (z.B. spezialisierter
  VALIDATE-Prompt für Code-Review).
- **Marvin-via-CALL_RECIPE**: in v1 geblockt. v2 könnte
  cross-Marvin-Tiefe limitieren und erlauben.
- **Streaming-Output während CONCLUDE**: heute batch-Reply.
- **NEEDS_USER_INPUT mid-VALIDATE**: heute als HARD_FAIL
  modelliert.

## 15. Diagramm — vollständige State-Machine

```
START
  │
  ▼
SCOPE
  │
  ├──► CALL_RECIPE ──┐
  │                  │ (spawn sub-process,
  │                  │  await, append reply
  │                  │  as USER msg)
  │                  ▼
  │                 REFLECT (iter ≤ 3)
  │                  │
  │                  ├──► CALL_RECIPE ──┘ (next iteration)
  │                  │
  │                  ├──► NEEDS_SUBTASKS ──┐
  │                  │                     │
  │                  ├──► NEEDS_USER_INPUT │  (TERMINAL after USER_INPUT created)
  │                  │                     │
  │                  ├──► BLOCKED_BY_PROBLEM (TERMINAL FAILED)
  │                  │                     │
  │                  └──► PROCEED_TO_CONCLUDE
  │                                        │
  ├──► NEEDS_SUBTASKS ────────────────────►│
  │                                        │
  ├──► NEEDS_USER_INPUT ─► USER_INPUT-child (TERMINAL)
  │                                        │
  ├──► BLOCKED_BY_PROBLEM ─► TERMINAL FAILED
  │                                        │
  └──► PROCEED_TO_CONCLUDE                 │
                                           ▼
                                  ┌────────┴─────────┐
                                  ▼                  ▼
                          [DFS executes children]   CONCLUDE
                                  ▼                  │
                            POST_CHILDREN            ▼
                                  │            VALIDATE (iter ≤ 2)
                                  ├──► NEEDS_SUBTASKS │
                                  │   (bounded by     │
                                  │    tree-depth)    │
                                  ├──► BLOCKED_BY_PROBLEM (TERMINAL FAILED)
                                  │                   │
                                  └──► PROCEED_TO_CONCLUDE
                                                      ├──► PASS ─► DONE (TERMINAL)
                                                      ├──► RETRY_CONCLUDE ─► CONCLUDE
                                                      ├──► NEED_MORE_DATA ─► REFLECT
                                                      │      (if REFLECT-cap ok)
                                                      └──► HARD_FAIL ─► FAILED (TERMINAL)
```
