# Trigger-Pipeline-Konsolidierung

> Status: **Draft 2026-06-16.** Triggered durch die Beobachtung dass
> Hooks heute einen eigenen Dispatcher haben (`HookDispatcher` →
> `JsHookRunner`/`LlmHookRunner`), während Scheduler/Event/Tool/
> Workflow alle durch `ActionExecutorRegistry` + `TriggerAction`
> gehen. Ziel: alle User-konfigurierten Trigger auf eine gemeinsame
> Verarbeitungs-Pipeline bringen.
>
> **Erledigt in dieser Session (2026-06-16):** Audit + erste 3 Items
> (siehe §2). Die größeren Migrations + Hooks-Integration sind als
> separate Iteration eingeplant.
>
> Siehe: `specification/public/scheduler.md`, `specification/hooks.md`,
> `specification/public/trigger-actions.md`, `planning/archive/script-architect-executor-split.md`.

## 1. Audit-Ergebnis

### 1.1 Was sauber ist ✅

- Alle 4 produktiven Trigger (`SCHEDULER`/`EVENT`/`TOOL`/
  `WORKFLOW`) routen wirklich durch
  `actionExecutorRegistry.execute(action, ctx, kind)`
- `TriggerAction` ist `sealed` mit 3 Subtypes (Recipe/Script/Workflow),
  exakt 1:1-Mapping auf 3 Executors
- `TriggerContext`-Shape ist einheitlich (tenant + project required,
  parent-IDs optional)
- `ScopeLevel` (PROCESS_SCOPED / TRIGGER_SCOPED) ist klar definiert

### 1.2 Lose Enden (priorisiert)

| # | Lose Enden | Erledigt? | Risk |
|---|---|---|---|
| 1 | `TriggerKind.MANUAL` war totes Code → ersetzt durch `USER` für direkte User-API-Calls | **✅ done** | low |
| 2 | `TriggerKind.WORKFLOW_TASK` → `WORKFLOW` Rename | **✅ done** | low |
| 3a | `ScriptCortexController.generate` umgangs `ActionExecutorRegistry` → migriert mit neuem `slart-script-author`-Recipe | **✅ done** | low (pilot) |
| 3b | `ProcessCreateTool` umgeht Pipeline + macht eigenes Selector-Routing | **✅ done** (`planning/archive/process-spawn-rewrite.md`) | high (LLM-zentraler Pfad) |
| 3c | `ProcessRunTool` umgeht Pipeline (load + steer pattern) | **✅ done** | medium |
| 3d | `SessionBootstrapHandler` spawnt session-startup direct | **✅ done** | high (Login-kritisch) |
| 4 | `TriggerContext.parentSessionId` nullable im Type, aber required vom SpawnActionExecutor (Contract leakt) | **✅ done** (sealed split → `Standalone` / `Sessioned`) | low |
| 5 | Naming-Asymmetrie Ursa: `UrsaScheduler`/`UrsaEvent` haben Prefix, Action-Layer (generic) nicht | dokumentiert | cosmetic |
| 6 | Spec-Promotion `specification/public/trigger-actions.md` → `specification/public/trigger-actions.md` (Events sind bereits durch `specification/public/events.md` abgedeckt) | **✅ done** | low |
| 7 | Hooks haben eigenen Dispatcher (`HookDispatcher`) und eigene Action-Surface (`HookType.JS/LLM`) — nicht durch `ActionExecutorRegistry` | **✅ done** (`planning/archive/hook-trigger-unification.md`) | medium |

### 1.3 Bewusst nicht-migrierbar (Engine-interne Child-Spawns)

Diese rufen `thinkProcessService.create` direkt und sollen **nicht**
auf die Pipeline umgestellt werden — sie haben Engine-spezifische
Kontrolle über Parent-Param-Inheritance:

- `SlartibartfastEngine` (executeChildIfNeeded / executeDirectChild)
- `MarvinEngine` (worker spawning)
- `VogonEngine` (phase worker spawning)
- `ZaphodEngine` (head spawning)
- `AgrajagSpawnerService` (tool-health diagnostic)

