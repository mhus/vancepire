# Vancetope — Frankie Think Engine

> **Frankie** ist die **generische Pi-style Executor-Engine**. Sie
> arbeitet einen Task in mehreren Turns ab — LLM-Call → Tool-Calls →
> nächster Turn — bis eine von vier Stop-Bedingungen feuert. Frankie
> kennt **kein `maxIterations`-Cap**: ist endless-by-design. Stop
> kommt aus *natürlicher Konversation*, *expliziter Tool-Terminate*,
> *externem Interrupt* oder *Safety-Net*.
>
> Frankie ist die Vancetope-Adaption des Pi-Coding-Agent-Loop-Patterns
> (siehe `instructions/pi-analyse.md`). Wo Arthur **Hub/Gastgeber**
> ist und Marvin einen **dynamischen Task-Tree** baut, ist Frankie
> der **fokussierte Leaf-Worker**: drainPending → LLM → Tools →
> repeat, bis fertig.
>
> Siehe auch: [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [marvin-engine](marvin-engine.md) | [recipes](recipes.md) | [shooty](shooty.md) (sitzt an Frankies beiden Stop-Pfaden)

---

## 1. Rolle und Einordnung

| Engine | Charakter | Stop |
|---|---|---|
| `arthur` | Reactive Session-Chat-Hub | nie DONE — nur STOPPED/SUSPENDED |
| `ford` | Single-purpose Worker, eine Frage → eine Antwort | DONE pro Turn |
| `marvin` | Plan-Tree mit 5-Phasen-Knoten | DONE wenn Root-WORKER abschließt |
| **`frankie`** | **Multi-Turn-Worker, terminate-driven** | **natural / `_terminate` / external / safety-net** |

**Use Cases:**

- **Coding-Worker** (`coding`-Recipe) — Files lesen/editieren, Tests
  laufen lassen, Build-Output prüfen. Der eigentliche Validator der
  Engine.
- **Service-Recipes** (später) — `frankie-repair` (MCP-Reconnect /
  Token-Refresh), `frankie-fook-upstream` (GitHub-Ticket-Worker),
  weitere wenn der Bedarf konkret wird.

Was Frankie **nicht** ist:

- Kein Hub (das ist Arthur)
- Kein Plan-Tree (das ist Marvin)
- Kein State-Machine-Runner (das ist Vogon/Slartibartfast)
- Kein Single-Shot mit Schema-Validation (das ist Jeltz/Ford)

## 2. Zwei Betriebs-Modi

Frankie läuft entweder als **Worker** unter einem Parent (klassisch,
gespawnt via `process_spawn`) oder als **Session-Primary** (direkt
am Chat-Endpoint einer Session — Bootstrap mit
`engine=frankie, recipe=<name>, parentProcessId=null`).

```
isWorker = process.getParentProcessId() != null
```

Der Loop ist identisch — der einzige Verhaltens-Unterschied liegt
im Tool-Terminate-Branch (§4.2). Service-Wiring, Stream-Behaviour,
Prompt-Assembly: identisch.

## 3. Datenmodell

Frankie lebt **vollständig** im `ThinkProcessDocument`. Kein
externer State, kein eigener Collection-Footprint.

| Feld | Quelle | Bedeutung |
|---|---|---|
| `process.engineParams.workTarget` | Recipe-Default oder `work_target_set`-Tool | Wohin generische `file_*` / `exec_*` Tools dispatchen — siehe [work-target-and-tool-rename](../../planning/archive/work-target-and-tool-rename.md) |
| `chatMessageService.activeHistory(...)` | Standard | Konversations-Historie, persistent |
| `engineMessageService.drainInbox(processId)` | Standard | Inbox: USER_CHAT_INPUT, PROCESS_EVENT, TOOL_RESULT, EXTERNAL_COMMAND |

Frankie nutzt **keine** eigenen MongoDB-Collections. Alles über
bestehende Shared-Services.

## 4. Stop-Pfade

Frankie hat **vier hartcodierte Stop-Pfade**. Es gibt **kein
Recipe-Feld zur Stop-Konfiguration** — keine `maxIterations`, keine
`stopConditions`. Stop kommt aus dem Loop selbst.

### 4.1 Natural Stop

LLM antwortet ohne Tool-Calls → finale Antwort persistieren, Status
**`IDLE`** (Kontext bleibt am Leben, Folge-Input weckt den Loop
ohne State-Verlust). Worker- und Session-Primary-Mode identisch.

### 4.2 Tool-Driven Terminate

Tool-Result enthält Key `_terminate: true` (Konstante
`FrankieTermination.RESULT_TERMINATE_KEY`). Wenn mindestens ein Tool
im Batch terminiert: Loop-Exit nach diesem Batch.

Verhalten **modus-abhängig**:

| Mode | Aktion |
|---|---|
| **Worker** (`parent ≠ null`) | `CloseReason.DONE` — Process closes, Parent's Delegation-Pointer released, DONE-Event mit Last-Assistant-Reply via `ParentNotificationListener.enrichWithLastReply` |
| **Session-Primary** (`parent = null`) | Status `IDLE` — Task fertig, Session bleibt offen für nächsten Task |

Tool-Konventionen pro Recipe. Die Konvention gehört dem **Tool** (es setzt `_terminate` in sein Ergebnis), nicht der Engine — Frankie prüft nur den Key. Entsprechend hat nicht jedes Recipe ein solches Tool:

- **trillian-worker-void** / **trillian-worker-adam** — `trillian_done(summary=...)`, optional mit `data` für eine strukturierte Payload. Zweiter benannter Exit ist `trillian_ask(question=...)`, das den Worker geparkt zurücklässt statt ihn zu beenden.
- **coding** — **keins**. Der Coding-Worker endet per Natural-Stop mit einer Textantwort (was geändert wurde, welche Dateien betroffen waren).
- **frankie-repair** / **frankie-fook-upstream** (beide geplant, Recipe und Tool existieren nicht) — würden `repair_complete(component=..., status=...)` bzw. `ticket_handed_off(ticketId=..., action=...)` mitbringen.

> `task_complete` / `task_failed` / `task_needs_input` sind die Report-Back-Tools der **`trillian-user`**-Engine (`taskId` + `result`), nicht Frankies. Die Engine-Manuals hatten sie bis 2026-08-11 als Frankie-Konvention geführt und dabei zusätzlich `summary` statt `result` genannt — beides falsch, inzwischen korrigiert.

### 4.3 External Interrupt

Process-Status wird von außen auf `SUSPENDED` oder `CLOSED` gesetzt
(via [Process-Control-Tools](#62-control-tools), UI-Stop-Button,
Session-Suspend-Cascade, Lane-Kill). Frankie liest den Status am
Anfang **jeder** Loop-Iteration aus Mongo nach (`thinkProcessService.
findById(id).getStatus()`) und exit-t graceful zwischen den Turns.

Kein Thread-Interrupt, kein Cancellation-Token. Der Status-Read ist
ein indexed `_id`-Lookup (<1 ms), Vernachlässigbar gegen LLM-Latenz.

### 4.4 Safety-Nets

Beide setzen Status `BLOCKED` (kein Auto-Close):

**Wallclock-Timeout** (`vance.frankie.maxWallclockMinutes`, Default 60,
pro Recipe übersteuerbar via `params.maxWallclockMinutes`): pro
Loop-Iteration wird gegen eine Deadline geprüft, die **pro Turn** neu
gesetzt wird — `runTurn`-Beginn plus Budget, **nicht** ab
`process.createdAt`. Das ist wesentlich: ein Worker, der auf eine
Antwort wartet und Stunden später wieder angesteuert wird, würde sonst
mit der ersten Iteration in den Safety-Net laufen, nur weil sein Prozess
alt ist. Gemessen wird die Zeit, die er *arbeitet*, nicht die, die er
existiert.

Der Recipe-Override existiert, weil eine Zahl nicht für beide Fälle
passt: ein Coding-Worker an einem Refactoring braucht die Stunde, ein
Worker, der Dokumente auflisten soll, hängt, wenn er zehn Minuten
braucht. `0` ist gültig und heißt „sofort überschritten"; ein negativer
oder nicht-numerischer Wert ist ein Tippfehler und fällt mit WARN auf
die Property zurück, statt den Safety-Net stillzulegen.

**Idle-Stuck-Detection** (`vance.frankie.idleStuckThreshold`, Default 5):
Sliding-Window der letzten N Tool-Call-Batch-Hashes (Tool-Name +
JSON-Hash der Args). Wenn alle N Hashes identisch → Loop dreht sich
auf falscher Spur, BLOCKED mit Diagnose-Hint.

### 4.5 Empty-LLM-Response

Sonderfall: LLM antwortet **weder Text noch Tool-Calls** (typisch
Provider-Collapse bei zu großem Tool-Pool oder bei Modell-Bug). Loop
würde sonst "natural stop mit 0 chars" interpretieren — silent drop,
User sieht nichts.

Stattdessen: persistiere eine sichtbare Fehler-Nachricht
(`FrankieEngine.MODEL_COLLAPSE_MESSAGE`) als Assistant-Reply, Status
`BLOCKED`. Damit ist der Worker im Inbox sichtbar und nicht IDLE-still.

## 5. Loop-Skizze

```java
public void runTurn(ThinkProcessDocument process, ThinkEngineContext ctx) {
    long deadlineMs = process.startedAt + maxWallclockMillis;
    boolean isWorker = process.getParentProcessId() != null;
    ThinkProcessStatus exitStatus = IDLE;
    Deque<String> recentToolHashes = new ArrayDeque<>();

    // Leere Inbox → kein Turn, Status unverändert. Jedes Inbox-Append
    // plant einen eigenen Lane-Turn, der erste drained aber alles; die
    // nachlaufenden Wakes dürfen kein LLM rufen (sonst antwortet das
    // Modell auf seine eigene letzte Reply). Gleicher Vertrag wie Ford.
    List<SteerMessage> drained = ctx.drainPending();
    if (drained.isEmpty()) return;

    updateStatus(process.getId(), RUNNING);
    try {
        List<SteerMessage> extras = persistUserInputAndCollectExtras(...);
        EngineChatBundle bundle = engineChatFactory.forProcess(process, ctx, NAME);
        List<ToolSpec> toolSpecs = ctx.tools().primaryAsLc4j();
        List<ChatMessage> messages = buildPromptMessages(...);

        while (true) {
            // External interrupt (§4.3)
            ThinkProcessStatus current = thinkProcessService.readStatus(process.getId());
            if (current == SUSPENDED || current == CLOSED) {
                exitStatus = null;  // already set externally
                return;
            }
            // Wallclock safety net (§4.4)
            if (System.currentTimeMillis() > deadlineMs) {
                exitStatus = BLOCKED;
                return;
            }

            AiMessage reply = streamOneIteration(bundle, messages, ctx, ...);

            // Natural stop (§4.1) — plus empty-response sub-branch (§4.5)
            if (!reply.hasToolExecutionRequests()) {
                String text = reply.text() == null ? "" : reply.text();
                if (text.isBlank()) {
                    persistAssistantReply(process, MODEL_COLLAPSE_MESSAGE, ...);
                    exitStatus = BLOCKED;
                } else {
                    persistAssistantReply(process, text, ...);
                    exitStatus = IDLE;
                }
                return;
            }

            // Idle-stuck safety net (§4.4)
            String batchHash = hashToolCalls(reply.toolExecutionRequests());
            if (isIdleStuck(recentToolHashes, batchHash)) {
                exitStatus = BLOCKED;
                return;
            }

            messages.add(reply);
            boolean terminate = executeToolBatch(reply.toolExecutionRequests(), ...);

            // Tool-driven terminate (§4.2)
            if (terminate) {
                if (isWorker) {
                    thinkProcessService.closeProcess(process.getId(), CloseReason.DONE);
                    exitStatus = null;
                } else {
                    exitStatus = IDLE;
                }
                return;
            }
            // Loop continues: next iter's LLM call sees the tool results.
        }
    } finally {
        if (exitStatus != null) updateStatus(process.getId(), exitStatus);
    }
}
```

Gesamtumfang produktiv: ~150 Zeilen Loop + ~300 Zeilen Helper
(Prompt-Assembly, Tool-Dispatch, Stream-Handling). Klein und
auditierbar.

## 6. Service- und Tool-Wiring

### 6.1 Pflicht-Wiederverwendung

Frankie teilt mit Arthur (und allen LLM-getriebenen Engines) die
folgenden Services — Drift-frei:

| Service | Wofür |
|---|---|
| `EngineMessageService` | Inbox-Drain + markDrained |
| `CompactionTriggerService` + `MemoryCompactionService` | 3-tier Compaction (geplant für Frankie, noch nicht aktiv) |
| `EngineChatFactory` | Prompt-Render + Modell-Bind + Tool-Allowed-Set |
| `ToolPermissionService` | Recipe-Check pro Tool-Call |
| `ToolResultStorage` | Output-Truncation (32 KB Threshold) |
| `ResilientStreamingChatModel` | LLM-Stream mit Retry / Idle-Timeout |
| `LlmCallTracker` / `LlmTraceRecorder` | Token-Usage + Trace-Persist (automatisch via EngineChatFactory) |
| `MetricService` | Counter / Timer / Distribution |

### 6.2 Control-Tools

Frankie wird von außen via existierende `vance-brain/.../tools/process/`-Toolfamilie gesteuert:

| Tool | Effekt auf Frankie |
|---|---|
| `ProcessStopTool` | `status = STOPPED` → exit beim nächsten Iter |
| `ProcessPauseTool` | `status = SUSPENDED` → graceful pause |
| `ProcessResumeTool` | `status = RUNNING` → Loop nimmt Arbeit wieder auf |
| `ProcessSteerTool` | Steer-Message in Inbox |

Trigger-Quellen:
- User-Chat sagt "stopp" → Parent-Engine (Arthur) ruft `ProcessStopTool`
- Arthur entscheidet autonom (Worker obsolet, Plan geändert) → ruft `ProcessStopTool`/`ProcessPauseTool`
- UI-Stop-Button (bestehender REST/WS-Pfad)
- Session-Suspend-Cascade (Session pausiert → alle Children erben)
- Lane-Kill (Operator)

### 6.3 Tool-Fläche: Kern + Worker-Pool

Frankie ist ein Worker wie Ford und teilt dessen Fläche
([server-tools.md §15](server-tools.md)):

- **Kern (`allowedTools()`)** = `WorkerEngineTools.CORE` (Discovery,
  `process_spawn`/`process_status`, `vance_notify`, Basics, Scratchpad,
  Dokument-Lese-Seite, Recherche/Web/Memory, `setting_get`, die
  Work-Target-Schicht) **plus** die Plan-Tools `todo_create`/`todo_update`/
  `todo_remove` (§9). Das ist das Manifest.
- **Pool (`toolPoolLabels()` = `{worker}`)** — jedes Tool, das für Worker
  freigegeben ist, kommt pro Turn **deferred** dazu: Dokument-Schreiben,
  Kinds und Apps, Scripting (`execute_javascript`,
  `script_run_*`, `python_*`/`node_*`), Medien, Inbox, Prozess-Steuerung …
  Erreichbar über den Discovery-Block, Schema auf Abruf; ein aktiviertes Tool
  steht in der nächsten Runde desselben Turns im Manifest.

Recipes schneiden weiter per `allowedToolsAdd` (ins Manifest ziehen),
`allowedToolsDefer` und `allowedToolsRemove` (auch per Label). Effektive
Allow-Set beim Spawn bleibt `(Kern ∪ recipe.add) ∖ recipe.remove`
(`RecipeResolver.computeAllowed`); der Pool liegt pro Turn darüber und ist
nicht eingefroren — ein neu freigegebenes Tool erreicht auch laufende
Prozesse. `params.toolPool: false` schaltet ihn ab; `all` — so im gebündelten
`frankie`-Recipe — öffnet ihn für jedes Tool außer den destruktiven
Operationen ([server-tools.md §15.3](server-tools.md)).

Bis 2026-10 war die Allowlist die ganze Fläche: Frankie hatte 12 Baseline-
Tools, das `coding`-Recipe ergänzte Dateien/Exec/Docs, alles andere
existierte nicht — `execute_javascript` und `setting_get` fehlten, und ein
Coding-Worker umging das, indem er HIDDEN-Settings selbst aus Mongo
entschlüsselte.

## 7. Prompt-Assembly

Frankie nutzt das Standard-Prompt-Pipeline-Pattern:

1. **Engine-Default-Prompt** — `_vance/prompts/frankie-prompt.md`
   via Document-Cascade. Beschreibt beide Modi (Worker /
   Session-Primary) neutral, Loop-Discipline, Anti-Patterns.
2. **Recipe-Overlay** — `params.promptPrefix` aus dem Recipe wird
   von `SystemPromptComposer` über den Engine-Default gerendert
   (Pebble-Template).
3. **Profile-Append** — `profiles.<profile>.params.promptPrefixAppend`
4. **Chat-History** — `chatMessageService.activeHistory(...)`
5. **Inbox-Extras** — Non-UCI-Messages (ProcessEvent, ToolResult,
   ExternalCommand) als `<process-event>` / `<tool-result>` /
   `<external-command>` XML-User-Messages

Last-Resort-Fallback (`FrankieEngine.ENGINE_FALLBACK_PROMPT`) ist
genau eine Zeile lang — verhindert dass ein misconfigured Spawn
einen unprompted LLM produziert.

### 7.1 Manual-Pool

Frankie hat einen eigenen Manual-Pool:

```
_vance/frankie/manuals/
  frankie-loop.md          # engine-intrinsic
  frankie-task-complete.md # engine-intrinsic
  frankie-spawn.md         # engine-intrinsic
  coding-*.md               # coding-recipe-spezifisch
  repair-*.md               # (geplant)
  fook-upstream-*.md        # (geplant)
```

Recipes referenzieren via `params.manualPaths`:

```yaml
manualPaths:
  - frankie/manuals/   # engine-intrinsic zuerst
  - manuals/            # global Vancetope als Fallback
```

Recipe-Präfix-Pflicht: Recipe-spezifische Manuals tragen den
Recipe-Namen als Präfix (`coding-bug-fix.md` etc.) — damit beim
Lazy-Load über `manual_read('coding-bug-fix')` sofort klar ist, zu
welchem Recipe das Manual gehört.

### 7.2 Skills

Frankie unterstützt das engine-agnostische Skill-System aus
`specification/public/skills.md`. Skills sind YAML-Bundles im Kit
(Prompt-Fragment + Tool-Liste + optionale Scripts) und werden auf
zwei Wegen aktiviert:

**Layer 1 — Recipe-Pin (`defaultActiveSkills`)**

```yaml
# z.B. recipes.yaml oder Project-Recipe-Override
coding:
  engine: frankie
  defaultActiveSkills:
    - coding-style
    - project-glossary
```

`RecipeLoader` validiert die Namen gegen die Skill-Allowlist;
`ThinkProcessService.seedActiveSkills` pinnt sie beim Spawn ins
`ThinkProcessDocument.activeSkills`. Nutze das für Skills, die
thematisch zum Recipe gehören und immer dabei sein sollen
(Projekt-Style-Guide, Domain-Glossar).

**Layer 2 — Manuell zur Laufzeit**

Foot-CLI (`/skill add <name>`, `/skill clear`, `/skill list`) und
Web-UI hängen über `ProcessSkillCommand` an `process.activeSkills`
an oder entfernen Einträge. Engine-agnostisch — Frankie-Worker
verhalten sich hier identisch zu Ford-Processes.

**Wie die Skill-Aktivierung in den Turn fließt:**

1. `runTurn` resolved `process.activeSkills` via `SkillResolver`
   durch die User → Projekt → Tenant → Bundled Cascade.
2. `SkillPromptComposer.mergedTools(skills)` wird auf die per-Turn
   `ContextToolsApi` via `withAdditional(...)` aufgemerged — die
   persistierte `allowedToolsOverride` bleibt unverändert.
3. `SkillPromptComposer.compose(skills, pebbleContext)` rendert
   einen Skill-System-Block, der **nach** Engine-Default-Prompt +
   Recipe-Overlay als zusätzliche `SystemMessage` angehängt wird.
4. Im `finally`-Block: `dropOneShotSkills(process)` entfernt
   `oneShot`-Skills nach dem Turn (analog Ford).

**Kein Auto-Trigger.** Anders als Ford / Arthur ruft Frankie
**keinen** `SkillTriggerMatcher` auf. Begründung: Frankie ist
endless-by-design und drained pro Turn oft tool-induzierte
Inboxen (`EXEC_FINISHED`, Child-Events) ohne neuen User-Input — pro-Turn-Trigger
wären Spam. Wenn ein Skill ohne expliziten Recipe-Pin und ohne
`/skill add` automatisch andocken soll, ist Layer 3 (Spawn-Time-
und ProcessEvent-Trigger) der spätere Erweiterungspunkt; er ist
v1 bewusst nicht gebaut.

## 8. Lifecycle / Status-Transitions

```
INIT → RUNNING → IDLE (await steer / user)
              ↘ BLOCKED (safety-net / collapse)
              ↘ SUSPENDED (external)
              ↘ CLOSED (worker tool-terminate)

SUSPENDED → RUNNING (resume)
```

Keine Mode-Übergänge (kein EXPLORING/PLANNING/EXECUTING — das ist
das vollständige Plan-Mode-Konzept aus [plan-mode.md](plan-mode.md),
das nur Hub-Engines wie Arthur und Eddie führen). Frankie nutzt die
**reduzierte Plan-Tracking-Variante** aus §9 — eine TodoList ohne
Mode-Maschine. Status-Werte stammen aus dem shared
`ThinkProcessStatus`-Enum.

## 9. Plan-Tracking (reduzierte Plan-Mode-Variante)

Frankie bekommt für große Tasks (Multi-File-Refactor, Architektur-
Eingriff, längere Coding-Strecken) **TodoList-Tracking** — sichtbare
Struktur für den User, Self-Anchor für das LLM gegen Plan-Drift.

**Bewusst keine vollständige Plan-Mode-Mechanik aus [plan-mode.md](plan-mode.md):**

- Keine Modes (kein EXPLORING/PLANNING/EXECUTING)
- Kein Action-Schema (Frankie ist `implements ThinkEngine`, kein
  `StructuredActionEngine` — siehe §5)
- Kein User-Approval-Schritt (der Parent hat den Worker authorisiert,
  ein zweites Approval wäre Doppelung)
- Kein Read-Only-Tool-Filter

Übernommen aus Plan-Mode: dieselbe **`ThinkProcessDocument.todos`**-
Persistenz, dieselben **`todos-updated`-WS-Notifications**, dieselbe
**TodoItem-Granularität** (3-8 Einträge, logische Phasen, siehe
[plan-mode.md §4](plan-mode.md#4-todolist-konvention)).

### 9.1 Drei Tools (CRUD)

Alle drei engine-intrinsisch, in `ENGINE_DEFAULT_TOOLS` (§6.3).
LLM-Schema bleibt kompakt — keine ID muss vom LLM erfunden werden,
keine Hard-Rule-Erklärungen im Prompt.

| Tool | Schema | Effekt |
|---|---|---|
| `todo_create` | `{ items: [{ content, activeForm? }] }` | Append. **IDs werden server-vergeben** (sequenziell, `max(existing numeric IDs) + 1`, Start bei 1, **nie wiederverwendet** — gelöschte IDs lassen Lücken). Status immer `PENDING`. Item ohne `content` wird silent verworfen. Return: `{ ok, created: [{id, content, activeForm?}, ...] }`. |
| `todo_update` | `{ items: [{ id, status?, content?, activeForm? }] }` | Per-Item Partial-Mutate. `id` Pflicht. Übergebene Felder überschreiben, weggelassene bleiben. Unbekannte IDs silent skip. **Auto-Clear**: wenn nach dem Update alle persistierten Items `COMPLETED` sind, wird die Liste komplett geleert. Return: `{ ok, applied, changed, cleared }`. |
| `todo_remove` | `{ ids: ["3", "5"] }` | Per-ID löschen. Unbekannte IDs silent skip. Return: `{ ok, removed }`. |

Alle drei mutierend (Label `write`). Alle drei delegieren an drei
neue Service-Methoden auf `ThinkProcessService` — `addTodos`,
`updateTodos(List<TodoPatch>)`, `removeTodos` — jeweils mit
Optimistic-Locking-Retry analog zum bestehenden
`updateTodoStatuses`. Letzteres bleibt für Arthur/Eddie-Plan-Mode
in Verwendung; die neuen Methoden sind Frankie-spezifisch.

`PlanModeEventEmitter.emitTodosUpdated` wird nach jeder erfolgreichen
Mutation gefeuert. `emitPlanProposed` wird **nur** beim allerersten
`todo_create` einer leeren Liste gefeuert (Banner-Hint für UI).

### 9.2 Per-Turn Prompt-Block

`FrankieEngine.buildTodoListBlock` rendert **immer** etwas — entweder
einen Empty-State-Hint oder die aktuelle Liste:

**Leere Liste:**
```
No active plan. Use `todo_create({"items":[{"content":"..."}, ...]})` to start one when the task needs structure.
```

**Liste mit Items** — **nur non-`COMPLETED` werden gerendert**, IDs
sichtbar:

```
## Plan

[~] (id=2) Adding streaming variant
[ ] (id=3) Migrate callers in vance-shared
[ ] (id=4) Run mvn -pl vance-shared test

Use `todo_update` to mark progress, `todo_create` to add steps, `todo_remove` to drop them.
```

Status-Marker: `[ ]` PENDING, `[~]` IN_PROGRESS. `COMPLETED` ist
unsichtbar — der Plan **schrumpft** im Prompt mit jedem Schritt,
genau der Punkt der reduzierten Variante. Sobald alle Items
`COMPLETED` sind, übernimmt der Auto-Clear in §9.1 und der Block
fällt zurück in den Empty-State.

Keine Hard-Rule-Erklärungen im Block, keine ausführlichen
Tool-Beispiele — alles Detail lebt im Manual `frankie-plan`
(§9.3).

### 9.3 Trigger-Konvention und Manual

Recipe-spezifisch im `promptPrefix`. `coding` enthält eine
„Plan-First für große Tasks"-Klausel:

> Bei Tasks die mehr als 2-3 File-Edits oder mehrere logische Phasen
> brauchen: erst `todo_create` mit 3-8 Schritten, dann arbeiten.
> Kleine Tasks (ein File, ein Fix) brauchen keine TodoList.

Soft-Konvention — keine technische Erzwingung, kein Mode-Lock.

**Manual `frankie-plan`** (`_vance/frankie/manuals/frankie-plan.md`)
liefert dem LLM die Details: Wann-planen / Granularität / Tool-Shapes /
Auto-Clear / Abgrenzung zu Marvin und Arthur-Plan-Mode. Triggers
decken `plan`, `plan machen`, `todolist`, `todo_create`, `multi
step`, `große aufgabe` und Synonyme ab, damit sowohl
Substring-Suche (`manual_list`) als auch Semantik-Suche
(`how_do_i`) es finden. Der Engine-Prompt hookt direkt darauf:
„Before planning a non-trivial task, call
`manual_read('frankie-plan')`."

### 9.4 WS-Notifications

Wiederverwendung der Plan-Mode-Notification-Typen aus
plan-mode.md §8:

| Typ | Wann |
|---|---|
| `todos-updated` (`TodosUpdatedNotification`) | Nach jedem `todo_create`, `todo_update`, `todo_remove`; zusätzlich beim Auto-Clear mit leerer Liste |
| `plan-proposed` (`PlanProposedNotification`) | **Nur** wenn `todo_create` auf eine leere Liste angewendet wird (Hint an Foot/Web-UI, dass jetzt ein Plan da ist) |

Kein neuer Channel-Typ. Foot- und Web-UI-Renderer aus Plan-Mode
behandeln die Notifications engine-agnostisch.

### 9.5 Was Frankie-Plan-Tracking nicht macht

- **Keine `plan-proposed → User-Approval`-Pipeline**. Der Plan wird
  geschrieben und sofort abgearbeitet — kein PLANNING-State, keine
  Chat-Frage „passt der Plan?". Wenn der User abbricht/steuert,
  geschieht das über die normalen Control-Tools (§6.2).
- **Kein Mode-aware Tool-Filter**. Alle Tools die im Recipe erlaubt
  sind, bleiben in allen Phasen erlaubt — auch wenn der Plan leer
  ist, auch wenn er voll ist.
- **Kein `MODE:plan`/`MODE:execute`-History-Tagging**. Frankie hat
  keine Modes; Recompaction-Hook aus plan-mode.md §15
  springt für Frankie nicht an. Worker-Sessions kompaktieren über
  andere Mechaniken.
- **Kein `todo_read`-Tool**. Der Per-Turn-Prompt-Block ist der
  Read-Pfad — ein Tool dafür würde Tokens verbrennen ohne
  Informationsgewinn.
- **Keine LLM-supplied IDs**. Auf `todo_create` kann der LLM keine
  ID setzen; der Server vergibt. Damit gibt es keine Kollisionen,
  keine LLM-Convention-Confusion, keine Stale-Reference-Bugs.

## 10. Konfiguration (`vance.frankie.*`)

```yaml
vance:
  frankie:
    maxWallclockMinutes: 60       # Safety-Net §4.4
    idleStuckThreshold: 5         # Safety-Net §4.4
```

Beides Tenant-Setting-überschreibbar via Cascade. Recipe-Felder zu
Stop-Conditions gibt es **nicht** — Stop ist hartcodiert (siehe §4).

## 11. Recipes auf Frankie

### 11.1 Default-Recipe (`frankie`)

`_vance/recipes/frankie.yaml` — minimaler Fallback wenn ein Process
mit `engine=frankie` ohne spezifischeres Recipe gespawnt wird. Keine
Domain-Tools, nur Engine-Defaults.

### 11.2 Erstes produktives Recipe (`coding`)

`_vance/recipes/coding.yaml` — Pi-Style Coding-Worker. Setzt
`allowedToolsAdd` für Foot-Client-Tools (`client_file_*`,
`client_exec_*`), eigener `promptPrefix` mit Coding-Operating-Principles
und Anti-Patterns, eigene Coding-Manuals. Detail in
[coding-recipe.md (planning)](../../planning/archive/coding-recipe.md).

### 11.3 Geplante Service-Recipes

`frankie-repair` (MCP-Reconnect / Token-Refresh, system-spawned),
`frankie-fook-upstream` (GitHub-Ticket-Worker). Kein Engine-Code
nötig — pure Recipe + Manuals + ggf. Service-Trigger-Wiring.

### 11.4 Ableitungen (Engine-Forks)

Ein Recipe ändert Prompt, Modell und Tool-Klassifikation — nicht die
Konsequenz eines Ausgangs, nicht die Tool-Mitgliedschaft einer Engine und
nicht, wie Steer-Messages ins Prompt kommen. Wo genau das anders sein muss,
wird Frankie **abgeleitet**, statt kopiert oder per Recipe verbogen. Zwei
Ableitungen gibt es:

| Engine | Klasse | Wozu | Spec |
|---|---|---|---|
| `trillian-worker` | `TrillianWorkerEngine` | Per-Task-Worker eines Trillian, der fragen darf und dabei IDLE parkt (`trillian_ask`) | [trillian-engine](trillian-engine.md) §4.3 |
| `trillian-head` | `TrillianHeadEngine` | Gesprächskopf eines MultiHead-Trillian: antwortet im Thread, arbeitet mit den Hub-Dokumenten, gibt Langläufer an den Loop | [trillian-engine](trillian-engine.md) §6f |

**Die Nahtstellen (Vertrag).** Alles andere — Loop, Stop-Pfade (§4),
Wallclock-Netz, Guard, Plan-Tracking — bleibt Frankies und wird nicht
überschrieben. Wer Frankie ändert, prüft die Ableitungen mit:

| Nahtstelle | Default (Frankie) | Überschrieben von |
|---|---|---|
| `onWorkerTerminate(process)` | schließt CLOSED/DONE | `trillian-worker` (parkt IDLE, wenn eine Frage offen ist) |
| `renderForLlm(SteerMessage)` | generisches Rendering | `trillian-head` (Beiträge mit Provenance, volle Task-Ergebnisse) |
| `persistUserInputAndCollectExtras(...)` | nur User-Input in die History, Rest turn-lokal | `trillian-head` (alles in die History — ein Gespräch lebt über Turns) |
| `defaultPromptPath()` / `engineFallbackPrompt()` | `frankie-prompt.md` (Worker-Doktrin) | `trillian-head` (`trillian-head-prompt.md` — Gesprächsdoktrin; Frankies „kein Chat-Partner" wäre falsch, ein `promptPrefix` kann es nicht zurücknehmen) |
| `systemPromptAddendum(process)` | keins | `trillian-head` (Persona + Nature-Text) |
| `onNaturalStop(process, finalText)` | nichts (die Antwort steht im Chat, wo Parent/User lesen) | `trillian-head` (postet den Abschlusstext in den Thread — die Gegenstelle liest nur dort) |
| `allowedTools()` / `toolPoolLabels()` / `roles()` | Worker-Kern, Worker-Pool | `trillian-head` (Gesprächsfläche, kein Pool, Rolle `trillian-task-requester`) |

Recipe-Param `promptDocument` überschreibt den Prompt-Pfad weiterhin pro
Spawn — auch bei den Ableitungen.

## 12. Reply-Channel und Parent-Notification

Frankie emittiert seine Antworten via Standard-Mechanismen:

- **`ctx.emitReply(text, inResponseToAt, payload)`** — pro Natural-Stop.
  Push an UI (`PROCESS_PROGRESS`/`REPLY`) immer, Parent-Inbox-Append
  nur wenn Parent existiert (Worker-Mode).
- **`closeProcess(DONE)`** — pro Tool-Terminate im Worker-Mode.
  `ParentNotificationListener` queued einen DONE-`ProcessEvent`,
  `enrichWithLastReply` hängt die letzte Assistant-Message an.

**Per-Source-Collapse in Arthur**: bei Frankie landen damit
typischerweise zwei Events in Arthurs Inbox (Reply + DONE,
beide vom selben `sourceProcessId`). Arthur's
`resolveRelayEvent`-Tier-2 kollabiert pro `sourceProcessId` zu
einem Repräsentanten (BLOCKED > SUMMARY > DONE > FAILED > STOPPED),
damit Arthur ohne expliziten `eventRef` einen sauberen RELAY machen
kann. Siehe `arthur-engine.md` §RELAY-Resolution.

## 13. `producesUserFacingOutput()`

Frankie returnt `true` (Default). Seine ASSISTANT-Messages sind
natürlichsprachliche Antworten — kein technisches Plumbing wie bei
Hactar/Slart, die per `engine-output-translator` durchgeschickt
werden müssten.

## 14. Was Frankie NICHT kann

- **Kein vollständiger Plan-Mode** mit Modes / Approval / Read-Only-
  Filter — das bleibt Arthur/Eddie (siehe [plan-mode.md](plan-mode.md)).
  Frankie hat nur die reduzierte TodoList-Variante (§9). Wer
  strategisch planen will (Architektur-Entscheidung, Multi-Aspekt-
  Tradeoff), spawnt Marvin via `process_spawn(recipe='marvin')` und
  wartet auf den Reply
- **Keine Multi-Phase-State-Machine** — wer Phasen braucht, nutzt
  Vogon / Slartibartfast
- **Keine Schema-Output-Garantie** — wer strukturierten Output
  braucht, nutzt Jeltz
- **Keine User-Hub-Funktionalität** — wer User-Chat hostet, nutzt
  Arthur (oder spawnt Arthur als Parent)
- **Kein Auto-Trigger für Skills** — Skills kommen ausschließlich
  über Recipe-Pin (`defaultActiveSkills`) oder manuell via
  `/skill add` rein. Trigger-basierte Aktivierung wie in Ford ist
  bewusst nicht implementiert (siehe §7.2)

## 15. Tests

In `vance-brain/src/test/java/.../frankie/`:

- `FrankieEngineSkeletonTest` — Metadata, Lifecycle-Status-Writes,
  vier Stop-Pfade (natural / tool-terminate worker+session /
  external-interrupt / wallclock / idle-stuck), Empty-Response,
  `allowedTools()`-Baseline
- `tools/TodoCreateToolTest` — server-assigned IDs (sequential
  max+1), no `id` field on input, `plan-proposed` only on first
  insert into an empty list, malformed-input handling
- `tools/TodoUpdateToolTest` — per-item partial mutate (status /
  content / activeForm), unknown IDs silent skip, auto-clear when
  every item becomes COMPLETED
- `tools/TodoRemoveToolTest` — id-list removal, unknown IDs silent
  skip, `removed`-counter return
- `FrankieTodoBlockTest` — Prompt-Block-Renderer: empty list →
  empty-state hint; populated list → only non-COMPLETED items
  rendered; all-COMPLETED defensive fallback to empty-state

In `vance-brain/src/test/java/.../arthur/`:

- `ArthurEngineRelayCollapseTest` — Per-Source-Event-Collapse-Logik
  (siehe §11)

E2E-Tests pro Recipe in `qa/ai-test/` kommen mit den jeweiligen
Recipes — nicht in dieser Engine-Spec.

## 16. Bezug

- `instructions/pi-analyse.md` — Pi-Vergleichsnotizen
- `packages/agent/src/agent-loop.ts` — Pi-Loop-Referenz
- `planning/archive/frankie-engine.md` — Design-Notizen vor Implementierung
- `planning/archive/coding-recipe.md` — Coding-Recipe-Design
- `planning/archive/agent-stop-conditions.md` — Stop-Pfad-Katalog
- `planning/archive/work-target-and-tool-rename.md` — geplante work-target /
  generic-dispatch-Erweiterung (separates Capitel)
- `specification/public/think-engines.md` — Engine-Framework-Vertrag
- `specification/public/arthur-engine.md` — Vergleichs-Engine (Hub)
- `specification/public/marvin-engine.md` — Vergleichs-Engine (Plan-Tree)
- `specification/public/recipes.md` — Recipe-System
- `specification/public/prompts-and-manuals.md` — Prompt-Disziplin
- `specification/public/skills.md` — Skill-System (User-Nachrüstung von Verhalten)
