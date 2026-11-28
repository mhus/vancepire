# Vancetope — Marvin Think Engine

> **Marvin** ist die **deep-think** Engine. Sie baut einen
> dynamischen, persistenten Task-Tree, in dem jeder Knoten ein
> **autonomer marvin-worker** ist. Jeder Knoten durchläuft eine
> deterministische 5-Phasen-State-Machine
> (`SCOPE → REFLECT → POST_CHILDREN → CONCLUDE → VALIDATE`).
> Der Plan IST der Tree — eine separate Plan-Struktur gibt es
> nicht; vor jedem LLM-Call rendert die Engine eine Live-Sicht
> des Baums als Kontext. Brain the size of a planet, and for once
> it's allowed to use it on the actual problem.
>
> Siehe auch: [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [vogon-engine](vogon-engine.md) | [user-interaction](user-interaction.md) | [recipes](recipes.md)

---

## 1. Rolle und Einordnung

Marvin v2 unterscheidet sich strukturell von den anderen Engines:

| Engine | Datenmodell | Charakter |
|---|---|---|
| `arthur` | Chat-History (linear) | Reactive Session-Chat |
| `ford` | Chat-History (linear) | Generalist-Worker, eine Frage → eine Antwort |
| `vogon` | State-Machine + Strategy-State (statisch) | Deterministischer Multi-Phasen-Plan |
| **`marvin`** | **Task-Tree (dynamisch wachsend, Mongo-persistent)** | **Autonome Worker-Knoten mit 5-Phasen-Lifecycle** |

Marvin's Use Cases:

- "Recherchiere Atomkraft und schreib mir einen Bericht" — Root-Worker
  zerlegt selbst nach Aspekten (Historie / Tech / Ökologie), ruft
  `web-research` via CALL_RECIPE, synthetisiert.
- "Analysiere diese 5 PDFs auf Widersprüche" — Worker spawnt
  per-PDF-Children, jeder lädt sein PDF, dann POST_CHILDREN
  synthetisiert.
- "Plane und implementiere Feature X" — Worker zerlegt in
  Anforderungs-Analyse → Entwurf → Tasks pro Komponente.

Was Marvin **nicht** ist:

- Kein Chat-Orchestrator (das ist Arthur)
- Kein State-Machine-Runner mit festen Phasen (das ist Vogon)
- Kein Generalist-Worker mit Tool-Loop (das ist Ford) — Marvin **ruft**
  spezialisierte Recipes via CALL_RECIPE; sie selbst plant,
  reflektiert, validiert.

## 1.1 v1 → v2 Wechsel

Marvin v2 ist eine **komplette Neufassung**. Was sich geändert hat:

| v1 | v2 |
|---|---|
| TaskKinds: PLAN, WORKER, EXPAND_FROM_DOC, USER_INPUT, AGGREGATE | TaskKinds: WORKER, EXPAND_FROM_DOC, USER_INPUT |
| PLAN-Knoten dekomponiert den ganzen Plan vorne | Root ist ein WORKER, der Plan wächst successiv |
| AGGREGATE-Knoten synthetisiert Geschwister | POST_CHILDREN-Phase des Parents synthetisiert |
| `WORKER_SCHEMA_POSTFIX` auf alle Worker | Phase-Schemas pro LLM-Call; Spezial-Recipes unverändert |
| `allowedSubTaskRecipes` / `recipesOnlyViaExpand` | `availableRecipes` (CALL_RECIPE-Whitelist) |
| Statischer Plan in JSON-Schemata, KIND-Blocks in Prompts | Dynamischer Plan-Snapshot als Live-View, kein KIND-Boilerplate |

Auslöser des Rewrites war eine wiederkehrende Live-Beobachtung
(2026-05-24): spezialisierte Worker (web-research, analyze, …)
denen der Marvin-Output-Contract angehängt war, wählten
reproduzierbar `NEEDS_SUBTASKS` als bequemen Ausweg, statt das
fachliche Mandat durchzuziehen. Eine LLM-Persönlichkeit kann
nicht zuverlässig "fachlicher Worker + Routing-Entscheider" in
einer Antwort sein. Die Trennung in **marvin-worker** (Orchestrator)
+ **CALL_RECIPE** (spezialisierte Worker im nativen Modus) löst
das strukturell.

## 2. Datenmodell

### 2.1 Engine-State

Marvin lebt **außerhalb** des `ThinkProcessDocument`. Der Process
trägt Standard-Felder + `engineParams`. Der eigentliche Tree liegt
in einer separaten Collection.

```java
// vance-shared/src/main/java/de/mhus/vance/shared/marvin/MarvinNodeDocument.java
@Document(collection = "marvin_nodes")
public class MarvinNodeDocument {
    @Id String id;
    String tenantId;
    String processId;                      // Marvin's ThinkProcess id
    @Nullable String parentId;             // null for root
    int position;                          // sort order among siblings
    String goal;                           // what this node should achieve
    TaskKind taskKind;                     // WORKER | EXPAND_FROM_DOC | USER_INPUT
    Map<String, Object> taskSpec;          // kind-specific spec
    NodeStatus status;                     // PENDING | RUNNING | WAITING | DONE | FAILED | SKIPPED
    Map<String, Object> artifacts;         // result, summary, partialResult, recipeReplies
    @Nullable String failureReason;
    @Nullable String spawnedProcessId;     // for legacy reverse-lookup
    @Nullable String inboxItemId;          // USER_INPUT → inbox-item id

    // ───── State-machine cursor ─────
    @Nullable WorkerPhase currentPhase;    // SCOPE | REFLECT | POST_CHILDREN | CONCLUDE | VALIDATE
    int reflectIter;                       // 0..3
    int validateIter;                      // 0..2
    int concludeRetries;                   // 0..2
    boolean awaitingPostChildren;          // children-fanout in flight
    @Nullable String candidateResult;      // CONCLUDE candidate, awaiting VALIDATE
    List<String> calledSubProcessIds;      // CALL_RECIPE sub-processes
    List<PhaseIteration> phaseHistory;     // audit trail
}
```

`MarvinNodeService` ist der einzige Zugang zur Collection.
Indexe: `(processId, status, position)`, `(processId, parentId,
position)`, `spawnedProcessId`, `inboxItemId`,
`calledSubProcessIds` (sparse).

### 2.2 TaskKind (vance-api)

```java
public enum TaskKind {
    WORKER,           // marvin-worker mit 5-Phasen-Lifecycle
    EXPAND_FROM_DOC,  // deterministische Fanout aus list/tree/records-Document
    USER_INPUT        // Inbox-Item Wait-Point
}
```

PLAN und AGGREGATE aus v1 sind ersatzlos entfernt — der Root ist
ein WORKER, POST_CHILDREN ersetzt AGGREGATE.

### 2.3 Phasen-Records (vance-api)

Fünf Records, einer pro Phase. Alle non-null-by-default
(JSpecify) mit explizit nullable Feldern:

- `ScopeOutput(action, recipeCall, newTasks, userInput, problem, reason)`
- `ReflectOutput(action, recipeCall, newTasks, userInput, problem, reason)`
- `PostChildrenOutput(action, newTasks, problem, reason)`
- `ConcludeOutput(result, postActions, reason)`
- `ValidateOutput(verdict, issues, hint, reason)`

Plus Action-Enums: `ScopeAction`, `ReflectAction`,
`PostChildrenAction`, `ValidateVerdict`.

Plus Helper-Records: `RecipeCall`, `NewTaskSpec`, `UserInputSpec`,
`PostActionSpec`, `PhaseIteration`.

## 3. Lifecycle

`MarvinEngine` implementiert `ThinkEngine`. Lebenszyklus:

```
start  → createRoot(WORKER) + scheduleTurn
runTurn → drainPending → findNextActionableNode → executeNode → idle
steer  → scheduleTurn  (Marvin async, kein synchroner Reply)
stop   → closeProcess(STOPPED)
```

**Wichtig**: Marvin's `asyncSteer() = true`. Parent-Engines (Arthur,
Vogon) blockieren NICHT auf einem Marvin-`process_steer` — sie
queuen den Input und warten auf den DONE-ProcessEvent.

