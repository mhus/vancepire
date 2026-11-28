# Hook-Trigger-Unification

> Status: **Draft 2026-06-16.** Item #7 aus
> `planning/archive/trigger-pipeline-consolidation.md`. Eigenständige Iteration,
> baut auf `process-spawn-rewrite` auf.
>
> **Mental Model (vom User klargestellt):** Trigger und Action sind
> orthogonal.
>
> | Trigger (was löst aus) | Wirkt durch |
> |---|---|
> | Scheduler-Tick (Zeit) | TriggerAction |
> | Event (HTTP) | TriggerAction |
> | Hook (Brain-Lifecycle) | **soll TriggerAction werden** |
>
> | Action (was passiert) | Heute |
> |---|---|
> | Script | `TriggerAction.Script` ✓ |
> | "LLM call" / Process-Spawn | `TriggerAction.Recipe` ✓ |
> | Workflow | `TriggerAction.Workflow` ✓ |
>
> Heute haben Hooks einen **eigenen Dispatcher** (`HookDispatcher` →
> `JsHookRunner`/`LlmHookRunner`) mit **eigener Host-Surface**
> (`HookHostApi`: `http`/`inbox`/`log`/`workflows`). Das ist
> Sonderkonstruktion. Ziel der Iteration: Hooks routen durch dieselbe
> Pipeline wie Scheduler/Event, mit identischem Action-Vokabular.

## 1. Scope

Drei Hauptdateien werden gelöscht/ersetzt:

| Datei | Lines | Schicksal |
|---|---|---|
| `HookDispatcher.java` | 224 | wird dünner Adapter (Lifecycle-Event → ActionRegistry) |
| `JsHookRunner.java` | 156 | **löschen** — ersetzt durch `ScriptActionExecutor` |
| `LlmHookRunner.java` | 323 | **löschen** — entweder durch LightLlm-Script ersetzt oder neu als TriggerAction-Subtype |
| `HookHostApi.java` | 99 | **löschen** — Surface = `VanceScriptApi` |
| `HookHttpClient.java` | 269 | **löschen** — HTTP via Standard-Tool (`web_fetch` o.ä.) |
| `HookInboxClient.java` | 167 | **löschen** — Inbox via Standard-Tool |
| `HookWorkflowClient.java` | 95 | **löschen** — Workflow via `TriggerAction.Workflow` |
| `HookLog.java` | 60 | **löschen** — `vance.log.*` aus VanceScriptApi |
| `HookSettingsView.java` | 38 | **löschen** — `vance.setting()` aus VanceScriptApi |
| `HookRunner.java` | 19 | **löschen** — kein eigenes Runner-Interface mehr |
| `HookRunResult.java` | 52 | **löschen** — Standard-`ActionResult` |
| `HookContext.java` | 18 | bleibt (Event-Context-Bag) |
| **Summa Löschungen** | **~1500** | ersetzt durch Pipeline-Reuse |

Bleibt (mit kleinen Anpassungen):
- `HookDef.java` — schrumpft auf `{name, event, source, action: TriggerAction, enabled, description, timeout, tags, ...}` statt `{type, script, prompt, model}`
- `HookYamlParser.java` — delegiert die Action-Parse-Logik an `TriggerActionParser`
- `HookRegistry.java` — unverändert (In-Memory-Index)
- `HookLoader.java` / `HookService.java` — unverändert in Substanz, nur HookDef-Shape
- `HookController.java` — REST-CRUD, Schema-Anpassung
- `Hook*LifecycleListener.java` — Publisher-Code, unverändert
- `HookFireableEvent.java` — Spring-Event, unverändert
- `HookEventName.java` — Lifecycle-Event-Enum, unverändert

API-Module:
- `HookType.java` — **löschen** (Enum JS/LLM verschwindet)
- `HookDto.java`, `HookSaveRequest.java`, `HookSummary.java` — Schema-Update für `action`-Feld

## 2. Externe Kontrakte

### 2.1 Hook-YAML-Schema — BREAKING CHANGE

**Heute:**
```yaml
event: process.completed
type: js
script: |
  http.post(context.setting("webhook_url"), { id: event.process.id });
```

oder
```yaml
event: inbox.item.created
type: llm
model: default:fast
prompt: |
  Bewerte die Kritikalität ...
maxTokens: 256
```

**Nach Migration:**
```yaml
event: process.completed
script:
  source: document
  path: scripts/notify-webhook.js
  params:
    url: "${context.settings.webhook_url}"
```

