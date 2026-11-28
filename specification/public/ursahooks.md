# Vancetope — Ursahooks

> **Stand Vancepire:** Es gibt genau einen Server-Prozess und keine Anzahl-Quotas für Hooks. Weiterleitung zwischen Pods beschreibt Vancetope.

> **Ursahooks** sind projektspezifische, lifecycle-event-getriebene Trigger.
> Sie sind konzeptuell dasselbe wie Scheduler und Events — nur mit
> einem Brain-internen Anlass (Process abgeschlossen, Inbox-Item
> erzeugt, Insight gespeichert, …) statt mit Zeit (Scheduler) oder
> HTTP (Event). Sie liegen als YAML-Dokumente unter
> `_vance/hooks/<event>/<name>.yaml` im Document-Layer und feuern eine
> [`TriggerAction`](trigger-actions.md) (`recipe:` / `script:` /
> `workflow:`) durch den zentralen `ActionExecutorRegistry`.
>
> Ursahook-Läufe landen im generischen Event-Log (siehe
> [scheduler §7](scheduler.md)) mit `source = hook:<event>:<name>`.
>
> Siehe auch: [trigger-actions](trigger-actions.md) | [scheduler](scheduler.md) | [events](events.md) | [script-engine](script-engine.md) | [recipes](recipes.md) | [user-interaction](user-interaction.md) | [knowledge-graph](knowledge-graph.md) | [integrationen-externe-systeme](integrationen-externe-systeme.md)

---

## 1. Begriffe und Abgrenzung

| Begriff | Was es ist |
|---|---|
| **Lifecycle-Event** | Ein im `UrsaHookEventName` registrierter Brain-internen Punkt (z.B. `insight.saved`, `process.completed`). Statisch katalogisiert, nicht user-definierbar. |
| **Ursahook-Doc** | YAML-Document unter `_vance/hooks/<event>/<name>.yaml` im Projekt oder `_tenant`. Dateiname (ohne `.yaml`) ist der Ursahook-Name innerhalb des Events. |
| **UrsaHookDispatcher** | Spring-Bean in `vance-brain`, der ein gefeuertes Lifecycle-Event auf alle aktiven Ursahooks fanned-out und pro Ursahook `actionExecutorRegistry.execute(action, ctx, TriggerKind.HOOK)` aufruft. |
| **Ursahook-Action** | Die `TriggerAction` aus dem Ursahook-YAML — eine von drei Variants (`Recipe`, `Script`, `Workflow`). Dispatcher reicht sie unverändert an die Action-Executor-Pipeline. |

**Verhältnis zu anderen Trigger-Quellen:**

| Trigger | Anlass | Pro Anlass eine YAML mit einer `TriggerAction` |
|---|---|---|
| **Scheduler** | Cron / Einmal-Datum | `_vance/scheduler/<name>.yaml` |
| **Event** | Inbound-HTTP (`POST /brain/.../event/...`) | `_vance/events/<name>.yaml` |
| **Ursahook** | Brain-internes Lifecycle-Event | `_vance/hooks/<event>/<name>.yaml` |

Alle drei nutzen denselben `TriggerAction`-Vertrag und denselben
`ActionExecutorRegistry`. Ursahooks sind nicht mehr eine Sonderform mit
eigener Side-Effect-Surface; sie sind eine vollwertige Trigger-Quelle.
Insbesondere dürfen Ursahooks **alle drei Action-Variants** feuern —
inkl. `recipe:`, was einen ThinkProcess spawnt. Die alte
"Ursahooks-dürfen-nicht-spawnen"-Regel ist mit der Pipeline-Vereinheitlichung
entfallen; sandbox-seitig regelt der `TRIGGER_SCOPED`-Modus, was Scripts
innerhalb eines Ursahook-Triggers dürfen (siehe [trigger-actions §8](trigger-actions.md)).

---

## 2. Storage-Layout & Cascade

```
<project>/_vance/hooks/<event>/<name>.yaml      → Project-Ursahook
_vance/hooks/<event>/<name>.yaml                → Tenant-Ursahook (gilt für alle Projekte des Tenants)
```

**Lookup** für ein gefeuertes Event in einem konkreten Projekt:

```
load(tenantId, projectId, event) → List<UrsaHookDef> :=
  documentService.listByPrefixCascade(tenantId, projectId, "_vance/hooks/" + event + "/")
    1. Project-Layer   → source = PROJECT
    2. _tenant-Layer    → source = TENANT
```

**Merge per Ursahook-Name:** Project-Ursahook ersetzt Tenant-Ursahook gleichen Namens vollständig (kein Feld-Merge). Tenant-Ursahooks ohne gleichnamigen Project-Override sind in allen Projekten des Tenants aktiv. Die Reihenfolge der Ausführung pro Event ist **nicht spezifiziert** — Ursahooks sind unabhängig und dürfen sich nicht aufeinander verlassen.

