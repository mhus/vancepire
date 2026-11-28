# Vancetope — `process_create_delegate`

> Ein Tool das einen neuen Think-Process startet, **ohne dass der Caller den Recipe-Namen kennen muss**. Stattdessen beschreibt der Caller die Aufgabe in natürlicher Sprache; ein bundled Selector-Recipe wählt aus dem Project-Recipe-Inventar den passenden Eintrag und delegiert an den existierenden `process_spawn`-Spawn-Pfad. Wenn nichts passt: `decision: NONE` — der Caller entscheidet über den Fallback (typisch: Slartibartfast spawnen für eine fresh generierte Strategy, oder den User um Klarstellung bitten).
>
> Das Tool ist **die Antwort auf das Engine/Recipe-Auswahl-Problem**: jede Caller-LLM-Schicht (Arthur, Marvin's PLAN, Slart's PROPOSING) hat heute implizit Recipes ausgewählt, oft mit Pattern-Bleed-Effekten ("Slart erfindet Adams-Essay-Pipeline für Notizen-Aufgabe"). Mit `process_create_delegate` wird die Auswahl in eine explizite, dokumentierte Schicht zentralisiert.
>
> Siehe auch: [recipes](recipes.md) | [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [slartibartfast-engine](slartibartfast-engine.md)

---

## 1. Abgrenzung — wann welches Tool?

Vancetope hat zwei komplementäre Spawn-Tools für LLM-Caller:

| Tool | Caller weiß | Schema-Hauptparam | Use Case |
|---|---|---|---|
| `process_spawn` | Recipe-Name | `recipe: <name>` | "Spawn `essay-pipeline` für mich" — Recipe-Wahl ist getroffen, hier ist die Spec. |
| `process_create_delegate` | Aufgabe | `task: <description>` | "Schreib mir ein kurzes Essay über X" — System soll passende Recipe finden. |

Beide existieren parallel — kein Replacement. Der LLM wählt basierend darauf, was er hat. Wenn beides verfügbar ist (Recipe-Name UND Beschreibung), gewinnt die explizite Form (`process_spawn`) — Caller-Intent ist klar.

**Direkter `engine: <name>`-Spawn** über `process_spawn` bleibt unverändert für advanced cases. `process_create_delegate` arbeitet nur mit Recipe-Resolution.

---

## 2. Architektur

```
Caller (Arthur, Marvin's PLAN-LLM, manueller CLI-Aufruf, …)
  │
  ├── process_create_delegate({ name, task, … })
  │
  ▼
ProcessCreateDelegateTool                       [vance-brain.tools.process]
  │
  ├── RecipeSelectorService.select(callerProcess, task)
  │   │
  │   ├── EngineCatalog.renderForPrompt()       [bundled engines.yaml]
  │   ├── RecipeLoader.listAll(tenant, project) [project + tenant + bundled]
  │   ├── single LLM call (callerProcess's model preferences)
  │   └── parse → { decision: MATCH|NONE, recipe, rationale }
  │
  ▼
  ├── decision == NONE → return decision (kein Spawn)
  │
  └── decision == MATCH → ProcessCreateTool.invoke({ recipe: <picked>, … })
                            │
                            ▼
                          regulärer Spawn-Pfad mit Cascade-Resolution,
                          Profile-Inheritance, Engine-Start, optionalem
                          initialem Steer.
```

Drei Eigenschaften, die wichtig sind:

1. **Synchroner LLM-Call, kein Sub-Process-Spawn** für die Selektion. Eine Round-Trip pro `delegate`-Aufruf.
2. **Existing `ProcessCreateTool` als Spawn-Backend** — keine duplicierte Spawn-Logik. Nach erfolgreicher Auswahl unterscheidet sich nichts vom direkten `process_spawn`-Aufruf.
3. **`NONE` ist first-class**, kein Fehler. Der Caller bekommt das Decision-Objekt zurück und entscheidet über den Fallback.

---

## 3. Tool-Contract

### 3.1 Schema

```json
{
  "name":         "<stable process name, unique per session>",
  "task":         "<natural-language task description>",
  "title":       "<optional human-readable title>",
  "steerContent":"<optional initial USER_CHAT_INPUT>",
  "params":      { … }
}
```

`name` und `task` sind Pflicht. `title`, `steerContent`, `params` werden 1:1 an den nachgelagerten `process_spawn`-Aufruf weitergereicht (mit der gleichen Semantik).

### 3.2 Output

```json
{
  "decision":  "MATCH" | "NONE",
  "recipe":    "<recipe-name>" | null,
  "engine":    "<engine-name>" | null,
  "rationale": "<warum dieses Recipe oder warum NONE — 1-2 Sätze>",
  "process":   { … }   // nur bei decision=MATCH; das Output von ProcessCreateTool
}
```

Bei `NONE` ist `process` nicht gesetzt — kein Spawn fand statt. Der Caller-LLM kann anhand der `rationale` entscheiden, ob er mit einer präziseren `task`-Beschreibung erneut anruft, Slartibartfast spawnt oder den User um Klarstellung bittet.

---

## 4. Selector-Internals

### 4.1 Engine-Catalog

`vance-defaults/catalog/engines.yaml` ist die kuratierte Beschreibung aller Engines. Pro Engine: `purpose`, `when_to_use`, `not_for`. Statisch zur Boot-Zeit von `EngineCatalog` geladen, im Selector-Prompt als markdown-Liste eingebettet.

```yaml
engines:
  vogon:
    purpose: "Deterministic linear / branching pipeline runner …"
    when_to_use: "Workflow shape is known in advance. …"
    not_for: "Tasks where the shape of the plan only emerges …"
```

Neue Engine? Eintrag anhängen. Kein Code-Change. Catalog ist Quelle für die "welche Engine löst was"-Heuristik des Selectors.

### 4.2 Recipe-Inventar

`RecipeLoader.listAll(tenantId, projectId)` aggregiert über die Cascade (Project → Tenant → bundled defaults). Im Inventar landen nur user-pickable Recipes:

- `_slart/*` ausgeschlossen (Slart's eigene Outputs sind keine human-curated Workflows)
- `_*` (führender Underscore) ausgeschlossen (System-internal)
- Limit `RECIPE_LIST_LIMIT = 50` als Kappe für Prompt-Größe

Pro Recipe wird `name`, `engine` und `description` an den Selector-Prompt übergeben. **Recipe-Description-Qualität ist Vorbedingung für gute Selector-Performance** — dünn beschriebene Default-Recipes werden tendenziell falsch gemattcht oder ignoriert.

### 4.3 Selector-Prompt

System-Prompt (statisch):
- Output-Schema mit `decision: MATCH|NONE`, `recipe`, `rationale`
- Decision-Regeln: MATCH nur bei verbatim-Recipe-Namen; NONE wenn unklar oder kein Fit
- Selection-Guidance: match auf Intent, nicht Surface-Wörter; "NONE" ist eine respektable Antwort

User-Prompt (per Aufruf):
- Engine-Catalog (gerendert)
- Recipe-Inventar (Liste mit name/engine/description)
- Task-Beschreibung
- "Pick the matching recipe (or NONE) and emit a single JSON object now."

### 4.4 Existence-Check als Defense-in-Depth

Auch wenn der Selector-Prompt explizit "no inventing names" sagt: nach Parse prüft `RecipeSelectorService` ob der returned `recipe`-Name verbatim im Inventar steht. Wenn nicht → `NONE` mit Diagnose `"unknown recipe '<x>' — not in inventory"`. Symmetrisch zum bestehenden `marvin-recipe-allowed-recipes-exist` Validator in [Slart's VALIDATING-Phase](slartibartfast-engine.md).

### 4.5 LLM-Konfiguration

Der Selector ruft das LLM mit den **Model-Präferenzen des Caller-Processes** auf — über `ChatBehaviorBuilder.fromProcess(callingProcess, settings, resolver)`. Damit erbt der Selector dieselbe Provider/Modell-Wahl wie der Caller; keine eigene Konfiguration nötig.

In Tests wird `buildChat()` (package-protected) überschrieben, um die Credential-Cascade zu umgehen.

---

## 5. Decision-Flow für den Caller-LLM

```
Hat der Caller einen konkreten Recipe-Namen?
├── Ja → process_spawn(recipe=<name>, …)
└── Nein → process_create_delegate(task=<description>, …)
            │
            ▼
       decision == ?
            ├── MATCH → spawned, return { process: …, … }
            └── NONE → fallbackOnNone? (default: true)
                        ├── true  → SlartibartfastFallback:
                        │             1. spawn Slart with task
                        │             2. wait for DONE (≤4 min)
                        │             3. spawn generated recipe
                        │             return { decision: NONE, fallback: { … }, process: … }
                        └── false → return { decision: NONE, rationale: … }
                                     Caller entscheidet manuell:
                                       - präzisere `task`-Beschreibung
                                       - User um Klarstellung bitten
                                       - selber Slart spawnen
```

Der Caller-LLM wählt zwischen `process_spawn` und `process_create_delegate` basierend auf den Tool-Beschreibungen. Decision-Cue: hat er einen Recipe-Namen oder eine Aufgabenbeschreibung?

### 5.1 Fallback-Verhalten

`fallbackOnNone: true` (default) macht das Tool zur **vollen "give-me-a-running-process"-Routing-Schicht**:

- Existing Recipe → 1 LLM-Call, ~5s Latency
- Slart-Fallback (sync) → 1 LLM-Call + Slart-Pipeline, ~60-180s Latency
- Slart fails → return NONE mit Slart-failure-info, kein Spawn

`fallbackOnNone: false` lässt den Caller volle Kontrolle — geeignet für Caller die bei Ambiguität rückfragen wollen statt blind weiterzumachen.

`SlartibartfastFallback` setzt einen harten Wallclock-Cutoff (`WAIT_TIMEOUT = 4min`) — bei Slart-Stuck wird nichts gespawnt.

### 5.2 Sync vs. Async Fallback

`asyncFallback: true` (default `false`): Tool spawnt Slart und returnt sofort mit `outcome: PENDING` + `slartProcessId`. Slart läuft im Hintergrund unter dem Caller-Process (parentProcessId=caller). Wenn Slart CLOSED erreicht, fired der `ParentNotificationListener` ein process-event in die Caller's Pending-Queue. Caller observiert das und kann manuell `process_spawn` mit dem `_slart/<runId>/<name>`-Recipe-Pfad aufrufen.

**Auto-Spawn der generated Recipe entfällt im async-Modus** — der Tool-Call ist unblockiert, der Lifecycle des spawned Recipes liegt beim Caller. Geeignet für Caller-LLMs die nicht 60-180s blockieren können (z.B. Foot-CLI-User-Sessions).

| Mode | Tool-Wartezeit | Auto-Spawn | Caller-Aufgabe |
|---|---|---|---|
| sync (default) | bis Slart DONE | ja | nichts — Recipe ist gespawnt |
| async | sofort | nein | Slart-Event observieren, Recipe spawnen |

---

## 6. Failure Modes & Fallbacks

| Failure Mode | Selector-Verhalten |
|---|---|
| Empty `task`-Description | `NONE` mit `rationale: "empty task description"` (kein LLM-Call) |
| Project hat keine Recipes | `NONE` mit `rationale: "no recipes available …"` (kein LLM-Call) |
| LLM-Call wirft Exception | `NONE` mit `rationale: "LLM call failed: <e.getMessage()>"` |
| LLM antwortet leer / ohne JSON | `NONE` mit `rationale: "LLM reply has no JSON object"` |
| LLM antwortet mit malformed JSON | `NONE` mit `rationale: "JSON parse error: …"` |
| LLM-Decision == `MATCH` aber `recipe` halluziniert | `NONE` mit `rationale: "unknown recipe '<x>' — not in inventory"` |
| LLM-Decision == `NONE` | propagiert mit LLM-rationale |

Pattern: Selector verschiebt jeden Edge-Case auf `NONE` — nie wirft er, nie spawnt er etwas Falsches. Die Caller-Schicht hat ein konsistentes Failure-Pattern.

---

## 7. Was das Tool **nicht** macht

- **Keine asynchrone Disposition**. Der Slart-Fallback wartet synchron — der Caller-LLM ist während der Slart-Pipeline blockiert. Für lange Recipes wäre eine async-Variante (Tool returnt sofort, Slart läuft im Hintergrund, Caller pollt) eine eigene Iteration.
- **Keine Recipe-Generierung im Selector selbst**. Wenn nichts existing passt, übernimmt Slart — der Selector ist single-purpose.
- **Kein Multi-Recipe-Match**. Der Selector wählt höchstens ein Recipe. Bei "do A then B" muss der Caller das in zwei delegate-Calls aufteilen ODER eine Recipe finden, die beide Schritte kapselt.
- **Keine Verzweigung in mehrere Phasen**. Lineare Pipeline durch eine Engine — wenn Phasen nötig sind, das ist ein Vogon/Marvin-Recipe das selber phaste.

---

## 8. Implementierung — Ort

| Komponente | Datei |
|---|---|
| Engine-Catalog (Resource) | `vance-brain/src/main/resources/vance-defaults/catalog/engines.yaml` |
| Catalog-Loader | `vance-brain/.../delegate/EngineCatalog.java` |
| Selector-Service | `vance-brain/.../delegate/RecipeSelectorService.java` |
| Slart-Fallback | `vance-brain/.../delegate/SlartibartfastFallback.java` |
| Tool | `vance-brain/.../tools/process/ProcessCreateDelegateTool.java` |
| Unit-Tests | `vance-brain/src/test/java/de/mhus/vance/brain/delegate/{EngineCatalog,RecipeSelectorService}Test.java` |

Tool wird via Spring `@Component`-Scan automatisch in `BuiltInToolSource` registriert.

---

## 9. Was als Nächstes (offene Iterationen)

| Item | Beschreibung | Zustand |
|---|---|---|
| **E2E-Test** | Probe-Tests gegen UC2/UC3 — zeigt empirisch ob delegate die Halluzinations-Lücke schließt | ✅ erledigt |
| **Recipe-Description-Audit** | Bundled-Default-Recipes haben oft dünne Descriptions; für besseres Matching: einmal durch und auffüllen | ✅ erledigt (engine-default-Tag, web-research polish) |
| **NONE → Slart-Auto-Fallback** | Caller-side Convenience — wenn `delegate` NONE returnt, automatisch Slart spawnen, dann generated recipe spawn | ✅ erledigt (`fallbackOnNone` default true) |
| **Caller-Migration (Arthur)** | DELEGATE-Action: `preset` jetzt optional, ohne preset routet Engine durch `process_create_delegate`. Tool ALLOWED_TOOLS um delegate erweitert. Prompt-Doku in arthur-prompt.md/arthur-prompt-small.md aktualisiert mit beiden Modi und Beispielen | ✅ erledigt |
| **Caller-Migration (Marvin's PLAN)** | WORKER children dürfen jetzt mit oder ohne `taskSpec.recipe` ankommen. Ohne recipe ruft `runWorker` den `RecipeSelectorService` mit `node.goal` als Task-Beschreibung an und nutzt die zurückgegebene Recipe für den Spawn. Validator akzeptiert recipe-lose WORKER (mit non-blank goal). PLAN-system-prompt erklärt beide Modi. EXPAND_FROM_DOC childTemplate.recipe bleibt Pflicht (eigene Iteration). | ✅ erledigt (top-level WORKER) |
| **Marvin EXPAND childTemplate Migration** | `childTemplate.recipe` ist jetzt optional. Wenn weggelassen: jeder materialisierte Child landet recipe-los in Marvin's Pre-order-DFS, und runWorker's `pickRecipeViaSelector` routet ihn beim Spawn. Cost: 1 Selector-LLM-Call pro Item — PLAN-Prompt empfiehlt explicit-binding für sehr große Batches | ✅ erledigt |
| **Selector-Memoization für EXPAND-Batches** | `runExpandFromDoc` ruft den Selector EINMAL auf das childTemplate-goal-template an, bevor `DocumentExpander` materialisiert. Picked recipe wird ins childTemplate eingebrannt — alle N Children spawnen mit derselben Recipe ohne weitere Selector-Calls. Bei NONE: graceful Fallback auf per-child-Selector. Cost-Reduktion: N Calls → 1 Call pro EXPAND-Batch. | ✅ erledigt |
| **Async-Variante des Fallbacks** | `asyncFallback: true` Param am Tool: spawnt Slart und returnt sofort mit `outcome: PENDING` + `slartProcessId`. Caller observiert Slart's terminal event via Parent-Notification (Slart wird mit `parentProcessId=caller` gespawnt). Auto-spawn der generated recipe entfällt im async-Modus — Caller ist verantwortlich. | ✅ erledigt |
| **Catalog-Refresh** | `POST /brain/{tenant}/admin/catalog/engines/reload` triggert ein Re-Reading der bundled `vance-defaults/catalog/engines.yaml` ohne JVM-Restart. Idempotent + thread-safe (synchronized + atomic list-replace). Bei Parse-Fehler bleibt die alte Entry-Liste aktiv. Tenant-scoped per Konvention (jeder Tenant-Admin kann triggern); refresh-Wirkung ist global da Catalog Singleton. | ✅ erledigt |
| **Tenant-Override für Catalog** | ~~Cascade-Pattern (Project / Tenant / Bundled) für engines.yaml analog zu Recipes.~~ Bewusst abgelehnt: Engines sind code-gebunden und fix (heute 6, geplant max 3-5 mehr) — eine neue Engine ist immer ein harter Software-Redeploy. Recipes hingegen sind 10-100+, dynamisch, kit-installierbar — dort lohnt sich Cascade. Tenant-spezifische Engine-Beschreibungen hätten geringe ROI; Engine-pro-Tenant-Deaktivierung wäre besser via Settings/Tool-Allowlists. Bestehender admin-Reload-Endpoint deckt den zentralen Update-Fall. | nicht geplant (architektonisch unpassend) |
| **Multi-Match mit Score** | ~~Selector returnt Top-N Recipe-Vorschläge mit Confidence-Scores statt single-match-or-NONE.~~ Bewusst abgelehnt: keine konkreten Use-Cases, die single-match-or-NONE nicht schon abdeckt. UI-Picker (zeig User 3 Optionen) ist ein Chat-UI-Feature, nicht intrinsisch des Tools. Council-Pattern wird über explizite `council-*`-Recipes gelöst. Fallback-Chain übernimmt Slart-Fallback. Falls ein konkreter Use-Case auftaucht: gezielt nachziehen. | nicht geplant (Solution looking for problem) |