## 4. Node-Status Transitionen

```
PENDING ──→ RUNNING ──(sync done)──→ DONE
              │
              ├──(NEEDS_SUBTASKS)──→ DONE  (awaitingPostChildren=true; DFS-transparent)
              │                       │
              │                       └─(children all terminal, sweeper resurrects)──→
              │                          PENDING (phase=POST_CHILDREN) → RUNNING
              │
              ├──(NEEDS_USER_INPUT)─→ DONE (after USER_INPUT sibling created; sibling holds WAITING)
              │
              ├──(BLOCKED_BY_PROBLEM / HARD_FAIL / parse error)──→ FAILED
              │
              └──(idle / replan)──→ SKIPPED
```

WORKER-Knoten gehen direkt von PENDING → RUNNING; während des
Phase-Loops bleiben sie RUNNING.

**Wichtig — keine WAITING-Phase für NEEDS_SUBTASKS-Parents.**
Nach NEEDS_SUBTASKS markiert die Engine den Parent als DONE mit
`awaitingPostChildren=true`. DONE ist DFS-transparent — der
Walker steigt in die frisch gespawnten Children ab. Sobald alle
Children terminal sind, setzt der `reactivatePostChildrenParents`-
Sweeper am Top jedes runTurn den Parent zurück auf
`PENDING + currentPhase=POST_CHILDREN`. Der nächste DFS-Pick
treibt ihn dann durch POST_CHILDREN → CONCLUDE → VALIDATE.

WAITING gibt es nur noch für `USER_INPUT`-Knoten (Inbox-Item
spawned, wartet auf Antwort).

## 5. Die fünf Phasen

Jeder WORKER-Knoten durchläuft diese Phasen in genau dieser
Reihenfolge mit harten Iteration-Caps. Phasen-Outputs sind
JSON-Objekte mit phasen-spezifischen Schemas.