**Resource-Layer-Defaults gibt es nicht.** Bundled-Ursahooks ergeben keinen Sinn — kein Vancetope-Default soll an externe Systeme schreiben. Wer Standard-Ursahooks für ein Projekt-Bootstrap will, liefert sie über ein Kit aus (siehe [kits](kits.md) — Ursahook-Files sind Documents und werden vom Kit-Apply mitgezogen).

---

## 3. Event-Katalog (v1)

Der Katalog ist als Enum `UrsaHookEventName` in `vance-api` zentralisiert; der Pfad-Schlüssel ist die Wire-Form (z.B. `process.completed`). Neue Events kommen nur per Spec-Erweiterung dazu. Pro Event ist das Payload-Schema des `event`-Objects festgelegt.

| Event | Status | Wann es feuert | Payload-Highlights |
|---|---|---|---|
| `process.completed` | **active** | `ThinkProcessStatusChangedEvent` mit `closeReason = DONE` | `event.process.{id, name, title, sessionId, engine, recipe, closeReason, status, parentProcessId}` |
| `process.failed` | **active** | Status-Change mit `closeReason ∈ {STALE, STOPPED, AUTO_CLOSE, ARCHIVED, USER_DELETE, ABANDONED}` | wie oben |
| `inbox.item.created` | **active** | `MaximegalonCreatedEvent` (jedes `MaximegalonService.create(...)`) | `event.item.{id, type, title, body, criticality, tags, requiresAction, recipientUserId, originatorUserId, processId?, sessionId?}` |
| `session.suspended` | **reserved** — Dokumente werden akzeptiert, Ursahook feuert nicht. Kein Spring-Event in `SessionService.suspend(...)` (v2). | — | `event.session.{id, name, projectId, reason}` (geplant) |
| `session.resumed` | **reserved** — wie oben für `SessionService.resume(...)`. | — | `event.session.{id, name, projectId}` (geplant) |
| `insight.saved` | **reserved** — Knowledge-Graph-Service-Layer existiert noch nicht. | — | `event.insight.{name, title, body, scope, tags, sourceProcessId}` (geplant) |
| `relation.created` | **reserved** — wie oben für Relations. | — | `event.relation.{from, to, type, label, weight}` (geplant) |

**Reserved-Events** sind im Enum eingetragen und durch alle Cascade-/Validierungspfade tragfähig — ein Ursahook-Dokument unter `_vance/hooks/session.suspended/...` lädt sauber. Sobald der jeweilige Domain-Service einen `UrsaHookFireableEvent` publisht, feuert der Ursahook ohne Code-Änderung an der Ursahook-Schicht.

**Was kein Event ist (v1):** Tool-Calls (`tool.before`/`tool.after`), LLM-Calls, Engine-Lifecycle-Schritte, User-Login, Document-Save. Begründung: Outbound für diese Punkte ist heute noch nicht klar gefordert, und `tool.before` wäre ein **Inbound-Ursahook** (entscheidet, ob ein Aufruf passiert) — das ist explizit v2-Thema (siehe §11).

> **Kein `document.*`-Change-Hook — bewusste, dauerhafte Entscheidung (2026-06-29).**
> Ein Hook, der auf Document-Writes (`document.created` / `document.updated`)
> feuert, wird **nicht** eingeführt. Er würde **Flip-Flop-Kaskaden** ermöglichen:
> ein Write triggert einen Hook → dessen Action (Script/Recipe) schreibt ein
> anderes Document → das triggert wieder einen Hook → … (ggf. mit LLM dazwischen,
> sodass der Output nie byte-identisch konvergiert und auch ein
> Content-Hash-Short-Circuit nicht greift). Ein geeigneter Gegenmechanismus
> (ein durch die Kette getragener „Stack-Trace" / Cascade-Guard, der die Tiefe
> und Flip-Flops erkennt und abbricht) lässt sich **nicht praktikabel** umsetzen:
> Der Kontext müsste fail-closed durch **jeden** Träger reisen — Recipe-Spawn,
> Script (JS in-JVM **und** Python-Subprocess), Workflow-Run, Inbox-Item und das
> Document-Event selbst (inkl. cross-pod). Jeder nicht abgedeckte Träger ist ein
> Loch, durch das eine ungebremste Kaskade entweicht; ein Netz mit Löchern ist
> keins. Analyse und verworfene Optionen: [`planning/rejected/ursa-cascade-guard.md`](../../planning/rejected/ursa-cascade-guard.md).
> Wer dynamische, abgeleitete Document-Updates braucht, baut sie **explizit
> terminierend** in eine Engine/ein Script (deterministischer DAG, der selbst
> entscheidet wann Schluss ist) — nicht über eine selbst-triggernde Hook-Kette.
> Das konkrete Muster dafür ist das Application-Refresh-Modell: getriggerte,
> endliche Umformung per Click (`app_rebuild`) oder einmaligem Save-Trigger —
> siehe `doc-kind-application` §1 „Aktualisierung ist
> getriggert, nicht kaskadierend".