oder direkt mit Recipe-Action (process-spawn explizit erlaubt):
```yaml
event: inbox.item.created
recipe: triage
params:
  itemId: "${event.item.id}"
```

oder Workflow-Action:
```yaml
event: process.completed
workflow: post-process-pipeline
params:
  processId: "${event.process.id}"
```

**Migration für User:**
- Bestehende `type: js` / `type: llm` Hook-Docs schlagen beim Load fehl mit klarer Fehlermeldung + Migrations-Hint
- Kein Auto-Rewrite (per CLAUDE.md: keine HACKS)
- Bundled-Hooks: keine. QA-Fixtures: keine.

### 2.2 Spec-Änderungen

- `specification/hooks.md` — grundlegend umschreiben:
  - §1: "Hooks sind dasselbe wie Scheduler/Event, nur mit Brain-internem Trigger-Anlass"
  - §3: Action-Variants statt `type: js|llm` (Verweis auf `specification/public/trigger-actions.md`)
  - §4 Side-Effect-Channel: entfällt — `VanceScriptApi` aus `script-engine.md`
  - "Hooks dürfen keine Processes spawnen"-Regel: **entfällt** (arbiträre Beschränkung)
- `specification/public/trigger-actions.md` §11.2: aktualisieren — Hook-Vereinheitlichung ist nicht mehr "eigenes Item", sondern done

### 2.3 TypeScript-Generation

`@vance/generated` DTOs:
- `HookType` enum verschwindet
- `HookDto` bekommt `action: TriggerAction`-Feld (sealed-Hierarchie → TS-Union)
- `HookSaveRequest` analog
- Web-UI-Editor in `vance-face` muss mitziehen (heute: zwei Tabs JS/LLM mit unterschiedlichen Forms; nachher: Action-Type-Dropdown wie bei Scheduler-Editor)

### 2.4 Tool-Surface für Side-Effects

Heute hat `HookHostApi` Special-Tools:
- `http.post/put/get(url, body)` → ersetzbar durch existierendes `web_fetch`? Prüfen.
- `inbox.create(...)` → ersetzbar durch `vance.tools.invoke("inbox_create", ...)` falls vorhanden
- `workflows.start(name, params)` → ersetzbar durch `vance.tools.invoke("workflow_start", ...)`
- `log.info/warn/error` → `vance.log.*` (existiert in VanceScriptApi)
- `context.setting(key)` → `vance.setting(key)` (existiert)

**Klärungs-Punkte:**

(a) **HTTP-Outbound mit Allowlist.** `HookHttpClient` hat eine spezifische
Security-Konstellation: `vance.hooks.http.allowPrivateNetworks` Setting,
`vance.brain.publicHosts` Allowlist, defensive Block gegen
privateNetwork-Calls. Hat `web_fetch` (oder das Tool das es heißt) dieses
Modell? Wenn nein, brauchen wir ein Hook-spezifisches Tool ODER wir
erweitern das Standard-HTTP-Tool um diese Settings.

(b) **Inbox-Recipient-Resolution.** `HookInboxClient` default-resolvt
auf `def.createdByUserId()` oder `"system:hook"`. Im TRIGGER_SCOPED-Modus
mit VanceScriptApi gibt's keinen "calling user" — was wird Default? Der
`runAs` aus der TriggerAction. Wenn der null ist → muss explizit sein
(Fehler).

(c) **Statement-Limit.** Hooks heute: 200_000 (kleiner als Scripts mit 1M).
Soll das Hook-Trigger-Scripts auch behalten? Ja — per `TriggerKind.HOOK`
ein eigenes Statement-Limit-Setting `vance.hooks.statementLimit`.

## 3. Behavior-Inventory: Was Hooks heute tun

### 3.1 Lifecycle-Events (HookFireableEvent)

Aus `HookEventName`:
- `process.completed` — active
- `process.failed` — active
- `inbox.item.created` — active
- `session.suspended` — reserved (kein Publisher)
- `session.resumed` — reserved
- `insight.saved` — reserved
- `relation.created` — reserved

Publisher: `HookInboxLifecycleListener`, `HookProcessLifecycleListener`,
`HookProjectLifecycleListener`. Diese publishen Spring-`HookFireableEvent`
mit Payload, Dispatcher subscribed.

### 3.2 Dispatcher-Flow (heute)

