# Trigger-Actions — Vereinheitlichtes Spawning-Modell

> Verbindliches Schema für alle Spawn-Aktionen, die von außerhalb des
> Engine-Layers ausgelöst werden — Scheduler, Events, Workflow-Tasks,
> LLM-Tools (`process_spawn`, `script_run_*`,
> `workflow_start`), REST-/WS-Spawns (`ScriptCortexController`,
> `SessionBootstrapHandler`). Eine einzige `TriggerAction`-Sealed-Hierarchie
> mit drei Variants (`Recipe`, `Script`, `Workflow`), eine zentrale
> `ActionExecutorRegistry`, drei `ActionExecutor`-Beans
> (`SpawnActionExecutor`, `ScriptActionExecutor`, `WorkflowActionExecutor`).
>
> Layer:
> - `vance-api`: DTOs (`TriggerAction` sealed, `ScriptSource`)
> - `vance-shared`: YAML-Parsing (`TriggerActionParser` + Document-Loader)
> - `vance-brain`: Executor-Komponenten + Action-Registry
>
> Engine-interne Child-Spawns (Marvin-Worker-Tree, Vogon-Phasen,
> Slart→Hactar, Zaphod-Head, Agrajag) **bleiben absichtlich direct**:
> sie haben Engine-spezifische Parent-Inheritance-Logik und gehören
> zum Engine-Layer, nicht zum Trigger-Layer. Siehe
> `planning/archive/trigger-pipeline-consolidation.md` §1.3.
>
> Siehe auch: [scheduler](scheduler.md) | [events](events.md) |
> [ursahooks](ursahooks.md) | [workflows](workflows.md) |
> [script-engine](script-engine.md)

## 1. Ziel

Eine einzige, deklarative Action-Surface — egal ob ein Scheduler einen
Lauf anstößt, ein externes Event einen Workflow zündet, eine
Workflow-Task einen Sub-Schritt ausführt oder ein LLM-Tool/REST-Call
einen Spawn auslöst. Jede Trigger-Stelle parst dasselbe
`TriggerAction`-Schema und delegiert an denselben Executor.

Vier Spawn-Varianten:

- **Recipe ausführen** — spawnt einen ThinkProcess via Engine + Recipe.
- **Script ausführen, Quelle Document** — JS via `ScriptExecutor`, Code
  liegt im Document-Layer (Kit/Project/Tenant — Cascade wie überall).
- **Workflow starten** — spawnt einen Magrathea-Workflow-Run.

Zusätzlich, **nur** innerhalb von Workflow-Tasks (nicht als
Trigger-Action):

- **Shell ausführen** — Shell-Command auf dem Runner des Projekts, in einem
  RootDir dort.

Shell ist bewusst kein Trigger-Action, sondern bleibt auf
Workflow-Task-Ebene. Begründung: Shell-Runs brauchen einen sauberen
Runner-Scope mit definiertem RootDir, eine deterministische
Sequenzierung und ein Outcome-Mapping (exitCode→Outcome). Das ist
Magratheas Job — wer Shell aus einem Scheduler heraus will, ruft einen
Workflow auf, der einen `shell_task` enthält.

**Was Trigger-Actions nicht sind:** sie ersetzen nicht das LLM-Tool-Set
(Tools laufen *innerhalb* eines bereits gespawnten Process), sind nicht
das Ursahook-System (Ursahooks reagieren outbound auf Domain-Events, ohne
selbst zu spawnen — siehe §11.2) und keine Permission-Schicht.

## 3. `TriggerAction`-Schema

Ein gemeinsames YAML-/DTO-Schema. Genau eines der vier Top-Level-Felder
ist gesetzt (Disjunktion, validiert beim Load).

```yaml
# Variante 1 — Recipe
recipe: analyze
params:
  model: "default:fast"
initialMessage: |
  Bitte erstelle das Daily-Briefing.
runAs: wile

# Variante 2 — Script (Document-Quelle)
script:
  source: document            # required: document
  path: scripts/daily.js      # für document: doc-Pfad relativ zum Projekt
  params:
    cutoff: "07:55"
  timeoutSeconds: 60
  runAs: wile

# Variante 3 — Workflow
workflow: pr-review
params:
  pr_url: "..."
runAs: wile
```

### 3.1 Gemeinsame Felder

