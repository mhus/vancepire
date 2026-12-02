# Vancetope — Scheduler

> Ein **Scheduler** ist eine zeitgesteuerte Trigger-Definition, die einen Think-Process via Recipe spawnt. Scheduler liegen als YAML-Dokumente unter `_vance/scheduler/<name>.yaml` im Document-Layer, werden beim Projekt-Bootstrap geladen und über einen `scheduler_refresh`-Trigger erneut eingelesen. Jeder Lauf läuft in einer dedizierten System-Session des Schedulers, mit konfigurierter `runAs`-Identität.
>
> Der einzige Trigger-Pfad ist `processCreate(recipe, params, initialMessage)`. Determinismus vs. LLM-Steuerung entscheidet das Recipe — Scheduler kennt diesen Unterschied nicht.
>
> Lifecycle-Ereignisse landen im **Aktivitäts-Feed** ([Megadodo](megadodo-system.md)) und als lesbares Protokoll pro Lauf unter `_vance/logs/scheduler/`. Es gibt kein separates `SchedulerStateDocument`.
>
> Siehe auch: [recipes](recipes.md) | [execution-modes-trigger](execution-modes-trigger.md) | [session-lifecycle](session-lifecycle.md) | [user-interaction](user-interaction.md) | [architecture-scopes-clients](architecture-scopes-clients.md)

---

## 1. Begriffe

| Begriff | Was es ist |
|---|---|
| **Scheduler-Doc** | YAML-Document unter `_vance/scheduler/<name>.yaml` im Projekt. Dateiname (ohne `.yaml`) ist der Scheduler-Name. |
| **Scheduler-Run** | Ein einzelnes Feuern: erzeugt (oder reused) die System-Session und spawnt einen Process via Recipe. |
| **System-Session** | Pro Scheduler eine dedizierte Session, Flag `system=true`. Sammelt die Lauf-Historie und ist Owner aller von diesem Scheduler erzeugten Processes. |
| **Aktivitäts-Feed** | [Megadodo](megadodo-system.md) — eine `START`- und eine `END`-Zeile pro Lauf, geklammert über `traceId`. Quelle für „wann lief das letzte Mal" und für die Lauf-Historie in der UI. |
| **Run-Log** | Das lesbare Protokoll eines einzelnen Laufs unter `_vance/logs/scheduler/<name>/…` (§9). Der Feed verlinkt es. |
| **Source** | Auslöser-Identifier `ursascheduler:<name>`, wie er auf `ThinkProcessDocument.triggerOrigin.source` steht. |

**Engine ↔ Recipe ↔ Scheduler:** Engines sind Code. Recipes sind benannte Process-Konfigurationen. Scheduler ist nur ein zeitlicher Auslöser für ein Recipe. Ein Scheduler liefert keine eigene Logik — er reicht nur Parameter weiter.

---

## 2. Scheduler-YAML-Schema

```yaml
# _vance/scheduler/morning-briefing.yaml

description: "Spawnt jeden Morgen einen Briefing-Process mit dem analyze-Recipe."

# --- Zeitplan ---
# Genau eines von beiden muss gesetzt sein:
cron: "0 0 8 * * MON-FRI"          # wiederkehrend, Quartz-Cron (mit Sekunden-Feld)
# at: "2026-05-14T08:00:00"        # ODER: einmaliger Lauf zu konkretem Zeitpunkt (§13)
timezone: "Europe/Berlin"          # IANA-TZ-ID, optional. Fehlt sie, füllt scheduler_set beim Anlegen die Display-Timezone des Users ein (§10c)
enabled: true                      # default true — false hält den Scheduler an, ohne ihn zu löschen

# --- Trigger-Ziel (genau eines von beiden) ---
recipe: "analyze"                  # Recipe-Name (Cascade-Lookup wie überall) — spawnt einen ThinkProcess
# workflow: "daily-audit"          # ODER: Workflow-Name — spawnt einen Magrathea-Workflow-Run (siehe [workflows](workflows.md))
params:                            # optional — bei recipe-Trigger: mit Recipe-Defaults gemerged.
  model: "default:fast"            # Bei workflow-Trigger: direkt an workflow.parameters durchgereicht.
  validation: false
initialMessage: |                  # optional — erste User-Nachricht an den Process.
  Erstelle das Daily-Briefing mit dem Stand von 07:55 Uhr.
                                   # Nur für recipe-Trigger relevant; bei workflow-Trigger ignoriert.

# --- Identität ---
runAs: "wile"                      # User-Name. Default: `createdBy` des Scheduler-Docs.
                                   # Inbox-Items und Notifications gehen an diesen User.

# --- Overlap-Policy ---
overlap: skip                      # skip | queue | cancelPrevious — default skip
                                   # - skip:           neuer Run wird verworfen, wenn vorheriger noch läuft
                                   # - queue:          neuer Run wird angehängt, läuft nach Abschluss
                                   # - cancelPrevious: vorheriger Process wird gestoppt, neuer startet

# --- Frei für Discovery ---
tags: [daily, briefing]
```

| Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `description` | `String` | ja | Eine Zeile — gerendert im Web-Editor und in `scheduler_list` |
| `cron` | `String` | s. u. | Quartz-Cron-Expression (Spring `CronExpression`-Format, **mit** Sekunden-Feld). Mutually exclusive mit `at` |
| `at` | `String` (ISO-8601 datetime) | s. u. | Einmaliger Lauf zu konkretem Zeitpunkt (§13). Mutually exclusive mit `cron` |
| `timezone` | `String` | nein | IANA-TZ. Fehlt sie im YAML, schreibt `scheduler_set` die Display-Timezone des Users (`display.timezone`, Cascade User → Tenant → `UTC`) beim Anlegen hinein (§10c). Nur wenn nirgends eine Zone gesetzt ist, bleibt es beim `UTC`-Fallback der Ausführung. |
| `enabled` | `boolean` | default `true` | Pausieren ohne Löschen |
| `recipe` | `String` | ja | Recipe-Name, aufgelöst über die normale Cascade (Project → `_tenant` → Resource) |
| `params` | `Map<String,Object>` | nein | Override für Recipe-Defaults — selbe Semantik wie `process_spawn` |
| `initialMessage` | `String` | nein | Erste User-Nachricht. Ohne diese läuft der Process gemäß Recipe-Default (Engine-abhängig) |
| `runAs` | `String` | nein | User-Name. Default: `createdBy` des Scheduler-Docs |
| `overlap` | `enum` | default `skip` | `skip` \| `queue` \| `cancelPrevious` |
| `lockMode` | `enum` | default `full` | `full` \| `protected` \| `hidden` — wie weit der LLM auf diesen Scheduler zugreifen darf, siehe §11a |
| `tags` | `List<String>` | nein | Frei für Discovery |