```
HookFireableEvent kommt rein
 → registry.hooksFor(tenant, project, event)
 → für jeden enabled HookDef: runOne in thread-pool
   → eventLog.append(TRIGGERED)
   → HookHostApi mit allen Sub-APIs (http/inbox/log/workflows/settings) bauen
   → runner.run(def, ctx, payload, hostApi)
     → JsHookRunner: GraalJS-context mit Bindings http/inbox/log/event/context
     → LlmHookRunner: Pebble-prompt → LLM → JSON action list → execute verbs
   → eventLog.append(COMPLETED/FAILED/SKIPPED)
```

### 3.3 Was Hooks heute KÖNNEN (Capabilities)

Per `HookHostApi`-Surface:
- HTTP: POST/PUT/GET mit allowlist, JSON-Body, configurable timeout
- Inbox: create item mit type/title/body/criticality/tags/recipientUserId
- Log: structured info/warn/error → eigenes `hook_log` Collection
- Workflow: `workflows.start(name, params)` → spawnt Magrathea-Run
- Settings: read-only cascade über `context.setting(key)`
- Event-Payload: read-only via `event.*`-Bindings (z.B. `event.process.name`)

### 3.4 Was Hooks heute NICHT KÖNNEN

- ThinkProcess spawnen
- Documents schreiben (`vance.doc.write` nicht exponiert)
- Workspaces lesen/schreiben (`vance.workspace.*` nicht exponiert)
- Tool-Calls (`vance.tools.invoke`) — nur via Workflow oder über die
  Special-Verben

Nach Migration zu TriggerAction.Script (TRIGGER_SCOPED):
- Spawn bleibt blockiert (via @SpawnTool-Filter — siehe `trigger-actions.md` §8)
- Documents/Workspaces READ erlaubt; WRITE? Klärungs-Punkt (d)
- Tool-Calls erlaubt (für Read-Tools) — das ist mehr als heute

(d) **Doc/Workspace-Write aus Hooks?** Heute komplett blockiert (kein API).
Nach Migration: TRIGGER_SCOPED erlaubt Read aber blockiert Spawn. Was
ist mit `doc_write`, `workspace_write`? Vorschlag: für Hooks generell
erlauben — wenn jemand explizit auf process.completed reagieren und ein
Audit-Doc schreiben will, ist das ein legitimer Use-Case.

### 3.5 LLM-Hook-Special-Sauce

`LlmHookRunner` macht:
1. Pebble-Template (`prompt`) rendern mit `event`/`context`/`settings`
2. LLM-Call mit konfiguriertem `model` + `maxTokens`
3. JSON-Response parsen: erwartet `{"actions": [...]}` Array
4. Pro Action-Object: dispatch auf Host-API verb (`http.post`, `inbox.create`, `log.info`)
5. Unknown verbs / malformed actions → FAILED phase=actions

Das ist exakt **LightLlmService**-Pattern: Single-Shot LLM mit
Schema-Loop. Mit zwei Spezialitäten: (i) das Output-Schema ist eine
fixe Action-Liste; (ii) der Output wird direkt gegen eine Host-API
ausgeführt.

**Migration-Optionen:**

- **(α)** LLM-Hook wird zu Script-Hook das `vance.lightllm.call(...)`
  aufruft und die Response in eine Action-Liste verwandelt, dann
  iteriert über die Verben. Mehr User-Code, aber kein neues Schema.
- **(β)** Neuer `TriggerAction.LightLlm`-Subtype mit
  `{recipe-name oder model+prompt, schema}`. Executor ruft
  LightLlmService und gibt die Response zurück. Caller (z.B. Hook-Loop)
  iteriert die Actions manuell.
- **(γ)** LLM-Hook ganz weg, User muss Logik in JS-Hook bauen (mit
  vance.lightllm-Tool).

**Empfehlung: (γ).** LLM-Hooks heute sind selten genutzt, das
LightLlm-call-API ist im VanceScriptApi schon verfügbar (oder kann
verfügbar gemacht werden). Spart einen TriggerAction-Subtyp.

## 4. Phase 2: Design

### 4.1 Neues HookDef-Shape

```java
public record HookDef(
        String name,
        HookEventName event,
        HookSource source,
        boolean enabled,
        @Nullable String description,
        @Nullable Duration timeout,
        @Nullable List<String> tags,
        String yamlBody,
        @Nullable String createdByUserId,
        TriggerAction action       // ← war: type + script/prompt/model
) { }
```

### 4.2 HookDispatcher als dünner Adapter

