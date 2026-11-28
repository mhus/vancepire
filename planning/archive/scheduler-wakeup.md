# Scheduler-Wakeup — Projekte mit Schedulern sollen schlafen dürfen

> Stand 2026-11-18: Entscheidungen getroffen (§10), Umsetzung in Schritten (§11). F1/F2/F6-A sind umgesetzt, der Wakeup selbst noch nicht. Anlass ist der Hetzner-Lasttest
> (`planning/hetzner-loadtest.md`, Messungen in `../infrastructure/loadtest/README.md`).
> Betroffene Specs: `specification/cluster-project-management.md` (§2.1, §5, §6),
> `specification/public/project-lifecycle.md` (§5, §6), `specification/public/scheduler.md` (§3, §10).

## 1. Worum es geht

Ein Projekt soll nur dann auf einem Pod laufen, **wenn es wirklich etwas zu tun gibt**. Das gilt heute für
Projekte ohne wartende Arbeit: sie schlafen, und der `ProjectLocator` holt sie bei Bedarf (Zugriff, Event).

Für Projekte mit **Schedulern** gilt es nicht. Ein Scheduler-Dokument macht das Projekt zu einem, das einen
Owner braucht (`ownerRequired`), also dauerhaft auf einem Pod gehalten wird — auch wenn der nächste Termin
Stunden entfernt ist. Bei Tausenden Projekten je Pod ist das teuer, und nach einem Pod-Neustart ist es
**langsam** und **lautlos**: bis ein Projekt wieder platziert ist, feuert sein Scheduler nicht.

Gewünscht ist eine Art **Wakeup**: Das Projekt schläft; der nächste Scheduler-Termin weckt es rechtzeitig,
es führt den Lauf aus und darf danach wieder schlafen. Dieses Dokument sammelt den Befund, die
Entwurfsfragen und einen Weg zur Entscheidung. Es entscheidet noch nichts.

## 2. Befund aus dem Lasttest (2026-11-17)

Messumgebung: 2 Brain-Pods (je ein ccx33-Node, 8 vCPU / 32 GB), Mongo, Redis, Iris + Simulator,
`loadgen` legt Projekte an. **Ein aktives Projekt** = Scheduler (alle 10 min, `recipe: jeltz`, drei
LLM-Versuche über Iris) + `process.completed`-Hook + Hook-Skript. Bis 10 000 Projekte angelegt.

| # | Befund | Beleg |
|---|---|---|
| W1 | **Residenz ist billig.** 5 000 Projekte je Pod: Heap 0,2–0,6 GiB, Pod-Speicher 1,2–1,6 GiB (Limit 27 GiB), CPU 0,1–0,3 Kerne von 7. Die 10 000-Projekte-Grenze je Pod ist nicht der Speicher. | `scripts/watch.sh`, Dashboard |
| W2 | **Wiederherstellung nach Pod-Neustart dauert Stunden.** Nach dem Neustart trugen die Pods 100 und 150 Projekte (Boot-Self-Pull: `min(startupScore + 50 %, Headroom)` = 150). Danach +50 je 60-s-Distributor-Tick (`maxPerTick=50`). ~9 700 Projekte mit `ownerRequired` waren „not placed, nobody owns it". | `cloud rebalance`, `/admin/cluster/pods` (Scores 100/150 → 200 in 3,5 min), `project show ls-5000` |
| W3 | **Solange ein Projekt nicht platziert ist, feuert sein Scheduler nicht.** Iris sah nach dem Neustart 131 statt ~3 000 Anfragen/min. Verpasste Cron-Termine werden nicht nachgeholt (Spec scheduler §3), das Projekt verliert die Läufe still. | Iris-Rate, Scheduler-Log |
| W4 | **Ein Tick, der den Lauf synchron ausführt, hält einen Scheduler-Thread.** Der Spring-Standardpool hat einen Thread: ein Pod schaffte ~7 Jeltz-Läufe/min. Mit 64 Threads reichte es bis ~500 Läufe/min je Pod; darüber wurde der Pool voll (Läufe × Dauer > Pool). | `spring.task.scheduling.pool.size`, Läufe/min im Log |
| W5 | **Ein voller Scheduler-Pool legt den Heartbeat lahm.** Heartbeat und Lease-Erneuerung teilen sich den Pool. Ausfall des LLM-Backends (Simulator OOM) → Wiederholungsschleifen (5 Versuche, bis 40 s) halten die Threads → Pool voll → `lastHeartbeatAt` blieb 4–15 min stehen, beide Pods `stale`, obwohl JVM und API gesund waren. | `/admin/cluster/pods` (`stale: true`, Heartbeat-Alter) |
| W6 | **Stale `currentProcessId` bei schnellen Läufen.** `UrsaSchedulerService` setzt die ID erst nach dem Spawn. Endet ein Single-Shot-Prozess währenddessen, bleibt sie stehen und `overlap: skip` verwirft jeden weiteren Tick. | Log „tick skipped — prior run still active" bei geschlossenem Prozess |
| W7 | **Scheduler gelöschter Projekte ticken weiter** (bis zum Pod-Neustart). | Log `skipped` für nicht mehr vorhandene Projekte |
| W8 | **Granularität `minutes` legt alle Ticks auf Sekunde 0.** Ein Offset im Cron wird normiert; Projekte müssen über die **Minute** verteilt werden. | `normalised to granularity MINUTES` |

