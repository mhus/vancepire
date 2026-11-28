---
status: planned
date: 2026-08-23
---

# Megadodo — Aktivitäts-Feed pro Projekt

Status: **Abgeschlossen (2026-08-23).** Alle drei Phasen gebaut und im
Browser verifiziert; `event_log` existiert nicht mehr. Spec: `specification/public/megadodo-system.md`. Dieses Dokument
hält den Befund der Bestandsaufnahme und die Entscheidungen fest, die vor der
Implementierung gefallen sind.

Megadodo Publications ist in H2G2 das Verlagshaus des Guides auf Ursa Minor
Beta — ein Ort, der Dinge veröffentlicht, ohne selbst schlau zu sein. Genau
das ist die Rolle: aufschreiben was passiert ist, nicht interpretieren.

## Auftrag

`../../instructions/archive/activity-feed.md`:

> „ich wuerde gerne in insights ein log sehen was in einem projekt passiert
> ist. alles so bischen, damit man sieh aha event rein gekommen, dann fehler
> oder erfolg. d.h. wir brauchen hier eine echte neue jpa entity mit retention
> time. zugriff nur als projekt admin. der aufwand ist vermutlich eher beim
> emitten der log infos. […] in der web ui braucht man dann such sachen."
>
> - Name des Systems: Megadodo
> - Darstellung als Feed wie im Feed-Addon
> - Referenzen hart verdrahtet im Web-UI: im Datensatz steht `type: 'session'`
>   plus eine `sessionId`, das UI weiß, wie es daraus einen Link baut
> - Erste Events: Agrajag (Tool deaktiviert), Ursa (Scheduler/Event start/stop),
>   Session angelegt/gelöscht, User angelegt/gelöscht, Projekt angelegt

## Ziel

Megadodo ist ein **grobes** Log für den **Nutzer** — nicht für den Betreiber
und nicht für den Entwickler.

Der Nutzer sieht die eigentlichen Logs nicht (SLF4J, Loki, Grafana), und er
soll sie auch nicht sehen: es sind zu viele, sie sind auf eine andere Frage
geschrieben, und sie stehen hinter Betriebszugängen. Trotzdem läuft in seinem
Projekt Arbeit, die er nicht angestoßen hat — Scheduler feuern, Hooks
reagieren, Events treffen ein, Tools fallen aus. Heute merkt er davon nichts.

Megadodo beantwortet zwei Fragen und sonst keine:

1. **Was passiert in meinem Projekt?** — ein Ereignis, eine Zeile. Grob genug,
   dass ein Tag Betrieb auf einen Bildschirm passt.
2. **Was ist schiefgegangen?** — der wichtigere Fall. Ein kaputtes Skript in
   einem Ursa-Event, ein Scheduler, der seit Dienstag fehlschlägt, ein Tool,
   das Agrajag stillgelegt hat: heute merkt das niemand, bis jemand das
   Ergebnis vermisst.

Daraus folgen drei harte Konsequenzen:

- **Fehler sind der Hauptfall, nicht ein Randfall.** Jede END-Zeile mit
  `outcome = failure` trägt eine für den Nutzer **lesbare** Ursache im
  `message` — „Skript `cleanup.js` Zeile 14: `todo is not defined`", nicht
  „script execution failed". Wo der Detail-Log mehr weiß, verlinkt `logPath`
  dorthin. Eine Fehlerzeile, aus der man nicht weiß, was zu tun ist, hat ihren
  Zweck verfehlt.
- **Aufnahmekriterium für eine neue Feed-Zeile:** *würde der Projekt-Verantwortliche
  es wissen wollen?* — nicht *ist es technisch interessant?*. Das ist der
  Filter, an dem jede künftige Erweiterung gemessen wird.
- **Fehler müssen ohne Suche auffindbar sein.** Der Feed hebt sie hervor und
  hat „nur Fehler" als einen Klick, nicht als zusammengebaute Filterzeile.

Abgrenzung: Megadodo ersetzt **nicht** SLF4J/Loki (Betreiber-Ebene, ganz andere
Granularität), **nicht** `llm_traces` (LLM-Roundtrips) und **nicht** die
Detail-Logs unter `_vance/logs/` (ein Protokoll pro Lauf). Es ist die Ebene
darüber, die auf diese drei verweist.

## Befund der Bestandsaufnahme

Drei Dinge im Baum heißen „event log" und haben nichts miteinander zu tun.
Das hat die Analyse zweimal fehlgeleitet und ist der Grund, warum dieser
Abschnitt hier steht.