```
       ┌─────────┐
       │  SCOPE  │  ← was ist zu tun?
       └────┬────┘
            │
   ┌────────┼─────────┬─────────────┬──────────────┐
   ▼        ▼         ▼             ▼              ▼
 CALL_     PROCEED  NEEDS_       NEEDS_         BLOCKED_
 RECIPE    TO_      SUBTASKS     USER_INPUT     BY_PROBLEM
   │       CONCLUDE                                (TERMINAL)
   │         │         │             │
   │         │         ▼             ▼
   │         │   [children          USER_INPUT
   │         │    execute]          sibling (TERMINAL)
   │         │         │
   │         │         ▼
   │         │   POST_CHILDREN
   │         │         │
   │         │   ┌─────┴────┬────────────┐
   │         │   ▼          ▼            ▼
   │         │  PROCEED   NEEDS_       BLOCKED_
   │         │  TO_       SUBTASKS    BY_PROBLEM
   │         │  CONCLUDE  (bounded     (TERMINAL)
   │         │            by depth)
   │         │   │          │
   │         │   │          └─→ another level
   │         │   ▼
   │         ▼   ▼
   ▼      CONCLUDE
 REFLECT     │
 (iter ≤ 3)  ▼
   │      VALIDATE (iter ≤ 2)
   │         │
   │   ┌─────┼────────────┬──────────┐
   │   ▼     ▼            ▼          ▼
   │  PASS  RETRY_      NEED_     HARD_
   │   │    CONCLUDE   MORE_      FAIL
   │   ▼      │        DATA       (TERMINAL)
   │  DONE  back to    │
   │       CONCLUDE   back to
   │                  REFLECT (if cap left)
   └──── (CALL_RECIPE next iteration)
```

### 5.1 SCOPE — initial decision

Erster LLM-Call. Sieht: Goal, availableRecipes-Liste, Live-Plan-
Snapshot. Entscheidet sofort die Anfangsbewegung.

**Output**:
```json
{"action": "CALL_RECIPE" | "PROCEED_TO_CONCLUDE" | "NEEDS_SUBTASKS"
         | "NEEDS_USER_INPUT" | "BLOCKED_BY_PROBLEM",
 "recipeCall":  {"recipe": "...", "steerContent": "..."},
 "newTasks":    [{"goal":"...","taskKind":"WORKER","taskSpec":{}}],
 "userInput":   {"type":"DECISION","title":"...","body":"..."},
 "problem":     "<short>",
 "reason":      "<one-line>"}
```

### 5.2 REFLECT — post-CALL_RECIPE evaluation

Erreicht über CALL_RECIPE. Cap: **3 Iterationen pro Knoten**.
Sieht Goal + Plan + bisherige Recipe-Replies (jeweils
`<<< Result of CALL_RECIPE('...'): … >>>`-Blöcke).

Die Reply-Blöcke stehen ab dem ersten CALL_RECIPE in **jeder** Phasen-
Nachricht, nicht nur hier — auch CONCLUDE und VALIDATE brauchen das
Material (sonst synthesiert der Kandidat ohne Belege und der Validator
prüft gegen nichts). Grund: die Phase-Turns sind memoryless
(`[system, user]`, keine History) — das Payload ist alles, was der Worker
sieht. Persistieren allein genügt nicht: das Ergebnis muss in
`buildPhaseUserMessage` gerendert werden.

Schema identisch zu SCOPE (gleiche Actions). Bei Cap-Erschöpfung
(3 CALL_RECIPEs schon gelaufen) → forced PROCEED_TO_CONCLUDE.

### 5.3 POST_CHILDREN — children-fanout synthesis

Erreicht nach NEEDS_SUBTASKS, sobald **alle** Children terminal.
Sieht Plan-Snapshot + expliziten Children-Results-Block.

**Output**:
```json
{"action": "PROCEED_TO_CONCLUDE" | "NEEDS_SUBTASKS" | "BLOCKED_BY_PROBLEM",
 "newTasks": [...],
 "problem":  "...",
 "reason":   "..."}
```

NEEDS_SUBTASKS hier nur erlaubt wenn Tree-Tiefe < `maxTreeDepth`
(default 5). Sonst forced PROCEED_TO_CONCLUDE.

### 5.4 CONCLUDE — final answer

Synthese-Phase. Produziert den Kandidaten-Result + optionale
engine-side postActions.

**Output**:
```json
{"result":     "<vollständige Markdown-Antwort>",
 "postActions": [{"tool":"doc_write",
                  "args":{"path":"...","kind":"text","content":"{{ node.result }}"}}],
 "reason":     "..."}
```

CONCLUDE darf bis zu **2 Retries** durchlaufen (RETRY_CONCLUDE-
Verdict aus VALIDATE).

### 5.5 VALIDATE — critical review

Frischer LLM-Call mit kritischem Prompt. Sieht Goal + Candidate-
Result + Plan-Snapshot. Cap: **2 Iterationen pro Knoten**.

**Output**:
```json
{"verdict": "PASS" | "RETRY_CONCLUDE" | "NEED_MORE_DATA" | "HARD_FAIL",
 "issues":  ["<problem 1>", "<problem 2>"],
 "hint":    "<what to improve>",
 "reason":  "..."}
```

**Verdict-Routing**:
- `PASS` → markDone(candidate) + runPostActions → TERMINAL DONE
- `RETRY_CONCLUDE` → zurück zu CONCLUDE; `issues`+`hint` als
  Memory-Hint. Wenn `concludeRetries` < 2.
- `NEED_MORE_DATA` → zurück zu REFLECT mit `hint`. Wenn
  `reflectIter` < cap.
- `HARD_FAIL` → markFailed → TERMINAL FAILED. **HARD_FAIL gewinnt
  gegen Cap-Forced-DONE** — bei iter 2 mit HARD_FAIL bleibt es
  FAILED.

Bei `validateIter` >= cap: forced markDone(letzter Candidate) +
Audit-Warning.

### 5.6 Iteration-Cap-Übersicht

