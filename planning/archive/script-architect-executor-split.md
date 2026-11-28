# Script-Architect / Executor Split — Slart als Script-Author, Hactar als Executor

> Status: **Draft 2026-06-16.** Trigger: Diskussion über einen
> Mail-Bot mit Scheduler — sollte das ein Vogon-Process pro Lauf
> sein, oder einfach ein gescheduled Script? Aktuell macht **Hactar
> beides** (LLM-getriebene Skript-Erstellung **und** Ausführung).
> Das verdeckt, dass „Script erstellen" konzeptionell dasselbe
> Problem ist wie „Recipe erstellen" — beides ist
> LLM-getriebene Authoring-Arbeit, die Slartibartfast bereits mit
> einem evidenzbasierten Phasen-Workflow + Schema-Architect-Pattern
> abdeckt.
>
> Vorschlag: **Slart wird Script-Architect**, **Hactar wird reiner
> Executor**. Damit fällt der heutige „Trennung Hactar = Verhalten /
> Slart = Architektur"-Satz aus
> `specification/public/slartibartfast-engine.md` §1 weg — es bleibt nur
> noch *eine* LLM-getriebene Authoring-Engine (Slart) und *eine*
> Skript-Laufzeit-Engine (Hactar).
>
> Siehe: `specification/public/slartibartfast-engine.md`,
> `specification/public/script-engine.md`,
> `specification/public/script-document-api.md`,
> `specification/public/cortex.md`,
> `specification/public/scheduler.md`,
> `specification/public/recipe-routing.md`.

## 1. Motivation

Drei beobachtete Schmerzen:

1. **Doppelte Authoring-Pipelines.** Slart und Hactar haben jeweils
   eigene Phasen-State-Machines (FRAMING / DRAFTING / VALIDATING / Recovery-Loop) —
   strukturell parallel, aber redundant implementiert. Slarts Phasen
   tragen zusätzlich Audit-Chain, Evidence-Binding, Inbox-Eskalation.
   Hactars Phasen sind die Light-Variante davon.
2. **Hactars Doppelrolle macht Trigger-Surface unscharf.** Heute ist
   Hactar gleichzeitig ein Engine, das LLM-Calls absetzt **und** das
   Skripte ausführt. Ein Scheduler-getriggerter Hactar-Lauf für ein
   längst geschriebenes Script bezahlt jedes Mal LLM-Tokens für die
   FRAMING/DRAFTING-Phasen — auch wenn das Script unverändert
   wiederlaufen soll.
3. **Python-Support hat keinen sauberen Platz.** GraalPy in v2 ist im
   `specification/public/script-engine.md` §8 als „separater Spec-Punkt"
   geparkt. Heute müsste Hactar als JS-getriebene Engine entweder
   einen zweiten DRAFTING-Branch für Python bekommen, oder Python-
   Scripts wären keine „Hactar-Scripts" — beides ist unsauber.

Use-Case der die Diskussion ausgelöst hat: **Mail-Bot mit
Scheduler.** Workflow ist deterministisch (fetch → klassifiziere →
Action), LLM nur punktuell als Mikro-Helfer (Klassifikation,
Summary). Heute musste man wählen zwischen:

- **Vogon-Process pro Cron-Tick** — schwergewichtig, Lane-Lock,
  Process-State, jedes Mal Engine-Boot. Overkill wenn der Flow keine
  echten LLM-Gates hat.
- **Hactar-Process pro Cron-Tick** — würde jedes Mal das Script neu
  *generieren*, statt es wiederzuverwenden.

Beides verfehlt das eigentliche Pattern: **einmal Script schreiben,
beliebig oft ausführen.**

## 2. Ziel

Eine klare Zweiteilung:

| Verantwortung | Heute | Künftig |
|---|---|---|
| Script schreiben/verbessern (LLM-getrieben) | `HactarEngine` (FRAMING/REVIEWING/DRAFTING/VALIDATING-Phasen) | `SlartibartfastEngine` mit neuem `outputSchemaType=SCRIPT_*` und schema-spezifischer `SchemaArchitect`-Bean |
| Script ausführen (kein LLM) | `HactarEngine.ExecutingPhase` + `ScriptExecutor` | `HactarEngine` als reine Execution-Engine: lädt Script-Doc, ruft `ScriptExecutor`/`PythonExecutor`, reportet Ergebnis |
| Script triggern | Hactar-Spawn als Subprocess; Cortex `POST /scripts/generate`; Recipe-Routing-Fallback | Scheduler (Recipe → Hactar), Tool (`hactar_run('script-ref')`), Recipe-Routing-Fallback (auf Slart umgebogen), Inbox-Action, Engine→Engine-Spawn |