| Was | Speicher | Rolle |
|---|---|---|
| `EventLogDocument` / Collection `event_log` | eigene Mongo-Collection | Run-Journal von Ursa (Scheduler + Hooks) |
| `_vance/logs/{scheduler,events,web}/…` | **normale `DocumentDocument`s** | Per-Run-Protokoll zum Nachlesen |
| `UrsaEventLogService` mit `DOCUMENT_KIND = "event-log"` | schreibt Zeile 2 | Service für UrsaEvents |

Falle: `UrsaEventService` hat ein Feld `eventLogService` — das ist ein
`UrsaEventLogService`, **nicht** der `EventLogService`. UrsaEvents schreibt
also gar nicht in `event_log`.

### `event_log` — 12 Schreiber, 10 Leser, 3 tote Methoden

Schreiber: `UrsaSchedulerService` (9), `UrsaSchedulerProcessTerminationListener`
(1), `UrsaHookDispatcher` (2). Sonst niemand.

Tot, ohne einen einzigen Aufrufer (auch nicht in Tests):

| Methode | Javadoc behauptet |
|---|---|
| `listByProject(...)` | *„project-level event stream view in the Web-UI"* |
| `listByCorrelation(...)` | *„the run-detail view"* |
| `deleteOlderThan(...)` | Retention — und `event_log` hat **keinen TTL-Index** |

Die erste Methode beschreibt exakt dieses Feature. Jemand hat die Sicht vor
Megadodo geplant, die Queries hingelegt und die UI nie gebaut.

### Zwei Reads tragen Korrektheit, acht sind Anzeige

Von den zehn Lesern sind acht Darstellung (History-Endpunkte für Scheduler und
Hooks, `lastRun` in der UI, zwei LLM-Tool-Supports). Zwei sind es nicht:

1. **One-Shot-Anker.** `UrsaSchedulerService.registerOneShot` / `nextFireFor`
   fragen „gibt es schon ein `STARTED`?". Der Code sagt warum: *„source of
   truth for 'already fired' — a brain that crashes between fire and
   doc-disable still won't re-fire on restart"*. Findet er die Zeile, gilt der
   `at:`-Scheduler als verbraucht und wird self-healed (Doc in den Trash).
2. **Prozess→Run-Brücke.** `UrsaSchedulerProcessTerminationListener` bekommt
   nur eine `processId` und holt sich über `findStartForProcess` `source`,
   `correlationId` und `runAs`. Der Read ist gleichzeitig der **Filter**
   (`startOpt.isEmpty() → return`, so werden scheduler-gestartete Prozesse von
   allen anderen unterschieden) und die Voraussetzung dafür, dass
   `schedulerLogService.onTerminated(correlationId, …)` das Detail-Log
   abschließen kann. Ohne ihn stünde jedes `_vance/logs/scheduler/…` für immer
   auf „started".

### Der maskierte Bug

Ursa hält damit **Zustand in einem Log**. Heute fällt das nicht auf, weil
`deleteOlderThan` niemand aufruft und kein TTL-Index existiert — die Zeilen
bleiben für immer liegen. Sobald das Log eine Retention bekommt (also genau
das, was dieses Feature will), räumt der TTL die `STARTED`-Zeile ab, das Brain
startet neu, und ein `at:`-Scheduler von vor 40 Tagen feuert erneut. Der Bug
ist heute durch einen zweiten Bug verdeckt.

Konsequenz: `event_log` wird nicht „aufgeräumt", sondern **abgelöst** — und
vorher ziehen die zwei Zustandsstücke dorthin, wo sie hingehören.

### Die Doc-Logs sind nicht stale

`_vance/logs/**` ist aktiv in Benutzung und bleibt unangetastet:

- die Manuals (`_vance/creator/manuals/scheduling.md`, `events.md`) weisen den
  Agenten explizit an, `doc_read` darauf zu machen
- `UrsaSchedulerFireTool` / `UrsaEventFireTool` geben den `logPath` zurück —
  das ist der End-to-End-Verifikationspfad
- `DocumentService` / `DocumentInvalidationEmitter` kennen das Präfix und
  schließen es bewusst vom Live-Push aus

Geschrieben wird über `documentService.upsertEphemeralText(...)` mit
`DocumentDocument.expiresAt` + Mongo-TTL und einem tri-state Retention-Setting
pro Bereich. Das ist das Muster, das Megadodo für seine eigene Collection
kopiert (siehe Entscheidung 6).

## Entscheidungen

### 1. Eigene Entity, keine Dokumente

Gegen „Megadodo schreibt auch nach `_vance/logs/`".

- **Suche.** Filter über Zeitraum, Severity, Actor, `refType`/`refId`, Freitext,
  mit Keyset-Paging über potenziell sechsstellige Zeilenzahlen. Ein
  pfad-adressierter Dokumentstore erreicht diese Felder nur per Volltext oder
  Vollscan.