**Sync vs. Async:** Alle v1-Events feuern **asynchron** über `ApplicationEventPublisher` → `@EventListener @Async`-Listener des Dispatchers. Es gibt in v1 keinen synchronen Event-Pfad; Domain-Operationen blockieren nie auf Ursahook-Ende.

---

## 4. Ursahook-Definition

Eine YAML-Datei pro Ursahook. Das Action-Schema ist identisch zu Scheduler
und Event — siehe [`specification/public/trigger-actions.md`](trigger-actions.md)
für die vollständige Variante-Beschreibung. Genau eine der drei
Action-Variants ist auf Top-Level gesetzt: `recipe:`, `script:` oder
`workflow:`.

| Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `recipe` / `script` / `workflow` | — | **genau eines** | Die `TriggerAction`-Variante (Disjunktion erzwungen) |
| `params` | `Map<String,Object>` | nein | An den Executor durchgereicht. Der Dispatcher merged das Event-Payload zusätzlich unter `params.event` |
| `initialMessage` | `String` | nur `recipe:` | Erste USER-Message für den gespawnten ThinkProcess |
| `runAs` | `String` | nein | User-Identität. Default: `createdByUserId` des Ursahook-Documents |
| `enabled` | `boolean` | default `true` | Pausieren ohne Löschen |
| `description` | `String` | empfohlen | Eine Zeile — UI, `hook_list` |
| `timeout` | `Duration` | default `5s` | Pro-Ursahook-Wallclock-Ceiling (max. 30s). Pro Action gilt zusätzlich das action-spezifische Timeout (z.B. `script.timeoutSeconds`) |
| `rateLimit` | `{ perMinute: N }` | default `vance.hooks.rate-limit-per-minute` (`60`) | Token-Bucket pro Ursahook, gleiche Form wie bei [Events](events.md); `0` = aus. Überlauf → Lauf übersprungen (§7.1) |
| `maxConcurrent` | `int` | default `vance.hooks.max-concurrent` (`4`) | Läufe dieses Ursahooks gleichzeitig in Arbeit (laufend oder eingereiht); `0` = aus. Überlauf → Lauf übersprungen (§7.1) |
| `tags` | `List<String>` | nein | Frei für Discovery |

### 4.1 Beispiel — Recipe-Ursahook

Spawnt einen Process via Recipe, wenn ein Process abschließt:

```yaml
# _vance/hooks/process.completed/triage-notes.yaml

enabled: true
description: Triage notes für abgeschlossene Analyze-Runs
recipe: notes-triage
params:
  parentProcessId: "${event.process.id}"
initialMessage: "Bitte triage die Notes des Parent-Process."
```

### 4.2 Beispiel — Script-Ursahook

Führt ein Document-Script aus, wenn ein Inbox-Item erzeugt wird. Das
Script läuft im `TRIGGER_SCOPED`-Sandbox-Modus (Read-Tools erlaubt,
Spawn-Tools blockiert) — Details in
[trigger-actions §8](trigger-actions.md):

```yaml
# _vance/hooks/inbox.item.created/classify-sales-relevance.yaml

description: Klassifiziert Inbox-Items via LightLlm und taggt sie
script:
  source: document
  path: scripts/triage-inbox.js
  timeoutSeconds: 15
```

```javascript
// scripts/triage-inbox.js
const e = vance.params.event;       // Lifecycle-Event-Payload
const verdict = vance.lightllm.call({
  recipe: "inbox-triage",
  vars: { title: e.item.title, body: e.item.body }
});
if (verdict.relevance === "high") {
  vance.tools.invoke("inbox_tag", { itemId: e.item.id, tag: "sales-hot" });
}
```

### 4.3 Beispiel — Workflow-Ursahook

Startet einen Magrathea-Workflow, wenn ein Process abschließt:

```yaml
# _vance/hooks/process.completed/post-process.yaml

description: Trigger der Nachbearbeitungs-Pipeline
workflow: post-process-pipeline
params:
  sourceProcessId: "${event.process.id}"
```

### 4.4 Event-Payload-Binding

Der `UrsaHookDispatcher` merged das Lifecycle-Event-Payload unter dem Key
`event` in `params`. So sehen die drei Action-Variants es:

| Action | Wo das Payload auftaucht |
|---|---|
| `recipe:` | Recipe-`params.event` — verfügbar im gerenderten Prompt, in Engine-Param-Pebble-Templates |
| `script:` | `vance.params.event` im Script |
| `workflow:` | Magrathea-Workflow-Initial-State (`state.event`) |

Mehr zur Action-Sandbox und der `VanceScriptApi`-Surface in
[script-engine](script-engine.md) und
[trigger-actions §8](trigger-actions.md).

---

## 5. Trigger-Pfad

```
1. Domain-Service / Lifecycle-Listener publisht UrsaHookFireableEvent
   (Spring ApplicationEvent — siehe UrsaHookProcessLifecycleListener,
   UrsaHookInboxLifecycleListener).

2. UrsaHookDispatcher.onHookFireable(event) — @EventListener @Async.
   Pro Event-Tick eine eigene Korrelations-ID je Ursahook.

3. dispatch(event):
   a. defs = hookRegistry.hooksFor(tenantId, projectId, event)
   b. für jedes enabled-Doc parallel (Bounded Pool, default 4):
        - Event-Log: TRIGGERED mit source="hook:<event>:<name>",
          payload={actionType: recipe|script|workflow, description}
        - action = def.action() mit eingefügtem params.event = event.payload()
        - ctx = TriggerContext(tenant, project, runAs/createdBy,
                               correlationId, sourceTag="hook:<event>:<name>")
        - result = actionExecutorRegistry.execute(action, ctx, TriggerKind.HOOK)
        - Event-Log: COMPLETED (für SCHEDULED|SUCCESS) | FAILED + durationMs
          + spawnedId? + output?
```

**Keine Retries** auf Ursahook-Ebene. Wer Retries braucht, baut sie ins
Script (mit eigenem Budget innerhalb des `timeout`) oder konfiguriert
sie im Workflow-Action (Magrathea-`catch:`).

**Keine Cross-Ursahook-Reihenfolge.** Ursahooks dürfen nicht voneinander
abhängen. Pro Event laufen alle matching-Ursahooks parallel.

**Spawn-Aktionen sind erlaubt.** Anders als in der Pre-Unification-Spec
darf ein `recipe:`-Ursahook einen ThinkProcess spawnen. Sandbox-Constraints
für `script:`-Ursahooks (welche Tools dürfen aufgerufen werden) liegen
einheitlich im `TRIGGER_SCOPED`-Modus aus
[trigger-actions §8](trigger-actions.md).
- **Kein WebSocket-Versand.** Ursahooks sind nicht Teil des Client-Protokolls.
- **Kein Pebble-Templating im JS-Ursahook.** Nur LLM-Ursahooks rendern Templates (für den Prompt) — JS hat die volle Sprache, das reicht.

---

## 7. Sandbox & Resource-Limits

Ursahooks teilen sich die Action-Sandbox aus
[trigger-actions §8](trigger-actions.md). Für `script:`-Ursahooks gilt der
`TRIGGER_SCOPED`-Scope: voller `VanceScriptApi` mit Read-Tools und
sicheren Write-Tools, **alle `@SpawnTool`-Markierten Tools werden vom
`ScriptToolsApi`-Filter blockiert** (`process_spawn`,
`scheduler_*`, `event_*`, `hook_*`). Spawn passiert in Ursahooks daher nur
explizit via `recipe:`- oder `workflow:`-Action, nicht aus
Script-Action heraus.

- GraalJS, `HostAccess` mit Allow-List (`@HostAccess.Export` auf
  `VanceScriptApi`).
- `IOAccess.NONE`, `allowNativeAccess=false`, `allowCreateThread=false`,
  `allowHostClassLoading=false`.
- `ResourceLimits.statementLimit` aus Setting `vance.hooks.statementLimit`
  (default 200 000 — kleiner als der reguläre Script-Limit, weil
  Ursahooks tight bleiben sollen).
- Wall-Clock-Timeout aus dem Ursahook-Doc (`timeout`) plus optional
  `script.timeoutSeconds`. Hart via `ctx.close(true)`.
- Frischer Context pro Run, kein Cross-Run-Leak.

LLM-Aufrufe innerhalb eines Ursahook-Scripts laufen über
`vance.lightllm.call(...)` (siehe [light-llm-service](light-llm-service.md))
oder werden vom gespawnten Process / Workflow erledigt. Es gibt keinen
hook-eigenen LLM-Runner mehr.

### 7.1 Rate und Parallelität pro Ursahook

Ein Ursahook feuert aus dem Brain heraus: kein Aufrufer taktet ihn, ein häufiges Lifecycle-Event lässt ihn häufig laufen. Jeder Ursahook trägt darum zwei Grenzen neben dem Timeout (§4):