**Pflichtfelder:** `description`, `recipe` und genau eines von `cron` / `at`. Sind beide gesetzt oder fehlen beide, scheitert der Load.

**Es gibt keine eigene Mongo-Collection für Scheduler.** Persistenz, Audit, Soft-Delete kommen vom Document-Layer.
## 2a. Dokument-Kind `vance-scheduler`

Ein Scheduler-Doc trägt den Document-Kind **`vance-scheduler`** — zweites Mitglied der `vance-*`-Kind-Familie nach `vance-workflow` ([workflows](workflows.md) §2.5), die Vance-eigene Konfigurationsdokumente typisiert. Gesetzt wird er wie bei jedem YAML-Dokument über den reservierten `$meta`-Block am Dateianfang; der Scheduler-Parser ignoriert `$meta`:

```yaml
$meta:
  kind: vance-scheduler
description: "…"
cron: "…"
recipe: "…"
```

**Gesetzt wird der Kind vom System, nicht vom Autor.** Beide Schreibpfade stanzen ihn vor dem Persistieren: `UrsaSchedulerToolSupport.upsert` (Tool `scheduler_set`) und der REST-Controller (`PUT …/scheduler/{name}`) rufen `UrsaSchedulerLoader.ensureKindMeta(yaml)` — ein typisierter SnakeYAML-Roundtrip, der ein vorhandenes `$meta` erhält und nur `kind` ergänzt. Legacy-Docs ohne Kind werden beim nächsten Überschreiben nachgezogen; bestehende Docs ohne Kind funktionieren unverändert weiter, nur eben untypisiert.
Der dritte Schreibpfad ist `doc_write` ohne `kind`: er stanzt nichts, sondern fällt auf die Ortserkennung — `UrsaSchedulerKindHandler.detectsPath` beansprucht genau die Pfade, die der Lader liest (`<prefix><name>.yaml`), sodass ein ungetypter Write als `vance-scheduler` landet und die Validierung läuft, statt als `text` untypisiert zu bleiben.

**Kind ≠ Ort.** Ein Dokument mit `kind: vance-scheduler` ist überall im Projekt eine Scheduler-Definition — als Entwurf, Vorlage, archivierte Kopie — und wird überall gleich validiert. **Aktiv** (registriert und feuernd) ist es nur unter `_vance/scheduler/<name>.yaml`. Damit gilt dieselbe Trennung wie bei Workflows: der Typ ist nicht der Pfad.
Nicht umgekehrt: ein *untypisierter* Write wird durchaus vom Ort her typisiert (vorheriger Absatz) — die Unabhängigkeit heißt, dass der Typ dem Dokument folgt, nicht dass der Ort irrelevant wäre.

**Validierung:** `UrsaSchedulerKindHandler` (vance-shared) delegiert an den kanonischen Parser (`UrsaSchedulerLoader.parseValidated`, statisch — auch ohne Scheduler-Betrieb checkbar). Ein Finding dort heißt exakt das, was Bootstrap oder `scheduler_set` ablehnen würde: fehlender/ambivalenter Trigger, ungültiger Cron, fehlendes Trigger-Ziel.

**Web-UI:** der Kind ist der Dispatch-Punkt für die Scheduler-Form-Ansicht (`SchedulerFormView`, registriert in `builtInKinds.ts`): stündlich/täglich/wöchentlich/monatlich/einmalig als Formular, nicht ausdrückbare Cron-Ausdrücke als freie Text-Eingabe. Der View speichert über den normalen Dokument-Pfad (reservierter Prefix → Project-ADMIN). Siehe auch den Document-Template-Eintrag `scheduler` (document-templates), der neue Scheduler-Docs mit `$meta`, Cadence-Form und Recipe-Prompt anlegt.
---

## 3. Cascade — wie Scheduler aufgelöst werden

Anders als Recipes leben Scheduler **nicht** im klassischen `project → _tenant → resource`-Override-Modell. Resource-Default-Scheduler ergeben keinen Sinn — Scheduler sind per Definition projektspezifisch (oder tenantweit administrativ).

Lookup für ein konkretes Projekt liefert die Vereinigung aus:

```
load(tenantId, projectId) → List<ScheduledTrigger> :=
  documentService.listByPrefixCascade(tenantId, projectId, "_vance/scheduler/")
    1. Project:  <project>/_vance/scheduler/*.yaml   → source = PROJECT
    2. _tenant:   _vance/scheduler/*.yaml             → source = TENANT (gilt für alle Projekte des Tenants)
```

**Merge per Name:** Project-Override ersetzt Tenant-Scheduler gleichen Namens vollständig (keine Feld-Merge). Tenant-Scheduler ohne gleichnamigen Project-Override sind in allen Projekten des Tenants aktiv.

> **Ein `_tenant`-Scheduler weckt keine schlafenden Projekte.** Er feuert in jedem Projekt, das **gerade läuft** — und in keinem anderen. Der Grund steht in cluster-project-management.md §2.1: ob ein Projekt auf einem Pod gehalten wird, wird aus seinen **eigenen** Dokumenten abgeleitet, ohne dem Cascade zu folgen. Täte sie das, würde ein einzelnes Dokument in `_tenant` sämtliche Projekte des Mandanten dauerhaft an Pods binden. Wer eine Scheduler-YAML nach `_tenant` schreibt, bekommt deshalb eine WARN-Zeile mit genau diesem Hinweis. Ein Cron, der laufen muss, ob jemand hinschaut oder nicht, gehört in das Projekt, in dem er laufen soll — oder das Projekt wird mit `lifecycleType=PERMANENT` angeheftet.

**Hot-Reload:** Project- und `_tenant`-Scheduler werden nicht bei jedem Lookup neu geparst (das wäre ein Bootstrap pro Tick). Stattdessen:

- **Beim Projekt-Bootstrap:** `UrsaSchedulerService` liest alle Scheduler-Docs des Projekts und registriert sie beim Spring `TaskScheduler`.
- **Refresh-Trigger:** Tool `scheduler_refresh` und WebUI-Button verwerfen die aktuelle Registrierung und lesen neu. Tenant-weite Refresh-Trigger laufen über alle aktiven Projekte des Tenants.
- **Brain-Restart:** deckt der Bootstrap-Pfad ab — aber nur, weil das Projekt danach überhaupt wieder hochgezogen wird. Das ist die Aufgabe von `ownerRequired` (cluster-project-management.md §2.1): die **Existenz** der Scheduler-YAML ist, was das Projekt nach einem Neustart zurück auf einen Pod holt, ohne dass ein Mensch es öffnet. Bis 2026-08-22 stimmte dieser Satz nicht — es gab keinen Pfad, der ein Projekt von selbst zurückholte, und Scheduler hörten nach jedem Restart still auf zu feuern.
- **Verpasste Cron-Termine werden nicht nachgeholt.** Nur One-Shots (`at:`) holen nach (§10a). Ein Cron, dessen Zeitpunkt in einer Downtime lag, ist verpasst und wird nirgends vermerkt.

---

## 4. Trigger-Pfad — was bei einem Tick passiert

**Der Tick läuft nicht auf dem Thread, der tickt.** Der Spring `TaskScheduler` löst nur den Zeitpunkt aus; der Tick-Thread stempelt den Zeitpunkt und reiht den Lauf in den `UrsaFireExecutor` ein, dann ist er wieder frei. Grund: Ein Lauf ist nicht kurz. Single-Shot-Engines (`jeltz`) erledigen ihren gesamten LLM-Aufruf inklusive Wiederholungen schon in `start()`; liefen sie auf dem Scheduler-Thread, hielten ein paar hängende Läufe den ganzen Pool und alle anderen `@Scheduled`-Aufgaben stünden dahinter.

- **Begrenzt auf beiden Achsen:** `vance.scheduler.fire.pool-size` (Default 128) = gleichzeitig laufende Läufe, `vance.scheduler.fire.queue-capacity` (Default 20 000) = wartende Läufe.
- **Voll heißt verwerfen, nicht auf dem Tick-Thread laufen.** Der Lauf wird als `rejected` gezählt (`vance.ursascheduler.fire`, Outcome `rejected`) und mit ERROR geloggt; ein manueller Fire (`fireNow`) schlägt mit `IllegalStateException` fehl. Das ist dasselbe Ergebnis, das das System bei Überlast ohnehin hinnimmt (verpasste Cron-Termine werden nicht nachgeholt, §3), nur sichtbar.
- **Der Slot des Cross-Pod-Claims stammt vom Tick, nicht vom Lauf.** Der Claim ist pro Sekunden-Slot; ein Lauf, der in der Warteschlange stand, muss den Slot seines Ticks beanspruchen, sonst claimen zwei Pods mit unterschiedlicher Wartezeit verschiedene Slots und feuern beide.
- **Metriken** (ohne Tenant-/Projekt-Tags): `vance.ursascheduler.fire.queue`, `vance.ursascheduler.fire.active`, `vance.ursascheduler.fire.rejected`.

Zwei Spawn-Varianten, die anhand des Trigger-Ziel-Felds (`recipe:` oder `workflow:`) verzweigen.

### 4.1 Recipe-Trigger (Default)

```
1. Tick → SchedulerExecutor.fire(tenantId, projectId, name)
2. Overlap-Check (siehe §5)
3. System-Session der Form `_ursascheduler_<name>` resolven (oder neu erzeugen, §6)
4. RecipeResolver.applyDefaulting(recipeName, null, params)
5. processCreate(session=systemSession, recipe=resolved, initialMessage=...)
   Owner-User der gespawnten Process = `runAs`-User
6. Event-Log: scheduler:<name> TRIGGERED + STARTED (§7)
7. Process läuft im Lane des Schedulers (Lane-Key = systemSession-ID)
8. Engine-Lifecycle terminiert (done | stopped | failed)
   → ProcessLifecycleListener emittiert COMPLETED | FAILED ins Event-Log
9. Fehler oder User-Asks landen via Inbox-Service beim `runAs`-User
```

Es gibt **keinen** Sonderpfad „Scheduler ist ein Tool" oder „Scheduler ruft Engine direkt". Der Scheduler ist Client wie jeder andere System-Client (vgl. [execution-modes-trigger §2](execution-modes-trigger.md)) — er bringt keine Tools mit, lebt nur kurz, schließt seine Session nicht (siehe §6).

### 4.2 Workflow-Trigger

```
1. Tick → SchedulerExecutor.fire(tenantId, projectId, name)
2. Overlap-Check (siehe §5)
3. MagratheaWorkflowService.start(tenantId, projectId, workflowName, params, runAs)
   → 8-Hex workflowRunId, frozen YAML im StartRecord
4. Event-Log: scheduler:<name> TRIGGERED + STARTED mit `workflowRunId` im payload (§7)
5. Workflow-Run läuft eigenständig — TaskClaimer/ProjectLane/Listeners übernehmen
6. Bei One-Shot (`at:`): Source-Document wird sofort getrasht (analog Recipe-Path)
```

Workflow-Runs haben **keine** dedizierte Scheduler-System-Session — Workflows leben außerhalb des Session-Konzepts. `agent_task`s innerhalb des Workflows erzeugen sich ihre eigenen `_magrathea_<runId>`-Sessions bei Bedarf. Wenn `vance.services.magrathea=false` ist (Magrathea nicht aktiv), wird der Trigger via Event-Log `FAILED` markiert. Siehe [workflows](workflows.md) §8.4 für die geplanten Workflow-Trigger-Pfade insgesamt.

---

## 5. Overlap-Policy

Pro Scheduler-Doc konfigurierbar; default `skip`.

| Policy | Verhalten beim Tick, wenn der letzte Run noch läuft |
|---|---|
| `skip` | Tick wird verworfen. Event-Log: `SKIPPED` mit `reason: "overlap"`. |
| `queue` | Tick wird in der internen Queue gehalten. Beim `COMPLETED`/`FAILED` des laufenden Runs feuert der nächste Tick aus der Queue. Mehrere Queue-Einträge werden zu **einem** zusammengefasst (max. 1 wartender Run pro Scheduler). |
| `cancelPrevious` | Laufender Process wird via `processStop(reason="scheduler-overlap")` terminiert; danach startet der neue Run. |

„Läuft noch" heißt: es existiert ein Process unter der System-Session des Schedulers mit Status ∈ `{ready, running, paused, blocked, suspended}`.

---

## 6. System-Session pro Scheduler

Jeder Scheduler hat **eine** dedizierte Session mit Namen `_ursascheduler_<scheduler-name>` im Projekt-Scope:

- Erzeugt beim ersten Tick (Lazy), nicht beim Bootstrap.
- `system=true`-Flag am `SessionDocument` → in der UI per Default ausgeblendet, kein Auto-Title, kein User-Touch-Status (vgl. [session-lifecycle §3](session-lifecycle.md)).
- `ownerUserId = runAs`. Wechselt `runAs`, wird die existierende Session **nicht** umgehängt — eine neue Session mit dem aktuellen Suffix wird erzeugt (`_ursascheduler_<name>__<runAs>` ist nicht das Schema; stattdessen: alte Session bleibt für Historie, neue Session bekommt denselben Namen mit Suffix-Counter `_ursascheduler_<name>_v2` — Details in der Implementierung, nicht in der Spec).
- Lifecycle: die Session wird **nicht** zwischen Runs geschlossen. Sie bleibt `IDLE`/`unbound`, sammelt die Lauf-Historie. Erst beim Löschen des Scheduler-Docs (oder via expliziter Admin-Aktion) wird sie archiviert.
- Lane-Serialisierung läuft pro Session — damit ist Overlap-`queue`/`skip` natürlich abgedeckt: zwei parallele Schedule-Processes derselben Session sind durch die Lane bereits sequenziert (vgl. CLAUDE.md „Think-Process / Scope Besonderheiten").

**Warum eine Session pro Scheduler und nicht eine pro Projekt?** Saubere History pro Scheduler, Inbox-Items routen sich natürlich, Lane-Serialisierung ist genau dort wo wir sie wollen (kein Cross-Scheduler-Blocking). Tradeoff: pro Scheduler ein „technisches" Session-Document — die `system=true`-UI-Filterung macht das beherrschbar.

---

## 7. Lauf-Historie (Megadodo)

Statt einer scheduler-spezifischen `lastRun`-Tabelle liegt die Historie im **Aktivitäts-Feed** [Megadodo](megadodo-system.md): pro Lauf eine `START`- und eine `END`-Zeile, geklammert über `traceId = correlationId`, mit `refType: SCHEDULER` und `refId: <name>`.

Der Scheduler stellt daran genau zwei Fragen:

- **Letzter Lauf:** `megadodoService.latestForRef(tenant, project, SCHEDULER, name)` — kein `lastRun`-Cache.
- **Lauf-Historie für die UI:** `listForRef(...)` hinter `GET /scheduler/{name}/events`, das jetzt `MegadodoEventDto`-Zeilen liefert.

Der **nächste** Lauf wird weiterhin live aus der Cron-Expression berechnet (`CronExpression.next(...)`) und nicht persistiert.

> **Historie.** Bis 2026-08 lag das in einer eigenen Collection `event_log` mit einem Lifecycle-Enum (`TRIGGERED → STARTED → COMPLETED|FAILED|SKIPPED`). Von deren zehn Lesern trugen zwei Korrektheit — der One-Shot-Anker (§10a) und die Prozess→Lauf-Zuordnung —, und beide sind dorthin gezogen, wo der Zustand hingehört (Scheduler-Dokument bzw. `ThinkProcessDocument.triggerOrigin`). Die restlichen acht waren Anzeige und werden von Megadodo bedient; die Collection ist per Schema-Migration `2026-08-23_001` gedroppt. Herleitung: `planning/archive/megadodo.md`.


## 8. Bootstrap & Refresh

### Projekt-Bootstrap

Beim Aktivieren eines Projekts auf einem Brain-Pod (siehe [project-lifecycle](project-lifecycle.md)):

1. `UrsaSchedulerService.bootstrapProject(tenantId, projectId)` läuft.
2. `documentService.listByPrefixCascade(tenantId, projectId, "_vance/scheduler/")` liefert alle Scheduler-Docs.
3. Pro Doc: YAML parsen, validieren (Cron-Expression, Recipe-Existenz, `runAs`-User-Existenz), bei Erfolg einen `ScheduledFuture` beim Spring `TaskScheduler` registrieren.
4. Validierungsfehler werden geloggt **und** als Inbox-Item an den `createdBy` des Docs gesendet — keine Bootstrap-Verzögerung durch ein einzelnes kaputtes Doc.

### Projekt-Unload

Beim Pod-Wechsel oder Projekt-Suspend: alle `ScheduledFuture`s des Projekts werden gecancelt. System-Sessions bleiben in Mongo, werden beim nächsten Bootstrap wieder verwendet.

### Refresh

Drei Pfade lösen einen Refresh aus:

- **Tool `scheduler_refresh`** — vom Agent aufrufbar (vgl. §9).
- **WebUI-Button** im Scheduler-Editor („Neu laden").
- **Automatisch nach `scheduler_set`/`scheduler_delete`** — der jeweilige Tool-Handler ruft Refresh nur für den betroffenen Scheduler-Namen (Delta-Refresh, kein Full-Re-Bootstrap).

---

## 9. Agent-Tools

Fünf Tools im `scheduler`-Toolset, default verfügbar für Engines mit Worker-Spawn-Recht (Eddie, Arthur). Alle Mutationen gehen vor jeder Schreib-Operation durch den `lockMode`-Gate (§10b) — `protected`/`hidden`-Einträge sind aus Tool-Sicht read-only bzw. unsichtbar.

| Tool | Label | Wirkung |
|---|---|---|
| `scheduler_list` | `read-only` | Liefert alle nicht-`hidden`-Scheduler des aktuellen Projekts (Name, Beschreibung, Cron oder `at`, enabled, letzter Lauf, `locked: true` bei `protected`). |
| `scheduler_get(name)` | `read-only` | Liefert das vollständige YAML eines Schedulers. `hidden` antwortet wie eine fehlende Adresse („not found"). |
| `scheduler_set(name, yaml)` | `write` | Upsert: validiert YAML, stanzt `$meta.kind: vance-scheduler` (§2a), legt das Document an oder ersetzt das Body komplett (vorheriger Stand wird vom Document-Layer auto-archiviert), triggert Delta-Refresh. Antwort trägt `created: true|false`. Abgelehnt wenn ein cascade-resolvierter Eintrag mit dem Namen `lockMode ≠ full` trägt. **Timezone-Auto-Fill:** enthält das YAML kein `timezone:`, wird die Display-Timezone des Callers zum Schreibzeitpunkt fest ins Body geschrieben (§10c). |
| `scheduler_delete(name)` | `write` | Entfernt das Document und cancelt den `ScheduledFuture`; selber Gate-Check. |
| `scheduler_refresh` | `admin` | Force-Reload aller Scheduler des Projekts. Im Standard-Engine-Toolset deaktiviert, im `admin`-Toolset enthalten. |
| `scheduler_fire(name)` | `admin` | Triggert einen registrierten Scheduler sofort, am Cron-Zeitplan vorbei. Geht durch denselben `fire()`-Pfad wie ein Cron-Tick (Overlap-Policy, Event-Log, Scheduler-Log, Metriken) — einziger Unterschied: das Scheduler-Log-Document trägt `trigger: manual` statt `trigger: cron`. Antwort liefert `correlationId` + `logPath` des Lauf-Documents, das die Engine danach via `document_read` einsehen kann. |

---

## 9a. Scheduler-Log Documents

Jeder Lauf erzeugt ein **Markdown-Document pro Correlation-ID** unter

```
_vance/logs/scheduler/<name>/<isoStamp>-<correlationId>.md
```

im firenden Projekt. Das ist die LLM-/operator-lesbare Materialisierung des Event-Logs — kein zusätzliches Tool nötig, das Modell findet die Logs über `document_list` / `document_read`.

### Inhalt

YAML-Front-Matter + Markdown-Body. Beispiel:

```markdown
---
kind: scheduler-log
scheduler: morning-briefing
correlationId: run_550e8400-e29b-41d4-a716-446655440000
trigger: cron        # cron | manual
runAs: user_alice
sessionId: sess_xyz
processId: proc_xyz
firedAt: 2026-06-09T08:15:00Z
completedAt: 2026-06-09T08:15:01.789Z
durationMs: 1789
outcome: completed   # pending | completed | failed | cancelled | skipped_overlap | skipped_overlap_queued
---

# Scheduler 'morning-briefing' — run_550e…

- **Fired:** 2026-06-09T08:15:00Z (cron)
- **Outcome:** completed (1789 ms)
- **RunAs:** user_alice
- **Process:** proc_xyz
- **Session:** sess_xyz

## Timeline

- 2026-06-09T08:15:00.123Z  TRIGGERED  source=ursascheduler:morning-briefing
- 2026-06-09T08:15:00.456Z  STARTED    process=proc_xyz session=sess_xyz
- 2026-06-09T08:15:01.789Z  TERMINATED outcome=completed
```

### Schreib-Pattern

`SchedulerLogService` upsertet das Document pro Lifecycle-Übergang (TRIGGERED → STARTED → TERMINATED bzw. FAILED / SKIPPED / CANCELLED). Bis zur Termination steht `outcome: pending` — das Modell kann den Lauf so schon mid-flight inspizieren.

### TTL

`DocumentDocument.expiresAt` trägt einen MongoDB-TTL-Index (`@Indexed(expireAfterSeconds = 0)`). Der Scheduler-Log-Writer setzt das Feld auf `firedAt + retentionDays`. Reguläre Documents lassen das Feld `null` → keine Expiry.

**Retention-Konfiguration** (Project-Cascade, erstes-Treffer-gewinnt):

1. Setting `scheduler.log.retentionDays` auf `project/<projectId>` — pro Projekt einstellbar (z.B. Compliance-Project will 30 Tage).
2. Setting `scheduler.log.retentionDays` auf `project/_tenant` — Tenant-weiter Default.
3. `vance.scheduler.log.retention-days` aus `application.yml` (Operator-Fallback, default **7**).

**Wertebereich (tri-state):**
- `> 0` → tatsächliche Retention in Tagen, geklemmt auf `<= 365`.
- `0` → **Infinite Retention**. Document wird geschrieben, aber `expiresAt` bleibt `null` — Mongo's TTL-Monitor räumt es nie ab. Für Compliance-/Audit-Projekte gedacht, wo Lauf-Logs dauerhaft erhalten bleiben sollen. Manuelle Löschung über das normale Document-API möglich.
- `< 0` → **Disabled**. Der Service überspringt den Document-Write komplett; Event-Log und Metriken bleiben unverändert. Damit lässt sich der gesamte Materialisierungspfad pro Tenant/Projekt abschalten, ohne den Scheduler selbst zu berühren.

Wert wird pro Upsert frisch aufgelöst — eine Setting-Änderung greift sofort beim nächsten Lifecycle-Event eines laufenden Schedulers, ohne Brain-Restart.

Wichtig: TTL löscht das Document-Row **endgültig** — kein Archive-, kein Trash-Schritt. Bewusste Wahl, weil diese Dokumente Diagnose sind.

### Verhältnis zum Aktivitäts-Feed

Drei Ebenen mit klaren Rollen (siehe [megadodo-system.md](megadodo-system.md) §1):

- **[Megadodo](megadodo-system.md)** ist die Übersicht: eine Zeile pro Lauf mit Outcome, durchsuchbar, und der Link auf das Detail-Dokument.
- **Scheduler-Log-Document** ist das Protokoll eines einzelnen Laufs, lesbar für Mensch und Agent (`doc_read`).

Bei einem Crash zwischen Feed-Zeile und Document-Upsert bleibt das Document auf `outcome: pending` — es wird nach TTL ohnehin gelöscht, und der Feed trägt die Spur.

---

## 10. WebUI-Editor

In `vance-face` lebt der Scheduler-Editor neben dem Recipe- und Settings-Editor (vgl. [web-ui §7](web-ui.md)):

- Editor-Entry: `packages/vance-face/scheduler.html`, als eigener HTML-Entry wie die übrigen Einzelseiten.
- Listing: REST-Snapshot über `GET /brain/{tenant}/project/{project}/scheduler` — kein Live-Update in v1 (vgl. „Live-Updates ausschließlich im Chat-Editor").
- Editor: CodeMirror 6 mit YAML-Mode, Validierung gegen das §2-Schema vor dem Save.
- Cron-Helper: kleine UI-Komponente, die Cron-Expression in „nächste 5 Läufe" rendert (rein clientseitig via Cron-Parser-Lib).
- Lauf-Historie: rechtes Panel listet die letzten 20 Einträge aus dem Event-Log (REST), klickbar zur Run-Detail-View mit Process- und Session-Link.

REST-Endpunkte (alle in `vance-brain`):

```
GET    /brain/{tenant}/project/{project}/scheduler                # Liste
GET    /brain/{tenant}/project/{project}/scheduler/{name}         # Detail
PUT    /brain/{tenant}/project/{project}/scheduler/{name}         # create/update (idempotent)
DELETE /brain/{tenant}/project/{project}/scheduler/{name}
POST   /brain/{tenant}/project/{project}/scheduler/refresh        # explicit refresh
POST   /brain/{tenant}/project/{project}/scheduler/{name}/fire    # manual trigger (returns correlationId + logPath)
GET    /brain/{tenant}/project/{project}/scheduler/{name}/events  # Event-Log, paginiert
```

---

## 10a. One-Shot-Trigger (`at`)

Statt `cron:` darf ein Scheduler `at:` setzen — ein ISO-8601-Datum-Zeit, das genau einmal feuert. Der Use Case ist „Eddie/Arthur sagt: starte morgen früh um 8 Uhr das Morgenprogramm" — die Engine schreibt einen Scheduler-Doc mit `at: "2026-05-14T08:00:00"` über das `scheduler_set`-Tool, der Brain feuert genau einmal und disabled sich selbst.

```yaml
description: "Morgenprogramm — einmalig morgen früh."
at: "2026-05-14T08:00:00"          # lokale Zeit; resolved gegen `timezone:`
timezone: "Europe/Berlin"
recipe: "morning-briefing"
```

**Zeitformate** (alle SnakeYAML-tolerant — Strings dürfen unquoted bleiben):

| Form | Beispiel | Zone |
|---|---|---|
| LocalDateTime | `2026-05-14T08:00:00` | `timezone:`-Feld (von `scheduler_set` mit der User-Zone vorbefüllt, §10c) → Fallback UTC |
| ZonedDateTime | `2026-05-14T08:00:00+02:00` | aus dem Offset |
| Instant (UTC-Z) | `2026-05-14T06:00:00Z` | UTC |

**Registrierung:** statt `CronTrigger` ruft `UrsaSchedulerService` Spring `TaskScheduler.schedule(Runnable, Instant)`. Nach dem einen Fire ist der `ScheduledFuture` automatisch terminiert — keine Folge-Ticks.

**Source of Truth für „schon gefeuert":** ein eigener Marker in `ursa_oneshot_fires`, gehalten von `UrsaOneShotFireService`, `_id = <tenant>/<project>/<scheduler>` und **ohne TTL**. Der Marker wird nach erfolgreichem Spawn geschrieben — vor dem Trash-Schritt —, wodurch der Pfad crash-sicher ist: ein Brain-Restart genau zwischen Spawn und Doc-Cleanup führt nicht zu einem zweiten Lauf, sondern zur Selbst-Heilung. Ein fehlgeschlagener Spawn setzt keinen Marker und bleibt scharf.

Der Marker trägt den konsumierten `at:`-Wert (`scheduledFor`) und zählt nur gegen eine Registrierung mit **demselben** `at:` — ein unter gleichem Namen neu angelegtes Dokument mit neuem Zeitpunkt wird normal scharf gemacht statt sofort getrasht.

> Bis 2026-08 lag dieser Zustand als `STARTED`-Zeile im `event_log`. Das war aus zwei Gründen der falsche Ort: die Abfrage war nur tenant-scoped (gleichnamige One-Shots zweier Projekte verdeckten sich gegenseitig), und ein Log, das eine Retention bekommt, hätte den Anker irgendwann weggeräumt — ein `at:`-Scheduler wäre nach einem Neustart erneut gelaufen. Herleitung: `planning/archive/megadodo.md`.

**Bootstrap-Logik für `at`-Scheduler:**

```
register(at-scheduler):
  hasFired = oneShotFireService.hasFired(tenant, project, name, at)
  if hasFired:
    skip + Doc nachziehen in _bin (Selbst-Heilung)
  elif at < now():
    fire sofort (catch-up nach Brain-Down-Time)
  else:
    taskScheduler.schedule(runnable, at)
```

**Nach erfolgreichem Fire:** der Executor verschiebt das Scheduler-Doc via `DocumentService.trash` in den Projekt-Mülleimer (`_vance/trash/<uuid>_<name>.yaml`). Das Doc verschwindet damit aus dem `_vance/scheduler/`-Prefix — kein Re-Register beim nächsten Bootstrap, kein „abgelaufener" Eintrag in der Liste. Die Lauf-Historie bleibt im Event-Log erhalten; der ursprüngliche Inhalt liegt soft-gelöscht im `_vance/trash/` und lässt sich bei Bedarf via `DocumentService.restore` zurückholen.

**Overlap-Policy** ist für `at`-Scheduler irrelevant (nur ein Fire möglich) — der Wert wird geparst, aber nicht verwendet.

---

## 10b. LLM-Lockdown (`lockMode`)

Der Agent (Eddie/Arthur) hat im Standardsetup volle CRUD-Rechte am Scheduler über das `scheduler`-Toolset. Für Admin-gepflegte Scheduler (Backups, Sicherheits-Scans, Compliance-Checks) soll der LLM **nichts** anfassen können — weder bearbeiten noch löschen, ggf. nicht einmal sehen. Das regelt `lockMode:` am Scheduler-YAML.

| `lockMode` | `scheduler_list` (Tool) | `scheduler_get` (Tool) | create / update / delete (Tool) | WebUI / REST |
|---|---|---|---|---|
| `full` (Default) | sichtbar | sichtbar | erlaubt | sichtbar, editierbar |
| `protected` | sichtbar, mit `"locked": true`-Marker | sichtbar | **abgelehnt** (`ToolException`) | sichtbar, editierbar |
| `hidden` | **rausgefiltert** | **„not found"** | **abgelehnt** (`ToolException`) | sichtbar, editierbar |

**Gate-Regel für Mutationen:** Vor jedem `scheduler_set` / `scheduler_delete` lädt der Tool-Layer den Scheduler über die normale Cascade. Existiert ein Eintrag mit dem Namen und ist sein `lockMode` ≠ `full`, wird die Operation abgewiesen. Damit kann der Agent einen geschützten Tenant-Scheduler auch nicht durch einen project-lokalen Override mit gleichem Namen unterlaufen.

**`hidden` vs. `protected`:**
- `protected` ist die normale Wahl: der Agent weiß, dass es den Scheduler gibt, kann ihn aber nicht ändern. Listing zeigt ihn als „read-only", was der LLM in seine Entscheidungen einbeziehen kann („es läuft schon ein nightly-cleanup um 03:00, ich muss keinen zweiten anlegen").
- `hidden` ist für Audit-Schoner / Compliance-Trigger gedacht, deren Existenz dem Agent gar nicht erst bekannt sein soll. Das `scheduler_list` filtert sie raus, `scheduler_get` antwortet wie bei einem gelöschten Eintrag, und Mutationen scheitern mit dem gleichen Lock-Fehler — die *Existenz* leakt also zwangsläufig sobald ein Agent den Namen errät und schreiben will. Wer das umgehen will, gibt dem Eintrag einen schwer ratbaren Namen oder benutzt die zweite Verteidigungslinie: Tools über Recipe-`allowedToolsRemove` ganz aus dem Toolset des Workers entfernen.

**REST und WebUI** prüfen `lockMode` **nicht** — sie laufen schon hinter der `Resource.Project` + `Action.WRITE/ADMIN`-Authority. Das Lock-Modell ist explizit eine LLM-Schutzschicht, kein RBAC-Ersatz.

**Setzen über die Tools selbst:** Der Agent kann beim Anlegen eines neuen Schedulers `lockMode: full` setzen (Default) — `protected` oder `hidden` darf er ebenfalls schreiben, denn das wäre Selbstbeschränkung und ist nicht gefährlich. Ein bestehender `full`-Scheduler durch Update auf `protected` zu eskalieren ist aus demselben Grund erlaubt; der Agent verliert dann lediglich künftigen Zugriff darauf.

---

## 10c. Timezone-Auto-Fill beim Anlegen

Ein User sagt „erinnere mich täglich um 9 Uhr" — gemeint ist **seine** lokale 9 Uhr, nicht 9 Uhr UTC. Damit das ohne Zutun des LLM stimmt, füllt `scheduler_set` beim Schreiben eine fehlende `timezone:` mit der **Display-Timezone des Callers** (Setting `display.timezone`, Cascade User → Tenant → `UTC` — siehe [settings-system](settings-system.md)).

- **Zeitpunkt: beim Schreiben, nicht beim Ausführen.** Die Zone wird einmal ins Scheduler-YAML geronnen. So bleibt ein „9 Uhr Berlin"-Scheduler stabil, auch wenn der User später seine globale Präferenz auf `Asia/Tokyo` umstellt — die einmal gesetzte Absicht bewegt sich nicht.
- **Explizit schlägt Auto-Fill.** Trägt das YAML ein nicht-leeres `timezone:`, wird es unverändert übernommen.
- **DST-korrekt, intern weiter UTC.** Die Zone landet als Interpretations-Zone im `CronTrigger` (`TaskScheduler.schedule(Runnable, CronTrigger)`), nicht als statisch nach UTC verschobener Ausdruck. Dadurch feuert `0 0 9 * * *` in `Europe/Berlin` ganzjährig um 9 Uhr Ortszeit — über die Zeitumstellung hinweg. Speicherung und Vergleich der Fire-Zeitpunkte bleiben `Instant`/UTC.
- **Implementierung (kein String-Hack):** `UrsaSchedulerLoader.applyDefaultTimezone(yaml, tz)` macht einen typisierten SnakeYAML-Map-Roundtrip (parse → put → dump); nur bei fehlender/leerer `timezone:` und vorhandener User-Zone wird geschrieben, sonst YAML verbatim. Der Tool-Layer (`UrsaSchedulerToolSupport.applyDefaultTimezone`) resolviert die User-Zone über den `TimezoneResolver`.

Quelle der User-Zone: das Web-UI-Profil (Timezone-Selektor, Browser-Default-Seed) bzw. der Foot-Command `/timezone`; ohne aktive Client-Verbindung greift die Cascade auf den Tenant-Default und zuletzt UTC.

---

## 10d. Cron-Granularität (`vance.scheduler.granularity`)

Wie fein ein Cron-Scheduler tickt, entscheidet der **Betreiber** der Installation, nicht der Scheduler: Property `vance.scheduler.granularity`, Enum `SchedulerGranularity` (`vance-api`), Default `minutes`.

| Wert | Wirkung auf den registrierten Trigger |
|---|---|
| `seconds` | Cron läuft wie geschrieben, Sekunden-Auflösung (z. B. `*/20 * * * * *`). |
| `minutes` | Sekunden-Feld wird auf `0` geklemmt → höchstens einmal pro Minute. **Default.** |
| `hours` | Sekunden `0`, Minute wird durch einen **stabilen Offset 0–59 pro Scheduler** ersetzt → höchstens einmal pro Stunde, aber **nicht zu einer vorhersagbaren Minute**. Für die Cloud gedacht: Lastschutz, die Läufe verteilen sich über die Stunde statt alle auf Minute 0 zu fallen. |

- **Das YAML bleibt unangetastet.** `scheduler_set` und der Web-Editor akzeptieren jeden gültigen Cron; nur der Trigger, den der Brain registriert, wird normalisiert (`CronGranularityPolicy`). Der Brain loggt die Normalisierung (INFO) mit altem und neuem Ausdruck. `nextRunAt` in der Liste kommt aus dem **effektiven** Cron.
- **Offset-Berechnung:** `CRC32("<tenant>|<project>|<name>") mod 60` (`CronGranularityPolicy.spreadKey`, eine Definition für Trigger und Termin-Index) — deterministisch, auf jedem Pod und über Restarts gleich; derselbe Scheduler feuert also immer in derselben Minute, verschiedene verteilen sich. Stunde, Tag, Monat und Wochentag des Ausdrucks bleiben erhalten; `0 0 8 * * MON-FRI` feuert bei `hours` werktags um 8:*xx* Uhr, `0 */5 * * * *` stündlich.
- **Nicht betroffen:** One-Shots (`at:`, §10a) und `scheduler_fire` (manueller Lauf).
- **Ungültiger Wert** der Property bricht beim ersten Registrieren mit klarer Meldung ab (erlaubt: `seconds|minutes|hours`, case-insensitive).
- **Abruf für die Oberfläche:** `GET /brain/{tenant}/project/{project}/scheduler-policy` → `SchedulerPolicyDto { granularity }` (Project-READ). Das Web-UI zeigt bei `hours` im Formular (Abschnitt „When it fires“) und im Insights-Scheduler-Tab einen Hinweis, bei `minutes` im Formular nur für einen handgeschriebenen Cron; bei `seconds` nichts. Das Manual `scheduling` sagt dem Agenten dasselbe.
- **Ersetzt** das frühere boolesche `vance.scheduler.allow-seconds` (`false` ≙ `minutes`, `true` ≙ `seconds`).

## 10d-bis. Anzahl aktiver Scheduler (`ursa.quota.scheduler.maxActive`)

Wie viele Scheduler ein Projekt gleichzeitig aktiv haben darf, begrenzt der **Mandant** über `ursa.quota.scheduler.maxActive` im `_tenant` (Setting-Form `ursa-quota`; leer oder `0` = unbegrenzt). Zusammen mit der Cron-Granularität (§10d) ergibt das die Maximallast: Anzahl × Läufe pro Scheduler.

Ein Scheduler über der Grenze behält `enabled: true`, wird aber **nicht getickt**: die ältesten bleiben aktiv, der Tick entfällt vor Fire-Claim, Run-Log und Session, der Wakeup-Index rückt trotzdem weiter. Eine gedrosselte Zeile im Aktivitäts-Feed (eine pro Scheduler und Stunde) nennt den Grund. Vom Mandanten geerbte Scheduler zählen nicht; `scheduler_fire` ist ausgenommen. Das Dokument wird nie verändert. Einzelheiten: [trigger-actions §10](trigger-actions.md).

## 10e. Wakeup und Nachholen *(geplant, hinter `vance.cluster.wakeup.enabled`)*

Mit eingeschaltetem Wakeup (`cluster-project-management.md` §2.2) bleibt ein Projekt mit Schedulern nicht dauerhaft auf einem Pod. Der Scheduler-Teil davon:

- **Termin-Index `scheduler_wakeups`:** je Scheduler `nextFireAt`, abgeleitet aus dem Dokument (Cron samt Zeitzone und Granularität §10d, oder `at` §10a, solange der One-Shot nicht gefeuert hat). Deaktivierte oder ungültige Scheduler haben keinen Eintrag. Gepflegt aus Dokument-Ereignissen und nach jedem Tick; der Cluster-Master gleicht ihn periodisch gegen die Dokumente ab (`SchedulerWakeupReconcileTick`: `vance.scheduler.wakeup.reconcile.batch-size` Default 2000 Projekte je `…interval` PT60S, `0` schaltet ab; Zähler `vance.scheduler.wakeup.repaired`, Gauge `vance.scheduler.wakeup.pass.seconds`). Der Index läuft immer, auch ohne eingeschalteten Wakeup. Ein `_tenant`-Scheduler hat keinen Eintrag und feuert nur in residenten Projekten (§3).
- **Registrierung bleibt beim Bootstrap** (§8): das Projekt wird vor dem Termin gebracht, der Cron-Trigger feuert normal.
- **Nachholen:** liegt beim Registrieren der letzte Termin höchstens `vance.scheduler.catch-up-window` (Default 5 min) zurück, feuert er **einmal** — über denselben Fire-Claim (§4), Slot ist der verpasste Termin, also nie doppelt über Pods. Ältere Termine erscheinen im Scheduler-Log (§9a) als Lauf mit `trigger: missed` und übersprungen, und werden in `vance.ursascheduler.fires{outcome=missed}` gezählt. Grundlage ist der Index: er hält die Zeit, zu der der Scheduler zuletzt fällig war; liegt sie beim Registrieren in der Vergangenheit, ist der Termin ausgefallen. Der Index rückt danach weiter. Das Nachholen ist nur mit eingeschaltetem Wakeup aktiv; ohne gilt wie bisher: ein verpasster Cron wird nicht nachgeholt. Der Lauf trägt `trigger: catch-up`.

## 11. Was v1 NICHT macht

- **Keine Resource-Default-Scheduler.** Scheduler sind immer projekt- oder tenantspezifisch.
- **Keine Field-Level-Merges** zwischen Tenant- und Project-Scheduler (Override ist all-or-nothing per Name).
- Webhooks (`POST /brain/.../event/...`) und Ursahooks (lifecycle-event-driven) sind eigene Trigger-Quellen mit eigenen Specs ([events](events.md), [ursahooks](ursahooks.md)) — sie nutzen denselben `ActionExecutorRegistry` wie der Scheduler. Das Event-Log nimmt ihre Rows mit `source = "event:<name>"` bzw. `source = "hook:<event>:<name>"` auf.
- **Kein „run now"-Button mit Override-Params** — der WebUI-Button feuert genau wie der Cron-Tick, ohne Ad-hoc-Param-Anpassung. Wer Params variieren will, editiert das Doc oder spawnt direkt via `process_spawn`.
- **Keine Dependency-Ketten** (Scheduler A löst Scheduler B aus). Wer das braucht, schreibt im Recipe einen Spawn-Step.
- **Keine Kit-Integration.** Scheduler sind nicht Teil der Kit-Inherit-Chain — Kits liefern Recipes/Skills/Settings/Tools (vgl. [kits §2](kits.md)), Scheduler bleibt User-/Agent-Domäne. Falls später ein Bedarf entsteht, „Standard-Scheduler aus einem Kit", wird `scheduler/` als viertes Top-Level-Verzeichnis aufgenommen.

---

## 12. Offene Punkte

Folgende Themen sind in der Spec **noch nicht** als verbindlich markiert — die jeweiligen Defaults sind im Text gesetzt, aber das v2-Verhalten ist absichtlich offen:

1. **TTL-Default für das Event-Log** (§7): aktuell 90 Tage als Vorschlag; vielleicht tenant-Setting mit konservativerem Default (z.B. 30 Tage). Cleanup-Job läuft täglich, Mengengerüst entscheidet sich erst nach echtem Betrieb.
2. **Multi-Pod-Koordination**: das Projekt läuft pro Zeitpunkt auf genau einem Pod (vgl. [project-lifecycle](project-lifecycle.md)), daher reicht der Spring `TaskScheduler` lokal. Falls ein Projekt später auf mehreren Pods aktiv sein soll, brauchen wir Mongo-basierte Lock-Akquise pro Tick — explizit nicht in v1.
3. **Notification-Hook für `at`-Catch-up** (§10a): ein One-Shot, der wegen Brain-Down-Time mehrere Stunden zu spät startet, läuft heute stillschweigend nach. Sinnvoll wäre ein Inbox-Item an `runAs` mit Hinweis „lief X Minuten zu spät" — kommt nach, wenn der Bedarf konkret wird.

### Entscheidungen seit Spec-Erstellung zementiert

- **`runAs`-Wechsel** (§6): alte System-Session bleibt als Audit-Spur stehen, eine neue wird mit Suffix angelegt (`_ursascheduler_<name>_v2` etc.). Implementiert im `SystemSessionResolver`.
- **Cron-Syntax**: Quartz mit 6-Feldern (Sekunden im Pflichtfeld) — Spring `CronExpression` ist native, und Sekunden-Auflösung erlaubt die im ai-test genutzten 20-Sekunden-Heartbeats — sofern der Betreiber `granularity: seconds` setzt (§10d; Default ist `minutes`). Web-UI rendert die nächsten Läufe als Helper.

---

*Siehe auch: [recipes](recipes.md) | [execution-modes-trigger](execution-modes-trigger.md) | [session-lifecycle](session-lifecycle.md) | [user-interaction](user-interaction.md) | [project-lifecycle](project-lifecycle.md) | [web-ui](web-ui.md)*