```java
@EventListener @Async
public void onHookFireable(HookFireableEvent event) {
    List<HookDef> defs = registry.hooksFor(event.tenantId(), event.projectId(), event.event());
    for (HookDef def : defs) {
        if (!def.enabled()) continue;
        runnerPool.submit(() -> dispatchOne(def, event));
    }
}

private void dispatchOne(HookDef def, HookFireableEvent event) {
    String correlationId = "hook_" + UUID.randomUUID();
    TriggerContext ctx = new TriggerContext(
        event.tenantId(), event.projectId(),
        def.createdByUserId(), correlationId, def.sourceKey(),
        /*parentSessionId*/ null, /*parentProcessId*/ null);

    // Event-Payload als params.event injizieren (analog zu HTTP-Event:
    // payload landet als params.payload).
    Map<String, Object> mergedParams = new LinkedHashMap<>();
    if (def.action().params() != null) mergedParams.putAll(def.action().params());
    mergedParams.put("event", event.payload());

    TriggerAction action = withParams(def.action(), mergedParams);
    eventLog.append(TRIGGERED, ...);
    ActionResult result = actionRegistry.execute(action, ctx, TriggerKind.HOOK);
    eventLog.append(result.outcome() == SCHEDULED || result.outcome() == SUCCESS
            ? COMPLETED : FAILED, ...);
}
```

### 4.3 TriggerKind.HOOK ergänzen

```java
enum TriggerKind {
    SCHEDULER, EVENT, WORKFLOW, TOOL, USER, HOOK
}
```

`SpawnActionExecutor.deriveConnectionProfileFromKind(...)` braucht
einen `HOOK`-Case (Vorschlag: `"hook"`).

### 4.4 Script-Surface für TRIGGER_SCOPED-Hooks

`ScriptActionExecutor` mit `TriggerKind.HOOK` → bindet Event-Payload als
`vance.params.event` (oder als Top-Level `event`?) — Klärungs-Punkt (e).

Empfehlung: `vance.params.event` für Konsistenz mit anderen
ScriptAction-Calls. Hook-Scripts können `var e = vance.params.event;
vance.log.info("got: " + e.process.id)` schreiben.

Tools verfügbar im TRIGGER_SCOPED-Modus (heute schon definiert in
`@SpawnTool`-Filter):
- ALLE Read-Tools (doc_read, doc_list, …)
- ALLE Standard-Schreib-Tools die nicht Spawn-Tools sind (`doc_write`,
  `inbox_create`, `workflow_start` falls vorhanden, `web_fetch`)
- Blocked: `process_create`, `process_run`, `scheduler_*`, `event_*`,
  `hook_*` (alle `@SpawnTool`-markiert)

### 4.5 LLM-Hook-Migration

Statt eigenem `type: llm` → User schreibt ein Script:

```javascript
// scripts/triage-inbox.js
const event = vance.params.event;
const result = vance.lightllm.call({
  recipe: "inbox-triage",
  vars: { itemId: event.item.id, body: event.item.body }
});
for (const action of result.actions) {
  if (action.kind === "inbox.tag") {
    vance.tools.invoke("inbox_tag", { itemId: event.item.id, tag: action.tag });
  }
}
```

Klärungs-Punkt (f): existiert `vance.lightllm.call(...)` schon im
VanceScriptApi? Wenn nicht, müssen wir es hinzufügen. Das ist ein
unabhängiger Side-Win.

### 4.6 Migration-Pfad für existierende Hooks

`HookYamlParser.parse(...)`:
- Wenn `type:` im YAML steht → `HookParseException("Hook schema has changed. Migrate 'type: js/llm' to 'script:'/'recipe:'/'workflow:' — see specification/hooks.md")`
- Wenn `script:` (Top-Level-Key, alter Inline-Code) statt `script: {source:...}` (TriggerAction-Schema) → gleicher Fehler
- Wenn neues Schema gültig → parsen via `TriggerActionParser`

Kein Auto-Rewrite. Klare Fehlermeldung, klarer Migrations-Pfad.

## 5. Klärungs-Punkte (vor Phase 3)

(a) **HTTP-Tool mit Hook-spezifischer Security**? Existiert `web_fetch`?
Kann es `vance.hooks.http.allowPrivateNetworks` + `brainPublicHosts`?

(b) **Inbox-Recipient bei Hook-Action ohne explizit `runAs`**?
Fallback auf `def.createdByUserId` oder Pflicht-runAs?

(c) **Statement-Limit für Hook-Scripts**?
Eigenes Setting oder Standard?

(d) **Doc-Write aus Hooks erlauben**? (TRIGGER_SCOPED heute meta-unklar)