| Feld | Typ | Wo | Bedeutung |
|---|---|---|---|
| `params` | `Map<String,Object>` | alle | Frei durchgereicht an Recipe/Workflow/Script. Bei Events zusätzlich `params.payload` mit dem HTTP-Body |
| `runAs` | `String` | alle | User-Identität. Default: Trigger-Owner (`createdBy` beim Scheduler/Event, Workflow-Owner beim Task, Caller-User beim Tool/REST) |
| `timeoutSeconds` | `int` | nur `script` | Hard-Wallclock für `ScriptExecutor.run(...)` |
| `initialMessage` | `String` | nur `recipe` | Erste User-Message an den ThinkProcess |

### 3.2 Disjunktion

Genau eines von `recipe:`, `script:`, `workflow:` muss gesetzt sein.
`ActionValidator.validate(action)` schlägt fehl mit:

- `NONE_SET` — kein Feld gesetzt
- `MULTIPLE_SET` — mehr als eins
- `MISSING_FIELD` — Sub-Feld fehlt (z.B. `script.source`)
- `BAD_VALUE` — z.B. `source: foo`, unbekannter Wert

Die Validierung läuft beim Document-Load (fail-fast, Bootstrap-Pfad)
**und** beim Trigger-Tick (defensiv).

### 3.3 Was nicht hier rein gehört

- **Cron, `at`, Trigger-Pattern, Webhook-Auth** — Trigger-spezifisch,
  bleibt in `scheduler.md` / `events.md`. Das `TriggerAction`-Schema ist
  nur die *Action*-Seite.
- **Outcome-Mapping** — gehört zum Trigger-Kontext (Workflow-Task hat
  ein, Scheduler hat keins, Event antwortet als HTTP-Response).
- **Source-Tags fürs Event-Log** (`scheduler:<name>`, `event:<name>`,
  …) — bleibt unverändert auf Trigger-Ebene.

## 5. Code-Architektur

### 5.1 DTO-Layer (`vance-api`)

Package `de.mhus.vance.api.action`. Sealed-Hierarchie mit drei
genesteten Record-Variants. Die `Recipe`-Variante ist die
Spawn-Surface (sowohl Recipe-driven als auch Engine-direct über
`engineOverride`), `Script` ist die JS-Execute-Surface, `Workflow`
spawnt einen Magrathea-Workflow-Run:

```java
public sealed interface TriggerAction
        permits TriggerAction.Recipe,
                TriggerAction.Script,
                TriggerAction.Workflow {

    @Nullable String runAs();
    @Nullable Map<String, Object> params();

    record Recipe(
            @Nullable String recipe,            // XOR mit engineOverride
            @Nullable String engineOverride,    // direkt-engine-Pfad
            @Nullable String processName,
            @Nullable String title,
            @Nullable String goal,
            @Nullable String inheritContextLevel,
            @Nullable String connectionProfile,
            @Nullable String initialMessage,
            @Nullable Map<String, Object> params,
            @Nullable String runAs) implements TriggerAction {
        // XOR-Validation: exactly one of recipe / engineOverride non-blank
        public static Recipe of(String recipe,
                                @Nullable String initialMessage,
                                @Nullable Map<String, Object> params,
                                @Nullable String runAs);
    }

    record Script(
            ScriptSource source,
            String path,
            @Nullable Integer timeoutSeconds,
            @Nullable Map<String, Object> params,
            @Nullable String runAs) implements TriggerAction { ... }

    record Workflow(
            String workflow,
            @Nullable Map<String, Object> params,
            @Nullable String runAs) implements TriggerAction { ... }
}

public enum ScriptSource { DOCUMENT }
```

`Recipe.of(...)`-Factory ist die Minimalform für Caller, die nur den
Recipe-driven Pfad mit Caller-Merged-Params brauchen (Scheduler,
Event, Workflow-Task, Parser). Spawn-Tools (`process_spawn`,
`process_spawn`, `SessionBootstrapHandler`) verwenden den vollen
Constructor um Process-Name/Title/Goal/Profile selbst zu setzen.

JSpecify-`@NullMarked` im `package-info.java`. Sealed-Hierarchie macht
Pattern-Matching in Executors lesbar.

### 5.2 YAML-Parsing (`vance-shared`)

Neuer `TriggerActionParser` mit:

- `parse(Map<String,Object> yaml) → TriggerAction` — Disjunktions-Check,
  Sub-Feld-Validierung, klare Fehlermeldungen.
- `validate(TriggerAction) → List<ActionValidationError>` — defensive
  Validierung beim Trigger-Tick.

Wird genutzt von:

- `SchedulerLoader` (heute parst es selbst `recipe`/`workflow`-Felder
  inline) — auf den Parser umstellen.
- Neuer `EventLoader` (heute in `EventService` inline) — auf den Parser
  umstellen.
- `MagratheaWorkflowParser` (für die neuen `script_task`-Felder).

### 5.3 Executor-Komponenten (`vance-brain`)

Vier `ActionExecutor`-Beans, eine pro Variante. Gemeinsames Interface:

```java
public interface ActionExecutor<A extends TriggerAction> {
    Class<A> actionType();
    ActionResult execute(ActionInvocation<A> invocation);
}

public record ActionInvocation<A extends TriggerAction>(
        A action,
        TriggerContext context,        // tenantId, projectId, runAs, correlationId, sourceTag
        TriggerKind triggerKind        // SCHEDULER | EVENT | WORKFLOW_TASK | TOOL | MANUAL
) { }

public record ActionResult(
        ActionOutcome outcome,         // SUCCESS | FAILURE | SCHEDULED (async)
        @Nullable String spawnedId,    // processId | workflowRunId — falls async
        @Nullable Map<String,Object> output,   // sync output (Script-Return, Tool-Result)
        @Nullable String errorMessage
) { }
```

Konkret:

- **`SpawnActionExecutor`** — kapselt heute verteilte Spawn-Logik
  (`SchedulerService.spawnRecipeProcess`,
  `WorkflowAgentTaskExecutor.spawnRecipeProcess`,
  `ProcessCreateTool.execute`). Pfad: `RecipeResolver.applyDefaulting`
  + `ThinkProcessService.create`. Outcome: `SCHEDULED` mit
  `spawnedId = processId`.

  Schreibt außerdem — für **jede** Trigger-Art, nicht nur für Hooks —
  `ThinkProcessDocument.triggerOrigin` (`kind` / `source` / `runId` /
  `runAs`, letzteres als Snapshot der Identität zur Spawn-Zeit). Das ist
  die Antwort auf „wer hat diesen Prozess gestartet", ohne dafür ein Log
  abfragen zu müssen: die Hook-Zyklus-Bremse liest `kind`, der
  Scheduler-Terminierungs-Listener `source` + `runId`, und `EngineChatFactory`
  entscheidet an `kind`, ob ein Prozess unbeaufsichtigt läuft und ein
  Retry-Budget bekommt ([llm-resource-management.md](llm-resource-management.md) §8.2).
  Der Origin steht **schon auf der Instanz, mit der die Engine gestartet wird**,
  nicht erst nach einem Neuladen aus der Datenbank: Engines, die ihre ganze
  Arbeit in `start()` erledigen (`jeltz`), sehen sonst keinen Origin und gelten
  als interaktiv. `TriggerKind` liegt
  deshalb in `vance-api` (neben `TriggerAction`) statt in `vance-brain` —
  ein persistiertes Feld in `vance-shared` darf nicht von `vance-brain`
  abhängen. Herleitung: `planning/archive/megadodo.md`.

- **`ScriptActionExecutor`** — neu. Pfad:
  1. `source == DOCUMENT` → `DocumentService.read(...)` mit
     Cascade-Lookup. (`source: workspace` und `dirName` gibt es nicht mehr;
     der Parser lehnt beides mit einer Fehlermeldung ab.)
  2. `VanceScriptApi` instantiieren mit `scopeLevel` aus `TriggerKind`
     (TRIGGER_SCOPED für SCHEDULER/EVENT/MANUAL,
     PROCESS_SCOPED für WORKFLOW_TASK/TOOL — siehe §8).
  3. `ScriptExecutor.run(source, params, vanceScriptApi, timeout)`.
  4. Script-Return über das Outcome-Mapping in `ActionResult` packen
     (siehe Tabelle unten).
  Sandbox: derselbe GraalJS-Setup wie heute (`script-engine.md` §7) —
  `IOAccess.NONE`, `allowNativeAccess=false`, Statement-Limit, frischer
  Context pro Run.

  **Outcome-Mapping** (gilt überall, wo ein Script ausgeführt wird —
  Workflow-`script_task`, Scheduler-`script:`, Event-`script:`,
  `script_run_*`-Tool):

  | Script-Return | Outcome | `output` (= `state[<storeAs>]` in Workflows) |
  |---|---|---|
  | `{success: true, ...payload}` | `success` | `payload` (ohne `success`-Feld) |
  | `{success: false, ...payload}` | `business_error` | `payload` (inkl. evt. `error`) |
  | Object ohne `success`-Feld, z.B. `{foo: 1}` | `success` | das ganze Objekt |
  | Object mit `success` als Nicht-Boolean (z.B. `{success: "yes"}`) | `technical_error` | `{error: "invalid-success-type"}` |
  | `null` / `undefined` / void | `success` | `{}` |
  | Primitive (String, Number, Boolean) | `success` | `{value: <primitive>}` |
  | Array | `success` | `{value: <array>}` |
  | Function / Promise / sonstiges Non-Serializable | `technical_error` | `{error: "non-serializable-return:<type>"}` |
  | `throw new Error("…")` (User-Exception) | `business_error` | `{error: e.message}` |
  | GraalJS-Sandbox-Crash (Statement-Limit, Native-Crash) | `technical_error` | `{error: "<kind>"}` |
  | Wallclock-Timeout (`timeoutSeconds` überschritten) | `timeout` | `{error: "timeout"}` |
  | Script-Pfad nicht gefunden | `technical_error` | `{error: "script-not-found:<path>"}` |

  Konvention: permissiv-strukturiert. Explizites `{success: bool}`
  signalisiert das Outcome; ohne `success`-Feld ist alles Plausible
  `success`, der Return wird zum `output`. Strikt-`technical_error` nur
  bei kaputten Returns (falsche `success`-Typen, Non-Serializables) und
  Sandbox-Problemen.