Diese gehören zum Engine-Layer, nicht zum Trigger-Layer.

## 2. Erledigt (2026-06-16)

### 2.1 `TriggerKind` aufgeräumt

```diff
  enum TriggerKind {
      SCHEDULER,
      EVENT,
-     WORKFLOW_TASK,
+     WORKFLOW,
      TOOL,
-     MANUAL
+     USER
  }
```

`USER` ist semantisch klarer als das alte unspezifische `MANUAL`:
explizit für direkt User-getriggerte API-Calls (Cortex
`POST /scripts/generate`, Admin „Run now"-Buttons, etc.).

### 2.2 `slart-script-author.yaml` Recipe

Companion zu `slart-and-run`:

| Recipe | planOnly | Use case |
|---|---|---|
| `slart-and-run` | `false` | Free-text goal → generate + execute via Hactar |
| `slart-script-author` | `true` | Cortex Generate/Update: nur Code, kein Execute |

Beide: `engine: slartibartfast`, `outputSchemaType: SCRIPT_JS`.

### 2.3 `ScriptCortexController.generate` migriert

Vor:
```java
thinkProcessService.create(tenant, projectId, sessionId, ...,
        SlartibartfastEngine.NAME, SlartibartfastEngine.VERSION,
        "Script Cortex generation", request.getPrompt(), ...,
        engineParams /* mit hardcoded outputSchemaType + planOnly */,
        "slartibartfast", null, null, null);
```

Nach:
```java
actionExecutorRegistry.execute(
        new TriggerAction.Recipe(
                "slart-script-author",
                null,
                overrideParams /* nur dynamische Felder */,
                userId),
        triggerCtx,
        TriggerKind.USER);
```

Engine-Param-Hardcoding (outputSchemaType, planOnly) lebt jetzt im
Recipe. Caller liefert nur dynamische Felder (mode,
userDescription, existingScriptRef, failureReason).

**Tests:** 2709 Brain-Unit-Tests grün; `HactarExecutorE2ETest`
ai-test grün.

## 3. Offene Migrations (Item #3b/c/d)

### 3.1 ProcessCreateTool (Item #3b)

**Scope:** ~700 Zeilen, **zentraler LLM-Spawn-Pfad**.

Aktueller Pfad:
1. Tool-call kommt aus LLM mit `{name, goal, recipe?, engine?, params, …}`
2. Selektor-Routing (`RecipeSelectorService`) wenn weder recipe noch engine gesetzt
3. Fallback auf `routing.fallback.recipe` (jetzt `slart-and-run`) bei NONE
4. Spawn via `thinkProcessService.create(...)`
5. Optional initialMessage in Pending-Queue

Vor der Migration:
- **TriggerAction.Recipe muss erweitert werden** um Override-Felder:
  - `engine` (für `engine="ford"`-Direct-Spawn ohne Recipe)
  - `name` (caller-supplied process name; heute auto-generiert)
  - `title` (heute aus `titleFor()` derived)
  - eventuell `promptOverride` (heute selten genutzt, aber strukturell drin)
- Selektor-Routing bleibt im `ProcessCreateTool` (vor dem Action-Dispatch).
  RecipeActionExecutor bekommt nur fertig resolvtes Recipe.
- Direct-Engine-Pfad (recipe=null + engine=…) braucht eventuell
  einen neuen `TriggerAction.Engine`-Subtyp ODER `TriggerAction.Recipe`
  akzeptiert `recipe="${engine}"`-Konvention.

**Risk:** High — alle Engines (Arthur, Eddie, Ford, Marvin, Vogon)
nutzen process_create via Tool-Call. Bugs hier kratzen alles.

**Empfehlung:** eigene Iteration mit dediziertem ai-test.

### 3.2 ProcessRunTool (Item #3c)

Analog zu ProcessCreateTool aber für „load existing + steer".
Kleiner als 3b (geringere Selektor-Logic), aber gleicher Pattern.
Sollte nach 3b kommen damit die TriggerAction-Erweiterungen
wiederverwendet werden.

### 3.3 SessionBootstrapHandler (Item #3d)

Session-Bootstrap spawnt den initialen Process beim ersten
Connect (Arthur/Eddie). Heute direct via `thinkProcessService.create`
mit Session-Profile-spezifischen Defaults.

**Sollte auf RecipeActionExecutor migrierbar sein**, sobald
TriggerAction.Recipe die Engine-Override-Felder hat. Risk wegen
Login-Kritikalität: hier definitiv ai-test mit echtem Foot-Subprocess
notwendig.

## 4. Hooks-Integration (Item #7)

**Eigenes größeres Item** — kommt nach den Migrations 3b-d ODER
parallel, weil unabhängig.

Geplante Schritte (Detail in separater Planungs-Datei wenn dran):

1. `TriggerKind.HOOK` ergänzen
2. `_vance/hooks/` Rename auf `_vance/ursahooks/` (oder beibehalten,
   nur Klassen-Rename `Hook* → UrsaHook*`)
3. `HookDef.type` (JS/LLM) → `HookDef.action: TriggerAction`
4. Neuer `TriggerAction.LightLlm`-Subtype für LLM-emits-action-list-
   Semantik (oder Hook-LLM verschwindet zugunsten von
   `TriggerAction.Recipe(slart-and-run)`)
5. `JsHookRunner` ersetzt durch `ScriptActionExecutor`
6. `HookDispatcher` wird dünner Adapter:
   Lifecycle-Event → findHookDefs → `actionExecutorRegistry.execute`

## 5. Item #4 — TriggerContext-Type-Split

**Problem:** `TriggerContext.parentSessionId` ist `@Nullable` im
Type, aber `RecipeActionExecutor` enforced non-null zur Laufzeit.

**Optionen:**

a) **Sealed Subtypes:**
   ```java
   sealed interface TriggerContext
           permits StandaloneTriggerContext, SessionedTriggerContext {
       String tenantId();
       String projectId();
       // ... shared
   }
   ```
   ActionExecutor-Signatur kann den geforderten Subtype angeben.
   Aufwand: ~half day, alle Caller müssen den richtigen Subtype bauen.

