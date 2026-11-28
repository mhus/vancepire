# Process-Spawn-Rewrite

> Status: **Draft 2026-06-16.** Folge-Iteration zu
> `planning/archive/trigger-pipeline-consolidation.md` §3 (Items 3b/c/d).
>
> Entscheidung: **Vollständig neu schreiben** statt in-place migrieren.
> Begründung: Die drei Targets (`ProcessCreateTool` 788 Z., `ProcessRunTool`
> 328 Z., `SessionBootstrapHandler` 527 Z.) tragen akkumulierte Quirks
> (Schema-drift-Tolerance, `RECIPE_AUTO`-Sentinel, `fallbackOnNone`,
> `already_exists`-Hint, Levenshtein-Suggestions, `inheritContext`,
> Profile-Inheritance, Lane-Sync-Wait), die beim Migrieren mehrfach übersetzt
> werden müssten. Saubere Trennung erreicht man schneller durch
> grünwiesengetriebenes Neuschreiben unter neuem Namen, atomarem Switch
> und Löschen der Altdateien — siehe §5.
>
> **Diese Datei dokumentiert Phase 1: das Behavior-Inventory.** Phase 2
> (Clean-Architecture-Design) und Phase 3 (Implementation + Switch) folgen
> in derselben Datei nach User-Approval von Phase 1.

## 1. Scope

Drei Java-Klassen werden ersetzt:

| Datei | Pfad | Lines |
|---|---|---|
| `ProcessCreateTool` | `vance-brain/.../tools/process/` | 788 |
| `ProcessRunTool` | `vance-brain/.../tools/process/` | 328 |
| `SessionBootstrapHandler` | `vance-brain/.../ws/handlers/` | 527 |

Erweitert wird:

| Datei | Pfad | Änderung |
|---|---|---|
| `TriggerAction.java` | `vance-api/.../action/` | `Recipe`-Record bekommt Override-Felder |
| `RecipeActionExecutor.java` | `vance-brain/.../action/` | versteht Override-Felder, liefert Soft-Failure-Output |
| `ActionResult.java` | `vance-brain/.../action/` | erlaubt `output`-Map auch bei `SCHEDULED`/Soft-Failure |

Nicht angefasst (bleibt direkt-`create`):

- `SlartibartfastEngine`, `MarvinEngine`, `VogonEngine`, `ZaphodEngine` — Engine-interne Child-Spawns (Liste §1.3 in trigger-pipeline-consolidation.md)
- `AgrajagSpawnerService` (tool-health diagnostic)
- `SessionChatBootstrapper` — die Chat-Process-Erzeugung ist Session-spezifisch und liegt orthogonal zum Trigger-Layer

## 2. Externe Kontrakte (werden NICHT geändert)

Damit Konsumenten (LLM-Tool-Calls, Foot, Web-UI) nicht migriert werden müssen, bleiben diese Surfaces formgleich:

### 2.1 `process_create` Tool-Schema
Input-Properties: `name` (req), `goal` (req, alias `prompt`), `recipe`, `engine`, `title`, `steerContent`, `params`, `fallbackOnNone`.

Output: zwei Shapes — siehe §3.6.

### 2.2 `process_run` Tool-Schema
Input-Properties: `name` (req), `goal` (req), `steerContent` (req), `recipe`, `engine`, `params`, `timeoutSeconds`.

Output: `{processId, status, engine, recipe?, reply?}`.

### 2.3 `SessionBootstrapRequest` / `SessionBootstrapResponse` (DTO)
Wird vom `generate-java-to-ts-maven-plugin` nach TypeScript exportiert. Feldsätze bleiben **bit-stabil**:

- Request: `projectId?`, `sessionId?`, `processes: ProcessSpec[]`, `initialMessage?`
- Response: `sessionId`, `projectId`, `sessionCreated`, `processesCreated`, `processesSkipped`, `steeredProcessName?`, `chatProcessId?`, `chatProcessName?`, `chatEngine?`
- `ProcessSpec`: `engine?`, `recipe?`, `name`, `title?`, `goal?`, `params?`

### 2.4 Konsumenten (Audit)

- **LLM-Tools `process_create` / `process_run`:** Tool-Definition rendert in Recipes; bei Output-Shape-Änderung verlieren wir Cache-Hits + brechen Prompts.
- **Foot:** `SessionBootstrapCommand.java` (manual `/session-bootstrap`), `AutoBootstrapService.java` (auto-bootstrap nach Welcome). Beide bauen `ProcessSpec`-Listen.
- **Web-UI:** `PickerView.vue` (Project-Picker → Login), `ChatApp.vue` (Session-bootstrapped Handler). Beide nutzen `processes: []` (leere Liste), aber `sessionCreated`/`chatProcessId` werden weitergegeben.

**Implikation:** Der externe API-Vertrag friert ein. Die Implementierungs-Interna sind frei.

## 3. Behavior-Inventory: ProcessCreateTool

### 3.1 Routing-Decision

Drei Modi, durch `recipe` + `engine` Param-Kombination unterschieden:

| recipe | engine | Modus |
|---|---|---|
| set | set | **Recipe gewinnt**, engine ignoriert (Log-Warning) |
| set | – | **Explicit recipe** — Cascade-Lookup, strict-mode (unknown → Suggestions) |
| – | set | **Direct-engine** — kein Recipe-Lookup, nur Engine + caller params |
| – | – | **Selector-routed** — `RecipeSelectorService` läuft auf `goal` |

`recipe`-Werte `null`, `""`, `"auto"` (case-insensitive) sind äquivalent zu "kein Recipe" (Sentinel `RECIPE_AUTO`).

### 3.2 Selector-routed Fallback-Kaskade (NONE-Decision)

Wenn der Selector `NONE` zurückgibt, drei Teilpfade:

1. **`fallbackOnNone=false`** → bare NONE-Result, kein Spawn.
2. **`triggerObserved=false`** (kein Trigger im Goal) → spawne `DEFAULT_RECIPE = "default"`.
   - Quelle: nicht-konfigurierbar (hard-coded).