| Phase | Cap | Bei Cap-Hit |
|---|---|---|
| SCOPE | 1 | — |
| REFLECT | 3 CALL_RECIPEs | forced PROCEED_TO_CONCLUDE |
| POST_CHILDREN | 1 + (tree-depth bounded NEEDS_SUBTASKS) | forced PROCEED_TO_CONCLUDE |
| CONCLUDE | 1 initial + 2 Re-Conclude | letzter Candidate akzeptiert |
| VALIDATE | 2 | siehe §5.5 |

**Worst-Case LLM-Calls pro Knoten**: 1+3+1+3+2 = **10 Calls**.
**Best-Case**: 1+1+1 = **3 Calls** (SCOPE→CONCLUDE→VALIDATE PASS).
**Typical**: 1+1+1+1 = **4 Calls** (mit 1 Recipe-Call).

## 6. Plan-Snapshot — der dynamische Plan

Der **Tree IST der Plan**. Es gibt keine separate Plan-Datenstruktur.
Vor jedem LLM-Call rendert `PlanSnapshotRenderer` (vance-brain)
eine kompakte Text-Sicht aus den Mongo-Knoten.

### 6.1 Render-Format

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
└─ end of plan ───────────────────────────────────────────────────
```

- Zeile pro Knoten: `<path> (<status>) — <title>`
- Bei DONE: zusätzlich `└ <truncated summary, max 200 chars>`
- Aktueller Knoten: `[YOU ARE HERE]`
- Hard-Cap: **4000 chars insgesamt**

### 6.2 Pruning bei großen Trees

Wenn der volle Render > 4000 chars wäre, prune so:
1. Pfad-zur-Wurzel: voll
2. Direkte Geschwister: voll mit Summary
3. Eigene Children: voll mit Summary
4. Ferne Äste: `#3.2 (+ 5 subtasks, 4 DONE, 1 planned)`

### 6.3 Memory-Rotation

Plan-Snapshots sind **flüchtig**. Die `MarvinEngine` baut die
LLM-Memory pro Call frisch zusammen aus:
- System-Prompt (statischer marvin-worker-System-Prompt)
- Phase-Steuer-User-Message **mit aktuellem Plan-Snapshot
  eingebettet**

Bisherige Reasoning-Turns (Assistant-Antworten, Recipe-Replies)
bleiben in der persistenten Chat-History; sie werden nicht
zwischen Turns mit veralteten Plan-Snapshots gepatched.

### 6.4 SCOPE-Prompt-Anweisung für den Plan

Im System-Prompt steht explizit:

```
Before deciding your action, check the PLAN:
- Is your goal already covered by a sibling or cousin node?
  → reply with PROCEED_TO_CONCLUDE pointing to that, or
    BLOCKED_BY_PROBLEM "duplicate of #X.Y".
- Are you a fine-grained branch of an aspect already explored?
  → don't re-decompose; do the work yourself.
- Are there gaps in the PLAN you should NOT spawn because they
  belong to a sibling? → stay in your lane.
```

## 7. CALL_RECIPE Mechanik

Der wichtigste Routing-Mechanismus. Ablauf bei SCOPE oder REFLECT
`CALL_RECIPE`:

1. Engine validiert: `recipeCall.recipe` ∈ `params.availableRecipes`.
   Sonst Failure-Marker im Reply.
2. **Block: marvin-via-CALL_RECIPE**. Wenn die gerufene Recipe
   `engine: marvin` hat → Reject. Verhindert unbounded
   Cross-Marvin-Nesting in v1.
3. **Block: Self-Recursion**. Wenn die gerufene Recipe identisch
   zur laufenden Marvin-Recipe ist → Reject.
4. Engine spawnt synchron einen Sub-Process mit `recipeCall.recipe`
   und `recipeCall.steerContent` als Initial-Steer.
5. **Spezial-Recipes laufen im nativen Modus** — der Marvin-Phase-
   Contract wird NICHT layered on top.
6. Engine wartet bis Sub-Process CLOSED (DONE/STOPPED/FAILED).
7. Engine liest den letzten Assistant-Text, hängt als
   USER-Message in marvin-worker's Memory an (hard-truncated bei
   `recipeReplyTruncateChars`, default 8000):

```
<<< Result of CALL_RECIPE('web-research'):
<reply text>
[truncated; full reply persisted in sub-process history]
>>>
```

8. Engine triggert nächsten LLM-Turn in Phase REFLECT.

## 8. NEEDS_SUBTASKS Mechanik

Bei SCOPE / REFLECT / POST_CHILDREN `NEEDS_SUBTASKS`:

1. Engine appended `newTasks` als WORKER-Children (oder
   EXPAND_FROM_DOC, USER_INPUT) unter den Knoten.
2. Knoten wird **DONE** markiert mit `awaitingPostChildren=true`
   und `artifacts.spawnedChildren=<count>`. DONE ist
   DFS-transparent — der Walker steigt in die Children ab.
   (Würde der Knoten auf WAITING gesetzt, würde der DFS
   blockieren und die Children nie erreichen — siehe §4.)
3. Marvin's DFS arbeitet Children pre-order ab. Jeder Child
   durchläuft seine eigene 5-Phasen-State-Machine.
4. Am Top jedes `runTurn` läuft `reactivatePostChildrenParents`:
   findet DONE-Knoten mit `awaitingPostChildren=true` deren
   Children alle terminal sind, setzt sie zurück auf
   `PENDING + currentPhase=POST_CHILDREN`, löscht das Flag.
5. Der nächste DFS-Pick treibt den re-aktivierten Parent durch
   POST_CHILDREN → CONCLUDE → VALIDATE → DONE.