b) **Builder-Validation:** `TriggerContext.builder().forRecipeSpawn()`
   enforced sessionId zur Build-Time. Compile-Safety verloren,
   Runtime-Safety gewonnen.

c) **Status quo bleibt** — Runtime-Check ist OK, der Cost-Benefit
   ist klein.

**Empfehlung:** (c) bis ein konkreter Bug-Fall auftritt, dann (a).

## 6. Reihenfolge-Vorschlag

**Prio 1 (kann sofort):**
- Item #6: Spec-Aufräumarbeiten (`specification/ursaevents.md`,
  `specification/public/trigger-actions.md` aus `planning/` promovieren) —
  pure Doku-Arbeit, kein Code-Risk

**Prio 2 (nächste Iteration mit klarem Kopf):**
- Item #3b ProcessCreateTool — der dicke Brocken; braucht
  TriggerAction.Recipe-Erweiterungen + dedizierten ai-test
- Parallel: Item #7 Hooks-Integration (unabhängig vom ProcessCreate-Pfad)

**Prio 3 (Folgearbeit):**
- Item #3c ProcessRunTool
- Item #3d SessionBootstrapHandler
- Item #4 TriggerContext-Type-Split (cosmetic; bei Bug-Anlass)

## 7. Status für diese Session

✅ Audit abgeschlossen
✅ Quick-Wins (#1, #2, #3a) erledigt — 2709 Tests grün
⏳ Substanzielles offen — eigene Iteration

**Empfehlung:** Erstmal das System im Chat real testen (`slart-and-run`,
Cortex Generate/Update, Hactar-Run via Scheduler), Feedback sammeln,
dann mit konkreten Prioritäten in die nächste Refactor-Iteration.