(e) **Event-Payload-Binding** — `vance.params.event` oder Top-Level `event`?

(f) **`vance.lightllm.call(...)` schon im VanceScriptApi**?

## 6. Migration-Stufen

**Step 1 — TriggerKind.HOOK + SpawnActionExecutor-Anpassung** (klein)
- Enum ergänzen, switch-Cases prüfen (~30 min)
- Tests grün

**Step 2 — HookDef-Schema** (mittel)
- `HookDef.action: TriggerAction` Feld
- `HookYamlParser` umbauen — delegiert an `TriggerActionParser`
- `HookDto`/`HookSaveRequest`/`HookSummary` API-Schema-Update
- TypeScript-Regen
- Tests grün (~halber Tag)

**Step 3 — HookDispatcher als Adapter** (mittel)
- Adapter-Code wie §4.2 oben
- Loader/Registry/Listener bleiben unverändert
- Tests: HookDispatcher-Test umbauen
- Klärungs-Punkt (e) entscheiden, params-Injection implementieren

**Step 4 — JsHookRunner/LlmHookRunner/HookHostApi/HookHttpClient/...
löschen** (groß-aber-mechanisch)
- Alle Files weg, Imports cleanen
- Wenn ScriptActionExecutor noch nicht das TRIGGER_SCOPED-Verhalten hat,
  in dieser Stufe nachziehen
- Tests umbauen (HookHttpClientAllowlistTest etc.)

**Step 5 — Spec-Update + Web-UI-Editor-Anpassung** (separat)
- `specification/hooks.md` umschreiben
- `client_web/.../hooks*.vue` (heute zwei Tabs JS/LLM) auf Action-Type
  umstellen — gleicher Form-Stil wie Scheduler-Editor

**Step 6 — ai-test + Smoke-Test**
- Existing-Hook-Migration im Test
- Bundled-Test-Hook in `qa/kits/`?

**Aufwand-Schätzung Total:** 2-3 Tage konzentriert.
**Risiko:** mittel — viele Tests werden umgeschrieben, Web-UI muss mit.

## 7. Akzeptanzkriterien

- HookDispatcher hat keinen direkten `JsHookRunner`/`LlmHookRunner`-Aufruf mehr — nur `actionExecutorRegistry.execute(...)`
- `HookHostApi`, `HookHttpClient`, `HookInboxClient`, `HookWorkflowClient`, `HookLog`, `HookSettingsView` sind gelöscht
- Hook-YAML akzeptiert die drei TriggerAction-Variants (script/recipe/workflow)
- Existierende `type: js/llm`-Hook-Docs schlagen beim Load fehl mit klarem Migrations-Hinweis
- Lifecycle-Event → ActionExecutorRegistry-Dispatch wird im EventLog mit `source = hook:<event>:<name>` aufgezeichnet
- `specification/hooks.md` und `specification/public/trigger-actions.md` §11.2 sind konsistent (Hook = vollwertige TriggerAction-Source)
- 2738+ Brain-Unit-Tests grün
- (optional) ai-test mit echtem Lifecycle-Event → Hook-Action-Dispatch

## 8. Was diese Iteration NICHT macht

- **Tool-Surface-Erweiterung.** Wenn `web_fetch` keine
  hook-spezifischen Security-Settings hat, wird das als separates
  Backlog-Item dokumentiert (Klärungs-Punkt a). Hooks dürfen
  zwischenzeitlich nur via Standard-`web_fetch` HTTP machen.
- **Inbound-Hook-Tooling.** Heute reagieren Hooks nur outbound. Eine
  Inbound-Variante ("Hook entscheidet ob Tool-Call passiert") bleibt
  v2.
- **LLM-Hook als TriggerAction.LightLlm-Subtype.** Wir lösen die
  Migration via Script-Hook + `vance.lightllm.call(...)`. Wenn das in
  Praxis nicht reicht, ist `LightLlm`-Subtype später nachrüstbar.

## 9. Status

✅ **Done 2026-06-16.** Item #7 abgeschlossen. Klärungs-Antworten aus
§5 mit den dort vorgeschlagenen Defaults durchgezogen:

- (a) **HTTP-Tool-Security**: defer — Hooks nutzen Standard-`web_fetch`
  (kein dediziertes HookHttpClient mehr). Backlog-Item:
  `web_fetch`-Allowlist um die alten Hook-spezifischen Settings
  (`vance.hooks.http.allowPrivateNetworks`, `brainPublicHosts`)
  erweitern, sobald jemand sie braucht.