**Tree-Depth-Cap**: NEEDS_SUBTASKS aus POST_CHILDREN nur erlaubt
wenn aktuelle Tiefe < `maxTreeDepth`. Sonst forced
PROCEED_TO_CONCLUDE.

## 9. NEEDS_USER_INPUT Mechanik

Bei SCOPE / REFLECT `NEEDS_USER_INPUT`:

1. Engine fügt einen `USER_INPUT`-Knoten als Geschwister direkt
   nach dem aktuellen Knoten ein (`insertSiblingAfter`).
2. Aktueller Knoten geht DONE mit `artifacts.awaitingUserInputNode`.
3. Der `USER_INPUT`-Knoten geht im nächsten runTurn auf RUNNING
   (`runUserInput`), erstellt das Inbox-Item, parkt in WAITING.
4. Wenn die User-Antwort eintrifft (`InboxAnswer`-Event), schließt
   `handleInboxAnswer` den Knoten DONE.
5. Marvin's DFS läuft weiter durch den Baum.

## 10. EXPAND_FROM_DOC

Unverändert zu v1. Deterministisches Fanout aus einem
`list`/`tree`/`records`-Document. `DocumentExpander` liest das
Document, iteriert die Items, spawnt pro Item ein Child gemäß
`childTemplate` mit `{{ item.text }}` / `{{ record.<field> }}`-
Substitution. Kein LLM-Call.

`taskSpec`:
```json
{"documentRef": {"path": "essays/outline.md"},
 "treeMode": "FLAT" | "RECURSIVE",
 "childTemplate": {
   "taskKind": "WORKER",
   "goal": "Schreibe Kapitel: {{ item.text }}",
   "taskSpec": {
     "postActions": [{"tool":"doc_write", "...": "..."}]
   }
 }}
```

## 11. postActions (engine-side persistence)

Worker emittiert `postActions` als Teil der CONCLUDE-Output.
Engine führt sie **deterministisch** nach VALIDATE PASS aus —
kein LLM-Tool-Call, keine Hallucination-Risiken.

**Supported tools (v1)**:
- `doc_write` — kanonisch, upsert by path (find → update, else create).
  Required: `path`, `kind`, `content`. Siehe `MarvinEngine.execDocCreate`.

**Argumente**:
- `path` (string, required) — project-relative
- `kind` (string, required) — Document-Kind; `"text"` für Freitext-Outputs
- `content` (string, required) — body to write
- `title` (string, optional)

**Pebble-Render-Context**:
- `{{ node.result }}` — Worker's CONCLUDE-Result
- `{{ node.goal }}`
- `{{ node.summary }}` (fallback)
- `{{ process.goal }}` — root process goal
- `{{ process.id }}`
- `| slug` filter — URL-safe slug

**Reservierte Pfad-Prefixe** (Engine-owned, dürfen NIE
geschrieben werden): `recipes/`, `_user/`, `_vance/`, `_slart/`,
`_tenant/`, `_zaphod-drafts/`, `_vogon-drafts/`, `_marvin-drafts/`.

## 12. ParentReport (summarizeForParent)

Wenn Marvin als Child-Process läuft (typisch: Arthur spawnt
Marvin via `process_spawn`), berichtet sie nach `DONE` an den
Parent:

1. Primary: Root-WORKER's `artifacts.result` (das ist die finale
   CONCLUDE-Antwort).
2. Fallback: Concatenation der Root-Children-Results mit Header
   `N of M succeeded`.

Plus `payload`-Metadaten (rootNodeId, nodeCount, failedChildren).

## 13. Recipe-Konventionen

### 13.1 marvin-worker (`recipes/marvin-worker.yaml`)

Der einzige Worker-Recipe — die Engine selbst kennt seinen Namen
als `WORKER_RECIPE_NAME` und nutzt ihn implizit. System-Prompt
liegt unter `prompts/marvin-worker-system.md` (Document-Cascade).

### 13.2 Recipe für Marvin-Process (`recipes/marvin.yaml`)

Convenience-Recipe für `engine: marvin` ohne weitere Konfiguration:

```yaml
engine: marvin
params:
  model: default:analyze
  availableRecipes: []      # leer = nur direkt-arbeiten
  maxTreeNodes: 200
  maxTreeDepth: 5
  reflectMaxIterations: 3
  validateMaxIterations: 2
  concludeMaxRetries: 2
```

### 13.3 Spezialwerkzeug-Recipes

`web-research`, `analyze`, `code-read`, etc. behalten ihren
nativen System-Prompt. Sie werden NIE direkt als Marvin-WORKER-
Knoten verwendet — marvin-worker ruft sie via CALL_RECIPE.

### 13.4 Slart-Marvin-Architect

Generiert Marvin-Recipes mit:
- `engine: marvin`
- `params.availableRecipes: [recipe1, ...]`
- `promptPrefix` — narrative Goal-Steuerung (Pebble-Template)
- Optional: `maxTreeDepth`, Iteration-Caps

Drei Templates (`research-aggregate-write`, `doc-driven-chapters`,
`decide-with-user-input`) decken die häufigsten Patterns ab. Details
in `vance-brain/.../slartibartfast/architect/MarvinArchitect.java`.

## 14. Engine-Params (`params:`)