- **`WorkflowActionExecutor`** — kapselt heute verteilte Spawn-Logik
  (`SchedulerService.spawnWorkflow`, `EventService.dispatchEvent`,
  `WorkflowStartTool`, `WorkflowTaskExecutor`). Pfad:
  `MagratheaRunService.start(workflowName, params, ownerUserId,
  startedBy)`. Outcome: `SCHEDULED` mit `spawnedId = runId`.

- **`ShellActionExecutor`** — extrahieren aus heute
  `ScriptTaskExecutor` (was nach Rename `shell_task` heißt). Nur von
  Workflow-Tasks aus aufgerufen.

Dispatch via `ActionExecutorRegistry.executorFor(action.getClass())` —
sealed types erzwingen exhaustive Spring-Bean-Discovery.

### 5.4 Trigger-Anbindung (sequenzielles Refactoring)

Migrations-Reihenfolge:

1. **Scheduler** — heute `SchedulerService` parst und spawnt selbst.
   Umstellung auf `actionExecutorRegistry.executorFor(action).execute(...)`.
2. **Workflow-Tasks** — `ScriptTaskExecutor` → `ShellTaskExecutor`
   umbenennen, neuer `ScriptTaskExecutor` (mit
   `TriggerAction.Script`). `AgentTaskExecutor` bleibt
   eigenständig (hat Magrathea-spezifisches Outcome-Mapping, das nicht ins
   `ActionExecutor`-Interface gehört — er ruft intern den
   `SpawnActionExecutor` und hängt die Magrathea-Schicht oben drauf).
3. **Events** — `EventService.dispatchEvent` heute hart auf Workflow.
   Auf `actionExecutorRegistry` umstellen, neue Spec-Felder
   freischalten.
4. **LLM-Tools** — `ProcessRunTool` (heute Skill-Scripts) wird zu
   `ScriptRunTool` (mit `source`-Param). `ProcessCreateTool` und
   `WorkflowStartTool` bleiben unverändert (sind schon Single-Variant).
5. **Manuelle REST/WS** — kein neuer Endpoint nötig, die heutigen REST-
   und WS-Spawns sind variant-spezifisch und bleiben so. Wenn ein
   einheitlicher `POST /action`-Endpoint später gewünscht ist, baut man
   ihn obendrauf — kein v1-Ziel.

## 6. Trigger-spezifische Einschränkungen

Nicht jeder Trigger kann jede Variante sinnvoll ausführen:

| Trigger | recipe | script:doc | script:ws | workflow |
|---|---|---|---|---|
| Scheduler | ✅ | ✅ | ✅ | ✅ |
| Event | ✅ | ✅ | — | ✅ |
| Workflow-Task | ✅ (als `agent_task`) | ✅ (als `script_task`) | ✅ (als `script_task`) | ✅ (als `workflow_task`) |
| LLM-Tool | ✅ (`process_spawn`) | ✅ (`script_run`) | ✅ (`script_run`) | ✅ (`workflow_start`) |
| Manuell | ✅ | ✅ | — | ✅ |