Daraus folgt eine **vierte Aussage** für die Architektur-
Konventionen, die als Kontrakt in `specification/public/think-engines.md`
verankert wird:

> Es gibt **eine** LLM-getriebene Authoring-Engine in Vance:
> Slartibartfast. Alles, was strukturiert generiert wird (Recipes,
> Scripts, später ggf. Personae/Skills/Settings-Forms), läuft als
> `outputSchemaType` durch Slart. Andere Engines (Vogon, Marvin,
> Zaphod, Ford, …) produzieren *Inhalte innerhalb eines Projekts*,
> aber nicht *die Konfiguration des Projekts*.

## 3. Nicht-Ziele

- **Eine `ScriptExecutor`-Mega-API.** Bleibt wie in
  `specification/public/script-engine.md` §5 definiert: Brain-Side
  `ScriptExecutor`, Foot-Side `ClientScriptExecutor`. Hactar wird
  ein **Konsument** dieses Executors, nicht sein Ersatz.
- **Live-Edit eines bestehenden Scripts ohne erneutes Slart.**
  Cortex hat heute den „✨ Hactar"-Button im JS-Editor (Improve-
  Modus mit *„Include current script as context"*). Dieser Pfad
  wird auf Slart umgebogen, aber **bleibt** als One-Shot-Improve
  bestehen. Kein Live-Linting.
- **Migration der bestehenden generierten Hactar-Scripts.** Die
  liegen heute nur transient in `HactarState.generatedCode` (keine
  Doc-Persistenz). Keine Daten-Migration nötig.

## 4. Aktueller Stand (As-Is)

### 4.1 Hactar heute

`vance-brain/.../hactar/HactarEngine.java`:

```
READY → (framingEnabled?) → FRAMING → REVIEWING → DRAFTING → VALIDATING → DONE
            ↑      │           ↑         │             ↑        │
            └──────┘           └─────────┘             └────────┘
         (reject loop)      (skip when no reviewer) (syntax-error recovery)
                                │                              │
                                └→ EXECUTING → DONE            └→ FAILED
                                   (if executeOnDone)         (max recoveries)
```

Phasen unter `de.mhus.vance.brain.hactar.phases/`:
`FramingPhase`, `LoadingPhase`, `DraftingPhase`, `ReviewingPhase`,
`ValidatingPhase`, `ExecutingPhase`.

State persistiert auf `engineParams.deepThoughtState` (`HactarState`).
Generated code sitzt nur dort — **keine** Doc-Persistenz wie bei
Slart (`recipes/_slart/<runId>/<name>.yaml`).

Trigger-Surface heute:
- `process_create(recipe="hactar", goal="…")` aus dem LLM-Loop
- Recipe-Routing-Fallback (`routing.fallback.recipe = hactar`,
  siehe `recipe-routing.md` §4.1)
- Cortex `POST /scripts/generate` (separater REST-Pfad, **nicht**
  durch Hactar-Engine)

### 4.2 Slart heute

Bereits implementiert mit drei Output-Schemas:
`VOGON_STRATEGY`, `MARVIN_RECIPE`, `ZAPHOD_RECIPE`. Pattern aus
`slart-schema-architects-refactor.md`:

- `OutputSchemaType` enum
- `SchemaArchitect` interface, eine Bean pro Schema-Typ
- `ProposingPhase` / `ValidatingPhase` schema-agnostisch, dispatchen
  via `Map<OutputSchemaType, SchemaArchitect>`
- Output persistiert unter `recipes/_slart/<runId>/<name>.yaml`
- Audit-Chain in `audit.json`
- Optional Self-Execute (PERSISTING → EXECUTING → EXECUTION_VALIDATING)

### 4.3 Script-Persistenz heute

`specification/public/script-document-api.md` definiert
`vance.documents.{read,write,…}` und SCRIPT_RUN-JWT-Lifecycle.
Cortex spawned heute über `ExecJob`; `LLM-execute_python` /
`python_run` haben den Vertrag noch nicht.

Konvention für Skript-Pfade ist heute nicht hart fixiert —
`scripts/<name>.js` wird in Kits genutzt, aber nicht erzwungen.

## 5. Vorschlag (To-Be)

### 5.1 Slart wird Script-Architect

**Neue `OutputSchemaType`-Werte:**

| Wert | Bedeutung | Validator | Spawn-Engine bei Self-Execute |
|---|---|---|---|
| `SCRIPT_JS` | JavaScript-Single-File-Skript | `JsScriptArchitect` — delegiert Parse + Header-Block-Validierung an `HactarService.validate(...)` (siehe §5.6); optional Deep-Validate via `HactarService.deepValidate(...)` | `hactar` (executor) |
| `SCRIPT_PY` | Python-Single-File-Skript (v2, sobald GraalPy oder Subprocess-Executor steht) | `PyScriptArchitect` — delegiert ebenfalls an `HactarService` mit `language=py` | `hactar` (executor) |