| Param | Default | Beschreibung |
|---|---|---|
| `model` | `default:analyze` | LLM-Modell-Alias |
| `availableRecipes` | `[]` | Whitelist für CALL_RECIPE |
| `maxTreeNodes` | 200 | Globaler Tree-Size-Cap |
| `maxTreeDepth` | 5 | NEEDS_SUBTASKS-Tiefen-Cap |
| `reflectMaxIterations` | 3 | REFLECT-Loop-Cap pro Knoten |
| `validateMaxIterations` | 2 | VALIDATE-Loop-Cap pro Knoten |
| `concludeMaxRetries` | 2 | CONCLUDE-Retry-Cap pro Knoten |
| `parseCorrectionMax` | 2 | Parse-Fehler-Korrektur-Loop pro Phasen-Call (siehe §17) |
| `defaultExecutionMode` | (kind-default) | SEQUENTIAL/PARALLEL für DFS |
| `defaultExecutionModePerKind` | — | Per-TaskKind override |
| `sessionMode` | `false` | Schaltet die Chat-Identität frei (§20) — der Tree-Walk bleibt unverändert |

## 15. Persistenz / Audit

### 15.1 PhaseHistory

Jeder LLM-Call legt einen Eintrag in `node.phaseHistory` ab:

```java
record PhaseIteration(
    WorkerPhase phase,
    int iterationIndex,
    String outputJson,       // parsed output, JSON-serialised
    String model,            // "provider:modelName" alias
    @Nullable Integer promptTokens,
    @Nullable Integer completionTokens,
    Instant timestamp)
```

Nicht in LLM-Memory eingeblendet — nur für UI/Audit/Replay.

### 15.2 CalledSubProcessIds

Bei CALL_RECIPE wird die Sub-Process-Id auf
`node.calledSubProcessIds` angehängt. Reverse-Lookup via
`MarvinNodeRepository.findByCalledSubProcessIdsContaining`.

### 15.3 Draft-Persistenz (`_marvin-drafts/`)

Jeder WORKER-Knoten der VALIDATE PASS (oder Cap-Forced-DONE) mit
substantiellem `result` durchläuft, schreibt automatisch eine
Markdown-Datei unter:

```
_marvin-drafts/<processId>/<position-path>__<slug>.md
```

`position-path` ist der bindestrich-getrennte Pfad der Positionen
von der Wurzel zum Knoten (z.B. `0-1-2` = Root.child[1].child[2]).
`slug` ist die slug-Version des Knoten-Goals (URL-safe, max 60 chars).

Inhalt: YAML-Front-Matter mit Knoten-Metadaten (`nodeId`, `taskKind`,
`status`, `currentPhase`, Iteration-Counter, `completedAt`,
`phaseHistory`-Übersicht) + raw Markdown-Result.

Deterministisch, engine-side, kein LLM-Tool-Call. Failures werden
geloggt und ignoriert — Drafts brechen die Engine nicht.

Verwendung: Audit & Debugging — ein Operator kann jeden
Zwischenstand inspizieren, ohne in Mongo / Chat-Logs zu graben.

### 15.4 Chat-History

Engine schreibt CALL_RECIPE-Replies auch als USER-Messages in
die normale Chat-History (`ChatMessageService.append`) — beste
Effort, Inspector-/Web-UI-Sichtbarkeit. Failures werden geloggt
und ignoriert (die Quelle der Wahrheit bleibt
`node.artifacts.recipeReplies`).

## 16. Plan-Snapshot zu Progress-Channel

Am Ende jedes runTurn pusht `emitPlanSnapshot` einen
`PlanPayload` an den User-Progress-Side-Channel (siehe
`user-progress-channel.md`). Die Web-UI rendert daraus den Tree
live. Format: `PlanNode`-Records mit `id`, `kind`, `title`,
`status`, `meta.phase`, `meta.failureReason`, `children`.

## 17. Failure-Modi und Limits

| Failure | Erkennung | Wirkung |
|---|---|---|
| Phase-Parser-Error | invalides JSON / fehlende Pflichtfelder / unbekannter Enum-Token (z.B. `NEEDS_MORE_DATA` statt `NEED_MORE_DATA`) | Korrektur-Loop: Fehler an das LLM zurück, Retry bis `parseCorrectionMax` (wie `StructuredActionEngine` bei malformed JSON); erst danach Knoten FAILED mit Parse-Fehler |
| BLOCKED_BY_PROBLEM | LLM emittiert in SCOPE/REFLECT/POST_CHILDREN | Knoten FAILED mit `problem` |
| HARD_FAIL (VALIDATE) | LLM-Critique | Knoten FAILED |
| Cap-Erschöpft (REFLECT/CONCLUDE) | Counter erreicht Cap | Forced PROCEED_TO_CONCLUDE / forced markDone |
| Cap-Erschöpft (VALIDATE) | Counter erreicht Cap | Forced markDone + Audit-Warning |
| `maxTreeNodes` überschritten | runTurn-Check | Knoten FAILED, finalizeIdle |
| `maxTreeDepth` erreicht | POST_CHILDREN-Check | Forced PROCEED_TO_CONCLUDE |
| CALL_RECIPE auf unbekanntes Recipe | RecipeResolver-Lookup | Failure-Marker im Reply, REFLECT bewertet |
| CALL_RECIPE auf marvin-Recipe | Engine-Check | Failure-Marker, REFLECT bewertet |
| Self-Recursion (gleiche Recipe) | Engine-Check | Failure-Marker, REFLECT bewertet |
| Sub-Process FAILED/STOPPED | ProcessEvent | Failure-Marker im Reply, REFLECT bewertet |