### 6.2 Recipe in Events

Heute spawnen Events nur Workflows. Mit `recipe:`-Erweiterung können
Webhooks auch ThinkProcesses direkt anstoßen — Use-Case: Slack-Command
„analyze diesen Link" als REST-Event, das einen `analyze`-Recipe
spawnt. Outcome an den Caller: `202 Accepted + processId`, dieselbe
Response-Form wie heute beim Workflow-Spawn.

## 8. Sandbox & Surface

Scripts in Trigger-Actions teilen sich die Sandbox-Konfiguration aus
`script-engine.md`:

- GraalJS, `HostAccess` mit Allow-List
- `IOAccess.NONE`, `allowNativeAccess=false`, `allowCreateThread=false`
- Statement-Limit aus Setting `script.statementLimit`
- Wall-Clock-Timeout aus `action.timeoutSeconds`
- `VanceScriptApi` als Top-Level-Binding

**Aber:** wie weit die `VanceScriptApi` reicht (Tools rufen, Documents
lesen, …), hängt vom Caller-Kontext ab. Zwei Scope-Level:

- **`TRIGGER_SCOPED`** (Scheduler-/Event-Action ohne Process, manueller
  REST-Trigger): Tool-Aufrufe sind gefiltert. Spawn-Tools werden hart
  abgelehnt (siehe Deny-Liste unten). Read-Surface bleibt voll
  (`vance.doc.read`, `vance.setting`, `vance.context`, `vance.log`).
- **`PROCESS_SCOPED`** (`script_run_*`-Tool aus einem ThinkProcess,
  `script_task` aus einem Workflow): volle `VanceScriptApi` mit
  Tool-Calls, Sub-Process-Spawn, Dokument-Schreibzugriff — wie heute.

`VanceScriptApi` bekommt einen zusätzlichen Konstruktor-Param
`ScopeLevel scopeLevel` (default `PROCESS_SCOPED` für
Backwards-Kompat). `ScriptToolsApi.call(name, params)` prüft im
`TRIGGER_SCOPED`-Modus, ob das Tool die `@SpawnTool`-Marker-Annotation
trägt — bei Treffer → `ScriptHostException("Tool '<name>' not allowed
in trigger-scoped script — wrap in a workflow if you need it")`.

**Spawn-Tool-Marker.** Neue Annotation `@SpawnTool` auf der Tool-Klasse
(oder am `name()`-Return). Tools, die diese Annotation tragen:

- `process_spawn`, `process_create_delegate`
- `process_spawn` (bzw. `script_run_doc` nach
  Rename)
- `workflow_start`
- `scheduler_create`, `scheduler_update`, `scheduler_delete`
- `event_create`, `event_update`, `event_delete`
- `hook_create`, `hook_update`, `hook_delete`

Statischer Test (`AllSpawnToolsAnnotatedTest` in `vance-brain`) scannt
Reflection-basiert alle Tool-Implementierungen und matched gegen eine
explizite Erwartungs-Liste — vergisst jemand die Annotation bei einem
neuen Spawn-Tool, schlägt der Test fehl mit klarer Meldung.

Trade-off: die Annotation muss gepflegt werden. Der statische Test
fängt Drift ab — ohne Annotation kann ein Tool nicht in den
`@SpawnTool`-Allowed-Set, weil der Test gegen die Erwartungs-Liste
spiegelt.

## 9. Telemetrie & Event-Log

`event_log`-Schema bleibt unverändert. Pro Trigger-Variante (ein
gemeinsames `TriggerAction`, aber drei verschiedene Spawning-Pfade)
schreibt der Executor:

- `STARTED` — mit `payload.actionType: recipe|script|workflow`
- `COMPLETED` / `FAILED` — mit `payload.spawnedId` (Process- bzw.
  Workflow-Run-ID; bei `script` mit `null` und stattdessen
  `payload.scriptOutput`)
- Optional `SKIPPED` — bei Overlap-Policy, Validation-Fail, fehlendem
  RootDir.

Source-Tag bleibt trigger-spezifisch (`scheduler:<name>`,
`event:<name>`, `workflow:<runId>:<taskState>`).

## 10. Last begrenzen (Ursa)

Scheduler, Events und Ursahooks teilen den `TriggerAction`-Vertrag und damit **eine Rechnung für die Last, die sie erzeugen können:**

> **Maximallast pro Projekt = Anzahl aktiver Configs × Last pro Config.**