| W9 | **`ownerRequired` geht verloren, wenn das Dokument-Ereignis verloren geht, und heilt nie.** ~1 400 Projekte, die in der Überlast-Phase angelegt wurden, standen als `AUTO` **ohne** `ownerRequired` da und wurden nie platziert, obwohl ihr Scheduler-Dokument existiert. Der Boot-Pfad (`releaseNoLongerQualifying`) räumt nur *überflüssige* Flags weg, nicht fehlende. Behebung im Test: Scheduler-Dokumente neu schreiben (`scripts/touch-schedulers.py`), das löst das Ereignis erneut aus. | `project show ls-9100` (`AUTO` ohne `ownerRequired`, `homeNode` = toter Pod); nach dem Neuschreiben alle platziert |
| W10 | **Mit angehobenen Cluster-Werten ist die Erholung machbar.** `startupScore=10000`, `maxPerTick=500`: ~10 000 Projekte nach einem Neustart in ~20 min wieder platziert (statt Stunden). Pod-Rollout selbst nur ~2–3 min. | `/admin/cluster/pods` (Scores), Iris-Rate |
| W11 | **Resident-Kapazität: 10 000 Projekte je Pod sind kein Problem, 15 000 auch nicht.** Bei 30 000 Projekten (~15 000 je Pod, 3 000 Läufe/min): Pod-Speicher 2,4–3,0 GiB von 27, Heap ~1 GiB, CPU 0,8–1,8 von 7 Kernen, Mongo-Latenz < 1 ms, API-p95 14 ms, Heartbeat regelmäßig. Speicher je residentes Projekt ≈ 0,1 MiB. Die Grenze liegt bei Scheduler-Pool (Läufe/s × Laufdauer) und LLM-Backend, nicht beim Speicher. | `scripts/watch.sh`, Dashboard |

| W12 | **Die eigentliche Decke war ein globaler Lock im Scheduler-Log (behoben).** `SchedulerLogService.onTriggered/onStarted/onTerminated/onCancelled/…` sind `synchronized` auf dem Singleton, und jede schreibt **innerhalb** des Locks ein Run-Log-Dokument nach Mongo (`upsertEphemeralText`). Ein Lauf braucht mehrere solcher Schreibvorgänge; ein Pod kommt damit auf ~30 Läufe/s ≈ **2 000 Läufe/min**, egal wie groß Pool und Mongo sind. Im Thread-Dump (6 000 Scheduler-Threads, Pool 6000) sind **5 759 `BLOCKED`** auf diesem Monitor, einer hält ihn im Mongo-`save`. Weil alle Pool-Threads in der Warteschlange hängen, bekommt auch der **Heartbeat** keinen Thread: nur 2–3 statt 10 Läufe in 10 min, obwohl ein Lauf 0,3 s dauert. Das ist die Ursache von W5 im Dauerbetrieb. Der Pool-Wechsel 64 → 256 → 1024 → 6000 und der größere Mongo (ccx23 → ccx43) haben die Decke nicht verschoben. | Thread-Dump (`jcmd 1 Thread.print`), `tasks_scheduled_execution_seconds_count{code_function="heartbeat"}`, Iris-Rate 12 500–13 000 Anfragen/min bei 50 000 Projekten vor und nach der Mongo-Vergrößerung |