## 18. Was bewusst NICHT in v1 enthalten ist

- **Per-Child-Supervisor**: Parent kriegt nach JEDEM Child eine
  Mini-Reflect-Phase. Trickreich richtig zu prompten.
- **Andere Modelle pro Phase**: VALIDATE könnte ein kleineres
  schnelleres Modell nutzen. Engine-Param
  `phaseModels: {validate: "default:fast"}`.
- **Custom Phase-Prompts**: Recipe könnte phasen-spezifische
  System-Prompts überschreiben.
- **Marvin-via-CALL_RECIPE**: blocked. v2 könnte Cross-Marvin-
  Tiefe limitieren und erlauben.
- **Streaming-Output während CONCLUDE**: heute batch-Reply.
- **NEEDS_USER_INPUT mid-VALIDATE**: heute als HARD_FAIL
  modelliert.

## 19. Beispielablauf

Goal: "Recherchiere zu Atomkraft und schreibe einen Bericht."
Recipe: `params.availableRecipes: [web-research]`.

```
Tick 1 (root WORKER, Phase SCOPE):
  LLM sieht: Goal, [web-research] verfügbar, Plan-Snapshot (Root running).
  Output: action=CALL_RECIPE, recipeCall={web-research, "Recherchiere Atomkraft Historie"}
  → Engine spawnt web-research-Sub-Process.

Tick 2 (root WORKER, Phase REFLECT iter 1/3):
  LLM sieht: Goal, Plan, "<<< Result of CALL_RECIPE('web-research'): ... >>>".
  Output: action=CALL_RECIPE, recipeCall={web-research, "Recherchiere Tech-Stand"}.
  → Sub-Process #2.

Tick 3 (root WORKER, Phase REFLECT iter 2/3):
  LLM sieht: Goal, Plan, 2 Recipe-Replies.
  Output: action=PROCEED_TO_CONCLUDE, reason="sufficient material".

Tick 4 (root WORKER, Phase CONCLUDE):
  LLM sieht: Goal, Plan, 2 Recipe-Replies (in chat history).
  Output: result="# Atomkraft-Bericht\n...",
          postActions=[{doc_write, path="research/atomkraft/report.md",
                         kind="text", content="{{ node.result }}"}].

Tick 5 (root WORKER, Phase VALIDATE iter 1/2):
  LLM sieht: Goal, Plan, Candidate.
  Output: verdict=PASS, reason="complete and well-structured".

→ markDone(result), runPostActions(write file), Node TERMINAL DONE.
→ Tree terminal → process CLOSED.
→ Parent (Arthur) bekommt ParentReport mit dem Bericht-Text.
```

5 LLM-Calls total, 2 Recipe-Calls, ein File geschrieben. Worker
hat im Plan-Snapshot keine Geschwister gesehen → wusste, dass er
alleine zuständig ist.

## 20. Session Mode — die Chat-Identität

Vorbild Vogon §6 (und davor Hactar): mit `params.sessionMode: true`
bleibt der Tree-Walk unverändert, aber Marvin bekommt zusätzlich eine
Chat-Identität — `MarvinSessionLoop`, eine Ford-adaptierte Agenten-Schleife
über der Knoten-Maschine. Der Nutzer spricht im Chat **mit dem Supervisor
des Deep-Think-Run**, nicht mit einem Knoten: Die Identität startet und
stoppt Runs, relayt offene Inbox-Fragen, erzählt das Terminal-Ergebnis
und nimmt das nächste Goal entgegen. Plan, Standort und Verfassung:

- **Spawn-Form ist der Parent** (Entscheidung F1): ein Spawn ohne
  Parent = Chat-Form (persistiert als `engineParams.chatIdentity: true`) —
  überlebt Run-Terminals, das Terminal-Ergebnis wird im Chat erzählt, das
  nächste Goal kommt per `marvin_start`. Ein Spawn MIT Parent behält den
  headless-Result-Vertrag (REPLY an den Parent, `closeProcess(DONE)`) und
  wird lediglich mid-run steerbar.
- **Turn-Gabel** (F3): ein drain mit Chat-Input geht an die Identität —
  der Tree-Schritt überspringt diesen Turn (Tools der Identität greifen
  vor: `marvin_stop`, neues Goal); alles andere ist der normale Walk. Der
  Walk selbst ist geteilt (`walkTreeStep`), headless bleibt byte-identisch.
- **`[tree]`-Notizen** (F3): Baum-Events (Child DONE/FAILED, offene
  Fragen, Terminal) sind nur der Weck-Trigger — der Loop schreibt die
  dauerhafte Kopie als `[tree]`-Notiz in die Chat-History. Ein Agent-Turn,
  das an einem LLM-Fehler scheitert, verliert das Ergebnis damit nicht
  (`process_history_text`-Forensik).
- **Terminal-Narration statt Close** (F4): Chat-Form-Tree wird
  terminal → kein `closeProcess(DONE)`, sondern ein Weck-Event mit dem
  vollen `summarizeForParent`-Ergebnis; die Identität erzählt es im Chat,
  der Prozess parkt IDLE. Idempotent über den `claimFinalReplyEmission`-
  Latch (Headless-Pfad nutzt denselben), `marvin_start` re-armt ihn für
  den nächsten Run (`resetFinalReplyEmission`).