Beide Faktoren sind begrenzt. Gezählt werden Configs (Dokumente), **nicht Läufe** — es gibt keinen projektweiten Laufzähler. Alles liegt im Speicher.

### 10.1 Last pro Config

| Quelle | Begrenzt durch |
|---|---|
| Scheduler | Cron-Granularität des Betreibers (`vance.scheduler.granularity`; in der Cloud `hours` → höchstens 24 Läufe pro Tag), Overlap-Policy |
| Event | Token-Bucket pro Event (`rateLimit`, `429` + `Retry-After`) und Obergrenze für asynchrone Script-Events — [events §5.3b](events.md) |
| Ursahook | Token-Bucket pro Hook (`rateLimit`) und `maxConcurrent` — [ursahooks §7.1](ursahooks.md) |

Eine Quelle über ihrer Grenze wird **übersprungen, nie eingereiht** (ein Queue verschöbe die Last nur und wüchse hinter einer Quelle, die sich selbst füttert). Der Skip bleibt sichtbar: bei Events als `429`, bei Hooks und Schedulern als gedrosselte Zeile im [Aktivitäts-Feed](megadodo-system.md) (eine pro Config und Stunde, mit der Zahl der Läufe, für die sie steht).

### 10.2 Anzahl aktiver Configs (`ursa.quota.*`)

Settings im Projekt `_tenant`, Setting-Form `ursa-quota` (Kategorie `quotas`, nur dort angeboten), im Muster von `project.quota.maxActive`:

| Setting | Zählt, pro Projekt |
|---|---|
| `ursa.quota.scheduler.maxActive` | aktive Scheduler |
| `ursa.quota.event.maxActive` | aktive Events |
| `ursa.quota.hook.maxActive` | aktive Ursahooks, über alle Ereignisse zusammen |

Leer, `0` oder negativ = unbegrenzt (Default). Die Keys stehen auf der Deny-Liste für Agent-Schreibzugriffe (`vance.settings.agent-write-deny-keys`): ein Agent darf sein eigenes Limit nicht anheben.

**Gezählt wird, was das Projekt selbst besitzt** — `enabled` und aus dem Projekt-Layer. Vom Mandanten geerbte Configs (`_tenant`) schreibt der Betreiber, sie laufen immer und zählen nicht.

**Die Dokumente werden nie angefasst.** Eine Config über der Grenze behält `enabled: true`, wie ihr Autor sie geschrieben hat; sie wird nur **nicht ausgeführt**. Damit bleiben Kit-Dokumente unverändert (kein Drift, kein Konflikt beim Kit-Update), nichts geht verloren, wenn die Grenze steigt, und jeder Eingang ist abgedeckt — Kit-Apply, WebDAV, Restore, Move, REST —, weil die Entscheidung dort fällt, wo die Config **benutzt** wird, nicht dort, wo sie geschrieben wird.

**Die ältesten bleiben aktiv** (`createdAt` des Dokuments aufsteigend; Gleichstand und unbekannte Zeit entscheidet der Name — auf jedem Pod dieselbe Wahl). Ein neu hinzugekommenes Dokument verdrängt nie eines, das schon läuft.

| Quelle | Wo geprüft | Was ein Überzähliger tut |
|---|---|---|
| Scheduler | im Tick, **vor** Fire-Claim, Run-Log und Session | Tick entfällt (Metrik `skipped_quota`), Wakeup-Index rückt trotzdem weiter; `scheduler_fire` (manuell) ist nicht betroffen |
| Event | nach dem Auflösen, vor Auth und Payload | `404` wie ein abgeschaltetes Event (kein Hinweis an einen Aufrufer, der sich noch nicht ausgewiesen hat), Outcome `over_quota` |
| Ursahook | im Dispatcher, vor Rate-/Parallelitäts-Check | Lauf entfällt, gedrosselte Feed-Zeile |

**Die Entscheidung wird 30 Sekunden zwischengespeichert** (pro Projekt und Art; `vance.ursa.quota.cache-ttl`, Default `PT30S`). Eine geänderte Grenze oder ein neues Dokument wirkt also innerhalb einer halben Minute — ohne dass die Prüfung auf Pfaden, die pro Request laufen (Event-Endpoint), jedes Mal Dokumente lesen müsste. Ohne Grenze wird nichts gelesen.

