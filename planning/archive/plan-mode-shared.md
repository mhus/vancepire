# Plan-Mode Shared — Extraktion aus Arthur in engine-agnostische Schicht

> Plan-Mode lebt heute komplett in `ArthurEngine`: Action-Konstanten in
> `ArthurActionSchema`, Handler-Methoden inline in der Engine. Damit
> Eddie (und perspektivisch andere Engines) dieselbe Mechanik nutzen
> können, wandert die Plan-Logik in einen geteilten Service. Arthur
> verhält sich danach **exakt wie heute** — nur dass die Logik nicht
> mehr in der Engine-Klasse sitzt.
>
> Stand: 2026-05-11. **Umgesetzt** unter
> `de.mhus.vance.brain.thinkengine.plan` (PlanModeActionSchema +
> PlanModeService), Arthur dispatcht durch — 820/820 vance-brain-Tests
> grün, davon 16 neue im PlanModeServiceTest. PlanModeEventEmitter
> bleibt aus historischen Gründen unter `vance-brain.arthur`,
> Service importiert cross-package (sauberer Move kann später folgen).

---

## 1. Was bleibt, was wächst, was kommt neu

| Komponente | Modul | Status |
|---|---|---|
| `ProcessMode` (NORMAL/EXPLORING/PLANNING/EXECUTING) | `vance-api` | **Bleibt.** Schon engine-agnostisch. |
| `TodoItem` / `TodoStatus` | `vance-api` | **Bleibt.** |
| `ThinkProcessService.updateMode/setTodos/updateTodoStatuses` | `vance-shared` | **Bleibt.** Atomare Mutationen sitzen schon richtig. |
| `PlanModeEventEmitter` (`todos-updated`, `plan-proposed`, `process-mode-changed` WS-Frames) | `vance-brain` | **Bleibt.** |
| `ArthurActionSchema.TYPE_START_PLAN` etc. | `vance-brain.arthur` | **Verlagert** in neue `PlanModeActionSchema` (shared). Arthur-Schema re-exportiert die Konstanten oder konsumiert sie direkt. |
| Plan-Action-Handler in `ArthurEngine` (`handleStartPlan`, `handleProposePlan`, `handleStartExecution`, `handleTodoUpdate`) | `vance-brain.arthur` | **Verlagert** in neuen `PlanModeService` (shared). Arthur-Engine ruft den Service. |
| `PlanModeActionSchema` (neu, shared) | `vance-brain.thinkengine.plan` | **Neu.** Konstanten + Allow-Set-Helper. |
| `PlanModeService` (neu, shared) | `vance-brain.thinkengine.plan` | **Neu.** Trägt die Handler. |
| `recipe.planMode` Setting (`auto`/`required`/`disabled`) | `vance-brain.recipe` | **Bleibt.** Verbleibt auf der Recipe-Ebene, Service liest sie aus den Engine-Params. |
| Plan-Mode-Tool-Filter (read-only-Cascade in EXPLORING/PLANNING) | Recipe-driven via `allowedToolsRemove: ["@write","@executive","@side-effect"]` | **Bleibt.** Mechanik ist schon recipe-getrieben, nicht engine-spezifisch. |

Vance-Plan-Mode-Spec (`specification/public/plan-mode.md`) bleibt inhaltlich unverändert; nur die Umsetzungs-Anker (Klassennamen) werden aktualisiert.

---

## 2. Zielarchitektur

```
                          ┌──────────────────────────┐
                          │   PlanModeActionSchema   │
                          │   (shared Konstanten)    │
                          │  TYPE_START_PLAN, …      │
                          │  PARAM_PLAN, PARAM_TODOS │
                          └──────────────┬───────────┘
                                         │ konsumiert
                ┌────────────────────────┼────────────────────────┐
                │                        │                        │
       ┌────────▼────────┐      ┌────────▼────────┐      (später) ▼
       │ ArthurActionSchema│      │ EddieActionSchema│      MarvinSchema
       │ (Arthur-spez +    │      │ (Eddie-spez +    │
       │  PlanMode-Set)    │      │  PlanMode-Set)   │
       └────────┬────────┘      └────────┬────────┘
                │                        │
                │       beide rufen      │
                ▼                        ▼
                ┌──────────────────────────┐
                │     PlanModeService      │
                │  handleStartPlan(...)    │
                │  handleProposePlan(...)  │
                │  handleStartExecution(.) │
                │  handleTodoUpdate(...)   │
                │  isPlanModeAction(type)  │
                └──────────────┬───────────┘
                               │
                               ▼
                ┌──────────────────────────┐
                │  ThinkProcessService     │
                │  + PlanModeEventEmitter  │
                └──────────────────────────┘
```

Engines kennen den Service. Wenn die LLM eine Action emittiert, die zum Plan-Mode-Set gehört, wird sie an den Service delegiert. Engine-spezifische Actions (DELEGATE, ANSWER, …) bleiben in der Engine.

---

## 3. `PlanModeActionSchema` — die geteilten Konstanten