W4–W8 sind für sich Fehler/Engpässe des heutigen Verfahrens (Abschnitt 6). W1–W3 sind der Anlass für den
Wakeup.

## 3. Ist-Zustand (kurz, mit Verweisen)

- **`ownerRequired`** wird aus der *Existenz* von `_vance/scheduler/**.yaml` und `_vance/hooks/**.yaml`
  abgeleitet (`ProjectOwnerRequirementService`, cluster-project-management §2.1). Reaktive Quellen
  (`_vance/events/**`) zählen nicht: der Trigger holt sich den Pod über den `ProjectLocator` (§6.1).
- **Besitz ist eine Lease** (TTL 5 min, Erneuerung 1 min). Wiederherstellung: Boot-Self-Pull und
  Cluster-Master-Distributor (60-s-Tick, `maxPerTick`, `maxScore` je Pod, Spec §5.1/§5.2).
  Selektor: `status IN (INIT, RUNNING) AND (PERMANENT OR (AUTO AND ownerRequired)) AND (keine/abgelaufene Lease)`.
- **`IDLE`/`SUSPENDED`** werden nicht zurückgeholt; `IDLE` weckt nur ein Mensch (Login/Öffnen)
  (project-lifecycle §5/§6). Die Idle-Policy (`cloud idle`) stoppt Projekte, deren Nutzer wegblieben —
  Scheduler und Hooks sind dann aus.
- **Scheduler-Registrierung** geschieht beim Projekt-Bootstrap auf dem Pod, der das Projekt hält
  (`UrsaSchedulerService`); Cron-Ticks laufen im Spring-`TaskScheduler`, mit einem Cross-Pod-Claim je Sekunde.
- **Granularität** (`vance.scheduler.granularity`, hier `minutes`): Cron wird auf die Granularität normiert.

## 4. Zielbild

1. Ein Projekt, dessen **einzige** wartende Arbeit ein zeitgesteuerter Scheduler mit fernem nächsten Termin
   ist, **hält keinen Pod**. Es hat einen *nächsten Weckzeitpunkt*.
2. Rechtzeitig vor dem Termin (Vorlauf `lead`) **wird es gebracht** (Platzierung wie heute, über Last/Score),
   registriert seine Scheduler, feuert, und **gibt den Pod wieder frei**, wenn nichts mehr wartet und der
   nächste Termin weit genug entfernt ist (`keepWarm`).
3. Nach einem Pod-Neustart gibt es **nichts wiederherzustellen**, was nicht fällig ist: Projekte, deren
   Termin in der Zukunft liegt, schlafen weiter; nur die in den nächsten Minuten fälligen werden gebracht.
4. Die Zahl **gleichzeitig residenter** Projekte je Pod ist von der Zahl **registrierter** Scheduler
   entkoppelt. Skalieren heißt dann: Läufe/Minute (Pool, LLM, CPU), nicht Projekte.

## 5. Entwurfsfragen und Optionen

### 5.1 Wo steht der nächste Weckzeitpunkt?

Er muss **ohne Laden des Projekts** lesbar und über Pods hinweg abfragbar sein.