**Frühe Ablehnung für interaktive Schreiber.** Wer über ein Werkzeug oder REST speichert — `scheduler_set`, `hook_set`, `event_set`, `PUT …/scheduler/{name}`, `PUT …/hooks/{event}/{name}` —, bekommt eine **Ablehnung**, wenn das Speichern eine aktive Config zu viel ergäbe: als Werkzeug-Fehler mit der Meldung („… already has 2 of 2 active hooks the tenant quota allows — disable another one, or ask an administrator to raise `ursa.quota.hook.maxActive`"), als `409` mit `{ error: "ursa_quota_exceeded", kind, active, limit, message }`. Der Autor erfährt es sofort, nicht erst daran, dass nichts läuft. Die Prüfung liest den Bestand **live**, nicht aus dem Cache. Sie greift nur, wenn die Config **aktiv gespeichert** wird und noch nicht mitzählt: eine laufende Config zu bearbeiten oder eine abgeschaltete zu speichern braucht nie einen freien Platz. Dokumente, die anders ankommen (Kit-Apply, Restore, WebDAV, der Dokument-Editor), werden **nie** abgelehnt — dort hält nur die Entscheidung oben den Überzähligen vom Laufen ab.

**Der Zustand ist sichtbar.** Die Listen führen `overQuota: true` an jeder Config, die aktiv geschrieben ist, aber nicht läuft: `GET …/scheduler`, `GET …/hooks`, `GET …/events` (`SchedulerSummary`, `UrsaHookSummary`, `EventSummary`) und die Listen-Werkzeuge `scheduler_list`, `hook_list`, `event_list`. Die Insights-Tabs Scheduler, Hooks und Events zeigen es als Hinweis neben `enabled`. Die Zahl der übersprungenen Läufe steht in der gedrosselten Feed-Zeile.

**Was das nicht regelt:** was ein einzelner Lauf kostet (ein `recipe:` spawnt einen Prozess — das regeln die LLM-Kostenbudgets, [llm-resource-management §5a](llm-resource-management.md)), und die Rückkopplung zwischen Hooks (der direkte Fall ist gebrochen: ein von einem Hook gespawnter Prozess feuert keine Lifecycle-Hooks erneut; für indirekte Ketten ist das Limit pro Hook der Boden, nicht ein Netz).

## 11. Was Trigger-Actions NICHT machen

### 11.1 Kein Inline-Script-Block

Ein viertes `source: inline` mit Script-Body direkt im Trigger-YAML
wird **nicht** unterstützt. Begründung:

- YAML ist ein schlechter Editor für Code (kein Syntax-Highlight, kein
  Lint).
- Documents sind die Quelle, in die Code gehört — mit Versionierung
  (Document-Layer), Diff-Tools und unabhängig editierbar.
- Ursahooks haben Inline-Script (`script:`-Feld), aber das ist ein anderer
  Use-Case (kurze Outbound-Reaktion ≤ 30s). Trigger-Actions sind
  potenziell langlebig und sollten gemeinsame Pfade nutzen.

### 11.2 Ursahook-Vereinheitlichung — done

Ursahooks (`ursahooks.md`) routen seit der Pipeline-Konsolidierung durch
dieselbe `ActionExecutorRegistry` wie Scheduler und Event. Ein
Ursahook-YAML enthält eine `TriggerAction` (`recipe:` / `script:` /
`workflow:`); der `UrsaHookDispatcher` ist ein dünner Adapter
(Lifecycle-Event → `actionExecutorRegistry.execute(action, ctx,
TriggerKind.HOOK)`). Die alten bespoke Runner (`JsHookRunner`,
`LlmHookRunner`) und die Ursahook-spezifische Host-API (`HookHostApi` mit
`http`/`inbox`/`workflows`/`log`) sind entfernt — Ursahook-Scripts nutzen
den vollen `VanceScriptApi` im `TRIGGER_SCOPED`-Modus, LLM-Ursahooks
werden als Script-Ursahook mit `vance.lightllm.call(...)` modelliert.

Siehe `specification/public/ursahooks.md` für das aktuelle Ursahook-YAML-Schema
und `planning/archive/hook-trigger-unification.md` für den Refactor-Verlauf.

### 11.3 Kein universeller `POST /action`-Endpoint

Manuelle REST-Aufrufe bleiben variant-spezifisch (`POST
/projects/{p}/processes`, `POST /projects/{p}/workflows/{w}/start`).
Ein generischer Endpoint, der `TriggerAction` als Body nimmt und einen
Executor wählt, ist denkbar, aber kein v1-Ziel. Die REST-Surface ist
heute pro Domain-Konzept getrennt — das passt zur Web-UI-Editor-
Struktur (ein Endpoint pro Editor).

### 11.4 Kein automatisches Retry

`ActionResult.outcome = FAILURE` bleibt terminal. Retry-Logik gehört in
den Trigger-Kontext (Scheduler-Overlap, Workflow-`catch:`-Branches), nicht
in den Executor.

### 11.5 Kein Cross-Trigger-Daten-Passing

Trigger-Actions sind isoliert. Ein Scheduler kann nicht das Ergebnis
eines vorherigen Tickts „weiterreichen" — das gehört in Workflows
(Magrathea-State).

## 12. Entscheidungen

Die fünf Fragen, die beim Plan-Schreiben offen waren — alle entschieden:

### 12.1 `agent_task` bleibt als eigener Workflow-Task-Type

`agent_task` wird **nicht** in `task_type: action` mit
`action: { recipe: … }` konsolidiert. Begründung: `agent_task` trägt
Magrathea-spezifische Felder (`storeAs:`, `catch:`-Branches pro Outcome,
Jeltz-Wrapper-Parsing aus letzter Assistant-Message, CloseReason →
Outcome-Mapping), die nicht zum generischen `TriggerAction`-Schema
gehören. Eine Konsolidierung würde das Schema entweder aufblähen oder
einen Wrapper-Layer erzwingen, der erst wieder einen Executor ruft.

Konkret: `AgentTaskExecutor` ruft intern `SpawnActionExecutor.execute(...)`
für den Spawn und hängt sein Magrathea-Outcome-Mapping oben drauf. Analog
delegiert `WorkflowTaskExecutor` intern an `WorkflowActionExecutor`.
Die Spawn-Logik liegt damit zentral, die Task-spezifische Semantik
(Outcome-Mapping, Completion-Listener-Verkabelung) bleibt in den
Task-Executoren.

### 12.2 Sub-Spawn aus Trigger-Scripts: explizit verboten + Code

Trigger-scoped Scripts dürfen keine ThinkProcesses, Workflows,
Scheduler oder Ursahooks spawnen. Durchsetzung über die `@SpawnTool`-
Annotation und Tool-Filter in `ScriptToolsApi.call` — siehe §8.

Wer „Cron-Script entscheidet, ob Analyze läuft" will, baut einen
Workflow mit `condition_task` (SpEL-Check oder Pre-`script_task`) und
nachgeschaltetem `agent_task`. Die Entscheidung landet damit im
Magrathea-State und ist im Event-Log nachvollziehbar — was bei einem
verstecktem Spawn-aus-Script-Return nicht der Fall wäre.

### 12.4 `script_run`-Tool

`script_run_doc(path, params)` baut das `TriggerAction.Script`-DTO und delegiert an
`ScriptActionExecutor`. Eine Workspace-Variante gibt es nicht mehr; Code liegt im Document-Layer.

### 12.5 Outcome-Mapping für JS-Scripts: permissiv-strukturiert

Vollständige Tabelle in §5.3. Kurz:

- `{success: true, ...}` → `success` (Wrapper-Pattern wenn der Autor
  ihn will).
- `{success: false, ...}` → `business_error`.
- Object ohne `success`-Feld → `success`, das ganze Objekt wird zum
  `output`.
- Primitive/Array → `success` mit `{value: <x>}`.
- `null`/`undefined`/void → `success` mit `{}`.
- Exception → `business_error`. Sandbox-Crash → `technical_error`.
  Timeout → eigener `timeout`-Outcome (analog `shell_task`).
- Kaputter Return (falscher `success`-Typ, Non-Serializable) →
  `technical_error`.

Konvention: das Wrapper-Pattern ist optional. Scripts müssen Trivialfälle
nicht zwingend wrappen, signalisieren aber explizit mit `success: false`
wenn sie Workflow-`catch:`-Routing brauchen.

## 13. Referenz

- `specification/public/scheduler.md` — Trigger-Definition + Cron-/At-Pfad
- `specification/public/events.md` — Webhook-Inbound + Auth + Payload-Routing
- `specification/public/workflows.md` — Magrathea, Task-Types, Outcome-Mapping
- `specification/public/script-engine.md` — Sandbox, Statement-Limit,
  `VanceScriptApi`-Surface
- `planning/kit-scripts.md` — Vorgänger-Plan für Skill-Script-Loop-Kits
- `planning/archive/brain-hooks.md` — separates Hook-System, bleibt unangetastet