- **Rate** — ein Token-Bucket pro Ursahook (`rateLimit.perMinute`): bis zu `perMinute` Läufe auf einmal, danach füllt er sich mit dieser Rate. Dieselbe Klasse (`UrsaRateLimiter`) wie beim Event-Endpoint.
- **Parallelität** — höchstens `maxConcurrent` Läufe desselben Ursahooks gleichzeitig in Arbeit, **eingereihte mitgezählt** (der Runner-Pool hat eine unbegrenzte Warteschlange; ohne diese Grenze wüchse sie mit einem langsamen Ursahook ohne Ende).

Beides gilt pro `(Tenant, Projekt, Ursahook)`, liegt im Speicher und ist pro Pod — ein Projekt feuert auf dem Pod, der es hält, dort ist es exakt. Nach einem Neustart oder Handover starten die Buckets voll (ein Burst, sonst nichts). Der Check passiert **vor** allem anderen — keine Session, kein Param-Merge —, ein abgewiesener Lauf kostet also kaum etwas.

**Überlauf = überspringen, nie einreihen.** Ein Queue verschöbe die Last nur und wüchse hinter einem Ursahook, der sich selbst füttert, endlos. Der übersprungene Lauf ist **verloren** (kein Retry, keine Dead-Letter-Queue, §12). Sichtbar bleibt er trotzdem: pro Ursahook und Stunde erscheint **eine** Zeile im [Aktivitäts-Feed](megadodo-system.md) (`outcome=skipped`, Severity WARN) mit dem Grund und der Zahl der Läufe, für die sie steht — der erste Skip meldet sofort, weitere werden gezählt und vom nächsten Eintrag getragen.

Beides ist die eine Hälfte der Last-Rechnung: **Maximallast = Zahl aktiver Ursahooks × Grenze pro Ursahook.** Die Zahl der Ursahooks pro Projekt begrenzt `ursa.quota.hook.maxActive` im `_tenant` (Setting-Form `ursa-quota`; leer oder `0` = unbegrenzt): ein Ursahook über der Grenze behält `enabled: true`, **läuft aber nicht** — die ältesten bleiben aktiv, das Dokument wird nie verändert, der Skip erscheint als gedrosselte Feed-Zeile. Gezählt werden nur Projekt-Ursahooks, keine aus `_tenant`; die Grenze gilt über alle Ereignisse zusammen. Einzelheiten: [trigger-actions §10](trigger-actions.md). Was ein Lauf kostet (ein `recipe:` spawnt einen Prozess), regeln die LLM-Kostenbudgets, nicht diese Grenzen.

---

## 8. Event-Log-Integration

Ursahook-Runs nutzen das generische Event-Log aus [scheduler §7](scheduler.md):

```
EventLogDocument {
  source        = "hook:<event>:<hookName>"   // z.B. "hook:process.completed:notify-slack"
  type          ∈ { TRIGGERED, COMPLETED, FAILED }
  correlationId = pro Ursahook-Run eindeutig ("hook_<uuid>")
  payload       = type-spezifisch:
                    TRIGGERED → { actionType: "recipe"|"script"|"workflow",
                                  description?: <hook-description> }
                    COMPLETED → { durationMs, spawnedId?, output? }
                    FAILED    → { durationMs, outcome, error? }
}
```

`spawnedId` ist gesetzt, wenn die Action einen Process oder
Workflow-Run angestoßen hat (Recipe- / Workflow-Variante). `output`
trägt die strukturierte Antwort eines `script:`-Ursahooks bzw. den
Soft-Result einer Recipe-Action (z.B. `already_exists`). Detail-Schema
siehe [trigger-actions §5](trigger-actions.md).

`correlationId` verknüpft `TRIGGERED` und den terminalen `COMPLETED`/`FAILED` eines Runs — der UI-Run-Detail kann beide Zeilen kombinieren. Ein explizites `triggerCorrelationId`-Feld auf das auslösende Process-/Inbox-Event ist in v1 nicht im Payload (Querverweis lässt sich aus dem Mongo-Index `(tenantId, source, timestamp)` herstellen).

**Retention/TTL** — Setting-Key `hooks.eventLog.retentionDays` ist als Konvention reserviert (Default-Vorschlag 30 Tage), aber kein dedizierter Cleanup-Job für Ursahook-Rows läuft in v1. Wenn das Volumen wächst, kommt eine geplante TTL-Implementierung (analog zum Scheduler-Cleanup, sobald dort einer steht).

---

## 9. Bootstrap & Refresh

### Projekt-Bootstrap

Beim Aktivieren eines Projekts auf einem Brain-Pod:

1. `UrsaHookProjectLifecycleListener` hört auf `ProjectEnginesStartRequested` und ruft `UrsaHookService.bootstrapProject(tenantId, projectId)`.
2. Der Loader iteriert über `UrsaHookEventName`-Werte und ruft pro Event `documentService.listByPrefixCascade(tenantId, projectId, "_vance/hooks/<event>")` — `listByPrefixCascade` liefert genau eine Ebene unter dem Prefix, deshalb die Schleife.
3. Pro Doc: YAML parsen via `UrsaHookYamlParser` → delegiert die Action-Validation an `TriggerActionParser` (Recipe-/Script-/Workflow-Disjunktion + Sub-Feld-Validation), prüft die Ursahook-Meta-Felder (`enabled`, `description`, `timeout` ≤ 30 s, `tags`) und wirft `UrsaHookParseException` mit klarem Migrations-Hint, falls noch die alte `type: js|llm`-Form vorliegt.
4. Erfolgreiche Defs landen im `UrsaHookRegistry` (In-Memory, projektweise atomar via `replace(...)` neu gesetzt).
5. Parse-Fehler werden **geloggt** und der Bootstrap geht weiter. `UrsaHookService.reportParseErrors(...)` als Helper für Inbox-Item-Dispatch existiert, ist aber heute nicht automatisch verdrahtet — Bootstrap-Fehler erscheinen nur im Brain-Log, nicht in der User-Inbox. Verdrahtung folgt zusammen mit der WebUI (§10).

### Refresh

Drei Pfade:

- **Tool `hook_refresh`** — vom Agent aufrufbar (analog `scheduler_refresh`).
- **WebUI-Button** im Ursahook-Editor.
- **Automatisch nach `hook_set`/`hook_delete`** — Delta-Refresh nur für den betroffenen `<event>/<name>`.

Hot-Reload ist Delta-basiert, nicht Full-Re-Bootstrap.

---

## 9a. Ereignis für ein nicht residentes Projekt

Die Hook-Registry liegt im Speicher des Pods, der das Projekt hält (§9). Ein Ereignis, das auf einem **anderen** Pod entsteht — ein Admin-Stop, ein Sweeper, ein Inbox-Eintrag über REST —, wurde früher still verworfen, obwohl das Projekt und seine Hooks woanders liefen. Seither entscheidet der `UrsaHookRouter`, wo ein Ereignis läuft:

1. **Hooks in der Registry dieses Pods** → hier feuern (wie bisher).
2. **Projekt hier aktiv, aber ohne Hook für das Ereignis** → nichts zu tun. Der `_tenant` wird nie geroutet.
3. **Sonst** (Projekt nicht auf diesem Pod): auf einem eigenen, begrenzten Pool (2–8 Threads, Queue 500, bei Überlauf wird verworfen und geloggt) prüft der Router anhand der Hook-Dokumente — ohne Registry —, ob ein *aktiviertes* Hook für das Ereignis existiert. Wenn nein, endet es dort ohne Platzierung. Wenn ja, löst `ProjectLocator.locate(…, autoStart=true)` den Owner auf und bringt das Projekt, falls niemand es hält. Ist der Owner dieser Pod, feuert das Ereignis hier; sonst geht es an `POST /internal/hooks/fire` des Owners.

Der interne Endpunkt (`UrsaHookInternalController`, vom `InternalAccessFilter` mit dem Pod-Secret geschützt) **dispatcht nur lokal** und routet nie weiter — der zweite und letzte Hop, ein wandernder Lease kann ein Ereignis also nicht zwischen Pods hin- und herschicken. Hält der Pod das Projekt nicht (mehr), antwortet er `409`; der Absender loggt und verwirft. Das Ereignis wandert als Wire-Name (`process.completed`), ein Pod anderer Version scheitert mit lesbarer Meldung.

`IDLE` und `SUSPENDED` werden von einem Maschinen-Trigger nicht geweckt (`ProjectLocator`): das Ereignis wird mit einer Log-Zeile verworfen. Es gibt keine Wiederholung und keine Zustellgarantie — dasselbe wie bei jedem anderen Hook-Ereignis (§11).

Das ist die Voraussetzung dafür, dass ein Projekt mit Hooks nicht mehr dauerhaft auf einem Pod stehen muss (`cluster-project-management.md` §2.2).

## 10. Agent-Tools & REST

Fünf Tools im `hook`-Toolset, in v1 implementiert:

| Tool | Labels | Wirkung |
|---|---|---|
| `hook_list` | `read-only, hook` | Alle Ursahooks des Projekts (Event, Name, `actionType`, enabled, Source, letzter Lauf aus Event-Log). |
| `hook_get(event, name)` | `read-only, hook` | Vollständiges YAML eines Ursahooks plus die geshapte Metadata (`UrsaHookDto` mit der Action-Variant). |
| `hook_set(event, name, yaml)` | `write, hook` | Upsert: validiert YAML via `UrsaHookYamlParser` (Action-Disjunktion + Event-Existenz + timeout-Ceiling), legt den Ursahook an oder ersetzt das Body komplett (vorheriger Stand wird vom Document-Layer auto-archiviert), triggert Delta-Refresh. Antwort trägt `created: true|false`. |
| `hook_delete(event, name)` | `write, hook` | Trasht das Document, entfernt den Eintrag aus `UrsaHookRegistry`. |
| `hook_refresh` | `admin, hook` | Vollständiger Reload aller Ursahooks des Projekts; im Standard-Toolset nicht enthalten. |

REST-Endpunkte (alle in `vance-brain`, Tenant-Authority via `RequestAuthority.enforce`):

```
GET    /brain/{tenant}/project/{project}/hooks                              # alle Ursahooks, sortiert
GET    /brain/{tenant}/project/{project}/hooks/{event}                      # Ursahooks zu einem Event
GET    /brain/{tenant}/project/{project}/hooks/{event}/{name}               # Detail (UrsaHookDto)
PUT    /brain/{tenant}/project/{project}/hooks/{event}/{name}               # create/update (idempotent)
DELETE /brain/{tenant}/project/{project}/hooks/{event}/{name}
POST   /brain/{tenant}/project/{project}/hooks/refresh
GET    /brain/{tenant}/project/{project}/hooks/{event}/{name}/events        # Event-Log, paginiert via `limit`
```

**WebUI-Editor — geplant, in v1 nicht gebaut.** Tooling-Plan (`packages/vance-face/hooks.html`, MPA-Pattern):
- Liste pro Event mit aktiviert/deaktiviert-Toggle
- CodeMirror 6 für das YAML-Body
- Action-Type-Dropdown (Recipe / Script / Workflow), analog Scheduler-Editor
- Lauf-Historie pro Ursahook (rechtes Panel) aus dem Event-Log
- Kein Live-Update (analog Scheduler — REST-Snapshots reichen)

Die REST-Surface ist bereit; ein UI-Konsument kann auf ihr aufsetzen, sobald die Web-Roadmap das adressiert.

---

## 11. Was v1 NICHT macht

- **Keine Inbound-Ursahooks.** Insbesondere kein `tool.before`/`llm.before` (Policy-Gate). Begründung: ein Gate, das den Tool-Loop synchron blockiert, ist ein Latenz- und Korrektheits-Risiko (Ursahook-Crash blockiert Process). Wenn Policy-Gates kommen, brauchen sie eigene Spec inkl. Default-Allow-Verhalten bei Ursahook-Crash, Audit-Trail und separate Timeout-Klasse.
- **Keine Ursahook-Ketten.** Ursahook A löst nicht Ursahook B aus — `event`-Feuern in einem Ursahook ist nicht in der Surface. Mit `recipe:`-/`workflow:`-Actions, die intern andere Lifecycle-Events triggern können (z.B. `process.completed` durch den gespawnten Worker), entsteht zwar de-facto eine Kette — der Ursahook-Mechanismus selbst kennt aber keine Cross-Ursahook-Reihenfolge oder -Abhängigkeit.
- **Keine Field-Level-Merges** zwischen Tenant- und Project-Ursahooks gleichen Namens (Override ist all-or-nothing).
- **Kein Override der Anzahl-Quota pro Ursahook.** Die Zahl aktiver Ursahooks pro Projekt ist ein Mandanten-Setting, kein Ursahook-Doc-Feld. (`rateLimit` und `maxConcurrent` sind dagegen bewusst Doc-Felder, §4.)
- **Keine Ursahook-Versionierung.** Document-Layer trägt Audit/History; ein Ursahook hat keine eigene `version`-Semantik.
- **Keine Sub-Selektion auf Event-Payload.** Wer "nur wenn `process.recipe == 'analyze'`" will, baut das in den Script-Body bzw. nutzt einen pre-Step im Workflow — kein deklaratives `when:`-Feld in v1, weil das eine zweite Sprache wäre.
- **Kein Resource-Layer-Default.** Bundled-Ursahooks existieren nicht.
- **Kein Streaming-Output** aus dem Ursahook. Rückgabewert eines Ursahooks ist nicht relevant für die auslösende Domain-Operation — das auslösende Service wartet nicht auf den Ursahook.
- **Kein Auto-Disable nach Fehler-Quorum.** FAILED-Runs landen im Event-Log, der Ursahook bleibt aktiv. Operatoren können einen lärmenden Ursahook über `hook_set` (oder das Document direkt) auf `enabled: false` setzen. Soft-Disable mit Schwelle (z.B. 5 FAILEDs/10 min) ist ein v2-Thema (siehe §12).
- **Kein Pro-Event/Pro-Projekt-Summenbudget.** Begrenzt wird pro Ursahook (§7.1: Rate + Parallelität) und über die Anzahl aktiver Ursahooks, nicht über eine Summe pro Event oder Projekt — die Rechnung Anzahl × Grenze geht ohne Summenzähler auf.
- ~~Kein TTL-Cleanup für Ursahook-Event-Log-Rows.~~ **Erledigt (2026-08):** die `event_log`-Collection ist weg; die Lauf-Historie liegt im [Aktivitäts-Feed](megadodo-system.md), dessen Retention über `expiresAt` + Mongo-TTL läuft (`megadodo.retentionDays`, Default 90 Tage).
- **Kein Inbox-Item bei Bootstrap-Parse-Fehlern.** Helper-Methode existiert (`UrsaHookService.reportParseErrors(...)`), wird aber heute nicht vom Bootstrap-Pfad gerufen — Fehler stehen nur im Brain-Log.
- **Kein WebUI-Editor.** REST-Surface ist da, der Editor-Entry (`hooks.html`) folgt mit der Web-Roadmap (§10).
- **Keine Session-/Knowledge-Trigger.** `session.suspended/resumed` und `insight.saved/relation.created` sind als Event-Namen im Katalog reserviert, feuern in v1 aber nicht — die jeweiligen Domain-Services publishen heute keinen `UrsaHookFireableEvent` (§3).

