# Vancepire — Project Lifecycle

> Soll-Zustand (gewollt) und Ist-Zustand (was der Server gerade tut) eines Projekts, die Übergänge `bring` /
> `suspend` / `idle` / `close` und das Verhältnis zu Sessions und Runner. Was *innerhalb* einer Session läuft, steht in
> [session-lifecycle.md](session-lifecycle.md).

Vancepire läuft als **ein Server-Prozess**. Es gibt keine Verteilung von Projekten, keine Ownership und keine Leases
auf Projekte.

## 1. Was ein Projekt ist

- Dokumente, RAG, Settings und Skills sind projektbezogen.
- Ein Projekt hat 0..N Sessions mit je 0..N Think-Processes.
- Dateien und Kommandos eines Projekts liegen auf einem **Runner** (RootDirs dort). Im Server bleibt nichts
  Projekt-Lokales zurück.
- *Geladen* ist ein Projekt, wenn seine Engines, Scheduler und Hooks im laufenden Prozess hochgefahren sind
  (`ProjectActivationRegistry`).

## 2. Soll- und Ist-Zustand

**Soll** (`ProjectDocument.status`, `ProjectStatus`): was jemand will. Es überlebt Neustarts.

| Soll | Bedeutung | Wacht auf durch |
|---|---|---|
| `INIT` | neu, nie gestartet, will laufen | jeden Start |
| `RUNNING` | soll laufen | – |
| `IDLE` | gestoppt, weil die Nutzer wegblieben | nur durch einen Menschen, nicht durch Events oder Scheduler |
| `SUSPENDED` | bewusst gestoppt | nur durch einen ausdrücklichen Start |
| `CLOSED` | archiviert | `reopen` |

**Ist** (`ProjectDocument.actualState`, `ProjectActualState`): `STOPPED`, `STARTING`, `RUNNING`, `STOPPING`. Er
beschreibt nur den laufenden Prozess. Beim Start des Servers wird er für alle Projekte auf `STOPPED` gesetzt
(`ProjectStartupReclaimer.forgetPreviousRun`), nach einem Absturz muss deshalb nichts repariert werden.

## 3. Übergänge (`ProjectLifecycleService`)

Das ist die einzige Stelle, die Übergänge orchestriert. `ProjectService` kennt nur die atomaren Mongo-Operationen.

### bring

`INIT | IDLE | SUSPENDED | RUNNING → RUNNING`, je Projekt serialisiert.

1. Ist das Projekt schon `RUNNING` **und** geladen, passiert nichts.
2. Alte Client-Bindungen seiner Sessions lösen.
3. Soll → `RUNNING` als strikter Compare-and-set: ein gleichzeitiges `suspend` oder `close` gewinnt.
4. Ist → `STARTING`, RAG sicherstellen, `ProjectEnginesStartRequested` veröffentlichen.
5. Als geladen eintragen. Wirft ein Listener, bleibt das Projekt nicht geladen und der nächste `bring` wiederholt
   alles.
6. Prüfen, dass das Soll noch `RUNNING` ist, dann Ist → `RUNNING`.

`bringIfWanted` ist der Weg für Maschinen-Auslöser (Event, Hook, Scheduler): Er weckt weder `IDLE` noch `SUSPENDED`.

### release

Entlädt ein geladenes Projekt, **ohne** das Soll zu ändern: Ist → `STOPPING`, `ProjectEnginesStopRequested`, Ist →
`STOPPED`. Der nächste Auslöser startet es wieder.

### suspend und idle

Schreiben zuerst das Soll (`SUSPENDED` bzw. `IDLE`) und entladen dann. `idle` unterbricht und suspendiert zusätzlich
die offenen Sessions. Beide sind idempotent; auf `CLOSED` sind sie ein Konflikt.

### close und reopen

`close` setzt zuerst `CLOSED` (von da an startet nichts mehr), entlädt, verwirft das Projekt-RAG und verschiebt in die
Archiv-Gruppe. System-Projekte werden abgelehnt. `reopen` führt über `INIT` zurück in die Herkunftsgruppe und startet
das Projekt.

Das Tenant-Projekt `_tenant` ist *homeless*: Es läuft nie, seine Dokumente sind die Kaskaden-Schicht für alle anderen.

## 4. Start von selbst

`ProjectStartupReclaimer` startet beim Serverstart und danach periodisch alle Projekte, die laufen wollen
(`INIT`/`RUNNING`) und entweder `PERMANENT` sind oder `AUTO` mit wartender Hintergrundarbeit (`ownerRequired`, aus
Schedulern und Hooks abgeleitet).

| Property | Default |
|---|---|
| `vance.project.autostart.enabled` | `true` |
| `vance.project.autostart.interval` | `PT5M` |

`ProjectIdleUnloadSweeper` entlädt `AUTO`-Projekte, die längere Zeit nichts zu tun hatten (kein verbundener Client,
kein laufender oder wartender Prozess, kein Exec-Job, kein naher Scheduler). Er ist nur zusammen mit dem Wakeup aktiv
(`vance.project.wakeup.enabled`, Default aus), siehe [scheduler.md](scheduler.md).

## 5. Sessions und Runner

- `suspend`/`idle`: Engines stoppen, die RootDirs auf dem Runner bleiben liegen.
- `close`: zusätzlich RAG verwerfen; die RootDirs bleiben bis zum Löschen des Projekts.
- `bring`: nur RAG und Engines; im Server ist nichts Projekt-Lokales anzulegen.

## Verweise

[session-lifecycle.md](session-lifecycle.md) · [architektur-scopes-clients.md](architektur-scopes-clients.md) ·
[work-target.md](work-target.md) · [scheduler.md](scheduler.md)