`ProposingPhase` und `ValidatingPhase` bleiben unverändert — neuer
Schema-Typ heißt: neue Bean unter
`de.mhus.vance.brain.slartibartfast.architect.JsScriptArchitect`,
neuer Enum-Eintrag, neue Output-Form-Sektion in
`specification/public/slartibartfast-engine.md` §4. Die Bean enthält
**keine** eigene Parse/Header-Logik — die Validations-Mechanik
gehört Hactar (siehe §5.6), Slart ruft sie nur auf.

**Persistenz-Konvention:**

```
scripts/_slart/<runId>/<script-name>.js
scripts/_slart/<runId>/<script-name>.py
scripts/_slart/<runId>/audit.json
```

Analog zur `recipes/_slart/<runId>/`-Bucket-Garantie aus Slart §8.

**Engine-Mode für `SCRIPT_JS` (und später `SCRIPT_PY`):**

Slart bekommt einen `mode`-Engine-Parameter mit zwei Werten —
gemeinsam mit `outputSchemaType` gehört dieser Parameter zur
Script-Schema-Familie und ist für die Recipe-Schemas (VOGON/MARVIN/
ZAPHOD) ohne Bedeutung (dort: ignoriert / `CREATE`-Verhalten).

| `mode` | Input | System-Prompt-Fokus | Cortex-Trigger |
|---|---|---|---|
| `CREATE` (default) | nur `userDescription` | Script von Grund auf aus Goal + Manuals | „✨ Generate" (leerer Editor) |
| `UPDATE` | `userDescription` + `existingScriptRef` + optional `failureReason` | bestehende Struktur erhalten, das gewünschte Update (Bugfix, neue Capability, Header-Tool-Ergänzung — alles dasselbe Pattern) einbauen. User-Beschreibung trägt die Intent („repariere das X", „ergänze um Y", „beides") | „✨ Update" (Editor mit Script-Inhalt, optional vor-belegt mit `failureReason` nach Hactar-FAILED) |

Mechanik:
- `JsScriptArchitect` hat zwei System-Prompt-Templates, eines pro
  Mode (Pebble-Variable `mode`).
- `existingScriptRef` ist Pflicht für `UPDATE`, verboten für
  `CREATE` — Pre-Check in `JsScriptArchitect.preflight(...)`,
  hard-fail vor PROPOSING.
- `failureReason` ist optional für `UPDATE` — wenn der Caller
  (z.B. Cortex nach Hactar-FAILED, oder eine Inbox-Action) den
  Hactar-`TerminationRationale` mitliefert, packt FRAMING das als
  zusätzliche Evidence in den Goal-Frame. Sonst arbeitet `UPDATE`
  rein über die User-Beschreibung.
- Output landet immer in einem **neuen** `scripts/_slart/<runId>/`-
  Bucket — kein In-Place-Edit der Originaldatei (analog zur
  Recipe-Edit-Diskussion in Slart §8). Caller (Cortex) entscheidet,
  ob er den neuen Code an die Original-Datei schreibt oder als
  Variante daneben legt.

**Wer ruft `mode=UPDATE` auf:**
- Cortex „✨ Update"-Button im Script-Editor (User-Click).
- Inbox-Action „Update via Slart" auf einem
  `HactarFailedInboxItem` — User-Click, Action ruft Slart mit
  `mode=UPDATE + existingScriptRef + failureReason` aus dem
  Inbox-Payload.
- Engine→Engine über `process_create(recipe="slart-script-enhance")`
  mit den drei Params durchgereicht (für Power-User-Workflows in
  Kits).

Was das **nicht** ist: Auto-Repair (Hactar-FAILED ruft Slart
automatisch auf). Bleibt deferred — siehe §6.3.

### 5.2 Hactar wird Executor-Engine

Hactar als ThinkEngine bleibt erhalten (Lane-Discipline,
ProcessEvents, Inbox), aber alle LLM-Authoring-Phasen entfallen.

Neuer Lifecycle:

```
READY → LOADING → [VALIDATING] → EXECUTING → DONE
                        │              │
                        │              └→ FAILED (executor exception / script throw)
                        └→ FAILED (validation reject, only when opted-in)
```

- **LOADING** (immer) — liest das Script-Document über
  `DocumentService`, parst den JSDoc-Header (`@timeout`,
  `@statements`, `@allowTools`, `@requiresTools` aus
  `script-engine.md` §3.5), führt Syntax-Parse via
  `Source.build()` (ohne `eval`) durch, prüft Tool-Allowlist-
  Intersection (`@requiresTools` ⊆ Caller-`effectiveAllowedTools`),
  baut `ExecutionContext`. Diese „Minimal-Validation" ist
  notwendig, damit der Executor überhaupt weiß was er tut —
  Implementierung in `HactarService` (siehe §5.6).
- **VALIDATING** (opt-in via `validateBeforeRun=true`) — ruft
  `hactarService.deepValidate(scriptCode, executionContext)` auf.
  Der Service nutzt intern `LightLlmService` mit Recipe
  `script-review` und produziert `ValidationResult { ok, issues[] }`.
  Bei `!ok`: Process → FAILED mit den `issues` in
  `TerminationRationale`. Kein Recovery — Hactar repariert nichts,
  das ist Slarts Job.
- **EXECUTING** (immer) — `scriptExecutor.run(ScriptRequest)`
  synchron im Engine-Turn. Heartbeats via `PROCESS_PROGRESS`
  (analog Fenchurch in `fenchurch-service.md`). Long-running
  Scripts (z.B. Mail-Bot, der über 200 Mails iteriert) parken den
  Process **nicht** — GraalJS läuft im Watchdog-Future,
  Heartbeat-Events kommen vom Script via
  `vance.process.progress(…)` (neue Host-API-Methode — siehe Open
  Points §6.5).

Engine-Parameter:

| Param | Werte | Default | Wirkung |
|---|---|---|---|
| `scriptRef` | Document-Pfad | (Pflicht) | Script, das ausgeführt werden soll |
| `scriptParams` | Map | `{}` | Parameter, die als `vance.params` im Script verfügbar sind |
| `language` | `js` \| `py` | `js` | Welcher Executor |
| `timeout` | Duration | (Header → Settings → Code-Default) | Wall-Clock-Cap, wird durch Header-Block geklemmt |
| `validateBeforeRun` | boolean | `false` | `true` ⇒ VALIDATING-Phase mit LLM-Review läuft vor EXECUTING |

**Wer setzt `validateBeforeRun` wann:**

| Trigger | Default-Wahl | Begründung |
|---|---|---|
| Scheduler (Cron-Runs) | `false` | Script hat sich bewährt, jeder Lauf braucht keine LLM-Review-Kosten |
| Slart-Self-Execute | `false` | Slart hat das Script gerade durch seinen eigenen VALIDATING-Loop gezogen, doppelte Review wäre redundant |
| Cortex „Test Run"-Button | `true` | User will wissen, ob das Script Sinn ergibt, bevor Side-Effects passieren |
| Inbox-Action „Run Script" | `false` mit Checkbox „validate first" | User-Wahl |
| `process_create(recipe="hactar-run", validateBeforeRun=?)` | expliziter Param | Caller entscheidet |

**Keine** Recovery-Loops, keine LLM-Calls für Authoring in Hactar
selbst. Wenn das Script semantisch fehlerhaft ist (Exception,
Timeout, Validation-Reject): Engine geht direkt nach FAILED,
schreibt Failure-Reason ins `TerminationRationale`. Der **Caller**
entscheidet dann, ob er Slart mit
`existingScriptRef = <failed-script>` und dem Failure-Reason als
Goal-Hint aufruft (Auto-Repair-Pattern, nicht v1 — siehe §6.3).

### 5.3 Header-Block ist Script-Architect-Output, nicht Free-Form

Slart's `JsScriptArchitect` schreibt den JSDoc-Header **aus den
Subgoals + Manuals** strukturiert mit, nicht als nachträgliches
Add-On:

```js
/**
 * @description Mail-Bot — fetch + classify + action
 * @version     1.0.0
 * @timeout     30m
 * @statements  10M
 * @requiresTools  imap_fetch, light_llm_call, inbox_create, mail_mark_read
 * @allowTools     imap_fetch, light_llm_call, inbox_create, mail_mark_read, mail_move
 */
(function () {
    // …
})();
```

`@requiresTools` ist Pflicht-Output von Slart (sonst VALIDATING-
Fail) — damit ist der Capability-Vertrag von Anfang an explizit
und Hactars LOADING-Phase kann Pre-Flight-prüfen, ob der Caller-
Process die Tools überhaupt im `effectiveAllowedTools` hat.

### 5.4 Trigger-Surface für Hactar

Hactar bekommt **klare** Konsumenten:

| Trigger | Aufrufpfad | Anmerkung |
|---|---|---|
| Scheduler | `_vance/scheduler/<name>.yaml` → `recipe: hactar-run` mit `params.scriptRef` | Recipe `hactar-run` ist bundled: engine=hactar, params nur durchgereicht |
| Tool | `vance.tools.call("hactar_run", { scriptRef, params })` | Aus Engines (Arthur/Eddie/Ford) oder anderen Scripts |
| Inbox-Action | `InboxItemType.SCRIPT_RUN` mit `payload.scriptRef` | One-Click-Run aus der Inbox heraus |
| Engine→Engine-Spawn | `ProcessCreateHandler` mit `recipe="hactar-run"` | Analog zu Slart-Self-Execute heute |

Recipe-Routing-Fallback (`routing.fallback.recipe`) muss umgebogen
werden — siehe §6.4.

### 5.5 Cortex-Integration

`POST /scripts/generate` (heute Cortex-Hactar-Dialog) wird umgebogen
auf Slart-Spawn mit `outputSchemaType=SCRIPT_JS` und akzeptiert den
`mode`-Parameter (siehe §5.1). Polling-Endpoint liefert das
Slart-DONE-Payload (siehe Slart §9), Cortex zeigt den generierten
Code aus `scripts/_slart/<runId>/<name>.js` an. *„Apply to editor"*
schreibt den Code in das gerade offene Script-Document — durch
denselben Save-Pfad wie heute.

**Buttons im JS-Editor:**

| Button | Wann sichtbar | Backend-Call |
|---|---|---|
| „✨ Generate" | Editor ist leer / neuer Script-Doc | `POST /scripts/generate { mode: "CREATE", description }` |
| „✨ Update" | Editor enthält Script-Inhalt | `POST /scripts/generate { mode: "UPDATE", existingScriptRef, description, failureReason? }` |

`failureReason` ist nach einem Hactar-FAILED-Lauf im Run-Panel
bereits vorhanden und wird beim Klick auf „✨ Update" als
Vorbelegung des Description-Inputs angeboten („Das Script ist
abgebrochen mit: <reason>. Bitte beheben.") — der User kann das
editieren und/oder weitere Wünsche ergänzen, bevor er submittet.

Der heutige „✨ Hactar"-Button wird ersatzlos durch „✨ Generate"
und „✨ Update" abgelöst.

`POST /scripts/validate` (Quick-Parse) und
`POST /scripts/validate-deep` (LightLlm-Review) bleiben REST-
Endpoints, delegieren aber intern an `HactarService` (siehe §5.6) —
keine eigene Validations-Implementierung im Cortex-Controller mehr.

### 5.6 Validation gehört Hactar — `HactarService` als Single Owner

Hactar ist der **Eigentümer** der Frage *„ist dieses Script gültig?"*
— weil Hactar es ausführt und damit die Trust-Boundary verantwortet.
Slart und Cortex sind **Konsumenten** dieser Wahrheit, keine
parallelen Implementierungen.

Konkret: ein Spring-`@Service` namens `HactarService` in
`vance-brain`, der zwei Methoden exponiert:

```java
public interface HactarService {

    /**
     * Minimal-Validation: Syntax-Parse, Header-Block-Parse,
     * Tool-Allowlist-Intersection. Schnell, lokal, kein LLM-Call.
     * Wird von Hactar-LOADING (immer) und Slart-VALIDATING (immer)
     * aufgerufen. Cortex-`POST /scripts/validate` delegiert ebenfalls.
     */
    ValidationResult validate(String code, String language, ExecutionContext ctx);

    /**
     * Deep-Validation: LightLlmService mit Recipe `script-review`.
     * LLM-Review der Logik, optional Dry-Run mit `@fixture`-Inputs
     * (Phase 4 aus script-engine.md §3.5.1). Teuer.
     * Wird von Hactar-VALIDATING (opt-in) und Cortex-
     * `POST /scripts/validate-deep` aufgerufen.
     */
    ValidationResult deepValidate(String code, String language, ExecutionContext ctx);
}

public record ValidationResult(
    boolean ok,
    List<ValidationIssue> issues,   // empty when ok
    Duration duration,
    @Nullable String cacheKey       // content-hash; für POST /scripts/validate-deep caching
) {}

public record ValidationIssue(
    Severity severity,              // ERROR | WARN | INFO
    String code,                    // z.B. "syntax", "missing_required_tool", "logic"
    String message,
    @Nullable Integer line,
    @Nullable Integer column
) {}
```

**Konsumenten-Mapping:**

| Konsument | Methode | Auslöser |
|---|---|---|
| `HactarEngine.LoadingPhase` | `validate(...)` | jeder Hactar-Lauf |
| `HactarEngine.ValidatingPhase` | `deepValidate(...)` | nur wenn `validateBeforeRun=true` |
| `JsScriptArchitect.validateDraftShape` (in Slart) | `validate(...)` | jede Slart-VALIDATING-Iteration für SCRIPT_JS |
| `JsScriptArchitect` (optional, in Slart) | `deepValidate(...)` | nur wenn Slart-Engine-Param `deepValidate=true` (default `false` — sonst LLM-Kosten-Falle im Recovery-Loop) |
| `CortexScriptController.validate` (REST) | `validate(...)` | Cortex Quick-Validate-Button |
| `CortexScriptController.validateDeep` (REST) | `deepValidate(...)` | Cortex Deep-Validate-Button, Content-Hash-Cache |

**Warum nicht in Slart oder als separater `ScriptValidationService`:**

- Slart authoring → Slart owning Validation hieße: jeder neue
  Schema-Architect duplicates seine eigene Validierungslogik
  (Recipe-Schemas tun das heute schon, weil Recipes strukturell pro
  Schema unterschiedlich sind — Scripts sind das **nicht**, Parse
  ist Parse).
- Ein neutraler `ScriptValidationService` wäre eine Phantom-Owner —
  niemand fühlt sich verantwortlich, Bugs landen zwischen den Beans.
  Hactar ist klar zuständig: wenn ein „valides" Script bei Execution
  crasht, ist die Validate-Logik kaputt → Hactar-Issue.

**Was Slart *nicht* an Hactar delegiert:**

- Recovery-Hint-Generation. Wenn `validate(...)` `!ok` zurückgibt,
  baut Slart aus den `issues` selbst den Re-PROPOSE-Hint (analog zu
  heutigem `MarvinArchitect.validateDraftShape` → Recipe-Inventar-
  Hint).
- Audit-Chain-Anbindung. `LlmCallRecord`-Anhang an `ArchitectState`
  bleibt Slart-intern.

## 6. Architektur-Entscheidungen (resolved 2026-06-16)

### 6.1 Python-Executor — **kein v1**

Entscheidung: **Kein Python in v1.** `SCRIPT_PY` als Enum-Wert
oder Schema-Eintrag wird **nicht** eingeplant — kommt erst wenn ein
konkreter Python-only-Bedarf da ist und dann mit eigener Spec-
Erweiterung (GraalPy-Sandbox-Policy, Host-API-Bindings,
Subprocess-vs-in-JVM-Entscheidung). `HactarServiceImpl` wirft
heute schon `IllegalArgumentException` auf `language != "js"` —
das bleibt der Marker.

### 6.2 Hactar = ThinkEngine + Service-Helper

Entscheidung: **ThinkEngine, mit Service-Komponenten daneben.** Das
existierende `HactarService` (Phase 1) deckt die Validations-
Surface ab — kein eigener Service-Spawn-Pfad. `HactarEngine` als
ThinkEngine bekommt:

- Lane-Locking + ProcessEvents + Pending-Queue (gratis von der
  ThinkEngine-Basis)
- `LoadingPhase` + (optionale) `ValidatingPhase` + `ExecutingPhase`
  (Phase 3)
- Heartbeats via `vance.process.progress(...)` (siehe §6.5) —
  Long-Running-Scripts melden Progress an den Parent

Service-Komponenten daneben (kein Spawn):
- `HactarService.validate(...)` / `deepValidate(...)` — bereits in
  Phase 1 fertig, von Slart + Cortex genutzt
- ggf. weitere stateless Helper, wenn sich beim Phase-3-Bau zeigen
  dass sie passen (z.B. Header-Lookup, Tool-Allowlist-Resolution)

Damit ist das Spawn-Schnittstelle uniform (Scheduler → Recipe →
Engine), aber die teilbare Validations-Logik bleibt als Service
auch für Nicht-Spawn-Konsumenten (Cortex-REST, Slart-Authoring)
sauber adressierbar.

### 6.3 Auto-Repair — nicht v1

Entscheidung: **Kein Auto-Repair-Loop (Hactar-FAILED → Slart-
Spawn) in v1.** Manuell: User triggert Slart mit `mode=UPDATE +
existingScriptRef + failureReason` aus Cortex / Inbox-Action, dann
neuer Hactar-Lauf — Vorgang wiederholt.

Offen lassen: **wo das Failure-Memo bis zum nächsten Versuch
abgelegt wird** — bisher gibt es kein definiertes Speicherort.
Cortex hat den Run-Panel-Kontext (FAILED ist live im UI sichtbar);
Inbox-Items haben einen Payload-Slot. Ein dedizierter
„Script-Failure-Memo"-Doc-Pfad ist nicht nötig solange der User
manuell triggert — der `failureReason`-Engine-Param wird aus dem
aktiven Kontext (Cortex-Run-Panel / Inbox-Payload) gelesen, nicht
aus persistentem Memo.

### 6.4 Recipe-Routing-Fallback — saubere Lösung, keine Migration

Entscheidung: **Option B (`slart-and-run`).** Setting
`routing.fallback.recipe` Default wechselt auf neues bundled
Recipe `slart-and-run` (Slart mit `outputSchemaType=SCRIPT_JS`,
`planOnly=false` → Self-Execute via Hactar). Keine Rücksicht auf
existierende `recipe="hactar"`-Caller — wenn jemand das alte
Verhalten brauchte, war er auf einer falschen Abstraktion (Hactar
wird Executor, das alte Authoring-Verhalten gibt es nicht mehr).

Migration ist **keine**: das alte Hactar-Authoring entfällt mit
Phase 3, der Routing-Fallback wechselt zeitgleich. Wer einen
„generate-and-run"-Endpunkt erwartet, bekommt ihn jetzt sauber
über `slart-and-run`.

### 6.5 Script-Heartbeats — ok, in Phase 3

Entscheidung: **`vance.process.progress(message, payload)` als
neue `@HostAccess.Export`-Methode in der `VanceScriptApi`-Surface.**
Schickt ein `PROCESS_PROGRESS`-Event auf den Hactar-Process; Watch-
Konsumenten (Web-UI Run-Panel, Inbox) zeigen den Fortschritt live.

Implementierung in Phase 3 zusammen mit der `ExecutingPhase`-
Refactor.

### 6.6 Spätere Schema-Erweiterungen (informational)

Slart-Workflow-Architect ist klar geplant (separate Spec/Iteration),
aber **nicht in diesem Plan**. Andere mögliche Schemas
(`SETTINGS_FORM`, `WIZARD`, `PERSONA`) sind Folgearbeit. Phase 3-5
hier sind ausschließlich auf SCRIPT_JS fokussiert; die Schema-
Architects-Mechanik (Phase 2a) macht die Erweiterung trivial.

## 7. Migration

**Phase 0 — Spec-Update.** Spec-Texte in
`slartibartfast-engine.md`, `cortex.md`, `script-engine.md`,
`recipe-routing.md`, `think-engines.md` synchronisieren. Diese
Planungsdatei beschreibt die Ziel-Architektur — die Spec ist die
verbindliche Quelle, sobald implementiert.

**Phase 1 — `HactarService` extrahieren.** Neuer Spring-`@Service`
`HactarService` mit `validate(...)` + `deepValidate(...)` (siehe
§5.6). Initial-Implementierung übernimmt die Parse/Header-Logik
aus der heutigen Hactar-`ValidatingPhase` plus das LLM-Review-
Pattern aus der heutigen `ReviewingPhase`. Recipe `script-review`
unter `vance-brain/src/main/resources/vance-defaults/_vance/recipes/`
für den `LightLlmService`-Call. Unit-Tests für beide Methoden mit
typischen Failure-Cases (Syntax-Error, fehlende `@requiresTools`,
nicht-existente Tools im Allow-Set, LLM-Review-Reject).

**Phase 2 — Slart-Schema `SCRIPT_JS`.** Neue
`JsScriptArchitect`-Bean unter
`slartibartfast/architect/JsScriptArchitect.java`, delegiert an
`HactarService.validate(...)` (in seinem `validateDraftShape`).
Neuer `OutputSchemaType.SCRIPT_JS`. Persistenz-Pfad
`scripts/_slart/<runId>/<name>.js`. ai-test
`SlartibartfastScriptJsRecipeShapeLlmTest` analog zu
`SlartibartfastMarvinRecipeLlmTest`.

**Phase 3 — Hactar shrinks to Executor.** Phasen
`FramingPhase`, `ReviewingPhase`, `DraftingPhase` in Hactar
**löschen**. Heutige `ValidatingPhase` wird zur neuen
`VALIDATING`-Phase umgebaut, die nur noch
`hactarService.deepValidate(...)` aufruft (opt-in via
`validateBeforeRun`). `LoadingPhase` ruft
`hactarService.validate(...)` (immer). `ExecutingPhase` bleibt
strukturell, ruft `ScriptExecutor`. `HactarState` reduziert auf
`scriptRef`, `scriptParams`, `language`, `timeout`,
`validateBeforeRun`, `validationResult`, `executionResult`,
`failureReason`. Bundled Recipe `hactar.yaml` umstellen:
engine=hactar, params nur Executor-relevant.

**Phase 4 — Trigger-Verdrahtung.**
- Bundled Recipe `slart-and-run.yaml` (Slart SCRIPT_JS + Self-Execute
  über Hactar).
- Setting `routing.fallback.recipe` Default-Wert auf
  `slart-and-run` umgebogen.
- Bundled Recipe `hactar-run.yaml` (engine=hactar, params nur
  durchgereicht) für Scheduler-Use-Case.
- Tool `hactar_run` als built-in Tool registrieren (Wrapper über
  `process_create(recipe="hactar-run", params=…)`).

**Phase 5 — Cortex umbiegen.**
`POST /scripts/generate` akzeptiert `mode` (`CREATE`/`UPDATE`) +
`existingScriptRef` + `failureReason` und ruft intern Slart mit
`SCRIPT_JS`. Polling-Endpoint sieht das Slart-Payload.
`POST /scripts/validate` + `POST /scripts/validate-deep` delegieren
an `HactarService.validate(...)` / `deepValidate(...)` — Controller
wird zum dünnen REST-Wrapper. Frontend: alter
`CortexHactarDialog` ersatzlos abgelöst durch zwei separate
Toolbar-Buttons „✨ Generate" / „✨ Update" (Sichtbarkeit
abhängig vom Editor-Inhalt, siehe §5.5).

**Phase 6 — Python-Schema:** entfallen (Entscheidung §6.1). Wird
eigene Spec-Erweiterung wenn Bedarf entsteht — kein
`SCRIPT_PY`-Slot vorab.

## 8. Risiken / Kosten

- **LLM-Kosten pro Slart-Lauf** sind höher als pro Hactar-Lauf
  heute (mehr Phasen, Evidence-Binding, Recovery-Loops). Für
  einmalige Script-Generierung egal; wenn jemand erwartet, dass
  Hactar im Cortex-Hactar-Dialog billig 10× hintereinander
  generiert (Improve-Modus mit Iteration), wird das spürbar.
  Mitigation: Slart-Defaults für SCRIPT_JS evtl. mit
  `maxRecoveries=2` statt 5.
- **Bundled-Recipes-Refactor** trifft mehrere Konsumenten gleichzeitig
  (`recipe-routing.md`-Fallback, Scheduler-Use-Cases, Cortex).
  Migrationsphasen halten das auseinander.
- **Hactar-Trigger-Surface** muss klar dokumentiert sein, sonst
  bauen Kit-Authoren weiter `process_create(recipe="hactar",
  goal="…")` und bekommen einen Executor-Failure statt eines
  Script-Generators.

## 9. Bewusst nicht im Scope

- **Live-Edit-Modus** für bestehende Scripts (in-place patch ohne
  neuen `_slart/<runId>/`-Bucket) — siehe Slart §8 Garantie.
- **Mehr-Datei-Scripts** (mehrere `.js`-Dateien mit Import). Slart
  schreibt Single-File-Scripts; Multi-File ist `specification/public/skills.md`-Territory.
- **JS-Module-Loading.** Bleibt bei `script-engine.md` §8 — flache
  Source, kein `require`/`import`.
- **Hactar als Foot-side-Executor.** Foot hat
  `ClientScriptExecutor` für Remote-Tool-Calls; Hactar bleibt
  Brain-Engine. Brain-Hactar kann Foot-Tools über
  `vance.tools.call` mit-routen (dank Tool-Dispatcher), das ist
  schon im `script-engine.md` §4a-Routing abgedeckt.
- **Auto-Repair-Loop** (Hactar-Failure → Slart-Improve → Hactar-Retry
  automatisch). Caller-Decision, nicht Engine-Default — siehe §6.3.

## 10. Status

**Alle Architektur-Entscheidungen aus §6 sind resolved (2026-06-16).**
Nicht mehr offen:

- ✅ §6.1 Python — kein v1
- ✅ §6.2 ThinkEngine + Service-Helper — Hactar bleibt ThinkEngine,
  Validations-Logik als Service (`HactarService`) verfügbar
- ✅ §6.3 Auto-Repair — nicht v1, manuell über Slart UPDATE
- ✅ §6.4 Routing-Fallback — Option B (`slart-and-run`)
- ✅ §6.5 Heartbeats — `vance.process.progress(...)` in Phase 3
- ✅ §6.6 weitere Schemas — Folgearbeit, kein Scope

**Noch offen** (bei Phase 3 zu klären):

1. **`validateBeforeRun`-Default pro Trigger-Quelle**: hart-codiert
   pro Adapter (Scheduler-Adapter setzt `false`, Cortex-Test-Run-
   Adapter setzt `true`), oder immer explizit vom Caller und
   Adapter haben nur eine Convenience-Vor-Belegung? — Antwort
   wird im Adapter-Code sichtbar (Default in Recipe vs. Code).
2. **Direkter WebHook-Trigger** (`POST /brain/{tenant}/hactar/run`):
   nicht angeschnitten in den Antworten — vermutlich nicht v1
   nötig (Scheduler + Tool + Inbox + Engine-Spawn decken den Bedarf).

Nach Klärung: Übersetzung der Ziel-Architektur in
`specification/public/slartibartfast-engine.md` (neuer Schema-Eintrag),
`specification/public/hactar-engine.md` (neue Datei — heute existiert
keine, nur die archivierte Planung), `specification/public/recipe-routing.md`
(Fallback umgebogen), `specification/public/cortex.md` (Hactar-Dialog-Pfad).