---

## 12. Offene Punkte

1. **Sync-Ursahooks.** Brauchen wir je einen Event-Typ, der **synchron** zur auslösenden Operation läuft (z.B. Ursahook MUSS vor `insight.saved`-Commit gelaufen sein)? Aktueller Spec-Stand: nein. Falls ja, wäre das ein neuer Event-Suffix `*.before` mit eigener Timeout-/Default-Allow-Semantik.
2. **Ursahook-Subscription-Filter.** Statt `<event>` als Pfadkomponente langfristig vielleicht `events: [a, b]` im Doc plus `when:`-Expression. v1 bleibt bei einem Ursahook pro Event-Pfad, einfacher zu reasonen.
3. **Dead-Letter-Queue.** Heute geht ein FAILED-Ursahook ins Event-Log, kein Retry. Falls Use-Cases auftauchen ("Slack war 2min weg, schick mich nochmal"), separate DLQ-Spec.
4. **Per-Ursahook-Identity.** Aktuell läuft jeder Ursahook unter dem `createdBy` seines Dokuments (oder `system:hook`, wenn das Feld leer ist). Soll ein Ursahook unter einer expliziten User-Identity laufen (analog Scheduler `runAs`)? Relevant, sobald `inbox.create` Recipient-Validation greift.
5. **HTTP-Tool-Security für Ursahook-Scripts.** Ursahooks nutzen das Standard-`web_fetch`-Tool. Die alten Ursahook-spezifischen Settings (`vance.hooks.http.allowPrivateNetworks`, `vance.brain.publicHosts`-Block) sind im Standard-Tool nicht ausgewertet. Backlog: Allowlist + Private-Network-Block in `web_fetch` nachziehen, sobald ein Ursahook das selfhosted-VPN-Szenario braucht.
6. **Auto-Disable nach Fehler-Quorum.** Lärmende Ursahooks sollen nach z.B. 5 FAILEDs in 10 min automatisch auf `enabled: false` gehen und ein Inbox-Item an `createdBy` schicken (siehe §11). Zähler-Storage und Reset-Strategie noch offen.
7. **Bundled-Konventions-Ursahooks.** Spec sagt heute "keine Bundled-Ursahooks". Falls wir doch eine kleine Standard-Library ausliefern wollen (z.B. "Slack-Webhook ab Setting X"), muss der Resource-Layer dafür geöffnet werden.
8. **Project-Owner-Auflösung.** `inbox.create({recipient: "owner"})` ist heute Alias auf `createdBy`. Sobald `ProjectDocument` ein Owner-Feld hat, soll `"owner"` darauf umschalten — entscheidbar mit dem Multi-User-Spec-Update.

---

*Siehe auch: [scheduler](scheduler.md) | [script-engine](script-engine.md) | [recipes](recipes.md) | [user-interaction](user-interaction.md) | [knowledge-graph](knowledge-graph.md) | [llm-resource-management](llm-resource-management.md) | [settings-system](settings-system.md) | [kits](kits.md) | [integrationen-externe-systeme](integrationen-externe-systeme.md)*