Neues Verzeichnis: `vance-brain/src/main/java/de/mhus/vance/brain/thinkengine/plan/`.

```java
package de.mhus.vance.brain.thinkengine.plan;

import java.util.Set;

/**
 * Action-Konstanten + Param-Keys, die jede Engine teilt, die
 * Plan-Mode unterstützt. Verbindlich für ArthurActionSchema,
 * EddieActionSchema und alle künftigen plan-fähigen Engines.
 */
public final class PlanModeActionSchema {

    private PlanModeActionSchema() {}

    /** Engine wechselt in EXPLORING — Tool-Filter klemmt auf read-only. */
    public static final String TYPE_START_PLAN      = "START_PLAN";

    /** Engine geht von EXPLORING in PLANNING und legt die TodoList vor. */
    public static final String TYPE_PROPOSE_PLAN    = "PROPOSE_PLAN";

    /** User hat den Plan akzeptiert → EXECUTING, Tool-Filter relaxed. */
    public static final String TYPE_START_EXECUTION = "START_EXECUTION";

    /** Status-Mutation auf einem oder mehreren Todo-Items. */
    public static final String TYPE_TODO_UPDATE     = "TODO_UPDATE";

    /** Geteilte Param-Keys. */
    public static final String PARAM_PLAN     = "plan";
    public static final String PARAM_SUMMARY  = "summary";
    public static final String PARAM_TODOS    = "todos";
    public static final String PARAM_UPDATES  = "updates";
    public static final String PARAM_NOTES    = "notes";

    /** Alle Plan-Mode-Action-Typen — für `isPlanModeAction` und
     *  Allow-Set-Mischung. */
    public static final Set<String> ALL_TYPES = Set.of(
            TYPE_START_PLAN, TYPE_PROPOSE_PLAN, TYPE_START_EXECUTION, TYPE_TODO_UPDATE);

    public static boolean isPlanModeAction(String type) {
        return type != null && ALL_TYPES.contains(type);
    }
}
```

`ArthurActionSchema` referenziert ab sofort:
```java
public static final String TYPE_START_PLAN = PlanModeActionSchema.TYPE_START_PLAN;
// … oder die Konstanten direkt im Allow-Set bauen, Re-Export entfällt
```

---

## 4. `PlanModeService` — die geteilten Handler

```java
package de.mhus.vance.brain.thinkengine.plan;

import de.mhus.vance.api.thinkprocess.ProcessMode;
import de.mhus.vance.api.thinkprocess.TodoItem;
import de.mhus.vance.api.thinkprocess.TodoStatus;
import de.mhus.vance.brain.thinkengine.PlanModeEventEmitter;
import de.mhus.vance.brain.thinkengine.action.EngineAction;
import de.mhus.vance.brain.thinkengine.action.ActionTurnOutcome;
import de.mhus.vance.brain.thinkengine.ThinkEngineContext;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class PlanModeService {

    private final ThinkProcessService thinkProcessService;
    private final PlanModeEventEmitter planModeEventEmitter;

    /**
     * Centralised dispatch: when the LLM emits a Plan-Mode action, the
     * engine forwards it here. Returns {@code null} when the action
     * isn't a Plan-Mode action — engine handles it itself.
     */
    public @org.jspecify.annotations.Nullable ActionTurnOutcome dispatch(
            EngineAction action, ThinkProcessDocument process, ThinkEngineContext ctx) {
        if (!PlanModeActionSchema.isPlanModeAction(action.type())) return null;
        return switch (action.type()) {
            case PlanModeActionSchema.TYPE_START_PLAN      -> handleStartPlan(action, process, ctx);
            case PlanModeActionSchema.TYPE_PROPOSE_PLAN    -> handleProposePlan(action, process, ctx);
            case PlanModeActionSchema.TYPE_START_EXECUTION -> handleStartExecution(action, process, ctx);
            case PlanModeActionSchema.TYPE_TODO_UPDATE     -> handleTodoUpdate(action, process, ctx);
            default -> null; // unreachable given isPlanModeAction check
        };
    }

    // (per-action handlers — exact bodies copied from ArthurEngine and
    //  adapted to be engine-agnostic: no Arthur-specific tags or logs.)
    private ActionTurnOutcome handleStartPlan(...);
    private ActionTurnOutcome handleProposePlan(...);
    private ActionTurnOutcome handleStartExecution(...);
    private ActionTurnOutcome handleTodoUpdate(...);
}
```