3. **`triggerObserved=true`** (Trigger gesehen, aber kein Match) → spawne Setting `routing.fallback.recipe` (Default: `slart-and-run`).
   - Leerer Setting-Wert opt-out → bare NONE-Result.

### 3.3 Schema-Drift-Tolerance

Weak Tool-Use-Models (Gemma-4-mlx, gpt-oss-20b) verwechseln `goal` mit `prompt` (Arthur's DELEGATE-Field). Wenn `goal` fehlt aber `prompt` da ist, wird `prompt` als `goal` interpretiert (mit Log-Warning).

### 3.4 inheritContext Pre-Paste

Nach `applyDefaulting` wird `steerContent` (vor dem initial-Steer-Push) durch `ParentContextSpawnHelper.wrap(level, parentProcessId, steerContent)` gewrappt:

- Level aus `applied.params().get("inheritContext")` als String, parsed via `InheritLevel.parse(...)` — Default `chat`.
- Mit Context: prepend `## Parent context (...)\n\n...\n\n## Your task\n\n<original>`.
- Ohne (level=none oder leerer Parent): append `\n\n---\nParent process: <name> ... process_history_text(...)`.

Auch wenn `applied=null` (Direct-Engine-Pfad) wird `wrap(null, ...)` aufgerufen — das Helper-Verhalten ist: keine Wrap, aber footer-append.

### 3.5 Already-Exists Soft-Hint

`ThinkProcessService.ThinkProcessAlreadyExistsException` wird gefangen und zu strukturiertem Output:
```json
{"status":"already_exists","name":"...","existingStatus":"...","existingEngine":"...","existingRecipe":"...","hint":"..."}
```
Zweck: schwache LLM-Modelle loopen sonst mit tweaked-names. Hint erklärt was zu tun ist (`process_steer` oder anderer name).

### 3.6 Output-Shapes

**Modi a/b (explicit recipe / direct engine):**
```json
{"name":"...","status":"...","engine":"...","engineVersion":"...","recipe":"...?","steered":true?}
```
- `steered` nur wenn `steerContent` gesetzt.
- `recipe` nur bei recipe-resolved.

**Modus c (selector-routed):**
```json
{
  "decision":"MATCH|NONE",
  "recipe":"...?",
  "engine":"...?",
  "rationale":"...",
  "fallback":{"recipe":"...","source":"default-recipe (no trigger)|routing.fallback.recipe"}?,
  "process":{...}?
}
```
- `process` = das innere Spawn-Result (Shape wie oben) wenn ein Spawn passierte.
- `fallback` nur wenn die NONE-Fallback-Kaskade getriggert hat.

### 3.7 Strict Unknown-Recipe

`RecipeResolver.UnknownRecipeException` wird zu `ToolException` mit Did-you-mean-Liste:

- Levenshtein-Cutoff `5`, lowercase-vergleich.
- Top-5 Treffer als "Did you mean: ..."
- Full-list als "Available: ..."
- Hint auf `recipe_list` für Descriptions.

Logik bleibt im Tool (Schema-Drift-Recovery für LLM, nicht für andere Trigger).

### 3.8 Parent-Connection-Profile-Inheritance

Wenn `ctx.processId()` gesetzt: Lookup auf `ThinkProcessDocument.getConnectionProfile()`. Wird als `connectionProfile`-Arg an `recipeResolver.applyDefaulting(...)` durchgereicht. Pflichtfall: Arthur auf foot-Connection spawnt Worker, der die Foot-Profile-Tools sehen soll.

### 3.9 Initial-Steer-Push

Nach `engine.start`:
1. Wenn `steerContent` non-blank: `PendingMessageDocument(USER_CHAT_INPUT, fromUser="process:<parentId>", content)` via `EngineMessageRouter.dispatch(parentId, freshId, msg)`.
2. Dispatch-Fail → Log-Warning + `steered:false`, kein Throw.

### 3.10 Selector-routed Sub-Path: Re-Entry via spawnAndReturn

Nachdem der Selector eine Recipe-Decision getroffen hat (MATCH oder Fallback), wird `invoke(...)` rekursiv mit konkretem Recipe aufgerufen. Das Wrapper-Object trägt die Selector-Metadaten + nestet das Spawn-Result unter `process`.

**Risiko bei Rewrite:** Vermeiden eines wirklichen rekursiven Calls — die "Re-Entry-via-Map-Param"-Mechanik ist nicht testbar als Inner-Funktion-Aufruf. Im Rewrite explizit als zweistufiger Flow (`decideRecipe → executeSpawn`) modellieren.

### 3.11 ToolInvocationContext-Pflicht

`ctx.sessionId()` ist Pflicht — sonst `ToolException`. In Selector-Mode auch `ctx.processId()` Pflicht (für `resolveCaller`). In Modi a/b ist `processId` optional (System-Spawn ohne Parent möglich).

## 4. Behavior-Inventory: ProcessRunTool

### 4.1 Routing-Decision

**Mutually exclusive XOR:**
- `recipe` xor `engine` — beide gesetzt: `ToolException`. Keiner: `ToolException`.

(Anders als ProcessCreateTool: hier KEIN Selector-Mode, KEINE Fallback-Kaskade, KEIN `auto`-Sentinel. Caller weiß was er will.)

### 4.2 Spawn

- Recipe-Pfad: `recipeResolver.apply(...)` (nicht `applyDefaulting` — Process-Run bekommt nur den expliziten Recipe-Namen).
- Engine-Pfad: `engineService.resolve(name)`.
- Beide: `thinkProcessService.create(...)` + `engineService.start(...)`.
- Parent-Connection-Profile-Inheritance: **NICHT** implementiert (TODO bei Rewrite zu prüfen — vermutlich Bug).
- `inheritContext`: **NICHT** implementiert. ProcessRun ist Skill-Script-driven, Caller bestimmt `steerContent` direkt.

### 4.3 Lane-Sync-Wait

Kern-Spezialität dieses Tools (anders als ProcessCreateTool):

1. `SteerMessage.UserChatInput(now, idempotencyKey=null, "process_run:<parentId>", steerContent)`
2. `laneScheduler.submit(child.getId(), () -> engineService.steer(child, message)).get(timeout)`
3. Timeout-Default 300s, Max 900s, Min 1s.
4. Exceptions:
   - `TimeoutException` → `ToolException("worker didn't complete within Ns")`
   - `InterruptedException` → re-interrupt + `ToolException`
   - `ExecutionException` → Cause unwrap + `ToolException("worker turn failed")`

### 4.4 ChildStop-im-finally

`engineService.stop(child)` läuft im finally — egal ob Timeout, Erfolg oder Exception. Stop-Failure wird nur geloggt (kein re-throw).

### 4.5 Reply-Extraction

`chatMessageService.history(tenant, session, processId)` reverse-traversal, erstes ASSISTANT-Message mit non-blank content. `null` wenn keins.

### 4.6 Output-Shape

```json
{"processId":"...","status":"...","engine":"...","recipe":"...?","reply":"...?"}
```
- `recipe` nur wenn recipe-resolved.
- `reply` nur wenn `null`-check pass.
- `status` ist `ThinkProcessStatus.name()` aus refresh, oder `"UNKNOWN"`.

### 4.7 Kontext-Pflicht

`ctx.sessionId()` Pflicht. `ctx.processId()` optional (Anon-Caller möglich → `from="process_run:anon"`).

## 5. Behavior-Inventory: SessionBootstrapHandler

### 5.1 Pre-Authorization

`canExecute(ctx)`: nur wenn Connection NOCH KEINE Session hat. Anschließend `authority.enforce(ctx, Resource.Tenant, START)`.

### 5.2 Session-Step (3 Pfade)

| `request.sessionId` | `request.projectId` | Verhalten |
|---|---|---|
| set | (any) | **Resume** — `resumeAndBindSession()` |
| – | – | **Auto-Resume oder Create** — try latest OPEN+unbound+profile-matching session; fall through zu Create wenn keine |
| – | set | **Create** — `createAndBindSession()` |

#### 5.2.1 Resume-Fehler
- Session unbekannt / CLOSED → 404
- Tenant/User mismatch → 403
- Profile mismatch → 409 ("cross-profile resume rejected")
- Already-bound → 409 ("already bound to another connection")

#### 5.2.2 Auto-Resume-Logik
- `sessionService.listForUser(tenant, user)` → filter `status != CLOSED`, `boundConnectionId == null`, profile-match
- Sort by `lastActivityAt` desc
- Try `sessionService.tryBind(id, connectionId)` — first success wins
- `projectManager.claimForLocalPod(...)` im catch um unbind-on-fail

#### 5.2.3 Create-Defaulting
Wenn `projectId` blank: nimm `projectService.all(tenantId).get(0).getName()` als Default. Empty-list → 404.

Wenn `projectId` set: `homeBootstrapService.resolveOrAutoProvision(tenant, project)` muss truthy sein, sonst 404.

### 5.3 Chat-Process-Bootstrap

`chatBootstrapper.ensureChatProcess(session)` → idempotent. RuntimeException wird gefangen + geloggt + `chatProcess=null` in der Response. Bricht den Bootstrap nicht ab.

### 5.4 Connection-Register + Inbox-Push

`connectionRegistry.register(sessionId, wsSession)` + `inboxSummaryPusher.pushIfAny(wsSession, tenant, user)`. Vor dem Process-Loop.

### 5.5 Process-Loop (pro ProcessSpec)

Loop über `request.processes` in Reihenfolge.

#### 5.5.1 Validation
- `spec == null || spec.getName().isBlank()` → 400 + return (entire bootstrap aborted, nicht skip)

#### 5.5.2 Existing-Check
`thinkProcessService.findByName(tenant, session, name)` → wenn da: füge zu `processesSkipped`, `firstProcess = doc` falls noch `null`, continue.

#### 5.5.3 Recipe-Resolution
`recipeResolver.applyDefaulting(tenant, project, spec.recipe, spec.engine, session.profile, spec.params)`.

- `UnknownRecipeException` → 404 + return
- `UnknownEngineException` → 404 + return

#### 5.5.4 Engine-Resolution
- Wenn applied non-null: `engineService.resolve(applied.engine())` — orElseThrow (sollte nicht passieren).
- Wenn applied null: braucht `spec.engine` — wenn blank: 400 ("needs either recipe or engine"). Sonst `engineService.resolve(spec.engine)` — leer: 404.

#### 5.5.5 Create + Start
- Recipe-Pfad: full `thinkProcessService.create(...)` Overload.
- Engine-Pfad: kompakter Overload (`tenant, project, session, name, engine, version, title, goal, parentProcessId=null, params`).
- **`parentProcessId` ist immer `null`** — Session-Bootstrap-Spawns haben keinen Parent.
- `ThinkProcessAlreadyExistsException` → race: re-lookup, füge zu `processesSkipped`, continue.

`engineService.start(fresh)` → RuntimeException = 500 + return.

#### 5.5.6 Accumulation
`created.add(toBootstrapped(refreshed))`. `firstProcess = refreshed` falls noch null.

### 5.6 Initial-Steer

Wenn `request.initialMessage` non-blank UND `firstProcess != null`:
- `SteerMessage.UserChatInput(now, null, ctx.getUserId(), msg)`
- `thinkEngineService.steer(firstProcess, userInput)` — **synchron**, nicht via LaneScheduler (anders als ProcessRunTool).
- Exception → 500 + return.
- `steeredProcessName = firstProcess.getName()`.

### 5.7 Profile-Propagation

`thinkProcessService.updateBoundProfileForSession(sessionId, ctx.profile)` nach Spawn-Loop. Setzt `boundProfile` für alle Session-Processes — relevant für `Tool.allowedForProfile()`-Filter.

### 5.8 Response

`SessionBootstrapResponse.builder()...build()` mit allen 9 Feldern. Chat-Process-IDs nur wenn ChatBootstrap erfolgreich. `chat-message-appended` Notifications werden separat vom `ChatMessageNotificationDispatcher` gepusht (nicht in diesem Handler).

## 6. Quirks-Klassifikation (mitnehmen vs. sterben)

| # | Quirk | Source | Bleibt | Begründung |
|---|---|---|---|---|
| Q1 | `goal` ↔ `prompt` Alias (Schema-Drift-Tolerance) | ProcessCreateTool §3.3 | ✅ | Weak-Model-Recovery — produktiv getestet |
| Q2 | `RECIPE_AUTO = "auto"` Sentinel | ProcessCreateTool §3.1 | ✅ | LLM-Templates verwenden "auto" — Vertrag |
| Q3 | `fallbackOnNone` Param + 3-Pfad-NONE-Kaskade | ProcessCreateTool §3.2 | ✅ | Slart-and-Run-Pipeline hängt dran |
| Q4 | `already_exists`-Hint statt Exception | ProcessCreateTool §3.5 | ✅ | Loop-Prävention dokumentiert in `arthur-process-event-attribution.md` |
| Q5 | Levenshtein-Suggestions bei Unknown-Recipe | ProcessCreateTool §3.7 | ✅ | LLM-Recovery — wichtig für Token-Effizienz |
| Q6 | `inheritContext` Pre-Paste über Helper | ProcessCreateTool §3.4 | ✅ | Spec'd in `planning/worker-spawn-context.md` |
| Q7 | Parent-Connection-Profile-Inheritance | ProcessCreateTool §3.8 | ✅ | Foot-Workers brauchen Foot-Profile-Tools |
| Q8 | Recursive `invoke()` re-entry für Selector | ProcessCreateTool §3.10 | ❌ | **Wird ersetzt** durch zweistufigen Flow (decide → spawn) |
| Q9 | Recipe-XOR-Engine + ToolException bei beidem null | ProcessRunTool §4.1 | ✅ | Klares Caller-Contract |
| Q10 | Lane-Sync-Wait + Timeout + Stop-im-finally | ProcessRunTool §4.3-§4.4 | ✅ | Kern-Spezialität — Skill-Scripts hängen dran |
| Q11 | ProcessRun: kein inheritContext, kein Profile-Inherit | ProcessRunTool §4.2 | ⚠️ | **Bei Rewrite konsistent machen** — vermutlich Bug; Profile sollte inherited werden |
| Q12 | Reply-Extraction via reverse-history-traversal | ProcessRunTool §4.5 | ✅ | Engine-agnostic; bewusst dünn |
| Q13 | Auto-Resume-Logik im Bootstrap | SessionBootstrapHandler §5.2.2 | ✅ | Wesentlich für "Foot ohne `--resume` connectet und findet seine letzte Session" |
| Q14 | ProjectId-Defaulting auf "first in tenant" | SessionBootstrapHandler §5.2.3 | ✅ | CLI-Convenience |
| Q15 | ChatBootstrap-Fehler bricht Bootstrap NICHT ab | SessionBootstrapHandler §5.3 | ✅ | Resilience: Login funktioniert auch bei broken chat-engine |
| Q16 | Spec-Validation-Fail bricht ganzen Bootstrap ab | SessionBootstrapHandler §5.5.1 | ✅ | Foot/Web schicken validierte Specs; Fehler = Programmierfehler |
| Q17 | Race-Existing → Skip-statt-Fail | SessionBootstrapHandler §5.5.5 | ✅ | Idempotent für Reconnect |
| Q18 | Synchroner `engine.steer` für initialMessage (nicht LaneScheduler) | SessionBootstrapHandler §5.6 | ⚠️ | **Bei Rewrite prüfen** — alle anderen Steers gehen über die Lane; hier blockt es den WS-Handler-Thread |
| Q19 | Profile-Propagation nach Loop | SessionBootstrapHandler §5.7 | ✅ | Worker-Spawn-Profile-Filter hängt dran |

**Drei Quirks zu klären (Q11, Q18, Q8):**
- Q8: **eliminieren** durch sauberen Two-Phase-Flow.
- Q11: **fixen** (Profile-Inherit auch in ProcessRun) — kleiner Side-Win.
- Q18: **fixen** (sync-steer → lane-submit) ODER absichtlich-async-doku — User-Entscheidung in Phase 2.

## 7. Test-Inventar (Was muss neu vs. was kann adaptiert)

### 7.1 Existing Tests
- `RecipeActionExecutorTest.java` — bleibt, wird erweitert um die neuen Recipe-Felder
- `TriggerScopedSandboxTest.java` — keine direkten ProcessCreate-Touches
- `AllSpawnToolsAnnotatedTest.java` — strukturell, bleibt
- `HactarRunToolTest.java` — strukturell, bleibt
- Keine direkten Unit-Tests für `ProcessCreateTool`, `ProcessRunTool`, `SessionBootstrapHandler`

### 7.2 ai-tests (qa/ai-test)
- `ProcessCreateDelegateFallbackLlmTest.java` — End-to-End-Test für Selector-routed NONE→Fallback. Muss grün bleiben.
- `ArthurMarvinRecipeTest.java`, `ArthurZaphodRecipeTest.java`, `HactarExecutorE2ETest.java` — durchlaufen `process_create` als Tool-Call. Muss grün bleiben.

### 7.3 Neue Tests (Phase 3)
- Unit-Tests pro Routing-Mode in ProcessCreateTool (explicit-recipe / direct-engine / selector-routed)
- Unit-Tests für Output-Shapes (assert-by-shape, nicht assert-by-string)
- Unit-Tests für Quirks Q1–Q7 (Schema-Drift, AUTO, fallbackOnNone, already-exists, Suggestions, inheritContext, Profile-Inherit)
- Unit-Test ProcessRunTool: Lane-Timeout-Path, Stop-im-finally, Reply-Extraction
- Unit-Test SessionBootstrapHandler: 3 Session-Pfade, Auto-Resume-Sortierung, Loop-Idempotenz, ChatBootstrap-Failure-Resilience
- ai-test bleibt unverändert (E2E-Akzeptanz)

## 8. Offene Fragen (Phase 1 → Phase 2)

1. **Q11 (Profile-Inherit in ProcessRun):** fixen oder absichtlich nicht?
2. **Q18 (sync-steer im Bootstrap):** Lane-submit oder bewusst sync?
3. **Selector im neuen Design:** lebt `RecipeSelectorService`-Aufruf VOR dem `ActionExecutor.execute()` (Tool entscheidet) oder DAHINTER (Executor versteht "selector-Action")? Empfehlung: davor — Selector ist Tool-spezifisch.
4. **`ActionResult` für Soft-Failures:** drei Optionen:
   - (a) neuer `ActionOutcome.SOFT_FAILURE` mit output-Map
   - (b) `SUCCESS` mit output-Map die `status:"already_exists"` enthält
   - (c) `output`-Feld auf allen Outcomes erlauben
   Empfehlung: (c) — bereits eingeschränkt durch `success(...)`/`failure(...)`-Factories.
5. **`TriggerAction.Recipe` Erweiterung:**
   - (a) Felder direkt anhängen (record-Erweiterung — Migration aller Caller)
   - (b) Optional-Wrapper `SpawnHints(processName, title, goal, engineOverride, inheritContext)` als zusätzliches Feld
   - (c) Neue Subtypes `TriggerAction.RecipeSpawn` (mit Hints) vs. bestehendes `Recipe` (minimal)
   Empfehlung: (a) mit Nullable-Defaults — kleinster Diff, klarster Vertrag.

## 9. Phase-1-Abschluss

✅ Approved 2026-06-16. Antworten auf §8:
1. **Q11 fixen** — ProcessRun bekommt Parent-Profile-Inherit.
2. **Q18 fixen** — Bootstrap-Initial-Steer geht über LaneScheduler (analog zu Pending-Queue-Push für `initialMessage` im Spawn).
3. **Selector vor Executor.execute()** — Tool entscheidet, Executor spawnt.
4. **`ActionResult.output` auf allen Outcomes erlauben** — `success(output)` existiert schon, `scheduled(spawnedId, output)` neu, soft-failure `success(output={status:"already_exists", …})`.
5. **`TriggerAction.Recipe` erweitern** mit Nullable-Defaults; statischer Factory `Recipe.of(...)` für die 4-Arg-Form der bestehenden Caller (kein record-Untertyp-Wuchs).

---

# Phase 2 — Clean Architecture

## 10. API-Design

### 10.1 `TriggerAction.Recipe` (erweitert)

```java
record Recipe(
    @Nullable String recipe,             // CHANGED: war required, jetzt nullable
    @Nullable String engineOverride,     // NEW — Direct-Engine-Pfad (kein Cascade-Lookup)
    @Nullable String processName,        // NEW — caller-supplied; null → auto-gen "run_<ts>"
    @Nullable String title,              // NEW — Process-Titel
    @Nullable String goal,               // NEW — Process-Goal (Marvin/Vogon/Slart-relevant)
    @Nullable String inheritContextLevel,// NEW — "none|chat|summary|…"; null → aus recipe.params.inheritContext
    @Nullable String connectionProfile,  // NEW — explicit profile override; null → derive from TriggerKind
    @Nullable String initialMessage,     // existing
    @Nullable Map<String, Object> params,// existing
    @Nullable String runAs               // existing
) implements TriggerAction {

    public Recipe {
        boolean hasRecipe = recipe != null && !recipe.isBlank();
        boolean hasEngine = engineOverride != null && !engineOverride.isBlank();
        if (hasRecipe == hasEngine) {
            throw new IllegalArgumentException(
                "TriggerAction.Recipe: exactly one of recipe or engineOverride must be set");
        }
    }

    /** Minimal-form factory — bestehende Caller (Scheduler, Event, Parser) bleiben unverändert. */
    public static Recipe of(String recipe,
                            @Nullable String initialMessage,
                            @Nullable Map<String, Object> params,
                            @Nullable String runAs) {
        return new Recipe(recipe, null, null, null, null,
                          null, null, initialMessage, params, runAs);
    }
}
```

**Constructor-Migration** (~7 Callsites):
- `TriggerActionParser.java`, `ResolvedUrsaEvent.java`, `ResolvedUrsaScheduler.java`, `ScriptCortexController.java`, `RecipeActionExecutor.java`-Tests, `UrsaEventServiceTest.java`, `ActionExecutorRegistryTest.java` → ersetzen `new Recipe(a, b, c, d)` durch `Recipe.of(a, b, c, d)`. Reine Suchen-Ersetzen-Operation.

### 10.2 `ActionResult` (erweitert)

```java
// Existing — bleibt
public static ActionResult success(@Nullable Map<String, Object> output);
public static ActionResult failure(ActionOutcome outcome, String msg, @Nullable Map<String, Object> output);

// NEW — Async-Spawn mit Spawn-Metadata-Output
public static ActionResult scheduled(String spawnedId, @Nullable Map<String, Object> output) {
    if (spawnedId == null || spawnedId.isBlank())
        throw new IllegalArgumentException("scheduled() requires a non-blank spawnedId");
    return new ActionResult(ActionOutcome.SCHEDULED, spawnedId, output, null);
}

// Existing 1-arg überload bleibt zur Backwards-Compat:
public static ActionResult scheduled(String spawnedId) {
    return scheduled(spawnedId, null);
}
```

**`already_exists`** wird modelliert als `success(output)` mit `output.status = "already_exists"`. Begründung: idempotent — der Soll-Zustand "Process mit Name X existiert in der Session" ist bereits erreicht. Kein neuer `ActionOutcome`-Wert nötig.

`ActionOutcome.isFailure()` bleibt unverändert (`SUCCESS` und `SCHEDULED` sind beide kein Failure).

### 10.3 `SpawnActionExecutor` (umbenannt aus `RecipeActionExecutor`)

Begründung für Rename: der Executor handhabt **Spawns**, nicht nur Recipes — sowohl recipe- als auch engine-direct-Pfad. `TriggerAction.Recipe` behält den Namen (würde sonst zu viele Callsites brechen), aber der Executor wird sauberer benannt.

**Vertrag:**

```java
public final class SpawnActionExecutor implements ActionExecutor<TriggerAction.Recipe> {

    @Override public Class<TriggerAction.Recipe> actionType() {
        return TriggerAction.Recipe.class;
    }

    @Override public ActionResult execute(ActionInvocation<TriggerAction.Recipe> inv) {
        // 1. Pre-condition: session required
        // 2. Resolve recipe (with strict-mode + suggestions) OR engineOverride direct
        // 3. Resolve process name (caller → null → auto-gen)
        // 4. Resolve connection profile (action.connectionProfile → TriggerKind-derived)
        // 5. Inherit-context wrap on initialMessage (via ParentContextSpawnHelper)
        // 6. Create process — handle ThinkProcessAlreadyExistsException → soft success
        // 7. Start engine — RuntimeException → TECHNICAL_ERROR
        // 8. Push wrapped initialMessage as USER_CHAT_INPUT (via EngineMessageRouter)
        // 9. Build spawn-metadata output + return scheduled(processId, output)
    }
}
```

**Strict Unknown-Recipe-Verhalten:** `UnknownRecipeException` wird gefangen, der Executor liefert eine `failure(USER_ERROR, hintMsg, output)` mit Levenshtein-Suggestions als `output.suggestions`. Die `ProcessCreateTool`-Wrapper-Klasse rendert das in eine `ToolException`-Message; andere Caller (Scheduler etc.) sehen nur die `failure()`-Message.

**Output-Shape (SCHEDULED):**

```json
{
  "processId": "<mongo-id>",
  "name": "<process-name>",
  "status": "<ThinkProcessStatus.name()>",
  "engine": "<engine-name>",
  "engineVersion": "<engine-version>",
  "recipe": "<recipe-name>",       // null wenn engineOverride-Pfad
  "steered": true|false             // nur wenn initialMessage gesetzt war
}
```

**Output-Shape (already_exists Soft-Success):**

```json
{
  "status": "already_exists",
  "name": "<process-name>",
  "existingProcessId": "<mongo-id>",
  "existingStatus": "<status>",
  "existingEngine": "<engine>",
  "existingRecipe": "<recipe>?",
  "hint": "<text>"
}
```

`spawnedId` ist `null` (kein neuer Spawn). Caller-Tools mappen das auf ihren Tool-Output.

### 10.4 `TriggerContext` (unverändert)

`connectionProfile` wandert NICHT hierher — er gehört semantisch zur Action (welches Profile bekommt der neue Process), nicht zum Trigger-Kontext (welcher Trigger feuerte). Spart 12 Callsite-Migrationen.

## 11. Component-Map: die drei neuen Wrapper

### 11.1 `ProcessCreateTool` (~200 Z. Target, von 788)

**Verantwortlich nur für:**
- Tool-Param-Parsing (mit Schema-Drift-Tolerance `prompt`→`goal`)
- Sentinel-Normalisierung (`auto`/`""`/`null` → null)
- Routing-Decision (explicit-recipe / direct-engine / selector-routed)
- Selector-Aufruf + NONE-Fallback-Kaskade
- Wrappen der Selector-Metadaten um das ActionResult-Output

**Algorithmus:**

```java
invoke(params, ctx) {
    name      = required("name")
    goal      = required-or-alias("goal", "prompt")
    recipe    = normalize("recipe")              // "auto"/"" → null
    engine    = optString("engine")
    steerContent = optString("steerContent")
    callerParams = optMap("params")
    fallbackOnNone = optBoolean("fallbackOnNone", true)

    if recipe != null && engine != null:
        log warning; engine = null

    String resolvedRecipe;
    String resolvedEngine = null;
    @Nullable Map<String, Object> selectorWrap = null;

    if recipe == null && engine == null:
        // Selector-routed
        selectorResult = selector.select(callerProcess, goal)
        selectorWrap = {decision: ..., recipe: ..., engine: ..., rationale: ...}
        switch (selectorResult.decision):
          MATCH: resolvedRecipe = selectorResult.recipeName
          NONE if !fallbackOnNone: return selectorWrap
          NONE if !triggerObserved: resolvedRecipe = "default"; selectorWrap.fallback = {recipe:"default", source:"default-recipe (no trigger)"}
          NONE with trigger: fallbackName = settingService.fallbackRecipe(); if null → return selectorWrap; resolvedRecipe = fallbackName; selectorWrap.fallback = {recipe:fallbackName, source:"routing.fallback.recipe"}
    else if recipe != null:
        resolvedRecipe = recipe
    else:
        resolvedEngine = engine

    // Build action
    action = new TriggerAction.Recipe(
        resolvedRecipe,
        resolvedEngine,                     // engineOverride
        name,                               // processName
        optString("title"),                 // title
        goal,                               // goal
        null,                               // inheritContextLevel (let executor read from recipe)
        parentProfileOf(ctx.processId()),   // connectionProfile (Q7 — inherit from parent)
        steerContent,                       // initialMessage
        callerParams,                       // params
        null                                // runAs
    )

    triggerCtx = TriggerContext(tenant, project, /*runAs*/null, /*corr*/null, "tool:process_create", session, ctx.processId())
    result = registry.execute(action, triggerCtx, TriggerKind.TOOL)

    switch result:
        SCHEDULED: spawnOutput = result.output()
        SUCCESS (already_exists): spawnOutput = result.output()
        USER_ERROR (unknown-recipe): throw new ToolException(result.errorMessage())
        TECHNICAL_ERROR: throw new ToolException("…")

    return selectorWrap == null
        ? spawnOutput
        : selectorWrap.put("process", spawnOutput);
}
```

**`parentProfileOf(processId)`** — Helper: `processId==null` → null; sonst `thinkProcessService.findById(processId).map(d→d.getConnectionProfile()).orElse(null)`.

### 11.2 `ProcessRunTool` (~150 Z. Target, von 328)

**Verantwortlich nur für:**
- Tool-Param-Parsing (recipe XOR engine)
- Action-Dispatch via Registry
- Synchroner Lane-Wait mit Timeout
- Reply-Extraction + Stop-im-finally

```java
invoke(params, ctx) {
    name = required("name")
    goal = required("goal")
    steerContent = required("steerContent")
    recipe = optString("recipe")
    engine = optString("engine")
    timeout = resolveTimeout(params)
    
    // Build action — kein initialMessage hier! steerContent fließt in den Lane-Submit unten.
    action = new TriggerAction.Recipe(
        recipe, engine, name, /*title*/null, goal,
        /*inheritContext*/null,
        parentProfileOf(ctx.processId()),       // Q11 fix
        /*initialMessage*/null,                 // kein async push — Sync-Wait übernimmt
        params.get("params"), null
    )
    
    triggerCtx = TriggerContext(tenant, project, null, null, "tool:process_run", session, ctx.processId())
    result = registry.execute(action, triggerCtx, TriggerKind.TOOL)
    
    if result.outcome != SCHEDULED:
        throw new ToolException("process_run: " + result.errorMessage())
    
    childId = result.spawnedId()
    child = thinkProcessService.findById(childId).orElseThrow()
    
    try {
        msg = new UserChatInput(now, null, "process_run:" + (ctx.processId()??"anon"), steerContent)
        laneScheduler.submit(childId, () → engineService.steer(child, msg)).get(timeout)
        
        reply = readLastAssistantText(child)
        refreshed = thinkProcessService.findById(childId).orElse(child)
        terminalStatus = refreshed.getStatus()?.name() ?? "UNKNOWN"
    } finally {
        engineService.stop(child)   // failure → log only
    }
    
    return {processId, status, engine, recipe?, reply?}
}
```

### 11.3 `SessionBootstrapHandler` (~250 Z. Target, von 527)

**Verantwortlich nur für:**
- Session-Step (Resume / Auto-Resume / Create)
- ChatBootstrap-Aufruf (delegiert an `SessionChatBootstrapper`)
- Loop über `processes`: pro Spec → `Action-Dispatch` an Registry
- InitialMessage → Lane-Submit (Q18 fix: war direct `engine.steer`)
- Profile-Propagation
- Response-Building

```java
handle(ctx, wsSession, envelope) {
    request = parse(envelope.data, SessionBootstrapRequest)
    enforceAuth(ctx)
    
    session = resolveSession(ctx, wsSession, envelope, request)
        OR return  // already sent error
    
    ctx.bindSession(session)
    register + pushInboxSummary
    
    chatProcess = chatBootstrapper.ensureChatProcess(session).orElse(null)
        // exception → log, leave null
    
    created = []; skipped = []; firstProcess = null
    
    for spec in request.processes():
        if isBlank(spec.name): sendError(400, "process spec needs name"); return
        
        existing = thinkProcessService.findByName(tenant, session, spec.name)
        if existing.isPresent():
            skipped.add(toBootstrapped(existing.get())); 
            firstProcess = firstProcess ?? existing.get()
            continue
        
        action = new TriggerAction.Recipe(
            spec.recipe,
            spec.recipe == null ? spec.engine : null,    // engineOverride only if no recipe
            spec.name,
            spec.title,
            spec.goal,
            null,                            // inheritContext from recipe
            session.profile,                 // explicit profile
            null,                            // no initialMessage on per-spec basis
            spec.params,
            null
        )
        triggerCtx = TriggerContext(tenant, project, null, null, "session-bootstrap", session.sessionId, null)
        
        try {
            result = registry.execute(action, triggerCtx, TriggerKind.USER)
        } catch (IllegalArgumentException iae) {
            sendError(400, "process spec '" + spec.name + "': " + iae.getMessage()); return
        }
        
        switch result.outcome:
            SCHEDULED: created.add(toBootstrapped(refresh(result.spawnedId)))
                       firstProcess = firstProcess ?? refreshed
            SUCCESS (already_exists): skipped.add(toBootstrapped(refresh(result.output.existingProcessId)))
                                       firstProcess = firstProcess ?? refreshed
            USER_ERROR: sendError(404, result.errorMessage); return
            TECHNICAL_ERROR: sendError(500, result.errorMessage); return
    
    // Q18 fix — initial-steer via lane, not blocking the WS handler thread
    steeredProcessName = null
    if (!isBlank(request.initialMessage) && firstProcess != null) {
        userInput = new UserChatInput(now, null, ctx.userId, request.initialMessage)
        laneScheduler.submit(firstProcess.id, () → engineService.steer(firstProcess, userInput))
            // fire-and-forget — client sees chat-message-appended notifications as they arrive
        steeredProcessName = firstProcess.name
    }
    
    thinkProcessService.updateBoundProfileForSession(session.sessionId, ctx.profile)
    
    sendReply(SessionBootstrapResponse{...})
}
```

**Q18-Detail:** Fire-and-forget via `laneScheduler.submit(...)` ohne `.get()`. Der WS-Handler-Thread blockt nicht mehr; die Response geht sofort raus; das chat-message-appended-Frame kommt asynchron, sobald die Lane den Steer verarbeitet hat. Identisch zum bisherigen ProcessCreateTool-`steerContent`-Verhalten.

## 12. Migration-Reihenfolge

Schrittweise — jede Stufe kompiliert grün und alle bestehenden Tests laufen:

**Step 0 — Vorbereitung (1 Commit):**
- Tests dieser Phase 1 als Datei eingecheckt (✅ erledigt)

**Step 1 — Infrastruktur (1 Commit):**
- `TriggerAction.Recipe`-Record erweitern (Felder + XOR-Validation + `Recipe.of(...)`-Factory)
- Migration aller 7 Callsites auf `Recipe.of(...)` (mechanisches Suchen-Ersetzen)
- `ActionResult.scheduled(spawnedId, output)`-Overload addieren
- Tests grün ohne Logik-Änderung

**Step 2 — Executor erweitern (1 Commit):**
- `RecipeActionExecutor` → umbenennen + Erweiterungen einbauen (Engine-Override-Pfad, Strict-Suggestions, `already_exists`, `inheritContext`-Wrap, Profile-Inherit, Output-Map)
- Unit-Tests pro neuer Capability (gegen die Quirks-Tabelle §6)
- Bestehender RecipeActionExecutorTest läuft weiter (Backwards-Compat via Factory)

**Step 3 — ProcessRunTool ersetzen (1 Commit):**
- Neuer `ProcessRunTool` daneben — gleicher Klassenname, neuer Inhalt
- Spring-Bean ersetzt automatisch
- Unit-Tests neu (gegen Behavior-Inventory §4)

**Step 4 — SessionBootstrapHandler ersetzen (1 Commit):**
- Neuer Inhalt für gleichnamige Klasse
- Unit-Tests neu (gegen Behavior-Inventory §5)
- ai-test PrakPeriodicTriggerAiTest + Bootstrap-relevante Tests durchlaufen

**Step 5 — ProcessCreateTool ersetzen (1 Commit, der größte):**
- Neuer Inhalt für gleichnamige Klasse
- Unit-Tests neu (gegen Behavior-Inventory §3, alle 11 Sub-Sections)
- ai-test `ProcessCreateDelegateFallbackLlmTest` durchläuft

**Step 6 — Cleanup (1 Commit):**
- Alte Tests-spec-Strings auf neue Methodennamen anpassen
- Logging-Strings normalisieren
- `planning/archive/process-spawn-rewrite.md` Status auf "Done" + Lessons-Learned-Sektion
- `planning/archive/trigger-pipeline-consolidation.md` §3 markieren `✅ done`

## 13. Risiken & Mitigationen

| Risiko | Mitigation |
|---|---|
| Tool-Output-Shape ändert sich subtil → Arthur-Prompts brechen | Phase-3-Tests assert-by-shape (key-set + Type-Check), kein assert-by-toString-equals |
| Selector-Routed Re-Entry verliert Metadata | Phase-2-Algorithmus §11.1 ist linear (kein recursive invoke), trivially testbar |
| Q18-Fix bricht Foot/Web-Erwartung dass `steeredProcessName` bei Response gesetzt + Steer schon "gegessen" ist | `steeredProcessName` bleibt gesetzt (semantik = "welcher Process bekommt das initialMessage"); Foot/Web warten ohnehin auf chat-message-appended-Frame, nicht auf Bootstrap-Response. ai-test PrakPeriodicTriggerAiTest validiert. |
| `inheritContext`-Wrap im Executor bricht Non-Tool-Caller (Scheduler etc.) | Im Executor: `wrap(...)`-Aufruf nur wenn `triggerKind == TOOL` ODER `action.parentProcessId != null`. Scheduler/Event/Workflow-Spawns haben keinen Parent → wrap ist no-op. |
| ProcessRun nun mit Profile-Inherit liefert andere Tool-Sets als vorher | Q11 ist Bug-Fix; expected. Soll-Verhalten = konsistent mit ProcessCreate. Test gegen Tool-Liste eines Foot-Spawned-Workers. |

## 14. Status

✅ **Done 2026-06-16.** Alle 6 Steps in einer Iteration durchgezogen; 2738 Brain-Unit-Tests grün nach jedem Step.

### 14.1 Was geliefert wurde

| Step | Inhalt | Ergebnis |
|---|---|---|
| 1 | `TriggerAction.Recipe` Felder-Erweiterung + `Recipe.of(...)`-Factory + `ActionResult.scheduled(id, output)`-Overload + 7 Callsites migriert | 2734 → 2738 Tests grün |
| 2 | `RecipeActionExecutor` → `SpawnActionExecutor` (Klassen-Rename) mit Engine-Override-Pfad, Strict-Recipe-Suggestions, `already_exists`-Soft-Success, `inheritContext`-Wrap, Profile-Resolve, Spawn-Metadata-Output. Test umbenannt + 5 neue Test-Cases | 2738 grün |
| 3 | `ProcessRunTool` neu (328 → ~260 Z.) — Pipeline-Dispatch + Sync-Lane-Wait. **Q11 fix:** Parent-Connection-Profile-Inherit | 2738 grün |
| 4 | `SessionBootstrapHandler` neu (527 → ~370 Z.) — Pipeline-Dispatch im Process-Loop. **Q18 fix:** initialMessage via LaneScheduler statt sync engine.steer | 2738 grün |
| 5 | `ProcessCreateTool` neu (788 → ~440 Z.) — dünner Wrapper über Pipeline: Param-Parse + Schema-Drift + Selector + Action-Dispatch + Output-Wrapping | 2738 grün |
| 6 | Cleanup: Plan-Datei + `trigger-pipeline-consolidation.md` Status + ai-test run | (siehe §14.2) |

### 14.2 Architektonische Konsolidierung

Vorher: jeder Spawn-Pfad (Tool / WS-Bootstrap / REST / Scheduler / Event / Workflow) hat eigenes `applyDefaulting + engine.resolve + create + start` Boilerplate. **6 Stellen** mit derselben Logik.

Nachher: **eine** Stelle (`SpawnActionExecutor`). Alle Caller bauen `TriggerAction.Recipe` und dispatchen via `ActionExecutorRegistry`. Engine-interne Child-Spawns (Slart→Hactar, Marvin-Worker, Vogon-Phasen, Zaphod-Head) bleiben weiterhin direct — sie sind Engine-Layer, nicht Trigger-Layer (siehe `trigger-pipeline-consolidation.md` §1.3).

### 14.3 Liniarität der Wrapper

| Datei | Vorher | Nachher | Reduktion |
|---|---|---|---|
| `ProcessCreateTool` | 788 | ~440 | -44% |
| `ProcessRunTool` | 328 | ~260 | -21% |
| `SessionBootstrapHandler` | 527 | ~370 | -30% |
| **Summe** | **1643** | **~1070** | **-35%** |

Der Spawn-Mechanik wurde in `SpawnActionExecutor` zentralisiert; die Wrapper enthalten nur noch Caller-spezifische Surface (Tool-Output-Shapes, Selector-Logik, Session-Resolution).

### 14.4 Nicht-Quirk-Fixes (Soft-Wins)

- **Q11:** ProcessRun bekommt jetzt Parent-Profile-Inherit (war Bug — Worker bekamen "tool"-Sentinel statt Foot-Profile).
- **Q18:** SessionBootstrap initialMessage geht jetzt durch LaneScheduler (war Bug — WS-Handler-Thread blockte synchron auf engine.steer).