- **Ein Aktivitätslog darf kein Projektinhalt sein.** Doc-Logs sind per
  `doc_read`/`doc_list` für Agenten erreichbar (die Manuals weisen sie dazu an)
  und damit auch per `doc_delete`. Ein Log, das „Session gelöscht" festhält,
  darf nicht von dem gelöscht werden können, dessen Löschung es festhält.
- **Retention pro Klasse.** `CRITICAL` länger halten als `INFO` ist bei einer
  eigenen Collection ein Feld und notfalls ein Bulk-Update; bei Dokumenten wäre
  es eine unwiderrufliche Entscheidung beim Schreiben.

### 2. Direkter Emit, eine Methode pro Ereignistyp

`MegadodoService` (`vance-shared`) mit einer spezialisierten Methode je
Ereignistyp — Muster wie `AuditService`, wo Producer ebenfalls keine DTOs
selbst bauen. Aufgerufen direkt an der Stelle, an der das Ereignis passiert.

```java
megadodoService.schedulerRunStarted(tenant, project, name, runId);
megadodoService.schedulerRunFailed(tenant, project, name, runId, cause, logPath);
megadodoService.sessionCreated(tenant, project, sessionId, actor);
megadodoService.toolDisabled(tenant, project, toolName, reason);
```

Bei 20–50 Ereignistypen steht die vollständige Liste damit als
Methodensignaturen in **einer** Datei, typisiert, ohne getippte Strings an den
Call-Sites.

Zwei frühere Entwürfe sind verworfen (User, 2026-08-23):

**(a) Megadodo als zweiter `AuditConsumer`.** Klang nach Wiederverwendung —
`AuditService` hat Fan-out, Async-Queue, Shutdown-Drain. Zwei Gründe dagegen:

- `AuditService` **verwirft** Events bei voller Queue, by design („Audit must
  never block a producer"). Für ein Compliance-Log vertretbar; für einen Feed,
  der „ist mein Scheduler heute Nacht gescheitert?" beantwortet, ist die
  lautlos fehlende Zeile genau der Fehler, den das Feature verhindern soll.
- Von den sieben bestehenden Audit-Call-Sites sind nur zwei feed-würdig
  (`project.create`/`project.close`); der Rest ist LLM, Login, Settings. Der
  Gratis-Gewinn war klein.

Wo beides gewollt ist, stehen beide Aufrufe nebeneinander — parallel
verdrahtet, und ehrlicher als ein Flag, das eine Kopie in ein anderes
Subsystem schleust.

**(b) Eine Emit-Allowlist als Property.** Sie hätte gefiltert, was ohnehin
einzeln hand-gesetzt wird: eine zweite Stelle für dieselbe Entscheidung, und
wer den Emit einbaut und die Property vergisst, bekommt lautlos nichts. Die
Call-Site *ist* die Entscheidung.

Damit ist auch kein `userVisible`-Flag am `AuditEventDto` nötig — die zwei
Systeme haben verschiedene Call-Sites und verschiedene Zwecke.

### 3. Schreibpfad: synchron, aber nie werfend

Ein Mongo-Insert, in `try/catch`, Fehler nur geloggt. Kein Worker-Thread, keine
Queue, kein Backpressure-Modell — ein Insert ist sub-Millisekunde, und die
Ereignisrate ist um Größenordnungen kleiner als bei Audit.

Diagnostik darf den Lauf nie gefährden, den sie protokolliert; dieselbe Regel,
nach der `SchedulerLogService` seinen Dokument-Upsert wegfängt.

**Nichts wird beim Schreiben verworfen.** Megadodo trägt nach Phase 3 die
Scheduler-Historie; würde der Writer Lifecycle-Zeilen filtern, bräche sie. Das
Leise-Machen passiert beim **Lesen** — Paare per `traceId` zusammenklappen,
Action-Prefix filtern, „nur Fehler". Eine Fehlentscheidung dort ist ein
Filter-Fix, beim Schreiben wäre sie Datenverlust; dieselbe Regel wie beim
Tool-Surface-Budget.

### 4. Start- und End-Event, geklammert über `traceId`

Verworfen wurde „eine Zeile pro Vorgang, geschrieben am Ende" (Vorschlag
Assistant, abgelehnt vom User): dann sieht man nicht, was gerade angelaufen
ist, und der Fall „gestartet, nie beendet" wird unsichtbar.

Stattdessen trägt jede Zeile ein `traceId`, das den **Vorgang** identifiziert.
`traceId` wird **nicht neu erfunden** — in fast allen Fällen existiert die Id
bereits:

| Vorgang | `traceId` | existiert als |
|---|---|---|
| Scheduler-Lauf | `correlationId` | `UrsaSchedulerService`, steht im Log-Dateinamen |
| Hook-Feuern | `correlationId` | `UrsaHookDispatcher` |
| Ursa-Event-Trigger | `correlationId` | `UrsaEventLogService.TriggerOutcome.mintCorrelationId()` |
| Think-Prozess | `processId` | Mongo-Id des `ThinkProcessDocument` |
| Session-Leben | `sessionId` | `SessionDocument.sessionId` |
| Tool-Ausfall (Agrajag) | Id des `ToolHealthDocument` | Mongo-Id, eine pro (Scope, Tool) |
| User-Leben | `userId` | `UserDocument` |
| Projekt angelegt | Projekt-`name` | `ProjectDocument` |

Nicht die Mongo-Id von `EventLogDocument` — die ist **pro Zeile**, und ein
Scheduler-Lauf hat dort vier Zeilen. Das Feld, das den Vorgang identifiziert,
ist dort `correlationId`, also bereits eine Trace-Id unter anderem Namen.

**Fallback**, wenn ein Vorgang wirklich keine Id mitbringt: die Start-Zeile
setzt `traceId` auf ihre **eigene** Mongo-Id (ObjectId vor dem Insert erzeugen),
die End-Zeile übernimmt sie. Kein neuer Id-Raum, kein Generator, und `traceId`
ist nie leer — was Index und Filter einfach hält.

### 5. `refId` identifiziert das Ding, `traceId` den Vorgang

Ohne diese Regel sehen die zwei Felder in der Hälfte der Fälle gleich aus und
irgendwann füllt jemand nur noch eines.

- Beim Scheduler fallen sie **auseinander**: `refId` = Scheduler-Name (der Link
  zeigt auf den Scheduler), `traceId` = `correlationId` (ein Lauf).
- Beim Session-Leben fallen sie **zusammen**. Das ist in Ordnung und kein
  Anlass, sie zu verschmelzen.

`refType`/`refId` ist ein **einzelnes** Paar, keine Liste und keine Spalte pro
Entity-Art — Letzteres ist der Zustand, an dem `EventLogDocument` schon leicht
leidet (`sessionId`, `processId`, `runAs` nebeneinander). Was sonst noch am
Ereignis hängt, geht in `details` und wird nicht verlinkt.

### 6. Retention nach dem bestehenden Muster

`expiresAt` beim Schreiben aus der Konfiguration berechnen, Mongo-TTL-Index
räumt ab. Kein Prune-Job, der irgendwann nicht mehr läuft — siehe
`deleteOlderThan` ohne Aufrufer.

Übernommen wird das tri-state Muster von `SchedulerLogService` /
`UrsaEventLogService` / `WebToolLogService`:

| Wert | Bedeutung |
|---|---|
| `> 0` | Retention in Tagen, geklammert auf ein Maximum |
| `0` | `expiresAt` bleibt `null` → unendlich |
| `< 0` | gar nicht schreiben |

Property `vance.megadodo.retention-days` (Default 90), pro Tenant/Projekt
überschreibbar über das Setting `megadodo.retentionDays` im Projekt-Cascade.
Severity-abhängige Retention (`CRITICAL` länger) ist v2 — das Feld erlaubt es,
v1 nutzt es nicht.

### 7. `event_log` wird abgelöst, nicht umbenannt

Zwischenstand während der Diskussion war „umbenennen auf `ursa_runs`, weil es
kein Log ist". Das ist überholt: nachdem die zwei Zustandsstücke umgezogen sind
(Phase 2), bleiben nur Anzeige-Reads übrig, und die bedient Megadodo. Die
Entity verschwindet ganz.

Umzug der zwei Zustandsstücke:

| Heute in `event_log` | Ziel |
|---|---|
| One-Shot „schon gefeuert?" | `$meta.firedAt` auf dem Scheduler-**Dokument** — der Zustand gehört zu dem Ding, dessen Zustand er ist, und das Doc wird beim Self-Heal ohnehin angefasst. Kein TTL, keine Zeitbombe. |
| Prozess→Run-Zuordnung | `triggerRunId` auf `ThinkProcessDocument`, neben dem existierenden `triggerSource` (heute grob `"HOOK"` zum Schleifen-Brechen), gesetzt beim Spawn über `ThinkProcessService`. Nebeneffekt: der Terminierungs-Listener braucht keine Mongo-Query mehr pro Prozess-Abschluss im ganzen System. |

**Daten werden nicht migriert** (Vorgabe User): `event_log` wird per
Schema-Migration gedroppt, kein Backfill, keine Doppel-Lesephase.

### 8. Doc-Logs bleiben, Megadodo verlinkt sie

Drei Ebenen mit klaren Rollen statt drei Zufällen mit ähnlichen Namen:

| Ebene | Was | Speicher |
|---|---|---|
| **Megadodo** | „Etwas ist passiert" — durchsuchbar | `megadodo_events` |
| **Detail-Log** | wie es im Einzelnen lief, Timeline, Payloads | normales Dokument in `_vance/logs/…` |
| **Der Gegenstand** | Session, Prozess, Scheduler, Tool | die jeweilige Entity |

Megadodo verlinkt nach unten über `details.logPath` (Klick öffnet das
Run-Dokument im Cortex) und seitwärts über `refType`/`refId`. Es dupliziert
nichts. Beim START-Ereignis gibt es das Detail-Dokument meist noch nicht —
`logPath` bleibt dort leer und steht erst am END.

### 9. Zugriff: Projekt-Admin, zwei Scopes

`authority.enforce(request, new Resource.Project(tenant, project), Action.ADMIN)`
— dasselbe Muster wie `InsightsAdminController`.

Achtung: „User angelegt/gelöscht" ist ein **Tenant**-Ereignis
(`projectId = null`) und braucht `Resource.Tenant` + `Action.ADMIN`. Der
Projekt-Feed zeigt Projekt-Zeilen; ob Tenant-Zeilen mitlaufen, ist offen
(siehe „Offene Fragen").

## Datenmodell

```java
@Document(collection = "megadodo_events")
public class MegadodoEventDocument {

    @Id String id;

    String tenantId;
    @Nullable String projectId;      // null = tenant-weit

    Instant timestamp;

    String action;                   // "scheduler.run", "session.lifecycle", "tool.health"
    MegadodoPhase phase;             // START | END | SINGLE
    @Nullable String outcome;        // nur bei END/SINGLE: success | failure | denied
    AuditSeverity severity;

    String traceId;                  // klammert START und END (siehe Entscheidung 4)

    @Nullable String actor;          // wer; null = System
    @Nullable String refType;        // "session" | "tool" | "scheduler" | "user" | "project"
    @Nullable String refId;          // das UI verdrahtet daraus den Link

    @Nullable String message;
    Map<String, Object> details;     // u.a. logPath

    @Nullable Instant expiresAt;     // TTL-Index; null = unendlich
}
```

`MegadodoPhase.SINGLE` ist Pflicht im Enum: „User angelegt" hat keine Dauer.
Ein reines START/END-Paar würde Punktereignisse zwingen, ein Ende zu erfinden.

Start/End steht bewusst in einem **eigenen Feld**, nicht als Suffix im `action`
(`"scheduler.run.start"`) — sonst muss jeder Filter zwei Strings kennen und
jede neue Aktion die Konvention wiederholen.

Indizes:

```
{ tenantId: 1, projectId: 1, timestamp: -1 }   // Feed-Query, Keyset-Paging
{ tenantId: 1, traceId: 1, timestamp: 1 }      // Vorgang aufklappen
{ tenantId: 1, refType: 1, refId: 1, timestamp: -1 }  // "alles zu diesem Scheduler"
{ expiresAt: 1 }, expireAfterSeconds: 0        // TTL
```

Dauer wird **nicht** denormalisiert — sie steht in den zwei Zeitstempeln.

`logPath` geht in `details`, nicht als eigenes Feld — das ist
Ursa-spezifisch.

`AuditEventDto` bleibt unangetastet: Megadodo hat einen eigenen Schreibpfad
(Entscheidung 2), also gibt es nichts zu erweitern.

## Emit-Punkte v1

| Bereich | Aktion | Stand |
|---|---|---|
| Projekt | `project.create`, `project.close` | **existiert** in `AuditService` |
| Session | `session.lifecycle` (START = angelegt, END = gelöscht) | neu, 2 Zeilen in `SessionService` |
| User | `user.lifecycle` | neu, 2 Zeilen im User-Service |
| Agrajag | `tool.health` (unavailable/degraded → available) | neu, an `ToolHealthService.markUnavailable` / `markAvailable` / `setCooldown` |
| Ursa Scheduler | `scheduler.run` START/END | neben die 12 vorhandenen `append`-Stellen |
| Ursa Hooks | `hook.run` START/END | neben `UrsaHookDispatcher` |
| Ursa Events | `event.trigger` START/END | neu — UrsaEvents schreibt heute nur Doc-Logs |
| Settings | `setting.change` | neu, neben dem bestehenden Audit-Event |

Session-Leben als START/END über `traceId = sessionId` heißt: eine gelöschte
Session zeigt im Feed einen abgeschlossenen Vorgang, eine offene einen
laufenden. Das ist gewollt.

**Der namensgebende Fehlerfall** (kaputtes Skript in einem Ursa-Event) läuft
über die END-Zeile von `event.trigger` mit `outcome = failure`. Die
Trigger-Action wird über den `ActionExecutorRegistry` ausgeführt; deren
Fehlermeldung muss bis in `message` durchgereicht werden — abgeschnitten auf
eine lesbare Länge, mit `logPath` auf das Detail-Dokument für den Rest.
Dasselbe gilt für `scheduler.run` und `hook.run`: der Wert einer Zeile
„fehlgeschlagen" ohne Grund ist nahe null.

## REST

`/brain/{tenant}/megadodo`

| Endpunkt | Zweck |
|---|---|
| `GET  ?project=&from=&to=&severity=&action=&refType=&refId=&actor=&q=&cursor=&limit=` | Feed-Seite |
| `GET  /trace/{traceId}` | alle Zeilen eines Vorgangs, chronologisch |

Paging **keyset-basiert** auf `(timestamp, id)`, nicht Offset — dieselbe Lehre
wie bei Centauri: in einer wachsenden Collection verschiebt Offset die Grenze
zwischen zwei Seiten.

## Web-UI

Neuer Tab in `insights.html`, Feed-Optik wie die Centauri-Feed-App. Nicht zu
verwechseln mit dem bestehenden `EventsTab.vue` — das sind Ursa-Event-
*Definitionen*.

**Die UI klappt Paare per `traceId` zusammen**: eine Zeile pro Vorgang, Dauer
aus den zwei Zeitstempeln, Outcome vom END, Status „läuft" wenn kein END da
ist, Log-Link wenn vorhanden. Ein Klick expandiert und zeigt alle Zeilen des
Vorgangs (`GET /trace/{traceId}`). Damit ist der Store vollständig und die
Ansicht trotzdem ruhig.

Nebeneffekt: „gestartet, kein END" ist genau das Signal für hängende Vorgänge
— ein Scheduler-Run in `BLOCKED` (wartet auf Inbox-Antwort) erscheint als
offener Vorgang.

**Fehler zuerst** (siehe Ziel): fehlgeschlagene Vorgänge sind farblich
hervorgehoben, und „nur Fehler" ist ein Umschalter, keine zusammengeklickte
Filterzeile. Der Feed muss auf einen Blick beantworten „läuft alles?", bevor er
irgendetwas anderes beantwortet.

Abgrenzung zur Run-Sicht (`runs.html`): dort stehen laufende **Instanzen** mit
Steps und Variablen. Megadodo ist die Chronik. Wenn laufende Scheduler-Runs
dort erscheinen sollen, ist die richtige Antwort ein `RunSource` für Ursa, kein
Feature im Feed.

## Phasen

Reihenfolge: **Phase 2 zuerst** (erledigt), dann 1, dann 3. Der Abriss in
Phase 3 bleibt hinten — dort würde ohne fertigen Feed die Absicht der toten
Methoden verschwinden, bevor der Ersatz existiert.

### Phase 1 — Megadodo additiv — **gebaut (2026-08-23)**

- `MegadodoEventDocument` + Repository + `MegadodoService` (`vance-shared`),
  eine Methode pro Ereignistyp
- Emit-Punkte aus der Tabelle oben, direkt an den Call-Sites — Ursa emittiert
  **zusätzlich** zum bestehenden `event_log`, nichts wird umgestellt
- REST + Insights-Tab
- Unit-Tests: Retention-Auflösung (tri-state), Keyset-Paging, Schreibpfad
  schluckt Mongo-Fehler statt zu werfen

Gebaut: `MegadodoEventDocument`/`MegadodoQuery`/`MegadodoService` (shared,
13 Unit-Tests), `MegadodoController` (brain), `MegadodoTab.vue` +
`useMegadodo.ts` (Tab „Activity" in insights). Emit-Punkte an allen sieben
Stellen der Tabelle oben.

Zwei Abweichungen von der Tabelle, beide beim Bauen entschieden:

- **Ursa-Events emittieren `SINGLE`**, kein START/END-Paar. Die Trigger-
  Oberfläche meldet nur einmal — wenn es vorbei ist. Ein START zu erfinden,
  den der Emitter nie gesehen hat, hieße raten. Der Emit sitzt in
  `UrsaEventLogService.record` **vor** dessen Retention-Kurzschluss: die
  Retention jenes Logs regelt seine Detail-Dokumente, nicht ob der
  Projekt-Verantwortliche erfährt, dass ein Event ankam.
- **Ein übersprungener Scheduler-Tick ist ein `END`**, kein `SINGLE`. Der
  START ist schon raus; ein Vorgang ohne END liest sich als „läuft noch".

**Im Browser verifiziert (2026-08-23)**, all1-Bundle gegen eine Wegwerf-DB,
Tenant `acme`, Projekt `iron-seed`. Durchgespielt: Bootstrap-Zeilen
(`project.lifecycle` für alle Seed-Projekte), ein Scheduler mit nicht
existierendem Recipe und einer mit einem absichtlich kaputten Skript. Beide
Fehlerzeilen tragen die Ursache im Klartext — „Unknown recipe 'report-writer'"
und „Script raised: TypeError: Cannot read property 'doSomething' of null" —,
also genau das, wofür der Feed existiert. START/END klappen zu einer Zeile mit
Dauer und Outcome zusammen, die offene Session steht als `running`, „nur
Fehler" schaltet in einem Klick.

**Ein Fund, der nur im Browser sichtbar wurde:** unter „nur Fehler" fehlten im
aufgeklappten Vorgang Dauer *und* Run-Log-Link — beide hängen an der
START-Zeile, die der Filter weggeworfen hatte, und zwar genau in dem Moment, in
dem man sie braucht. Das Aufklappen lädt jetzt `GET /trace/{traceId}` nach
statt die gefilterte Seite zu recyceln; der Plan hatte das von Anfang an so
vorgesehen, die erste Implementierung hatte es abgekürzt.

Damit ist die Absicht der drei toten Methoden erfüllt und Phase 3 darf
beginnen.

### Phase 2 — Zustand aus dem Log holen — **erledigt (2026-08-23)**

Vorgezogen vor Phase 1: die Absicht der toten Methoden steht jetzt in diesem
Dokument, also war der Grund weg, mit dem Aufräumen zu warten. Und es ist der
riskante Teil (laufende Scheduler-Logik) — allein im Fenster ist er
bisektierbar.

**V1 — One-Shot-Anker.** Marker-Collection `ursa_oneshot_fires`
(`UrsaOneShotFireService`, `_id = tenant/project/scheduler`, ohne TTL) statt
`findLatest(STARTED)`. **Nicht** `$meta.firedAt` auf dem Scheduler-Dokument
wie ursprünglich geplant: `UrsaSchedulerDocumentListener` refresht bei jeder
Änderung unter dem Scheduler-Prefix, ein YAML-Rewrite mitten im Fire hätte
eine Re-Registrierung ausgelöst. Geschrieben nach erfolgreichem Spawn und vor
`trashAfterFire`, damit das Crash-Fenster zu bleibt; ein fehlgeschlagener
Spawn bleibt scharf.

Zwei latente Bugs gingen mit: die alte Abfrage war nur tenant-scoped
(gleichnamige One-Shots zweier Projekte verdeckten sich), und ein neu
angelegter One-Shot unter einem schon gefeuerten Namen wurde dauerhaft auf
Sicht getrasht — der Marker trägt jetzt den konsumierten `at:`-Wert und zählt
nur gegen denselben Zeitpunkt.

**V2 — Prozess→Run-Zuordnung.** `ThinkProcessDocument.triggerOrigin`
(`TriggerOrigin{kind, source, runId, runAs}`), geschrieben vom
`SpawnActionExecutor` für **jede** Trigger-Art. Ersetzt `findStartForProcess`
im Terminierungs-Listener — vorher lief bei jeder Prozess-Terminierung im
System eine Mongo-Query, die fast immer leer zurückkam.

Das frühere `triggerSource` (grober Kind-String, nur Hook-Zyklus-Bremse) ist
darin aufgegangen — zwei überlappende Felder nebeneinander wären genau die
Unordnung, die hier abgebaut wird. Dafür musste `TriggerKind` von
`vance-brain` nach `vance-api` (neben `TriggerAction`) ziehen: ein
persistiertes Feld in `vance-shared` darf nicht von `vance-brain` abhängen.
30 Dateien, reine Import-Änderung.

Alte Prozess-Zeilen tragen `triggerOrigin = null` — kein Backfill. Konsequenz
beim Deploy: für die zur Umstellung **laufenden** hook-gespawnten Prozesse
greift die Zyklus-Bremse nicht mehr, und laufende Scheduler-Runs schließen
ihr Run-Log nicht. Beides betrifft nur das Migrationsfenster.

**V3 — die drei toten Methoden** (`listByProject`, `listByCorrelation`,
`deleteOlderThan`) wandern nach Phase 1, zusammen mit dem Rest von
`event_log`. Kein TTL-Index auf `event_log`: Arbeit an einer Entity, die in
Phase 3 stirbt.

Diese Phase war **unabhängig von Megadodo richtig**: der One-Shot-Anker
gehört auch ohne Feed nicht in ein Log mit Verfallsdatum.

### Phase 3 — `event_log` gelöscht — **erledigt (2026-08-23)**

- die acht Anzeige-Reads auf Megadodo gedreht: die zwei `/events`-Endpunkte
  (Scheduler + Hooks) liefern jetzt `MegadodoEventDto`-Zeilen, `lastRunAt`
  und die zwei LLM-Tool-Supports lesen `latestForRef(...)`. Dafür zwei neue
  Service-Methoden `listForRef` / `latestForRef`, damit vier Aufrufer nicht
  vier Mal dieselbe Query von Hand bauen.
- die zwölf Schreiber entfernt (Scheduler 9, Terminierungs-Listener 1,
  Hook-Dispatcher 2), samt der Payload-Maps, die nur das Log gefüttert
  hatten
- `EventLogDocument`, `EventLogService`, `EventLogRepository` und
  `api.eventlog.*` gelöscht; generierte TS-Dateien plus `index.ts`-Zeilen
  von Hand nachgezogen (das Plugin löscht keine veralteten)
- Schema-Migration `2026-08-23_001` droppt die Collection. **Nicht**
  `runOnBaseline`: eine neue Datenbank hat nichts zu droppen, und gestempelt
  ohne Lauf ist dort genau richtig.
- Doc-Kind `event-log` (UrsaEvents-Detail-Logs) auf `ursa-event-log`
  umbenannt — die dritte Bedeutung desselben Worts ist damit weg
- E2E-Tests `HookEndToEndTest` und `HookTriggerPipelineE2ETest` auf den Feed
  umgestellt; die Kern-Aussage des zweiten ist dabei schärfer geworden: statt
  „`payload.error` enthält den Text" prüft er jetzt, dass **die Fehlerzeile
  selbst** die Ursache trägt — genau die Regel aus dem Ziel-Abschnitt.

Zwei Aufräum-Nebenwirkungen, die beim Umbau anfielen: der
Terminierungs-Listener brauchte sein `CloseReason → EventType`-Mapping nicht
mehr (er kennt jetzt nur noch „done oder nicht"), und im Hook-Dispatcher fiel
dieselbe Übersetzung weg. Die zwei i18n-Schlüssel `*.process` und `*.reason`
sind mit den Payload-Feldern gegangen, die sie beschriftet haben.

**Am laufenden System verifiziert:** eine Datenbank mit 4 `event_log`-Zeilen
gebootet — Migration lief („dropped the retired 'event_log' collection"),
Collection weg, Feed unberührt (18 Zeilen). Danach Scheduler-Liste
(`lastRunAt` kommt aus dem Feed und rückt beim Feuern vor), das
`/events`-Endpunkt und die Lauf-Historie im Scheduler-Tab, die jetzt
`failure` + die echte Ursache zeigt statt `FAILED` + einen Payload-Blob.

## Offene Fragen

1. ~~Bekommt `settings.update` eine eigene Megadodo-Zeile?~~ **Ja, gebaut
   (2026-08-23)** als `setting.change`, neben dem bestehenden Audit-Event.
   „Warum hat sich das Verhalten seit gestern geändert" ist die häufigste
   Frage an so ein Log, und die Antwort ist meist eine Einstellung. Der
   **Wert** steht nie in der Zeile — auch nicht bei unverschlüsselten Typen.
   `auth.login` bleibt draußen: Betreiber-Frage, gehört ins Audit-Log.
2. **Tenant-Events im Projekt-Feed** — laufen „user angelegt" und
   „projekt angelegt" im Projekt-Feed mit (markiert), oder bekommen sie eine
   eigene Sicht? Betrifft nur die Darstellung, nicht das Datenmodell.

## Verworfen

| Idee | Warum nicht |
|---|---|
| Megadodo als Dokumente unter `_vance/logs/` | keine Feldsuche, agenten-löschbar, Retention nicht nachträglich änderbar (Entscheidung 1) |
| Megadodo als zweiter `AuditConsumer` | `AuditService` verwirft bei voller Queue (by design); eine lautlos fehlende Feed-Zeile ist genau der Fehler, den das Feature verhindern soll. Nur 2 der 7 bestehenden Call-Sites wären feed-würdig |
| Emit-Allowlist als Property | filtert, was ohnehin einzeln hand-gesetzt wird — zweite Stelle für dieselbe Entscheidung, und ein vergessener Eintrag scheitert lautlos |
| Megadodo in `event_log` mit reinschreiben | eine Tabelle, zwei Verträge — `EventType` müsste Nicht-Lifecycle-Werte tragen und jeder Bestandsleser filtern |
| `event_log` in `ursa_runs` umbenennen | zementiert eine Entity, die nach Phase 2 keinen Leser mehr hat |
| Eine Megadodo-Zeile pro Vorgang, am Ende geschrieben | man sieht nicht, was angelaufen ist; „gestartet, nie beendet" wird unsichtbar (User, 2026-08-23) |
| Kuration beim Schreiben | bräche die Scheduler-Historie, und eine Fehlentscheidung wäre Datenverlust statt Filter-Fix |
| Daten aus `event_log` migrieren | ausdrücklich nicht gewollt — droppen |