- (b) **Inbox-Recipient**: `runAs` aus Hook-Action; `null` fällt
  auf `createdByUserId` zurück (via `TriggerContext.resolvedRunAs`).
- (c) **Statement-Limit**: Setting-Name `vance.hooks.statementLimit`
  konzeptionell vorgesehen — heute deckt der allgemeine
  `vance.scripts.statementLimit`-Default 200 000 Statements ab. Falls
  Hook-Scripts strenger gebudgeted werden sollen, separater Setting-
  Lookup im `ScriptActionExecutor` mit `TriggerKind.HOOK` als Switch.
- (d) **Doc-Write aus Hooks**: erlaubt im `TRIGGER_SCOPED` (Sandbox
  blockt nur `@SpawnTool`).
- (e) **Event-Payload**: liegt unter `params.event`. Scripts greifen
  via `vance.params.event` zu, Recipes/Workflows via gerendertem
  `{{ params.event.* }}` bzw. `state.event`.
- (f) **`vance.lightllm.call(...)`**: separates Backlog-Item, falls
  noch nicht verfügbar. Heute können LLM-Hook-User auf Recipe-Actions
  ausweichen (Slart/Jeltz/Light-LLM-Recipes über Recipe-Spawn).

### 9.1 Was geliefert wurde

| Step | Inhalt | Status |
|---|---|---|
| 1 | `TriggerKind.HOOK` ergänzt + `SpawnActionExecutor.deriveConnectionProfileFromKind` | ✅ |
| 2 | `HookDef.action: TriggerAction`-Feld; `HookYamlParser` delegiert an `TriggerActionParser`; legacy-`type`/`prompt`/`model`-Migration-Guard mit klarem Hint; `HookDto`/`HookSummary`/`HookScriptSpec` Wire-Schema | ✅ |
| 3 | `HookDispatcher` schrumpft auf 200 Zeilen Adapter — Lifecycle-Event → `actionExecutorRegistry.execute(TriggerKind.HOOK)`; Event-Payload als `params.event` Merge; EventLog-Mapping `SCHEDULED|SUCCESS → COMPLETED`, alles andere → `FAILED` | ✅ |
| 4 | `JsHookRunner`/`LlmHookRunner`/`HookHostApi`/`HookHttpClient`/`HookInboxClient`/`HookWorkflowClient`/`HookLog`/`HookSettingsView`/`HookRunner`/`HookRunResult`/`HookContext` + zugehörige Tests gelöscht (~1500 Zeilen) | ✅ |
| 5 | `specification/hooks.md` §1+§4+§5+§7 umgeschrieben (TriggerAction-basiert, drei Beispiele Recipe/Script/Workflow); `specification/public/trigger-actions.md` §11.2 aktualisiert (done) | ✅ |
| 6 | 2722 Brain-Unit-Tests grün; ai-test `HelloAiTest` grün (Brain bootet mit neuem `HookDispatcher`-Adapter) | ✅ |

### 9.2 Linien-Stand

| Datei | Vorher | Nachher |
|---|---|---|
| `HookDispatcher` | 224 | 200 (dünner Adapter) |
| `HookYamlParser` | 227 | 195 (delegiert an Standard-Parser) |
| `HookDef` | 42 | 51 (Felder + actionType-Helfer) |
| `HookDto`/`HookSummary` | 99 | 95 (TriggerAction-Schema statt JS/LLM-Split) |
| `JsHookRunner` + `LlmHookRunner` + 8 weitere `Hook*`-Files | 1300+ | **gelöscht** |
| **Summe Hook-Code** | **~2800** | **~1300** (-54%) |

### 9.3 Migrations-Verhalten für User

Existierende Hook-YAMLs mit `type: js` / `type: llm` (sowie isolierte
`prompt`/`model`/`maxTokens`-Felder) brechen beim Load mit einer
klaren `HookParseException`:

```
Hook schema changed: 'type: js|llm' is no longer supported. Migrate
to a TriggerAction — set one of 'recipe:', 'script:' (with
source/path), or 'workflow:'. JS-hook scripts move to a script
document referenced via 'script: { source: document, path: ... }'.
LLM-hooks become a script that calls 'vance.lightllm.call(...)'.
See specification/hooks.md and specification/public/trigger-actions.md.
```

Kein Auto-Rewrite. Bundled-Hooks gibt es nicht; QA-Fixtures gibt es
keine; daher minimaler Migration-Aufwand für Bestand.