- **Option A — abgeleitetes Feld am `ProjectDocument`:** `nextWakeAt`, aus den Scheduler-Dokumenten berechnet
  (wie `ownerRequired`: gepflegt aus `DocumentChangedEvent`, neu abgeleitet beim Boot, geschrieben nur wenn es
  kippt). Nach jedem Lauf neu berechnet. Index auf `nextWakeAt` für den Distributor. Folgt dem bestehenden
  Muster („abgeleitet, nicht angekreuzt"), zwingt aber jeden Lauf zu einem Projekt-Write.
- **Option B — eigene Collection `scheduler_wakeups`** (`_id = tenant/project/scheduler`, `nextFireAt`):
  ein Eintrag je Scheduler, kein Write am Projekt, natürliche Granularität pro Scheduler. Mehr Schreibverkehr
  (je Lauf ein Upsert), dafür kein Konflikt mit `ownerRequired`/Leases.
- **Option C — Distributor-Selektor um „fällig" erweitern:** der bestehende Selektor „braucht Owner und hat
  keine Lease" wird durch „hat fälligen Termin im Fenster" ersetzt; `ownerRequired` bliebe für Dinge, die
  *ständig* laufen müssen (Trillian-Loops). Kleinste Änderung am Code, setzt aber A oder B als Datenquelle
  voraus.

Empfehlung zur Diskussion: **B + C** (Index je Scheduler, Distributor nimmt „fällig" als zweiten Kandidaten),
`ownerRequired` bleibt für Dauerbetrieb. Offen: Konsistenz bei gelöschtem/geändertem Scheduler (Cache-Coherence
wie `document-change-events`).

### 5.2 Wer weckt?

- Der **Cluster-Master-Distributor** (60-s-Tick) ist schon der Ort für „Projekt ohne Owner platzieren". Er
  bekommt die Wakeup-Runde: alle Einträge mit `nextFireAt <= now + lead`, per `decideBatch`, `maxPerTick`
  neu dimensioniert (Wakeups je Minute ≈ Projekte mit Termin in dieser Minute, nicht 50).
- Granularität `minutes` heißt: alle Termine einer Minute fallen auf Sekunde 0. **Wellen sind der Normalfall.**
  Der Cron-Offset lässt sich nicht nutzen (wird normiert); Verteilung ist Aufgabe des Tenants/Users
  (Minute) oder eines optionalen `jitter` im Scheduler-Dokument.
- Der **`PlacementAccelerator`** (spec §5.2a) wäre der Auslöser für Eilfälle (Termin knapp, Pod fehlt).

### 5.3 Wann schläft das Projekt wieder?

- **Nach dem Lauf**, wenn kein weiterer Scheduler-Termin innerhalb `keepWarm` liegt, kein laufender Prozess
  (auch kein `IDLE`-Prozess, der eine Antwort erwartet), keine offene Inbox-Frage und kein Trillian-Loop.
- Zustand: **kein neuer Status**, ein Zeitstempel (Muster aus §5a.1 der Cluster-Spec). `ownerRequired`
  unterscheidet künftig *hält Pod* (Dauerbetrieb) und *weckbar* (nur Scheduler mit Termin).
- Hooks: heute zählen sie zu `ownerRequired`, weil die Registry im Speicher liegt. Ein Hook feuert nur auf
  Ereignisse **im** Projekt; ein schlafendes Projekt erzeugt keine. Wird es gebracht, lädt der Bootstrap die
  Hooks. Hooks allein müssen also kein Projekt halten — **zu bestätigen**, ob es Hooks auf externe
  Lifecycle-Events gibt, die ein schlafendes Projekt treffen können.

### 5.4 Cold-Start-Kosten und Vorlauf

Ein Wakeup kostet: Platzierung, Lease, Projekt-Bootstrap (Scheduler/Hooks/Engines laden), Workspace falls
nötig. Gemessen werden muss: Zeit von „fällig" bis „Tick gefeuert" (Ziel: unter `lead`, z. B. 30–60 s) und
Last je Wakeup. Verpasst ein Wakeup seinen Termin, braucht es eine **Missed-Policy**: heute werden Crons nicht
nachgeholt; mit Wakeup sollte ein vermerkter Fehlschlag im Aktivitäts-Feed stehen (kein stilles Verlieren),
optional `catchUp: true` für Crons.

### 5.5 Idle-Policy und Scheduler

`IDLE` weckt nur ein Mensch — das passt für „Nutzer sind weggeblieben". Für **bezahlte Scheduler** ist
„Nutzer weg" kein Grund, sie auszuschalten. Offen: Zählt ein *fälliger Scheduler* als Nutzung (Projekt wird
nie `IDLE`), oder wird er durch ein Opt-in (`keepAlive` im Scheduler) geschützt? Aus der Tenant-Sicht
(Abrechnung, Quoten) gehört das in die Idle-Policy-Spec (`cloud idle`, `project.idle.after-days`).

### 5.6 Kapazität und Quoten

- `maxScore` je Pod zählt heute **residente** Projekte (`homeResourceScore`, bisher 1 je Projekt). Mit
  Wakeup braucht es eine zweite Kennzahl: **fällige Läufe je Minute** (Pool/Dauer, LLM-Rate).
- Das Projekt-Quota (`project.quota.maxActive`) zählt „aktive" Projekte; ob ein schlafendes Scheduler-Projekt
  „aktiv" ist, muss festgelegt werden.

## 6. Unabhängig davon zu beheben (aus dem Lasttest)

| # | Maßnahme | Befund |
|---|---|---|
| F0 | **`SchedulerLogService`: Lock pro Lauf statt global** (`synchronized` auf `RunState`, die Map ist schon eine `ConcurrentHashMap`) und die Mongo-Schreibvorgänge **außerhalb** des Locks bzw. gebündelt/asynchron; ein Lauf schreibt sein Log einmal am Ende statt je Ereignis | W12 |
| F1 | *(umgesetzt 2026-11-18: `UrsaFireExecutor`, `vance.scheduler.fire.pool-size`)* Scheduler-Ausführung **vom Tick entkoppeln**: Läufe in einen eigenen, begrenzten Executor (Metriken: Warteschlange, aktive Läufe), der Scheduler-Pool bleibt für Ticks, Heartbeat und Lease frei | W4, W5 |
| F2 | *(umgesetzt 2026-11-18: `SchedulerConfiguration.livenessScheduler`; der Alarm für verspätete Beats ist zurückgestellt, siehe `readme/alarms-planned.md`)* **Heartbeat/Lease-Erneuerung auf eigenen Thread(s)** (nicht im gemeinsamen `TaskScheduler`-Pool) | W5 |
| F3 | `currentProcessId` **vor** dem Spawn reservieren (oder Abschluss-Event nachträglich abgleichen), damit schnelle Läufe `overlap: skip` nicht festsetzen | W6 |
| F4 | Scheduler-Registrierungen beim **Projekt-Delete/Close** entfernen (Listener auf das Lösch-Event) | W7 |
| F5 | **Wiederherstellung dimensionieren:** `startupScore` und `maxPerTick` an `maxScore` koppeln (Standard 100/50 passt nicht zu 10 000 je Pod); `cloud rebalance`/Anus-Befehl „place all"; Alarm, wenn die Zahl unplatzierter `ownerRequired`-Projekte über Minuten nicht sinkt | W2, W3 |
| F6 | **LLM-Ausfall darf keinen Pool halten** — Teil A (Gesamtbudget für unbeaufsichtigte Läufe, `vance.llm.unattended-deadline`) umgesetzt 2026-11-18; asynchroner sync-Pfad verworfen; Bulkhead/Breaker pro Endpunkt geplant, Entscheidung nach der zweiten Messrunde: `planning/archive/llm-unattended-resilience.md` | W5 |
| F7 | Dokumentieren: Granularität normiert Sekunden; Jitter-Option im Scheduler-Dokument | W8 |
| F8 | **`ownerRequired` periodisch abgleichen** (Master-Tick, Index-Scan über Projekte mit Scheduler-/Hook-Dokument ohne Flag), nicht nur aus Ereignissen; Metrik/Alarm „Projekte mit Scheduler ohne Owner" — *(umgesetzt 2026-11-18: `SchedulerWakeupReconcileTick` re-derived `ownerRequired` und pflegt den Weckzeit-Index, §10 A)* | W9 |

## 7. Vorgehen

1. **Spec zuerst:** `cluster-project-management.md` §2.1 (`ownerRequired` vs. weckbar), §5 (Wakeup-Runde im
   Distributor), `scheduler.md` §3/§10 (Weckzeitpunkt, Missed-Policy), `project-lifecycle.md` (Zustand/Idle).
   Entscheidungen aus Abschnitt 5 treffen (Datenquelle, Vorlauf, `keepWarm`, Idle-Verhalten).
2. **F1–F5 getrennt umsetzen** — sie sind klein, unabhängig und verbessern den heutigen Betrieb auch ohne
   Wakeup. F5 zuerst als Konfigurationsempfehlung (Test: siehe unten), F2/F3 als Fehlerbehebung.
3. **Prototyp Wakeup** (Option B + C), hinter einem Schalter (`vance.scheduler.wakeup.enabled`, Default aus).
4. **Messung im Hetzner-Cluster** (Abschnitt 8) mit dem vorhandenen Lastgenerator: derselbe Lauf einmal
   *resident* (heute), einmal *Wakeup*.

## 8. Was der Lasttest dazu liefern soll

- **Resident-Kapazität** (heute): Projekte je Pod bis zu realen Grenzen, mit angehobenen Cluster-Werten
  (`startupScore`, `maxPerTick`, `maxScore`) — Speicher/CPU je Projekt, Laufrate, Heartbeat-Abstand.
- **Erholungszeit** nach Pod-Neustart bei 5 000 / 10 000 Projekten je Pod, mit Standardwerten und mit
  angehobenen Werten (Zahl unplatzierter Projekte über die Zeit, Iris-Rate).
- **Wakeup-Fenster** (später): Latenz „fällig → gefeuert", Last je Wakeup, Verpasste Termine.
- Metriken, die dafür noch fehlen: unplatzierte `ownerRequired`-Projekte, Alter des Heartbeats,
  Scheduler-Pool (aktive Threads/Warteschlange), Läufe je Minute und Dauer (bisher aus Logs).

## 9. Offene Entscheidungen

1. Datenquelle des Weckzeitpunkts: Option A oder B (5.1)?
2. Vorlauf `lead` und Haltezeit `keepWarm`; Default und Konfigurationsebene (Instanz/Tenant/Projekt).
3. Zählen Hooks weiter zu `ownerRequired` (5.3)?
4. Verhältnis zur Idle-Policy: fälliger Scheduler = Nutzung, oder `keepAlive`-Opt-in (5.5)?
5. Missed-Policy: nur Vermerk, oder `catchUp` für Crons (5.4)?
6. Sekunden-Offsets/Jitter: im Scheduler-Dokument zulassen oder bei `minutes` bewusst nicht (5.2)?
7. Kapazitätsmodell: zweite Kennzahl „Läufe je Minute" je Pod und ihre Quelle (5.6).

## 10. Entscheidung (2026-11-18)

Ziel: ein Projekt ist **nur resident, solange es Arbeit hat**. Zwei Hälften — Start durch Scheduler/Hook, Stop nach
Inaktivität. Entschieden:

| Frage (§9) | Entscheidung |
|---|---|
| 1 Datenquelle | **Eigene Collection `scheduler_wakeups`** (Option B), ein Eintrag je Scheduler, abgeleitet aus den Dokumenten; Distributor nimmt „fällig" als Kandidaten (Option C) |
| 2 Vorlauf / Haltezeit | `lead` 2 min; Entladen nach **60 min** Inaktivität (`vance.cluster.idle-unload.after`); ein Termin innerhalb dieser Zeit hält das Projekt warm |
| 3 Hooks | Zählen **nicht** mehr zu `ownerRequired`. Ein Hook-Ereignis für ein nicht residentes Projekt bringt es und wird zum Owner weitergeleitet |
| 4 Idle-Policy | Unverändert (Mensch, `cloud idle`); der Wakeup entlädt nur, setzt aber **keinen** `IDLE`-Status — das Soll bleibt `RUNNING` |
| 5 Missed-Policy | **Einmal nachholen** innerhalb `vance.scheduler.catch-up-window` (5 min), älter → `missed` im Scheduler-Log + Metrik |
| 6 Jitter | Offen, nicht Teil dieser Stufe |
| 7 Kapazität | Zweite Kennzahl „Läufe je Minute" bleibt für die Messrunde; `max-per-tick` begrenzt Wakeups |

**Der Workspace ist kein Kriterium fürs Entladen.** In der Cloud gibt es keinen Scratch-Workspace, Single hat nur einen
Pod — die Frage „Workspace wandert nicht" stellt sich dort nicht.

### A. Weckzeit-Index
`scheduler_wakeups`: `_id = tenant/project/name`, `nextFireAt`, `sourceHash`; Index auf `nextFireAt`. Berechnung in
`vance-shared` (Loader + `CronGranularityPolicy`, die dafür aus dem Brain umzieht + One-Shot-Marker). Gepflegt aus
`DocumentChangedEvent`, nach jedem Tick, und von einem **Master-Abgleich** (keyset-paged) — Ereignisse sind
verlustbehaftet, der Index muss selbst heilen. `_tenant`-Scheduler bekommen keinen Eintrag und feuern nur in
residenten Projekten.

### B. Wakeup-Runde
Master-Tick: Einträge mit `nextFireAt <= now + lead`, Projekt `INIT`/`RUNNING` ohne lebende Lease →
`PlacementService.place(..., WAKEUP)`, `max-per-tick`. Nachholen beim Registrieren über den normalen Fire-Claim
(Slot = verpasster Termin).

### C. Hook-Weiterleitung
Ist das Projekt nicht lokal aktiv, prüft ein `UrsaHookRouter` über `UrsaHookLoader.listForEvent` (ohne Registry), ob
es für das Ereignis Hooks gibt; dann `ProjectLocator.locate(autoStart=true)` und Weiterleitung per
`POST /internal/hooks/{tenant}/{project}/fire` (Muster `UrsaEventForwarder`: Ein-Hop, internes Token, Delivery-Id).
`IDLE`/`SUSPENDED` werden von Maschinen-Triggern nicht geweckt. Behebt nebenbei das heutige stille Verwerfen von
Ereignissen auf Pods, die das Projekt nicht halten.

### D. Entladen
Aktivität im Speicher je Pod (`ProjectActivityTracker`), Sweeper je Pod. Entladen, wenn: `AUTO`, nicht homeless,
`ownerRequired=false`, 60 min ohne Aktivität, nächster Termin weiter weg als `after`, und nichts Lebendes (keine
gebundene Session, kein Prozess `RUNNING`/`BLOCKED`, kein Exec-Job). Abbau über `ProjectLifecycleService.release`.

### E. `ownerRequired`
Scheduler- und Hook-Präfixe fallen aus `ACTIVATION_SOURCE_PREFIXES`; es bleibt für Trillian-Loops. Alles hinter
`vance.cluster.wakeup.enabled` (Default aus bis zur Messung). A und C laufen auch bei „aus".

## 11. Umsetzungsschritte (Stand 2026-11-18)

Schritte 1–5 sind im Code, der Wakeup steht hinter `vance.cluster.wakeup.enabled` (Default aus). Der Termin-Index, der Reconcile und die Hook-Weiterleitung laufen immer.

0. Planung + Spec (dieses Dokument, cluster-project-management, scheduler, project-lifecycle).
1. A: Index + Abgleich-Tick (kein Verhaltenswechsel).
2. C: Hook-Weiterleitung.
3. B: Wakeup-Runde + Nachholen.
4. D: Aktivität + Sweeper.
5. E: Schalter, `ownerRequired` neu geschnitten.
6. Doku nachziehen, Messung in der zweiten Hetzner-Runde.