- **Relay-only bei Inbox-Fragen** (F6): parkt ein Knoten auf
  NEEDS_USER_INPUT, weckt die Engine die Identität einmal pro Frage
  (Node-Flag `chatRelayEmitted`, persistiert) — die Identität sagt dem
  Nutzer, was gefragt wird; beantwortet wird über das Inbox-Formular.
  Die Identität hat kein Tool, das die Antwort schreiben könnte, und der
  Status-Block listet offene Fragen in jedem Turn (Re-Assert).
- **Folge-Lauf-Regel**: der Tree liest NUR das Goal — seine Phasen sind
  memoryless und ein Chat-Prozess hat keinen Parent, dessen History
  `inheritContext` lesen könnte. `marvin_start` verlangt deshalb ein
  selbst-enthaltendes Goal; baut der Nutzer auf einem früheren Run auf,
  destilliert die Identität deren Erkenntnisse ins neue Goal.
- **Ein Run pro Prozess** (F2): `marvin_start` verweigert bei lebendem
  Tree; nach einem Terminal ist der Restart frei — der alte (terminale)
  Tree wird gelöscht (ein Root pro Prozess hält jede Node-Query eindeutig),
  das Ergebnis lebt als `[tree]`-Notizen + Narration weiter.
  `marvin_stop` markiert RUNNING/WAITING FAILED / PENDING SKIPPED, stoppt
  gespawnte CALL_RECIPE-Prozesse und löst offene Inbox-Fragen UNDECIDABLE
  auf — Partial bleibt Partial.

**TodoList-Projektion** (F8): `updateTreeTodos` projiziert den Tree in
die Prozess-TodoList — Item-ID = Node-ID, offene Frontier zuerst, Cap 12,
FAILED → COMPLETED (TodoStatus kennt kein Failed, Zaphod-Konvention).
Modus-unabhängig: der Run-View zeigt headless wie session dieselbe
Frontier. Hook ist das runTurn-finally neben dem Plan-Snapshot.

**Tools der Identität** (rollen-gegated auf `roles() = ["marvin"]`):
`marvin_start` (Goal Pflicht, Overrides `availableRecipes`/`maxTreeNodes`/
`maxTreeDepth` werden persistiert), `marvin_stop`, `marvin_status`
(voller Lese-Befund jenseits des Status-Blocks).

**`//marvin state|info`**: read-only Diagnose ohne Lane-Queue — zeigt den
Tree auch headless (dort gibt es keine Identität) und bei hängendem
Agent-Turn.

**Recipe**: `recipes/marvin.yaml` trägt `sessionMode: true` (F7) +
`promptDocument: _vance/prompts/marvin-prompt.md`. Prompt:
`prompts/marvin-prompt.md` — Supervisor-Rolle, Relay-Disziplin,
Folge-Lauf-Regel.

### 20.1 Engine-Params (nur Session Mode)

| Param | Beschreibung |
|---|---|
| `sessionMode` | `true` schaltet die Identität frei; der Walk bleibt unverändert |
| `chatIdentity` | persistierte Spawn-Form (F1), geschrieben bei `start()`. Fehlt der Key: Parent-Check als Fallback |

### 20.2 Was v1 bewusst NICHT kann

- **Chat-Antwort-Parser**: eine Antwort im Chat füllt KEINE Inbox-Frage
  aus (Gefahr des Missverständnisses bei mehrdeutigen Antworten) —
  Relay-only, Antwort via Inbox-Formular.
- **Tree-Extraktion**: `MarvinSessionLoop` ist eine bewusst schlanke
  vierte Kopie des Session-Loop-Musters (Ford→Hactar→Vogon→Marvin), kein
  Shared-Extrakt. Eine Extraktion ist ein eigener Folgeschritt, sobald
  eine vierte Engine dasselbe Muster braucht.
- **Stop ist prompt, nicht instant**: Node-Phasen laufen auf derselben
  Lane wie die Identität — `marvin_stop` greift zwischen den Phasen.

## 20. Referenzen

- Plan-Doc: `planning/archive/marvin-node-state-machine.md` — entwicklungs-
  begleitende Architektur-Skizze (deckt das Modell ab).
- Implementation: `vance-brain/.../marvin/MarvinEngine.java`,
  `PlanSnapshotRenderer.java`, `MarvinNodeStateMachine.java`,
  `PhaseOutputParser.java`.
- vance-api: `de.mhus.vance.api.marvin.*` (Records + Enums).
- vance-shared: `MarvinNodeDocument`, `MarvinNodeService`.
- marvin-worker-System-Prompt: `prompts/marvin-worker-system.md`
  (im Document-Cascade tenant-überschreibbar).
- Slart-Marvin-Architect-Manual:
  `manuals/slartibartfast/marvin-architect/SHAPE.md`.
- Tests: `vance-brain/.../marvin/PlanSnapshotRendererTest`,
  `PhaseOutputParserTest`, `MarvinNodeStateMachineTest`;
  `qa/ai-test/.../ArthurMarvinRecipeTest`,
  `SlartibartfastMarvinRecipeLlmTest`.
- Session Mode: `planning/archive/marvin-agent-identity.md` (Entscheidungen
  F1–F8), `vance-brain/.../marvin/MarvinSessionLoop.java`,
  `MarvinStartTool`/`MarvinStopTool`/`MarvinStatusTool`,
  `command/MarvinCommandHandler.java`; Tests
  `MarvinEngineSessionTest`, `MarvinSessionLoopSplitInboxTest`,
  `MarvinStartToolTest`, `MarvinTreeTodoProjectionTest`,
  `MarvinCommandHandlerTest`.