**Engine-agnostisch heißt:** die heute in `handleStartPlan` etc. eingebauten Arthur-Strings („Arthur id='{}' …") werden zu Engine-Name-Variablen. Die Engine reicht ihren Namen (oder den `process.getThinkEngine()` Wert) als Log-Kontext rein, oder der Service liest ihn aus dem Process.

**Was die History-Tagging-Hooks angeht:** `MODE:plan`, `MODE:execute`, `PLAN_STEP_STARTED:*`, `PLAN_STEP_DONE:*` Tags (aus v2) emittiert weiterhin der Handler. Sitzt jetzt im Service, gilt automatisch für jede konsumierende Engine.

---

## 5. Engine-Integration — Dispatch-Pattern

Die action-loop einer Engine kann Plan-Mode-Actions vor dem engine-spezifischen Switch abfangen:

```java
// In ArthurEngine.runTurnFor (Pseudo):
private ActionTurnOutcome handleAction(EngineAction action, ThinkProcessDocument process,
                                       ThinkEngineContext ctx) {
    // 1. Plan-Mode first: shared service if applicable
    ActionTurnOutcome planOutcome = planModeService.dispatch(action, process, ctx);
    if (planOutcome != null) return planOutcome;

    // 2. Arthur-specific actions
    return switch (action.type()) {
        case ArthurActionSchema.TYPE_DELEGATE       -> handleDelegate(action, process, ctx);
        case ArthurActionSchema.TYPE_RELAY          -> handleRelay(action, process, ctx);
        case ArthurActionSchema.TYPE_ANSWER         -> handleAnswer(action, process, ctx);
        // …
    };
}
```

Eddie kriegt dasselbe Muster.

---

## 6. Engine-spezifische Stellschrauben, die im Service Platz brauchen

Manche Aspekte sind nicht uniform zwischen Engines:

- **Recipe-Param `planMode`** (`auto`/`required`/`disabled`) — Service liest aus `process.engineParams`. Engine-spez-frei.
- **Mode-übergangs-Idempotenz** (z.B. `START_EXECUTION` wenn schon EXECUTING) — die Idempotenz-Whitelist sitzt heute in Arthur. Service kennt sie selbst → engine-neutral.
- **Prompt-Variants pro Mode** (`arthur-prompt-exploring.md`, `arthur-prompt-planning.md`) — bleiben recipe-/engine-spezifisch. Service mischt sich da nicht ein.
- **Tool-Filter pro Mode** — recipe-driven (`allowedToolsRemove` in `modes.PLANNING`) — vom Service nicht angefasst.

---

## 7. Tests

| Was | Wo |
|---|---|
| `PlanModeServiceTest` (handle-X jeweils, Atomic-Update-Capture via Mockito) | `vance-brain/.../thinkengine/plan/` |
| `PlanModeActionSchemaTest` (isPlanModeAction, ALL_TYPES korrekt) | dito |
| Arthur-Action-Loop-Tests, die heute Plan-Handler exercisieren | bleiben in Arthur-Test-Verzeichnis. Anpassen: jetzt mocken sie `PlanModeService` |
| Bestehende ArthurPlanModeAutoTriggerTest etc. | bleiben unverändert — End-to-End-Verhalten ist identisch |

Migration der vorhandenen Tests: ~1/3 der ArthurEngineXxxTest-Klassen referenzieren Plan-Handler direkt. Die werden auf den Service umgebogen oder ganz dorthin verschoben.

---

## 8. Umsetzungs-Reihenfolge

1. **`PlanModeActionSchema` anlegen** mit allen Konstanten. `ArthurActionSchema` re-exportiert / referenziert.
2. **`PlanModeService` Skeleton** mit `dispatch(...)` und vier leeren `handleX`-Methoden.
3. **Bodies umziehen.** Aus `ArthurEngine.handleStartPlan/handleProposePlan/handleStartExecution/handleTodoUpdate` jeweils kopieren, Arthur-Strings → engine-name-Variabel, Re-Tests.
4. **`ArthurEngine` umstellen.** Aktion-Loop dispatcht via `planModeService.dispatch` zuerst, sonst eigene Handler. Originale Methoden entfernen.
5. **Test-Migration.** Bestehende Arthur-Tests durchlaufen — die meisten bleiben grün; ein paar müssen ihre Mocks an `PlanModeService` umhängen.
6. **Regression-Lauf.** `wb build vance` + bestehende Plan-Mode-AI-Tests (z.B. `ArthurPlanModeAutoTriggerTest`) laufen unverändert grün.

Jeder Schritt ist ein eigener Commit, einzeln mergebar.

---

## 9. Was es NICHT ist

- **Kein neuer Funktionsumfang.** Plan-Mode tut nach diesem Schritt exakt was sie heute tut. Nur ein Refactor.
- **Kein Recipe-Schema-Change.** `recipe.planMode`, `allowedToolsRemove` etc. unverändert.
- **Kein Wire-Protokoll-Change.** `process-mode-changed`, `todos-updated`, `plan-proposed` Frames identisch.
- **Eddie wird nicht plan-fähig.** Das ist Folgestrecke (`eddie-plan-mode.md`).
- **Keine Recompaction.** Das ist Folgestrecke (`topic-recompaction.md`).

---

## 10. Geschätzter Aufwand

- Extraktion + Refactor: 1,5-2 Tage
- Test-Migration + Regression-Lauf: 0,5-1 Tag
- AI-Test-Regression (ArthurPlanModeAutoTriggerTest sollte grün bleiben): ~10 Min Laufzeit, kein Code

**Gesamt: ~2-3 Tage**, davon ~80% reines Bewegen + Re-Mocking. Die eigentliche Logik ist 1:1 dieselbe.
